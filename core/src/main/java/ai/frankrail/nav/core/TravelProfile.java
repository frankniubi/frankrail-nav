package ai.frankrail.nav.core;

public enum TravelProfile {
    DRIVE_ONLY,
    WALK_ONLY,
    DRIVE_PLUS_TRANSIT,
    WALK_PLUS_TRANSIT;

    public boolean isTransitProfile() {
        return this == DRIVE_PLUS_TRANSIT || this == WALK_PLUS_TRANSIT;
    }
}
