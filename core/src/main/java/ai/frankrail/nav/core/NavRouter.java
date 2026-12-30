package ai.frankrail.nav.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * 3D Multi-Modal Navigation Router for FrankRail.
 *
 * - Arm-state 3D A* with smooth turn-angle penalty (>=25 deg), U-turn ban, and
 *   Automobility 0.4.2 passability physics (DRIVABLE_STANDARD vs DRIVABLE_OFFROAD vs PEDESTRIAN).
 * - True Multi-Modal DRIVE_PLUS_TRANSIT planner:
 *   Drive (or Walk if <250m) -> optimal StationExit -> fare-gate/headway wait ->
 *   multi-leg MTR/Bus/HSR/Airplane/Boat ride -> alight StationExit -> walk to destination.
 * - Top-3 distinct candidates with 12-point corridor deduplication and clear natural Chinese failure reasons.
 */
public final class NavRouter {

    private static final int DRIVE_COLOR_RGB = 0x06B6D4; // Cyan
    private static final int WALK_COLOR_RGB = 0x38BDF8;  // Sky blue

    /** P0.2: If player is already within 8m of a usable road, start directly on that edge (0m chord). */
    public static final double ON_ROAD_DIRECT_SNAP_M = 8.0;
    /** P0.2: Maximum horizontal snap / unmapped access-egress chord distance (meters). */
    public static final double MAX_ROAD_SNAP_M = 60.0;
    /** P0.2: Maximum vertical delta for any snap or unmapped access-egress chord (blocks). */
    public static final double MAX_SNAP_DY = 4.0;
    /** Station interior vertical tolerance when horizontally right inside a station complex (<= 12m). */
    private static final double STATION_COMPLEX_HORIZ_M = 12.0;
    private static final double STATION_COMPLEX_DY = 10.0;

    private static final double SHORT_WALK_THRESHOLD_M = 250.0;
    private static final double MAX_TRANSIT_TRANSFER_WALK_M = 380.0;
    private static final double DETOUR_TOLL_FACTOR = 2.6;
    private static final double TURN_PENALTY_MIN_DEG = 25.0;
    private static final int MAX_ASTAR_EXPANSIONS = 140_000;
    /** P0.3: Maximum corridor overlap ratio allowed between Top-3 candidates (< 70%). */
    public static final double MAX_TOP3_OVERLAP_RATIO = 0.70;
    /** P1.3: Walking-distance penalty weight for WALK_PLUS_TRANSIT (seconds-equivalent per meter walked). */
    public static final double LEAST_WALK_PENALTY_PER_M = 8.0;
    public static final double LEAST_WALK_TRANSFER_PENALTY_SEC = 60.0;

    private NavRouter() {
    }

    public static NavPlanResult plan(
            NavGraph graph,
            double sx, double sy, double sz,
            double gx, double gy, double gz,
            String destLabelZh,
            NavPreferences prefs
    ) {
        return plan(graph, sx, sy, sz, false, gx, gy, gz, false, false, destLabelZh, prefs);
    }

    /**
     * Plans Top-3 routes with explicit unknown-Y map-click support ({@code startUnknownY} / {@code goalUnknownY}):
     * when {@code true}, resolves the usable road layer by XZ proximity rather than trusting a top-down
     * surface/rooftop Y coordinate.
     */
    public static NavPlanResult plan(
            NavGraph graph,
            double sx, double sy, double sz, boolean startUnknownY,
            double gx, double gy, double gz, boolean goalUnknownY,
            String destLabelZh,
            NavPreferences prefs
    ) {
        return plan(graph, sx, sy, sz, startUnknownY, gx, gy, gz, goalUnknownY, false, destLabelZh, prefs);
    }

    /**
     * Plans Top-3 routes with explicit unknown-Y map-click support AND component-aware
     * {@code goalIsStationExit} snapping (allowing station exits like hanging signs or underground
     * main entrances to snap cleanly to the nearest connected road drop-off without relaxing raw
     * known-Y cliff/rooftop refusal).
     */
    public static NavPlanResult plan(
            NavGraph graph,
            double sx, double sy, double sz, boolean startUnknownY,
            double gx, double gy, double gz, boolean goalUnknownY,
            boolean goalIsStationExit,
            String destLabelZh,
            NavPreferences prefs
    ) {
        if (graph == null) {
            return NavPlanResult.failure("导航路网尚未加载完成，请稍后再试");
        }
        NavPreferences p = prefs == null ? NavPreferences.defaults() : prefs;
        String destName = (destLabelZh == null || destLabelZh.isBlank()) ? "目的地" : destLabelZh.trim();

        // P0.2: Resolve unknown-Y map click coordinates to the actual usable road layer by XZ
        double effSx = sx, effSy = sy, effSz = sz;
        double effGx = gx, effGy = gy, effGz = gz;
        if (startUnknownY) {
            NearestEdgeHit sh = graph.findNearestEdge(sx, sy, sz, p.profile(), MAX_ROAD_SNAP_M, true);
            if (sh != null && !sh.edge().hasBrokenGeometry(p.profile() == TravelProfile.DRIVE_ONLY)) {
                effSx = sh.projX();
                effSy = sh.projY();
                effSz = sh.projZ();
            } else {
                List<StationExit> near = graph.findExitsNear(sx, sy, sz, MAX_ROAD_SNAP_M);
                if (!near.isEmpty()) {
                    effSy = near.get(0).y();
                }
            }
        }
        if (goalUnknownY) {
            NearestEdgeHit gh = graph.findNearestEdge(gx, gy, gz, p.profile(), MAX_ROAD_SNAP_M, true);
            if (gh != null && !gh.edge().hasBrokenGeometry(p.profile() == TravelProfile.DRIVE_ONLY)) {
                effGx = gh.projX();
                effGy = gh.projY();
                effGz = gh.projZ();
            } else {
                List<StationExit> near = graph.findExitsNear(gx, gy, gz, MAX_ROAD_SNAP_M);
                if (!near.isEmpty()) {
                    effGy = near.get(0).y();
                }
            }
        }

        double direct3d = dist3d(effSx, effSy, effSz, effGx, effGy, effGz);
        if (direct3d < 10.0) {
            NavLeg arriveLeg = new NavLeg(
                    NavLeg.LegKind.WALK, null, 0L, 0L, 0L,
                    "步行前往 " + destName, "距离目的地已非常近",
                    WALK_COLOR_RGB, direct3d, Math.max(1.0, direct3d / 4.2), 0,
                    null, null, List.of(),
                    List.of(new double[]{effSx, effSy, effSz}, new double[]{effGx, effGy, effGz}),
                    List.of(new TurnInstruction(1, effGx, effGy, effGz, TurnAction.ARRIVE, destName, "已到达附近", direct3d,
                            computeYawDeg(effGx - effSx, effGz - effSz)))
            );
            NavRoute r = buildRoute("推荐 · 已在附近", formatSummary(direct3d, Math.max(1.0, direct3d / 4.2), "步行直达"),
                    0, List.of(arriveLeg));
            return NavPlanResult.success(List.of(r));
        }

        List<CandidateHolder> candidates = new ArrayList<>();

        if (p.profile() == TravelProfile.DRIVE_ONLY) {
            planDriveOnlyCandidates(graph, effSx, effSy, effSz, startUnknownY, effGx, effGy, effGz, goalUnknownY, goalIsStationExit, destName, p, candidates);
        } else if (p.profile() == TravelProfile.WALK_ONLY) {
            planWalkOnlyCandidates(graph, effSx, effSy, effSz, startUnknownY, effGx, effGy, effGz, goalUnknownY, goalIsStationExit, destName, p, candidates);
        } else if (p.profile() == TravelProfile.WALK_PLUS_TRANSIT) {
            planTransitProfileCandidates(graph, effSx, effSy, effSz, startUnknownY, effGx, effGy, effGz, goalUnknownY, goalIsStationExit, destName, p, true, candidates);
        } else {
            planTransitProfileCandidates(graph, effSx, effSy, effSz, startUnknownY, effGx, effGy, effGz, goalUnknownY, goalIsStationExit, destName, p, false, candidates);
        }

        if (candidates.isEmpty()) {
            return NavPlanResult.failure(explainFailure(graph, effSx, effSy, effSz, effGx, effGy, effGz, p));
        }

        // Convert to final Top-3 labeled NavRoutes
        List<NavRoute> finalRoutes = new ArrayList<>(Math.min(3, candidates.size()));
        for (int i = 0; i < candidates.size() && finalRoutes.size() < 3; i++) {
            CandidateHolder ch = candidates.get(i);
            NavRoute r = ch.route;
            String label = ch.labelZh;
            if (i == 0 && !label.startsWith("推荐")) {
                label = "推荐 · " + label;
            }
            finalRoutes.add(new NavRoute(
                    label, r.summaryZh(), r.totalDistanceM(), r.totalDurationSec(),
                    r.transferCount(), r.legs(), r.smoothedMapPoints()
            ));
        }

        return NavPlanResult.success(finalRoutes);
    }

    /**
     * P1.2: Replans ONLY the road/walk access leg from the player's current position to the
     * SAME locked boarding {@link StationExit} — never switching stations during off-route rerouting.
     */
    public static NavLeg planAccessLegToExit(
            NavGraph graph,
            double sx, double sy, double sz,
            StationExit targetExit,
            boolean preferDriving,
            NavPreferences prefs
    ) {
        if (graph == null || targetExit == null) {
            return null;
        }
        NavPreferences p = prefs == null ? NavPreferences.defaults() : prefs;
        double accHoriz = Math.hypot(targetExit.x() - sx, targetExit.z() - sz);
        double accDy = Math.abs(targetExit.y() - sy);
        if (accHoriz < 8.0 && accDy <= STATION_COMPLEX_DY) {
            return null;
        }

        boolean driveAccess = preferDriving && accHoriz >= SHORT_WALK_THRESHOLD_M;
        RoadPlan accRoad = null;
        if (driveAccess) {
            accRoad = planRoadAStar(graph, sx, sy, sz, false,
                    targetExit.x(), targetExit.y(), targetExit.z(), false, true,
                    true, p, null, false, false);
        }
        if (accRoad == null) {
            driveAccess = false;
            accRoad = planRoadAStar(graph, sx, sy, sz, false,
                    targetExit.x(), targetExit.y(), targetExit.z(), false, true,
                    false, p, null, false, false);
        }

        if (accRoad != null) {
            List<TurnInstruction> turns = generateTurnInstructions(graph, accRoad.polylineXyz, accRoad.spans,
                    targetExit.displayLabelZh(), driveAccess);
            String rn = primaryRoadName(accRoad.spans);
            String detail = rn.isEmpty()
                    ? ("前往 " + targetExit.displayLabelZh())
                    : ("经 " + rn + " 前往 " + targetExit.displayLabelZh());
            return new NavLeg(
                    driveAccess ? NavLeg.LegKind.DRIVE : NavLeg.LegKind.WALK,
                    null, 0L, 0L, 0L,
                    (driveAccess ? "驾车至 " : "步行至 ") + targetExit.displayLabelZh(),
                    detail,
                    driveAccess ? DRIVE_COLOR_RGB : WALK_COLOR_RGB,
                    accRoad.distanceM, accRoad.durationSec, 0,
                    targetExit, null, List.of(),
                    accRoad.polylineXyz, turns
            );
        }

        if (isAllowedDirectFallback(accHoriz, accDy)) {
            double dist = dist3d(sx, sy, sz, targetExit.x(), targetExit.y(), targetExit.z());
            List<double[]> poly = List.of(
                    new double[]{sx, sy, sz},
                    new double[]{targetExit.x(), targetExit.y(), targetExit.z()}
            );
            List<TurnInstruction> turns = List.of(
                    new TurnInstruction(0, sx, sy, sz, TurnAction.STRAIGHT,
                            targetExit.displayLabelZh(), "步行前往进站口", 0.0,
                            computeYawDeg(targetExit.x() - sx, targetExit.z() - sz)),
                    new TurnInstruction(1, targetExit.x(), targetExit.y(), targetExit.z(),
                            TurnAction.ENTER_STATION, targetExit.displayLabelZh(),
                            gatePromptShort(targetExit.fareControl()), dist,
                            computeYawDeg(targetExit.x() - sx, targetExit.z() - sz))
            );
            return new NavLeg(
                    NavLeg.LegKind.WALK, null, 0L, 0L, 0L,
                    "步行至 " + targetExit.displayLabelZh(),
                    "步行前往 " + targetExit.displayLabelZh(),
                    WALK_COLOR_RGB, dist, Math.max(1.0, dist / 3.8), 0,
                    targetExit, null, List.of(), poly, turns
            );
        }
        return null;
    }

    // =========================================================================
    // Profile Orchestrators (Top-3 distinct candidates)
    // =========================================================================

    private static void planDriveOnlyCandidates(
            NavGraph graph,
            double sx, double sy, double sz, boolean startUnknownY,
            double gx, double gy, double gz, boolean goalUnknownY,
            boolean goalIsStationExit,
            String destName,
            NavPreferences prefs,
            List<CandidateHolder> out
    ) {
        // Unified soft-penalty A*: step-free DRIVABLE_STANDARD wins whenever a reasonable step-free path exists,
        // while DRIVABLE_OFFROAD gets a calibrated 2.2x penalty (1.1x with off-road wheels) in a single fast pass.
        RoadPlan primary = planRoadAStar(graph, sx, sy, sz, startUnknownY, gx, gy, gz, goalUnknownY, goalIsStationExit,
                true, prefs, null, false, false);
        if (primary == null) {
            return;
        }
        boolean usedOffroad = !prefs.allowOffroadWheels() && usesOffroadEdge(graph, primary);
        String primaryLabel = usedOffroad ? "需越野大轮 · 驾车路线" : "推荐 · 最快驾车";
        NavRoute r1 = roadPlanToRoute(graph, primaryLabel, primary, true, destName);
        if (!passesHardGeometryGate(r1)) {
            return;
        }
        out.add(new CandidateHolder(primaryLabel, r1, Set.of()));

        // Candidate 2: Middle-corridor detour toll (2.6x)
        Set<Integer> middleEdges = middleEdgeSlice(primary.edgeIndices);
        if (!middleEdges.isEmpty()) {
            RoadPlan alt = planRoadAStar(graph, sx, sy, sz, startUnknownY, gx, gy, gz, goalUnknownY, goalIsStationExit,
                    true, prefs, middleEdges, false, false);
            if (alt != null && alt.durationSec <= primary.durationSec * 2.4) {
                NavRoute r2 = roadPlanToRoute(graph, "备选 · 绕行路线", alt, true, destName);
                if (passesHardGeometryGate(r2) && !isDuplicateRoute(r2, out)) {
                    out.add(new CandidateHolder("备选 · 绕行路线", r2, Set.of()));
                }
            }
        }

        // Candidate 3: Wide-arterial / highway preference OR second detour
        RoadPlan arterial = planRoadAStar(graph, sx, sy, sz, startUnknownY, gx, gy, gz, goalUnknownY, goalIsStationExit,
                true, prefs, null, true, false);
        if (arterial != null && arterial.durationSec <= primary.durationSec * 2.2) {
            NavRoute r3 = roadPlanToRoute(graph, "备选 · 主干道优先", arterial, true, destName);
            if (passesHardGeometryGate(r3) && !isDuplicateRoute(r3, out)) {
                out.add(new CandidateHolder("备选 · 主干道优先", r3, Set.of()));
            }
        }
    }

    private static void planWalkOnlyCandidates(
            NavGraph graph,
            double sx, double sy, double sz, boolean startUnknownY,
            double gx, double gy, double gz, boolean goalUnknownY,
            boolean goalIsStationExit,
            String destName,
            NavPreferences prefs,
            List<CandidateHolder> out
    ) {
        RoadPlan primary = planRoadAStar(graph, sx, sy, sz, startUnknownY, gx, gy, gz, goalUnknownY, goalIsStationExit,
                false, prefs, null, false, false);
        if (primary == null) {
            return;
        }
        NavRoute r1 = roadPlanToRoute(graph, "推荐 · 最快步行", primary, false, destName);
        if (!passesHardGeometryGate(r1)) {
            return;
        }
        out.add(new CandidateHolder("推荐 · 最快步行", r1, Set.of()));

        Set<Integer> middleEdges = middleEdgeSlice(primary.edgeIndices);
        if (!middleEdges.isEmpty()) {
            RoadPlan alt = planRoadAStar(graph, sx, sy, sz, startUnknownY, gx, gy, gz, goalUnknownY, goalIsStationExit,
                    false, prefs, middleEdges, false, false);
            if (alt != null && alt.durationSec <= primary.durationSec * 2.0) {
                NavRoute r2 = roadPlanToRoute(graph, "备选 · 漫步路线", alt, false, destName);
                if (passesHardGeometryGate(r2) && !isDuplicateRoute(r2, out)) {
                    out.add(new CandidateHolder("备选 · 漫步路线", r2, Set.of()));
                }
            }
        }
    }

