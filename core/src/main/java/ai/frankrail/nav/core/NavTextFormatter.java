package ai.frankrail.nav.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java bilingual road formatter and client-side EN/ZH text localizer.
 *
 * <p>Works without requiring a server restart: enriches bare Chinese road names from
 * {@code S2C_NAV_STATE} or server-spawned 3D virtual billboards using the loaded {@link NavGraph}
 * dictionary, formats roads bilingually ({@code 中文 EN}), and localizes summaries, route card
 * labels, turn prompts, transit prompts, and 3D world-space signs into {@code zh_cn} or {@code en_us}.
 */
public final class NavTextFormatter {

    /**
     * Authoritative in-world sign overrides where older compiled graphs held generic pinyin fallbacks.
     */
    private static final Map<String, String> OFFICIAL_ROAD_EN_OVERRIDES = Map.of(
            "乡山道", "Shiangsai Drv",
            "丽乡山径", "Leeshiangsai Path"
    );

    private static final Pattern BILLBOARD_TURN_PATTERN = Pattern.compile(
            "^(\\S+)\\s+(\\d+)\\s*m\\s+([^·]+?)\\s*·\\s*(.+)$"
    );

    private static final Pattern ZH_DISTANCE_TURN_PATTERN = Pattern.compile(
            "^前方\\s+(\\d+(?:\\.\\d+)?)\\s*(m|km|米|公里)\\s+([^→·]+?)(?:\\s*([→·])\\s*(.+))?$"
    );

    private static final Pattern ZH_STATION_APPROACH_PATTERN = Pattern.compile(
            "^前方\\s+(\\d+(?:\\.\\d+)?)\\s*(m|km|米|公里)\\s+到达\\s+(.+)$"
    );

    private static final Pattern ZH_ENTER_TUNNEL_PATTERN = Pattern.compile(
            "^前方\\s+(\\d+(?:\\.\\d+)?)\\s*(m|km|米|公里)\\s+进入\\s+(.+)$"
    );

    private static final Pattern ZH_ROAD_END_PATTERN = Pattern.compile(
            "^车行道到此为止\\s*·\\s*步行\\s+(\\d+(?:\\.\\d+)?)\\s*(m|km|米|公里)\\s+到\\s+(.+)$"
    );

    private static final Pattern ZH_IMMEDIATE_TURN_PATTERN = Pattern.compile(
            "^立即([^·→]+?)(?:\\s*[·→]\\s*(.+))?$"
    );

    private static final Pattern ZH_STRAIGHT_PATTERN = Pattern.compile(
            "^沿当前道路直行\\s+(\\d+(?:\\.\\d+)?)\\s*(m|km|米|公里)$"
    );

    private static final Pattern ZH_CONTINUE_ON_ROAD_PATTERN = Pattern.compile(
            "^沿\\s+(.+?)\\s+直行\\s+(\\d+(?:\\.\\d+)?)\\s*(m|km|米|公里)$"
    );

    private static final Pattern ZH_NEXT_JUNCTION_PATTERN = Pattern.compile(
            "^下一路口：(.+?)(?:进入\\s+(.+))?$"
    );

    private static final Pattern STATION_EXIT_SUFFIX = Pattern.compile(
            "^(.+?)(?:站)?\\s+([A-Za-z0-9]+)\\s*口$"
    );

    private static final Pattern REMAINING_STOPS_PATTERN = Pattern.compile(
            "剩余\\s*(\\d+)\\s*站"
    );

    private NavTextFormatter() {
    }

    /**
     * Rounds live display distances (P2): 10m steps above 100m, 5m steps above 30m, 1m steps below.
     */
    public static double roundDisplayDistanceM(double meters) {
        if (Double.isNaN(meters) || meters <= 0.0) {
            return 0.0;
        }
        if (meters > 100.0) {
            return Math.round(meters / 10.0) * 10.0;
        }
        if (meters > 30.0) {
            return Math.round(meters / 5.0) * 5.0;
        }
        return Math.round(meters);
    }

    /**
     * Formats a road name bilingually as {@code "中文 EN"} when both distinct non-empty names exist.
     * Never duplicates when equal (case-insensitive) or when one already contains the other.
     */
    public static String formatBilingualRoad(String nameZh, String nameEn) {
        String zh = nameZh == null ? "" : nameZh.trim();
        String en = resolveRoadEn(zh, nameEn);
        if (zh.isEmpty()) {
            return en;
        }
        if (en.isEmpty()) {
            return zh;
        }
        String zhLow = zh.toLowerCase(Locale.ROOT);
        String enLow = en.toLowerCase(Locale.ROOT);
        if (zhLow.equals(enLow) || zhLow.contains(enLow)) {
            return zh;
        }
        if (enLow.contains(zhLow)) {
            return en;
        }
        return zh + " " + en;
    }

    /**
     * Resolves the authoritative English road name, applying verified in-world sign overrides.
     */
    public static String resolveRoadEn(String nameZh, String rawNameEn) {
        String zh = nameZh == null ? "" : nameZh.trim();
        if (!zh.isEmpty()) {
            String override = OFFICIAL_ROAD_EN_OVERRIDES.get(zh);
            if (override != null) {
                return override;
            }
        }
        return rawNameEn == null ? "" : rawNameEn.trim();
    }

    public static String formatDistance(double meters, boolean zh) {
        if (Double.isNaN(meters) || meters < 0.0) {
            return "0m";
        }
        if (meters < 1000.0) {
            return Math.round(meters) + "m";
        }
        double km = meters / 1000.0;
        if (km >= 100.0) {
            return zh ? (Math.round(km) + " 公里") : (Math.round(km) + " km");
        }
        return zh
                ? String.format(Locale.ROOT, "%.1f 公里", km)
                : String.format(Locale.ROOT, "%.1f km", km);
    }

    public static String formatDuration(double seconds, boolean zh) {
        long s = Math.max(1L, Math.round(seconds));
        if (s < 60) {
            return zh ? ("约 " + s + " 秒") : ("~" + s + "s");
        }
        long mins = s / 60;
        long remS = s % 60;
        if (mins >= 60) {
            long hrs = mins / 60;
            long remM = mins % 60;
            if (remM == 0) {
                return zh ? ("约 " + hrs + " 小时") : ("~" + hrs + "h");
            }
            return zh ? ("约 " + hrs + " 小时 " + remM + " 分") : ("~" + hrs + "h " + remM + "m");
        }
        if (remS >= 10) {
            return zh ? ("约 " + mins + " 分 " + remS + " 秒") : ("~" + mins + "m " + remS + "s");
        }
        return zh ? ("约 " + mins + " 分钟") : ("~" + mins + "m");
    }

    public static String stripTransitTitlePrefix(String rawTitle) {
        if (rawTitle == null || rawTitle.isBlank()) {
            return "";
        }
        String clean = rawTitle.trim();
        if (clean.startsWith("乘坐 ")) {
            clean = clean.substring(3).trim();
        } else if (clean.startsWith("乘坐")) {
            clean = clean.substring(2).trim();
        }
        int parenIdx = clean.indexOf('（');
        if (parenIdx > 0) {
            clean = clean.substring(0, parenIdx).trim();
        }
        return clean;
    }

