package ai.frankrail.nav.server;

import ai.frankrail.nav.core.ExitRole;
import ai.frankrail.nav.core.HudStyle;
import ai.frankrail.nav.core.MlWeightsOverlay;
import ai.frankrail.nav.core.NavGraph;
import ai.frankrail.nav.core.NavGraphCodec;
import ai.frankrail.nav.core.NavGuidanceSnapshot;
import ai.frankrail.nav.core.NavLeg;
import ai.frankrail.nav.core.NavPlanResult;
import ai.frankrail.nav.core.NavPreferences;
import ai.frankrail.nav.core.NavRoute;
import ai.frankrail.nav.core.NavRouter;
import ai.frankrail.nav.core.NavSearch;
import ai.frankrail.nav.core.NavSession;
import ai.frankrail.nav.core.NavStage;
import ai.frankrail.nav.core.NavTarget;
import ai.frankrail.nav.core.SearchCandidate;
import ai.frankrail.nav.core.StationExit;
import ai.frankrail.nav.core.TransitRoute;
import ai.frankrail.nav.core.TravelProfile;
import ai.frankrail.nav.core.TurnAction;
import ai.frankrail.nav.core.TurnInstruction;
import ai.frankrail.nav.net.ClientCacheConfig;
import ai.frankrail.nav.net.DiskCachePruner;
import ai.frankrail.nav.net.NavNetworking;
import ai.frankrail.nav.net.NavStateCodec;
import ai.frankrail.nav.sign.DecodedSign;
import ai.frankrail.nav.sign.StationContextLookup;
import ai.frankrail.nav.sign.WorldSignReader;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.MutableText;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.math.BlockPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Coordinates server-side navigation sessions, async off-thread A* routing, 4-Hz live tracking,
 * MTR 4.0.5 riding status integration, per-player 3D DisplayEntity guidance, fallback BossBar/Chest UI,
 * and Shift+Right-Click 9-family sign quick navigation.
 */
public final class PlayerNavManager implements FallbackServerUi.MenuActions {

	private static final Logger LOGGER = LoggerFactory.getLogger("frankrail_nav");

	private static final int UPDATE_INTERVAL_TICKS = 5;       // 4 Hz
	private static final long REROUTE_COOLDOWN_MS = 5_000L;
	private static final long ARRIVAL_CLEAR_DELAY_MS = 3_200L;
	private static final long MTR_QUERY_INTERVAL_MS = 1_000L;
	private static final long TURN_CUE_COOLDOWN_MS = 4_000L;

	private final Path configDir;
	private final UnifiedSyncServer syncServer;
	private final LiveMtrBridge mtrBridge;
	private final Packet3dGuideSender guideSender;
	private final FallbackServerUi fallbackUi;
	private final Map<UUID, PlayerSessionState> states = new ConcurrentHashMap<>();

	private ExecutorService routingPool;
	private volatile NavGraph graph = emptyGraph();
	private int tickCounter = 0;

	private static final class PlayerSessionState {
		final AtomicLong planGeneration = new AtomicLong();
		NavPreferences prefs = NavPreferences.defaults();
		HudStyle hudStyle = HudStyle.STANDARD;
		NavSession session;
		List<NavRoute> candidates = List.of();
		int activeRouteIndex = 0;
		boolean previewOnly = false;
		String destLabelZh = "";
		double destX, destY, destZ;
		NavTarget destTarget = null;
		boolean hasDest = false;
		List<NavStateCodec.WaypointInfo> waypoints = List.of();
		double[] customStartXyz = null;

		// Motion & live MTR tracking
		double lastX, lastY, lastZ;
		long lastPosMs = 0L;
		double smoothedSpeedMps = 0.0;
		long lastRerouteMs = 0L;
		long lastMtrQueryMs = 0L;
		long lastTurnCueMs = 0L;
		long arrivalClearAtMs = 0L;
		LiveMtrBridge.RidingStatus lastRiding = LiveMtrBridge.RidingStatus.NONE;
		NavGuidanceSnapshot lastSnapshot = NavGuidanceSnapshot.inactive();
	}

	public PlayerNavManager(
			Path configDir,
			UnifiedSyncServer syncServer,
			LiveMtrBridge mtrBridge,
			Packet3dGuideSender guideSender,
			FallbackServerUi fallbackUi
	) {
		this.configDir = configDir;
		this.syncServer = syncServer;
		this.mtrBridge = mtrBridge;
		this.guideSender = guideSender;
		this.fallbackUi = fallbackUi;
	}

	public void start(MinecraftServer server) {
		AtomicInteger tid = new AtomicInteger(1);
		this.routingPool = Executors.newFixedThreadPool(2, r -> {
			Thread t = new Thread(r, "frankrail-nav-router-" + tid.getAndIncrement());
			t.setDaemon(true);
			return t;
		});
		reloadGraphAndLiveTransit(server);
	}

	public void stop() {
		if (routingPool != null) {
			routingPool.shutdownNow();
			routingPool = null;
		}
		states.clear();
	}

	@Override
	public NavGraph getGraph() {
		return graph;
	}

