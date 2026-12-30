package ai.frankrail.nav.server;

import ai.frankrail.nav.core.HudStyle;
import ai.frankrail.nav.core.NavGraph;
import ai.frankrail.nav.core.NavGuidanceSnapshot;
import ai.frankrail.nav.core.NavPreferences;
import ai.frankrail.nav.core.NavRoute;
import ai.frankrail.nav.core.NavStage;
import ai.frankrail.nav.core.StationExit;
import ai.frankrail.nav.core.TravelProfile;
import ai.frankrail.nav.core.TurnAction;
import net.minecraft.entity.boss.BossBar;
import net.minecraft.entity.boss.ServerBossBar;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtList;
import net.minecraft.nbt.NbtString;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.ScreenHandlerType;
import net.minecraft.screen.SimpleNamedScreenHandlerFactory;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.ClickEvent;
import net.minecraft.text.HoverEvent;
import net.minecraft.text.MutableText;
import net.minecraft.text.Style;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Pure server-side fallback UI for players without the client navigation companion:
 * <ul>
 *   <li>Top-center {@link ServerBossBar} with turn arrow, primary instruction, distance &amp; ETA</li>
 *   <li>ActionBar secondary turn/transit hint</li>
 *   <li>Clickable chat control pills ({@code [⏸ 暂停]} {@code [🔀 换线]} {@code [⏹ 结束]})</li>
 *   <li>Adventure-safe read-only 6x9 Chest Navigation Menu via {@link SimpleNamedScreenHandlerFactory}</li>
 * </ul>
 *
 * <p>Automatically suppresses duplicate server BossBar when a player's client handshake reports
 * {@code client_hud=true}.</p>
 */
public final class FallbackServerUi {

	private final Map<UUID, ServerBossBar> bossBars = new ConcurrentHashMap<>();
	private final Map<UUID, Boolean> clientHudFlags = new ConcurrentHashMap<>();
	private final Map<UUID, String> lastActionBars = new ConcurrentHashMap<>();
	private final Map<UUID, Long> lastActionBarMs = new ConcurrentHashMap<>();

	/** Callbacks triggered from Chest Menu slot clicks. */
	public interface MenuActions {
		void onSelectProfile(ServerPlayerEntity player, TravelProfile profile);
		void onToggleAvoid(ServerPlayerEntity player, String avoidKey);
		void onCycleStyle(ServerPlayerEntity player);
		void onTogglePause(ServerPlayerEntity player);
		void onSwitchRoute(ServerPlayerEntity player, int indexOrNegCycle);
		void onStop(ServerPlayerEntity player);
		void onNavigateToExit(ServerPlayerEntity player, StationExit exit);
		NavPreferences getPreferences(UUID playerId);
		HudStyle getHudStyle(UUID playerId);
		boolean isActive(UUID playerId);
		boolean isPaused(UUID playerId);
		List<NavRoute> getCandidateRoutes(UUID playerId);
		int getActiveRouteIndex(UUID playerId);
		NavGraph getGraph();
	}

	public void setClientHudEnabled(ServerPlayerEntity player, boolean enabled) {
		if (player == null) {
			return;
		}
		clientHudFlags.put(player.getUuid(), enabled);
		if (enabled) {
			// Immediately suppress server BossBar so modded clients never see duplicate HUD bars
			clearBossBar(player);
		}
	}

	public boolean isClientHudEnabled(UUID playerId) {
		return Boolean.TRUE.equals(clientHudFlags.get(playerId));
	}

