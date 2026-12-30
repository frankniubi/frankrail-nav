package ai.frankrail.nav.core;

public enum LayerKind {
    TUNNEL,
    SURFACE,
    ELEVATED;

    public static LayerKind fromOrdinal(int ord) {
        LayerKind[] vals = values();
        return (ord >= 0 && ord < vals.length) ? vals[ord] : SURFACE;
    }
}
