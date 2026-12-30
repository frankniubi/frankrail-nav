package ai.frankrail.nav.core;

import java.util.List;
import java.util.Locale;

public record TransitRoute(
        long routeId,
        String routeNameZh,
        String routeNameEn,
        TransitMode mode,
        int colorRgb,
        float cruiseSpeedMps,
        float headwaySec,
        List<TransitStop> stops
) {
    public TransitRoute {
        routeNameZh = routeNameZh == null ? "" : routeNameZh;
        routeNameEn = routeNameEn == null ? "" : routeNameEn;
        mode = mode == null ? TransitMode.METRO : mode;
        stops = stops == null ? List.of() : List.copyOf(stops);
    }

    public boolean isOperational() {
        if (headwaySec <= 0.0f || stops.size() < 2) {
            return false;
        }
        String lowerZh = routeNameZh.toLowerCase(Locale.ROOT);
        String lowerEn = routeNameEn.toLowerCase(Locale.ROOT);
        if (lowerZh.startsWith("test-") || lowerEn.startsWith("test-")
                || lowerZh.contains("test-fast") || lowerZh.contains("test-slow")
                || lowerEn.contains("test-fast") || lowerEn.contains("test-slow")
                || "无".equals(routeNameZh)) {
            return false;
        }
        return true;
    }

    public String displayNameZh() {
        if (!routeNameZh.isEmpty()) {
            return routeNameZh;
        }
        return !routeNameEn.isEmpty() ? routeNameEn : mode.labelZh();
    }

    /** Returns {@code true} when this route is a circular/loop route (closed first==last or loop-named). */
    public boolean isCircular() {
        if (stops.size() >= 3 && stops.get(0).stationId() == stops.get(stops.size() - 1).stationId()) {
            return true;
        }
        if (routeNameZh.contains("环") || routeNameZh.contains("環")
                || routeNameZh.contains("内圈") || routeNameZh.contains("外圈")
                || routeNameZh.contains("内环") || routeNameZh.contains("外环")) {
            return true;
        }
        return routeNameEn.toLowerCase(Locale.ROOT).contains("loop");
    }

    /**
     * Returns the clean terminus station name of this route when boarding at {@code boardStopIndex},
     * handling circular/loop routes gracefully so passengers always see an unambiguous travel direction.
     */
    public String terminusNameZh(int boardStopIndex) {
        if (stops.isEmpty()) {
            return "";
        }
        int idx = Math.max(0, Math.min(boardStopIndex, stops.size() - 1));
        TransitStop boardStop = stops.get(idx);
        boolean closedLoop = stops.size() >= 3
                && stops.get(0).stationId() == stops.get(stops.size() - 1).stationId();

        if (closedLoop) {
            for (int i = idx + 1; i < stops.size(); i++) {
                TransitStop cand = stops.get(i);
                String nm = cleanStopStationNameZh(cand.stationNameZh());
                if (!nm.isEmpty() && cand.stationId() != boardStop.stationId()) {
                    return nm;
                }
            }
            for (int i = 0; i < idx; i++) {
                TransitStop cand = stops.get(i);
                String nm = cleanStopStationNameZh(cand.stationNameZh());
                if (!nm.isEmpty() && cand.stationId() != boardStop.stationId()) {
                    return nm;
                }
            }
            return "环线";
        }

        for (int i = stops.size() - 1; i >= 0; i--) {
            String nm = cleanStopStationNameZh(stops.get(i).stationNameZh());
            if (!nm.isEmpty()) {
                return nm;
            }
        }
        return isCircular() ? "环线" : "";
    }

    /** Extracts a compact route number/code (e.g. {@code "14"} from {@code "14号线"}, {@code "Y1"} from {@code "Y1路"}). */
    public String routeNumber() {
        return extractRouteNumber(routeNameZh, routeNameEn);
    }

    public static String extractRouteNumber(String routeNameZh, String routeNameEn) {
        String zh = cleanStopStationNameZh(routeNameZh);
        if (!zh.isEmpty()) {
            for (String suf : new String[]{"号线", "號線", "号線", "號线"}) {
                if (zh.endsWith(suf) && zh.length() > suf.length()) {
                    return zh.substring(0, zh.length() - suf.length()).trim();
                }
            }
            for (String suf : new String[]{"路", "线", "線"}) {
                if (zh.endsWith(suf) && zh.length() > suf.length() && zh.length() <= 5) {
                    return zh.substring(0, zh.length() - suf.length()).trim();
                }
            }
            if (zh.length() <= 6) {
                return zh;
            }
        }
        String en = cleanStopStationNameZh(routeNameEn);
        if (!en.isEmpty()) {
            String lower = en.toLowerCase(Locale.ROOT);
            if (lower.startsWith("line ") && en.length() > 5) {
                return en.substring(5).trim();
            }
            if (lower.startsWith("route ") && en.length() > 6) {
                return en.substring(6).trim();
            }
            if (en.length() <= 6) {
                return en;
            }
        }
        return "";
    }

    private static String cleanStopStationNameZh(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String s = raw.trim();
        int pipe = s.indexOf('|');
        if (pipe > 0) {
            s = s.substring(0, pipe).trim();
        }
        return s;
    }
}
