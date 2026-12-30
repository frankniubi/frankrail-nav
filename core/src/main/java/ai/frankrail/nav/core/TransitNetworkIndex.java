package ai.frankrail.nav.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Flat CSR transit &amp; station-area index (MOTIS/{@code nigiri} + OTP2 {@code StationArea} +
 * GraphHopper subnetwork-safe {@code StreetLinker}).
 *
 * <p>Built lazily once per {@link NavGraph} instance in {@code < 6 ms}, replacing ad-hoc per-query
 * station scans and 24-attempt heuristic retry loops with pre-validated CSR arrays.
 */
public final class TransitNetworkIndex {

    public static final double STATION_GRID_CELL = 64.0;
    public static final double IN_STATION_PLAT_HORIZ_M = 55.0;
    public static final double IN_STATION_PLAT_3D_M = 75.0;
    public static final double IN_STATION_PLAT_DY_M = 18.0;
    public static final double MAX_TRANSFER_WALK_M = 400.0;

    public static final byte XFER_INDOOR_HUB = 0;
    public static final byte XFER_OUTDOOR_ROAD = 1;
    public static final byte XFER_OUTDOOR_PLAZA = 2;

    /** A vertical-level cluster of platforms belonging to one station (e.g. B2/B3 vs elevated 4F). */
    public record PlatformCluster(
            double minX, double maxX,
            double minY, double maxY,
            double minZ, double maxZ
    ) {
        boolean contains(double px, double py, double pz) {
            return px >= minX - 16.0 && px <= maxX + 16.0
                    && pz >= minZ - 16.0 && pz <= maxZ + 16.0
                    && py >= minY - 8.0 && py <= maxY + 14.0;
        }
    }

    /** Station 3D spatial envelope built from all operational platforms + exits. */
    public static final class StationArea {
        final int stationIdx;
        final long stationId;
        final String nameZh;
        final boolean served;
        final TransitStop[] platforms;
        final StationExit[] allExits;
        final StationExit[] walkUsableExits;
        final StationExit[] driveUsableExits;
        final StationExit[] transferExits;
        final StationExit bestStreetExit;
        final PlatformCluster[] clusters;
        final double minX, maxX, minY, maxY, minZ, maxZ;
        final double refX, refY, refZ;

        StationArea(
                int stationIdx, long stationId, String nameZh, boolean served,
                TransitStop[] platforms, StationExit[] allExits,
                StationExit[] walkUsableExits, StationExit[] driveUsableExits,
                StationExit[] transferExits, StationExit bestStreetExit,
                PlatformCluster[] clusters,
                double minX, double maxX, double minY, double maxY, double minZ, double maxZ,
                double refX, double refY, double refZ
        ) {
            this.stationIdx = stationIdx;
            this.stationId = stationId;
            this.nameZh = nameZh;
            this.served = served;
            this.platforms = platforms;
            this.allExits = allExits;
            this.walkUsableExits = walkUsableExits;
            this.driveUsableExits = driveUsableExits;
            this.transferExits = transferExits;
            this.bestStreetExit = bestStreetExit;
            this.clusters = clusters;
            this.minX = minX;
            this.maxX = maxX;
            this.minY = minY;
            this.maxY = maxY;
            this.minZ = minZ;
            this.maxZ = maxZ;
            this.refX = refX;
            this.refY = refY;
            this.refZ = refZ;
        }

        public long stationId() {
            return stationId;
        }

        public String nameZh() {
            return nameZh;
        }

        public double minDistToPlatform3d(double px, double py, double pz) {
            double best = Double.POSITIVE_INFINITY;
            for (TransitStop p : platforms) {
                double d = NavRouter.dist3d(px, py, pz, p.x(), p.y(), p.z());
                if (d < best) best = d;
            }
            return best;
        }
    }

    /** Inverted road-node -> station-exit link used by multi-target access/egress Dijkstras. */
    public record NodeExitLink(
            int stationIdx,
            StationExit exit,
            NearestEdgeHit edgeHit,
            float remEdgeDistM,
            float snapDistM,
            float extraPenaltySec,
            int walkComponent,
            int driveComponent
    ) {}

    final int stationCount;
    final long[] stationIds;
    final Map<Long, Integer> stationIdToIdx;
    final StationArea[] stations;
    private final Map<Long, int[]> stationSpatialGrid;

    // Flat CSR Operational Routes & Stops
    final int routeCount;
    final TransitRoute[] routes;
    final TransitMode[] routeModes;
    final float[] routeWaitSec;
    final float[] routeModeOverheadSec;

    final int[] routeStopOffset;
    final int[] routeStopStationIdx;
    final long[] routeStopPlatformId;
    final float[] routeStopCumHopSec;
    final float[] routeStopCumDwellSec;
    final float[] routeStopCumDistM;

    // Flat CSR Station -> Boarding (routeIdx, stopPos)
    final int[] stationRouteOffset;
    final int[] stationRouteIdx;
    final int[] stationRouteStopPos;

    // Flat CSR Pre-Validated Inter-Station Transfers
    final int[] xferOffset;
    final int[] xferToStationIdx;
    final float[] xferWalkDistM;
    final float[] xferDurationSec;
    final byte[] xferKind;
    final StationExit[] xferFromExit;
    final StationExit[] xferToExit;

    // Inverted Road Node -> Linked Station Exits (sparse map for O(1) lookup inside bounded Dijkstra)
    final Map<Integer, NodeExitLink[]> walkNodeLinks;
    final Map<Integer, NodeExitLink[]> driveNodeLinks;

