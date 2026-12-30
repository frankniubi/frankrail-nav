package ai.frankrail.nav.core;

import java.util.ArrayList;
import java.util.List;

/**
 * Stateful live navigation guidance session.
 *
 * Features:
 * - TurnCursor monotonic frontier (MIT-inspired) so passed turns never flicker back.
 * - Exposes live {@link #nextTurn()} and {@link #turnAfterNext()} cursors (P0-2).
 * - Dual-threshold hysteresis wrong-way detection (>=135 deg enter, <=100 deg exit, sustained).
 * - Speed-adaptive turn lookahead ({@code clamp(speed*12, 120, 300)}) &amp; amber threshold ({@code clamp(speed*5, 35, 110)}) (P1-2).
 * - Actual-edge current road name lookup without falling back to trip's primary road (P0-7).
 * - Road-end detection for drive-to-station-exit arrivals with 3s parked completion (P0-8).
 * - Windowed polyline projection to prevent cross-projection jumps (P2).
 * - 5-stage multi-modal auto-transition with gate-aware Stage 2 prompts (GATED / VALIDATOR_ONLY / GATELESS).
 */
public final class NavSession {

    private static final double ARRIVAL_RADIUS_M = 10.0;
    private static final double ROAD_END_TRIGGER_RADIUS_M = 12.0;
    private static final long ROAD_END_STAND_MS = 3000L;
    private static final double OFF_ROUTE_ENTER_M = 22.0;
    private static final double OFF_ROUTE_EXIT_M = 18.0;
    private static final long OFF_ROUTE_DEBOUNCE_MS = 2000L;
    private static final long OFF_ROUTE_NOTICE_MS = 700L;

    private static final double WRONG_WAY_ENTER_DEG = 135.0;
    private static final double WRONG_WAY_EXIT_DEG = 100.0;
    private static final int WRONG_WAY_MIN_TICKS = 4;

    private static final double TURN_PASSED_SLACK_M = 2.5;
    private static final double TURN_TAKEN_ARC_DEG = 45.0;
    private static final double CHEVRON_Y_OFFSET = 1.8;
    private static final long MISSED_TRAIN_NOTICE_MS = 12_000L;

    private List<NavRoute> candidates;
    private int activeIndex;
    private NavPreferences prefs;
    private boolean paused;
    private HudStyle hudStyle;
    private String destNameZh;
    private NavGraph graph;

    // P1.2: Locked boarding station & missed-train roll-forward state
    private LockedTransitLeg lockedTransitLeg;
    private Integer lastObservedDepartureSec;
    private int missedTrainCount;
    private long missedNoticeUntilMs;
    private boolean lockedRouteNoRemainingService;

    // Live progression & TurnCursor state
    private int currentLegIndex;
    private NavStage stage;
    private double takenThroughM = Double.NaN;
    private int lastCueTurnIndex = -1;
    private boolean arrived;
    private TurnInstruction currentNextTurn;
    private TurnInstruction currentTurnAfterNext;
    private double lastProjectedTravelledM = Double.NaN;
    private int lastProjectedSegIndex = 0;

    // Cached road-end detection state (P0-8)
    private NavLeg cachedRoadEndLeg;
    private NavGraph cachedRoadEndGraph;
    private int roadEndVertexIdx = -1;
    private double roadEndDistM = Double.NaN;
    private boolean atRoadEnd;
    private double roadEndWalkRemainingM = 0.0;
    private long roadEndStandSinceMs = -1L;

    // Hysteresis wrong-way & off-route debounce
    private boolean wrongWayActive;
    private int wrongWayTicks;
    private long offRouteSinceMs = -1L;

    private NavGuidanceSnapshot lastSnapshot = NavGuidanceSnapshot.inactive();

    public NavSession(
            List<NavRoute> candidates,
            int activeIndex,
            NavPreferences prefs,
            HudStyle hudStyle,
            String destNameZh,
            NavGraph graph
    ) {
        this.candidates = candidates == null ? List.of() : List.copyOf(candidates);
        this.activeIndex = clampIndex(activeIndex, this.candidates.size());
        this.prefs = prefs == null ? NavPreferences.defaults() : prefs;
        this.hudStyle = hudStyle == null ? HudStyle.STANDARD : hudStyle;
        this.destNameZh = (destNameZh == null || destNameZh.isBlank()) ? "目的地" : destNameZh.trim();
        this.graph = graph;
        resetProgression();
    }

    public NavSession(
            List<NavRoute> candidates,
            int activeIndex,
            NavPreferences prefs,
            HudStyle hudStyle,
            String destNameZh
    ) {
        this(candidates, activeIndex, prefs, hudStyle, destNameZh, null);
    }

    public NavSession(List<NavRoute> candidates, NavPreferences prefs, String destNameZh) {
        this(candidates, 0, prefs, HudStyle.STANDARD, destNameZh, null);
    }

    public NavSession(List<NavRoute> candidates, NavPreferences prefs) {
        this(candidates, 0, prefs, HudStyle.STANDARD, "目的地", null);
    }

    public void setGraph(NavGraph graph) {
        this.graph = graph;
        if (this.graph != null && this.lockedTransitLeg != null && this.lockedTransitLeg.boardPlatformName().isEmpty()) {
            NavRoute r = activeRoute();
            if (r != null && this.lockedTransitLeg.legIndex() >= 0 && this.lockedTransitLeg.legIndex() < r.legs().size()) {
                LockedTransitLeg enriched = LockedTransitLeg.fromLeg(
                        r.legs().get(this.lockedTransitLeg.legIndex()), this.lockedTransitLeg.legIndex(), this.graph);
                if (enriched != null) {
                    this.lockedTransitLeg = enriched
                            .withMissedCount(this.lockedTransitLeg.missedCount())
                            .withNoRemainingService(this.lockedTransitLeg.noRemainingService());
                }
            }
        }
    }

    public NavGraph graph() {
        return graph;
    }

    public List<NavRoute> candidates() {
        return candidates;
    }

    public int activeIndex() {
        return activeIndex;
    }

    public NavRoute activeRoute() {
        if (candidates.isEmpty() || activeIndex < 0 || activeIndex >= candidates.size()) {
            return null;
        }
        return candidates.get(activeIndex);
    }

    public int currentLegIndex() {
        return currentLegIndex;
    }

    /** P1.2: Currently locked boarding station &amp; transit leg, or {@code null} on non-transit/post-alight legs. */
    public LockedTransitLeg lockedTransitLeg() {
        return lockedTransitLeg;
    }

    public int missedTrainCount() {
        return missedTrainCount;
    }

    public boolean hasMissedTrainNotice(long nowMillis) {
        return missedTrainCount > 0 && nowMillis < missedNoticeUntilMs;
    }

    public boolean isLockedRouteNoRemainingService() {
        return lockedRouteNoRemainingService;
    }

    /**
     * P1.2: Replaces ONLY a single leg (typically the road/walk access leg before a locked boarding station)
     * without disturbing the locked boarding station, transit legs, or egress legs.
     */
    public boolean replaceLeg(int legIndex, NavLeg replacement) {
        NavRoute current = activeRoute();
        if (current == null || replacement == null || legIndex < 0 || legIndex >= current.legs().size()) {
            return false;
        }
        List<NavLeg> newLegs = new ArrayList<>(current.legs());
        newLegs.set(legIndex, replacement);

        double totalDist = 0.0;
        double totalDur = 0.0;
        int transitCount = 0;
        List<double[]> mapPts = new ArrayList<>();
        for (NavLeg l : newLegs) {
            totalDist += l.distanceM();
            totalDur += l.durationSec();
            if (l.kind() == NavLeg.LegKind.TRANSIT) {
                transitCount++;
            }
            List<double[]> pts = l.kind() == NavLeg.LegKind.TRANSIT
                    ? l.polylineXyz()
                    : RoadCurve.smooth3d(l.polylineXyz(), 1.25, 1.5, 4);
            double modeOrd = l.kind().ordinal();
            double color = l.colorRgb();
            for (double[] p : pts) {
                if (p.length >= 3) {
                    mapPts.add(new double[]{p[0], p[1], p[2], modeOrd, color});
                }
            }
        }

        NavRoute updated = new NavRoute(
                current.labelZh(), current.summaryZh(),
                totalDist, totalDur, Math.max(0, transitCount - 1),
                newLegs, mapPts
        );
        List<NavRoute> nextCands = new ArrayList<>(candidates);
        nextCands.set(activeIndex, updated);
        this.candidates = List.copyOf(nextCands);
        if (legIndex == currentLegIndex) {
            resetLegCursor();
        }
        return true;
    }

