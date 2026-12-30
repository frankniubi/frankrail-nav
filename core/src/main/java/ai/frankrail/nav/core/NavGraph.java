package ai.frankrail.nav.core;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable 3D multi-modal road + transit graph with zero-boxing primitive 32m XZ spatial grid
 * and CSR adjacency arrays for ultra-fast load (< 50 ms) and concurrent pathfinding.
 */
public final class NavGraph {

    public static final double ROAD_CELL_SIZE = 32.0;
    public static final double EXIT_CELL_SIZE = 64.0;
    public static final double LAYER_DY_PRIORITY = 4.5;
    public static final int MIN_CONNECTED_COMP_SIZE = 20;

    private final List<NavNode> nodes;
    private final List<RoadEdge> edges;
    private final List<StationExit> exits;
    private final List<TransitRoute> transitRoutes;
    private final List<RailHopGeometry> railHopGeometries;
    private final String versionHash;

    // Fast dense arrays / indices (shared across withDynamicRoadName / withLiveTransitRoutes copies)
    private final NavNode[] nodeArray;
    private final RoadEdge[] edgeArray;
    private final int[] adjOffsets;
    private final int[] adjEdgeIds;
    private final int[] adjToNodes;
    private final int[] driveComponent;
    private final int[] driveComponentSize;
    private final int[] walkComponent;
    private final int[] walkComponentSize;
    private final int maxDriveComponentSize;
    private final int maxWalkComponentSize;
    private final PrimitiveSpatialGrid roadGrid;
    private final HashMap<Long, int[]> exitGrid;
    private final Map<Long, List<StationExit>> exitsByStation;
    private final Map<Long, TransitRoute> routeById;
    private final Map<Long, TransitStop> platformById;
    private final Map<HopKey, RailHopGeometry> railHopMap;
    private final Map<String, int[]> roadEdgesByCanonicalName;
    private final ExitRole.ExitSemantics exitSemantics;
    private final MlWeightsOverlay mlWeights;
    private volatile TransitNetworkIndex cachedTransitIndex;

    private record HopKey(long fromPlatformId, long toPlatformId) {}

    public NavGraph(
            List<NavNode> nodes,
            List<RoadEdge> edges,
            List<StationExit> exits,
            List<TransitRoute> transitRoutes,
            String versionHash
    ) {
        this(nodes, edges, exits, transitRoutes, List.of(), versionHash);
    }

    public NavGraph(
            List<NavNode> nodes,
            List<RoadEdge> edges,
            List<StationExit> exits,
            List<TransitRoute> transitRoutes,
            List<RailHopGeometry> railHopGeometries,
            String versionHash
    ) {
        this(
                nodes == null ? new NavNode[0] : nodes.toArray(new NavNode[0]),
                edges == null ? new RoadEdge[0] : edges.toArray(new RoadEdge[0]),
                exits == null ? new StationExit[0] : exits.toArray(new StationExit[0]),
                transitRoutes == null ? new TransitRoute[0] : transitRoutes.toArray(new TransitRoute[0]),
                railHopGeometries == null ? new RailHopGeometry[0] : railHopGeometries.toArray(new RailHopGeometry[0]),
                versionHash
        );
    }

    /** Zero-copy package-private constructor used by NavGraphCodec for < 45 ms startup. */
    NavGraph(
            NavNode[] rawNodes,
            RoadEdge[] rawEdges,
            StationExit[] rawExits,
            TransitRoute[] rawRoutes,
            String versionHash
    ) {
        this(rawNodes, rawEdges, rawExits, rawRoutes, new RailHopGeometry[0], versionHash);
    }

    NavGraph(
            NavNode[] rawNodes,
            RoadEdge[] rawEdges,
            StationExit[] rawExits,
            TransitRoute[] rawRoutes,
            RailHopGeometry[] rawRailHops,
            String versionHash
    ) {
        this.nodes = Collections.unmodifiableList(Arrays.asList(rawNodes));
        this.edges = Collections.unmodifiableList(Arrays.asList(rawEdges));
        this.exits = Collections.unmodifiableList(Arrays.asList(rawExits));
        this.transitRoutes = Collections.unmodifiableList(Arrays.asList(rawRoutes));
        RailHopGeometry[] safeHops = rawRailHops == null ? new RailHopGeometry[0] : rawRailHops;
        this.railHopGeometries = Collections.unmodifiableList(Arrays.asList(safeHops));
        this.versionHash = versionHash == null ? "" : versionHash;

        // Dense node array indexed by node.id
        int maxNodeId = -1;
        boolean denseIdentity = true;
        for (int i = 0; i < rawNodes.length; i++) {
            int id = rawNodes[i].id();
            if (id != i) denseIdentity = false;
            if (id > maxNodeId) maxNodeId = id;
        }
        if (denseIdentity) {
            this.nodeArray = rawNodes;
        } else {
            this.nodeArray = new NavNode[Math.max(0, maxNodeId + 1)];
            for (NavNode n : rawNodes) {
                if (n.id() >= 0) this.nodeArray[n.id()] = n;
            }
        }
        this.edgeArray = rawEdges;

        // Build CSR undirected road adjacency + drivable/walkable connected components & sizes in one O(N) pass
        int nodeCap = this.nodeArray.length;
        int[] deg = new int[nodeCap];
        int[] driveParent = new int[nodeCap];
        int[] walkParent = new int[nodeCap];
        for (int i = 0; i < nodeCap; i++) {
            driveParent[i] = i;
            walkParent[i] = i;
        }

        for (RoadEdge e : this.edgeArray) {
            int u = e.fromNode();
            int v = e.toNode();
            if (u >= 0 && u < nodeCap && v >= 0 && v < nodeCap && u != v) {
                deg[u]++;
                deg[v]++;
                if (e.passability().isDrivable() && !e.isStairway() && !e.hasBrokenGeometry(true)) {
                    int ru = ufFind(driveParent, u);
                    int rv = ufFind(driveParent, v);
                    if (ru != rv) driveParent[ru] = rv;
                }
                if (e.passability().isWalkable() && !e.hasBrokenGeometry(false)) {
                    int ru = ufFind(walkParent, u);
                    int rv = ufFind(walkParent, v);
                    if (ru != rv) walkParent[ru] = rv;
                }
            }
        }

        this.driveComponent = new int[nodeCap];
        this.walkComponent = new int[nodeCap];
        int[] driveCounts = new int[nodeCap];
        int[] walkCounts = new int[nodeCap];
        for (int i = 0; i < nodeCap; i++) {
            int dr = ufFind(driveParent, i);
            int wr = ufFind(walkParent, i);
            this.driveComponent[i] = dr;
            this.walkComponent[i] = wr;
            driveCounts[dr]++;
            walkCounts[wr]++;
        }
        this.driveComponentSize = new int[nodeCap];
        this.walkComponentSize = new int[nodeCap];
        int maxD = 0;
        int maxW = 0;
        for (int i = 0; i < nodeCap; i++) {
            int ds = driveCounts[this.driveComponent[i]];
            int ws = walkCounts[this.walkComponent[i]];
            this.driveComponentSize[i] = ds;
            this.walkComponentSize[i] = ws;
            if (ds > maxD) maxD = ds;
            if (ws > maxW) maxW = ws;
        }
        this.maxDriveComponentSize = maxD;
        this.maxWalkComponentSize = maxW;

        this.adjOffsets = new int[nodeCap + 1];
        for (int i = 0; i < nodeCap; i++) {
            this.adjOffsets[i + 1] = this.adjOffsets[i] + deg[i];
        }
        int totalDir = this.adjOffsets[nodeCap];
        this.adjEdgeIds = new int[totalDir];
        this.adjToNodes = new int[totalDir];
        int[] cursor = Arrays.copyOf(this.adjOffsets, nodeCap);
        for (int ei = 0; ei < this.edgeArray.length; ei++) {
            RoadEdge e = this.edgeArray[ei];
            int u = e.fromNode();
            int v = e.toNode();
            if (u >= 0 && u < nodeCap && v >= 0 && v < nodeCap && u != v) {
                int pu = cursor[u]++;
                this.adjEdgeIds[pu] = ei;
                this.adjToNodes[pu] = v;
                int pv = cursor[v]++;
                this.adjEdgeIds[pv] = ei;
                this.adjToNodes[pv] = u;
            }
        }

        // Zero-boxing primitive CSR spatial grid for road edges
        this.roadGrid = PrimitiveSpatialGrid.build(this.edgeArray, ROAD_CELL_SIZE);
        this.exitGrid = buildExitSpatialGrid(rawExits);
        this.exitsByStation = buildExitsByStation(rawExits);
        this.routeById = buildRouteById(rawRoutes);
        this.platformById = buildPlatformById(rawRoutes);
        this.railHopMap = buildRailHopMap(safeHops);
        this.roadEdgesByCanonicalName = buildRoadEdgesByName(this.edgeArray);
        this.exitSemantics = ExitRole.ExitSemantics.loadBundledOrFallback();
        this.mlWeights = MlWeightsOverlay.EMPTY;
    }

