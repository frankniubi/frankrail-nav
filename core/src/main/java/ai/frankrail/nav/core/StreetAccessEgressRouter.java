package ai.frankrail.nav.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * OTP2/GraphHopper-style bounded multi-target street Access &amp; Egress router (Pillar 1B + 1C).
 *
 * <p>Replaces per-exit A* guessing with:
 * <ol>
 *   <li>Direct OTP2 {@code StationArea} in-station boarding ({@code 0} outdoor road leg)</li>
 *   <li>Direct OTP2 station destination matching ({@code 0} outdoor egress leg)</li>
 *   <li>Valhalla-style multi-segment named-road corridor seeding</li>
 *   <li>GraphHopper subnetwork-safe snapping + co-planar ({@code <= 35m, |dy| <= 4m}) micro-island rescue</li>
 *   <li>ONE bounded forward multi-target Dijkstra (+ optional drive Dijkstra) and ONE reverse Dijkstra</li>
 * </ol>
 */
public final class StreetAccessEgressRouter {

    private static final double WALK_MAX_DIST_M = 3200.0;
    private static final int WALK_MAX_POPS = 24_000;
    private static final double DRIVE_MAX_DIST_M = 5500.0;
    private static final int DRIVE_MAX_POPS = 24_000;
    private static final double COPLANAR_RESCUE_RADIUS_M = 35.0;
    private static final double SHORT_WALK_DRIVE_MIN_M = 250.0;
    private static final double CORRIDOR_SECTOR_RADIUS_M = 1600.0;

    public enum AccessKind {
        IN_STATION,
        WALK_ROAD,
        DRIVE_ROAD,
        WALK_DIRECT_PLAZA
    }

    public enum EgressKind {
        DIRECT_STATION,
        WALK_ROAD,
        WALK_DIRECT_PLAZA
    }

    public record AccessOption(
            AccessKind kind,
            int stationIdx,
            StationExit exit,
            double costSec,
            double etaSec,
            double walkDistM,
            double totalDistM,
            DijkstraTree tree,
            int terminalNodeId,
            NearestEdgeHit endHit,
            boolean driving
    ) {}

    public record EgressOption(
            EgressKind kind,
            int stationIdx,
            StationExit exit,
            double costSec,
            double etaSec,
            double walkDistM,
            double totalDistM,
            DijkstraTree tree,
            int terminalNodeId,
            NearestEdgeHit endHit,
            double targetX,
            double targetY,
            double targetZ
    ) {}

    public record AccessBundle(
            boolean originInStation,
            boolean originSnappedRoad,
            Map<Integer, List<AccessOption>> byStation
    ) {}

    public record EgressBundle(
            boolean goalDirectStation,
            boolean goalSnappedRoad,
            boolean usedRoadCorridor,
            Map<Integer, EgressOption> byStation
    ) {}

    /** Compact parent-pointer tree from a single bounded Dijkstra for O(hops) leg reconstruction. */
    public static final class DijkstraTree {
        final boolean driving;
        final boolean unknownSeedY;
        final double seedX, seedY, seedZ;
        final Map<Integer, Double> bestCost;
        final Map<Integer, Double> bestEta;
        final Map<Integer, Double> bestDist;
        final Map<Integer, Integer> prevNode;
        final Map<Integer, Integer> prevEdgeIdx; // >=0 real RoadEdge, -1 seed, -2 learned bridge
        final Map<Integer, NearestEdgeHit> seedHitByNode;
        final Map<Integer, double[]> seedPointByNode;

        DijkstraTree(
                boolean driving, boolean unknownSeedY,
                double seedX, double seedY, double seedZ,
                Map<Integer, Double> bestCost,
                Map<Integer, Double> bestEta,
                Map<Integer, Double> bestDist,
                Map<Integer, Integer> prevNode,
                Map<Integer, Integer> prevEdgeIdx,
                Map<Integer, NearestEdgeHit> seedHitByNode,
                Map<Integer, double[]> seedPointByNode
        ) {
            this.driving = driving;
            this.unknownSeedY = unknownSeedY;
            this.seedX = seedX;
            this.seedY = seedY;
            this.seedZ = seedZ;
            this.bestCost = bestCost;
            this.bestEta = bestEta;
            this.bestDist = bestDist;
            this.prevNode = prevNode;
            this.prevEdgeIdx = prevEdgeIdx;
            this.seedHitByNode = seedHitByNode;
            this.seedPointByNode = seedPointByNode;
        }

