package ai.frankrail.nav.core;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Multi-lingual search across station exits, named roads, landmarks, and raw coordinates.
 * Supports Chinese, English, full Pinyin, Pinyin initials (ICU4J reflection + built-in fallback),
 * multi-token queries, and "X Z" / "X Y Z" coordinate inputs.
 */
public final class NavSearch {

    private static final Pattern COORD_PATTERN = Pattern.compile(
            "^\\s*(-?\\d+(?:\\.\\d+)?)[\\s,]+(-?\\d+(?:\\.\\d+)?)(?:[\\s,]+(-?\\d+(?:\\.\\d+)?))?\\s*$"
    );

    private static final Map<NavGraph, SearchIndex> INDEX_CACHE = new WeakHashMap<>();

    private NavSearch() {
    }

    public static List<SearchCandidate> search(
            NavGraph graph,
            String query,
            double playerX,
            double playerZ,
            int limit
    ) {
        return search(graph, query, playerX, playerZ, limit, null);
    }

    /**
     * Searches stations, exits, roads, landmarks, and coordinates.
     * <ul>
     *   <li>P0.2: For multi-km roads (e.g. 古城快速路), resolves each road result's coordinates to
     *       the nearest usable point along that road relative to {@code (playerX, playerZ)}.</li>
     *   <li>P0.2: When {@code profile == TravelProfile.DRIVE_ONLY}, excludes bare platform centroids
     *       and exits lacking drivable road access within 60 m / |dy| <= 4.</li>
     * </ul>
     */
    public static List<SearchCandidate> search(
            NavGraph graph,
            String query,
            double playerX,
            double playerZ,
            int limit,
            TravelProfile profile
    ) {
        if (graph == null || limit <= 0) {
            return List.of();
        }
        String trimmed = query == null ? "" : query.trim();

        // 1. Coordinate parsing: "X Z" or "X Y Z"
        if (!trimmed.isEmpty()) {
            SearchCandidate coordHit = tryParseCoordinate(graph, trimmed);
            if (coordHit != null) {
                return List.of(coordHit);
            }
        }

        SearchIndex index = getOrBuildIndex(graph);

        // 2. Empty query -> nearby stations & major roads around the player
        if (trimmed.isEmpty()) {
            List<ScoredCandidate> near = new ArrayList<>();
            for (IndexEntry e : index.entries) {
                if (e.candidate.category() == SearchCandidate.Category.STATION_EXIT && e.isStationHub) {
                    SearchCandidate resolved = resolveForQuery(graph, e, playerX, playerZ, profile);
                    if (resolved == null) continue;
                    double dist = Math.hypot(resolved.x() - playerX, resolved.z() - playerZ);
                    near.add(new ScoredCandidate(resolved, -dist));
                }
            }
            near.sort((a, b) -> Double.compare(b.score, a.score));
            List<SearchCandidate> out = new ArrayList<>(Math.min(limit, near.size()));
            for (int i = 0; i < near.size() && out.size() < limit; i++) {
                out.add(near.get(i).candidate);
            }
            return out;
        }

        String qNorm = normalize(trimmed);
        String qCompact = compactAlphaNum(trimmed);
        String[] rawTokens = trimmed.toLowerCase(Locale.ROOT).split("\\s+");
        List<String> tokens = new ArrayList<>(rawTokens.length);
        for (String t : rawTokens) {
            if (!t.isEmpty()) {
                tokens.add(t);
            }
        }

        List<ScoredCandidate> scored = new ArrayList<>();
        for (IndexEntry e : index.entries) {
            SearchCandidate resolved = resolveForQuery(graph, e, playerX, playerZ, profile);
            if (resolved == null) continue;
            double score = scoreEntry(e, resolved, trimmed.toLowerCase(Locale.ROOT), qNorm, qCompact, tokens, playerX, playerZ);
            if (score > 0.0) {
                scored.add(new ScoredCandidate(resolved, score));
            }
        }

        scored.sort((a, b) -> {
            int cmp = Double.compare(b.score, a.score);
            if (cmp != 0) return cmp;
            double da = Math.hypot(a.candidate.x() - playerX, a.candidate.z() - playerZ);
            double db = Math.hypot(b.candidate.x() - playerX, b.candidate.z() - playerZ);
            return Double.compare(da, db);
        });

        List<SearchCandidate> result = new ArrayList<>(Math.min(limit, scored.size()));
        Set<String> seenIds = new HashSet<>();
        for (ScoredCandidate sc : scored) {
            if (seenIds.add(sc.candidate.id())) {
                result.add(sc.candidate);
                if (result.size() >= limit) {
                    break;
                }
            }
        }
        return result;
    }