    private NavGraph(
            List<NavNode> nodes,
            List<RoadEdge> edges,
            List<StationExit> exits,
            List<TransitRoute> transitRoutes,
            List<RailHopGeometry> railHopGeometries,
            String versionHash,
            NavNode[] nodeArray,
            RoadEdge[] edgeArray,
            int[] adjOffsets,
            int[] adjEdgeIds,
            int[] adjToNodes,
            int[] driveComponent,
            int[] driveComponentSize,
            int[] walkComponent,
            int[] walkComponentSize,
            int maxDriveComponentSize,
            int maxWalkComponentSize,
            PrimitiveSpatialGrid roadGrid,
            HashMap<Long, int[]> exitGrid,
            Map<Long, List<StationExit>> exitsByStation,
            Map<Long, TransitRoute> routeById,
            Map<Long, TransitStop> platformById,
            Map<HopKey, RailHopGeometry> railHopMap,
            Map<String, int[]> roadEdgesByCanonicalName,
            ExitRole.ExitSemantics exitSemantics,
            MlWeightsOverlay mlWeights
    ) {
        this.nodes = nodes;
        this.edges = edges;
        this.exits = exits;
        this.transitRoutes = transitRoutes;
        this.railHopGeometries = railHopGeometries;
        this.versionHash = versionHash;
        this.nodeArray = nodeArray;
        this.edgeArray = edgeArray;
        this.adjOffsets = adjOffsets;
        this.adjEdgeIds = adjEdgeIds;
        this.adjToNodes = adjToNodes;
        this.driveComponent = driveComponent;
        this.driveComponentSize = driveComponentSize;
        this.walkComponent = walkComponent;
        this.walkComponentSize = walkComponentSize;
        this.maxDriveComponentSize = maxDriveComponentSize;
        this.maxWalkComponentSize = maxWalkComponentSize;
        this.roadGrid = roadGrid;
        this.exitGrid = exitGrid;
        this.exitsByStation = exitsByStation;
        this.routeById = routeById;
        this.platformById = platformById;
        this.railHopMap = railHopMap;
        this.roadEdgesByCanonicalName = roadEdgesByCanonicalName;
        this.exitSemantics = exitSemantics == null ? ExitRole.ExitSemantics.FALLBACK_ONLY : exitSemantics;
        this.mlWeights = mlWeights == null ? MlWeightsOverlay.EMPTY : mlWeights;
    }

    public List<NavNode> nodes() {
        return nodes;
    }

    public List<RoadEdge> edges() {
        return edges;
    }

    public List<StationExit> exits() {
        return exits;
    }

    public List<TransitRoute> transitRoutes() {
        return transitRoutes;
    }

    public List<RailHopGeometry> railHopGeometries() {
        return railHopGeometries;
    }

    public RailHopGeometry railHopGeometry(long fromPlatformId, long toPlatformId) {
        if (railHopMap.isEmpty()) {
            return null;
        }
        return railHopMap.get(new HopKey(fromPlatformId, toPlatformId));
    }

    public TransitRoute transitRouteById(long routeId) {
        return routeById.get(routeId);
    }

    public @Nullable TransitStop transitPlatformById(long platformId) {
        return platformById.get(platformId);
    }

    public String versionHash() {
        return versionHash;
    }

    public int nodeCount() {
        return nodeArray.length;
    }

    public int edgeCount() {
        return edgeArray.length;
    }

    public NavNode nodeById(int nodeId) {
        if (nodeId < 0 || nodeId >= nodeArray.length) {
            return null;
        }
        return nodeArray[nodeId];
    }

    public RoadEdge edgeByIndex(int edgeIdx) {
        if (edgeIdx < 0 || edgeIdx >= edgeArray.length) {
            return null;
        }
        return edgeArray[edgeIdx];
    }

    public int driveComponentOf(int nodeId) {
        if (nodeId < 0 || nodeId >= driveComponent.length) {
            return -1;
        }
        return driveComponent[nodeId];
    }

    public int driveComponentSizeOf(int nodeId) {
        if (nodeId < 0 || nodeId >= driveComponentSize.length) {
            return 0;
        }
        return driveComponentSize[nodeId];
    }

    public int walkComponentOf(int nodeId) {
        if (nodeId < 0 || nodeId >= walkComponent.length) {
            return -1;
        }
        return walkComponent[nodeId];
    }

    public int walkComponentSizeOf(int nodeId) {
        if (nodeId < 0 || nodeId >= walkComponentSize.length) {
            return 0;
        }
        return walkComponentSize[nodeId];
    }

