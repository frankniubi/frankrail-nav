package ai.frankrail.nav.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * 3D Douglas-Peucker polyline simplification + quadratic Bezier corner filleting.
 * Inspired by howtogo's MIT RoadCurve design, generalized to full 3D (x, y, z)
 * coordinates so viaduct ramps, bridges, and tunnels remain smooth in all 3 axes.
 */
public final class RoadCurve {

    public static final double DEFAULT_DP_EPSILON = 1.25;
    public static final double DEFAULT_CORNER_RADIUS = 1.5;
    public static final int DEFAULT_ARC_STEPS = 4;

    private static final double CORNER_MIN_DEGREES = 8.0;
    private static final double CORNER_MAX_DEGREES = 105.0;
    private static final double ARC_DEGREES_PER_STEP = 15.0;
    private static final int MAX_OUTPUT_POINTS = 4096;

    private RoadCurve() {
    }

    public static List<double[]> smooth3d(List<double[]> rawXyz) {
        return smooth3d(rawXyz, DEFAULT_DP_EPSILON, DEFAULT_CORNER_RADIUS, DEFAULT_ARC_STEPS);
    }

    /**
     * Simplifies a 3D polyline using iterative Douglas-Peucker and rounds sharp-to-gentle
     * turns with quadratic Bezier arcs while pinning start and end points exactly.
     *
     * @param rawXyz       list of {x, y, z} points (points with >= 3 elements supported)
     * @param dpEpsilon    Douglas-Peucker tolerance in blocks (e.g. 1.25)
     * @param cornerRadius fillet radius in blocks (e.g. 1.25..2.0)
     * @param arcSteps     maximum interpolation steps per corner arc (e.g. 3..6)
     * @return smoothed list of {x, y, z} coordinates
     */
    public static List<double[]> smooth3d(
            List<double[]> rawXyz,
            double dpEpsilon,
            double cornerRadius,
            int arcSteps
    ) {
        List<double[]> clean = cleanPoints(rawXyz);
        if (clean.size() < 2) {
            return clean;
        }
        List<double[]> simplified = dpEpsilon > 0.0 ? simplify3d(clean, dpEpsilon) : clean;
        if (simplified.size() <= 2 || cornerRadius <= 0.0 || arcSteps <= 1) {
            return simplified;
        }
        List<double[]> rounded = roundCorners3d(simplified, cornerRadius, arcSteps);
        if (rounded.size() > MAX_OUTPUT_POINTS) {
            return decimate(rounded, MAX_OUTPUT_POINTS);
        }
        return rounded;
    }

    private static List<double[]> cleanPoints(List<double[]> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<double[]> out = new ArrayList<>(raw.size());
        for (double[] p : raw) {
            if (p == null || p.length < 3) {
                continue;
            }
            if (!Double.isFinite(p[0]) || !Double.isFinite(p[1]) || !Double.isFinite(p[2])) {
                continue;
            }
            if (!out.isEmpty()) {
                double[] prev = out.get(out.size() - 1);
                if (Math.abs(prev[0] - p[0]) < 1e-6
                        && Math.abs(prev[1] - p[1]) < 1e-6
                        && Math.abs(prev[2] - p[2]) < 1e-6) {
                    continue;
                }
            }
            out.add(new double[]{p[0], p[1], p[2]});
        }
        return out;
    }