    private static void planTransitProfileCandidates(
            NavGraph graph,
            double sx, double sy, double sz, boolean startUnknownY,
            double gx, double gy, double gz, boolean goalUnknownY,
            boolean goalIsStationExit,
            String destName,
            NavPreferences prefs,
            boolean leastWalking,
            List<CandidateHolder> out
    ) {
        RoadPlan groundDrive = null;
        if (!leastWalking) {
            groundDrive = planRoadAStar(graph, sx, sy, sz, startUnknownY, gx, gy, gz, goalUnknownY, goalIsStationExit,
                    true, prefs, null, false, false);
        }
        RoadPlan groundWalk = (leastWalking || groundDrive == null || dist3d(sx, sy, sz, gx, gy, gz) < 550.0)
                ? planRoadAStar(graph, sx, sy, sz, startUnknownY, gx, gy, gz, goalUnknownY, goalIsStationExit,
                        false, prefs, null, false, false)
                : null;

        NavRoute groundRoute = null;
        String groundLabel = leastWalking ? "纯步行直达" : "纯地面驾车";
        if (!leastWalking && groundDrive != null
                && (groundWalk == null || groundDrive.durationSec <= groundWalk.durationSec * 1.15)) {
            NavRoute cand = roadPlanToRoute(graph, "纯地面驾车", groundDrive, true, destName);
            if (passesHardGeometryGate(cand)) {
                groundRoute = cand;
                groundLabel = "纯地面驾车";
            }
        } else if (groundWalk != null) {
            NavRoute cand = roadPlanToRoute(graph, "纯步行直达", groundWalk, false, destName);
            if (passesHardGeometryGate(cand)) {
                groundRoute = cand;
                groundLabel = "纯步行直达";
            }
        }

        // Plan multi-modal transit candidates if at least one transit mode is allowed
        List<TransitCandidate> transitPlans = new ArrayList<>();
        if (prefs.allowsAnyTransitMode()) {
            collectTransitCandidates(graph, sx, sy, sz, startUnknownY, gx, gy, gz, goalUnknownY, goalIsStationExit,
                    destName, prefs, leastWalking, transitPlans);
            // Guarantee DRIVE_PLUS_TRANSIT never fails when a walk-to-nearest-station transit route exists
            if (!leastWalking && transitPlans.isEmpty()) {
                collectTransitCandidates(graph, sx, sy, sz, startUnknownY, gx, gy, gz, goalUnknownY, goalIsStationExit,
                        destName, prefs, true, transitPlans);
            }
            if (!transitPlans.isEmpty()) {
                // Rank materialized transit plans by realized objective (least-walking penalizes walk_dist*8 + 60s/transfer)
                transitPlans.sort(Comparator.comparingDouble(tc -> rankScore(tc.route, leastWalking)));
                for (int ti = 0; ti < transitPlans.size(); ti++) {
                    TransitCandidate tc = transitPlans.get(ti);
                    String lbl = (ti == 0)
                            ? (leastWalking ? "推荐 · 最少步行" : "推荐 · 最快到达")
                            : (tc.route.transferCount() == 0 ? "备选 · 直达线路" : "备选 · 换乘方案");
                    transitPlans.set(ti, new TransitCandidate(lbl, tc.route, tc.routeIds));
                }
            }
        }

        // Assemble Top-3: compare verified ground vs verified transit honestly!
        boolean groundWinsFirst;
        if (groundRoute == null) {
            groundWinsFirst = false;
        } else if (transitPlans.isEmpty()) {
            groundWinsFirst = true;
        } else if (leastWalking) {
            groundWinsFirst = rankScore(groundRoute, true) < rankScore(transitPlans.get(0).route, true);
        } else {
            NavRoute bestT = transitPlans.get(0).route;
            groundWinsFirst = (groundRoute.totalDistanceM() < 650.0 && groundRoute.totalDurationSec() < bestT.totalDurationSec() * 0.85)
                    || (groundRoute.totalDurationSec() < bestT.totalDurationSec() * 0.72);
        }

        if (groundWinsFirst) {
            out.add(new CandidateHolder("推荐 · " + groundLabel, groundRoute, Set.of()));
            for (TransitCandidate tc : transitPlans) {
                if (out.size() >= 3) break;
                if (!isDuplicateRoute(tc.route, out)) {
                    String lbl = tc.label.startsWith("推荐") ? "备选 · 公共交通" : tc.label;
                    out.add(new CandidateHolder(lbl, tc.route, tc.routeIds));
                }
            }
            if (out.size() < 3 && groundDrive != null) {
                Set<Integer> mid = middleEdgeSlice(groundDrive.edgeIndices);
                if (!mid.isEmpty()) {
                    RoadPlan det = planRoadAStar(graph, sx, sy, sz, startUnknownY, gx, gy, gz, goalUnknownY, goalIsStationExit,
                            true, prefs, mid, false, false);
                    if (det != null && det.durationSec <= groundDrive.durationSec * 2.2) {
                        NavRoute rDet = roadPlanToRoute(graph, "备选 · 地面绕行", det, true, destName);
                        if (passesHardGeometryGate(rDet) && !isDuplicateRoute(rDet, out)) {
                            out.add(new CandidateHolder("备选 · 地面绕行", rDet, Set.of()));
                        }
                    }
                }
            }
        } else {
            int maxTransitSlots = groundRoute != null ? 2 : 3;
            for (int i = 0; i < transitPlans.size() && out.size() < maxTransitSlots; i++) {
                TransitCandidate tc = transitPlans.get(i);
                if (!isDuplicateRoute(tc.route, out)) {
                    String lbl = (i == 0) ? (leastWalking ? "推荐 · 最少步行" : "推荐 · 最快到达") : tc.label;
                    out.add(new CandidateHolder(lbl, tc.route, tc.routeIds));
                }
            }
            if (groundRoute != null && out.size() < 3 && !isDuplicateRoute(groundRoute, out)) {
                out.add(new CandidateHolder(groundLabel, groundRoute, Set.of()));
            }
            for (int i = maxTransitSlots; i < transitPlans.size() && out.size() < 3; i++) {
                TransitCandidate tc = transitPlans.get(i);
                if (!isDuplicateRoute(tc.route, out)) {
                    out.add(new CandidateHolder(tc.label, tc.route, tc.routeIds));
                }
            }
        }
    }

    private static void collectTransitCandidates(
            NavGraph graph,
            double sx, double sy, double sz, boolean startUnknownY,
            double gx, double gy, double gz, boolean goalUnknownY,
            boolean goalIsStationExit,
            String destName,
            NavPreferences prefs,
            boolean leastWalking,
            List<TransitCandidate> transitPlans
    ) {
        TransitContext ctx = prepareTransitContext(graph, sx, sy, sz, startUnknownY,
                gx, gy, gz, goalUnknownY, goalIsStationExit, prefs, leastWalking);
        if (ctx == null) {
            return;
        }
        double baseTransferPen = leastWalking
                ? (prefs.fewerTransfers() ? 240.0 : LEAST_WALK_TRANSFER_PENALTY_SEC)
                : (prefs.fewerTransfers() ? 320.0 : 55.0);

        // P0.2/P0.3: Retry if an optimistic transit plan fails road-access/egress/transfer geometry gates,
        // excluding the failing exit or unmapped transfer edge so valid verified transit corridors win!
        Set<Long> penalizedForPass1 = new HashSet<>();
        Set<Long> blockedOriginStations = new HashSet<>();
        Set<Long> blockedDestStations = new HashSet<>();
        Set<StationTransferKey> blockedTransfers = new HashSet<>();
        TransitPlan tp1 = null;
        for (int attempt = 0; attempt < 24; attempt++) {
            TransitPlan candTp = runTransitDijkstra(ctx, baseTransferPen, penalizedForPass1, 4.0,
                    blockedOriginStations, blockedDestStations, blockedTransfers);
            if (candTp == null) {
                break;
            }
            String lbl1 = leastWalking ? "推荐 · 最少步行" : "推荐 · 最快到达";
            MaterializeOutcome mat = materializeTransitRouteDetailed(graph, ctx, candTp, lbl1, destName, prefs);
            if (mat.route != null && passesHardGeometryGate(mat.route)) {
                tp1 = candTp;
                transitPlans.add(new TransitCandidate(lbl1, mat.route, candTp.usedRouteIds));
                break;
            }
            if (mat.failedOriginStation != 0L) {
                blockedOriginStations.add(mat.failedOriginStation);
            } else if (mat.failedDestStation != 0L) {
                blockedDestStations.add(mat.failedDestStation);
            } else if (mat.failedTransferFrom != 0L && mat.failedTransferTo != 0L) {
                blockedTransfers.add(new StationTransferKey(mat.failedTransferFrom, mat.failedTransferTo));
            } else {
                penalizedForPass1.addAll(candTp.usedRouteIds);
            }
        }

        // Pass 2 & 3: Diverse alternative transit corridors
        if (transitPlans.isEmpty()) {
            return;
        }
        Set<Long> pen1 = new HashSet<>(penalizedForPass1);
        pen1.addAll(transitPlans.get(0).routeIds);
        double altPenFactor = 3.2;
        for (int attempt = 0; attempt < 14; attempt++) {
            TransitPlan tpAlt = runTransitDijkstra(ctx, leastWalking ? LEAST_WALK_TRANSFER_PENALTY_SEC : 45.0,
                    pen1, altPenFactor, blockedOriginStations, blockedDestStations, blockedTransfers);
            if (tpAlt == null) break;
            String lbl = tpAlt.transfers == 0 ? "备选 · 直达线路" : "备选 · 换乘方案";
            MaterializeOutcome matAlt = materializeTransitRouteDetailed(graph, ctx, tpAlt, lbl, destName, prefs);
            if (matAlt.route != null && passesHardGeometryGate(matAlt.route)) {
                if (!isDuplicateTransit(matAlt.route, tpAlt.usedRouteIds, transitPlans)) {
                    transitPlans.add(new TransitCandidate(lbl, matAlt.route, tpAlt.usedRouteIds));
                    break;
                }
                altPenFactor *= 2.5;
                pen1.addAll(tpAlt.usedRouteIds);
            } else if (matAlt.failedOriginStation != 0L) {
                blockedOriginStations.add(matAlt.failedOriginStation);
            } else if (matAlt.failedDestStation != 0L) {
                blockedDestStations.add(matAlt.failedDestStation);
            } else if (matAlt.failedTransferFrom != 0L && matAlt.failedTransferTo != 0L) {
                blockedTransfers.add(new StationTransferKey(matAlt.failedTransferFrom, matAlt.failedTransferTo));
            } else {
                pen1.addAll(tpAlt.usedRouteIds);
                altPenFactor *= 1.8;
            }
        }

        Set<Long> penAll = new HashSet<>(pen1);
        for (TransitCandidate tc : transitPlans) penAll.addAll(tc.routeIds);
        double alt2PenFactor = 6.0;
        for (int attempt = 0; attempt < 10; attempt++) {
            TransitPlan tpAlt2 = runTransitDijkstra(ctx, leastWalking ? LEAST_WALK_TRANSFER_PENALTY_SEC : 45.0,
                    penAll, alt2PenFactor, blockedOriginStations, blockedDestStations, blockedTransfers);
            if (tpAlt2 == null) break;
            String lbl = tpAlt2.transfers == 0 ? "备选 · 直达线路" : "备选 · 换乘方案";
            MaterializeOutcome matAlt2 = materializeTransitRouteDetailed(graph, ctx, tpAlt2, lbl, destName, prefs);
            if (matAlt2.route != null && passesHardGeometryGate(matAlt2.route)) {
                if (!isDuplicateTransit(matAlt2.route, tpAlt2.usedRouteIds, transitPlans)) {
                    transitPlans.add(new TransitCandidate(lbl, matAlt2.route, tpAlt2.usedRouteIds));
                    break;
                }
                alt2PenFactor *= 2.5;
                penAll.addAll(tpAlt2.usedRouteIds);
            } else if (matAlt2.failedOriginStation != 0L) {
                blockedOriginStations.add(matAlt2.failedOriginStation);
            } else if (matAlt2.failedDestStation != 0L) {
                blockedDestStations.add(matAlt2.failedDestStation);
            } else if (matAlt2.failedTransferFrom != 0L && matAlt2.failedTransferTo != 0L) {
                blockedTransfers.add(new StationTransferKey(matAlt2.failedTransferFrom, matAlt2.failedTransferTo));
            } else {
                penAll.addAll(tpAlt2.usedRouteIds);
                alt2PenFactor *= 1.8;
            }
        }

        if (tp1 != null && tp1.transfers >= 1 && !prefs.fewerTransfers()) {
            TransitPlan tpFew = runTransitDijkstra(ctx, 420.0, Set.of(), 1.0,
                    blockedOriginStations, blockedDestStations, blockedTransfers);
            if (tpFew != null && tpFew.transfers < tp1.transfers) {
                MaterializeOutcome matFew = materializeTransitRouteDetailed(graph, ctx, tpFew, "备选 · 少换乘方案", destName, prefs);
                if (matFew.route != null && passesHardGeometryGate(matFew.route)
                        && !isDuplicateTransit(matFew.route, tpFew.usedRouteIds, transitPlans)) {
                    transitPlans.add(new TransitCandidate("备选 · 少换乘方案", matFew.route, tpFew.usedRouteIds));
                }
            }
        }
    }

    private static double rankScore(NavRoute route, boolean leastWalking) {
        if (!leastWalking) {
            return route.totalDurationSec();
        }
        double walkDist = 0.0;
        for (NavLeg leg : route.legs()) {
            if (leg.kind() == NavLeg.LegKind.WALK) {
                walkDist += leg.distanceM();
            }
        }
        return route.totalDurationSec()
                + walkDist * LEAST_WALK_PENALTY_PER_M
                + route.transferCount() * LEAST_WALK_TRANSFER_PENALTY_SEC;
    }

    // =========================================================================
    // Arm-State 3D Road A*
    // =========================================================================

    private static RoadPlan planRoadAStar(
            NavGraph graph,
            double sx, double sy, double sz, boolean startUnknownY,
            double gx, double gy, double gz, boolean goalUnknownY,
            boolean driving,
            NavPreferences prefs,
            Set<Integer> tollEdges,
            boolean preferWideArterial,
            boolean strictStandardOnly
    ) {
        return planRoadAStar(graph, sx, sy, sz, startUnknownY, gx, gy, gz, goalUnknownY, false,
                driving, prefs, tollEdges, preferWideArterial, strictStandardOnly);
    }