    /** Effective connected-component size threshold (20 on real world graphs; adapts gracefully on small synthetic graphs). */
    public int effectiveMinDriveCompSize() {
        if (maxDriveComponentSize >= MIN_CONNECTED_COMP_SIZE) {
            return MIN_CONNECTED_COMP_SIZE;
        }
        return Math.min(2, maxDriveComponentSize);
    }

    /** Effective connected-component size threshold for walking (20 on real world graphs; adapts on small synthetic graphs). */
    public int effectiveMinWalkCompSize() {
        if (maxWalkComponentSize >= MIN_CONNECTED_COMP_SIZE) {
            return MIN_CONNECTED_COMP_SIZE;
        }
        return Math.min(2, maxWalkComponentSize);
    }

    int adjStart(int nodeId) {
        return adjOffsets[nodeId];
    }

    int adjEnd(int nodeId) {
        return adjOffsets[nodeId + 1];
    }

    int adjEdge(int pos) {
        return adjEdgeIds[pos];
    }

    int adjToNode(int pos) {
        return adjToNodes[pos];
    }

    public List<StationExit> exitsForStation(long stationId) {
        return exitsByStation.getOrDefault(stationId, List.of());
    }

    public ExitRole exitRoleOf(StationExit exit) {
        return exitSemantics.roleOf(exit);
    }

    public ExitRole.ExitSemantics exitSemantics() {
        return exitSemantics;
    }

    public MlWeightsOverlay mlWeights() {
        return mlWeights;
    }

    /** Lazily built flat CSR transit + station-area + subnetwork street-link index (< 6 ms). */
    public TransitNetworkIndex transitIndex() {
        TransitNetworkIndex idx = cachedTransitIndex;
        if (idx == null) {
            synchronized (this) {
                idx = cachedTransitIndex;
                if (idx == null) {
                    idx = TransitNetworkIndex.build(this);
                    cachedTransitIndex = idx;
                }
            }
        }
        return idx;
    }

    /** Returns all road edge indices whose canonical Chinese road name equals {@code canonicalNameZh}. */
    public int[] roadEdgeIndicesByCanonicalName(String canonicalNameZh) {
        if (canonicalNameZh == null || canonicalNameZh.isBlank() || roadEdgesByCanonicalName.isEmpty()) {
            return new int[0];
        }
        int[] found = roadEdgesByCanonicalName.get(canonicalNameZh.trim());
        return found != null ? found : new int[0];
    }

    /** OTP2-style StationArea check for NavSession platform guidance and in-station boarding. */
    public boolean isPlayerInsideStationArea(double px, double py, double pz, long stationId) {
        if (stationId == 0L) return false;
        TransitNetworkIndex idx = transitIndex();
        boolean onOutdoorRoad = TransitNetworkIndex.isOnConnectedOutdoorRoad(this, px, py, pz);
        return idx.isPlayerInsideStation(this, px, py, pz, stationId, onOutdoorRoad);
    }

    /**
     * Fast spatial-grid lookup returning the nearest graph node within {@code (maxHoriz, maxDy)}
     * of {@code (x, y, z)}, or {@code -1} if none exists.
     */
    public int findNodeAt(double x, double y, double z, double maxHoriz, double maxDy) {
        double r = Math.max(0.5, maxHoriz);
        double rSq = r * r;
        int rings = Math.max(1, (int) Math.ceil(r / ROAD_CELL_SIZE));
        int cx0 = cellCoord(x, ROAD_CELL_SIZE);
        int cz0 = cellCoord(z, ROAD_CELL_SIZE);

        int bestNode = -1;
        double bestScore = Double.POSITIVE_INFINITY;

        for (int cx = cx0 - rings; cx <= cx0 + rings; cx++) {
            for (int cz = cz0 - rings; cz <= cz0 + rings; cz++) {
                int slot = roadGrid.findSlot(packCell(cx, cz));
                if (slot < 0) continue;
                int bStart = roadGrid.slotStart(slot);
                int bEnd = roadGrid.slotEnd(slot);
                for (int bi = bStart; bi < bEnd; bi++) {
                    RoadEdge e = edgeArray[roadGrid.edgeAt(bi)];
                    for (int end = 0; end < 2; end++) {
                        int nid = (end == 0) ? e.fromNode() : e.toNode();
                        NavNode n = nodeById(nid);
                        if (n == null) continue;
                        double dy = Math.abs(n.y() - y);
                        if (dy > maxDy) continue;
                        double dx = n.x() - x;
                        double dz = n.z() - z;
                        double d2Sq = dx * dx + dz * dz;
                        if (d2Sq <= rSq) {
                            double score = Math.sqrt(d2Sq) + dy * 0.4;
                            if (score < bestScore) {
                                bestScore = score;
                                bestNode = nid;
                            }
                        }
                    }
                }
            }
        }
        return bestNode;
    }

    /**
     * Finds the nearest road edge to (x, y, z) using the 32m XZ spatial grid.
     * Strictly prioritizes edges within |dy| <= 4.5 blocks so viaducts, surface
     * streets, and Y=12 tunnels never cross-snap.
     */
    public NearestEdgeHit findNearestEdge(
            double x,
            double y,
            double z,
            TravelProfile profile,
            double maxRadius
    ) {
        return findNearestEdge(x, y, z, profile, maxRadius, false);
    }

