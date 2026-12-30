package ai.frankrail.nav.client.hud;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.texture.NativeImageBackedTexture;
import net.minecraft.util.Identifier;
import org.joml.Matrix4f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/**
 * One HUD picture: painted on a worker thread, uploaded on the render thread, drawn as text-layer quads.
 *
 * <p>Everything but {@link #paint} runs on the render thread. The texture keeps one fixed identifier for its whole life:
 * {@link RenderLayer#getText} remembers every identifier it is ever given, so a fresh one per repaint would leak.
 */
public final class HudSurface {

    private static final Logger LOGGER = LoggerFactory.getLogger("frankrail_nav/hud");
    static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "frankrail-nav-hud");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY + 1);
        return t;
    });
    /** Telemetry text may repaint at most this often; a change of stop, doors, line or settings never waits. */
    private static final long TEXT_INTERVAL_MS = 250;
    private static final int FULL_LIGHT = 0xF000F0;

    /** @param urgent what must show at once, @param text what may lag by up to {@link #TEXT_INTERVAL_MS} */
    public record Key(Object urgent, Object text) {}

    private record Quad(int u, int v, int w, int h, float x, float y, float dx, float dy, HudScene.Motion motion) {}

    private record Sheet(NativeImage pixels, StripLayout.Frame frame, int width, int height, List<Quad> quads) {}

    private final Identifier id;
    private NativeImageBackedTexture texture;
    private Sheet shown;
    private Sheet finished;
    private Key asked;
    private boolean painting;
    private long startedMs;
    private int epoch;
    private boolean broken;

    public HudSurface(String name) {
        id = new Identifier("frankrail_nav", "hud/" + name);
    }

    /** Asks for a new picture when {@code key} differs from the one on screen or on its way. The old one stays until then. */
    public void show(Key key, Supplier<HudScene> painter) {
        if (broken || painting || key.equals(asked) || !HudType.ready()) {
            return;
        }
        long now = System.currentTimeMillis();
        boolean urgent = asked == null || !Objects.equals(asked.urgent, key.urgent);
        if (!urgent && now - startedMs < TEXT_INTERVAL_MS) {
            return;
        }
        asked = key;
        painting = true;
        startedMs = now;
        int mine = epoch;
        WORKER.execute(() -> {
            Sheet sheet = null;
            try {
                sheet = paint(painter.get());
            } catch (Throwable t) {
                LOGGER.warn("Could not draw a HUD panel", t);
            }
            Sheet done = sheet;
            MinecraftClient.getInstance().execute(() -> deliver(mine, done));
        });
    }

    private void deliver(int mine, Sheet sheet) {
        painting = false;
        if (sheet == null) {
            broken = true;
            return;
        }
        if (mine != epoch) {
            sheet.pixels.close();
            return;
        }
        if (finished != null) {
            finished.pixels.close();
        }
        finished = sheet;
    }

    /** Packs the still picture and its sprites into one image, already in the byte order the texture wants. */
    private static Sheet paint(HudScene s) {
        int w = s.width;
        int row = 0;
        int rowW = 0;
        for (HudScene.Sprite p : s.sprites) {
            row = Math.max(row, p.image().getHeight());
            rowW += p.image().getWidth() + 1;
        }
        NativeImage out = new NativeImage(Math.max(w, rowW), s.height + (row > 0 ? row + 1 : 0), true);
        List<Quad> quads = new ArrayList<>(1 + s.sprites.size());
        copy(out, s.still, 0, 0);
        quads.add(new Quad(0, 0, w, s.height, 0, 0, 0, 0, null));
        int u = 0;
        for (HudScene.Sprite p : s.sprites) {
            copy(out, p.image(), u, s.height + 1);
            quads.add(new Quad(u, s.height + 1, p.image().getWidth(), p.image().getHeight(), p.x(), p.y(), p.dx(), p.dy(), p.motion()));
            u += p.image().getWidth() + 1;
        }
        return new Sheet(out, s.frame, s.width, s.height, quads);
    }

    /** Java2D gives ARGB integers; NativeImage stores ABGR ones. Swapping red and blue is the whole conversion. */
    private static void copy(NativeImage out, BufferedImage in, int x0, int y0) {
        int w = in.getWidth();
        int[] argb = ((DataBufferInt) in.getRaster().getDataBuffer()).getData();
        for (int y = 0, i = 0; y < in.getHeight(); y++) {
            for (int x = 0; x < w; x++, i++) {
                int p = argb[i];
                out.setColor(x0 + x, y0 + y, p & 0xFF00FF00 | p >>> 16 & 0xFF | (p & 0xFF) << 16);
            }
        }
    }

    /** True once there is something to draw; until then the caller may show a plain line of text. */
    public boolean ready() {
        return finished != null || shown != null;
    }

    public boolean broken() {
        return broken;
    }

    /** Frame of the picture {@link #draw} is about to show, which can be older than the newest request. */
    public StripLayout.Frame frame() {
        Sheet s = finished != null ? finished : shown;
        return s == null ? null : s.frame;
    }

    /** Pixel size of the picture {@link #draw} is about to show. */
    public int width() {
        Sheet s = finished != null ? finished : shown;
        return s == null ? 0 : s.width;
    }

    public int height() {
        Sheet s = finished != null ? finished : shown;
        return s == null ? 0 : s.height;
    }

    /**
     * @param x        left edge in GUI units; must land on a whole pixel, i.e. be a multiple of {@code 1 / scale}
     * @param progress 0..1 along the current hop
     */
    public void draw(DrawContext ctx, float x, float y, int scale, float progress, double seconds) {
        upload();
        if (shown == null) {
            return;
        }
        // Not ctx.drawTexture: that leaves blending in whatever state the previous HUD element left it, which after any
        // fill or text is off. The text layer switches it on for itself, and is how the game draws maps and glyphs.
        VertexConsumer out = ctx.getVertexConsumers().getBuffer(RenderLayer.getText(id));
        Matrix4f m = ctx.getMatrices().peek().getPositionMatrix();
        float tw = shown.pixels.getWidth();
        float th = shown.pixels.getHeight();
        for (Quad q : shown.quads) {
            float alpha = 1;
            int dx = 0;
            int dy = 0;
            int w = q.w;
            int h = q.h;
            if (q.motion == HudScene.Motion.BLINK) {
                alpha = HudScene.blink(seconds);
            } else if (q.motion == HudScene.Motion.RUN) {
                dx = Math.round(q.dx * progress);
                dy = Math.round(q.dy * progress);
            } else if (q.motion == HudScene.Motion.COVER) {
                w = q.dx > 0 ? Math.round(q.dx * progress) : w;
                h = q.dy > 0 ? Math.round(q.dy * progress) : h;
            }
            if (alpha <= 0 || w <= 0 || h <= 0) {
                continue;
            }
            float px = 1f / scale;
            float x0 = x + (Math.round(q.x) + dx) * px;
            float y0 = y + (Math.round(q.y) + dy) * px;
            float x1 = x0 + w * px;
            float y1 = y0 + h * px;
            float u0 = q.u / tw;
            float v0 = q.v / th;
            float u1 = (q.u + q.w) / tw;
            float v1 = (q.v + q.h) / th;
            vertex(out, m, x0, y0, u0, v0, alpha);
            vertex(out, m, x0, y1, u0, v1, alpha);
            vertex(out, m, x1, y1, u1, v1, alpha);
            vertex(out, m, x1, y0, u1, v0, alpha);
        }
        ctx.draw();
    }

    private static void vertex(VertexConsumer out, Matrix4f m, float x, float y, float u, float v, float alpha) {
        out.vertex(m, x, y, 0).color(255, 255, 255, (int) (alpha * 255)).texture(u, v).light(FULL_LIGHT).next();
    }

    private void upload() {
        if (finished == null) {
            return;
        }
        NativeImage next = finished.pixels;
        boolean fits = texture != null && shown != null
                && shown.pixels.getWidth() == next.getWidth() && shown.pixels.getHeight() == next.getHeight();
        if (fits) {
            texture.setImage(next); // closes the previous image
            texture.upload();
        } else {
            texture = new NativeImageBackedTexture(next);
            // Registering under the same identifier closes the texture that was there, image and GL name both.
            MinecraftClient.getInstance().getTextureManager().registerTexture(id, texture);
        }
        shown = finished;
        finished = null;
    }

    /** Frees everything. Call on disconnect and when the panel is switched off; the next {@link #show} starts afresh. */
    public void release() {
        epoch++;
        asked = null;
        broken = false;
        if (finished != null) {
            finished.pixels.close();
            finished = null;
        }
        if (texture != null) {
            MinecraftClient.getInstance().getTextureManager().destroyTexture(id);
            texture = null;
        }
        shown = null;
    }
}
