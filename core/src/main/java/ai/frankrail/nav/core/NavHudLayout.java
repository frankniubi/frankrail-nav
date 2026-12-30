package ai.frankrail.nav.core;

import java.util.function.ToIntFunction;

/**
 * Pure-Java HUD &amp; mini-map text fitting and layout geometry helper.
 *
 * <p>Decoupled from Minecraft's {@code TextRenderer} via {@link ToIntFunction} so layout width,
 * device-pixel scale snapping, and no-mid-word road name fallback can be verified headlessly
 * across all target screen resolutions in JUnit.
 */
public final class NavHudLayout {

    /** VoxelMap minimap width in scaled GUI units (Map.java:637-661). */
    public static final int VOXELMAP_MINIMAP_WIDTH = 74;
    public static final int VOXELMAP_CLEARANCE_PAD = 8;
    public static final int STANDARD_MAX_WIDTH = 460;
    public static final int MIN_HUD_WIDTH = 220;

    public static final int BADGE_SIZE = 36;
    public static final int ICON_SIZE = 32;

    public record FittedText(String text, float scale, boolean truncated) {}

    public record StandardLayout(
            int hudWidth,
            int badgeColW,
            int rightColW,
            int infoMaxW,
            String line1Distance,
            float line1DistScale,
            String line1Action,
            float line1ActionScale,
            FittedText line2Road,
            String rightEta,
            String rightDist
    ) {}

    private NavHudLayout() {
    }

    /**
     * Computes top-center Standard HUD width leaving clearance for VoxelMap (74 units + 8px margin)
     * on both sides: {@code min(460, sw - 2 * (74 + 8))}.
     */
    public static int computeHudMaxWidth(int scaledWindowWidth) {
        int safe = scaledWindowWidth - 2 * (VOXELMAP_MINIMAP_WIDTH + VOXELMAP_CLEARANCE_PAD);
        return Math.max(MIN_HUD_WIDTH, Math.min(STANDARD_MAX_WIDTH, safe));
    }

    /**
     * Snaps a desired text scale to whole device pixels: {@code round(scale * guiScale) / guiScale}.
     */
    public static float snapScale(float desiredScale, double guiScale) {
        double g = Math.max(1.0, guiScale);
        float snapped = (float) (Math.round(desiredScale * g) / g);
        return Math.max(0.5f, snapped);
    }

