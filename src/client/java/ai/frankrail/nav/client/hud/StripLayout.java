package ai.frankrail.nav.client.hud;

import java.util.ArrayList;
import java.util.List;

/**
 * Where the panels go and how much fits, worked out in device pixels and only then snapped to whole GUI units.
 *
 * <p>Two rules make overlaps impossible instead of unlikely: every station owns one column, and a label is fitted to
 * its column before anything is drawn. Nothing is ever nudged sideways afterwards.
 */
public final class StripLayout {

    /** Design units between neighbouring stations. */
    public static final float PITCH = 150;
    public static final float PITCH_MIN = 132;
    public static final float SIDE = 10;
    public static final int MAX_STOPS = 6;
    public static final int MIN_STOPS = 3;

    /** VoxelMap draws a 64-unit map 5 units off the edge, in its own scale. */
    private static final int MINIMAP_REACH = 69;

    private StripLayout() {}

    /**
     * @param minimapReachPx pixels the minimap reaches in from the right edge, 0 when it is hidden or elsewhere
     */
    public record Viewport(int fbW, int fbH, int guiScale, int minimapReachPx) {
        public int guiW() {
            return (fbW + guiScale - 1) / guiScale;
        }

        public int guiH() {
            return (fbH + guiScale - 1) / guiScale;
        }
    }

    /** A panel in GUI units; {@code scale} times that is its exact pixel size. */
    public record Frame(int x, int y, int w, int h, int scale, float k, int stops) {
        public int pxW() {
            return w * scale;
        }

        public int pxH() {
            return h * scale;
        }

        public Frame withHeightPx(float px) {
            return new Frame(x, y, w, (int) Math.ceil(px / scale), scale, k, stops);
        }

        public Frame at(int nx, int ny) {
            return new Frame(nx, ny, w, h, scale, k, stops);
        }
    }

    /** Pixels per design unit. Type is sized for the eye, so it grows slower than the GUI scale does. */
    public static float unit(int guiScale) {
        return guiScale <= 2 ? 1f : 1f + 0.2f * (guiScale - 2);
    }

    /** VoxelMap ignores the GUI scale: it uses the largest scale that keeps 320x240, plus the player's size step. */
    public static int minimapReach(int fbW, int fbH, int sizeModifier) {
        int s = 1;
        while (fbW / (s + 1) >= 320 && fbH / (s + 1) >= 240) {
            s++;
        }
        return MINIMAP_REACH * Math.max(1, s + sizeModifier);
    }

    /** Maximum pixel width for the centred top panel that still clears VoxelMap on both sides. */
    public static int topMaxWidthPx(Viewport v) {
        return Math.max(1, v.fbW - 2 * (v.minimapReachPx > 0 ? v.minimapReachPx + 16 : 8));
    }

    /** Top panel: centred, clear of the minimap on both sides so it stays centred. Height is filled in later. */
    public static Frame top(Viewport v, int routeStops, int y) {
        int free = topMaxWidthPx(v);
        float k = unit(v.guiScale);
        int stops = Math.max(MIN_STOPS, Math.min(MAX_STOPS, routeStops));
        while (stops > MIN_STOPS && (stops * PITCH_MIN + 2 * SIDE) * k > free) {
            stops--;
        }
        float want = Math.max(4.2f, stops) * PITCH + 2 * SIDE;
        return topWithWidthPx(v, stops, y, want * k);
    }

    /** Centred top panel expanded up to {@link #topMaxWidthPx(Viewport)} to accommodate wide interchange stations. */
    public static Frame topWithWidthPx(Viewport v, int stops, int y, float wantWidthPx) {
        int free = topMaxWidthPx(v);
        float k = unit(v.guiScale);
        int wPx = Math.round(Math.min(free, Math.max(1f, wantWidthPx)));
        int w = Math.max(1, wPx / v.guiScale);
        // Same parity as the window keeps the panel exactly centred.
        w -= (v.guiW() - w) & 1;
        return new Frame((v.guiW() - w) / 2, y, w, 0, v.guiScale, k, stops);
    }

