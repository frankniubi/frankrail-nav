package ai.frankrail.nav.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Derives dense display polylines and transit line-badge descriptors for {@link NavRoute} legs
 * from {@link NavGraph}'s optional {@code TGE0} rail-track geometry table WITHOUT mutating
 * {@link NavLeg#polylineXyz()} (which remains the stop list indexed by {@link NavSession}).
 */
public final class TransitGeometryResolver {

    private static final int DRIVE_DEFAULT_RGB = 0x10B981;
    private static final int WALK_DEFAULT_RGB = 0x60A5FA;
    private static final int TRANSIT_DEFAULT_RGB = 0x00A878;

    private TransitGeometryResolver() {
    }

    public record ResolvedLegDisplay(
            NavLeg.LegKind kind,
            TransitMode transitMode,
            int colorRgb,
            boolean traced,
            boolean dashed,
            String label,
            String shortLabel,
            List<double[]> points,
            double[] badgeMidpoint
    ) {}

    public record ObjectShareTransitPayload(
            List<double[]> fullPolyline,
            List<Map<String, Object>> legPolylines,
            List<Map<String, Object>> transitBadges
    ) {}

    /**
     * Resolves the display polyline for a single {@link NavLeg}.
     * For {@code TRANSIT} legs, stitches consecutive {@code (fromPlatformId, toPlatformId)}
     * {@link RailHopGeometry} entries from {@code graph} when present and traced.
     * Airplane legs and untraced fallback hops are explicitly marked {@code dashed = true, traced = false}.
     */
    public static ResolvedLegDisplay resolveLegDisplay(
            NavGraph graph,
            NavLeg leg,
            NavTextFormatter.BilingualLookup lookup,
            boolean zh
    ) {
        if (leg == null) {
            return new ResolvedLegDisplay(NavLeg.LegKind.WALK, null, WALK_DEFAULT_RGB,
                    false, true, "", "", List.of(), null);
        }
        NavTextFormatter.BilingualLookup dict = lookup == null ? NavTextFormatter.BilingualLookup.EMPTY : lookup;

        if (leg.kind() != NavLeg.LegKind.TRANSIT) {
            List<double[]> raw = leg.polylineXyz();
            List<double[]> display;
            if (raw != null && raw.size() >= 3) {
                try {
                    List<double[]> smooth = RoadCurve.smooth3d(raw, 1.25, 1.5, 4);
                    display = (smooth != null && smooth.size() >= 2) ? smooth : raw;
                } catch (Exception ignored) {
                    display = raw;
                }
            } else {
                display = raw == null ? List.of() : raw;
            }
            int rgb = leg.colorRgb() != 0 ? (leg.colorRgb() & 0xFFFFFF)
                    : (leg.kind() == NavLeg.LegKind.WALK ? WALK_DEFAULT_RGB : DRIVE_DEFAULT_RGB);
            return new ResolvedLegDisplay(
                    leg.kind(), null, rgb,
                    true, leg.kind() == NavLeg.LegKind.WALK,
                    "", "", Collections.unmodifiableList(display), null
            );
        }

        int rgb = leg.colorRgb() != 0 ? (leg.colorRgb() & 0xFFFFFF)
                : (leg.transitMode() != null ? leg.transitMode().defaultColorRgb() : TRANSIT_DEFAULT_RGB);
        String lineLabel = dict.formatTransitLine(leg.titleZh(), leg.transitMode(), zh);
        String shortLabel = compactLineLabel(leg.titleZh(), lineLabel);
        boolean isAirplane = leg.transitMode() == TransitMode.AIRPLANE;

        // Resolve dense TGE0 rail hops along the matched TransitRoute stop slice
        List<double[]> dense = new ArrayList<>();
        boolean tracedAny = false;
        boolean allTraced = false;
        boolean dashed = isAirplane;

        TransitRoute rt = (graph != null && leg.routeId() != 0L) ? graph.transitRouteById(leg.routeId()) : null;
        if (!isAirplane && rt != null && rt.stops().size() >= 2) {
            int[] slice = findStopSlice(rt.stops(), leg.boardPlatformId(), leg.alightPlatformId(), leg.stopCount());
            if (slice != null) {
                int bIdx = slice[0];
                int aIdx = slice[1];
                allTraced = true;
                for (int i = bIdx; i < aIdx; i++) {
                    TransitStop sFrom = rt.stops().get(i);
                    TransitStop sTo = rt.stops().get(i + 1);
                    RailHopGeometry hop = graph.railHopGeometry(sFrom.platformId(), sTo.platformId());
                    if (hop != null && hop.isTraced()) {
                        tracedAny = true;
                        if (hop.isDashedFallback()) {
                            dashed = true;
                        }
                        int pc = hop.pointCount();
                        for (int p = 0; p < pc; p++) {
                            appendDistinct(dense, hop.x(p), hop.y(p), hop.z(p));
                        }
                    } else {
                        allTraced = false;
                        dashed = true;
                        appendDistinct(dense, sFrom.x(), sFrom.y(), sFrom.z());
                        appendDistinct(dense, sTo.x(), sTo.y(), sTo.z());
                    }
                }
            }
        }

        if (dense.size() < 2) {
            // Fall back to stop list from leg.polylineXyz()
            for (double[] p : leg.polylineXyz()) {
                if (p != null && p.length >= 3) {
                    appendDistinct(dense, p[0], p[1], p[2]);
                }
            }
            allTraced = false;
            tracedAny = false;
            dashed = true;
        }

        boolean isTraced = !isAirplane && tracedAny && allTraced;
        if (isAirplane) {
            dashed = true;
            isTraced = false;
        }
        double[] mid = midpointAlongPolyline(dense);
        return new ResolvedLegDisplay(
                NavLeg.LegKind.TRANSIT, leg.transitMode(), rgb,
                isTraced, dashed, lineLabel, shortLabel,
                Collections.unmodifiableList(dense), mid
        );
    }

    /**
     * Builds full dense `{x, y, z, modeOrd, colorRgb}` map points for a route using {@code TGE0}
     * geometry for traced transit legs and smoothed road curves for road/walk legs.
     */
    public static List<double[]> buildDisplayMapPoints(NavGraph graph, NavRoute route) {
        if (route == null) {
            return List.of();
        }
        List<NavLeg> legs = route.legs();
        if (legs == null || legs.isEmpty()) {
            return route.smoothedMapPoints();
        }
        List<double[]> out = new ArrayList<>();
        for (NavLeg leg : legs) {
            ResolvedLegDisplay disp = resolveLegDisplay(graph, leg, NavTextFormatter.BilingualLookup.EMPTY, true);
            double modeOrd = leg.kind().ordinal();
            double color = disp.colorRgb();
            for (double[] p : disp.points()) {
                if (p != null && p.length >= 3) {
                    out.add(new double[]{p[0], p[1], p[2], modeOrd, color});
                }
            }
        }
        return Collections.unmodifiableList(out);
    }

    /**
     * Builds the exact `#182 / #187` {@code ObjectShare} payload ({@code fullPolyline},
     * {@code legPolylines}, {@code transitBadges}) consumed by VoxelMap {@code WorldMapNavOverlay}.
     */
    public static ObjectShareTransitPayload buildObjectSharePayload(
            NavGraph graph,
            NavRoute route,
            NavTextFormatter.BilingualLookup lookup,
            boolean zh
    ) {
        if (route == null || route.legs().isEmpty()) {
            return new ObjectShareTransitPayload(List.of(), List.of(), List.of());
        }
        List<double[]> full = new ArrayList<>();
        List<Map<String, Object>> legPolys = new ArrayList<>(route.legs().size());
        List<Map<String, Object>> badges = new ArrayList<>();

        List<NavLeg> legs = route.legs();
        for (int li = 0; li < legs.size(); li++) {
            NavLeg leg = legs.get(li);
            ResolvedLegDisplay disp = resolveLegDisplay(graph, leg, lookup, zh);

            double modeOrd = leg.kind().ordinal();
            double rgb = disp.colorRgb();
            for (double[] p : disp.points()) {
                if (p != null && p.length >= 3) {
                    full.add(new double[]{p[0], p[1], p[2], modeOrd, rgb});
                }
            }

            Map<String, Object> legMap = new LinkedHashMap<>(8);
            legMap.put("kind", leg.kind().name());
            legMap.put("transitMode", leg.transitMode() == null ? "" : leg.transitMode().name());
            legMap.put("colorRgb", disp.colorRgb());
            legMap.put("dashed", disp.dashed());
            legMap.put("traced", disp.traced());
            legMap.put("label", disp.label());
            legMap.put("points", disp.points());
            legPolys.add(Collections.unmodifiableMap(legMap));

            if (leg.kind() == NavLeg.LegKind.TRANSIT && disp.badgeMidpoint() != null) {
                double[] mid = disp.badgeMidpoint();
                Map<String, Object> badge = new LinkedHashMap<>(10);
                badge.put("x", mid[0]);
                badge.put("y", mid[1]);
                badge.put("z", mid[2]);
                badge.put("label", disp.label());
                badge.put("shortLabel", disp.shortLabel());
                badge.put("colorRgb", disp.colorRgb());
                badge.put("transitMode", leg.transitMode() == null ? "METRO" : leg.transitMode().name());
                badge.put("dashed", disp.dashed());
                badge.put("routeId", leg.routeId());
                badge.put("legIndex", li);
                badges.add(Collections.unmodifiableMap(badge));
            }
        }

        return new ObjectShareTransitPayload(
                Collections.unmodifiableList(full),
                Collections.unmodifiableList(legPolys),
                Collections.unmodifiableList(badges)
        );
    }

    /**
     * Computes the exact point at 50% arc-length along a 3D polyline.
     */
    public static double[] midpointAlongPolyline(List<double[]> pts) {
        if (pts == null || pts.isEmpty()) {
            return null;
        }
        if (pts.size() == 1) {
            return pts.get(0).clone();
        }
        double[] cum = new double[pts.size()];
        for (int i = 1; i < pts.size(); i++) {
            double[] a = pts.get(i - 1);
            double[] b = pts.get(i);
            cum[i] = cum[i - 1] + NavRouter.dist3d(a[0], a[1], a[2], b[0], b[1], b[2]);
        }
        double total = cum[pts.size() - 1];
        if (total < 1e-6) {
            return pts.get(pts.size() / 2).clone();
        }
        double target = total * 0.5;
        for (int i = 0; i < pts.size() - 1; i++) {
            if (cum[i + 1] >= target) {
                double seg = cum[i + 1] - cum[i];
                double t = seg > 1e-6 ? Math.max(0.0, Math.min(1.0, (target - cum[i]) / seg)) : 0.0;
                double[] a = pts.get(i);
                double[] b = pts.get(i + 1);
                return new double[]{
                        a[0] + (b[0] - a[0]) * t,
                        a[1] + (b[1] - a[1]) * t,
                        a[2] + (b[2] - a[2]) * t
                };
            }
        }
        return pts.get(pts.size() / 2).clone();
    }

    private static int[] findStopSlice(List<TransitStop> stops, long boardPid, long alightPid, int expectedStops) {
        if (stops == null || stops.size() < 2 || boardPid == 0L || alightPid == 0L) {
            return null;
        }
        int bestB = -1;
        int bestA = -1;
        int bestErr = Integer.MAX_VALUE;
        for (int i = 0; i < stops.size() - 1; i++) {
            if (stops.get(i).platformId() != boardPid) continue;
            for (int j = i + 1; j < stops.size(); j++) {
                if (stops.get(j).platformId() != alightPid) continue;
                int diff = j - i;
                int err = expectedStops > 0 ? Math.abs(diff - expectedStops) : diff;
                if (err < bestErr) {
                    bestErr = err;
                    bestB = i;
                    bestA = j;
                }
            }
        }
        return (bestB >= 0 && bestA > bestB) ? new int[]{bestB, bestA} : null;
    }

    private static String compactLineLabel(String rawTitleZh, String fullFormatted) {
        String stripped = NavTextFormatter.stripTransitTitlePrefix(rawTitleZh);
        if (!stripped.isEmpty() && stripped.length() <= 10) {
            return stripped;
        }
        return fullFormatted == null ? "" : fullFormatted;
    }

    private static void appendDistinct(List<double[]> out, double x, double y, double z) {
        if (!out.isEmpty()) {
            double[] last = out.get(out.size() - 1);
            if (Math.abs(last[0] - x) < 1e-3 && Math.abs(last[1] - y) < 1e-3 && Math.abs(last[2] - z) < 1e-3) {
                return;
            }
        }
        out.add(new double[]{x, y, z});
    }
}
