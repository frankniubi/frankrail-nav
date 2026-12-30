package ai.frankrail.nav.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Precomputes clean, deduplicated, zoom-tiered road name label anchors from a {@link NavGraph}
 * for publication to the fullscreen world map overlay.
 *
 * <p>Tiers:
 * <ul>
 *   <li>{@code 0}: Highways, expressways ({@code automobility_highway} / {@code multi_lane_highway} / 快速路 / 高速),
 *       and major avenues ({@code >= 400m} combined length).</li>
 *   <li>{@code 1}: Urban marked avenues, bridges/viaducts ({@code urban_marked_avenue} / {@code bridge_viaduct}),
 *       and named roads ({@code >= 120m}).</li>
 *   <li>{@code 2}: Local named streets, alleys, and promenades.</li>
 * </ul>
 *
 * <p>Nearby segments sharing the same road name within {@code 300m} are merged into one cluster;
 * long corridors receive evenly spaced anchors roughly every {@code 350-500m} while guaranteeing
 * no two anchors of the same road name ever fall within {@code 300m} of each other.
 */
public final class RoadLabelBuilder {

    public static final int TIER_HIGHWAY = 0;
    public static final int TIER_ARTERIAL = 1;
    public static final int TIER_LOCAL = 2;

    /** Hard minimum pairwise 2D distance between two anchors carrying the same road name. */
    public static final double MIN_SAME_ROAD_SPACING_M = 300.0;

    /** Target spacing along long corridors (comfortably within 350-500m). */
    public static final double TARGET_CORRIDOR_SPACING_M = 400.0;

    /** Cluster merge radius for segments sharing the same road name. */
    private static final double CLUSTER_MERGE_RADIUS_M = 300.0;

    private RoadLabelBuilder() {
    }

    public record RoadLabelAnchor(
            double midX,
            double midY,
            double midZ,
            String roadNameZh,
            int tier,
            float headingDeg
    ) {
        /**
         * Packs this anchor into the exact zero-coupling ObjectShare contract array:
         * {@code Object[6] = {Double midX, Double midY, Double midZ, String roadNameZh, Integer tier, Float headingDeg}}.
         */
        public Object[] toShareArray() {
            return new Object[]{midX, midY, midZ, roadNameZh, tier, headingDeg};
        }
    }

    private record EdgeSample(
            RoadEdge edge,
            double midX,
            double midY,
            double midZ,
            float headingDeg,
            double lengthM,
            boolean surfaceOrElevated
    ) {}

    private record RankedAnchor(
            RoadLabelAnchor anchor,
            boolean hasNonProposed,
            double clusterLengthM
    ) {}

    public static List<Object[]> buildShareAnchors(NavGraph graph) {
        List<RoadLabelAnchor> anchors = buildAnchors(graph);
        if (anchors.isEmpty()) {
            return List.of();
        }
        List<Object[]> packed = new ArrayList<>(anchors.size());
        for (RoadLabelAnchor a : anchors) {
            packed.add(a.toShareArray());
        }
        return Collections.unmodifiableList(packed);
    }