    /**
     * Picks the active {@link NavLeg} for transit stages (P0-5):
     * <ol>
     *   <li>Matches the transit leg whose {@code titleZh} (or stripped line name) appears in raw server primary/secondary text.</li>
     *   <li>Otherwise uses {@code sessionCurrentLegIndex} if it points to a transit leg.</li>
     *   <li>Fallback: first transit leg in the route.</li>
     * </ol>
     */
    public static NavLeg selectActiveTransitLeg(
            NavRoute route,
            String rawPrimaryZh,
            String rawSecondaryZh,
            int sessionCurrentLegIndex
    ) {
        if (route == null || route.legs() == null || route.legs().isEmpty()) {
            return null;
        }
        String combined = ((rawPrimaryZh == null ? "" : rawPrimaryZh) + " "
                + (rawSecondaryZh == null ? "" : rawSecondaryZh)).trim();
        if (!combined.isEmpty()) {
            // Prefer exact titleZh match first, then stripped line name match
            for (NavLeg leg : route.legs()) {
                if (leg.kind() != NavLeg.LegKind.TRANSIT) continue;
                String rawTitle = leg.titleZh().trim();
                if (!rawTitle.isEmpty() && combined.contains(rawTitle)) {
                    return leg;
                }
            }
            for (NavLeg leg : route.legs()) {
                if (leg.kind() != NavLeg.LegKind.TRANSIT) continue;
                String lineName = stripTransitTitlePrefix(leg.titleZh());
                if (!lineName.isEmpty() && combined.contains(lineName)) {
                    return leg;
                }
            }
            // Also check alighting station name match (e.g. "下一站 梅友机场站 · 请准备下车")
            for (NavLeg leg : route.legs()) {
                if (leg.kind() != NavLeg.LegKind.TRANSIT) continue;
                if (leg.alightExit() != null && !leg.alightExit().stationNameZh().isBlank()) {
                    if (combined.contains(leg.alightExit().stationNameZh())) {
                        return leg;
                    }
                }
            }
        }
        if (sessionCurrentLegIndex >= 0 && sessionCurrentLegIndex < route.legs().size()) {
            NavLeg atIdx = route.legs().get(sessionCurrentLegIndex);
            if (atIdx.kind() == NavLeg.LegKind.TRANSIT) {
                return atIdx;
            }
        }
        return firstTransitLeg(route);
    }

    /**
     * Parses remaining stop count from raw server transit text (P0-5):
     * {@code 剩余 N 站} -> N; {@code 下一站} or {@code 准备下车} -> 1; else {@code fallback}.
     */
    public static int parseRemainingStops(String rawPrimaryZh, String rawSecondaryZh, int fallback) {
        String p = rawPrimaryZh == null ? "" : rawPrimaryZh;
        String s = rawSecondaryZh == null ? "" : rawSecondaryZh;
        Matcher m1 = REMAINING_STOPS_PATTERN.matcher(p);
        if (m1.find()) {
            try {
                return Math.max(1, Integer.parseInt(m1.group(1)));
            } catch (NumberFormatException ignored) {
            }
        }
        Matcher m2 = REMAINING_STOPS_PATTERN.matcher(s);
        if (m2.find()) {
            try {
                return Math.max(1, Integer.parseInt(m2.group(1)));
            } catch (NumberFormatException ignored) {
            }
        }
        if (p.contains("下一站") || p.contains("准备下车") || s.contains("下一站")) {
            return 1;
        }
        return fallback;
    }

    /**
     * Builds the complete on-board stop bar list = intermediate stops + alighting station (P0-5),
     * preventing off-by-one stop highlights and early-alight prompts on 2-stop rides.
     */
    public static List<String> buildOnBoardStopList(NavLeg transitLeg) {
        if (transitLeg == null || transitLeg.kind() != NavLeg.LegKind.TRANSIT) {
            return List.of();
        }
        List<String> stops = new ArrayList<>();
        for (String st : transitLeg.intermediateStops()) {
            if (st != null && !st.isBlank()) {
                stops.add(st.trim());
            }
        }
        if (transitLeg.alightExit() != null && !transitLeg.alightExit().stationNameZh().isBlank()) {
            String alight = transitLeg.alightExit().stationNameZh().trim();
            String alightNorm = alight.endsWith("站") ? alight.substring(0, alight.length() - 1) : alight;
            boolean alreadyLast = false;
            if (!stops.isEmpty()) {
                String last = stops.get(stops.size() - 1);
                String lastNorm = last.endsWith("站") ? last.substring(0, last.length() - 1) : last;
                if (lastNorm.equals(alightNorm)) {
                    alreadyLast = true;
                }
            }
            if (!alreadyLast) {
                stops.add(alight);
            }
        }
        return Collections.unmodifiableList(stops);
    }

    /**
     * Returns {@code true} if a server-spawned virtual 3D entity should be REMOVED on the client (P0-1):
     * removes wrong-way billboarded {@code ❯}/{@code ❯❯} chevrons and mis-anchored turn billboards,
     * while KEEPING station and destination beacons ({@code 由此进站}, {@code 候车站台}, {@code 下车出站},
     * {@code 目的地}, {@code ▼}).
     */
    public static boolean shouldRemoveVirtual3dEntity(String rawServerText) {
        if (rawServerText == null || rawServerText.isBlank()) {
            return false;
        }
        String t = rawServerText.trim();
        if ("❯".equals(t) || "❯❯".equals(t)) {
            return true;
        }
        // Explicitly preserve portal & destination beacons
        if (t.startsWith("由此进站") || t.startsWith("候车站台") || t.startsWith("下车出站")
                || t.startsWith("目的地") || t.startsWith("▼")
                || t.startsWith("Enter here") || t.startsWith("Platform")
                || t.startsWith("Alight & exit") || t.startsWith("Destination")) {
            return false;
        }
        return is3dTurnBillboard(t);
    }

    /**
     * Immutable lookup table built once from {@link NavGraph} to enrich server Chinese road/station/line names.
     */
    public static final class BilingualLookup {
        public static final BilingualLookup EMPTY = new BilingualLookup(Map.of(), Map.of(), Map.of());

        private final Map<String, String> roadZhToBilingual;
        private final Map<String, String> stationZhToEn;
        private final Map<String, String> routeZhToEn;

        private BilingualLookup(
                Map<String, String> roadZhToBilingual,
                Map<String, String> stationZhToEn,
                Map<String, String> routeZhToEn
        ) {
            this.roadZhToBilingual = roadZhToBilingual;
            this.stationZhToEn = stationZhToEn;
            this.routeZhToEn = routeZhToEn;
        }

        public static BilingualLookup fromGraph(NavGraph graph) {
            Map<String, String> roads = new HashMap<>();
            for (Map.Entry<String, String> ov : OFFICIAL_ROAD_EN_OVERRIDES.entrySet()) {
                roads.put(ov.getKey(), formatBilingualRoad(ov.getKey(), ov.getValue()));
            }
            if (graph == null) {
                return new BilingualLookup(Collections.unmodifiableMap(roads), Map.of(), Map.of());
            }
            for (RoadEdge edge : graph.edges()) {
                if (edge == null) continue;
                String zh = edge.nameZh().trim();
                if (zh.isEmpty()) continue;
                String en = resolveRoadEn(zh, edge.nameEn());
                if (!en.isEmpty()) {
                    roads.putIfAbsent(zh, formatBilingualRoad(zh, en));
                }
            }
            Map<String, String> stations = new HashMap<>();
            for (StationExit ex : graph.exits()) {
                if (ex == null) continue;
                String zh = ex.stationNameZh().trim();
                String en = ex.stationNameEn().trim();
                if (!zh.isEmpty() && !en.isEmpty()) {
                    stations.putIfAbsent(zh, en);
                    if (zh.endsWith("站")) {
                        stations.putIfAbsent(zh.substring(0, zh.length() - 1), en);
                    }
                }
            }
            Map<String, String> routes = new HashMap<>();
            for (TransitRoute rt : graph.transitRoutes()) {
                if (rt == null) continue;
                String zh = rt.routeNameZh().trim();
                String en = rt.routeNameEn().trim();
                if (!zh.isEmpty() && !en.isEmpty()) {
                    routes.putIfAbsent(zh, en);
                }
            }
            return new BilingualLookup(
                    Collections.unmodifiableMap(roads),
                    Collections.unmodifiableMap(stations),
                    Collections.unmodifiableMap(routes)
            );
        }