    /**
     * P1.2: Off-route replanning BEFORE boarding — replaces ONLY the road/walk access leg to the
     * SAME locked boarding station, NEVER switching stations!
     * Returns {@code false} if already boarded or if no locked transit leg exists.
     */
    public boolean replanAccessLegToLockedStation(
            NavGraph activeGraph,
            double px, double py, double pz,
            boolean preferDriving
    ) {
        if (lockedTransitLeg == null || lockedTransitLeg.entryExit() == null) {
            return false;
        }
        if (currentLegIndex >= lockedTransitLeg.legIndex() || stage == NavStage.ON_BOARD) {
            return false;
        }
        NavGraph g = activeGraph != null ? activeGraph : this.graph;
        if (g == null) {
            return false;
        }
        NavLeg newAccess = NavRouter.planAccessLegToExit(
                g, px, py, pz, lockedTransitLeg.entryExit(), preferDriving, prefs
        );
        if (newAccess == null) {
            return false;
        }
        return replaceLeg(currentLegIndex, newAccess);
    }

    /**
     * P1.2: Advances to the next departure for the SAME locked route &amp; platform when the player
     * misses a train (countdown jumps back up to the next headway) or flags no remaining service.
     * NEVER switches boarding stations!
     */
    public boolean observeLockedDeparture(Integer nextDepartureSec, boolean noRemainingService, long nowMillis) {
        if (lockedTransitLeg == null || stage == NavStage.ON_BOARD) {
            return false;
        }
        if (noRemainingService || (nextDepartureSec != null && nextDepartureSec < 0)) {
            this.lockedRouteNoRemainingService = true;
            this.lockedTransitLeg = this.lockedTransitLeg.withNoRemainingService(true);
            return false;
        }
        if (nextDepartureSec == null) {
            return false;
        }
        this.lockedRouteNoRemainingService = false;
        if (this.lockedTransitLeg.noRemainingService()) {
            this.lockedTransitLeg = this.lockedTransitLeg.withNoRemainingService(false);
        }
        boolean rolledForward = false;
        if (lastObservedDepartureSec != null && lastObservedDepartureSec <= 15 && nextDepartureSec > lastObservedDepartureSec + 15) {
            // Previous train departed before player boarded -> roll forward to SAME route/platform next train!
            this.missedTrainCount++;
            this.missedNoticeUntilMs = nowMillis + MISSED_TRAIN_NOTICE_MS;
            this.lockedTransitLeg = this.lockedTransitLeg.withMissedCount(this.missedTrainCount);
            rolledForward = true;
        }
        this.lastObservedDepartureSec = nextDepartureSec;
        return rolledForward;
    }

    public TurnInstruction nextTurn() {
        return currentNextTurn;
    }

    public TurnInstruction turnAfterNext() {
        return currentTurnAfterNext;
    }

    public double lastTravelledM() {
        return Double.isNaN(lastProjectedTravelledM) ? 0.0 : lastProjectedTravelledM;
    }

    public int lastProjectedSegIndex() {
        return lastProjectedSegIndex;
    }

    public int roadEndVertexIndex() {
        return roadEndVertexIdx;
    }

    public double roadEndDistM() {
        return roadEndDistM;
    }

    public boolean isAtRoadEnd() {
        return atRoadEnd;
    }

    public double roadEndWalkRemainingM() {
        return roadEndWalkRemainingM;
    }

    public boolean isOffRoutePending(long nowMillis) {
        return offRouteSinceMs > 0L && (nowMillis - offRouteSinceMs) >= OFF_ROUTE_NOTICE_MS;
    }

    /** Speed-adaptive turn prompt window: {@code clamp(speed * 12, 120, 300)} (P1-2). */
    public static double approachThresholdM(double speedMps) {
        return clamp(Math.max(0.0, speedMps) * 12.0, 120.0, 300.0);
    }

    /** Speed-adaptive amber urgency threshold: {@code clamp(speed * 5, 35, 110)} (P1-2). */
    public static double amberThresholdM(double speedMps) {
        return clamp(Math.max(0.0, speedMps) * 5.0, 35.0, 110.0);
    }

    public NavPreferences prefs() {
        return prefs;
    }

    public void setPrefs(NavPreferences prefs) {
        this.prefs = prefs == null ? NavPreferences.defaults() : prefs;
    }

    public boolean isPaused() {
        return paused;
    }

    public HudStyle hudStyle() {
        return hudStyle;
    }

    public void setHudStyle(HudStyle hudStyle) {
        this.hudStyle = hudStyle == null ? HudStyle.STANDARD : hudStyle;
    }

    public String destNameZh() {
        return destNameZh;
    }

    public void setDestNameZh(String destNameZh) {
        this.destNameZh = (destNameZh == null || destNameZh.isBlank()) ? "目的地" : destNameZh.trim();
    }

    public NavGuidanceSnapshot lastSnapshot() {
        return lastSnapshot;
    }

    public void togglePause() {
        setPaused(!this.paused);
    }

    public void setPaused(boolean p) {
        this.paused = p;
        if (p) {
            this.offRouteSinceMs = -1L;
            this.roadEndStandSinceMs = -1L;
        }
    }

    public int cycleRoute() {
        if (candidates.isEmpty()) {
            return 0;
        }
        int next = (activeIndex + 1) % candidates.size();
        selectRoute(next);
        return activeIndex;
    }

    public void selectRoute(int idx) {
        if (candidates.isEmpty()) {
            this.activeIndex = 0;
            return;
        }
        int clamped = clampIndex(idx, candidates.size());
        if (clamped == this.activeIndex) {
            return;
        }
        this.activeIndex = clamped;
        resetProgression();
    }

    public void replaceRoutes(List<NavRoute> newRoutes) {
        this.candidates = newRoutes == null ? List.of() : List.copyOf(newRoutes);
        this.activeIndex = 0;
        this.paused = false;
        resetProgression();
    }

    private void resetProgression() {
        this.currentLegIndex = 0;
        this.takenThroughM = Double.NaN;
        this.lastCueTurnIndex = -1;
        this.arrived = false;
        this.currentNextTurn = null;
        this.currentTurnAfterNext = null;
        this.lastProjectedTravelledM = Double.NaN;
        this.lastProjectedSegIndex = 0;
        this.cachedRoadEndLeg = null;
        this.cachedRoadEndGraph = null;
        this.roadEndVertexIdx = -1;
        this.roadEndDistM = Double.NaN;
        this.atRoadEnd = false;
        this.roadEndWalkRemainingM = 0.0;
        this.roadEndStandSinceMs = -1L;
        this.wrongWayActive = false;
        this.wrongWayTicks = 0;
        this.offRouteSinceMs = -1L;
        this.stage = initialStageForRoute(activeRoute());
        this.lockedTransitLeg = findNextLockedTransitLeg(activeRoute(), 0, this.graph);
        this.lastObservedDepartureSec = null;
        this.missedTrainCount = 0;
        this.missedNoticeUntilMs = 0L;
        this.lockedRouteNoRemainingService = false;
    }

    private static LockedTransitLeg findNextLockedTransitLeg(NavRoute route, int fromLegIdx, NavGraph graph) {
        if (route == null || route.legs().isEmpty()) {
            return null;
        }
        for (int i = Math.max(0, fromLegIdx); i < route.legs().size(); i++) {
            NavLeg l = route.legs().get(i);
            if (l.kind() == NavLeg.LegKind.TRANSIT) {
                return LockedTransitLeg.fromLeg(l, i, graph);
            }
        }
        return null;
    }

    private static NavStage initialStageForRoute(NavRoute route) {
        if (route == null || route.legs().isEmpty()) {
            return NavStage.ARRIVED;
        }
        List<NavLeg> legs = route.legs();
        boolean hasTransit = false;
        for (NavLeg l : legs) {
            if (l.kind() == NavLeg.LegKind.TRANSIT) {
                hasTransit = true;
                break;
            }
        }
        NavLeg first = legs.get(0);
        if (first.kind() == NavLeg.LegKind.TRANSIT) {
            return NavStage.ENTERING_STATION;
        }
        if (hasTransit) {
            return first.kind() == NavLeg.LegKind.DRIVE ? NavStage.DRIVING_TO_EXIT : NavStage.WALKING_DIRECT;
        }
        return first.kind() == NavLeg.LegKind.DRIVE ? NavStage.DRIVING_DIRECT : NavStage.WALKING_DIRECT;
    }

    public NavGuidanceSnapshot update(
            double px, double py, double pz,
            float playerYawDeg,
            double speedMps,
            boolean inVehicle,
            Long ridingMtrRouteId,
            Long nextMtrPlatformId,
            Integer nextDepartureSec,
            long nowMillis
    ) {
        return update(px, py, pz, playerYawDeg, speedMps, inVehicle,
                ridingMtrRouteId, nextMtrPlatformId, nextDepartureSec, null, nowMillis);
    }

