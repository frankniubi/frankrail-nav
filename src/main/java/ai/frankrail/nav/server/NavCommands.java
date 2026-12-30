package ai.frankrail.nav.server;

import ai.frankrail.nav.core.HudStyle;
import ai.frankrail.nav.core.NavSearch;
import ai.frankrail.nav.core.SearchCandidate;
import ai.frankrail.nav.core.TravelProfile;
import ai.frankrail.nav.net.DiskCachePruner;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;

import java.util.List;
import java.util.Locale;

/**
 * Full {@code /nav} command tree with tab-completion for destinations, modes, avoid flags, and HUD styles.
 */
public final class NavCommands {

	private static final List<String> AVOID_OPTIONS = List.of(
			"hsr", "air", "metro", "tram", "bus", "boat", "cable_car", "transfers"
	);
	private static final List<String> MODE_OPTIONS = List.of("drive", "walk", "transit", "walk_transit");
	private static final List<String> STYLE_OPTIONS = List.of("standard", "minimal", "full");
	private static final List<String> LABEL_OPTIONS = List.of("roads", "none");
	private static final List<String> CACHE_DAY_PRESETS = List.of("7", "14", "30", "90", "0");
	private static final List<String> CACHE_MB_PRESETS = List.of("64", "128", "256", "512", "0");

	private NavCommands() {
	}