        /** Reconstructs the path from seed -> terminalNode -> endHit -> endPoint. */
        NavRouter.RoadPlan materialize(
                NavGraph graph,
                int terminalNodeId,
                NearestEdgeHit endHit,
                double endX, double endY, double endZ,
                boolean omitEndChord,
                NavPreferences prefs
        ) {
            List<Integer> nodeChain = new ArrayList<>(32);
            List<Integer> edgeChain = new ArrayList<>(32);
            int cur = terminalNodeId;
            int guard = 0;
            while (cur >= 0 && guard++ < 4096) {
                nodeChain.add(cur);
                int pe = prevEdgeIdx.getOrDefault(cur, -1);
                int pn = prevNode.getOrDefault(cur, -1);
                if (pn < 0 || pe == -1) {
                    break;
                }
                edgeChain.add(pe);
                cur = pn;
            }
            Collections.reverse(nodeChain);
            Collections.reverse(edgeChain);
            if (nodeChain.isEmpty()) {
                return null;
            }

            int seedNode = nodeChain.get(0);
            NearestEdgeHit startHit = seedHitByNode.get(seedNode);
            double[] customSeedPt = seedPointByNode.get(seedNode);
            double sx = customSeedPt != null ? customSeedPt[0] : seedX;
            double sy = customSeedPt != null ? customSeedPt[1] : seedY;
            double sz = customSeedPt != null ? customSeedPt[2] : seedZ;

            List<double[]> pts = new ArrayList<>(nodeChain.size() * 4 + 8);
            List<Integer> edgeIndices = new ArrayList<>(edgeChain.size() + 2);
            List<NavRouter.EdgeSpan> spans = new ArrayList<>(edgeChain.size() + 2);

            // Fast exact case: start and end lie on the exact same road edge with 0 intermediate hops
            if (edgeChain.isEmpty() && startHit != null && endHit != null
                    && startHit.edgeIndex() == endHit.edgeIndex()) {
                boolean omitStart = unknownSeedY
                        || Math.abs(startHit.dy()) > NavRouter.MAX_SNAP_DY
                        || startHit.dist2d() > NavRouter.MAX_ROAD_SNAP_M;
                if (!omitStart && startHit.dist2d() > NavRouter.ON_ROAD_DIRECT_SNAP_M) {
                    pts.add(new double[]{sx, sy, sz});
                }
                RoadEdge se = startHit.edge();
                boolean fwd = endHit.alongRatio() >= startHit.alongRatio();
                int spanStart = pts.size();
                NavRouter.appendSlicedEdgePolyline(pts, se, startHit.alongRatio(), endHit.alongRatio(), fwd);
                if (pts.size() > spanStart) {
                    edgeIndices.add(startHit.edgeIndex());
                    spans.add(new NavRouter.EdgeSpan(se, spanStart, pts.size() - 1));
                }
            } else {
                if (startHit != null) {
                    boolean omitStart = unknownSeedY
                            || Math.abs(startHit.dy()) > NavRouter.MAX_SNAP_DY
                            || startHit.dist2d() > NavRouter.MAX_ROAD_SNAP_M;
                    if (!omitStart && startHit.dist2d() > NavRouter.ON_ROAD_DIRECT_SNAP_M) {
                        pts.add(new double[]{sx, sy, sz});
                    }
                    RoadEdge se = startHit.edge();
                    int spanStart = pts.size();
                    if (seedNode == se.toNode()) {
                        NavRouter.appendSlicedEdgePolyline(pts, se, startHit.alongRatio(), 1.0, true);
                    } else {
                        NavRouter.appendSlicedEdgePolyline(pts, se, startHit.alongRatio(), 0.0, false);
                    }
                    if (pts.size() > spanStart) {
                        edgeIndices.add(startHit.edgeIndex());
                        spans.add(new NavRouter.EdgeSpan(se, spanStart, pts.size() - 1));
                    }
                } else {
                    NavNode sn = graph.nodeById(seedNode);
                    if (sn != null) {
                        pts.add(new double[]{sn.x(), sn.y(), sn.z()});
                    }
                }

                for (int i = 0; i < edgeChain.size(); i++) {
                    int ei = edgeChain.get(i);
                    int u = nodeChain.get(i);
                    int v = nodeChain.get(i + 1);
                    if (ei >= 0) {
                        RoadEdge e = graph.edgeByIndex(ei);
                        if (e == null) continue;
                        boolean fwd = (e.fromNode() == u && e.toNode() == v);
                        int spanStart = pts.size();
                        NavRouter.appendFullEdgePolyline(pts, e, fwd);
                        if (pts.size() > spanStart) {
                            edgeIndices.add(ei);
                            spans.add(new NavRouter.EdgeSpan(e, spanStart, pts.size() - 1));
                        }
                    } else {
                        NavNode nv = graph.nodeById(v);
                        if (nv != null) {
                            NavRouter.appendPointIfDistinct(pts, nv.x(), nv.y(), nv.z());
                        }
                    }
                }

                // Append final partial edge slice from terminalNodeId -> endHit.proj (for mid-block exits)
                if (endHit != null) {
                    int lastEdgeIdx = edgeIndices.isEmpty() ? -1 : edgeIndices.get(edgeIndices.size() - 1);
                    RoadEdge ge = endHit.edge();
                    if (endHit.edgeIndex() != lastEdgeIdx) {
                        if (terminalNodeId == ge.fromNode() && endHit.alongRatio() > 1e-4) {
                            int spanStart = pts.size();
                            NavRouter.appendSlicedEdgePolyline(pts, ge, 0.0, endHit.alongRatio(), true);
                            if (pts.size() > spanStart) {
                                edgeIndices.add(endHit.edgeIndex());
                                spans.add(new NavRouter.EdgeSpan(ge, spanStart, pts.size() - 1));
                            }
                        } else if (terminalNodeId == ge.toNode() && (1.0 - endHit.alongRatio()) > 1e-4) {
                            int spanStart = pts.size();
                            NavRouter.appendSlicedEdgePolyline(pts, ge, 1.0, endHit.alongRatio(), false);
                            if (pts.size() > spanStart) {
                                edgeIndices.add(endHit.edgeIndex());
                                spans.add(new NavRouter.EdgeSpan(ge, spanStart, pts.size() - 1));
                            }
                        }
                    }
                }
            }

            // Connect terminal node cleanly to end point ONLY if within strict geometry bounds
            if (!omitEndChord && !pts.isEmpty()) {
                double[] last = pts.get(pts.size() - 1);
                double hEnd = Math.hypot(endX - last[0], endZ - last[2]);
                double dyEnd = Math.abs(endY - last[1]);
                if (hEnd > NavRouter.ON_ROAD_DIRECT_SNAP_M
                        && ((hEnd <= NavRouter.MAX_ROAD_SNAP_M && dyEnd <= NavRouter.MAX_SNAP_DY)
                        || (hEnd <= 12.0 && dyEnd <= 10.0))) {
                    NavRouter.appendPointIfDistinct(pts, endX, endY, endZ);
                }
            }

            if (pts.size() < 2) {
                if (pts.isEmpty()) return null;
                double[] p0 = pts.get(0);
                double dEnd = NavRouter.dist3d(p0[0], p0[1], p0[2], endX, endY, endZ);
                if (dEnd > 0.25 && Math.hypot(endX - p0[0], endZ - p0[2]) <= NavRouter.MAX_ROAD_SNAP_M
                        && Math.abs(endY - p0[1]) <= 10.0) {
                    pts.add(new double[]{endX, endY, endZ});
                } else {
                    pts.add(new double[]{p0[0] + 0.2, p0[1], p0[2]});
                }
            }

            double dist = NavRouter.computePolylineLength(pts);
            double eta = Math.max(1.0, dist / (driving ? 13.0 : 4.2));
            Double treeEta = bestEta.get(terminalNodeId);
            if (treeEta != null && treeEta > eta * 0.5) {
                eta = Math.max(treeEta, eta * 0.6);
            }
            return new NavRouter.RoadPlan(pts, edgeIndices, spans, dist, Math.max(1.0, eta));
        }