    private static RoadPlan planRoadAStar(
            NavGraph graph,
            double sx, double sy, double sz, boolean startUnknownY,
            double gx, double gy, double gz, boolean goalUnknownY,
            boolean goalIsStationExit,
            boolean driving,
            NavPreferences prefs,
            Set<Integer> tollEdges,
            boolean preferWideArterial,
            boolean strictStandardOnly
    ) {
        TravelProfile snapProfile = driving ? TravelProfile.DRIVE_ONLY : TravelProfile.WALK_ONLY;
        boolean allowOffroad = !strictStandardOnly;
        int minComp = driving ? graph.effectiveMinDriveCompSize() : graph.effectiveMinWalkCompSize();

        List<NearestEdgeHit> startHits = graph.findNearbyEdgesStrict(
                sx, sy, sz, snapProfile, MAX_ROAD_SNAP_M, MAX_SNAP_DY, 10, startUnknownY, allowOffroad);

        Set<Integer> startComps = new HashSet<>(8);
        int maxStartCompSz = collectHitComponents(graph, startHits, driving, strictStandardOnly, startComps);

        List<NearestEdgeHit> goalHits;
        Set<Integer> goalComps = new HashSet<>(8);
        int maxGoalCompSz;
        boolean intersects;

        if (goalIsStationExit && !goalUnknownY) {
            // Component-aware StationExit snapping:
            // 1) |dy| <= 10 on compSize >= 20
            // 2) unknownY nearest connected road (<= 80m XZ, compSize >= 20) as road drop-off
            // 3) If player is starting inside the same local road island as the station exit (e.g. 眷山湖路 -> 桃源山北),
            //    fall back to local |dy| <= 10 edges so same-island station access still succeeds!
            goalHits = graph.findNearbyEdgesStrict(
                    gx, gy, gz, snapProfile, MAX_ROAD_SNAP_M, 10.0, 10, false, allowOffroad, minComp);
            maxGoalCompSz = collectHitComponents(graph, goalHits, driving, strictStandardOnly, goalComps);
            intersects = hasComponentIntersection(startComps, goalComps);
            if (!intersects) {
                List<NearestEdgeHit> dropHits = graph.findNearbyEdgesStrict(
                        gx, gy, gz, snapProfile, 80.0, MAX_SNAP_DY, 10, true, allowOffroad, minComp);
                Set<Integer> dropComps = new HashSet<>(8);
                int dropMaxSz = collectHitComponents(graph, dropHits, driving, strictStandardOnly, dropComps);
                if (hasComponentIntersection(startComps, dropComps)) {
                    goalHits = dropHits;
                    goalComps = dropComps;
                    maxGoalCompSz = dropMaxSz;
                    intersects = true;
                } else {
                    List<NearestEdgeHit> localHits = graph.findNearbyEdgesStrict(
                            gx, gy, gz, snapProfile, MAX_ROAD_SNAP_M, 10.0, 10, false, allowOffroad, 0);
                    Set<Integer> localComps = new HashSet<>(8);
                    int localMaxSz = collectHitComponents(graph, localHits, driving, strictStandardOnly, localComps);
                    if (hasComponentIntersection(startComps, localComps)) {
                        goalHits = localHits;
                        goalComps = localComps;
                        maxGoalCompSz = localMaxSz;
                        intersects = true;
                    } else if (goalHits.isEmpty() && !dropHits.isEmpty()) {
                        goalHits = dropHits;
                        goalComps = dropComps;
                        maxGoalCompSz = dropMaxSz;
                    }
                }
            }
        } else {
            goalHits = graph.findNearbyEdgesStrict(
                    gx, gy, gz, snapProfile, MAX_ROAD_SNAP_M, MAX_SNAP_DY, 10, goalUnknownY, allowOffroad);
            maxGoalCompSz = collectHitComponents(graph, goalHits, driving, strictStandardOnly, goalComps);
            intersects = hasComponentIntersection(startComps, goalComps);
        }

        // Symmetric start-stub rescue (e.g. starting right on an exit staircase within 20m / |dy| <= 8)
        if (!intersects && !startUnknownY && maxStartCompSz < minComp) {
            List<NearestEdgeHit> rescuedStart = graph.findNearbyEdgesStrict(
                    sx, sy, sz, snapProfile, 20.0, 8.0, 10, false, allowOffroad, minComp);
            if (!rescuedStart.isEmpty()) {
                startHits = rescuedStart;
                startComps.clear();
                collectHitComponents(graph, startHits, driving, strictStandardOnly, startComps);
                intersects = hasComponentIntersection(startComps, goalComps);
                // Re-check StationExit connected drop-off if start just rescued onto the main component
                if (!intersects && goalIsStationExit && !goalUnknownY) {
                    List<NearestEdgeHit> dropHits = graph.findNearbyEdgesStrict(
                            gx, gy, gz, snapProfile, 80.0, MAX_SNAP_DY, 10, true, allowOffroad, minComp);
                    Set<Integer> dropComps = new HashSet<>(8);
                    collectHitComponents(graph, dropHits, driving, strictStandardOnly, dropComps);
                    if (hasComponentIntersection(startComps, dropComps)) {
                        goalHits = dropHits;
                        goalComps = dropComps;
                        intersects = true;
                    }
                }
            }
        }
        if (startComps.isEmpty()) {
            return null;
        }

        // Anti-Island-Trap: when start & goal share 0 components AND goal only hit tiny stubs (< 20 nodes),
        // retry goalHits filtering minCompSize >= 20 within |dy| <= 8.0 and d2 <= 20m
        // (rescues exits like 桃花坞 A1 & 树园 A1 even via raw coords without matching dy=20..40 cliffs/rooftops!).
        if (!intersects && !goalUnknownY && maxGoalCompSz < minComp) {
            List<NearestEdgeHit> rescuedGoal = graph.findNearbyEdgesStrict(
                    gx, gy, gz, snapProfile, 20.0, 8.0, 10, false, allowOffroad, minComp);
            if (!rescuedGoal.isEmpty()) {
                goalHits = rescuedGoal;
                goalComps.clear();
                collectHitComponents(graph, goalHits, driving, strictStandardOnly, goalComps);
                intersects = hasComponentIntersection(startComps, goalComps);
            }
        }

        if (!intersects) {
            return null;
        }

        // Restrict startHits and goalHits strictly to mutually reachable components
        startHits = filterHitsByComponents(graph, startHits, driving, strictStandardOnly, goalComps);
        goalHits = filterHitsByComponents(graph, goalHits, driving, strictStandardOnly, startComps);
        if (startHits.isEmpty() || goalHits.isEmpty()) {
            return null;
        }

        // Check trivial same-edge direct route:
        // - If unpenalized, return immediately (fast path).
        // - If penalized offroad or tolled, keep as baseline candidate so A* can beat it with a step-free detour,
        //   while falling back to it cleanly if no cheaper multi-edge path exists!
        RoadPlan bestSingleEdgePlan = null;
        double bestSingleEdgeCost = Double.POSITIVE_INFINITY;
        for (NearestEdgeHit sh : startHits) {
            RoadEdge se = sh.edge();
            if (!isEdgeAllowed(se, driving, strictStandardOnly)) continue;
            boolean penalizedSingle = (driving && !prefs.allowOffroadWheels() && se.passability() == Passability.DRIVABLE_OFFROAD)
                    || (tollEdges != null && tollEdges.contains(se.id()));
            for (NearestEdgeHit gh : goalHits) {
                if (sh.edgeIndex() == gh.edgeIndex()) {
                    boolean omitStart = startUnknownY || Math.abs(sh.dy()) > MAX_SNAP_DY || sh.dist2d() > MAX_ROAD_SNAP_M;
                    boolean omitGoal = goalUnknownY || Math.abs(gh.dy()) > MAX_SNAP_DY || gh.dist2d() > MAX_ROAD_SNAP_M;
                    RoadPlan sp = buildSingleEdgeRoadPlan(sh, gh, sx, sy, sz, omitStart, gx, gy, gz, omitGoal, driving, prefs);
                    if (!penalizedSingle) {
                        return sp;
                    }
                    double startAcc = (omitStart || sh.dist2d() <= ON_ROAD_DIRECT_SNAP_M) ? 0.0 : connectorTimeSec(sh.dist3d());
                    double goalAcc = (omitGoal || gh.dist2d() <= ON_ROAD_DIRECT_SNAP_M) ? 0.0 : connectorTimeSec(gh.dist3d());
                    double segLen = se.lengthM() * Math.abs(gh.alongRatio() - sh.alongRatio());
                    double edgeSpd = edgeSpeedMps(se, driving, prefs);
                    double edgeMul = edgeCostMultiplier(se, driving, prefs, tollEdges, preferWideArterial);
                    double singleCost = startAcc + goalAcc + (segLen / edgeSpd) * edgeMul;
                    if (singleCost < bestSingleEdgeCost) {
                        bestSingleEdgeCost = singleCost;
                        bestSingleEdgePlan = sp;
                    }
                }
            }
        }

        // Goal anchor lookup: nodeId -> best GoalAnchor
        Map<Integer, GoalAnchor> goalAnchors = new HashMap<>(goalHits.size() * 2);
        double minGoalDist = Double.POSITIVE_INFINITY;
        for (NearestEdgeHit gh : goalHits) {
            if (!isEdgeAllowed(gh.edge(), driving, strictStandardOnly)) continue;
            RoadEdge ge = gh.edge();
            double accessSec = (goalUnknownY || gh.dist2d() <= ON_ROAD_DIRECT_SNAP_M)
                    ? 0.0
                    : connectorTimeSec(gh.dist3d());
            double edgeSpd = edgeSpeedMps(ge, driving, prefs);
            double edgeCostMul = edgeCostMultiplier(ge, driving, prefs, tollEdges, preferWideArterial);

            double dFrom = ge.lengthM() * gh.alongRatio();
            double dTo = ge.lengthM() * (1.0 - gh.alongRatio());

            addGoalAnchor(goalAnchors, ge.fromNode(), gh, false, dFrom, dFrom / edgeSpd + accessSec,
                    (dFrom / edgeSpd) * edgeCostMul + accessSec);
            addGoalAnchor(goalAnchors, ge.toNode(), gh, true, dTo, dTo / edgeSpd + accessSec,
                    (dTo / edgeSpd) * edgeCostMul + accessSec);
            if (gh.dist3d() < minGoalDist) minGoalDist = gh.dist3d();
        }
        if (goalAnchors.isEmpty()) {
            return null;
        }

        // Heuristic speed upper bound (admissible for A*)
        double hMaxSpeed = driving ? 22.0 : 5.2;

        // Open-addressed primitive maps for Arm state: armId = edgeIdx * 2 + dir (0: from->to, 1: to->from)
        IntDoubleMap bestG = new IntDoubleMap(4096);
        IntIntMap prevArmMap = new IntIntMap(4096);
        IntIntMap startHitIdxMap = new IntIntMap(64);
        PriorityQueue<ArmState> open = new PriorityQueue<>(256, Comparator.comparingDouble(a -> a.f));

        // Seed A* from start anchors
        for (int hi = 0; hi < startHits.size(); hi++) {
            NearestEdgeHit sh = startHits.get(hi);
            RoadEdge se = sh.edge();
            if (!isEdgeAllowed(se, driving, strictStandardOnly)) continue;
            double accessSec = (startUnknownY || sh.dist2d() <= ON_ROAD_DIRECT_SNAP_M)
                    ? 0.0
                    : connectorTimeSec(sh.dist3d());
            double edgeSpd = edgeSpeedMps(se, driving, prefs);
            double edgeCostMul = edgeCostMultiplier(se, driving, prefs, tollEdges, preferWideArterial);

            // Direction 0: leave from proj toward toNode
            double remTo = se.lengthM() * (1.0 - sh.alongRatio());
            double eta0 = accessSec + remTo / edgeSpd;
            double cost0 = accessSec + (remTo / edgeSpd) * edgeCostMul;
            int arm0 = sh.edgeIndex() * 2;
            if (cost0 < bestG.getOrInf(arm0)) {
                bestG.put(arm0, cost0);
                prevArmMap.put(arm0, -1);
                startHitIdxMap.put(arm0, hi);
                NavNode toN = graph.nodeById(se.toNode());
                double h = toN == null ? 0.0 : dist3d(toN.x(), toN.y(), toN.z(), gx, gy, gz) / hMaxSpeed;
                open.add(new ArmState(arm0, se.toNode(), cost0, eta0, cost0 + h));
            }

            // Direction 1: leave from proj toward fromNode
            double remFrom = se.lengthM() * sh.alongRatio();
            double eta1 = accessSec + remFrom / edgeSpd;
            double cost1 = accessSec + (remFrom / edgeSpd) * edgeCostMul;
            int arm1 = sh.edgeIndex() * 2 + 1;
            if (cost1 < bestG.getOrInf(arm1)) {
                bestG.put(arm1, cost1);
                prevArmMap.put(arm1, -1);
                startHitIdxMap.put(arm1, hi);
                NavNode fromN = graph.nodeById(se.fromNode());
                double h = fromN == null ? 0.0 : dist3d(fromN.x(), fromN.y(), fromN.z(), gx, gy, gz) / hMaxSpeed;
                open.add(new ArmState(arm1, se.fromNode(), cost1, eta1, cost1 + h));
            }
        }

        int expansions = 0;
        double bestGoalTotalCost = bestSingleEdgeCost;
        double bestGoalEta = Double.POSITIVE_INFINITY;
        int bestGoalArm = -1;
        GoalAnchor bestGoalAnchor = null;

        while (!open.isEmpty() && expansions < MAX_ASTAR_EXPANSIONS) {
            ArmState cur = open.poll();
            if (cur.f >= bestGoalTotalCost) {
                break;
            }
            if (cur.g > bestG.getOrInf(cur.armId) + 1e-6) {
                continue;
            }
            expansions++;

            // Check goal anchor at cur.nodeId
            GoalAnchor ga = goalAnchors.get(cur.nodeId);
            if (ga != null) {
                double totCost = cur.g + ga.remCostSec;
                if (totCost < bestGoalTotalCost) {
                    bestGoalTotalCost = totCost;
                    bestGoalEta = cur.etaSec + ga.remEtaSec;
                    bestGoalArm = cur.armId;
                    bestGoalAnchor = ga;
                }
            }

            int curEdgeIdx = cur.armId >>> 1;
            boolean curForward = (cur.armId & 1) == 0;
            RoadEdge curEdge = graph.edgeByIndex(curEdgeIdx);
            double[] inDir = arrivalTangent(curEdge, curForward);

            int aStart = graph.adjStart(cur.nodeId);
            int aEnd = graph.adjEnd(cur.nodeId);
            for (int ap = aStart; ap < aEnd; ap++) {
                int nextEdgeIdx = graph.adjEdge(ap);
                // Explicit U-turn ban: never immediately reverse back onto the same edge
                if (nextEdgeIdx == curEdgeIdx) {
                    continue;
                }
                RoadEdge nextEdge = graph.edgeByIndex(nextEdgeIdx);
                if (!isEdgeAllowed(nextEdge, driving, strictStandardOnly)) {
                    continue;
                }
                int nextNodeId = graph.adjToNode(ap);
                boolean nextForward = (nextEdge.fromNode() == cur.nodeId && nextEdge.toNode() == nextNodeId);
                int nextArm = nextEdgeIdx * 2 + (nextForward ? 0 : 1);

                // Smooth turn-angle cost (>= 25 deg) & highway hairpin ban
                double[] outDir = departureTangent(nextEdge, nextForward);
                double turnDeg = angleDeg2d(inDir[0], inDir[1], outDir[0], outDir[1]);
                if (driving && turnDeg >= 155.0 && (curEdge.isHighway() || nextEdge.isHighway())) {
                    continue; // forbid highway hairpin U-turns
                }
                double turnPenaltySec = 0.0;
                if (turnDeg >= TURN_PENALTY_MIN_DEG) {
                    double turnBlocks = driving ? 45.0 : 10.0;
                    double baseSpd = driving ? 14.0 : 4.2;
                    turnPenaltySec = turnBlocks * (turnDeg / 90.0) / baseSpd;
                }

                double spd = edgeSpeedMps(nextEdge, driving, prefs);
                double rawTime = Math.max(0.1, nextEdge.lengthM()) / spd;
                double mul = edgeCostMultiplier(nextEdge, driving, prefs, tollEdges, preferWideArterial);
                double nextG = cur.g + rawTime * mul + turnPenaltySec;

                if (nextG < bestG.getOrInf(nextArm)) {
                    bestG.put(nextArm, nextG);
                    prevArmMap.put(nextArm, cur.armId);
                    NavNode nn = graph.nodeById(nextNodeId);
                    double h = nn == null ? 0.0 : dist3d(nn.x(), nn.y(), nn.z(), gx, gy, gz) / hMaxSpeed;
                    double f = nextG + h;
                    if (f < bestGoalTotalCost) {
                        open.add(new ArmState(nextArm, nextNodeId, nextG, cur.etaSec + rawTime, f));
                    }
                }
            }
        }

        if (bestGoalArm == -1 || bestGoalAnchor == null) {
            return bestSingleEdgePlan;
        }

        // Reconstruct arm chain
        List<Integer> armChain = new ArrayList<>();
        int cursor = bestGoalArm;
        int firstArm = cursor;
        while (cursor != -1) {
            armChain.add(cursor);
            firstArm = cursor;
            cursor = prevArmMap.getOrDefault(cursor, -1);
        }
        Collections.reverse(armChain);

        int shIdx = startHitIdxMap.getOrDefault(firstArm, 0);
        NearestEdgeHit startHit = startHits.get(shIdx);
        NearestEdgeHit goalHit = bestGoalAnchor.hit;

        boolean omitStartChord = startUnknownY
                || Math.abs(startHit.dy()) > MAX_SNAP_DY || startHit.dist2d() > MAX_ROAD_SNAP_M;
        boolean omitGoalChord = goalUnknownY
                || Math.abs(goalHit.dy()) > MAX_SNAP_DY || goalHit.dist2d() > MAX_ROAD_SNAP_M;
        return assembleRoadPlan(graph, armChain, startHit, goalHit, bestGoalAnchor.enterFromToNode,
                bestGoalAnchor.remDistM,
                sx, sy, sz, omitStartChord, gx, gy, gz, omitGoalChord, driving, bestGoalEta);
    }

    private static int collectHitComponents(
            NavGraph graph, List<NearestEdgeHit> hits, boolean driving, boolean strictStandardOnly, Set<Integer> compsOut
    ) {
        int maxCompSz = 0;
        for (NearestEdgeHit h : hits) {
            RoadEdge e = h.edge();
            if (!isEdgeAllowed(e, driving, strictStandardOnly)) continue;
            int u = e.fromNode();
            int v = e.toNode();
            int cu = driving ? graph.driveComponentOf(u) : graph.walkComponentOf(u);
            int cv = driving ? graph.driveComponentOf(v) : graph.walkComponentOf(v);
            if (cu >= 0) compsOut.add(cu);
            if (cv >= 0) compsOut.add(cv);
            int sz = driving
                    ? Math.max(graph.driveComponentSizeOf(u), graph.driveComponentSizeOf(v))
                    : Math.max(graph.walkComponentSizeOf(u), graph.walkComponentSizeOf(v));
            if (sz > maxCompSz) maxCompSz = sz;
        }
        return maxCompSz;
    }

    private static boolean hasComponentIntersection(Set<Integer> a, Set<Integer> b) {
        if (a.isEmpty() || b.isEmpty()) return false;
        for (int c : a) {
            if (b.contains(c)) return true;
        }
        return false;
    }

    private static List<NearestEdgeHit> filterHitsByComponents(
            NavGraph graph, List<NearestEdgeHit> hits, boolean driving, boolean strictStandardOnly, Set<Integer> allowedComps
    ) {
        List<NearestEdgeHit> out = new ArrayList<>(hits.size());
        for (NearestEdgeHit h : hits) {
            RoadEdge e = h.edge();
            if (!isEdgeAllowed(e, driving, strictStandardOnly)) continue;
            int cu = driving ? graph.driveComponentOf(e.fromNode()) : graph.walkComponentOf(e.fromNode());
            int cv = driving ? graph.driveComponentOf(e.toNode()) : graph.walkComponentOf(e.toNode());
            if (allowedComps.contains(cu) || allowedComps.contains(cv)) {
                out.add(h);
            }
        }
        return out;
    }

    private static boolean usesOffroadEdge(NavGraph graph, RoadPlan plan) {
        if (plan == null || plan.edgeIndices == null) return false;
        for (int ei : plan.edgeIndices) {
            RoadEdge e = graph.edgeByIndex(ei);
            if (e != null && e.passability() == Passability.DRIVABLE_OFFROAD) {
                return true;
            }
        }
        return false;
    }

    private static RoadPlan buildSingleEdgeRoadPlan(
            NearestEdgeHit sh, NearestEdgeHit gh,
            double sx, double sy, double sz, boolean startUnknownY,
            double gx, double gy, double gz, boolean goalUnknownY,
            boolean driving, NavPreferences prefs
    ) {
        RoadEdge e = sh.edge();
        boolean forward = gh.alongRatio() >= sh.alongRatio();
        List<double[]> pts = new ArrayList<>();
        List<EdgeSpan> spans = new ArrayList<>();

        // P0.2: 0m start chord when already on a usable road (<= 8m) or unknown-Y map click
        if (!startUnknownY && sh.dist2d() > ON_ROAD_DIRECT_SNAP_M) {
            pts.add(new double[]{sx, sy, sz});
        }
        int startIdx = pts.size();
        appendSlicedEdgePolyline(pts, e, sh.alongRatio(), gh.alongRatio(), forward);
        if (!goalUnknownY && gh.dist2d() > ON_ROAD_DIRECT_SNAP_M) {
            appendPointIfDistinct(pts, gx, gy, gz);
        }
        if (pts.size() == 1) {
            // Both start and goal projected onto the exact same road endpoint (e.g. drop-off curb)
            double[] p0 = pts.get(0);
            if (dist3d(sx, sy, sz, p0[0], p0[1], p0[2]) > 0.25) {
                pts.add(0, new double[]{sx, sy, sz});
            } else if (!goalUnknownY && dist3d(gx, gy, gz, p0[0], p0[1], p0[2]) > 0.25) {
                pts.add(new double[]{gx, gy, gz});
            } else {
                pts.add(new double[]{p0[0] + 0.1, p0[1], p0[2]});
            }
        }
        if (pts.size() > startIdx) {
            spans.add(new EdgeSpan(e, startIdx, pts.size() - 1));
        }

        double dist = computePolylineLength(pts);
        double spd = edgeSpeedMps(e, driving, prefs);
        double eta = Math.max(1.0, dist / spd);
        return new RoadPlan(pts, List.of(sh.edgeIndex()), spans, dist, eta);
    }