	/**
	 * Updates fallback BossBar + ActionBar for non-modded clients. Does nothing if {@code client_hud=true}.
	 */
	public void updateHud(
			ServerPlayerEntity player,
			NavGuidanceSnapshot snap,
			double totalRouteDistanceM,
			long nowMillis
	) {
		if (player == null) {
			return;
		}
		if (isClientHudEnabled(player.getUuid())) {
			clearBossBar(player);
			return;
		}
		if (snap == null || (!snap.active() && !snap.arrivedNow())) {
			clearBossBar(player);
			return;
		}

		ServerBossBar bar = bossBars.computeIfAbsent(player.getUuid(), ignored -> {
			ServerBossBar b = new ServerBossBar(Text.empty(), BossBar.Color.BLUE, BossBar.Style.PROGRESS);
			b.addPlayer(player);
			return b;
		});
		if (!bar.getPlayers().contains(player)) {
			bar.addPlayer(player);
		}

		if (snap.arrivedNow()) {
			bar.setColor(BossBar.Color.GREEN);
			bar.setPercent(1.0f);
			bar.setName(Text.literal("🏁 已到达目的地：" + snap.destNameZh()).formatted(Formatting.GREEN, Formatting.BOLD));
			sendActionBar(player, "本次导航已完成，祝您旅途愉快", nowMillis, true);
			return;
		}

		if (snap.paused()) {
			bar.setColor(BossBar.Color.WHITE);
			bar.setPercent(1.0f);
			bar.setName(Text.literal("⏸ 导航已暂停 · 目标：" + snap.destNameZh() + "（输入 /nav resume 继续）")
					.formatted(Formatting.GRAY));
			sendActionBar(player, "导航暂停中 · 点击聊天栏 [▶ 继续] 或输入 /nav resume", nowMillis, false);
			return;
		}

		String icon = turnIcon(snap.action(), snap.stage());
		String eta = formatEta(snap.remainingSec());
		String remDist = formatDistance(snap.remainingDistanceM());
		String title = icon + " " + snap.primaryTextZh() + "  §8|§r  §7剩余 " + remDist + " · 约 " + eta;

		bar.setName(Text.literal(title));
		bar.setColor(bossColorFor(snap));

		float progress = 1.0f;
		if (totalRouteDistanceM > 1.0) {
			double ratio = Math.max(0.0, Math.min(1.0, snap.remainingDistanceM() / totalRouteDistanceM));
			progress = (float) Math.max(0.02, ratio);
		}
		bar.setPercent(progress);

		String sec = snap.secondaryTextZh();
		if (sec != null && !sec.isBlank()) {
			sendActionBar(player, sec, nowMillis, false);
		}
	}

	public void clearBossBar(ServerPlayerEntity player) {
		if (player == null) {
			return;
		}
		ServerBossBar bar = bossBars.remove(player.getUuid());
		if (bar != null) {
			bar.removePlayer(player);
			bar.clearPlayers();
		}
		lastActionBars.remove(player.getUuid());
		lastActionBarMs.remove(player.getUuid());
	}

	public void onDisconnect(UUID playerId) {
		ServerBossBar bar = bossBars.remove(playerId);
		if (bar != null) {
			bar.clearPlayers();
		}
		clientHudFlags.remove(playerId);
		lastActionBars.remove(playerId);
		lastActionBarMs.remove(playerId);
	}

	/**
	 * Sends clickable chat control pills for quick one-click control without typing commands.
	 */
	public void sendControlPills(ServerPlayerEntity player, boolean paused, int activeIdx, int totalRoutes) {
		if (player == null) {
			return;
		}
		MutableText line = Text.literal("导航控制：").formatted(Formatting.GRAY);
		if (paused) {
			line.append(pill("[▶ 继续]", "/nav resume", "恢复当前导航指引", Formatting.GREEN));
		} else {
			line.append(pill("[⏸ 暂停]", "/nav pause", "暂时隐藏指引，保留当前路线", Formatting.YELLOW));
		}
		line.append(Text.literal(" "));
		if (totalRoutes > 1) {
			String switchHover = "当前第 " + (activeIdx + 1) + "/" + totalRoutes + " 条方案，点击切换下一条";
			line.append(pill("[🔀 换线]", "/nav switch", switchHover, Formatting.AQUA));
			line.append(Text.literal(" "));
		}
		line.append(pill("[⏹ 结束]", "/nav stop", "结束本次导航", Formatting.RED));
		player.sendMessage(line, false);
	}

