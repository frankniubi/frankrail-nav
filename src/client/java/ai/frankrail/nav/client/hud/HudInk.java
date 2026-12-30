package ai.frankrail.nav.client.hud;

import java.awt.Color;

/** Colours, contrast rules and the transparency curve shared by every HUD surface. */
public final class HudInk {

    public static final int INK = 0x101A28;
    public static final int INK_SOFT = 0x3D4B5C;
    public static final int INK_PASSED = 0x515E6E;
    public static final int BEZEL = 0x0B1017;
    public static final int LCD_TOP = 0xFAFCFE;
    public static final int LCD_BOTTOM = 0xE8EEF5;
    /** Lamp yellow of the stations still to come. */
    public static final int LIT = 0xFFE000;
    public static final int PASSED_BAR = 0xB3BDC9;
    public static final int PASSED_RING = 0x8D9AAA;
    public static final int DOOR_GREEN = 0x00803B;
    public static final int GUIDE_AMBER = 0xF5A800;
    public static final int GUIDE_PALE = 0xFFEFC2;
    /** Hanging-sign black used on foot, inside stations. */
    public static final int SIGN = 0x15191F;

    public static final int MAX_TRANSPARENCY = 80;
    public static final int DEFAULT_TRANSPARENCY = 15;

    /** 0 = solid, 80 = most see-through. */
    public final int transparency;
    /** Opacity of the panel face only; text, bars and lamps never fade. */
    public final float face;
    /** 0..1 strength of the outline that stands in for the panel behind each glyph once the face gets thin. */
    public final float halo;

    public HudInk(int transparencyPct) {
        transparency = Math.max(0, Math.min(MAX_TRANSPARENCY, transparencyPct));
        face = 1f - transparency / 100f;
        float t = Math.max(0f, Math.min(1f, (transparency - 12) / 33f));
        float h = t * t * (3 - 2 * t);
        // Below this it cannot be seen, and stroking every glyph would double the cost of a repaint.
        halo = h < 0.05f ? 0 : h;
    }

    public Color face(int rgb) {
        return rgba(rgb, face);
    }

    /** The bezel fades half as fast, so the panel keeps its shape. */
    public Color bezel() {
        return rgba(BEZEL, 1f - transparency / 100f * 0.55f);
    }

    /** Grey "passed" ink darkens as its backing disappears. */
    public int passedInk() {
        return mix(INK_PASSED, 0x2E3947, Math.min(1, transparency / 60f));
    }

    public static Color rgba(int rgb, float a) {
        return new Color(rgb >> 16 & 255, rgb >> 8 & 255, rgb & 255, Math.round(255 * Math.max(0, Math.min(1, a))));
    }

    public static int mix(int a, int b, float t) {
        int r = Math.round((a >> 16 & 255) * (1 - t) + (b >> 16 & 255) * t);
        int g = Math.round((a >> 8 & 255) * (1 - t) + (b >> 8 & 255) * t);
        int bl = Math.round((a & 255) * (1 - t) + (b & 255) * t);
        return r << 16 | g << 8 | bl;
    }

    public static double luminance(int rgb) {
        return 0.2126 * lin(rgb >> 16 & 255) + 0.7152 * lin(rgb >> 8 & 255) + 0.0722 * lin(rgb & 255);
    }

    private static double lin(int c) {
        double v = c / 255.0;
        return v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
    }

    public static double contrast(int a, int b) {
        double x = luminance(a);
        double y = luminance(b);
        return (Math.max(x, y) + 0.05) / (Math.min(x, y) + 0.05);
    }

    /** MTR sets white on its line colours; dark ink only takes over where white would drop below 2.8:1. */
    public static int on(int rgb) {
        return contrast(rgb, 0xFFFFFF) >= 2.8 ? 0xFFFFFF : INK;
    }

    /** Yellow, lime and pale-cyan lines vanish on a pale panel, so they get a thin darker edge. */
    public static boolean needsEdge(int rgb) {
        return contrast(rgb, LCD_BOTTOM) < 1.7;
    }

    public static int edge(int rgb) {
        return mix(rgb, INK, 0.42f);
    }
}