    private static RoadPlan assembleRoadPlan(
            NavGraph graph,
            List<Integer> armChain,
            NearestEdgeHit startHit,
            NearestEdgeHit goalHit,
            boolean goalFromToNode,
            double goalRemDistM,
            double sx, double sy, double sz, boolean startUnknownY,
            double gx, double gy, double gz, boolean goalUnknownY,
            boolean driving,
            double etaSec
    ) {
        List<double[]> pts = new ArrayList<>(armChain.size() * 4 + 8);
        List<Integer> edgeIndices = new ArrayList<>(armChain.size() + 1);
        List<EdgeSpan> spans = new ArrayList<>(armChain.size() + 1);

        // P0.2: 0m start chord when already on a usable road (<= 8m) or unknown-Y click
        if (!startUnknownY && startHit.dist2d() > ON_ROAD_DIRECT_SNAP_M) {
            pts.add(new double[]{sx, sy, sz});
        }

        for (int i = 0; i < armChain.size(); i++) {
            int arm = armChain.get(i);
            int ei = arm >>> 1;
            boolean forward = (arm & 1) == 0;
            RoadEdge e = graph.edgeByIndex(ei);
            edgeIndices.add(ei);
            int spanStart = pts.size();
            if (i == 0) {
                appendSlicedEdgePolyline(pts, e, startHit.alongRatio(), forward ? 1.0 : 0.0, forward);
            } else {
                appendFullEdgePolyline(pts, e, forward);
            }
            if (pts.size() > spanStart) {
                spans.add(new EdgeSpan(e, spanStart, pts.size() - 1));
            }
        }

        // Final partial traversal onto goalHit's edge (if not already last edge AND non-zero length)
        RoadEdge ge = goalHit.edge();
        int lastEi = armChain.get(armChain.size() - 1) >>> 1;
        if (goalHit.edgeIndex() != lastEi && goalRemDistM > 0.05) {
            edgeIndices.add(goalHit.edgeIndex());
            int spanStart = pts.size();
            if (goalFromToNode) {
                appendSlicedEdgePolyline(pts, ge, 1.0, goalHit.alongRatio(), false);
            } else {
                appendSlicedEdgePolyline(pts, ge, 0.0, goalHit.alongRatio(), true);
            }
            if (pts.size() > spanStart) {
                spans.add(new EdgeSpan(ge, spanStart, pts.size() - 1));
            }
        }

        // P0.2: 0m end chord when goal is on road (<= 8m) or unknown-Y click
        if (!goalUnknownY && goalHit.dist2d() > ON_ROAD_DIRECT_SNAP_M) {
            appendPointIfDistinct(pts, gx, gy, gz);
        }

        double totalDist = computePolylineLength(pts);
        return new RoadPlan(pts, edgeIndices, spans, totalDist, Math.max(1.0, etaSec));
    }

    private static NavRoute roadPlanToRoute(NavGraph graph, String labelZh, RoadPlan plan, boolean driving, String destName) {
        List<TurnInstruction> turns = generateTurnInstructions(graph, plan.polylineXyz, plan.spans, destName, driving);
        String mainRoad = primaryRoadName(plan.spans);
        NavLeg.LegKind kind = driving ? NavLeg.LegKind.DRIVE : NavLeg.LegKind.WALK;
        int color = driving ? DRIVE_COLOR_RGB : WALK_COLOR_RGB;
        String title = (driving ? "驾车前往 " : "步行前往 ") + destName;
        String detail = mainRoad.isEmpty()
                ? (driving ? "沿地面道路行驶" : "沿步行通道前往")
                : ("经 " + mainRoad);

        NavLeg leg = new NavLeg(
                kind, null, 0L, 0L, 0L,
                title, detail, color,
                plan.distanceM, plan.durationSec, 0,
                null, null, List.of(),
                plan.polylineXyz, turns
        );

        String summary = formatSummary(plan.distanceM, plan.durationSec,
                mainRoad.isEmpty() ? (driving ? "地面驾车" : "全程步行") : ("经 " + mainRoad));
        return buildRoute(labelZh, summary, 0, List.of(leg));
    }

    private static List<TurnInstruction> generateTurnInstructions(
            NavGraph graph,
            List<double[]> pts,
            List<EdgeSpan> spans,
            String destName,
            boolean driving
    ) {
        if (pts.size() < 2) {
            return List.of();
        }
        List<TurnInstruction> out = new ArrayList<>();
        double[] cumDist = new double[pts.size()];
        for (int i = 1; i < pts.size(); i++) {
            double[] a = pts.get(i - 1);
            double[] b = pts.get(i);
            cumDist[i] = cumDist[i - 1] + dist3d(a[0], a[1], a[2], b[0], b[1], b[2]);
        }

        // Pre-resolve effective road names per span, bridging short unnamed connectors (<= 45m)
        // sandwiched between two segments of the same named road.
        String[] effectiveSpanNames = resolveBridgedSpanNames(spans);

        // Initial start instruction
        double[] p0 = pts.get(0);
        double[] p1 = pts.get(Math.min(pts.size() - 1, 2));
        float startYaw = computeYawDeg(p1[0] - p0[0], p1[2] - p0[2]);
        String startRoad = bridgedNameAtPoint(spans, effectiveSpanNames, 0);
        if (startRoad.isEmpty() && effectiveSpanNames.length > 0) {
            for (String nm : effectiveSpanNames) {
                if (!nm.isEmpty()) {
                    startRoad = nm;
                    break;
                }
            }
        }
        out.add(new TurnInstruction(
                0, p0[0], p0[1], p0[2], TurnAction.STRAIGHT,
                startRoad.isEmpty() ? (driving ? "前方道路" : "步行道") : startRoad,
                driving ? "出发沿当前道路行驶" : "出发沿步道前行",
                0.0, startYaw
        ));

        double lastEmitDist = 0.0;
        String lastRoadName = startRoad;
        String lastRoadKey = NavTurnSimplifier.canonicalRoadKey(startRoad);
        LayerKind lastLayer = edgeLayerAtPoint(spans, 0);

        // Scan polyline vertices with a ~14m lookback/lookahead window to filter block staircases
        for (int i = 1; i < pts.size() - 1; i++) {
            double hereDist = cumDist[i];
            if (hereDist - lastEmitDist < 18.0) {
                continue;
            }
            int prevIdx = walkBackIndex(cumDist, i, 14.0);
            int nextIdx = walkForwardIndex(cumDist, i, 14.0);
            double[] a = pts.get(prevIdx);
            double[] h = pts.get(i);
            double[] b = pts.get(nextIdx);

            double inX = h[0] - a[0];
            double inZ = h[2] - a[2];
            double outX = b[0] - h[0];
            double outZ = b[2] - h[2];
            if (Math.hypot(inX, inZ) < 3.0 || Math.hypot(outX, outZ) < 3.0) {
                continue;
            }

            double signedDeg = signedTurnDegMc(inX, inZ, outX, outZ);
            double absDeg = Math.abs(signedDeg);
            String curRoad = bridgedNameAtPoint(spans, effectiveSpanNames, nextIdx);
            String curKey = NavTurnSimplifier.canonicalRoadKey(curRoad);
            LayerKind curLayer = edgeLayerAtPoint(spans, nextIdx);
            boolean sameNamedRoad = !lastRoadKey.isEmpty() && lastRoadKey.equals(curKey);
            boolean roadChanged = !curKey.isEmpty() && !curKey.equals(lastRoadKey);

            TurnAction action = null;
            if (sameNamedRoad) {
                // Staying on the SAME road: only emit at a genuine sharp >= 60 deg fork junction
                if (absDeg >= NavTurnSimplifier.SAME_ROAD_FORK_MIN_DEG) {
                    action = classifyTurn(signedDeg);
                }
            } else if (roadChanged) {
                if (absDeg >= 22.0) {
                    action = classifyTurn(signedDeg);
                } else if (curLayer == LayerKind.TUNNEL && lastLayer != LayerKind.TUNNEL) {
                    action = TurnAction.TUNNEL_DOWN;
                } else if (curLayer == LayerKind.ELEVATED && lastLayer != LayerKind.ELEVATED && (b[1] - a[1]) >= 3.0) {
                    action = TurnAction.RAMP_UP;
                } else if (absDeg >= 15.0) {
                    action = signedDeg < 0 ? TurnAction.SLIGHT_LEFT : TurnAction.SLIGHT_RIGHT;
                }
            } else {
                // Unnamed stretch: only emit on genuine sharp turns >= 60 deg or major portal transitions
                if (absDeg >= NavTurnSimplifier.SAME_ROAD_FORK_MIN_DEG) {
                    action = classifyTurn(signedDeg);
                } else if (curLayer == LayerKind.TUNNEL && lastLayer != LayerKind.TUNNEL && lastRoadKey.isEmpty()) {
                    action = TurnAction.TUNNEL_DOWN;
                } else if (curLayer == LayerKind.ELEVATED && lastLayer != LayerKind.ELEVATED
                        && (b[1] - a[1]) >= 3.0 && lastRoadKey.isEmpty()) {
                    action = TurnAction.RAMP_UP;
                }
            }

            if (action != null) {
                String targetRoad = curRoad.isEmpty() ? lastRoadName : curRoad;
                if (targetRoad.isEmpty()) targetRoad = driving ? "前方道路" : "前方步道";
                String hint = sameNamedRoad
                        ? ("继续沿 " + targetRoad + (driving ? "行驶" : "前行"))
                        : ("进入 " + targetRoad);
                float outYaw = computeYawDeg(outX, outZ);
                out.add(new TurnInstruction(i, h[0], h[1], h[2], action, targetRoad, hint, hereDist, outYaw));
                lastEmitDist = hereDist;
                if (!curKey.isEmpty()) {
                    lastRoadName = curRoad;
                    lastRoadKey = curKey;
                }
                lastLayer = curLayer;
            }
        }

        // Arrival instruction
        int last = pts.size() - 1;
        double[] pend = pts.get(last);
        double[] pprev = pts.get(Math.max(0, last - 1));
        float endYaw = computeYawDeg(pend[0] - pprev[0], pend[2] - pprev[2]);
        out.add(new TurnInstruction(
                last, pend[0], pend[1], pend[2], TurnAction.ARRIVE,
                destName, "到达目的地", cumDist[last], endYaw
        ));
        return NavTurnSimplifier.simplifyInstructions(out, pts, graph, driving);
    }

    private static String[] resolveBridgedSpanNames(List<EdgeSpan> spans) {
        if (spans == null || spans.isEmpty()) {
            return new String[0];
        }
        int n = spans.size();
        String[] names = new String[n];
        String[] keys = new String[n];
        for (int i = 0; i < n; i++) {
            String nm = spans.get(i).edge.bilingualName();
            String k = NavTurnSimplifier.canonicalRoadKey(nm);
            names[i] = k.isEmpty() ? "" : nm;
            keys[i] = k;
        }
        // Bridge runs of unnamed spans totaling <= 45m between segments of the same named road
        int i = 0;
        while (i < n) {
            if (!keys[i].isEmpty()) {
                i++;
                continue;
            }
            int runStart = i;
            double runLen = 0.0;
            while (i < n && keys[i].isEmpty()) {
                runLen += spans.get(i).edge.lengthM();
                i++;
            }
            int runEnd = i;
            if (runStart > 0 && runEnd < n && runLen <= NavTurnSimplifier.UNNAMED_STITCH_MAX_M
                    && !keys[runStart - 1].isEmpty() && keys[runStart - 1].equals(keys[runEnd])) {
                for (int j = runStart; j < runEnd; j++) {
                    names[j] = names[runStart - 1];
                    keys[j] = keys[runStart - 1];
                }
            }
        }
        return names;
    }

    private static String bridgedNameAtPoint(List<EdgeSpan> spans, String[] effectiveNames, int ptIdx) {
        for (int i = 0; i < spans.size(); i++) {
            EdgeSpan sp = spans.get(i);
            if (ptIdx >= sp.startPt && ptIdx <= sp.endPt) {
                return i < effectiveNames.length ? effectiveNames[i] : sp.edge.bilingualName();
            }
        }
        return "";
    }

    // =========================================================================
    // True Multi-Modal Transit Planner (Drive/Walk + Multi-Leg MTR/Bus/HSR/Air/Boat + Walk)
    // =========================================================================

    private static TransitContext prepareTransitContext(
            NavGraph graph,
            double sx, double sy, double sz, boolean startUnknownY,
            double gx, double gy, double gz, boolean goalUnknownY,
            boolean goalIsStationExit,
            NavPreferences prefs,
            boolean leastWalking
    ) {
        // 1. Collect operational & preference-allowed transit routes
        List<TransitRoute> allowedRoutes = new ArrayList<>();
        Set<Long> servedStations = new HashSet<>();
        Map<Long, List<RouteStopRef>> stationBoardRefs = new HashMap<>();

        for (TransitRoute rt : graph.transitRoutes()) {
            if (!rt.isOperational()) continue;
            if (!prefs.allowsMode(rt.mode())) continue;
            int rIdx = allowedRoutes.size();
            allowedRoutes.add(rt);
            List<TransitStop> stops = rt.stops();
            for (int si = 0; si < stops.size(); si++) {
                long stId = stops.get(si).stationId();
                servedStations.add(stId);
                if (si < stops.size() - 1) {
                    stationBoardRefs.computeIfAbsent(stId, k -> new ArrayList<>()).add(new RouteStopRef(rIdx, si));
                }
            }
        }
        if (allowedRoutes.isEmpty()) {
            return null;
        }

        // 2. Find candidate origin StationExits near S (up to 16 distinct served stations)
        List<AccessEntry> originAccess = findOriginExits(graph, sx, sy, sz, startUnknownY,
                gx, gy, gz, servedStations, prefs, leastWalking);
        if (originAccess.isEmpty()) {
            return null;
        }

        // 3. Find candidate destination StationExits near G (up to 16 distinct served stations)
        List<EgressEntry> destEgress = findDestinationExits(graph, gx, gy, gz, goalUnknownY,
                sx, sy, sz, servedStations, leastWalking);
        if (destEgress.isEmpty()) {
            return null;
        }

        // 4. Compute station representative positions for inter-station walking transfers
        Map<Long, double[]> stationCoords = new HashMap<>(servedStations.size() * 2);
        for (TransitRoute rt : allowedRoutes) {
            for (TransitStop st : rt.stops()) {
                stationCoords.putIfAbsent(st.stationId(), new double[]{st.x(), st.y(), st.z()});
            }
        }
        for (StationExit ex : graph.exits()) {
            if (servedStations.contains(ex.stationId())) {
                stationCoords.put(ex.stationId(), new double[]{ex.x(), ex.y(), ex.z()});
            }
        }

        // Build nearby inter-station walk transfers (<= 380m 2D)
        Map<Long, List<StationWalkTransfer>> walkTransfers = buildInterStationTransfers(stationCoords, leastWalking);

        return new TransitContext(
                sx, sy, sz, startUnknownY, gx, gy, gz, goalUnknownY, goalIsStationExit, leastWalking,
                allowedRoutes, stationBoardRefs, walkTransfers, originAccess, destEgress
        );
    }