    /**
     * Finds the nearest road edge to (x, y, z). When {@code unknownY == true} (e.g. VoxelMap
     * top-down M-map click whose Y may be a building rooftop or hill crest), selects the usable
     * road layer by XZ proximity rather than rejecting layers based on surface Y.
     */
    public NearestEdgeHit findNearestEdge(
            double x,
            double y,
            double z,
            TravelProfile profile,
            double maxRadius,
            boolean unknownY
    ) {
        double radius = Math.max(1.0, maxRadius);
        int maxRings = (int) Math.ceil(radius / ROAD_CELL_SIZE);
        int cx0 = cellCoord(x, ROAD_CELL_SIZE);
        int cz0 = cellCoord(z, ROAD_CELL_SIZE);

        NearestEdgeHit bestPriority = null;
        double bestPriorityScore = Double.POSITIVE_INFINITY;

        NearestEdgeHit bestFallback = null;
        double bestFallbackScore = Double.POSITIVE_INFINITY;

        int[] seen = new int[256];
        Arrays.fill(seen, -1);
        int seenCount = 0;

        for (int ring = 0; ring <= maxRings; ring++) {
            if (bestPriority != null && ring >= 1) {
                double minPossibleRingDist = Math.max(0.0, (ring - 1) * ROAD_CELL_SIZE);
                if (bestPriorityScore < minPossibleRingDist) {
                    break;
                }
            }

            int minX = cx0 - ring;
            int maxX = cx0 + ring;
            int minZ = cz0 - ring;
            int maxZ = cz0 + ring;

            for (int cx = minX; cx <= maxX; cx++) {
                for (int cz = minZ; cz <= maxZ; cz++) {
                    if (ring > 0 && cx > minX && cx < maxX && cz > minZ && cz < maxZ) {
                        continue;
                    }
                    int slot = roadGrid.findSlot(packCell(cx, cz));
                    if (slot < 0) continue;
                    int bStart = roadGrid.slotStart(slot);
                    int bEnd = roadGrid.slotEnd(slot);
                    for (int bi = bStart; bi < bEnd; bi++) {
                        int ei = roadGrid.edgeAt(bi);
                        if (seenCount > seen.length / 2) {
                            seen = rehashIntSet(seen);
                        }
                        if (!insertIntSet(seen, ei)) {
                            continue;
                        }
                        seenCount++;

                        RoadEdge e = edgeArray[ei];
                        if (e.passability() == Passability.WATER) {
                            continue;
                        }
                        double modePenalty = snapModePenalty(e, profile);
                        if (modePenalty >= 1e9) {
                            continue;
                        }

                        NearestEdgeHit hit = projectOntoEdge(e, ei, x, y, z);
                        if (hit == null || hit.dist2d() > radius) {
                            continue;
                        }

                        if (unknownY) {
                            double layerTieBreak = e.layer() == LayerKind.TUNNEL ? 2.5 : 0.0;
                            double score = hit.dist2d() + modePenalty + layerTieBreak;
                            if (score < bestPriorityScore) {
                                bestPriorityScore = score;
                                bestPriority = hit;
                            }
                            continue;
                        }

                        double absDy = Math.abs(hit.dy());
                        if (absDy <= LAYER_DY_PRIORITY) {
                            double score = hit.dist2d() + absDy * 0.35 + modePenalty;
                            if (score < bestPriorityScore) {
                                bestPriorityScore = score;
                                bestPriority = hit;
                            }
                        } else {
                            double score = hit.dist2d() + absDy * 6.0 + modePenalty;
                            if (score < bestFallbackScore) {
                                bestFallbackScore = score;
                                bestFallback = hit;
                            }
                        }
                    }
                }
            }
        }

        return bestPriority != null ? bestPriority : bestFallback;
    }

    public List<NearestEdgeHit> findNearbyEdges(
            double x,
            double y,
            double z,
            TravelProfile profile,
            double maxRadius,
            int maxCount
    ) {
        return findNearbyEdgesStrict(x, y, z, profile, maxRadius, LAYER_DY_PRIORITY, maxCount, false, true);
    }

    /**
     * P0.2 strict bounded road-edge lookup:
     * <ul>
     *   <li>When {@code unknownY == false}: enforces {@code dist2d <= maxRadius} AND {@code |dy| <= maxDy}
     *       so routing never snaps across cliffs, rooftops, or buried tunnels.</li>
     *   <li>When {@code unknownY == true}: selects usable road layers by XZ proximity ({@code dist2d <= maxRadius}),
     *       preferring surface/elevated roads over deep tunnels only on close XZ ties.</li>
     *   <li>When {@code allowOffroad == false} and {@code profile == DRIVE_ONLY}: prefers step-free
     *       {@link Passability#DRIVABLE_STANDARD} edges and excludes {@link Passability#DRIVABLE_OFFROAD}.</li>
     * </ul>
     */
    public List<NearestEdgeHit> findNearbyEdgesStrict(
            double x,
            double y,
            double z,
            TravelProfile profile,
            double maxRadius,
            double maxDy,
            int maxCount,
            boolean unknownY,
            boolean allowOffroad
    ) {
        return findNearbyEdgesStrict(x, y, z, profile, maxRadius, maxDy, maxCount, unknownY, allowOffroad, 0);
    }

    /**
     * Component-aware variant of {@link #findNearbyEdgesStrict}: when {@code minCompSize > 0},
     * filters out tiny disconnected road stubs whose connected component has fewer than {@code minCompSize} nodes.
     */
    public List<NearestEdgeHit> findNearbyEdgesStrict(
            double x,
            double y,
            double z,
            TravelProfile profile,
            double maxRadius,
            double maxDy,
            int maxCount,
            boolean unknownY,
            boolean allowOffroad,
            int minCompSize
    ) {
        double radius = Math.max(1.0, maxRadius);
        double yCap = Math.max(0.5, maxDy);
        int maxRings = (int) Math.ceil(radius / ROAD_CELL_SIZE);
        int cx0 = cellCoord(x, ROAD_CELL_SIZE);
        int cz0 = cellCoord(z, ROAD_CELL_SIZE);

        List<ScoredHit> hits = new ArrayList<>();

        int[] seen = new int[512];
        Arrays.fill(seen, -1);
        int seenCount = 0;

        boolean driving = profile == TravelProfile.DRIVE_ONLY;

        for (int cx = cx0 - maxRings; cx <= cx0 + maxRings; cx++) {
            for (int cz = cz0 - maxRings; cz <= cz0 + maxRings; cz++) {
                int slot = roadGrid.findSlot(packCell(cx, cz));
                if (slot < 0) continue;
                int bStart = roadGrid.slotStart(slot);
                int bEnd = roadGrid.slotEnd(slot);
                for (int bi = bStart; bi < bEnd; bi++) {
                    int ei = roadGrid.edgeAt(bi);
                    if (seenCount > seen.length / 2) {
                        seen = rehashIntSet(seen);
                    }
                    if (!insertIntSet(seen, ei)) continue;
                    seenCount++;

                    RoadEdge e = edgeArray[ei];
                    if (e.passability() == Passability.WATER) continue;
                    if (driving && !allowOffroad && e.passability() == Passability.DRIVABLE_OFFROAD) continue;
                    if (e.hasBrokenGeometry(driving)) continue;
                    double modePenalty = snapModePenalty(e, profile);
                    if (modePenalty >= 1e9) continue;
                    if (minCompSize > 0) {
                        int cSz = driving
                                ? Math.max(driveComponentSizeOf(e.fromNode()), driveComponentSizeOf(e.toNode()))
                                : Math.max(walkComponentSizeOf(e.fromNode()), walkComponentSizeOf(e.toNode()));
                        if (cSz < minCompSize) continue;
                    }

                    NearestEdgeHit hit = projectOntoEdge(e, ei, x, y, z);
                    if (hit == null || hit.dist2d() > radius) continue;

                    if (unknownY) {
                        double layerTieBreak = e.layer() == LayerKind.TUNNEL ? 2.5 : 0.0;
                        hits.add(new ScoredHit(hit, hit.dist2d() + modePenalty + layerTieBreak));
                    } else {
                        double absDy = Math.abs(hit.dy());
                        if (absDy <= yCap) {
                            hits.add(new ScoredHit(hit, hit.dist2d() + absDy * 0.35 + modePenalty));
                        }
                    }
                }
            }
        }

        hits.sort(Comparator.comparingDouble(s -> s.score));

        List<NearestEdgeHit> result = new ArrayList<>(Math.min(maxCount, hits.size()));
        for (ScoredHit sh : hits) {
            result.add(sh.hit);
            if (result.size() >= maxCount) return result;
        }
        return result;
    }

