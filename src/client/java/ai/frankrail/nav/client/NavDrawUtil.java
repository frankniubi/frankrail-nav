package ai.frankrail.nav.client;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.util.math.RotationAxis;

/**
 * Pure DrawContext rendering helpers (100% Sodium & VulkanMod safe: zero RenderSystem / GL11 calls).
 */
public final class NavDrawUtil {

    private NavDrawUtil() {}

    /**
     * Draws a crisp 1px-chamfered rounded panel with optional 1px outline using only DrawContext.fill.
     */
    public static void fillRoundedPanel(DrawContext ctx, int x, int y, int w, int h, int bgColor, int borderColor) {
        if (w <= 2 || h <= 2) {
            ctx.fill(x, y, x + Math.max(0, w), y + Math.max(0, h), bgColor);
            return;
        }
        // Main inner fill excluding 4 corner pixels for clean chamfered look
        ctx.fill(x + 1, y, x + w - 1, y + h, bgColor);
        ctx.fill(x, y + 1, x + 1, y + h - 1, bgColor);
        ctx.fill(x + w - 1, y + 1, x + w, y + h - 1, bgColor);

        if ((borderColor >>> 24) != 0) {
            // Top & bottom edges
            ctx.fill(x + 1, y, x + w - 1, y + 1, borderColor);
            ctx.fill(x + 1, y + h - 1, x + w - 1, y + h, borderColor);
            // Left & right edges
            ctx.fill(x, y + 1, x + 1, y + h - 1, borderColor);
            ctx.fill(x + w - 1, y + 1, x + w, y + h - 1, borderColor);
        }
    }