    private static List<AccessEntry> findOriginExits(
            NavGraph graph,
            double sx, double sy, double sz, boolean startUnknownY,
            double gx, double gy, double gz,
            Set<Long> servedStations,
            NavPreferences prefs,
            boolean leastWalking
    ) {
        List<StationExit> raw = graph.findExitsNear(sx, sy, sz, 1500.0);
        if (countDistinctServed(raw, servedStations) < 6) {
            raw = graph.findExitsNear(sx, sy, sz, 4500.0);
        }
        double directSG = Math.hypot(gx - sx, gz - sz);

        // Pick closest same-level / road-connected exit per served station (avoiding buried/elevated platform traps!)
        Map<Long, StationExit> bestByStation = new HashMap<>();
        Map<Long, Double> bestScoreByStation = new HashMap<>();
        // Also detect if start is right at a real station exit (<= 25m, |dy| <= 4) of a co-located hub (e.g. 树园 HSR -> 树园都会 Metro)
        StationExit immediateHubExit = null;
        for (StationExit ex : raw) {
            if (!startUnknownY) {
                double h = Math.hypot(ex.x() - sx, ex.z() - sz);
                double dy = Math.abs(ex.y() - sy);
                if (h <= 25.0 && dy <= MAX_SNAP_DY && (immediateHubExit == null
                        || h < Math.hypot(immediateHubExit.x() - sx, immediateHubExit.z() - sz))) {
                    immediateHubExit = ex;
                }
            }
            if (!servedStations.contains(ex.stationId())) continue;
            double sc = scoreExitProximity(sx, sy, sz, startUnknownY, ex);
            Double prev = bestScoreByStation.get(ex.stationId());
            if (prev == null || sc < prev) {
                bestScoreByStation.put(ex.stationId(), sc);
                bestByStation.put(ex.stationId(), ex);
            }
        }
        // If standing right at a co-located hub entrance (e.g. 树园 A1), allow entering co-located served station (树园都会)
        if (immediateHubExit != null && !servedStations.contains(immediateHubExit.stationId())) {
            Map<Long, Double> bestHubH = new HashMap<>();
            for (StationExit ex : raw) {
                if (!servedStations.contains(ex.stationId())) continue;
                if (isCoLocatedStationComplex(immediateHubExit, ex)) {
                    double h = Math.hypot(ex.x() - immediateHubExit.x(), ex.z() - immediateHubExit.z());
                    if (h < bestHubH.getOrDefault(ex.stationId(), Double.POSITIVE_INFINITY)) {
                        bestHubH.put(ex.stationId(), h);
                        bestByStation.put(ex.stationId(), ex);
                        bestScoreByStation.put(ex.stationId(), 5.0);
                    }
                }
            }
        }

        List<StationExit> candidates = new ArrayList<>(bestByStation.values());
        candidates.sort(Comparator.comparingDouble(ex -> {
            double dAcc = Math.hypot(ex.x() - sx, ex.z() - sz);
            if (leastWalking) {
                return dAcc + (startUnknownY ? 0.0 : Math.abs(ex.y() - sy) * 3.0);
            }
            double dRem = Math.hypot(gx - ex.x(), gz - ex.z());
            double progress = Math.max(-200.0, directSG - dRem);
            return dAcc - 0.22 * progress;
        }));

        // Precompute drivable connected components reachable from start S so we never seed
        // an unreachable distant station across a mountain/river without a connecting road!
        // Always allow offroad edges when computing startDriveComps so players starting on an
        // offroad-tagged street can still drive to transit hubs.
        Set<Integer> startDriveComps = new HashSet<>();
        if (!leastWalking) {
            for (NearestEdgeHit h : graph.findNearbyEdgesStrict(
                    sx, sy, sz, TravelProfile.DRIVE_ONLY, MAX_ROAD_SNAP_M, MAX_SNAP_DY, 6, startUnknownY, true)) {
                int c1 = graph.driveComponentOf(h.edge().fromNode());
                int c2 = graph.driveComponentOf(h.edge().toNode());
                if (c1 >= 0) startDriveComps.add(c1);
                if (c2 >= 0) startDriveComps.add(c2);
            }
        }

        List<AccessEntry> out = new ArrayList<>();
        int maxTry = Math.min(candidates.size(), 24);
        for (int i = 0; i < maxTry; i++) {
            StationExit ex = candidates.get(i);
            double straight = dist3d(sx, sy, sz, ex.x(), ex.y(), ex.z());
            double horiz = Math.hypot(ex.x() - sx, ex.z() - sz);
            double dy = startUnknownY ? 0.0 : Math.abs(ex.y() - sy);
            boolean useWalk = leastWalking || straight < SHORT_WALK_THRESHOLD_M;
            double accessCostSec;
            double gateSec = fareControlEntrySec(ex.fareControl());
            if (leastWalking) {
                // P1.3: Strong walking-distance penalty (walk_dist * 8)
                accessCostSec = straight * LEAST_WALK_PENALTY_PER_M + (straight / 4.2) + gateSec;
            } else if (horiz < 15.0 && dy <= STATION_COMPLEX_DY) {
                accessCostSec = Math.max(2.0, straight / 4.2) + gateSec;
            } else if (useWalk) {
                accessCostSec = (straight * 1.18) / 4.3 + gateSec;
            } else {
                boolean drvReachable = isExitDriveReachable(graph, ex, startDriveComps);
                if (!drvReachable && straight > 400.0) {
                    continue;
                }
                if (drvReachable) {
                    accessCostSec = (straight * 1.25) / 14.0 + 18.0 + gateSec; // +18s parking/dismount
                } else {
                    useWalk = true;
                    accessCostSec = (straight * 1.22) / 4.2 + gateSec;
                }
            }
            out.add(new AccessEntry(ex, useWalk, accessCostSec, straight));
            if (out.size() >= 16) {
                break;
            }
        }
        return out;
    }

    private static double scoreExitProximity(double px, double py, double pz, boolean unknownY, StationExit ex) {
        double h = Math.hypot(ex.x() - px, ex.z() - pz);
        if (unknownY) {
            return h + (ex.snapDistM() <= MAX_ROAD_SNAP_M ? 0.0 : 25.0);
        }
        double dy = Math.abs(ex.y() - py);
        // Strongly prefer exits on the same elevation level (|dy| <= 4) over buried/elevated platforms
        double yPen = (dy <= MAX_SNAP_DY) ? (dy * 0.5)
                : ((h <= STATION_COMPLEX_HORIZ_M && dy <= STATION_COMPLEX_DY) ? (dy * 1.0) : (dy * 14.0));
        double snapPen = ex.snapDistM() <= MAX_ROAD_SNAP_M ? 0.0 : 30.0;
        return h + yPen + snapPen;
    }

    private static boolean isExitDriveReachable(NavGraph graph, StationExit ex, Set<Integer> startComps) {
        if (startComps.isEmpty()) return false;
        int sn = ex.snappedNodeId();
        if (sn >= 0 && startComps.contains(graph.driveComponentOf(sn))) {
            return true;
        }
        for (NearestEdgeHit h : graph.findNearbyEdgesStrict(
                ex.x(), ex.y(), ex.z(), TravelProfile.DRIVE_ONLY, MAX_ROAD_SNAP_M, MAX_SNAP_DY, 4, false, true)) {
            if (startComps.contains(graph.driveComponentOf(h.edge().fromNode()))
                    || startComps.contains(graph.driveComponentOf(h.edge().toNode()))) {
                return true;
            }
        }
        return false;
    }

    private static List<EgressEntry> findDestinationExits(
            NavGraph graph,
            double gx, double gy, double gz, boolean goalUnknownY,
            double sx, double sy, double sz,
            Set<Long> servedStations,
            boolean leastWalking
    ) {
        List<StationExit> raw = graph.findExitsNear(gx, gy, gz, 1500.0);
        if (countDistinctServed(raw, servedStations) < 6) {
            raw = graph.findExitsNear(gx, gy, gz, 4500.0);
        }

        Map<Long, StationExit> bestByStation = new HashMap<>();
        Map<Long, Double> bestScoreByStation = new HashMap<>();
        for (StationExit ex : raw) {
            if (!servedStations.contains(ex.stationId())) continue;
            double sc = scoreExitProximity(gx, gy, gz, goalUnknownY, ex);
            Double prev = bestScoreByStation.get(ex.stationId());
            if (prev == null || sc < prev) {
                bestScoreByStation.put(ex.stationId(), sc);
                bestByStation.put(ex.stationId(), ex);
            }
        }

        List<StationExit> candidates = new ArrayList<>(bestByStation.values());
        candidates.sort(Comparator.comparingDouble(ex -> bestScoreByStation.getOrDefault(ex.stationId(), Double.POSITIVE_INFINITY)));

        List<EgressEntry> out = new ArrayList<>();
        int maxTry = Math.min(candidates.size(), 18);
        for (int i = 0; i < maxTry; i++) {
            StationExit ex = candidates.get(i);
            double straight = dist3d(gx, gy, gz, ex.x(), ex.y(), ex.z());
            double gateSec = fareControlExitSec(ex.fareControl());
            double walkCostSec = leastWalking
                    ? (straight * LEAST_WALK_PENALTY_PER_M + (straight / 4.2) + gateSec)
                    : ((straight * 1.18) / 4.3 + gateSec);
            out.add(new EgressEntry(ex, walkCostSec, straight));
        }
        return out;
    }

