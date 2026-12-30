package ai.frankrail.nav.core;

/**
 * Structured destination descriptor enabling OTP2 direct-station matching and Valhalla-style
 * multi-segment named-road corridor matching while keeping 100% compatibility with coordinate calls.
 */
public record NavTarget(
        Kind kind,
        double x,
        double y,
        double z,
        boolean unknownY,
        boolean isStationExit,
        long stationId,
        String exitCode,
        String roadNameZh,
        String labelZh
) {
    public enum Kind {
        POINT,
        STATION,
        ROAD_CORRIDOR
    }

    public NavTarget {
        kind = kind == null ? Kind.POINT : kind;
        exitCode = exitCode == null ? "" : exitCode.trim();
        roadNameZh = roadNameZh == null ? "" : roadNameZh.trim();
        labelZh = (labelZh == null || labelZh.isBlank()) ? "目的地" : labelZh.trim();
    }

    public static NavTarget ofPoint(
            double x, double y, double z,
            boolean unknownY, boolean isStationExit,
            String labelZh
    ) {
        return new NavTarget(Kind.POINT, x, y, z, unknownY, isStationExit, 0L, "", "", labelZh);
    }

    public static NavTarget ofStation(
            long stationId,
            double x, double y, double z,
            String exitCode,
            String labelZh
    ) {
        return new NavTarget(Kind.STATION, x, y, z, false, true, stationId, exitCode, "", labelZh);
    }

    public static NavTarget ofRoadCorridor(
            String roadNameZh,
            double x, double y, double z,
            String labelZh
    ) {
        String cleanRoad = canonicalRoadName(roadNameZh);
        String lbl = (labelZh == null || labelZh.isBlank()) ? cleanRoad : labelZh;
        return new NavTarget(Kind.ROAD_CORRIDOR, x, y, z, false, false, 0L, "", cleanRoad, lbl);
    }

    public static NavTarget fromSearchCandidate(SearchCandidate cand, boolean unknownY) {
        if (cand == null) {
            return ofPoint(0, 64, 0, unknownY, false, "目的地");
        }
        if (cand.stationId() != 0L) {
            return ofStation(cand.stationId(), cand.x(), cand.y(), cand.z(), cand.exitCode(), cand.titleZh());
        }
        if (cand.category() == SearchCandidate.Category.ROAD) {
            return ofRoadCorridor(cand.titleZh(), cand.x(), cand.y(), cand.z(), cand.titleZh());
        }
        boolean isExit = cand.category() == SearchCandidate.Category.STATION_EXIT;
        return ofPoint(cand.x(), cand.y(), cand.z(), unknownY, isExit, cand.titleZh());
    }

    /** Strips trailing bilingual English suffix (e.g. "桃北大道 Doyuesai Ave" -> "桃北大道"). */
    public static String canonicalRoadName(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String t = raw.trim();
        // If starts with CJK and contains a space followed by ASCII letters, strip English tail
        if (t.charAt(0) >= 0x3000) {
            int sp = t.indexOf(' ');
            if (sp > 0 && sp + 1 < t.length() && t.charAt(sp + 1) < 0x0080) {
                return t.substring(0, sp).trim();
            }
        }
        return t;
    }
}
