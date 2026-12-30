package ai.frankrail.nav.net;

import ai.frankrail.nav.core.HudStyle;
import ai.frankrail.nav.core.NavGuidanceSnapshot;
import ai.frankrail.nav.core.NavRoute;
import ai.frankrail.nav.core.NavSession;
import ai.frankrail.nav.core.NavStage;

import java.util.List;

/**
 * Pure-Java state reconciliation rules for incoming 4 Hz {@code S2C_NAV_STATE} server pushes.
 *
 * <p>Shared between {@code ClientNavState} and headless JUnit replay tests (Audit Suite #1):
 * <ul>
 *   <li>P0-2: Only calls {@link NavSession#selectRoute(int)} when {@code clamped != session.activeIndex()}.</li>
 *   <li>P0-2: Suppresses server {@code playTurnCue} whenever a local {@link NavSession} is active.</li>
 *   <li>P0-5: Clears transit riding telemetry whenever stage is not {@code WAITING_PLATFORM}/{@code ON_BOARD}.</li>
 *   <li>P1-7: Enforces ~800ms hotkey echo guard after pause/resume/switch/stop actions.</li>
 *   <li>P1-8: Drops server {@code hudStyle} echo during active trips so style stays local.</li>
 * </ul>
 */
public final class NavPushReconciler {

    public static final long HOTKEY_ECHO_GUARD_MS = 800L;

    public static final class HotkeyGuard {
        private long untilMs;
        private boolean expectedActive;
        private boolean expectedPaused;
        private int expectedRouteIndex;

        public void arm(long nowMs, boolean active, boolean paused, int routeIndex) {
            this.untilMs = nowMs + HOTKEY_ECHO_GUARD_MS;
            this.expectedActive = active;
            this.expectedPaused = paused;
            this.expectedRouteIndex = routeIndex;
        }

        public void clear() {
            this.untilMs = 0L;
        }

        public boolean isActive(long nowMs) {
            return nowMs < untilMs;
        }

        /**
         * Returns {@code true} if the server push appears to be a stale echo predating our local hotkey,
         * and clears the guard immediately once the server catches up and matches our expected state.
         */
        public boolean shouldIgnoreStaleEcho(long nowMs, boolean srvActive, boolean srvPaused, int srvRouteIdx) {
            if (nowMs >= untilMs) {
                return false;
            }
            if (srvActive == expectedActive && srvPaused == expectedPaused
                    && (!expectedActive || srvRouteIdx == expectedRouteIndex)) {
                untilMs = 0L;
                return false;
            }
            return true;
        }
    }

    public record PushOutcome(
            boolean ignoredByHotkeyGuard,
            boolean shouldPlayServerTurnCue,
            boolean shouldClearTransitTelemetry,
            boolean shouldAcceptHudStyle,
            int resolvedRouteIndex
    ) {}

    private NavPushReconciler() {
    }

    /**
     * Reconciles a 4 Hz server push against an existing local {@link NavSession} without wiping
     * TurnCursor / wrong-way hysteresis on identical route indices (P0-2).
     */
    public static PushOutcome reconcileServerPush(
            NavSession localSession,
            List<NavRoute> decodedRoutes,
            boolean srvActive,
            boolean srvPaused,
            int srvRouteIdx,
            NavStage srvStage,
            boolean srvPlayTurnCue,
            HudStyle currentHudStyle,
            HudStyle srvHudStyle,
            HotkeyGuard guard,
            long nowMs
    ) {
        return reconcileServerPush(
                localSession, decodedRoutes, srvActive, srvPaused, srvRouteIdx, srvStage,
                srvPlayTurnCue, currentHudStyle, srvHudStyle, guard, nowMs, false
        );
    }

    /**
     * P1.2 overload supporting client-owned local trip authority:
     * when {@code clientAuthoritativeLocalTrip == true} and a local {@link NavSession} is active,
     * incoming server {@code S2C_NAV_STATE} route/state pushes are ignored so an older server
     * cannot overwrite local P0.2/P1.2/P1.3 routes or unlock the boarding station.
     */
    public static PushOutcome reconcileServerPush(
            NavSession localSession,
            List<NavRoute> decodedRoutes,
            boolean srvActive,
            boolean srvPaused,
            int srvRouteIdx,
            NavStage srvStage,
            boolean srvPlayTurnCue,
            HudStyle currentHudStyle,
            HudStyle srvHudStyle,
            HotkeyGuard guard,
            long nowMs,
            boolean clientAuthoritativeLocalTrip
    ) {
        if (clientAuthoritativeLocalTrip && localSession != null) {
            return new PushOutcome(true, false, false, false, localSession.activeIndex());
        }
        if (guard != null && guard.shouldIgnoreStaleEcho(nowMs, srvActive, srvPaused, srvRouteIdx)) {
            int curIdx = localSession != null ? localSession.activeIndex() : srvRouteIdx;
            return new PushOutcome(true, false, false, false, curIdx);
        }

        boolean clearTransit = (srvStage != NavStage.WAITING_PLATFORM && srvStage != NavStage.ON_BOARD);
        // P1-8: Drop server hudStyle echo during active trips so style changes stay local
        boolean acceptStyle = !srvActive && srvHudStyle != null && srvHudStyle != currentHudStyle;

        int resolvedIdx = srvRouteIdx;
        if (srvActive && localSession != null) {
            int total = (decodedRoutes != null && !decodedRoutes.isEmpty())
                    ? decodedRoutes.size()
                    : localSession.candidates().size();
            int clamped = total > 0 ? Math.max(0, Math.min(srvRouteIdx, total - 1)) : 0;
            resolvedIdx = clamped;

            if (decodedRoutes != null && !decodedRoutes.isEmpty()) {
                localSession.replaceRoutes(decodedRoutes);
                if (clamped != localSession.activeIndex()) {
                    localSession.selectRoute(clamped);
                }
            } else {
                // P0-2 CRITICAL: Only call selectRoute when index actually changed!
                if (clamped != localSession.activeIndex()) {
                    localSession.selectRoute(clamped);
                }
            }
            if (localSession.isPaused() != srvPaused) {
                localSession.setPaused(srvPaused);
            }
        }

        // P0-2: Ignore server playTurnCue while local session is active
        boolean playCue = srvPlayTurnCue && (localSession == null);

        return new PushOutcome(false, playCue, clearTransit, acceptStyle, resolvedIdx);
    }

    /**
     * Pure helper for road label hysteresis (P0-7): only switches the displayed road label after
     * a new candidate has remained unchanged for at least {@code 600 ms}.
     */
    public static final class RoadLabelHysteresis {
        public static final long HOLD_MS = 600L;

        private String stableLabel = "";
        private String pendingLabel = "";
        private long pendingSinceMs = -1L;

        public String update(String observed, long nowMs) {
            String obs = observed == null ? "" : observed.trim();
            if (obs.equals(stableLabel)) {
                pendingLabel = obs;
                pendingSinceMs = -1L;
                return stableLabel;
            }
            if (!obs.equals(pendingLabel)) {
                pendingLabel = obs;
                pendingSinceMs = nowMs;
                return stableLabel;
            }
            if (pendingSinceMs < 0L) {
                pendingSinceMs = nowMs;
                return stableLabel;
            }
            if (nowMs - pendingSinceMs >= HOLD_MS) {
                stableLabel = obs;
                pendingSinceMs = -1L;
            }
            return stableLabel;
        }

        public void reset() {
            stableLabel = "";
            pendingLabel = "";
            pendingSinceMs = -1L;
        }

        public String current() {
            return stableLabel;
        }
    }
}