        public String enrichRoadName(String raw) {
            if (raw == null || raw.isBlank()) {
                return "";
            }
            String trimmed = raw.trim();
            String mapped = roadZhToBilingual.get(trimmed);
            if (mapped != null) {
                return mapped;
            }
            String ov = OFFICIAL_ROAD_EN_OVERRIDES.get(trimmed);
            if (ov != null) {
                return formatBilingualRoad(trimmed, ov);
            }
            return trimmed;
        }

        public String formatPlace(String raw, boolean zh) {
            if (raw == null || raw.isBlank()) {
                return zh ? "目的地" : "Destination";
            }
            String trimmed = raw.trim();
            if ("目的地".equals(trimmed)) return zh ? "目的地" : "Destination";
            if ("起点".equals(trimmed)) return zh ? "起点" : "Start";
            if ("当前位置".equals(trimmed)) return zh ? "当前位置" : "Current Location";
            if ("前方道路".equals(trimmed)) return zh ? "前方道路" : "Road ahead";
            if ("当前道路".equals(trimmed)) return zh ? "当前道路" : "This road";
            if ("前方步道".equals(trimmed) || "步行道".equals(trimmed)) return zh ? trimmed : "Footpath";
            if ("车站进站口".equals(trimmed)) return zh ? trimmed : "Station Entrance";
            if ("目的车站".equals(trimmed)) return zh ? trimmed : "Destination Station";

            String roadBi = roadZhToBilingual.get(trimmed);
            if (roadBi != null) {
                return roadBi;
            }

            // Station + Exit pattern: "鲤城站 C1口" / "桃深潭 A1口"
            Matcher em = STATION_EXIT_SUFFIX.matcher(trimmed);
            if (em.matches()) {
                String stBase = em.group(1).trim();
                String code = em.group(2).trim();
                String stEn = lookupStationEn(stBase);
                if (zh) {
                    return trimmed;
                }
                String stLabel = stBase.endsWith("站") ? stBase : stBase + "站";
                if (!stEn.isEmpty()) {
                    return "Exit " + code + " · " + stLabel + " " + stEn;
                }
                return "Exit " + code + " · " + stLabel;
            }

            // Station name: "桃深潭站" or "桃深潭"
            String stEn = lookupStationEn(trimmed);
            if (!stEn.isEmpty()) {
                if (zh) {
                    return trimmed;
                }
                return formatBilingualRoad(trimmed, stEn);
            }

            return trimmed;
        }

        /**
         * Formats a station exit with exit code first in English ({@code "Exit B1 · 鲤城站 Li City"})
         * per P0-3 / P0-6, or natural Chinese ({@code "鲤城站 B1口"}).
         */
        public String formatStationExitCodeFirst(StationExit exit, boolean zh) {
            if (exit == null) {
                return zh ? "车站" : "Station";
            }
            if (zh) {
                return exit.displayLabelZh();
            }
            String stZh = exit.stationNameZh().trim();
            String stEn = exit.stationNameEn().trim();
            if (stEn.isEmpty() && !stZh.isEmpty()) {
                stEn = lookupStationEn(stZh);
            }
            String stLabel = formatBilingualRoad(stZh.isEmpty() ? "" : (stZh.endsWith("站") ? stZh : stZh + "站"), stEn);
            if (stLabel.isEmpty()) {
                stLabel = "Station";
            }
            String code = exit.exitCode().trim();
            if (code.isEmpty() || "MAIN".equalsIgnoreCase(code)) {
                return stLabel;
            }
            return "Exit " + code + " · " + stLabel;
        }

        public String formatStationExit(StationExit exit, boolean zh) {
            return formatStationExitCodeFirst(exit, zh);
        }

        public String formatTransitLine(String rawTitle, TransitMode mode, boolean zh) {
            if (rawTitle == null || rawTitle.isBlank()) {
                return mode != null ? mode.label(zh) : (zh ? "公共交通" : "Transit");
            }
            String clean = stripTransitTitlePrefix(rawTitle);
            String en = routeZhToEn.get(clean);
            if (!zh) {
                if (en != null && !en.isEmpty() && !en.equalsIgnoreCase(clean)) {
                    return formatBilingualRoad(clean, en);
                }
                if (clean.endsWith("号线")) {
                    String num = clean.substring(0, clean.length() - 2).trim();
                    if (!num.isEmpty()) {
                        return clean + " Line " + num;
                    }
                }
            }
            return clean;
        }

        private String lookupStationEn(String rawStation) {
            String s = rawStation == null ? "" : rawStation.trim();
            if (s.isEmpty()) return "";
            String direct = stationZhToEn.get(s);
            if (direct != null) return direct;
            if (s.endsWith("站") && s.length() > 1) {
                String stripped = stationZhToEn.get(s.substring(0, s.length() - 1));
                if (stripped != null) return stripped;
            }
            return "";
        }
    }

    // ---- Route Summary & Card Labels ----

    public static String formatRouteSummary(NavRoute route, BilingualLookup lookup, boolean zh) {
        if (route == null) {
            return "";
        }
        return formatRouteSummaryWithTotals(route, route.totalDurationSec(), route.totalDistanceM(), lookup, zh);
    }

    public static String formatRouteSummaryWithTotals(
            NavRoute route,
            double durationSec,
            double distanceM,
            BilingualLookup lookup,
            boolean zh
    ) {
        if (route == null) {
            return "";
        }
        BilingualLookup dict = lookup == null ? BilingualLookup.EMPTY : lookup;
        String dur = formatDuration(durationSec, zh);
        String dist = formatDistance(distanceM, zh);

        List<String> transitLines = new ArrayList<>();
        String mainRoad = "";
        boolean hasDrive = false;
        boolean hasWalk = false;

        for (NavLeg leg : route.legs()) {
            if (leg.kind() == NavLeg.LegKind.TRANSIT) {
                transitLines.add(dict.formatTransitLine(leg.titleZh(), leg.transitMode(), zh));
            } else {
                if (leg.kind() == NavLeg.LegKind.DRIVE) hasDrive = true;
                if (leg.kind() == NavLeg.LegKind.WALK) hasWalk = true;
                if (mainRoad.isEmpty()) {
                    mainRoad = extractRoadFromLeg(leg, dict);
                }
            }
        }

        String tag;
        if (!transitLines.isEmpty()) {
            tag = String.join(" → ", transitLines);
        } else if (!mainRoad.isEmpty()) {
            tag = (zh ? "经 " : "via ") + mainRoad;
        } else if (hasDrive) {
            tag = zh ? "地面驾车" : "Drive";
        } else if (hasWalk) {
            tag = zh ? "全程步行" : "Walk";
        } else {
            tag = "";
        }

        return tag.isEmpty() ? (dur + " · " + dist) : (dur + " · " + dist + " · " + tag);
    }

