package ai.frankrail.nav.core;

/**
 * Immutable passenger-facing platform guidance model for station entry, platform waiting,
 * in-station transfers, and 1-stop-before-transfer on-board previews.
 */
public record PlatformGuidanceInfo(
        long platformId,
        String platformName,
        double platformX,
        double platformY,
        double platformZ,
        long routeId,
        String routeNameZh,
        String routeNumber,
        String terminusNameZh,
        int lineColorRgb,
        String fareControl,
        double playerDy,
        String floorHintZh,
        String floorHintEn,
        double dist3dM,
        boolean isTransfer,
        int nextTrainEtaSec,
        boolean missedTrain,
        String nextTransferPlatformName,
        String nextTransferRouteName,
        String nextTransferTerminus,
        boolean insideStation
) {
    public static final double LEVEL_DY_THRESHOLD = 3.5;

    public PlatformGuidanceInfo {
        platformName = platformName == null ? "" : platformName.trim();
        routeNameZh = routeNameZh == null ? "" : routeNameZh.trim();
        routeNumber = routeNumber == null ? "" : routeNumber.trim();
        terminusNameZh = terminusNameZh == null ? "" : terminusNameZh.trim();
        fareControl = fareControl == null ? "" : fareControl.trim();
        floorHintZh = floorHintZh == null ? formatFloorHintZh(playerDy) : floorHintZh;
        floorHintEn = floorHintEn == null ? formatFloorHintEn(playerDy) : floorHintEn;
        nextTransferPlatformName = nextTransferPlatformName == null ? "" : nextTransferPlatformName.trim();
        nextTransferRouteName = nextTransferRouteName == null ? "" : nextTransferRouteName.trim();
        nextTransferTerminus = nextTransferTerminus == null ? "" : nextTransferTerminus.trim();
    }

    /**
     * Formats a natural Chinese vertical level hint from {@code dy = platformY - playerY}:
     * <ul>
     *   <li>{@code dy <= -3.5}: {@code 下楼 <N>m (B<k>层)} where {@code k = clamp(round(|dy|/5.0), 1, 9)}</li>
     *   <li>{@code dy >= +3.5}: {@code 上楼 <N>m (<k+1>F)} where {@code k = clamp(round(|dy|/5.0), 1, 9)}</li>
     *   <li>{@code |dy| < 3.5}: {@code 同层}</li>
     * </ul>
     */
    public static String formatFloorHintZh(double dy) {
        if (!Double.isFinite(dy) || Math.abs(dy) < LEVEL_DY_THRESHOLD) {
            return "同层";
        }
        long meters = Math.max(1L, Math.round(Math.abs(dy)));
        int k = clampLevel(dy);
        if (dy <= -LEVEL_DY_THRESHOLD) {
            return "下楼 " + meters + "m (B" + k + "层)";
        }
        return "上楼 " + meters + "m (" + (k + 1) + "F)";
    }

    /**
     * Formats a natural English vertical level hint from {@code dy = platformY - playerY}:
     * <ul>
     *   <li>{@code dy <= -3.5}: {@code Down <N>m (B<k>)} where {@code k = clamp(round(|dy|/5.0), 1, 9)}</li>
     *   <li>{@code dy >= +3.5}: {@code Up <N>m (<k+1>F)} where {@code k = clamp(round(|dy|/5.0), 1, 9)}</li>
     *   <li>{@code |dy| < 3.5}: {@code Same level}</li>
     * </ul>
     */
    public static String formatFloorHintEn(double dy) {
        if (!Double.isFinite(dy) || Math.abs(dy) < LEVEL_DY_THRESHOLD) {
            return "Same level";
        }
        long meters = Math.max(1L, Math.round(Math.abs(dy)));
        int k = clampLevel(dy);
        if (dy <= -LEVEL_DY_THRESHOLD) {
            return "Down " + meters + "m (B" + k + ")";
        }
        return "Up " + meters + "m (" + (k + 1) + "F)";
    }

    /** Formats a raw platform identifier (e.g. {@code "2"}) cleanly as {@code "2号月台"} or {@code "站台"}. */
    public static String formatPlatformLabelZh(String platformName) {
        if (platformName == null) {
            return "站台";
        }
        String clean = platformName.trim();
        if (clean.isEmpty() || "#".equals(clean)) {
            return "站台";
        }
        if (clean.endsWith("月台") || clean.endsWith("站台")) {
            return clean;
        }
        return clean + "号月台";
    }

    /** Formats a raw platform identifier (e.g. {@code "2"}) cleanly as {@code "Platform 2"} or {@code "Platform"}. */
    public static String formatPlatformLabelEn(String platformName) {
        if (platformName == null) {
            return "Platform";
        }
        String clean = platformName.trim();
        if (clean.isEmpty() || "#".equals(clean)) {
            return "Platform";
        }
        if (clean.toLowerCase(java.util.Locale.ROOT).startsWith("platform")) {
            return clean;
        }
        return "Platform " + clean;
    }

    public String displayPlatformZh() {
        return formatPlatformLabelZh(platformName);
    }

    public String displayPlatformEn() {
        return formatPlatformLabelEn(platformName);
    }

    public boolean hasNextTransferPreview() {
        return !nextTransferRouteName.isEmpty() || !nextTransferPlatformName.isEmpty();
    }

    private static int clampLevel(double dy) {
        int raw = (int) Math.round(Math.abs(dy) / 5.0);
        return Math.max(1, Math.min(9, raw));
    }
}
