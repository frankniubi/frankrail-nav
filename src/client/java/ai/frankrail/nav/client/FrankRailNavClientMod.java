package ai.frankrail.nav.client;

import ai.frankrail.nav.client.hud.HudFonts;
import ai.frankrail.nav.client.hud.MtrScreenControls;
import ai.frankrail.nav.core.NavTextFormatter;
import ai.frankrail.nav.net.NavClientProtocolHelper;
import ai.frankrail.nav.net.NavNetworking;
import com.google.gson.JsonObject;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ObjectShare;
import net.minecraft.client.MinecraftClient;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Fabric 1.20.1 Client Entrypoint for FrankRail Navigation ({@code frankrail_nav}).
 *
 * <p>Wires:
 * <ul>
 *   <li>Zero-conflict keybindings ({@code J}, {@code ,}, {@code .}, {@code \})</li>
 *   <li>S2C packet receivers ({@code S2C_NAV_STATE}, {@code S2C_SYNC_HELLO}, {@code S2C_BLOB_CHUNK}, {@code S2C_NAV_DELTA})</li>
 *   <li>Join handshake ({@code client_hud=true}) and disconnect cleanup</li>
 *   <li>Client tick polling &amp; frame-smooth local {@code NavSession} interpolation</li>
 *   <li>Top-Center pure-{@code DrawContext} {@link NavHudOverlay}</li>
 *   <li>VoxelMap {@link ObjectShare} bridge ({@code frankrail_nav:state} &amp; {@code frankrail_nav:action})</li>
 * </ul>
 */
public final class FrankRailNavClientMod implements ClientModInitializer {

    private static final Logger LOGGER = LoggerFactory.getLogger("frankrail_nav/client");

    public static final String SHARE_STATE_KEY = "frankrail_nav:state";
    public static final String SHARE_ACTION_KEY = "frankrail_nav:action";

