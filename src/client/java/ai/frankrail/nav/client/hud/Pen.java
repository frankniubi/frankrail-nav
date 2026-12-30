package ai.frankrail.nav.client.hud;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Paint;
import java.awt.Shape;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Path2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.util.List;

/** Graphics2D bound to one surface: design units in, device pixels out, plus the legibility outline for thin panels. */
final class Pen {

    /** Lets the layout tests see every string as it is placed. Never set in the game. */
    interface Probe {
        /** @param onFace true when the panel face is what stands behind the text, false on an opaque chip or badge */
        void text(HudType.Line line, float x, float base, int rgb, boolean onFace);
    }

    static final ThreadLocal<Probe> PROBE = new ThreadLocal<>();

    private final boolean silent;
    final Graphics2D g;
    final float k;
    final HudInk ink;
    /** Colour of the outline laid behind glyphs and marks when the panel face is thin. */
    final int backing;

    Pen(BufferedImage image, float k, HudInk ink, int backing) {
        this(image, k, ink, backing, false);
    }

    /** Pen for a sprite: always on solid ground, in its own coordinates. */
    static Pen sprite(BufferedImage image, float k) {
        return new Pen(image, k, new HudInk(0), 0xFFFFFF, true);
    }

    private Pen(BufferedImage image, float k, HudInk ink, int backing, boolean silent) {
        this.silent = silent;
        this.g = image.createGraphics();
        this.k = k;
        this.ink = ink;
        this.backing = backing;
        HudType.hints(g);
    }

    float u(double dp) {
        return (float) (dp * k);
    }

    int px(double dp) {
        return Math.round((float) (dp * k));
    }

    // ---- text ----

    HudType.Line line(String s, double dp) {
        return HudType.line(s, u(dp));
    }

    HudType.Line fit(String s, double dp, double minDp, float maxW) {
        return HudType.fit(s, u(dp), u(minDp), 0.84f, maxW);
    }

