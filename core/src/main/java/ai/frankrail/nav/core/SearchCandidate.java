package ai.frankrail.nav.core;

public record SearchCandidate(
        String id,
        Category category,
        String titleZh,
        String subtitleZh,
        double x,
        double y,
        double z,
        long stationId,
        String exitCode
) {
    public enum Category {
        STATION_EXIT,
        ROAD,
        LANDMARK,
        COORDINATE
    }

    public SearchCandidate {
        id = id == null ? "" : id;
        category = category == null ? Category.LANDMARK : category;
        titleZh = titleZh == null ? "" : titleZh;
        subtitleZh = subtitleZh == null ? "" : subtitleZh;
        exitCode = exitCode == null ? "" : exitCode;
    }
}