	public static void register(CommandDispatcher<ServerCommandSource> dispatcher, PlayerNavManager manager) {
		SuggestionProvider<ServerCommandSource> destSuggestions = (ctx, builder) -> {
			String rem = builder.getRemaining().trim();
			ServerPlayerEntity p = ctx.getSource().getPlayer();
			double px = p != null ? p.getX() : 0.0;
			double pz = p != null ? p.getZ() : 0.0;
			List<SearchCandidate> hits = NavSearch.search(manager.getGraph(), rem, px, pz, 12);
			for (SearchCandidate c : hits) {
				if (!c.titleZh().isBlank()) {
					builder.suggest(c.titleZh());
				}
			}
			return builder.buildFuture();
		};

		dispatcher.register(
				CommandManager.literal("nav")
						// /nav -> open menu
						.executes(ctx -> {
							ServerPlayerEntity player = ctx.getSource().getPlayerOrThrow();
							manager.openNavigationMenu(player, "");
							return 1;
						})
						// /nav pause
						.then(CommandManager.literal("pause").executes(ctx -> {
							manager.pauseNavigation(ctx.getSource().getPlayerOrThrow());
							return 1;
						}))
						// /nav resume
						.then(CommandManager.literal("resume").executes(ctx -> {
							manager.resumeNavigation(ctx.getSource().getPlayerOrThrow());
							return 1;
						}))
						// /nav switch [1|2|3]
						.then(CommandManager.literal("switch")
								.executes(ctx -> {
									manager.switchRoute(ctx.getSource().getPlayerOrThrow(), -1);
									return 1;
								})
								.then(CommandManager.argument("index", IntegerArgumentType.integer(1, 3))
										.executes(ctx -> {
											int idx = IntegerArgumentType.getInteger(ctx, "index") - 1;
											manager.switchRoute(ctx.getSource().getPlayerOrThrow(), idx);
											return 1;
										})))
						// /nav stop
						.then(CommandManager.literal("stop").executes(ctx -> {
							manager.stopNavigation(ctx.getSource().getPlayerOrThrow());
							return 1;
						}))
						// /nav item
						.then(CommandManager.literal("item").executes(ctx -> {
							ServerPlayerEntity player = ctx.getSource().getPlayerOrThrow();
							if (NavItemHelper.giveNavItem(player)) {
								player.sendMessage(Text.literal("🧭 已领取「出行导航仪」，手持右键即可打开导航菜单。")
										.formatted(Formatting.AQUA), false);
							} else {
								player.sendMessage(Text.literal("🧭 背包中已有「出行导航仪」，直接手持右键即可使用。")
										.formatted(Formatting.GRAY), false);
							}
							return 1;
						}))
						// /nav avoid <hsr|air|metro|tram|bus|boat|cable_car|transfers>
						.then(CommandManager.literal("avoid")
								.then(CommandManager.argument("option", StringArgumentType.word())
										.suggests((ctx, builder) -> {
											for (String opt : AVOID_OPTIONS) builder.suggest(opt);
											return builder.buildFuture();
										})
										.executes(ctx -> {
											ServerPlayerEntity player = ctx.getSource().getPlayerOrThrow();
											String opt = StringArgumentType.getString(ctx, "option");
											manager.toggleAvoidPreference(ctx.getSource().getServer(), player, opt);
											return 1;
										})))
						// /nav mode <drive|walk|transit>
						.then(CommandManager.literal("mode")
								.then(CommandManager.argument("mode", StringArgumentType.word())
										.suggests((ctx, builder) -> {
											for (String opt : MODE_OPTIONS) builder.suggest(opt);
											return builder.buildFuture();
										})
										.executes(ctx -> {
											ServerPlayerEntity player = ctx.getSource().getPlayerOrThrow();
											String raw = StringArgumentType.getString(ctx, "mode").toLowerCase(Locale.ROOT);
											TravelProfile profile = switch (raw) {
												case "drive" -> TravelProfile.DRIVE_ONLY;
												case "walk" -> TravelProfile.WALK_ONLY;
												case "transit" -> TravelProfile.DRIVE_PLUS_TRANSIT;
												case "walk_transit", "least_walk", "walk_plus_transit" -> TravelProfile.WALK_PLUS_TRANSIT;
												default -> null;
											};
											if (profile == null) {
												player.sendMessage(Text.literal("可选出行模式：drive（纯开车）/ walk（纯步行）/ transit（驾车+公交）/ walk_transit（步行+公交）")
														.formatted(Formatting.YELLOW), false);
												return 0;
											}
											manager.setTravelProfile(ctx.getSource().getServer(), player, profile);
											return 1;
										})))
						// /nav style <standard|minimal|full>
						.then(CommandManager.literal("style")
								.then(CommandManager.argument("style", StringArgumentType.word())
										.suggests((ctx, builder) -> {
											for (String opt : STYLE_OPTIONS) builder.suggest(opt);
											return builder.buildFuture();
										})
										.executes(ctx -> {
											ServerPlayerEntity player = ctx.getSource().getPlayerOrThrow();
											String raw = StringArgumentType.getString(ctx, "style").toLowerCase(Locale.ROOT);
											HudStyle style = switch (raw) {
												case "standard" -> HudStyle.STANDARD;
												case "minimal" -> HudStyle.MINIMAL;
												case "full" -> HudStyle.FULL;
												default -> null;
											};
											if (style == null) {
												player.sendMessage(Text.literal("可选显示档位：standard（标准车载）/ minimal（极简观光）/ full（全景引导）")
														.formatted(Formatting.YELLOW), false);
												return 0;
											}
											manager.setHudStyle(player, style);
											return 1;
										})))
						// /nav labels <roads|none>
						.then(CommandManager.literal("labels")
								.then(CommandManager.argument("mode", StringArgumentType.word())
										.suggests((ctx, builder) -> {
											for (String opt : LABEL_OPTIONS) builder.suggest(opt);
											return builder.buildFuture();
										})
										.executes(ctx -> {
											ServerPlayerEntity player = ctx.getSource().getPlayerOrThrow();
											String raw = StringArgumentType.getString(ctx, "mode").toLowerCase(Locale.ROOT);
											if (!"roads".equals(raw) && !"road".equals(raw) && !"on".equals(raw)
													&& !"none".equals(raw) && !"off".equals(raw)) {
												player.sendMessage(Text.literal("可选地图标注：roads（显示路名）/ none（不显示）")
														.formatted(Formatting.YELLOW), false);
												return 0;
											}
											manager.setMapLabelMode(player, raw);
											return 1;
										})))
						// /nav cache [status|prune|clear|days <n>|mb <n>|server ...|<maxMb> [<maxDays>]]
						.then(CommandManager.literal("cache")
								.executes(ctx -> executeCacheStatus(ctx.getSource(), manager))
								.then(CommandManager.literal("status")
										.executes(ctx -> executeCacheStatus(ctx.getSource(), manager)))
								.then(CommandManager.literal("prune")
										.executes(ctx -> {
											ServerCommandSource src = ctx.getSource();
											if (src.hasPermissionLevel(2)) {
												executeServerCachePrune(src, manager);
											}
											ServerPlayerEntity p = src.getPlayer();
											if (p != null) {
												manager.sendClientCacheCommand(p, "prune", null);
											}
											return 1;
										}))
								.then(CommandManager.literal("clear")
										.executes(ctx -> {
											ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
											manager.sendClientCacheCommand(p, "clear", null);
											return 1;
										}))
								.then(CommandManager.literal("days")
										.then(CommandManager.argument("days", IntegerArgumentType.integer(0, 3650))
												.suggests((ctx, builder) -> {
													for (String s : CACHE_DAY_PRESETS) builder.suggest(s);
													return builder.buildFuture();
												})
												.executes(ctx -> {
													ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
													int days = IntegerArgumentType.getInteger(ctx, "days");
													manager.sendClientCacheCommand(p, "set_days", days);
													return 1;
												})))
								.then(CommandManager.literal("mb")
										.then(CommandManager.argument("mb", IntegerArgumentType.integer(0, 65536))
												.suggests((ctx, builder) -> {
													for (String s : CACHE_MB_PRESETS) builder.suggest(s);
													return builder.buildFuture();
												})
												.executes(ctx -> {
													ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
													int mb = IntegerArgumentType.getInteger(ctx, "mb");
													manager.sendClientCacheCommand(p, "set_mb", mb);
													return 1;
												})))
								.then(CommandManager.literal("server")
										.requires(src -> src.hasPermissionLevel(2))
										.then(CommandManager.literal("status")
												.executes(ctx -> executeServerCacheStatus(ctx.getSource(), manager)))
										.then(CommandManager.literal("prune")
												.executes(ctx -> executeServerCachePrune(ctx.getSource(), manager)))
										.then(CommandManager.literal("maxmb")
												.then(CommandManager.argument("mb", IntegerArgumentType.integer(0, 65536))
														.executes(ctx -> {
															int mb = IntegerArgumentType.getInteger(ctx, "mb");
															return executeServerCacheUpdate(ctx.getSource(), manager, mb, null);
														})))
										.then(CommandManager.literal("maxdays")
												.then(CommandManager.argument("days", IntegerArgumentType.integer(0, 3650))
														.executes(ctx -> {
															int days = IntegerArgumentType.getInteger(ctx, "days");
															return executeServerCacheUpdate(ctx.getSource(), manager, null, days);
														}))))
								.then(CommandManager.argument("maxMb", IntegerArgumentType.integer(0, 65536))
										.requires(src -> src.hasPermissionLevel(2))
										.executes(ctx -> {
											int mb = IntegerArgumentType.getInteger(ctx, "maxMb");
											return executeServerCacheUpdate(ctx.getSource(), manager, mb, null);
										})
										.then(CommandManager.argument("maxDays", IntegerArgumentType.integer(0, 3650))
												.executes(ctx -> {
													int mb = IntegerArgumentType.getInteger(ctx, "maxMb");
													int days = IntegerArgumentType.getInteger(ctx, "maxDays");
													return executeServerCacheUpdate(ctx.getSource(), manager, mb, days);
												}))))
						// /nav reload (OP level 2)
						.then(CommandManager.literal("reload")
								.requires(src -> src.hasPermissionLevel(2))
								.executes(ctx -> {
									String summary = manager.reloadGraphAndLiveTransit(ctx.getSource().getServer());
									ctx.getSource().sendFeedback(
											() -> Text.literal("✔ 已重新加载全城导航数据：" + summary).formatted(Formatting.GREEN),
											true);
									return 1;
								}))
						// /nav <x> <z>  and  /nav <x> <y> <z>
						.then(CommandManager.argument("x", DoubleArgumentType.doubleArg(-100000, 100000))
								.then(CommandManager.argument("second", DoubleArgumentType.doubleArg(-100000, 100000))
										.executes(ctx -> {
											ServerPlayerEntity player = ctx.getSource().getPlayerOrThrow();
											double x = DoubleArgumentType.getDouble(ctx, "x");
											double z = DoubleArgumentType.getDouble(ctx, "second");
											double y = player.getY();
											manager.startNavigationToCoords(
													ctx.getSource().getServer(), player, x, y, z,
													String.format(Locale.ROOT, "坐标 (%.0f, %.0f)", x, z), 0, false);
											return 1;
										})
										.then(CommandManager.argument("z", DoubleArgumentType.doubleArg(-100000, 100000))
												.executes(ctx -> {
													ServerPlayerEntity player = ctx.getSource().getPlayerOrThrow();
													double x = DoubleArgumentType.getDouble(ctx, "x");
													double y = DoubleArgumentType.getDouble(ctx, "second");
													double z = DoubleArgumentType.getDouble(ctx, "z");
													manager.startNavigationToCoords(
															ctx.getSource().getServer(), player, x, y, z,
															String.format(Locale.ROOT, "坐标 (%.0f, %.0f, %.0f)", x, y, z), 0, false);
													return 1;
												}))))
						// /nav <目的地> (greedy Chinese/English/Pinyin search)
						.then(CommandManager.argument("destination", StringArgumentType.greedyString())
								.suggests(destSuggestions)
								.executes(ctx -> {
									ServerPlayerEntity player = ctx.getSource().getPlayerOrThrow();
									String query = StringArgumentType.getString(ctx, "destination");
									manager.startNavigationByQuery(ctx.getSource().getServer(), player, query);
									return 1;
								}))
		);
	}

