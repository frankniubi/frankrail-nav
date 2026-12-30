package ai.frankrail.nav.core;

public record StationExit(
        int id,
        long stationId,
        String stationNameZh,
        String stationNameEn,
        String exitCode,
        double x,
        double y,
        double z,
        int snappedNodeId,
        float snapDistM,
        FareControl fareControl,
        String roadHint
) {
    public StationExit {
        stationNameZh = stationNameZh == null ? "" : stationNameZh;
        stationNameEn = stationNameEn == null ? "" : stationNameEn;
        exitCode = exitCode == null ? "" : exitCode;
        fareControl = fareControl == null ? FareControl.GATELESS : fareControl;
        roadHint = roadHint == null ? "" : roadHint;
    }

    public String displayLabelZh() {
        String st = stationNameZh.isEmpty() ? stationNameEn : stationNameZh;
        if (exitCode.isEmpty() || "MAIN".equalsIgnoreCase(exitCode)) {
            return st.endsWith("站") ? st : st + "站";
        }
        String base = st.endsWith("站") ? st : st + "站";
        return base + " " + exitCode + "口";
    }
}
