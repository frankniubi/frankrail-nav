package ai.frankrail.nav.client;

import ai.frankrail.nav.core.NavStage;
import ai.frankrail.nav.core.TurnAction;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.util.math.RotationAxis;

/**
 * Pure {@link DrawContext} geometric maneuver icon renderer producing unmistakable GPS-grade
 * turn arrows, transit badges, and destination pins at any display size.
 *
 * <p>P0-1 &amp; P1-3:
 * <ul>
 *   <li>Zero ghost branches (high-contrast solid silhouettes only).</li>
 *   <li>{@link TurnAction#RAMP_UP} drawn as a straight arrow climbing a rising slope (never bear-right).</li>
 *   <li>100% Sodium, Iris, ImmediatelyFast, and VulkanMod safe: uses ONLY {@link DrawContext#fill}
 *       and {@link DrawContext#getMatrices()} with zero raw OpenGL calls.</li>
 * </ul>
 */
public final class NavManeuverIcons {

    private static final float CANONICAL_SIZE = 32.0f;

    private NavManeuverIcons() {
    }

    /**
     * Renders an unmistakable geometric navigation icon inside {@code [x, y, x + size, y + size]}.
     */
    public static void drawManeuverIcon(
            DrawContext ctx,
            NavStage stage,
            TurnAction action,
            int x,
            int y,
            int size,
            int color
    ) {
        if (size <= 0) {
            return;
        }
        var matrices = ctx.getMatrices();
        matrices.push();
        matrices.translate(x, y, 0.0f);
        float scale = size / CANONICAL_SIZE;
        matrices.scale(scale, scale, 1.0f);
        try {
            if (stage == NavStage.ARRIVED || action == TurnAction.ARRIVE) {
                drawArrivePin(ctx, color);
            } else if (stage == NavStage.WAITING_PLATFORM) {
                drawTransitTrain(ctx, color, true);
            } else if (stage == NavStage.ON_BOARD || action == TurnAction.BOARD_TRANSIT
                    || stage == NavStage.ENTERING_STATION || action == TurnAction.ENTER_STATION) {
                drawTransitTrain(ctx, color, false);
            } else if (action == TurnAction.TRANSFER_TRANSIT) {
                drawTransferArrows(ctx, color);
            } else if (action == TurnAction.EXIT_STATION) {
                drawExitDoorArrow(ctx, color);
            } else if (action == null || action == TurnAction.STRAIGHT) {
                drawStraight(ctx, color);
            } else {
                switch (action) {
                    case SLIGHT_LEFT -> drawSlightTurn(ctx, color, false);
                    case SLIGHT_RIGHT -> drawSlightTurn(ctx, color, true);
                    case LEFT -> drawElbowTurn(ctx, color, false);
                    case RIGHT -> drawElbowTurn(ctx, color, true);
                    case SHARP_LEFT -> drawSharpTurn(ctx, color, false);
                    case SHARP_RIGHT -> drawSharpTurn(ctx, color, true);
                    case U_TURN -> drawUTurn(ctx, color);
                    case RAMP_UP -> drawRampUp(ctx, color);
                    case TUNNEL_DOWN -> drawTunnelDown(ctx, color);
                    default -> drawStraight(ctx, color);
                }
            }
        } finally {
            matrices.pop();
        }
    }

    /**
     * Renders a crisp geometric pause icon (two vertical bars) inside {@code [x, y, x + size, y + size]}.
     */
    public static void drawPauseIcon(DrawContext ctx, int x, int y, int size, int color) {
        if (size <= 0) {
            return;
        }
        var matrices = ctx.getMatrices();
        matrices.push();
        matrices.translate(x, y, 0.0f);
        float scale = size / CANONICAL_SIZE;
        matrices.scale(scale, scale, 1.0f);
        try {
            ctx.fill(8, 6, 14, 26, color);
            ctx.fill(18, 6, 24, 26, color);
        } finally {
            matrices.pop();
        }
    }

    // ---- Road Maneuver Arrows (32x32 canonical canvas, zero ghost branches) ----

    private static void drawStraight(DrawContext ctx, int color) {
        ctx.fill(13, 11, 19, 29, color);
        drawArrowhead(ctx, 16.0f, 3.0f, 0.0f, 17.5f, 11.5f, color);
    }

