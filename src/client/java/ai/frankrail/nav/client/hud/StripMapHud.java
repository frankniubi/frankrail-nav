package ai.frankrail.nav.client.hud;

import ai.frankrail.nav.client.MtrStripMapModel.LiveTransitRideState;
import ai.frankrail.nav.client.MtrStripMapModel.NavOverlayContext;
import ai.frankrail.nav.client.MtrStripMapModel.StripMapPosition;
import ai.frankrail.nav.client.MtrStripMapModel.StripTransportMode;
import ai.frankrail.nav.client.hud.StripLayout.Frame;
import ai.frankrail.nav.client.hud.StripLayout.Viewport;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.util.Window;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

/** Puts the ride panel on screen. Replaces the drawing half of {@code MtrStripMapRenderer}; the model is unchanged. */
public final class StripMapHud {

    private static final HudSurface SURFACE = new HudSurface("strip_map");

    private final StripMapPrefs prefs;
    private final Supplier<LiveTransitRideState> ride;
    private final Function<LiveTransitRideState, NavOverlayContext> nav;

    public StripMapHud(StripMapPrefs prefs, Supplier<LiveTransitRideState> ride, Function<LiveTransitRideState, NavOverlayContext> nav) {
        this.prefs = prefs;
        this.ride = ride;
        this.nav = nav;
    }

    /** Everything the picture depends on. The painter is handed exactly this, so equal keys mean equal pictures. */
    private record Look(Viewport view, StripMapPosition position, int y, boolean zhFirst, int transparency,
                        long routeId, int focus, Object motion, Object doors, NavOverlayContext nav, List<?> stops) {}

    /** @param topY top edge in GUI units: 8, or just below another card that is showing */
    public void render(DrawContext ctx, int topY, boolean zhFirst) {
        LiveTransitRideState r = ride.get();
        StripMapPosition position = prefs.stripMapPosition();
        if (r == null || !r.active() || r.stops().isEmpty() || position == StripMapPosition.OFF) {
            if (SURFACE.ready()) {
                SURFACE.release();
            }
            return;
        }
        Viewport view = viewport(MinecraftClient.getInstance().getWindow());
        NavOverlayContext guide = nav.apply(r);
        int glass = prefs.stripMapTransparency();
        Look look = new Look(view, position, topY, zhFirst, glass, r.routeId(), r.focusStopIndex(), r.motionState(), r.doorSide(), guide, r.stops());
        LiveTransitRideState still = settle(r);
        SURFACE.show(new HudSurface.Key(look, still), () -> {
            HudInk ink = new HudInk(glass);
            return (position == StripMapPosition.TOP_HORIZONTAL
                    ? StripMapPainter.top(view, topY, still, guide, zhFirst, ink)
                    : StripMapPainter.corner(view, still, guide, zhFirst, ink)).scene();
        });
        Frame f = SURFACE.frame();
        // For a frame or two after the window or GUI scale changes the old picture no longer matches pixel for pixel.
        if (f != null && f.scale() == view.guiScale()) {
            SURFACE.draw(ctx, f.x(), f.y(), f.scale(), StripMapPainter.hopProgress(r), System.nanoTime() / 1e9);
        }
    }

    /** Lower edge of the panel in GUI units, 0 when none is showing. Toasts and cards line up under this. */
    public static int bottom() {
        Frame f = SURFACE.frame();
        return f == null ? 0 : f.y() + f.h();
    }

    /** Rounds what the eye cannot follow, so the picture is only repainted when a reader could notice. */
    static LiveTransitRideState settle(LiveTransitRideState r) {
        boolean drawnProgress = r.mode() == StripTransportMode.AIRPLANE || r.mode() == StripTransportMode.CABLE_CAR;
        double progress = drawnProgress ? Math.round(r.routeProgress01() * 400) / 400.0 : 0;
        double d = r.distToNextStopM();
        return new LiveTransitRideState(true, 0, 0, r.routeId(), r.routeNameZh(), r.routeNameEn(), r.routeNumber(), r.routeColorRgb(),
                r.terminusZh(), r.terminusEn(), r.mode(), r.stops(), r.circular(), r.currentStopIndex(), r.nextStopIndex(),
                r.motionState(), r.doorSide(), Math.round(r.speedKmh()), r.etaToNextStopSec(), d < 0 ? d : Math.round(d / 10) * 10.0,
                0, progress, Math.round(r.headY()), r.carNumber(), r.totalCars(), r.driverHoldingKey(), 0);
    }

    static Viewport viewport(Window w) {
        int fbW = w.getFramebufferWidth();
        int fbH = w.getFramebufferHeight();
        return new Viewport(fbW, fbH, (int) w.getScaleFactor(), VoxelMapReach.pixels(fbW, fbH));
    }

    public static void release() {
        SURFACE.release();
    }

    /** VoxelMap keeps its own scale, so its reach has to be worked out from its own settings file. */
    private static final class VoxelMapReach {
        private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("voxelmap.properties");
        private static final boolean INSTALLED = FabricLoader.getInstance().isModLoaded("voxelmap");
        private static long checked;
        private static long modified = -1;
        private static int corner = 1;
        private static int size = 1;
        private static boolean hidden;

        static int pixels(int fbW, int fbH) {
            if (!INSTALLED) {
                return 0;
            }
            long now = System.currentTimeMillis();
            if (now - checked > 2000) {
                checked = now;
                read();
            }
            boolean top = corner == 0 || corner == 1;
            return hidden || !top ? 0 : StripLayout.minimapReach(fbW, fbH, size);
        }

        private static void read() {
            try {
                long at = Files.getLastModifiedTime(FILE).toMillis();
                if (at == modified) {
                    return;
                }
                modified = at;
                for (String line : Files.readAllLines(FILE)) {
                    String[] kv = line.split(":", 2);
                    if (kv.length == 2) {
                        switch (kv[0]) {
                            case "Map Corner" -> corner = Integer.parseInt(kv[1].trim());
                            case "Map Size" -> size = Integer.parseInt(kv[1].trim());
                            case "Hide Minimap" -> hidden = Boolean.parseBoolean(kv[1].trim());
                            default -> { }
                        }
                    }
                }
            } catch (Exception ignored) {
                // Defaults stay in force.
            }
        }
    }
}
