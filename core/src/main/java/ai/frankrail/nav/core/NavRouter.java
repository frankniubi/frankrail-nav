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
        NavTarget target = NavTarget.ofPoint(gx, gy, gz, goalUnknownY, goalIsStationExit, destLabelZh);
        return plan(graph, sx, sy, sz, startUnknownY, target, prefs);
    }

    /**
     * Plans Top-3 routes to a structured {@link NavTarget} ({@code POINT}, {@code STATION}, or
     * {@code ROAD_CORRIDOR}) using OTP2 {@code StationArea} in-station boarding, GraphHopper
     * subnetwork-safe street linking, Valhalla multi-segment road corridor matching, and
     * round-based {@code McRAPTOR}.
     */
    public static NavPlanResult plan(
            NavGraph graph,
            double sx, double sy, double sz, boolean startUnknownY,
            NavTarget rawTarget,
            NavPreferences prefs
    ) {
        if (graph == null) {
            return NavPlanResult.failure("导航路网尚未加载完成，请稍后再试");
        }
        NavPreferences p = prefs == null ? NavPreferences.defaults() : prefs;
        NavTarget target = rawTarget == null ? NavTarget.ofPoint(0, 64, 0, false, false, "目的地") : rawTarget;
        String destName = target.labelZh();

        // P0.2: Resolve unknown-Y map click coordinates to the actual usable road layer by XZ
        double effSx = sx, effSy = sy, effSz = sz;
        double effGx = target.x(), effGy = target.y(), effGz = target.z();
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
        if (target.unknownY()) {
            NearestEdgeHit gh = graph.findNearestEdge(effGx, effGy, effGz, p.profile(), MAX_ROAD_SNAP_M, true);
            if (gh != null && !gh.edge().hasBrokenGeometry(p.profile() == TravelProfile.DRIVE_ONLY)) {
                effGx = gh.projX();
                effGy = gh.projY();
                effGz = gh.projZ();
            } else {
                List<StationExit> near = graph.findExitsNear(effGx, effGy, effGz, MAX_ROAD_SNAP_M);
                if (!near.isEmpty()) {
                    effGy = near.get(0).y();
                }
            }
        }

        NavTarget effTarget = new NavTarget(
                target.kind(), effGx, effGy, effGz,
                target.unknownY(), target.isStationExit(),
                target.stationId(), target.exitCode(), target.roadNameZh(), destName
        );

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
        PlanDiagnostics diag = new PlanDiagnostics();

        if (p.profile() == TravelProfile.DRIVE_ONLY) {
            planDriveOnlyCandidates(graph, effSx, effSy, effSz, startUnknownY, effTarget, p, candidates);
        } else if (p.profile() == TravelProfile.WALK_ONLY) {
            planWalkOnlyCandidates(graph, effSx, effSy, effSz, startUnknownY, effTarget, p, candidates);
        } else if (p.profile() == TravelProfile.WALK_PLUS_TRANSIT) {
            planTransitProfileCandidates(graph, effSx, effSy, effSz, startUnknownY, effTarget, p, true, candidates, diag);
        } else {
            planTransitProfileCandidates(graph, effSx, effSy, effSz, startUnknownY, effTarget, p, false, candidates, diag);
        }

        if (candidates.isEmpty()) {
            return NavPlanResult.failure(explainFailure(graph, effSx, effSy, effSz, startUnknownY, effTarget, p, diag));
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
                    ? ((driveAccess ? "沿地面道路前往 " : "沿步行通道前往 ") + targetExit.displayLabelZh())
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

    /** Package-private road transfer helper for {@link RaptorTransitRouter}. */
    static RoadPlan planWalkRoadForTransfer(
            NavGraph graph, StationExit fromEx, StationExit toEx, NavPreferences prefs
    ) {
        if (graph == null || fromEx == null || toEx == null) {
            return null;
        }
        return planRoadAStar(graph,
                fromEx.x(), fromEx.y(), fromEx.z(), false,
                NavTarget.ofPoint(toEx.x(), toEx.y(), toEx.z(), false, true, toEx.displayLabelZh()),
                false, prefs, null, false, false);
    }

    // =========================================================================
    // Profile Orchestrators (Top-3 distinct candidates)
    // =========================================================================

    private static void planDriveOnlyCandidates(
            NavGraph graph,
            double sx, double sy, double sz, boolean startUnknownY,
            NavTarget target,
            NavPreferences prefs,
            List<CandidateHolder> out
    ) {
        String destName = target.labelZh();
        // Unified soft-penalty A*: step-free DRIVABLE_STANDARD wins whenever a reasonable step-free path exists,
        // while DRIVABLE_OFFROAD gets a calibrated 2.2x penalty (1.1x with off-road wheels) in a single fast pass.
        RoadPlan primary = planRoadAStar(graph, sx, sy, sz, startUnknownY, target,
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
            RoadPlan alt = planRoadAStar(graph, sx, sy, sz, startUnknownY, target,
                    true, prefs, middleEdges, false, false);
            if (alt != null && alt.durationSec <= primary.durationSec * 2.4) {
                NavRoute r2 = roadPlanToRoute(graph, "备选 · 绕行路线", alt, true, destName);
                if (passesHardGeometryGate(r2) && !isDuplicateRoute(r2, out)) {
                    out.add(new CandidateHolder("备选 · 绕行路线", r2, Set.of()));
                }
            }
        }

        // Candidate 3: Wide-arterial / highway preference OR second detour
        RoadPlan arterial = planRoadAStar(graph, sx, sy, sz, startUnknownY, target,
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
            NavTarget target,
            NavPreferences prefs,
            List<CandidateHolder> out
    ) {
        String destName = target.labelZh();
        RoadPlan primary = planRoadAStar(graph, sx, sy, sz, startUnknownY, target,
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
            RoadPlan alt = planRoadAStar(graph, sx, sy, sz, startUnknownY, target,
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
            NavTarget target,
            NavPreferences prefs,
            boolean leastWalking,
            List<CandidateHolder> out,
            PlanDiagnostics diag
    ) {
        String destName = target.labelZh();
        RoadPlan groundDrive = null;
        if (!leastWalking) {
            groundDrive = planRoadAStar(graph, sx, sy, sz, startUnknownY, target,
                    true, prefs, null, false, false);
        }
        RoadPlan groundWalk = (leastWalking || groundDrive == null || dist3d(sx, sy, sz, target.x(), target.y(), target.z()) < 550.0)
                ? planRoadAStar(graph, sx, sy, sz, startUnknownY, target,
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

        // Plan multi-modal transit candidates via Round-Based McRAPTOR + OTP2 StationArea + Multi-Target Access/Egress
        List<RaptorTransitRouter.TransitCandidate> transitPlans = new ArrayList<>();
        if (prefs.allowsAnyTransitMode()) {
            RaptorTransitRouter.RaptorResult raptorRes = RaptorTransitRouter.plan(
                    graph, sx, sy, sz, startUnknownY, target, prefs, leastWalking);
            diag.originInStation = raptorRes.originInStation();
            diag.originSnappedRoad = raptorRes.originSnappedRoad();
            diag.originReachableStations = raptorRes.originReachableStations();
            diag.goalDirectStation = raptorRes.goalDirectStation();
            diag.goalSnappedRoad = raptorRes.goalSnappedRoad();
            diag.goalReachableStations = raptorRes.goalReachableStations();
            transitPlans.addAll(raptorRes.candidates());

            if (!transitPlans.isEmpty()) {
                // Rank materialized transit plans by realized objective (least-walking penalizes walk_dist*8 + 60s/transfer)
                transitPlans.sort(Comparator.comparingDouble(tc -> rankScore(tc.route(), leastWalking)));
                for (int ti = 0; ti < transitPlans.size(); ti++) {
                    RaptorTransitRouter.TransitCandidate tc = transitPlans.get(ti);
                    String lbl = (ti == 0)
                            ? (leastWalking ? "推荐 · 最少步行" : "推荐 · 最快到达")
                            : (tc.route().transferCount() == 0 ? "备选 · 直达线路" : "备选 · 换乘方案");
                    transitPlans.set(ti, new RaptorTransitRouter.TransitCandidate(lbl, tc.route(), tc.routeIds()));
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
            groundWinsFirst = rankScore(groundRoute, true) < rankScore(transitPlans.get(0).route(), true);
        } else {
            NavRoute bestT = transitPlans.get(0).route();
            groundWinsFirst = (groundRoute.totalDistanceM() < 650.0 && groundRoute.totalDurationSec() < bestT.totalDurationSec() * 0.85)
                    || (groundRoute.totalDurationSec() < bestT.totalDurationSec() * 0.72);
        }

        if (groundWinsFirst) {
            out.add(new CandidateHolder("推荐 · " + groundLabel, groundRoute, Set.of()));
            for (RaptorTransitRouter.TransitCandidate tc : transitPlans) {
                if (out.size() >= 3) break;
                if (!isDuplicateRoute(tc.route(), out)) {
                    String lbl = tc.label().startsWith("推荐") ? "备选 · 公共交通" : tc.label();
                    out.add(new CandidateHolder(lbl, tc.route(), tc.routeIds()));
                }
            }
            if (out.size() < 3 && groundDrive != null) {
                Set<Integer> mid = middleEdgeSlice(groundDrive.edgeIndices);
                if (!mid.isEmpty()) {
                    RoadPlan det = planRoadAStar(graph, sx, sy, sz, startUnknownY, target,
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
                RaptorTransitRouter.TransitCandidate tc = transitPlans.get(i);
                if (!isDuplicateRoute(tc.route(), out)) {
                    String lbl = (i == 0) ? (leastWalking ? "推荐 · 最少步行" : "推荐 · 最快到达") : tc.label();
                    out.add(new CandidateHolder(lbl, tc.route(), tc.routeIds()));
                }
            }
            if (groundRoute != null && out.size() < 3 && !isDuplicateRoute(groundRoute, out)) {
                out.add(new CandidateHolder(groundLabel, groundRoute, Set.of()));
            }
            for (int i = maxTransitSlots; i < transitPlans.size() && out.size() < 3; i++) {
                RaptorTransitRouter.TransitCandidate tc = transitPlans.get(i);
                if (!isDuplicateRoute(tc.route(), out)) {
                    out.add(new CandidateHolder(tc.label(), tc.route(), tc.routeIds()));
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
            boolean goalIsStationExit,
            boolean driving,
            NavPreferences prefs,
            Set<Integer> tollEdges,
            boolean preferWideArterial,
            boolean strictStandardOnly
    ) {
        return planRoadAStar(graph, sx, sy, sz, startUnknownY,
                NavTarget.ofPoint(gx, gy, gz, goalUnknownY, goalIsStationExit, "目的地"),
                driving, prefs, tollEdges, preferWideArterial, strictStandardOnly);
    }

    private static RoadPlan planRoadAStar(
            NavGraph graph,
            double sx, double sy, double sz, boolean startUnknownY,
            NavTarget target,
            boolean driving,
            NavPreferences prefs,
            Set<Integer> tollEdges,
            boolean preferWideArterial,
            boolean strictStandardOnly
    ) {
        double gx = target.x();
        double gy = target.y();
        double gz = target.z();
        boolean goalUnknownY = target.unknownY();
        boolean goalIsStationExit = target.isStationExit() || target.kind() == NavTarget.Kind.STATION;

        TravelProfile snapProfile = driving ? TravelProfile.DRIVE_ONLY : TravelProfile.WALK_ONLY;
        boolean allowOffroad = !strictStandardOnly;
        int minComp = driving ? graph.effectiveMinDriveCompSize() : graph.effectiveMinWalkCompSize();
        MlWeightsOverlay ml = graph.mlWeights();
        boolean hasLearnedBridges = !ml.learnedBridges().isEmpty();

        List<NearestEdgeHit> startHits = graph.findNearbyEdgesStrict(
                sx, sy, sz, snapProfile, MAX_ROAD_SNAP_M, MAX_SNAP_DY, 10, startUnknownY, allowOffroad);

        Set<Integer> startComps = new HashSet<>(8);
        int maxStartCompSz = collectHitComponents(graph, startHits, driving, strictStandardOnly, startComps);

        List<NearestEdgeHit> goalHits = null;
        Set<Integer> goalComps = new HashSet<>(8);
        int maxGoalCompSz = 0;
        boolean intersects = false;
        boolean usingRoadCorridor = false;

        // Valhalla-style multi-segment named-road corridor seeding for ROAD_CORRIDOR targets
        if (target.kind() == NavTarget.Kind.ROAD_CORRIDOR && !target.roadNameZh().isEmpty()) {
            List<StreetAccessEgressRouter.CorridorSeed> cSeeds = StreetAccessEgressRouter.buildRoadCorridorSeeds(
                    graph, target.roadNameZh(), gx, gz, driving);
            if (!cSeeds.isEmpty()) {
                List<NearestEdgeHit> cHits = new ArrayList<>(cSeeds.size());
                for (StreetAccessEgressRouter.CorridorSeed cs : cSeeds) {
                    if (isEdgeAllowed(cs.hit().edge(), driving, strictStandardOnly)) {
                        cHits.add(cs.hit());
                    }
                }
                if (!cHits.isEmpty()) {
                    goalHits = cHits;
                    maxGoalCompSz = collectHitComponents(graph, goalHits, driving, strictStandardOnly, goalComps);
                    intersects = hasComponentIntersection(startComps, goalComps);
                    usingRoadCorridor = true;
                }
            }
        }

        if (!usingRoadCorridor && goalIsStationExit && !goalUnknownY) {
            // Component-aware StationExit snapping:
            // 1) |dy| <= 10 on compSize >= 20
            // 2) unknownY nearest connected road (<= 80m XZ, compSize >= 20) as road drop-off
            // 3) Same-island local fallback (|dy| <= 10)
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
        } else if (!usingRoadCorridor) {
            goalHits = graph.findNearbyEdgesStrict(
                    gx, gy, gz, snapProfile, MAX_ROAD_SNAP_M, MAX_SNAP_DY, 10, goalUnknownY, allowOffroad);
            maxGoalCompSz = collectHitComponents(graph, goalHits, driving, strictStandardOnly, goalComps);
            intersects = hasComponentIntersection(startComps, goalComps);
        }

        // GraphHopper co-planar micro-island rescue (<= 35m XZ, strictly |dy| <= 4.0m) + exit-staircase rescue (<= 20m, |dy| <= 8m)
        if (!intersects && !startUnknownY && maxStartCompSz < minComp) {
            List<NearestEdgeHit> rescuedStart = graph.findNearbyEdgesStrict(
                    sx, sy, sz, snapProfile, 35.0, MAX_SNAP_DY, 10, false, allowOffroad, minComp);
            if (rescuedStart.isEmpty()) {
                rescuedStart = graph.findNearbyEdgesStrict(
                        sx, sy, sz, snapProfile, 20.0, 8.0, 10, false, allowOffroad, minComp);
            }
            if (!rescuedStart.isEmpty()) {
                startHits = rescuedStart;
                startComps.clear();
                collectHitComponents(graph, startHits, driving, strictStandardOnly, startComps);
                intersects = hasComponentIntersection(startComps, goalComps);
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

        // Symmetric goal co-planar micro-island rescue (<= 35m XZ, |dy| <= 4.0m) + Anti-Island-Trap (<= 20m, |dy| <= 8.0m)
        if (!intersects && !usingRoadCorridor && !goalUnknownY && maxGoalCompSz < minComp) {
            List<NearestEdgeHit> rescuedGoal = graph.findNearbyEdgesStrict(
                    gx, gy, gz, snapProfile, 35.0, MAX_SNAP_DY, 10, false, allowOffroad, minComp);
            if (rescuedGoal.isEmpty()) {
                rescuedGoal = graph.findNearbyEdgesStrict(
                        gx, gy, gz, snapProfile, 20.0, 8.0, 10, false, allowOffroad, minComp);
            }
            if (!rescuedGoal.isEmpty()) {
                goalHits = rescuedGoal;
                goalComps.clear();
                collectHitComponents(graph, goalHits, driving, strictStandardOnly, goalComps);
                intersects = hasComponentIntersection(startComps, goalComps);
            }
        }

        if (!intersects && !hasLearnedBridges) {
            return null;
        }

        // Restrict startHits and goalHits to mutually reachable components (unless Layer 3 learned bridges can cross)
        if (intersects) {
            startHits = filterHitsByComponents(graph, startHits, driving, strictStandardOnly, goalComps);
            goalHits = filterHitsByComponents(graph, goalHits, driving, strictStandardOnly, startComps);
        }
        if (startHits.isEmpty() || goalHits == null || goalHits.isEmpty()) {
            return null;
        }

        // Compute admissible heuristic bounding box across all goalHits (tight point for POINT, bbox for ROAD_CORRIDOR)
        double hMinX = Double.POSITIVE_INFINITY, hMaxX = Double.NEGATIVE_INFINITY;
        double hMinY = Double.POSITIVE_INFINITY, hMaxY = Double.NEGATIVE_INFINITY;
        double hMinZ = Double.POSITIVE_INFINITY, hMaxZ = Double.NEGATIVE_INFINITY;
        if (usingRoadCorridor) {
            for (NearestEdgeHit gh : goalHits) {
                if (gh.projX() < hMinX) hMinX = gh.projX();
                if (gh.projX() > hMaxX) hMaxX = gh.projX();
                if (gh.projY() < hMinY) hMinY = gh.projY();
                if (gh.projY() > hMaxY) hMaxY = gh.projY();
                if (gh.projZ() < hMinZ) hMinZ = gh.projZ();
                if (gh.projZ() > hMaxZ) hMaxZ = gh.projZ();
            }
        } else {
            hMinX = hMaxX = gx;
            hMinY = hMaxY = gy;
            hMinZ = hMaxZ = gz;
        }

        // Check trivial same-edge direct route:
        RoadPlan bestSingleEdgePlan = null;
        double bestSingleEdgeCost = Double.POSITIVE_INFINITY;
        for (NearestEdgeHit sh : startHits) {
            RoadEdge se = sh.edge();
            if (!isEdgeAllowed(se, driving, strictStandardOnly)) continue;
            double mlMul = ml.edgePenaltyMultiplier(se.id());
            boolean penalizedSingle = (driving && !prefs.allowOffroadWheels() && se.passability() == Passability.DRIVABLE_OFFROAD)
                    || (tollEdges != null && tollEdges.contains(se.id()))
                    || mlMul > 1.05;
            for (NearestEdgeHit gh : goalHits) {
                if (sh.edgeIndex() == gh.edgeIndex()) {
                    boolean omitStart = startUnknownY || Math.abs(sh.dy()) > MAX_SNAP_DY || sh.dist2d() > MAX_ROAD_SNAP_M;
                    boolean omitGoal = usingRoadCorridor || goalUnknownY || Math.abs(gh.dy()) > MAX_SNAP_DY || gh.dist2d() > MAX_ROAD_SNAP_M;
                    RoadPlan sp = buildSingleEdgeRoadPlan(sh, gh, sx, sy, sz, omitStart, gx, gy, gz, omitGoal, driving, prefs);
                    if (!penalizedSingle) {
                        return sp;
                    }
                    double startAcc = (omitStart || sh.dist2d() <= ON_ROAD_DIRECT_SNAP_M) ? 0.0 : connectorTimeSec(sh.dist3d());
                    double goalAcc = (omitGoal || gh.dist2d() <= ON_ROAD_DIRECT_SNAP_M) ? 0.0 : connectorTimeSec(gh.dist3d());
                    double segLen = se.lengthM() * Math.abs(gh.alongRatio() - sh.alongRatio());
                    double edgeSpd = edgeSpeedMps(se, driving, prefs);
                    double edgeMul = edgeCostMultiplier(se, driving, prefs, tollEdges, preferWideArterial) * mlMul;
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
        for (NearestEdgeHit gh : goalHits) {
            if (!isEdgeAllowed(gh.edge(), driving, strictStandardOnly)) continue;
            RoadEdge ge = gh.edge();
            double accessSec = (usingRoadCorridor || goalUnknownY || gh.dist2d() <= ON_ROAD_DIRECT_SNAP_M)
                    ? 0.0
                    : connectorTimeSec(gh.dist3d());
            double edgeSpd = edgeSpeedMps(ge, driving, prefs);
            double edgeCostMul = edgeCostMultiplier(ge, driving, prefs, tollEdges, preferWideArterial)
                    * ml.edgePenaltyMultiplier(ge.id());

            double dFrom = ge.lengthM() * gh.alongRatio();
            double dTo = ge.lengthM() * (1.0 - gh.alongRatio());

            addGoalAnchor(goalAnchors, ge.fromNode(), gh, false, dFrom, dFrom / edgeSpd + accessSec,
                    (dFrom / edgeSpd) * edgeCostMul + accessSec);
            addGoalAnchor(goalAnchors, ge.toNode(), gh, true, dTo, dTo / edgeSpd + accessSec,
                    (dTo / edgeSpd) * edgeCostMul + accessSec);
        }
        if (goalAnchors.isEmpty()) {
            return null;
        }

        // Heuristic speed upper bound (admissible for A*)
        double hMaxSpeed = driving ? 22.0 : 5.2;
        int realEdgeCount = graph.edges().size();
        List<MlWeightsOverlay.LearnedBridge> allBridges = ml.learnedBridges();
        Map<Integer, List<Integer>> bridgeArmsByFrom = null;
        if (hasLearnedBridges) {
            bridgeArmsByFrom = new HashMap<>(allBridges.size() * 4);
            for (int bi = 0; bi < allBridges.size(); bi++) {
                MlWeightsOverlay.LearnedBridge br = allBridges.get(bi);
                if (!driving || br.drivable()) {
                    bridgeArmsByFrom.computeIfAbsent(br.fromNodeId(), k -> new ArrayList<>(2))
                            .add((realEdgeCount + bi) * 2);
                    bridgeArmsByFrom.computeIfAbsent(br.toNodeId(), k -> new ArrayList<>(2))
                            .add((realEdgeCount + bi) * 2 + 1);
                }
            }
        }

        // Open-addressed primitive maps for Arm state: armId = edgeIdx * 2 + dir (0: from->to, 1: to->from)
        // Virtual learned bridges use edgeIdx = realEdgeCount + bridgeIdx, dir = 0.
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
            double edgeCostMul = edgeCostMultiplier(se, driving, prefs, tollEdges, preferWideArterial)
                    * ml.edgePenaltyMultiplier(se.id());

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
                double h = toN == null ? 0.0 : dist3dToBox(toN.x(), toN.y(), toN.z(), hMinX, hMaxX, hMinY, hMaxY, hMinZ, hMaxZ) / hMaxSpeed;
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
                double h = fromN == null ? 0.0 : dist3dToBox(fromN.x(), fromN.y(), fromN.z(), hMinX, hMaxX, hMinY, hMaxY, hMinZ, hMaxZ) / hMaxSpeed;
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
            boolean curIsBridge = curEdgeIdx >= realEdgeCount;
            boolean curForward = (cur.armId & 1) == 0;
            RoadEdge curEdge = curIsBridge ? null : graph.edgeByIndex(curEdgeIdx);
            double[] inDir = curEdge != null ? arrivalTangent(curEdge, curForward) : null;

            int aStart = graph.adjStart(cur.nodeId);
            int aEnd = graph.adjEnd(cur.nodeId);
            for (int ap = aStart; ap < aEnd; ap++) {
                int nextEdgeIdx = graph.adjEdge(ap);
                // Explicit U-turn ban: never immediately reverse back onto the same edge
                if (!curIsBridge && nextEdgeIdx == curEdgeIdx) {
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
                double turnPenaltySec = 0.0;
                if (inDir != null) {
                    double[] outDir = departureTangent(nextEdge, nextForward);
                    double turnDeg = angleDeg2d(inDir[0], inDir[1], outDir[0], outDir[1]);
                    if (driving && turnDeg >= 155.0 && (curEdge.isHighway() || nextEdge.isHighway())) {
                        continue; // forbid highway hairpin U-turns
                    }
                    if (turnDeg >= TURN_PENALTY_MIN_DEG) {
                        double turnBlocks = driving ? 45.0 : 10.0;
                        double baseSpd = driving ? 14.0 : 4.2;
                        turnPenaltySec = turnBlocks * (turnDeg / 90.0) / baseSpd;
                    }
                }

                double spd = edgeSpeedMps(nextEdge, driving, prefs);
                double rawTime = Math.max(0.1, nextEdge.lengthM()) / spd;
                double mul = edgeCostMultiplier(nextEdge, driving, prefs, tollEdges, preferWideArterial)
                        * ml.edgePenaltyMultiplier(nextEdge.id());
                double nextG = cur.g + rawTime * mul + turnPenaltySec;

                if (nextG < bestG.getOrInf(nextArm)) {
                    bestG.put(nextArm, nextG);
                    prevArmMap.put(nextArm, cur.armId);
                    NavNode nn = graph.nodeById(nextNodeId);
                    double h = nn == null ? 0.0 : dist3dToBox(nn.x(), nn.y(), nn.z(), hMinX, hMaxX, hMinY, hMaxY, hMinZ, hMaxZ) / hMaxSpeed;
                    double f = nextG + h;
                    if (f < bestGoalTotalCost) {
                        open.add(new ArmState(nextArm, nextNodeId, nextG, cur.etaSec + rawTime, f));
                    }
                }
            }

            // Layer 3: Expand verified learned micro-bridges (bidirectional) out of cur.nodeId
            if (bridgeArmsByFrom != null) {
                List<Integer> bList = bridgeArmsByFrom.get(cur.nodeId);
                if (bList != null) {
                    for (int nextArm : bList) {
                        int bi = (nextArm >>> 1) - realEdgeCount;
                        boolean fwd = (nextArm & 1) == 0;
                        MlWeightsOverlay.LearnedBridge br = allBridges.get(bi);
                        int nextNode = fwd ? br.toNodeId() : br.fromNodeId();
                        double spd = driving ? 9.0 : 3.8;
                        double rawTime = Math.max(0.5, br.lengthM()) / spd + 2.0;
                        double nextG = cur.g + rawTime * 1.15;
                        if (nextG < bestG.getOrInf(nextArm)) {
                            bestG.put(nextArm, nextG);
                            prevArmMap.put(nextArm, cur.armId);
                            NavNode nn = graph.nodeById(nextNode);
                            double h = nn == null ? 0.0 : dist3dToBox(nn.x(), nn.y(), nn.z(), hMinX, hMaxX, hMinY, hMaxY, hMinZ, hMaxZ) / hMaxSpeed;
                            double f = nextG + h;
                            if (f < bestGoalTotalCost) {
                                open.add(new ArmState(nextArm, nextNode, nextG, cur.etaSec + rawTime, f));
                            }
                        }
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
        boolean omitGoalChord = usingRoadCorridor || goalUnknownY
                || Math.abs(goalHit.dy()) > MAX_SNAP_DY || goalHit.dist2d() > MAX_ROAD_SNAP_M;
        return assembleRoadPlan(graph, armChain, startHit, goalHit, bestGoalAnchor.enterFromToNode,
                bestGoalAnchor.remDistM,
                sx, sy, sz, omitStartChord, gx, gy, gz, omitGoalChord, driving, bestGoalEta);
    }

    private static double dist3dToBox(
            double x, double y, double z,
            double minX, double maxX, double minY, double maxY, double minZ, double maxZ
    ) {
        double dx = x < minX ? (minX - x) : (x > maxX ? (x - maxX) : 0.0);
        double dy = y < minY ? (minY - y) : (y > maxY ? (y - maxY) : 0.0);
        double dz = z < minZ ? (minZ - z) : (z > maxZ ? (z - maxZ) : 0.0);
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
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

        int realEdgeCount = graph.edges().size();
        List<MlWeightsOverlay.LearnedBridge> allBridges = graph.mlWeights().learnedBridges();
        for (int i = 0; i < armChain.size(); i++) {
            int arm = armChain.get(i);
            int ei = arm >>> 1;
            if (ei >= realEdgeCount) {
                int bi = ei - realEdgeCount;
                boolean fwd = (arm & 1) == 0;
                if (bi >= 0 && bi < allBridges.size()) {
                    MlWeightsOverlay.LearnedBridge br = allBridges.get(bi);
                    NavNode toN = graph.nodeById(fwd ? br.toNodeId() : br.fromNodeId());
                    if (toN != null) {
                        appendPointIfDistinct(pts, toN.x(), toN.y(), toN.z());
                    }
                }
                continue;
            }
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

    static List<TurnInstruction> generateTurnInstructions(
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
    // Route Assembly, 12-Point Corridor Deduplication & Failure Diagnosis
    // =========================================================================

    static NavRoute buildRoute(String labelZh, String summaryZh, int transfers, List<NavLeg> legs) {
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

    static boolean isAllowedDirectFallback(double horizM, double absDy) {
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
    static boolean sameCorridor12Point(NavRoute a, NavRoute b) {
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
            double sx, double sy, double sz, boolean startUnknownY,
            NavTarget target,
            NavPreferences prefs,
            PlanDiagnostics diag
    ) {
        double gx = target.x();
        double gy = target.y();
        double gz = target.z();
        boolean driveOnly = prefs.profile() == TravelProfile.DRIVE_ONLY;
        TravelProfile checkProf = driveOnly ? TravelProfile.DRIVE_ONLY : TravelProfile.WALK_ONLY;
        List<NearestEdgeHit> sRoads = graph.findNearbyEdgesStrict(
                sx, sy, sz, checkProf, MAX_ROAD_SNAP_M, MAX_SNAP_DY, 1, startUnknownY, true);
        List<NearestEdgeHit> gRoads = graph.findNearbyEdgesStrict(
                gx, gy, gz, checkProf, MAX_ROAD_SNAP_M, MAX_SNAP_DY, 1, target.unknownY(), true);
        List<StationExit> sEx = graph.findExitsNear(sx, sy, sz, MAX_ROAD_SNAP_M);
        List<StationExit> gEx = graph.findExitsNear(gx, gy, gz, MAX_ROAD_SNAP_M);

        if (sRoads.isEmpty() && (driveOnly || (!diag.originInStation && sEx.isEmpty()))) {
            String hint = describeNearestUsableTarget(graph, sx, sy, sz, checkProf);
            return "起点附近 60 米内暂无同层连通道路" + (hint.isEmpty() ? "，请靠近主干道或车站出入口后再试" : ("，" + hint));
        }
        if (gRoads.isEmpty() && (driveOnly || (!diag.goalDirectStation && !diag.goalSnappedRoad && gEx.isEmpty()))) {
            String hint = describeNearestUsableTarget(graph, gx, gy, gz, checkProf);
            return "目的地附近 60 米内暂无同层连通道路" + (hint.isEmpty() ? "，请将终点移至路面或车站出入口附近" : ("，" + hint));
        }
        if (driveOnly) {
            RoadPlan walkCheck = planRoadAStar(graph, sx, sy, sz, startUnknownY, target, false, prefs, null, false, false);
            if (walkCheck != null) {
                return "两地之间仅存在步行阶梯或窄径，普通车辆无法通行，可切换为「纯步行」或「驾车+公交」";
            }
            return "起终点之间暂无可直达的地面车行道路，建议切换为「驾车+公交」跨区出行";
        }
        if (prefs.profile().isTransitProfile()) {
            if (!prefs.allowsAnyTransitMode()) {
                return "当前已避开所有公共交通方式，且两地暂无可直达地面道路，请取消部分避开项后再试";
            }
            // Truthful diagnostic: ONLY blame avoidance settings if an unfiltered transit path ACTUALLY exists!
            List<String> avoided = new ArrayList<>();
            if (prefs.avoidHsr()) avoided.add("高铁");
            if (prefs.avoidAirplane()) avoided.add("飞机");
            if (prefs.avoidMetro()) avoided.add("地铁");
            if (prefs.avoidLightRail()) avoided.add("轻轨");
            if (prefs.avoidBus()) avoided.add("公交");
            if (prefs.avoidBoat()) avoided.add("轮渡");
            if (prefs.avoidCableCar()) avoided.add("缆车");
            if (!avoided.isEmpty()) {
                boolean leastWalk = prefs.profile() == TravelProfile.WALK_PLUS_TRANSIT;
                if (RaptorTransitRouter.hasAnyUnfilteredTransitPath(graph, sx, sy, sz, startUnknownY, target, leastWalk)) {
                    return "按当前避开偏好（不坐" + String.join("、", avoided)
                            + "）暂未找到可行换乘线路，建议取消部分避开项后再试";
                }
            }
            if (diag.originReachableStations == 0) {
                String hint = describeNearestConnectedTarget(graph, sx, sy, sz, TravelProfile.WALK_ONLY);
                return "起点周边道路暂未与附近车站连通" + (hint.isEmpty() ? "，请靠近主干道或车站出入口后再试" : ("，" + hint));
            }
            if (diag.goalReachableStations == 0) {
                String hint = describeNearestConnectedTarget(graph, gx, gy, gz, TravelProfile.WALK_ONLY);
                return "目的地周边道路暂未与附近车站连通" + (hint.isEmpty() ? "，请尝试选择邻近车站或主干道" : ("，" + hint));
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

    static double edgeSpeedMps(RoadEdge e, boolean driving, NavPreferences prefs) {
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

    static double edgeCostMultiplier(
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

    static double fareControlEntrySec(FareControl fc) {
        return switch (fc) {
            case GATED -> 20.0;
            case VALIDATOR_ONLY -> 12.0;
            case GATELESS -> 8.0;
        };
    }

    static double fareControlExitSec(FareControl fc) {
        return switch (fc) {
            case GATED -> 14.0;
            case VALIDATOR_ONLY -> 8.0;
            case GATELESS -> 5.0;
        };
    }

    static String gatePromptShort(FareControl fc) {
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

    static void appendFullEdgePolyline(List<double[]> out, RoadEdge e, boolean forward) {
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

    static void appendSlicedEdgePolyline(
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

    static void appendPointIfDistinct(List<double[]> out, double x, double y, double z) {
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

    static String primaryRoadName(List<EdgeSpan> spans) {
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

    static double computePolylineLength(List<double[]> pts) {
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

    static String stationLabelZh(String name) {
        if (name == null || name.isEmpty()) return "车站";
        return name.endsWith("站") ? name : name + "站";
    }

    static String formatSummary(double distM, double durSec, String tag) {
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

    private static final class PlanDiagnostics {
        boolean originInStation;
        boolean originSnappedRoad;
        int originReachableStations;
        boolean goalDirectStation;
        boolean goalSnappedRoad;
        int goalReachableStations;
    }

    private record CandidateHolder(String labelZh, NavRoute route, Set<Long> transitRouteIds) {}
    record EdgeSpan(RoadEdge edge, int startPt, int endPt) {}
    record RoadPlan(List<double[]> polylineXyz, List<Integer> edgeIndices, List<EdgeSpan> spans,
                    double distanceM, double durationSec) {}
    private record GoalAnchor(NearestEdgeHit hit, boolean enterFromToNode, double remDistM,
                              double remEtaSec, double remCostSec) {}
    private record ArmState(int armId, int nodeId, double g, double etaSec, double f) {}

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
