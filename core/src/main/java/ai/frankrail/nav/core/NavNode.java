package ai.frankrail.nav.core;

public record NavNode(int id, double x, double y, double z, LayerKind layer) {
    public NavNode {
        layer = layer == null ? LayerKind.SURFACE : layer;
    }
}