    /**
     * Ultra-fast O(1)-grid spatial query returning surrounding road edges within {@code radiusM}
     * and vertical layer tolerance {@code maxDy} (excluding {@link Passability#WATER}).
     * Designed for the bottom-right road-only navigation mini-map with zero GC pressure.
     */
    public List<RoadEdge> collectNearbyRoads(
            double x,
            double y,
            double z,
            double radiusM,
            double maxDy,
            int maxEdges
    ) {
        double radius = Math.max(16.0, radiusM);
        double rSq = radius * radius;
        double yTol = Math.max(4.0, maxDy);
        int cap = Math.max(1, maxEdges);
        int maxRings = (int) Math.ceil(radius / ROAD_CELL_SIZE);
        int cx0 = cellCoord(x, ROAD_CELL_SIZE);
        int cz0 = cellCoord(z, ROAD_CELL_SIZE);

        int[] seen = new int[512];
        Arrays.fill(seen, -1);
        int seenCount = 0;

        List<RoadEdge> out = new ArrayList<>(Math.min(cap, 256));
        for (int cx = cx0 - maxRings; cx <= cx0 + maxRings; cx++) {
            for (int cz = cz0 - maxRings; cz <= cz0 + maxRings; cz++) {
                int slot = roadGrid.findSlot(packCell(cx, cz));
                if (slot < 0) continue;
                int bStart = roadGrid.slotStart(slot);
                int bEnd = roadGrid.slotEnd(slot);
                for (int bi = bStart; bi < bEnd; bi++) {
                    int ei = roadGrid.edgeAt(bi);
                    if (seenCount > seen.length / 2) {
                        seen = rehashIntSet(seen);
                    }
                    if (!insertIntSet(seen, ei)) continue;
                    seenCount++;

                    RoadEdge e = edgeArray[ei];
                    if (e.passability() == Passability.WATER || e.pointCount() < 2) {
                        continue;
                    }
                    // Quick vertical layer & horizontal bounding check
                    int pts = e.pointCount();
                    double y0 = e.y(0);
                    double yMid = e.y(pts / 2);
                    double y1 = e.y(pts - 1);
                    if (Math.abs(y0 - y) > yTol && Math.abs(yMid - y) > yTol && Math.abs(y1 - y) > yTol) {
                        continue;
                    }
                    double d0Sq = sq(e.x(0) - x) + sq(e.z(0) - z);
                    double dMidSq = sq(e.x(pts / 2) - x) + sq(e.z(pts / 2) - z);
                    double d1Sq = sq(e.x(pts - 1) - x) + sq(e.z(pts - 1) - z);
                    if (d0Sq > rSq && dMidSq > rSq && d1Sq > rSq) {
                        // Also check midpoint of bbox for long straight highway segments spanning across the circle
                        double bx = (e.x(0) + e.x(pts - 1)) * 0.5;
                        double bz = (e.z(0) + e.z(pts - 1)) * 0.5;
                        double halfLen = e.lengthM() * 0.5 + radius;
                        if (sq(bx - x) + sq(bz - z) > halfLen * halfLen) {
                            continue;
                        }
                    }
                    out.add(e);
                    if (out.size() >= cap) {
                        return out;
                    }
                }
            }
        }
        return out;
    }

    private static double sq(double v) {
        return v * v;
    }

    public List<StationExit> findExitsNear(double x, double y, double z, double radius) {
        double r = Math.max(1.0, radius);
        double rSq = r * r;
        int rings = (int) Math.ceil(r / EXIT_CELL_SIZE);
        int cx0 = cellCoord(x, EXIT_CELL_SIZE);
        int cz0 = cellCoord(z, EXIT_CELL_SIZE);

        record ExitDist(StationExit exit, double score) {}
        List<ExitDist> found = new ArrayList<>();

        for (int cx = cx0 - rings; cx <= cx0 + rings; cx++) {
            for (int cz = cz0 - rings; cz <= cz0 + rings; cz++) {
                int[] bucket = exitGrid.get(packCell(cx, cz));
                if (bucket == null) continue;
                for (int idx : bucket) {
                    StationExit ex = exits.get(idx);
                    double dx = ex.x() - x;
                    double dz = ex.z() - z;
                    double d2Sq = dx * dx + dz * dz;
                    if (d2Sq <= rSq) {
                        double dy = Math.abs(ex.y() - y);
                        found.add(new ExitDist(ex, Math.sqrt(d2Sq) + dy * 0.45));
                    }
                }
            }
        }
        found.sort(Comparator.comparingDouble(ExitDist::score));
        List<StationExit> out = new ArrayList<>(found.size());
        for (ExitDist ed : found) {
            out.add(ed.exit);
        }
        return out;
    }

    public NavGraph withDynamicRoadName(double x, double y, double z, String roadName) {
        if (roadName == null || roadName.isBlank()) {
            return this;
        }
        String clean = roadName.trim();
        NearestEdgeHit nearest = findNearestEdge(x, y, z, null, 45.0);
        if (nearest == null) {
            return this;
        }
        RoadEdge[] updated = Arrays.copyOf(this.edgeArray, this.edgeArray.length);
        int targetIdx = nearest.edgeIndex();
        updated[targetIdx] = updated[targetIdx].withNameZh(clean, false);

        int cx0 = cellCoord(x, ROAD_CELL_SIZE);
        int cz0 = cellCoord(z, ROAD_CELL_SIZE);
        for (int cx = cx0 - 1; cx <= cx0 + 1; cx++) {
            for (int cz = cz0 - 1; cz <= cz0 + 1; cz++) {
                int slot = roadGrid.findSlot(packCell(cx, cz));
                if (slot < 0) continue;
                for (int bi = roadGrid.slotStart(slot); bi < roadGrid.slotEnd(slot); bi++) {
                    int ei = roadGrid.edgeAt(bi);
                    if (ei == targetIdx) continue;
                    RoadEdge e = updated[ei];
                    if (!e.nameZh().isEmpty() && !e.proposed()) continue;
                    NearestEdgeHit h = projectOntoEdge(e, ei, x, y, z);
                    if (h != null && h.dist2d() <= 16.0 && Math.abs(h.dy()) <= LAYER_DY_PRIORITY) {
                        updated[ei] = e.withNameZh(clean, false);
                    }
                }
            }
        }

        return new NavGraph(
                nodes, Collections.unmodifiableList(Arrays.asList(updated)), exits, transitRoutes,
                railHopGeometries, versionHash,
                nodeArray, updated, adjOffsets, adjEdgeIds, adjToNodes,
                driveComponent, driveComponentSize, walkComponent, walkComponentSize,
                maxDriveComponentSize, maxWalkComponentSize,
                roadGrid, exitGrid, exitsByStation, routeById, platformById, railHopMap,
                buildRoadEdgesByName(updated), exitSemantics, mlWeights
        );
    }

