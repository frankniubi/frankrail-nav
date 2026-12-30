package ai.frankrail.nav.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Optional {@code TGE0} directed rail-hop track geometry between two consecutive MTR platforms.
 * Stored separately from {@link NavLeg#polylineXyz()} so {@link NavSession} stop-index semantics
 * remain untouched while maps render true curved MTR tracks.
 */
public record RailHopGeometry(
        long fromPlatformId,
        long toPlatformId,
        int flags,
        float[] xyz
) {
    /** Bit 0: verified real MTR rail polyline traced via RailMath ({@code pointCount >= 2}). */
    public static final int FLAG_TRACED = 0x01;
    /** Bit 1: dashed / airplane / untraced fallback hop. */
    public static final int FLAG_DASHED_FALLBACK = 0x02;
    /** Bit 2: invisible street-running bus/tram rail (e.g. Y1/Y2). */
    public static final int FLAG_INVISIBLE_RAIL = 0x04;

    public RailHopGeometry {
        xyz = xyz == null ? new float[0] : xyz;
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

    public boolean isTraced() {
        return (flags & FLAG_TRACED) != 0 && pointCount() >= 2;
    }

    public boolean isDashedFallback() {
        return (flags & FLAG_DASHED_FALLBACK) != 0 || !isTraced();
    }

    public boolean isInvisibleRail() {
        return (flags & FLAG_INVISIBLE_RAIL) != 0;
    }

    public List<double[]> toPointsList() {
        int n = pointCount();
        if (n == 0) {
            return List.of();
        }
        List<double[]> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            out.add(new double[]{x(i), y(i), z(i)});
        }
        return Collections.unmodifiableList(out);
    }
}