        /** Reverses a materialized RoadPlan (for reverse egress Dijkstra: exit -> goal). */
        NavRouter.RoadPlan materializeReversed(
                NavGraph graph,
                int terminalNodeId,
                NearestEdgeHit endHit,
                double startExitX, double startExitY, double startExitZ,
                boolean omitExitChord,
                NavPreferences prefs
        ) {
            NavRouter.RoadPlan fwd = materialize(graph, terminalNodeId, endHit, startExitX, startExitY, startExitZ, omitExitChord, prefs);
            if (fwd == null || fwd.polylineXyz().size() < 2) {
                return null;
            }
            List<double[]> revPts = new ArrayList<>(fwd.polylineXyz());
            Collections.reverse(revPts);
            List<Integer> revEdges = new ArrayList<>(fwd.edgeIndices());
            Collections.reverse(revEdges);
            int nPts = revPts.size();
            List<NavRouter.EdgeSpan> revSpans = new ArrayList<>(fwd.spans().size());
            for (int i = fwd.spans().size() - 1; i >= 0; i--) {
                NavRouter.EdgeSpan sp = fwd.spans().get(i);
                int newStart = Math.max(0, (nPts - 1) - sp.endPt());
                int newEnd = Math.max(newStart, (nPts - 1) - sp.startPt());
                revSpans.add(new NavRouter.EdgeSpan(sp.edge(), newStart, newEnd));
            }
            return new NavRouter.RoadPlan(revPts, revEdges, revSpans, fwd.distanceM(), fwd.durationSec());
        }
    }

    private StreetAccessEgressRouter() {}

    // =========================================================================
    // Forward Access: Origin -> All Reachable Stations
    // =========================================================================

