package ai.frankrail.nav.client;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java data model and deterministic layout/telemetry logic for the HK MTR Style
 * Dynamic Route Strip Map ("灯闪图") across all 6 transport modes (+ Ferry/Boat).
 *
 * <p>Intentionally free of Minecraft and MTR class imports so every classification,
 * stop-index, windowing, and zero-collision layout rule can be verified headlessly in JUnit.
 */
public final class MtrStripMapModel {

    private MtrStripMapModel() {}

    public enum StripTransportMode {
        METRO,
        HSR,
        LIGHT_RAIL,
        BUS,
        CABLE_CAR,
        AIRPLANE,
        BOAT
    }

    public enum MotionState {
        DOORS_OPEN,
        STOPPED,
        ARRIVING,
        IN_MOTION,
        HELD
    }

    public enum DoorSide {
        LEFT,
        RIGHT,
        BOTH,
        UNKNOWN
    }

    public enum StripMapPosition {
        TOP_HORIZONTAL("TOP_HORIZONTAL"),
        BOTTOM_RIGHT("BOTTOM_RIGHT"),
        OFF("OFF");

        private final String configValue;

        StripMapPosition(String configValue) {
            this.configValue = configValue;
        }

        public String configValue() {
            return configValue;
        }

        public StripMapPosition next() {
            return switch (this) {
                case TOP_HORIZONTAL -> BOTTOM_RIGHT;
                case BOTTOM_RIGHT -> OFF;
                case OFF -> TOP_HORIZONTAL;
            };
        }

