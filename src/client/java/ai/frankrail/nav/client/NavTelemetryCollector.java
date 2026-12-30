package ai.frankrail.nav.client;

import ai.frankrail.nav.core.NavGraph;
import ai.frankrail.nav.core.NavLeg;
import ai.frankrail.nav.core.NavPreferences;
import ai.frankrail.nav.core.NavRoute;
import ai.frankrail.nav.core.NavStage;
import ai.frankrail.nav.core.NearestEdgeHit;
import ai.frankrail.nav.core.RoadEdge;
import ai.frankrail.nav.core.StationExit;
import ai.frankrail.nav.core.TransitNetworkIndex;
import ai.frankrail.nav.core.TravelProfile;
import ai.frankrail.nav.net.RouteJudgeClient;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Lightweight, bounded, zero-lag Layer 3 continuous ML telemetry collector.
 *
 * <p>Emits anonymized events matching {@code nav-judge/ml_road_optimizer.py} schemas:
 * {@code route_selected_vs_abandoned}, {@code edge_traversal}, {@code stuck_or_backtrack},
 * {@code offroad_gap_crossed}, {@code station_exit_used}, and {@code transfer_duration}.
 * Batches up to {@value #MAX_BUFFER_SIZE} events in memory and flushes asynchronously
 * every 30s, at {@value #FLUSH_BATCH_THRESHOLD}+ events, or on trip end / disconnect.
 * Zero exceptions, zero render-thread stalls, zero player-facing chat spam.
 */
public final class NavTelemetryCollector {

    public static final int MAX_BUFFER_SIZE = 64;
    public static final int FLUSH_BATCH_THRESHOLD = 10;
    public static final long FLUSH_INTERVAL_MS = 30_000L;
    public static final long SAMPLE_INTERVAL_MS = 500L;
    public static final long STALL_THRESHOLD_MS = 12_000L;

    private static final double STALL_SPEED_MPS = 0.4;
    private static final double GAP_MIN_SPEED_MPS = 1.8;
    private static final double GAP_MIN_DIST_M = 1.5;
    private static final double GAP_MAX_DIST_M = 30.0;
    private static final double GAP_MAX_ABS_DY = 3.0;
    private static final double ROAD_SNAP_MAX_DIST_M = 6.5;
    private static final long GAP_MAX_ELAPSED_MS = 20_000L;
    private static final long EDGE_COOLDOWN_MS = 60_000L;
    private static final long STUCK_COOLDOWN_MS = 45_000L;
    private static final long EXIT_COOLDOWN_MS = 120_000L;
    private static final double MIN_TRANSFER_SEC = 5.0;
    private static final double MAX_TRANSFER_SEC = 420.0;

    private final String sessionHash;
    private final Deque<Map<String, Object>> buffer = new ArrayDeque<>(MAX_BUFFER_SIZE);
    private final Map<String, Long> cooldowns = new HashMap<>(64);
    private long lastFlushMs = 0L;
    private long lastSampleMs = 0L;

    // Active trip metadata
    private boolean tripActive = false;
    private long tripStartedMs = 0L;
    private int lastTraversedEdgeId = -1;
    private RoadEdge lastSnappedEdge = null;
    private boolean lastSnappedDriving = false;

    // Edge traversal tracking (during active road legs)
    private int trackEdgeId = -1;
    private RoadEdge trackEdge = null;
    private boolean trackEdgeDriving = false;
    private long trackEdgeStartMs = 0L;
    private double trackEdgeLastX, trackEdgeLastZ;
    private double trackEdgeAccumDistM = 0.0;

    // Stall tracking (during active unpaused road legs)
    private long stallSinceMs = -1L;
    private int stallEdgeId = -1;
    private boolean stallEmittedForEpisode = false;

    // Offroad gap crossing tracking (active nav + free driving/walking)
    private int anchorNodeId = -1;
    private int anchorCompId = -1;
    private String anchorMode = "";
    private double anchorX, anchorY, anchorZ;
    private long anchorMs = 0L;
    private boolean gapInProgress = false;
    private boolean gapStalled = false;
    private double gapPeakDy = 0.0;

    // Station entry tracking
    private boolean hasOutdoorSample = false;
    private boolean wasInsideStation = false;
    private NavStage prevNavStage = null;

    // Transfer duration tracking (alighting route A -> boarding route B)
    private boolean wasRidingTransit = false;
    private long currentRideRouteId = 0L;
    private long currentRideStationId = 0L;
    private long pendingAlightRouteId = 0L;
    private long pendingAlightStationId = 0L;
    private long pendingAlightMs = 0L;

    public NavTelemetryCollector() {
        this(UUID.randomUUID().toString().replace("-", "").substring(0, 12));
    }

    public NavTelemetryCollector(String sessionHash) {
        this.sessionHash = (sessionHash == null || sessionHash.isBlank()) ? "anon" : sessionHash.trim();
    }

    public synchronized int bufferedCount() {
        return buffer.size();
    }

    public synchronized List<Map<String, Object>> peekBufferedEvents() {
        return List.copyOf(buffer);
    }

    public synchronized void onTripStarted(
            NavRoute route, int routeIndex, int candidateCount, NavPreferences prefs, long nowMs
    ) {
        if (route == null) return;
        this.tripActive = true;
        this.tripStartedMs = nowMs;
        this.lastTraversedEdgeId = -1;
        resetEdgeAndStallTracking();

        Map<String, Object> ev = baseEvent("route_selected_vs_abandoned", nowMs);
        ev.put("outcome", "selected");
        ev.put("route_index", Math.max(0, routeIndex));
        ev.put("candidate_count", Math.max(1, candidateCount));
        ev.put("profile", prefs != null ? prefs.profile().name() : "DRIVE_PLUS_TRANSIT");
        ev.put("total_dist_m", Math.round(route.totalDistanceM()));
        ev.put("total_sec", Math.round(route.totalDurationSec()));
        ev.put("transfers", route.transferCount());
        enqueueLocked(ev);
    }

    public synchronized void onTripArrived(long nowMs) {
        if (!tripActive) return;
        flushOpenEdgeTraversalLocked(nowMs);
        Map<String, Object> ev = baseEvent("route_selected_vs_abandoned", nowMs);
        ev.put("outcome", "completed");
        ev.put("completed", true);
        if (lastTraversedEdgeId >= 0) {
            ev.put("edge_id", lastTraversedEdgeId);
        }
        ev.put("elapsed_sec", round1(Math.max(0.0, (nowMs - tripStartedMs) / 1000.0)));
        enqueueLocked(ev);
        this.tripActive = false;
        resetEdgeAndStallTracking();
    }

    public synchronized void onTripAbandoned(long nowMs, NavStage stage, NavRoute activeRoute, int legIdx) {
        if (!tripActive) return;
        Map<String, Object> ev = baseEvent("route_selected_vs_abandoned", nowMs);
        ev.put("outcome", "abandoned");
        ev.put("completed", false);
        if (isRoadStage(stage) && lastSnappedEdge != null) {
            ev.put("abandon_edge_id", lastSnappedEdge.id());
            ev.put("edge_id", lastSnappedEdge.id());
        } else if (stage == NavStage.ENTERING_STATION && activeRoute != null && !activeRoute.legs().isEmpty()) {
            int li = Math.max(0, Math.min(legIdx, activeRoute.legs().size() - 1));
            NavLeg cur = activeRoute.legs().get(li);
            StationExit ex = cur.entryExit() != null ? cur.entryExit() : cur.alightExit();
            if (ex != null && !ex.exitCode().isEmpty()) {
                ev.put("abandon_exit_key", ex.stationId() + ":" + ex.exitCode().toUpperCase(Locale.ROOT));
            }
        }
        ev.put("elapsed_sec", round1(Math.max(0.0, (nowMs - tripStartedMs) / 1000.0)));
        enqueueLocked(ev);
        this.tripActive = false;
        resetEdgeAndStallTracking();
    }

    public synchronized void onOffRouteReroute(
            NavGraph graph, double px, double py, double pz, boolean inVehicle, long nowMs
    ) {
        RoadEdge target = lastSnappedEdge != null ? lastSnappedEdge : trackEdge;
        boolean driving = lastSnappedEdge != null ? lastSnappedDriving : inVehicle;
        if (target == null && graph != null) {
            NearestEdgeHit hit = graph.findNearestEdge(px, py, pz,
                    driving ? TravelProfile.DRIVE_ONLY : TravelProfile.WALK_ONLY, 35.0);
            if (hit != null) {
                target = hit.edge();
            }
        }
        if (target == null) return;
        emitStuckEventLocked(graph, target, driving, "off_route_reroute", 0.0, true, px, py, pz, nowMs);
        resetEdgeAndStallTracking();
    }

    /**
     * Per-tick lightweight telemetry update (throttled internally to 2 Hz spatial sampling).
     * Works during both active navigation AND free driving/walking/MTR riding.
     */
    public synchronized void tick(
            NavGraph graph,
            double px, double py, double pz,
            double speedMps,
            boolean inRoadVehicle,
            boolean ridingMtr,
            long ridingRouteId,
            long ridingStationId,
            boolean navActive,
            boolean navPaused,
            boolean atRoadEnd,
            NavStage navStage,
            NavRoute activeRoute,
            int activeLegIdx,
            long nowMs
    ) {
        if (graph == null) {
            return;
        }
        if (lastSampleMs > 0L && (nowMs - lastSampleMs) < SAMPLE_INTERVAL_MS) {
            return;
        }
        lastSampleMs = nowMs;

        // 1. Transfer duration tracking (alighting route A -> boarding route B)
        updateTransferTrackingLocked(ridingMtr, ridingRouteId, ridingStationId, navActive, navStage, activeRoute, activeLegIdx, nowMs);

        // 2. Station entry tracking (outdoor -> indoor station transition)
        updateStationExitTrackingLocked(graph, px, py, pz, ridingMtr, navActive, navStage, activeRoute, activeLegIdx, nowMs);

        // 3. Road edge traversal, stall detection, and passive offroad gap crossing
        if (ridingMtr) {
            resetGapAnchorLocked();
            resetEdgeAndStallTracking();
            return;
        }

        boolean driving = inRoadVehicle;
        TravelProfile snapProfile = driving ? TravelProfile.DRIVE_ONLY : TravelProfile.WALK_ONLY;
        NearestEdgeHit hit = graph.findNearestEdge(px, py, pz, snapProfile, 12.0);
        boolean onRoad = hit != null && hit.dist2d() <= ROAD_SNAP_MAX_DIST_M && Math.abs(hit.dy()) <= GAP_MAX_ABS_DY;

        // 3a. Passive offroad gap crossing detector (works BOTH during nav AND free driving/walking)
        updateOffroadGapLocked(graph, hit, onRoad, driving, px, py, pz, speedMps, nowMs);

        // 3b. Active navigation edge_traversal & stuck_or_backtrack stall detector
        if (navActive && !navPaused && isRoadStage(navStage)) {
            if (onRoad && hit != null) {
                lastSnappedEdge = hit.edge();
                lastSnappedDriving = driving;
                updateActiveEdgeTraversalLocked(graph, hit.edge(), driving, px, pz, nowMs);
                updateStallDetectorLocked(graph, hit.edge(), driving, speedMps, atRoadEnd, px, py, pz, nowMs);
            } else {
                flushOpenEdgeTraversalLocked(nowMs);
                stallSinceMs = -1L;
                stallEmittedForEpisode = false;
            }
        } else {
            flushOpenEdgeTraversalLocked(nowMs);
            stallSinceMs = -1L;
            stallEmittedForEpisode = false;
        }

        prevNavStage = navActive ? navStage : null;
    }

    /** Flushes buffered events asynchronously if threshold (>= 10) or interval (30s) is reached. */
    public void flushIfDue(RouteJudgeClient client, String graphHash, long nowMs) {
        if (client == null || !client.isEnabled()) return;
        List<Map<String, Object>> batch = null;
        synchronized (this) {
            if (buffer.isEmpty()) return;
            boolean dueBySize = buffer.size() >= FLUSH_BATCH_THRESHOLD;
            boolean dueByTime = lastFlushMs == 0L
                    ? (buffer.size() > 0 && nowMs >= FLUSH_INTERVAL_MS)
                    : ((nowMs - lastFlushMs) >= FLUSH_INTERVAL_MS);
            if (dueBySize || dueByTime) {
                batch = drainBatchLocked(nowMs);
            }
        }
        if (batch != null && !batch.isEmpty()) {
            sendAsyncSafe(client, graphHash, batch);
        }
    }

    /** Immediately flushes all currently buffered events asynchronously (trip end / disconnect). */
    public void flushNow(RouteJudgeClient client, String graphHash, long nowMs) {
        if (client == null || !client.isEnabled()) return;
        List<Map<String, Object>> batch;
        synchronized (this) {
            if (buffer.isEmpty()) return;
            batch = drainBatchLocked(nowMs);
        }
        if (!batch.isEmpty()) {
            sendAsyncSafe(client, graphHash, batch);
        }
    }

    public void onDisconnect(RouteJudgeClient client, String graphHash, long nowMs) {
        synchronized (this) {
            if (tripActive) {
                flushOpenEdgeTraversalLocked(nowMs);
                tripActive = false;
            }
        }
        flushNow(client, graphHash, nowMs);
        synchronized (this) {
            resetEdgeAndStallTracking();
            resetGapAnchorLocked();
            hasOutdoorSample = false;
            wasInsideStation = false;
            prevNavStage = null;
            wasRidingTransit = false;
            currentRideRouteId = 0L;
            currentRideStationId = 0L;
            pendingAlightRouteId = 0L;
            pendingAlightStationId = 0L;
            pendingAlightMs = 0L;
            lastSampleMs = 0L;
        }
    }

    // ---- Internal Detectors ----

    private void updateActiveEdgeTraversalLocked(
            NavGraph graph, RoadEdge edge, boolean driving, double px, double pz, long nowMs
    ) {
        if (trackEdgeId != edge.id()) {
            flushOpenEdgeTraversalLocked(nowMs);
            trackEdgeId = edge.id();
            trackEdge = edge;
            trackEdgeDriving = driving;
            trackEdgeStartMs = nowMs;
            trackEdgeLastX = px;
            trackEdgeLastZ = pz;
            trackEdgeAccumDistM = 0.0;
            return;
        }
        double step = Math.hypot(px - trackEdgeLastX, pz - trackEdgeLastZ);
        if (step > 0.1 && step < 40.0) {
            trackEdgeAccumDistM += step;
        }
        trackEdgeLastX = px;
        trackEdgeLastZ = pz;

        // Emit progress milestone on very long road edges (>= 40m covered cleanly)
        if (trackEdgeAccumDistM >= 40.0 && (nowMs - trackEdgeStartMs) >= 1500L) {
            emitEdgeTraversalLocked(graph, edge, driving, trackEdgeAccumDistM, (nowMs - trackEdgeStartMs) / 1000.0, nowMs);
            trackEdgeStartMs = nowMs;
            trackEdgeAccumDistM = 0.0;
        }
    }

    private void flushOpenEdgeTraversalLocked(long nowMs) {
        if (trackEdge != null && trackEdgeId >= 0) {
            double durSec = (nowMs - trackEdgeStartMs) / 1000.0;
            double minDist = Math.min(6.0, Math.max(2.5, trackEdge.lengthM() * 0.45));
            if (durSec >= 0.5 && trackEdgeAccumDistM >= minDist) {
                emitEdgeTraversalLocked(null, trackEdge, trackEdgeDriving, trackEdgeAccumDistM, durSec, nowMs);
            }
        }
        trackEdgeId = -1;
        trackEdge = null;
        trackEdgeAccumDistM = 0.0;
        trackEdgeStartMs = 0L;
    }

    private void emitEdgeTraversalLocked(
            NavGraph graph, RoadEdge edge, boolean driving, double distM, double durSec, long nowMs
    ) {
        if (durSec <= 0.1 || distM <= 0.5) return;
        double speedMps = distM / durSec;
        if (speedMps < 0.5 || speedMps > 60.0) return;
        String cdKey = "edge:" + edge.id();
        if (isOnCooldownLocked(cdKey, nowMs, EDGE_COOLDOWN_MS)) return;
        markCooldownLocked(cdKey, nowMs);

        lastTraversedEdgeId = edge.id();
        double expectedSpd = driving ? (edge.isHighway() ? 14.0 : 10.5) : 4.2;
        Map<String, Object> ev = baseEvent("edge_traversal", nowMs);
        ev.put("edge_id", edge.id());
        ev.put("mode", driving ? "DRIVE" : "WALK");
        ev.put("completed", true);
        ev.put("speed_mps", round2(speedMps));
        ev.put("actual_speed_mps", round2(speedMps));
        ev.put("expected_speed_mps", round2(expectedSpd));
        ev.put("duration_sec", round2(durSec));
        ev.put("dist_m", round1(distM));
        putEdgeFeatures(ev, graph, edge, driving);
        enqueueLocked(ev);
    }

    private void updateStallDetectorLocked(
            NavGraph graph, RoadEdge edge, boolean driving, double speedMps, boolean atRoadEnd,
            double px, double py, double pz, long nowMs
    ) {
        if (atRoadEnd || speedMps >= STALL_SPEED_MPS) {
            stallSinceMs = -1L;
            stallEdgeId = -1;
            stallEmittedForEpisode = false;
            return;
        }
        if (stallSinceMs < 0L || stallEdgeId != edge.id()) {
            stallSinceMs = nowMs;
            stallEdgeId = edge.id();
            stallEmittedForEpisode = false;
            return;
        }
        long dwellMs = nowMs - stallSinceMs;
        if (!stallEmittedForEpisode && dwellMs >= STALL_THRESHOLD_MS) {
            stallEmittedForEpisode = true;
            emitStuckEventLocked(graph, edge, driving, "stall", dwellMs / 1000.0, false, px, py, pz, nowMs);
        }
    }

    private void emitStuckEventLocked(
            NavGraph graph, RoadEdge edge, boolean driving, String reason, double dwellSec,
            boolean rerouteTriggered, double px, double py, double pz, long nowMs
    ) {
        String cdKey = "stuck:" + edge.id() + ":" + reason;
        if (isOnCooldownLocked(cdKey, nowMs, STUCK_COOLDOWN_MS)) return;
        markCooldownLocked(cdKey, nowMs);

        Map<String, Object> ev = baseEvent("stuck_or_backtrack", nowMs);
        ev.put("edge_id", edge.id());
        ev.put("mode", driving ? "DRIVE" : "WALK");
        ev.put("reason", reason);
        ev.put("dwell_sec", round1(dwellSec));
        ev.put("reroute_triggered", rerouteTriggered);
        ev.put("x", round1(px));
        ev.put("y", round1(py));
        ev.put("z", round1(pz));
        putEdgeFeatures(ev, graph, edge, driving);
        enqueueLocked(ev);
    }

    private void updateOffroadGapLocked(
            NavGraph graph, NearestEdgeHit hit, boolean onRoad, boolean driving,
            double px, double py, double pz, double speedMps, long nowMs
    ) {
        String mode = driving ? "DRIVE" : "WALK";
        if (onRoad && hit != null) {
            int curNode = hit.nearestNodeId();
            int curComp = driving ? graph.driveComponentOf(curNode) : graph.walkComponentOf(curNode);
            if (curNode >= 0 && curComp >= 0) {
                if (anchorNodeId >= 0 && anchorCompId >= 0
                        && curComp != anchorCompId
                        && curNode != anchorNodeId
                        && mode.equals(anchorMode)) {
                    long dtMs = nowMs - anchorMs;
                    double distM = Math.hypot(hit.projX() - anchorX, hit.projZ() - anchorZ);
                    double absDy = Math.max(gapPeakDy, Math.abs(hit.projY() - anchorY));
                    double dtSec = Math.max(0.25, dtMs / 1000.0);
                    double avgSpeed = distM / dtSec;
                    if (dtMs <= GAP_MAX_ELAPSED_MS
                            && distM >= GAP_MIN_DIST_M
                            && distM <= GAP_MAX_DIST_M
                            && absDy <= GAP_MAX_ABS_DY
                            && !gapStalled
                            && (avgSpeed > GAP_MIN_SPEED_MPS || speedMps > GAP_MIN_SPEED_MPS)) {
                        int u = Math.min(anchorNodeId, curNode);
                        int v = Math.max(anchorNodeId, curNode);
                        String cdKey = "gap:" + u + ":" + v + ":" + mode;
                        if (!isOnCooldownLocked(cdKey, nowMs, EDGE_COOLDOWN_MS)) {
                            markCooldownLocked(cdKey, nowMs);
                            double maxGrade = absDy / Math.max(1.0, distM);
                            Map<String, Object> ev = baseEvent("offroad_gap_crossed", nowMs);
                            ev.put("from_node", anchorNodeId);
                            ev.put("to_node", curNode);
                            ev.put("start_xyz", List.of(round2(anchorX), round2(anchorY), round2(anchorZ)));
                            ev.put("end_xyz", List.of(round2(hit.projX()), round2(hit.projY()), round2(hit.projZ())));
                            ev.put("dist_m", round2(distM));
                            ev.put("dy", round2(absDy));
                            ev.put("max_grade", round3(maxGrade));
                            ev.put("mode", mode);
                            ev.put("smooth", true);
                            enqueueLocked(ev);
                        }
                    }
                }
                anchorNodeId = curNode;
                anchorCompId = curComp;
                anchorMode = mode;
                anchorX = hit.projX();
                anchorY = hit.projY();
                anchorZ = hit.projZ();
                anchorMs = nowMs;
                gapInProgress = false;
                gapStalled = false;
                gapPeakDy = 0.0;
            }
        } else if (anchorNodeId >= 0) {
            gapInProgress = true;
            if (!mode.equals(anchorMode)) {
                resetGapAnchorLocked();
                return;
            }
            long dtMs = nowMs - anchorMs;
            double dFromAnchor = Math.hypot(px - anchorX, pz - anchorZ);
            gapPeakDy = Math.max(gapPeakDy, Math.abs(py - anchorY));
            if (speedMps < 0.5) {
                gapStalled = true;
            }
            if (dtMs > GAP_MAX_ELAPSED_MS || dFromAnchor > GAP_MAX_DIST_M + 4.0 || gapPeakDy > GAP_MAX_ABS_DY + 1.0) {
                resetGapAnchorLocked();
            }
        }
    }

    private void updateStationExitTrackingLocked(
            NavGraph graph, double px, double py, double pz, boolean ridingMtr,
            boolean navActive, NavStage navStage, NavRoute activeRoute, int activeLegIdx, long nowMs
    ) {
        if (ridingMtr) {
            wasInsideStation = true;
            return;
        }
        List<TransitNetworkIndex.StationArea> containing =
                graph.transitIndex().findContainingStations(graph, px, py, pz, false);
        boolean insideNow = !containing.isEmpty();

        boolean navEnteredStation = navActive
                && (navStage == NavStage.ENTERING_STATION || navStage == NavStage.WAITING_PLATFORM)
                && isRoadStage(prevNavStage);

        if ((insideNow && hasOutdoorSample && !wasInsideStation) || navEnteredStation) {
            StationExit chosenExit = null;
            if (navEnteredStation && activeRoute != null && !activeRoute.legs().isEmpty()) {
                int li = Math.max(0, Math.min(activeLegIdx, activeRoute.legs().size() - 1));
                NavLeg cur = activeRoute.legs().get(li);
                if (cur.entryExit() != null) {
                    chosenExit = cur.entryExit();
                } else if (li > 0 && activeRoute.legs().get(li - 1).entryExit() != null) {
                    chosenExit = activeRoute.legs().get(li - 1).entryExit();
                }
            }
            if (chosenExit == null) {
                long targetStationId = insideNow ? containing.get(0).stationId() : 0L;
                List<StationExit> nearby = graph.findExitsNear(px, py, pz, 35.0);
                for (StationExit ex : nearby) {
                    if (targetStationId == 0L || ex.stationId() == targetStationId) {
                        chosenExit = ex;
                        break;
                    }
                }
            }
            if (chosenExit != null && !chosenExit.exitCode().isEmpty()) {
                String cdKey = "exit:" + chosenExit.stationId() + ":" + chosenExit.exitCode().toUpperCase(Locale.ROOT);
                if (!isOnCooldownLocked(cdKey, nowMs, EXIT_COOLDOWN_MS)) {
                    markCooldownLocked(cdKey, nowMs);
                    Map<String, Object> ev = baseEvent("station_exit_used", nowMs);
                    ev.put("station_id", chosenExit.stationId());
                    ev.put("exit_code", chosenExit.exitCode());
                    ev.put("usable", true);
                    ev.put("succeeded", true);
                    ev.put("rerouted_away", false);
                    ev.put("direction", "ENTER");
                    enqueueLocked(ev);
                }
            }
        }

        if (!insideNow) {
            hasOutdoorSample = true;
        }
        wasInsideStation = insideNow;
    }

    private void updateTransferTrackingLocked(
            boolean ridingMtr, long ridingRouteId, long ridingStationId,
            boolean navActive, NavStage navStage, NavRoute activeRoute, int activeLegIdx, long nowMs
    ) {
        // Determine effective riding state (live MTR telemetry OR nav session ON_BOARD fallback)
        boolean effectiveRiding = ridingMtr && ridingRouteId != 0L;
        long effRouteId = ridingRouteId;
        long effStationId = ridingStationId;

        if (!effectiveRiding && navActive && navStage == NavStage.ON_BOARD
                && activeRoute != null && !activeRoute.legs().isEmpty()) {
            int li = Math.max(0, Math.min(activeLegIdx, activeRoute.legs().size() - 1));
            NavLeg cur = activeRoute.legs().get(li);
            if (cur.kind() == NavLeg.LegKind.TRANSIT && cur.routeId() != 0L) {
                effectiveRiding = true;
                effRouteId = cur.routeId();
                if (cur.alightExit() != null) {
                    effStationId = cur.alightExit().stationId();
                } else if (cur.entryExit() != null) {
                    effStationId = cur.entryExit().stationId();
                }
            }
        }

        if (effectiveRiding) {
            if (!wasRidingTransit) {
                // Just boarded effRouteId: check if completing a transfer from pendingAlightRouteId
                if (pendingAlightMs > 0L
                        && pendingAlightRouteId != 0L
                        && effRouteId != pendingAlightRouteId
                        && pendingAlightStationId != 0L) {
                    double durSec = (nowMs - pendingAlightMs) / 1000.0;
                    if (durSec >= MIN_TRANSFER_SEC && durSec <= MAX_TRANSFER_SEC) {
                        long toSt = effStationId != 0L ? effStationId : pendingAlightStationId;
                        Map<String, Object> ev = baseEvent("transfer_duration", nowMs);
                        ev.put("from_station_id", pendingAlightStationId);
                        ev.put("to_station_id", toSt);
                        ev.put("duration_sec", round1(durSec));
                        ev.put("observed_sec", round1(durSec));
                        enqueueLocked(ev);
                    }
                }
                pendingAlightMs = 0L;
                pendingAlightRouteId = 0L;
                pendingAlightStationId = 0L;
            }
            wasRidingTransit = true;
            currentRideRouteId = effRouteId;
            if (effStationId != 0L) {
                currentRideStationId = effStationId;
            }
        } else {
            if (wasRidingTransit && currentRideRouteId != 0L) {
                pendingAlightRouteId = currentRideRouteId;
                pendingAlightStationId = currentRideStationId;
                pendingAlightMs = nowMs;
            }
            wasRidingTransit = false;
            currentRideRouteId = 0L;
            currentRideStationId = 0L;
            if (pendingAlightMs > 0L && (nowMs - pendingAlightMs) > (long) (MAX_TRANSFER_SEC * 1000.0)) {
                pendingAlightMs = 0L;
                pendingAlightRouteId = 0L;
                pendingAlightStationId = 0L;
            }
        }
    }

    // ---- Helpers ----

    private Map<String, Object> baseEvent(String type, long nowMs) {
        Map<String, Object> ev = new LinkedHashMap<>(12);
        ev.put("type", type);
        ev.put("player_hash", sessionHash);
        ev.put("ts", Math.round(nowMs / 1000.0));
        return ev;
    }

    private void putEdgeFeatures(Map<String, Object> ev, NavGraph graph, RoadEdge edge, boolean driving) {
        ev.put("width_m", round1(edge.widthM()));
        ev.put("max_grade", round3(estimateEdgeMaxGrade(edge)));
        ev.put("passability_ord", edge.passability().ordinal());
        ev.put("layer_ord", edge.layer().ordinal());
        ev.put("is_stairway", edge.isStairway());
        if (graph != null) {
            int compSize = driving
                    ? Math.max(graph.driveComponentSizeOf(edge.fromNode()), graph.driveComponentSizeOf(edge.toNode()))
                    : Math.max(graph.walkComponentSizeOf(edge.fromNode()), graph.walkComponentSizeOf(edge.toNode()));
            ev.put("comp_size", compSize);
        }
    }

    private static double estimateEdgeMaxGrade(RoadEdge edge) {
        int n = edge.pointCount();
        if (n < 2) return 0.0;
        double maxG = 0.0;
        for (int i = 1; i < n; i++) {
            double dh = Math.hypot(edge.x(i) - edge.x(i - 1), edge.z(i) - edge.z(i - 1));
            double dy = Math.abs(edge.y(i) - edge.y(i - 1));
            if (dh > 0.25) {
                maxG = Math.max(maxG, dy / dh);
            }
        }
        return Math.min(1.5, maxG);
    }

    private void enqueueLocked(Map<String, Object> event) {
        while (buffer.size() >= MAX_BUFFER_SIZE) {
            buffer.pollFirst();
        }
        buffer.addLast(event);
    }

    private List<Map<String, Object>> drainBatchLocked(long nowMs) {
        List<Map<String, Object>> batch = new ArrayList<>(buffer.size());
        while (!buffer.isEmpty()) {
            batch.add(buffer.pollFirst());
        }
        lastFlushMs = nowMs;
        return batch;
    }

    private void sendAsyncSafe(RouteJudgeClient client, String graphHash, List<Map<String, Object>> batch) {
        try {
            client.sendTelemetryBatchAsync(graphHash, batch);
        } catch (Throwable ignored) {
            // Strictly fire-and-forget; never disturb gameplay
        }
    }

    private boolean isOnCooldownLocked(String key, long nowMs, long cooldownMs) {
        Long prev = cooldowns.get(key);
        return prev != null && (nowMs - prev) < cooldownMs;
    }

    private void markCooldownLocked(String key, long nowMs) {
        cooldowns.put(key, nowMs);
        if (cooldowns.size() > 256) {
            cooldowns.entrySet().removeIf(e -> (nowMs - e.getValue()) > EXIT_COOLDOWN_MS);
        }
    }

    private void resetEdgeAndStallTracking() {
        trackEdgeId = -1;
        trackEdge = null;
        trackEdgeAccumDistM = 0.0;
        trackEdgeStartMs = 0L;
        stallSinceMs = -1L;
        stallEdgeId = -1;
        stallEmittedForEpisode = false;
        lastSnappedEdge = null;
    }

    private void resetGapAnchorLocked() {
        anchorNodeId = -1;
        anchorCompId = -1;
        anchorMode = "";
        anchorMs = 0L;
        gapInProgress = false;
        gapStalled = false;
        gapPeakDy = 0.0;
    }

    private static boolean isRoadStage(NavStage s) {
        return s == NavStage.DRIVING_DIRECT
                || s == NavStage.DRIVING_TO_EXIT
                || s == NavStage.WALKING_DIRECT
                || s == NavStage.WALKING_FROM_EXIT;
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