    public static AccessBundle computeAccess(
            NavGraph graph,
            TransitNetworkIndex index,
            double sx, double sy, double sz, boolean startUnknownY,
            NavPreferences prefs,
            boolean leastWalking
    ) {
        Map<Integer, List<AccessOption>> byStation = new HashMap<>(64);
        boolean originInStation = false;

        // 1. OTP2 Direct In-Station Boarding (0 outdoor road leg, works at ANY Y=11..112!)
        List<TransitNetworkIndex.StationArea> inside = index.findContainingStations(graph, sx, sy, sz, startUnknownY);
        for (TransitNetworkIndex.StationArea area : inside) {
            originInStation = true;
            double platDist = area.minDistToPlatform3d(sx, sy, sz);
            if (!Double.isFinite(platDist)) platDist = 10.0;
            platDist = Math.min(platDist, 75.0);
            double eta = Math.max(2.0, platDist / 3.8);
            // Indoor walk weighted at 0.35x so staying inside the station decisively beats walking outside
            double effWalk = platDist * 0.35;
            double cost = leastWalking ? (eta + effWalk * NavRouter.LEAST_WALK_PENALTY_PER_M) : eta;
            addBestAccessOption(byStation, new AccessOption(
                    AccessKind.IN_STATION, area.stationIdx, area.bestStreetExit,
                    cost, eta, effWalk, platDist, null, -1, null, false
            ));
        }

        // 2. Subnetwork-Safe Multi-Candidate Snap for Walking
        List<NearestEdgeHit> walkSeeds = snapWithMicroIslandRescue(graph, sx, sy, sz, startUnknownY, false);
        boolean originSnappedRoad = !walkSeeds.isEmpty();

        // 3. ONE Bounded Multi-Target Walking Dijkstra -> all walk-linked stations within 1,800m
        if (!walkSeeds.isEmpty()) {
            DijkstraTree walkTree = runMultiTargetDijkstra(
                    graph, walkSeeds, null, sx, sy, sz, startUnknownY, false, prefs, WALK_MAX_DIST_M, WALK_MAX_POPS);
            for (Map.Entry<Integer, Double> en : walkTree.bestDist.entrySet()) {
                int nid = en.getKey();
                TransitNetworkIndex.NodeExitLink[] links = index.walkNodeLinks.get(nid);
                if (links == null) continue;
                double baseDist = en.getValue();
                double baseEta = walkTree.bestEta.getOrDefault(nid, baseDist / 4.2);
                for (TransitNetworkIndex.NodeExitLink lk : links) {
                    TransitNetworkIndex.StationArea area = index.stations[lk.stationIdx()];
                    if (!area.served) continue;
                    // Never generate an outdoor walk leg to a station the player is ALREADY standing inside!
                    if (hasInStationAccess(byStation, lk.stationIdx())) continue;
                    double gateSec = NavRouter.fareControlEntrySec(lk.exit().fareControl());
                    double remEdge = lk.remEdgeDistM();
                    double snapWalk = lk.snapDistM();
                    double totDist = baseDist + remEdge + snapWalk;
                    double totEta = baseEta + (remEdge / 4.3) + (snapWalk / 3.8) + gateSec;
                    // In DRIVE_PLUS_TRANSIT, walking >= 250m carries mild fatigue weight so faster driving wins
                    double walkFatigue = leastWalking
                            ? (totDist * NavRouter.LEAST_WALK_PENALTY_PER_M)
                            : (totDist >= SHORT_WALK_DRIVE_MIN_M ? totDist * 0.15 : 0.0);
                    double cost = totEta + lk.extraPenaltySec() + walkFatigue;
                    addBestAccessOption(byStation, new AccessOption(
                            AccessKind.WALK_ROAD, lk.stationIdx(), lk.exit(),
                            cost, totEta, totDist, totDist, walkTree, nid, lk.edgeHit(), false
                    ));
                }
            }
        }

        // 4. ONE Bounded Multi-Target Driving Dijkstra (DRIVE_PLUS_TRANSIT only, >= 250m drive)
        if (!leastWalking) {
            List<NearestEdgeHit> driveSeeds = snapWithMicroIslandRescue(graph, sx, sy, sz, startUnknownY, true);
            if (!driveSeeds.isEmpty()) {
                originSnappedRoad = true;
                DijkstraTree driveTree = runMultiTargetDijkstra(
                        graph, driveSeeds, null, sx, sy, sz, startUnknownY, true, prefs, DRIVE_MAX_DIST_M, DRIVE_MAX_POPS);
                for (Map.Entry<Integer, Double> en : driveTree.bestDist.entrySet()) {
                    int nid = en.getKey();
                    TransitNetworkIndex.NodeExitLink[] links = index.driveNodeLinks.get(nid);
                    if (links == null) continue;
                    double baseDist = en.getValue();
                    double baseCost = driveTree.bestCost.getOrDefault(nid, baseDist / 13.0);
                    double baseEta = driveTree.bestEta.getOrDefault(nid, baseDist / 13.0);
                    for (TransitNetworkIndex.NodeExitLink lk : links) {
                        TransitNetworkIndex.StationArea area = index.stations[lk.stationIdx()];
                        if (!area.served) continue;
                        if (hasInStationAccess(byStation, lk.stationIdx())) continue;
                        double driveDist = baseDist + lk.remEdgeDistM();
                        if (driveDist < SHORT_WALK_DRIVE_MIN_M) continue;
                        double gateSec = NavRouter.fareControlEntrySec(lk.exit().fareControl());
                        double remEdgeEta = lk.remEdgeDistM() / 12.0;
                        double totEta = baseEta + remEdgeEta + 18.0 + gateSec;
                        // Keep full offroad preference between paved vs offroad roads inside driveTree,
                        // but moderate excess offroad surcharge when comparing DRIVE_ROAD against WALK_ROAD.
                        double softDriveCost = baseEta + remEdgeEta + Math.max(0.0, baseCost - baseEta) * 0.35;
                        double cost = softDriveCost + 18.0 + gateSec + lk.extraPenaltySec();
                        addBestAccessOption(byStation, new AccessOption(
                                AccessKind.DRIVE_ROAD, lk.stationIdx(), lk.exit(),
                                cost, totEta, 0.0, driveDist + lk.snapDistM(), driveTree, nid, lk.edgeHit(), true
                        ));
                    }
                }
            }
        }

        // 5. Short-Plaza Direct Fallback (<= 60m XZ & |dy| <= 4m, or <= 12m & |dy| <= 10m)
        for (TransitNetworkIndex.StationArea area : index.findStationsWithinRadius(sx, sy, sz, 95.0, true)) {
            if (hasInStationAccess(byStation, area.stationIdx)) continue;
            for (StationExit ex : area.walkUsableExits) {
                double h = Math.hypot(ex.x() - sx, ex.z() - sz);
                double dy = startUnknownY ? 0.0 : Math.abs(ex.y() - sy);
                if (!NavRouter.isAllowedDirectFallback(h, dy)) continue;
                double d3 = startUnknownY ? h : NavRouter.dist3d(sx, sy, sz, ex.x(), ex.y(), ex.z());
                double gateSec = NavRouter.fareControlEntrySec(ex.fareControl());
                double eta = d3 / 3.8 + 6.0 + gateSec;
                double mlPen = graph.mlWeights().exitUsabilityScore(ex.stationId(), ex.exitCode()) < 0.25 ? 180.0 : 0.0;
                double cost = eta + mlPen + (leastWalking ? d3 * NavRouter.LEAST_WALK_PENALTY_PER_M : 0.0);
                addBestAccessOption(byStation, new AccessOption(
                        AccessKind.WALK_DIRECT_PLAZA, area.stationIdx, ex,
                        cost, eta, d3, d3, null, -1, null, false
                ));
            }
        }

        return new AccessBundle(originInStation, originSnappedRoad, byStation);
    }

    // =========================================================================
    // Reverse Egress: Destination (Station / Road Corridor / Point) -> All Reachable Stations
    // =========================================================================