    private static Map<Long, List<StationWalkTransfer>> buildInterStationTransfers(
            Map<Long, double[]> stationCoords, boolean leastWalking
    ) {
        // Spatial bucket 400m
        Map<Long, List<Long>> buckets = new HashMap<>();
        for (Map.Entry<Long, double[]> en : stationCoords.entrySet()) {
            double[] p = en.getValue();
            long key = (((long) (int) Math.floor(p[0] / 400.0)) << 32)
                    | (((int) Math.floor(p[2] / 400.0)) & 0xFFFFFFFFL);
            buckets.computeIfAbsent(key, k -> new ArrayList<>()).add(en.getKey());
        }

        Map<Long, List<StationWalkTransfer>> out = new HashMap<>();
        double maxSq = MAX_TRANSIT_TRANSFER_WALK_M * MAX_TRANSIT_TRANSFER_WALK_M;
        for (Map.Entry<Long, double[]> en : stationCoords.entrySet()) {
            long idA = en.getKey();
            double[] pA = en.getValue();
            int cx = (int) Math.floor(pA[0] / 400.0);
            int cz = (int) Math.floor(pA[2] / 400.0);
            List<StationWalkTransfer> near = null;
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    long key = (((long) (cx + dx)) << 32) | ((cz + dz) & 0xFFFFFFFFL);
                    List<Long> b = buckets.get(key);
                    if (b == null) continue;
                    for (long idB : b) {
                        if (idB == idA) continue;
                        double[] pB = stationCoords.get(idB);
                        double d2Sq = (pA[0] - pB[0]) * (pA[0] - pB[0]) + (pA[2] - pB[2]) * (pA[2] - pB[2]);
                        if (d2Sq <= maxSq) {
                            double dist = Math.sqrt(d2Sq);
                            if (near == null) near = new ArrayList<>();
                            double cost = leastWalking
                                    ? (dist * LEAST_WALK_PENALTY_PER_M + dist / 4.2 + LEAST_WALK_TRANSFER_PENALTY_SEC)
                                    : (dist / 4.2 + 50.0);
                            near.add(new StationWalkTransfer(idB, dist, cost));
                        }
                    }
                }
            }
            if (near != null) {
                near.sort(Comparator.comparingDouble(t -> t.distM));
                if (near.size() > 6) {
                    near = near.subList(0, 6);
                }
                out.put(idA, near);
            }
        }
        return out;
    }

    private record StationTransferKey(long fromStationId, long toStationId) {}

    private static TransitPlan runTransitDijkstra(
            TransitContext ctx,
            double transferPenaltySec,
            Set<Long> penalizedRouteIds,
            double routePenaltyFactor,
            Set<Long> blockedOriginStations,
            Set<Long> blockedDestStations,
            Set<StationTransferKey> blockedTransfers
    ) {
        Map<Long, EgressEntry> egressMap = new HashMap<>();
        for (EgressEntry ee : ctx.destEgress) {
            if (blockedDestStations.contains(ee.exit.stationId())) continue;
            egressMap.put(ee.exit.stationId(), ee);
        }
        if (egressMap.isEmpty()) {
            return null;
        }

        // Dual-state Dijkstra on stationId:
        // stateKey = stationId + boarded flag (0 = at origin ready to board, 1 = has ridden >=1 transit leg)
        Map<StationStateKey, Double> bestCost = new HashMap<>(512);
        Map<StationStateKey, TransitLabel> bestLabel = new HashMap<>(512);
        PriorityQueue<TransitLabel> pq = new PriorityQueue<>(256, Comparator.comparingDouble(l -> l.costSec));

        for (AccessEntry ae : ctx.originAccess) {
            if (blockedOriginStations.contains(ae.exit.stationId())) continue;
            StationStateKey key = new StationStateKey(ae.exit.stationId(), false);
            if (ae.accessSec < bestCost.getOrDefault(key, Double.POSITIVE_INFINITY)) {
                TransitLabel lbl = new TransitLabel(
                        ae.exit.stationId(), false, ae.accessSec, ae.accessSec, 0,
                        null, -1, -1, -1, ae, null
                );
                bestCost.put(key, ae.accessSec);
                bestLabel.put(key, lbl);
                pq.add(lbl);
            }
        }

        double bestGoalCost = Double.POSITIVE_INFINITY;
        TransitLabel bestGoalLabel = null;
        EgressEntry bestGoalEgress = null;

        while (!pq.isEmpty()) {
            TransitLabel cur = pq.poll();
            if (cur.costSec >= bestGoalCost) {
                break;
            }
            StationStateKey curKey = new StationStateKey(cur.stationId, cur.boarded);
            if (cur.costSec > bestCost.getOrDefault(curKey, Double.POSITIVE_INFINITY) + 1e-6) {
                continue;
            }

            // Can only terminate after riding at least 1 transit leg (boarded == true)
            if (cur.boarded) {
                EgressEntry ee = egressMap.get(cur.stationId);
                if (ee != null) {
                    double totCost = cur.costSec + ee.egressSec;
                    if (totCost < bestGoalCost) {
                        bestGoalCost = totCost;
                        bestGoalLabel = cur;
                        bestGoalEgress = ee;
                    }
                }
            }

            // Limit to <= 3 transfers (4 transit legs max)
            if (cur.transfers >= 4) {
                continue;
            }

            // Expand boarding any allowed route stopping at cur.stationId
            List<RouteStopRef> refs = ctx.stationBoardRefs.get(cur.stationId);
            if (refs != null) {
                for (RouteStopRef ref : refs) {
                    TransitRoute rt = ctx.allowedRoutes.get(ref.routeIdx);
                    // Avoid immediately re-boarding the exact same route
                    if (cur.routeIdx == ref.routeIdx) {
                        continue;
                    }
                    // P0.3: Remove artificial 240s/420s transit wait cap — use truthful data-driven half-headway!
                    double waitSec = Math.max(15.0, rt.headwaySec() * 0.5);
                    double searchWaitSec = waitSec;
                    double modeOverhead = (rt.mode() == TransitMode.AIRPLANE) ? 55.0 : 0.0;
                    double transCost = cur.boarded ? (40.0 + transferPenaltySec) : 0.0;
                    double transEta = cur.boarded ? 40.0 : 0.0;
                    double penMul = penalizedRouteIds.contains(rt.routeId()) ? routePenaltyFactor : 1.0;

                    List<TransitStop> stops = rt.stops();
                    double rideEta = 0.0;
                    double cruise = Math.max(5.0, rt.cruiseSpeedMps());

                    for (int toIdx = ref.stopIdx + 1; toIdx < stops.size(); toIdx++) {
                        TransitStop sPrev = stops.get(toIdx - 1);
                        TransitStop sNext = stops.get(toIdx);
                        double hopDist = dist3d(sPrev.x(), sPrev.y(), sPrev.z(), sNext.x(), sNext.y(), sNext.z());
                        double dwell = (toIdx - 1 == ref.stopIdx) ? 0.0 : Math.max(5.0, sPrev.dwellSec());
                        rideEta += hopDist / cruise + dwell + 5.0;

                        if (sNext.stationId() == cur.stationId) {
                            continue;
                        }

                        double nextEta = cur.etaSec + transEta + waitSec + modeOverhead + rideEta;
                        double nextCost = cur.costSec + transCost
                                + (searchWaitSec + modeOverhead + rideEta) * penMul;
                        if (nextCost >= bestGoalCost) {
                            continue;
                        }

                        StationStateKey nk = new StationStateKey(sNext.stationId(), true);
                        if (nextCost < bestCost.getOrDefault(nk, Double.POSITIVE_INFINITY)) {
                            int nextTransfers = cur.boarded ? cur.transfers + 1 : 0;
                            TransitLabel nl = new TransitLabel(
                                    sNext.stationId(), true, nextCost, nextEta, nextTransfers,
                                    cur, ref.routeIdx, ref.stopIdx, toIdx, cur.originAccess, null
                            );
                            bestCost.put(nk, nextCost);
                            bestLabel.put(nk, nl);
                            pq.add(nl);
                        }
                    }
                }
            }

            // Expand out-of-station walking transfers to nearby stations (only if we didn't just walk)
            if (cur.walkTransfer == null) {
                List<StationWalkTransfer> wts = ctx.walkTransfers.get(cur.stationId);
                if (wts != null) {
                    for (StationWalkTransfer wt : wts) {
                        if (blockedTransfers.contains(new StationTransferKey(cur.stationId, wt.toStationId))) {
                            continue;
                        }
                        double nextCost = cur.costSec + wt.walkSec + (cur.boarded ? transferPenaltySec * 0.5 : 0.0);
                        if (nextCost >= bestGoalCost) continue;
                        StationStateKey nk = new StationStateKey(wt.toStationId, cur.boarded);
                        if (nextCost < bestCost.getOrDefault(nk, Double.POSITIVE_INFINITY)) {
                            TransitLabel nl = new TransitLabel(
                                    wt.toStationId, cur.boarded, nextCost, cur.etaSec + wt.walkSec, cur.transfers,
                                    cur, -1, -1, -1, cur.originAccess, wt
                            );
                            bestCost.put(nk, nextCost);
                            bestLabel.put(nk, nl);
                            pq.add(nl);
                        }
                    }
                }
            }
        }

        if (bestGoalLabel == null || bestGoalEgress == null) {
            return null;
        }

        // Unwind transit steps
        List<TransitLabel> chain = new ArrayList<>();
        Set<Long> usedRouteIds = new HashSet<>();
        TransitLabel c = bestGoalLabel;
        while (c != null) {
            if (c.routeIdx >= 0) {
                usedRouteIds.add(ctx.allowedRoutes.get(c.routeIdx).routeId());
            }
            chain.add(c);
            c = c.prev;
        }
        Collections.reverse(chain);

        return new TransitPlan(
                bestGoalLabel.originAccess,
                bestGoalEgress,
                chain,
                usedRouteIds,
                bestGoalLabel.transfers,
                bestGoalLabel.etaSec + bestGoalEgress.egressSec
        );
    }

    private record MaterializeOutcome(
            NavRoute route, long failedOriginStation, long failedDestStation,
            long failedTransferFrom, long failedTransferTo
    ) {
        MaterializeOutcome(NavRoute route, long failedOriginStation, long failedDestStation) {
            this(route, failedOriginStation, failedDestStation, 0L, 0L);
        }
    }

    private static MaterializeOutcome materializeTransitRouteDetailed(
            NavGraph graph,
            TransitContext ctx,
            TransitPlan tp,
            String labelZh,
            String destName,
            NavPreferences prefs
    ) {
        List<NavLeg> legs = new ArrayList<>();
        StationExit entryExit = tp.originAccess.exit;
        StationExit alightExit = tp.destEgress.exit;

        // 1. Access leg: Start -> entryExit (try primary exit, then other exits of same station if needed!)
        List<StationExit> originCandidates = orderedStationExits(graph, entryExit, ctx.sx, ctx.sy, ctx.sz, ctx.startUnknownY);
        NavLeg accLeg = null;
        boolean accTooClose = false;
        StationExit chosenEntry = entryExit;
        for (StationExit candEx : originCandidates) {
            double accHoriz = Math.hypot(candEx.x() - ctx.sx, candEx.z() - ctx.sz);
            double accDy = ctx.startUnknownY ? 0.0 : Math.abs(candEx.y() - ctx.sy);
            if (accHoriz < 8.0 && accDy <= STATION_COMPLEX_DY) {
                chosenEntry = candEx;
                accTooClose = true;
                break;
            }
            boolean driveAccess = !ctx.leastWalking && !tp.originAccess.walkAccess && accHoriz >= SHORT_WALK_THRESHOLD_M;
            RoadPlan accRoad = null;
            if (driveAccess) {
                accRoad = planRoadAStar(graph, ctx.sx, ctx.sy, ctx.sz, ctx.startUnknownY,
                        candEx.x(), candEx.y(), candEx.z(), false, true, true, prefs, null, false, false);
            }
            if (accRoad == null) {
                driveAccess = false;
                accRoad = planRoadAStar(graph, ctx.sx, ctx.sy, ctx.sz, ctx.startUnknownY,
                        candEx.x(), candEx.y(), candEx.z(), false, true, false, prefs, null, false, false);
            }
            if (accRoad != null) {
                chosenEntry = candEx;
                List<TurnInstruction> accTurns = generateTurnInstructions(graph, accRoad.polylineXyz, accRoad.spans, candEx.displayLabelZh(), driveAccess);
                String rn = primaryRoadName(accRoad.spans);
                String accDetail = rn.isEmpty() ? ("前往 " + candEx.displayLabelZh()) : ("经 " + rn + " 前往 " + candEx.displayLabelZh());
                accLeg = new NavLeg(
                        driveAccess ? NavLeg.LegKind.DRIVE : NavLeg.LegKind.WALK,
                        null, 0L, 0L, 0L,
                        (driveAccess ? "驾车至 " : "步行至 ") + candEx.displayLabelZh(),
                        accDetail,
                        driveAccess ? DRIVE_COLOR_RGB : WALK_COLOR_RGB,
                        accRoad.distanceM, accRoad.durationSec, 0,
                        candEx, null, List.of(),
                        accRoad.polylineXyz, accTurns
                );
                break;
            } else if (isAllowedDirectFallback(accHoriz, accDy)
                    || isStartInsideCoLocatedHub(graph, ctx.sx, ctx.sy, ctx.sz, ctx.startUnknownY, candEx)) {
                chosenEntry = candEx;
                double accStraight = dist3d(ctx.sx, ctx.sy, ctx.sz, candEx.x(), candEx.y(), candEx.z());
                List<double[]> accPoly = List.of(new double[]{ctx.sx, ctx.sy, ctx.sz},
                        new double[]{candEx.x(), candEx.y(), candEx.z()});
                List<TurnInstruction> accTurns = List.of(
                        new TurnInstruction(0, ctx.sx, ctx.sy, ctx.sz, TurnAction.STRAIGHT,
                                candEx.displayLabelZh(), "步行前往进站口", 0.0,
                                computeYawDeg(candEx.x() - ctx.sx, candEx.z() - ctx.sz)),
                        new TurnInstruction(1, candEx.x(), candEx.y(), candEx.z(),
                                TurnAction.ENTER_STATION, candEx.displayLabelZh(),
                                gatePromptShort(candEx.fareControl()), accStraight,
                                computeYawDeg(candEx.x() - ctx.sx, candEx.z() - ctx.sz))
                );
                accLeg = new NavLeg(
                        NavLeg.LegKind.WALK, null, 0L, 0L, 0L,
                        "步行至 " + candEx.displayLabelZh(),
                        "站内通道前往 " + candEx.displayLabelZh(),
                        WALK_COLOR_RGB, accStraight, connectorTimeSec(accStraight), 0,
                        candEx, null, List.of(),
                        accPoly, accTurns
                );
                break;
            }
        }
        if (!accTooClose && accLeg == null) {
            return new MaterializeOutcome(null, entryExit.stationId(), 0L);
        }
        entryExit = chosenEntry;
        if (accLeg != null) {
            legs.add(accLeg);
        }

        // 2. Transit & inter-station walk legs
        List<String> transitLineSummary = new ArrayList<>();
        int transitLegCount = 0;
        for (int i = 1; i < tp.chain.size(); i++) {
            TransitLabel step = tp.chain.get(i);
            if (step.walkTransfer != null) {
                StationExit fromEx = pickBestExitForStation(graph, step.prev.stationId, step.stationId);
                StationExit toEx = pickBestExitForStation(graph, step.stationId, step.prev.stationId);
                if (fromEx != null && toEx != null) {
                    RoadPlan xferRoad = planRoadAStar(graph, fromEx.x(), fromEx.y(), fromEx.z(), false,
                            toEx.x(), toEx.y(), toEx.z(), false, false, prefs, null, false, false);
                    // Also try alternative exit pairs if the default pair lacked a mapped road link
                    if (xferRoad == null) {
                        List<StationExit> aList = graph.exitsForStation(step.prev.stationId);
                        List<StationExit> bList = graph.exitsForStation(step.stationId);
                        outerPair:
                        for (int ai = 0; ai < Math.min(3, aList.size()); ai++) {
                            for (int bi = 0; bi < Math.min(3, bList.size()); bi++) {
                                StationExit ca = aList.get(ai);
                                StationExit cb = bList.get(bi);
                                if (ca == fromEx && cb == toEx) continue;
                                RoadPlan rp = planRoadAStar(graph, ca.x(), ca.y(), ca.z(), false,
                                        cb.x(), cb.y(), cb.z(), false, false, prefs, null, false, false);
                                if (rp != null) {
                                    fromEx = ca;
                                    toEx = cb;
                                    xferRoad = rp;
                                    break outerPair;
                                }
                            }
                        }
                    }
                    double xfHoriz = Math.hypot(toEx.x() - fromEx.x(), toEx.z() - fromEx.z());
                    double xfDy = Math.abs(toEx.y() - fromEx.y());
                    boolean coLocated = isCoLocatedStationComplex(fromEx, toEx);
                    if (xferRoad == null && !isAllowedDirectFallback(xfHoriz, xfDy) && !coLocated) {
                        return new MaterializeOutcome(null, 0L, 0L, step.prev.stationId, step.stationId);
                    }
                    List<double[]> poly = xferRoad != null ? xferRoad.polylineXyz
                            : List.of(new double[]{fromEx.x(), fromEx.y(), fromEx.z()},
                            new double[]{toEx.x(), toEx.y(), toEx.z()});
                    double dist = xferRoad != null ? xferRoad.distanceM : dist3d(fromEx.x(), fromEx.y(), fromEx.z(), toEx.x(), toEx.y(), toEx.z());
                    double dur = xferRoad != null ? xferRoad.durationSec : connectorTimeSec(dist);
                    List<TurnInstruction> turns = xferRoad != null
                            ? generateTurnInstructions(graph, poly, xferRoad.spans, toEx.displayLabelZh(), false)
                            : List.of(new TurnInstruction(0, fromEx.x(), fromEx.y(), fromEx.z(),
                            TurnAction.TRANSFER_TRANSIT, toEx.displayLabelZh(),
                            coLocated ? "站内通道换乘" : "站外步行换乘", 0.0,
                            computeYawDeg(toEx.x() - fromEx.x(), toEx.z() - fromEx.z())));
                    legs.add(new NavLeg(
                            NavLeg.LegKind.WALK, null, 0L, 0L, 0L,
                            (coLocated ? "站内换乘至 " : "步行换乘至 ") + toEx.displayLabelZh(),
                            (coLocated ? "站内换乘通道约 " : "出站步行约 ") + Math.round(dist) + "m",
                            WALK_COLOR_RGB, dist, dur, 0,
                            toEx, fromEx, List.of(), poly, turns
                    ));
                }
            } else if (step.routeIdx >= 0) {
                TransitRoute rt = ctx.allowedRoutes.get(step.routeIdx);
                List<TransitStop> stops = rt.stops();
                TransitStop board = stops.get(step.boardStopIdx);
                TransitStop alight = stops.get(step.alightStopIdx);
                int stopCount = step.alightStopIdx - step.boardStopIdx;

                List<String> interNames = new ArrayList<>(Math.max(0, stopCount - 1));
                List<double[]> poly = new ArrayList<>(stopCount + 1);
                double legDist = 0.0;
                for (int si = step.boardStopIdx; si <= step.alightStopIdx; si++) {
                    TransitStop st = stops.get(si);
                    poly.add(new double[]{st.x(), st.y(), st.z()});
                    if (si > step.boardStopIdx) {
                        TransitStop prev = stops.get(si - 1);
                        legDist += dist3d(prev.x(), prev.y(), prev.z(), st.x(), st.y(), st.z());
                    }
                    if (si > step.boardStopIdx && si < step.alightStopIdx) {
                        interNames.add(st.stationNameZh());
                    }
                }

                double cruise = Math.max(5.0, rt.cruiseSpeedMps());
                // P0.3: Truthful data-driven expected wait (no artificial 240s cap!)
                double waitSec = Math.max(15.0, rt.headwaySec() * 0.5);
                double legDur = waitSec + legDist / cruise + stopCount * 14.0
                        + (rt.mode() == TransitMode.AIRPLANE ? 55.0 : 0.0);

                StationExit legEntryEx = (transitLegCount == 0) ? entryExit
                        : pickRepresentativeExit(graph, board.stationId());
                StationExit legAlightEx = pickRepresentativeExit(graph, alight.stationId());
                if (i == tp.chain.size() - 1) {
                    legAlightEx = alightExit;
                }

                String lineLabel = rt.displayNameZh();
                transitLineSummary.add(lineLabel);

                String bName = stationLabelZh(board.stationNameZh());
                String aName = stationLabelZh(alight.stationNameZh());
                String detail = bName + " 上车 · " + stopCount + " 站至 " + aName;
                List<TurnInstruction> turns = List.of(
                        new TurnInstruction(0, board.x(), board.y(), board.z(),
                                transitLegCount == 0 ? TurnAction.BOARD_TRANSIT : TurnAction.TRANSFER_TRANSIT,
                                lineLabel, "在 " + bName + " " + board.platformName() + "号站台乘车",
                                0.0, computeYawDeg(alight.x() - board.x(), alight.z() - board.z())),
                        new TurnInstruction(poly.size() - 1, alight.x(), alight.y(), alight.z(),
                                TurnAction.EXIT_STATION, aName,
                                "到达 " + aName + " 下车",
                                legDist, computeYawDeg(alight.x() - board.x(), alight.z() - board.z()))
                );

                int colorRgb = rt.colorRgb() != 0 ? (rt.colorRgb() & 0xFFFFFF) : rt.mode().defaultColorRgb();
                String terminusZh = rt.terminusNameZh(step.boardStopIdx);
                legs.add(new NavLeg(
                        NavLeg.LegKind.TRANSIT,
                        rt.mode(),
                        rt.routeId(),
                        board.platformId(),
                        alight.platformId(),
                        "乘坐 " + lineLabel + "（" + rt.mode().labelZh() + "）",
                        detail,
                        colorRgb,
                        legDist,
                        legDur,
                        stopCount,
                        legEntryEx,
                        legAlightEx,
                        interNames,
                        poly,
                        turns,
                        board.platformName(),
                        board.x(),
                        board.y(),
                        board.z(),
                        terminusZh,
                        alight.platformName()
                ));
                transitLegCount++;
            }
        }

        if (transitLegCount == 0) {
            return new MaterializeOutcome(null, 0L, 0L);
        }

        // 3. Egress leg: alightExit -> Goal (Walk) — try all exits of the destination station before rejecting!
        List<StationExit> destCandidates = orderedStationExits(graph, alightExit, ctx.gx, ctx.gy, ctx.gz, ctx.goalUnknownY);
        NavLeg egLeg = null;
        boolean egTooClose = false;
        StationExit chosenAlight = alightExit;
        for (StationExit candEx : destCandidates) {
            double egHoriz = Math.hypot(ctx.gx - candEx.x(), ctx.gz - candEx.z());
            double egDy = ctx.goalUnknownY ? 0.0 : Math.abs(ctx.gy - candEx.y());
            if (egHoriz < 8.0 && egDy <= STATION_COMPLEX_DY) {
                chosenAlight = candEx;
                egTooClose = true;
                break;
            }
            RoadPlan egRoad = planRoadAStar(graph, candEx.x(), candEx.y(), candEx.z(), false,
                    ctx.gx, ctx.gy, ctx.gz, ctx.goalUnknownY, ctx.goalIsStationExit, false, prefs, null, false, false);
            if (egRoad != null) {
                chosenAlight = candEx;
                List<TurnInstruction> egTurns = generateTurnInstructions(graph, egRoad.polylineXyz, egRoad.spans, destName, false);
                String rn = primaryRoadName(egRoad.spans);
                String egDetail = rn.isEmpty() ? ("出站步行前往 " + destName) : ("经 " + rn + " 步行前往 " + destName);
                egLeg = new NavLeg(
                        NavLeg.LegKind.WALK, null, 0L, 0L, 0L,
                        "步行前往 " + destName,
                        egDetail,
                        WALK_COLOR_RGB,
                        egRoad.distanceM, egRoad.durationSec, 0,
                        null, candEx, List.of(),
                        egRoad.polylineXyz, egTurns
                );
                break;
            } else if (isAllowedDirectFallback(egHoriz, egDy)) {
                chosenAlight = candEx;
                double egStraight = dist3d(candEx.x(), candEx.y(), candEx.z(), ctx.gx, ctx.gy, ctx.gz);
                List<double[]> egPoly = List.of(new double[]{candEx.x(), candEx.y(), candEx.z()},
                        new double[]{ctx.gx, ctx.gy, ctx.gz});
                List<TurnInstruction> egTurns = List.of(
                        new TurnInstruction(0, candEx.x(), candEx.y(), candEx.z(),
                                TurnAction.EXIT_STATION, candEx.displayLabelZh(),
                                "出站后步行前往 " + destName, 0.0,
                                computeYawDeg(ctx.gx - candEx.x(), ctx.gz - candEx.z())),
                        new TurnInstruction(1, ctx.gx, ctx.gy, ctx.gz,
                                TurnAction.ARRIVE, destName, "到达目的地", egStraight,
                                computeYawDeg(ctx.gx - candEx.x(), ctx.gz - candEx.z()))
                );
                egLeg = new NavLeg(
                        NavLeg.LegKind.WALK, null, 0L, 0L, 0L,
                        "步行前往 " + destName,
                        "由 " + candEx.displayLabelZh() + " 出站步行前往 " + destName,
                        WALK_COLOR_RGB,
                        egStraight, connectorTimeSec(egStraight), 0,
                        null, candEx, List.of(),
                        egPoly, egTurns
                );
                break;
            }
        }
        if (!egTooClose && egLeg == null) {
            return new MaterializeOutcome(null, 0L, alightExit.stationId());
        }
        // Update final transit leg's alightExit if a better same-station exit was chosen
        if (chosenAlight != alightExit) {
            for (int li = legs.size() - 1; li >= 0; li--) {
                NavLeg l = legs.get(li);
                if (l.kind() == NavLeg.LegKind.TRANSIT) {
                    legs.set(li, new NavLeg(
                            l.kind(), l.transitMode(), l.routeId(), l.boardPlatformId(), l.alightPlatformId(),
                            l.titleZh(), l.detailZh(), l.colorRgb(), l.distanceM(), l.durationSec(),
                            l.stopCount(), l.entryExit(), chosenAlight,
                            l.intermediateStops(), l.polylineXyz(), l.instructions(),
                            l.boardPlatformName(), l.boardPlatformX(), l.boardPlatformY(), l.boardPlatformZ(),
                            l.terminusNameZh(), l.alightPlatformName()
                    ));
                    break;
                }
            }
        }
        if (egLeg != null) {
            legs.add(egLeg);
        }

        double totalDist = 0.0;
        double totalDur = 0.0;
        for (NavLeg l : legs) {
            totalDist += l.distanceM();
            totalDur += l.durationSec();
        }
        String lineChain = String.join(" → ", transitLineSummary);
        String summary = formatSummary(totalDist, totalDur, lineChain);
        return new MaterializeOutcome(buildRoute(labelZh, summary, Math.max(0, transitLegCount - 1), legs), 0L, 0L);
    }

    private static List<StationExit> orderedStationExits(
            NavGraph graph, StationExit primary, double px, double py, double pz, boolean unknownY
    ) {
        List<StationExit> all = graph.exitsForStation(primary.stationId());
        if (all.size() <= 1) {
            return List.of(primary);
        }
        List<StationExit> sorted = new ArrayList<>(all);
        sorted.sort(Comparator.comparingDouble(ex -> {
            if (ex == primary) return -1.0;
            return scoreExitProximity(px, py, pz, unknownY, ex);
        }));
        return sorted.size() > 8 ? sorted.subList(0, 8) : sorted;
    }

    // =========================================================================
    // Route Assembly, 12-Point Corridor Deduplication & Failure Diagnosis
    // =========================================================================

    private static NavRoute buildRoute(String labelZh, String summaryZh, int transfers, List<NavLeg> legs) {
        double totalDist = 0.0;
        double totalDur = 0.0;
        List<double[]> mapPts = new ArrayList<>();

        for (NavLeg leg : legs) {
            totalDist += leg.distanceM();
            totalDur += leg.durationSec();
            List<double[]> smoothed = leg.kind() == NavLeg.LegKind.TRANSIT
                    ? leg.polylineXyz()
                    : RoadCurve.smooth3d(leg.polylineXyz(), 1.25, 1.5, 4);
            double modeOrd = leg.kind().ordinal();
            double color = leg.colorRgb();
            for (double[] p : smoothed) {
                if (p.length >= 3) {
                    mapPts.add(new double[]{p[0], p[1], p[2], modeOrd, color});
                }
            }
        }

        return new NavRoute(labelZh, summaryZh, totalDist, totalDur, transfers, legs, mapPts);
    }

    private static boolean isDuplicateTransit(NavRoute cand, Set<Long> candRouteIds, List<TransitCandidate> existing) {
        List<Long> candSeq = transitSignature(cand);
        for (TransitCandidate tc : existing) {
            if (transitSignature(tc.route).equals(candSeq)) {
                return true;
            }
            if (candRouteIds.equals(tc.routeIds) && sameCorridor12Point(cand, tc.route)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isDuplicateRoute(NavRoute cand, List<CandidateHolder> existing) {
        List<Long> candSig = transitSignature(cand);
        boolean candHasTransit = !candSig.isEmpty();
        for (CandidateHolder ch : existing) {
            List<Long> exSig = transitSignature(ch.route);
            if (candHasTransit && !exSig.isEmpty()) {
                if (candSig.equals(exSig)) {
                    return true;
                }
            } else if (!candHasTransit && exSig.isEmpty()) {
                if (sameCorridor12Point(cand, ch.route)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static List<Long> transitSignature(NavRoute r) {
        List<Long> sig = new ArrayList<>();
        for (NavLeg leg : r.legs()) {
            if (leg.kind() == NavLeg.LegKind.TRANSIT) {
                sig.add(leg.routeId());
            }
        }
        return sig;
    }

    private static boolean isAllowedDirectFallback(double horizM, double absDy) {
        if (horizM <= MAX_ROAD_SNAP_M && absDy <= MAX_SNAP_DY) {
            return true;
        }
        return horizM <= STATION_COMPLEX_HORIZ_M && absDy <= STATION_COMPLEX_DY;
    }

    private static boolean isStartInsideCoLocatedHub(
            NavGraph graph, double sx, double sy, double sz, boolean unknownY, StationExit targetEx
    ) {
        if (graph == null || targetEx == null || unknownY) return false;
        for (StationExit near : graph.findExitsNear(sx, sy, sz, 28.0)) {
            if (near.stationId() == targetEx.stationId()) continue;
            double h = Math.hypot(near.x() - sx, near.z() - sz);
            double dy = Math.abs(near.y() - sy);
            if (h <= 25.0 && dy <= MAX_SNAP_DY && isCoLocatedStationComplex(near, targetEx)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns {@code true} when two stations are physically co-located in the same indoor transit
     * complex (e.g. 树园 HSR &lt;-&gt; 树园都会 Metro, 鲤城 &lt;-&gt; 鲤城高铁, 碧坪国际机场 &lt;-&gt; 航站楼)
     * within {@code 55 m} horizontally (or {@code 260 m} inside a named airport terminal complex).
     */
    static boolean isCoLocatedStationComplex(StationExit a, StationExit b) {
        if (a == null || b == null) return false;
        double h = Math.hypot(a.x() - b.x(), a.z() - b.z());
        String na = a.stationNameZh().replace("站", "").trim();
        String nb = b.stationNameZh().replace("站", "").trim();
        if (na.length() >= 2 && nb.length() >= 2) {
            boolean sharedPrefix = na.startsWith(nb.substring(0, 2)) || nb.startsWith(na.substring(0, 2))
                    || na.contains(nb) || nb.contains(na);
            if (sharedPrefix && h <= 65.0) {
                return true;
            }
            boolean bothAirport = (na.contains("机场") || na.contains("機場") || na.contains("航站楼"))
                    && (nb.contains("机场") || nb.contains("機場") || nb.contains("航站楼"));
            if (bothAirport && h <= 280.0) {
                return true;
            }
            boolean bothDoondee = (na.contains("铜钿城") || na.contains("銅鈿城"))
                    && (nb.contains("铜钿城") || nb.contains("銅鈿城"));
            if (bothDoondee && h <= 260.0) {
                return true;
            }
        }
        return false;
    }

    /**
     * P0.3 hard geometry gate executed BEFORE ranking any candidate:
     * rejects any route containing an uncapped two-point unmapped walk chord ({@code > 60m} or
     * {@code |dy| > 4}) or a severe unmapped vertical jump on any DRIVE/WALK leg, while keeping
     * real A*-verified straight road segments and co-located indoor station-complex transfers.
     */
    public static boolean passesHardGeometryGate(NavRoute route) {
        if (route == null || route.legs().isEmpty()) {
            return false;
        }
        for (NavLeg leg : route.legs()) {
            if (leg.kind() == NavLeg.LegKind.TRANSIT) {
                continue;
            }
            List<double[]> poly = leg.polylineXyz();
            if (poly == null || poly.size() < 2) {
                return false;
            }
            boolean isIndoorHubTransfer = leg.detailZh().startsWith("站内");
            boolean isRoadBacked = leg.detailZh().startsWith("经 ")
                    || leg.detailZh().contains("沿地面道路")
                    || leg.detailZh().contains("沿步行通道");
            if (poly.size() == 2 && !isIndoorHubTransfer && !isRoadBacked) {
                double[] a = poly.get(0);
                double[] b = poly.get(1);
                double h = Math.hypot(b[0] - a[0], b[2] - a[2]);
                double dy = Math.abs(b[1] - a[1]);
                if (leg.kind() == NavLeg.LegKind.WALK && !isAllowedDirectFallback(h, dy)) {
                    return false;
                }
                if (leg.kind() == NavLeg.LegKind.DRIVE && (h > MAX_ROAD_SNAP_M || dy > MAX_SNAP_DY)) {
                    return false;
                }
            }
            if (!isIndoorHubTransfer) {
                for (int i = 1; i < poly.size(); i++) {
                    double[] a = poly.get(i - 1);
                    double[] b = poly.get(i);
                    double dy = Math.abs(b[1] - a[1]);
                    if (dy > 16.0) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /**
     * P0.3 Top-3 diversity check: rejects any candidate that overlaps an existing route by
     * {@code >= 70%} or lacks a distinct divergence (> 35m) from existing corridors.
     */
    private static boolean sameCorridor12Point(NavRoute a, NavRoute b) {
        List<double[]> sa = samplePoints(a.smoothedMapPoints(), 20);
        List<double[]> sb = samplePoints(b.smoothedMapPoints(), 20);
        if (sa.isEmpty() || sb.isEmpty()) {
            return false;
        }
        double lenDiff = Math.abs(a.totalDistanceM() - b.totalDistanceM());
        double maxLen = Math.max(1.0, Math.max(a.totalDistanceM(), b.totalDistanceM()));
        double maxPairDist = 0.0;
        int aInB = 0;
        boolean hasDistinctDivergence = false;

        for (int i = 0; i < sa.size(); i++) {
            double[] pa = sa.get(i);
            double[] pb = sb.get(Math.min(i, sb.size() - 1));
            double pairD = dist3d(pa[0], pa[1], pa[2], pb[0], pb[1], pb[2]);
            if (pairD > maxPairDist) maxPairDist = pairD;

            double minD = Double.POSITIVE_INFINITY;
            for (double[] q : sb) {
                double d = dist3d(pa[0], pa[1], pa[2], q[0], q[1], q[2]);
                if (d < minD) minD = d;
            }
            if (minD <= 35.0) {
                aInB++;
            } else {
                hasDistinctDivergence = true;
            }
        }

        int bInA = 0;
        for (double[] pb : sb) {
            double minD = Double.POSITIVE_INFINITY;
            for (double[] q : sa) {
                double d = dist3d(pb[0], pb[1], pb[2], q[0], q[1], q[2]);
                if (d < minD) minD = d;
            }
            if (minD <= 35.0) {
                bInA++;
            } else {
                hasDistinctDivergence = true;
            }
        }

        if (lenDiff <= 0.05 * maxLen && maxPairDist <= 15.0) {
            return true;
        }
        double overlapRatio = Math.max((double) aInB / sa.size(), (double) bInA / sb.size());
        return overlapRatio >= MAX_TOP3_OVERLAP_RATIO || !hasDistinctDivergence;
    }

    private static List<double[]> samplePoints(List<double[]> pts, int count) {
        if (pts == null || pts.size() < 2) {
            return List.of();
        }
        double[] cum = new double[pts.size()];
        for (int i = 1; i < pts.size(); i++) {
            double[] a = pts.get(i - 1);
            double[] b = pts.get(i);
            cum[i] = cum[i - 1] + dist3d(a[0], a[1], a[2], b[0], b[1], b[2]);
        }
        double total = cum[pts.size() - 1];
        if (total < 1e-6) {
            return List.of(pts.get(0));
        }
        List<double[]> samples = new ArrayList<>(count);
        int cursor = 0;
        for (int k = 0; k < count; k++) {
            double target = total * (k + 0.5) / count;
            while (cursor < pts.size() - 2 && cum[cursor + 1] < target) {
                cursor++;
            }
            double segLen = cum[cursor + 1] - cum[cursor];
            double t = segLen > 1e-6 ? Math.max(0.0, Math.min(1.0, (target - cum[cursor]) / segLen)) : 0.0;
            double[] a = pts.get(cursor);
            double[] b = pts.get(cursor + 1);
            samples.add(new double[]{
                    a[0] + (b[0] - a[0]) * t,
                    a[1] + (b[1] - a[1]) * t,
                    a[2] + (b[2] - a[2]) * t
            });
        }
        return samples;
    }

    private static String explainFailure(
            NavGraph graph,
            double sx, double sy, double sz,
            double gx, double gy, double gz,
            NavPreferences prefs
    ) {
        boolean driveOnly = prefs.profile() == TravelProfile.DRIVE_ONLY;
        TravelProfile checkProf = driveOnly ? TravelProfile.DRIVE_ONLY : TravelProfile.WALK_ONLY;
        List<NearestEdgeHit> sRoads = graph.findNearbyEdgesStrict(
                sx, sy, sz, checkProf, MAX_ROAD_SNAP_M, MAX_SNAP_DY, 1, false, true);
        List<NearestEdgeHit> gRoads = graph.findNearbyEdgesStrict(
                gx, gy, gz, checkProf, MAX_ROAD_SNAP_M, MAX_SNAP_DY, 1, false, true);
        List<StationExit> sEx = graph.findExitsNear(sx, sy, sz, MAX_ROAD_SNAP_M);
        List<StationExit> gEx = graph.findExitsNear(gx, gy, gz, MAX_ROAD_SNAP_M);

        if (sRoads.isEmpty() && (driveOnly || sEx.isEmpty())) {
            String hint = describeNearestUsableTarget(graph, sx, sy, sz, checkProf);
            return "起点附近 60 米内暂无同层连通道路" + (hint.isEmpty() ? "，请靠近主干道或车站出入口后再试" : ("，" + hint));
        }
        if (gRoads.isEmpty() && (driveOnly || gEx.isEmpty())) {
            String hint = describeNearestUsableTarget(graph, gx, gy, gz, checkProf);
            return "目的地附近 60 米内暂无同层连通道路" + (hint.isEmpty() ? "，请将终点移至路面或车站出入口附近" : ("，" + hint));
        }
        if (driveOnly) {
            RoadPlan walkCheck = planRoadAStar(graph, sx, sy, sz, false, gx, gy, gz, false, false, prefs, null, false, false);
            if (walkCheck != null) {
                return "两地之间仅存在步行阶梯或窄径，普通车辆无法通行，可切换为「纯步行」或「驾车+公交」";
            }
            return "起终点之间暂无可直达的地面车行道路，建议切换为「驾车+公交」跨区出行";
        }
        if (prefs.profile().isTransitProfile()) {
            if (!prefs.allowsAnyTransitMode()) {
                return "当前已避开所有公共交通方式，且两地暂无可直达地面道路，请取消部分避开项后再试";
            }
            List<String> avoided = new ArrayList<>();
            if (prefs.avoidHsr()) avoided.add("高铁");
            if (prefs.avoidAirplane()) avoided.add("飞机");
            if (prefs.avoidMetro()) avoided.add("地铁");
            if (prefs.avoidLightRail()) avoided.add("轻轨");
            if (prefs.avoidBus()) avoided.add("公交");
            if (prefs.avoidBoat()) avoided.add("轮渡");
            if (prefs.avoidCableCar()) avoided.add("缆车");
            if (!avoided.isEmpty()) {
                return "按当前避开偏好（不坐" + String.join("、", avoided)
                        + "）暂未找到可行换乘线路，建议取消部分避开项后再试";
            }
            return "起终点之间暂未找到连通的道路或公共交通线路，请尝试选择邻近车站或主干道";
        }
        String connHint = describeNearestConnectedTarget(graph, gx, gy, gz, checkProf);
        if (!connHint.isEmpty()) {
            return "起终点位于暂未连通的道路片区，" + connHint + "，建议开启「驾车+公交」跨区出行";
        }
        return "起终点位于暂未连通的道路片区，建议开启「驾车+公交」跨区出行";
    }

    private static String describeNearestConnectedTarget(
            NavGraph graph, double x, double y, double z, TravelProfile profile
    ) {
        int minComp = (profile == TravelProfile.DRIVE_ONLY)
                ? graph.effectiveMinDriveCompSize() : graph.effectiveMinWalkCompSize();
        List<NearestEdgeHit> nearConn = graph.findNearbyEdgesStrict(
                x, y, z, profile, 300.0, MAX_SNAP_DY, 1, true, true, minComp);
        if (!nearConn.isEmpty()) {
            NearestEdgeHit h = nearConn.get(0);
            String roadName = h.edge().displayNameZh();
            int dm = (int) Math.round(h.dist2d());
            return "最近连通道路为「" + roadName + "」（约 " + dm + " 米）";
        }
        List<StationExit> nearEx = graph.findExitsNear(x, y, z, 300.0);
        if (!nearEx.isEmpty()) {
            StationExit ex = nearEx.get(0);
            int dm = (int) Math.round(Math.hypot(ex.x() - x, ex.z() - z));
            return "最近车站出入口为「" + ex.displayLabelZh() + "」（约 " + dm + " 米）";
        }
        return "";
    }

    private static String describeNearestUsableTarget(
            NavGraph graph, double x, double y, double z, TravelProfile profile
    ) {
        NearestEdgeHit nearRoad = graph.findNearestEdge(x, y, z, profile, 600.0, true);
        List<StationExit> nearEx = graph.findExitsNear(x, y, z, 600.0);
        if (nearRoad != null) {
            String roadName = nearRoad.edge().displayNameZh();
            int dm = (int) Math.round(nearRoad.dist2d());
            int dy = (int) Math.round(Math.abs(nearRoad.dy()));
            if (dy > 4) {
                return "最近可用道路为「" + roadName + "」（水平约 " + dm + " 米，高差约 " + dy + " 格）";
            }
            return "最近可用道路为「" + roadName + "」（约 " + dm + " 米）";
        }
        if (!nearEx.isEmpty()) {
            StationExit ex = nearEx.get(0);
            int dm = (int) Math.round(Math.hypot(ex.x() - x, ex.z() - z));
            return "最近车站出入口为「" + ex.displayLabelZh() + "」（约 " + dm + " 米）";
        }
        return "";
    }

    // =========================================================================
    // Helper Functions
    // =========================================================================

    private static boolean isEdgeAllowed(RoadEdge e, boolean driving, boolean strictStandardOnly) {
        if (e == null || e.passability() == Passability.WATER) {
            return false;
        }
        if (e.hasBrokenGeometry(driving)) {
            return false;
        }
        if (driving) {
            if (e.isStairway() || e.passability() == Passability.PEDESTRIAN) {
                return false;
            }
            if (strictStandardOnly) {
                return e.passability() == Passability.DRIVABLE_STANDARD;
            }
            return e.passability() == Passability.DRIVABLE_STANDARD
                    || e.passability() == Passability.DRIVABLE_OFFROAD;
        }
        return e.passability().isWalkable();
    }

    private static double edgeSpeedMps(RoadEdge e, boolean driving, NavPreferences prefs) {
        if (!driving) {
            return e.isStairway() ? 3.5 : 4.5;
        }
        if (e.passability() == Passability.DRIVABLE_OFFROAD) {
            return prefs.allowOffroadWheels() ? 12.5 : 11.0;
        }
        return switch (e.archetype()) {
            case "automobility_highway", "multi_lane_highway" -> 20.0;
            case "bridge_viaduct", "road_tunnel_underpass", "ramp_sloped_hill" -> 17.0;
            case "urban_marked_avenue", "flat_avenue" -> 14.5;
            default -> 11.5;
        };
    }

    private static double edgeCostMultiplier(
            RoadEdge e,
            boolean driving,
            NavPreferences prefs,
            Set<Integer> tollEdges,
            boolean preferWideArterial
    ) {
        double mul = 1.0;
        if (driving) {
            if (e.passability() == Passability.DRIVABLE_OFFROAD) {
                mul *= prefs.allowOffroadWheels() ? 1.1 : 2.2;
            }
            if (preferWideArterial) {
                if (e.isHighway() || e.widthM() >= 10.0f) {
                    mul *= 0.80;
                } else if (e.widthM() < 5.0f) {
                    mul *= 1.45;
                }
            }
        } else {
            if (e.isHighway()) {
                mul *= 1.50;
            } else if ("froglight_promenade".equals(e.archetype()) || "pedestrian_footpath_plaza".equals(e.archetype())) {
                mul *= 0.90;
            }
        }
        if (tollEdges != null && tollEdges.contains(e.id())) {
            mul *= DETOUR_TOLL_FACTOR;
        }
        return mul;
    }

    /** P0.2: Price all snap/access chords as slow walking/access, never fast road driving. */
    private static double connectorTimeSec(double dist3d) {
        return dist3d / 3.8 + 6.0;
    }

    private static double fareControlEntrySec(FareControl fc) {
        return switch (fc) {
            case GATED -> 20.0;
            case VALIDATOR_ONLY -> 12.0;
            case GATELESS -> 8.0;
        };
    }

    private static double fareControlExitSec(FareControl fc) {
        return switch (fc) {
            case GATED -> 14.0;
            case VALIDATOR_ONLY -> 8.0;
            case GATELESS -> 5.0;
        };
    }

    private static String gatePromptShort(FareControl fc) {
        return switch (fc) {
            case GATED -> "请刷卡通过闸机进站";
            case VALIDATOR_ONLY -> "进站时请在刷卡器打卡";
            case GATELESS -> "免闸机直接进站";
        };
    }

    private static void addGoalAnchor(
            Map<Integer, GoalAnchor> map,
            int nodeId,
            NearestEdgeHit hit,
            boolean fromToNode,
            double remDistM,
            double remEtaSec,
            double remCostSec
    ) {
        GoalAnchor prev = map.get(nodeId);
        if (prev == null || remCostSec < prev.remCostSec) {
            map.put(nodeId, new GoalAnchor(hit, fromToNode, remDistM, remEtaSec, remCostSec));
        }
    }

    private static Set<Integer> middleEdgeSlice(List<Integer> edges) {
        if (edges == null || edges.size() < 4) {
            return Set.of();
        }
        int lo = Math.max(1, edges.size() / 6);
        int hi = Math.min(edges.size() - 1, edges.size() - edges.size() / 6);
        Set<Integer> set = new HashSet<>(Math.max(4, hi - lo));
        for (int i = lo; i < hi; i++) {
            set.add(edges.get(i));
        }
        return set;
    }

    private static StationExit pickRepresentativeExit(NavGraph graph, long stationId) {
        List<StationExit> list = graph.exitsForStation(stationId);
        if (list.isEmpty()) return null;
        for (StationExit ex : list) {
            if ("MAIN".equalsIgnoreCase(ex.exitCode())) return ex;
        }
        return list.get(0);
    }

    private static StationExit pickBestExitForStation(NavGraph graph, long stationId, long towardStationId) {
        List<StationExit> aList = graph.exitsForStation(stationId);
        if (aList.isEmpty()) return null;
        List<StationExit> bList = graph.exitsForStation(towardStationId);
        if (bList.isEmpty()) return aList.get(0);
        StationExit ref = bList.get(0);
        StationExit best = aList.get(0);
        double bestD = dist3d(best.x(), best.y(), best.z(), ref.x(), ref.y(), ref.z());
        for (StationExit ex : aList) {
            double d = dist3d(ex.x(), ex.y(), ex.z(), ref.x(), ref.y(), ref.z());
            if (d < bestD) {
                bestD = d;
                best = ex;
            }
        }
        return best;
    }

    private static int countDistinctServed(List<StationExit> exits, Set<Long> servedStations) {
        Set<Long> seen = new HashSet<>();
        for (StationExit ex : exits) {
            if (servedStations.contains(ex.stationId())) {
                seen.add(ex.stationId());
            }
        }
        return seen.size();
    }

    private static void appendFullEdgePolyline(List<double[]> out, RoadEdge e, boolean forward) {
        int n = e.pointCount();
        if (forward) {
            for (int i = 0; i < n; i++) {
                appendPointIfDistinct(out, e.x(i), e.y(i), e.z(i));
            }
        } else {
            for (int i = n - 1; i >= 0; i--) {
                appendPointIfDistinct(out, e.x(i), e.y(i), e.z(i));
            }
        }
    }

    private static void appendSlicedEdgePolyline(
            List<double[]> out,
            RoadEdge e,
            double rStart,
            double rEnd,
            boolean forward
    ) {
        int n = e.pointCount();
        if (n < 2) return;
        double[] cum = new double[n];
        for (int i = 1; i < n; i++) {
            cum[i] = cum[i - 1] + Math.hypot(e.x(i) - e.x(i - 1), e.z(i) - e.z(i - 1));
        }
        double total = cum[n - 1];
        if (total < 1e-6) {
            appendPointIfDistinct(out, e.x(0), e.y(0), e.z(0));
            return;
        }
        double dStart = Math.max(0.0, Math.min(1.0, rStart)) * total;
        double dEnd = Math.max(0.0, Math.min(1.0, rEnd)) * total;

        double[] pStart = interpolateAlongEdge(e, cum, dStart);
        appendPointIfDistinct(out, pStart[0], pStart[1], pStart[2]);

        if (forward) {
            for (int i = 0; i < n; i++) {
                if (cum[i] > dStart + 0.5 && cum[i] < dEnd - 0.5) {
                    appendPointIfDistinct(out, e.x(i), e.y(i), e.z(i));
                }
            }
        } else {
            for (int i = n - 1; i >= 0; i--) {
                if (cum[i] < dStart - 0.5 && cum[i] > dEnd + 0.5) {
                    appendPointIfDistinct(out, e.x(i), e.y(i), e.z(i));
                }
            }
        }

        double[] pEnd = interpolateAlongEdge(e, cum, dEnd);
        appendPointIfDistinct(out, pEnd[0], pEnd[1], pEnd[2]);
    }

    private static double[] interpolateAlongEdge(RoadEdge e, double[] cum, double target) {
        int n = cum.length;
        if (target <= 0.0) return new double[]{e.x(0), e.y(0), e.z(0)};
        if (target >= cum[n - 1]) return new double[]{e.x(n - 1), e.y(n - 1), e.z(n - 1)};
        for (int i = 0; i < n - 1; i++) {
            if (cum[i + 1] >= target) {
                double seg = cum[i + 1] - cum[i];
                double t = seg > 1e-6 ? (target - cum[i]) / seg : 0.0;
                return new double[]{
                        e.x(i) + (e.x(i + 1) - e.x(i)) * t,
                        e.y(i) + (e.y(i + 1) - e.y(i)) * t,
                        e.z(i) + (e.z(i + 1) - e.z(i)) * t
                };
            }
        }
        return new double[]{e.x(n - 1), e.y(n - 1), e.z(n - 1)};
    }

    private static void appendPointIfDistinct(List<double[]> out, double x, double y, double z) {
        if (!out.isEmpty()) {
            double[] last = out.get(out.size() - 1);
            if (Math.abs(last[0] - x) < 1e-3 && Math.abs(last[1] - y) < 1e-3 && Math.abs(last[2] - z) < 1e-3) {
                return;
            }
        }
        out.add(new double[]{x, y, z});
    }

    private static double[] arrivalTangent(RoadEdge e, boolean forward) {
        int n = e.pointCount();
        if (n < 2) return new double[]{1.0, 0.0};
        double dx, dz;
        if (forward) {
            int k = Math.max(0, n - 4);
            dx = e.x(n - 1) - e.x(k);
            dz = e.z(n - 1) - e.z(k);
        } else {
            int k = Math.min(n - 1, 3);
            dx = e.x(0) - e.x(k);
            dz = e.z(0) - e.z(k);
        }
        double len = Math.hypot(dx, dz);
        return len > 1e-6 ? new double[]{dx / len, dz / len} : new double[]{1.0, 0.0};
    }

    private static double[] departureTangent(RoadEdge e, boolean forward) {
        int n = e.pointCount();
        if (n < 2) return new double[]{1.0, 0.0};
        double dx, dz;
        if (forward) {
            int k = Math.min(n - 1, 3);
            dx = e.x(k) - e.x(0);
            dz = e.z(k) - e.z(0);
        } else {
            int k = Math.max(0, n - 4);
            dx = e.x(k) - e.x(n - 1);
            dz = e.z(k) - e.z(n - 1);
        }
        double len = Math.hypot(dx, dz);
        return len > 1e-6 ? new double[]{dx / len, dz / len} : new double[]{1.0, 0.0};
    }

    private static double angleDeg2d(double ax, double az, double bx, double bz) {
        double cross = ax * bz - az * bx;
        double dot = ax * bx + az * bz;
        return Math.toDegrees(Math.atan2(Math.abs(cross), dot));
    }

    /**
     * Signed turn angle in Minecraft XZ plane (X=East, Z=South):
     * positive = RIGHT turn (clockwise looking down from +Y),
     * negative = LEFT turn (counter-clockwise looking down from +Y).
     */
    static double signedTurnDegMc(double inX, double inZ, double outX, double outZ) {
        double cross = inX * outZ - inZ * outX;
        double dot = inX * outX + inZ * outZ;
        return Math.toDegrees(Math.atan2(cross, dot));
    }

    private static TurnAction classifyTurn(double signedDeg) {
        double a = Math.abs(signedDeg);
        boolean right = signedDeg > 0;
        if (a >= 150.0) return TurnAction.U_TURN;
        if (a >= 115.0) return right ? TurnAction.SHARP_RIGHT : TurnAction.SHARP_LEFT;
        if (a >= 50.0) return right ? TurnAction.RIGHT : TurnAction.LEFT;
        return right ? TurnAction.SLIGHT_RIGHT : TurnAction.SLIGHT_LEFT;
    }

    /** Minecraft yaw in degrees: 0=South(+Z), 90=West(-X), 180=North(-Z), -90=East(+X). */
    public static float computeYawDeg(double dx, double dz) {
        if (Math.abs(dx) < 1e-9 && Math.abs(dz) < 1e-9) {
            return 0.0f;
        }
        return (float) Math.toDegrees(Math.atan2(-dx, dz));
    }

    private static int walkBackIndex(double[] cum, int idx, double dist) {
        double target = cum[idx] - dist;
        int j = idx;
        while (j > 0 && cum[j] > target) j--;
        return j;
    }

    private static int walkForwardIndex(double[] cum, int idx, double dist) {
        double target = cum[idx] + dist;
        int j = idx;
        while (j < cum.length - 1 && cum[j] < target) j++;
        return j;
    }

    private static String edgeNameAtPoint(List<EdgeSpan> spans, int ptIdx) {
        for (EdgeSpan sp : spans) {
            if (ptIdx >= sp.startPt && ptIdx <= sp.endPt) {
                return sp.edge.bilingualName();
            }
        }
        return "";
    }

    private static LayerKind edgeLayerAtPoint(List<EdgeSpan> spans, int ptIdx) {
        for (EdgeSpan sp : spans) {
            if (ptIdx >= sp.startPt && ptIdx <= sp.endPt) {
                return sp.edge.layer();
            }
        }
        return LayerKind.SURFACE;
    }

    private static String primaryRoadName(List<EdgeSpan> spans) {
        Map<String, Double> lengths = new HashMap<>();
        for (EdgeSpan sp : spans) {
            String nm = sp.edge.bilingualName();
            if (!nm.isEmpty()) {
                lengths.merge(nm, (double) sp.edge.lengthM(), Double::sum);
            }
        }
        String best = "";
        double bestL = -1;
        for (Map.Entry<String, Double> en : lengths.entrySet()) {
            if (en.getValue() > bestL) {
                bestL = en.getValue();
                best = en.getKey();
            }
        }
        return best;
    }

    private static double computePolylineLength(List<double[]> pts) {
        double sum = 0.0;
        for (int i = 1; i < pts.size(); i++) {
            double[] a = pts.get(i - 1);
            double[] b = pts.get(i);
            sum += dist3d(a[0], a[1], a[2], b[0], b[1], b[2]);
        }
        return sum;
    }

    static double dist3d(double ax, double ay, double az, double bx, double by, double bz) {
        double dx = ax - bx;
        double dy = ay - by;
        double dz = az - bz;
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private static String stationLabelZh(String name) {
        if (name == null || name.isEmpty()) return "车站";
        return name.endsWith("站") ? name : name + "站";
    }

    private static String formatSummary(double distM, double durSec, String tag) {
        String durStr = formatDurationZh(durSec);
        String distStr = formatDistanceZh(distM);
        return (tag == null || tag.isEmpty()) ? (durStr + " · " + distStr) : (durStr + " · " + distStr + " · " + tag);
    }

    static String formatDurationZh(double sec) {
        int s = Math.max(1, (int) Math.round(sec));
        if (s < 60) {
            return "约 " + s + " 秒";
        }
        int min = s / 60;
        int rem = s % 60;
        if (min >= 60) {
            int hr = min / 60;
            int rm = min % 60;
            return rm == 0 ? ("约 " + hr + " 小时") : ("约 " + hr + " 小时 " + rm + " 分");
        }
        return rem >= 15 ? ("约 " + min + " 分 " + rem + " 秒") : ("约 " + min + " 分钟");
    }

    static String formatDistanceZh(double distM) {
        if (distM >= 1000.0) {
            return String.format(Locale.ROOT, "%.1f 公里", distM / 1000.0);
        }
        return String.format(Locale.ROOT, "%.0f 米", Math.max(1.0, distM));
    }

    // =========================================================================
    // Internal Value Structures & Primitive Hash Maps (Zero Boxing in A*)
    // =========================================================================

    private record CandidateHolder(String labelZh, NavRoute route, Set<Long> transitRouteIds) {}
    private record TransitCandidate(String label, NavRoute route, Set<Long> routeIds) {}
    private record EdgeSpan(RoadEdge edge, int startPt, int endPt) {}
    private record RoadPlan(List<double[]> polylineXyz, List<Integer> edgeIndices, List<EdgeSpan> spans,
                            double distanceM, double durationSec) {}
    private record GoalAnchor(NearestEdgeHit hit, boolean enterFromToNode, double remDistM,
                              double remEtaSec, double remCostSec) {}
    private record ArmState(int armId, int nodeId, double g, double etaSec, double f) {}

    private record RouteStopRef(int routeIdx, int stopIdx) {}
    private record AccessEntry(StationExit exit, boolean walkAccess, double accessSec, double straightM) {}
    private record EgressEntry(StationExit exit, double egressSec, double straightM) {}
    private record StationWalkTransfer(long toStationId, double distM, double walkSec) {}
    private record StationStateKey(long stationId, boolean boarded) {}

    private record TransitContext(
            double sx, double sy, double sz, boolean startUnknownY,
            double gx, double gy, double gz, boolean goalUnknownY,
            boolean goalIsStationExit,
            boolean leastWalking,
            List<TransitRoute> allowedRoutes,
            Map<Long, List<RouteStopRef>> stationBoardRefs,
            Map<Long, List<StationWalkTransfer>> walkTransfers,
            List<AccessEntry> originAccess,
            List<EgressEntry> destEgress
    ) {}

    private record TransitLabel(
            long stationId,
            boolean boarded,
            double costSec,
            double etaSec,
            int transfers,
            TransitLabel prev,
            int routeIdx,
            int boardStopIdx,
            int alightStopIdx,
            AccessEntry originAccess,
            StationWalkTransfer walkTransfer
    ) {}

    private record TransitPlan(
            AccessEntry originAccess,
            EgressEntry destEgress,
            List<TransitLabel> chain,
            Set<Long> usedRouteIds,
            int transfers,
            double estTotalSec
    ) {}

    private static final class IntDoubleMap {
        private int[] keys;
        private double[] vals;
        private int size;
        private int mask;

        IntDoubleMap(int capacityPow2) {
            int cap = 1;
            while (cap < capacityPow2) cap <<= 1;
            keys = new int[cap];
            vals = new double[cap];
            Arrays.fill(keys, Integer.MIN_VALUE);
            mask = cap - 1;
        }

        double getOrInf(int key) {
            int idx = mix(key) & mask;
            while (true) {
                int k = keys[idx];
                if (k == Integer.MIN_VALUE) return Double.POSITIVE_INFINITY;
                if (k == key) return vals[idx];
                idx = (idx + 1) & mask;
            }
        }

        void put(int key, double val) {
            if ((size + 1) * 2 >= keys.length) {
                rehash();
            }
            int idx = mix(key) & mask;
            while (true) {
                int k = keys[idx];
                if (k == Integer.MIN_VALUE) {
                    keys[idx] = key;
                    vals[idx] = val;
                    size++;
                    return;
                }
                if (k == key) {
                    vals[idx] = val;
                    return;
                }
                idx = (idx + 1) & mask;
            }
        }

        private void rehash() {
            int[] oldK = keys;
            double[] oldV = vals;
            int newCap = oldK.length << 1;
            keys = new int[newCap];
            vals = new double[newCap];
            Arrays.fill(keys, Integer.MIN_VALUE);
            mask = newCap - 1;
            size = 0;
            for (int i = 0; i < oldK.length; i++) {
                if (oldK[i] != Integer.MIN_VALUE) {
                    put(oldK[i], oldV[i]);
                }
            }
        }

        private static int mix(int x) {
            x ^= (x >>> 16);
            x *= 0x7feb352d;
            x ^= (x >>> 15);
            return x;
        }
    }

    private static final class IntIntMap {
        private int[] keys;
        private int[] vals;
        private int size;
        private int mask;

        IntIntMap(int capacityPow2) {
            int cap = 1;
            while (cap < capacityPow2) cap <<= 1;
            keys = new int[cap];
            vals = new int[cap];
            Arrays.fill(keys, Integer.MIN_VALUE);
            mask = cap - 1;
        }

        int getOrDefault(int key, int def) {
            int idx = mix(key) & mask;
            while (true) {
                int k = keys[idx];
                if (k == Integer.MIN_VALUE) return def;
                if (k == key) return vals[idx];
                idx = (idx + 1) & mask;
            }
        }

        void put(int key, int val) {
            if ((size + 1) * 2 >= keys.length) {
                rehash();
            }
            int idx = mix(key) & mask;
            while (true) {
                int k = keys[idx];
                if (k == Integer.MIN_VALUE) {
                    keys[idx] = key;
                    vals[idx] = val;
                    size++;
                    return;
                }
                if (k == key) {
                    vals[idx] = val;
                    return;
                }
                idx = (idx + 1) & mask;
            }
        }

        private void rehash() {
            int[] oldK = keys;
            int[] oldV = vals;
            int newCap = oldK.length << 1;
            keys = new int[newCap];
            vals = new int[newCap];
            Arrays.fill(keys, Integer.MIN_VALUE);
            mask = newCap - 1;
            size = 0;
            for (int i = 0; i < oldK.length; i++) {
                if (oldK[i] != Integer.MIN_VALUE) {
                    put(oldK[i], oldV[i]);
                }
            }
        }

        private static int mix(int x) {
            x ^= (x >>> 16);
            x *= 0x7feb352d;
            x ^= (x >>> 15);
            return x;
        }
    }
}
