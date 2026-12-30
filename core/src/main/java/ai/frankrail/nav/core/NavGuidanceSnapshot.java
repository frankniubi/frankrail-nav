package ai.frankrail.nav.core;

import javax.annotation.Nullable;
import java.util.List;

public record NavGuidanceSnapshot(
        boolean active,
        boolean paused,
        NavStage stage,
        TurnAction action,
        String primaryTextZh,
        String secondaryTextZh,
        double distToNextTurnM,
        double remainingDistanceM,
        double remainingSec,
        int activeRouteIndex,
        int totalCandidates,
        int lineColorRgb,
        String destNameZh,
        boolean shouldReroute,
        boolean playTurnCue,
        boolean arrivedNow,
        int passedPointIndex,
        List<double[]> upcomingWorldChevrons,
        double[] portalBeaconXyz,
        String portalBeaconLabelZh,
        @Nullable PlatformGuidanceInfo platformGuidance
) {
    public NavGuidanceSnapshot {
        stage = stage == null ? NavStage.DRIVING_DIRECT : stage;
        action = action == null ? TurnAction.STRAIGHT : action;
        primaryTextZh = primaryTextZh == null ? "" : primaryTextZh;
        secondaryTextZh = secondaryTextZh == null ? "" : secondaryTextZh;
        destNameZh = destNameZh == null ? "" : destNameZh;
        upcomingWorldChevrons = upcomingWorldChevrons == null ? List.of() : List.copyOf(upcomingWorldChevrons);
        portalBeaconLabelZh = portalBeaconLabelZh == null ? "" : portalBeaconLabelZh;
    }

    /** Backward-compatible 20-argument constructor (sets {@code platformGuidance = null}). */
    public NavGuidanceSnapshot(
            boolean active,
            boolean paused,
            NavStage stage,
            TurnAction action,
            String primaryTextZh,
            String secondaryTextZh,
            double distToNextTurnM,
            double remainingDistanceM,
            double remainingSec,
            int activeRouteIndex,
            int totalCandidates,
            int lineColorRgb,
            String destNameZh,
            boolean shouldReroute,
            boolean playTurnCue,
            boolean arrivedNow,
            int passedPointIndex,
            List<double[]> upcomingWorldChevrons,
            double[] portalBeaconXyz,
            String portalBeaconLabelZh
    ) {
        this(
                active, paused, stage, action, primaryTextZh, secondaryTextZh,
                distToNextTurnM, remainingDistanceM, remainingSec,
                activeRouteIndex, totalCandidates, lineColorRgb, destNameZh,
                shouldReroute, playTurnCue, arrivedNow, passedPointIndex,
                upcomingWorldChevrons, portalBeaconXyz, portalBeaconLabelZh, null
        );
    }

    public static NavGuidanceSnapshot inactive() {
        return new NavGuidanceSnapshot(
                false, false, NavStage.ARRIVED, TurnAction.STRAIGHT,
                "", "", 0.0, 0.0, 0.0, 0, 0, 0x06B6D4, "",
                false, false, false, 0, List.of(), null, "", null
        );
    }
}