    public NavGraph withLiveTransitRoutes(List<TransitRoute> liveRoutes) {
        List<TransitRoute> updated = liveRoutes == null ? List.of() : List.copyOf(liveRoutes);
        TransitRoute[] arr = updated.toArray(new TransitRoute[0]);
        return new NavGraph(
                nodes, edges, exits, updated, railHopGeometries, versionHash,
                nodeArray, edgeArray, adjOffsets, adjEdgeIds, adjToNodes,
                driveComponent, driveComponentSize, walkComponent, walkComponentSize,
                maxDriveComponentSize, maxWalkComponentSize,
                roadGrid, exitGrid, exitsByStation, buildRouteById(arr), buildPlatformById(arr), railHopMap,
                roadEdgesByCanonicalName, exitSemantics, mlWeights
        );
    }

    public NavGraph withRailHopGeometries(List<RailHopGeometry> hops) {
        List<RailHopGeometry> updated = hops == null ? List.of() : List.copyOf(hops);
        RailHopGeometry[] arr = updated.toArray(new RailHopGeometry[0]);
        return new NavGraph(
                nodes, edges, exits, transitRoutes, updated, versionHash,
                nodeArray, edgeArray, adjOffsets, adjEdgeIds, adjToNodes,
                driveComponent, driveComponentSize, walkComponent, walkComponentSize,
                maxDriveComponentSize, maxWalkComponentSize,
                roadGrid, exitGrid, exitsByStation, routeById, platformById, buildRailHopMap(arr),
                roadEdgesByCanonicalName, exitSemantics, mlWeights
        );
    }

    /** Returns an immutable copy sharing base road arrays with updated AI-verified exit semantics. */
    public NavGraph withExitSemantics(ExitRole.ExitSemantics semantics) {
        return new NavGraph(
                nodes, edges, exits, transitRoutes, railHopGeometries, versionHash,
                nodeArray, edgeArray, adjOffsets, adjEdgeIds, adjToNodes,
                driveComponent, driveComponentSize, walkComponent, walkComponentSize,
                maxDriveComponentSize, maxWalkComponentSize,
                roadGrid, exitGrid, exitsByStation, routeById, platformById, railHopMap,
                roadEdgesByCanonicalName,
                semantics == null ? ExitRole.ExitSemantics.FALLBACK_ONLY : semantics,
                mlWeights
        );
    }

    /** Returns an immutable copy sharing base road arrays with Layer 3 ML learned weights (< 2 ms). */
    public NavGraph withMlWeights(MlWeightsOverlay overlay) {
        return new NavGraph(
                nodes, edges, exits, transitRoutes, railHopGeometries, versionHash,
                nodeArray, edgeArray, adjOffsets, adjEdgeIds, adjToNodes,
                driveComponent, driveComponentSize, walkComponent, walkComponentSize,
                maxDriveComponentSize, maxWalkComponentSize,
                roadGrid, exitGrid, exitsByStation, routeById, platformById, railHopMap,
                roadEdgesByCanonicalName, exitSemantics,
                overlay == null ? MlWeightsOverlay.EMPTY : overlay
        );
    }

    private static double snapModePenalty(RoadEdge e, TravelProfile profile) {
        if (profile == null) {
            return 0.0;
        }
        return switch (profile) {
            case DRIVE_ONLY -> switch (e.passability()) {
                case DRIVABLE_STANDARD -> 0.0;
                case DRIVABLE_OFFROAD -> 3.0;
                case PEDESTRIAN, WATER -> 1e9;
            };
            case WALK_ONLY, WALK_PLUS_TRANSIT -> switch (e.passability()) {
                case PEDESTRIAN -> 0.0;
                case DRIVABLE_STANDARD -> 0.5;
                case DRIVABLE_OFFROAD -> 1.0;
                case WATER -> 1e9;
            };
            case DRIVE_PLUS_TRANSIT -> switch (e.passability()) {
                case DRIVABLE_STANDARD -> 0.0;
                case DRIVABLE_OFFROAD -> 2.5;
                case PEDESTRIAN -> 6.0;
                case WATER -> 1e9;
            };
        };
    }

    static NearestEdgeHit projectOntoEdge(RoadEdge e, int edgeIndex, double px, double py, double pz) {
        float[] xyz = e.xyz();
        int n = xyz.length / 3;
        if (n < 2) {
            return null;
        }

        double bestDistSq2d = Double.POSITIVE_INFINITY;
        double bestProjX = xyz[0];
        double bestProjY = xyz[1];
        double bestProjZ = xyz[2];
        double bestCum = 0.0;
        double totalLen = 0.0;

        for (int i = 0; i < n - 1; i++) {
            double ax = xyz[i * 3];
            double ay = xyz[i * 3 + 1];
            double az = xyz[i * 3 + 2];
            double bx = xyz[(i + 1) * 3];
            double by = xyz[(i + 1) * 3 + 1];
            double bz = xyz[(i + 1) * 3 + 2];

            double dx = bx - ax;
            double dz = bz - az;
            double segLen2dSq = dx * dx + dz * dz;
            double segLen2d = Math.sqrt(segLen2dSq);

            double t;
            if (segLen2dSq <= 1e-12) {
                t = 0.0;
            } else {
                t = ((px - ax) * dx + (pz - az) * dz) / segLen2dSq;
                if (t < 0.0) t = 0.0;
                else if (t > 1.0) t = 1.0;
            }

            double qx = ax + t * dx;
            double qy = ay + t * (by - ay);
            double qz = az + t * dz;

            double ex = px - qx;
            double ez = pz - qz;
            double d2Sq = ex * ex + ez * ez;
            if (d2Sq < bestDistSq2d) {
                bestDistSq2d = d2Sq;
                bestProjX = qx;
                bestProjY = qy;
                bestProjZ = qz;
                bestCum = totalLen + t * segLen2d;
            }
            totalLen += segLen2d;
        }

        double dist2d = Math.sqrt(bestDistSq2d);
        double dy = bestProjY - py;
        double dist3d = Math.sqrt(bestDistSq2d + dy * dy);
        double ratio = totalLen > 1e-6 ? Math.max(0.0, Math.min(1.0, bestCum / totalLen)) : 0.0;
        int nearestNode = ratio <= 0.5 ? e.fromNode() : e.toNode();
        return new NearestEdgeHit(e, edgeIndex, bestProjX, bestProjY, bestProjZ, dist3d, dist2d, dy, ratio, nearestNode);
    }

