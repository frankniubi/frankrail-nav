package ai.frankrail.nav.core;

public record TurnInstruction(
        int pointIndex,
        double x,
        double y,
        double z,
        TurnAction action,
        String roadOrTargetZh,
        String subHintZh,
        double distFromLegStartM,
        float headingDeg
) {
    public TurnInstruction {
        action = action == null ? TurnAction.STRAIGHT : action;
        roadOrTargetZh = roadOrTargetZh == null ? "" : roadOrTargetZh;
        subHintZh = subHintZh == null ? "" : subHintZh;
    }
}