    /** Where the corner card may go: its left edge and width, its bottom edge, and how tall it may be, in GUI units. */
    public record Slot(int x, int w, int bottom, int room) {
        public Frame frame(float heightPx, int scale, float k) {
            int h = (int) Math.ceil(heightPx / scale);
            return new Frame(x, bottom - h, w, h, scale, k, 0);
        }
    }

    /**
     * Corner card: right of the hotbar when that leaves enough room, otherwise above it. It clears MTR's speedometer
     * (112 units from the right and bottom edges) while the player holds a driver key, and never reaches the minimap.
     */
    public static Slot corner(Viewport v, boolean driving) {
        float k = unit(v.guiScale());
        int right = v.guiW() - (driving ? 116 : 6);
        int hotbarRight = v.guiW() / 2 + 91 + 29;
        int want = Math.round(380 * k / v.guiScale());
        int min = Math.round(336 * k / v.guiScale());
        int beside = right - hotbarRight - 4;
        int w = beside >= min ? Math.min(want, beside) : Math.min(want, right - 6);
        int bottom = beside >= min ? v.guiH() - 6 : v.guiH() - 44;
        int ceiling = (int) Math.ceil(v.minimapReachPx() / (double) v.guiScale()) + 4;
        return new Slot(right - w, w, bottom, bottom - ceiling);
    }

    /** First visible stop: one passed stop for context when there is room for it, the focus, then upcoming stops. */
    public static int windowStart(int total, int focus, int target, int shown) {
        if (total <= shown) {
            return 0;
        }
        int start = Math.max(0, focus - (shown >= 4 ? 1 : 0));
        if (target > focus && target >= start + shown && target - shown + 1 <= focus) {
            start = target - shown + 1;
        }
        return Math.max(0, Math.min(start, total - shown));
    }

    /** Station name in both languages, already fitted to one column. */
    public record Label(HudType.Line zh, List<HudType.Line> en) {
        public float width() {
            float w = zh.width;
            for (HudType.Line l : en) {
                w = Math.max(w, l.width);
            }
            return w;
        }
    }

    /**
     * English stays on one line while it still fits at {@code floorPx} with light condensing. Only then does it wrap,
     * so a longer name never makes the next station's label taller than the others.
     */
    public static Label label(String zh, String en, float zhPx, float enPx, float floorPx, float minEnPx, float maxW, int maxEnLines) {
        HudType.Line z = HudType.fit(zh, zhPx, zhPx * 0.74f, 0.84f, maxW);
        List<HudType.Line> out = new ArrayList<>(2);
        if (en != null && !en.isBlank() && !en.equalsIgnoreCase(zh)) {
            int cut = maxEnLines < 2 || HudType.line(en, floorPx).width * 0.92f <= maxW ? -1 : bestBreak(en, floorPx);
            if (cut < 0) {
                out.add(HudType.fit(en, enPx, maxEnLines < 2 ? minEnPx : Math.min(floorPx, enPx), 0.84f, maxW));
            } else {
                out.add(HudType.fit(en.substring(0, cut).strip(), floorPx, minEnPx, 0.84f, maxW));
                out.add(HudType.fit(en.substring(cut).strip(), floorPx, minEnPx, 0.84f, maxW));
            }
        }
        return new Label(z, out);
    }

    /** Break after a space, middle dot or hyphen, wherever the longer half comes out shortest. */
    private static int bestBreak(String s, float px) {
        int best = -1;
        float bestW = Float.MAX_VALUE;
        for (int i = 1; i < s.length() - 1; i++) {
            char c = s.charAt(i);
            if (c == ' ' || c == '·' || c == '-') {
                float w = Math.max(HudType.line(s.substring(0, i + 1).strip(), px).width,
                        HudType.line(s.substring(i + 1).strip(), px).width);
                if (w < bestW) {
                    bestW = w;
                    best = i + 1;
                }
            }
        }
        return best;
    }
}
