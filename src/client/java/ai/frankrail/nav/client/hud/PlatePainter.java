package ai.frankrail.nav.client.hud;

import ai.frankrail.nav.client.hud.HudCopy.Pair;
import ai.frankrail.nav.client.hud.StripLayout.Frame;
import ai.frankrail.nav.client.hud.StripLayout.Viewport;

import java.awt.Shape;
import java.awt.geom.Area;
import java.awt.geom.Path2D;
import java.util.List;

/**
 * Station signs for players on foot: the sign floating over the platform, the pointer when it is off screen, and the
 * card at the top of the screen. White on hanging-sign black, like the signs overhead in the stations themselves.
 */
public final class PlatePainter {

    public record Info(String platform, String lineZh, String lineEn, String termZh, String termEn, int rgb,
                       double dy, double distance, int nextTrainSec) {}

    /** Same threshold the guidance model uses for "same level". */
    private static final double LEVEL = 3.5;
    private static final int WHITE = 0xFFFFFF;
    private static final int SOFT = 0xC6CED8;

    private final boolean zhFirst;
    private final HudInk ink;
    private final Info i;
    private Pen p;

    private PlatePainter(Info i, boolean zhFirst, HudInk ink) {
        this.i = i;
        this.zhFirst = zhFirst;
        this.ink = ink;
    }

    /** Distances step 1 m close by and 5 m further out, so the sign is only repainted when a reader could notice. */
    public static int stepDistance(double m) {
        return m < 20 ? (int) Math.round(m) : (int) (Math.round(m / 5) * 5);
    }

    // ---- sign over the platform ----

    public static HudScene sign(int guiScale, Info info, boolean zhFirst, HudInk ink) {
        return new PlatePainter(info, zhFirst, ink).floating(guiScale);
    }

    private HudScene floating(int guiScale) {
        float k = StripLayout.unit(guiScale);
        Pen m = measure(k);
        float ph = m.u(38);
        float lh = m.u(28);
        Pair to = HudCopy.to(i.termZh, i.termEn);
        float termW = Math.min(m.u(210), stackWidth(m, to));
        Pair lvl = level();
        String far = stepDistance(i.distance) + " m";
        float farW = m.line(far, 20).width;
        boolean climb = Math.abs(i.dy) >= LEVEL;
        float lvlW = (climb ? m.u(24) : 0) + stackWidth(m, lvl);
        String wait = HudCopy.time(i.nextTrainSec);
        float waitW = wait.isEmpty() ? 0 : Math.max(m.line(HudCopy.NEXT_TRAIN.zh() + " " + HudCopy.NEXT_TRAIN.en(), 13).width + m.u(2), m.line(wait, 18).width);

        String plat = plat();
        float pw = Pen.platformWidth(plat, ph);
        List<String> code = LineCode.forms(i.lineZh, i.lineEn, zhFirst);
        float bw = Pen.badgeWidth(code, lh, m.u(100));
        float w = m.u(12) + pw + m.u(12) + bw + m.u(9) + termW + m.u(16) + m.u(15) + lvlW + m.u(12) + farW + m.u(15);
        if (waitW > 0) {
            w += m.u(30) + waitW;
        }
        int wPx = snap(w, guiScale);
        int bodyH = Math.round(m.u(58));
        int hPx = snap(bodyH + m.u(9), guiScale);
        HudScene s = new HudScene(wPx, hPx);
        p = new Pen(s.still, k, ink, HudInk.SIGN);

        Area plate = new Area(Pen.rr(0, 0, wPx, bodyH, p.u(7)));
        Path2D tip = new Path2D.Double();
        tip.moveTo(wPx / 2.0 - p.u(10), bodyH - 1);
        tip.lineTo(wPx / 2.0 + p.u(10), bodyH - 1);
        tip.lineTo(wPx / 2.0, bodyH + p.u(8));
        tip.closePath();
        p.fill(plate, ink.face(HudInk.SIGN));
        band(wPx, bodyH, 7);
        p.fill(tip, i.rgb);

        float cy = Math.round((bodyH - p.u(4)) / 2f);
        float x = p.u(12);
        x += p.platform(plat, x, cy, ph, i.rgb, WHITE) + p.u(12);
        x += p.badge(code, x, cy - lh / 2, lh, p.u(100), i.rgb) + p.u(9);
        x += stack(to, x, cy, termW, WHITE) + p.u(16);
        x = Math.max(x, p.u(12) + pw + p.u(12) + bw + p.u(9) + termW + p.u(16));
        rule(x, cy);
        x += p.u(15);
        if (climb) {
            arrow(x + p.u(8), cy, p.u(19));
            x += p.u(24);
        }
        x += stack(lvl, x, cy, p.u(120), WHITE) + p.u(12);
        HudType.Line d = p.line(far, 20);
        p.text(d, x, cy + HudType.capHeight(d.px) / 2, WHITE);
        x += d.width + p.u(15);
        if (waitW > 0) {
            rule(x, cy);
            x += p.u(15);
            waiting(x, cy, wait);
        }
        return s;
    }

