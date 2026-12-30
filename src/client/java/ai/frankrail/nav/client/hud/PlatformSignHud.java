package ai.frankrail.nav.client.hud;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;

import java.util.List;

/**
 * Signs for players on foot. Replaces the drawing half of {@code PlatformBeaconRenderer} (camera capture and
 * projection stay as they are) and {@code NavHudOverlay.renderPlatformGuidanceHud}.
 */
public final class PlatformSignHud {

    private static final HudSurface SIGN = new HudSurface("platform_sign");
    private static final HudSurface POINTER = new HudSurface("platform_pointer");
    private static final HudSurface CARD = new HudSurface("platform_card");

    private PlatformSignHud() {}

    /**
     * Sign standing over the platform.
     *
     * @param sx     projected anchor in GUI units, with fractions
     * @param bounds left, top, right, bottom limits in GUI units: below the top card, above the hotbar
     */
    public static void sign(DrawContext ctx, PlatePainter.Info info, float sx, float sy, int[] bounds, boolean zhFirst, int glass) {
        int scale = (int) MinecraftClient.getInstance().getWindow().getScaleFactor();
        PlatePainter.Info i = settle(info);
        SIGN.show(key(i, scale, zhFirst, glass, 0), () -> PlatePainter.sign(scale, i, zhFirst, new HudInk(glass)));
        // The camera never stops moving; rounding to whole pixels keeps every glyph on the grid it was drawn for.
        int w = SIGN.width();
        int h = SIGN.height();
        int x = clamp(Math.round(sx * scale) - w / 2, bounds[0] * scale, bounds[2] * scale - w);
        int y = clamp(Math.round(sy * scale) - h, bounds[1] * scale, bounds[3] * scale - h);
        SIGN.draw(ctx, x / (float) scale, y / (float) scale, scale, 0, 0);
    }

    /** Pointer at the edge of the screen while the platform is out of view. {@code heading} 0 = right, clockwise. */
    public static void pointer(DrawContext ctx, PlatePainter.Info info, float cx, float cy, double heading, boolean zhFirst, int glass) {
        int scale = (int) MinecraftClient.getInstance().getWindow().getScaleFactor();
        PlatePainter.Info i = settle(info);
        int step = Math.floorMod((int) Math.round(heading / (Math.PI / 12)), 24);
        POINTER.show(key(i, scale, zhFirst, glass, step), () -> PlatePainter.pointer(scale, i, step * Math.PI / 12, zhFirst, new HudInk(glass)));
        int x = Math.round(cx * scale) - POINTER.width() / 2;
        int y = Math.round(cy * scale) - POINTER.height() / 2;
        POINTER.draw(ctx, x / (float) scale, y / (float) scale, scale, 0, 0);
    }

    /** Card at the top of the screen. Returns its lower edge in GUI units. */
    public static int card(DrawContext ctx, int y, PlatePainter.Info info, PlatePainter.Step step, int tripSec, double tripM, boolean zhFirst, int glass) {
        StripLayout.Viewport v = StripMapHud.viewport(MinecraftClient.getInstance().getWindow());
        PlatePainter.Info i = settle(info);
        double trip = Math.round(tripM / 10) * 10.0;
        CARD.show(new HudSurface.Key(List.of(v, y, step, i.platform(), i.lineZh(), i.termZh(), zhFirst, glass), List.of(i, tripSec, trip)),
                () -> PlatePainter.card(v, y, i, step, tripSec, trip, zhFirst, new HudInk(glass)).scene());
        StripLayout.Frame f = CARD.frame();
        if (f == null || f.scale() != v.guiScale()) {
            return y;
        }
        CARD.draw(ctx, f.x(), f.y(), f.scale(), 0, 0);
        return f.y() + f.h();
    }

    /** Whatever was not drawn this frame gives its texture back. */
    public static void releaseUnused(boolean sign, boolean pointer, boolean card) {
        if (!sign && SIGN.ready()) SIGN.release();
        if (!pointer && POINTER.ready()) POINTER.release();
        if (!card && CARD.ready()) CARD.release();
    }

    private static HudSurface.Key key(PlatePainter.Info i, int scale, boolean zhFirst, int glass, int step) {
        return new HudSurface.Key(List.of(i.platform(), i.lineZh(), i.termZh(), i.rgb(), scale, zhFirst, glass, step), i);
    }

    private static PlatePainter.Info settle(PlatePainter.Info i) {
        return new PlatePainter.Info(i.platform(), i.lineZh(), i.lineEn(), i.termZh(), i.termEn(), i.rgb(),
                Math.round(i.dy()), PlatePainter.stepDistance(i.distance()), i.nextTrainSec());
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