    /**
     * Draws a compact colored badge pill and returns its total rendered width.
     */
    public static int drawBadgePill(DrawContext ctx, TextRenderer tr, int x, int y, String text, int bgColor, int textColor) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int tw = tr.getWidth(text);
        int w = tw + 8;
        int h = 12;
        fillRoundedPanel(ctx, x, y, w, h, bgColor, 0);
        boolean shadow = relativeLuminance(textColor) > 0.35;
        ctx.drawText(tr, text, x + 4, y + 2, textColor, shadow);
        return w;
    }

    /**
     * Draws a bordered chip/pill (e.g. shortcut keycap or route badge) and returns its total width.
     */
    public static int drawBorderedPill(DrawContext ctx, TextRenderer tr, int x, int y, int h, String text,
                                       int bgColor, int borderColor, int textColor) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int tw = tr.getWidth(text);
        int w = tw + 10;
        fillRoundedPanel(ctx, x, y, w, h, bgColor, borderColor);
        int ty = y + (h - tr.fontHeight) / 2 + 1;
        boolean shadow = relativeLuminance(textColor) > 0.35;
        ctx.drawText(tr, text, x + 5, ty, textColor, shadow);
        return w;
    }

    /**
     * Draws a smooth thick line segment clipped to [clipX1..clipX2, clipY1..clipY2] using ONLY DrawContext.fill.
     * Fast, gap-free at any angle, and 100% compatible with Sodium and VulkanMod.
     */
    public static void drawThickLine(DrawContext ctx, float x0, float y0, float x1, float y1,
                                     int thickness, int color,
                                     int clipX1, int clipY1, int clipX2, int clipY2) {
        // Liang-Barsky clip to viewport with thickness margin
        float pad = thickness + 2.0f;
        float minX = clipX1 - pad;
        float minY = clipY1 - pad;
        float maxX = clipX2 + pad;
        float maxY = clipY2 + pad;

        float dx = x1 - x0;
        float dy = y1 - y0;
        float t0 = 0.0f;
        float t1 = 1.0f;

        float[] p = {-dx, dx, -dy, dy};
        float[] q = {x0 - minX, maxX - x0, y0 - minY, maxY - y0};
        for (int i = 0; i < 4; i++) {
            if (Math.abs(p[i]) < 1e-6f) {
                if (q[i] < 0.0f) {
                    return;
                }
            } else {
                float r = q[i] / p[i];
                if (p[i] < 0.0f) {
                    if (r > t1) return;
                    if (r > t0) t0 = r;
                } else {
                    if (r < t0) return;
                    if (r < t1) t1 = r;
                }
            }
        }

        float cx0 = x0 + t0 * dx;
        float cy0 = y0 + t0 * dy;
        float cx1 = x0 + t1 * dx;
        float cy1 = y0 + t1 * dy;

        float half = Math.max(1, thickness) * 0.5f;
        int halfFloor = (int) Math.floor(half);
        int halfCeil = Math.max(1, thickness - halfFloor);

        float adx = Math.abs(cx1 - cx0);
        float ady = Math.abs(cy1 - cy0);

        // Axis-aligned fast path
        if (adx < 0.75f) {
            int ix = Math.round((cx0 + cx1) * 0.5f);
            int top = Math.round(Math.min(cy0, cy1)) - halfFloor;
            int bot = Math.round(Math.max(cy0, cy1)) + halfCeil;
            ctx.fill(ix - halfFloor, top, ix + halfCeil, bot, color);
            return;
        }
        if (ady < 0.75f) {
            int iy = Math.round((cy0 + cy1) * 0.5f);
            int left = Math.round(Math.min(cx0, cx1)) - halfFloor;
            int right = Math.round(Math.max(cx0, cx1)) + halfCeil;
            ctx.fill(left, iy - halfFloor, right, iy + halfCeil, color);
            return;
        }

        // Stepped span rasterization: step by max(1, thickness/2) pixels along dominant axis
        float len = (float) Math.hypot(cx1 - cx0, cy1 - cy0);
        int steps = Math.max(1, Math.min(240, (int) Math.ceil(len / Math.max(1.0f, thickness * 0.45f))));
        for (int i = 0; i <= steps; i++) {
            float f = (float) i / steps;
            int px = Math.round(cx0 + (cx1 - cx0) * f);
            int py = Math.round(cy0 + (cy1 - cy0) * f);
            ctx.fill(px - halfFloor, py - halfFloor, px + halfCeil, py + halfCeil, color);
        }
    }

    /**
     * Draws a crisp, smooth rotated vector ribbon between {@code (x0, y0)} and {@code (x1, y1)}
     * using pure {@link DrawContext#getMatrices()} + {@link DrawContext#fill} with quarter-pixel
     * precision (zero jagged stair-stepping, zero raw GL11 / RenderSystem, Sodium &amp; VulkanMod safe).
     * Caller should guard with {@link DrawContext#enableScissor(int, int, int, int)}.
     */
    public static void drawRotatedRibbon(DrawContext ctx, float x0, float y0, float x1, float y1,
                                         float thickness, int color) {
        float dx = x1 - x0;
        float dy = y1 - y0;
        float len = (float) Math.hypot(dx, dy);
        if (len < 0.2f || (color >>> 24) == 0) {
            return;
        }
        float angleRad = (float) Math.atan2(dy, dx);
        float halfT = Math.max(0.5f, thickness * 0.5f);
        // Overlap segment joins slightly so bends have zero wedge gaps
        float cap = halfT * 0.55f;

        int sx0 = Math.round(-cap * 4.0f);
        int sx1 = Math.round((len + cap) * 4.0f);
        int sy0 = Math.round(-halfT * 4.0f);
        int sy1 = Math.max(sy0 + 1, Math.round(halfT * 4.0f));

        var matrices = ctx.getMatrices();
        matrices.push();
        matrices.translate(x0, y0, 0.0f);
        matrices.multiply(RotationAxis.POSITIVE_Z.rotation(angleRad));
        matrices.scale(0.25f, 0.25f, 1.0f);
        ctx.fill(sx0, sy0, sx1, sy1, color);
        matrices.pop();
    }

    /**
     * Draws a crisp dotted/dashed rotated vector ribbon (used for off-road walking tails on the mini-map).
     */
    public static void drawDashedRotatedRibbon(DrawContext ctx, float x0, float y0, float x1, float y1,
                                               float thickness, float dashLen, float gapLen, int color) {
        float dx = x1 - x0;
        float dy = y1 - y0;
        float total = (float) Math.hypot(dx, dy);
        if (total < 0.5f || (color >>> 24) == 0) {
            return;
        }
        float step = Math.max(2.0f, dashLen + gapLen);
        float ux = dx / total;
        float uy = dy / total;
        int maxDashes = Math.min(80, (int) Math.ceil(total / step));
        for (int i = 0; i < maxDashes; i++) {
            float d0 = i * step;
            if (d0 >= total) break;
            float d1 = Math.min(total, d0 + dashLen);
            drawRotatedRibbon(ctx,
                    x0 + ux * d0, y0 + uy * d0,
                    x0 + ux * d1, y0 + uy * d1,
                    thickness, color);
        }
    }

    /**
     * Draws a dashed thick line segment clipped to viewport using DrawContext.fill.
     */
    public static void drawDashedLine(DrawContext ctx, float x0, float y0, float x1, float y1,
                                      int thickness, float dashLen, float gapLen, int color,
                                      int clipX1, int clipY1, int clipX2, int clipY2) {
        float total = (float) Math.hypot(x1 - x0, y1 - y0);
        if (total < 1.0f) {
            return;
        }
        float step = Math.max(2.0f, dashLen + gapLen);
        int maxDashes = Math.min(180, (int) Math.ceil(total / step));
        float ux = (x1 - x0) / total;
        float uy = (y1 - y0) / total;
        for (int i = 0; i < maxDashes; i++) {
            float d0 = i * step;
            if (d0 >= total) break;
            float d1 = Math.min(total, d0 + dashLen);
            drawThickLine(ctx,
                    x0 + ux * d0, y0 + uy * d0,
                    x0 + ux * d1, y0 + uy * d1,
                    thickness, color, clipX1, clipY1, clipX2, clipY2);
        }
    }

    /**
     * Draws a filled circle with optional outer ring using horizontal fill strips.
     */
    public static void drawCircleDot(DrawContext ctx, int cx, int cy, int radius, int fillColor, int ringColor) {
        if (radius <= 0) {
            ctx.fill(cx, cy, cx + 1, cy + 1, fillColor);
            return;
        }
        if ((ringColor >>> 24) != 0) {
            fillDisc(ctx, cx, cy, radius + 1, ringColor);
        }
        fillDisc(ctx, cx, cy, radius, fillColor);
    }

    private static void fillDisc(DrawContext ctx, int cx, int cy, int r, int color) {
        int r2 = r * r;
        for (int dy = -r; dy <= r; dy++) {
            int dx = (int) Math.floor(Math.sqrt(Math.max(0, r2 - dy * dy) + 0.25));
            ctx.fill(cx - dx, cy + dy, cx + dx + 1, cy + dy + 1, color);
        }
    }

    public static String trimToWidth(TextRenderer tr, String text, int maxWidth) {
        if (text == null || text.isEmpty() || maxWidth <= 8) {
            return "";
        }
        if (tr.getWidth(text) <= maxWidth) {
            return text;
        }
        String ellipsis = "…";
        int ellW = tr.getWidth(ellipsis);
        String trimmed = tr.trimToWidth(text, Math.max(4, maxWidth - ellW));
        return trimmed + ellipsis;
    }

    public static int scaledWidth(TextRenderer tr, String text, float scale) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return (int) Math.ceil(tr.getWidth(text) * Math.max(0.1f, scale));
    }

    public static String trimToWidthScaled(TextRenderer tr, String text, int maxScreenWidth, float scale) {
        if (text == null || text.isEmpty() || maxScreenWidth <= 8) {
            return "";
        }
        float safeScale = Math.max(0.1f, scale);
        int unscaledMax = (int) Math.floor(maxScreenWidth / safeScale);
        return trimToWidth(tr, text, unscaledMax);
    }

    /**
     * Draws scaled text with shadow using pure {@link DrawContext#getMatrices()} (zero raw GL11 / VulkanMod safe).
     */
    public static void drawScaledText(DrawContext ctx, TextRenderer tr, String text, int x, int y, float scale, int color) {
        if (text == null || text.isEmpty()) {
            return;
        }
        boolean shadow = relativeLuminance(color) > 0.35;
        if (Math.abs(scale - 1.0f) < 0.01f) {
            ctx.drawText(tr, text, x, y, color, shadow);
            return;
        }
        var matrices = ctx.getMatrices();
        matrices.push();
        matrices.translate(x, y, 0.0f);
        matrices.scale(scale, scale, 1.0f);
        ctx.drawText(tr, text, 0, 0, color, shadow);
        matrices.pop();
    }

    /**
     * Draws centered scaled text with shadow using pure {@link DrawContext#getMatrices()} (zero raw GL11 / VulkanMod safe).
     */
    public static void drawScaledCenteredText(DrawContext ctx, TextRenderer tr, String text, int centerX, int y, float scale, int color) {
        if (text == null || text.isEmpty()) {
            return;
        }
        int sw = scaledWidth(tr, text, scale);
        drawScaledText(ctx, tr, text, centerX - sw / 2, y, scale, color);
    }

    public static boolean isChineseLocale() {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc == null || mc.getLanguageManager() == null) {
            return true;
        }
        String lang = mc.getLanguageManager().getLanguage();
        return lang == null || lang.startsWith("zh");
    }

    public static String formatDistance(double meters) {
        if (Double.isNaN(meters) || meters < 0) {
            return "0m";
        }
        if (meters < 1000.0) {
            return Math.round(meters) + "m";
        }
        double km = meters / 1000.0;
        if (km >= 100.0) {
            return Math.round(km) + " km";
        }
        return String.format(java.util.Locale.ROOT, "%.1f km", km);
    }

    public static String formatDuration(double seconds) {
        long s = Math.max(1L, Math.round(seconds));
        boolean zh = isChineseLocale();
        if (s < 60) {
            return zh ? (s + "秒") : (s + "s");
        }
        long mins = s / 60;
        long remS = s % 60;
        if (mins < 60) {
            if (remS >= 10) {
                long roundedRem = ((remS + 5) / 10) * 10;
                if (roundedRem == 60) {
                    mins++;
                    return zh ? (mins + "分钟") : (mins + "m");
                }
                return zh ? (mins + "分" + roundedRem + "秒") : (mins + "m " + roundedRem + "s");
            }
            return zh ? (mins + "分钟") : (mins + "m");
        }
        long hrs = mins / 60;
        long remM = mins % 60;
        if (remM == 0) {
            return zh ? (hrs + "小时") : (hrs + "h");
        }
        return zh ? (hrs + "小时" + remM + "分") : (hrs + "h " + remM + "m");
    }

    public static int withAlpha(int rgb, int alpha) {
        int a = Math.max(0, Math.min(255, alpha));
        return (a << 24) | (rgb & 0x00FFFFFF);
    }

    public static int ensureOpaqueRgb(int rgb, int fallbackRgb) {
        int clean = rgb & 0x00FFFFFF;
        if (clean == 0) {
            clean = fallbackRgb & 0x00FFFFFF;
        }
        return 0xFF000000 | clean;
    }

    public static double guiScale() {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc == null || mc.getWindow() == null) {
            return 2.0;
        }
        return Math.max(1.0, mc.getWindow().getScaleFactor());
    }

    public static float snapScale(float desired) {
        return ai.frankrail.nav.core.NavHudLayout.snapScale(desired, guiScale());
    }

    public static int contrastingTextColor(int rgb) {
        double lum = relativeLuminance(rgb);
        double vsWhite = (1.0 + 0.05) / (lum + 0.05);
        double darkLum = relativeLuminance(0x0F172A);
        double vsDark = (Math.max(lum, darkLum) + 0.05) / (Math.min(lum, darkLum) + 0.05);
        return vsDark >= vsWhite ? 0xFF0F172A : 0xFFFFFFFF;
    }

    public static double relativeLuminance(int rgb) {
        double r = linearizeChannel(((rgb >>> 16) & 0xFF) / 255.0);
        double g = linearizeChannel(((rgb >>> 8) & 0xFF) / 255.0);
        double b = linearizeChannel((rgb & 0xFF) / 255.0);
        return 0.2126 * r + 0.7152 * g + 0.0722 * b;
    }

    private static double linearizeChannel(double c) {
        return c <= 0.03928 ? (c / 12.92) : Math.pow((c + 0.055) / 1.055, 2.4);
    }

    public static float easeOutCubic(float t) {
        float clamped = Math.max(0.0f, Math.min(1.0f, t));
        float inv = 1.0f - clamped;
        return 1.0f - inv * inv * inv;
    }
}