    public NavGuidanceSnapshot update(
            double px, double py, double pz,
            float playerYawDeg,
            double speedMps,
            boolean inVehicle,
            Long ridingMtrRouteId,
            Long nextMtrPlatformId,
            Integer nextDepartureSec,
            Long currentMtrStationId,
            long nowMillis
    ) {
        NavRoute route = activeRoute();
        if (route == null || route.legs().isEmpty()) {
            lastSnapshot = NavGuidanceSnapshot.inactive();
            return lastSnapshot;
        }

        List<NavLeg> legs = route.legs();
        double[] finalDest = routeDestinationXyz(route);

        // Paused state
        if (paused) {
            NavLeg curLeg = legs.get(Math.min(currentLegIndex, legs.size() - 1));
            lastSnapshot = new NavGuidanceSnapshot(
                    true, true, stage, TurnAction.STRAIGHT,
                    "导航已暂停",
                    "目的地：" + destNameZh + " · 按继续键恢复引导",
                    0.0,
                    lastSnapshot.remainingDistanceM() > 0 ? lastSnapshot.remainingDistanceM() : route.totalDistanceM(),
                    lastSnapshot.remainingSec() > 0 ? lastSnapshot.remainingSec() : route.totalDurationSec(),
                    activeIndex, candidates.size(),
                    curLeg.colorRgb(), destNameZh,
                    false, false, false,
                    lastSnapshot.passedPointIndex(),
                    List.of(), null, ""
            );
            return lastSnapshot;
        }

        // Already arrived
        if (arrived) {
            currentNextTurn = null;
            currentTurnAfterNext = null;
            lastSnapshot = new NavGuidanceSnapshot(
                    true, false, NavStage.ARRIVED, TurnAction.ARRIVE,
                    "已到达 " + destNameZh,
                    "本次导航已完成",
                    0.0, 0.0, 0.0,
                    activeIndex, candidates.size(),
                    0x10B981, destNameZh,
                    false, false, false,
                    Math.max(0, route.smoothedMapPoints().size() - 1),
                    List.of(), null, ""
            );
            return lastSnapshot;
        }

        // Global 10m arrival check (always on final leg, and on any leg when on foot / stopped right at finalDest)
        if (finalDest != null && (currentLegIndex >= legs.size() - 1 || (!inVehicle && speedMps < 5.0))) {
            double distFinal3d = NavRouter.dist3d(px, py, pz, finalDest[0], finalDest[1], finalDest[2]);
            double distFinal2d = Math.hypot(px - finalDest[0], pz - finalDest[2]);
            double dyFinal = Math.abs(py - finalDest[1]);
            if (distFinal3d <= ARRIVAL_RADIUS_M || (distFinal2d <= ARRIVAL_RADIUS_M && dyFinal <= 6.0)) {
                return markArrivedNow(route);
            }
        }

        // Evaluate automatic stage & leg transitions
        advanceMultiModalStages(legs, px, py, pz, speedMps, inVehicle,
                ridingMtrRouteId, nextMtrPlatformId, nextDepartureSec, currentMtrStationId);

        // P1.2: Track live departure roll-forward for the locked boarding station (never switching stations!)
        if (lockedTransitLeg != null && stage != NavStage.ON_BOARD && nextDepartureSec != null) {
            observeLockedDeparture(nextDepartureSec, nextDepartureSec < 0, nowMillis);
        }

        NavLeg leg = legs.get(Math.min(currentLegIndex, legs.size() - 1));
        if (leg.kind() == NavLeg.LegKind.TRANSIT) {
            currentNextTurn = null;
            currentTurnAfterNext = null;
            atRoadEnd = false;
            roadEndStandSinceMs = -1L;
            lastSnapshot = buildTransitSnapshot(route, legs, leg, px, py, pz,
                    ridingMtrRouteId, nextMtrPlatformId, nextDepartureSec, currentMtrStationId, nowMillis);
        } else {
            lastSnapshot = buildRoadSnapshot(route, legs, leg, finalDest, px, py, pz, playerYawDeg, speedMps, nowMillis);
        }
        return lastSnapshot;
    }

    private NavGuidanceSnapshot markArrivedNow(NavRoute route) {
        arrived = true;
        stage = NavStage.ARRIVED;
        currentNextTurn = null;
        currentTurnAfterNext = null;
        atRoadEnd = false;
        roadEndStandSinceMs = -1L;
        lastSnapshot = new NavGuidanceSnapshot(
                true, false, NavStage.ARRIVED, TurnAction.ARRIVE,
                "已到达 " + destNameZh,
                "欢迎到达目的地",
                0.0, 0.0, 0.0,
                activeIndex, candidates.size(),
                0x10B981, destNameZh,
                false, true, true,
                Math.max(0, route.smoothedMapPoints().size() - 1),
                List.of(), null, ""
        );
        return lastSnapshot;
    }

    private void advanceMultiModalStages(
            List<NavLeg> legs,
            double px, double py, double pz,
            double speedMps,
            boolean inVehicle,
            Long ridingMtrRouteId,
            Long nextMtrPlatformId,
            Integer nextDepartureSec,
            Long currentMtrStationId
    ) {
        if (currentLegIndex >= legs.size()) {
            currentLegIndex = legs.size() - 1;
        }
        NavLeg leg = legs.get(currentLegIndex);
        boolean hasNextTransit = (currentLegIndex + 1 < legs.size())
                && legs.get(currentLegIndex + 1).kind() == NavLeg.LegKind.TRANSIT;

        // If player is already riding a transit leg's MTR route, jump straight to ON_BOARD on that leg!
        if (ridingMtrRouteId != null) {
            for (int i = currentLegIndex; i < legs.size(); i++) {
                NavLeg cand = legs.get(i);
                if (cand.kind() == NavLeg.LegKind.TRANSIT && cand.routeId() == ridingMtrRouteId) {
                    if (currentLegIndex != i || stage != NavStage.ON_BOARD) {
                        currentLegIndex = i;
                        stage = NavStage.ON_BOARD;
                        resetLegCursor();
                    }
                    return;
                }
            }
        }

        if (leg.kind() != NavLeg.LegKind.TRANSIT) {
            if (hasNextTransit) {
                NavLeg nextTransit = legs.get(currentLegIndex + 1);
                StationExit ex = leg.entryExit() != null ? leg.entryExit() : nextTransit.entryExit();
                long boardStId = resolveTransitBoardStationId(nextTransit, ex);
                double[] nextBoardPos = resolveBoardPlatformPos(nextTransit);

                boolean slowOrOnFoot = !inVehicle || speedMps < 3.0;
                boolean nearPlannedExit = false;
                if (ex != null) {
                    double d2 = Math.hypot(px - ex.x(), pz - ex.z());
                    double dy = Math.abs(py - ex.y());
                    nearPlannedExit = d2 <= 18.0 && dy <= 10.0 && (slowOrOnFoot || d2 <= 10.0);
                }
                boolean insideBoardStationLive = slowOrOnFoot
                        && currentMtrStationId != null && currentMtrStationId != 0L
                        && boardStId != 0L && currentMtrStationId == boardStId;
                boolean insideBoardStationGraph = slowOrOnFoot
                        && graph != null && boardStId != 0L
                        && graph.isPlayerInsideStationArea(px, py, pz, boardStId);
                boolean nearBoardPlatform = false;
                boolean atBoardPlatformNow = false;
                if (nextBoardPos != null) {
                    double platH = Math.hypot(px - nextBoardPos[0], pz - nextBoardPos[2]);
                    double platDy = Math.abs(py - nextBoardPos[1]);
                    nearBoardPlatform = slowOrOnFoot && platH <= 32.0 && platDy <= 12.0;
                    atBoardPlatformNow = slowOrOnFoot && platH <= 18.0 && platDy <= PlatformGuidanceInfo.LEVEL_DY_THRESHOLD;
                }

                if (nearPlannedExit || insideBoardStationLive || insideBoardStationGraph || nearBoardPlatform) {
                    currentLegIndex++;
                    stage = atBoardPlatformNow ? NavStage.WAITING_PLATFORM : NavStage.ENTERING_STATION;
                    resetLegCursor();
                    return;
                }
                stage = (leg.kind() == NavLeg.LegKind.DRIVE) ? NavStage.DRIVING_TO_EXIT : NavStage.WALKING_DIRECT;
            } else {
                boolean afterTransit = currentLegIndex > 0
                        && legs.get(currentLegIndex - 1).kind() == NavLeg.LegKind.TRANSIT;
                if (afterTransit) {
                    stage = NavStage.WALKING_FROM_EXIT;
                } else {
                    stage = (leg.kind() == NavLeg.LegKind.DRIVE) ? NavStage.DRIVING_DIRECT : NavStage.WALKING_DIRECT;
                }
            }
            return;
        }

        // Currently on a TRANSIT leg: ENTERING_STATION -> WAITING_PLATFORM -> ON_BOARD -> next leg
        double[] boardPos = resolveBoardPlatformPos(leg);
        double[] alightPos = leg.polylineXyz().isEmpty() ? null : leg.polylineXyz().get(leg.polylineXyz().size() - 1);
        StationExit alightEx = leg.alightExit();

        if (stage != NavStage.ENTERING_STATION && stage != NavStage.WAITING_PLATFORM && stage != NavStage.ON_BOARD) {
            stage = NavStage.ENTERING_STATION;
        }

        if (stage == NavStage.ENTERING_STATION) {
            if (boardPos != null) {
                double horiz = Math.hypot(px - boardPos[0], pz - boardPos[2]);
                double dy = boardPos[1] - py;
                if (horiz <= 18.0 && Math.abs(dy) <= PlatformGuidanceInfo.LEVEL_DY_THRESHOLD) {
                    stage = NavStage.WAITING_PLATFORM;
                }
            }
        }

        if (stage == NavStage.WAITING_PLATFORM) {
            if (boardPos != null && leg.polylineXyz().size() >= 2) {
                double dBoard = Math.hypot(px - boardPos[0], pz - boardPos[2]);
                if (dBoard > 45.0 && speedMps >= 7.0) {
                    stage = NavStage.ON_BOARD;
                }
            }
        }

        if (stage == NavStage.ON_BOARD) {
            boolean nearAlightPlat = alightPos != null
                    && Math.hypot(px - alightPos[0], pz - alightPos[2]) <= 65.0;
            boolean nearAlightExit = alightEx != null
                    && Math.hypot(px - alightEx.x(), pz - alightEx.z()) <= 35.0;
            boolean dismounted = (ridingMtrRouteId == null || ridingMtrRouteId != leg.routeId());

            if (dismounted && (nearAlightExit || (nearAlightPlat && speedMps < 5.0))) {
                if (currentLegIndex + 1 < legs.size()) {
                    currentLegIndex++;
                    NavLeg next = legs.get(currentLegIndex);
                    stage = (next.kind() == NavLeg.LegKind.TRANSIT)
                            ? NavStage.ENTERING_STATION
                            : NavStage.WALKING_FROM_EXIT;
                    resetLegCursor();
                    // P1.2: Advance lock to next transit leg (transfer) or clear cleanly on final walk!
                    this.lockedTransitLeg = findNextLockedTransitLeg(activeRoute(), currentLegIndex, this.graph);
                    this.lastObservedDepartureSec = null;
                    this.missedTrainCount = 0;
                    this.missedNoticeUntilMs = 0L;
                    this.lockedRouteNoRemainingService = false;
                }
            }
        }
    }

