package ai.frankrail.nav.core;

public record NearestEdgeHit(
        RoadEdge edge,
        int edgeIndex,
        double projX,
        double projY,
        double projZ,
        double dist3d,
        double dist2d,
        double dy,
        double alongRatio,
        int nearestNodeId
) {
}
