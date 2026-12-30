package ai.frankrail.nav.core;

public record RoadEdge(
        int id,
        int fromNode,
        int toNode,
        float[] xyz,
        float lengthM,
        float widthM,
        Passability passability,
        LayerKind layer,
        String archetype,
        String nameZh,
        String nameEn,
        boolean proposed
) {
    public RoadEdge {
        xyz = xyz == null ? new float[0] : xyz;
        passability = passability == null ? Passability.PEDESTRIAN : passability;
        layer = layer == null ? LayerKind.SURFACE : layer;
        archetype = archetype == null ? "" : archetype;
        nameZh = nameZh == null ? "" : nameZh;
        nameEn = nameEn == null ? "" : nameEn;
    }

    public int pointCount() {
        return xyz.length / 3;
    }

    public double x(int i) {
        return xyz[i * 3];
    }

    public double y(int i) {
        return xyz[i * 3 + 1];
    }

    public double z(int i) {
        return xyz[i * 3 + 2];
    }

    public boolean isStairway() {
        return "stairway".equals(archetype);
    }

    public boolean isHighway() {
        return "automobility_highway".equals(archetype) || "multi_lane_highway".equals(archetype);
    }

    public String bilingualName() {
        return NavTextFormatter.formatBilingualRoad(nameZh, nameEn);
    }

    public String displayNameZh() {
        String bi = bilingualName();
        if (!bi.isEmpty()) {
            return bi;
        }
        return switch (layer) {
            case TUNNEL -> "地下通道";
            case ELEVATED -> "高架路段";
            case SURFACE -> passability == Passability.PEDESTRIAN ? "步行小径" : "无名道路";
        };
    }

    public RoadEdge withNameZh(String newNameZh, boolean newProposed) {
        return new RoadEdge(id, fromNode, toNode, xyz, lengthM, widthM, passability, layer,
                archetype, newNameZh == null ? "" : newNameZh, nameEn, newProposed);
    }

    /**
     * P0.3 hard geometry sanity gate: rejects edges with broken coordinates, vertical cliffs
     * exceeding passable slopes, or severe unverified elevation jumps between consecutive vertices.
     */
    public boolean hasBrokenGeometry(boolean driving) {
        int n = pointCount();
        if (n < 2 || !Float.isFinite(lengthM) || lengthM < 0.0f) {
            return true;
        }
        double maxSegDy = driving ? 4.5 : (isStairway() ? 10.0 : 6.0);
        for (int i = 0; i < n; i++) {
            float xi = xyz[i * 3];
            float yi = xyz[i * 3 + 1];
            float zi = xyz[i * 3 + 2];
            if (!Float.isFinite(xi) || !Float.isFinite(yi) || !Float.isFinite(zi)) {
                return true;
            }
            if (i > 0) {
                double dx = xi - xyz[(i - 1) * 3];
                double dy = Math.abs(yi - xyz[(i - 1) * 3 + 1]);
                double dz = zi - xyz[(i - 1) * 3 + 2];
                double d2 = Math.hypot(dx, dz);
                if (dy > 16.0) {
                    return true;
                }
                if (dy > maxSegDy && (d2 < 2.0 || (dy / Math.max(0.5, d2)) > (driving ? 1.15 : 1.65))) {
                    return true;
                }
            }
        }
        return false;
    }
}
