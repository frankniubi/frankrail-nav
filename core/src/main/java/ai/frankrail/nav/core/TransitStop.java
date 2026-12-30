package ai.frankrail.nav.core;

public record TransitStop(
        long platformId,
        String platformName,
        long stationId,
        String stationNameZh,
        double x,
        double y,
        double z,
        float dwellSec
) {
    public TransitStop {
        platformName = platformName == null ? "" : platformName;
        stationNameZh = stationNameZh == null ? "" : stationNameZh;
    }
}