    private TransitNetworkIndex(
            int stationCount,
            long[] stationIds,
            Map<Long, Integer> stationIdToIdx,
            StationArea[] stations,
            Map<Long, int[]> stationSpatialGrid,
            int routeCount,
            TransitRoute[] routes,
            TransitMode[] routeModes,
            float[] routeWaitSec,
            float[] routeModeOverheadSec,
            int[] routeStopOffset,
            int[] routeStopStationIdx,
            long[] routeStopPlatformId,
            float[] routeStopCumHopSec,
            float[] routeStopCumDwellSec,
            float[] routeStopCumDistM,
            int[] stationRouteOffset,
            int[] stationRouteIdx,
            int[] stationRouteStopPos,
            int[] xferOffset,
            int[] xferToStationIdx,
            float[] xferWalkDistM,
            float[] xferDurationSec,
            byte[] xferKind,
            StationExit[] xferFromExit,
            StationExit[] xferToExit,
            Map<Integer, NodeExitLink[]> walkNodeLinks,
            Map<Integer, NodeExitLink[]> driveNodeLinks
    ) {
        this.stationCount = stationCount;
        this.stationIds = stationIds;
        this.stationIdToIdx = stationIdToIdx;
        this.stations = stations;
        this.stationSpatialGrid = stationSpatialGrid;
        this.routeCount = routeCount;
        this.routes = routes;
        this.routeModes = routeModes;
        this.routeWaitSec = routeWaitSec;
        this.routeModeOverheadSec = routeModeOverheadSec;
        this.routeStopOffset = routeStopOffset;
        this.routeStopStationIdx = routeStopStationIdx;
        this.routeStopPlatformId = routeStopPlatformId;
        this.routeStopCumHopSec = routeStopCumHopSec;
        this.routeStopCumDwellSec = routeStopCumDwellSec;
        this.routeStopCumDistM = routeStopCumDistM;
        this.stationRouteOffset = stationRouteOffset;
        this.stationRouteIdx = stationRouteIdx;
        this.stationRouteStopPos = stationRouteStopPos;
        this.xferOffset = xferOffset;
        this.xferToStationIdx = xferToStationIdx;
        this.xferWalkDistM = xferWalkDistM;
        this.xferDurationSec = xferDurationSec;
        this.xferKind = xferKind;
        this.xferFromExit = xferFromExit;
        this.xferToExit = xferToExit;
        this.walkNodeLinks = walkNodeLinks;
        this.driveNodeLinks = driveNodeLinks;
    }

    public int stationIndexOf(long stationId) {
        Integer idx = stationIdToIdx.get(stationId);
        return idx != null ? idx : -1;
    }

    public StationArea stationAreaById(long stationId) {
        int idx = stationIndexOf(stationId);
        return idx >= 0 ? stations[idx] : null;
    }

    /**
     * OTP2-style StationArea check: returns {@code true} when player at {@code (px, py, pz)} is
     * already inside {@code stationId}'s platform hall, underground/elevated concourse, or
     * immediate entrance threshold — WITHOUT falsely capturing cars driving on an overhead street.
     */
    public boolean isPlayerInsideStation(
            NavGraph graph, double px, double py, double pz, long stationId, boolean onOutdoorRoad
    ) {
        int sIdx = stationIndexOf(stationId);
        if (sIdx < 0) {
            return false;
        }
        return isPlayerInsideStationIdx(px, py, pz, stations[sIdx], onOutdoorRoad);
    }

    /**
     * Finds all served stations whose 3D {@link StationArea} contains {@code (px, py, pz)}.
     */
    public List<StationArea> findContainingStations(
            NavGraph graph, double px, double py, double pz, boolean startUnknownY
    ) {
        if (startUnknownY || stationCount == 0) {
            return List.of();
        }
        boolean onOutdoorRoad = isOnConnectedOutdoorRoad(graph, px, py, pz);
        int cx0 = cell(px, STATION_GRID_CELL);
        int cz0 = cell(pz, STATION_GRID_CELL);
        List<StationArea> out = null;
        Set<Integer> seen = null;
        for (int cx = cx0 - 1; cx <= cx0 + 1; cx++) {
            for (int cz = cz0 - 1; cz <= cz0 + 1; cz++) {
                int[] bucket = stationSpatialGrid.get(pack(cx, cz));
                if (bucket == null) continue;
                for (int sIdx : bucket) {
                    StationArea area = stations[sIdx];
                    if (!area.served) continue;
                    if (seen != null && !seen.add(sIdx)) continue;
                    if (isPlayerInsideStationIdx(px, py, pz, area, onOutdoorRoad)) {
                        if (out == null) {
                            out = new ArrayList<>(4);
                            seen = new HashSet<>(8);
                            seen.add(sIdx);
                        }
                        out.add(area);
                    }
                }
            }
        }
        if (out == null) {
            return List.of();
        }
        out.sort(Comparator.comparingDouble(a -> a.minDistToPlatform3d(px, py, pz)));
        return out;
    }

    /**
     * Finds stations near {@code (gx, gy, gz)} that qualify for direct station destination matching
     * (when the target is explicitly a station exit or sits inside a station envelope).
     */
    public List<StationArea> findDirectTargetStations(
            NavGraph graph, NavTarget target
    ) {
        if (target == null || stationCount == 0) {
            return List.of();
        }
        if (target.kind() == NavTarget.Kind.STATION && target.stationId() != 0L) {
            int sIdx = stationIndexOf(target.stationId());
            if (sIdx >= 0 && stations[sIdx].served) {
                return List.of(stations[sIdx]);
            }
            // Co-located served hub fallback (e.g. station itself only has inactive routes, adjacent hub is active)
            List<StationArea> near = findStationsWithinRadius(target.x(), target.y(), target.z(), 85.0, true);
            if (!near.isEmpty()) {
                return near;
            }
        }
        if (target.kind() == NavTarget.Kind.ROAD_CORRIDOR) {
            return List.of();
        }
        // Legacy coordinate call: if marked as stationExit OR sitting directly inside a station complex
        if (target.isStationExit()) {
            List<StationArea> matched = new ArrayList<>(3);
            for (StationExit ex : graph.findExitsNear(target.x(), target.y(), target.z(), 25.0)) {
                double d3 = NavRouter.dist3d(target.x(), target.y(), target.z(), ex.x(), ex.y(), ex.z());
                if (d3 <= 25.0) {
                    int sIdx = stationIndexOf(ex.stationId());
                    if (sIdx >= 0 && stations[sIdx].served && !matched.contains(stations[sIdx])) {
                        matched.add(stations[sIdx]);
                    }
                }
            }
            if (!matched.isEmpty()) {
                return matched;
            }
        }
        if (!target.unknownY() && !isOnConnectedOutdoorRoad(graph, target.x(), target.y(), target.z())) {
            List<StationArea> containing = findContainingStations(graph, target.x(), target.y(), target.z(), false);
            if (!containing.isEmpty()) {
                // Only treat raw non-exit coordinates as a direct station target if right on a platform/station (< 15m)
                List<StationArea> tight = new ArrayList<>(2);
                for (StationArea area : containing) {
                    if (area.minDistToPlatform3d(target.x(), target.y(), target.z()) <= 15.0) {
                        tight.add(area);
                    }
                }
                if (!tight.isEmpty()) {
                    return tight;
                }
            }
        }
        return List.of();
    }