    public static int scaledWidth(ToIntFunction<String> widthOf, String text, float scale) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return (int) Math.ceil(widthOf.applyAsInt(text) * Math.max(0.1f, scale));
    }

    /**
     * Extracts single-language form from a bilingual string ({@code "中文 English Name"}):
     * Chinese-only when {@code zh == true}, English-only when {@code zh == false}.
     * Also handles station exit strings such as {@code "Exit B1 · 鲤城站 Li City"}.
     */
    public static String singleLanguageFallback(String text, boolean zh) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String trimmed = text.trim();
        // Handle "Prefix · 中 EN" structures recursively per segment
        int dotIdx = trimmed.indexOf(" · ");
        if (dotIdx > 0) {
            String left = trimmed.substring(0, dotIdx).trim();
            String right = trimmed.substring(dotIdx + 3).trim();
            String rReduced = singleLanguageToken(right, zh);
            String lReduced = singleLanguageToken(left, zh);
            if (!rReduced.equals(right) || !lReduced.equals(left)) {
                return lReduced + " · " + rReduced;
            }
        }
        return singleLanguageToken(trimmed, zh);
    }

    private static String singleLanguageToken(String token, boolean zh) {
        if (token == null || token.isBlank()) return "";
        String t = token.trim();
        int sp = t.indexOf(' ');
        if (sp > 0) {
            // Find the split point where CJK portion ends and Latin portion starts
            int split = findCjkLatinSplit(t);
            if (split > 0 && split < t.length()) {
                String cjkPart = t.substring(0, split).trim();
                String latinPart = t.substring(split).trim();
                if (!cjkPart.isEmpty() && !latinPart.isEmpty()) {
                    return zh ? cjkPart : latinPart;
                }
            }
        }
        return t;
    }

    private static int findCjkLatinSplit(String s) {
        int lastCjk = -1;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (isCjk(c)) {
                lastCjk = i;
            }
        }
        if (lastCjk < 0 || lastCjk >= s.length() - 1) {
            return -1;
        }
        // Look for space immediately after CJK (allowing digits/punctuation like "14号线 " or "B1口 ")
        int spaceAfter = s.indexOf(' ', lastCjk);
        if (spaceAfter > 0 && spaceAfter < s.length() - 1) {
            String tail = s.substring(spaceAfter + 1).trim();
            if (!tail.isEmpty() && !containsCjk(tail)) {
                return spaceAfter;
            }
        }
        return -1;
    }

    /**
     * Fits a road or destination name on Line 2 without mid-word truncation:
     * 1.25x bilingual -> 1.0x bilingual -> 1.0x single-language -> 0.85x single-language.
     */
    public static FittedText fitLine2RoadName(
            String text,
            int maxWidthPx,
            double guiScale,
            boolean zh,
            ToIntFunction<String> widthOf
    ) {
        if (text == null || text.isBlank() || maxWidthPx <= 8) {
            return new FittedText("", 1.0f, false);
        }
        String clean = text.trim();
        float s125 = snapScale(1.25f, guiScale);
        if (scaledWidth(widthOf, clean, s125) <= maxWidthPx) {
            return new FittedText(clean, s125, false);
        }
        if (scaledWidth(widthOf, clean, 1.0f) <= maxWidthPx) {
            return new FittedText(clean, 1.0f, false);
        }
        String single = singleLanguageFallback(clean, zh);
        if (!single.isEmpty() && !single.equals(clean)) {
            if (scaledWidth(widthOf, single, 1.0f) <= maxWidthPx) {
                return new FittedText(single, 1.0f, false);
            }
            float s085 = snapScale(0.85f, guiScale);
            if (scaledWidth(widthOf, single, s085) <= maxWidthPx) {
                return new FittedText(single, s085, false);
            }
            return new FittedText(trimWordSafe(single, maxWidthPx, s085, widthOf), s085, true);
        }
        float s085 = snapScale(0.85f, guiScale);
        if (scaledWidth(widthOf, clean, s085) <= maxWidthPx) {
            return new FittedText(clean, s085, false);
        }
        return new FittedText(trimWordSafe(clean, maxWidthPx, s085, widthOf), s085, true);
    }

    /**
     * Fits a road label in the bottom strip of the mini-map:
     * 0.85x bilingual -> 0.85x single-language -> trimmed.
     */
    public static FittedText fitMiniMapStripLabel(
            String text,
            int maxWidthPx,
            double guiScale,
            boolean zh,
            ToIntFunction<String> widthOf
    ) {
        if (text == null || text.isBlank() || maxWidthPx <= 8) {
            return new FittedText("", 0.85f, false);
        }
        String clean = text.trim();
        float s085 = snapScale(0.85f, guiScale);
        if (scaledWidth(widthOf, clean, s085) <= maxWidthPx) {
            return new FittedText(clean, s085, false);
        }
        String single = singleLanguageFallback(clean, zh);
        if (!single.isEmpty() && !single.equals(clean) && scaledWidth(widthOf, single, s085) <= maxWidthPx) {
            return new FittedText(single, s085, false);
        }
        String target = single.isEmpty() ? clean : single;
        return new FittedText(trimWordSafe(target, maxWidthPx, s085, widthOf), s085, true);
    }

    /**
     * Computes full Standard HUD column geometry and fitted Line 1 / Line 2 / Right-column strings.
     */
    public static StandardLayout computeStandardLayout(
            int scaledWindowWidth,
            double guiScale,
            boolean zh,
            String line1Distance,
            String line1Action,
            String line2Road,
            String rightEta,
            String rightDist,
            ToIntFunction<String> widthOf
    ) {
        int hudW = computeHudMaxWidth(scaledWindowWidth);
        int badgeColW = BADGE_SIZE + 8; // 44px total left column (7px pad + 36px badge + gap)

        float etaScale = snapScale(1.0f, guiScale);
        int etaW = scaledWidth(widthOf, rightEta, etaScale);
        int distW = scaledWidth(widthOf, rightDist, etaScale);
        // Right column ~60px (ETA + dist only, no permanent key hints)
        int rightColW = Math.min(72, Math.max(54, Math.max(etaW, distW) + 8));

        // Center column width between badge and right meta divider
        int infoXOffset = 7 + BADGE_SIZE + 8;
        int dividerFromRight = rightColW + 10;
        int infoMaxW = Math.max(96, hudW - infoXOffset - dividerFromRight - 6);

        float distScale = snapScale(1.6f, guiScale);
        float actScale = snapScale(1.25f, guiScale);
        String dStr = line1Distance == null ? "" : line1Distance.trim();
        String aStr = line1Action == null ? "" : line1Action.trim();

        // If Line 1 (distance + action) doesn't fit at 1.6x/1.25x, step down cleanly to 1.4x/1.1x or 1.25x/1.0x
        int gap = dStr.isEmpty() ? 0 : 7;
        int l1Need = scaledWidth(widthOf, dStr, distScale) + gap + scaledWidth(widthOf, aStr, actScale);
        if (l1Need > infoMaxW) {
            distScale = snapScale(1.35f, guiScale);
            actScale = snapScale(1.1f, guiScale);
            l1Need = scaledWidth(widthOf, dStr, distScale) + gap + scaledWidth(widthOf, aStr, actScale);
        }
        if (l1Need > infoMaxW) {
            distScale = snapScale(1.2f, guiScale);
            actScale = 1.0f;
            l1Need = scaledWidth(widthOf, dStr, distScale) + gap + scaledWidth(widthOf, aStr, actScale);
        }
        if (l1Need > infoMaxW && !aStr.isEmpty()) {
            String singleAct = singleLanguageFallback(aStr, zh);
            if (!singleAct.equals(aStr)
                    && scaledWidth(widthOf, dStr, distScale) + gap + scaledWidth(widthOf, singleAct, actScale) <= infoMaxW) {
                aStr = singleAct;
            } else {
                int availAct = Math.max(24, infoMaxW - scaledWidth(widthOf, dStr, distScale) - gap);
                if (scaledWidth(widthOf, aStr, actScale) > availAct) {
                    actScale = snapScale(0.9f, guiScale);
                    if (scaledWidth(widthOf, aStr, actScale) > availAct) {
                        aStr = trimWordSafe(aStr, availAct, actScale, widthOf);
                    }
                }
            }
        }

        FittedText fittedRoad = fitLine2RoadName(line2Road, infoMaxW, guiScale, zh, widthOf);

        return new StandardLayout(
                hudW, badgeColW, rightColW, infoMaxW,
                dStr, distScale,
                aStr, actScale,
                fittedRoad,
                rightEta == null ? "" : rightEta,
                rightDist == null ? "" : rightDist
        );
    }

    private static String trimWordSafe(String text, int maxWidthPx, float scale, ToIntFunction<String> widthOf) {
        if (text == null || text.isEmpty()) return "";
        if (scaledWidth(widthOf, text, scale) <= maxWidthPx) {
            return text;
        }
        String ell = "…";
        int target = Math.max(8, (int) Math.floor(maxWidthPx / Math.max(0.1f, scale)) - widthOf.applyAsInt(ell));
        int len = text.length();
        while (len > 1 && widthOf.applyAsInt(text.substring(0, len)) > target) {
            len--;
        }
        return text.substring(0, len).trim() + ell;
    }

    private static boolean isCjk(char c) {
        return (c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF);
    }

    private static boolean containsCjk(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (isCjk(s.charAt(i))) return true;
        }
        return false;
    }
}
