package ai.frankrail.nav.core;

public enum FareControl {
    GATED,
    VALIDATOR_ONLY,
    GATELESS;

    public static FareControl fromOrdinal(int ord) {
        FareControl[] vals = values();
        return (ord >= 0 && ord < vals.length) ? vals[ord] : GATELESS;
    }
}
