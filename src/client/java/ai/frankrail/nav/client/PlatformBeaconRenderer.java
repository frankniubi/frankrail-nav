package ai.frankrail.nav.client;

import ai.frankrail.nav.client.hud.PlatePainter;
import ai.frankrail.nav.client.hud.PlatformSignHud;
import ai.frankrail.nav.core.NavStage;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.render.Camera;
import net.minecraft.util.math.Vec3d;
import org.joml.Matrix4f;

/**
 * Screen-space 3D Platform Signpost ("3D月台指引标牌") anchored at the boarding platform coordinates.
 *
 * <p>Captures camera pose &amp; projection scalars on {@code WorldRenderEvents.LAST} using pure math
 * and draws the hanging black platform sign or screen-edge pointer via {@link PlatformSignHud} —
 * ZERO raw {@code GL11}, {@code RenderSystem}, or {@code org.lwjgl.opengl} calls.
 */
public final class PlatformBeaconRenderer {

    public record CameraSnapshot(
            boolean valid,
            double camX,
            double camY,
            double camZ,
            float yawDeg,
            float pitchDeg,
            float projM00,
            float projM11
    ) {
        public static final CameraSnapshot INVALID = new CameraSnapshot(false, 0, 0, 0, 0, 0, 1.0f, 1.0f);
    }

    public record ScreenProjection(
            boolean valid,
            boolean inFront,
            boolean onScreen,
            float screenX,
            float screenY,
            double dist3dM
    ) {
        public static final ScreenProjection INVALID = new ScreenProjection(false, false, false, 0, 0, 0);
    }

    /**
     * Pure-Java render target populated by {@link ClientNavState} from {@code PlatformGuidanceInfo}.
     * {@code routeName} and {@code terminusName} carry both languages so {@link MtrStripMapModel#splitMtrBilingual}
     * always receives Chinese and English.
     */
    public record BeaconTarget(
            boolean active,
            double targetX,
            double targetY,
            double targetZ,
            String platformName,
            String routeName,
            String terminusName,
            int lineColorRgb,
            double dy,
            double dist3dM,
            int nextTrainEtaSec,
            boolean transfer
    ) {
        public static final BeaconTarget NONE = new BeaconTarget(
                false, 0, 0, 0, "", "", "", 0x00A878, 0.0, 0.0, -1, false
        );

        public PlatePainter.Info toPlateInfo() {
            String[] line = MtrStripMapModel.splitMtrBilingual(routeName);
            String[] term = MtrStripMapModel.splitMtrBilingual(terminusName);
            int rgb = NavDrawUtil.ensureOpaqueRgb(lineColorRgb, 0x00A878) & 0xFFFFFF;
            return new PlatePainter.Info(
                    platformName,
                    line[0],
                    line[1],
                    term[0],
                    term[1],
                    rgb,
                    dy,
                    Math.max(1.0, dist3dM),
                    nextTrainEtaSec
            );
        }
    }

    private static volatile CameraSnapshot lastCamera = CameraSnapshot.INVALID;
    private static boolean drewSignThisFrame = false;
    private static boolean drewPointerThisFrame = false;

    private PlatformBeaconRenderer() {}

    public static boolean drewSignThisFrame() {
        return drewSignThisFrame;
    }

    public static boolean drewPointerThisFrame() {
        return drewPointerThisFrame;
    }

    /**
     * Captures camera position, orientation, and perspective projection scales without any OpenGL calls.
     */
    public static void captureCamera(WorldRenderContext context) {
        if (context == null) {
            return;
        }
        Camera cam = context.camera();
        Matrix4f proj = context.projectionMatrix();
        if (cam == null || proj == null) {
            return;
        }
        Vec3d pos = cam.getPos();
        float m00 = proj.m00();
        float m11 = proj.m11();
        if (Math.abs(m00) < 1e-4f || Math.abs(m11) < 1e-4f) {
            return;
        }
        lastCamera = new CameraSnapshot(true, pos.x, pos.y, pos.z, cam.getYaw(), cam.getPitch(), m00, m11);
    }

    public static void reset() {
        lastCamera = CameraSnapshot.INVALID;
        drewSignThisFrame = false;
        drewPointerThisFrame = false;
    }

    /**
     * Pure-Java world-to-screen projection using Minecraft yaw/pitch camera basis and perspective matrix scalars.
     */
    public static ScreenProjection projectWorldToScreen(
            CameraSnapshot cam,
            double worldX,
            double worldY,
            double worldZ,
            int scaledW,
            int scaledH
    ) {
        if (cam == null || !cam.valid() || scaledW <= 0 || scaledH <= 0) {
            return ScreenProjection.INVALID;
        }
        double dx = worldX - cam.camX();
        double dy = worldY - cam.camY();
        double dz = worldZ - cam.camZ();
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);

        double yawRad = Math.toRadians(cam.yawDeg());
        double pitchRad = Math.toRadians(cam.pitchDeg());