    private void resetLegCursor() {
        takenThroughM = Double.NaN;
        lastCueTurnIndex = -1;
        offRouteSinceMs = -1L;
        lastProjectedTravelledM = Double.NaN;
        lastProjectedSegIndex = 0;
        currentNextTurn = null;
        currentTurnAfterNext = null;
        atRoadEnd = false;
        roadEndStandSinceMs = -1L;
    }

    private NavGuidanceSnapshot buildRoadSnapshot(
            NavRoute route,
            List<NavLeg> legs,
            NavLeg leg,
            double[] finalDest,
            double px, double py, double pz,
            float playerYawDeg,
            double speedMps,
            long nowMillis
    ) {
        List<double[]> poly = leg.polylineXyz();
        PolylineProjection proj = projectOntoPolylineWindowed(poly, px, py, pz, lastProjectedTravelledM);
        lastProjectedTravelledM = proj.travelledM;
        lastProjectedSegIndex = proj.segIndex;

        // Compute remaining distance & duration across current leg + future legs
        double remLegDist = Math.max(0.0, proj.totalLength - proj.travelledM);
        double legFrac = proj.totalLength > 1e-3 ? Math.max(0.0, Math.min(1.0, remLegDist / proj.totalLength)) : 0.0;
        double remDist = remLegDist;
        double remSec = leg.durationSec() * legFrac;
        for (int i = currentLegIndex + 1; i < legs.size(); i++) {
            remDist += legs.get(i).distanceM();
            remSec += legs.get(i).durationSec();
        }

        // P0-8: Detect road end on final DRIVE leg (e.g. driving to an off-road station exit)
        boolean isFinalLeg = (currentLegIndex == legs.size() - 1);
        updateRoadEndCache(leg, poly);
        boolean hasWalkTail = isFinalLeg
                && leg.kind() == NavLeg.LegKind.DRIVE
                && roadEndVertexIdx >= 0
                && roadEndVertexIdx < poly.size() - 1
                && !Double.isNaN(roadEndDistM)
                && (proj.totalLength - roadEndDistM) > ARRIVAL_RADIUS_M;

        if (hasWalkTail) {
            double[] rePt = poly.get(roadEndVertexIdx);
            double distToRoadEnd2d = Math.hypot(px - rePt[0], pz - rePt[2]);
            double dyRoadEnd = Math.abs(py - rePt[1]);
            boolean nearRoadEnd = (distToRoadEnd2d <= ROAD_END_TRIGGER_RADIUS_M && dyRoadEnd <= 6.0)
                    || (proj.travelledM >= roadEndDistM - ROAD_END_TRIGGER_RADIUS_M);
            if (nearRoadEnd) {
                atRoadEnd = true;
                double walkRem = finalDest != null
                        ? Math.hypot(px - finalDest[0], pz - finalDest[2])
                        : Math.max(1.0, proj.totalLength - proj.travelledM);
                roadEndWalkRemainingM = walkRem;

                // Parked / standing still for 3s at road end finishes arrival (P0-8)
                if (speedMps < 0.5) {
                    if (roadEndStandSinceMs < 0L) {
                        roadEndStandSinceMs = nowMillis;
                    } else if (nowMillis - roadEndStandSinceMs >= ROAD_END_STAND_MS) {
                        return markArrivedNow(route);
                    }
                } else {
                    roadEndStandSinceMs = -1L;
                }

                currentNextTurn = null;
                currentTurnAfterNext = null;
                offRouteSinceMs = -1L;
                String walkDistStr = NavTextFormatter.formatDistance(Math.max(1.0, walkRem), true);
                String primary = "车行道到此为止 · 步行 " + walkDistStr + " 到 " + destNameZh;
                String secondary = "下车步行前往 " + destNameZh;
                double[] beaconXyz = finalDest != null ? new double[]{finalDest[0], finalDest[1], finalDest[2]} : null;
                int passedMapIdx = computePassedMapIndex(route, px, pz);
                return new NavGuidanceSnapshot(
                        true, false, stage, TurnAction.ARRIVE,
                        primary, secondary,
                        walkRem, walkRem, Math.max(1.0, walkRem / 4.3),
                        activeIndex, candidates.size(),
                        leg.colorRgb(), destNameZh,
                        false, false, false,
                        passedMapIdx, List.of(), beaconXyz, "目的地 · " + destNameZh
                );
            }
        }
        atRoadEnd = false;
        roadEndWalkRemainingM = 0.0;
        roadEndStandSinceMs = -1L;

        // Off-route check (>22m debounced 2s, exit <=18m)
        double offDist = proj.dist2d + (Math.abs(proj.dy) > 6.5 ? Math.abs(proj.dy) * 2.5 : 0.0);
        boolean shouldReroute = false;
        if (offDist > OFF_ROUTE_ENTER_M) {
            if (offRouteSinceMs < 0L) {
                offRouteSinceMs = nowMillis;
            } else if (nowMillis - offRouteSinceMs >= OFF_ROUTE_DEBOUNCE_MS) {
                shouldReroute = true;
            }
        } else if (offDist <= OFF_ROUTE_EXIT_M) {
            offRouteSinceMs = -1L;
        }

        // Wrong-way check with dual-threshold hysteresis (>=135 enter, <=100 exit, >=4 ticks)
        double headingGap = bearingGapDeg(playerYawDeg, proj.tangentYawDeg);
        if (!wrongWayActive) {
            if (headingGap >= WRONG_WAY_ENTER_DEG && speedMps >= 1.2) {
                wrongWayTicks++;
                if (wrongWayTicks >= WRONG_WAY_MIN_TICKS) {
                    wrongWayActive = true;
                }
            } else {
                wrongWayTicks = 0;
            }
        } else {
            if (headingGap <= WRONG_WAY_EXIT_DEG) {
                wrongWayActive = false;
                wrongWayTicks = 0;
            }
        }

        // P1-2: Speed-adaptive turn approach window clamp(speed*12, 120, 300)
        double approachThresholdM = approachThresholdM(speedMps);
        double giveUpDist = clamp(35.0 + Math.max(0.0, speedMps) * 2.0, 45.0, 95.0);

        // TurnCursor monotonic frontier selection over simplified instructions
        List<TurnInstruction> instructions = leg.instructions();
        int nextTurnIdx = nextTurnIndex(instructions, proj.travelledM, playerYawDeg, px, pz, giveUpDist);
        TurnInstruction nextTurn = (nextTurnIdx >= 0 && nextTurnIdx < instructions.size())
                ? instructions.get(nextTurnIdx)
                : null;
        TurnInstruction afterNext = (nextTurnIdx >= 0 && nextTurnIdx + 1 < instructions.size())
                ? instructions.get(nextTurnIdx + 1)
                : null;
        this.currentNextTurn = nextTurn;
        this.currentTurnAfterNext = afterNext;

        double distToTurn = nextTurn != null
                ? Math.max(0.0, nextTurn.distFromLegStartM() - proj.travelledM)
                : remLegDist;
        TurnAction action = nextTurn != null ? nextTurn.action() : TurnAction.STRAIGHT;

        boolean playCue = false;
        double cueDist = Math.max(18.0, Math.max(0.0, speedMps) * 1.4);
        if (nextTurn != null && nextTurnIdx != lastCueTurnIndex && distToTurn <= cueDist
                && action != TurnAction.STRAIGHT) {
            lastCueTurnIndex = nextTurnIdx;
            playCue = true;
        }

        // P0-7: Resolve current road from actual graph edge under car (never trip's primary road!)
        String currentRoad = NavTurnSimplifier.resolveCurrentRoadName(
                graph, instructions, px, py, pz, proj.travelledM, leg.kind() == NavLeg.LegKind.DRIVE);
        String nextTarget = nextTurn != null ? nextTurn.roadOrTargetZh().trim() : "";
        boolean nextTargetIsSameRoad = !currentRoad.isEmpty() && NavTurnSimplifier.isSameRoad(currentRoad, nextTarget);

        boolean hasNextLeg = (currentLegIndex + 1 < legs.size());
        NavLeg followingLeg = hasNextLeg ? legs.get(currentLegIndex + 1) : null;
        StationExit approachExit = hasNextLeg
                ? (leg.entryExit() != null ? leg.entryExit() : (followingLeg != null ? followingLeg.entryExit() : null))
                : null;

        // Build crisp natural Chinese 2-line HUD guidance
        String primary;
        String secondary;
        if (wrongWayActive) {
            action = TurnAction.U_TURN;
            primary = "当前行驶方向相反，请在安全处掉头";
            secondary = "返回路线 · 前往 " + destNameZh;
        } else if (nextTurn != null && (distToTurn <= approachThresholdM
                || action == TurnAction.ARRIVE || action == TurnAction.ENTER_STATION)) {
            int dm = (int) Math.round(distToTurn);
            String cleanTarget = (nextTargetIsSameRoad && action != TurnAction.ARRIVE && action != TurnAction.ENTER_STATION)
                    ? ""
                    : (NavTurnSimplifier.isPlaceholderOrBlank(nextTarget) ? "" : nextTarget);
            if (action == TurnAction.ARRIVE) {
                if (hasNextLeg && approachExit != null) {
                    // P0-3: Station approach leg names the entrance & upcoming transit line!
                    String exitLabel = approachExit.displayLabelZh();
                    if (dm <= 10) {
                        primary = "即将到达 " + exitLabel;
                    } else {
                        primary = "前方 " + NavTextFormatter.formatDistance(dm, true) + " 到达 " + exitLabel;
                    }
                    if (followingLeg != null && followingLeg.kind() == NavLeg.LegKind.TRANSIT) {
                        String line = NavTextFormatter.stripTransitTitlePrefix(followingLeg.titleZh());
                        secondary = "随后乘坐 " + line;
                    } else {
                        secondary = "前往 " + exitLabel + " 进站";
                    }
                } else {
                    if (dm <= 10) {
                        primary = "即将到达 · " + destNameZh;
                    } else {
                        primary = "前方 " + NavTextFormatter.formatDistance(dm, true) + " 到达 · " + destNameZh;
                    }
                    // P0-3: Only say "即将到达目的地" within ~60m
                    secondary = distToTurn <= 60.0 ? "即将到达目的地" : ("前往 " + destNameZh);
                }
            } else if (action == TurnAction.TUNNEL_DOWN && !cleanTarget.isEmpty()) {
                // P0-4 wording: never "进入隧道进入 <tunnel>"
                if (dm <= 8) {
                    primary = "立即进入 " + cleanTarget;
                } else {
                    primary = "前方 " + NavTextFormatter.formatDistance(dm, true) + " 进入 " + cleanTarget;
                }
                secondary = approachExit != null
                        ? ("前往 " + approachExit.displayLabelZh() + " 进站")
                        : ("前往 " + destNameZh);
            } else if (dm <= 8) {
                primary = "立即" + action.labelZh() + (cleanTarget.isEmpty() ? "" : " · " + cleanTarget);
                secondary = approachExit != null
                        ? ("前往 " + approachExit.displayLabelZh() + " 进站")
                        : ("前往 " + destNameZh);
            } else {
                primary = "前方 " + NavTextFormatter.formatDistance(dm, true) + " " + action.labelZh()
                        + (cleanTarget.isEmpty() ? "" : " · " + cleanTarget);
                secondary = approachExit != null
                        ? ("前往 " + approachExit.displayLabelZh() + " 进站")
                        : ("前往 " + destNameZh);
            }
        } else {
            action = TurnAction.STRAIGHT;
            String distStr = NavTextFormatter.formatDistance(Math.max(10.0, distToTurn), true);
            if (!currentRoad.isEmpty()) {
                primary = "沿 " + currentRoad + " 直行 " + distStr;
            } else {
                primary = "沿当前道路直行 " + distStr;
            }
            if (stage == NavStage.DRIVING_TO_EXIT && approachExit != null) {
                secondary = "前往 " + approachExit.displayLabelZh() + " 进站";
            } else if (nextTurn != null && nextTurn.action() == TurnAction.ARRIVE) {
                secondary = "目的地：" + destNameZh;
            } else if (nextTurn != null && nextTurn.action() != TurnAction.STRAIGHT) {
                String cleanNext = (nextTargetIsSameRoad || NavTurnSimplifier.isPlaceholderOrBlank(nextTarget))
                        ? ""
                        : nextTarget;
                if (nextTurn.action() == TurnAction.TUNNEL_DOWN && !cleanNext.isEmpty()) {
                    secondary = "下一路口：进入 " + cleanNext;
                } else if (!cleanNext.isEmpty()) {
                    secondary = "下一路口：" + nextTurn.action().labelZh() + "进入 " + cleanNext;
                } else {
                    secondary = "下一路口：" + nextTurn.action().labelZh();
                }
            } else {
                secondary = "目的地：" + destNameZh;
            }
        }

        // Rolling 8-105m y+1.8 3D world chevrons
        double chevronMaxM = clamp(35.0 + Math.max(0.0, speedMps) * 2.5, 45.0, 105.0);
        double turnDistMark = nextTurn != null ? nextTurn.distFromLegStartM() : Double.POSITIVE_INFINITY;
        List<double[]> chevrons = generateChevrons(poly, proj.travelledM, chevronMaxM, turnDistMark, leg.colorRgb());

        // Portal beacon for station exit or final destination
        double[] beaconXyz = null;
        String beaconLabel = "";
        if (stage == NavStage.DRIVING_TO_EXIT && approachExit != null) {
            beaconXyz = new double[]{approachExit.x(), approachExit.y(), approachExit.z()};
            beaconLabel = "由此进站 · " + approachExit.displayLabelZh();
        } else if (isFinalLeg && remLegDist <= 180.0 && !poly.isEmpty()) {
            double[] end = poly.get(poly.size() - 1);
            beaconXyz = new double[]{end[0], end[1], end[2]};
            beaconLabel = "目的地 · " + destNameZh;
        }

        int passedMapIdx = computePassedMapIndex(route, px, pz);

        return new NavGuidanceSnapshot(
                true, false, stage, action,
                primary, secondary,
                distToTurn, remDist, remSec,
                activeIndex, candidates.size(),
                leg.colorRgb(), destNameZh,
                shouldReroute, playCue, false,
                passedMapIdx, chevrons, beaconXyz, beaconLabel
        );
    }