    public static EgressBundle computeEgress(
            NavGraph graph,
            TransitNetworkIndex index,
            NavTarget target,
            NavPreferences prefs,
            boolean leastWalking
    ) {
        Map<Integer, EgressOption> byStation = new HashMap<>(64);
        boolean goalDirectStation = false;

        // 1. OTP2 Direct Station Destination Matching (0 outdoor egress walk!)
        List<TransitNetworkIndex.StationArea> directTargets = index.findDirectTargetStations(graph, target);
        for (TransitNetworkIndex.StationArea area : directTargets) {
            StationExit chosenEx = pickTargetExit(graph, area, target);
            double dExitToTarget = chosenEx != null
                    ? NavRouter.dist3d(chosenEx.x(), chosenEx.y(), chosenEx.z(), target.x(), target.y(), target.z())
                    : 0.0;
            // Pure station destination (or target within 25m of station) -> direct station arrival, 0 outdoor walk!
            if (target.kind() == NavTarget.Kind.STATION || target.isStationExit() || dExitToTarget <= 25.0) {
                goalDirectStation = true;
                double gateSec = chosenEx != null ? NavRouter.fareControlExitSec(chosenEx.fareControl()) : 5.0;
                putBestEgressOption(byStation, new EgressOption(
                        EgressKind.DIRECT_STATION, area.stationIdx, chosenEx,
                        gateSec, gateSec, 0.0, 0.0, null, -1, null,
                        chosenEx != null ? chosenEx.x() : target.x(),
                        chosenEx != null ? chosenEx.y() : target.y(),
                        chosenEx != null ? chosenEx.z() : target.z()
                ));
            }
        }

        // 2. Valhalla Multi-Segment Named-Road Corridor Seeding (when target is ROAD_CORRIDOR)
        boolean usedCorridor = false;
        boolean goalSnappedRoad = false;
        List<CorridorSeed> corridorSeeds = null;

        if (target.kind() == NavTarget.Kind.ROAD_CORRIDOR && !target.roadNameZh().isEmpty()) {
            corridorSeeds = buildRoadCorridorSeeds(graph, target.roadNameZh(), target.x(), target.z(), false);
            if (!corridorSeeds.isEmpty()) {
                usedCorridor = true;
                goalSnappedRoad = true;
            }
        }

        // 3. Single-Point Reverse Multi-Target Walking Dijkstra (or Corridor Reverse Dijkstra)
        if (usedCorridor) {
            DijkstraTree revTree = runMultiTargetDijkstra(
                    graph, null, corridorSeeds, target.x(), target.y(), target.z(), false, false,
                    prefs, WALK_MAX_DIST_M, WALK_MAX_POPS);
            collectEgressFromTree(graph, index, revTree, target, leastWalking, byStation);
            // Also check short-plaza direct fallback from EVERY corridor seed point (rescues isolated roads like 桃源山坡道!)
            for (CorridorSeed cs : corridorSeeds) {
                collectPlazaEgressAround(graph, index, cs.x(), cs.y(), cs.z(), false, leastWalking, byStation);
            }
        } else {
            List<NearestEdgeHit> goalSeeds = snapGoalWalkSeeds(graph, target);
            if (!goalSeeds.isEmpty()) {
                goalSnappedRoad = true;
                DijkstraTree revTree = runMultiTargetDijkstra(
                        graph, goalSeeds, null, target.x(), target.y(), target.z(), target.unknownY(), false,
                        prefs, WALK_MAX_DIST_M, WALK_MAX_POPS);
                collectEgressFromTree(graph, index, revTree, target, leastWalking, byStation);
            }
            // Short-plaza direct fallback around goal point
            collectPlazaEgressAround(graph, index, target.x(), target.y(), target.z(), target.unknownY(), leastWalking, byStation);

            // Fallback: if a legacy POINT call had a road-name label and found 0 reachable stations, try corridor matching!
            if (byStation.isEmpty() && !target.isStationExit() && !target.unknownY()) {
                String maybeRoad = NavTarget.canonicalRoadName(target.labelZh());
                if (!maybeRoad.isEmpty()) {
                    List<CorridorSeed> fallbackSeeds = buildRoadCorridorSeeds(graph, maybeRoad, target.x(), target.z(), false);
                    if (!fallbackSeeds.isEmpty()) {
                        usedCorridor = true;
                        goalSnappedRoad = true;
                        DijkstraTree revTree = runMultiTargetDijkstra(
                                graph, null, fallbackSeeds, target.x(), target.y(), target.z(), false, false,
                                prefs, WALK_MAX_DIST_M, WALK_MAX_POPS);
                        collectEgressFromTree(graph, index, revTree, target, leastWalking, byStation);
                        for (CorridorSeed cs : fallbackSeeds) {
                            collectPlazaEgressAround(graph, index, cs.x(), cs.y(), cs.z(), false, leastWalking, byStation);
                        }
                    }
                }
            }
        }

        return new EgressBundle(goalDirectStation, goalSnappedRoad, usedCorridor, byStation);
    }

    // =========================================================================
    // Corridor Seed Builder (also reusable by Road A* for DRIVE_ONLY / WALK_ONLY)
    // =========================================================================

    public record CorridorSeed(int nodeId, NearestEdgeHit hit, double x, double y, double z, double tieBreakSec) {}

    public static List<CorridorSeed> buildRoadCorridorSeeds(
            NavGraph graph, String canonicalRoadName, double refX, double refZ, boolean driving
    ) {
        int[] edgeIds = graph.roadEdgeIndicesByCanonicalName(canonicalRoadName);
        if (edgeIds.length == 0) {
            return List.of();
        }
        int minComp = driving ? graph.effectiveMinDriveCompSize() : graph.effectiveMinWalkCompSize();
        List<CorridorSeed> seeds = new ArrayList<>(edgeIds.length * 3);
        Set<Integer> seenNodes = new HashSet<>(edgeIds.length * 2);
        for (int ei : edgeIds) {
            RoadEdge e = graph.edgeByIndex(ei);
            if (e == null || e.passability() == Passability.WATER || e.pointCount() == 0) continue;
            if (driving && (e.isStairway() || e.passability() == Passability.PEDESTRIAN || e.hasBrokenGeometry(true))) continue;
            if (!driving && (!e.passability().isWalkable() || e.hasBrokenGeometry(false))) continue;
            int mid = e.pointCount() / 2;
            double mx = e.x(mid), my = e.y(mid), mz = e.z(mid);
            if (Math.hypot(mx - refX, mz - refZ) > CORRIDOR_SECTOR_RADIUS_M) continue;

            int cSz = driving
                    ? Math.max(graph.driveComponentSizeOf(e.fromNode()), graph.driveComponentSizeOf(e.toNode()))
                    : Math.max(graph.walkComponentSizeOf(e.fromNode()), graph.walkComponentSizeOf(e.toNode()));
            double tieBreak = cSz >= minComp ? 0.0 : 15.0;

            int[] ends = {e.fromNode(), e.toNode()};
            double[] ratios = {0.0, 1.0};
            for (int k = 0; k < 2; k++) {
                int nid = ends[k];
                if (!seenNodes.add(nid)) continue;
                NavNode n = graph.nodeById(nid);
                if (n == null) continue;
                NearestEdgeHit hit = new NearestEdgeHit(e, ei, n.x(), n.y(), n.z(), 0.0, 0.0, 0.0, ratios[k], nid);
                seeds.add(new CorridorSeed(nid, hit, n.x(), n.y(), n.z(), tieBreak));
            }
        }
        return seeds;
    }