    void text(HudType.Line l, float x, float base, int rgb) {
        if (l.text.isEmpty()) {
            return;
        }
        if (ink.halo > 0) {
            g.setColor(HudInk.rgba(backing, 0.94f * ink.halo));
            g.setStroke(new BasicStroke(u(4.2), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g.draw(l.outline(x, base));
        }
        put(l, x, base, rgb, true);
    }

    /** Text already standing on an opaque chip or badge. */
    void plain(HudType.Line l, float x, float base, int rgb) {
        put(l, x, base, rgb, false);
    }

    private void put(HudType.Line l, float x, float base, int rgb, boolean onFace) {
        Probe probe = PROBE.get();
        if (probe != null && !silent && !l.text.isEmpty()) {
            probe.text(l, Math.round(x), Math.round(base), rgb, onFace);
        }
        g.setColor(new Color(rgb));
        l.draw(g, x, base);
    }

    /** Centres the visible ink on {@code cx}. */
    void plainMid(HudType.Line l, float cx, float base, int rgb) {
        plain(l, cx - (float) l.ink().getCenterX(), base, rgb);
    }

    void textMid(HudType.Line l, float cx, float base, int rgb) {
        text(l, cx - l.width / 2, base, rgb);
    }

    void textEnd(HudType.Line l, float right, float base, int rgb) {
        text(l, right - l.width, base, rgb);
    }

    // ---- shapes ----

    static RoundRectangle2D rr(double x, double y, double w, double h, double r) {
        return new RoundRectangle2D.Double(x, y, w, h, r * 2, r * 2);
    }

    static Ellipse2D disc(double cx, double cy, double r) {
        return new Ellipse2D.Double(cx - r, cy - r, r * 2, r * 2);
    }

    void fill(Shape s, int rgb) {
        g.setColor(new Color(rgb));
        g.fill(s);
    }

    void fill(Shape s, Paint p) {
        g.setPaint(p);
        g.fill(s);
    }

    /** Pale rim so opaque marks stay separated from whatever shows through a thin panel. */
    void rim(Shape s) {
        if (ink.halo > 0) {
            g.setColor(HudInk.rgba(backing, 0.94f * ink.halo));
            g.setStroke(new BasicStroke(u(4.4), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g.draw(s);
        }
    }

    void mark(Shape s, int rgb) {
        rim(s);
        fill(s, rgb);
    }

    void stroke(Shape s, double widthPx, int rgb) {
        g.setColor(new Color(rgb));
        g.setStroke(new BasicStroke((float) widthPx, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.draw(s);
    }

    /** The lit face. It runs half a pixel under the bezel so no seam can show between them. */
    Shape face(double w, double h, double bezelDp, double radiusDp) {
        double b = Math.max(1, Math.round(u(bezelDp)));
        return rr(b - 0.5, b - 0.5, w - 2 * b + 1, h - 2 * b + 1, u(radiusDp) - b + 0.5);
    }

    void bezel(double w, double h, double bezelDp, double radiusDp) {
        double b = Math.max(1, Math.round(u(bezelDp)));
        double r = u(radiusDp);
        Path2D ring = new Path2D.Double(Path2D.WIND_EVEN_ODD);
        ring.append(rr(0, 0, w, h, r), false);
        ring.append(rr(b, b, w - 2 * b, h - 2 * b, r - b), false);
        g.setColor(ink.bezel());
        g.fill(ring);
    }

    Shape inner(double w, double h, double bezelDp, double radiusDp) {
        double b = Math.max(1, Math.round(u(bezelDp)));
        return rr(b, b, w - 2 * b, h - 2 * b, u(radiusDp) - b);
    }

    // ---- MTR parts ----

    /** Platform mark: a circle for one character, a capsule for anything longer. Text is never cut. */
    float platform(String name, float x, float cy, float hPx, int rgb, int ringRgb) {
        HudType.Line l = badgeText(name, hPx);
        float w = platformWidth(name, hPx);
        Shape s = rr(x, cy - hPx / 2, w, hPx, hPx / 2);
        rim(s);
        fill(s, rgb);
        if (ringRgb >= 0) {
            double t = Math.max(1.5, hPx * 0.085);
            stroke(rr(x + t / 2, cy - hPx / 2 + t / 2, w - t, hPx - t, (hPx - t) / 2), t, ringRgb);
        }
        plainMid(l, x + w / 2, cy + HudType.capHeight(l.px) / 2, HudInk.on(rgb));
        return w;
    }

    static HudType.Line badgeText(String name, float hPx) {
        int n = name.length();
        float px = hPx * (n <= 1 ? 0.70f : n <= 3 ? 0.60f : 0.57f);
        HudType.Line l = HudType.line(name, px);
        float cap = hPx * 3.6f;
        return l.width <= cap ? l : HudType.fit(name, px, px, 0.72f, cap);
    }

    static float platformWidth(String name, float hPx) {
        float w = badgeText(name, hPx).width;
        return Math.round(name.length() <= 1 ? hPx : Math.max(hPx * 1.3f, w + hPx * 0.72f));
    }

    static HudType.Line badgeCode(List<String> forms, float hPx, float maxW) {
        return HudType.fitForms(forms, hPx * 0.62f, hPx * 0.44f, 0.84f, maxW - hPx * 0.5f);
    }

    static float badgeWidth(List<String> forms, float hPx, float maxW) {
        return Math.round(Math.max(hPx * 1.12f, badgeCode(forms, hPx, maxW).width + hPx * 0.5f));
    }

    /** Line badge: rounded box in the line colour. */
    float badge(List<String> forms, float x, float y, float hPx, float maxW, int rgb) {
        HudType.Line l = badgeCode(forms, hPx, maxW);
        float w = badgeWidth(forms, hPx, maxW);
        Shape s = rr(x, y, w, hPx, u(5));
        mark(s, rgb);
        if (HudInk.needsEdge(rgb)) {
            stroke(rr(x + 0.5, y + 0.5, w - 1, hPx - 1, u(5)), 1, HudInk.edge(rgb));
        }
        plainMid(l, x + w / 2, y + (hPx + HudType.capHeight(l.px)) / 2, HudInk.on(rgb));
        return w;
    }

    static float chipWidth(LineCode.Chip c, float hPx, float maxW) {
        if (c.mark() != LineCode.Mark.TEXT) {
            return Math.round(hPx * 1.3f);
        }
        return Math.round(Math.max(hPx * 1.24f, chipText(c, hPx, maxW).width + hPx * 0.62f));
    }

    private static HudType.Line chipText(LineCode.Chip c, float hPx, float maxW) {
        return HudType.fitForms(c.forms(), hPx * 0.74f, hPx * 0.72f, 0.82f, maxW - hPx * 0.62f);
    }

    float chip(LineCode.Chip c, float x, float y, float hPx, float maxW, boolean dim) {
        int rgb = dim ? HudInk.mix(c.rgb(), 0xC4CCD6, 0.62f) : c.rgb();
        float w = chipWidth(c, hPx, maxW);
        Shape s = rr(x, y, w, hPx, hPx * 0.24);
        mark(s, rgb);
        if (HudInk.needsEdge(rgb)) {
            stroke(rr(x + 0.5, y + 0.5, w - 1, hPx - 1, hPx * 0.24), 1, HudInk.edge(rgb));
        }
        int on = HudInk.on(rgb);
        if (c.mark() == LineCode.Mark.TEXT) {
            HudType.Line l = chipText(c, hPx, maxW);
            plainMid(l, x + w / 2, y + (hPx + HudType.capHeight(l.px)) / 2, on);
        } else {
            double s1 = hPx * 0.86;
            Icons.paint(g, c.mark(), x + (w - s1) / 2, y + (hPx - s1) / 2, s1, on);
        }
        return w;
    }

    /** White disc with a solid arrow; it always sits at the end of the pill the doors open towards. */
    void arrowDisc(double cx, double cy, double r, boolean left, int rgb) {
        fill(disc(cx, cy, r), 0xFFFFFF);
        double d = left ? -1 : 1;
        double a = r * 0.60;
        Path2D t = new Path2D.Double();
        t.moveTo(cx - d * a * 0.62, cy - a);
        t.lineTo(cx + d * a * 0.98, cy);
        t.lineTo(cx - d * a * 0.62, cy + a);
        t.closePath();
        fill(t, rgb);
        stroke(t, r * 0.14, rgb);
    }
}
