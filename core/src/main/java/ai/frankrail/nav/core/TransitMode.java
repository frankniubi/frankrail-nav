package ai.frankrail.nav.core;

public enum TransitMode {
    METRO("地铁", "Metro", 22.0f, 0x00A878),
    LIGHT_RAIL("轻轨", "Light Rail", 14.0f, 0x0EA5E9),
    BUS("公交", "Bus", 12.5f, 0x568D54),
    HSR("高铁", "HSR", 55.0f, 0x2563EB),
    AIRPLANE("飞机", "Flight", 65.0f, 0x8B5CF6),
    BOAT("轮渡", "Ferry", 15.0f, 0x0284C7),
    CABLE_CAR("缆车", "Cable Car", 10.0f, 0xF59E0B);

    private final String labelZh;
    private final String labelEn;
    private final float defaultCruiseMps;
    private final int defaultColorRgb;

    TransitMode(String labelZh, String labelEn, float defaultCruiseMps, int defaultColorRgb) {
        this.labelZh = labelZh;
        this.labelEn = labelEn;
        this.defaultCruiseMps = defaultCruiseMps;
        this.defaultColorRgb = defaultColorRgb;
    }

    public String labelZh() {
        return labelZh;
    }

    public String labelEn() {
        return labelEn;
    }

    public String label(boolean zh) {
        return zh ? labelZh : labelEn;
    }

    public float defaultCruiseMps() {
        return defaultCruiseMps;
    }

    public int defaultColorRgb() {
        return defaultColorRgb;
    }

    public static TransitMode fromOrdinal(int ord) {
        TransitMode[] vals = values();
        return (ord >= 0 && ord < vals.length) ? vals[ord] : METRO;
    }
}