    public static String formatRouteLabel(NavRoute route, int index, boolean zh) {
        String raw = route == null ? "" : route.labelZh().trim();
        if (zh) {
            return raw.isEmpty() ? ("方案 " + (index + 1)) : raw;
        }
        if (raw.contains("已在附近")) return "Nearby";
        if (raw.contains("最少步行")) return "Least Walk";
        if (raw.contains("需越野大轮")) return "Off-Road Route";
        if (raw.contains("最快驾车")) return "Fastest Drive";
        if (raw.contains("最快步行")) return "Fastest Walk";
        if (raw.contains("最快到达")) return "Fastest";
        if (raw.contains("纯地面驾车")) return "Drive Only";
        if (raw.contains("纯步行直达")) return "Walk Only";
        if (raw.contains("主干道优先")) return "Main Roads";
        if (raw.contains("绕行")) return "Alternative";
        if (raw.contains("漫步")) return "Alt Walk";
        if (raw.contains("少换乘")) return "Fewer Transfers";
        if (raw.contains("直达线路")) return "Direct Transit";
        if (raw.contains("换乘方案")) return "Alt Transit";
        if (raw.contains("公共交通")) return "Transit";
        if (raw.startsWith("推荐")) return "Fastest";
        if (raw.startsWith("备选")) return "Alternative";
        return index == 0 ? "Fastest" : ("Option " + (index + 1));
    }

    /**
     * Formats the Full View "Then ..." preview pill using live {@code nextTurn} and {@code turnAfterNext}
     * from {@link NavSession} (P0-2) instead of always returning the first turn of the trip.
     */
    public static String formatNextManeuverHint(
            NavRoute route,
            NavStage stage,
            TurnInstruction nextTurn,
            TurnInstruction turnAfterNext,
            int currentLegIndex,
            BilingualLookup lookup,
            boolean zh
    ) {
        if (route == null || route.legs() == null || route.legs().isEmpty()) {
            return "";
        }
        BilingualLookup dict = lookup == null ? BilingualLookup.EMPTY : lookup;
        if (turnAfterNext != null && turnAfterNext.action() != TurnAction.STRAIGHT
                && turnAfterNext.action() != TurnAction.ARRIVE) {
            String target = NavTurnSimplifier.isPlaceholderOrBlank(turnAfterNext.roadOrTargetZh())
                    ? "" : dict.formatPlace(turnAfterNext.roadOrTargetZh(), zh);
            if (turnAfterNext.action() == TurnAction.TUNNEL_DOWN && !target.isEmpty()) {
                return zh ? ("进入 " + target) : ("Enter " + target);
            }
            return target.isEmpty()
                    ? turnAfterNext.action().label(zh)
                    : (turnAfterNext.action().label(zh) + " · " + target);
        }
        int legIdx = Math.max(0, Math.min(currentLegIndex, route.legs().size() - 1));
        if (legIdx + 1 < route.legs().size()) {
            NavLeg nextLeg = route.legs().get(legIdx + 1);
            if (nextLeg.kind() == NavLeg.LegKind.TRANSIT) {
                String line = dict.formatTransitLine(nextLeg.titleZh(), nextLeg.transitMode(), zh);
                return zh ? ("乘坐 " + line) : ("take " + line);
            }
            if (nextLeg.kind() == NavLeg.LegKind.WALK) {
                return zh ? "步行前往目的地" : "walk to destination";
            }
        }
        return "";
    }

    public static String formatNextManeuverHint(NavRoute route, NavStage stage, BilingualLookup lookup, boolean zh) {
        return formatNextManeuverHint(route, stage, null, null, 0, lookup, zh);
    }

    // ---- HUD Primary & Secondary Localization ----

    public static String localizePrimaryText(
            NavStage stage,
            TurnAction action,
            String rawPrimaryZh,
            double distToNextTurnM,
            NavRoute activeRoute,
            String destName,
            int remainingStops,
            BilingualLookup lookup,
            boolean zh
    ) {
        return localizePrimaryText(stage, action, rawPrimaryZh, "", distToNextTurnM,
                activeRoute, -1, destName, remainingStops, lookup, zh);
    }

