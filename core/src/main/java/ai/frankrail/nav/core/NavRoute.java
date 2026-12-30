package ai.frankrail.nav.core;

import java.util.List;

public record NavRoute(
        String labelZh,
        String summaryZh,
        double totalDistanceM,
        double totalDurationSec,
        int transferCount,
        List<NavLeg> legs,
        List<double[]> smoothedMapPoints
) {
    public NavRoute {
        labelZh = labelZh == null ? "" : labelZh;
        summaryZh = summaryZh == null ? "" : summaryZh;
        legs = legs == null ? List.of() : List.copyOf(legs);
        smoothedMapPoints = smoothedMapPoints == null ? List.of() : List.copyOf(smoothedMapPoints);
    }
}