	private static int executeCacheStatus(ServerCommandSource src, PlayerNavManager manager) {
		if (src.hasPermissionLevel(2)) {
			executeServerCacheStatus(src, manager);
		}
		ServerPlayerEntity p = src.getPlayer();
		if (p != null) {
			manager.sendClientCacheCommand(p, "status", null);
		}
		return 1;
	}

	private static int executeServerCacheStatus(ServerCommandSource src, PlayerNavManager manager) {
		UnifiedSyncServer.ServerCacheStatus st = manager.syncServer().getCacheStatus();
		String daysStr = st.tileMaxAgeDays() <= 0 ? "永不过期" : (st.tileMaxAgeDays() + "天");
		String mbStr = st.maxSyncDiskMb() <= 0 ? "不限" : (st.maxSyncDiskMb() + " MB");
		double usedMb = st.regionBytes() / (1024.0 * 1024.0);
		String msg = String.format(Locale.ROOT,
				"🗺 服务器地图缓存：%d 个区块（%.1f MB）· 有效期：%s · 上限：%s",
				st.regionTileCount(), usedMb, daysStr, mbStr);
		src.sendFeedback(() -> Text.literal(msg).formatted(Formatting.AQUA), false);
		return 1;
	}

	private static int executeServerCachePrune(ServerCommandSource src, PlayerNavManager manager) {
		DiskCachePruner.PruneResult res = manager.syncServer().pruneSyncCache(true);
		double freedMb = res.bytesFreed() / (1024.0 * 1024.0);
		double remMb = res.remainingBytes() / (1024.0 * 1024.0);
		String msg = String.format(Locale.ROOT,
				"✔ 服务器地图缓存已整理：清理 %d 项（释放 %.1f MB），当前保留 %d 个区块（%.1f MB）",
				res.totalDeleted(), freedMb, res.remainingRegionFiles(), remMb);
		src.sendFeedback(() -> Text.literal(msg).formatted(Formatting.GREEN), true);
		return 1;
	}

	private static int executeServerCacheUpdate(ServerCommandSource src, PlayerNavManager manager,
	                                            Integer maxMb, Integer maxDays) {
		DiskCachePruner.PruneResult res = manager.syncServer().updateCacheLimits(maxMb, maxDays);
		UnifiedSyncServer.ServerCacheStatus st = manager.syncServer().getCacheStatus();
		String daysStr = st.tileMaxAgeDays() <= 0 ? "永不过期" : (st.tileMaxAgeDays() + "天");
		String mbStr = st.maxSyncDiskMb() <= 0 ? "不限" : (st.maxSyncDiskMb() + " MB");
		double freedMb = res.bytesFreed() / (1024.0 * 1024.0);
		String msg = String.format(Locale.ROOT,
				"✔ 服务器地图缓存策略已更新（有效期：%s · 上限：%s），本次整理清理 %d 项（释放 %.1f MB）",
				daysStr, mbStr, res.totalDeleted(), freedMb);
		src.sendFeedback(() -> Text.literal(msg).formatted(Formatting.GREEN), true);
		return 1;
	}
}