    // =========================================================================
    // Bounded Multi-Target Street Dijkstra (Zero-Retry Foundation)
    // =========================================================================

    private record NodeState(int nodeId, double costSec, double etaSec, double distM) {}

    private static DijkstraTree runMultiTargetDijkstra(
            NavGraph graph,
            List<NearestEdgeHit> pointSeeds,
            List<CorridorSeed> corridorSeeds,
            double refX, double refY, double refZ,
            boolean unknownSeedY,
            boolean driving,
            NavPreferences prefs,
            double maxDistM,
            int maxPops
    ) {
        Map<Integer, Double> bestCost = new HashMap<>(1024);
        Map<Integer, Double> bestEta = new HashMap<>(1024);
        Map<Integer, Double> bestDist = new HashMap<>(1024);
        Map<Integer, Integer> prevNode = new HashMap<>(1024);
        Map<Integer, Integer> prevEdgeIdx = new HashMap<>(1024);
        Map<Integer, NearestEdgeHit> seedHitByNode = new HashMap<>(32);
        Map<Integer, double[]> seedPointByNode = new HashMap<>(32);

        PriorityQueue<NodeState> pq = new PriorityQueue<>(256, Comparator.comparingDouble(NodeState::costSec));
        MlWeightsOverlay ml = graph.mlWeights();

        if (pointSeeds != null) {
            for (NearestEdgeHit sh : pointSeeds) {
                RoadEdge se = sh.edge();
                if (!isEdgeAllowed(se, driving)) continue;
                double accDist = (unknownSeedY || sh.dist2d() <= NavRouter.ON_ROAD_DIRECT_SNAP_M) ? 0.0 : sh.dist3d();
                double accSec = accDist > 0.0 ? (accDist / 3.8 + 6.0) : 0.0;
                double spd = NavRouter.edgeSpeedMps(se, driving, prefs);
                double mul = NavRouter.edgeCostMultiplier(se, driving, prefs, null, false) * ml.edgePenaltyMultiplier(se.id());

                double remTo = se.lengthM() * (1.0 - sh.alongRatio());
                seedNode(se.toNode(), accSec + (remTo / spd) * mul, accSec + remTo / spd, accDist + remTo,
                        sh, null, bestCost, bestEta, bestDist, prevNode, prevEdgeIdx, seedHitByNode, seedPointByNode, pq);

                double remFrom = se.lengthM() * sh.alongRatio();
                seedNode(se.fromNode(), accSec + (remFrom / spd) * mul, accSec + remFrom / spd, accDist + remFrom,
                        sh, null, bestCost, bestEta, bestDist, prevNode, prevEdgeIdx, seedHitByNode, seedPointByNode, pq);
            }
        }
        if (corridorSeeds != null) {
            for (CorridorSeed cs : corridorSeeds) {
                seedNode(cs.nodeId(), cs.tieBreakSec(), 0.0, 0.0,
                        cs.hit(), new double[]{cs.x(), cs.y(), cs.z()},
                        bestCost, bestEta, bestDist, prevNode, prevEdgeIdx, seedHitByNode, seedPointByNode, pq);
            }
        }

        int pops = 0;
        while (!pq.isEmpty() && pops < maxPops) {
            NodeState cur = pq.poll();
            if (cur.costSec > bestCost.getOrDefault(cur.nodeId, Double.POSITIVE_INFINITY) + 1e-6) {
                continue;
            }
            if (cur.distM > maxDistM) {
                continue;
            }
            pops++;

            int aStart = graph.adjStart(cur.nodeId);
            int aEnd = graph.adjEnd(cur.nodeId);
            for (int ap = aStart; ap < aEnd; ap++) {
                int ei = graph.adjEdge(ap);
                RoadEdge e = graph.edgeByIndex(ei);
                if (!isEdgeAllowed(e, driving)) continue;
                double nextDist = cur.distM + e.lengthM();
                if (nextDist > maxDistM) continue;
                int toNode = graph.adjToNode(ap);
                double spd = NavRouter.edgeSpeedMps(e, driving, prefs);
                double rawTime = Math.max(0.1, e.lengthM()) / spd;
                double mul = NavRouter.edgeCostMultiplier(e, driving, prefs, null, false) * ml.edgePenaltyMultiplier(e.id());
                double nextCost = cur.costSec + rawTime * mul;
                if (nextCost < bestCost.getOrDefault(toNode, Double.POSITIVE_INFINITY)) {
                    double nextEta = cur.etaSec + rawTime;
                    bestCost.put(toNode, nextCost);
                    bestEta.put(toNode, nextEta);
                    bestDist.put(toNode, nextDist);
                    prevNode.put(toNode, cur.nodeId);
                    prevEdgeIdx.put(toNode, ei);
                    pq.add(new NodeState(toNode, nextCost, nextEta, nextDist));
                }
            }

            // Layer 3: Traverse verified learned micro-bridges out of cur.nodeId
            if (!ml.learnedBridges().isEmpty()) {
                for (MlWeightsOverlay.LearnedBridge br : ml.learnedBridgesFrom(cur.nodeId)) {
                    if (driving && !br.drivable()) continue;
                    double nextDist = cur.distM + br.lengthM();
                    if (nextDist > maxDistM) continue;
                    double spd = driving ? 9.0 : 3.8;
                    double rawTime = Math.max(0.5, br.lengthM()) / spd + 2.0;
                    double nextCost = cur.costSec + rawTime * 1.15;
                    int toNode = br.toNodeId();
                    if (nextCost < bestCost.getOrDefault(toNode, Double.POSITIVE_INFINITY)) {
                        bestCost.put(toNode, nextCost);
                        bestEta.put(toNode, cur.etaSec + rawTime);
                        bestDist.put(toNode, nextDist);
                        prevNode.put(toNode, cur.nodeId);
                        prevEdgeIdx.put(toNode, -2);
                        pq.add(new NodeState(toNode, nextCost, cur.etaSec + rawTime, nextDist));
                    }
                }
            }
        }

        return new DijkstraTree(
                driving, unknownSeedY, refX, refY, refZ,
                bestCost, bestEta, bestDist, prevNode, prevEdgeIdx, seedHitByNode, seedPointByNode
        );
    }