    private void updateRoadEndCache(NavLeg leg, List<double[]> poly) {
        if (leg == cachedRoadEndLeg && graph == cachedRoadEndGraph) {
            return;
        }
        cachedRoadEndLeg = leg;
        cachedRoadEndGraph = graph;
        if (graph == null || leg.kind() != NavLeg.LegKind.DRIVE || poly == null || poly.size() < 2) {
            roadEndVertexIdx = poly == null ? -1 : poly.size() - 1;
            roadEndDistM = Double.NaN;
            return;
        }
        roadEndVertexIdx = NavTurnSimplifier.findRoadEndVertexIndex(poly, graph);
        roadEndDistM = NavTurnSimplifier.polylineDistanceToIndex(poly, roadEndVertexIdx);
    }

    private NavGuidanceSnapshot buildTransitSnapshot(
            NavRoute route,
            List<NavLeg> legs,
            NavLeg leg,
            double px, double py, double pz,
            Long ridingMtrRouteId,
            Long nextMtrPlatformId,
            Integer nextDepartureSec,
            Long currentMtrStationId,
            long nowMillis
    ) {
        StationExit entryEx = leg.entryExit();
        StationExit alightEx = leg.alightExit();
        List<double[]> poly = leg.polylineXyz();
        double[] boardPos = resolveBoardPlatformPos(leg);
        double[] alightPos = poly.isEmpty() ? null : poly.get(poly.size() - 1);

        boolean isTransfer = isInStationTransferLeg(legs, currentLegIndex);
        ResolvedPlatformMeta meta = resolvePlatformMeta(leg, boardPos);
        double platX = meta.x;
        double platY = meta.y;
        double platZ = meta.z;
        double playerDy = platY - py;
        String floorHintZh = PlatformGuidanceInfo.formatFloorHintZh(playerDy);
        String floorHintEn = PlatformGuidanceInfo.formatFloorHintEn(playerDy);
        double dist3dToPlat = NavRouter.dist3d(px, py, pz, platX, platY, platZ);
        int etaSec = (nextDepartureSec != null && nextDepartureSec >= 0) ? nextDepartureSec : -1;
        boolean missed = hasMissedTrainNotice(nowMillis);
        String fareCtrl = isTransfer ? "" : (entryEx != null ? entryEx.fareControl().name() : "");

        double remDist = leg.distanceM();
        double remSec = leg.durationSec();
        for (int i = currentLegIndex + 1; i < legs.size(); i++) {
            remDist += legs.get(i).distanceM();
            remSec += legs.get(i).durationSec();
        }

        String primary;
        String secondary;
        TurnAction action;
        boolean playCue = false;
        double distNext = 0.0;
        double[] beaconXyz = null;
        String beaconLabel = "";
        List<double[]> chevrons = List.of();
        boolean insideStation;
        String nextXferPlatName = "";
        String nextXferRouteName = "";
        String nextXferTerminus = "";

        String platLabelZh = PlatformGuidanceInfo.formatPlatformLabelZh(meta.platformName);
        String lineNameZh = meta.routeNameZh.isEmpty()
                ? NavTextFormatter.stripTransitTitlePrefix(leg.titleZh()) : meta.routeNameZh;
        String termShort = meta.terminusNameZh.isEmpty() ? "" : ("（往 " + meta.terminusNameZh + "）");
        String termDir = meta.terminusNameZh.isEmpty() ? "" : ("（往 " + meta.terminusNameZh + " 方向）");

        if (stage == NavStage.ENTERING_STATION) {
            double distToExit = entryEx != null
                    ? NavRouter.dist3d(px, py, pz, entryEx.x(), entryEx.y(), entryEx.z())
                    : Double.POSITIVE_INFINITY;
            double distExitToPlat = entryEx != null
                    ? NavRouter.dist3d(entryEx.x(), entryEx.y(), entryEx.z(), platX, platY, platZ)
                    : 0.0;
            boolean pastExitMovingTowardPlatform = entryEx != null
                    && dist3dToPlat + 2.0 < distExitToPlat
                    && Math.hypot(px - entryEx.x(), pz - entryEx.z()) <= Math.max(40.0, distExitToPlat + 15.0);
            long boardStId = resolveTransitBoardStationId(leg, entryEx);
            boolean inStationArea = (currentMtrStationId != null && currentMtrStationId != 0L
                    && boardStId != 0L && currentMtrStationId == boardStId)
                    || (graph != null && boardStId != 0L
                    && graph.isPlayerInsideStationArea(px, py, pz, boardStId))
                    || (entryEx != null && dist3dToPlat + 2.0 < distToExit && dist3dToPlat <= 60.0)
                    || (boardPos != null && dist3dToPlat <= 32.0 && Math.abs(playerDy) <= 12.0);
            insideStation = isTransfer || entryEx == null || distToExit <= 14.0
                    || pastExitMovingTowardPlatform || inStationArea;

            if (isTransfer) {
                action = TurnAction.TRANSFER_TRANSIT;
                primary = "下车后换乘 · 前往 " + platLabelZh + " · " + lineNameZh + termShort;
                secondary = floorHintZh + " · 距站台 " + Math.max(1L, Math.round(dist3dToPlat)) + "m";
                distNext = dist3dToPlat;
                beaconXyz = new double[]{platX, platY, platZ};
                beaconLabel = "候车站台 · " + platLabelZh + " · " + lineNameZh;
                chevrons = directGuideChevrons(px, py, pz, platX, platY, platZ, leg.colorRgb());
            } else if (insideStation) {
                action = TurnAction.ENTER_STATION;
                boolean movedPastGate = entryEx == null
                        || pastExitMovingTowardPlatform
                        || (inStationArea && distToExit > 10.0)
                        || Math.abs(platY - py) + 2.0 < Math.abs(platY - entryEx.y());
                if (movedPastGate) {
                    primary = "前往 " + platLabelZh + " · " + lineNameZh + termDir;
                } else {
                    FareControl fc = entryEx.fareControl();
                    String gatePrefix = switch (fc) {
                        case GATED -> "刷卡过闸 · ";
                        case VALIDATOR_ONLY -> "刷卡器打卡 · ";
                        case GATELESS -> "免闸进站 · ";
                    };
                    primary = gatePrefix + "前往 " + platLabelZh + " · " + lineNameZh + termDir;
                }
                secondary = floorHintZh + " · 距站台 " + Math.max(1L, Math.round(dist3dToPlat)) + "m";
                distNext = dist3dToPlat;
                beaconXyz = new double[]{platX, platY, platZ};
                beaconLabel = "候车站台 · " + platLabelZh + " · " + lineNameZh;
                chevrons = directGuideChevrons(px, py, pz, platX, platY, platZ, leg.colorRgb());
            } else {
                action = TurnAction.ENTER_STATION;
                String exitTitle = entryEx.displayLabelZh();
                FareControl fc = entryEx.fareControl();
                primary = switch (fc) {
                    case GATED -> "请从 " + exitTitle + " 刷卡过闸进站";
                    case VALIDATOR_ONLY -> "请从 " + exitTitle + " 进站并在刷卡器打卡";
                    case GATELESS -> "请从 " + exitTitle + " 直接进站（免闸机）";
                };
                secondary = "进站前往 " + platLabelZh + " · " + lineNameZh + termShort;
                distNext = distToExit;
                beaconXyz = new double[]{entryEx.x(), entryEx.y(), entryEx.z()};
                beaconLabel = "由此进站 · " + exitTitle;
                chevrons = directGuideChevrons(px, py, pz, entryEx.x(), entryEx.y(), entryEx.z(), leg.colorRgb());
            }
        } else if (stage == NavStage.WAITING_PLATFORM) {
            insideStation = true;
            action = TurnAction.BOARD_TRANSIT;
            if (lockedRouteNoRemainingService) {
                primary = "当前线路暂无后续班次 · " + leg.titleZh();
                secondary = "请结束导航或重新选择车站";
            } else if (missed) {
                String etaStr = (etaSec >= 0)
                        ? (" · 下一班约 " + etaSec + " 秒进站")
                        : " · 请等候同站下一班列车";
                primary = "已错过上一班，已为您改导同站下一班 · " + leg.titleZh();
                secondary = leg.detailZh() + etaStr;
            } else {
                String etaStr = (etaSec >= 0)
                        ? (" · 约 " + etaSec + " 秒进站")
                        : " · 请留意站台列车";
                primary = "站台候车 · " + leg.titleZh();
                secondary = leg.detailZh() + etaStr;
            }
            if (boardPos != null) {
                distNext = dist3dToPlat;
                beaconXyz = new double[]{platX, platY, platZ};
                beaconLabel = "候车站台 · " + leg.titleZh();
            }
        } else {
            // Stage 4: ON_BOARD
            insideStation = true;
            action = TurnAction.BOARD_TRANSIT;
            int totalStops = Math.max(1, leg.stopCount());
            int remStops = estimateRemainingStops(leg, px, pz, nextMtrPlatformId);
            double frac = (double) remStops / totalStops;
            remDist = leg.distanceM() * frac;
            remSec = leg.durationSec() * frac;
            for (int i = currentLegIndex + 1; i < legs.size(); i++) {
                remDist += legs.get(i).distanceM();
                remSec += legs.get(i).durationSec();
            }
            if (alightPos != null) {
                distNext = Math.hypot(px - alightPos[0], pz - alightPos[2]);
            }
            String alightName = alightEx != null ? alightEx.stationNameZh() + "站" : "目的车站";
            if (remStops <= 1) {
                action = TurnAction.EXIT_STATION;
                primary = "下一站 " + alightName + " · 请准备下车";
                NavLeg nextXfer = findNextTransferTransitLeg(legs, currentLegIndex);
                if (nextXfer != null) {
                    ResolvedPlatformMeta xMeta = resolvePlatformMeta(nextXfer, resolveBoardPlatformPos(nextXfer));
                    nextXferPlatName = xMeta.platformName;
                    nextXferRouteName = xMeta.routeNameZh.isEmpty()
                            ? NavTextFormatter.stripTransitTitlePrefix(nextXfer.titleZh()) : xMeta.routeNameZh;
                    nextXferTerminus = xMeta.terminusNameZh;
                    String xPlatLbl = PlatformGuidanceInfo.formatPlatformLabelZh(nextXferPlatName);
                    String xTerm = nextXferTerminus.isEmpty() ? "" : ("（往 " + nextXferTerminus + "）");
                    secondary = "下车换乘 · " + nextXferRouteName + xTerm + " · " + xPlatLbl;
                } else {
                    secondary = leg.titleZh() + (alightEx != null ? " · 由 " + alightEx.exitCode() + "口 出站" : "");
                }
                if (lastCueTurnIndex != 9999) {
                    lastCueTurnIndex = 9999;
                    playCue = true;
                }
            } else {
                primary = "正在" + leg.titleZh() + " · 剩余 " + remStops + " 站";
                secondary = "至 " + alightName + " 下车";
            }
            if (alightEx != null) {
                beaconXyz = new double[]{alightEx.x(), alightEx.y(), alightEx.z()};
                beaconLabel = "下车出站 · " + alightEx.displayLabelZh();
            }
        }

        PlatformGuidanceInfo platInfo = new PlatformGuidanceInfo(
                leg.boardPlatformId(),
                meta.platformName,
                platX,
                platY,
                platZ,
                leg.routeId(),
                lineNameZh,
                meta.routeNumber,
                meta.terminusNameZh,
                leg.colorRgb(),
                fareCtrl,
                playerDy,
                floorHintZh,
                floorHintEn,
                dist3dToPlat,
                isTransfer,
                etaSec,
                missed,
                nextXferPlatName,
                nextXferRouteName,
                nextXferTerminus,
                insideStation
        );

        int passedMapIdx = computePassedMapIndex(route, px, pz);
        return new NavGuidanceSnapshot(
                true, false, stage, action,
                primary, secondary,
                distNext, remDist, remSec,
                activeIndex, candidates.size(),
                leg.colorRgb(), destNameZh,
                false, playCue, false,
                passedMapIdx, chevrons, beaconXyz, beaconLabel,
                platInfo
        );
    }

