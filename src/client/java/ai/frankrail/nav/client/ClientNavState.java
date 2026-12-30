package ai.frankrail.nav.client;

import ai.frankrail.nav.client.hud.PlatformSignHud;
import ai.frankrail.nav.client.hud.StripMapHud;
import ai.frankrail.nav.client.hud.StripMapPrefs;
import ai.frankrail.nav.core.ExitRole;
import ai.frankrail.nav.core.HudStyle;
import ai.frankrail.nav.core.LockedTransitLeg;
import ai.frankrail.nav.core.MlWeightsOverlay;
import ai.frankrail.nav.core.NavGraph;
import ai.frankrail.nav.core.NavGuidanceSnapshot;
import ai.frankrail.nav.core.NavLeg;
import ai.frankrail.nav.core.NavPlanResult;
import ai.frankrail.nav.core.NavPreferences;
import ai.frankrail.nav.core.NavRoute;
import ai.frankrail.nav.core.NavRouter;
import ai.frankrail.nav.core.NavSession;
import ai.frankrail.nav.core.NavStage;
import ai.frankrail.nav.core.NavTarget;
import ai.frankrail.nav.core.NavTextFormatter;
import ai.frankrail.nav.core.NavTurnSimplifier;
import ai.frankrail.nav.core.PlatformGuidanceInfo;
import ai.frankrail.nav.core.RoadLabelBuilder;
import ai.frankrail.nav.core.SearchCandidate;
import ai.frankrail.nav.core.StationExit;
import ai.frankrail.nav.core.TransitGeometryResolver;
import ai.frankrail.nav.core.TransitNetworkIndex;
import ai.frankrail.nav.core.TravelProfile;
import ai.frankrail.nav.core.TurnAction;
import ai.frankrail.nav.core.TurnInstruction;
import ai.frankrail.nav.net.ClientCacheConfig;
import ai.frankrail.nav.net.NavClientProtocolHelper;
import ai.frankrail.nav.net.NavNetworking;
import ai.frankrail.nav.net.NavPushReconciler;
import ai.frankrail.nav.net.NavStateCodec;
import ai.frankrail.nav.net.RouteJudgeClient;
import ai.frankrail.nav.server.Packet3dGuideSender;
import com.google.gson.JsonObject;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.sound.PositionedSoundInstance;
import net.minecraft.entity.Entity;
import net.minecraft.entity.decoration.DisplayEntity;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Style;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Central client-side navigation state holder.
 *
 * <p>Coordinates:
 * <ul>
 *   <li>Active {@link NavGraph} loaded from disk cache / server sync</li>
 *   <li>Server-authoritative {@code S2C_NAV_STATE} + local client {@link NavSession} frame-smooth interpolation</li>
 *   <li>VoxelMap {@code ObjectShare} state publishing ({@code frankrail_nav:state}) and action dispatch ({@code frankrail_nav:action})</li>
 *   <li>Sound cues, 3-second arrival banner, 8-second keycap hint window, and off-route / failure toasts</li>
 * </ul>
 */
public final class ClientNavState implements StripMapPrefs {

    private static final Logger LOGGER = LoggerFactory.getLogger("frankrail_nav/client");
    private static final long ARRIVAL_BANNER_MS = 3000L;
    private static final long TOAST_DURATION_MS = 2600L;
    private static final long KEY_HINT_DURATION_MS = 8000L;
    private static final long TURN_CUE_COOLDOWN_MS = 4500L;
    private static final long OFF_ROUTE_TOAST_COOLDOWN_MS = 5000L;
    private static final long REPLAN_FAIL_TOAST_COOLDOWN_MS = 15000L;
    private static final double MIN_VEHICLE_HEADING_SPEED_MPS = 0.5;
    private static final int MAX_VIA_POINTS = 5;
    private static final int ML_WEIGHTS_SYNC_INTERVAL_TICKS = 12_000; // 10 minutes at 20 TPS

    private static final ClientNavState INSTANCE = new ClientNavState();

    public record ViaPoint(double x, double y, double z, String label) {
        public ViaPoint {
            label = label == null ? "" : label;
        }
    }

    public record HudViewModel(
            boolean active,
            boolean paused,
            HudStyle hudStyle,
            NavStage stage,
            TurnAction action,
            TurnAction displayIconAction,
            String primaryText,
            String secondaryText,
            String rawPrimaryZh,
            String transitLineChip,
            double distToNextTurnM,
            double remainingDistanceM,
            double remainingSec,
            double speedMps,
            int activeRouteIndex,
            int totalCandidates,
            int lineColorRgb,
            String destName,
            String nextManeuverHint,
            String followingShortTurnHint,
            NavRoute activeRoute,
            NavLeg activeTransitLeg,
            TurnInstruction nextTurn,
            TurnInstruction turnAfterNext,
            List<String> onBoardStops,
            int remainingStops,
            Integer nextDepartureSec,
            boolean showKeyHints,
            boolean atRoadEnd,
            boolean offRoutePending,
            boolean showArrivalBanner,
            String arrivalDestName,
            float arrivalProgress,
            boolean hasToast,
            String toastText,
            int toastAccentColor,
            PlatformGuidanceInfo platformGuidance
    ) {}

    private final NavFavoritesStore favoritesStore = new NavFavoritesStore();
    private final ClientUnifiedSyncManager syncManager;
    private final ExecutorService localPlanExecutor;
    private final Path clientConfigPath;
    private final NavTelemetryCollector telemetryCollector = new NavTelemetryCollector();
    private final AtomicLong planGenerationId = new AtomicLong();
    private final Map<String, ExitRole> runtimeFlaggedExitRoles = new ConcurrentHashMap<>();

    private volatile NavGraph graph;
    private volatile RouteJudgeClient judgeClient = new RouteJudgeClient(ClientCacheConfig.DEFAULT_NAV_JUDGE_URL);
    private volatile String mlWeightsEtag = "";
    private volatile MlWeightsOverlay latestMlWeights = MlWeightsOverlay.EMPTY;
    private volatile boolean mlSyncInFlight = false;
    private int ticksSinceMlSync = 0;
    private long activeTripStartedMs = 0L;
    private volatile NavTextFormatter.BilingualLookup bilingualLookup = NavTextFormatter.BilingualLookup.EMPTY;
    private volatile List<Object[]> cachedShareExits = List.of();
    private volatile List<Object[]> cachedShareRoads = List.of();
    private volatile ClientCacheConfig cacheConfig = ClientCacheConfig.defaults();
    private volatile boolean stripMapDirty = false;

    // Persisted preferences & style
    private NavPreferences preferences = NavPreferences.defaults();
    private TravelProfile directSubProfile = TravelProfile.DRIVE_ONLY;
    private HudStyle hudStyle = HudStyle.STANDARD;

    // Server preference synchronization & hotkey echo guard (reset on disconnect)
    private volatile boolean helloSentThisConnection = false;
    private volatile boolean prefsSyncedToServer = false;
    private volatile long awaitingClientStartResponseUntilMs = 0L;
    private final AtomicLong startRequestSeq = new AtomicLong();
    private final NavPushReconciler.HotkeyGuard hotkeyGuard = new NavPushReconciler.HotkeyGuard();
    private final NavPushReconciler.RoadLabelHysteresis roadLabelHysteresis = new NavPushReconciler.RoadLabelHysteresis();

    // Custom origin & via waypoints (from VoxelMap right-click popup or menu)
    private double[] customStartXyz;
    private boolean customStartUnknownY;
    private String customStartLabel = "";
    private final List<ViaPoint> viaPoints = new ArrayList<>();

    // Active navigation session state
    private boolean active;
    private boolean paused;
    private boolean previewOnly;
    private boolean localTripAuthoritative;
    private String destNameZh = "";
    private double[] destXyz;
    private boolean destUnknownY;
    private boolean destIsStationExit;
    private NavTarget destTarget;
    private List<NavRoute> candidates = List.of();
    private int activeRouteIndex = 0;
    private NavSession localSession;
    private NavGuidanceSnapshot localSnapshot = NavGuidanceSnapshot.inactive();
    private long lastLocalRerouteMs = 0L;
    private int lastNotifiedMissedCount = 0;
    private boolean lastNotifiedNoService = false;

    // Server-authoritative fields from S2C_NAV_STATE / S2C_NAV_DELTA
    private NavStage serverStage = NavStage.DRIVING_DIRECT;
    private TurnAction serverAction = TurnAction.STRAIGHT;
    private String serverPrimaryText = "";
    private String serverSecondaryText = "";
    private double serverDistToNextTurnM = 0.0;
    private double serverRemainingDistanceM = 0.0;
    private double serverRemainingSec = 0.0;
    private int serverLineColorRgb = 0x10B981;
    private int serverPassedPointIndex = 0;
    private Long serverRidingRouteId;
    private Long serverNextPlatformId;
    private Integer serverNextDepartureSec;
    private int serverRemainingStops = -1;
    private List<Object[]> serverWaypoints = List.of();
    private long lastServerStateMs = 0L;

    // Smooth per-tick motion & vehicle travel-heading tracking (P1-1)
    private double lastTickX, lastTickY, lastTickZ;
    private boolean hasLastTickPos;
    private double smoothedSpeedMps;
    private boolean hasTravelHeading;
    private float travelHeadingDeg;
    private long lastTurnCueSoundMs;
    private String lastTurnCueSignature = "";
    private long lastOffRouteToastMs;
    private long lastReplanFailToastMs;
    private String lastReplanFailMsg = "";

    // Cached ObjectShare geometry rebuilt only when route/waypoints change
    private volatile List<double[]> sharePolyline = List.of();
    private volatile List<List<double[]>> shareAltPolylines = List.of();
    private volatile List<double[]> shareTurnPoints = List.of();
    private volatile List<Object[]> shareWaypoints = List.of();
    private volatile List<Map<String, Object>> shareLegPolylines = List.of();
    private volatile List<Map<String, Object>> shareTransitBadges = List.of();

    // Transient UI banners & 8s keycap hint timer
    private long keyHintVisibleUntilMs;
    private long arrivalBannerEndMs;
    private String arrivalDestName = "";
    private long toastEndMs;
    private String toastText = "";
    private int toastAccentColor = 0xFF00A878;