    public static List<RoadLabelAnchor> buildAnchors(NavGraph graph) {
        if (graph == null || graph.edges().isEmpty()) {
            return List.of();
        }

        // 1. Group valid named road edges by clean roadNameZh (preserving best non-empty English name)
        Map<String, List<EdgeSample>> byName = new HashMap<>();
        Map<String, String> bestEnByZh = new HashMap<>();
        for (RoadEdge edge : graph.edges()) {
            if (edge == null || edge.pointCount() < 2) {
                continue;
            }
            if (edge.passability() == Passability.WATER || edge.isStairway()) {
                continue;
            }
            String nameZh = edge.nameZh() == null ? "" : edge.nameZh().trim();
            String nameEn = NavTextFormatter.resolveRoadEn(nameZh, edge.nameEn());
            String keyName = !nameZh.isEmpty() ? nameZh : nameEn;
            if (!isRenderableRoadName(keyName)) {
                continue;
            }
            if (!nameZh.isEmpty() && !nameEn.isEmpty()) {
                bestEnByZh.putIfAbsent(nameZh, nameEn);
            }
            EdgeSample sample = sampleMidpoint(edge);
            if (sample != null) {
                byName.computeIfAbsent(keyName, k -> new ArrayList<>()).add(sample);
            }
        }

        if (byName.isEmpty()) {
            return List.of();
        }

        List<RankedAnchor> ranked = new ArrayList<>(byName.size() * 2);
        double minSpaceSq = MIN_SAME_ROAD_SPACING_M * MIN_SAME_ROAD_SPACING_M;

        // 2. For each road name, merge nearby segments (<= 300m) into clusters and place clean spaced anchors
        for (Map.Entry<String, List<EdgeSample>> entry : byName.entrySet()) {
            String keyName = entry.getKey();
            String displayLabel = NavTextFormatter.formatBilingualRoad(keyName, bestEnByZh.getOrDefault(keyName, ""));
            List<EdgeSample> samples = entry.getValue();
            List<List<EdgeSample>> clusters = clusterByProximity(samples, CLUSTER_MERGE_RADIUS_M);

            // Process larger clusters first so primary corridors claim anchor spacing first
            if (clusters.size() > 1) {
                clusters.sort((a, b) -> Double.compare(totalLength(b), totalLength(a)));
            }
            List<RoadLabelAnchor> acceptedForName = new ArrayList<>();

            for (List<EdgeSample> cluster : clusters) {
                double clusterLen = totalLength(cluster);
                boolean hasNonProposed = false;
                for (EdgeSample s : cluster) {
                    if (!s.edge().proposed()) {
                        hasNonProposed = true;
                        break;
                    }
                }
                int tier = classifyTier(keyName, cluster, clusterLen);
                List<RoadLabelAnchor> candidates = placeClusterAnchors(displayLabel, tier, cluster);

                for (RoadLabelAnchor cand : candidates) {
                    if (isFarEnoughFromAll(cand, acceptedForName, minSpaceSq)) {
                        acceptedForName.add(cand);
                        ranked.add(new RankedAnchor(cand, hasNonProposed, clusterLen));
                    }
                }
            }
        }

        // 3. Priority sort: Tier 0 -> Tier 1 -> Tier 2; signed real roads first; longer corridors first
        ranked.sort(Comparator
                .comparingInt((RankedAnchor r) -> r.anchor().tier())
                .thenComparing((RankedAnchor r) -> !r.hasNonProposed())
                .thenComparing(Comparator.comparingDouble(RankedAnchor::clusterLengthM).reversed())
                .thenComparing(r -> r.anchor().roadNameZh()));

        List<RoadLabelAnchor> result = new ArrayList<>(ranked.size());
        for (RankedAnchor r : ranked) {
            result.add(r.anchor());
        }
        return Collections.unmodifiableList(result);
    }

    private static boolean isRenderableRoadName(String name) {
        if (name.isEmpty()) {
            return false;
        }
        return !name.equals("无名道路")
                && !name.equals("地下通道")
                && !name.equals("高架路段")
                && !name.equals("步行小径");
    }

    private static EdgeSample sampleMidpoint(RoadEdge edge) {
        float[] xyz = edge.xyz();
        int n = xyz.length / 3;
        if (n < 2) {
            return null;
        }
        double total = 0.0;
        for (int i = 0; i < n - 1; i++) {
            double dx = xyz[(i + 1) * 3] - xyz[i * 3];
            double dz = xyz[(i + 1) * 3 + 2] - xyz[i * 3 + 2];
            total += Math.hypot(dx, dz);
        }

        double mx, my, mz;
        double tangentDx, tangentDz;

        if (total < 1e-4) {
            mx = xyz[0];
            my = xyz[1];
            mz = xyz[2];
            tangentDx = xyz[(n - 1) * 3] - xyz[0];
            tangentDz = xyz[(n - 1) * 3 + 2] - xyz[2];
        } else {
            double half = total * 0.5;
            double acc = 0.0;
            mx = xyz[0];
            my = xyz[1];
            mz = xyz[2];
            tangentDx = xyz[(n - 1) * 3] - xyz[0];
            tangentDz = xyz[(n - 1) * 3 + 2] - xyz[2];

            for (int i = 0; i < n - 1; i++) {
                double ax = xyz[i * 3];
                double ay = xyz[i * 3 + 1];
                double az = xyz[i * 3 + 2];
                double bx = xyz[(i + 1) * 3];
                double by = xyz[(i + 1) * 3 + 1];
                double bz = xyz[(i + 1) * 3 + 2];
                double seg = Math.hypot(bx - ax, bz - az);
                if (acc + seg >= half && seg > 1e-6) {
                    double t = (half - acc) / seg;
                    mx = ax + (bx - ax) * t;
                    my = ay + (by - ay) * t;
                    mz = az + (bz - az) * t;
                    tangentDx = bx - ax;
                    tangentDz = bz - az;
                    break;
                }
                acc += seg;
            }
        }

        if (!Double.isFinite(mx) || !Double.isFinite(mz)) {
            return null;
        }
        float heading = normalizeLineHeadingDeg(tangentDx, tangentDz);
        double effLen = edge.lengthM() > 0.0f ? edge.lengthM() : total;
        boolean surfOrElev = edge.layer() != LayerKind.TUNNEL;
        return new EdgeSample(edge, mx, my, mz, heading, effLen, surfOrElev);
    }