    /**
     * Re-resolves an already-selected station or road destination for a newly chosen {@link TravelProfile}
     * (e.g. switching from Transit to Drive Only / Walk Only), eliminating stale underground stub coordinates
     * such as {@code MAIN Y=34} and snapping to the best accessible connected exit or road drop-off.
     */
    public static @Nullable SearchCandidate resolveForProfile(
            NavGraph graph,
            SearchCandidate existing,
            double playerX,
            double playerY,
            double playerZ,
            TravelProfile profile
    ) {
        if (existing == null) {
            return null;
        }
        if (graph == null) {
            return existing;
        }
        boolean driveOnly = profile == TravelProfile.DRIVE_ONLY;
        boolean walkOnly = profile == TravelProfile.WALK_ONLY;
        int minDrv = graph.effectiveMinDriveCompSize();
        int minWlk = graph.effectiveMinWalkCompSize();
        SearchIndex index = getOrBuildIndex(graph);

        // 1. Station hub, station exit, or station-linked landmark
        if (existing.stationId() != 0L) {
            boolean isHub = existing.id().startsWith("station:");
            IndexEntry hubEntry = index.stationHubById.get(existing.stationId());

            // If this is a specific non-hub exit that is already connected for the target profile, keep it!
            if (!isHub) {
                int minComp = driveOnly ? minDrv : minWlk;
                TravelProfile checkProf = driveOnly ? TravelProfile.DRIVE_ONLY : TravelProfile.WALK_ONLY;
                List<NearestEdgeHit> directHits = graph.findNearbyEdgesStrict(
                        existing.x(), existing.y(), existing.z(),
                        checkProf, NavRouter.MAX_ROAD_SNAP_M, EXIT_CONNECT_MAX_DY,
                        1, false, true, minComp
                );
                if (!directHits.isEmpty()) {
                    return existing;
                }
            }

            // Pick best connected exit of this station for the target profile
            if (hubEntry != null) {
                List<StationExit> pool;
                if (driveOnly) {
                    pool = hubEntry.drivableStationExits;
                } else if (walkOnly) {
                    pool = hubEntry.walkableStationExits;
                } else {
                    pool = (hubEntry.walkableStationExits != null && !hubEntry.walkableStationExits.isEmpty())
                            ? hubEntry.walkableStationExits : hubEntry.drivableStationExits;
                }
                if (pool != null && !pool.isEmpty()) {
                    double refX = isHub ? playerX : existing.x();
                    double refZ = isHub ? playerZ : existing.z();
                    StationExit best = pickClosestExit(pool, refX, refZ);
                    return new SearchCandidate(
                            existing.id(),
                            existing.category(),
                            existing.titleZh(),
                            existing.subtitleZh(),
                            best.x(), best.y(), best.z(),
                            existing.stationId(),
                            best.exitCode()
                    );
                }
            }

            // Fallback when station has no surface exit within |dy|<=10: snap to nearest connected surface road drop-off (<=80m XZ)
            if (driveOnly || walkOnly) {
                TravelProfile snapProf = driveOnly ? TravelProfile.DRIVE_ONLY : TravelProfile.WALK_ONLY;
                int minComp = driveOnly ? minDrv : minWlk;
                List<NearestEdgeHit> dropOff = graph.findNearbyEdgesStrict(
                        existing.x(), existing.y(), existing.z(),
                        snapProf, 80.0, NavRouter.MAX_SNAP_DY,
                        1, true, true, minComp
                );
                if (!dropOff.isEmpty()) {
                    NearestEdgeHit h = dropOff.get(0);
                    return new SearchCandidate(
                            existing.id(),
                            existing.category(),
                            existing.titleZh(),
                            existing.subtitleZh(),
                            h.projX(), h.projY(), h.projZ(),
                            existing.stationId(),
                            existing.exitCode()
                    );
                }
            }
            return existing;
        }

        // 2. Road candidate: re-resolve nearest usable connected point along the road
        if (existing.category() == SearchCandidate.Category.ROAD) {
            IndexEntry matched = index.byId.get(existing.id());
            if (matched == null) {
                String cleanRoad = stripRoadEnglishSuffix(existing.titleZh());
                for (IndexEntry e : index.entries) {
                    if (e.candidate.category() == SearchCandidate.Category.ROAD
                            && (e.candidate.titleZh().equals(existing.titleZh())
                            || e.candidate.titleZh().equals(cleanRoad))) {
                        matched = e;
                        break;
                    }
                }
            }
            if (matched != null) {
                SearchCandidate resolved = resolveForQuery(graph, matched, playerX, playerZ, profile);
                if (resolved != null) {
                    return new SearchCandidate(
                            existing.id(), existing.category(), existing.titleZh(), existing.subtitleZh(),
                            resolved.x(), resolved.y(), resolved.z(), 0L, ""
                    );
                }
            }
            TravelProfile snapProf = driveOnly ? TravelProfile.DRIVE_ONLY : TravelProfile.WALK_ONLY;
            int minComp = driveOnly ? minDrv : minWlk;
            List<NearestEdgeHit> snap = graph.findNearbyEdgesStrict(
                    existing.x(), existing.y(), existing.z(),
                    snapProf, NavRouter.MAX_ROAD_SNAP_M, EXIT_CONNECT_MAX_DY,
                    1, false, true, minComp
            );
            if (!snap.isEmpty()) {
                NearestEdgeHit h = snap.get(0);
                return new SearchCandidate(
                        existing.id(), existing.category(), existing.titleZh(), existing.subtitleZh(),
                        h.projX(), h.projY(), h.projZ(), 0L, ""
                );
            }
            return existing;
        }

        return existing;
    }

