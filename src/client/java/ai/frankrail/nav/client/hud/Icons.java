package ai.frankrail.nav.client.hud;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Shape;
import java.awt.geom.AffineTransform;
import java.awt.geom.Area;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Path2D;
import java.awt.geom.Rectangle2D;
import java.awt.geom.RoundRectangle2D;

/** Vector pictograms on a 24-unit grid. Neither bundled face carries transport glyphs, so nothing here is text. */
final class Icons {

    private Icons() {}

    static void paint(Graphics2D g, LineCode.Mark m, double x, double y, double size, int rgb) {
        Shape s = switch (m) {
            case RAIL -> train();
            case AIR -> plane();
            case BUS -> bus();
            case TEXT -> new Path2D.Double();
        };
        g.setColor(new Color(rgb));
        g.fill(at(s, x, y, size));
    }

    static Shape at(Shape s, double x, double y, double size) {
        AffineTransform t = AffineTransform.getTranslateInstance(x, y);
        t.scale(size / 24, size / 24);
        return t.createTransformedShape(s);
    }

    private static Area rr(double x, double y, double w, double h, double r) {
        return new Area(new RoundRectangle2D.Double(x, y, w, h, r * 2, r * 2));
    }

    private static Area dot(double cx, double cy, double r) {
        return new Area(new Ellipse2D.Double(cx - r, cy - r, r * 2, r * 2));
    }

    static Shape train() {
        Area a = rr(4.5, 2.5, 15, 16, 4.5);
        a.subtract(rr(7, 6, 10, 5.4, 1.2));
        a.subtract(dot(8.6, 14.8, 1.35));
        a.subtract(dot(15.4, 14.8, 1.35));
        a.add(new Area(new BasicStroke(1.9f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                .createStrokedShape(line(8, 18.5, 6, 21.6))));
        a.add(new Area(new BasicStroke(1.9f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                .createStrokedShape(line(16, 18.5, 18, 21.6))));
        return a;
    }

    static Shape bus() {
        Area a = rr(3.5, 3, 17, 16, 3.2);
        a.subtract(rr(6, 6, 12, 6.2, 1));
        a.subtract(dot(7.8, 15.6, 1.35));
        a.subtract(dot(16.2, 15.6, 1.35));
        a.add(rr(5.2, 18, 3.6, 3.6, 1));
        a.add(rr(15.2, 18, 3.6, 3.6, 1));
        return a;
    }

    /** Points up. */
    static Shape plane() {
        Path2D p = new Path2D.Double();
        p.moveTo(12, 1.6);
        p.curveTo(13.3, 1.6, 14, 3.4, 14, 5.2);
        p.lineTo(14, 9.2);
        p.lineTo(22.2, 14.4);
        p.lineTo(22.2, 16.8);
        p.lineTo(14, 14.3);
        p.lineTo(13.6, 19);
        p.lineTo(16.4, 21);
        p.lineTo(16.4, 22.6);
        p.lineTo(12, 21.5);
        p.lineTo(7.6, 22.6);
        p.lineTo(7.6, 21);
        p.lineTo(10.4, 19);
        p.lineTo(10, 14.3);
        p.lineTo(1.8, 16.8);
        p.lineTo(1.8, 14.4);
        p.lineTo(10, 9.2);
        p.lineTo(10, 5.2);
        p.curveTo(10, 3.4, 10.7, 1.6, 12, 1.6);
        p.closePath();
        return p;
    }

    static Shape ferry() {
        Path2D hull = new Path2D.Double();
        hull.moveTo(1.5, 13);
        hull.lineTo(22.5, 13);
        hull.lineTo(19.4, 19);
        hull.lineTo(4.6, 19);
        hull.closePath();
        Area a = new Area(hull);
        a.add(rr(5, 8.4, 14, 3.4, 0.8));
        a.add(rr(8, 4.2, 8, 3.2, 0.8));
        a.add(new Area(new Rectangle2D.Double(11, 1.6, 2, 2.8)));
        return a;
    }

    /** Cabin hanging from its grip at the top of the box. */
    static Shape gondola() {
        Area a = rr(3, 8.5, 18, 13, 3.4);
        a.subtract(rr(5.4, 11, 5.8, 5.6, 1));
        a.subtract(rr(12.8, 11, 5.8, 5.6, 1));
        a.add(rr(11, 2, 2, 7, 0.6));
        a.add(rr(7.5, 0.8, 9, 2.4, 1.2));
        return a;
    }

    private static Shape line(double x0, double y0, double x1, double y1) {
        Path2D p = new Path2D.Double();
        p.moveTo(x0, y0);
        p.lineTo(x1, y1);
        return p;
    }

    // ---- lamp matrix digits ----

    private static final int[][] DIGITS = {
            {14, 17, 19, 21, 25, 17, 14}, {4, 12, 4, 4, 4, 4, 14}, {14, 17, 1, 2, 4, 8, 31}, {31, 2, 4, 2, 1, 17, 14},
            {2, 6, 10, 18, 31, 2, 2}, {31, 16, 30, 1, 1, 17, 14}, {6, 8, 16, 30, 17, 17, 14}, {31, 1, 2, 4, 8, 8, 8},
            {14, 17, 17, 14, 17, 17, 14}, {14, 17, 17, 15, 1, 2, 12}};

    /** Width of {@code n} lamp digits at the given lamp pitch. */
    static double digitsWidth(int n, double pitch) {
        return n * 6 * pitch - pitch;
    }

    static void digits(Graphics2D g, String s, double x, double y, double pitch, int rgb) {
        g.setColor(new Color(rgb));
        double d = pitch * 0.86;
        for (int i = 0; i < s.length(); i++) {
            int v = s.charAt(i) - '0';
            if (v < 0 || v > 9) {
                continue;
            }
            for (int row = 0; row < 7; row++) {
                for (int col = 0; col < 5; col++) {
                    if ((DIGITS[v][row] >> (4 - col) & 1) != 0) {
                        g.fill(new Ellipse2D.Double(x + (i * 6 + col) * pitch, y + row * pitch, d, d));
                    }
                }
            }
        }
    }
}