    /**
     * Computes road axis heading in degrees {@code [0, 180)} where 0° is +X (East) and 90° is +Z (South).
     * Unsigned line orientation avoids upside-down rotated labels regardless of edge traversal direction.
     */
    private static float normalizeLineHeadingDeg(double dx, double dz) {
        if (Math.abs(dx) < 1e-6 && Math.abs(dz) < 1e-6) {
            return 0.0f;
        }
        double deg = Math.toDegrees(Math.atan2(dz, dx));
        while (deg < 0.0) {
            deg += 180.0;
        }
        while (deg >= 180.0) {
            deg -= 180.0;
        }
        return (float) deg;
    }

    private static List<List<EdgeSample>> clusterByProximity(List<EdgeSample> samples, double radiusM) {
        int n = samples.size();
        if (n <= 1) {
            return List.of(samples);
        }
        int[] parent = new int[n];
        for (int i = 0; i < n; i++) {
            parent[i] = i;
        }
        double rSq = radiusM * radiusM;
        for (int i = 0; i < n; i++) {
            EdgeSample a = samples.get(i);
            for (int j = i + 1; j < n; j++) {
                EdgeSample b = samples.get(j);
                double dx = a.midX() - b.midX();
                double dz = a.midZ() - b.midZ();
                if (dx * dx + dz * dz <= rSq) {
                    int ra = ufFind(parent, i);
                    int rb = ufFind(parent, j);
                    if (ra != rb) {
                        parent[ra] = rb;
                    }
                }
            }
        }
        Map<Integer, List<EdgeSample>> groups = new HashMap<>();
        for (int i = 0; i < n; i++) {
            groups.computeIfAbsent(ufFind(parent, i), k -> new ArrayList<>()).add(samples.get(i));
        }
        return new ArrayList<>(groups.values());
    }

    private static int ufFind(int[] p, int a) {
        while (p[a] != a) {
            p[a] = p[p[a]];
            a = p[a];
        }
        return a;
    }

    private static double totalLength(List<EdgeSample> cluster) {
        double sum = 0.0;
        for (EdgeSample s : cluster) {
            sum += s.lengthM();
        }
        return sum;
    }

    private static int classifyTier(String roadName, List<EdgeSample> cluster, double clusterLengthM) {
        boolean hasHighwayArch = false;
        boolean hasAvenueOrBridgeArch = false;
        boolean anyDrivable = false;
        float maxWidth = 0.0f;

        for (EdgeSample s : cluster) {
            RoadEdge e = s.edge();
            String arch = e.archetype();
            if (e.isHighway() || "automobility_highway".equals(arch) || "multi_lane_highway".equals(arch)) {
                hasHighwayArch = true;
            }
            if ("urban_marked_avenue".equals(arch) || "bridge_viaduct".equals(arch)
                    || "bridge".equals(arch) || "elevated_viaduct".equals(arch)) {
                hasAvenueOrBridgeArch = true;
            }
            if (e.passability().isDrivable()) {
                anyDrivable = true;
            }
            if (e.widthM() > maxWidth) {
                maxWidth = e.widthM();
            }
        }

        boolean expresswayName = roadName.contains("快速")
                || roadName.contains("高速")
                || roadName.contains("快线")
                || roadName.contains("环线");
        boolean avenueName = roadName.contains("大道") || roadName.contains("大路");

        if (hasHighwayArch || expresswayName
                || (clusterLengthM >= 400.0 && (avenueName || hasAvenueOrBridgeArch || (anyDrivable && maxWidth >= 6.0f)))) {
            return TIER_HIGHWAY;
        }
        if (hasAvenueOrBridgeArch || clusterLengthM >= 120.0 || avenueName || roadName.contains("大桥")) {
            return TIER_ARTERIAL;
        }
        return TIER_LOCAL;
    }