        public static StripMapPosition parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return TOP_HORIZONTAL;
            }
            String norm = raw.trim().toUpperCase(Locale.ROOT);
            return switch (norm) {
                case "BOTTOM_RIGHT", "CORNER", "RIGHT", "BR", "右下角" -> BOTTOM_RIGHT;
                case "OFF", "NONE", "HIDE", "HIDDEN", "FALSE", "关闭", "隐藏" -> OFF;
                default -> TOP_HORIZONTAL;
            };
        }
    }

    public record InterchangeBadge(
            String labelZh,
            String labelEn,
            int colorRgb,
            boolean railway,
            boolean airport,
            boolean bus
    ) {
        public InterchangeBadge {
            labelZh = labelZh == null ? "" : labelZh.trim();
            labelEn = labelEn == null ? "" : labelEn.trim();
        }

        public String displayLabel(boolean zh) {
            if (zh) {
                return !labelZh.isEmpty() ? labelZh : labelEn;
            }
            return !labelEn.isEmpty() ? labelEn : labelZh;
        }
    }

    public record StripStop(
            long stationId,
            long platformId,
            String platformName,
            String nameZh,
            String nameEn,
            double x,
            double y,
            double z,
            List<InterchangeBadge> interchanges
    ) {
        public StripStop {
            platformName = platformName == null ? "" : platformName.trim();
            nameZh = nameZh == null ? "" : nameZh.trim();
            nameEn = nameEn == null ? "" : nameEn.trim();
            interchanges = interchanges == null ? List.of() : List.copyOf(interchanges);
        }

        public String primaryName(boolean zh) {
            if (zh) {
                return !nameZh.isEmpty() ? nameZh : nameEn;
            }
            return !nameEn.isEmpty() ? nameEn : nameZh;
        }

        public String secondaryName(boolean zh) {
            if (zh) {
                return (!nameEn.isEmpty() && !nameEn.equalsIgnoreCase(nameZh)) ? nameEn : "";
            }
            return (!nameZh.isEmpty() && !nameZh.equalsIgnoreCase(nameEn)) ? nameZh : "";
        }
    }

    public record LiveTransitRideState(
            boolean active,
            long vehicleId,
            long depotId,
            long routeId,
            String routeNameZh,
            String routeNameEn,
            String routeNumber,
            int routeColorRgb,
            String terminusZh,
            String terminusEn,
            StripTransportMode mode,
            List<StripStop> stops,
            boolean circular,
            int currentStopIndex,
            int nextStopIndex,
            MotionState motionState,
            DoorSide doorSide,
            double speedKmh,
            int etaToNextStopSec,
            double distToNextStopM,
            double totalRouteDistM,
            double routeProgress01,
            double headY,
            int carNumber,
            int totalCars,
            boolean driverHoldingKey,
            long sampleEpochMs
    ) {
        public static final LiveTransitRideState INACTIVE = new LiveTransitRideState(
                false, 0L, 0L, 0L, "", "", "", 0x00A878, "", "",
                StripTransportMode.METRO, List.of(), false, -1, -1,
                MotionState.IN_MOTION, DoorSide.UNKNOWN, 0.0, -1, -1.0, 0.0, 0.0, 64.0, 1, 1, false, 0L
        );

        public LiveTransitRideState {
            routeNameZh = routeNameZh == null ? "" : routeNameZh.trim();
            routeNameEn = routeNameEn == null ? "" : routeNameEn.trim();
            routeNumber = routeNumber == null ? "" : routeNumber.trim();
            terminusZh = terminusZh == null ? "" : terminusZh.trim();
            terminusEn = terminusEn == null ? "" : terminusEn.trim();
            mode = mode == null ? StripTransportMode.METRO : mode;
            stops = stops == null ? List.of() : List.copyOf(stops);
            motionState = motionState == null ? MotionState.IN_MOTION : motionState;
            doorSide = doorSide == null ? DoorSide.UNKNOWN : doorSide;
            routeProgress01 = Math.max(0.0, Math.min(1.0, routeProgress01));
        }

        /**
         * Index of the station node that should display the pulsing HK MTR Crimson LED.
         */
        public int focusStopIndex() {
            if (stops.isEmpty()) {
                return -1;
            }
            if (motionState == MotionState.DOORS_OPEN || motionState == MotionState.STOPPED) {
                return clampIdx(currentStopIndex >= 0 ? currentStopIndex : nextStopIndex, stops.size());
            }
            return clampIdx(nextStopIndex >= 0 ? nextStopIndex : currentStopIndex, stops.size());
        }

        /**
         * Index of the last stop that is already passed (greyed out on the strip map).
         */
        public int lastPassedIndex() {
            if (stops.isEmpty()) {
                return -1;
            }
            int focus = focusStopIndex();
            return focus - 1;
        }

        public StripStop focusStop() {
            int idx = focusStopIndex();
            return (idx >= 0 && idx < stops.size()) ? stops.get(idx) : null;
        }

        public String routeBadgeText(boolean zh) {
            if (!routeNumber.isEmpty()) {
                return routeNumber;
            }
            String primary = zh ? routeNameZh : (!routeNameEn.isEmpty() ? routeNameEn : routeNameZh);
            return primary.isEmpty() ? (zh ? "轨道线" : "Line") : primary;
        }

        public String terminusDisplay(boolean zh) {
            if (zh) {
                return !terminusZh.isEmpty() ? terminusZh : terminusEn;
            }
            return !terminusEn.isEmpty() ? terminusEn : terminusZh;
        }

        public int remainingStopsToEnd() {
            if (stops.isEmpty()) {
                return 0;
            }
            int focus = focusStopIndex();
            if (focus < 0) {
                return 0;
            }
            return Math.max(0, (stops.size() - 1) - focus);
        }
    }

    /**
     * Navigation context projected onto the ridden route for amber-gold alight/transfer highlighting.
     */
    public record NavOverlayContext(
            boolean active,
            long lockedRouteId,
            long alightPlatformId,
            long alightStationId,
            String alightStationNameZh,
            String alightExitCode,
            String alightExitRoadZh,
            boolean transferAlight,
            String nextTransferRouteName,
            String nextTransferPlatformName,
            String nextTransferTerminus,
            int nextTransferColorRgb,
            int nextTransferEtaSec,
            int remainingStopsToAlight
    ) {
        public static final NavOverlayContext NONE = new NavOverlayContext(
                false, 0L, 0L, 0L, "", "", "", false, "", "", "", 0x00A878, -1, -1
        );

        public NavOverlayContext {
            alightStationNameZh = alightStationNameZh == null ? "" : alightStationNameZh.trim();
            alightExitCode = alightExitCode == null ? "" : alightExitCode.trim();
            alightExitRoadZh = alightExitRoadZh == null ? "" : alightExitRoadZh.trim();
            nextTransferRouteName = nextTransferRouteName == null ? "" : nextTransferRouteName.trim();
            nextTransferPlatformName = nextTransferPlatformName == null ? "" : nextTransferPlatformName.trim();
            nextTransferTerminus = nextTransferTerminus == null ? "" : nextTransferTerminus.trim();
        }
    }

    public record InterchangeCandidate(
            InterchangeBadge badge,
            boolean adjoining,
            boolean ferry
    ) {}

    private static final Pattern NUMBERED_LINE_EN = Pattern.compile("(?i)^Line\\s+(\\d+)(?:\\b|$).*");
    private static final Pattern LETTERED_LINE_ZH = Pattern.compile(
            "^(?:[A-Za-z]\\d{1,3}(?:-[A-Za-z]?\\d{1,3})?|[A-Za-z\\u0391-\\u03A9\\u03B1-\\u03C9])(?:号?[线線綫快]|$|[\\u4e00-\\u9fff\\s]).*"
    );
    private static final Pattern LETTERED_LINE_EN = Pattern.compile(
            "(?i)^Line\\s+(?:[A-Za-z]\\d{0,3}|[\\u0391-\\u03A9\\u03B1-\\u03C9])(?:\\s|$).*"
    );
    private static final Pattern FIRST_NUMBER = Pattern.compile("(\\d+)");

    /**
     * Sorts all collected interchanges without an artificial cap:
     * <ol>
     *   <li>This station's lines before those of adjoining stations</li>
     *   <li>Numbered lines, then lettered lines, then named lines</li>
     *   <li>Then railway, ferry, flights, bus</li>
     * </ol>
     */
    public static List<InterchangeBadge> sortAndDeduplicateInterchanges(Collection<InterchangeCandidate> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        List<InterchangeCandidate> sorted = new ArrayList<>(candidates.size());
        for (InterchangeCandidate c : candidates) {
            if (c != null && c.badge() != null) {
                sorted.add(c);
            }
        }
        sorted.sort(Comparator
                .comparingInt((InterchangeCandidate c) -> c.adjoining() ? 1 : 0)
                .thenComparingInt(MtrStripMapModel::interchangeTier)
                .thenComparingInt(MtrStripMapModel::interchangeNumericKey)
                .thenComparing(MtrStripMapModel::interchangeSortName, MtrStripMapModel::compareNatural));

        List<InterchangeBadge> out = new ArrayList<>(sorted.size());
        Set<String> seen = new LinkedHashSet<>();
        for (InterchangeCandidate c : sorted) {
            InterchangeBadge b = c.badge();
            String key;
            if (b.railway()) {
                key = "RAIL";
            } else if (b.airport()) {
                key = "AIR";
            } else if (b.bus()) {
                key = "BUS";
            } else {
                key = (b.colorRgb() & 0xFFFFFF) + ":" + (!b.labelZh().isEmpty() ? b.labelZh() : b.labelEn());
            }
            if (seen.add(key)) {
                out.add(b);
            }
        }
        return out;
    }

    private static int interchangeTier(InterchangeCandidate c) {
        InterchangeBadge b = c.badge();
        if (b.railway()) return 3;
        if (b.airport()) return 5;
        if (b.bus()) return 6;
        if (c.ferry() || isFerryLabel(b.labelZh(), b.labelEn())) return 4;
        if (isNumberedLine(b.labelZh(), b.labelEn())) return 0;
        if (isLetteredLine(b.labelZh(), b.labelEn())) return 1;
        return 2;
    }

    private static int interchangeNumericKey(InterchangeCandidate c) {
        if (interchangeTier(c) != 0) {
            return Integer.MAX_VALUE;
        }
        InterchangeBadge b = c.badge();
        Matcher m = FIRST_NUMBER.matcher(!b.labelZh().isEmpty() ? b.labelZh() : b.labelEn());
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
            }
        }
        Matcher m2 = FIRST_NUMBER.matcher(b.labelEn());
        if (m2.find()) {
            try {
                return Integer.parseInt(m2.group(1));
            } catch (NumberFormatException ignored) {
            }
        }
        return Integer.MAX_VALUE;
    }

    private static String interchangeSortName(InterchangeCandidate c) {
        InterchangeBadge b = c.badge();
        String s = !b.labelZh().isEmpty() ? b.labelZh() : b.labelEn();
        if (s.toLowerCase(Locale.ROOT).startsWith("line ")) {
            return s.substring(5).trim();
        }
        return s;
    }

    private static boolean isNumberedLine(String zh, String en) {
        if (zh != null && !zh.isEmpty() && Character.isDigit(zh.charAt(0))) {
            return true;
        }
        return en != null && !en.isEmpty() && NUMBERED_LINE_EN.matcher(en).matches();
    }

    private static boolean isLetteredLine(String zh, String en) {
        if (zh != null && !zh.isEmpty() && LETTERED_LINE_ZH.matcher(zh).matches()) {
            return true;
        }
        return en != null && !en.isEmpty() && LETTERED_LINE_EN.matcher(en).matches();
    }

    private static boolean isFerryLabel(String zh, String en) {
        if (zh != null && (zh.contains("轮船") || zh.contains("輪船") || zh.contains("轮渡") || zh.contains("輪渡")
                || zh.contains("渡轮") || zh.contains("渡輪") || zh.contains("渡船"))) {
            return true;
        }
        if (en != null) {
            String low = en.toLowerCase(Locale.ROOT);
            return low.contains("ferry") || low.contains("boat");
        }
        return false;
    }

    private static int compareNatural(String a, String b) {
        int ia = 0, ib = 0;
        int la = a.length(), lb = b.length();
        while (ia < la && ib < lb) {
            char ca = a.charAt(ia);
            char cb = b.charAt(ib);
            if (Character.isDigit(ca) && Character.isDigit(cb)) {
                int ja = ia;
                while (ja < la && Character.isDigit(a.charAt(ja))) ja++;
                int jb = ib;
                while (jb < lb && Character.isDigit(b.charAt(jb))) jb++;
                long na = parseLongSafe(a.substring(ia, ja));
                long nb = parseLongSafe(b.substring(ib, jb));
                if (na != nb) return Long.compare(na, nb);
                ia = ja;
                ib = jb;
            } else {
                char lca = Character.toLowerCase(ca);
                char lcb = Character.toLowerCase(cb);
                if (lca != lcb) return Character.compare(lca, lcb);
                ia++;
                ib++;
            }
        }
        return Integer.compare(la - ia, lb - ib);
    }

    private static long parseLongSafe(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException ignored) {
            return Long.MAX_VALUE;
        }
    }

    // ---- Deterministic 6-Mode (+Boat) Classification ----

    /**
     * Exact deterministic priority chain matching FrankRail's 303-route census (#233) and {@code LiveMtrBridge}.
     */
    public static StripTransportMode classifyMode(
            String transportModeName,
            String routeTypeName,
            Collection<String> vehicleIds,
            String routeName,
            String routeNumber
    ) {
        String tm = transportModeName == null ? "" : transportModeName.trim().toUpperCase(Locale.ROOT);
        String rt = routeTypeName == null ? "" : routeTypeName.trim().toUpperCase(Locale.ROOT);

        // 1. Native MTR Bus
        if ("BUS".equals(tm)) {
            return StripTransportMode.BUS;
        }
        // 2. FrankRail bus vehicles running on legacy invisible TRAIN/LIGHT_RAIL tracks (Y1路 / Y2路 etc.)
        if (vehicleIds != null) {
            for (String vid : vehicleIds) {
                if (vid == null) continue;
                String lower = vid.toLowerCase(Locale.ROOT);
                if (lower.contains("yutong_zk6108")
                        || lower.contains("kia_granbird")
                        || lower.contains("yutong_")
                        || lower.contains("_bus")
                        || lower.startsWith("bus_")) {
                    return StripTransportMode.BUS;
                }
            }
        }
        // 3. Airplane
        if ("AIRPLANE".equals(tm)) {
            return StripTransportMode.AIRPLANE;
        }
        // 4. Cable Car
        if ("CABLE_CAR".equals(tm)) {
            return StripTransportMode.CABLE_CAR;
        }
        // 5. Boat / Ferry
        if ("BOAT".equals(tm)) {
            return StripTransportMode.BOAT;
        }
        // 6. High-Speed Rail
        if ("HIGH_SPEED".equals(rt)) {
            return StripTransportMode.HSR;
        }
        // 7. Light Rail (with bus name guard if vehicle list was temporarily unavailable)
        if ("LIGHT_RAIL".equals(rt)) {
            String rn = routeName == null ? "" : routeName;
            String num = routeNumber == null ? "" : routeNumber.trim().toUpperCase(Locale.ROOT);
            if (rn.contains("公交") || rn.startsWith("Y1路") || rn.startsWith("Y2路")
                    || "Y1".equals(num) || "Y2".equals(num)) {
                return StripTransportMode.BUS;
            }
            return StripTransportMode.LIGHT_RAIL;
        }
        // 8. Default: Metro
        return StripTransportMode.METRO;
    }

    /**
     * Detects circular / loop routes even when MTR's {@code circularState} is left as {@code NONE}
     * (28 of 29 loop routes on FrankRail have {@code circularState == NONE} with {@code first == last} or loop name).
     */
    public static boolean isCircularRoute(String circularStateName, List<StripStop> stops, String routeName) {
        if (circularStateName != null) {
            String cs = circularStateName.trim().toUpperCase(Locale.ROOT);
            if ("CLOCKWISE".equals(cs) || "ANTICLOCKWISE".equals(cs)) {
                return true;
            }
        }
        if (stops != null && stops.size() >= 3) {
            StripStop first = stops.get(0);
            StripStop last = stops.get(stops.size() - 1);
            if (first.stationId() != 0L && first.stationId() == last.stationId()) {
                return true;
            }
            if (!first.nameZh().isEmpty() && first.nameZh().equals(last.nameZh())) {
                return true;
            }
        }
        if (routeName != null && !routeName.isBlank()) {
            String lower = routeName.toLowerCase(Locale.ROOT);
            if (routeName.contains("环") || routeName.contains("環")
                    || routeName.contains("内圈") || routeName.contains("外圈")
                    || routeName.contains("内环") || routeName.contains("外环")
                    || lower.contains("loop") || lower.contains("circle") || lower.contains("ring")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Resolves {@code [currentStopIndex, nextStopIndex]} honoring MTR 4.0.5 {@code Depot.getVehiclePlatformRouteInfo}
     * off-by-one semantics:
     * <ul>
     *   <li>In motion before platform entry ({@code !hasStoppingDetails && !doorsOpen}): {@code thisPlatformId} is just
     *       departed ({@code current}), {@code nextPlatformId} is upcoming ({@code next}).</li>
     *   <li>Entering platform / braking ({@code hasStoppingDetails && !doorsOpen && moving}): MTR already incremented
     *       {@code stopIndex} so {@code thisPlatformId} IS the arriving stop -> keep {@code next = thisIdx},
     *       {@code current = prev(thisIdx)} so the flashing LED stays locked on the arriving station!</li>
     *   <li>Stopped / doors open ({@code doorsOpen || (hasStoppingDetails && !moving)}): {@code current = thisIdx}
     *       (station currently dwelling at), {@code next = next(thisIdx)}.</li>
     * </ul>
     */
    public static int[] resolveStopIndices(
            List<StripStop> stops,
            long thisPlatformId,
            long nextPlatformId,
            long thisStationId,
            long nextStationId,
            boolean hasStoppingDetails,
            boolean doorsOpen,
            boolean moving,
            boolean circular
    ) {
        if (stops == null || stops.isEmpty()) {
            return new int[]{-1, -1};
        }
        int n = stops.size();
        int thisIdx = findStopIndex(stops, thisPlatformId, thisStationId);
        int nextIdx = findStopIndex(stops, nextPlatformId, nextStationId);

        // If circular route has duplicate first/last stop (idx 0 and n-1), disambiguate using neighbor
        if (circular && n >= 3 && thisIdx == 0 && nextIdx == -1 && hasStoppingDetails) {
            // Arriving back at loop terminus if previous was near end
            if (stops.get(n - 1).platformId() == thisPlatformId || stops.get(n - 1).stationId() == thisStationId) {
                thisIdx = n - 1;
            }
        }

        boolean dwelling = doorsOpen || (hasStoppingDetails && !moving);
        boolean arrivingIntoPlatform = hasStoppingDetails && !doorsOpen && moving;

        if (dwelling) {
            int cur = thisIdx >= 0 ? thisIdx : (nextIdx >= 0 ? nextIdx : 0);
            int nxt;
            if (nextIdx >= 0 && nextIdx != cur) {
                nxt = nextIdx;
            } else if (cur + 1 < n) {
                nxt = cur + 1;
            } else {
                nxt = (circular && n > 1) ? 0 : cur;
            }
            return new int[]{cur, nxt};
        }

        if (arrivingIntoPlatform && thisIdx >= 0) {
            int nxt = thisIdx;
            int cur = nxt > 0 ? (nxt - 1) : (circular && n > 1 ? n - 1 : 0);
            return new int[]{cur, nxt};
        }

        // Normal in-motion between stops: thisIdx = departed, nextIdx = upcoming
        if (thisIdx >= 0 && nextIdx >= 0) {
            // Guard against duplicated start/end stop on circular routes
            if (circular && thisIdx == 0 && nextIdx == 0 && n > 1) {
                return new int[]{0, 1};
            }
            return new int[]{thisIdx, nextIdx};
        }
        if (nextIdx >= 0) {
            int cur = Math.max(0, nextIdx - 1);
            return new int[]{cur, nextIdx};
        }
        if (thisIdx >= 0) {
            int nxt = thisIdx + 1 < n ? thisIdx + 1 : (circular && n > 1 ? 0 : thisIdx);
            return new int[]{thisIdx, nxt};
        }
        return new int[]{0, Math.min(1, n - 1)};
    }

    public static int findStopIndex(List<StripStop> stops, long platformId, long stationId) {
        if (stops == null || stops.isEmpty()) {
            return -1;
        }
        if (platformId != 0L) {
            for (int i = 0; i < stops.size(); i++) {
                if (stops.get(i).platformId() == platformId) {
                    return i;
                }
            }
        }
        if (stationId != 0L) {
            for (int i = 0; i < stops.size(); i++) {
                if (stops.get(i).stationId() == stationId) {
                    return i;
                }
            }
        }
        return -1;
    }

    /**
     * Resolves clean passenger-facing motion state from live MTR vehicle kinematics and door state.
     */
    public static MotionState resolveMotionState(
            boolean moving,
            double doorValue,
            int doorMultiplier,
            boolean hasStoppingDetails,
            long etaMillis,
            boolean continuousMovement
    ) {
        if (doorValue > 0.05 || (!moving && doorMultiplier > 0)) {
            return MotionState.DOORS_OPEN;
        }
        if (!moving) {
            return hasStoppingDetails ? MotionState.STOPPED : MotionState.HELD;
        }
        if (continuousMovement) {
            // Cable car rolls continuously through stations; mark ARRIVING when close
            if (hasStoppingDetails || (etaMillis > 0L && etaMillis <= 10_000L)) {
                return MotionState.ARRIVING;
            }
            return MotionState.IN_MOTION;
        }
        if (hasStoppingDetails || (etaMillis > 0L && etaMillis <= 8_000L)) {
            return MotionState.ARRIVING;
        }
        return MotionState.IN_MOTION;
    }

    /**
     * Matches active navigation alight station onto the live stop list (by platformId -> stationId -> clean zh name).
     */
    public static int findNavTargetStopIndex(LiveTransitRideState ride, NavOverlayContext nav) {
        if (ride == null || !ride.active() || nav == null || !nav.active() || ride.stops().isEmpty()) {
            return -1;
        }
        // Only highlight if riding the locked route OR if routeId matches or alight station is ahead on this route
        boolean routeMatches = (nav.lockedRouteId() == 0L || ride.routeId() == nav.lockedRouteId());
        List<StripStop> stops = ride.stops();
        int focus = Math.max(0, ride.focusStopIndex());

        // Search from focus forward first (handles circular/repeat stations properly!)
        for (int pass = 0; pass < 2; pass++) {
            int from = (pass == 0) ? focus : 0;
            int to = (pass == 0) ? stops.size() : focus;
            for (int i = from; i < to; i++) {
                StripStop s = stops.get(i);
                if (nav.alightPlatformId() != 0L && s.platformId() == nav.alightPlatformId()) {
                    return i;
                }
            }
        }
        if (!routeMatches && nav.alightPlatformId() != 0L) {
            return -1;
        }
        String targetNorm = normalizeStationMatch(nav.alightStationNameZh());
        for (int pass = 0; pass < 2; pass++) {
            int from = (pass == 0) ? focus : 0;
            int to = (pass == 0) ? stops.size() : focus;
            for (int i = from; i < to; i++) {
                StripStop s = stops.get(i);
                if (nav.alightStationId() != 0L && s.stationId() == nav.alightStationId()) {
                    return i;
                }
                if (!targetNorm.isEmpty() && targetNorm.equals(normalizeStationMatch(s.nameZh()))) {
                    return i;
                }
            }
        }
        return -1;
    }

    // ---- Bilingual & Airport Formatting Utilities ----

    /**
     * Splits MTR's pipe-delimited bilingual strings ({@code "14号线|Line 14||往鲤城"} or
     * {@code "铜钿城|Doondee City|Doondeezen"}) into clean {@code [zh, en]},
     * skipping parts containing Bopomofo ({@code U+3100..U+312F}).
     */
    public static String[] splitMtrBilingual(String raw) {
        if (raw == null || raw.isBlank()) {
            return new String[]{"", ""};
        }
        // Strip route-variant suffix after "||" first
        String main = raw;
        int dblPipe = main.indexOf("||");
        if (dblPipe >= 0) {
            main = main.substring(0, dblPipe);
        }
        String[] parts = main.split("\\|");
        String zh = "";
        String en = "";
        for (String p : parts) {
            String t = p == null ? "" : p.trim();
            if (t.isEmpty() || containsBopomofo(t)) continue;
            if (containsCjk(t)) {
                if (zh.isEmpty()) zh = t;
            } else {
                if (en.isEmpty()) en = t;
            }
        }
        if (zh.isEmpty() && !en.isEmpty()) {
            zh = en;
        }
        if (en.isEmpty() && !zh.isEmpty()) {
            // Try splitting "中文 English" if space-separated
            String[] spaceSplit = splitSpaceBilingual(zh);
            if (spaceSplit != null) {
                return spaceSplit;
            }
        }
        return new String[]{zh, en};
    }

    /**
     * Extracts route destination/variant hint after {@code "||"} if present (e.g. {@code "14号线|Line 14||往鲤城"} -> {@code "鲤城"}).
     */
    public static String extractPipeDestinationHint(String rawRouteName) {
        if (rawRouteName == null) return "";
        int dbl = rawRouteName.indexOf("||");
        if (dbl < 0 || dbl + 2 >= rawRouteName.length()) return "";
        String tail = rawRouteName.substring(dbl + 2).trim();
        if (tail.startsWith("往")) tail = tail.substring(1).trim();
        else if (tail.startsWith(">")) tail = tail.substring(1).trim();
        else if (tail.toLowerCase(Locale.ROOT).startsWith("to ")) tail = tail.substring(3).trim();
        return tail;
    }

    /**
     * Computes unit travel direction {@code [fwdX, fwdZ]} from MTR {@link org.mtr.core.data.PathData}'s
     * {@code getOrderedPosition1()} / {@code getOrderedPosition2()} and {@code reversePositions}.
     *
     * <p>In MTR 4.0.5, {@code getOrderedPosition1/2} are canonically sorted ({@code min -> max}),
     * so when {@code reversePositions == true} the true travel direction is {@code p2 -> p1}, not {@code p1 -> p2}.
     */
    public static double[] travelDirectionFromOrderedEndpoints(
            double p1x, double p1z, double p2x, double p2z, boolean reversePositions
    ) {
        double dx = reversePositions ? (p1x - p2x) : (p2x - p1x);
        double dz = reversePositions ? (p1z - p2z) : (p2z - p1z);
        double len = Math.hypot(dx, dz);
        if (len <= 1e-6) {
            return new double[]{0.0, 0.0};
        }
        return new double[]{dx / len, dz / len};
    }

    /** Right-hand unit vector perpendicular to forward travel {@code (fwdX, fwdZ)} in Minecraft XZ (+X East, +Z South). */
    public static double[] rightVectorXZ(double fwdX, double fwdZ) {
        return new double[]{-fwdZ, fwdX};
    }

    /**
     * Derives a clean 3-letter IATA-like airport code for the Airplane flight display (e.g. {@code LCY}, {@code IVN}, {@code DYS}).
     */
    public static String deriveAirportCode(String stationZh, String stationEn, String routeName, boolean isOrigin) {
        // 1. Check route name like "LCY-IVN", "GIA-CT2", "LCY-DDC"
        if (routeName != null) {
            String clean = routeName.split("\\|")[0].trim().toUpperCase(Locale.ROOT);
            int dash = clean.indexOf('-');
            if (dash >= 2 && dash <= 4 && clean.length() - dash - 1 >= 2 && clean.length() - dash - 1 <= 4) {
                String a = clean.substring(0, dash);
                String b = clean.substring(dash + 1);
                if (a.matches("[A-Z0-9]{2,4}") && b.matches("[A-Z0-9]{2,4}")) {
                    return isOrigin ? a : b;
                }
            }
        }
        String combined = ((stationZh == null ? "" : stationZh) + " " + (stationEn == null ? "" : stationEn)).toLowerCase(Locale.ROOT);
        if (combined.contains("鲤城机场") || combined.contains("licity airport") || combined.contains("lcy")) return "LCY";
        if (combined.contains("十六机场") || combined.contains("iven") || combined.contains("ivn")) return "IVN";
        if (combined.contains("碧坪") || combined.contains("greenfield") || combined.contains("gia")) return "GIA";
        if (combined.contains("梅友") || combined.contains("meiyou")) return "MYA";
        if (combined.contains("桃源") || combined.contains("桃园") || combined.contains("doyue") || combined.contains("dys")) return "DYS";
        if (combined.contains("南中心") || combined.contains("south center")) return "SCA";
        if (combined.contains("铜钿") || combined.contains("doondee")) return "DDC";

        // Fallback: initials of English name or first 3 uppercase chars
        if (stationEn != null && !stationEn.isBlank()) {
            StringBuilder sb = new StringBuilder();
            for (String w : stationEn.trim().split("[\\s·-]+")) {
                if (!w.isEmpty() && Character.isLetterOrDigit(w.charAt(0))) {
                    sb.append(Character.toUpperCase(w.charAt(0)));
                }
                if (sb.length() == 3) break;
            }
            if (sb.length() >= 2) return sb.toString();
        }
        return isOrigin ? "DEP" : "ARR";
    }

    public static String normalizeStationMatch(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String s = splitMtrBilingual(raw)[0].trim();
        if (s.endsWith("站") && s.length() > 2) {
            s = s.substring(0, s.length() - 1);
        }
        return s.toLowerCase(Locale.ROOT);
    }

    private static String[] splitSpaceBilingual(String text) {
        int lastCjk = -1;
        for (int i = 0; i < text.length(); i++) {
            if (isCjk(text.charAt(i))) lastCjk = i;
        }
        if (lastCjk < 0 || lastCjk >= text.length() - 1) return null;
        int sp = text.indexOf(' ', lastCjk);
        if (sp > 0 && sp < text.length() - 1) {
            String cjk = text.substring(0, sp).trim();
            String lat = text.substring(sp + 1).trim();
            if (!cjk.isEmpty() && !lat.isEmpty() && !containsCjk(lat) && !containsBopomofo(lat)) {
                return new String[]{cjk, lat};
            }
        }
        return null;
    }

    private static int clampIdx(int idx, int size) {
        if (size <= 0) return -1;
        if (idx < 0) return 0;
        if (idx >= size) return size - 1;
        return idx;
    }

    private static boolean containsCjk(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (isCjk(s.charAt(i))) return true;
        }
        return false;
    }

    private static boolean isCjk(char c) {
        return (c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF);
    }

    private static boolean containsBopomofo(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x3100 && c <= 0x312F) return true;
        }
        return false;
    }
}
