package ai.frankrail.nav.client.hud;

import java.awt.AlphaComposite;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;

/**
 * One finished surface: a still picture plus the few small sprites that move over it.
 *
 * <p>Only the still picture costs a repaint. Blinking lamps, the running arrow and the travelled stretch of track are
 * extra quads from the same texture, so they animate every frame without touching Java2D.
 */
public final class HudScene {

    /** Lamp cycle: lit 62 % of 1.2 s with a short cross-fade, slow enough to read the name underneath. */
    public static final double BLINK_SECONDS = 1.2;

    public enum Motion {
        /** Fades in and out in place. */
        BLINK,
        /** Slides along (dx, dy) with the train. */
        RUN,
        /** One-pixel slice stretched along (dx, dy): the part of the hop already covered. */
        COVER
    }

    public record Sprite(BufferedImage image, float x, float y, float dx, float dy, Motion motion) {}

    public final BufferedImage still;
    public final int width;
    public final int height;
    /** Where the painter meant this picture to go; null for signs that follow the world. */
    public StripLayout.Frame frame;
    public final List<Sprite> sprites = new ArrayList<>(4);
    /** 0..1 along the hop the train is on. */
    public float progress;

    HudScene(int width, int height) {
        this.width = width;
        this.height = height;
        this.still = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
    }

    public static float blink(double seconds) {
        double p = (seconds % BLINK_SECONDS) / BLINK_SECONDS;
        double fade = 0.10;
        if (p < fade) return (float) (p / fade);
        if (p < 0.62) return 1;
        if (p < 0.62 + fade) return (float) (1 - (p - 0.62) / fade);
        return 0;
    }

    /** The same composition the game performs, flattened for previews and pixel tests. */
    public BufferedImage flatten(double seconds) {
        BufferedImage out = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        g.drawImage(still, 0, 0, null);
        for (Sprite s : sprites) {
            switch (s.motion) {
                case BLINK -> {
                    float a = blink(seconds);
                    if (a > 0) {
                        g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, a));
                        g.drawImage(s.image, Math.round(s.x), Math.round(s.y), null);
                        g.setComposite(AlphaComposite.SrcOver);
                    }
                }
                case RUN -> g.drawImage(s.image, Math.round(s.x + s.dx * progress), Math.round(s.y + s.dy * progress), null);
                case COVER -> {
                    int w = s.dx > 0 ? Math.round(s.dx * progress) : s.image.getWidth();
                    int h = s.dy > 0 ? Math.round(s.dy * progress) : s.image.getHeight();
                    if (w > 0 && h > 0) {
                        g.drawImage(s.image, Math.round(s.x), Math.round(s.y), w, h, null);
                    }
                }
            }
        }
        g.dispose();
        return out;
    }
}