    public static String localizePrimaryText(
            NavStage stage,
            TurnAction action,
            String rawPrimaryZh,
            String rawSecondaryZh,
            double distToNextTurnM,
            NavRoute activeRoute,
            int sessionCurrentLegIndex,
            String destName,
            int remainingStops,
            BilingualLookup lookup,
            boolean zh
    ) {
        BilingualLookup dict = lookup == null ? BilingualLookup.EMPTY : lookup;
        String raw = rawPrimaryZh == null ? "" : rawPrimaryZh.trim();
        String placeDest = dict.formatPlace(destName, zh);

        // P0-3: Return "Arrived" ONLY when stage == ARRIVED (NEVER on action == TurnAction.ARRIVE!)
        if (stage == NavStage.ARRIVED) {
            return zh ? ("已到达 " + placeDest) : ("Arrived at " + placeDest);
        }

        // Wrong-way detection
        if (action == TurnAction.U_TURN && raw.contains("方向相反")) {
            return zh ? "当前行驶方向相反，请在安全处掉头" : "Wrong direction — make a safe U-turn";
        }

        // P0-8: Road-end walk prompt
        Matcher mRoadEnd = ZH_ROAD_END_PATTERN.matcher(raw);
        if (mRoadEnd.matches()) {
            double d = distToNextTurnM > 0.5 ? distToNextTurnM : parseDistanceMeters(mRoadEnd.group(1), mRoadEnd.group(2));
            String distStr = formatDistance(Math.max(1.0, d), zh);
            String target = dict.formatPlace(mRoadEnd.group(3).trim(), zh);
            return zh
                    ? ("车行道到此为止 · 步行 " + distStr + " 到 " + target)
                    : ("Road ends here · walk " + distStr + " to " + target);
        }

        // Transit stages (P0-5: pick matching active transit leg!)
        if (stage == NavStage.ENTERING_STATION) {
            NavLeg transitLeg = selectActiveTransitLeg(activeRoute, raw, rawSecondaryZh, sessionCurrentLegIndex);
            // In-station transfer or inside-station platform guidance (never overwrite with gate prompt!)
            if (raw.startsWith("下车后换乘") || raw.startsWith("前往 ")) {
                if (zh) {
                    return raw;
                }
                boolean isXfer = raw.startsWith("下车后换乘");
                String platLabel = transitLeg != null
                        ? PlatformGuidanceInfo.formatPlatformLabelEn(transitLeg.boardPlatformName())
                        : "Platform";
                String line = transitLeg != null
                        ? dict.formatTransitLine(transitLeg.titleZh(), transitLeg.transitMode(), false)
                        : "Transit";
                String term = (transitLeg != null && !transitLeg.terminusNameZh().isEmpty())
                        ? (" (to " + dict.formatPlace(transitLeg.terminusNameZh(), false) + ")") : "";
                return isXfer
                        ? ("Transfer · To " + platLabel + " · " + line + term)
                        : ("To " + platLabel + " · " + line + term);
            }
            StationExit entryEx = transitLeg != null ? transitLeg.entryExit() : null;
            String exitLabel = entryEx != null ? dict.formatStationExitCodeFirst(entryEx, zh) : extractBetween(raw, "请从 ", " ");
            if (exitLabel.isEmpty()) exitLabel = zh ? "车站进站口" : "Station Entrance";
            FareControl fc = entryEx != null ? entryEx.fareControl() : inferFareControl(raw);
            if (zh) {
                return switch (fc) {
                    case GATED -> "请从 " + exitLabel + " 刷卡过闸进站";
                    case VALIDATOR_ONLY -> "请从 " + exitLabel + " 进站并在刷卡器打卡";
                    case GATELESS -> "请从 " + exitLabel + " 直接进站（免闸机）";
                };
            }
            return switch (fc) {
                case GATED -> "Enter " + exitLabel + " via gates";
                case VALIDATOR_ONLY -> "Enter " + exitLabel + " & tap card";
                case GATELESS -> "Enter " + exitLabel + " (no gates)";
            };
        }

        if (stage == NavStage.WAITING_PLATFORM) {
            NavLeg transitLeg = selectActiveTransitLeg(activeRoute, raw, rawSecondaryZh, sessionCurrentLegIndex);
            String line = transitLeg != null
                    ? dict.formatTransitLine(transitLeg.titleZh(), transitLeg.transitMode(), zh)
                    : dict.formatTransitLine(extractAfter(raw, "·"), null, zh);
            if (raw.contains("暂无后续班次")) {
                return zh ? ("当前线路暂无后续班次 · " + line) : ("No remaining service · " + line);
            }
            if (raw.contains("已错过上一班")) {
                return zh ? ("已错过上一班，已为您改导同站下一班 · " + line)
                        : ("Missed previous train · Next departure on " + line);
            }
            return zh ? ("站台候车 · " + line) : ("Wait at platform · " + line);
        }

        if (stage == NavStage.ON_BOARD) {
            NavLeg transitLeg = selectActiveTransitLeg(activeRoute, raw, rawSecondaryZh, sessionCurrentLegIndex);
            String line = transitLeg != null
                    ? dict.formatTransitLine(transitLeg.titleZh(), transitLeg.transitMode(), zh)
                    : (zh ? "列车" : "Train");
            String alightName = (transitLeg != null && transitLeg.alightExit() != null)
                    ? dict.formatPlace(transitLeg.alightExit().stationNameZh() + "站", zh)
                    : dict.formatPlace(destName, zh);
            int parsedStops = parseRemainingStops(raw, rawSecondaryZh, remainingStops);
            if (action == TurnAction.EXIT_STATION || parsedStops == 1 || raw.contains("准备下车")) {
                return zh ? ("下一站 " + alightName + " · 请准备下车")
                        : ("Next stop: " + alightName + " · Alight");
            }
            int stops = Math.max(1, parsedStops);
            return zh ? ("正在乘坐 " + line + " · 剩余 " + stops + " 站")
                    : ("On " + line + " · " + stops + " stops left");
        }

        // Road stages (Driving / Walking)
        // 1. Continue on named road: "沿 <road> 直行 <dist>"
        Matcher mCont = ZH_CONTINUE_ON_ROAD_PATTERN.matcher(raw);
        if (mCont.matches()) {
            String roadRaw = mCont.group(1).trim();
            String roadBi = dict.enrichRoadName(roadRaw);
            double d = distToNextTurnM > 0.5 ? distToNextTurnM : parseDistanceMeters(mCont.group(2), mCont.group(3));
            String distStr = formatDistance(Math.max(10.0, d), zh);
            return zh ? ("沿 " + roadBi + " 直行 " + distStr) : ("Continue on " + roadBi + " · " + distStr);
        }

        // 2. P0-3 Station approach without separator: "前方 120m 到达 鲤城站 B1口"
        Matcher mStationApp = ZH_STATION_APPROACH_PATTERN.matcher(raw);
        if (mStationApp.matches()) {
            String targetRaw = mStationApp.group(3).trim();
            if (targetRaw.startsWith("·")) targetRaw = targetRaw.substring(1).trim();
            double d = distToNextTurnM > 0.5 ? distToNextTurnM : parseDistanceMeters(mStationApp.group(1), mStationApp.group(2));
            String distStr = formatDistance(Math.max(1.0, d), zh);
            String targetFmt = dict.formatPlace(targetRaw, zh);
            if (STATION_EXIT_SUFFIX.matcher(targetRaw).matches()) {
                return zh ? ("前方 " + distStr + " 到达 " + targetRaw) : ("In " + distStr + " · " + targetFmt);
            }
            if (d <= 60.0) {
                return zh ? ("前方 " + distStr + " 到达 · " + targetFmt) : ("Arriving in " + distStr + " · " + targetFmt);
            }
            return zh ? ("前方 " + distStr + " 到达 · " + targetFmt) : ("In " + distStr + " · " + targetFmt);
        }

        // 3. P0-4 Tunnel entry without "进入隧道进入": "前方 80m 进入 桃源山隧道"
        Matcher mTunnel = ZH_ENTER_TUNNEL_PATTERN.matcher(raw);
        if (mTunnel.matches()) {
            String targetRaw = mTunnel.group(3).trim();
            double d = distToNextTurnM > 0.5 ? distToNextTurnM : parseDistanceMeters(mTunnel.group(1), mTunnel.group(2));
            String distStr = formatDistance(Math.max(1.0, d), zh);
            String targetFmt = dict.formatPlace(targetRaw, zh);
            return zh ? ("前方 " + distStr + " 进入 " + targetFmt) : ("In " + distStr + " enter " + targetFmt);
        }

        // 4. Approaching arrival: "即将到达 · <dest>" or "即将到达 <Exit>"
        if (raw.startsWith("即将到达")) {
            String tail = raw.substring("即将到达".length()).trim();
            if (tail.startsWith("·")) tail = tail.substring(1).trim();
            String tgt = tail.isEmpty() ? placeDest : dict.formatPlace(tail, zh);
            return zh ? ("即将到达 · " + tgt) : ("Arriving · " + tgt);
        }

        // 5. Parse raw Chinese primary text to extract target road name accurately
        Matcher mDist = ZH_DISTANCE_TURN_PATTERN.matcher(raw);
        if (mDist.matches()) {
            String sep = mDist.group(4) == null ? "·" : mDist.group(4).trim();
            String targetRaw = mDist.group(5) == null ? "" : mDist.group(5).trim();
            String target = dict.formatPlace(targetRaw, zh);
            String actToken = mDist.group(3).trim();
            TurnAction act = "到达".equals(actToken) ? TurnAction.ARRIVE : parseActionZh(actToken, action);
            double d = distToNextTurnM > 0.5 ? distToNextTurnM : parseDistanceMeters(mDist.group(1), mDist.group(2));
            if (act == TurnAction.ARRIVE) {
                String distStr = formatDistance(Math.max(1.0, d), zh);
                String t = targetRaw.isEmpty() ? placeDest : target;
                return zh ? ("前方 " + distStr + " 到达 · " + t) : ("In " + distStr + " · " + t);
            }
            if (act == TurnAction.TUNNEL_DOWN && !targetRaw.isEmpty()) {
                String distStr = formatDistance(Math.max(1.0, d), zh);
                return zh ? ("前方 " + distStr + " 进入 " + target) : ("In " + distStr + " enter " + target);
            }
            return formatRoadTurnPrimary(act, d, target, sep, zh);
        }

        Matcher mImm = ZH_IMMEDIATE_TURN_PATTERN.matcher(raw);
        if (mImm.matches()) {
            String actPart = mImm.group(1).trim();
            String targetRaw = mImm.group(2) == null ? "" : mImm.group(2).trim();
            if (actPart.startsWith("进入 ")) {
                String tgt = dict.formatPlace(actPart.substring(3).trim(), zh);
                return zh ? ("立即进入 " + tgt) : ("Enter " + tgt);
            }
            String target = dict.formatPlace(targetRaw, zh);
            TurnAction act = parseActionZh(actPart, action);
            if (act == TurnAction.TUNNEL_DOWN && !targetRaw.isEmpty()) {
                return zh ? ("立即进入 " + target) : ("Enter " + target);
            }
            return formatRoadTurnPrimary(act, Math.min(distToNextTurnM, 5.0), target, "·", zh);
        }

        Matcher mStr = ZH_STRAIGHT_PATTERN.matcher(raw);
        if (mStr.matches()) {
            double d = distToNextTurnM > 0.5 ? distToNextTurnM : parseDistanceMeters(mStr.group(1), mStr.group(2));
            String distStr = formatDistance(Math.max(10.0, d), zh);
            return zh ? ("沿当前道路直行 " + distStr) : ("Continue straight · " + distStr);
        }

        // Fallback structured formatting (NEVER says "Arrived" since stage != ARRIVED!)
        TurnAction safeAct = action == null ? TurnAction.STRAIGHT : action;
        if (safeAct == TurnAction.ARRIVE) {
            String distStr = formatDistance(Math.max(1.0, distToNextTurnM), zh);
            if (distToNextTurnM <= 60.0) {
                return zh ? ("前方 " + distStr + " 到达 · " + placeDest) : ("Arriving in " + distStr + " · " + placeDest);
            }
            return zh ? ("前方 " + distStr + " 到达 · " + placeDest) : ("In " + distStr + " · " + placeDest);
        }
        if (safeAct == TurnAction.STRAIGHT) {
            String distStr = formatDistance(Math.max(10.0, distToNextTurnM), zh);
            return zh ? ("沿当前道路直行 " + distStr) : ("Continue straight · " + distStr);
        }
        String target = extractAfter(raw, "→");
        String sep = "→";
        if (target.isEmpty()) {
            target = extractAfter(raw, "·");
            sep = "·";
        }
        return formatRoadTurnPrimary(safeAct, distToNextTurnM, dict.formatPlace(target, zh), sep, zh);
    }