    // ---- pointer at the screen edge ----

    /** @param heading direction to turn, in radians, 0 = right, clockwise */
    public static HudScene pointer(int guiScale, Info info, double heading, boolean zhFirst, HudInk ink) {
        return new PlatePainter(info, zhFirst, ink).edge(guiScale, heading);
    }

    private HudScene edge(int guiScale, double heading) {
        float k = StripLayout.unit(guiScale);
        Pen m = measure(k);
        float ph = m.u(28);
        String far = stepDistance(i.distance) + " m";
        float w = m.u(12) + m.u(20) + m.u(9) + Pen.platformWidth(plat(), ph) + m.u(10) + m.line(far, 18).width + m.u(14);
        int wPx = snap(w, guiScale);
        int hPx = snap(m.u(44), guiScale);
        HudScene s = new HudScene(wPx, hPx);
        p = new Pen(s.still, k, ink, HudInk.SIGN);
        p.fill(Pen.rr(0, 0, wPx, hPx, p.u(7)), ink.face(HudInk.SIGN));
        band(wPx, hPx, 7);
        float cy = Math.round((hPx - p.u(4)) / 2f);
        float x = p.u(12);
        Shape a = way(x + p.u(10), cy, p.u(20), heading);
        p.mark(a, WHITE);
        x += p.u(29);
        x += p.platform(plat(), x, cy, ph, i.rgb, WHITE) + p.u(10);
        HudType.Line d = p.line(far, 18);
        p.text(d, x, cy + HudType.capHeight(d.px) / 2, WHITE);
        return s;
    }

    // ---- card at the top of the screen ----

    public enum Step { GO, CHANGE, WAIT }

    public record Placed(Frame frame, HudScene scene) {}

    /** {@code tripSec} and {@code tripM} describe what is left of the whole journey. */
    public static Placed card(Viewport v, int y, Info info, Step step, int tripSec, double tripM, boolean zhFirst, HudInk ink) {
        return new PlatePainter(info, zhFirst, ink).guidance(v, y, step, tripSec, tripM);
    }