    private static void drawElbowTurn(DrawContext ctx, int color, boolean right) {
        if (right) {
            // Bold vertical entry stem
            ctx.fill(7, 11, 13, 29, color);
            // Chamfered outer elbow corner + horizontal bar going right
            ctx.fill(8, 9, 21, 15, color);
            ctx.fill(7, 10, 13, 15, color);
            // Crisp rightward arrowhead
            drawArrowhead(ctx, 29.5f, 12.0f, 90.0f, 16.5f, 11.0f, color);
        } else {
            ctx.fill(19, 11, 25, 29, color);
            ctx.fill(11, 9, 24, 15, color);
            ctx.fill(19, 10, 25, 15, color);
            drawArrowhead(ctx, 2.5f, 12.0f, -90.0f, 16.5f, 11.0f, color);
        }
    }

    private static void drawSlightTurn(DrawContext ctx, int color, boolean right) {
        if (right) {
            // Bold lower vertical stem
            ctx.fill(9, 17, 15, 29, color);
            // 42-deg diagonal branch up-right + crisp diagonal arrowhead (no ghost branch)
            NavDrawUtil.drawRotatedRibbon(ctx, 12.0f, 19.0f, 22.2f, 9.2f, 6.0f, color);
            drawArrowhead(ctx, 27.5f, 4.2f, 44.0f, 15.5f, 10.0f, color);
        } else {
            ctx.fill(17, 17, 23, 29, color);
            NavDrawUtil.drawRotatedRibbon(ctx, 20.0f, 19.0f, 9.8f, 9.2f, 6.0f, color);
            drawArrowhead(ctx, 4.5f, 4.2f, -44.0f, 15.5f, 10.0f, color);
        }
    }

    private static void drawSharpTurn(DrawContext ctx, int color, boolean right) {
        if (right) {
            // Left vertical climb stem
            ctx.fill(7, 8, 13, 29, color);
            // Tight top hairpin arch
            ctx.fill(9, 6, 16, 12, color);
            // Steep 135-deg downward-right arm + bold arrowhead (no ghost branch)
            NavDrawUtil.drawRotatedRibbon(ctx, 11.5f, 9.5f, 21.8f, 20.0f, 5.8f, color);
            drawArrowhead(ctx, 26.8f, 25.0f, 135.0f, 15.5f, 10.0f, color);
        } else {
            ctx.fill(19, 8, 25, 29, color);
            ctx.fill(16, 6, 23, 12, color);
            NavDrawUtil.drawRotatedRibbon(ctx, 20.5f, 9.5f, 10.2f, 20.0f, 5.8f, color);
            drawArrowhead(ctx, 5.2f, 25.0f, -135.0f, 15.5f, 10.0f, color);
        }
    }

    private static void drawUTurn(DrawContext ctx, int color) {
        ctx.fill(19, 9, 25, 29, color);
        ctx.fill(9, 5, 23, 11, color);
        ctx.fill(7, 7, 25, 11, color);
        ctx.fill(7, 9, 13, 20, color);
        drawArrowhead(ctx, 10.0f, 28.0f, 180.0f, 15.5f, 9.8f, color);
    }

    /**
     * P0-1: Straight arrow climbing a rising incline/slope (never a bear-right fork).
     */
    private static void drawRampUp(DrawContext ctx, int color) {
        // Rising slope wedge along bottom (ascending left-to-right incline under the straight arrow)
        for (int x = 4; x <= 28; x++) {
            float t = (x - 4) / 24.0f;
            int topY = Math.round(27.0f - t * 8.0f);
            ctx.fill(x, topY, x + 1, 29, color);
        }
        // Bold straight upward arrow above the rising ramp
        ctx.fill(13, 10, 19, 21, color);
        drawArrowhead(ctx, 16.0f, 2.5f, 0.0f, 16.0f, 10.0f, color);
    }

    private static void drawTunnelDown(DrawContext ctx, int color) {
        ctx.fill(7, 3, 25, 6, color);
        ctx.fill(5, 5, 9, 16, color);
        ctx.fill(23, 5, 27, 16, color);
        ctx.fill(6, 4, 10, 7, color);
        ctx.fill(22, 4, 26, 7, color);
        ctx.fill(13, 16, 19, 29, color);
        drawArrowhead(ctx, 16.0f, 9.0f, 0.0f, 13.0f, 8.5f, color);
    }