    private static List<RoadLabelAnchor> placeClusterAnchors(String roadName, int tier, List<EdgeSample> cluster) {
        // Prefer surface / elevated edges when placing visible surface-map labels
        List<EdgeSample> preferred = new ArrayList<>();
        for (EdgeSample s : cluster) {
            if (s.surfaceOrElevated()) {
                preferred.add(s);
            }
        }
        List<EdgeSample> working = preferred.isEmpty() ? cluster : preferred;

        double minX = Double.POSITIVE_INFINITY, maxX = Double.NEGATIVE_INFINITY;
        double minZ = Double.POSITIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
        double sumX = 0.0, sumZ = 0.0, sumW = 0.0;

        for (EdgeSample s : working) {
            if (s.midX() < minX) minX = s.midX();
            if (s.midX() > maxX) maxX = s.midX();
            if (s.midZ() < minZ) minZ = s.midZ();
            if (s.midZ() > maxZ) maxZ = s.midZ();
            double w = Math.max(1.0, s.lengthM());
            sumX += s.midX() * w;
            sumZ += s.midZ() * w;
            sumW += w;
        }

        double spanX = maxX - minX;
        double spanZ = maxZ - minZ;
        double diagSpan = Math.hypot(spanX, spanZ);

        // Short or compact road (< 450m span): emit 1 representative anchor nearest length-weighted centroid
        if (diagSpan < 450.0) {
            double cx = sumW > 0 ? sumX / sumW : working.get(0).midX();
            double cz = sumW > 0 ? sumZ / sumW : working.get(0).midZ();
            EdgeSample best = pickBestRepresentative(working, cx, cz);
            return List.of(toAnchor(best, roadName, tier));
        }

        // Long corridor (>= 450m): sort along dominant spatial axis and pick evenly spaced anchors (~400m apart)
        boolean alongX = spanX >= spanZ;
        List<EdgeSample> ordered = new ArrayList<>(working);
        ordered.sort(Comparator.comparingDouble(s -> alongX ? s.midX() : s.midZ()));

        double axisMin = alongX ? minX : minZ;
        double axisMax = alongX ? maxX : maxZ;
        double axisSpan = Math.max(1.0, axisMax - axisMin);
        int targetCount = Math.max(1, (int) Math.round(axisSpan / TARGET_CORRIDOR_SPACING_M));
        double step = axisSpan / targetCount;
        double minSpaceSq = MIN_SAME_ROAD_SPACING_M * MIN_SAME_ROAD_SPACING_M;

        List<RoadLabelAnchor> placed = new ArrayList<>(targetCount + 1);
        for (int k = 0; k < targetCount; k++) {
            double targetCoord = axisMin + (k + 0.5) * step;
            EdgeSample best = null;
            double bestScore = Double.POSITIVE_INFINITY;
            for (EdgeSample s : ordered) {
                double coord = alongX ? s.midX() : s.midZ();
                double delta = Math.abs(coord - targetCoord);
                if (delta > step * 0.65) {
                    continue;
                }
                // Slight preference for longer straight segments near the target slot
                double score = delta - Math.min(20.0, s.lengthM() * 0.15);
                if (score < bestScore) {
                    bestScore = score;
                    best = s;
                }
            }
            if (best != null) {
                RoadLabelAnchor cand = toAnchor(best, roadName, tier);
                if (isFarEnoughFromAll(cand, placed, minSpaceSq)) {
                    placed.add(cand);
                }
            }
        }

        if (placed.isEmpty()) {
            double cx = sumW > 0 ? sumX / sumW : ordered.get(ordered.size() / 2).midX();
            double cz = sumW > 0 ? sumZ / sumW : ordered.get(ordered.size() / 2).midZ();
            placed.add(toAnchor(pickBestRepresentative(ordered, cx, cz), roadName, tier));
        }
        return placed;
    }

    private static EdgeSample pickBestRepresentative(List<EdgeSample> samples, double cx, double cz) {
        EdgeSample best = samples.get(0);
        double bestScore = Double.POSITIVE_INFINITY;
        for (EdgeSample s : samples) {
            double dist = Math.hypot(s.midX() - cx, s.midZ() - cz);
            double score = dist - Math.min(25.0, s.lengthM() * 0.2);
            if (score < bestScore) {
                bestScore = score;
                best = s;
            }
        }
        return best;
    }

    private static RoadLabelAnchor toAnchor(EdgeSample s, String roadName, int tier) {
        return new RoadLabelAnchor(s.midX(), s.midY(), s.midZ(), roadName, tier, s.headingDeg());
    }

    private static boolean isFarEnoughFromAll(RoadLabelAnchor cand, List<RoadLabelAnchor> existing, double minDistSq) {
        for (RoadLabelAnchor other : existing) {
            double dx = cand.midX() - other.midX();
            double dz = cand.midZ() - other.midZ();
            if (dx * dx + dz * dz < minDistSq) {
                return false;
            }
        }
        return true;
    }
}
