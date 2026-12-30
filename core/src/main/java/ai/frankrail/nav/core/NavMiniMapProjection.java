package ai.frankrail.nav.core;

/**
 * Pure-Java heading-up (car-GPS perspective) projection math for the bottom-right road-only mini-map.
 *
 * <p>In Minecraft's XZ plane ({@code +X = East}, {@code +Z = South}), player yaw {@code 0° = South},
 * {@code 90° = West}, {@code 180° = North}, {@code -90° = East}. Heading-up rotates world space so the
 * player's driving direction always points straight UP ({@code -screenY}) and right-hand turns point
 * straight RIGHT ({@code +screenX}), placing the player chevron at ~74% down the card for maximal
 * forward lookahead.
 */
public final class NavMiniMapProjection {

    /** Player chevron vertical anchor fraction from top of map card (~74% forward lookahead). */
    public static final float PLAYER_ANCHOR_Y_FRAC = 0.74f;

    private final double playerX;
    private final double playerZ;
    private final double fwdX;
    private final double fwdZ;
    private final double rightX;
    private final double rightZ;
    private final float anchorScreenX;
    private final float anchorScreenY;
    private final float pixelsPerMeter;
    private final float yawDeg;

    public NavMiniMapProjection(
            double playerX,
            double playerZ,
            float yawDeg,
            float mapX,
            float mapY,
            float mapSize,
            float pixelsPerMeter
    ) {
        this.playerX = playerX;
        this.playerZ = playerZ;
        this.yawDeg = yawDeg;
        double rad = Math.toRadians(yawDeg);
        // Minecraft forward unit vector on XZ plane
        this.fwdX = -Math.sin(rad);
        this.fwdZ = Math.cos(rad);
        // Right-hand unit vector (90° clockwise from forward looking down from +Y)
        this.rightX = -this.fwdZ;
        this.rightZ = this.fwdX;
        this.anchorScreenX = mapX + mapSize * 0.5f;
        this.anchorScreenY = mapY + mapSize * PLAYER_ANCHOR_Y_FRAC;
        this.pixelsPerMeter = Math.max(0.1f, pixelsPerMeter);
    }

    public float anchorScreenX() {
        return anchorScreenX;
    }

    public float anchorScreenY() {
        return anchorScreenY;
    }

    public float pixelsPerMeter() {
        return pixelsPerMeter;
    }

    public float yawDeg() {
        return yawDeg;
    }

    /**
     * Projects world {@code (wx, wz)} into heading-up screen {@code [sx, sy]} coordinates.
     */
    public float[] worldToScreen(double wx, double wz) {
        float[] out = new float[2];
        worldToScreen(wx, wz, out);
        return out;
    }

    public void worldToScreen(double wx, double wz, float[] outXY) {
        double dx = wx - playerX;
        double dz = wz - playerZ;
        double rightM = dx * rightX + dz * rightZ;
        double forwardM = dx * fwdX + dz * fwdZ;
        outXY[0] = (float) (anchorScreenX + rightM * pixelsPerMeter);
        outXY[1] = (float) (anchorScreenY - forwardM * pixelsPerMeter);
    }

    /**
     * Returns the unit screen-space direction pointing toward world North ({@code 0, -1})
     * for orbiting the {@code N} compass badge along the mini-map rim.
     */
    public float[] northScreenUnitDir() {
        double northRight = -rightZ;
        double northForward = -fwdZ;
        return new float[]{(float) northRight, (float) (-northForward)};
    }

    /**
     * Computes speed-adaptive zoom scale (zooms slightly out at high Automobility speed for
     * generous forward lookahead, matching modern car GPS behavior).
     */
    public static float adaptivePixelsPerMeter(double speedMps, float mapSize) {
        return adaptivePixelsPerMeter(speedMps, mapSize, -1.0);
    }

    /**
     * Computes speed- and next-turn-adaptive zoom scale so an upcoming turn (within 260m)
     * remains visible ahead of the player chevron whenever its prompt is active.
     */
    public static float adaptivePixelsPerMeter(double speedMps, float mapSize, double nextTurnDistM) {
        float baseScale = mapSize / 128.0f;
        double clampedSpd = Math.max(0.0, Math.min(30.0, speedMps));
        // 0 m/s -> 1.12 px/m (~85m forward); 25 m/s -> 0.78 px/m (~125m forward)
        double ppm = (1.12 - (clampedSpd / 30.0) * 0.36) * baseScale;
        if (nextTurnDistM > 10.0 && nextTurnDistM <= 260.0) {
            double forwardPx = Math.max(24.0, mapSize * PLAYER_ANCHOR_Y_FRAC - 10.0);
            double desiredRangeM = Math.min(240.0, nextTurnDistM * 1.18);
            double turnFitPpm = forwardPx / desiredRangeM;
            ppm = Math.min(ppm, turnFitPpm);
        }
        return (float) Math.max(0.28 * baseScale, ppm);
    }

    /**
     * Frame-rate-independent exponential smoothing factor ({@code 1 - exp(-dt / 0.12)}).
     */
    public static float timeSmoothAlpha(double dtSeconds) {
        double dt = Math.max(0.001, Math.min(0.25, dtSeconds));
        return (float) (1.0 - Math.exp(-dt / 0.12));
    }

    /**
     * Shortest-arc angular smoothing for silky heading-up rotation without 360° wrap snaps.
     */
    public static float smoothYawDeg(float currentYawDeg, float targetYawDeg, float alpha) {
        float diff = wrap180(targetYawDeg - currentYawDeg);
        return wrap180(currentYawDeg + diff * Math.max(0.0f, Math.min(1.0f, alpha)));
    }

    public static float wrap180(float deg) {
        float d = deg % 360.0f;
        if (d > 180.0f) d -= 360.0f;
        if (d < -180.0f) d += 360.0f;
        return d;
    }
}