    // ---- Transit & Destination Badges ----

    private static void drawTransitTrain(DrawContext ctx, int color, boolean waitingClock) {
        ctx.fill(9, 4, 23, 22, color);
        ctx.fill(7, 6, 25, 20, color);
        int cutout = (color == 0xFF0F172A) ? 0xCCFFFFFF : 0xAA0C131E;
        ctx.fill(10, 7, 22, 14, cutout);
        ctx.fill(10, 17, 13, 19, cutout);
        ctx.fill(19, 17, 22, 19, cutout);
        NavDrawUtil.drawRotatedRibbon(ctx, 12.0f, 22.0f, 8.5f, 28.5f, 2.5f, color);
        NavDrawUtil.drawRotatedRibbon(ctx, 20.0f, 22.0f, 23.5f, 28.5f, 2.5f, color);
        ctx.fill(10, 25, 22, 27, color);
        if (waitingClock) {
            ctx.fill(13, 10, 19, 12, color);
        }
    }

    private static void drawTransferArrows(DrawContext ctx, int color) {
        ctx.fill(5, 9, 21, 13, color);
        drawArrowhead(ctx, 28.0f, 11.0f, 90.0f, 11.0f, 7.5f, color);
        ctx.fill(11, 19, 27, 23, color);
        drawArrowhead(ctx, 4.0f, 21.0f, -90.0f, 11.0f, 7.5f, color);
    }

    private static void drawExitDoorArrow(DrawContext ctx, int color) {
        ctx.fill(5, 5, 16, 8, color);
        ctx.fill(5, 5, 8, 27, color);
        ctx.fill(5, 24, 16, 27, color);
        ctx.fill(12, 14, 22, 18, color);
        drawArrowhead(ctx, 29.0f, 16.0f, 90.0f, 13.0f, 8.5f, color);
    }

    private static void drawArrivePin(DrawContext ctx, int color) {
        fillCircle(ctx, 16.0f, 11.5f, 7.8f, color);
        drawArrowhead(ctx, 16.0f, 27.5f, 180.0f, 13.5f, 12.5f, color);
        int hole = (color == 0xFF0F172A) ? 0xCCFFFFFF : 0xCC0C131E;
        fillCircle(ctx, 16.0f, 11.5f, 3.2f, hole);
        ctx.fill(11, 28, 21, 30, NavDrawUtil.withAlpha(color, 135));
    }

    // ---- Pure DrawContext Geometric Primitives ----

    private static void drawArrowhead(
            DrawContext ctx,
            float tipX,
            float tipY,
            float angleDeg,
            float baseWidth,
            float height,
            int color
    ) {
        var matrices = ctx.getMatrices();
        matrices.push();
        matrices.translate(tipX, tipY, 0.0f);
        if (Math.abs(angleDeg) > 0.01f) {
            matrices.multiply(RotationAxis.POSITIVE_Z.rotationDegrees(angleDeg));
        }
        matrices.scale(0.5f, 0.5f, 1.0f);
        int rows = Math.max(2, Math.round(height * 2.0f));
        float maxHalf = baseWidth;
        for (int r = 0; r <= rows; r++) {
            float t = (float) r / rows;
            int halfW = Math.max(0, Math.round(t * maxHalf));
            ctx.fill(-halfW, r, halfW + 1, r + 1, color);
        }
        matrices.pop();
    }

    private static void fillCircle(DrawContext ctx, float cx, float cy, float radius, int color) {
        var matrices = ctx.getMatrices();
        matrices.push();
        matrices.translate(cx, cy, 0.0f);
        matrices.scale(0.5f, 0.5f, 1.0f);
        int r = Math.max(1, Math.round(radius * 2.0f));
        int r2 = r * r;
        for (int dy = -r; dy <= r; dy++) {
            int dx = (int) Math.floor(Math.sqrt(Math.max(0, r2 - dy * dy) + 0.25));
            ctx.fill(-dx, dy, dx + 1, dy + 1, color);
        }
        matrices.pop();
    }
}
