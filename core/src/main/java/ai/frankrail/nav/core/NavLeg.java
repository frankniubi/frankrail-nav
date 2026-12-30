package ai.frankrail.nav.core;

import java.util.List;

public record NavLeg(
        LegKind kind,
        TransitMode transitMode,
        long routeId,
        long boardPlatformId,
        long alightPlatformId,
        String titleZh,
        String detailZh,
        int colorRgb,
        double distanceM,
        double durationSec,
        int stopCount,
        StationExit entryExit,
        StationExit alightExit,
        List<String> intermediateStops,
        List<double[]> polylineXyz,
        List<TurnInstruction> instructions,
        String boardPlatformName,
        double boardPlatformX,
        double boardPlatformY,
        double boardPlatformZ,
        String terminusNameZh,
        String alightPlatformName
) {
    public enum LegKind {
        DRIVE,
        WALK,
        TRANSIT
    }

    public NavLeg {
        kind = kind == null ? LegKind.WALK : kind;
        titleZh = titleZh == null ? "" : titleZh;
        detailZh = detailZh == null ? "" : detailZh;
        intermediateStops = intermediateStops == null ? List.of() : List.copyOf(intermediateStops);
        polylineXyz = polylineXyz == null ? List.of() : List.copyOf(polylineXyz);
        instructions = instructions == null ? List.of() : List.copyOf(instructions);
        boardPlatformName = boardPlatformName == null ? "" : boardPlatformName.trim();
        terminusNameZh = terminusNameZh == null ? "" : terminusNameZh.trim();
        alightPlatformName = alightPlatformName == null ? "" : alightPlatformName.trim();
    }

    /** Backward-compatible 16-argument constructor preserving all existing call sites and wire codecs. */
    public NavLeg(
            LegKind kind,
            TransitMode transitMode,
            long routeId,
            long boardPlatformId,
            long alightPlatformId,
            String titleZh,
            String detailZh,
            int colorRgb,
            double distanceM,
            double durationSec,
            int stopCount,
            StationExit entryExit,
            StationExit alightExit,
            List<String> intermediateStops,
            List<double[]> polylineXyz,
            List<TurnInstruction> instructions
    ) {
        this(
                kind, transitMode, routeId, boardPlatformId, alightPlatformId,
                titleZh, detailZh, colorRgb, distanceM, durationSec, stopCount,
                entryExit, alightExit, intermediateStops, polylineXyz, instructions,
                "",
                defaultBoardCoord(kind, polylineXyz, 0),
                defaultBoardCoord(kind, polylineXyz, 1),
                defaultBoardCoord(kind, polylineXyz, 2),
                "",
                ""
        );
    }

    private static double defaultBoardCoord(LegKind kind, List<double[]> polylineXyz, int axis) {
        if (kind == LegKind.TRANSIT && polylineXyz != null && !polylineXyz.isEmpty()) {
            double[] first = polylineXyz.get(0);
            if (first != null && first.length > axis) {
                return first[axis];
            }
        }
        return Double.NaN;
    }

    public boolean hasBoardPlatformCoords() {
        return Double.isFinite(boardPlatformX) && Double.isFinite(boardPlatformY) && Double.isFinite(boardPlatformZ);
    }
}