    private static List<double[]> simplify3d(List<double[]> pts, double epsilon) {
        int n = pts.size();
        boolean[] keep = new boolean[n];
        keep[0] = true;
        keep[n - 1] = true;
        double epsSq = epsilon * epsilon;

        ArrayDeque<int[]> stack = new ArrayDeque<>();
        stack.push(new int[]{0, n - 1});

        while (!stack.isEmpty()) {
            int[] range = stack.pop();
            int first = range[0];
            int last = range[1];
            if (last <= first + 1) {
                continue;
            }
            double[] a = pts.get(first);
            double[] b = pts.get(last);
            int furthestIdx = -1;
            double maxDistSq = epsSq;
            for (int i = first + 1; i < last; i++) {
                double dSq = pointToSegmentDistSq3d(pts.get(i), a, b);
                if (dSq > maxDistSq) {
                    maxDistSq = dSq;
                    furthestIdx = i;
                }
            }
            if (furthestIdx >= 0) {
                keep[furthestIdx] = true;
                stack.push(new int[]{first, furthestIdx});
                stack.push(new int[]{furthestIdx, last});
            }
        }

        List<double[]> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            if (keep[i]) {
                out.add(pts.get(i));
            }
        }
        return out;
    }

    private static List<double[]> roundCorners3d(List<double[]> pts, double cornerRadius, int maxArcSteps) {
        int n = pts.size();
        List<double[]> out = new ArrayList<>(n * 2);
        out.add(pts.get(0));

        for (int i = 1; i < n - 1; i++) {
            double[] prev = pts.get(i - 1);
            double[] here = pts.get(i);
            double[] next = pts.get(i + 1);

            double inX = here[0] - prev[0];
            double inY = here[1] - prev[1];
            double inZ = here[2] - prev[2];
            double outX = next[0] - here[0];
            double outY = next[1] - here[1];
            double outZ = next[2] - here[2];

            double inLen2d = Math.hypot(inX, inZ);
            double outLen2d = Math.hypot(outX, outZ);
            if (inLen2d < 1e-6 || outLen2d < 1e-6) {
                appendUnique(out, here);
                continue;
            }

            double inUx = inX / inLen2d;
            double inUz = inZ / inLen2d;
            double outUx = outX / outLen2d;
            double outUz = outZ / outLen2d;

            double cross = inUx * outUz - inUz * outUx;
            double dot = inUx * outUx + inUz * outUz;
            double turnDeg = Math.toDegrees(Math.atan2(Math.abs(cross), dot));

            if (turnDeg < CORNER_MIN_DEGREES || turnDeg > CORNER_MAX_DEGREES) {
                appendUnique(out, here);
                continue;
            }

            double cut = Math.min(
                    Math.min(inLen2d * 0.5, outLen2d * 0.5),
                    cornerRadius * Math.tan(Math.toRadians(turnDeg) * 0.5)
            );
            if (cut < 1e-4) {
                appendUnique(out, here);
                continue;
            }

            double tIn = cut / inLen2d;
            double tOut = cut / outLen2d;
            double ax = here[0] - inX * tIn;
            double ay = here[1] - inY * tIn;
            double az = here[2] - inZ * tIn;

            double bx = here[0] + outX * tOut;
            double by = here[1] + outY * tOut;
            double bz = here[2] + outZ * tOut;

            appendUnique(out, new double[]{ax, ay, az});
            int steps = Math.max(2, Math.min(maxArcSteps, (int) Math.ceil(turnDeg / ARC_DEGREES_PER_STEP)));
            for (int s = 1; s <= steps; s++) {
                double t = (double) s / steps;
                double inv = 1.0 - t;
                double x = inv * inv * ax + 2.0 * inv * t * here[0] + t * t * bx;
                double y = inv * inv * ay + 2.0 * inv * t * here[1] + t * t * by;
                double z = inv * inv * az + 2.0 * inv * t * here[2] + t * t * bz;
                appendUnique(out, new double[]{x, y, z});
            }
        }

        appendUnique(out, pts.get(n - 1));
        return out;
    }

    private static void appendUnique(List<double[]> list, double[] pt) {
        if (!list.isEmpty()) {
            double[] last = list.get(list.size() - 1);
            if (Math.abs(last[0] - pt[0]) < 1e-6
                    && Math.abs(last[1] - pt[1]) < 1e-6
                    && Math.abs(last[2] - pt[2]) < 1e-6) {
                return;
            }
        }
        list.add(pt);
    }

    private static double pointToSegmentDistSq3d(double[] p, double[] a, double[] b) {
        double dx = b[0] - a[0];
        double dy = b[1] - a[1];
        double dz = b[2] - a[2];
        double lenSq = dx * dx + dy * dy + dz * dz;
        if (lenSq <= 1e-12) {
            double px = p[0] - a[0];
            double py = p[1] - a[1];
            double pz = p[2] - a[2];
            return px * px + py * py + pz * pz;
        }
        double t = ((p[0] - a[0]) * dx + (p[1] - a[1]) * dy + (p[2] - a[2]) * dz) / lenSq;
        if (t < 0.0) t = 0.0;
        else if (t > 1.0) t = 1.0;
        double ex = a[0] + t * dx - p[0];
        double ey = a[1] + t * dy - p[1];
        double ez = a[2] + t * dz - p[2];
        // Slight extra weight on Y so vertical ramp transitions stay faithful
        return ex * ex + (ey * ey * 1.5) + ez * ez;
    }

    private static List<double[]> decimate(List<double[]> pts, int cap) {
        int n = pts.size();
        if (n <= cap) {
            return pts;
        }
        List<double[]> out = new ArrayList<>(cap);
        for (int i = 0; i < cap; i++) {
            int idx = (int) Math.round((double) i * (n - 1) / (cap - 1));
            out.add(pts.get(idx));
        }
        return out;
    }
}