    public static String localizeSecondaryText(
            NavStage stage,
            String rawSecondaryZh,
            NavRoute activeRoute,
            String destName,
            Integer nextDepartureSec,
            BilingualLookup lookup,
            boolean zh
    ) {
        return localizeSecondaryText(stage, "", rawSecondaryZh, activeRoute, -1, destName, nextDepartureSec, lookup, zh);
    }

    public static String localizeSecondaryText(
            NavStage stage,
            String rawPrimaryZh,
            String rawSecondaryZh,
            NavRoute activeRoute,
            int sessionCurrentLegIndex,
            String destName,
            Integer nextDepartureSec,
            BilingualLookup lookup,
            boolean zh
    ) {
        BilingualLookup dict = lookup == null ? BilingualLookup.EMPTY : lookup;
        String raw = rawSecondaryZh == null ? "" : rawSecondaryZh.trim();
        String placeDest = dict.formatPlace(destName, zh);

        if (stage == NavStage.ARRIVED) {
            return zh ? "本次行程已结束" : "Trip completed";
        }
        if (stage == NavStage.ENTERING_STATION) {
            if (raw.contains("下楼") || raw.contains("上楼") || raw.contains("同层") || raw.contains("距站台")) {
                if (zh) {
                    return raw;
                }
                String translated = raw
                        .replace("同层", "Same level")
                        .replace("下楼 ", "Down ")
                        .replace("上楼 ", "Up ")
                        .replace("层)", ")")
                        .replace("距站台 ", "Platform in ");
                return translated;
            }
            NavLeg transitLeg = selectActiveTransitLeg(activeRoute, rawPrimaryZh, raw, sessionCurrentLegIndex);
            String line = transitLeg != null
                    ? dict.formatTransitLine(transitLeg.titleZh(), transitLeg.transitMode(), zh)
                    : dict.formatTransitLine(extractAfter(raw, "·"), null, zh);
            String plat = (transitLeg != null && !transitLeg.boardPlatformName().isEmpty())
                    ? (zh ? PlatformGuidanceInfo.formatPlatformLabelZh(transitLeg.boardPlatformName())
                          : PlatformGuidanceInfo.formatPlatformLabelEn(transitLeg.boardPlatformName()))
                    : (zh ? "站台" : "platform");
            return zh ? ("前往 " + plat + " · " + line) : ("To " + plat + " · " + line);
        }
        if (stage == NavStage.WAITING_PLATFORM) {
            if (raw.contains("重新选择车站") || rawPrimaryZh.contains("暂无后续班次")) {
                return zh ? "请结束导航或重新选择车站" : "Cancel navigation or choose another station";
            }
            if (nextDepartureSec != null && nextDepartureSec >= 0) {
                if (rawPrimaryZh.contains("已错过上一班")) {
                    return zh ? ("下一班约 " + nextDepartureSec + " 秒后进站")
                            : ("Next train in ~" + nextDepartureSec + "s");
                }
                return zh ? ("约 " + nextDepartureSec + " 秒后进站") : ("Next arrival in ~" + nextDepartureSec + "s");
            }
            return zh ? "请留意站台列车" : "Watch for arriving train";
        }
        if (stage == NavStage.ON_BOARD) {
            NavLeg transitLeg = selectActiveTransitLeg(activeRoute, rawPrimaryZh, raw, sessionCurrentLegIndex);
            String alight = (transitLeg != null && transitLeg.alightExit() != null)
                    ? dict.formatStationExitCodeFirst(transitLeg.alightExit(), zh)
                    : placeDest;
            return zh ? ("至 " + alight + " 下车") : ("Alight at " + alight);
        }

        // Road secondary text translation + bilingual road enrichment
        if (raw.isEmpty()) {
            return zh ? ("前往 " + placeDest) : ("To " + placeDest);
        }
        if (raw.startsWith("随后乘坐 ")) {
            String lineRaw = raw.substring("随后乘坐 ".length()).trim();
            String lineFmt = dict.formatTransitLine(lineRaw, null, zh);
            return zh ? ("随后乘坐 " + lineFmt) : ("Then take " + lineFmt);
        }
        if (raw.startsWith("下车步行前往 ")) {
            String tgt = dict.formatPlace(raw.substring("下车步行前往 ".length()).trim(), zh);
            return zh ? ("下车步行前往 " + tgt) : ("Walk to " + tgt);
        }
        Matcher mNext = ZH_NEXT_JUNCTION_PATTERN.matcher(raw);
        if (mNext.matches()) {
            String actRaw = mNext.group(1).trim();
            String roadRaw = mNext.group(2) == null ? "" : mNext.group(2).trim();
            // P0-4 wording: "下一路口：进入 桃源山隧道" or "下一路口：进入隧道进入 桃源山隧道"
            if (actRaw.startsWith("进入 ")) {
                String tunnel = dict.formatPlace(actRaw.substring(3).trim(), zh);
                return zh ? ("下一路口：进入 " + tunnel) : ("Next: Enter " + tunnel);
            }
            TurnAction act = parseActionZh(actRaw, null);
            String roadFmt = roadRaw.isEmpty() ? "" : dict.formatPlace(roadRaw, zh);
            if (act == TurnAction.TUNNEL_DOWN && !roadFmt.isEmpty()) {
                return zh ? ("下一路口：进入 " + roadFmt) : ("Next: Enter " + roadFmt);
            }
            if (act != null) {
                if (zh) {
                    return "下一路口：" + act.labelZh() + (roadFmt.isEmpty() ? "" : "进入 " + roadFmt);
                }
                return "Next: " + act.labelEn() + (roadFmt.isEmpty() ? "" : " onto " + roadFmt);
            }
            return zh ? raw : ("Next: " + (roadFmt.isEmpty() ? actRaw : roadFmt));
        }
        if (raw.startsWith("目的地：")) {
            String d = dict.formatPlace(raw.substring("目的地：".length()).trim(), zh);
            return zh ? ("目的地：" + d) : ("Destination: " + d);
        }
        if (raw.contains("即将到达目的地")) {
            return zh ? "即将到达目的地" : "Arriving at destination";
        }
        if (raw.startsWith("前往 ") && raw.endsWith(" 进站")) {
            String target = raw.substring(3, raw.length() - 3).trim();
            String fmt = dict.formatPlace(target, zh);
            return zh ? ("前往 " + fmt + " 进站") : ("Next: Enter " + fmt);
        }
        if (raw.startsWith("进入 ")) {
            String road = dict.formatPlace(raw.substring(3).trim(), zh);
            return zh ? ("进入 " + road) : ("Onto " + road);
        }
        if (raw.startsWith("继续沿 ")) {
            String body = raw.substring(4).trim();
            boolean walking = body.endsWith("前行");
            if (body.endsWith("行驶") || body.endsWith("前行")) {
                body = body.substring(0, body.length() - 2).trim();
            }
            String road = dict.formatPlace(body, zh);
            return zh ? ("继续沿 " + road + (walking ? "前行" : "行驶")) : ("Stay on " + road);
        }
        if (raw.startsWith("返回路线")) {
            return zh ? ("返回路线 · 前往 " + placeDest) : ("Return to route · To " + placeDest);
        }
        if (raw.startsWith("前往 ") && raw.endsWith(" 换乘")) {
            String target = raw.substring(3, raw.length() - 3).trim();
            String fmt = dict.formatPlace(target, zh);
            return zh ? ("前往 " + fmt + " 换乘") : ("To " + fmt + " for transfer");
        }
        if (raw.startsWith("前往 ")) {
            String target = raw.substring(3).trim();
            String fmt = dict.formatPlace(target, zh);
            return zh ? ("前往 " + fmt) : ("To " + fmt);
        }
        if (raw.startsWith("经 ")) {
            String road = dict.formatPlace(raw.substring(2).trim(), zh);
            return zh ? ("经 " + road) : ("via " + road);
        }
        if (raw.contains("出发沿当前道路")) {
            return zh ? raw : "Depart on current road";
        }
        if (raw.contains("出发沿步道")) {
            return zh ? raw : "Depart on footpath";
        }
        if (raw.contains("沿地面道路")) {
            return zh ? raw : "Follow surface road";
        }
        if (raw.contains("沿步行通道")) {
            return zh ? raw : "Follow footpath";
        }
        if (raw.contains("到达目的地") || raw.contains("已到达附近")) {
            return zh ? raw : "Arrive at destination";
        }
        if (raw.contains("请刷卡通过闸机")) {
            return zh ? raw : "Tap card at fare gates";
        }
        if (raw.contains("刷卡器打卡")) {
            return zh ? raw : "Tap card at validator";
        }
        if (raw.contains("免闸机")) {
            return zh ? raw : "Direct entry (no gates)";
        }
        return dict.formatPlace(raw, zh);
    }