	/**
	 * Hot-reloads {@code config/frankrail_nav/nav_graph.bin.gz} (falling back to bundled default),
	 * refreshes {@link UnifiedSyncServer} blobs/manifest, and overlays live MTR 4.0.5 routes.
	 */
	public String reloadGraphAndLiveTransit(MinecraftServer server) {
		syncServer.loadConfig();
		syncServer.reloadAssets();
		syncServer.pruneSyncCache(syncServer.config().pruneOrphansOnStartup());
		NavGraph loaded = null;
		String source = "built-in";

		Path overridePath = configDir.resolve("nav_graph.bin.gz");
		if (Files.isRegularFile(overridePath)) {
			try (InputStream in = Files.newInputStream(overridePath)) {
				loaded = NavGraphCodec.loadFromGzip(in);
				source = "override";
			} catch (Exception e) {
				LOGGER.warn("Failed loading override nav_graph.bin.gz, falling back to bundled: {}", e.getMessage());
			}
		}
		if (loaded == null) {
			try {
				loaded = NavGraphCodec.loadBundledDefault();
			} catch (Exception e) {
				LOGGER.warn("Bundled nav_graph.bin.gz unavailable ({}); using empty graph.", e.getMessage());
				loaded = emptyGraph();
				source = "empty";
			}
		}

		// Merge live MTR 4.0.5 routes if available
		int liveRoutesCount = 0;
		if (server != null && mtrBridge.isAvailable()) {
			ServerWorld overworld = server.getOverworld();
			if (overworld != null) {
				List<TransitRoute> liveRoutes = mtrBridge.extractLiveTransitRoutes(overworld);
				if (!liveRoutes.isEmpty()) {
					loaded = loaded.withLiveTransitRoutes(liveRoutes);
					liveRoutesCount = liveRoutes.size();
				}
			}
		}
		// Optional config override for Layer 2 exit_semantics.json and Layer 3 ml_learned_weights.json
		Path semanticsOverride = configDir.resolve("exit_semantics.json");
		if (Files.isRegularFile(semanticsOverride)) {
			try {
				String semJson = Files.readString(semanticsOverride);
				ExitRole.ExitSemantics sem = ExitRole.ExitSemantics.parseJson(semJson);
				if (sem.explicitEntryCount() > 0) {
					loaded = loaded.withExitSemantics(sem);
				}
			} catch (Exception e) {
				LOGGER.warn("Failed loading override exit_semantics.json: {}", e.getMessage());
			}
		}
		Path mlOverride = configDir.resolve("ml_learned_weights.json");
		if (Files.isRegularFile(mlOverride)) {
			try {
				String mlJson = Files.readString(mlOverride);
				MlWeightsOverlay ml = MlWeightsOverlay.parseJson(mlJson, "");
				if (!ml.isEmpty()) {
					loaded = loaded.withMlWeights(ml);
				}
			} catch (Exception e) {
				LOGGER.warn("Failed loading override ml_learned_weights.json: {}", e.getMessage());
			}
		}
		this.graph = loaded;
		LOGGER.info("Loaded NavGraph [{}]: {} nodes, {} edges, {} exits, {} transit routes (live overlay={})",
				source, loaded.nodes().size(), loaded.edges().size(),
				loaded.exits().size(), loaded.transitRoutes().size(), liveRoutesCount);

		// Re-announce sync hello to online players on reload
		if (server != null) {
			String worldFolder = resolveWorldFolder(server);
			for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
				syncServer.sendSyncHello(p, worldFolder);
			}
		}
		return String.format(Locale.ROOT, "路网 %d 段 · 车站出入口 %d 个 · 交通线路 %d 条",
				loaded.edges().size(), loaded.exits().size(), loaded.transitRoutes().size());
	}

	// ---- Player Join / World Change / Disconnect ----

	public void onPlayerJoin(ServerPlayerEntity player, MinecraftServer server) {
		states.computeIfAbsent(player.getUuid(), ignored -> new PlayerSessionState());
		syncServer.sendSyncHello(player, resolveWorldFolder(server));
	}

	public void onPlayerWorldChange(ServerPlayerEntity player, MinecraftServer server) {
		guideSender.clear(player);
		syncServer.sendSyncHello(player, resolveWorldFolder(server));
	}

	public void onPlayerDisconnect(ServerPlayerEntity player) {
		UUID id = player.getUuid();
		states.remove(id);
		guideSender.onDisconnect(id);
		fallbackUi.onDisconnect(id);
		syncServer.onPlayerDisconnect(id);
	}

	// ---- 4-Hz Server Tick Update ----

	public void onServerTick(MinecraftServer server) {
		if (++tickCounter % UPDATE_INTERVAL_TICKS != 0) {
			return;
		}
		long nowMs = System.currentTimeMillis();
		for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
			PlayerSessionState st = states.get(player.getUuid());
			if (st == null) continue;
			updateSinglePlayer(server, player, st, nowMs);
		}
	}

	private void updateSinglePlayer(MinecraftServer server, ServerPlayerEntity player, PlayerSessionState st, long nowMs) {
		// Handle deferred cleanup after arrival banner
		if (st.arrivalClearAtMs > 0L && nowMs >= st.arrivalClearAtMs) {
			st.arrivalClearAtMs = 0L;
			guideSender.clear(player);
			fallbackUi.clearBossBar(player);
			if (st.session == null) {
				pushNavState(player, st, false, NavGuidanceSnapshot.inactive());
			}
			return;
		}

		if (st.session == null || st.previewOnly) {
			return;
		}

		double px = player.getX();
		double py = player.getY();
		double pz = player.getZ();
		if (st.lastPosMs > 0L) {
			double dt = Math.max(0.05, (nowMs - st.lastPosMs) / 1000.0);
			double dist = Math.hypot(px - st.lastX, pz - st.lastZ);
			double instSpeed = Math.min(90.0, dist / dt);
			st.smoothedSpeedMps = st.smoothedSpeedMps * 0.55 + instSpeed * 0.45;
		}
		st.lastX = px;
		st.lastY = py;
		st.lastZ = pz;
		st.lastPosMs = nowMs;

		// Query live MTR riding/arrival state at 1 Hz when route involves transit (P1.2: locked leg route-filtered!)
		NavRoute activeRoute = activeRouteOf(st);
		boolean hasTransitLeg = activeRoute != null && activeRoute.legs().stream()
				.anyMatch(l -> l.kind() == NavLeg.LegKind.TRANSIT);
		if (hasTransitLeg && mtrBridge.isAvailable() && (nowMs - st.lastMtrQueryMs) >= MTR_QUERY_INTERVAL_MS) {
			st.lastMtrQueryMs = nowMs;
			var locked = st.session.lockedTransitLeg();
			Long waitingPid = locked != null && locked.boardPlatformId() != 0L
					? locked.boardPlatformId() : firstTransitBoardPlatformId(activeRoute);
			Long expectedRouteId = locked != null && locked.routeId() != 0L ? locked.routeId() : null;
			LiveMtrBridge.RidingStatus riding = mtrBridge.queryRidingStatus(
					player.getServerWorld(), player.getUuid(), waitingPid, expectedRouteId);
			st.lastRiding = riding;
			if (riding.ridingMtrVehicle() || riding.nextDepartureSec() != null) {
				pushMtrEtaDelta(player, riding);
			}
		}

		boolean inVehicle = player.hasVehicle() || st.lastRiding.ridingMtrVehicle();
		NavGuidanceSnapshot snap = st.session.update(
				px, py, pz,
				player.getYaw(),
				st.smoothedSpeedMps,
				inVehicle,
				st.lastRiding.ridingRouteId(),
				st.lastRiding.nextPlatformId(),
				st.lastRiding.nextDepartureSec(),
				nowMs
		);
		st.lastSnapshot = snap;

		if (snap.arrivedNow()) {
			handleArrival(player, st, snap, nowMs);
			return;
		}

		// Automatic off-route reroute with 5s cooldown (P1.2: NEVER switch locked boarding station!)
		if (snap.shouldReroute() && !snap.paused() && st.hasDest && (nowMs - st.lastRerouteMs) >= REROUTE_COOLDOWN_MS) {
			st.lastRerouteMs = nowMs;
			var locked = st.session.lockedTransitLeg();
			if (locked != null) {
				// Before boarding -> replan ONLY the access leg to the SAME locked boarding station!
				if (st.session.currentLegIndex() < locked.legIndex() && snap.stage() != NavStage.ON_BOARD) {
					boolean preferDrive = st.prefs.profile() == TravelProfile.DRIVE_PLUS_TRANSIT;
					if (st.session.replanAccessLegToLockedStation(this.graph, px, py, pz, preferDrive)) {
						st.candidates = st.session.candidates();
						NavGuidanceSnapshot refreshed = refreshImmediateSnapshot(player, st);
						if (fallbackUi.isClientHudEnabled(player.getUuid())) {
							pushNavState(player, st, true, refreshed);
							JsonObject delta = new JsonObject();
							delta.addProperty("kind", "rerouted");
							sendDelta(player, delta);
						} else {
							fallbackUi.updateHud(player, refreshed, activeDistanceOf(st), nowMs);
						}
					}
				}
				return;
			}
			scheduleAsyncPlan(server, player, st, px, py, pz, st.destX, st.destY, st.destZ,
					st.destLabelZh, st.activeRouteIndex, false, true);
			return;
		}

		// Update per-player isolated 3D DisplayEntity guidance
		update3dGuides(player, st, snap, activeRoute);

		// Play subtle turn cue sound for non-modded players (modded client plays locally too)
		if (snap.playTurnCue() && !fallbackUi.isClientHudEnabled(player.getUuid())
				&& (nowMs - st.lastTurnCueMs) >= TURN_CUE_COOLDOWN_MS) {
			st.lastTurnCueMs = nowMs;
			player.playSound(SoundEvents.UI_BUTTON_CLICK.value(), SoundCategory.MASTER, 0.35f, 1.2f);
		}

		// Push HUD state (BossBar suppressed automatically if client_hud=true)
		if (fallbackUi.isClientHudEnabled(player.getUuid())) {
			pushNavState(player, st, false, snap);
		} else {
			double totalDist = activeRoute != null ? activeRoute.totalDistanceM() : 0.0;
			fallbackUi.updateHud(player, snap, totalDist, nowMs);
		}
	}

	private void handleArrival(ServerPlayerEntity player, PlayerSessionState st, NavGuidanceSnapshot snap, long nowMs) {
		String dest = snap.destNameZh().isEmpty() ? st.destLabelZh : snap.destNameZh();
		st.session = null;
		st.candidates = List.of();
		st.previewOnly = false;
		st.hasDest = false;
		st.arrivalClearAtMs = nowMs + ARRIVAL_CLEAR_DELAY_MS;
		guideSender.clear(player);

		if (fallbackUi.isClientHudEnabled(player.getUuid())) {
			pushNavState(player, st, true, snap);
		} else {
			fallbackUi.updateHud(player, snap, 1.0, nowMs);
			player.playSound(SoundEvents.ENTITY_EXPERIENCE_ORB_PICKUP, SoundCategory.MASTER, 0.55f, 1.15f);
			player.sendMessage(Text.literal("🏁 已到达目的地：" + dest).formatted(Formatting.GREEN, Formatting.BOLD), false);
		}
	}

	private void update3dGuides(
			ServerPlayerEntity player,
			PlayerSessionState st,
			NavGuidanceSnapshot snap,
			NavRoute route
	) {
		boolean hideChevrons = snap.stage() == NavStage.ON_BOARD || snap.stage() == NavStage.ARRIVED;
		boolean minimal = st.hudStyle == HudStyle.MINIMAL;
		int maxChevrons = st.hudStyle == HudStyle.FULL ? 18 : 14;

		// Adjust chevron Y cleanly: NavSession emits road-surface + ~1.8m; Packet3dGuideSender adds +1.7 if raw ground
		// Detect whether upcomingWorldChevrons already includes eye/clearance elevation relative to player/route Y
		List<double[]> normalizedChevrons = normalizeChevronHeights(snap.upcomingWorldChevrons(), route);

		double[] turnXyz = null;
		String turnLabel = "";
		if (!hideChevrons && snap.action() != TurnAction.STRAIGHT && snap.distToNextTurnM() > 1.0 && snap.distToNextTurnM() <= 85.0) {
			TurnInstruction nextTurn = findNextTurnInstruction(route, snap);
			if (nextTurn != null) {
				turnXyz = new double[]{nextTurn.x(), nextTurn.y(), nextTurn.z()};
				String icon = FallbackServerUi.turnIcon(snap.action(), snap.stage());
				String target = nextTurn.roadOrTargetZh().isEmpty() ? snap.action().labelZh() : nextTurn.roadOrTargetZh();
				turnLabel = icon + " " + Math.round(snap.distToNextTurnM()) + "m " + snap.action().labelZh() + " · " + target;
			}
		}

		boolean clientHasPlatformSignHud = fallbackUi.isClientHudEnabled(player.getUuid())
				&& snap.platformGuidance() != null
				&& (snap.platformGuidance().insideStation()
				|| snap.platformGuidance().isTransfer()
				|| snap.stage() == NavStage.WAITING_PLATFORM);
		double[] beaconXyz = clientHasPlatformSignHud ? null : snap.portalBeaconXyz();
		String beaconLabel = clientHasPlatformSignHud ? "" : snap.portalBeaconLabelZh();

		var specs = Packet3dGuideSender.buildDisplaySpecs(
				snap.active(),
				snap.paused(),
				hideChevrons || clientHasPlatformSignHud,
				minimal,
				maxChevrons,
				normalizedChevrons,
				turnXyz,
				turnLabel,
				beaconXyz,
				beaconLabel,
				snap.lineColorRgb()
		);
		guideSender.sendGuides(player, specs);
	}

	private static List<double[]> normalizeChevronHeights(List<double[]> rawChevrons, NavRoute route) {
		if (rawChevrons == null || rawChevrons.isEmpty()) {
			return List.of();
		}
		// NavSession emits chevrons pre-elevated by +1.8m; Packet3dGuideSender elevates by +1.7m above groundY.
		// Subtract 1.8m here so final TEXT_DISPLAY chevrons always hover cleanly at road_y + 1.7m.
		List<double[]> out = new ArrayList<>(rawChevrons.size());
		for (double[] c : rawChevrons) {
			if (c == null || c.length < 6) continue;
			out.add(new double[]{c[0], c[1] - 1.8, c[2], c[3], c[4], c[5]});
		}
		return out;
	}

	private static TurnInstruction findNextTurnInstruction(NavRoute route, NavGuidanceSnapshot snap) {
		if (route == null) return null;
		for (NavLeg leg : route.legs()) {
			for (TurnInstruction ti : leg.instructions()) {
				if (ti.action() == snap.action() && ti.action() != TurnAction.STRAIGHT) {
					return ti;
				}
			}
		}
		return null;
	}

	// ---- Async Route Planning & Lifecycle Controls ----

	public void startNavigationByQuery(MinecraftServer server, ServerPlayerEntity player, String query) {
		String q = query == null ? "" : query.trim();
		if (q.isEmpty()) {
			openNavigationMenu(player, "");
			return;
		}
		List<SearchCandidate> hits = NavSearch.search(graph, q, player.getX(), player.getZ(), 5);
		if (hits.isEmpty()) {
			player.sendMessage(Text.literal("未找到与「" + q + "」匹配的车站、出入口或道路，请换个关键词或输入坐标 /nav X Z。")
					.formatted(Formatting.YELLOW), false);
			return;
		}
		SearchCandidate best = hits.get(0);
		startNavigationToTarget(server, player, NavTarget.fromSearchCandidate(best, false), 0, false);
	}

	public void startNavigationToCoords(
			MinecraftServer server,
			ServerPlayerEntity player,
			double gx,
			double gy,
			double gz,
			String destLabel,
			int preferredRouteIndex,
			boolean previewOnly
	) {
		startNavigationToTarget(server, player,
				NavTarget.ofPoint(gx, gy, gz, false, false, destLabel), preferredRouteIndex, previewOnly);
	}

	public void startNavigationToTarget(
			MinecraftServer server,
			ServerPlayerEntity player,
			NavTarget rawTarget,
			int preferredRouteIndex,
			boolean previewOnly
	) {
		PlayerSessionState st = states.computeIfAbsent(player.getUuid(), ignored -> new PlayerSessionState());
		NavTarget target = rawTarget == null
				? NavTarget.ofPoint(0, 64, 0, false, false, "目的地") : rawTarget;
		double gx = target.x(), gy = target.y(), gz = target.z();
		String label = (target.labelZh() == null || target.labelZh().isBlank())
				? String.format(Locale.ROOT, "(%.0f, %.0f)", gx, gz)
				: target.labelZh().trim();
		double sx = st.customStartXyz != null ? st.customStartXyz[0] : player.getX();
		double sy = st.customStartXyz != null ? st.customStartXyz[1] : player.getY();
		double sz = st.customStartXyz != null ? st.customStartXyz[2] : player.getZ();

		st.destX = gx;
		st.destY = gy;
		st.destZ = gz;
		st.destLabelZh = label;
		st.destTarget = target;
		st.hasDest = true;
		st.waypoints = List.of(
				new NavStateCodec.WaypointInfo(sx, sy, sz, NavStateCodec.WaypointInfo.KIND_START, "起点"),
				new NavStateCodec.WaypointInfo(gx, gy, gz, NavStateCodec.WaypointInfo.KIND_DEST, label)
		);
		scheduleAsyncPlan(server, player, st, sx, sy, sz, target, preferredRouteIndex, previewOnly, false);
	}

	private void scheduleAsyncPlan(
			MinecraftServer server,
			ServerPlayerEntity player,
			PlayerSessionState st,
			double sx, double sy, double sz,
			double gx, double gy, double gz,
			String destLabel,
			int preferredIdx,
			boolean previewOnly,
			boolean isReroute
	) {
		NavTarget target = st.destTarget != null
				? st.destTarget
				: NavTarget.ofPoint(gx, gy, gz, false, false, destLabel);
		scheduleAsyncPlan(server, player, st, sx, sy, sz, target, preferredIdx, previewOnly, isReroute);
	}

	private void scheduleAsyncPlan(
			MinecraftServer server,
			ServerPlayerEntity player,
			PlayerSessionState st,
			double sx, double sy, double sz,
			NavTarget target,
			int preferredIdx,
			boolean previewOnly,
			boolean isReroute
	) {
		ExecutorService pool = this.routingPool;
		if (pool == null || pool.isShutdown()) {
			return;
		}
		long gen = st.planGeneration.incrementAndGet();
		NavGraph graphSnap = this.graph;
		NavPreferences prefsSnap = st.prefs;
		UUID playerId = player.getUuid();
		String destLabel = target.labelZh();

		pool.execute(() -> {
			NavPlanResult result;
			try {
				result = NavRouter.plan(graphSnap, sx, sy, sz, false, target, prefsSnap);
			} catch (Throwable t) {
				LOGGER.warn("Async route planning failed for {}: {}", playerId, t.getMessage());
				result = NavPlanResult.failure("路线规划暂时不可用，请稍后重试。");
			}
			final NavPlanResult finalResult = result;
			server.execute(() -> {
				ServerPlayerEntity livePlayer = server.getPlayerManager().getPlayer(playerId);
				PlayerSessionState liveState = states.get(playerId);
				if (livePlayer == null || liveState == null || liveState.planGeneration.get() != gen) {
					return;
				}
				applyPlanResult(livePlayer, liveState, finalResult, destLabel, preferredIdx, previewOnly, isReroute);
			});
		});
	}

	private void applyPlanResult(
			ServerPlayerEntity player,
			PlayerSessionState st,
			NavPlanResult result,
			String destLabel,
			int preferredIdx,
			boolean previewOnly,
			boolean isReroute
	) {
		if (result == null || !result.ok() || result.routes().isEmpty()) {
			String reason = (result != null && !result.failureReasonZh().isBlank())
					? result.failureReasonZh()
					: "暂时无法规划前往「" + destLabel + "」的路线，请调整出行方式或避让偏好后重试。";
			player.sendMessage(Text.literal("⚠ " + reason).formatted(Formatting.YELLOW), false);
			return;
		}

		List<NavRoute> routes = result.routes();
		int idx = Math.max(0, Math.min(preferredIdx, routes.size() - 1));
		st.candidates = routes;
		st.activeRouteIndex = idx;
		st.previewOnly = previewOnly;
		st.arrivalClearAtMs = 0L;

		if (st.session == null || !isReroute) {
			st.session = new NavSession(routes, idx, st.prefs, st.hudStyle, destLabel, this.graph);
		} else {
			st.session.replaceRoutes(routes);
			st.session.selectRoute(idx);
		}

		NavGuidanceSnapshot snap = st.session.update(
				player.getX(), player.getY(), player.getZ(),
				player.getYaw(), st.smoothedSpeedMps,
				player.hasVehicle() || st.lastRiding.ridingMtrVehicle(),
				st.lastRiding.ridingRouteId(),
				st.lastRiding.nextPlatformId(),
				st.lastRiding.nextDepartureSec(),
				System.currentTimeMillis()
		);
		st.lastSnapshot = snap;

		if (fallbackUi.isClientHudEnabled(player.getUuid())) {
			pushNavState(player, st, true, snap);
			if (isReroute) {
				JsonObject delta = new JsonObject();
				delta.addProperty("kind", "rerouted");
				sendDelta(player, delta);
			}
		} else {
			NavRoute chosen = routes.get(idx);
			if (isReroute) {
				player.sendMessage(Text.literal("🔄 已为您重新规划前往「" + destLabel + "」的路线")
						.formatted(Formatting.AQUA), false);
			} else if (!previewOnly) {
				player.sendMessage(Text.literal("🧭 开始导航：" + destLabel + " · " + chosen.labelZh()
								+ "（" + FallbackServerUi.formatDistance(chosen.totalDistanceM())
								+ " · 约 " + FallbackServerUi.formatEta(chosen.totalDurationSec()) + "）")
						.formatted(Formatting.GREEN), false);
				if (!chosen.summaryZh().isBlank()) {
					player.sendMessage(Text.literal("   " + chosen.summaryZh()).formatted(Formatting.GRAY), false);
				}
				fallbackUi.sendControlPills(player, false, idx, routes.size());
				player.playSound(SoundEvents.UI_BUTTON_CLICK.value(), SoundCategory.MASTER, 0.45f, 1.25f);
			}
			fallbackUi.updateHud(player, snap, chosen.totalDistanceM(), System.currentTimeMillis());
		}

		if (!previewOnly) {
			update3dGuides(player, st, snap, routes.get(idx));
		}
	}

	public void pauseNavigation(ServerPlayerEntity player) {
		PlayerSessionState st = states.get(player.getUuid());
		if (st == null || st.session == null) {
			player.sendMessage(Text.literal("当前没有进行中的导航。").formatted(Formatting.GRAY), false);
			return;
		}
		st.session.setPaused(true);
		guideSender.clear(player);
		NavGuidanceSnapshot snap = refreshImmediateSnapshot(player, st);
		if (fallbackUi.isClientHudEnabled(player.getUuid())) {
			pushNavState(player, st, false, snap);
		} else {
			fallbackUi.updateHud(player, snap, activeDistanceOf(st), System.currentTimeMillis());
			player.sendMessage(Text.literal("⏸ 导航已暂停，原路线已保留。").formatted(Formatting.YELLOW), false);
			fallbackUi.sendControlPills(player, true, st.activeRouteIndex, st.candidates.size());
		}
	}

	public void resumeNavigation(ServerPlayerEntity player) {
		PlayerSessionState st = states.get(player.getUuid());
		if (st == null || st.session == null) {
			player.sendMessage(Text.literal("当前没有可恢复的导航。").formatted(Formatting.GRAY), false);
			return;
		}
		st.session.setPaused(false);
		NavGuidanceSnapshot snap = refreshImmediateSnapshot(player, st);
		update3dGuides(player, st, snap, activeRouteOf(st));
		if (fallbackUi.isClientHudEnabled(player.getUuid())) {
			pushNavState(player, st, false, snap);
		} else {
			fallbackUi.updateHud(player, snap, activeDistanceOf(st), System.currentTimeMillis());
			player.sendMessage(Text.literal("▶ 已恢复导航指引。").formatted(Formatting.GREEN), false);
			fallbackUi.sendControlPills(player, false, st.activeRouteIndex, st.candidates.size());
		}
	}

	public void togglePauseNavigation(ServerPlayerEntity player) {
		PlayerSessionState st = states.get(player.getUuid());
		if (st == null || st.session == null) {
			return;
		}
		if (st.lastSnapshot.paused()) {
			resumeNavigation(player);
		} else {
			pauseNavigation(player);
		}
	}

	public void switchRoute(ServerPlayerEntity player, int indexOrNegCycle) {
		PlayerSessionState st = states.get(player.getUuid());
		if (st == null || st.session == null || st.candidates.isEmpty()) {
			player.sendMessage(Text.literal("当前没有进行中的导航路线可切换。").formatted(Formatting.GRAY), false);
			return;
		}
		int nextIdx;
		if (indexOrNegCycle < 0) {
			nextIdx = st.session.cycleRoute();
		} else {
			nextIdx = Math.max(0, Math.min(indexOrNegCycle, st.candidates.size() - 1));
			st.session.selectRoute(nextIdx);
		}
		st.activeRouteIndex = nextIdx;
		NavRoute chosen = st.candidates.get(nextIdx);
		NavGuidanceSnapshot snap = refreshImmediateSnapshot(player, st);
		update3dGuides(player, st, snap, chosen);
		if (fallbackUi.isClientHudEnabled(player.getUuid())) {
			pushNavState(player, st, false, snap);
		} else {
			fallbackUi.updateHud(player, snap, chosen.totalDistanceM(), System.currentTimeMillis());
			player.sendMessage(Text.literal("🔀 已切换为方案 " + (nextIdx + 1) + " · " + chosen.labelZh()
							+ "（约 " + FallbackServerUi.formatEta(chosen.totalDurationSec()) + "）")
					.formatted(Formatting.AQUA), false);
			fallbackUi.sendControlPills(player, snap.paused(), nextIdx, st.candidates.size());
		}
	}

	public void stopNavigation(ServerPlayerEntity player) {
		PlayerSessionState st = states.get(player.getUuid());
		if (st != null) {
			st.planGeneration.incrementAndGet();
			st.session = null;
			st.candidates = List.of();
			st.activeRouteIndex = 0;
			st.previewOnly = false;
			st.hasDest = false;
			st.customStartXyz = null;
			st.waypoints = List.of();
			st.arrivalClearAtMs = 0L;
			st.lastSnapshot = NavGuidanceSnapshot.inactive();
		}
		guideSender.clear(player);
		fallbackUi.clearBossBar(player);
		if (st != null && fallbackUi.isClientHudEnabled(player.getUuid())) {
			pushNavState(player, st, true, NavGuidanceSnapshot.inactive());
		} else {
			player.sendMessage(Text.literal("⏹ 已结束导航。").formatted(Formatting.GRAY), false);
		}
	}

	public void setTravelProfile(MinecraftServer server, ServerPlayerEntity player, TravelProfile profile) {
		PlayerSessionState st = states.computeIfAbsent(player.getUuid(), ignored -> new PlayerSessionState());
		st.prefs = st.prefs.withProfile(profile);
		String modeLabel = switch (profile) {
			case DRIVE_ONLY -> "纯开车";
			case WALK_ONLY -> "纯步行";
			case DRIVE_PLUS_TRANSIT -> "驾车 + 公共交通";
			case WALK_PLUS_TRANSIT -> "步行 + 公共交通（最少走路）";
		};
		player.sendMessage(Text.literal("出行模式已切换为：" + modeLabel).formatted(Formatting.AQUA), false);
		replanIfActive(server, player, st);
	}

	public void toggleAvoidPreference(MinecraftServer server, ServerPlayerEntity player, String key) {
		PlayerSessionState st = states.computeIfAbsent(player.getUuid(), ignored -> new PlayerSessionState());
		String k = key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
		String desc;
		switch (k) {
			case "hsr" -> {
				boolean next = !st.prefs.avoidHsr();
				st.prefs = st.prefs.withAvoidHsr(next);
				desc = next ? "已开启：不坐高铁" : "已取消：允许乘坐高铁";
			}
			case "air", "airplane" -> {
				boolean next = !st.prefs.avoidAirplane();
				st.prefs = st.prefs.withAvoidAirplane(next);
				desc = next ? "已开启：不坐飞机" : "已取消：允许乘坐飞机";
			}
			case "metro" -> {
				boolean next = !st.prefs.avoidMetro();
				st.prefs = st.prefs.withAvoidMetro(next);
				desc = next ? "已开启：不坐地铁（公交仍可用）" : "已取消：允许乘坐地铁";
			}
			case "tram", "light_rail" -> {
				boolean next = !st.prefs.avoidLightRail();
				st.prefs = st.prefs.withAvoidLightRail(next);
				desc = next ? "已开启：不坐轻轨/电车" : "已取消：允许乘坐轻轨/电车";
			}
			case "bus" -> {
				boolean next = !st.prefs.avoidBus();
				st.prefs = st.prefs.withAvoidBus(next);
				desc = next ? "已开启：不坐公交" : "已取消：允许乘坐公交";
			}
			case "boat", "ferry" -> {
				boolean next = !st.prefs.avoidBoat();
				st.prefs = st.prefs.withAvoidBoat(next);
				desc = next ? "已开启：不坐轮渡" : "已取消：允许乘坐轮渡";
			}
			case "cable_car", "cable" -> {
				boolean next = !st.prefs.avoidCableCar();
				st.prefs = st.prefs.withAvoidCableCar(next);
				desc = next ? "已开启：不坐缆车" : "已取消：允许乘坐缆车";
			}
			case "transfers", "fewer_transfers" -> {
				boolean next = !st.prefs.fewerTransfers();
				st.prefs = st.prefs.withFewerTransfers(next);
				desc = next ? "已开启：少换乘优先" : "已切换：最快到达优先";
			}
			default -> {
				player.sendMessage(Text.literal("支持的偏好选项：hsr / air / metro / tram / bus / boat / cable_car / transfers")
						.formatted(Formatting.YELLOW), false);
				return;
			}
		}
		player.sendMessage(Text.literal("偏好设置：" + desc).formatted(Formatting.AQUA), false);
		replanIfActive(server, player, st);
	}

	public void setHudStyle(ServerPlayerEntity player, HudStyle style) {
		PlayerSessionState st = states.computeIfAbsent(player.getUuid(), ignored -> new PlayerSessionState());
		st.hudStyle = style;
		if (st.session != null) {
			st.session.setHudStyle(style);
			update3dGuides(player, st, st.lastSnapshot, activeRouteOf(st));
			if (fallbackUi.isClientHudEnabled(player.getUuid())) {
				pushNavState(player, st, false, st.lastSnapshot);
			}
		}
		player.sendMessage(Text.literal("导航显示档位已切换为：" + FallbackServerUi.styleLabel(style))
				.formatted(Formatting.AQUA), false);
	}

	public void openNavigationMenu(ServerPlayerEntity player, String prefillQuery) {
		if (fallbackUi.isClientHudEnabled(player.getUuid())) {
			JsonObject delta = new JsonObject();
			delta.addProperty("kind", "open_screen");
			if (prefillQuery != null && !prefillQuery.isBlank()) {
				delta.addProperty("query", prefillQuery);
			}
			sendDelta(player, delta);
		} else {
			fallbackUi.openChestMenu(player, this, 0);
		}
	}

	public void setMapLabelMode(ServerPlayerEntity player, String rawMode) {
		String normalized = ClientCacheConfig.normalizeMapLabelMode(rawMode);
		boolean showRoads = ClientCacheConfig.MODE_ROADS.equals(normalized);
		if (fallbackUi.isClientHudEnabled(player.getUuid())) {
			JsonObject delta = new JsonObject();
			delta.addProperty("kind", "set_map_label_mode");
			delta.addProperty("mode", normalized);
			sendDelta(player, delta);
		}
		player.sendMessage(Text.literal(showRoads
				? "🗺 地图标注已切换为：显示路名"
				: "🗺 地图标注已切换为：不显示").formatted(Formatting.AQUA), false);
	}

	public void sendClientCacheCommand(ServerPlayerEntity player, String action, Integer intValue) {
		if (player == null) {
			return;
		}
		if (fallbackUi.isClientHudEnabled(player.getUuid())) {
			JsonObject delta = new JsonObject();
			delta.addProperty("kind", "cache_cmd");
			delta.addProperty("action", action);
			if (intValue != null) {
				delta.addProperty("value", intValue);
			}
			sendDelta(player, delta);
		} else {
			player.sendMessage(Text.literal("本地地图缓存设置需要在安装了导航客户端的游戏中生效。")
					.formatted(Formatting.GRAY), false);
		}
	}

	public UnifiedSyncServer syncServer() {
		return syncServer;
	}

	// ---- C2S_NAV_COMMAND Dispatch ----

	public void handleClientCommand(MinecraftServer server, ServerPlayerEntity player, JsonObject cmd) {
		if (player == null || cmd == null) {
			return;
		}
		PlayerSessionState st = states.computeIfAbsent(player.getUuid(), ignored -> new PlayerSessionState());
		if (cmd.has("client_hud") && cmd.get("client_hud").isJsonPrimitive()) {
			fallbackUi.setClientHudEnabled(player, cmd.get("client_hud").getAsBoolean());
		}

		String op = cmd.has("op") ? cmd.get("op").getAsString().trim().toLowerCase(Locale.ROOT) : "";
		switch (op) {
			case "hello" -> {
				fallbackUi.setClientHudEnabled(player, true);
				if (cmd.has("prefs") && cmd.get("prefs").isJsonObject()) {
					st.prefs = NavStateCodec.decodePreferences(cmd.getAsJsonObject("prefs"));
				}
				if (cmd.has("style")) {
					st.hudStyle = parseHudStyle(cmd.get("style").getAsString(), st.hudStyle);
				}
				syncServer.sendSyncHello(player, resolveWorldFolder(server));
				if (st.session != null) {
					pushNavState(player, st, true, st.lastSnapshot);
				}
			}
			case "start", "plan" -> {
				if (cmd.has("prefs") && cmd.get("prefs").isJsonObject()) {
					st.prefs = NavStateCodec.decodePreferences(cmd.getAsJsonObject("prefs"));
				}
				if (cmd.has("style")) {
					st.hudStyle = parseHudStyle(cmd.get("style").getAsString(), st.hudStyle);
				}
				boolean preview = "plan".equals(op) || (cmd.has("preview") && cmd.get("preview").getAsBoolean());
				int routeIdx = cmd.has("route_index") ? cmd.get("route_index").getAsInt() : 0;
				if (cmd.has("start_x") && cmd.has("start_z")) {
					st.customStartXyz = new double[]{
							cmd.get("start_x").getAsDouble(),
							cmd.has("start_y") ? cmd.get("start_y").getAsDouble() : player.getY(),
							cmd.get("start_z").getAsDouble()
					};
				} else {
					st.customStartXyz = null;
				}
				if (cmd.has("dest_x") && cmd.has("dest_z")) {
					double dx = cmd.get("dest_x").getAsDouble();
					double dy = cmd.has("dest_y") ? cmd.get("dest_y").getAsDouble() : player.getY();
					double dz = cmd.get("dest_z").getAsDouble();
					String label = cmd.has("dest_label") ? cmd.get("dest_label").getAsString() : "";
					startNavigationToCoords(server, player, dx, dy, dz, label, routeIdx, preview);
				} else if (cmd.has("query")) {
					startNavigationByQuery(server, player, cmd.get("query").getAsString());
				}
			}
			case "pause" -> pauseNavigation(player);
			case "resume" -> resumeNavigation(player);
			case "toggle_pause" -> togglePauseNavigation(player);
			case "switch_route" -> {
				int idx = cmd.has("index") ? cmd.get("index").getAsInt() : -1;
				switchRoute(player, idx);
			}
			case "stop" -> stopNavigation(player);
			case "update_prefs" -> {
				boolean prefsChanged = false;
				if (cmd.has("prefs") && cmd.get("prefs").isJsonObject()) {
					NavPreferences decoded = NavStateCodec.decodePreferences(cmd.getAsJsonObject("prefs"));
					prefsChanged = !decoded.equals(st.prefs);
					st.prefs = decoded;
				}
				if (cmd.has("style")) {
					st.hudStyle = parseHudStyle(cmd.get("style").getAsString(), st.hudStyle);
					if (st.session != null) {
						st.session.setHudStyle(st.hudStyle);
					}
				}
				if (prefsChanged) {
					replanIfActive(server, player, st);
				}
			}
			case "request_sync" -> syncServer.handleSyncRequest(player.getUuid(), cmd);
			case "request_tile" -> {
				String key = null;
				if (cmd.has("blob_key") && cmd.get("blob_key").isJsonPrimitive()) {
					key = cmd.get("blob_key").getAsString();
				} else if (cmd.has("rx") && cmd.has("rz")) {
					key = "regions/" + cmd.get("rx").getAsInt() + "," + cmd.get("rz").getAsInt() + ".zip";
				}
				if (key != null) {
					syncServer.requestBlob(player.getUuid(), key, false);
				}
			}
			default -> {
			}
		}
	}

	// ---- Shift + Right-Click 9-Family Sign Quick Navigation ----

	public boolean handleSignShiftInteract(MinecraftServer server, ServerPlayerEntity player, BlockPos pos) {
		StationContextLookup lookup = createCombinedStationLookup(player.getServerWorld());
		Optional<DecodedSign> opt = WorldSignReader.readSign(player.getServerWorld(), pos, lookup);
		if (opt.isEmpty() || !opt.get().meaningful()) {
			return false;
		}
		DecodedSign sign = opt.get();

		// Dynamically enrich road name overlay when a live street sign carries a road name
		if (!sign.roadName().isEmpty()) {
			NavGraph updated = this.graph.withDynamicRoadName(sign.x(), sign.y(), sign.z(), sign.roadName());
			if (updated != null) {
				this.graph = updated;
			}
			JsonObject delta = new JsonObject();
			delta.addProperty("kind", "sign_updated");
			delta.addProperty("x", sign.x());
			delta.addProperty("y", sign.y());
			delta.addProperty("z", sign.z());
			delta.addProperty("road_name", sign.roadName());
			for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
				sendDelta(p, delta);
			}
		}

		// Resolve best destination candidate in NavGraph or fall back to sign coordinates
		String query = sign.bestSearchQuery();
		SearchCandidate resolved = null;
		if (!query.isEmpty()) {
			List<SearchCandidate> hits = NavSearch.search(this.graph, query, player.getX(), player.getZ(), 3);
			if (!hits.isEmpty()) {
				resolved = hits.get(0);
			}
		}

		double targetX = resolved != null ? resolved.x() : sign.x() + 0.5;
		double targetY = resolved != null ? resolved.y() : sign.y();
		double targetZ = resolved != null ? resolved.z() : sign.z() + 0.5;
		String label = resolved != null ? resolved.titleZh() : sign.displayTitle();
		double distFromPlayer = Math.hypot(targetX - player.getX(), targetZ - player.getZ());

		if (distFromPlayer > 25.0) {
			// Remote destination sign (e.g. highway exit / MTR destination sign): start quick navigation immediately!
			player.sendMessage(Text.literal("🪧 识别路牌「" + sign.displayTitle() + "」→ 正在规划前往「" + label + "」")
					.formatted(Formatting.AQUA), false);
			startNavigationToCoords(server, player, targetX, targetY, targetZ, label, 0, false);
		} else {
			// Local street/station sign right beside the player: present crisp quick-action card & menu shortcut
			MutableText card = Text.literal("🪧 识别路牌：").formatted(Formatting.AQUA)
					.append(Text.literal(label).formatted(Formatting.WHITE, Formatting.BOLD))
					.append(Text.literal("  "))
					.append(FallbackServerUi.pill("[🧭 打开导航搜索]", "/nav", "从当前位置搜索任意目的地", Formatting.GREEN))
					.append(Text.literal(" "))
					.append(FallbackServerUi.pill("[📍 设为目标坐标]",
							String.format(Locale.ROOT, "/nav %d %d %d", (int) Math.floor(targetX), (int) Math.floor(targetY), (int) Math.floor(targetZ)),
							"记住此位置作为导航坐标", Formatting.YELLOW));
			player.sendMessage(card, false);
			if (fallbackUi.isClientHudEnabled(player.getUuid())) {
				JsonObject delta = new JsonObject();
				delta.addProperty("kind", "open_screen");
				delta.addProperty("query", query);
				sendDelta(player, delta);
			}
		}
		return true;
	}

	private StationContextLookup createCombinedStationLookup(ServerWorld world) {
		StationContextLookup mtrLookup = mtrBridge.createSignLookup(world);
		NavGraph g = this.graph;
		return new StationContextLookup() {
			@Override
			public Optional<StationInfo> findEnclosingStation(int x, int y, int z) {
				Optional<StationInfo> live = mtrLookup.findEnclosingStation(x, y, z);
				if (live.isPresent()) return live;
				List<StationExit> near = g.findExitsNear(x, y, z, 42.0);
				if (!near.isEmpty()) {
					StationExit ex = near.get(0);
					return Optional.of(new StationInfo(ex.stationId(), ex.stationNameZh(), ex.stationNameEn(), ex.x(), ex.y(), ex.z()));
				}
				return Optional.empty();
			}

			@Override
			public Optional<StationInfo> findStationById(long stationId) {
				Optional<StationInfo> live = mtrLookup.findStationById(stationId);
				if (live.isPresent()) return live;
				for (StationExit ex : g.exits()) {
					if (ex.stationId() == stationId) {
						return Optional.of(new StationInfo(ex.stationId(), ex.stationNameZh(), ex.stationNameEn(), ex.x(), ex.y(), ex.z()));
					}
				}
				return Optional.empty();
			}

			@Override
			public Optional<PlatformInfo> findPlatformById(long platformId) {
				return mtrLookup.findPlatformById(platformId);
			}
		};
	}

	// ---- FallbackServerUi.MenuActions Implementation ----

	@Override
	public void onSelectProfile(ServerPlayerEntity player, TravelProfile profile) {
		setTravelProfile(player.getServer(), player, profile);
	}

	@Override
	public void onToggleAvoid(ServerPlayerEntity player, String avoidKey) {
		toggleAvoidPreference(player.getServer(), player, avoidKey);
	}

	@Override
	public void onCycleStyle(ServerPlayerEntity player) {
		HudStyle cur = getHudStyle(player.getUuid());
		HudStyle[] vals = HudStyle.values();
		setHudStyle(player, vals[(cur.ordinal() + 1) % vals.length]);
	}

	@Override
	public void onTogglePause(ServerPlayerEntity player) {
		togglePauseNavigation(player);
	}

	@Override
	public void onSwitchRoute(ServerPlayerEntity player, int indexOrNegCycle) {
		switchRoute(player, indexOrNegCycle);
	}

	@Override
	public void onStop(ServerPlayerEntity player) {
		stopNavigation(player);
	}

	@Override
	public void onNavigateToExit(ServerPlayerEntity player, StationExit exit) {
		startNavigationToCoords(player.getServer(), player, exit.x(), exit.y(), exit.z(), exit.displayLabelZh(), 0, false);
	}

	@Override
	public NavPreferences getPreferences(UUID playerId) {
		PlayerSessionState st = states.get(playerId);
		return st == null ? NavPreferences.defaults() : st.prefs;
	}

	@Override
	public HudStyle getHudStyle(UUID playerId) {
		PlayerSessionState st = states.get(playerId);
		return st == null ? HudStyle.STANDARD : st.hudStyle;
	}

	@Override
	public boolean isActive(UUID playerId) {
		PlayerSessionState st = states.get(playerId);
		return st != null && st.session != null && !st.previewOnly;
	}

	@Override
	public boolean isPaused(UUID playerId) {
		PlayerSessionState st = states.get(playerId);
		return st != null && st.lastSnapshot.paused();
	}

	@Override
	public List<NavRoute> getCandidateRoutes(UUID playerId) {
		PlayerSessionState st = states.get(playerId);
		return st == null ? List.of() : st.candidates;
	}

	@Override
	public int getActiveRouteIndex(UUID playerId) {
		PlayerSessionState st = states.get(playerId);
		return st == null ? 0 : st.activeRouteIndex;
	}

	// ---- Packet Pushing Helpers ----

	private void pushNavState(ServerPlayerEntity player, PlayerSessionState st, boolean includeFullRoutes, NavGuidanceSnapshot snap) {
		if (player == null || !ServerPlayNetworking.canSend(player, NavNetworking.S2C_NAV_STATE)) {
			return;
		}
		boolean active = st.session != null || (snap != null && snap.arrivedNow());
		boolean paused = snap != null && snap.paused();
		List<NavRoute> routesPayload = includeFullRoutes ? st.candidates : List.of();
		boolean httpAvail = syncServer.config().httpEnabled() && !syncServer.config().httpPublicBaseUrl().isBlank();
		JsonObject stateJson = NavStateCodec.encodeState(
				active, paused, st.previewOnly, st.activeRouteIndex,
				st.destLabelZh, st.destX, st.destY, st.destZ,
				st.hudStyle, snap, st.prefs, routesPayload, st.waypoints, httpAvail
		);
		ServerPlayNetworking.send(player, NavNetworking.S2C_NAV_STATE, NavNetworking.encodeNavState(stateJson));
	}

	private void pushMtrEtaDelta(ServerPlayerEntity player, LiveMtrBridge.RidingStatus riding) {
		JsonObject delta = new JsonObject();
		delta.addProperty("kind", "mtr_eta");
		if (riding.ridingRouteId() != null) {
			delta.addProperty("riding_route_id", riding.ridingRouteId());
		}
		if (riding.nextPlatformId() != null) {
			delta.addProperty("next_platform_id", riding.nextPlatformId());
		}
		if (riding.nextDepartureSec() != null) {
			delta.addProperty("next_departure_sec", riding.nextDepartureSec());
		}
		if (!riding.nextStationNameZh().isEmpty()) {
			delta.addProperty("station_name", riding.nextStationNameZh());
		}
		sendDelta(player, delta);
	}

	private void sendDelta(ServerPlayerEntity player, JsonObject delta) {
		if (player != null && ServerPlayNetworking.canSend(player, NavNetworking.S2C_NAV_DELTA)) {
			ServerPlayNetworking.send(player, NavNetworking.S2C_NAV_DELTA, NavNetworking.encodeDelta(delta));
		}
	}

	private void replanIfActive(MinecraftServer server, ServerPlayerEntity player, PlayerSessionState st) {
		if (server != null && st.session != null && st.hasDest) {
			scheduleAsyncPlan(server, player, st,
					player.getX(), player.getY(), player.getZ(),
					st.destX, st.destY, st.destZ,
					st.destLabelZh, 0, st.previewOnly, false);
		}
	}

	private NavGuidanceSnapshot refreshImmediateSnapshot(ServerPlayerEntity player, PlayerSessionState st) {
		if (st.session == null) {
			return NavGuidanceSnapshot.inactive();
		}
		NavGuidanceSnapshot snap = st.session.update(
				player.getX(), player.getY(), player.getZ(),
				player.getYaw(), st.smoothedSpeedMps,
				player.hasVehicle() || st.lastRiding.ridingMtrVehicle(),
				st.lastRiding.ridingRouteId(),
				st.lastRiding.nextPlatformId(),
				st.lastRiding.nextDepartureSec(),
				System.currentTimeMillis()
		);
		st.lastSnapshot = snap;
		return snap;
	}

	private static NavRoute activeRouteOf(PlayerSessionState st) {
		if (st == null || st.candidates.isEmpty()) return null;
		int idx = Math.max(0, Math.min(st.activeRouteIndex, st.candidates.size() - 1));
		return st.candidates.get(idx);
	}

	private static double activeDistanceOf(PlayerSessionState st) {
		NavRoute r = activeRouteOf(st);
		return r == null ? 0.0 : r.totalDistanceM();
	}

	private static Long firstTransitBoardPlatformId(NavRoute route) {
		if (route == null) return null;
		for (NavLeg leg : route.legs()) {
			if (leg.kind() == NavLeg.LegKind.TRANSIT && leg.boardPlatformId() != 0L) {
				return leg.boardPlatformId();
			}
		}
		return null;
	}

	private static HudStyle parseHudStyle(String raw, HudStyle fallback) {
		if (raw == null || raw.isBlank()) return fallback;
		try {
			return HudStyle.valueOf(raw.trim().toUpperCase(Locale.ROOT));
		} catch (IllegalArgumentException e) {
			return fallback;
		}
	}

	private static String resolveWorldFolder(MinecraftServer server) {
		if (server == null) return "world2";
		try {
			String name = server.getSaveProperties().getLevelName();
			if (name != null && !name.isBlank()) return name;
		} catch (Throwable ignored) {
		}
		return "world2";
	}

	private static NavGraph emptyGraph() {
		return new NavGraph(List.of(), List.of(), List.of(), List.of(), "empty");
	}
}