    private static void seedNode(
            int nodeId, double cost, double eta, double dist,
            NearestEdgeHit hit, double[] customPt,
            Map<Integer, Double> bestCost, Map<Integer, Double> bestEta, Map<Integer, Double> bestDist,
            Map<Integer, Integer> prevNode, Map<Integer, Integer> prevEdgeIdx,
            Map<Integer, NearestEdgeHit> seedHitByNode, Map<Integer, double[]> seedPointByNode,
            PriorityQueue<NodeState> pq
    ) {
        if (nodeId < 0) return;
        if (cost < bestCost.getOrDefault(nodeId, Double.POSITIVE_INFINITY)) {
            bestCost.put(nodeId, cost);
            bestEta.put(nodeId, eta);
            bestDist.put(nodeId, dist);
            prevNode.put(nodeId, -1);
            prevEdgeIdx.put(nodeId, -1);
            if (hit != null) seedHitByNode.put(nodeId, hit);
            if (customPt != null) seedPointByNode.put(nodeId, customPt);
            pq.add(new NodeState(nodeId, cost, eta, dist));
        }
    }

    private static void collectEgressFromTree(
            NavGraph graph,
            TransitNetworkIndex index,
            DijkstraTree revTree,
            NavTarget target,
            boolean leastWalking,
            Map<Integer, EgressOption> byStation
    ) {
        for (Map.Entry<Integer, Double> en : revTree.bestDist.entrySet()) {
            int nid = en.getKey();
            TransitNetworkIndex.NodeExitLink[] links = index.walkNodeLinks.get(nid);
            if (links == null) continue;
            double baseDist = en.getValue();
            double baseEta = revTree.bestEta.getOrDefault(nid, baseDist / 4.2);
            double baseCost = revTree.bestCost.getOrDefault(nid, baseEta);
            double tiePen = Math.max(0.0, baseCost - baseEta); // captures corridor local-island tieBreak

            // Resolve the actual target endpoint reached at the seed of this path
            double[] endPt = resolveSeedEndpoint(revTree, nid, target.x(), target.y(), target.z());

            for (TransitNetworkIndex.NodeExitLink lk : links) {
                TransitNetworkIndex.StationArea area = index.stations[lk.stationIdx()];
                if (!area.served) continue;
                EgressOption existing = byStation.get(lk.stationIdx());
                if (existing != null && existing.kind() == EgressKind.DIRECT_STATION) continue;

                double gateSec = NavRouter.fareControlExitSec(lk.exit().fareControl());
                double remEdge = lk.remEdgeDistM();
                double snapWalk = lk.snapDistM();
                double totDist = baseDist + remEdge + snapWalk;
                double totEta = baseEta + (remEdge / 4.3) + (snapWalk / 3.8) + gateSec;
                double cost = totEta + tiePen + lk.extraPenaltySec()
                        + (leastWalking ? totDist * NavRouter.LEAST_WALK_PENALTY_PER_M : 0.0);
                putBestEgressOption(byStation, new EgressOption(
                        EgressKind.WALK_ROAD, lk.stationIdx(), lk.exit(),
                        cost, totEta, totDist, totDist, revTree, nid, lk.edgeHit(),
                        endPt[0], endPt[1], endPt[2]
                ));
            }
        }
    }

    private static void collectPlazaEgressAround(
            NavGraph graph,
            TransitNetworkIndex index,
            double gx, double gy, double gz, boolean unknownY,
            boolean leastWalking,
            Map<Integer, EgressOption> byStation
    ) {
        for (TransitNetworkIndex.StationArea area : index.findStationsWithinRadius(gx, gy, gz, 95.0, true)) {
            EgressOption existing = byStation.get(area.stationIdx);
            if (existing != null && existing.kind() == EgressKind.DIRECT_STATION) continue;
            for (StationExit ex : area.walkUsableExits) {
                double h = Math.hypot(ex.x() - gx, ex.z() - gz);
                double dy = unknownY ? 0.0 : Math.abs(ex.y() - gy);
                if (!NavRouter.isAllowedDirectFallback(h, dy)) continue;
                double d3 = unknownY ? h : NavRouter.dist3d(ex.x(), ex.y(), ex.z(), gx, gy, gz);
                double gateSec = NavRouter.fareControlExitSec(ex.fareControl());
                double eta = d3 / 3.8 + 6.0 + gateSec;
                double mlPen = graph.mlWeights().exitUsabilityScore(ex.stationId(), ex.exitCode()) < 0.25 ? 180.0 : 0.0;
                double cost = eta + mlPen + (leastWalking ? d3 * NavRouter.LEAST_WALK_PENALTY_PER_M : 0.0);
                putBestEgressOption(byStation, new EgressOption(
                        EgressKind.WALK_DIRECT_PLAZA, area.stationIdx, ex,
                        cost, eta, d3, d3, null, -1, null, gx, gy, gz
                ));
            }
        }
    }

    private static double[] resolveSeedEndpoint(DijkstraTree tree, int nodeId, double defX, double defY, double defZ) {
        int cur = nodeId;
        int guard = 0;
        while (cur >= 0 && guard++ < 4096) {
            int pn = tree.prevNode.getOrDefault(cur, -1);
            if (pn < 0) break;
            cur = pn;
        }
        double[] custom = tree.seedPointByNode.get(cur);
        if (custom != null) return custom;
        NearestEdgeHit hit = tree.seedHitByNode.get(cur);
        if (hit != null && tree.unknownSeedY) {
            return new double[]{hit.projX(), hit.projY(), hit.projZ()};
        }
        return new double[]{defX, defY, defZ};
    }