    /**
     * Returns {@code true} if {@code rawServerText} matches a server-spawned 3D floating turn billboard
     * (e.g. {@code "↖ 6m 稍向左转 · 乡山道"}).
     */
    public static boolean is3dTurnBillboard(String rawServerText) {
        if (rawServerText == null || rawServerText.isBlank()) {
            return false;
        }
        return BILLBOARD_TURN_PATTERN.matcher(rawServerText.trim()).matches();
    }

    /**
     * Formats a verified real 3D turn billboard from a simplified {@link TurnInstruction}.
     */
    public static String format3dTurnBillboard(
            TurnInstruction realTurn,
            double distM,
            BilingualLookup lookup,
            boolean zh
    ) {
        if (realTurn == null) {
            return "";
        }
        BilingualLookup dict = lookup == null ? BilingualLookup.EMPTY : lookup;
        String distStr = formatDistance(Math.max(1.0, distM), zh);
        String actLbl = realTurn.action().label(zh);
        String target = NavTurnSimplifier.isPlaceholderOrBlank(realTurn.roadOrTargetZh())
                ? ""
                : dict.formatPlace(realTurn.roadOrTargetZh(), zh);
        if (target.isEmpty()) {
            return distStr + " " + actLbl;
        }
        return distStr + " " + actLbl + " · " + target;
    }

    /**
     * Localizes server-spawned 3D virtual {@code TextDisplayEntity} billboards on the client
     * without requiring any server restart.
     */
    public static String localize3dWorldText(String rawServerText, BilingualLookup lookup, boolean zh) {
        if (rawServerText == null || rawServerText.isBlank()) {
            return rawServerText == null ? "" : rawServerText;
        }
        String trimmed = rawServerText.trim();
        if ("❯".equals(trimmed) || "❯❯".equals(trimmed) || trimmed.startsWith("▼")) {
            return rawServerText;
        }
        BilingualLookup dict = lookup == null ? BilingualLookup.EMPTY : lookup;

        Matcher tm = BILLBOARD_TURN_PATTERN.matcher(trimmed);
        if (tm.matches()) {
            String icon = tm.group(1);
            String distStr = tm.group(2);
            String actStr = tm.group(3).trim();
            String targetRaw = tm.group(4).trim();
            TurnAction act = parseActionZh(actStr, null);
            if (act != null) {
                String localizedAct = act.label(zh);
                String localizedTarget = dict.formatPlace(targetRaw, zh);
                return icon + " " + distStr + "m " + localizedAct + " · " + localizedTarget;
            }
        }

        if (trimmed.startsWith("由此进站 · ")) {
            String place = dict.formatPlace(trimmed.substring("由此进站 · ".length()).trim(), zh);
            return zh ? ("由此进站 · " + place) : ("Enter here · " + place);
        }
        if (trimmed.startsWith("目的地 · ")) {
            String place = dict.formatPlace(trimmed.substring("目的地 · ".length()).trim(), zh);
            return zh ? ("目的地 · " + place) : ("Destination · " + place);
        }
        if (trimmed.startsWith("候车站台 · ")) {
            String line = dict.formatTransitLine(trimmed.substring("候车站台 · ".length()).trim(), null, zh);
            return zh ? ("候车站台 · " + line) : ("Platform · " + line);
        }
        if (trimmed.startsWith("下车出站 · ")) {
            String place = dict.formatPlace(trimmed.substring("下车出站 · ".length()).trim(), zh);
            return zh ? ("下车出站 · " + place) : ("Alight & exit · " + place);
        }

        return rawServerText;
    }

