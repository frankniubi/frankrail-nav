package ai.frankrail.nav.core;

public enum Passability {
    DRIVABLE_STANDARD,
    DRIVABLE_OFFROAD,
    PEDESTRIAN,
    WATER;

    public boolean isDrivable() {
        return this == DRIVABLE_STANDARD || this == DRIVABLE_OFFROAD;
    }

    public boolean isWalkable() {
        return this != WATER;
    }

    public static Passability fromOrdinal(int ord) {
        Passability[] vals = values();
        return (ord >= 0 && ord < vals.length) ? vals[ord] : PEDESTRIAN;
    }
}
