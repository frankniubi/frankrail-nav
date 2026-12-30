package ai.frankrail.nav.client.hud;

import java.util.Locale;

/** Passenger wording. Both languages are always on screen together, so they live here as pairs, not in lang files. */
public final class HudCopy {

    public record Pair(String zh, String en) {}

    public static final Pair NEXT = new Pair("下一站", "Next stop");
    public static final Pair ARRIVING = new Pair("即将到站", "Arriving");
    public static final Pair STOPPED = new Pair("停站中", "At station");
    public static final Pair DOORS_LEFT = new Pair("左侧开门", "Doors on left");
    public static final Pair DOORS_RIGHT = new Pair("右侧开门", "Doors on right");
    public static final Pair DOORS_BOTH = new Pair("两侧开门", "Doors both sides");
    public static final Pair DOORS_OPEN = new Pair("车门已开", "Doors open");
    public static final Pair LOOP = new Pair("环线", "Loop");
    public static final Pair SPEED = new Pair("时速", "Speed");
    public static final Pair CAR = new Pair("车厢", "Car");
    public static final Pair HEIGHT = new Pair("高度", "Height");
    public static final Pair TO_GO = new Pair("剩余", "To go");
    public static final Pair TIME = new Pair("约", "About");
    public static final Pair GATE = new Pair("登机口", "Gate");
    public static final Pair CHANGE = new Pair("换乘", "Change");
    public static final Pair GET_OFF = new Pair("下车", "Get off");
    public static final Pair NEXT_TRAIN = new Pair("下班车", "Next train");
    public static final Pair SAME_LEVEL = new Pair("同层", "Same level");
    public static final Pair GO_DOWN = new Pair("下楼", "Down");
    public static final Pair GO_UP = new Pair("上楼", "Up");

    private HudCopy() {}

    public static Pair to(String zh, String en) {
        return new Pair("往 " + zh, en.isEmpty() ? "" : "To " + en);
    }

    public static String distance(double m) {
        if (m < 0 || Double.isNaN(m)) return "";
        if (m < 1000) return Math.max(10, Math.round(m / 10) * 10) + " m";
        return String.format(Locale.ROOT, m < 10_000 ? "%.1f km" : "%.0f km", m / 1000);
    }

    public static String time(int s) {
        if (s <= 0) return "";
        if (s < 60) return s + " s";
        int five = Math.round(s / 5f) * 5;
        if (five < 600) return five / 60 + " min" + (five % 60 == 0 ? "" : " " + five % 60 + " s");
        return Math.round(s / 60f) + " min";
    }
}