    private long resolveTransitBoardStationId(NavLeg transitLeg, StationExit entryEx) {
        if (entryEx != null && entryEx.stationId() != 0L) {
            return entryEx.stationId();
        }
        if (transitLeg != null && transitLeg.entryExit() != null && transitLeg.entryExit().stationId() != 0L) {
            return transitLeg.entryExit().stationId();
        }
        if (graph != null && transitLeg != null && transitLeg.boardPlatformId() != 0L) {
            TransitStop stop = graph.transitPlatformById(transitLeg.boardPlatformId());
            if (stop != null && stop.stationId() != 0L) {
                return stop.stationId();
            }
        }
        return 0L;
    }

    private double[] resolveBoardPlatformPos(NavLeg leg) {
        if (leg == null) return null;
        if (leg.hasBoardPlatformCoords()) {
            return new double[]{leg.boardPlatformX(), leg.boardPlatformY(), leg.boardPlatformZ()};
        }
        if (graph != null && leg.boardPlatformId() != 0L) {
            TransitStop st = graph.transitPlatformById(leg.boardPlatformId());
            if (st != null) {
                return new double[]{st.x(), st.y(), st.z()};
            }
        }
        if (!leg.polylineXyz().isEmpty() && leg.polylineXyz().get(0).length >= 3) {
            return leg.polylineXyz().get(0);
        }
        if (leg.entryExit() != null) {
            StationExit ex = leg.entryExit();
            return new double[]{ex.x(), ex.y(), ex.z()};
        }
        return null;
    }