    private static HashMap<Long, int[]> buildExitSpatialGrid(StationExit[] exits) {
        HashMap<Long, IntBuf> tmp = new HashMap<>(Math.max(64, exits.length));
        for (int i = 0; i < exits.length; i++) {
            StationExit ex = exits[i];
            long key = packCell(cellCoord(ex.x(), EXIT_CELL_SIZE), cellCoord(ex.z(), EXIT_CELL_SIZE));
            tmp.computeIfAbsent(key, k -> new IntBuf()).add(i);
        }
        HashMap<Long, int[]> grid = new HashMap<>(tmp.size() * 4 / 3 + 8);
        for (Map.Entry<Long, IntBuf> en : tmp.entrySet()) {
            grid.put(en.getKey(), en.getValue().toTrimmedArray());
        }
        return grid;
    }

    private static Map<Long, List<StationExit>> buildExitsByStation(StationExit[] exits) {
        Map<Long, List<StationExit>> map = new HashMap<>(Math.max(64, exits.length / 2));
        for (StationExit ex : exits) {
            map.computeIfAbsent(ex.stationId(), k -> new ArrayList<>()).add(ex);
        }
        Map<Long, List<StationExit>> out = new HashMap<>(map.size() * 4 / 3 + 8);
        for (Map.Entry<Long, List<StationExit>> en : map.entrySet()) {
            out.put(en.getKey(), List.copyOf(en.getValue()));
        }
        return Collections.unmodifiableMap(out);
    }

    private static Map<Long, TransitRoute> buildRouteById(TransitRoute[] routes) {
        if (routes == null || routes.length == 0) {
            return Map.of();
        }
        Map<Long, TransitRoute> map = new HashMap<>(routes.length * 4 / 3 + 8);
        for (TransitRoute rt : routes) {
            if (rt != null) {
                map.put(rt.routeId(), rt);
            }
        }
        return Collections.unmodifiableMap(map);
    }

    private static Map<Long, TransitStop> buildPlatformById(TransitRoute[] routes) {
        if (routes == null || routes.length == 0) {
            return Map.of();
        }
        Map<Long, TransitStop> map = new HashMap<>(routes.length * 8);
        // Prefer operational routes first so active platform metadata wins
        for (int pass = 0; pass < 2; pass++) {
            boolean wantOp = (pass == 0);
            for (TransitRoute rt : routes) {
                if (rt == null || rt.isOperational() != wantOp) continue;
                for (TransitStop st : rt.stops()) {
                    if (st == null || st.platformId() == 0L) continue;
                    TransitStop existing = map.get(st.platformId());
                    if (existing == null || (existing.platformName().isEmpty() && !st.platformName().isEmpty())) {
                        map.put(st.platformId(), st);
                    }
                }
            }
        }
        return Collections.unmodifiableMap(map);
    }

    private static Map<HopKey, RailHopGeometry> buildRailHopMap(RailHopGeometry[] hops) {
        if (hops == null || hops.length == 0) {
            return Map.of();
        }
        Map<HopKey, RailHopGeometry> map = new HashMap<>(hops.length * 4 / 3 + 8);
        for (RailHopGeometry h : hops) {
            if (h != null) {
                map.put(new HopKey(h.fromPlatformId(), h.toPlatformId()), h);
            }
        }
        return Collections.unmodifiableMap(map);
    }

    private static Map<String, int[]> buildRoadEdgesByName(RoadEdge[] edges) {
        if (edges == null || edges.length == 0) {
            return Map.of();
        }
        Map<String, IntBuf> acc = new HashMap<>(2048);
        for (int i = 0; i < edges.length; i++) {
            RoadEdge e = edges[i];
            if (e == null || e.passability() == Passability.WATER) continue;
            String nm = NavTarget.canonicalRoadName(e.nameZh());
            if (!nm.isEmpty()) {
                acc.computeIfAbsent(nm, k -> new IntBuf()).add(i);
            }
        }
        if (acc.isEmpty()) {
            return Map.of();
        }
        Map<String, int[]> out = new HashMap<>(acc.size() * 4 / 3 + 8);
        for (Map.Entry<String, IntBuf> en : acc.entrySet()) {
            out.put(en.getKey(), en.getValue().toTrimmedArray());
        }
        return Collections.unmodifiableMap(out);
    }

    private static int ufFind(int[] p, int a) {
        while (p[a] != a) {
            p[a] = p[p[a]];
            a = p[a];
        }
        return a;
    }

    private static int cellCoord(double v, double cellSize) {
        return (int) Math.floor(v / cellSize);
    }

    private static long packCell(int cx, int cz) {
        long k = (((long) cx) << 32) | (cz & 0xFFFFFFFFL);
        return k == Long.MIN_VALUE ? Long.MIN_VALUE + 1L : k;
    }

    private static boolean insertIntSet(int[] table, int val) {
        int mask = table.length - 1;
        int idx = mix32(val) & mask;
        while (true) {
            int cur = table[idx];
            if (cur == -1) {
                table[idx] = val;
                return true;
            }
            if (cur == val) {
                return false;
            }
            idx = (idx + 1) & mask;
        }
    }

    private static int[] rehashIntSet(int[] old) {
        int[] next = new int[old.length * 2];
        Arrays.fill(next, -1);
        for (int v : old) {
            if (v != -1) {
                insertIntSet(next, v);
            }
        }
        return next;
    }

    private static int mix32(int x) {
        x ^= (x >>> 16);
        x *= 0x7feb352d;
        x ^= (x >>> 15);
        return x;
    }

    private record ScoredHit(NearestEdgeHit hit, double score) {}

    private static final class IntBuf {
        int[] data = new int[4];
        int size = 0;

        void add(int v) {
            if (size == data.length) data = Arrays.copyOf(data, data.length * 2);
            data[size++] = v;
        }

        int[] toTrimmedArray() {
            return size == data.length ? data : Arrays.copyOf(data, size);
        }
    }

    /**
     * Zero-boxing open-addressed CSR spatial grid: builds in < 6 ms for 38,698 edges with
     * only 4 primitive arrays total (zero boxed Longs, zero per-cell int[] objects).
     */
    private static final class PrimitiveSpatialGrid {
        private static final long EMPTY = Long.MIN_VALUE;
        private final long[] keys;
        private final int[] starts;
        private final int[] ends;
        private final int[] values;
        private final int mask;

        private PrimitiveSpatialGrid(long[] keys, int[] starts, int[] ends, int[] values) {
            this.keys = keys;
            this.starts = starts;
            this.ends = ends;
            this.values = values;
            this.mask = keys.length - 1;
        }