    private Placed guidance(Viewport v, int y, Step step, int tripSec, double tripM) {
        float k = StripLayout.unit(v.guiScale());
        Pen m = measure(k);
        String plat = plat();
        Pair title = switch (step) {
            case GO -> new Pair("前往 " + plat + " 号月台", "Go to Platform " + plat);
            case CHANGE -> new Pair("换乘 · 前往 " + plat + " 号月台", "Change · go to Platform " + plat);
            case WAIT -> new Pair("在 " + plat + " 号月台候车", "Wait on Platform " + plat);
        };
        Pair to = HudCopy.to(i.termZh, i.termEn);
        List<String> code = LineCode.forms(i.lineZh, i.lineEn, zhFirst);
        float ph = m.u(44);
        float lh = m.u(30);
        float titleW = Math.max(m.line(title.zh(), 22).width, m.line(title.en(), 16).width);
        float termW = stackWidth(m, to);
        String trip = HudCopy.time(tripSec);
        String tripD = HudCopy.distance(tripM);
        String total = trip.isEmpty() ? tripD : trip + " · " + tripD;
        float totalW = Math.max(m.line(total, 18).width, m.line(HudCopy.TO_GO.zh() + " " + HudCopy.TO_GO.en(), 14).width);
        float want = m.u(14) + Pen.platformWidth(plat, ph) + m.u(14) + titleW + m.u(24) + Pen.badgeWidth(code, lh, m.u(100)) + m.u(10) + termW + m.u(28) + totalW + m.u(16);
        int free = v.fbW() - 2 * (v.minimapReachPx() > 0 ? v.minimapReachPx() + 16 : 8);
        int w = Math.round(Math.min(free, Math.max(want, m.u(560)))) / v.guiScale();
        w -= (v.guiW() - w) & 1;
        int h = (int) Math.ceil(m.u(114) / v.guiScale());
        Frame f = new Frame((v.guiW() - w) / 2, y, w, h, v.guiScale(), k, 0);
        HudScene s = new HudScene(f.pxW(), f.pxH());
        s.frame = f;
        p = new Pen(s.still, k, ink, HudInk.SIGN);

        p.fill(Pen.rr(0, 0, f.pxW(), f.pxH(), p.u(8)), ink.face(HudInk.SIGN));
        Area low = new Area(Pen.rr(0, 0, f.pxW(), f.pxH(), p.u(8)));
        low.intersect(new Area(Pen.rr(0, p.u(66), f.pxW(), f.pxH(), 0)));
        p.fill(low, HudInk.rgba(0x2A313B, ink.face));
        Area band = new Area(Pen.rr(0, p.u(63), f.pxW(), p.u(4), 0));
        p.fill(band, i.rgb);

        float cy = p.u(32);
        float x = p.u(14);
        x += p.platform(plat, x, cy, ph, i.rgb, WHITE) + p.u(14);
        float right = f.pxW() - p.u(16);
        HudType.Line tv = p.line(total, 18);
        HudType.Line tc = p.line(HudCopy.TO_GO.zh() + " " + HudCopy.TO_GO.en(), 14);
        p.textEnd(tc, right, cy - p.u(5), SOFT);
        p.textEnd(tv, right, cy + p.u(16), WHITE);
        float limit = right - Math.max(tv.width, tc.width) - p.u(24);

        float bw = Pen.badgeWidth(code, lh, p.u(100));
        float termRoom = Math.min(termW, Math.max(p.u(90), limit - x - p.u(24) - bw - p.u(10) - titleW));
        float titleRoom = limit - x - p.u(24) - bw - p.u(10) - termRoom;
        HudType.Line z = p.fit(title.zh(), zhFirst ? 22 : 20, 16, titleRoom);
        HudType.Line e = p.fit(title.en(), zhFirst ? 16 : 18, 13, titleRoom);
        p.text(z, x, cy - p.u(3), WHITE);
        p.text(e, x, cy + p.u(18), SOFT);
        x += Math.max(z.width, e.width) + p.u(24);
        x += p.badge(code, x, cy - lh / 2, lh, p.u(100), i.rgb) + p.u(10);
        stack(to, x, cy, termRoom, WHITE);

        float ly = p.u(90.5);
        x = p.u(16);
        if (Math.abs(i.dy) >= LEVEL) {
            arrow(x + p.u(9), ly, p.u(20));
            x += p.u(28);
        }
        x += stack(level(), x, ly, p.u(130), WHITE) + p.u(16);
        rule(x, ly);
        x += p.u(16);
        int m0 = stepDistance(i.distance);
        stack(new Pair("距月台 " + m0 + " m", m0 + " m to platform"), x, ly, p.u(170), WHITE);
        String wait = HudCopy.time(i.nextTrainSec);
        if (!wait.isEmpty()) {
            HudType.Line wv = p.line(wait, 20);
            p.textEnd(wv, right, ly + HudType.capHeight(wv.px) / 2, WHITE);
            float ww = stackWidth(p, HudCopy.NEXT_TRAIN);
            stack(HudCopy.NEXT_TRAIN, right - wv.width - p.u(12) - ww, ly, ww + 1, WHITE);
        }
        return new Placed(f, s);
    }