        // Forward unit vector matching Minecraft camera coordinates (yaw 0 = +Z South, 90 = -X West)
        double cosP = Math.cos(pitchRad);
        double fx = -Math.sin(yawRad) * cosP;
        double fy = -Math.sin(pitchRad);
        double fz = Math.cos(yawRad) * cosP;

        // Right unit vector = normalize(F x WorldUp(0,1,0)) = (-cos(yaw), 0, -sin(yaw))
        double rx = -Math.cos(yawRad);
        double ry = 0.0;
        double rz = -Math.sin(yawRad);

        // Camera Up unit vector = R x F
        double ux = ry * fz - rz * fy;
        double uy = rz * fx - rx * fz;
        double uz = rx * fy - ry * fx;

        double camZ = dx * fx + dy * fy + dz * fz;
        double camX = dx * rx + dy * ry + dz * rz;
        double camY = dx * ux + dy * uy + dz * uz;

        boolean inFront = camZ > 0.25;
        double denom = Math.max(0.25, Math.abs(camZ));
        double ndcX = (camX / denom) * cam.projM00();
        double ndcY = (camY / denom) * cam.projM11();

        if (!inFront) {
            // Flip so off-screen indicator points cleanly toward the turning direction behind player
            ndcX = -ndcX;
            ndcY = Math.min(-0.85, -Math.abs(ndcY));
        }

        float sx = (float) ((0.5 + 0.5 * ndcX) * scaledW);
        float sy = (float) ((0.5 - 0.5 * ndcY) * scaledH);
        boolean onScreen = inFront && sx >= 28 && sx <= (scaledW - 28) && sy >= 56 && sy <= (scaledH - 46);
        return new ScreenProjection(true, inFront, onScreen, sx, sy, dist);
    }

    public static void renderHud(DrawContext ctx, float tickDelta) {
        drewSignThisFrame = false;
        drewPointerThisFrame = false;

        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc == null || mc.player == null || mc.world == null || mc.options.hudHidden) {
            return;
        }
        if (mc.currentScreen != null) {
            return;
        }

        ClientNavState state = ClientNavState.get();
        if (!state.isActive() || state.isPaused()) {
            return;
        }
        NavStage stage = state.currentStage();
        if (stage != NavStage.ENTERING_STATION && stage != NavStage.WAITING_PLATFORM) {
            return;
        }

        BeaconTarget target = state.buildPlatformBeaconTarget(mc);
        if (target == null || !target.active()) {
            return;
        }
        // Hide once right on top of the platform (< 5m) to keep boarding view clear
        if (stage == NavStage.WAITING_PLATFORM && target.dist3dM() < 5.0) {
            return;
        }

        int sw = ctx.getScaledWindowWidth();
        int sh = ctx.getScaledWindowHeight();
        ScreenProjection proj = projectWorldToScreen(
                lastCamera,
                target.targetX(),
                target.targetY() + 2.4,
                target.targetZ(),
                sw,
                sh
        );
        if (!proj.valid()) {
            return;
        }

        PlatePainter.Info info = target.toPlateInfo();
        boolean zh = NavDrawUtil.isChineseLocale();
        int glass = state.stripMapTransparency();
        int topLimit = Math.max(8, NavHudOverlay.lastRenderedBottomY() + 6);
        int bottomLimit = Math.max(topLimit + 20, sh - 42);

        if (proj.onScreen()) {
            int[] bounds = new int[]{8, topLimit, Math.max(24, sw - 8), bottomLimit};
            PlatformSignHud.sign(ctx, info, proj.screenX(), proj.screenY(), bounds, zh, glass);
            drewSignThisFrame = true;
        } else {
            float centerX = sw * 0.5f;
            float centerY = sh * 0.5f;
            float dx = proj.screenX() - centerX;
            float dy = proj.screenY() - centerY;
            if (Math.abs(dx) < 1e-3f && Math.abs(dy) < 1e-3f) {
                dy = 1.0f;
            }
            double heading = Math.atan2(dy, dx);

            int minX = Math.min(sw / 2, 56);
            int maxX = Math.max(minX, sw - 56);
            int minY = Math.max(20, topLimit + 14);
            int maxY = Math.max(minY, bottomLimit - 14);

            float boxCx = (minX + maxX) * 0.5f;
            float boxCy = (minY + maxY) * 0.5f;
            float halfW = Math.max(1.0f, (maxX - minX) * 0.5f);
            float halfH = Math.max(1.0f, (maxY - minY) * 0.5f);
            float scaleT = Math.min(
                    Math.abs(dx) > 1e-3f ? halfW / Math.abs(dx) : 1e6f,
                    Math.abs(dy) > 1e-3f ? halfH / Math.abs(dy) : 1e6f
            );
            float edgeX = Math.max(minX, Math.min(maxX, boxCx + dx * scaleT));
            float edgeY = Math.max(minY, Math.min(maxY, boxCy + dy * scaleT));
            PlatformSignHud.pointer(ctx, info, edgeX, edgeY, heading, zh, glass);
            drewPointerThisFrame = true;
        }
    }
}