    private static SearchCandidate resolveForQuery(
            NavGraph graph, IndexEntry e, double playerX, double playerZ, TravelProfile profile
    ) {
        boolean driveOnly = profile == TravelProfile.DRIVE_ONLY;
        boolean walkOnly = profile == TravelProfile.WALK_ONLY;
        if (driveOnly && !e.drivableAccessible) {
            return null;
        }
        int minDrv = graph.effectiveMinDriveCompSize();
        int minWlk = graph.effectiveMinWalkCompSize();

        if (e.roadSamples != null && !e.roadSamples.isEmpty()) {
            double[] bestConnPt = null;
            double bestConnD = Double.POSITIVE_INFINITY;
            double[] bestAnyPt = null;
            double bestAnyD = Double.POSITIVE_INFINITY;
            for (double[] pt : e.roadSamples) {
                if (driveOnly && pt[3] < 0.5) continue;
                double d = Math.hypot(pt[0] - playerX, pt[2] - playerZ);
                boolean connected = driveOnly ? (pt[4] >= minDrv) : (pt[5] >= minWlk);
                if (connected && d < bestConnD) {
                    bestConnD = d;
                    bestConnPt = pt;
                }
                if (d < bestAnyD) {
                    bestAnyD = d;
                    bestAnyPt = pt;
                }
            }
            double[] bestPt = bestConnPt != null ? bestConnPt : bestAnyPt;
            if (bestPt == null) {
                if (driveOnly) return null;
                return e.candidate;
            }
            SearchCandidate base = e.candidate;
            return new SearchCandidate(
                    base.id(), base.category(), base.titleZh(), base.subtitleZh(),
                    bestPt[0], bestPt[1], bestPt[2], base.stationId(), base.exitCode()
            );
        }
        if (driveOnly && e.drivableStationExits != null && !e.drivableStationExits.isEmpty()) {
            StationExit best = pickClosestExit(e.drivableStationExits, playerX, playerZ);
            SearchCandidate base = e.candidate;
            return new SearchCandidate(
                    base.id(), base.category(), base.titleZh(), base.subtitleZh(),
                    best.x(), best.y(), best.z(), base.stationId(), best.exitCode()
            );
        }
        if (walkOnly && e.walkableStationExits != null && !e.walkableStationExits.isEmpty()) {
            StationExit best = pickClosestExit(e.walkableStationExits, playerX, playerZ);
            SearchCandidate base = e.candidate;
            return new SearchCandidate(
                    base.id(), base.category(), base.titleZh(), base.subtitleZh(),
                    best.x(), best.y(), best.z(), base.stationId(), base.exitCode()
            );
        }
        return e.candidate;
    }

    private static StationExit pickClosestExit(List<StationExit> pool, double refX, double refZ) {
        StationExit best = pool.get(0);
        double bestD = Math.hypot(best.x() - refX, best.z() - refZ);
        for (int i = 1; i < pool.size(); i++) {
            StationExit ex = pool.get(i);
            double d = Math.hypot(ex.x() - refX, ex.z() - refZ);
            if (d < bestD) {
                bestD = d;
                best = ex;
            }
        }
        return best;
    }

    private static String stripRoadEnglishSuffix(String title) {
        if (title == null || title.isBlank()) return "";
        String t = title.trim();
        int sp = t.indexOf(' ');
        return sp > 0 ? t.substring(0, sp).trim() : t;
    }