    // ---- parts ----

    private String plat() {
        return i.platform == null || i.platform.isBlank() || "#".equals(i.platform) ? "–" : i.platform.trim();
    }

    private Pair level() {
        if (Math.abs(i.dy) < LEVEL) {
            return HudCopy.SAME_LEVEL;
        }
        long m = Math.round(Math.abs(i.dy));
        return i.dy < 0 ? new Pair(HudCopy.GO_DOWN.zh() + " " + m + " m", HudCopy.GO_DOWN.en() + " " + m + " m")
                : new Pair(HudCopy.GO_UP.zh() + " " + m + " m", HudCopy.GO_UP.en() + " " + m + " m");
    }

    /** Only drawn for a real change of level: on one level we know the distance, not which way to walk. */
    private void arrow(float cx, float cy, float size) {
        p.mark(way(cx, cy, size, i.dy < 0 ? Math.PI / 2 : -Math.PI / 2), WHITE);
    }

    /** Sign arrow: straight shaft, open barbed head. */
    private static Shape way(double cx, double cy, double size, double heading) {
        double u = size / 20;
        Path2D a = new Path2D.Double();
        a.moveTo(-10 * u, -2 * u);
        a.lineTo(2.6 * u, -2 * u);
        a.lineTo(-2.4 * u, -7 * u);
        a.lineTo(1.8 * u, -8.6 * u);
        a.lineTo(10 * u, 0);
        a.lineTo(1.8 * u, 8.6 * u);
        a.lineTo(-2.4 * u, 7 * u);
        a.lineTo(2.6 * u, 2 * u);
        a.lineTo(-10 * u, 2 * u);
        a.closePath();
        var t = java.awt.geom.AffineTransform.getTranslateInstance(cx, cy);
        t.rotate(heading);
        return t.createTransformedShape(a);
    }

    private void waiting(float x, float cy, String wait) {
        HudType.Line cz = p.line(HudCopy.NEXT_TRAIN.zh() + " " + HudCopy.NEXT_TRAIN.en(), 13);
        HudType.Line v = p.line(wait, 18);
        p.text(cz, x, cy - p.u(5), SOFT);
        p.text(v, x, cy + p.u(16), WHITE);
    }

    /** Line colour along the foot of the sign. */
    private void band(int w, int h, double r) {
        Area a = new Area(Pen.rr(0, 0, w, h, p.u(r)));
        a.intersect(new Area(Pen.rr(0, h - p.u(4), w, p.u(4), 0)));
        p.fill(a, i.rgb);
    }

    private void rule(float x, float cy) {
        p.fill(Pen.rr(x, cy - p.u(15), Math.max(1, p.u(1)), p.u(30), 0), HudInk.rgba(WHITE, 0.30f));
    }

    private float stack(Pair t, float x, float cy, float maxW, int rgb) {
        HudType.Line z = p.fit(t.zh(), zhFirst ? 18 : 17, 13, maxW);
        HudType.Line e = p.fit(t.en(), zhFirst ? 14 : 15, 13, maxW);
        p.text(z, x, cy - p.u(3), rgb);
        p.text(e, x, cy + p.u(15), SOFT);
        return Math.max(z.width, e.width);
    }

    private float stackWidth(Pen m, Pair t) {
        return Math.max(m.line(t.zh(), zhFirst ? 18 : 17).width, m.line(t.en(), zhFirst ? 14 : 15).width);
    }

    private Pen measure(float k) {
        return new Pen(new java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_ARGB), k, ink, HudInk.SIGN);
    }

    /** Rounds up to a whole number of GUI units. */
    private static int snap(float px, int guiScale) {
        return (int) Math.ceil(px / guiScale) * guiScale;
    }
}