	public static MutableText pill(String label, String runCommand, String hoverText, Formatting color) {
		return Text.literal(label).setStyle(
				Style.EMPTY
						.withColor(color)
						.withBold(true)
						.withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, runCommand))
						.withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Text.literal(hoverText)))
		);
	}

	/**
	 * Opens a clean read-only 6x9 Chest Navigation Menu for players without the client companion.
	 */
	public void openChestMenu(ServerPlayerEntity player, MenuActions actions, int page) {
		if (player == null || actions == null) {
			return;
		}
		List<StationExit> catalog = buildUniqueStationCatalog(actions.getGraph());
		int perPage = 27; // rows 3..5 (slots 18..44)
		int totalPages = Math.max(1, (catalog.size() + perPage - 1) / perPage);
		int safePage = Math.max(0, Math.min(page, totalPages - 1));

		SimpleInventory inv = new SimpleInventory(54);
		Map<Integer, Consumer<ServerPlayerEntity>> clickHandlers = new LinkedHashMap<>();

		NavPreferences prefs = actions.getPreferences(player.getUuid());
		HudStyle style = actions.getHudStyle(player.getUuid());
		boolean active = actions.isActive(player.getUuid());
		boolean paused = actions.isPaused(player.getUuid());
		List<NavRoute> routes = actions.getCandidateRoutes(player.getUuid());
		int activeIdx = actions.getActiveRouteIndex(player.getUuid());

		// ---- Row 1: Mode & Avoid Filters ----
		setButton(inv, clickHandlers, 0,
				prefs.profile() == TravelProfile.DRIVE_PLUS_TRANSIT ? Items.LIME_CONCRETE : Items.GRAY_CONCRETE,
				"🚗+🚇 开车 + 公共交通",
				List.of(prefs.profile() == TravelProfile.DRIVE_PLUS_TRANSIT ? "§a当前已选" : "§7点击切换为多方式联运"),
				p -> {
					actions.onSelectProfile(p, TravelProfile.DRIVE_PLUS_TRANSIT);
					openChestMenu(p, actions, safePage);
				});
		setButton(inv, clickHandlers, 1,
				prefs.profile() == TravelProfile.DRIVE_ONLY ? Items.CYAN_CONCRETE : Items.GRAY_CONCRETE,
				"🚗 纯开车",
				List.of(prefs.profile() == TravelProfile.DRIVE_ONLY ? "§b当前已选" : "§7仅规划机动车道与桥梁隧道"),
				p -> {
					actions.onSelectProfile(p, TravelProfile.DRIVE_ONLY);
					openChestMenu(p, actions, safePage);
				});
		setButton(inv, clickHandlers, 2,
				prefs.profile() == TravelProfile.WALK_ONLY ? Items.LIGHT_BLUE_CONCRETE : Items.GRAY_CONCRETE,
				"🚶 纯步行",
				List.of(prefs.profile() == TravelProfile.WALK_ONLY ? "§b当前已选" : "§7支持步道、天桥与近路"),
				p -> {
					actions.onSelectProfile(p, TravelProfile.WALK_ONLY);
					openChestMenu(p, actions, safePage);
				});
		setButton(inv, clickHandlers, 3,
				prefs.profile() == TravelProfile.WALK_PLUS_TRANSIT ? Items.EMERALD_BLOCK : Items.GRAY_CONCRETE,
				"🚶+🚇 步行 + 公共交通",
				List.of(prefs.profile() == TravelProfile.WALK_PLUS_TRANSIT ? "§a当前已选（最少走路）" : "§7步行接驳公交与轨道，尽量少走路"),
				p -> {
					actions.onSelectProfile(p, TravelProfile.WALK_PLUS_TRANSIT);
					openChestMenu(p, actions, safePage);
				});

		setButton(inv, clickHandlers, 4,
				prefs.avoidHsr() ? Items.RED_DYE : Items.LIME_DYE,
				prefs.avoidHsr() ? "✓ 不坐高铁" : "允许高铁",
				List.of("§7点击切换是否避开高铁线路"),
				p -> {
					actions.onToggleAvoid(p, "hsr");
					openChestMenu(p, actions, safePage);
				});
		setButton(inv, clickHandlers, 5,
				prefs.avoidAirplane() ? Items.RED_DYE : Items.LIME_DYE,
				prefs.avoidAirplane() ? "✓ 不坐飞机" : "允许飞机",
				List.of("§7点击切换是否避开定期航班"),
				p -> {
					actions.onToggleAvoid(p, "air");
					openChestMenu(p, actions, safePage);
				});
		setButton(inv, clickHandlers, 6,
				prefs.avoidMetro() ? Items.RED_DYE : Items.LIME_DYE,
				prefs.avoidMetro() ? "✓ 不坐地铁" : "允许地铁",
				List.of("§7勾选仅排除地铁，不影响公交线路"),
				p -> {
					actions.onToggleAvoid(p, "metro");
					openChestMenu(p, actions, safePage);
				});
		setButton(inv, clickHandlers, 7,
				prefs.fewerTransfers() ? Items.AMETHYST_SHARD : Items.QUARTZ,
				prefs.fewerTransfers() ? "✓ 少换乘优先" : "最快到达优先",
				List.of("§7点击切换换乘偏好"),
				p -> {
					actions.onToggleAvoid(p, "transfers");
					openChestMenu(p, actions, safePage);
				});
		setButton(inv, clickHandlers, 8,
				Items.SPYGLASS,
				"显示档位：" + styleLabel(style),
				List.of("§7点击切换：标准车载 / 极简观光 / 全景引导"),
				p -> {
					actions.onCycleStyle(p);
					openChestMenu(p, actions, safePage);
				});

		// ---- Row 2: Active Controls & Candidate Routes ----
		if (active) {
			setButton(inv, clickHandlers, 9,
					paused ? Items.LIME_WOOL : Items.YELLOW_WOOL,
					paused ? "▶ 继续导航" : "⏸ 暂停导航",
					List.of(paused ? "§7点击恢复引导" : "§7点击暂时隐藏指引，保留路线"),
					p -> {
						actions.onTogglePause(p);
						p.closeHandledScreen();
					});
			setButton(inv, clickHandlers, 10,
					Items.COMPASS,
					"🔀 切换备选路线",
					List.of("§7在当前候选方案间循环切换"),
					p -> {
						actions.onSwitchRoute(p, -1);
						openChestMenu(p, actions, safePage);
					});
			setButton(inv, clickHandlers, 11,
					Items.BARRIER,
					"⏹ 结束导航",
					List.of("§7清除当前导航路线与 3D 箭头"),
					p -> {
						actions.onStop(p);
						p.closeHandledScreen();
					});
		} else {
			inv.setStack(9, menuItem(Items.PAPER, "§e提示：快捷搜索任意地点",
					List.of("§7在聊天框输入 §f/nav <站名或路名>", "§7或点击下方热门车站立刻出发")));
		}

		for (int i = 0; i < Math.min(3, routes.size()); i++) {
			final int routeIdx = i;
			NavRoute r = routes.get(i);
			boolean selected = (i == activeIdx);
			setButton(inv, clickHandlers, 13 + i,
					selected ? Items.FILLED_MAP : Items.MAP,
					(selected ? "§a★ " : "§b") + "方案 " + (i + 1) + " · " + r.labelZh(),
					List.of(
							"§7" + r.summaryZh(),
							"§f总距离 " + formatDistance(r.totalDistanceM()) + " · 约 " + formatEta(r.totalDurationSec()),
							selected ? "§a正在使用此方案" : "§e点击切换为此方案"
					),
					p -> {
						actions.onSwitchRoute(p, routeIdx);
						p.closeHandledScreen();
					});
		}

		// ---- Rows 3..5: Curated Station Exit Directory ----
		int startIdx = safePage * perPage;
		for (int i = 0; i < perPage && (startIdx + i) < catalog.size(); i++) {
			StationExit ex = catalog.get(startIdx + i);
			List<String> lore = new ArrayList<>();
			if (!ex.roadHint().isEmpty()) {
				lore.add("§7位于：" + ex.roadHint());
			}
			lore.add("§7坐标：" + Math.round(ex.x()) + ", " + Math.round(ex.y()) + ", " + Math.round(ex.z()));
			lore.add("§a点击立刻导航至此");
			setButton(inv, clickHandlers, 18 + i, Items.POWERED_RAIL,
					"§f" + ex.displayLabelZh(), lore,
					p -> {
						p.closeHandledScreen();
						actions.onNavigateToExit(p, ex);
					});
		}

		// ---- Row 6: Pagination & Close ----
		if (safePage > 0) {
			setButton(inv, clickHandlers, 45, Items.ARROW, "◀ 上一页",
					List.of("§7第 " + (safePage + 1) + " / " + totalPages + " 页"),
					p -> openChestMenu(p, actions, safePage - 1));
		}
		inv.setStack(49, menuItem(Items.BOOK, "§b全城出行导航（第 " + (safePage + 1) + "/" + totalPages + " 页）",
				List.of("§7支持指令：§f/nav 鲤城站", "§7支持坐标：§f/nav 100 -500", "§7对着路牌 Shift+右键 也可快捷导航")));
		if (safePage + 1 < totalPages) {
			setButton(inv, clickHandlers, 53, Items.ARROW, "▶ 下一页",
					List.of("§7第 " + (safePage + 1) + " / " + totalPages + " 页"),
					p -> openChestMenu(p, actions, safePage + 1));
		}

		player.openHandledScreen(new SimpleNamedScreenHandlerFactory(
				(syncId, playerInv, p) -> new ReadOnlyNavChestHandler(syncId, playerInv, inv, clickHandlers),
				Text.literal("出行导航 · 路线与车站")
		));
	}

	private static List<StationExit> buildUniqueStationCatalog(NavGraph graph) {
		if (graph == null || graph.exits().isEmpty()) {
			return List.of();
		}
		// Keep one representative exit per station (prefer A1 / MAIN / C1), sorted alphabetically
		Map<String, StationExit> byStation = new LinkedHashMap<>();
		List<StationExit> sorted = new ArrayList<>(graph.exits());
		sorted.sort(Comparator.comparing(StationExit::stationNameZh).thenComparing(StationExit::exitCode));
		for (StationExit ex : sorted) {
			String key = ex.stationNameZh().isEmpty() ? ex.stationNameEn() : ex.stationNameZh();
			if (key.isEmpty()) continue;
			byStation.putIfAbsent(key, ex);
		}
		return new ArrayList<>(byStation.values());
	}

	private static void setButton(
			SimpleInventory inv,
			Map<Integer, Consumer<ServerPlayerEntity>> handlers,
			int slot,
			Item item,
			String title,
			List<String> lore,
			Consumer<ServerPlayerEntity> onClick
	) {
		inv.setStack(slot, menuItem(item, title, lore));
		handlers.put(slot, onClick);
	}

	private static ItemStack menuItem(Item item, String title, List<String> lore) {
		ItemStack stack = new ItemStack(item);
		NbtCompound nbt = stack.getOrCreateNbt();
		NbtCompound display = nbt.getCompound("display");
		display.putString("Name", Text.Serializer.toJson(
				Text.literal(title).setStyle(Style.EMPTY.withItalic(false))));
		if (lore != null && !lore.isEmpty()) {
			NbtList loreList = new NbtList();
			for (String line : lore) {
				loreList.add(NbtString.of(Text.Serializer.toJson(
						Text.literal(line).setStyle(Style.EMPTY.withItalic(false)))));
			}
			display.put("Lore", loreList);
		}
		nbt.put("display", display);
		return stack;
	}

	private void sendActionBar(ServerPlayerEntity player, String text, long nowMillis, boolean force) {
		UUID id = player.getUuid();
		String prev = lastActionBars.get(id);
		long prevMs = lastActionBarMs.getOrDefault(id, 0L);
		if (!force && text.equals(prev) && (nowMillis - prevMs) < 1500L) {
			return;
		}
		lastActionBars.put(id, text);
		lastActionBarMs.put(id, nowMillis);
		player.sendMessage(Text.literal(text).formatted(Formatting.AQUA), true);
	}

	private static BossBar.Color bossColorFor(NavGuidanceSnapshot snap) {
		if (snap.stage() == NavStage.ON_BOARD || snap.stage() == NavStage.WAITING_PLATFORM
				|| snap.stage() == NavStage.ENTERING_STATION) {
			return BossBar.Color.GREEN;
		}
		if (snap.action() != TurnAction.STRAIGHT && snap.distToNextTurnM() <= 35.0) {
			return BossBar.Color.YELLOW;
		}
		return BossBar.Color.BLUE;
	}

	public static String turnIcon(TurnAction action, NavStage stage) {
		if (action == null) return "⬆";
		return switch (action) {
			case STRAIGHT -> stage == NavStage.WALKING_DIRECT || stage == NavStage.WALKING_FROM_EXIT ? "🚶" : "⬆";
			case SLIGHT_LEFT, LEFT, SHARP_LEFT -> "↰";
			case SLIGHT_RIGHT, RIGHT, SHARP_RIGHT -> "↱";
			case U_TURN -> "↺";
			case RAMP_UP -> "↗";
			case TUNNEL_DOWN -> "↘";
			case ENTER_STATION -> "🚇";
			case BOARD_TRANSIT, TRANSFER_TRANSIT -> "🚆";
			case EXIT_STATION -> "🚶";
			case ARRIVE -> "🏁";
		};
	}

	public static String styleLabel(HudStyle style) {
		if (style == null) return "标准车载";
		return switch (style) {
			case STANDARD -> "标准车载";
			case MINIMAL -> "极简观光";
			case FULL -> "全景引导";
		};
	}

	public static String formatDistance(double meters) {
		if (meters < 1000.0) {
			return Math.max(0, Math.round(meters)) + "m";
		}
		return String.format("%.1fkm", meters / 1000.0);
	}

	public static String formatEta(double seconds) {
		long sec = Math.max(1L, Math.round(seconds));
		if (sec < 60L) {
			return sec + "秒";
		}
		long min = sec / 60L;
		long rem = sec % 60L;
		if (min >= 60L) {
			return (min / 60L) + "小时" + (min % 60L) + "分";
		}
		return rem >= 15L ? (min + "分" + rem + "秒") : (min + "分钟");
	}

	/**
	 * Read-only container screen handler that prevents taking/moving items and dispatches menu clicks.
	 */
	private static final class ReadOnlyNavChestHandler extends GenericContainerScreenHandler {
		private final Map<Integer, Consumer<ServerPlayerEntity>> handlers;

		ReadOnlyNavChestHandler(
				int syncId,
				PlayerInventory playerInventory,
				SimpleInventory inventory,
				Map<Integer, Consumer<ServerPlayerEntity>> handlers
		) {
			super(ScreenHandlerType.GENERIC_9X6, syncId, playerInventory, inventory, 6);
			this.handlers = handlers;
		}

		@Override
		public boolean canUse(PlayerEntity player) {
			return true;
		}

		@Override
		public ItemStack quickMove(PlayerEntity player, int slot) {
			return ItemStack.EMPTY;
		}

		@Override
		public void onSlotClick(int slotIndex, int button, SlotActionType actionType, PlayerEntity player) {
			if (slotIndex >= 0 && slotIndex < 54 && player instanceof ServerPlayerEntity sp) {
				Consumer<ServerPlayerEntity> action = handlers.get(slotIndex);
				if (action != null) {
					action.accept(sp);
				}
			}
			// Always sync inventory back so client never shows ghost stolen items
			this.sendContentUpdates();
		}
	}
}