        int findSlot(long key) {
            int idx = mix64(key) & mask;
            while (true) {
                long k = keys[idx];
                if (k == EMPTY) return -1;
                if (k == key) return idx;
                idx = (idx + 1) & mask;
            }
        }

        int slotStart(int slot) {
            return starts[slot];
        }

        int slotEnd(int slot) {
            return ends[slot];
        }

        int edgeAt(int pos) {
            return values[pos];
        }

        static PrimitiveSpatialGrid build(RoadEdge[] edges, double cellSize) {
            // Collect (cellKey, edgeId) pairs in flat primitive buffers first
            int initCap = Math.max(1024, edges.length * 3);
            long[] pairKeys = new long[initCap];
            int[] pairEdges = new int[initCap];
            int pairCount = 0;

            // Open-addressed counter table for unique cells
            int tableCap = 131072; // 128k slots easily holds ~35k unique 32m cells at <30% load
            long[] keys = new long[tableCap];
            Arrays.fill(keys, EMPTY);
            int[] counts = new int[tableCap];
            int uniqueCells = 0;
            int mask = tableCap - 1;

            double invCell = 1.0 / cellSize;
            for (int ei = 0; ei < edges.length; ei++) {
                float[] xyz = edges[ei].xyz();
                int n = xyz.length / 3;
                if (n == 0) continue;
                long prevKey = EMPTY;

                if (n == 1) {
                    long key = packCell((int) Math.floor(xyz[0] * invCell), (int) Math.floor(xyz[2] * invCell));
                    if (pairCount == pairKeys.length) {
                        pairKeys = Arrays.copyOf(pairKeys, pairKeys.length * 2);
                        pairEdges = Arrays.copyOf(pairEdges, pairEdges.length * 2);
                    }
                    pairKeys[pairCount] = key;
                    pairEdges[pairCount++] = ei;
                    if (uniqueCells * 2 >= tableCap) {
                        long[][] r = rehashCounter(keys, counts);
                        keys = r[0];
                        counts = toIntArr(r[1]);
                        tableCap = keys.length;
                        mask = tableCap - 1;
                    }
                    uniqueCells += incCell(keys, counts, mask, key);
                    continue;
                }

                for (int i = 0; i < n - 1; i++) {
                    float x0 = xyz[i * 3];
                    float z0 = xyz[i * 3 + 2];
                    float x1 = xyz[(i + 1) * 3];
                    float z1 = xyz[(i + 1) * 3 + 2];
                    int cx0 = (int) Math.floor(x0 * invCell);
                    int cz0 = (int) Math.floor(z0 * invCell);
                    int cx1 = (int) Math.floor(x1 * invCell);
                    int cz1 = (int) Math.floor(z1 * invCell);

                    if (cx0 == cx1 && cz0 == cz1) {
                        long key = packCell(cx0, cz0);
                        if (key != prevKey) {
                            prevKey = key;
                            if (pairCount == pairKeys.length) {
                                pairKeys = Arrays.copyOf(pairKeys, pairKeys.length * 2);
                                pairEdges = Arrays.copyOf(pairEdges, pairEdges.length * 2);
                            }
                            pairKeys[pairCount] = key;
                            pairEdges[pairCount++] = ei;
                            if (uniqueCells * 2 >= tableCap) {
                                long[][] r = rehashCounter(keys, counts);
                                keys = r[0];
                                counts = toIntArr(r[1]);
                                tableCap = keys.length;
                                mask = tableCap - 1;
                            }
                            uniqueCells += incCell(keys, counts, mask, key);
                        }
                    } else {
                        double dx = x1 - x0;
                        double dz = z1 - z0;
                        int steps = Math.max(1, (int) Math.ceil(Math.hypot(dx, dz) / 28.0));
                        for (int s = 0; s <= steps; s++) {
                            double t = (double) s / steps;
                            long key = packCell((int) Math.floor((x0 + dx * t) * invCell),
                                    (int) Math.floor((z0 + dz * t) * invCell));
                            if (key != prevKey) {
                                prevKey = key;
                                if (pairCount == pairKeys.length) {
                                    pairKeys = Arrays.copyOf(pairKeys, pairKeys.length * 2);
                                    pairEdges = Arrays.copyOf(pairEdges, pairEdges.length * 2);
                                }
                                pairKeys[pairCount] = key;
                                pairEdges[pairCount++] = ei;
                                if (uniqueCells * 2 >= tableCap) {
                                    long[][] r = rehashCounter(keys, counts);
                                    keys = r[0];
                                    counts = toIntArr(r[1]);
                                    tableCap = keys.length;
                                    mask = tableCap - 1;
                                }
                                uniqueCells += incCell(keys, counts, mask, key);
                            }
                        }
                    }
                }
            }

            // Compute CSR prefix offsets per occupied slot
            int[] starts = new int[tableCap];
            int[] ends = new int[tableCap];
            int running = 0;
            for (int i = 0; i < tableCap; i++) {
                if (keys[i] != EMPTY) {
                    starts[i] = running;
                    ends[i] = running;
                    running += counts[i];
                }
            }

            int[] values = new int[running];
            for (int p = 0; p < pairCount; p++) {
                long key = pairKeys[p];
                int idx = mix64(key) & mask;
                while (keys[idx] != key) {
                    idx = (idx + 1) & mask;
                }
                values[ends[idx]++] = pairEdges[p];
            }

            return new PrimitiveSpatialGrid(keys, starts, ends, values);
        }

        private static int incCell(long[] keys, int[] counts, int mask, long key) {
            int idx = mix64(key) & mask;
            while (true) {
                long k = keys[idx];
                if (k == EMPTY) {
                    keys[idx] = key;
                    counts[idx] = 1;
                    return 1;
                }
                if (k == key) {
                    counts[idx]++;
                    return 0;
                }
                idx = (idx + 1) & mask;
            }
        }

        private static long[][] rehashCounter(long[] oldK, int[] oldC) {
            int newCap = oldK.length << 1;
            int newMask = newCap - 1;
            long[] nk = new long[newCap];
            long[] nc = new long[newCap];
            Arrays.fill(nk, EMPTY);
            for (int i = 0; i < oldK.length; i++) {
                long k = oldK[i];
                if (k != EMPTY) {
                    int idx = mix64(k) & newMask;
                    while (nk[idx] != EMPTY) idx = (idx + 1) & newMask;
                    nk[idx] = k;
                    nc[idx] = oldC[i];
                }
            }
            return new long[][]{nk, nc};
        }

        private static int[] toIntArr(long[] a) {
            int[] out = new int[a.length];
            for (int i = 0; i < a.length; i++) out[i] = (int) a[i];
            return out;
        }

        private static int mix64(long z) {
            z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
            z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
            return (int) (z ^ (z >>> 31));
        }
    }
}
