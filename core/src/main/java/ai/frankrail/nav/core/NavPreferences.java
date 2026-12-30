package ai.frankrail.nav.core;

public record NavPreferences(
        TravelProfile profile,
        boolean avoidHsr,
        boolean avoidAirplane,
        boolean avoidMetro,
        boolean avoidLightRail,
        boolean avoidBus,
        boolean avoidBoat,
        boolean avoidCableCar,
        boolean fewerTransfers,
        boolean allowOffroadWheels
) {
    public NavPreferences {
        profile = profile == null ? TravelProfile.DRIVE_PLUS_TRANSIT : profile;
    }

    public static NavPreferences defaults() {
        return new NavPreferences(
                TravelProfile.DRIVE_PLUS_TRANSIT,
                false, false, false, false, false, false, false,
                false, false
        );
    }

    public static NavPreferences driveOnly() {
        return new NavPreferences(
                TravelProfile.DRIVE_ONLY,
                false, false, false, false, false, false, false,
                false, false
        );
    }

    public static NavPreferences walkOnly() {
        return new NavPreferences(
                TravelProfile.WALK_ONLY,
                false, false, false, false, false, false, false,
                false, false
        );
    }

    public static NavPreferences walkPlusTransit() {
        return new NavPreferences(
                TravelProfile.WALK_PLUS_TRANSIT,
                false, false, false, false, false, false, false,
                false, false
        );
    }

    public boolean allowsMode(TransitMode mode) {
        if (mode == null || !profile.isTransitProfile()) {
            return false;
        }
        return switch (mode) {
            case METRO -> !avoidMetro;
            case LIGHT_RAIL -> !avoidLightRail;
            case BUS -> !avoidBus;
            case HSR -> !avoidHsr;
            case AIRPLANE -> !avoidAirplane;
            case BOAT -> !avoidBoat;
            case CABLE_CAR -> !avoidCableCar;
        };
    }

    public boolean allowsAnyTransitMode() {
        for (TransitMode m : TransitMode.values()) {
            if (allowsMode(m)) {
                return true;
            }
        }
        return false;
    }

    public NavPreferences withProfile(TravelProfile p) {
        return new NavPreferences(p, avoidHsr, avoidAirplane, avoidMetro, avoidLightRail,
                avoidBus, avoidBoat, avoidCableCar, fewerTransfers, allowOffroadWheels);
    }

    public NavPreferences withAvoidHsr(boolean v) {
        return new NavPreferences(profile, v, avoidAirplane, avoidMetro, avoidLightRail,
                avoidBus, avoidBoat, avoidCableCar, fewerTransfers, allowOffroadWheels);
    }

    public NavPreferences withAvoidAirplane(boolean v) {
        return new NavPreferences(profile, avoidHsr, v, avoidMetro, avoidLightRail,
                avoidBus, avoidBoat, avoidCableCar, fewerTransfers, allowOffroadWheels);
    }

    public NavPreferences withAvoidMetro(boolean v) {
        return new NavPreferences(profile, avoidHsr, avoidAirplane, v, avoidLightRail,
                avoidBus, avoidBoat, avoidCableCar, fewerTransfers, allowOffroadWheels);
    }

    public NavPreferences withAvoidLightRail(boolean v) {
        return new NavPreferences(profile, avoidHsr, avoidAirplane, avoidMetro, v,
                avoidBus, avoidBoat, avoidCableCar, fewerTransfers, allowOffroadWheels);
    }

    public NavPreferences withAvoidBus(boolean v) {
        return new NavPreferences(profile, avoidHsr, avoidAirplane, avoidMetro, avoidLightRail,
                v, avoidBoat, avoidCableCar, fewerTransfers, allowOffroadWheels);
    }

    public NavPreferences withAvoidBoat(boolean v) {
        return new NavPreferences(profile, avoidHsr, avoidAirplane, avoidMetro, avoidLightRail,
                avoidBus, v, avoidCableCar, fewerTransfers, allowOffroadWheels);
    }

    public NavPreferences withAvoidCableCar(boolean v) {
        return new NavPreferences(profile, avoidHsr, avoidAirplane, avoidMetro, avoidLightRail,
                avoidBus, avoidBoat, v, fewerTransfers, allowOffroadWheels);
    }

    public NavPreferences withFewerTransfers(boolean v) {
        return new NavPreferences(profile, avoidHsr, avoidAirplane, avoidMetro, avoidLightRail,
                avoidBus, avoidBoat, avoidCableCar, v, allowOffroadWheels);
    }

    public NavPreferences withAllowOffroadWheels(boolean v) {
        return new NavPreferences(profile, avoidHsr, avoidAirplane, avoidMetro, avoidLightRail,
                avoidBus, avoidBoat, avoidCableCar, fewerTransfers, v);
    }
}