    public List<StationArea> findStationsWithinRadius(
            double x, double y, double z, double radiusM, boolean servedOnly
    ) {
        int rings = Math.max(1, (int) Math.ceil((radiusM + 55.0) / STATION_GRID_CELL));
        int cx0 = cell(x, STATION_GRID_CELL);
        int cz0 = cell(z, STATION_GRID_CELL);
        List<StationArea> out = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        for (int cx = cx0 - rings; cx <= cx0 + rings; cx++) {
            for (int cz = cz0 - rings; cz <= cz0 + rings; cz++) {
                int[] bucket = stationSpatialGrid.get(pack(cx, cz));
                if (bucket == null) continue;
                for (int sIdx : bucket) {
                    if (!seen.add(sIdx)) continue;
                    StationArea area = stations[sIdx];
                    if (servedOnly && !area.served) continue;
                    double h = Math.hypot(area.refX - x, area.refZ - z);
                    if (h <= radiusM) {
                        out.add(area);
                    }
                }
            }
        }
        out.sort(Comparator.comparingDouble(a -> Math.hypot(a.refX - x, a.refZ - z)));
        return out;
    }

    static boolean isOnConnectedOutdoorRoad(NavGraph graph, double px, double py, double pz) {
        if (graph == null) return false;
        int minComp = graph.effectiveMinWalkCompSize();
        return !graph.findNearbyEdgesStrict(
                px, py, pz, TravelProfile.WALK_ONLY, 8.0, 4.0, 1, false, true, minComp
        ).isEmpty();
    }

    private static boolean isPlayerInsideStationIdx(
            double px, double py, double pz, StationArea area, boolean onOutdoorRoad
    ) {
        double minPlatHoriz = Double.POSITIVE_INFINITY;
        double minPlatDy = Double.POSITIVE_INFINITY;
        double minPlat3d = Double.POSITIVE_INFINITY;
        for (TransitStop p : area.platforms) {
            double h = Math.hypot(p.x() - px, p.z() - pz);
            double dy = Math.abs(p.y() - py);
            double d3 = Math.sqrt(h * h + dy * dy);
            if (d3 < minPlat3d) {
                minPlat3d = d3;
                minPlatHoriz = h;
                minPlatDy = dy;
            }
        }

        // Predicate 1: Directly on or beside a platform hall (e.g. 十六机场铁路 Plat E at 20m / dy=1)
        if (minPlatHoriz <= IN_STATION_PLAT_HORIZ_M && minPlat3d <= IN_STATION_PLAT_3D_M && minPlatDy <= IN_STATION_PLAT_DY_M) {
            if (!onOutdoorRoad || (minPlatHoriz <= 26.0 && minPlatDy <= 6.0)) {
                return true;
            }
        }

        // Predicate 2: Inside a vertical platform-slab cluster or enclosed concourse/mezzanine (e.g. 树园都会 Y=11..48 & Y=112)
        if (!onOutdoorRoad) {
            for (PlatformCluster cl : area.clusters) {
                if (cl.contains(px, py, pz)) {
                    return true;
                }
            }
            if (px >= area.minX - 14.0 && px <= area.maxX + 14.0
                    && pz >= area.minZ - 14.0 && pz <= area.maxZ + 14.0
                    && py >= area.minY - 8.0 && py <= area.maxY + 12.0) {
                return true;
            }
        }

        // Predicate 3: Right on top of a station exit portal threshold (<= 10m XZ, |dy| <= 6m)
        // Note: kept tight (10m) so approaching an exit from 15-20m away on a street still shows normal exit approach!
        for (StationExit ex : area.walkUsableExits) {
            double h = Math.hypot(ex.x() - px, ex.z() - pz);
            double dy = Math.abs(ex.y() - py);
            if (h <= 10.0 && dy <= 6.0) {
                return true;
            }
        }
        return false;
    }

    /** O(1) prefix-sum ride time between stop indices {@code boardPos < alightPos} on route {@code routeIdx}. */
    double rideEtaSec(int routeIdx, int boardPos, int alightPos) {
        int base = routeStopOffset[routeIdx];
        int b = base + boardPos;
        int a = base + alightPos;
        double hopSec = routeStopCumHopSec[a] - routeStopCumHopSec[b];
        double interDwell = (alightPos > boardPos + 1)
                ? (routeStopCumDwellSec[a - 1] - routeStopCumDwellSec[b]) : 0.0;
        return hopSec + interDwell;
    }

    /** O(1) prefix-sum 3D ride distance between stop indices {@code boardPos < alightPos} on route {@code routeIdx}. */
    double rideDistM(int routeIdx, int boardPos, int alightPos) {
        int base = routeStopOffset[routeIdx];
        return routeStopCumDistM[base + alightPos] - routeStopCumDistM[base + boardPos];
    }

    // =========================================================================
    // Builder (Runs Once per NavGraph, < 6 ms)
    // =========================================================================

