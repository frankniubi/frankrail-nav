package ai.frankrail.nav.client;

import ai.frankrail.nav.client.MtrStripMapModel.StripMapPosition;
import ai.frankrail.nav.client.hud.StripMapHud;
import ai.frankrail.nav.core.NavStage;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;

/**
 * Dynamic Route Strip Map ("灯闪图") HUD entrypoint delegating rendering to {@link StripMapHud}.
 */
public final class MtrStripMapRenderer {

    private static final StripMapHud HUD = new StripMapHud(
            ClientNavState.get(),
            MtrClientTelemetryBridge::currentRide,
            ClientNavState.get()::buildStripMapNavContext
    );

    private MtrStripMapRenderer() {}

    /**
     * Returns true when the Strip Map is enabled and actively riding an MTR vehicle.
     */
    public static boolean isActiveForHud(ClientNavState state) {
        if (state == null) return false;
        StripMapPosition pos = state.stripMapPosition();
        return pos != StripMapPosition.OFF && MtrClientTelemetryBridge.isRidingAnyVehicle();
    }

    /**
     * Returns true when the Top Horizontal Strip Map owns the top-center slot on an active ON_BOARD ride,
     * allowing {@link NavHudOverlay} to fuse cleanly without visual collision or duplication.
     */
    public static boolean shouldFuseWithTopNavHud(ClientNavState state) {
        if (state == null || !isActiveForHud(state)) return false;
        return state.stripMapPosition() == StripMapPosition.TOP_HORIZONTAL
                && state.isActive()
                && !state.isPaused()
                && state.currentStage() == NavStage.ON_BOARD;
    }

    /**
     * Lower edge of the strip map panel in GUI units, or 0 when hidden.
     */
    public static int bottom() {
        return StripMapHud.bottom();
    }

    public static void render(DrawContext ctx, float tickDelta) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc == null || mc.player == null || mc.world == null || mc.options.hudHidden) {
            return;
        }
        if (mc.currentScreen instanceof NavMainScreen) {
            return;
        }

        ClientNavState state = ClientNavState.get();
        int topY = 8;
        // If NavHudOverlay rendered a non-ON_BOARD banner (e.g. road/paused nav while riding), dock cleanly below it
        if (state.isActive() && !shouldFuseWithTopNavHud(state)) {
            topY = Math.max(8, NavHudOverlay.lastRenderedBottomY() + 4);
        }
        HUD.render(ctx, topY, NavDrawUtil.isChineseLocale());
    }
}