    /**
     * Returns {@code true} if an incoming server game-chat line is a Chinese navigation re-plan
     * failure message that should be intercepted and displayed as one localized toast (P1-9).
     */
    public static boolean isServerReplanFailureChat(String rawChat) {
        if (rawChat == null || rawChat.isBlank()) {
            return false;
        }
        String t = rawChat.trim();
        if (!t.startsWith("⚠")) {
            return false;
        }
        return t.contains("暂时无法规划")
                || t.contains("起点附近")
                || t.contains("目的地附近")
                || t.contains("暂未连通")
                || t.contains("步行阶梯")
                || t.contains("避开所有公共交通")
                || t.contains("避开偏好")
                || t.contains("地面车行道路")
                || t.contains("尚未加载");
    }

    /**
     * Translates common Chinese failure reasons from {@link NavRouter} into English when client is in English.
     */
    public static String localizeFailureReason(String rawReasonZh, boolean zh) {
        if (rawReasonZh == null || rawReasonZh.isBlank()) {
            return zh ? "请调整出行方式或取消部分避让选项后重试"
                    : "Try changing travel mode or clearing avoidance options.";
        }
        if (zh) {
            return rawReasonZh.startsWith("⚠") ? rawReasonZh.substring(1).trim() : rawReasonZh;
        }
        if (rawReasonZh.contains("尚未加载")) return "City road map is still loading. Please try again shortly.";
        if (rawReasonZh.contains("起点附近")) {
            String near = extractBetween(rawReasonZh, "最近可用道路为「", "」");
            if (!near.isEmpty()) return "No same-level road within 60m of start. Nearest road: " + near + ".";
            String nearEx = extractBetween(rawReasonZh, "最近车站出入口为「", "」");
            if (!nearEx.isEmpty()) return "No same-level road within 60m of start. Nearest station exit: " + nearEx + ".";
            return "No connected road or station exit within 60m of the start point.";
        }
        if (rawReasonZh.contains("目的地附近")) {
            String near = extractBetween(rawReasonZh, "最近可用道路为「", "」");
            if (!near.isEmpty()) return "No same-level road within 60m of destination. Nearest road: " + near + ".";
            String nearEx = extractBetween(rawReasonZh, "最近车站出入口为「", "」");
            if (!nearEx.isEmpty()) return "No same-level road within 60m of destination. Nearest station exit: " + nearEx + ".";
            return "No connected road or station exit within 60m of the destination.";
        }
        if (rawReasonZh.contains("暂未连通")) {
            String near = extractBetween(rawReasonZh, "最近连通道路为「", "」");
            if (near.isEmpty()) {
                near = extractBetween(rawReasonZh, "最近可用道路为「", "」");
            }
            if (!near.isEmpty()) {
                return "Start and destination are in separate road areas. Nearest connected street: " + near + ". Try Drive + Transit.";
            }
            String nearEx = extractBetween(rawReasonZh, "最近车站出入口为「", "」");
            if (!nearEx.isEmpty()) {
                return "Start and destination are in separate road areas. Nearest station exit: " + nearEx + ". Try Drive + Transit.";
            }
            return "Start and destination are in separate road areas. Try switching to Drive + Transit.";
        }
        if (rawReasonZh.contains("步行阶梯")) return "Only stairs or footpaths connect these points. Switch to Walk Only or Drive + Transit.";
        if (rawReasonZh.contains("避开所有公共交通")) return "All transit modes are avoided and no direct road exists.";
        if (rawReasonZh.contains("避开偏好")) return "No transit route matches your current avoidance settings.";
        if (rawReasonZh.contains("地面车行道路")) return "No direct road route found. Try switching to Drive + Transit.";
        return "No route found. Try adjusting travel mode or avoidance options.";
    }

    // ---- Internal Helpers ----

    private static String formatRoadTurnPrimary(TurnAction action, double distM, String target, String sep, boolean zh) {
        TurnAction act = action == null ? TurnAction.STRAIGHT : action;
        String suffix = (target == null || target.isBlank()) ? "" : target.trim();
        String safeSep = (sep == null || sep.isBlank()) ? "·" : sep.trim();
        int dm = Math.max(0, (int) Math.round(distM));
        if (dm <= 8) {
            if (zh) {
                return "立即" + act.labelZh() + (suffix.isEmpty() ? "" : " · " + suffix);
            }
            return act.labelEn() + " now" + (suffix.isEmpty() ? "" : " · " + suffix);
        }
        String distStr = formatDistance(dm, zh);
        if (zh) {
            return "前方 " + distStr + " " + act.labelZh() + (suffix.isEmpty() ? "" : " " + safeSep + " " + suffix);
        }
        return "In " + distStr + " " + lowerFirst(act.labelEn()) + (suffix.isEmpty() ? "" : " " + safeSep + " " + suffix);
    }

    private static String extractRoadFromLeg(NavLeg leg, BilingualLookup dict) {
        String det = leg.detailZh() == null ? "" : leg.detailZh().trim();
        if (det.startsWith("经 ")) {
            String body = det.substring(2).trim();
            int sp = body.indexOf(" 前往 ");
            if (sp > 0) body = body.substring(0, sp).trim();
            int wk = body.indexOf(" 步行");
            if (wk > 0) body = body.substring(0, wk).trim();
            if (!body.isEmpty()) {
                return dict.enrichRoadName(body);
            }
        }
        for (TurnInstruction ti : leg.instructions()) {
            String r = ti.roadOrTargetZh();
            if (r != null && !r.isBlank() && !r.equals("前方道路") && !r.equals("前方步道") && !r.equals("步行道")
                    && ti.action() != TurnAction.ARRIVE) {
                return dict.enrichRoadName(r);
            }
        }
        return "";
    }

    private static NavLeg firstTransitLeg(NavRoute route) {
        if (route == null || route.legs() == null) return null;
        for (NavLeg leg : route.legs()) {
            if (leg.kind() == NavLeg.LegKind.TRANSIT) {
                return leg;
            }
        }
        return null;
    }

    private static TurnAction parseActionZh(String rawAct, TurnAction fallback) {
        if (rawAct == null || rawAct.isBlank()) return fallback;
        String clean = rawAct.trim();
        for (TurnAction a : TurnAction.values()) {
            if (a.labelZh().equals(clean) || a.labelEn().equalsIgnoreCase(clean)) {
                return a;
            }
        }
        return fallback;
    }

    private static FareControl inferFareControl(String raw) {
        if (raw.contains("刷卡过闸")) return FareControl.GATED;
        if (raw.contains("刷卡器")) return FareControl.VALIDATOR_ONLY;
        return FareControl.GATELESS;
    }

    private static double parseDistanceMeters(String numStr, String unit) {
        try {
            double v = Double.parseDouble(numStr);
            if ("km".equalsIgnoreCase(unit) || "公里".equals(unit)) {
                return v * 1000.0;
            }
            return v;
        } catch (NumberFormatException e) {
            return 0.0;
        }
    }

    private static String extractAfter(String text, String delim) {
        int idx = text.indexOf(delim);
        if (idx < 0) return "";
        return text.substring(idx + delim.length()).trim();
    }

    private static String extractBetween(String text, String start, String end) {
        int s = text.indexOf(start);
        if (s < 0) return "";
        int from = s + start.length();
        int e = text.indexOf(end, from);
        return e < 0 ? text.substring(from).trim() : text.substring(from, e).trim();
    }

    private static String lowerFirst(String s) {
        if (s == null || s.isEmpty()) return "";
        if (s.startsWith("U-")) return s;
        return Character.toLowerCase(s.charAt(0)) + s.substring(1);
    }
}
