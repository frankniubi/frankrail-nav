package ai.frankrail.nav.client.hud;

import java.awt.BasicStroke;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.font.FontRenderContext;
import java.awt.font.GlyphVector;
import java.awt.geom.AffineTransform;
import java.awt.geom.Path2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;

/**
 * MTR's two bundled faces (Noto Sans SemiBold + Noto Serif CJK TC SemiBold), mixed per character the way MTR's own
 * signs mix them. Every size is in device pixels: one texel of the finished image is one pixel of the screen.
 */
public final class HudType {

    /** Whole-pixel advances: glyph stems land on pixel columns instead of smearing across two. */
    static final FontRenderContext FRC;

    static {
        Graphics2D g = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB).createGraphics();
        hints(g);
        FRC = g.getFontRenderContext();
        g.dispose();
    }

    private static volatile Font latin;
    private static volatile Font cjk;

    private HudType() {}

    public static void install(Font latinFace, Font cjkFace) {
        latin = latinFace;
        cjk = cjkFace;
    }

    public static boolean ready() {
        return latin != null && cjk != null;
    }

    static void hints(Graphics2D g) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_OFF);
    }

    /** One shaped line. {@code stretch} below 1 condenses it horizontally. */
    public static final class Line {
        public final String text;
        public final float px;
        public final float stretch;
        /** Visible width including {@link #stretch}. */
        public final float width;
        private final List<Boolean> song = new ArrayList<>(3);
        private final List<GlyphVector> runs = new ArrayList<>(3);
        private final List<Float> offsets = new ArrayList<>(3);
        private Rectangle2D ink;

        Line(String text, float px, float stretch) {
            this.text = text;
            this.px = px;
            this.stretch = stretch;
            float x = 0;
            int i = 0;
            while (i < text.length()) {
                boolean useLatin = latin.canDisplay(text.charAt(i));
                int j = i + 1;
                while (j < text.length() && latin.canDisplay(text.charAt(j)) == useLatin) {
                    j++;
                }
                GlyphVector gv = (useLatin ? latin : cjk).deriveFont(px).createGlyphVector(FRC, text.substring(i, j));
                runs.add(gv);
                offsets.add(x);
                song.add(!useLatin);
                x += (float) gv.getLogicalBounds().getWidth();
                i = j;
            }
            this.width = x * stretch;
        }

        /**
         * Box around the visible strokes, relative to the origin. Digits in a badge are centred on this, not on their
         * advance. Measuring outlines is slow, so it only happens for text that needs it.
         */
        Rectangle2D ink() {
            if (ink == null) {
                Rectangle2D box = null;
                for (int i = 0; i < runs.size(); i++) {
                    Rectangle2D v = runs.get(i).getVisualBounds();
                    if (!v.isEmpty()) {
                        v = new Rectangle2D.Double((v.getX() + offsets.get(i)) * stretch, v.getY(), v.getWidth() * stretch, v.getHeight());
                        box = box == null ? v : box.createUnion(v);
                    }
                }
                ink = box == null ? new Rectangle2D.Double() : box;
            }
            return ink;
        }

        public void draw(Graphics2D g, float x, float baseline) {
            float left = Math.round(x);
            float base = Math.round(baseline);
            if (stretch >= 0.999f) {
                for (int i = 0; i < runs.size(); i++) {
                    g.drawGlyphVector(runs.get(i), left + offsets.get(i), base);
                    if (song.get(i)) {
                        thicken(g, runs.get(i), left + offsets.get(i), base);
                    }
                }
                return;
            }
            AffineTransform saved = g.getTransform();
            g.translate(left, base);
            g.scale(stretch, 1);
            for (int i = 0; i < runs.size(); i++) {
                g.fill(runs.get(i).getOutline(offsets.get(i), 0));
                if (song.get(i)) {
                    thicken(g, runs.get(i), offsets.get(i), 0);
                }
            }
            g.setTransform(saved);
        }

        /** Song hairlines fall below one pixel at these sizes; a sub-pixel stroke brings them up to the Latin's weight. */
        private void thicken(Graphics2D g, GlyphVector gv, float x, float base) {
            float extra = px <= 16 ? 0.50f : px <= 21 ? 0.36f : 0.46f;
            g.setStroke(new BasicStroke(extra, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g.draw(gv.getOutline(x, base));
        }

        Path2D outline(float x, float baseline) {
            Path2D path = new Path2D.Float(Path2D.WIND_NON_ZERO);
            for (int i = 0; i < runs.size(); i++) {
                path.append(runs.get(i).getOutline(offsets.get(i), 0), false);
            }
            path.transform(AffineTransform.getScaleInstance(stretch, 1));
            path.transform(AffineTransform.getTranslateInstance(Math.round(x), Math.round(baseline)));
            return path;
        }
    }

    public static Line line(String text, float px) {
        return new Line(text == null ? "" : text, Math.round(px), 1);
    }

    /**
     * Shrinks towards {@code minPx}, then condenses towards {@code minStretch}, then trims.
     * The result is never wider than {@code maxW}.
     */
    public static Line fit(String text, float px, float minPx, float minStretch, float maxW) {
        Line l = line(text, px);
        for (float p = Math.round(px) - 1; l.width > maxW && p >= Math.round(minPx); p--) {
            // A touch of condensing beats another full step down in size.
            if (l.width * 0.94f <= maxW && minStretch <= 0.94f) {
                return new Line(l.text, l.px, maxW / l.width);
            }
            l = line(text, p);
        }
        if (l.width > maxW && l.width * minStretch <= maxW) {
            return new Line(l.text, l.px, maxW / l.width);
        }
        String s = l.text;
        while (l.width * minStretch > maxW && s.length() > 1) {
            s = s.substring(0, s.length() - 1).stripTrailing();
            l = line(s + "…", minPx);
        }
        return l.width > maxW ? new Line(l.text, l.px, maxW / l.width) : l;
    }

    /** First form that fits without being cut; the shortest one takes an ellipsis only if nothing else works. */
    public static Line fitForms(List<String> forms, float px, float minPx, float minStretch, float maxW) {
        Line l = null;
        for (String f : forms) {
            l = fit(f, px, minPx, minStretch, maxW);
            if (!l.text.endsWith("…")) {
                return l;
            }
        }
        return l == null ? line("", px) : l;
    }

    /** Cap height of the Latin face; badge text is centred on this rather than on the font box. */
    static float capHeight(float px) {
        return px * 0.714f;
    }
}