    private record ResolvedPlatformMeta(
            String platformName,
            double x, double y, double z,
            String routeNameZh,
            String routeNumber,
            String terminusNameZh
    ) {}

    private ResolvedPlatformMeta resolvePlatformMeta(NavLeg leg, double[] boardPos) {
        TransitStop bStop = (graph != null && leg.boardPlatformId() != 0L)
                ? graph.transitPlatformById(leg.boardPlatformId()) : null;
        TransitRoute rt = (graph != null && leg.routeId() != 0L)
                ? graph.transitRouteById(leg.routeId()) : null;

        String pName = !leg.boardPlatformName().isEmpty()
                ? leg.boardPlatformName()
                : (bStop != null ? bStop.platformName() : "");
        double x, y, z;
        if (boardPos != null && boardPos.length >= 3) {
            x = boardPos[0];
            y = boardPos[1];
            z = boardPos[2];
        } else if (bStop != null) {
            x = bStop.x();
            y = bStop.y();
            z = bStop.z();
        } else if (leg.entryExit() != null) {
            x = leg.entryExit().x();
            y = leg.entryExit().y();
            z = leg.entryExit().z();
        } else {
            x = 0.0;
            y = 0.0;
            z = 0.0;
        }
        String rName = rt != null ? rt.displayNameZh() : NavTextFormatter.stripTransitTitlePrefix(leg.titleZh());
        String rNum = rt != null ? rt.routeNumber() : TransitRoute.extractRouteNumber(rName, "");
        String term = leg.terminusNameZh();
        if (term.isEmpty() && rt != null) {
            int bIdx = 0;
            for (int i = 0; i < rt.stops().size(); i++) {
                if (rt.stops().get(i).platformId() == leg.boardPlatformId()) {
                    bIdx = i;
                    break;
                }
            }
            term = rt.terminusNameZh(bIdx);
        }
        return new ResolvedPlatformMeta(pName, x, y, z, rName, rNum, term);
    }

    private boolean isInStationTransferLeg(List<NavLeg> legs, int legIdx) {
        if (legIdx <= 0 || legIdx >= legs.size()) {
            return false;
        }
        NavLeg cur = legs.get(legIdx);
        if (cur.kind() != NavLeg.LegKind.TRANSIT) {
            return false;
        }
        NavLeg prev = legs.get(legIdx - 1);
        if (prev.kind() == NavLeg.LegKind.TRANSIT) {
            return isSameOrCoLocatedTransfer(prev, cur);
        }
        if (prev.kind() == NavLeg.LegKind.WALK && prev.detailZh().startsWith("站内")
                && legIdx >= 2 && legs.get(legIdx - 2).kind() == NavLeg.LegKind.TRANSIT) {
            return true;
        }
        return false;
    }

    private boolean isSameOrCoLocatedTransfer(NavLeg prevTransit, NavLeg curTransit) {
        StationExit aEx = prevTransit.alightExit();
        StationExit bEx = curTransit.entryExit();
        if (aEx != null && bEx != null) {
            if (aEx.stationId() != 0L && aEx.stationId() == bEx.stationId()) {
                return true;
            }
            if (NavRouter.isCoLocatedStationComplex(aEx, bEx)) {
                return true;
            }
        }
        if (graph != null && prevTransit.alightPlatformId() != 0L && curTransit.boardPlatformId() != 0L) {
            TransitStop aStop = graph.transitPlatformById(prevTransit.alightPlatformId());
            TransitStop bStop = graph.transitPlatformById(curTransit.boardPlatformId());
            if (aStop != null && bStop != null) {
                if (aStop.stationId() != 0L && aStop.stationId() == bStop.stationId()) {
                    return true;
                }
                if (Math.hypot(aStop.x() - bStop.x(), aStop.z() - bStop.z()) <= 180.0) {
                    return true;
                }
            }
        }
        double[] prevEnd = prevTransit.polylineXyz().isEmpty() ? null
                : prevTransit.polylineXyz().get(prevTransit.polylineXyz().size() - 1);
        double[] curStart = resolveBoardPlatformPos(curTransit);
        if (prevEnd != null && curStart != null) {
            return Math.hypot(prevEnd[0] - curStart[0], prevEnd[2] - curStart[2]) <= 180.0;
        }
        return false;
    }

    private static NavLeg findNextTransferTransitLeg(List<NavLeg> legs, int currentIdx) {
        if (currentIdx + 1 < legs.size()) {
            NavLeg next = legs.get(currentIdx + 1);
            if (next.kind() == NavLeg.LegKind.TRANSIT) {
                return next;
            }
            if (next.kind() == NavLeg.LegKind.WALK && next.detailZh().startsWith("站内")
                    && currentIdx + 2 < legs.size()
                    && legs.get(currentIdx + 2).kind() == NavLeg.LegKind.TRANSIT) {
                return legs.get(currentIdx + 2);
            }
        }
        return null;
    }

    private int estimateRemainingStops(NavLeg leg, double px, double pz, Long nextMtrPlatformId) {
        int total = Math.max(1, leg.stopCount());
        if (nextMtrPlatformId != null && nextMtrPlatformId == leg.alightPlatformId()) {
            return 1;
        }
        List<double[]> poly = leg.polylineXyz();
        if (poly.size() < 2) {
            return total;
        }
        int bestIdx = 0;
        double bestD = Double.POSITIVE_INFINITY;
        for (int i = 0; i < poly.size(); i++) {
            double d = Math.hypot(px - poly.get(i)[0], pz - poly.get(i)[2]);
            if (d < bestD) {
                bestD = d;
                bestIdx = i;
            }
        }
        return Math.max(1, (poly.size() - 1) - bestIdx);
    }

