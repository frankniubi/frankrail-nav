package ai.frankrail.nav.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Pure-Java turn instruction builder/simplifier with junction-aware graph analysis (P0-4),
 * actual-edge current road lookup (P0-7), and road-end walk tail detection (P0-8).
 *
 * <p>When {@link NavGraph} is available, rebuilds road turn prompts directly from the polyline
 * and graph topology (clustering junctions, computing 15m chords, checking competing non-stub
 * drivable branches) while preserving mandatory transit/arrival instructions.
 */
public final class NavTurnSimplifier {

    public static final double SAME_ROAD_FORK_MIN_DEG = 60.0;
    public static final double UNNAMED_STITCH_MAX_M = 45.0;
    public static final double MICRO_BLIP_MAX_M = 18.0;
    public static final double JUNCTION_MATCH_RADIUS_M = 20.0;

    // P0-4 junction-aware constants
    private static final double STUB_MAX_LEN_M = 10.0;
    private static final double JUNCTION_MERGE_GAP_M = 11.0;
    private static final double JUNCTION_CLUSTER_MAX_SPAN_M = 22.0;
    private static final double CHORD_LEN_M = 15.0;
    private static final double MIN_CHORD_LEN_M = 4.0;
    private static final double OTHER_FROM_CAME_MIN_DEG = 20.0;
    private static final double OTHER_FROM_OUT_MIN_DEG = 25.0;

    private static final Set<String> PLACEHOLDER_ROAD_NAMES = Set.of(
            "无名道路",
            "地下通道",
            "高架路段",
            "步行小径",
            "前方道路",
            "前方步道",
            "步行道",
            "当前道路",
            "road ahead",
            "footpath",
            "unnamed",
            "unnamed road",
            "current road",
            "this road"
    );

    private NavTurnSimplifier() {
    }

    /**
     * Returns a normalized canonical key for comparing road identity across bare Chinese,
     * bilingual ({@code 中文 EN}), and whitespace variations. Returns {@code ""} for blank
     * or generic placeholder names.
     */
    public static String canonicalRoadKey(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String s = raw.trim();
        if (s.startsWith("进入 ")) {
            s = s.substring(3).trim();
        } else if (s.startsWith("继续沿 ")) {
            s = s.substring(4).trim();
        } else if (s.startsWith("经 ")) {
            s = s.substring(2).trim();
        } else if (s.startsWith("沿 ")) {
            s = s.substring(2).trim();
        }
        if (s.isEmpty()) {
            return "";
        }
        String lower = s.toLowerCase(Locale.ROOT);
        if (PLACEHOLDER_ROAD_NAMES.contains(lower)) {
            return "";
        }
        int sp = s.indexOf(' ');
        if (sp > 0) {
            String left = s.substring(0, sp).trim();
            String right = s.substring(sp + 1).trim();
            if (containsCjk(left) && !containsCjk(right)) {
                String leftLower = left.toLowerCase(Locale.ROOT);
                return PLACEHOLDER_ROAD_NAMES.contains(leftLower) ? "" : left;
            }
        }
        return containsCjk(s) ? s : lower;
    }

    public static boolean isPlaceholderOrBlank(String raw) {
        return canonicalRoadKey(raw).isEmpty();
    }

    public static boolean isSameRoad(String a, String b) {
        String ka = canonicalRoadKey(a);
        String kb = canonicalRoadKey(b);
        return !ka.isEmpty() && ka.equals(kb);
    }

    /**
     * Simplifies all road legs ({@code DRIVE}/{@code WALK}) in a {@link NavRoute}.
     */
    public static NavRoute simplifyRoute(NavRoute route, NavGraph graph) {
        if (route == null || route.legs().isEmpty()) {
            return route;
        }
        List<NavLeg> simplifiedLegs = new ArrayList<>(route.legs().size());
        boolean changed = false;
        for (NavLeg leg : route.legs()) {
            if (leg.kind() == NavLeg.LegKind.TRANSIT || leg.instructions().isEmpty()) {
                simplifiedLegs.add(leg);
                continue;
            }
            boolean driving = leg.kind() == NavLeg.LegKind.DRIVE;
            List<TurnInstruction> cleaned = simplifyInstructions(leg.instructions(), leg.polylineXyz(), graph, driving);
            if (!cleaned.equals(leg.instructions())) {
                changed = true;
            }
            simplifiedLegs.add(new NavLeg(
                    leg.kind(), leg.transitMode(), leg.routeId(),
                    leg.boardPlatformId(), leg.alightPlatformId(),
                    leg.titleZh(), leg.detailZh(), leg.colorRgb(),
                    leg.distanceM(), leg.durationSec(), leg.stopCount(),
                    leg.entryExit(), leg.alightExit(), leg.intermediateStops(),
                    leg.polylineXyz(), cleaned
            ));
        }
        if (!changed) {
            return route;
        }
        return new NavRoute(
                route.labelZh(), route.summaryZh(),
                route.totalDistanceM(), route.totalDurationSec(),
                route.transferCount(), simplifiedLegs, route.smoothedMapPoints()
        );
    }

    public static List<NavRoute> simplifyRoutes(List<NavRoute> routes, NavGraph graph) {
        if (routes == null || routes.isEmpty()) {
            return List.of();
        }
        List<NavRoute> out = new ArrayList<>(routes.size());
        for (NavRoute r : routes) {
            out.add(simplifyRoute(r, graph));
        }
        return List.copyOf(out);
    }