    static TransitNetworkIndex build(NavGraph graph) {
        List<TransitRoute> opRoutes = new ArrayList<>();
        Map<Long, Integer> stIdToIdx = new HashMap<>(640);
        List<Long> stIdList = new ArrayList<>(640);
        Map<Long, String> stNames = new HashMap<>(640);
        Map<Long, Map<Long, TransitStop>> stPlatMap = new HashMap<>(640);
        Set<Long> servedSet = new HashSet<>(640);

        for (TransitRoute rt : graph.transitRoutes()) {
            if (!rt.isOperational()) continue;
            opRoutes.add(rt);
            for (TransitStop st : rt.stops()) {
                long sid = st.stationId();
                servedSet.add(sid);
                if (!stIdToIdx.containsKey(sid)) {
                    stIdToIdx.put(sid, stIdList.size());
                    stIdList.add(sid);
                }
                if (!st.stationNameZh().isEmpty()) {
                    stNames.putIfAbsent(sid, st.stationNameZh());
                }
                stPlatMap.computeIfAbsent(sid, k -> new HashMap<>()).putIfAbsent(st.platformId(), st);
            }
        }
        for (StationExit ex : graph.exits()) {
            long sid = ex.stationId();
            if (!stIdToIdx.containsKey(sid)) {
                stIdToIdx.put(sid, stIdList.size());
                stIdList.add(sid);
            }
            if (!ex.stationNameZh().isEmpty()) {
                stNames.putIfAbsent(sid, ex.stationNameZh());
            }
        }

        int stCount = stIdList.size();
        long[] stationIds = new long[stCount];
        for (int i = 0; i < stCount; i++) {
            stationIds[i] = stIdList.get(i);
        }

        // 1. Build operational route CSR + prefix sums + stationRoute CSR
        int rtCount = opRoutes.size();
        TransitRoute[] routes = opRoutes.toArray(new TransitRoute[0]);
        TransitMode[] routeModes = new TransitMode[rtCount];
        float[] routeWaitSec = new float[rtCount];
        float[] routeModeOverheadSec = new float[rtCount];
        int[] routeStopOffset = new int[rtCount + 1];

        int totalStops = 0;
        int[] stRouteDeg = new int[stCount];
        for (int r = 0; r < rtCount; r++) {
            TransitRoute rt = routes[r];
            routeModes[r] = rt.mode();
            routeWaitSec[r] = Math.max(15.0f, rt.headwaySec() * 0.5f);
            routeModeOverheadSec[r] = rt.mode() == TransitMode.AIRPLANE ? 55.0f : 0.0f;
            routeStopOffset[r] = totalStops;
            List<TransitStop> stops = rt.stops();
            totalStops += stops.size();
            for (int si = 0; si < stops.size() - 1; si++) {
                int sIdx = stIdToIdx.get(stops.get(si).stationId());
                stRouteDeg[sIdx]++;
            }
        }
        routeStopOffset[rtCount] = totalStops;

        int[] routeStopStationIdx = new int[totalStops];
        long[] routeStopPlatformId = new long[totalStops];
        float[] routeStopCumHopSec = new float[totalStops];
        float[] routeStopCumDwellSec = new float[totalStops];
        float[] routeStopCumDistM = new float[totalStops];

        int[] stationRouteOffset = new int[stCount + 1];
        for (int s = 0; s < stCount; s++) {
            stationRouteOffset[s + 1] = stationRouteOffset[s] + stRouteDeg[s];
        }
        int totalBoards = stationRouteOffset[stCount];
        int[] stationRouteIdx = new int[totalBoards];
        int[] stationRouteStopPos = new int[totalBoards];
        int[] stCursor = Arrays.copyOf(stationRouteOffset, stCount);

        for (int r = 0; r < rtCount; r++) {
            TransitRoute rt = routes[r];
            List<TransitStop> stops = rt.stops();
            int base = routeStopOffset[r];
            double cruise = Math.max(5.0, rt.cruiseSpeedMps());
            double cumHop = 0.0;
            double cumDwell = 0.0;
            double cumDist = 0.0;

            for (int si = 0; si < stops.size(); si++) {
                TransitStop st = stops.get(si);
                int sIdx = stIdToIdx.get(st.stationId());
                routeStopStationIdx[base + si] = sIdx;
                routeStopPlatformId[base + si] = st.platformId();
                if (si > 0) {
                    TransitStop prev = stops.get(si - 1);
                    double hd = NavRouter.dist3d(prev.x(), prev.y(), prev.z(), st.x(), st.y(), st.z());
                    cumDist += hd;
                    cumHop += hd / cruise + 5.0;
                }
                cumDwell += Math.max(5.0, st.dwellSec());
                routeStopCumDistM[base + si] = (float) cumDist;
                routeStopCumHopSec[base + si] = (float) cumHop;
                routeStopCumDwellSec[base + si] = (float) cumDwell;

                if (si < stops.size() - 1) {
                    int pos = stCursor[sIdx]++;
                    stationRouteIdx[pos] = r;
                    stationRouteStopPos[pos] = si;
                }
            }
        }

        // 2. Build StationAreas + ExitRole-aware Subnetwork-Safe Street Links
        MlWeightsOverlay ml = graph.mlWeights();
        int minWalkComp = graph.effectiveMinWalkCompSize();
        int minDriveComp = graph.effectiveMinDriveCompSize();
        StationArea[] stations = new StationArea[stCount];
        Map<Integer, List<NodeExitLink>> walkLinkAcc = new HashMap<>(4096);
        Map<Integer, List<NodeExitLink>> driveLinkAcc = new HashMap<>(4096);
        @SuppressWarnings("unchecked")
        Set<Integer>[] stationWalkComps = new Set[stCount];
        Map<StationExit, Set<Integer>> exitWalkComps = new HashMap<>(graph.exits().size() * 2);

        for (int s = 0; s < stCount; s++) {
            long sid = stationIds[s];
            boolean served = servedSet.contains(sid);
            Map<Long, TransitStop> pMap = stPlatMap.getOrDefault(sid, Map.of());
            TransitStop[] plats = pMap.values().toArray(new TransitStop[0]);
            List<StationExit> rawExits = graph.exitsForStation(sid);
            StationExit[] allExits = rawExits.toArray(new StationExit[0]);

            List<StationExit> walkUsable = new ArrayList<>();
            List<StationExit> driveUsable = new ArrayList<>();
            List<StationExit> transferList = new ArrayList<>();
            List<StationExit> fallbackPool = new ArrayList<>();

            for (StationExit ex : allExits) {
                ExitRole role = graph.exitRoleOf(ex);
                if (role == ExitRole.TRANSFER_CORRIDOR) {
                    transferList.add(ex);
                    continue;
                }
                if (role == ExitRole.PLATFORM_HALL || role == ExitRole.NON_EXIT_SIGN) {
                    continue;
                }
                if (role == ExitRole.STREET_EXIT) {
                    walkUsable.add(ex);
                    driveUsable.add(ex);
                } else if (role == ExitRole.WALKWAY_TUNNEL) {
                    walkUsable.add(ex);
                } else if (role == ExitRole.CONCOURSE) {
                    // Concourse usable only if directly adjacent to a connected street (<= 25m, |dy| <= 4m)
                    boolean onMainWalk = !graph.findNearbyEdgesStrict(
                            ex.x(), ex.y(), ex.z(), TravelProfile.WALK_ONLY, 25.0, 4.0, 1, false, true, minWalkComp
                    ).isEmpty();
                    if (onMainWalk) {
                        walkUsable.add(ex);
                        boolean onMainDrive = !graph.findNearbyEdgesStrict(
                                ex.x(), ex.y(), ex.z(), TravelProfile.DRIVE_ONLY, 25.0, 4.0, 1, false, true, minDriveComp
                        ).isEmpty();
                        if (onMainDrive) driveUsable.add(ex);
                    } else {
                        fallbackPool.add(ex);
                    }
                }
            }
            // Station-level safety fallback: never leave a served station with zero usable exits if it has ANY exits
            if (walkUsable.isEmpty() && allExits.length > 0) {
                if (!fallbackPool.isEmpty()) {
                    walkUsable.addAll(fallbackPool);
                } else {
                    for (StationExit ex : allExits) {
                        if (graph.exitRoleOf(ex) != ExitRole.NON_EXIT_SIGN) {
                            walkUsable.add(ex);
                        }
                    }
                    if (walkUsable.isEmpty()) {
                        walkUsable.add(allExits[0]);
                    }
                }
            }

            // Link usable exits to road nodes (preferring main connected components >= 20, GraphHopper StreetLinker)
            Set<Integer> sWalkComps = new HashSet<>();
            stationWalkComps[s] = sWalkComps;
            StationExit bestStreet = null;
            double bestStreetScore = Double.POSITIVE_INFINITY;

            for (StationExit ex : walkUsable) {
                double mlScore = ml.exitUsabilityScore(ex.stationId(), ex.exitCode());
                float mlPenSec = mlScore < 0.25 ? 180.0f : (float) ((1.0 - mlScore) * 30.0);
                List<NearestEdgeHit> wHits = linkExitToRoad(graph, ex, false, minWalkComp);
                Set<Integer> exComps = new HashSet<>(4);
                int maxCompSz = 0;
                for (NearestEdgeHit h : wHits) {
                    RoadEdge e = h.edge();
                    int cFrom = graph.walkComponentOf(e.fromNode());
                    int cTo = graph.walkComponentOf(e.toNode());
                    int sz = Math.max(graph.walkComponentSizeOf(e.fromNode()), graph.walkComponentSizeOf(e.toNode()));
                    if (sz > maxCompSz) maxCompSz = sz;
                    if (cFrom >= 0) { sWalkComps.add(cFrom); exComps.add(cFrom); }
                    if (cTo >= 0) { sWalkComps.add(cTo); exComps.add(cTo); }
                    float remFrom = (float) (e.lengthM() * h.alongRatio());
                    float remTo = (float) (e.lengthM() * (1.0 - h.alongRatio()));
                    float snapD = (float) h.dist2d();
                    int dcFrom = graph.driveComponentOf(e.fromNode());
                    int dcTo = graph.driveComponentOf(e.toNode());
                    walkLinkAcc.computeIfAbsent(e.fromNode(), k -> new ArrayList<>(2))
                            .add(new NodeExitLink(s, ex, h, remFrom, snapD, mlPenSec, cFrom, dcFrom));
                    walkLinkAcc.computeIfAbsent(e.toNode(), k -> new ArrayList<>(2))
                            .add(new NodeExitLink(s, ex, h, remTo, snapD, mlPenSec, cTo, dcTo));
                }
                exitWalkComps.put(ex, exComps);

                // Score best street representative exit for station
                double roleBonus = graph.exitRoleOf(ex) == ExitRole.STREET_EXIT ? 0.0 : 40.0;
                double compBonus = maxCompSz >= minWalkComp ? 0.0 : 80.0;
                double codePen = "MAIN".equalsIgnoreCase(ex.exitCode()) ? 15.0 : 0.0;
                double sc = roleBonus + compBonus + codePen + mlPenSec + Math.min(ex.snapDistM(), 100.0) * 0.25;
                if (sc < bestStreetScore) {
                    bestStreetScore = sc;
                    bestStreet = ex;
                }
            }

            for (StationExit ex : driveUsable) {
                double mlScore = ml.exitUsabilityScore(ex.stationId(), ex.exitCode());
                float mlPenSec = mlScore < 0.25 ? 180.0f : (float) ((1.0 - mlScore) * 30.0);
                List<NearestEdgeHit> dHits = linkExitToRoad(graph, ex, true, minDriveComp);
                for (NearestEdgeHit h : dHits) {
                    RoadEdge e = h.edge();
                    int wcFrom = graph.walkComponentOf(e.fromNode());
                    int wcTo = graph.walkComponentOf(e.toNode());
                    int dcFrom = graph.driveComponentOf(e.fromNode());
                    int dcTo = graph.driveComponentOf(e.toNode());
                    float remFrom = (float) (e.lengthM() * h.alongRatio());
                    float remTo = (float) (e.lengthM() * (1.0 - h.alongRatio()));
                    float snapD = (float) h.dist2d();
                    driveLinkAcc.computeIfAbsent(e.fromNode(), k -> new ArrayList<>(2))
                            .add(new NodeExitLink(s, ex, h, remFrom, snapD, mlPenSec, wcFrom, dcFrom));
                    driveLinkAcc.computeIfAbsent(e.toNode(), k -> new ArrayList<>(2))
                            .add(new NodeExitLink(s, ex, h, remTo, snapD, mlPenSec, wcTo, dcTo));
                }
            }

            if (bestStreet == null && allExits.length > 0) {
                bestStreet = allExits[0];
            }

            // Compute StationArea 3D bounding box + vertical platform clusters
            PlatformCluster[] clusters = buildPlatformClusters(plats);
            double minX = Double.POSITIVE_INFINITY, maxX = Double.NEGATIVE_INFINITY;
            double minY = Double.POSITIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY;
            double minZ = Double.POSITIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
            double sumX = 0, sumY = 0, sumZ = 0;
            int refN = 0;

            for (TransitStop p : plats) {
                if (p.x() < minX) minX = p.x();
                if (p.x() > maxX) maxX = p.x();
                if (p.y() < minY) minY = p.y();
                if (p.y() > maxY) maxY = p.y();
                if (p.z() < minZ) minZ = p.z();
                if (p.z() > maxZ) maxZ = p.z();
                sumX += p.x(); sumY += p.y(); sumZ += p.z(); refN++;
            }
            double platRefX = refN > 0 ? sumX / refN : 0;
            double platRefZ = refN > 0 ? sumZ / refN : 0;
            for (StationExit ex : allExits) {
                // Keep bbox tight: include exits within 260m of platforms (or all exits if no platforms)
                if (refN == 0 || Math.hypot(ex.x() - platRefX, ex.z() - platRefZ) <= 260.0) {
                    if (ex.x() < minX) minX = ex.x();
                    if (ex.x() > maxX) maxX = ex.x();
                    if (ex.y() < minY) minY = ex.y();
                    if (ex.y() > maxY) maxY = ex.y();
                    if (ex.z() < minZ) minZ = ex.z();
                    if (ex.z() > maxZ) maxZ = ex.z();
                }
                if (refN == 0) {
                    sumX += ex.x(); sumY += ex.y(); sumZ += ex.z(); refN++;
                }
            }
            if (!Double.isFinite(minX)) {
                minX = maxX = minY = maxY = minZ = maxZ = 0.0;
            }
            double refX = bestStreet != null ? bestStreet.x() : (refN > 0 ? sumX / refN : 0.0);
            double refY = bestStreet != null ? bestStreet.y() : (refN > 0 ? sumY / refN : 64.0);
            double refZ = bestStreet != null ? bestStreet.z() : (refN > 0 ? sumZ / refN : 0.0);

            stations[s] = new StationArea(
                    s, sid, stNames.getOrDefault(sid, ""), served,
                    plats, allExits,
                    walkUsable.toArray(new StationExit[0]),
                    driveUsable.toArray(new StationExit[0]),
                    transferList.toArray(new StationExit[0]),
                    bestStreet, clusters,
                    minX, maxX, minY, maxY, minZ, maxZ,
                    refX, refY, refZ
            );
        }

        // Freeze node-exit link maps (deduplicating per station to best exit per node)
        Map<Integer, NodeExitLink[]> walkNodeLinks = freezeNodeLinks(walkLinkAcc);
        Map<Integer, NodeExitLink[]> driveNodeLinks = freezeNodeLinks(driveLinkAcc);

        // 3. Build 64m XZ padded station spatial grid
        Map<Long, List<Integer>> tmpGrid = new HashMap<>(stCount * 4);
        for (int s = 0; s < stCount; s++) {
            StationArea a = stations[s];
            int cxMin = cell(a.minX - IN_STATION_PLAT_HORIZ_M, STATION_GRID_CELL);
            int cxMax = cell(a.maxX + IN_STATION_PLAT_HORIZ_M, STATION_GRID_CELL);
            int czMin = cell(a.minZ - IN_STATION_PLAT_HORIZ_M, STATION_GRID_CELL);
            int czMax = cell(a.maxZ + IN_STATION_PLAT_HORIZ_M, STATION_GRID_CELL);
            // Guard against corrupt huge station bboxes
            if (cxMax - cxMin > 12 || czMax - czMin > 12) {
                cxMin = cell(a.refX - IN_STATION_PLAT_HORIZ_M, STATION_GRID_CELL);
                cxMax = cell(a.refX + IN_STATION_PLAT_HORIZ_M, STATION_GRID_CELL);
                czMin = cell(a.refZ - IN_STATION_PLAT_HORIZ_M, STATION_GRID_CELL);
                czMax = cell(a.refZ + IN_STATION_PLAT_HORIZ_M, STATION_GRID_CELL);
            }
            for (int cx = cxMin; cx <= cxMax; cx++) {
                for (int cz = czMin; cz <= czMax; cz++) {
                    tmpGrid.computeIfAbsent(pack(cx, cz), k -> new ArrayList<>(4)).add(s);
                }
            }
        }
        Map<Long, int[]> stationSpatialGrid = new HashMap<>(tmpGrid.size() * 4 / 3 + 8);
        for (Map.Entry<Long, List<Integer>> en : tmpGrid.entrySet()) {
            List<Integer> list = en.getValue();
            int[] arr = new int[list.size()];
            for (int i = 0; i < list.size(); i++) arr[i] = list.get(i);
            stationSpatialGrid.put(en.getKey(), arr);
        }

        // 4. Build Pre-Validated Inter-Station Transfer CSR (INDOOR_HUB + Road-Verified + Short Plaza <= 400m)
        @SuppressWarnings("unchecked")
        List<PendingXferHolder>[] xferLists = new List[stCount];
        Map<Long, List<Integer>> xferBuckets = new HashMap<>(stCount * 2);
        for (int s = 0; s < stCount; s++) {
            if (!stations[s].served) continue;
            long bk = pack(cell(stations[s].refX, 400.0), cell(stations[s].refZ, 400.0));
            xferBuckets.computeIfAbsent(bk, k -> new ArrayList<>(4)).add(s);
        }

        int totalXfers = 0;
        for (int sA = 0; sA < stCount; sA++) {
            StationArea a = stations[sA];
            if (!a.served) continue;
            int cx = cell(a.refX, 400.0);
            int cz = cell(a.refZ, 400.0);
            List<PendingXferHolder> list = new ArrayList<>(8);

            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    List<Integer> bList = xferBuckets.get(pack(cx + dx, cz + dz));
                    if (bList == null) continue;
                    for (int sB : bList) {
                        if (sB == sA) continue;
                        StationArea b = stations[sB];
                        double refDist = Math.hypot(a.refX - b.refX, a.refZ - b.refZ);
                        if (refDist > MAX_TRANSFER_WALK_M + 120.0) continue;

                        PendingXferHolder xfer = evaluateStationTransferInternal(
                                a, b, stationWalkComps[sA], stationWalkComps[sB], exitWalkComps, ml);
                        if (xfer != null) {
                            list.add(xfer);
                        }
                    }
                }
            }
            if (!list.isEmpty()) {
                list.sort(Comparator.comparingInt((PendingXferHolder x) -> x.kind).thenComparingDouble(x -> x.durSec));
                if (list.size() > 10) {
                    list = new ArrayList<>(list.subList(0, 10));
                }
                xferLists[sA] = list;
                totalXfers += list.size();
            }
        }

        int[] xferOffset = new int[stCount + 1];
        int[] xferToStationIdx = new int[totalXfers];
        float[] xferWalkDistM = new float[totalXfers];
        float[] xferDurationSec = new float[totalXfers];
        byte[] xferKind = new byte[totalXfers];
        StationExit[] xferFromExit = new StationExit[totalXfers];
        StationExit[] xferToExit = new StationExit[totalXfers];

        int xp = 0;
        for (int s = 0; s < stCount; s++) {
            xferOffset[s] = xp;
            List<PendingXferHolder> list = xferLists[s];
            if (list != null) {
                for (PendingXferHolder x : list) {
                    xferToStationIdx[xp] = x.toIdx;
                    xferWalkDistM[xp] = x.walkDistM;
                    xferDurationSec[xp] = x.durSec;
                    xferKind[xp] = x.kind;
                    xferFromExit[xp] = x.fromEx;
                    xferToExit[xp] = x.toEx;
                    xp++;
                }
            }
        }
        xferOffset[stCount] = xp;

        return new TransitNetworkIndex(
                stCount, stationIds, stIdToIdx, stations, stationSpatialGrid,
                rtCount, routes, routeModes, routeWaitSec, routeModeOverheadSec,
                routeStopOffset, routeStopStationIdx, routeStopPlatformId,
                routeStopCumHopSec, routeStopCumDwellSec, routeStopCumDistM,
                stationRouteOffset, stationRouteIdx, stationRouteStopPos,
                xferOffset, xferToStationIdx, xferWalkDistM, xferDurationSec, xferKind,
                xferFromExit, xferToExit, walkNodeLinks, driveNodeLinks
        );
    }

    private static List<NearestEdgeHit> linkExitToRoad(NavGraph graph, StationExit ex, boolean driving, int minComp) {
        TravelProfile prof = driving ? TravelProfile.DRIVE_ONLY : TravelProfile.WALK_ONLY;
        // 1. Main-component edges within (60m XZ, |dy| <= 10m)
        List<NearestEdgeHit> hits = graph.findNearbyEdgesStrict(
                ex.x(), ex.y(), ex.z(), prof, NavRouter.MAX_ROAD_SNAP_M, 10.0, 4, false, true, minComp);
        if (!hits.isEmpty()) {
            return hits;
        }
        // 2. Main-component drop-off within (80m XZ, unknownY)
        hits = graph.findNearbyEdgesStrict(
                ex.x(), ex.y(), ex.z(), prof, 80.0, NavRouter.MAX_SNAP_DY, 4, true, true, minComp);
        if (!hits.isEmpty()) {
            return hits;
        }
        // 3. Local-island fallback within (60m XZ, |dy| <= 10m) so island-local access still works
        return graph.findNearbyEdgesStrict(
                ex.x(), ex.y(), ex.z(), prof, NavRouter.MAX_ROAD_SNAP_M, 10.0, 4, false, true, 0);
    }

    private static PlatformCluster[] buildPlatformClusters(TransitStop[] plats) {
        if (plats.length == 0) {
            return new PlatformCluster[0];
        }
        TransitStop[] sorted = Arrays.copyOf(plats, plats.length);
        Arrays.sort(sorted, Comparator.comparingDouble(TransitStop::y));
        List<PlatformCluster> clusters = new ArrayList<>(4);
        int i = 0;
        while (i < sorted.length) {
            double cMinX = sorted[i].x(), cMaxX = sorted[i].x();
            double cMinY = sorted[i].y(), cMaxY = sorted[i].y();
            double cMinZ = sorted[i].z(), cMaxZ = sorted[i].z();
            int j = i + 1;
            while (j < sorted.length && sorted[j].y() - cMaxY <= 8.0) {
                TransitStop p = sorted[j];
                if (p.x() < cMinX) cMinX = p.x();
                if (p.x() > cMaxX) cMaxX = p.x();
                if (p.y() < cMinY) cMinY = p.y();
                if (p.y() > cMaxY) cMaxY = p.y();
                if (p.z() < cMinZ) cMinZ = p.z();
                if (p.z() > cMaxZ) cMaxZ = p.z();
                j++;
            }
            clusters.add(new PlatformCluster(cMinX, cMaxX, cMinY, cMaxY, cMinZ, cMaxZ));
            i = j;
        }
        return clusters.toArray(new PlatformCluster[0]);
    }

    private static Map<Integer, NodeExitLink[]> freezeNodeLinks(Map<Integer, List<NodeExitLink>> acc) {
        if (acc.isEmpty()) {
            return Map.of();
        }
        Map<Integer, NodeExitLink[]> out = new HashMap<>(acc.size() * 4 / 3 + 8);
        for (Map.Entry<Integer, List<NodeExitLink>> en : acc.entrySet()) {
            List<NodeExitLink> raw = en.getValue();
            if (raw.size() == 1) {
                out.put(en.getKey(), new NodeExitLink[]{raw.get(0)});
                continue;
            }
            // Keep best exit per station at this road node
            Map<Integer, NodeExitLink> bestBySt = new HashMap<>(raw.size() * 2);
            for (NodeExitLink link : raw) {
                NodeExitLink prev = bestBySt.get(link.stationIdx());
                if (prev == null
                        || (link.remEdgeDistM() + link.snapDistM() + link.extraPenaltySec())
                        < (prev.remEdgeDistM() + prev.snapDistM() + prev.extraPenaltySec())) {
                    bestBySt.put(link.stationIdx(), link);
                }
            }
            out.put(en.getKey(), bestBySt.values().toArray(new NodeExitLink[0]));
        }
        return out;
    }

    private static PendingXferHolder evaluateStationTransferInternal(
            StationArea a, StationArea b,
            Set<Integer> compsA, Set<Integer> compsB,
            Map<StationExit, Set<Integer>> exitComps,
            MlWeightsOverlay ml
    ) {
        StationExit repA = a.bestStreetExit != null ? a.bestStreetExit : (a.allExits.length > 0 ? a.allExits[0] : null);
        StationExit repB = b.bestStreetExit != null ? b.bestStreetExit : (b.allExits.length > 0 ? b.allExits[0] : null);

        // Tier 1: INDOOR_HUB (co-located complex OR mined TRANSFER_CORRIDOR exit pointing to station B)
        boolean coLocated = (repA != null && repB != null && NavRouter.isCoLocatedStationComplex(repA, repB));
        if (!coLocated && !a.nameZh.isEmpty() && !b.nameZh.isEmpty()) {
            double h = Math.hypot(a.refX - b.refX, a.refZ - b.refZ);
            if (h <= 65.0) {
                String na = a.nameZh.replace("站", "").trim();
                String nb = b.nameZh.replace("站", "").trim();
                if (na.length() >= 2 && nb.length() >= 2
                        && (na.startsWith(nb.substring(0, 2)) || nb.startsWith(na.substring(0, 2))
                        || na.contains(nb) || nb.contains(na))) {
                    coLocated = true;
                }
            }
        }
        if (!coLocated) {
            // Check mined TRANSFER_CORRIDOR exits (e.g. 树园北 E7, 十六机场南 E3, 鲤城火车站 E2, 丽乡山阴 E21)
            coLocated = hasTransferCorridorTo(a, b) || hasTransferCorridorTo(b, a);
        }
        if (coLocated) {
            double d = minPlatformOrRefDist(a, b);
            if (d <= MAX_TRANSFER_WALK_M) {
                double defDur = Math.max(25.0, d / 3.8 + 30.0);
                double dur = ml.transferSecOrDefault(a.stationId, b.stationId, defDur);
                return new PendingXferHolder(b.stationIdx, (float) d, (float) dur, XFER_INDOOR_HUB, repA, repB);
            }
        }

        // Tier 2: OUTDOOR_ROAD_VERIFIED — pair of walk-usable STREET_EXITs sharing the exact same walkComponent!
        if (compsA != null && compsB != null && !compsA.isEmpty() && !compsB.isEmpty()) {
            StationExit bestA = null, bestB = null;
            double bestD = MAX_TRANSFER_WALK_M;
            for (StationExit ea : a.walkUsableExits) {
                Set<Integer> ca = exitComps.get(ea);
                if (ca == null || ca.isEmpty()) continue;
                for (StationExit eb : b.walkUsableExits) {
                    double h = Math.hypot(ea.x() - eb.x(), ea.z() - eb.z());
                    if (h >= bestD) continue;
                    Set<Integer> cb = exitComps.get(eb);
                    if (cb == null || cb.isEmpty()) continue;
                    if (sharesAny(ca, cb)) {
                        bestD = h;
                        bestA = ea;
                        bestB = eb;
                    }
                }
            }
            if (bestA != null && bestB != null) {
                double defDur = (bestD * 1.18) / 4.2 + 40.0;
                double dur = ml.transferSecOrDefault(a.stationId, b.stationId, defDur);
                return new PendingXferHolder(b.stationIdx, (float) bestD, (float) dur, XFER_OUTDOOR_ROAD, bestA, bestB);
            }
        }

        // Tier 3: OUTDOOR_SHORT_PLAZA — flat walkable plaza gap <= 60m XZ, |dy| <= 4m
        StationExit bestA = null, bestB = null;
        double bestD = NavRouter.MAX_ROAD_SNAP_M;
        for (StationExit ea : a.walkUsableExits) {
            for (StationExit eb : b.walkUsableExits) {
                double h = Math.hypot(ea.x() - eb.x(), ea.z() - eb.z());
                double dy = Math.abs(ea.y() - eb.y());
                if (h <= bestD && dy <= NavRouter.MAX_SNAP_DY) {
                    bestD = h;
                    bestA = ea;
                    bestB = eb;
                }
            }
        }
        if (bestA != null && bestB != null) {
            double defDur = bestD / 3.8 + 40.0;
            double dur = ml.transferSecOrDefault(a.stationId, b.stationId, defDur);
            return new PendingXferHolder(b.stationIdx, (float) bestD, (float) dur, XFER_OUTDOOR_PLAZA, bestA, bestB);
        }

        return null;
    }

    private record PendingXferHolder(int toIdx, float walkDistM, float durSec, byte kind, StationExit fromEx, StationExit toEx) {}

    private static boolean hasTransferCorridorTo(StationArea from, StationArea to) {
        if (from.transferExits.length == 0) return false;
        String cleanTo = to.nameZh.replace("站", "").trim();
        for (StationExit tx : from.transferExits) {
            double h = Math.hypot(tx.x() - to.refX, tx.z() - to.refZ);
            if (h <= 105.0) {
                return true;
            }
            if (h <= 220.0 && cleanTo.length() >= 2 && tx.roadHint().contains(cleanTo)) {
                return true;
            }
        }
        return false;
    }

    private static double minPlatformOrRefDist(StationArea a, StationArea b) {
        double best = Math.hypot(a.refX - b.refX, a.refZ - b.refZ);
        for (TransitStop pa : a.platforms) {
            for (TransitStop pb : b.platforms) {
                double d = Math.hypot(pa.x() - pb.x(), pa.z() - pb.z());
                if (d < best) best = d;
            }
        }
        return best;
    }

    private static boolean sharesAny(Set<Integer> a, Set<Integer> b) {
        for (int v : a) {
            if (b.contains(v)) return true;
        }
        return false;
    }

    private static int cell(double v, double size) {
        return (int) Math.floor(v / size);
    }

    private static long pack(int cx, int cz) {
        return (((long) cx) << 32) | (cz & 0xFFFFFFFFL);
    }
}