    private static SearchCandidate tryParseCoordinate(NavGraph graph, String trimmed) {
        Matcher m = COORD_PATTERN.matcher(trimmed);
        if (!m.matches()) {
            return null;
        }
        try {
            double x = Double.parseDouble(m.group(1));
            double y;
            double z;
            if (m.group(3) != null) {
                y = Double.parseDouble(m.group(2));
                z = Double.parseDouble(m.group(3));
            } else {
                z = Double.parseDouble(m.group(2));
                // Estimate sensible ground elevation from nearest usable road or exit by XZ
                NearestEdgeHit hit = graph.findNearestEdge(x, 65.0, z, null, 200.0, true);
                if (hit != null) {
                    y = Math.round(hit.projY());
                } else {
                    List<StationExit> nearEx = graph.findExitsNear(x, 65.0, z, 400.0);
                    y = nearEx.isEmpty() ? 65.0 : Math.round(nearEx.get(0).y());
                }
            }
            String sub = describeNearbyLocation(graph, x, y, z);
            String title = String.format(Locale.ROOT, "坐标 (%.0f, %.0f, %.0f)", x, y, z);
            String id = String.format(Locale.ROOT, "coord:%.1f,%.1f,%.1f", x, y, z);
            return new SearchCandidate(id, SearchCandidate.Category.COORDINATE, title, sub, x, y, z, 0L, "");
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    static String describeNearbyLocation(NavGraph graph, double x, double y, double z) {
        NearestEdgeHit hit = graph.findNearestEdge(x, y, z, null, 180.0);
        if (hit != null && !hit.edge().nameZh().isEmpty()) {
            double dx = x - hit.projX();
            double dz = z - hit.projZ();
            int dist = (int) Math.round(hit.dist2d());
            if (dist <= 6) {
                return "位于 " + hit.edge().nameZh();
            }
            return "位于 " + hit.edge().nameZh() + " " + compassZh(dx, dz) + "侧约 " + dist + "m";
        }
        List<StationExit> near = graph.findExitsNear(x, y, z, 400.0);
        if (!near.isEmpty()) {
            StationExit ex = near.get(0);
            int dist = (int) Math.round(Math.hypot(x - ex.x(), z - ex.z()));
            return "靠近 " + ex.displayLabelZh() + "（约 " + dist + "m）";
        }
        return "指定世界坐标";
    }

    private static String compassZh(double dx, double dz) {
        if (Math.abs(dx) >= Math.abs(dz)) {
            return dx >= 0 ? "东" : "西";
        }
        return dz >= 0 ? "南" : "北";
    }

    private static double scoreEntry(
            IndexEntry e,
            SearchCandidate resolvedCand,
            String qRawLower,
            String qNorm,
            String qCompact,
            List<String> tokens,
            double playerX,
            double playerZ
    ) {
        double best = 0.0;

        // Exact matches
        if (e.primaryKeyNorm.equals(qNorm) || e.titleLower.equals(qRawLower)) {
            best = Math.max(best, 1100.0);
        }
        if (!qCompact.isEmpty()) {
            if (e.enCompact.equals(qCompact) || e.pyFull.equals(qCompact) || e.pyInitials.equals(qCompact)) {
                best = Math.max(best, 1020.0);
            }
            if (!e.secondaryEnCompact.isEmpty() && e.secondaryEnCompact.equals(qCompact)) {
                best = Math.max(best, 980.0);
            }
        }

        // Prefix matches
        if (best < 900.0) {
            if (e.primaryKeyNorm.startsWith(qNorm) || e.titleLower.startsWith(qRawLower)) {
                best = Math.max(best, 800.0);
            }
            if (!qCompact.isEmpty()) {
                if (e.pyInitials.startsWith(qCompact)) {
                    best = Math.max(best, 760.0 + (qCompact.length() == e.pyInitials.length() ? 100.0 : 0.0));
                }
                if (e.pyFull.startsWith(qCompact)) {
                    best = Math.max(best, 740.0);
                }
                if (e.enCompact.startsWith(qCompact)) {
                    best = Math.max(best, 730.0);
                }
            }
        }

        // Substring matches
        if (best < 600.0) {
            if (e.titleLower.contains(qRawLower) || e.primaryKeyNorm.contains(qNorm)) {
                best = Math.max(best, 560.0);
            } else if (!qCompact.isEmpty() && (e.enCompact.contains(qCompact)
                    || e.pyFull.contains(qCompact)
                    || (qCompact.length() >= 2 && e.pyInitials.contains(qCompact)))) {
                best = Math.max(best, 500.0);
            } else if (e.searchBlobLower.contains(qRawLower)) {
                best = Math.max(best, 420.0);
            }
        }

        // Multi-token AND match (e.g., "鲤城 C1", "树园 市野路")
        if (tokens.size() >= 2) {
            boolean allMatched = true;
            for (String tok : tokens) {
                String tokCompact = compactAlphaNum(tok);
                boolean hit = e.searchBlobLower.contains(tok)
                        || (!tokCompact.isEmpty() && (e.pyFull.contains(tokCompact)
                        || e.pyInitials.contains(tokCompact)
                        || e.enCompact.contains(tokCompact)));
                if (!hit) {
                    allMatched = false;
                    break;
                }
            }
            if (allMatched) {
                best = Math.max(best, 680.0);
            }
        }

        if (best <= 0.0) {
            return 0.0;
        }

        // Tie-break boosts
        best += e.priorityBoost;
        double dist = Math.hypot(resolvedCand.x() - playerX, resolvedCand.z() - playerZ);
        best -= Math.min(dist / 350.0, 35.0);
        return best;
    }

    private static synchronized SearchIndex getOrBuildIndex(NavGraph graph) {
        SearchIndex cached = INDEX_CACHE.get(graph);
        if (cached != null) {
            return cached;
        }
        SearchIndex built = buildIndex(graph);
        INDEX_CACHE.put(graph, built);
        return built;
    }

    private static SearchIndex buildIndex(NavGraph graph) {
        List<IndexEntry> entries = new ArrayList<>(graph.exits().size() + 2000);

        // Precompute transit lines per station for informative subtitles
        Map<Long, List<String>> stationLineNames = new HashMap<>();
        for (TransitRoute rt : graph.transitRoutes()) {
            if (!rt.isOperational()) continue;
            String rn = rt.displayNameZh();
            Set<Long> seenSt = new HashSet<>();
            for (TransitStop st : rt.stops()) {
                if (seenSt.add(st.stationId())) {
                    List<String> list = stationLineNames.computeIfAbsent(st.stationId(), k -> new ArrayList<>());
                    if (list.size() < 4 && !list.contains(rn)) {
                        list.add(rn);
                    }
                }
            }
        }

        // 1. Station hubs + individual station exits + exit landmarks
        Map<Long, List<StationExit>> byStation = new HashMap<>();
        for (StationExit ex : graph.exits()) {
            byStation.computeIfAbsent(ex.stationId(), k -> new ArrayList<>()).add(ex);
        }

        int minDrv = graph.effectiveMinDriveCompSize();
        int minWlk = graph.effectiveMinWalkCompSize();

        Set<String> seenLandmarks = new HashSet<>();
        for (Map.Entry<Long, List<StationExit>> en : byStation.entrySet()) {
            long stationId = en.getKey();
            List<StationExit> stExits = en.getValue();
            if (stExits.isEmpty()) continue;

            int nEx = stExits.size();
            int[] drvComps = new int[nEx];
            int[] wlkComps = new int[nEx];
            boolean[] strict4Drv = new boolean[nEx];
            ExitRole[] roles = new ExitRole[nEx];
            int maxDrvComp = 0;
            int maxWlkComp = 0;
            boolean anyStreetLike = false;
            for (int i = 0; i < nEx; i++) {
                StationExit ex = stExits.get(i);
                roles[i] = graph.exitRoleOf(ex);
                if (!roles[i].isStrictlyNonStreet()) {
                    anyStreetLike = true;
                }
            }
            for (int i = 0; i < nEx; i++) {
                StationExit ex = stExits.get(i);
                // Strictly exclude indoor PLATFORM_HALL / NON_EXIT_SIGN / TRANSFER_CORRIDOR from street hub pools
                if (anyStreetLike && roles[i].isStrictlyNonStreet()) {
                    drvComps[i] = 0;
                    wlkComps[i] = 0;
                    strict4Drv[i] = false;
                    continue;
                }
                drvComps[i] = roles[i].isDriveUsable() ? maxExitComponentSize(graph, ex, true) : 0;
                wlkComps[i] = (roles[i].isWalkUsable() || roles[i] == ExitRole.CONCOURSE)
                        ? maxExitComponentSize(graph, ex, false) : 0;
                strict4Drv[i] = roles[i].isDriveUsable() && hasStrict4ConnectedRoad(graph, ex, true, minDrv);
                if (drvComps[i] > maxDrvComp) maxDrvComp = drvComps[i];
                if (wlkComps[i] > maxWlkComp) maxWlkComp = wlkComps[i];
            }

            List<StationExit> drivableExits = new ArrayList<>();
            List<StationExit> walkableExits = new ArrayList<>();
            for (int i = 0; i < nEx; i++) {
                StationExit ex = stExits.get(i);
                if (anyStreetLike && roles[i].isStrictlyNonStreet()) continue;
                boolean drvOk = roles[i].isDriveUsable() && (maxDrvComp >= minDrv
                        ? (drvComps[i] >= minDrv)
                        : (maxDrvComp >= Math.min(4, minDrv) && drvComps[i] == maxDrvComp));
                if (drvOk) {
                    drivableExits.add(ex);
                }
                boolean wlkOk = (roles[i].isWalkUsable() || roles[i] == ExitRole.CONCOURSE) && (maxWlkComp >= minWlk
                        ? (wlkComps[i] >= minWlk)
                        : (maxWlkComp > 0 && wlkComps[i] == maxWlkComp));
                if (wlkOk) {
                    walkableExits.add(ex);
                }
            }

            // Choose canonical representative exit: strictly prefer STREET_EXIT surface connected exits (compSize >= 20)
            // over indoor PLATFORM_HALL / TRANSFER_CORRIDOR / NON_EXIT_SIGN or underground 2-node stubs!
            StationExit rep = selectHubRepresentative(graph, stExits, roles, drvComps, wlkComps, strict4Drv,
                    drivableExits, walkableExits, maxDrvComp, maxWlkComp);

            int streetExitCount = 0;
            for (int i = 0; i < nEx; i++) {
                if (!roles[i].isStrictlyNonStreet()) streetExitCount++;
            }
            int displayExitCount = streetExitCount > 0 ? streetExitCount : stExits.size();

            String stZh = rep.stationNameZh();
            String stEn = rep.stationNameEn();
            List<String> lines = stationLineNames.getOrDefault(stationId, List.of());
            String lineSummary = lines.isEmpty() ? "轨道车站" : String.join(" / ", lines);
            String hubTitle = stZh.isEmpty() ? stEn : (stZh.endsWith("站") ? stZh : stZh + "站");
            String hubSub = (stEn.isEmpty() ? "" : stEn + " · ") + lineSummary
                    + " · 共 " + displayExitCount + " 个出入口";

            SearchCandidate hubCand = new SearchCandidate(
                    "station:" + stationId,
                    SearchCandidate.Category.STATION_EXIT,
                    hubTitle,
                    hubSub,
                    rep.x(), rep.y(), rep.z(),
                    stationId,
                    rep.exitCode()
            );
            double hubBoost = 90.0 + Math.min(displayExitCount * 2.5, 25.0) + Math.min(lines.size() * 3.0, 15.0);
            entries.add(IndexEntry.of(hubCand, stZh, stEn, hubSub + " " + stZh + " " + stEn,
                    true, hubBoost, !drivableExits.isEmpty(), null, drivableExits, walkableExits));

            // Individual exits (exclude indoor PLATFORM_HALL & NON_EXIT_SIGN from outdoor exit search!)
            for (int i = 0; i < nEx; i++) {
                StationExit ex = stExits.get(i);
                if (roles[i] == ExitRole.PLATFORM_HALL || roles[i] == ExitRole.NON_EXIT_SIGN) {
                    continue;
                }
                boolean exDrivable = roles[i].isDriveUsable() && (maxDrvComp >= minDrv
                        ? (drvComps[i] >= minDrv)
                        : isDrivableAccessibleExit(graph, ex));
                String exTitle = ex.displayLabelZh();
                String hint = ex.roadHint();
                String exSub = (hint.isEmpty() ? lineSummary : hint)
                        + (ex.fareControl() == FareControl.GATELESS ? " · 免闸进站" : "");
                SearchCandidate exCand = new SearchCandidate(
                        "exit:" + ex.id(),
                        SearchCandidate.Category.STATION_EXIT,
                        exTitle,
                        exSub,
                        ex.x(), ex.y(), ex.z(),
                        stationId,
                        ex.exitCode()
                );
                String blob = exTitle + " " + stZh + " " + stEn + " " + ex.exitCode() + " " + hint + " " + lineSummary;
                entries.add(IndexEntry.of(exCand, exTitle, stEn + " " + ex.exitCode(), blob,
                        false, 45.0, exDrivable, null, null, null));

                // Landmark extraction from distinctive destination hints
                if (!hint.isEmpty() && hint.length() >= 3 && !hint.equals(stZh)) {
                    String lmKey = stationId + ":" + hint;
                    if (seenLandmarks.add(lmKey) && isLandmarkLike(hint)) {
                        SearchCandidate lmCand = new SearchCandidate(
                                "landmark:" + ex.id(),
                                SearchCandidate.Category.LANDMARK,
                                hint,
                                "靠近 " + exTitle,
                                ex.x(), ex.y(), ex.z(),
                                stationId,
                                ex.exitCode()
                        );
                        entries.add(IndexEntry.of(lmCand, hint, stEn, hint + " " + exTitle,
                                false, 20.0, exDrivable, null, null, null));
                    }
                }
            }
        }

        // 2. Named roads grouped by (nameZh, spatial sector ~1.5km) with whole-road usable sample points
        record RoadKey(String nameZh, int sectorX, int sectorZ) {}
        class RoadAccum {
            String nameZh;
            String nameEn = "";
            boolean anyExisting = false;
            boolean anyDrivable = false;
            double totalLen;
            double repX, repY, repZ;
            double bestLen = -1;
            final List<double[]> samples = new ArrayList<>();
        }

        Map<RoadKey, RoadAccum> roadGroups = new HashMap<>();
        for (RoadEdge e : graph.edges()) {
            String nm = e.nameZh();
            if (nm.isEmpty()) continue;
            if (e.passability() == Passability.WATER) continue;
            int nPts = e.pointCount();
            if (nPts == 0) continue;
            boolean drv = e.passability().isDrivable() && !e.isStairway() && !e.hasBrokenGeometry(true);
            if (!drv && e.hasBrokenGeometry(false)) continue;
            int mid = nPts / 2;
            double mx = e.x(mid);
            double my = e.y(mid);
            double mz = e.z(mid);
            int sx = (int) Math.floor(mx / 1600.0);
            int sz = (int) Math.floor(mz / 1600.0);
            RoadKey rk = new RoadKey(nm, sx, sz);
            RoadAccum acc = roadGroups.computeIfAbsent(rk, k -> {
                RoadAccum a = new RoadAccum();
                a.nameZh = nm;
                return a;
            });
            if (acc.nameEn.isEmpty() && !e.nameEn().isEmpty()) {
                acc.nameEn = e.nameEn();
            }
            if (!e.proposed()) {
                acc.anyExisting = true;
            }
            if (drv) {
                acc.anyDrivable = true;
            }
            acc.totalLen += e.lengthM();
            // Sample start, mid, end along each edge with component sizes so connected roads beat isolated stubs
            double drvFlag = drv ? 1.0 : 0.0;
            double drvSz = drv ? Math.max(graph.driveComponentSizeOf(e.fromNode()), graph.driveComponentSizeOf(e.toNode())) : 0.0;
            double wlkSz = Math.max(graph.walkComponentSizeOf(e.fromNode()), graph.walkComponentSizeOf(e.toNode()));
            acc.samples.add(new double[]{e.x(0), e.y(0), e.z(0), drvFlag, drvSz, wlkSz});
            if (nPts > 2) {
                acc.samples.add(new double[]{mx, my, mz, drvFlag, drvSz, wlkSz});
            }
            if (nPts >= 2) {
                acc.samples.add(new double[]{e.x(nPts - 1), e.y(nPts - 1), e.z(nPts - 1), drvFlag, drvSz, wlkSz});
            }
            if ((drv || !acc.anyDrivable) && e.lengthM() > acc.bestLen) {
                acc.bestLen = e.lengthM();
                acc.repX = mx;
                acc.repY = my;
                acc.repZ = mz;
            }
        }

        int roadIdx = 0;
        for (RoadAccum acc : roadGroups.values()) {
            String lenText = acc.totalLen >= 1000.0
                    ? String.format(Locale.ROOT, "%.1f 公里", acc.totalLen / 1000.0)
                    : String.format(Locale.ROOT, "%.0f 米", acc.totalLen);
            String sub = (acc.nameEn.isEmpty() ? "" : acc.nameEn + " · ") + "道路 · 约 " + lenText;
            SearchCandidate rc = new SearchCandidate(
                    "road:" + (roadIdx++),
                    SearchCandidate.Category.ROAD,
                    acc.nameZh,
                    sub,
                    acc.repX, acc.repY, acc.repZ,
                    0L,
                    ""
            );
            double boost = acc.anyExisting ? 75.0 : 15.0;
            if (acc.totalLen >= 300.0) boost += 10.0;
            entries.add(IndexEntry.of(rc, acc.nameZh, acc.nameEn, acc.nameZh + " " + acc.nameEn + " " + sub,
                    false, boost, acc.anyDrivable, List.copyOf(acc.samples), null, null));
        }

        return new SearchIndex(entries);
    }

    private static final double EXIT_CONNECT_MAX_DY = 10.0;

    /**
     * Returns {@code true} when a station exit is NOT a bare platform centroid and snaps to a
     * verified drivable road belonging to a connected component ({@code compSize >= 20}, adapted
     * cleanly for small synthetic test graphs).
     */
    private static boolean isDrivableAccessibleExit(NavGraph graph, StationExit ex) {
        if (ex == null) return false;
        int minDrv = graph.effectiveMinDriveCompSize();
        return maxExitComponentSize(graph, ex, true) >= minDrv;
    }

    private static int maxExitComponentSize(NavGraph graph, StationExit ex, boolean driving) {
        if (ex == null) return 0;
        if (ex.exitCode().isBlank() && ex.snapDistM() > NavRouter.MAX_ROAD_SNAP_M) {
            return 0;
        }
        TravelProfile prof = driving ? TravelProfile.DRIVE_ONLY : TravelProfile.WALK_ONLY;
        List<NearestEdgeHit> hits = graph.findNearbyEdgesStrict(
                ex.x(), ex.y(), ex.z(),
                prof, NavRouter.MAX_ROAD_SNAP_M, EXIT_CONNECT_MAX_DY,
                6, false, true, 0
        );
        int maxSz = 0;
        for (NearestEdgeHit h : hits) {
            RoadEdge e = h.edge();
            int sz = driving
                    ? Math.max(graph.driveComponentSizeOf(e.fromNode()), graph.driveComponentSizeOf(e.toNode()))
                    : Math.max(graph.walkComponentSizeOf(e.fromNode()), graph.walkComponentSizeOf(e.toNode()));
            if (sz > maxSz) maxSz = sz;
        }
        return maxSz;
    }

    private static boolean hasStrict4ConnectedRoad(NavGraph graph, StationExit ex, boolean driving, int minComp) {
        if (ex == null || (ex.exitCode().isBlank() && ex.snapDistM() > NavRouter.MAX_ROAD_SNAP_M)) {
            return false;
        }
        TravelProfile prof = driving ? TravelProfile.DRIVE_ONLY : TravelProfile.WALK_ONLY;
        return !graph.findNearbyEdgesStrict(
                ex.x(), ex.y(), ex.z(),
                prof, NavRouter.MAX_ROAD_SNAP_M, NavRouter.MAX_SNAP_DY,
                1, false, true, minComp
        ).isEmpty();
    }

    private static StationExit selectHubRepresentative(
            NavGraph graph,
            List<StationExit> stExits,
            ExitRole[] roles,
            int[] drvComps,
            int[] wlkComps,
            boolean[] strict4Drv,
            List<StationExit> drivableExits,
            List<StationExit> walkableExits,
            int maxDrvComp,
            int maxWlkComp
    ) {
        List<StationExit> pool;
        if (!drivableExits.isEmpty()) {
            pool = drivableExits;
        } else if (!walkableExits.isEmpty()) {
            pool = walkableExits;
        } else {
            pool = new ArrayList<>();
            for (int i = 0; i < stExits.size(); i++) {
                if (!roles[i].isStrictlyNonStreet()) {
                    pool.add(stExits.get(i));
                }
            }
            if (pool.isEmpty()) {
                int maxAny = Math.max(maxDrvComp, maxWlkComp);
                for (int i = 0; i < stExits.size(); i++) {
                    if (Math.max(drvComps[i], wlkComps[i]) == maxAny) {
                        pool.add(stExits.get(i));
                    }
                }
                if (pool.isEmpty()) {
                    pool = stExits;
                }
            }
        }

        // Rank within the connected pool: prefer STREET_EXIT surface exits over tunnels/concourses/deep stubs
        StationExit best = pool.get(0);
        double bestScore = Double.NEGATIVE_INFINITY;
        for (StationExit ex : pool) {
            int idx = stExits.indexOf(ex);
            double sc = 0.0;
            ExitRole role = idx >= 0 ? roles[idx] : graph.exitRoleOf(ex);
            if (role == ExitRole.STREET_EXIT) sc += 80.0;
            else if (role == ExitRole.WALKWAY_TUNNEL) sc += 30.0;
            else if (role.isStrictlyNonStreet()) sc -= 200.0;
            if (idx >= 0 && strict4Drv[idx]) sc += 50.0;
            String code = ex.exitCode();
            if ("MAIN".equalsIgnoreCase(code)) {
                sc += (ex.y() >= 50.0) ? 45.0 : 10.0;
            } else if ("A1".equalsIgnoreCase(code)) {
                sc += 40.0;
            } else if ("C1".equalsIgnoreCase(code) || "B1".equalsIgnoreCase(code)) {
                sc += 32.0;
            } else if (!code.isBlank()) {
                sc += 20.0;
            }
            sc += Math.min(ex.y(), 90.0) * 0.2;
            if (sc > bestScore) {
                bestScore = sc;
                best = ex;
            }
        }
        return best;
    }

    private static boolean isLandmarkLike(String s) {
        return s.contains("公园") || s.contains("广场") || s.contains("火车站")
                || s.contains("机场") || s.contains("中心") || s.contains("大厦")
                || s.contains("总部") || s.contains("大学") || s.contains("医院")
                || s.contains("体育") || s.contains("博物") || s.contains("教堂")
                || s.contains("塔") || s.contains("港");
    }

    private static String normalize(String s) {
        if (s == null) return "";
        String lower = s.toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(lower.length());
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (!Character.isWhitespace(c) && c != '-' && c != '_' && c != '.' && c != '·' && c != '/' && c != '|') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String compactAlphaNum(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                sb.append(c);
            } else if (c >= 'A' && c <= 'Z') {
                sb.append((char) (c + 32));
            }
        }
        return sb.toString();
    }

    private record ScoredCandidate(SearchCandidate candidate, double score) {}

    private static final class SearchIndex {
        final List<IndexEntry> entries;
        final Map<Long, IndexEntry> stationHubById;
        final Map<String, IndexEntry> byId;

        SearchIndex(List<IndexEntry> entries) {
            this.entries = entries;
            Map<Long, IndexEntry> hubs = new HashMap<>();
            Map<String, IndexEntry> ids = new HashMap<>(entries.size() * 4 / 3 + 8);
            for (IndexEntry e : entries) {
                ids.putIfAbsent(e.candidate.id(), e);
                if (e.isStationHub && e.candidate.stationId() != 0L) {
                    hubs.put(e.candidate.stationId(), e);
                }
            }
            this.stationHubById = hubs;
            this.byId = ids;
        }
    }

    private static final class IndexEntry {
        final SearchCandidate candidate;
        final String titleLower;
        final String primaryKeyNorm;
        final String enCompact;
        final String secondaryEnCompact;
        final String pyFull;
        final String pyInitials;
        final String searchBlobLower;
        final boolean isStationHub;
        final double priorityBoost;
        final boolean drivableAccessible;
        final List<double[]> roadSamples;
        final List<StationExit> drivableStationExits;
        final List<StationExit> walkableStationExits;

        private IndexEntry(
                SearchCandidate candidate,
                String titleLower,
                String primaryKeyNorm,
                String enCompact,
                String secondaryEnCompact,
                String pyFull,
                String pyInitials,
                String searchBlobLower,
                boolean isStationHub,
                double priorityBoost,
                boolean drivableAccessible,
                List<double[]> roadSamples,
                List<StationExit> drivableStationExits,
                List<StationExit> walkableStationExits
        ) {
            this.candidate = candidate;
            this.titleLower = titleLower;
            this.primaryKeyNorm = primaryKeyNorm;
            this.enCompact = enCompact;
            this.secondaryEnCompact = secondaryEnCompact;
            this.pyFull = pyFull;
            this.pyInitials = pyInitials;
            this.searchBlobLower = searchBlobLower;
            this.isStationHub = isStationHub;
            this.priorityBoost = priorityBoost;
            this.drivableAccessible = drivableAccessible;
            this.roadSamples = roadSamples;
            this.drivableStationExits = drivableStationExits;
            this.walkableStationExits = walkableStationExits;
        }

        static IndexEntry of(
                SearchCandidate cand,
                String primaryZh,
                String enName,
                String blob,
                boolean isHub,
                double boost,
                boolean drivableAccessible,
                List<double[]> roadSamples,
                List<StationExit> drivableStationExits,
                List<StationExit> walkableStationExits
        ) {
            String keyBase = (primaryZh == null || primaryZh.isEmpty()) ? cand.titleZh() : primaryZh;
            PinyinSupport.PinyinForms pf = PinyinSupport.toPinyinForms(keyBase);
            String enComp = compactAlphaNum(enName);
            // Also extract first English token (e.g. "Sinwoo" from "Sinwoo|心湖")
            String secEn = "";
            if (enName != null && !enName.isEmpty()) {
                String[] parts = enName.split("[\\s|·,/]+");
                if (parts.length > 1) {
                    secEn = compactAlphaNum(parts[0]);
                }
            }
            return new IndexEntry(
                    cand,
                    cand.titleZh().toLowerCase(Locale.ROOT),
                    normalize(keyBase),
                    enComp,
                    secEn,
                    pf.full(),
                    pf.initials(),
                    blob.toLowerCase(Locale.ROOT),
                    isHub,
                    boost,
                    drivableAccessible,
                    roadSamples,
                    drivableStationExits,
                    walkableStationExits
            );
        }
    }
}