    /**
     * TurnCursor monotonic frontier: never reverts an already-taken turn.
     */
    private int nextTurnIndex(
            List<TurnInstruction> instructions,
            double travelledM,
            float playerYawDeg,
            double px,
            double pz,
            double giveUpDist
    ) {
        if (instructions == null || instructions.isEmpty()) {
            return -1;
        }
        for (int i = 0; i < instructions.size(); i++) {
            TurnInstruction ti = instructions.get(i);
            if (i == 0 && ti.action() == TurnAction.STRAIGHT && travelledM > 5.0) {
                continue;
            }
            double at = ti.distFromLegStartM();
            if (at > travelledM + TURN_PASSED_SLACK_M || !isTurnTaken(ti, playerYawDeg, px, pz, giveUpDist)) {
                return i;
            }
        }
        return instructions.size() - 1;
    }

    private boolean isTurnTaken(TurnInstruction ti, float playerYawDeg, double px, double pz, double giveUpDist) {
        double at = ti.distFromLegStartM();
        if (!Double.isNaN(takenThroughM) && at <= takenThroughM + 1e-6) {
            return true;
        }
        if (ti.action() == TurnAction.ARRIVE) {
            return false;
        }
        double straightDist = Math.hypot(px - ti.x(), pz - ti.z());
        double gap = bearingGapDeg(playerYawDeg, ti.headingDeg());
        if (straightDist > giveUpDist || gap <= TURN_TAKEN_ARC_DEG) {
            takenThroughM = Double.isNaN(takenThroughM) ? at : Math.max(takenThroughM, at);
            return true;
        }
        return false;
    }

    private static List<double[]> generateChevrons(
            List<double[]> poly,
            double startDistM,
            double maxAheadM,
            double turnDistMark,
            int baseColorRgb
    ) {
        if (poly == null || poly.size() < 2) {
            return List.of();
        }
        double[] cum = new double[poly.size()];
        for (int i = 1; i < poly.size(); i++) {
            double[] a = poly.get(i - 1);
            double[] b = poly.get(i);
            cum[i] = cum[i - 1] + NavRouter.dist3d(a[0], a[1], a[2], b[0], b[1], b[2]);
        }
        double total = cum[poly.size() - 1];
        double fromD = startDistM + 8.0;
        double toD = Math.min(total - 2.0, startDistM + maxAheadM);
        if (fromD > toD) {
            return List.of();
        }

        double spacing = maxAheadM > 70.0 ? 9.5 : 7.5;
        List<double[]> chevrons = new ArrayList<>(14);
        int seg = 0;
        for (double d = fromD; d <= toD && chevrons.size() < 14; d += spacing) {
            while (seg < poly.size() - 2 && cum[seg + 1] < d) {
                seg++;
            }
            double segLen = cum[seg + 1] - cum[seg];
            double t = segLen > 1e-6 ? Math.max(0.0, Math.min(1.0, (d - cum[seg]) / segLen)) : 0.0;
            double[] a = poly.get(seg);
            double[] b = poly.get(seg + 1);
            double x = a[0] + (b[0] - a[0]) * t;
            double y = a[1] + (b[1] - a[1]) * t + CHEVRON_Y_OFFSET;
            double z = a[2] + (b[2] - a[2]) * t;
            float yaw = NavRouter.computeYawDeg(b[0] - a[0], b[2] - a[2]);
            boolean isTurn = Math.abs(d - turnDistMark) <= 12.0;
            int color = isTurn ? 0xF59E0B : baseColorRgb;
            chevrons.add(new double[]{x, y, z, yaw, isTurn ? 1.0 : 0.0, color});
        }
        return chevrons;
    }

    private static List<double[]> directGuideChevrons(
            double px, double py, double pz,
            double tx, double ty, double tz,
            int colorRgb
    ) {
        double dist = NavRouter.dist3d(px, py, pz, tx, ty, tz);
        if (dist < 10.0) return List.of();
        float yaw = NavRouter.computeYawDeg(tx - px, tz - pz);
        List<double[]> out = new ArrayList<>();
        for (double d = 8.0; d <= Math.min(dist - 3.0, 60.0) && out.size() < 8; d += 8.0) {
            double t = d / dist;
            out.add(new double[]{
                    px + (tx - px) * t,
                    py + (ty - py) * t + CHEVRON_Y_OFFSET,
                    pz + (tz - pz) * t,
                    yaw, 0.0, colorRgb
            });
        }
        return out;
    }

    /**
     * Windowed polyline projection (P2): searches {@code [lastTravelled - 40m, lastTravelled + 120m]}
     * first to prevent 283m jumps across overlapping/looping streets, falling back to full scan
     * whenever the windowed match is >25m away or on a different vertical layer.
     */
    private static PolylineProjection projectOntoPolylineWindowed(
            List<double[]> poly,
            double px, double py, double pz,
            double lastTravelledM
    ) {
        if (poly == null || poly.size() < 2) {
            return new PolylineProjection(0, 0, 0, 0, 0, 0, 0);
        }
        if (!Double.isNaN(lastTravelledM)) {
            PolylineProjection win = projectOntoPolylineRange(
                    poly, px, py, pz,
                    Math.max(0.0, lastTravelledM - 40.0),
                    lastTravelledM + 120.0
            );
            if (win != null && win.dist2d <= 25.0 && Math.abs(win.dy) <= 6.5) {
                return win;
            }
        }
        return projectOntoPolylineRange(poly, px, py, pz, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY);
    }

    private static PolylineProjection projectOntoPolylineRange(
            List<double[]> poly,
            double px, double py, double pz,
            double minCumM, double maxCumM
    ) {
        double bestScore = Double.POSITIVE_INFINITY;
        double bestDist2d = Double.POSITIVE_INFINITY;
        double bestDy = 0.0;
        double bestTravelled = 0.0;
        float bestYaw = 0.0f;
        int bestSeg = 0;
        double cum = 0.0;

        for (int i = 0; i < poly.size() - 1; i++) {
            double[] a = poly.get(i);
            double[] b = poly.get(i + 1);
            double dx = b[0] - a[0];
            double dy = b[1] - a[1];
            double dz = b[2] - a[2];
            double seg2dSq = dx * dx + dz * dz;
            double seg3d = Math.sqrt(seg2dSq + dy * dy);
            double segEnd = cum + seg3d;

            if (segEnd >= minCumM && cum <= maxCumM) {
                double t = seg2dSq > 1e-12
                        ? Math.max(0.0, Math.min(1.0, ((px - a[0]) * dx + (pz - a[2]) * dz) / seg2dSq))
                        : 0.0;
                double qx = a[0] + dx * t;
                double qy = a[1] + dy * t;
                double qz = a[2] + dz * t;
                double d2 = Math.hypot(px - qx, pz - qz);
                double diffY = qy - py;
                double score = d2 + (Math.abs(diffY) > 4.5 ? Math.abs(diffY) * 4.0 : Math.abs(diffY) * 0.3);
                if (score < bestScore) {
                    bestScore = score;
                    bestDist2d = d2;
                    bestDy = diffY;
                    bestTravelled = cum + seg3d * t;
                    bestYaw = NavRouter.computeYawDeg(dx, dz);
                    bestSeg = i;
                }
            }
            cum = segEnd;
        }
        if (!Double.isFinite(bestScore)) {
            return null;
        }
        return new PolylineProjection(bestDist2d, bestDy, bestTravelled, cum, bestYaw, bestScore, bestSeg);
    }

    private static int computePassedMapIndex(NavRoute route, double px, double pz) {
        List<double[]> pts = route.smoothedMapPoints();
        if (pts.isEmpty()) return 0;
        int best = 0;
        double bestD = Double.POSITIVE_INFINITY;
        for (int i = 0; i < pts.size(); i++) {
            double[] p = pts.get(i);
            double d = Math.hypot(px - p[0], pz - p[2]);
            if (d < bestD) {
                bestD = d;
                best = i;
            }
        }
        return best;
    }

    private static double[] routeDestinationXyz(NavRoute route) {
        List<NavLeg> legs = route.legs();
        for (int i = legs.size() - 1; i >= 0; i--) {
            List<double[]> poly = legs.get(i).polylineXyz();
            if (!poly.isEmpty()) {
                return poly.get(poly.size() - 1);
            }
        }
        return null;
    }

    static double bearingGapDeg(double yawA, double yawB) {
        double diff = (yawA - yawB) % 360.0;
        if (diff > 180.0) diff -= 360.0;
        if (diff < -180.0) diff += 360.0;
        return Math.abs(diff);
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static int clampIndex(int idx, int size) {
        if (size <= 0) return 0;
        if (idx < 0) return 0;
        if (idx >= size) return size - 1;
        return idx;
    }

    private record PolylineProjection(
            double dist2d,
            double dy,
            double travelledM,
            double totalLength,
            float tangentYawDeg,
            double score,
            int segIndex
    ) {}
}