    public static List<TurnInstruction> simplifyInstructions(
            List<TurnInstruction> raw,
            List<double[]> polylineXyz
    ) {
        return simplifyInstructions(raw, polylineXyz, null, true);
    }

    public static List<TurnInstruction> simplifyInstructions(
            List<TurnInstruction> raw,
            List<double[]> polylineXyz,
            NavGraph graph
    ) {
        boolean driving = true;
        if (raw != null && !raw.isEmpty()) {
            String r0 = raw.get(0).roadOrTargetZh() + " " + raw.get(0).subHintZh();
            if (r0.contains("步道") || r0.contains("步行")) {
                driving = false;
            }
        }
        return simplifyInstructions(raw, polylineXyz, graph, driving);
    }

    /**
     * Core turn-simplification pass:
     * <ul>
     *   <li>When {@code graph != null} and a real polyline is present, rebuilds road turn prompts
     *       from polyline + graph junctions using cluster/chord/competing-branch analysis (P0-4)
     *       and keeps only mandatory transit/arrival actions from {@code raw}.</li>
     *   <li>Otherwise falls back to rule-based instruction simplification.</li>
     * </ul>
     */
    public static List<TurnInstruction> simplifyInstructions(
            List<TurnInstruction> raw,
            List<double[]> polylineXyz,
            NavGraph graph,
            boolean driving
    ) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        if (graph != null && polylineXyz != null && polylineXyz.size() >= 3) {
            List<TurnInstruction> rebuilt = rebuildFromGraphJunctions(raw, polylineXyz, graph, driving);
            if (rebuilt != null && !rebuilt.isEmpty()) {
                return rebuilt;
            }
        }
        return simplifyWithoutGraph(raw, polylineXyz, graph);
    }

    // =========================================================================
    // P0-4: Junction-Aware Rebuild from Polyline + NavGraph
    // =========================================================================

    private record JunctionHit(int polyIdx, int nodeId, double cumDist) {}

    private record JunctionCluster(List<JunctionHit> hits) {
        int firstPolyIdx() { return hits.get(0).polyIdx; }
        int lastPolyIdx() { return hits.get(hits.size() - 1).polyIdx; }
        double firstCumDist() { return hits.get(0).cumDist; }
        double lastCumDist() { return hits.get(hits.size() - 1).cumDist; }
    }

    private static List<TurnInstruction> rebuildFromGraphJunctions(
            List<TurnInstruction> raw,
            List<double[]> poly,
            NavGraph graph,
            boolean driving
    ) {
        int m = poly.size();
        double[] cum = computeCumDist(poly);
        double totalLen = cum[m - 1];
        if (totalLen < 2.0) {
            return null;
        }

        // Preserve mandatory actions (ARRIVE, ENTER_STATION, etc.) from raw
        List<TurnInstruction> mandatory = new ArrayList<>();
        for (TurnInstruction ti : raw) {
            if (isMandatoryAction(ti.action())) {
                mandatory.add(ti);
            }
        }

        // For driving legs, stop junction scanning strictly BEFORE the road-end vertex (P0-8)
        // so the off-road walking tail never creates a fake U-turn or spur prompt at the road end!
        int scanLimit = driving ? Math.min(m - 1, findRoadEndVertexIndex(poly, graph)) : (m - 1);
        double roadTotalLen = cum[scanLimit];

        // Find polyline vertices that match graph nodes with >= 3 non-stub qualifying edges
        List<JunctionHit> hits = new ArrayList<>();
        int lastNodeId = -1;
        int matchedNodes = 0;
        for (int i = 1; i < scanLimit; i++) {
            double[] p = poly.get(i);
            int nid = graph.findNodeAt(p[0], p[1], p[2], 2.5, 4.0);
            if (nid < 0) continue;
            matchedNodes++;
            if (nid == lastNodeId) continue;
            lastNodeId = nid;

            int nonStubDeg = countNonStubEdges(graph, nid, driving);
            if (nonStubDeg >= 3) {
                hits.add(new JunctionHit(i, nid, cum[i]));
            }
        }

        // If polyline doesn't lie on this graph at all (e.g. synthetic test polyline), fallback gracefully
        if (matchedNodes == 0) {
            return null;
        }

        // Merge junctions <= 11m apart into clusters <= 22m total span
        List<JunctionCluster> clusters = new ArrayList<>();
        for (JunctionHit h : hits) {
            if (!clusters.isEmpty()) {
                JunctionCluster prev = clusters.get(clusters.size() - 1);
                if ((h.cumDist - prev.lastCumDist()) <= JUNCTION_MERGE_GAP_M
                        && (h.cumDist - prev.firstCumDist()) <= JUNCTION_CLUSTER_MAX_SPAN_M) {
                    prev.hits.add(h);
                    continue;
                }
            }
            List<JunctionHit> list = new ArrayList<>();
            list.add(h);
            clusters.add(new JunctionCluster(list));
        }

        List<TurnInstruction> out = new ArrayList<>();

        // Start instruction at index 0
        double[] p0 = poly.get(0);
        double[] pStartFwd = samplePointAtDist(poly, cum, Math.min(roadTotalLen, 8.0));
        float startYaw = NavRouter.computeYawDeg(pStartFwd[0] - p0[0], pStartFwd[2] - p0[2]);
        String startRoad = sampleRoadNameAtDist(graph, poly, cum, Math.min(roadTotalLen * 0.5, 6.0), driving);
        out.add(new TurnInstruction(
                0, p0[0], p0[1], p0[2], TurnAction.STRAIGHT,
                startRoad,
                driving ? "出发沿当前道路行驶" : "出发沿步道前行",
                0.0, startYaw
        ));

        for (int ci = 0; ci < clusters.size(); ci++) {
            JunctionCluster cluster = clusters.get(ci);
            double prevBound = (ci > 0) ? clusters.get(ci - 1).lastCumDist() : 0.0;
            double nextBound = (ci + 1 < clusters.size()) ? clusters.get(ci + 1).firstCumDist() : roadTotalLen;

            double inDist = Math.max(prevBound, cluster.firstCumDist() - CHORD_LEN_M);
            if (cluster.firstCumDist() - inDist < MIN_CHORD_LEN_M) {
                inDist = Math.max(0.0, cluster.firstCumDist() - MIN_CHORD_LEN_M);
            }
            double outDist = Math.min(nextBound, cluster.lastCumDist() + CHORD_LEN_M);
            if (outDist - cluster.lastCumDist() < MIN_CHORD_LEN_M) {
                outDist = Math.min(roadTotalLen, cluster.lastCumDist() + MIN_CHORD_LEN_M);
            }

            double[] pInStart = samplePointAtDist(poly, cum, inDist);
            double[] pClusterStart = poly.get(cluster.firstPolyIdx());
            double[] pClusterEnd = poly.get(cluster.lastPolyIdx());
            double[] pOutEnd = samplePointAtDist(poly, cum, outDist);

            double inX = pClusterStart[0] - pInStart[0];
            double inZ = pClusterStart[2] - pInStart[2];
            double outX = pOutEnd[0] - pClusterEnd[0];
            double outZ = pOutEnd[2] - pClusterEnd[2];

            if (Math.hypot(inX, inZ) < 2.0 || Math.hypot(outX, outZ) < 2.0) {
                continue;
            }

            double theta = NavRouter.signedTurnDegMc(inX, inZ, outX, outZ);
            double absTheta = Math.abs(theta);

            // Collect competing non-stub edges leaving the cluster
            Set<Integer> clusterNodeIds = new HashSet<>(cluster.hits.size() * 2);
            for (JunctionHit h : cluster.hits) {
                clusterNodeIds.add(h.nodeId);
            }
            List<Double> otherAlphas = new ArrayList<>();
            for (JunctionHit h : cluster.hits) {
                int nid = h.nodeId;
                int start = graph.adjStart(nid);
                int end = graph.adjEnd(nid);
                for (int pos = start; pos < end; pos++) {
                    int ei = graph.adjEdge(pos);
                    int toNid = graph.adjToNode(pos);
                    if (clusterNodeIds.contains(toNid)) {
                        continue; // internal cluster edge
                    }
                    RoadEdge edge = graph.edgeByIndex(ei);
                    if (edge == null || !isQualifyingEdge(edge, driving)) {
                        continue;
                    }
                    if (isDeadEndStub(graph, nid, ei, driving, STUB_MAX_LEN_M)) {
                        continue;
                    }
                    double[] dir = outgoingEdgeChord(edge, nid, 14.0);
                    if (dir == null) continue;
                    double fromCame = Math.abs(NavRouter.signedTurnDegMc(-inX, -inZ, dir[0], dir[1]));
                    double fromOut = Math.abs(NavRouter.signedTurnDegMc(outX, outZ, dir[0], dir[1]));
                    if (fromCame >= OTHER_FROM_CAME_MIN_DEG && fromOut >= OTHER_FROM_OUT_MIN_DEG) {
                        double alpha = NavRouter.signedTurnDegMc(inX, inZ, dir[0], dir[1]);
                        otherAlphas.add(alpha);
                    }
                }
            }

            if (otherAlphas.isEmpty()) {
                continue;
            }

            TurnAction action = classifyJunctionTurn(theta, absTheta, otherAlphas);
            if (action == null) {
                continue;
            }

            // Pick anchor = cluster node with the largest local bend
            JunctionHit anchor = pickClusterAnchor(cluster, poly, cum);
            double anchorDist = anchor.cumDist;
            double[] ap = poly.get(anchor.polyIdx);

            // Road name: 6m past anchor, else 22m past anchor, else ""
            String roadName = sampleRoadNameAtDist(graph, poly, cum, Math.min(totalLen, anchorDist + 6.0), driving);
            if (roadName.isEmpty()) {
                roadName = sampleRoadNameAtDist(graph, poly, cum, Math.min(totalLen, anchorDist + 22.0), driving);
            }
            String beforeRoad = sampleRoadNameAtDist(graph, poly, cum, Math.max(0.0, anchorDist - 12.0), driving);
            boolean sameAsBefore = !roadName.isEmpty() && isSameRoad(beforeRoad, roadName);

            String subHint;
            if (roadName.isEmpty()) {
                subHint = "";
            } else if (sameAsBefore) {
                subHint = "继续沿 " + roadName + (driving ? "行驶" : "前行");
            } else {
                subHint = "进入 " + roadName;
            }
            float outYaw = NavRouter.computeYawDeg(outX, outZ);
            out.add(new TurnInstruction(
                    anchor.polyIdx, ap[0], ap[1], ap[2],
                    action, roadName, subHint, anchorDist, outYaw
            ));
        }

        // Append mandatory actions (e.g. ARRIVE, ENTER_STATION) in distance order
        if (!mandatory.isEmpty()) {
            out.addAll(mandatory);
            out.sort((a, b) -> Double.compare(a.distFromLegStartM(), b.distFromLegStartM()));
        } else {
            int last = m - 1;
            double[] pend = poly.get(last);
            double[] pprev = poly.get(last - 1);
            out.add(new TurnInstruction(
                    last, pend[0], pend[1], pend[2], TurnAction.ARRIVE,
                    "", "到达目的地", totalLen,
                    NavRouter.computeYawDeg(pend[0] - pprev[0], pend[2] - pprev[2])
            ));
        }

        return List.copyOf(out);
    }

    private static TurnAction classifyJunctionTurn(double theta, double absTheta, List<Double> otherAlphas) {
        if (absTheta >= 150.0) {
            return TurnAction.U_TURN;
        }
        if (absTheta >= 115.0) {
            return theta < 0.0 ? TurnAction.SHARP_LEFT : TurnAction.SHARP_RIGHT;
        }
        if (absTheta >= 45.0) {
            return theta < 0.0 ? TurnAction.LEFT : TurnAction.RIGHT;
        }
        if (absTheta >= 20.0) {
            for (double alpha : otherAlphas) {
                if (Math.abs(alpha) <= absTheta - 12.0) {
                    return theta < 0.0 ? TurnAction.SLIGHT_LEFT : TurnAction.SLIGHT_RIGHT;
                }
            }
        }
        if (absTheta >= 12.0) {
            for (double alpha : otherAlphas) {
                boolean oppositeSide = (alpha * theta) < 0.0;
                if (oppositeSide && Math.abs(alpha) <= 35.0) {
                    return theta < 0.0 ? TurnAction.SLIGHT_LEFT : TurnAction.SLIGHT_RIGHT;
                }
            }
        }
        return null;
    }

    private static JunctionHit pickClusterAnchor(JunctionCluster cluster, List<double[]> poly, double[] cum) {
        if (cluster.hits.size() == 1) {
            return cluster.hits.get(0);
        }
        JunctionHit best = cluster.hits.get(0);
        double bestBend = -1.0;
        double total = cum[cum.length - 1];
        for (JunctionHit h : cluster.hits) {
            double[] a = samplePointAtDist(poly, cum, Math.max(0.0, h.cumDist - 8.0));
            double[] p = poly.get(h.polyIdx);
            double[] b = samplePointAtDist(poly, cum, Math.min(total, h.cumDist + 8.0));
            double ix = p[0] - a[0], iz = p[2] - a[2];
            double ox = b[0] - p[0], oz = b[2] - p[2];
            double bend = (Math.hypot(ix, iz) >= 1.0 && Math.hypot(ox, oz) >= 1.0)
                    ? Math.abs(NavRouter.signedTurnDegMc(ix, iz, ox, oz))
                    : 0.0;
            if (bend > bestBend) {
                bestBend = bend;
                best = h;
            }
        }
        return best;
    }

    private static int countNonStubEdges(NavGraph graph, int nodeId, boolean driving) {
        int start = graph.adjStart(nodeId);
        int end = graph.adjEnd(nodeId);
        int count = 0;
        for (int pos = start; pos < end; pos++) {
            int ei = graph.adjEdge(pos);
            RoadEdge e = graph.edgeByIndex(ei);
            if (e == null || !isQualifyingEdge(e, driving)) continue;
            if (!isDeadEndStub(graph, nodeId, ei, driving, STUB_MAX_LEN_M)) {
                count++;
            }
        }
        return count;
    }

    private static boolean isDeadEndStub(NavGraph graph, int fromNode, int edgeIdx, boolean driving, double maxStubM) {
        RoadEdge edge = graph.edgeByIndex(edgeIdx);
        if (edge == null) return true;
        double dist = edge.lengthM();
        int cur = (edge.fromNode() == fromNode) ? edge.toNode() : edge.fromNode();
        int prevEdge = edgeIdx;
        int hops = 0;
        while (dist < maxStubM && hops < 6) {
            hops++;
            int nextEdge = -1;
            int nextNode = -1;
            int nextCount = 0;
            int s = graph.adjStart(cur);
            int eEnd = graph.adjEnd(cur);
            for (int pos = s; pos < eEnd; pos++) {
                int ei = graph.adjEdge(pos);
                if (ei == prevEdge) continue;
                RoadEdge cand = graph.edgeByIndex(ei);
                if (cand == null || !isQualifyingEdge(cand, driving)) continue;
                nextCount++;
                nextEdge = ei;
                nextNode = graph.adjToNode(pos);
            }
            if (nextCount == 0) {
                return true; // Dead end shorter than maxStubM
            }
            if (nextCount >= 2) {
                return false; // Reaches a real junction
            }
            RoadEdge cont = graph.edgeByIndex(nextEdge);
            if (cont == null) return true;
            dist += cont.lengthM();
            prevEdge = nextEdge;
            cur = nextNode;
        }
        return false;
    }

    private static boolean isQualifyingEdge(RoadEdge e, boolean driving) {
        if (e.passability() == Passability.WATER) return false;
        if (driving) {
            return e.passability().isDrivable() && !e.isStairway();
        }
        return true;
    }

    private static double[] outgoingEdgeChord(RoadEdge e, int fromNodeId, double chordM) {
        int n = e.pointCount();
        if (n < 2) return null;
        boolean forward = (e.fromNode() == fromNodeId);
        double sx = forward ? e.x(0) : e.x(n - 1);
        double sz = forward ? e.z(0) : e.z(n - 1);
        double acc = 0.0;
        double px = sx, pz = sz;
        if (forward) {
            for (int i = 1; i < n; i++) {
                double nx = e.x(i), nz = e.z(i);
                double seg = Math.hypot(nx - px, nz - pz);
                if (acc + seg >= chordM && seg > 1e-6) {
                    double t = (chordM - acc) / seg;
                    double tx = px + (nx - px) * t;
                    double tz = pz + (nz - pz) * t;
                    double dx = tx - sx, dz = tz - sz;
                    return Math.hypot(dx, dz) >= 1.0 ? new double[]{dx, dz} : null;
                }
                acc += seg;
                px = nx;
                pz = nz;
            }
        } else {
            for (int i = n - 2; i >= 0; i--) {
                double nx = e.x(i), nz = e.z(i);
                double seg = Math.hypot(nx - px, nz - pz);
                if (acc + seg >= chordM && seg > 1e-6) {
                    double t = (chordM - acc) / seg;
                    double tx = px + (nx - px) * t;
                    double tz = pz + (nz - pz) * t;
                    double dx = tx - sx, dz = tz - sz;
                    return Math.hypot(dx, dz) >= 1.0 ? new double[]{dx, dz} : null;
                }
                acc += seg;
                px = nx;
                pz = nz;
            }
        }
        double dx = px - sx, dz = pz - sz;
        return Math.hypot(dx, dz) >= 1.0 ? new double[]{dx, dz} : null;
    }

    private static String sampleRoadNameAtDist(
            NavGraph graph,
            List<double[]> poly,
            double[] cum,
            double distM,
            boolean driving
    ) {
        double[] p = samplePointAtDist(poly, cum, distM);
        TravelProfile profile = driving ? TravelProfile.DRIVE_ONLY : null;
        NearestEdgeHit hit = graph.findNearestEdge(p[0], p[1], p[2], profile, 12.0);
        if (hit == null && profile != null) {
            hit = graph.findNearestEdge(p[0], p[1], p[2], null, 12.0);
        }
        if (hit == null || hit.edge() == null || hit.dist2d() > 10.0) {
            return "";
        }
        String nm = hit.edge().bilingualName();
        return isPlaceholderOrBlank(nm) ? "" : nm;
    }

    // =========================================================================
    // P0-7: Actual-Edge Current Road Name Resolution (Never Falls Back to Dist 0)
    // =========================================================================

    /**
     * Resolves the road name directly from the graph edge under {@code (px, py, pz)}.
     * Returns {@code ""} whenever the edge is unnamed (NEVER falls back to distance 0.0
     * or the trip's primary road).
     */
    public static String resolveCurrentRoadName(
            NavGraph graph,
            List<TurnInstruction> instructions,
            double px,
            double py,
            double pz,
            double travelledM,
            boolean driving
    ) {
        if (graph != null) {
            TravelProfile prof = driving ? TravelProfile.DRIVE_ONLY : null;
            NearestEdgeHit hit = graph.findNearestEdge(px, py, pz, prof, 24.0);
            if (hit == null && prof != null) {
                hit = graph.findNearestEdge(px, py, pz, null, 24.0);
            }
            if (hit != null && hit.edge() != null && hit.dist2d() <= 18.0 && Math.abs(hit.dy()) <= 8.0) {
                String nm = hit.edge().bilingualName();
                return isPlaceholderOrBlank(nm) ? "" : nm;
            }
            return "";
        }
        return currentRoadAtDistance(instructions, travelledM, null);
    }

    /**
     * Finds the active road name at {@code travelledM} from an instruction list without ever
     * falling back to the trip's primary road ({@code fallbackDetail} is intentionally ignored
     * for unnamed stretches per P0-7).
     */
    public static String currentRoadAtDistance(List<TurnInstruction> instructions, double travelledM, String fallbackDetail) {
        String current = "";
        if (instructions != null) {
            for (TurnInstruction ti : instructions) {
                if (ti.distFromLegStartM() > travelledM + 3.0) {
                    break;
                }
                if (ti.action() == TurnAction.ARRIVE || ti.action() == TurnAction.ENTER_STATION) {
                    continue;
                }
                String raw = ti.roadOrTargetZh();
                current = isPlaceholderOrBlank(raw) ? "" : raw.trim();
            }
        }
        return current;
    }

    // =========================================================================
    // P0-8: Road-End Detection for Drive-to-Station-Exit Arrival
    // =========================================================================

    /**
     * Returns the index of the LAST vertex in {@code polylineXyz} that lies on a drivable edge
     * (within 6m horizontal &amp; 5m vertical), or {@code polylineXyz.size() - 1} if graph is null.
     */
    public static int findRoadEndVertexIndex(List<double[]> polylineXyz, NavGraph graph) {
        if (polylineXyz == null || polylineXyz.isEmpty()) {
            return -1;
        }
        int last = polylineXyz.size() - 1;
        if (graph == null) {
            return last;
        }
        for (int i = last; i >= 0; i--) {
            double[] p = polylineXyz.get(i);
            NearestEdgeHit hit = graph.findNearestEdge(p[0], p[1], p[2], TravelProfile.DRIVE_ONLY, 6.0);
            if (hit != null && hit.edge() != null
                    && hit.edge().passability().isDrivable()
                    && !hit.edge().isStairway()
                    && hit.dist2d() <= 6.0
                    && Math.abs(hit.dy()) <= 5.0) {
                return i;
            }
        }
        return last;
    }

    public static double polylineDistanceToIndex(List<double[]> poly, int targetIdx) {
        if (poly == null || poly.size() < 2 || targetIdx <= 0) {
            return 0.0;
        }
        int limit = Math.min(targetIdx, poly.size() - 1);
        double d = 0.0;
        for (int i = 1; i <= limit; i++) {
            double[] a = poly.get(i - 1);
            double[] b = poly.get(i);
            d += NavRouter.dist3d(a[0], a[1], a[2], b[0], b[1], b[2]);
        }
        return d;
    }

    // =========================================================================
    // Fallback Simplifier (when NavGraph is unavailable / synthetic unit tests)
    // =========================================================================

    private static List<TurnInstruction> simplifyWithoutGraph(
            List<TurnInstruction> raw,
            List<double[]> polylineXyz,
            NavGraph graph
    ) {
        int n = raw.size();
        String[] keys = new String[n];
        String[] names = new String[n];
        for (int i = 0; i < n; i++) {
            TurnInstruction ti = raw.get(i);
            String r = ti.roadOrTargetZh();
            keys[i] = canonicalRoadKey(r);
            names[i] = keys[i].isEmpty() ? "" : r.trim();
        }

        // Pass 1: Stitch short unnamed connectors (<= 45m) sandwiched between segments of the same named road
        for (int i = 0; i < n; i++) {
            if (!keys[i].isEmpty() || isMandatoryAction(raw.get(i).action())) {
                continue;
            }
            int prevNamed = -1;
            for (int p = i - 1; p >= 0; p--) {
                if (!keys[p].isEmpty() && !isMandatoryAction(raw.get(p).action())) {
                    prevNamed = p;
                    break;
                }
            }
            int nextNamed = -1;
            for (int q = i + 1; q < n; q++) {
                if (isMandatoryAction(raw.get(q).action())) {
                    break;
                }
                if (!keys[q].isEmpty()) {
                    nextNamed = q;
                    break;
                }
            }
            if (prevNamed >= 0 && nextNamed >= 0 && keys[prevNamed].equals(keys[nextNamed])) {
                int runStart = i;
                while (runStart > prevNamed + 1 && keys[runStart - 1].isEmpty()) {
                    runStart--;
                }
                double stitchLen = raw.get(nextNamed).distFromLegStartM() - raw.get(runStart).distFromLegStartM();
                if (stitchLen <= UNNAMED_STITCH_MAX_M) {
                    keys[i] = keys[prevNamed];
                    names[i] = names[prevNamed];
                }
            }
        }

        double[] polyCum = (polylineXyz != null && polylineXyz.size() >= 3) ? computeCumDist(polylineXyz) : null;

        List<TurnInstruction> kept = new ArrayList<>(n);
        String activeRoadKey = "";
        String activeRoadName = "";
        float prevHeadingDeg = raw.get(0).headingDeg();

        for (int i = 0; i < n; i++) {
            TurnInstruction ti = raw.get(i);
            TurnAction act = ti.action();

            if (i == 0 && act == TurnAction.STRAIGHT && ti.distFromLegStartM() <= 1.5) {
                String startName = names[i];
                String startKey = keys[i];
                String displayRoad = startName.isEmpty() ? "" : startName;
                kept.add(new TurnInstruction(
                        ti.pointIndex(), ti.x(), ti.y(), ti.z(),
                        TurnAction.STRAIGHT, displayRoad, ti.subHintZh(),
                        ti.distFromLegStartM(), ti.headingDeg()
                ));
                activeRoadKey = startKey;
                activeRoadName = startName;
                prevHeadingDeg = ti.headingDeg();
                continue;
            }

            if (isMandatoryAction(act)) {
                kept.add(ti);
                prevHeadingDeg = ti.headingDeg();
                continue;
            }

            String targetKey = keys[i];
            String targetName = names[i];
            double turnDeg = estimateTurnAngleDeg(ti, prevHeadingDeg, polylineXyz, polyCum);

            boolean sameNamedRoad = !activeRoadKey.isEmpty() && activeRoadKey.equals(targetKey);
            boolean bothUnnamed = activeRoadKey.isEmpty() && targetKey.isEmpty();

            if (sameNamedRoad) {
                if (isGentleOrStraightAction(act) || act == TurnAction.RAMP_UP || act == TurnAction.TUNNEL_DOWN) {
                    prevHeadingDeg = ti.headingDeg();
                    continue;
                }
                if (turnDeg < SAME_ROAD_FORK_MIN_DEG) {
                    prevHeadingDeg = ti.headingDeg();
                    continue;
                }
                if (!kept.isEmpty()) {
                    TurnInstruction prev = kept.get(kept.size() - 1);
                    if (prev.action() != TurnAction.STRAIGHT && !isMandatoryAction(prev.action())
                            && isSameRoad(prev.roadOrTargetZh(), targetName)
                            && (ti.distFromLegStartM() - prev.distFromLegStartM()) <= 32.0) {
                        if (act != TurnAction.U_TURN && isGentleOrStraightAction(prev.action())) {
                            kept.set(kept.size() - 1, new TurnInstruction(
                                    ti.pointIndex(), ti.x(), ti.y(), ti.z(),
                                    act, targetName, "进入 " + targetName,
                                    ti.distFromLegStartM(), ti.headingDeg()
                            ));
                        }
                        prevHeadingDeg = ti.headingDeg();
                        continue;
                    }
                }
                if (graph != null && !isRealForkJunction(graph, ti.x(), ti.y(), ti.z())) {
                    prevHeadingDeg = ti.headingDeg();
                    continue;
                }
                if (act == TurnAction.U_TURN) {
                    prevHeadingDeg = ti.headingDeg();
                    continue;
                }
                String cleanHint = activeRoadName.isEmpty() ? "" : ("继续沿 " + activeRoadName + "行驶");
                kept.add(new TurnInstruction(
                        ti.pointIndex(), ti.x(), ti.y(), ti.z(),
                        act, targetName, cleanHint, ti.distFromLegStartM(), ti.headingDeg()
                ));
                prevHeadingDeg = ti.headingDeg();
                continue;
            }

            if (bothUnnamed) {
                if (isGentleOrStraightAction(act) || turnDeg < SAME_ROAD_FORK_MIN_DEG) {
                    prevHeadingDeg = ti.headingDeg();
                    continue;
                }
                kept.add(ti);
                prevHeadingDeg = ti.headingDeg();
                continue;
            }

            if (targetKey.isEmpty() && !activeRoadKey.isEmpty()) {
                boolean isPortalTransition = (act == TurnAction.TUNNEL_DOWN || act == TurnAction.RAMP_UP);
                if (!isPortalTransition && (isGentleOrStraightAction(act) || turnDeg < SAME_ROAD_FORK_MIN_DEG)) {
                    prevHeadingDeg = ti.headingDeg();
                    continue;
                }
                kept.add(ti);
                prevHeadingDeg = ti.headingDeg();
                continue;
            }

            if (!activeRoadKey.isEmpty() && isTransientMicroBlip(raw, keys, i, activeRoadKey, turnDeg)) {
                prevHeadingDeg = ti.headingDeg();
                continue;
            }

            if (activeRoadKey.isEmpty() && ti.distFromLegStartM() < 12.0 && turnDeg < 25.0
                    && act != TurnAction.TUNNEL_DOWN && act != TurnAction.RAMP_UP) {
                activeRoadKey = targetKey;
                activeRoadName = targetName;
                if (!kept.isEmpty() && kept.get(0).action() == TurnAction.STRAIGHT) {
                    TurnInstruction s0 = kept.get(0);
                    kept.set(0, new TurnInstruction(
                            s0.pointIndex(), s0.x(), s0.y(), s0.z(),
                            TurnAction.STRAIGHT, targetName, s0.subHintZh(),
                            s0.distFromLegStartM(), s0.headingDeg()
                    ));
                }
                prevHeadingDeg = ti.headingDeg();
                continue;
            }

            if (!kept.isEmpty()) {
                TurnInstruction prev = kept.get(kept.size() - 1);
                if (prev.action() != TurnAction.STRAIGHT && !isMandatoryAction(prev.action())
                        && isSameRoad(prev.roadOrTargetZh(), targetName)
                        && (ti.distFromLegStartM() - prev.distFromLegStartM()) <= 25.0) {
                    prevHeadingDeg = ti.headingDeg();
                    continue;
                }
            }

            String cleanHint = targetName.isEmpty() ? ti.subHintZh() : ("进入 " + targetName);
            kept.add(new TurnInstruction(
                    ti.pointIndex(), ti.x(), ti.y(), ti.z(),
                    act, targetName, cleanHint, ti.distFromLegStartM(), ti.headingDeg()
            ));
            activeRoadKey = targetKey;
            activeRoadName = targetName;
            prevHeadingDeg = ti.headingDeg();
        }

        return List.copyOf(kept);
    }

    /**
     * Checks whether the simplified active route has a real non-straight turn near {@code (x, y, z)}.
     */
    public static TurnInstruction findRealTurnNear(NavRoute route, double x, double y, double z, double maxHorizM) {
        if (route == null || route.legs().isEmpty()) {
            return null;
        }
        TurnInstruction best = null;
        double bestDist = maxHorizM;
        for (NavLeg leg : route.legs()) {
            if (leg.kind() == NavLeg.LegKind.TRANSIT) continue;
            List<TurnInstruction> instrs = leg.instructions();
            for (int i = 0; i < instrs.size(); i++) {
                TurnInstruction ti = instrs.get(i);
                if (i == 0 && ti.action() == TurnAction.STRAIGHT) continue;
                if (ti.action() == TurnAction.STRAIGHT) continue;
                double d2 = Math.hypot(ti.x() - x, ti.z() - z);
                double dy = Math.abs(ti.y() - y);
                if (d2 <= bestDist && dy <= 14.0) {
                    bestDist = d2;
                    best = ti;
                }
            }
        }
        return best;
    }

    private static double[] computeCumDist(List<double[]> poly) {
        double[] cum = new double[poly.size()];
        for (int i = 1; i < poly.size(); i++) {
            double[] a = poly.get(i - 1);
            double[] b = poly.get(i);
            cum[i] = cum[i - 1] + NavRouter.dist3d(a[0], a[1], a[2], b[0], b[1], b[2]);
        }
        return cum;
    }

    private static double[] samplePointAtDist(List<double[]> poly, double[] cum, double targetDist) {
        int n = poly.size();
        if (targetDist <= 0.0) return poly.get(0);
        if (targetDist >= cum[n - 1]) return poly.get(n - 1);
        int lo = 0, hi = n - 1;
        while (lo + 1 < hi) {
            int mid = (lo + hi) >>> 1;
            if (cum[mid] <= targetDist) lo = mid;
            else hi = mid;
        }
        double seg = cum[hi] - cum[lo];
        double t = seg > 1e-6 ? (targetDist - cum[lo]) / seg : 0.0;
        double[] a = poly.get(lo);
        double[] b = poly.get(hi);
        return new double[]{
                a[0] + (b[0] - a[0]) * t,
                a[1] + (b[1] - a[1]) * t,
                a[2] + (b[2] - a[2]) * t
        };
    }

    private static boolean isMandatoryAction(TurnAction act) {
        if (act == null) return false;
        return switch (act) {
            case ARRIVE, ENTER_STATION, BOARD_TRANSIT, TRANSFER_TRANSIT, EXIT_STATION -> true;
            default -> false;
        };
    }

    private static boolean isGentleOrStraightAction(TurnAction act) {
        if (act == null) return true;
        return switch (act) {
            case STRAIGHT, SLIGHT_LEFT, SLIGHT_RIGHT -> true;
            default -> false;
        };
    }

    private static boolean isTransientMicroBlip(
            List<TurnInstruction> raw,
            String[] keys,
            int idx,
            String activeRoadKey,
            double turnDeg
    ) {
        if (turnDeg >= 50.0) {
            return false;
        }
        double hereDist = raw.get(idx).distFromLegStartM();
        for (int q = idx + 1; q < raw.size(); q++) {
            double gap = raw.get(q).distFromLegStartM() - hereDist;
            if (gap > MICRO_BLIP_MAX_M) {
                return false;
            }
            if (isMandatoryAction(raw.get(q).action())) {
                return false;
            }
            if (activeRoadKey.equals(keys[q])) {
                return true;
            }
        }
        return false;
    }

    private static double estimateTurnAngleDeg(
            TurnInstruction ti,
            float prevHeadingDeg,
            List<double[]> poly,
            double[] polyCum
    ) {
        if (poly != null && polyCum != null && poly.size() >= 3) {
            int idx = resolvePointIndex(ti, poly);
            if (idx > 0 && idx < poly.size() - 1) {
                int back = walkBack(polyCum, idx, 14.0);
                int fwd = walkForward(polyCum, idx, 14.0);
                double[] a = poly.get(back);
                double[] h = poly.get(idx);
                double[] b = poly.get(fwd);
                double inX = h[0] - a[0];
                double inZ = h[2] - a[2];
                double outX = b[0] - h[0];
                double outZ = b[2] - h[2];
                if (Math.hypot(inX, inZ) >= 2.0 && Math.hypot(outX, outZ) >= 2.0) {
                    return Math.abs(NavRouter.signedTurnDegMc(inX, inZ, outX, outZ));
                }
            }
        }
        return NavSession.bearingGapDeg(prevHeadingDeg, ti.headingDeg());
    }

    private static int resolvePointIndex(TurnInstruction ti, List<double[]> poly) {
        int idx = ti.pointIndex();
        if (idx >= 0 && idx < poly.size()) {
            double[] p = poly.get(idx);
            if (Math.hypot(p[0] - ti.x(), p[2] - ti.z()) <= 8.0) {
                return idx;
            }
        }
        int best = -1;
        double bestD = 18.0;
        for (int i = 0; i < poly.size(); i++) {
            double[] p = poly.get(i);
            double d = Math.hypot(p[0] - ti.x(), p[2] - ti.z());
            if (d < bestD) {
                bestD = d;
                best = i;
            }
        }
        return best;
    }

    private static boolean isRealForkJunction(NavGraph graph, double x, double y, double z) {
        List<NearestEdgeHit> hits = graph.findNearbyEdges(x, y, z, null, JUNCTION_MATCH_RADIUS_M, 10);
        for (NearestEdgeHit hit : hits) {
            RoadEdge e = hit.edge();
            if (e == null) continue;
            if (isForkNodeNear(graph, e.fromNode(), x, y, z) || isForkNodeNear(graph, e.toNode(), x, y, z)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isForkNodeNear(NavGraph graph, int nodeId, double x, double y, double z) {
        NavNode n = graph.nodeById(nodeId);
        if (n == null) return false;
        if (Math.hypot(n.x() - x, n.z() - z) > JUNCTION_MATCH_RADIUS_M || Math.abs(n.y() - y) > 8.0) {
            return false;
        }
        int deg = graph.adjEnd(nodeId) - graph.adjStart(nodeId);
        return deg >= 3;
    }

    private static int walkBack(double[] cum, int idx, double dist) {
        double target = cum[idx] - dist;
        int j = idx;
        while (j > 0 && cum[j] > target) j--;
        return j;
    }

    private static int walkForward(double[] cum, int idx, double dist) {
        double target = cum[idx] + dist;
        int j = idx;
        while (j < cum.length - 1 && cum[j] < target) j++;
        return j;
    }

    private static boolean containsCjk(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) {
                return true;
            }
        }
        return false;
    }
}