    private ClientNavState() {
        this.clientConfigPath = FabricLoader.getInstance().getConfigDir()
                .resolve("frankrail_nav")
                .resolve("client.json");
        this.syncManager = new ClientUnifiedSyncManager(this::onGraphLoaded);
        this.localPlanExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "frankrail-nav-client-plan");
            t.setDaemon(true);
            return t;
        });
    }

    public static ClientNavState get() {
        return INSTANCE;
    }

    public void initialize() {
        boolean clientJsonHasPrefs = ClientCacheConfig.hasStoredPreferences(clientConfigPath);
        this.cacheConfig = ClientCacheConfig.load(clientConfigPath);
        this.judgeClient = new RouteJudgeClient(this.cacheConfig.navJudgeUrl());
        this.syncManager.setCacheConfig(this.cacheConfig);
        favoritesStore.setMaxRecentEntries(this.cacheConfig.maxHistoryEntries());
        favoritesStore.load();

        if (clientJsonHasPrefs) {
            this.preferences = this.cacheConfig.navPreferences();
            this.directSubProfile = this.cacheConfig.directSubProfile();
            this.hudStyle = this.cacheConfig.hudStyle();
        } else {
            NavFavoritesStore.StoredPrefs stored = favoritesStore.getPrefs();
            this.preferences = new NavPreferences(
                    stored.profile,
                    stored.avoidHsr,
                    stored.avoidAirplane,
                    stored.avoidMetro,
                    stored.avoidLightRail,
                    stored.avoidBus,
                    stored.avoidBoat,
                    stored.avoidCableCar,
                    stored.fewerTransfers,
                    stored.allowOffroadWheels
            );
            this.directSubProfile = stored.directSubProfile == TravelProfile.WALK_ONLY
                    ? TravelProfile.WALK_ONLY : TravelProfile.DRIVE_ONLY;
            this.hudStyle = stored.hudStyle == null ? HudStyle.STANDARD : stored.hudStyle;
            this.cacheConfig = this.cacheConfig.withPreferences(this.preferences, this.directSubProfile, this.hudStyle);
            this.syncManager.setCacheConfig(this.cacheConfig);
            saveCacheConfigImmediately(this.cacheConfig);
        }
        this.syncManager.loadInitialGraphAsync();
    }

    public ClientCacheConfig cacheConfig() {
        return cacheConfig;
    }

    public String mapLabelMode() {
        return cacheConfig.mapLabelMode();
    }

    public boolean isShowingRoadLabels() {
        return ClientCacheConfig.MODE_ROADS.equals(cacheConfig.mapLabelMode());
    }

    public boolean isShowRoadMiniMap() {
        return cacheConfig.showRoadMiniMap();
    }

    public void toggleShowRoadMiniMap() {
        setShowRoadMiniMap(!isShowRoadMiniMap(), true);
    }

    public void setShowRoadMiniMap(boolean show, boolean notifyUser) {
        ClientCacheConfig updated = this.cacheConfig.withShowRoadMiniMap(show);
        applyAndSaveCacheConfig(updated);
        if (notifyUser) {
            showToast(Text.translatable(show
                    ? "message.frankrail_nav.minimap_on"
                    : "message.frankrail_nav.minimap_off").getString(), show ? 0xFF22D3EE : 0xFF94A3B8);
        }
    }

    @Override
    public MtrStripMapModel.StripMapPosition stripMapPosition() {
        ClientCacheConfig cfg = this.cacheConfig;
        if (cfg == null || !cfg.isStripMapVisible()) {
            return MtrStripMapModel.StripMapPosition.OFF;
        }
        return MtrStripMapModel.StripMapPosition.parse(cfg.stripMapPosition());
    }

    @Override
    public int stripMapTransparency() {
        ClientCacheConfig cfg = this.cacheConfig;
        return cfg == null ? ClientCacheConfig.DEFAULT_STRIP_MAP_TRANSPARENCY : cfg.stripMapTransparency();
    }

    @Override
    public void previewStripMap(MtrStripMapModel.StripMapPosition position, int transparency) {
        MtrStripMapModel.StripMapPosition pos = position == null
                ? MtrStripMapModel.StripMapPosition.TOP_HORIZONTAL : position;
        ClientCacheConfig cur = this.cacheConfig;
        ClientCacheConfig updated = cur.withStripMap(pos.configValue(), transparency);
        if (!updated.equals(cur)) {
            this.cacheConfig = updated;
            this.syncManager.setCacheConfig(updated);
            this.stripMapDirty = true;
        }
    }

    @Override
    public void saveStripMap() {
        if (!this.stripMapDirty) {
            return;
        }
        this.stripMapDirty = false;
        final ClientCacheConfig snapshot = this.cacheConfig;
        ClientUnifiedSyncManager.sharedExecutor().execute(() -> {
            try {
                snapshot.save(clientConfigPath);
            } catch (Exception e) {
                LOGGER.warn("Failed saving strip map config: {}", e.getMessage());
            }
        });
    }

    public String stripMapPositionName() {
        return switch (stripMapPosition()) {
            case TOP_HORIZONTAL -> Text.translatable("screen.frankrail_nav.stripmap.top").getString();
            case BOTTOM_RIGHT -> Text.translatable("screen.frankrail_nav.stripmap.corner").getString();
            case OFF -> Text.translatable("screen.frankrail_nav.stripmap.hidden").getString();
        };
    }

    public String stripMapTransparencyValue() {
        int p = stripMapTransparency();
        return p == 0 ? Text.translatable("screen.frankrail_nav.stripmap.solid").getString() : (p + "%");
    }

    public String stripMapPositionLabel() {
        return switch (stripMapPosition()) {
            case TOP_HORIZONTAL -> Text.translatable("screen.frankrail_nav.action.stripmap.top").getString();
            case BOTTOM_RIGHT -> Text.translatable("screen.frankrail_nav.action.stripmap.corner").getString();
            case OFF -> Text.translatable("screen.frankrail_nav.action.stripmap.off").getString();
        };
    }

    public void cycleStripMapPosition() {
        this.stripMapDirty = false;
        ClientCacheConfig updated = this.cacheConfig.cycleStripMapPosition();
        applyAndSaveCacheConfig(updated);
        notifyStripMapChanged(stripMapPosition(), false);
    }

    public void setStripMapPosition(String raw, boolean sendChatFeedback) {
        this.stripMapDirty = false;
        ClientCacheConfig updated = this.cacheConfig.withStripMap(raw, stripMapTransparency());
        applyAndSaveCacheConfig(updated);
        notifyStripMapChanged(stripMapPosition(), sendChatFeedback);
    }

    public void setStripMapTransparency(int transparency, boolean sendChatFeedback) {
        this.stripMapDirty = false;
        ClientCacheConfig updated = this.cacheConfig.withStripMapTransparency(transparency);
        applyAndSaveCacheConfig(updated);
        if (sendChatFeedback) {
            String msg = Text.translatable("screen.frankrail_nav.stripmap.transparency",
                    stripMapTransparencyValue()).getString();
            showToast(msg, 0xFF00A878);
            sendClientChat(msg, Formatting.GREEN);
        }
    }

    private void notifyStripMapChanged(MtrStripMapModel.StripMapPosition pos, boolean sendChat) {
        String key = switch (pos) {
            case TOP_HORIZONTAL -> "message.frankrail_nav.stripmap_top";
            case BOTTOM_RIGHT -> "message.frankrail_nav.stripmap_corner";
            case OFF -> "message.frankrail_nav.stripmap_off";
        };
        int accent = pos == MtrStripMapModel.StripMapPosition.OFF ? 0xFF94A3B8 : 0xFF00A878;
        String msg = Text.translatable(key).getString();
        showToast(msg, accent);
        if (sendChat) {
            sendClientChat(msg, pos == MtrStripMapModel.StripMapPosition.OFF ? Formatting.GRAY : Formatting.GREEN);
        }
    }

    public synchronized NavRoute activeRouteSnapshot() {
        if (!active || previewOnly || candidates.isEmpty()) {
            return null;
        }
        int idx = Math.max(0, Math.min(activeRouteIndex, candidates.size() - 1));
        return candidates.get(idx);
    }

    public double smoothedSpeedMps() {
        return smoothedSpeedMps;
    }

    /**
     * P1-1: Returns vehicle travel-direction heading while in a vehicle (holding heading below 0.5 m/s),
     * or look yaw when on foot. Prevents sideways glances from spinning the mini-map or triggering wrong-way.
     */
    public float effectiveHeadingYaw(ClientPlayerEntity player, float tickDelta) {
        if (player == null) {
            return 0.0f;
        }
        if (player.hasVehicle() && hasTravelHeading) {
            return travelHeadingDeg;
        }
        return player.getYaw(tickDelta);
    }

    public synchronized double currentNextTurnDistanceM() {
        if (localSession != null && localSnapshot != null && localSnapshot.active()) {
            return localSnapshot.distToNextTurnM();
        }
        return serverDistToNextTurnM;
    }

    public synchronized TurnInstruction currentNextTurn() {
        return localSession != null ? localSession.nextTurn() : null;
    }

    public synchronized TurnInstruction currentTurnAfterNext() {
        return localSession != null ? localSession.turnAfterNext() : null;
    }

    public synchronized int currentLegIndex() {
        return localSession != null ? localSession.currentLegIndex() : 0;
    }

    public synchronized int lastProjectedSegIndex() {
        return localSession != null ? localSession.lastProjectedSegIndex() : 0;
    }

    public synchronized int roadEndVertexIndex() {
        return localSession != null ? localSession.roadEndVertexIndex() : -1;
    }

    public synchronized NavStage currentStage() {
        boolean serverAuthoritativeTransit = !localTripAuthoritative
                && (System.currentTimeMillis() - lastServerStateMs < 4000L)
                && (serverStage == NavStage.ENTERING_STATION
                || serverStage == NavStage.WAITING_PLATFORM
                || serverStage == NavStage.ON_BOARD);
        if (serverAuthoritativeTransit) {
            return serverStage;
        }
        if (localSession != null && localSnapshot != null && localSnapshot.active()) {
            return localSnapshot.stage();
        }
        return serverStage;
    }

    public synchronized PlatformGuidanceInfo currentPlatformGuidance() {
        if (localSession != null && localSnapshot != null && localSnapshot.active()) {
            return localSnapshot.platformGuidance();
        }
        return null;
    }

    /**
     * P0-7: Resolves the road name from the actual edge under the car (NEVER falling back to
     * distance 0.0 or the trip's primary road), with 0.6s hysteresis.
     */
    public String currentRoadDisplayName(double px, double py, double pz) {
        NavGraph g = this.graph;
        NavTextFormatter.BilingualLookup dict = this.bilingualLookup;
        NavLeg curLeg = null;
        double travelledM = 0.0;
        synchronized (this) {
            NavRoute route = activeRouteSnapshot();
            if (route != null && !route.legs().isEmpty()) {
                int legIdx = Math.max(0, Math.min(currentLegIndex(), route.legs().size() - 1));
                curLeg = route.legs().get(legIdx);
            }
            if (localSession != null) {
                travelledM = localSession.lastTravelledM();
            }
        }
        boolean driving = curLeg == null || curLeg.kind() == NavLeg.LegKind.DRIVE;
        List<TurnInstruction> instrs = curLeg != null ? curLeg.instructions() : List.of();
        String raw = NavTurnSimplifier.resolveCurrentRoadName(g, instrs, px, py, pz, travelledM, driving);
        String enriched = raw.isEmpty() ? "" : dict.enrichRoadName(raw);
        synchronized (this) {
            return roadLabelHysteresis.update(enriched, System.currentTimeMillis());
        }
    }

    public void toggleMapLabelMode() {
        String next = isShowingRoadLabels() ? ClientCacheConfig.MODE_NONE : ClientCacheConfig.MODE_ROADS;
        setMapLabelMode(next, true);
    }

    public void setMapLabelMode(String rawMode, boolean notifyUser) {
        String normalized = ClientCacheConfig.normalizeMapLabelMode(rawMode);
        ClientCacheConfig updated = this.cacheConfig.withMapLabelMode(normalized);
        applyAndSaveCacheConfig(updated);
        if (notifyUser) {
            boolean showRoads = ClientCacheConfig.MODE_ROADS.equals(normalized);
            showToast(Text.translatable(showRoads
                    ? "message.frankrail_nav.labels_roads"
                    : "message.frankrail_nav.labels_none").getString(), showRoads ? 0xFF10B981 : 0xFF94A3B8);
        }
    }

    public void cycleCacheExpireDays() {
        ClientCacheConfig updated = this.cacheConfig.cycleExpireDays();
        applyAndSaveCacheConfig(updated);
        syncManager.pruneCacheNowAsync(null);
        String val = formatExpireDaysText(updated.cacheExpireDays());
        showToast(Text.translatable("message.frankrail_nav.cache_expire_set", val).getString(), 0xFF38BDF8);
    }

    public void cycleMaxTileCacheMb() {
        ClientCacheConfig updated = this.cacheConfig.cycleMaxTileCacheMb();
        applyAndSaveCacheConfig(updated);
        syncManager.pruneCacheNowAsync(null);
        String val = formatMaxMbText(updated.maxTileCacheMb());
        showToast(Text.translatable("message.frankrail_nav.cache_quota_set", val).getString(), 0xFF38BDF8);
    }

    public void setCacheExpireDays(int days, boolean sendChatFeedback) {
        ClientCacheConfig updated = this.cacheConfig.withCacheExpireDays(days);
        applyAndSaveCacheConfig(updated);
        syncManager.pruneCacheNowAsync(null);
        String msg = Text.translatable("message.frankrail_nav.cache_expire_set",
                formatExpireDaysText(updated.cacheExpireDays())).getString();
        showToast(msg, 0xFF38BDF8);
        if (sendChatFeedback) {
            sendClientChat(msg, Formatting.AQUA);
        }
    }

    public void setMaxTileCacheMb(int mb, boolean sendChatFeedback) {
        ClientCacheConfig updated = this.cacheConfig.withMaxTileCacheMb(mb);
        applyAndSaveCacheConfig(updated);
        syncManager.pruneCacheNowAsync(null);
        String msg = Text.translatable("message.frankrail_nav.cache_quota_set",
                formatMaxMbText(updated.maxTileCacheMb())).getString();
        showToast(msg, 0xFF38BDF8);
        if (sendChatFeedback) {
            sendClientChat(msg, Formatting.AQUA);
        }
    }

    public void pruneLocalCacheNow(boolean sendChatFeedback) {
        syncManager.pruneCacheNowAsync(res -> {
            String msg = Text.translatable("message.frankrail_nav.cache_pruned",
                    res.totalDeleted(), formatBytesMb(res.bytesFreed())).getString();
            showToast(msg, 0xFF10B981);
            if (sendChatFeedback) {
                sendClientChat(msg, Formatting.GREEN);
            }
        });
    }

    public void clearLocalCacheNow(boolean sendChatFeedback) {
        syncManager.clearTileCacheNowAsync(res -> {
            String msg = Text.translatable("message.frankrail_nav.cache_cleared",
                    formatBytesMb(res.bytesFreed())).getString();
            showToast(msg, 0xFF10B981);
            if (sendChatFeedback) {
                sendClientChat(msg, Formatting.GREEN);
            }
        });
    }

    public void showLocalCacheStatusChat() {
        syncManager.refreshDiskUsageAsync();
        ClientCacheConfig cfg = this.cacheConfig;
        String msg = Text.translatable("message.frankrail_nav.cache_status",
                formatBytesMb(syncManager.getCachedDiskUsageBytes()),
                formatExpireDaysText(cfg.cacheExpireDays()),
                formatMaxMbText(cfg.maxTileCacheMb())).getString();
        sendClientChat(msg, Formatting.AQUA);
    }

    public static String formatBytesMb(long bytes) {
        double mb = Math.max(0L, bytes) / (1024.0 * 1024.0);
        return String.format(Locale.ROOT, "%.1f MB", mb);
    }

    public static String formatExpireDaysText(int days) {
        if (days <= 0) {
            return Text.translatable("screen.frankrail_nav.cache.never").getString();
        }
        return Text.translatable("screen.frankrail_nav.cache.days_val", days).getString();
    }

    public static String formatMaxMbText(int mb) {
        if (mb <= 0) {
            return Text.translatable("screen.frankrail_nav.cache.unlimited").getString();
        }
        return mb + "MB";
    }

    private void applyAndSaveCacheConfig(ClientCacheConfig updated) {
        this.cacheConfig = updated;
        this.syncManager.setCacheConfig(updated);
        favoritesStore.setMaxRecentEntries(updated.maxHistoryEntries());
        final ClientCacheConfig snapshot = updated;
        ClientUnifiedSyncManager.sharedExecutor().execute(() -> {
            try {
                snapshot.save(clientConfigPath);
            } catch (Exception e) {
                LOGGER.warn("Failed saving client cache config: {}", e.getMessage());
            }
        });
    }

    private static void sendClientChat(String msg, Formatting color) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc != null) {
            mc.execute(() -> {
                if (mc.player != null) {
                    mc.player.sendMessage(Text.literal(msg).formatted(color), false);
                }
            });
        }
    }

    public NavFavoritesStore favorites() {
        return favoritesStore;
    }

    public ClientUnifiedSyncManager syncManager() {
        return syncManager;
    }

    public NavGraph graph() {
        return graph;
    }

    public RouteJudgeClient judgeClient() {
        return judgeClient;
    }

    public NavTelemetryCollector telemetryCollector() {
        return telemetryCollector;
    }

    public long nextPlanGenerationId() {
        return planGenerationId.incrementAndGet();
    }

    public long currentPlanGenerationId() {
        return planGenerationId.get();
    }

    /**
     * Triggers an async conditional-ETag {@code GET /api/ml-weights} sync.
     * Applies any updated {@link MlWeightsOverlay} onto {@link #graph} on the client thread.
     */
    public void syncMlWeightsAsync() {
        RouteJudgeClient client = this.judgeClient;
        if (client == null || !client.isEnabled() || mlSyncInFlight) {
            return;
        }
        mlSyncInFlight = true;
        final String curEtag = this.mlWeightsEtag;
        client.fetchMlWeightsAsync(curEtag).whenComplete((res, err) -> {
            mlSyncInFlight = false;
            if (err != null || res == null) {
                return;
            }
            if (res.updated() && res.overlay() != null) {
                Runnable applyTask = () -> {
                    this.mlWeightsEtag = res.etag() == null ? "" : res.etag();
                    this.latestMlWeights = res.overlay();
                    applyRuntimeGraphOverlaysOnClientThread();
                };
                MinecraftClient mc = MinecraftClient.getInstance();
                if (mc != null) {
                    mc.execute(applyTask);
                } else {
                    applyTask.run();
                }
            } else if (res.notModified() && res.etag() != null && !res.etag().isBlank()) {
                this.mlWeightsEtag = res.etag();
            }
        });
    }

    /**
     * Fires non-blocking {@code POST /api/judge} validation for locally planned routes.
     * Invokes {@code onVerdictOnClientThread} only if {@code generationId} is still current and verdict applied.
     */
    public void evaluateRoutesAsync(
            long generationId,
            NavPreferences prefs,
            double sx, double sy, double sz, boolean startUnknownY,
            double gx, double gy, double gz, String destLabel,
            List<NavRoute> plannedRoutes,
            Consumer<RouteJudgeClient.JudgeVerdict> onVerdictOnClientThread
    ) {
        RouteJudgeClient client = this.judgeClient;
        if (client == null || !client.isEnabled() || plannedRoutes == null || plannedRoutes.isEmpty()) {
            return;
        }
        NavGraph g = this.graph;
        boolean insideStation = false;
        String originLabel = "";
        if (g != null) {
            try {
                List<TransitNetworkIndex.StationArea> containing =
                        g.transitIndex().findContainingStations(g, sx, sy, sz, startUnknownY);
                if (!containing.isEmpty()) {
                    insideStation = true;
                    originLabel = containing.get(0).nameZh();
                }
            } catch (Exception ignored) {
            }
        }
        if (originLabel.isEmpty()) {
            synchronized (this) {
                if (!customStartLabel.isEmpty()) {
                    originLabel = customStartLabel;
                }
            }
        }
        final boolean insideFinal = insideStation;
        final String originFinal = originLabel;
        client.judgeRoutesAsync(prefs, sx, sy, sz, insideFinal, originFinal, gx, gy, gz, destLabel, plannedRoutes)
                .whenComplete((verdict, err) -> {
                    if (err != null || verdict == null || !verdict.applied()) {
                        return;
                    }
                    Runnable handle = () -> {
                        if (!verdict.flaggedExitDetails().isEmpty()) {
                            applyFlaggedNonExitsOnClientThread(verdict.flaggedExitDetails());
                        }
                        if (onVerdictOnClientThread != null
                                && planGenerationId.get() == generationId
                                && !verdict.approvedIndices().isEmpty()) {
                            onVerdictOnClientThread.accept(verdict);
                        }
                    };
                    MinecraftClient mc = MinecraftClient.getInstance();
                    if (mc != null) {
                        mc.execute(handle);
                    } else {
                        handle.run();
                    }
                });
    }

    private void applyFlaggedNonExitsOnClientThread(List<RouteJudgeClient.FlaggedNonExit> flagged) {
        if (flagged == null || flagged.isEmpty()) {
            return;
        }
        boolean anyNew = false;
        for (RouteJudgeClient.FlaggedNonExit f : flagged) {
            if (f == null || f.stationId() == 0L || f.exitCode().isEmpty()) continue;
            ExitRole role = ExitRole.parse(f.category());
            if (role == ExitRole.STREET_EXIT) continue;
            ExitRole prev = runtimeFlaggedExitRoles.put(f.exitKey(), role);
            if (prev != role) {
                anyNew = true;
            }
        }
        if (anyNew) {
            applyRuntimeGraphOverlaysOnClientThread();
        }
    }

    private void applyRuntimeGraphOverlaysOnClientThread() {
        NavGraph base = this.graph;
        if (base == null) {
            return;
        }
        NavGraph updated = base;
        MlWeightsOverlay ml = this.latestMlWeights;
        if (ml != null && !ml.isEmpty()) {
            updated = updated.withMlWeights(ml);
        }
        if (!runtimeFlaggedExitRoles.isEmpty()) {
            ExitRole.ExitSemantics nextSem = updated.exitSemantics().withOverrides(runtimeFlaggedExitRoles);
            if (nextSem != updated.exitSemantics()) {
                updated = updated.withExitSemantics(nextSem);
            }
        }
        if (updated != base) {
            this.graph = updated;
            synchronized (this) {
                if (this.localSession != null) {
                    this.localSession.setGraph(updated);
                }
            }
        }
    }

    private String currentGraphHash() {
        String h = syncManager.getLoadedGraphHash();
        if (h != null && !h.isBlank()) {
            return h;
        }
        NavGraph g = this.graph;
        return g != null ? g.versionHash() : "";
    }

    public NavTextFormatter.BilingualLookup bilingualLookup() {
        return bilingualLookup;
    }

    public String formatRouteSummary(NavRoute route) {
        return NavTextFormatter.formatRouteSummary(route, bilingualLookup, NavDrawUtil.isChineseLocale());
    }

    public String formatRouteLabel(NavRoute route, int index) {
        return NavTextFormatter.formatRouteLabel(route, index, NavDrawUtil.isChineseLocale());
    }

    public String formatPlaceForDisplay(String raw) {
        return bilingualLookup.formatPlace(raw, NavDrawUtil.isChineseLocale());
    }

    public String formatCandidateTitle(SearchCandidate cand) {
        if (cand == null) return "";
        boolean zh = NavDrawUtil.isChineseLocale();
        if (cand.category() == SearchCandidate.Category.ROAD) {
            return bilingualLookup.enrichRoadName(cand.titleZh());
        }
        if (cand.category() == SearchCandidate.Category.COORDINATE && !zh && cand.titleZh().startsWith("坐标 ")) {
            return "Coord " + cand.titleZh().substring(3);
        }
        return bilingualLookup.formatPlace(cand.titleZh(), zh);
    }

    public String formatCandidateSubtitle(SearchCandidate cand) {
        if (cand == null) return "";
        boolean zh = NavDrawUtil.isChineseLocale();
        String sub = cand.subtitleZh();
        if (sub == null || sub.isBlank()) {
            return String.format(Locale.ROOT, "X %.0f, Z %.0f", cand.x(), cand.z());
        }
        if (zh) {
            return sub;
        }
        if (cand.category() == SearchCandidate.Category.ROAD) {
            int idx = sub.indexOf("道路");
            if (idx >= 0) {
                String tail = sub.substring(idx + 2).replace("·", "").replace("约 ", "~")
                        .replace(" 公里", " km").replace(" 米", "m").trim();
                return tail.isEmpty() ? "Road" : ("Road · " + tail);
            }
            return "Road";
        }
        if (sub.startsWith("靠近 ")) {
            return "Near " + bilingualLookup.formatPlace(sub.substring(3).trim(), false);
        }
        if (sub.startsWith("位于 ")) {
            return "On " + bilingualLookup.enrichRoadName(sub.substring(3).trim());
        }
        return sub.replace("轨道车站", "Transit Station")
                .replace("共 ", "").replace(" 个出入口", " exits")
                .replace(" · 免闸进站", " · No gates")
                .replace("指定世界坐标", "Custom coordinates");
    }

    public synchronized NavPreferences preferences() {
        return preferences;
    }

    public synchronized TravelProfile directSubProfile() {
        return directSubProfile;
    }

    public synchronized HudStyle hudStyle() {
        return hudStyle;
    }

    public synchronized boolean isActive() {
        return active && !previewOnly;
    }

    public synchronized boolean isPaused() {
        return paused;
    }

    public synchronized List<NavRoute> candidates() {
        return candidates;
    }

    public synchronized int activeRouteIndex() {
        return activeRouteIndex;
    }

    public synchronized String destNameZh() {
        return destNameZh;
    }

    public synchronized double[] destXyz() {
        return destXyz == null ? null : destXyz.clone();
    }

    public synchronized double[] customStartXyz() {
        return customStartXyz == null ? null : customStartXyz.clone();
    }

    public synchronized boolean customStartUnknownY() {
        return customStartUnknownY;
    }

    public synchronized String customStartLabel() {
        return customStartLabel;
    }

    public synchronized List<ViaPoint> viaPoints() {
        return List.copyOf(viaPoints);
    }

    public synchronized void clearCustomStart() {
        this.customStartXyz = null;
        this.customStartUnknownY = false;
        this.customStartLabel = "";
        rebuildShareGeometry();
    }

    public synchronized void clearViaPoints() {
        this.viaPoints.clear();
        rebuildShareGeometry();
    }

    public synchronized void setPreferences(NavPreferences prefs, TravelProfile directSub) {
        if (prefs == null) return;
        this.preferences = prefs;
        if (directSub == TravelProfile.DRIVE_ONLY || directSub == TravelProfile.WALK_ONLY) {
            this.directSubProfile = directSub;
        }
        persistPrefs();
        if (!this.active) {
            sendPrefsUpdateToServer();
        }
    }

    /**
     * P1-11: Updates local preferences without triggering a live server re-plan to route #1
     * while an active trip is running. Updated preferences are applied when the user starts/uses a route.
     */
    public synchronized void setPreferencesLocalOnly(NavPreferences prefs, TravelProfile directSub) {
        if (prefs == null) return;
        this.preferences = prefs;
        if (directSub == TravelProfile.DRIVE_ONLY || directSub == TravelProfile.WALK_ONLY) {
            this.directSubProfile = directSub;
        }
        persistPrefs();
        if (!this.active) {
            sendPrefsUpdateToServer();
        }
    }

    /**
     * P1-8: Keeps HUD style changes local during an active trip so the server never re-plans to route #1.
     */
    public synchronized void cycleHudStyle() {
        HudStyle[] vals = HudStyle.values();
        this.hudStyle = vals[(this.hudStyle.ordinal() + 1) % vals.length];
        if (localSession != null) {
            localSession.setHudStyle(this.hudStyle);
        }
        persistPrefs();
        if (!this.active) {
            sendPrefsUpdateToServer();
        }
    }

    public synchronized void setHudStyle(HudStyle style) {
        if (style == null) return;
        this.hudStyle = style;
        if (localSession != null) {
            localSession.setHudStyle(this.hudStyle);
        }
        persistPrefs();
        if (!this.active) {
            sendPrefsUpdateToServer();
        }
    }

    private void saveCacheConfigImmediately(ClientCacheConfig snapshot) {
        try {
            snapshot.save(clientConfigPath);
        } catch (Exception e) {
            LOGGER.warn("Failed saving client config: {}", e.getMessage());
        }
    }

    private void persistPrefs() {
        ClientCacheConfig updated = this.cacheConfig.withPreferences(preferences, directSubProfile, hudStyle);
        this.cacheConfig = updated;
        this.syncManager.setCacheConfig(updated);
        saveCacheConfigImmediately(updated);

        NavFavoritesStore.StoredPrefs s = new NavFavoritesStore.StoredPrefs();
        s.profile = preferences.profile();
        s.directSubProfile = directSubProfile;
        s.avoidHsr = preferences.avoidHsr();
        s.avoidAirplane = preferences.avoidAirplane();
        s.avoidMetro = preferences.avoidMetro();
        s.avoidLightRail = preferences.avoidLightRail();
        s.avoidBus = preferences.avoidBus();
        s.avoidBoat = preferences.avoidBoat();
        s.avoidCableCar = preferences.avoidCableCar();
        s.fewerTransfers = preferences.fewerTransfers();
        s.allowOffroadWheels = preferences.allowOffroadWheels();
        s.hudStyle = hudStyle;
        favoritesStore.updatePrefs(s);
    }

    private void onGraphLoaded(NavGraph loaded) {
        if (loaded == null) return;
        NavGraph enriched = loaded;
        MlWeightsOverlay ml = this.latestMlWeights;
        if (ml != null && !ml.isEmpty()) {
            enriched = enriched.withMlWeights(ml);
        }
        if (!runtimeFlaggedExitRoles.isEmpty()) {
            enriched = enriched.withExitSemantics(enriched.exitSemantics().withOverrides(runtimeFlaggedExitRoles));
        }
        this.graph = enriched;
        this.bilingualLookup = NavTextFormatter.BilingualLookup.fromGraph(enriched);
        synchronized (this) {
            if (this.localSession != null) {
                this.localSession.setGraph(enriched);
            }
        }
        List<StationExit> exits = enriched.exits();
        if (exits == null || exits.isEmpty()) {
            this.cachedShareExits = List.of();
        } else {
            List<Object[]> packed = new ArrayList<>(exits.size());
            for (StationExit e : exits) {
                packed.add(new Object[]{
                        e.x(), e.y(), e.z(),
                        e.stationNameZh(),
                        e.exitCode(),
                        e.fareControl().ordinal()
                });
            }
            this.cachedShareExits = Collections.unmodifiableList(packed);
        }
        this.cachedShareRoads = RoadLabelBuilder.buildShareAnchors(enriched);
        if (mlWeightsEtag.isEmpty()) {
            syncMlWeightsAsync();
        }
    }

    // ---- Tick & Local Interpolation ----

    public void onClientTick(MinecraftClient mc) {
        syncManager.tick(mc);
        if (mc == null || mc.player == null || mc.world == null) {
            MtrClientTelemetryBridge.reset();
            return;
        }
        // Always poll MTR 4.0.5 client telemetry so standalone Strip Map works even when nav is inactive!
        MtrClientTelemetryBridge.tick(mc, this.graph);
        if (!helloSentThisConnection && ClientPlayNetworking.canSend(NavNetworking.C2S_NAV_COMMAND)) {
            sendClientHello();
        }
        if (++ticksSinceMlSync >= ML_WEIGHTS_SYNC_INTERVAL_TICKS) {
            ticksSinceMlSync = 0;
            syncMlWeightsAsync();
        }
        localizeVirtual3dGuides(mc);
        ClientPlayerEntity player = mc.player;
        double px = player.getX();
        double py = player.getY();
        double pz = player.getZ();

        MtrStripMapModel.LiveTransitRideState liveRide = MtrClientTelemetryBridge.currentRide();
        boolean ridingMtrClient = liveRide != null && liveRide.active();
        boolean inVehicle = player.hasVehicle() || ridingMtrClient;
        if (hasLastTickPos) {
            double dx = px - lastTickX;
            double dz = pz - lastTickZ;
            double move = Math.hypot(dx, dz);
            double instantSpeed = move * 20.0;
            smoothedSpeedMps = smoothedSpeedMps * 0.65 + instantSpeed * 0.35;
            // P1-1: Update travel-direction heading when moving >= 0.5 m/s; hold below 0.5 m/s
            if (instantSpeed >= MIN_VEHICLE_HEADING_SPEED_MPS && move > 0.02) {
                travelHeadingDeg = NavRouter.computeYawDeg(dx, dz);
                hasTravelHeading = true;
            }
        } else {
            smoothedSpeedMps = 0.0;
        }
        if (!inVehicle) {
            travelHeadingDeg = player.getYaw();
            hasTravelHeading = true;
        }
        lastTickX = px;
        lastTickY = py;
        lastTickZ = pz;
        hasLastTickPos = true;

        float effectiveYaw = (inVehicle && hasTravelHeading) ? travelHeadingDeg : player.getYaw();

        boolean triggerTurnSound = false;
        boolean triggerArrival = false;
        boolean sendServerStop = false;
        boolean showOffRouteNotice = false;
        boolean showMissedTrainNotice = false;
        boolean showNoServiceNotice = false;
        String reroutedLockedStationName = null;
        boolean triggerLocalFullReplan = false;
        double[] replanDestSnap = null;
        boolean replanDestUnknownY = false;
        String replanDestLabel = "";
        NavPreferences replanPrefsSnap = null;
        long replanSeq = 0L;
        String arrivedName = "";
        long now = System.currentTimeMillis();
        long liveRideRouteId = ridingMtrClient ? liveRide.routeId() : 0L;
        long liveRideStationId = 0L;
        if (ridingMtrClient && liveRide.focusStop() != null) {
            liveRideStationId = liveRide.focusStop().stationId();
        }

        boolean navActiveForTelemetry;
        boolean navPausedForTelemetry;
        boolean atRoadEndForTelemetry;
        NavStage stageForTelemetry;
        NavRoute routeForTelemetry;
        int legIdxForTelemetry;
        boolean offRouteRerouteTelemetry = false;

        synchronized (this) {
            if (!active || previewOnly || paused || localSession == null) {
                navActiveForTelemetry = active && !previewOnly;
                navPausedForTelemetry = paused;
                atRoadEndForTelemetry = localSession != null && localSession.isAtRoadEnd();
                stageForTelemetry = currentStage();
                routeForTelemetry = activeRouteSnapshot();
                legIdxForTelemetry = currentLegIndex();
            } else {
                Long effRidingRouteId = serverRidingRouteId;
                Long effNextPlatformId = serverNextPlatformId;
                if (ridingMtrClient) {
                    if (liveRide.routeId() != 0L) {
                        effRidingRouteId = liveRide.routeId();
                    }
                    MtrStripMapModel.StripStop focusStop = liveRide.focusStop();
                    if (focusStop != null && focusStop.platformId() != 0L) {
                        effNextPlatformId = focusStop.platformId();
                    }
                }
                long liveMtrStationId = (!inVehicle && !ridingMtrClient)
                        ? MtrClientTelemetryBridge.findContainingStationId(px, py, pz)
                        : 0L;
                NavGuidanceSnapshot snap = localSession.update(
                        px, py, pz,
                        effectiveYaw,
                        Math.max(0.0, smoothedSpeedMps),
                        inVehicle,
                        effRidingRouteId,
                        effNextPlatformId,
                        serverNextDepartureSec,
                        liveMtrStationId != 0L ? liveMtrStationId : null,
                        now
                );
                this.localSnapshot = snap;

                // P1.2: Notify on missed-train roll-forward or no-remaining-service at locked station
                if (localSession.missedTrainCount() > lastNotifiedMissedCount) {
                    lastNotifiedMissedCount = localSession.missedTrainCount();
                    showMissedTrainNotice = true;
                }
                if (localSession.isLockedRouteNoRemainingService() && !lastNotifiedNoService) {
                    lastNotifiedNoService = true;
                    showNoServiceNotice = true;
                } else if (!localSession.isLockedRouteNoRemainingService()) {
                    lastNotifiedNoService = false;
                }

                // P1.2: Clear riding state cleanly when leaving transit legs (alighted to WALKING_FROM_EXIT)
                if (snap.stage() == NavStage.WALKING_FROM_EXIT || snap.stage() == NavStage.DRIVING_DIRECT
                        || snap.stage() == NavStage.WALKING_DIRECT) {
                    this.serverRidingRouteId = null;
                    this.serverNextPlatformId = null;
                    this.serverNextDepartureSec = null;
                    this.serverRemainingStops = -1;
                }

                // P1.2: Client-owned off-route rerouting (locked boarding station NEVER switches!)
                if (localTripAuthoritative && snap.shouldReroute() && (now - lastLocalRerouteMs) >= 5000L) {
                    lastLocalRerouteMs = now;
                    offRouteRerouteTelemetry = true;
                    LockedTransitLeg locked = localSession.lockedTransitLeg();
                    if (locked != null) {
                        if (localSession.currentLegIndex() < locked.legIndex() && snap.stage() != NavStage.ON_BOARD) {
                            boolean preferDrive = preferences.profile() == TravelProfile.DRIVE_PLUS_TRANSIT;
                            if (localSession.replanAccessLegToLockedStation(this.graph, px, py, pz, preferDrive)) {
                                this.candidates = localSession.candidates();
                                rebuildShareGeometry();
                                reroutedLockedStationName = locked.entryExit() != null
                                        ? locked.entryExit().displayLabelZh() : locked.boardStationName();
                            }
                        }
                    } else if (destXyz != null && destXyz.length >= 3) {
                        triggerLocalFullReplan = true;
                        replanDestSnap = destXyz.clone();
                        replanDestUnknownY = this.destUnknownY;
                        replanDestLabel = this.destNameZh;
                        replanPrefsSnap = effectivePreferencesForPlayer(mc, this.preferences);
                        replanSeq = startRequestSeq.incrementAndGet();
                    }
                }

                // P1-9: Show off-route feedback after 0.7s
                if (localSession.isOffRoutePending(now) && (now - lastOffRouteToastMs) >= OFF_ROUTE_TOAST_COOLDOWN_MS) {
                    lastOffRouteToastMs = now;
                    showOffRouteNotice = true;
                }

                if (snap.playTurnCue()) {
                    String sig = snap.action() + ":" + snap.primaryTextZh();
                    if (!sig.equals(lastTurnCueSignature) && now - lastTurnCueSoundMs > TURN_CUE_COOLDOWN_MS) {
                        lastTurnCueSignature = sig;
                        lastTurnCueSoundMs = now;
                        triggerTurnSound = true;
                    }
                }
                if (snap.arrivedNow()) {
                    triggerArrival = true;
                    sendServerStop = true;
                    arrivedName = snap.destNameZh().isEmpty() ? this.destNameZh : snap.destNameZh();
                    this.active = false;
                    this.paused = false;
                    this.localTripAuthoritative = false;
                    this.localSession = null;
                    this.candidates = List.of();
                    this.customStartXyz = null;
                    this.customStartUnknownY = false;
                    this.customStartLabel = "";
                    this.destUnknownY = false;
                    this.serverRidingRouteId = null;
                    this.serverNextPlatformId = null;
                    this.serverNextDepartureSec = null;
                    this.serverRemainingStops = -1;
                    this.lastNotifiedMissedCount = 0;
                    this.lastNotifiedNoService = false;
                    this.hotkeyGuard.arm(now, false, false, 0);
                    rebuildShareGeometry();
                }

                navActiveForTelemetry = this.active && !this.previewOnly;
                navPausedForTelemetry = this.paused;
                atRoadEndForTelemetry = this.localSession != null && this.localSession.isAtRoadEnd();
                stageForTelemetry = snap.stage();
                routeForTelemetry = activeRouteSnapshot();
                legIdxForTelemetry = currentLegIndex();
            }
        }

        // Layer 3 silent continuous ML telemetry (runs during both active nav and free roam!)
        if (offRouteRerouteTelemetry) {
            telemetryCollector.onOffRouteReroute(this.graph, px, py, pz, player.hasVehicle(), now);
        }
        if (triggerArrival) {
            telemetryCollector.onTripArrived(now);
            telemetryCollector.flushNow(this.judgeClient, currentGraphHash(), now);
        } else {
            telemetryCollector.tick(
                    this.graph, px, py, pz, Math.max(0.0, smoothedSpeedMps),
                    player.hasVehicle(), ridingMtrClient, liveRideRouteId, liveRideStationId,
                    navActiveForTelemetry, navPausedForTelemetry, atRoadEndForTelemetry,
                    stageForTelemetry, routeForTelemetry, legIdxForTelemetry, now
            );
            telemetryCollector.flushIfDue(this.judgeClient, currentGraphHash(), now);
        }

        if (!navActiveForTelemetry && !triggerArrival) {
            return;
        }

        if (sendServerStop && ClientPlayNetworking.canSend(NavNetworking.C2S_NAV_COMMAND)) {
            JsonObject cmd = new JsonObject();
            cmd.addProperty("op", "stop");
            ClientPlayNetworking.send(NavNetworking.C2S_NAV_COMMAND, NavNetworking.encodeCommand(cmd));
        }

        if (triggerArrival) {
            triggerArrivalBanner(mc, arrivedName);
        } else {
            if (showNoServiceNotice) {
                showToast(Text.translatable("hud.frankrail_nav.no_remaining_service").getString(), 0xFFEF4444);
            } else if (showMissedTrainNotice) {
                showToast(Text.translatable("hud.frankrail_nav.missed_train").getString(), 0xFFF59E0B);
                playUiCue(mc, 1.0f, 0.4f);
            } else if (reroutedLockedStationName != null && !reroutedLockedStationName.isBlank()) {
                String stFmt = formatPlaceForDisplay(reroutedLockedStationName);
                showToast(Text.translatable("hud.frankrail_nav.locked_station_reroute", stFmt).getString(), 0xFF38BDF8);
                playUiCue(mc, 1.05f, 0.35f);
            } else if (triggerLocalFullReplan && replanDestSnap != null) {
                NavTarget replanTarget = this.destTarget != null
                        ? this.destTarget
                        : NavTarget.ofPoint(replanDestSnap[0], replanDestSnap[1], replanDestSnap[2],
                                replanDestUnknownY, this.destIsStationExit, replanDestLabel);
                planAndStartLocallyAsync(replanTarget, 0, replanPrefsSnap, replanSeq, true);
            } else if (showOffRouteNotice) {
                showToast(Text.translatable("hud.frankrail_nav.off_route").getString(), 0xFFF59E0B);
            }
            if (triggerTurnSound) {
                playUiCue(mc, 1.18f, 0.38f);
            }
        }
    }

    /**
     * P1-9: Handles intercepted server Chinese re-plan failure chat messages with one localized toast.
     */
    public void onServerReplanFailureChat(String rawServerChat) {
        long now = System.currentTimeMillis();
        String localized = NavTextFormatter.localizeFailureReason(rawServerChat, NavDrawUtil.isChineseLocale());
        synchronized (this) {
            if (localized.equals(lastReplanFailMsg) && (now - lastReplanFailToastMs) < REPLAN_FAIL_TOAST_COOLDOWN_MS) {
                return;
            }
            lastReplanFailMsg = localized;
            lastReplanFailToastMs = now;
        }
        showToast(localized, 0xFFF59E0B);
    }

    public void onDisconnect() {
        telemetryCollector.onDisconnect(this.judgeClient, currentGraphHash(), System.currentTimeMillis());
        syncManager.onDisconnect();
        MtrClientTelemetryBridge.reset();
        PlatformBeaconRenderer.reset();
        StripMapHud.release();
        PlatformSignHud.releaseUnused(false, false, false);
        synchronized (this) {
            this.ticksSinceMlSync = 0;
            this.active = false;
            this.paused = false;
            this.previewOnly = false;
            this.localTripAuthoritative = false;
            this.candidates = List.of();
            this.activeRouteIndex = 0;
            this.localSession = null;
            this.localSnapshot = NavGuidanceSnapshot.inactive();
            this.destNameZh = "";
            this.destXyz = null;
            this.destUnknownY = false;
            this.customStartXyz = null;
            this.customStartUnknownY = false;
            this.customStartLabel = "";
            this.viaPoints.clear();
            this.lastNotifiedMissedCount = 0;
            this.lastNotifiedNoService = false;
            this.serverWaypoints = List.of();
            this.serverRidingRouteId = null;
            this.serverNextPlatformId = null;
            this.serverNextDepartureSec = null;
            this.serverRemainingStops = -1;
            this.hasLastTickPos = false;
            this.hasTravelHeading = false;
            this.helloSentThisConnection = false;
            this.prefsSyncedToServer = false;
            this.awaitingClientStartResponseUntilMs = 0L;
            this.lastServerStateMs = 0L;
            this.keyHintVisibleUntilMs = 0L;
            this.hotkeyGuard.clear();
            this.roadLabelHysteresis.reset();
            rebuildShareGeometry();
        }
    }

    // ---- User Actions (Keybinds, NavMainScreen, VoxelMap Popup) ----

    public void sendClientHello() {
        if (!ClientPlayNetworking.canSend(NavNetworking.C2S_NAV_COMMAND)) {
            return;
        }
        NavPreferences prefsSnap;
        HudStyle styleSnap;
        synchronized (this) {
            prefsSnap = this.preferences;
            styleSnap = this.hudStyle;
        }
        JsonObject cmd = NavClientProtocolHelper.buildHelloCommand(
                syncManager.getLoadedGraphHash(), styleSnap, prefsSnap);
        ClientPlayNetworking.send(NavNetworking.C2S_NAV_COMMAND, NavNetworking.encodeCommand(cmd));
        this.helloSentThisConnection = true;
        this.prefsSyncedToServer = true;
        this.ticksSinceMlSync = 0;
        syncMlWeightsAsync();
    }

    public void onSyncHelloReceived(NavNetworking.SyncHello hello) {
        syncManager.onSyncHello(hello);
        if (!helloSentThisConnection) {
            sendClientHello();
        } else if (!this.active) {
            sendPrefsUpdateToServer();
        }
    }

    public void ensurePrefsSyncedToServer() {
        if (!ClientPlayNetworking.canSend(NavNetworking.C2S_NAV_COMMAND)) {
            return;
        }
        if (!helloSentThisConnection) {
            sendClientHello();
        } else {
            sendPrefsUpdateToServer();
        }
    }

    public void applyChatPrefCommand(String rawCommand) {
        boolean changed;
        synchronized (this) {
            NavClientProtocolHelper.ChatPrefUpdate upd = NavClientProtocolHelper.applyChatCommandToPreferences(
                    rawCommand, this.preferences, this.directSubProfile, this.hudStyle);
            changed = upd.changed();
            if (changed) {
                this.preferences = upd.preferences();
                this.directSubProfile = upd.directSubProfile();
                this.hudStyle = upd.hudStyle();
                if (this.localSession != null) {
                    this.localSession.setHudStyle(this.hudStyle);
                }
                persistPrefs();
            }
        }
        if (changed) {
            this.prefsSyncedToServer = true;
        }
    }

    public void startNavigation(double destX, double destY, double destZ, String destLabel,
                                List<NavRoute> plannedRoutes, int chosenIndex) {
        startNavigation(destX, destY, destZ, destLabel, plannedRoutes, chosenIndex, false);
    }

    /**
     * P1.2 client-owned trip start with P0.2 {@code goalUnknownY} and P0.3 wheel capability detection.
     * When the local {@link NavGraph} is loaded, the client owns the trip authoritatively against the
     * running {@code 20261229-3} server (stopping any legacy server trip instead of sending {@code start}
     * so old server code never overwrites P0.2/P1.2/P1.3 routes or unlocks the boarding station).
     */
    public void startNavigation(double destX, double destY, double destZ, String destLabel,
                                List<NavRoute> plannedRoutes, int chosenIndex, boolean goalUnknownY) {
        startNavigation(destX, destY, destZ, destLabel, plannedRoutes, chosenIndex, goalUnknownY, false);
    }

    public void startNavigation(double destX, double destY, double destZ, String destLabel,
                                List<NavRoute> plannedRoutes, int chosenIndex, boolean goalUnknownY,
                                boolean goalIsStationExit) {
        startNavigation(NavTarget.ofPoint(destX, destY, destZ, goalUnknownY, goalIsStationExit, destLabel),
                plannedRoutes, chosenIndex);
    }

    public void startNavigation(NavTarget rawTarget, List<NavRoute> plannedRoutes, int chosenIndex) {
        MinecraftClient mc = MinecraftClient.getInstance();
        NavTarget target = rawTarget == null
                ? NavTarget.ofPoint(0, 64, 0, false, false, "目的地") : rawTarget;
        double destX = target.x();
        double destY = target.y();
        double destZ = target.z();
        boolean goalUnknownY = target.unknownY();
        boolean goalIsStationExit = target.isStationExit() || target.kind() == NavTarget.Kind.STATION;
        String safeLabel = (target.labelZh() == null || target.labelZh().isBlank())
                ? String.format(Locale.ROOT, "(%.0f, %.0f)", destX, destZ)
                : target.labelZh().trim();

        favoritesStore.recordRecent(new NavFavoritesStore.SavedPlace(
                "dest:" + Math.round(destX) + "," + Math.round(destZ),
                safeLabel,
                String.format(Locale.ROOT, "X %.0f, Z %.0f", destX, destZ),
                destX, destY, destZ, target.stationId(), target.exitCode(), System.currentTimeMillis()
        ));

        int clampedIdx = plannedRoutes == null || plannedRoutes.isEmpty()
                ? Math.max(0, chosenIndex)
                : Math.max(0, Math.min(chosenIndex, plannedRoutes.size() - 1));

        NavGraph loadedGraph = this.graph;
        boolean clientOwned = (loadedGraph != null);

        NavPreferences prefsSnap;
        HudStyle styleSnap;
        double[] startSnap;
        List<NavClientProtocolHelper.ViaCoord> viaSnap;
        long reqSeq = startRequestSeq.incrementAndGet();
        long now = System.currentTimeMillis();
        synchronized (this) {
            prefsSnap = effectivePreferencesForPlayer(mc, this.preferences);
            styleSnap = this.hudStyle;
            startSnap = this.customStartXyz == null ? null : this.customStartXyz.clone();
            if (this.viaPoints.isEmpty()) {
                viaSnap = List.of();
            } else {
                List<NavClientProtocolHelper.ViaCoord> tmp = new ArrayList<>(this.viaPoints.size());
                for (ViaPoint v : this.viaPoints) {
                    tmp.add(new NavClientProtocolHelper.ViaCoord(v.x(), v.y(), v.z(), v.label()));
                }
                viaSnap = tmp;
            }
            this.localTripAuthoritative = clientOwned;
            this.destUnknownY = goalUnknownY;
            this.destIsStationExit = goalIsStationExit;
            this.destTarget = target;
            this.lastLocalRerouteMs = 0L;
            this.lastNotifiedMissedCount = 0;
            this.lastNotifiedNoService = false;
            this.awaitingClientStartResponseUntilMs = clientOwned ? 0L : (now + 4000L);
            this.keyHintVisibleUntilMs = now + KEY_HINT_DURATION_MS;
            this.hotkeyGuard.clear();
            this.lastReplanFailMsg = "";
        }

        if (ClientPlayNetworking.canSend(NavNetworking.C2S_NAV_COMMAND)) {
            if (clientOwned) {
                // P1.2: Stop any legacy server session so the running server does not push stale routes
                // or spawn conflicting 3D entities over our client-owned trip.
                JsonObject stopCmd = new JsonObject();
                stopCmd.addProperty("op", "stop");
                ClientPlayNetworking.send(NavNetworking.C2S_NAV_COMMAND, NavNetworking.encodeCommand(stopCmd));
            } else {
                List<JsonObject> cmds = NavClientProtocolHelper.buildStartCommands(
                        destX, destY, destZ, safeLabel, clampedIdx, styleSnap, prefsSnap, startSnap, viaSnap);
                for (JsonObject cmd : cmds) {
                    ClientPlayNetworking.send(NavNetworking.C2S_NAV_COMMAND, NavNetworking.encodeCommand(cmd));
                }
            }
            this.prefsSyncedToServer = true;
        }

        if (plannedRoutes != null && !plannedRoutes.isEmpty()) {
            applyLocalSession(plannedRoutes, clampedIdx, safeLabel, new double[]{destX, destY, destZ}, false);
            playUiCue(mc, 1.25f, 0.45f);
            showToast(Text.translatable("message.frankrail_nav.nav_started", safeLabel).getString(), 0xFF10B981);
        } else {
            planAndStartLocallyAsync(target, clampedIdx, prefsSnap, reqSeq, false);
        }
    }

    /**
     * P0.3: Inspects the current Automobility vehicle (if any) to honor its wheel capability;
     * defaults to step-free ({@code allowOffroadWheels = base.allowOffroadWheels()}) when unknown.
     */
    public static NavPreferences effectivePreferencesForPlayer(MinecraftClient mc, NavPreferences base) {
        NavPreferences safe = base == null ? NavPreferences.defaults() : base;
        if (mc == null || mc.player == null || !mc.player.hasVehicle()) {
            return safe;
        }
        Boolean detectedOffroad = detectAutomobilityOffroadWheels(mc.player.getVehicle());
        if (detectedOffroad != null && detectedOffroad != safe.allowOffroadWheels()) {
            return safe.withAllowOffroadWheels(detectedOffroad);
        }
        return safe;
    }

    private static Boolean detectAutomobilityOffroadWheels(Entity vehicle) {
        if (vehicle == null) return null;
        String cls = vehicle.getClass().getName().toLowerCase(Locale.ROOT);
        if (!cls.contains("automobility") && !cls.contains("automobile")) {
            return null;
        }
        try {
            NbtCompound nbt = new NbtCompound();
            vehicle.writeNbt(nbt);
            String wheelId = "";
            if (nbt.contains("wheels")) {
                wheelId = nbt.getString("wheels");
            } else if (nbt.contains("Wheels")) {
                wheelId = nbt.getString("Wheels");
            }
            if (wheelId == null || wheelId.isBlank()) {
                return null;
            }
            String lower = wheelId.toLowerCase(Locale.ROOT);
            if (lower.contains("off_road") || lower.contains("offroad")
                    || lower.contains("tractor") || lower.contains("monster") || lower.contains("carriage")) {
                return Boolean.TRUE;
            }
            if (lower.contains("standard") || lower.contains("street") || lower.contains("steel") || lower.contains("convertible")) {
                return Boolean.FALSE;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private void planAndStartLocallyAsync(NavTarget target, int chosenIndex, NavPreferences prefsCopy,
                                          long reqSeq, boolean isReroute) {
        NavGraph g = this.graph;
        MinecraftClient mc = MinecraftClient.getInstance();
        if (g == null || mc == null || mc.player == null || target == null) {
            return;
        }
        double dx = target.x(), dy = target.y(), dz = target.z();
        String destLabel = target.labelZh();
        double sx, sy, sz;
        boolean startUnknownY;
        synchronized (this) {
            if (!isReroute && customStartXyz != null && customStartXyz.length >= 3) {
                sx = customStartXyz[0];
                sy = customStartXyz[1];
                sz = customStartXyz[2];
                startUnknownY = this.customStartUnknownY;
            } else {
                sx = mc.player.getX();
                sy = mc.player.getY();
                sz = mc.player.getZ();
                startUnknownY = false;
            }
        }
        localPlanExecutor.execute(() -> {
            try {
                NavPlanResult res = NavRouter.plan(g, sx, sy, sz, startUnknownY, target, prefsCopy);
                mc.execute(() -> {
                    if (startRequestSeq.get() != reqSeq) {
                        return;
                    }
                    if (res != null && res.ok() && !res.routes().isEmpty()) {
                        int idx = Math.max(0, Math.min(chosenIndex, res.routes().size() - 1));
                        List<NavRoute> plannedSnap = List.copyOf(res.routes());
                        applyLocalSession(plannedSnap, idx, destLabel, new double[]{dx, dy, dz}, false);
                        if (isReroute) {
                            showToast(Text.translatable("hud.frankrail_nav.rerouting").getString(), 0xFF38BDF8);
                            playUiCue(mc, 1.05f, 0.35f);
                        } else {
                            playUiCue(mc, 1.25f, 0.45f);
                            showToast(Text.translatable("message.frankrail_nav.nav_started", destLabel).getString(), 0xFF10B981);
                        }

                        // Fire non-blocking Layer 2 AI Route Judge in background for current generation
                        long genId = nextPlanGenerationId();
                        evaluateRoutesAsync(
                                genId, prefsCopy, sx, sy, sz, startUnknownY, dx, dy, dz, destLabel, plannedSnap,
                                verdict -> applyJudgeVerdictToActiveTrip(reqSeq, plannedSnap, verdict, destLabel, new double[]{dx, dy, dz})
                        );
                    } else if (!isReroute) {
                        String raw = res != null ? res.failureReasonZh() : "";
                        String msg = NavTextFormatter.localizeFailureReason(raw, NavDrawUtil.isChineseLocale());
                        synchronized (ClientNavState.this) {
                            this.localTripAuthoritative = false;
                        }
                        showToast(msg, 0xFFF59E0B);
                    }
                });
            } catch (Exception e) {
                LOGGER.debug("Local route plan failed: {}", e.getMessage());
            }
        });
    }

    public void togglePause() {
        MinecraftClient mc = MinecraftClient.getInstance();
        boolean nowPaused;
        long now = System.currentTimeMillis();
        synchronized (this) {
            if (!active || previewOnly) {
                showToast(Text.translatable("hud.frankrail_nav.no_active_route").getString(), 0xFF64748B);
                return;
            }
            paused = !paused;
            nowPaused = paused;
            if (localSession != null) {
                localSession.setPaused(paused);
            }
            if (!nowPaused) {
                keyHintVisibleUntilMs = now + KEY_HINT_DURATION_MS;
            }
            hotkeyGuard.arm(now, true, nowPaused, activeRouteIndex);
        }
        // P1-7: Send explicit pause/resume instead of toggle_pause
        if (ClientPlayNetworking.canSend(NavNetworking.C2S_NAV_COMMAND)) {
            JsonObject cmd = new JsonObject();
            cmd.addProperty("op", nowPaused ? "pause" : "resume");
            ClientPlayNetworking.send(NavNetworking.C2S_NAV_COMMAND, NavNetworking.encodeCommand(cmd));
        }
        playUiCue(mc, nowPaused ? 0.85f : 1.15f, 0.4f);
        showToast(Text.translatable(nowPaused
                ? "message.frankrail_nav.nav_paused"
                : "message.frankrail_nav.nav_resumed").getString(), nowPaused ? 0xFF94A3B8 : 0xFF10B981);
    }

    public void cycleAlternateRoute() {
        MinecraftClient mc = MinecraftClient.getInstance();
        int nextIdx;
        NavRoute chosen;
        long now = System.currentTimeMillis();
        synchronized (this) {
            if (!active || previewOnly || candidates.isEmpty()) {
                showToast(Text.translatable("hud.frankrail_nav.no_active_route").getString(), 0xFF64748B);
                return;
            }
            if (candidates.size() <= 1) {
                showToast(Text.translatable("hud.frankrail_nav.single_route_only").getString(), 0xFF64748B);
                return;
            }
            nextIdx = (activeRouteIndex + 1) % candidates.size();
            activeRouteIndex = nextIdx;
            if (localSession != null) {
                localSession.selectRoute(nextIdx);
            }
            chosen = candidates.get(nextIdx);
            keyHintVisibleUntilMs = now + KEY_HINT_DURATION_MS;
            hotkeyGuard.arm(now, true, paused, nextIdx);
            rebuildShareGeometry();
        }
        if (ClientPlayNetworking.canSend(NavNetworking.C2S_NAV_COMMAND)) {
            JsonObject cmd = new JsonObject();
            cmd.addProperty("op", "switch_route");
            cmd.addProperty("index", nextIdx);
            ClientPlayNetworking.send(NavNetworking.C2S_NAV_COMMAND, NavNetworking.encodeCommand(cmd));
        }
        playUiCue(mc, 1.2f, 0.45f);
        String label = formatRouteLabel(chosen, nextIdx);
        showToast(Text.translatable("hud.frankrail_nav.switched_route",
                label, NavDrawUtil.formatDuration(chosen.totalDurationSec())).getString(), 0xFF38BDF8);
    }

    public void selectRouteIndex(int index) {
        MinecraftClient mc = MinecraftClient.getInstance();
        NavRoute chosen;
        long now = System.currentTimeMillis();
        synchronized (this) {
            if (!active || candidates.isEmpty()) return;
            int clamped = Math.max(0, Math.min(index, candidates.size() - 1));
            activeRouteIndex = clamped;
            if (localSession != null && clamped != localSession.activeIndex()) {
                localSession.selectRoute(clamped);
            }
            chosen = candidates.get(clamped);
            keyHintVisibleUntilMs = now + KEY_HINT_DURATION_MS;
            hotkeyGuard.arm(now, true, paused, clamped);
            rebuildShareGeometry();
        }
        if (ClientPlayNetworking.canSend(NavNetworking.C2S_NAV_COMMAND)) {
            JsonObject cmd = new JsonObject();
            cmd.addProperty("op", "switch_route");
            cmd.addProperty("index", activeRouteIndex);
            ClientPlayNetworking.send(NavNetworking.C2S_NAV_COMMAND, NavNetworking.encodeCommand(cmd));
        }
        playUiCue(mc, 1.2f, 0.45f);
        String label = formatRouteLabel(chosen, activeRouteIndex);
        showToast(Text.translatable("hud.frankrail_nav.switched_route",
                label, NavDrawUtil.formatDuration(chosen.totalDurationSec())).getString(), 0xFF38BDF8);
    }

    public void stopNavigation() {
        MinecraftClient mc = MinecraftClient.getInstance();
        boolean wasActive;
        NavStage stageSnap;
        NavRoute routeSnap;
        int legIdxSnap;
        long now = System.currentTimeMillis();
        synchronized (this) {
            wasActive = active && !previewOnly;
            stageSnap = currentStage();
            routeSnap = activeRouteSnapshot();
            legIdxSnap = currentLegIndex();
            active = false;
            paused = false;
            previewOnly = false;
            localTripAuthoritative = false;
            candidates = List.of();
            activeRouteIndex = 0;
            localSession = null;
            localSnapshot = NavGuidanceSnapshot.inactive();
            destNameZh = "";
            destXyz = null;
            destUnknownY = false;
            // P2: Clear "Set as Start" on stop
            customStartXyz = null;
            customStartUnknownY = false;
            customStartLabel = "";
            lastNotifiedMissedCount = 0;
            lastNotifiedNoService = false;
            serverWaypoints = List.of();
            serverRidingRouteId = null;
            serverNextPlatformId = null;
            serverNextDepartureSec = null;
            serverRemainingStops = -1;
            keyHintVisibleUntilMs = 0L;
            hotkeyGuard.arm(now, false, false, 0);
            roadLabelHysteresis.reset();
            rebuildShareGeometry();
        }
        if (wasActive) {
            telemetryCollector.onTripAbandoned(now, stageSnap, routeSnap, legIdxSnap);
            telemetryCollector.flushNow(this.judgeClient, currentGraphHash(), now);
        }
        if (ClientPlayNetworking.canSend(NavNetworking.C2S_NAV_COMMAND)) {
            JsonObject cmd = new JsonObject();
            cmd.addProperty("op", "stop");
            ClientPlayNetworking.send(NavNetworking.C2S_NAV_COMMAND, NavNetworking.encodeCommand(cmd));
        }
        if (wasActive) {
            playUiCue(mc, 0.78f, 0.4f);
            showToast(Text.translatable("message.frankrail_nav.nav_stopped").getString(), 0xFF94A3B8);
        }
    }

    private void sendPrefsUpdateToServer() {
        if (!ClientPlayNetworking.canSend(NavNetworking.C2S_NAV_COMMAND)) {
            return;
        }
        NavPreferences prefsSnap;
        HudStyle styleSnap;
        synchronized (this) {
            prefsSnap = this.preferences;
            styleSnap = this.hudStyle;
        }
        JsonObject cmd = NavClientProtocolHelper.buildUpdatePrefsCommand(styleSnap, prefsSnap);
        ClientPlayNetworking.send(NavNetworking.C2S_NAV_COMMAND, NavNetworking.encodeCommand(cmd));
        this.prefsSyncedToServer = true;
    }

    // ---- Server Packet Ingestion (S2C_NAV_STATE & S2C_NAV_DELTA) ----

    public void onServerNavState(JsonObject json) {
        if (json == null) return;
        MinecraftClient mc = MinecraftClient.getInstance();

        NavStateCodec.DecodedNavState decoded = NavStateCodec.decodeState(json);
        NavGuidanceSnapshot snap = decoded.snapshot();
        boolean srvActive = decoded.active();
        boolean srvPaused = decoded.paused();
        boolean srvPreview = decoded.previewOnly();
        boolean arrivedNow = snap.arrivedNow();
        boolean playTurnCue = snap.playTurnCue();
        String dName = decoded.destNameZh();

        List<NavRoute> decodedRoutes = NavTurnSimplifier.simplifyRoutes(decoded.routes(), this.graph);
        int srvRouteIdx = decoded.activeRouteIndex();
        boolean resyncLocalPrefsToServer = false;
        boolean shouldPlayServerCue = false;

        synchronized (this) {
            long nowMs = System.currentTimeMillis();

            // P1-7 + P0-2 + P0-5 + P1-8 + P1.2 client-owned trip authority reconciliation
            NavPushReconciler.PushOutcome outcome = NavPushReconciler.reconcileServerPush(
                    this.localSession,
                    decodedRoutes,
                    srvActive && !arrivedNow,
                    srvPaused,
                    srvRouteIdx,
                    snap.stage(),
                    playTurnCue,
                    this.hudStyle,
                    json.has("hudStyle") ? decoded.hudStyle() : null,
                    this.hotkeyGuard,
                    nowMs,
                    this.localTripAuthoritative
            );
            if (outcome.ignoredByHotkeyGuard()) {
                return;
            }
            shouldPlayServerCue = outcome.shouldPlayServerTurnCue();

            boolean awaitingStart = nowMs < this.awaitingClientStartResponseUntilMs;
            this.lastServerStateMs = nowMs;
            this.active = srvActive;
            this.paused = srvPaused;
            this.previewOnly = srvPreview;
            this.destNameZh = dName;
            if (json.has("destX") && json.has("destZ")) {
                this.destXyz = new double[]{decoded.destX(), decoded.destY(), decoded.destZ()};
            }
            if (outcome.shouldAcceptHudStyle() && this.prefsSyncedToServer && !awaitingStart) {
                this.hudStyle = decoded.hudStyle();
                persistPrefs();
            }
            this.serverStage = snap.stage();
            this.serverAction = snap.action();
            this.serverPrimaryText = snap.primaryTextZh();
            this.serverSecondaryText = snap.secondaryTextZh();
            this.serverDistToNextTurnM = snap.distToNextTurnM();
            this.serverRemainingDistanceM = snap.remainingDistanceM();
            this.serverRemainingSec = snap.remainingSec();
            this.serverLineColorRgb = snap.lineColorRgb();
            this.serverPassedPointIndex = snap.passedPointIndex();

            // P0-5: Clear riding/platform/departure whenever stage is not WAITING_PLATFORM / ON_BOARD
            if (outcome.shouldClearTransitTelemetry()) {
                this.serverRidingRouteId = null;
                this.serverNextPlatformId = null;
                this.serverNextDepartureSec = null;
                this.serverRemainingStops = -1;
            }

            if (!decoded.waypoints().isEmpty()) {
                List<Object[]> wps = new ArrayList<>(decoded.waypoints().size());
                for (NavStateCodec.WaypointInfo wp : decoded.waypoints()) {
                    wps.add(new Object[]{wp.x(), wp.y(), wp.z(), wp.kindOrd(), wp.labelZh()});
                }
                this.serverWaypoints = Collections.unmodifiableList(wps);
            } else {
                this.serverWaypoints = List.of();
            }

            if (json.has("prefs") && decoded.prefs() != null) {
                boolean serverHasProfileEx = json.get("prefs").isJsonObject()
                        && NavStateCodec.hasExtendedProfile(json.getAsJsonObject("prefs"));
                if (NavClientProtocolHelper.shouldAcceptServerPrefs(
                        this.preferences, decoded.prefs(), srvActive,
                        this.prefsSyncedToServer, awaitingStart, serverHasProfileEx)) {
                    this.preferences = decoded.prefs();
                    if (decoded.prefs().profile() == TravelProfile.DRIVE_ONLY
                            || decoded.prefs().profile() == TravelProfile.WALK_ONLY) {
                        this.directSubProfile = decoded.prefs().profile();
                    }
                    persistPrefs();
                } else if (!decoded.prefs().equals(this.preferences) && !srvActive && !this.localTripAuthoritative) {
                    resyncLocalPrefsToServer = true;
                }
                if (srvActive && decoded.prefs().equals(this.preferences)) {
                    this.awaitingClientStartResponseUntilMs = 0L;
                }
            }

            if (!srvActive || arrivedNow) {
                this.active = false;
                this.paused = false;
                this.candidates = List.of();
                this.activeRouteIndex = 0;
                this.localSession = null;
                this.localSnapshot = NavGuidanceSnapshot.inactive();
                this.serverWaypoints = List.of();
                this.serverRidingRouteId = null;
                this.serverNextPlatformId = null;
                this.serverNextDepartureSec = null;
                this.serverRemainingStops = -1;
                if (arrivedNow) {
                    this.customStartXyz = null;
                    this.customStartLabel = "";
                }
            } else {
                if (!decodedRoutes.isEmpty()) {
                    int clamped = Math.max(0, Math.min(srvRouteIdx, decodedRoutes.size() - 1));
                    this.candidates = decodedRoutes;
                    this.activeRouteIndex = clamped;
                    if (this.localSession == null) {
                        this.localSession = createLocalSession(decodedRoutes, clamped, this.preferences, dName, this.hudStyle, this.graph);
                        this.localSession.setPaused(srvPaused);
                        this.keyHintVisibleUntilMs = Math.max(this.keyHintVisibleUntilMs, nowMs + KEY_HINT_DURATION_MS);
                    }
                    // Note: reconcileServerPush already updated replaceRoutes/selectRoute/setPaused if localSession existed!
                    if (!srvPaused && mc != null && mc.player != null) {
                        float yaw = effectiveHeadingYaw(mc.player, 1.0f);
                        long liveSt = !mc.player.hasVehicle()
                                ? MtrClientTelemetryBridge.findContainingStationId(mc.player.getX(), mc.player.getY(), mc.player.getZ())
                                : 0L;
                        this.localSnapshot = this.localSession.update(
                                mc.player.getX(), mc.player.getY(), mc.player.getZ(),
                                yaw, Math.max(0.0, smoothedSpeedMps),
                                mc.player.hasVehicle(), serverRidingRouteId,
                                serverNextPlatformId, serverNextDepartureSec,
                                liveSt != 0L ? liveSt : null, nowMs
                        );
                    }
                } else if (!this.candidates.isEmpty()) {
                    int clamped = Math.max(0, Math.min(srvRouteIdx, this.candidates.size() - 1));
                    this.activeRouteIndex = clamped;
                    // P0-2: reconcileServerPush already guarded selectRoute(clamped) with clamped != activeIndex!
                }
            }
            rebuildShareGeometry();
        }

        if (resyncLocalPrefsToServer) {
            sendPrefsUpdateToServer();
        }

        if (arrivedNow) {
            triggerArrivalBanner(mc, dName);
        } else if (shouldPlayServerCue) {
            long now = System.currentTimeMillis();
            if (now - lastTurnCueSoundMs > TURN_CUE_COOLDOWN_MS) {
                lastTurnCueSoundMs = now;
                playUiCue(mc, 1.18f, 0.38f);
            }
        }
    }

    public void onServerDelta(JsonObject json) {
        if (json == null) return;
        String kind = str(json, "kind");
        switch (kind) {
            case "sign_updated" -> {
                NavGraph g = this.graph;
                if (g != null && json.has("road_name")) {
                    double x = dbl(json, "x", 0.0);
                    double y = dbl(json, "y", 64.0);
                    double z = dbl(json, "z", 0.0);
                    String roadName = str(json, "road_name");
                    if (!roadName.isBlank()) {
                        localPlanExecutor.execute(() -> {
                            NavGraph updated = g.withDynamicRoadName(x, y, z, roadName);
                            if (updated != null) {
                                onGraphLoaded(updated);
                            }
                        });
                    }
                }
            }
            case "dirty_regions" -> {
                if (json.has("regions") && json.get("regions").isJsonArray()) {
                    syncManager.onDirtyRegions(json.getAsJsonArray("regions"));
                }
            }
            case "mtr_eta" -> {
                synchronized (this) {
                    if (json.has("riding_route_id") && !json.get("riding_route_id").isJsonNull()) {
                        long rid = json.get("riding_route_id").getAsLong();
                        this.serverRidingRouteId = rid > 0 ? rid : null;
                    }
                    if (json.has("next_platform_id") && !json.get("next_platform_id").isJsonNull()) {
                        long pid = json.get("next_platform_id").getAsLong();
                        this.serverNextPlatformId = pid > 0 ? pid : null;
                    }
                    if (json.has("next_departure_sec") && !json.get("next_departure_sec").isJsonNull()) {
                        this.serverNextDepartureSec = json.get("next_departure_sec").getAsInt();
                    }
                    if (json.has("remaining_stops") && !json.get("remaining_stops").isJsonNull()) {
                        this.serverRemainingStops = json.get("remaining_stops").getAsInt();
                    }
                }
            }
            case "rerouted" -> {
                showToast(Text.translatable("hud.frankrail_nav.rerouting").getString(), 0xFF38BDF8);
                playUiCue(MinecraftClient.getInstance(), 1.05f, 0.35f);
            }
            case "open_screen" -> {
                MinecraftClient mc = MinecraftClient.getInstance();
                if (mc != null) {
                    String prefillQuery = str(json, "query");
                    boolean hasDest = json.has("dest_x") && json.has("dest_z");
                    double dx = dbl(json, "dest_x", 0.0);
                    double dy = dbl(json, "dest_y", 64.0);
                    double dz = dbl(json, "dest_z", 0.0);
                    String dLabel = str(json, "dest_label");
                    mc.execute(() -> {
                        NavMainScreen screen = new NavMainScreen();
                        if (hasDest) {
                            screen.preselectDestination(dx, dy, dz, dLabel);
                        } else if (!prefillQuery.isBlank()) {
                            screen.prefillSearch(prefillQuery);
                        }
                        mc.setScreen(screen);
                    });
                }
            }
            case "set_map_label_mode" -> {
                String mode = str(json, "mode");
                setMapLabelMode(mode, true);
                playUiCue(MinecraftClient.getInstance(), 1.15f, 0.35f);
            }
            case "cache_cmd" -> {
                String action = str(json, "action").toLowerCase(Locale.ROOT);
                switch (action) {
                    case "status" -> showLocalCacheStatusChat();
                    case "prune" -> pruneLocalCacheNow(true);
                    case "clear" -> clearLocalCacheNow(true);
                    case "set_days" -> {
                        if (json.has("value") && json.get("value").isJsonPrimitive()) {
                            setCacheExpireDays(json.get("value").getAsInt(), true);
                        }
                    }
                    case "set_mb" -> {
                        if (json.has("value") && json.get("value").isJsonPrimitive()) {
                            setMaxTileCacheMb(json.get("value").getAsInt(), true);
                        }
                    }
                    default -> {
                    }
                }
            }
            default -> {
            }
        }
    }

    // ---- HUD ViewModel with Frame-Smooth Countdown Interpolation ----

    public synchronized HudViewModel buildHudViewModel(MinecraftClient mc, float tickDelta) {
        long now = System.currentTimeMillis();
        boolean showArrival = now < arrivalBannerEndMs && !arrivalDestName.isBlank();
        float arrivalProg = showArrival
                ? Math.max(0.0f, Math.min(1.0f, (float) (arrivalBannerEndMs - now) / ARRIVAL_BANNER_MS))
                : 0.0f;
        boolean hasToast = now < toastEndMs && !toastText.isBlank();

        boolean isNavActive = this.active && !this.previewOnly;
        if (!isNavActive) {
            return new HudViewModel(
                    false, false, hudStyle, NavStage.ARRIVED, TurnAction.STRAIGHT, TurnAction.STRAIGHT,
                    "", "", "", "", 0.0, 0.0, 0.0, 0.0, 0, 0, 0x10B981, "", "", "",
                    null, null, null, null, List.of(), 0, null,
                    false, false, false,
                    showArrival, arrivalDestName, arrivalProg,
                    hasToast, toastText, toastAccentColor,
                    null
            );
        }

        boolean useLocal = localSession != null && localSnapshot != null && localSnapshot.active();
        boolean serverAuthoritativeTransit = !localTripAuthoritative
                && (now - lastServerStateMs < 4000L)
                && (serverStage == NavStage.ENTERING_STATION
                || serverStage == NavStage.WAITING_PLATFORM
                || serverStage == NavStage.ON_BOARD);

        NavStage stage = serverAuthoritativeTransit ? serverStage : (useLocal ? localSnapshot.stage() : serverStage);
        TurnAction action = serverAuthoritativeTransit ? serverAction : (useLocal ? localSnapshot.action() : serverAction);
        String primary = serverAuthoritativeTransit && !serverPrimaryText.isBlank()
                ? serverPrimaryText : (useLocal && !localSnapshot.primaryTextZh().isBlank() ? localSnapshot.primaryTextZh() : serverPrimaryText);
        String secondary = serverAuthoritativeTransit && !serverSecondaryText.isBlank()
                ? serverSecondaryText : (useLocal && !localSnapshot.secondaryTextZh().isBlank() ? localSnapshot.secondaryTextZh() : serverSecondaryText);

        double distNext = useLocal ? localSnapshot.distToNextTurnM() : serverDistToNextTurnM;
        double remDist = useLocal ? localSnapshot.remainingDistanceM() : serverRemainingDistanceM;
        double remSec = useLocal ? localSnapshot.remainingSec() : serverRemainingSec;
        int lineColor = serverAuthoritativeTransit ? serverLineColorRgb
                : (useLocal ? localSnapshot.lineColorRgb() : serverLineColorRgb);

        if (!paused && mc != null && mc.player != null && smoothedSpeedMps > 0.4
                && stage != NavStage.WAITING_PLATFORM && stage != NavStage.ARRIVED) {
            double subTickAdvanceM = smoothedSpeedMps * (tickDelta / 20.0);
            distNext = Math.max(0.0, distNext - subTickAdvanceM);
            remDist = Math.max(0.0, remDist - subTickAdvanceM);
            remSec = Math.max(1.0, remSec - (tickDelta / 20.0));
        }

        boolean zh = NavDrawUtil.isChineseLocale();
        NavTextFormatter.BilingualLookup dict = this.bilingualLookup;
        NavRoute activeRoute = (!candidates.isEmpty() && activeRouteIndex < candidates.size())
                ? candidates.get(activeRouteIndex) : null;
        int sessionLegIdx = localSession != null ? localSession.currentLegIndex() : -1;
        TurnInstruction nextTurn = localSession != null ? localSession.nextTurn() : null;
        TurnInstruction turnAfterNext = localSession != null ? localSession.turnAfterNext() : null;

        // P0-5: Select active transit leg matching server text or session leg index; stop list = intermediate + alight
        NavLeg activeTransitLeg = NavTextFormatter.selectActiveTransitLeg(activeRoute, primary, secondary, sessionLegIdx);
        List<String> rawStops = NavTextFormatter.buildOnBoardStopList(activeTransitLeg);
        int defaultStops = serverRemainingStops > 0 ? serverRemainingStops : rawStops.size();
        int remStops = NavTextFormatter.parseRemainingStops(primary, secondary, Math.max(0, defaultStops));

        String localizedDest = dict.formatPlace(destNameZh, zh);
        String localizedPrimary = NavTextFormatter.localizePrimaryText(
                stage, action, primary, secondary, distNext, activeRoute, sessionLegIdx, destNameZh, remStops, dict, zh);
        String localizedSecondary = NavTextFormatter.localizeSecondaryText(
                stage, primary, secondary, activeRoute, sessionLegIdx, destNameZh, serverNextDepartureSec, dict, zh);
        String transitChip = extractTransitChip(activeTransitLeg, stage, dict, zh);
        String nextManeuver = NavTextFormatter.formatNextManeuverHint(
                activeRoute, stage, nextTurn, turnAfterNext, Math.max(0, sessionLegIdx), dict, zh);
        List<String> localizedStops = rawStops.isEmpty() ? List.of() : rawStops.stream()
                .map(s -> dict.formatPlace(s, zh)).toList();

        // P1-2: Show next maneuver arrow from ~600m instead of straight arrow
        TurnAction displayIconAction = action;
        if (action == TurnAction.STRAIGHT && nextTurn != null && nextTurn.action() != TurnAction.STRAIGHT
                && nextTurn.action() != TurnAction.ARRIVE && distNext <= 600.0) {
            displayIconAction = nextTurn.action();
        }

        // P1-2: Add "随后左转" / "then turn left" when following turn is < 80m after next turn
        String followingShortTurnHint = "";
        if (nextTurn != null && turnAfterNext != null
                && turnAfterNext.action() != TurnAction.STRAIGHT
                && turnAfterNext.action() != TurnAction.ARRIVE
                && stage != NavStage.ON_BOARD && stage != NavStage.WAITING_PLATFORM && stage != NavStage.ENTERING_STATION) {
            double gapM = turnAfterNext.distFromLegStartM() - nextTurn.distFromLegStartM();
            if (gapM > 0.5 && gapM < 80.0) {
                followingShortTurnHint = zh
                        ? ("随后" + turnAfterNext.action().labelZh())
                        : ("then " + turnAfterNext.action().labelEn().toLowerCase(Locale.ROOT));
            }
        }

        boolean showKeyHints = now < keyHintVisibleUntilMs;
        boolean atRoadEnd = localSession != null && localSession.isAtRoadEnd();
        boolean offRoutePending = localSession != null && localSession.isOffRoutePending(now);
        PlatformGuidanceInfo platGuidance = useLocal ? localSnapshot.platformGuidance() : null;

        return new HudViewModel(
                true, paused, hudStyle, stage, action, displayIconAction,
                localizedPrimary,
                localizedSecondary,
                primary,
                transitChip,
                distNext, remDist, remSec, smoothedSpeedMps,
                activeRouteIndex, Math.max(1, candidates.size()),
                lineColor, localizedDest, nextManeuver, followingShortTurnHint,
                activeRoute, activeTransitLeg, nextTurn, turnAfterNext,
                localizedStops, remStops, serverNextDepartureSec,
                showKeyHints, atRoadEnd, offRoutePending,
                showArrival, dict.formatPlace(arrivalDestName, zh), arrivalProg,
                hasToast, toastText, toastAccentColor,
                platGuidance
        );
    }

    /**
     * Builds live navigation overlay context for the HK MTR Dynamic Route Strip Map
     * (amber-gold alight / transfer target flag &amp; docked transfer banner).
     */
    public synchronized MtrStripMapModel.NavOverlayContext buildStripMapNavContext(
            MtrStripMapModel.LiveTransitRideState ride
    ) {
        if (ride == null || !ride.active() || !active || previewOnly || paused || candidates.isEmpty()) {
            return MtrStripMapModel.NavOverlayContext.NONE;
        }
        int idx = Math.max(0, Math.min(activeRouteIndex, candidates.size() - 1));
        NavRoute route = candidates.get(idx);
        if (route == null || route.legs().isEmpty()) {
            return MtrStripMapModel.NavOverlayContext.NONE;
        }
        int legIdx = localSession != null ? localSession.currentLegIndex() : 0;
        int matchIdx = -1;
        // Prefer a transit leg matching ride.routeId() at or after current leg
        for (int i = Math.max(0, legIdx); i < route.legs().size(); i++) {
            NavLeg l = route.legs().get(i);
            if (l.kind() == NavLeg.LegKind.TRANSIT && l.routeId() != 0L && l.routeId() == ride.routeId()) {
                matchIdx = i;
                break;
            }
        }
        if (matchIdx < 0 && legIdx >= 0 && legIdx < route.legs().size()
                && route.legs().get(legIdx).kind() == NavLeg.LegKind.TRANSIT) {
            matchIdx = legIdx;
        }
        if (matchIdx < 0) {
            return MtrStripMapModel.NavOverlayContext.NONE;
        }

        NavLeg tLeg = route.legs().get(matchIdx);
        NavLeg nextLeg = (matchIdx + 1 < route.legs().size()) ? route.legs().get(matchIdx + 1) : null;
        boolean isTransfer = (nextLeg != null && nextLeg.kind() == NavLeg.LegKind.TRANSIT);

        long alightPlatId = tLeg.alightPlatformId();
        long alightStId = tLeg.alightExit() != null ? tLeg.alightExit().stationId() : 0L;
        String alightStRaw = tLeg.alightExit() != null ? tLeg.alightExit().stationNameZh() : "";
        if (alightStRaw.isEmpty() && !tLeg.intermediateStops().isEmpty()) {
            alightStRaw = tLeg.intermediateStops().get(tLeg.intermediateStops().size() - 1);
        }
        String alightStFmt = alightStRaw.isEmpty() ? "" : bilingualLookup.formatPlace(alightStRaw, false);
        String alightExitCode = tLeg.alightExit() != null ? tLeg.alightExit().exitCode() : "";
        String alightExitRoad = tLeg.alightExit() != null ? tLeg.alightExit().roadHint() : "";

        String nextRouteName = "";
        String nextPlatName = "";
        String nextTerminus = "";
        int nextColorRgb = 0x00A878;
        if (isTransfer) {
            nextRouteName = bilingualLookup.formatTransitLine(nextLeg.titleZh(), nextLeg.transitMode(), false);
            nextPlatName = nextLeg.boardPlatformName();
            nextTerminus = nextLeg.terminusNameZh().isEmpty() ? "" : bilingualLookup.formatPlace(nextLeg.terminusNameZh(), false);
            nextColorRgb = nextLeg.colorRgb();
        }

        // Enrich transfer preview from PlatformGuidanceInfo if populated by NavSession
        PlatformGuidanceInfo pg = (localSnapshot != null && localSnapshot.active()) ? localSnapshot.platformGuidance() : null;
        if (pg != null && pg.hasNextTransferPreview()) {
            if (nextRouteName.isEmpty() && !pg.nextTransferRouteName().isEmpty()) {
                nextRouteName = bilingualLookup.formatTransitLine(pg.nextTransferRouteName(), null, false);
            }
            if (nextPlatName.isEmpty()) nextPlatName = pg.nextTransferPlatformName();
            if (nextTerminus.isEmpty() && !pg.nextTransferTerminus().isEmpty()) {
                nextTerminus = bilingualLookup.formatPlace(pg.nextTransferTerminus(), false);
            }
            isTransfer = true;
        }

        MtrStripMapModel.NavOverlayContext draft = new MtrStripMapModel.NavOverlayContext(
                true, tLeg.routeId(), alightPlatId, alightStId, alightStFmt,
                alightExitCode, alightExitRoad, isTransfer,
                nextRouteName, nextPlatName, nextTerminus, nextColorRgb, -1, Math.max(0, serverRemainingStops)
        );
        int targetStopIdx = MtrStripMapModel.findNavTargetStopIndex(ride, draft);
        int remStops = targetStopIdx >= 0
                ? Math.max(0, targetStopIdx - Math.max(0, ride.focusStopIndex()))
                : Math.max(1, serverRemainingStops > 0 ? serverRemainingStops : tLeg.stopCount());

        return new MtrStripMapModel.NavOverlayContext(
                true, tLeg.routeId(), alightPlatId, alightStId, alightStFmt,
                alightExitCode, alightExitRoad, isTransfer,
                nextRouteName, nextPlatName, nextTerminus, nextColorRgb, -1, remStops
        );
    }

    /**
     * Builds the screen-space projected 3D Platform Signpost target when inside a station,
     * transferring, or approaching a waiting platform.
     */
    public synchronized PlatformBeaconRenderer.BeaconTarget buildPlatformBeaconTarget(MinecraftClient mc) {
        if (!active || previewOnly || paused || mc == null || mc.player == null) {
            return PlatformBeaconRenderer.BeaconTarget.NONE;
        }
        PlatformGuidanceInfo pg = (localSnapshot != null && localSnapshot.active()) ? localSnapshot.platformGuidance() : null;
        if (pg != null && (pg.insideStation() || pg.isTransfer() || currentStage() == NavStage.WAITING_PLATFORM)) {
            double px = pg.platformX();
            double py = pg.platformY();
            double pz = pg.platformZ();
            String pName = pg.platformName();
            if ((!Double.isFinite(px) || !Double.isFinite(pz) || pName.isEmpty()) && pg.platformId() != 0L) {
                MtrClientTelemetryBridge.LivePlatformInfo live = MtrClientTelemetryBridge.lookupPlatform(pg.platformId());
                if (live != null) {
                    if (!Double.isFinite(px) || !Double.isFinite(pz)) {
                        px = live.x();
                        py = live.y();
                        pz = live.z();
                    }
                    if (pName.isEmpty()) {
                        pName = live.platformName();
                    }
                }
            }
            if (!Double.isFinite(px) || !Double.isFinite(py) || !Double.isFinite(pz)) {
                return PlatformBeaconRenderer.BeaconTarget.NONE;
            }
            double dx = px - mc.player.getX();
            double dy = py - mc.player.getY();
            double dz = pz - mc.player.getZ();
            double dist3d = Math.sqrt(dx * dx + dy * dy + dz * dz);
            String routeFmt = !pg.routeNameZh().isEmpty()
                    ? bilingualLookup.formatTransitLine(pg.routeNameZh(), null, false)
                    : pg.routeNumber();
            String termFmt = pg.terminusNameZh().isEmpty() ? "" : bilingualLookup.formatPlace(pg.terminusNameZh(), false);
            return new PlatformBeaconRenderer.BeaconTarget(
                    true, px, py, pz, pName, routeFmt, termFmt,
                    pg.lineColorRgb(), dy, dist3d, pg.nextTrainEtaSec(), pg.isTransfer()
            );
        }

        // Graceful fallback from active transit leg when waiting/entering near platform
        NavRoute route = activeRouteSnapshot();
        if (route == null || route.legs().isEmpty()) {
            return PlatformBeaconRenderer.BeaconTarget.NONE;
        }
        int legIdx = Math.max(0, Math.min(currentLegIndex(), route.legs().size() - 1));
        NavLeg leg = route.legs().get(legIdx);
        if (leg.kind() != NavLeg.LegKind.TRANSIT || !leg.hasBoardPlatformCoords()) {
            return PlatformBeaconRenderer.BeaconTarget.NONE;
        }
        double dx = leg.boardPlatformX() - mc.player.getX();
        double dy = leg.boardPlatformY() - mc.player.getY();
        double dz = leg.boardPlatformZ() - mc.player.getZ();
        double dist3d = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (dist3d > 75.0) {
            return PlatformBeaconRenderer.BeaconTarget.NONE;
        }
        String pName = leg.boardPlatformName();
        if (pName.isEmpty() && leg.boardPlatformId() != 0L) {
            MtrClientTelemetryBridge.LivePlatformInfo live = MtrClientTelemetryBridge.lookupPlatform(leg.boardPlatformId());
            if (live != null) pName = live.platformName();
        }
        String routeFmt = bilingualLookup.formatTransitLine(leg.titleZh(), leg.transitMode(), false);
        String termFmt = leg.terminusNameZh().isEmpty() ? "" : bilingualLookup.formatPlace(leg.terminusNameZh(), false);
        int eta = serverNextDepartureSec != null ? serverNextDepartureSec : -1;
        return new PlatformBeaconRenderer.BeaconTarget(
                true, leg.boardPlatformX(), leg.boardPlatformY(), leg.boardPlatformZ(),
                pName, routeFmt, termFmt, leg.colorRgb(), dy, dist3d, eta, false
        );
    }

    /**
     * P0-1: Removes wrong-way billboarded server chevrons ({@code ❯}, {@code ❯❯}) and mis-anchored
     * turn billboards via {@code mc.world.removeEntity(id, DISCARDED)}, while keeping and localizing
     * station &amp; destination beacons ({@code 由此进站}, {@code 候车站台}, {@code 下车出站}, {@code 目的地}, {@code ▼}).
     */
    public void localizeVirtual3dGuides(MinecraftClient mc) {
        if (mc == null || mc.world == null) {
            return;
        }
        boolean zh = NavDrawUtil.isChineseLocale();
        NavTextFormatter.BilingualLookup dict = this.bilingualLookup;
        int base = Packet3dGuideSender.VIRTUAL_ID_BASE;
        int count = Packet3dGuideSender.MAX_ENTITIES_PER_PLAYER;
        for (int i = 0; i < count; i++) {
            int entityId = base - i;
            Entity entity = mc.world.getEntityById(entityId);
            if (!(entity instanceof DisplayEntity.TextDisplayEntity td)) {
                continue;
            }
            Text currentText = null;
            DisplayEntity.TextDisplayEntity.Data data = td.getData();
            if (data != null && data.text() != null) {
                currentText = data.text();
            } else {
                NbtCompound probe = new NbtCompound();
                td.writeNbt(probe);
                if (probe.contains(DisplayEntity.TextDisplayEntity.TEXT_NBT_KEY)) {
                    currentText = Text.Serializer.fromJson(probe.getString(DisplayEntity.TextDisplayEntity.TEXT_NBT_KEY));
                }
            }
            if (currentText == null) {
                continue;
            }
            String rawStr = currentText.getString();
            if (rawStr == null || rawStr.isEmpty()) {
                continue;
            }
            // P0-1: Remove wrong-way chevrons & turn billboards completely; KEEP portal/dest beacons,
            // except suppress duplicate server platform beacons while client Opus 5.6 PlatformSignHud owns them!
            boolean clientOwnsPlatformBeacon = isActive() && !isPaused()
                    && (currentStage() == NavStage.ENTERING_STATION || currentStage() == NavStage.WAITING_PLATFORM)
                    && currentPlatformGuidance() != null
                    && (currentPlatformGuidance().insideStation()
                    || currentPlatformGuidance().isTransfer()
                    || currentStage() == NavStage.WAITING_PLATFORM);
            if (NavTextFormatter.shouldRemoveVirtual3dEntity(rawStr)
                    || (clientOwnsPlatformBeacon && (rawStr.startsWith("候车站台") || rawStr.startsWith("Platform ·") || rawStr.startsWith("▼")))) {
                mc.world.removeEntity(entityId, Entity.RemovalReason.DISCARDED);
                continue;
            }

            String localized = NavTextFormatter.localize3dWorldText(rawStr, dict, zh);
            if (!localized.equals(rawStr)) {
                Style style = currentText.getStyle();
                Text updated = Text.literal(localized).setStyle(style);
                NbtCompound nbt = new NbtCompound();
                td.writeNbt(nbt);
                nbt.putString(DisplayEntity.TextDisplayEntity.TEXT_NBT_KEY, Text.Serializer.toJson(updated));
                td.readNbt(nbt);
            }
        }
    }

    // ---- ObjectShare Interop Contract (CONTRACT.md §4 + P1-12) ----

    public Map<String, Object> buildObjectShareState() {
        Map<String, Object> map = new HashMap<>(20);
        boolean zh = NavDrawUtil.isChineseLocale();
        NavTextFormatter.BilingualLookup dict = this.bilingualLookup;
        synchronized (this) {
            boolean isNavActive = this.active && !this.candidates.isEmpty();
            map.put("active", isNavActive);
            map.put("paused", this.paused);
            map.put("destName", isNavActive ? dict.formatPlace(this.destNameZh, zh) : "");
            String summary = "";
            double totalDur = 0.0;
            double totalDist = 0.0;
            double remSec = 0.0;
            double remDist = 0.0;
            if (isNavActive && activeRouteIndex < candidates.size()) {
                NavRoute r = candidates.get(activeRouteIndex);
                totalDur = r.totalDurationSec();
                totalDist = r.totalDistanceM();
                boolean useLocal = localSession != null && localSnapshot != null && localSnapshot.active();
                remSec = useLocal ? localSnapshot.remainingSec() : (serverRemainingSec > 0 ? serverRemainingSec : totalDur);
                remDist = useLocal ? localSnapshot.remainingDistanceM() : (serverRemainingDistanceM > 0 ? serverRemainingDistanceM : totalDist);
                summary = NavTextFormatter.formatRouteSummaryWithTotals(r, remSec, remDist, dict, zh);
            }
            map.put("summaryText", summary);
            // P1-12: Publish live remaining ETA/distance alongside whole-trip totals for VoxelMap M-map banner
            map.put("remainingSec", remSec);
            map.put("remainingDistanceM", remDist);
            map.put("totalDurationSec", totalDur);
            map.put("totalDistanceM", totalDist);
            map.put("polyline", this.sharePolyline);
            map.put("altPolylines", this.shareAltPolylines);
            map.put("legPolylines", this.shareLegPolylines);
            map.put("transitBadges", this.shareTransitBadges);
            int passedIdx = (localSession != null && localSnapshot != null && localSnapshot.active())
                    ? localSnapshot.passedPointIndex() : this.serverPassedPointIndex;
            map.put("passedIndex", passedIdx);
            map.put("turnPoints", this.shareTurnPoints);
            map.put("exits", this.cachedShareExits);
            map.put("roads", this.cachedShareRoads);
            map.put("showExits", Boolean.FALSE);
            map.put("mapLabelMode", this.cacheConfig.mapLabelMode());
            map.put("waypoints", this.shareWaypoints);
        }
        return map;
    }

    public void handleVoxelMapAction(Map<String, Object> action) {
        if (action == null) return;
        String op = String.valueOf(action.getOrDefault("op", "")).trim();
        double x = toDouble(action.get("x"), 0.0);
        double y = toDouble(action.get("y"), 64.0);
        double z = toDouble(action.get("z"), 0.0);
        boolean yUnknown = toBoolean(action.get("y_unknown"), false);
        String label = action.get("label") == null ? "" : String.valueOf(action.get("label")).trim();
        if (label.isEmpty()) {
            label = String.format(Locale.ROOT, "(%.0f, %.0f)", x, z);
        }
        final String finalLabel = label;

        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc == null) return;

        mc.execute(() -> {
            switch (op) {
                case "navigate_to" -> startNavigation(x, y, z, finalLabel, null, 0, yUnknown);
                case "set_start" -> {
                    synchronized (this) {
                        this.customStartXyz = new double[]{x, y, z};
                        this.customStartUnknownY = yUnknown;
                        this.customStartLabel = finalLabel;
                        rebuildShareGeometry();
                    }
                    playUiCue(mc, 1.1f, 0.35f);
                    showToast(Text.translatable("message.frankrail_nav.origin_set", finalLabel).getString(), 0xFF38BDF8);
                }
                case "add_via" -> {
                    boolean shouldReplan;
                    double[] curDest;
                    boolean curDestUnknownY;
                    String curDestLabel;
                    synchronized (this) {
                        if (viaPoints.size() >= MAX_VIA_POINTS) {
                            viaPoints.remove(0);
                        }
                        viaPoints.add(new ViaPoint(x, y, z, finalLabel));
                        rebuildShareGeometry();
                        shouldReplan = active && destXyz != null;
                        curDest = destXyz == null ? null : destXyz.clone();
                        curDestUnknownY = this.destUnknownY;
                        curDestLabel = destNameZh;
                    }
                    playUiCue(mc, 1.12f, 0.35f);
                    showToast(Text.translatable("message.frankrail_nav.via_added", finalLabel).getString(), 0xFFA855F7);
                    if (shouldReplan && curDest != null) {
                        startNavigation(curDest[0], curDest[1], curDest[2], curDestLabel, null, 0, curDestUnknownY);
                    }
                }
                case "toggle_pause" -> togglePause();
                case "cycle_route" -> cycleAlternateRoute();
                case "stop" -> stopNavigation();
                case "clear" -> {
                    clearCustomStart();
                    clearViaPoints();
                    stopNavigation();
                }
                case "open_menu" -> {
                    NavMainScreen screen = new NavMainScreen();
                    if (action.containsKey("x") && action.containsKey("z")) {
                        screen.preselectDestination(x, y, z, finalLabel, yUnknown);
                    }
                    mc.setScreen(screen);
                }
                case "set_map_label_mode" -> {
                    Object rawMode = action.get("mode");
                    if (rawMode == null) rawMode = action.get("mapLabelMode");
                    if (rawMode == null) rawMode = action.get("value");
                    if (rawMode == null) rawMode = action.get("label");
                    String modeStr = rawMode == null ? ClientCacheConfig.MODE_ROADS : String.valueOf(rawMode);
                    setMapLabelMode(modeStr, false);
                }
                default -> {
                }
            }
        });
    }

    // ---- Internal Helpers ----

    private synchronized void applyLocalSession(List<NavRoute> routes, int idx, String destLabel,
                                                double[] destPos, boolean isPreview) {
        long now = System.currentTimeMillis();
        this.candidates = NavTurnSimplifier.simplifyRoutes(routes, this.graph);
        this.activeRouteIndex = Math.max(0, Math.min(idx, this.candidates.size() - 1));
        this.destNameZh = destLabel;
        this.destXyz = destPos == null ? null : destPos.clone();
        this.active = true;
        this.paused = false;
        this.previewOnly = isPreview;
        this.activeTripStartedMs = now;
        // P0-5: Clear stale transit riding state when starting a new session
        this.serverRidingRouteId = null;
        this.serverNextPlatformId = null;
        this.serverNextDepartureSec = null;
        this.serverRemainingStops = -1;
        this.localSession = createLocalSession(this.candidates, this.activeRouteIndex, this.preferences, destLabel, this.hudStyle, this.graph);
        this.localSession.setPaused(false);
        this.serverPassedPointIndex = 0;
        this.keyHintVisibleUntilMs = now + KEY_HINT_DURATION_MS;
        this.roadLabelHysteresis.reset();
        if (!isPreview && !this.candidates.isEmpty()) {
            telemetryCollector.onTripStarted(
                    this.candidates.get(this.activeRouteIndex),
                    this.activeRouteIndex,
                    this.candidates.size(),
                    this.preferences,
                    now
            );
        }
        rebuildShareGeometry();
    }

    private synchronized void applyJudgeVerdictToActiveTrip(
            long reqSeq,
            List<NavRoute> originalPlanned,
            RouteJudgeClient.JudgeVerdict verdict,
            String destLabel,
            double[] destPos
    ) {
        if (startRequestSeq.get() != reqSeq || !this.active || this.previewOnly || this.localSession == null) {
            return;
        }
        RouteJudgeClient.VerdictApplyResult applied =
                RouteJudgeClient.applyVerdictToRoutes(originalPlanned, verdict);
        if (!applied.filteredAny() && !applied.changed()) {
            return;
        }
        boolean activeWasRejected = verdict.rejectedReasons().containsKey(this.activeRouteIndex);
        long elapsedMs = System.currentTimeMillis() - this.activeTripStartedMs;
        double travelledM = this.localSession.lastTravelledM();
        // If active route was explicitly rejected right after start, seamlessly switch to approved option
        if (activeWasRejected && elapsedMs <= 16_000L && travelledM < 30.0) {
            this.candidates = NavTurnSimplifier.simplifyRoutes(applied.routes(), this.graph);
            this.activeRouteIndex = 0;
            this.localSession = createLocalSession(this.candidates, 0, this.preferences, destLabel, this.hudStyle, this.graph);
            this.localSession.setPaused(this.paused);
            rebuildShareGeometry();
        } else if (applied.filteredAny() && !activeWasRejected) {
            // Keep currently running route undisturbed, but quietly drop rejected alternates
            int mappedIdx = applied.originalIndices().indexOf(this.activeRouteIndex);
            if (mappedIdx >= 0) {
                this.candidates = NavTurnSimplifier.simplifyRoutes(applied.routes(), this.graph);
                this.activeRouteIndex = mappedIdx;
                rebuildShareGeometry();
            }
        }
    }

    private static NavSession createLocalSession(List<NavRoute> routes, int idx, NavPreferences prefs,
                                                 String destName, HudStyle style, NavGraph graph) {
        return new NavSession(routes, idx, prefs, style, destName, graph);
    }

    private void rebuildShareGeometry() {
        if (!active || candidates.isEmpty()) {
            this.sharePolyline = List.of();
            this.shareAltPolylines = List.of();
            this.shareTurnPoints = List.of();
            this.shareLegPolylines = List.of();
            this.shareTransitBadges = List.of();
            List<Object[]> wps = new ArrayList<>();
            if (customStartXyz != null && customStartXyz.length >= 3) {
                wps.add(new Object[]{customStartXyz[0], customStartXyz[1], customStartXyz[2], 0, customStartLabel});
            }
            for (ViaPoint v : viaPoints) {
                wps.add(new Object[]{v.x(), v.y(), v.z(), 1, v.label()});
            }
            this.shareWaypoints = Collections.unmodifiableList(wps);
            return;
        }

        int idx = Math.max(0, Math.min(activeRouteIndex, candidates.size() - 1));
        NavRoute primary = candidates.get(idx);
        boolean zh = NavDrawUtil.isChineseLocale();
        NavGraph g = this.graph;

        TransitGeometryResolver.ObjectShareTransitPayload transitPayload =
                TransitGeometryResolver.buildObjectSharePayload(g, primary, this.bilingualLookup, zh);
        this.sharePolyline = !transitPayload.fullPolyline().isEmpty()
                ? transitPayload.fullPolyline()
                : extractSharePolyline(primary);
        this.shareLegPolylines = transitPayload.legPolylines();
        this.shareTransitBadges = transitPayload.transitBadges();

        List<List<double[]>> alts = new ArrayList<>();
        for (int i = 0; i < candidates.size(); i++) {
            if (i == idx) continue;
            List<double[]> denseAlt = TransitGeometryResolver.buildDisplayMapPoints(g, candidates.get(i));
            alts.add(!denseAlt.isEmpty() ? denseAlt : extractSharePolyline(candidates.get(i)));
        }
        this.shareAltPolylines = Collections.unmodifiableList(alts);

        List<double[]> turns = new ArrayList<>();
        for (NavLeg leg : primary.legs()) {
            for (TurnInstruction ti : leg.instructions()) {
                if (ti.action() != TurnAction.STRAIGHT) {
                    turns.add(new double[]{
                            ti.x(), ti.y(), ti.z(),
                            ti.headingDeg(),
                            ti.action().ordinal()
                    });
                }
            }
        }
        this.shareTurnPoints = Collections.unmodifiableList(turns);

        if (!serverWaypoints.isEmpty()) {
            this.shareWaypoints = serverWaypoints;
        } else {
            List<Object[]> wps = new ArrayList<>();
            if (customStartXyz != null && customStartXyz.length >= 3) {
                wps.add(new Object[]{customStartXyz[0], customStartXyz[1], customStartXyz[2], 0, customStartLabel});
            } else if (!sharePolyline.isEmpty()) {
                double[] s = sharePolyline.get(0);
                wps.add(new Object[]{s[0], s[1], s[2], 0, ""});
            }
            for (ViaPoint v : viaPoints) {
                wps.add(new Object[]{v.x(), v.y(), v.z(), 1, v.label()});
            }
            if (destXyz != null && destXyz.length >= 3) {
                wps.add(new Object[]{destXyz[0], destXyz[1], destXyz[2], 2, destNameZh});
            } else if (!sharePolyline.isEmpty()) {
                double[] e = sharePolyline.get(sharePolyline.size() - 1);
                wps.add(new Object[]{e[0], e[1], e[2], 2, destNameZh});
            }
            this.shareWaypoints = Collections.unmodifiableList(wps);
        }
    }

    private static List<double[]> extractSharePolyline(NavRoute route) {
        List<double[]> pts = route.smoothedMapPoints();
        if (pts != null && !pts.isEmpty()) {
            List<double[]> copy = new ArrayList<>(pts.size());
            for (double[] p : pts) {
                if (p != null && p.length >= 5) {
                    copy.add(new double[]{p[0], p[1], p[2], p[3], p[4]});
                } else if (p != null && p.length >= 3) {
                    copy.add(new double[]{p[0], p[1], p[2], 0.0, 0x10B981});
                }
            }
            return Collections.unmodifiableList(copy);
        }
        List<double[]> fallback = new ArrayList<>();
        for (NavLeg leg : route.legs()) {
            int modeOrd = leg.kind().ordinal();
            int rgb = leg.colorRgb() != 0 ? leg.colorRgb()
                    : (leg.kind() == NavLeg.LegKind.WALK ? 0x60A5FA : 0x10B981);
            for (double[] p : leg.polylineXyz()) {
                if (p != null && p.length >= 3) {
                    fallback.add(new double[]{p[0], p[1], p[2], modeOrd, rgb});
                }
            }
        }
        return Collections.unmodifiableList(fallback);
    }

    private void triggerArrivalBanner(MinecraftClient mc, String name) {
        synchronized (this) {
            this.arrivalDestName = (name == null || name.isBlank()) ? "目的地" : name;
            this.arrivalBannerEndMs = System.currentTimeMillis() + ARRIVAL_BANNER_MS;
        }
        if (mc != null) {
            mc.execute(() -> {
                if (mc.getSoundManager() != null) {
                    mc.getSoundManager().play(PositionedSoundInstance.master(
                            SoundEvents.ENTITY_EXPERIENCE_ORB_PICKUP, 1.15f, 0.55f));
                }
            });
        }
    }

    public void showToast(String text, int accentColor) {
        synchronized (this) {
            this.toastText = text == null ? "" : text;
            this.toastAccentColor = accentColor;
            this.toastEndMs = System.currentTimeMillis() + TOAST_DURATION_MS;
        }
    }

    public static void playUiCue(MinecraftClient mc, float pitch, float volume) {
        if (mc == null) return;
        mc.execute(() -> {
            if (mc.getSoundManager() != null) {
                mc.getSoundManager().play(PositionedSoundInstance.master(
                        SoundEvents.UI_BUTTON_CLICK.value(), pitch, volume));
            }
        });
    }

    private static String extractTransitChip(NavLeg activeTransitLeg, NavStage stage,
                                             NavTextFormatter.BilingualLookup dict, boolean zh) {
        if (activeTransitLeg == null) return "";
        if (stage == NavStage.DRIVING_DIRECT || stage == NavStage.WALKING_DIRECT || stage == NavStage.ARRIVED) {
            return "";
        }
        if (!activeTransitLeg.titleZh().isBlank()) {
            return dict.formatTransitLine(activeTransitLeg.titleZh(), activeTransitLeg.transitMode(), zh);
        }
        return "";
    }

    // ---- Primitive JSON Helpers ----

    private static String str(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
    }

    private static double dbl(JsonObject o, String k, double def) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsDouble() : def;
    }

    private static double toDouble(Object o, double def) {
        if (o instanceof Number n) return n.doubleValue();
        if (o instanceof String s) {
            try { return Double.parseDouble(s); } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    private static boolean toBoolean(Object o, boolean def) {
        if (o instanceof Boolean b) return b;
        if (o instanceof String s) {
            if ("true".equalsIgnoreCase(s.trim())) return true;
            if ("false".equalsIgnoreCase(s.trim())) return false;
        }
        return def;
    }
}