    static List<NearestEdgeHit> snapWithMicroIslandRescue(
            NavGraph graph, double x, double y, double z, boolean unknownY, boolean driving
    ) {
        TravelProfile prof = driving ? TravelProfile.DRIVE_ONLY : TravelProfile.WALK_ONLY;
        int minComp = driving ? graph.effectiveMinDriveCompSize() : graph.effectiveMinWalkCompSize();
        List<NearestEdgeHit> primary = graph.findNearbyEdgesStrict(
                x, y, z, prof, NavRouter.MAX_ROAD_SNAP_M, NavRouter.MAX_SNAP_DY, 10, unknownY, true);
        if (unknownY) {
            return primary;
        }
        boolean hasConnected = false;
        for (NearestEdgeHit h : primary) {
            int sz = driving
                    ? Math.max(graph.driveComponentSizeOf(h.edge().fromNode()), graph.driveComponentSizeOf(h.edge().toNode()))
                    : Math.max(graph.walkComponentSizeOf(h.edge().fromNode()), graph.walkComponentSizeOf(h.edge().toNode()));
            if (sz >= minComp) {
                hasConnected = true;
                break;
            }
        }
        if (hasConnected) {
            return primary;
        }
        // GraphHopper co-planar micro-island rescue (<= 35m XZ, strictly |dy| <= 4.0m -> NEVER snaps rooftops/cliffs!)
        List<NearestEdgeHit> rescue = graph.findNearbyEdgesStrict(
                x, y, z, prof, COPLANAR_RESCUE_RADIUS_M, NavRouter.MAX_SNAP_DY, 6, false, true, minComp);
        if (rescue.isEmpty()) {
            return primary;
        }
        if (primary.isEmpty()) {
            return rescue;
        }
        List<NearestEdgeHit> merged = new ArrayList<>(primary.size() + rescue.size());
        Set<Integer> seen = new HashSet<>();
        for (NearestEdgeHit h : rescue) {
            if (seen.add(h.edgeIndex())) merged.add(h);
        }
        for (NearestEdgeHit h : primary) {
            if (seen.add(h.edgeIndex())) merged.add(h);
        }
        return merged;
    }

    private static List<NearestEdgeHit> snapGoalWalkSeeds(NavGraph graph, NavTarget target) {
        if (target.isStationExit() && !target.unknownY()) {
            int minComp = graph.effectiveMinWalkCompSize();
            List<NearestEdgeHit> hits = graph.findNearbyEdgesStrict(
                    target.x(), target.y(), target.z(), TravelProfile.WALK_ONLY,
                    NavRouter.MAX_ROAD_SNAP_M, 10.0, 10, false, true, minComp);
            if (!hits.isEmpty()) return hits;
            hits = graph.findNearbyEdgesStrict(
                    target.x(), target.y(), target.z(), TravelProfile.WALK_ONLY,
                    80.0, NavRouter.MAX_SNAP_DY, 10, true, true, minComp);
            if (!hits.isEmpty()) return hits;
            return graph.findNearbyEdgesStrict(
                    target.x(), target.y(), target.z(), TravelProfile.WALK_ONLY,
                    NavRouter.MAX_ROAD_SNAP_M, 10.0, 10, false, true, 0);
        }
        return snapWithMicroIslandRescue(graph, target.x(), target.y(), target.z(), target.unknownY(), false);
    }

    private static StationExit pickTargetExit(NavGraph graph, TransitNetworkIndex.StationArea area, NavTarget target) {
        if (!target.exitCode().isEmpty()) {
            for (StationExit ex : area.walkUsableExits) {
                if (ex.exitCode().equalsIgnoreCase(target.exitCode())) {
                    return ex;
                }
            }
        }
        if (area.bestStreetExit != null) {
            return area.bestStreetExit;
        }
        return area.allExits.length > 0 ? area.allExits[0] : null;
    }

    private static boolean hasInStationAccess(Map<Integer, List<AccessOption>> map, int stationIdx) {
        List<AccessOption> list = map.get(stationIdx);
        if (list == null) return false;
        for (AccessOption opt : list) {
            if (opt.kind() == AccessKind.IN_STATION) return true;
        }
        return false;
    }

    private static void addBestAccessOption(Map<Integer, List<AccessOption>> map, AccessOption cand) {
        List<AccessOption> list = map.computeIfAbsent(cand.stationIdx(), k -> new ArrayList<>(2));
        // Keep at most 1 driving option and 1 walking/in-station option per station
        for (int i = 0; i < list.size(); i++) {
            AccessOption cur = list.get(i);
            if (cur.driving() == cand.driving()) {
                if (cand.kind() == AccessKind.IN_STATION && cur.kind() != AccessKind.IN_STATION) {
                    list.set(i, cand);
                } else if (cur.kind() != AccessKind.IN_STATION && cand.costSec() < cur.costSec()) {
                    list.set(i, cand);
                }
                return;
            }
        }
        list.add(cand);
    }

    private static void putBestEgressOption(Map<Integer, EgressOption> map, EgressOption cand) {
        EgressOption prev = map.get(cand.stationIdx());
        if (prev == null) {
            map.put(cand.stationIdx(), cand);
            return;
        }
        if (cand.kind() == EgressKind.DIRECT_STATION && prev.kind() != EgressKind.DIRECT_STATION) {
            map.put(cand.stationIdx(), cand);
        } else if (prev.kind() != EgressKind.DIRECT_STATION && cand.costSec() < prev.costSec()) {
            map.put(cand.stationIdx(), cand);
        }
    }

    private static boolean isEdgeAllowed(RoadEdge e, boolean driving) {
        if (e == null || e.passability() == Passability.WATER) return false;
        if (e.hasBrokenGeometry(driving)) return false;
        if (driving) {
            return !e.isStairway() && e.passability().isDrivable();
        }
        return e.passability().isWalkable();
    }
}