    @Override
    public void onInitializeClient() {
        ClientNavState state = ClientNavState.get();
        state.initialize();
        HudFonts.start();
        MtrScreenControls.register(state);

        // 1. Register zero-conflict keybindings
        NavKeybinds.register();

        // 2. Register Fabric ObjectShare interop with VoxelMap (zero jar coupling)
        ObjectShare share = FabricLoader.getInstance().getObjectShare();
        Supplier<Map<String, Object>> stateSupplier = state::buildObjectShareState;
        Consumer<Map<String, Object>> actionConsumer = state::handleVoxelMapAction;
        Consumer<int[]> regionRequester = state.syncManager()::requestRegions;
        share.put(SHARE_STATE_KEY, stateSupplier);
        share.put(SHARE_ACTION_KEY, actionConsumer);
        share.put(ClientUnifiedSyncManager.SHARE_REQUEST_REGIONS, regionRequester);

        // 3. Register S2C packet receivers
        ClientPlayNetworking.registerGlobalReceiver(NavNetworking.S2C_NAV_STATE, (client, handler, buf, responseSender) -> {
            JsonObject payload = NavNetworking.decodeNavState(buf);
            client.execute(() -> state.onServerNavState(payload));
        });

        ClientPlayNetworking.registerGlobalReceiver(NavNetworking.S2C_SYNC_HELLO, (client, handler, buf, responseSender) -> {
            NavNetworking.SyncHello hello = NavNetworking.decodeSyncHello(buf);
            client.execute(() -> state.onSyncHelloReceived(hello));
        });

        ClientPlayNetworking.registerGlobalReceiver(NavNetworking.S2C_BLOB_CHUNK, (client, handler, buf, responseSender) -> {
            NavNetworking.BlobChunk chunk = NavNetworking.decodeBlobChunk(buf);
            // Chunk assembly is thread-safe and offloads decoding/disk I/O to worker pool
            state.syncManager().onBlobChunk(chunk);
        });

        ClientPlayNetworking.registerGlobalReceiver(NavNetworking.S2C_NAV_DELTA, (client, handler, buf, responseSender) -> {
            JsonObject delta = NavNetworking.decodeDelta(buf);
            client.execute(() -> state.onServerDelta(delta));
        });

        // 4. Send client_hud=true hello on join & clean up state on disconnect
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) ->
                client.execute(state::sendClientHello));

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) ->
                client.execute(state::onDisconnect));

        // 5. Client tick: keybind handling, local NavSession interpolation, and proximity tile sync
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.player == null || client.world == null) {
                return;
            }
            if (client.currentScreen == null) {
                if (NavKeybinds.consumeOpenMenu()) {
                    client.setScreen(new NavMainScreen());
                }
                if (NavKeybinds.consumeTogglePause()) {
                    state.togglePause();
                }
                if (NavKeybinds.consumeSwitchRoute()) {
                    state.cycleAlternateRoute();
                }
                if (NavKeybinds.consumeStopNav()) {
                    state.stopNavigation();
                }
            }
            state.onClientTick(client);
        });

        // 6. Pure DrawContext Top-Center Turn HUD + HK MTR Strip Map + 3D Platform Signpost + Road Mini-Map
        HudRenderCallback.EVENT.register(PlatformBeaconRenderer::renderHud);
        HudRenderCallback.EVENT.register(NavHudOverlay::render);
        HudRenderCallback.EVENT.register(MtrStripMapRenderer::render);
        HudRenderCallback.EVENT.register(NavMiniMapOverlay::render);
        WorldRenderEvents.START.register(context -> state.localizeVirtual3dGuides(MinecraftClient.getInstance()));
        WorldRenderEvents.LAST.register(PlatformBeaconRenderer::captureCamera);

        // 7. Native client-side /navstrip <top|corner|hide|off|transparency <0-80>> command
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                dispatcher.register(ClientCommandManager.literal("navstrip")
                        .executes(ctx -> {
                            String transText = Text.translatable("screen.frankrail_nav.stripmap.transparency",
                                    state.stripMapTransparencyValue()).getString();
                            ctx.getSource().sendFeedback(Text.translatable("message.frankrail_nav.stripmap_usage",
                                    state.stripMapPositionName(), transText).formatted(Formatting.AQUA));
                            return 1;
                        })
                        .then(ClientCommandManager.literal("top").executes(ctx -> {
                            state.setStripMapPosition("TOP_HORIZONTAL", true);
                            ClientNavState.playUiCue(MinecraftClient.getInstance(), 1.15f, 0.35f);
                            return 1;
                        }))
                        .then(ClientCommandManager.literal("corner").executes(ctx -> {
                            state.setStripMapPosition("BOTTOM_RIGHT", true);
                            ClientNavState.playUiCue(MinecraftClient.getInstance(), 1.15f, 0.35f);
                            return 1;
                        }))
                        .then(ClientCommandManager.literal("hide").executes(ctx -> {
                            state.setStripMapPosition("OFF", true);
                            ClientNavState.playUiCue(MinecraftClient.getInstance(), 1.0f, 0.35f);
                            return 1;
                        }))
                        .then(ClientCommandManager.literal("off").executes(ctx -> {
                            state.setStripMapPosition("OFF", true);
                            ClientNavState.playUiCue(MinecraftClient.getInstance(), 1.0f, 0.35f);
                            return 1;
                        }))
                        .then(ClientCommandManager.literal("transparency")
                                .executes(ctx -> {
                                    String transText = Text.translatable("screen.frankrail_nav.stripmap.transparency",
                                            state.stripMapTransparencyValue()).getString();
                                    ctx.getSource().sendFeedback(Text.translatable("message.frankrail_nav.stripmap_usage",
                                            state.stripMapPositionName(), transText).formatted(Formatting.AQUA));
                                    return 1;
                                })
                                .then(ClientCommandManager.argument("percent", IntegerArgumentType.integer(0, 80))
                                        .suggests((ctx, builder) -> {
                                            for (String s : new String[]{"0", "15", "30", "45", "60", "80"}) {
                                                if (s.startsWith(builder.getRemaining())) {
                                                    builder.suggest(s);
                                                }
                                            }
                                            return builder.buildFuture();
                                        })
                                        .executes(ctx -> {
                                            int pct = IntegerArgumentType.getInteger(ctx, "percent");
                                            state.setStripMapTransparency(pct, true);
                                            ClientNavState.playUiCue(MinecraftClient.getInstance(), 1.15f, 0.35f);
                                            return 1;
                                        })))
                        .then(ClientCommandManager.argument("mode", StringArgumentType.word()).executes(ctx -> {
                            String arg = StringArgumentType.getString(ctx, "mode");
                            String low = arg.toLowerCase(Locale.ROOT);
                            if ("top".equals(low) || "top_horizontal".equals(low)
                                    || "corner".equals(low) || "bottom_right".equals(low)
                                    || "hide".equals(low) || "hidden".equals(low) || "隐藏".equals(low)
                                    || "off".equals(low) || "none".equals(low)) {
                                state.setStripMapPosition(arg, true);
                                ClientNavState.playUiCue(MinecraftClient.getInstance(), 1.15f, 0.35f);
                            } else {
                                String transText = Text.translatable("screen.frankrail_nav.stripmap.transparency",
                                        state.stripMapTransparencyValue()).getString();
                                ctx.getSource().sendFeedback(Text.translatable("message.frankrail_nav.stripmap_usage",
                                        state.stripMapPositionName(), transText).formatted(Formatting.YELLOW));
                            }
                            return 1;
                        }))));

        // 8. Instant client-side /nav labels <roads|none> shortcut (works offline & online with zero roundtrip)
        ClientSendMessageEvents.ALLOW_COMMAND.register(command -> handleClientCommandShortcut(command, state));

        // 8. P1-9: Intercept repetitive server Chinese re-plan failure chat and show one localized toast
        ClientReceiveMessageEvents.ALLOW_GAME.register((message, overlay) -> {
            if (!overlay && message != null) {
                String raw = message.getString();
                if (NavTextFormatter.isServerReplanFailureChat(raw)) {
                    state.onServerReplanFailureChat(raw);
                    return false;
                }
            }
            return true;
        });

        LOGGER.info("FrankRail Navigation client initialized");
    }

    private static boolean handleClientCommandShortcut(String rawCommand, ClientNavState state) {
        if (rawCommand == null) {
            return true;
        }
        String trimmed = rawCommand.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("nav mode ") || lower.startsWith("nav avoid ") || lower.startsWith("nav style ")) {
            state.ensurePrefsSyncedToServer();
            state.applyChatPrefCommand(trimmed);
            return true;
        }
        if (NavClientProtocolHelper.isNavRoutingCommand(trimmed)) {
            state.ensurePrefsSyncedToServer();
            return true;
        }
        if (!lower.equals("nav labels") && !lower.startsWith("nav labels ")) {
            return true;
        }
        String[] parts = trimmed.split("\\s+");
        MinecraftClient mc = MinecraftClient.getInstance();
        if (parts.length < 3) {
            String cur = state.isShowingRoadLabels()
                    ? Text.translatable("screen.frankrail_nav.labels.roads").getString()
                    : Text.translatable("screen.frankrail_nav.labels.none").getString();
            if (mc != null && mc.player != null) {
                mc.player.sendMessage(Text.translatable("message.frankrail_nav.labels_usage", cur)
                        .formatted(Formatting.AQUA), false);
            }
            return false;
        }
        String arg = parts[2].toLowerCase(Locale.ROOT);
        if ("roads".equals(arg) || "road".equals(arg) || "on".equals(arg) || "none".equals(arg) || "off".equals(arg)) {
            state.setMapLabelMode(arg, true);
            ClientNavState.playUiCue(mc, 1.15f, 0.35f);
            if (mc != null && mc.player != null) {
                boolean showRoads = state.isShowingRoadLabels();
                mc.player.sendMessage(Text.translatable(showRoads
                        ? "message.frankrail_nav.labels_roads"
                        : "message.frankrail_nav.labels_none").formatted(Formatting.GREEN), false);
            }
            return false;
        }
        if (mc != null && mc.player != null) {
            String cur = state.isShowingRoadLabels()
                    ? Text.translatable("screen.frankrail_nav.labels.roads").getString()
                    : Text.translatable("screen.frankrail_nav.labels.none").getString();
            mc.player.sendMessage(Text.translatable("message.frankrail_nav.labels_usage", cur)
                    .formatted(Formatting.YELLOW), false);
        }
        return false;
    }
}
