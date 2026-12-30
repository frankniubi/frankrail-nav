package ai.frankrail.nav.server;

import ai.frankrail.nav.net.NavNetworking;
import ai.frankrail.nav.sign.WorldSignReader;
import com.google.gson.JsonObject;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerEntityWorldChangeEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.item.ItemStack;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.TypedActionResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;

/**
 * Main Fabric server/common entrypoint for {@code frankrail_nav}.
 */
public final class FrankRailNavMod implements ModInitializer {

	private static final Logger LOGGER = LoggerFactory.getLogger("frankrail_nav");

	private UnifiedSyncServer syncServer;
	private PlayerNavManager navManager;

	@Override
	public void onInitialize() {
		Path configDir = FabricLoader.getInstance().getConfigDir().resolve("frankrail_nav");
		this.syncServer = new UnifiedSyncServer(configDir);
		LiveMtrBridge mtrBridge = new LiveMtrBridge();
		Packet3dGuideSender guideSender = new Packet3dGuideSender();
		FallbackServerUi fallbackUi = new FallbackServerUi();
		this.navManager = new PlayerNavManager(configDir, syncServer, mtrBridge, guideSender, fallbackUi);

		// 1. C2S_NAV_COMMAND receiver
		ServerPlayNetworking.registerGlobalReceiver(
				NavNetworking.C2S_NAV_COMMAND,
				(server, player, handler, buf, responseSender) -> {
					JsonObject cmd = NavNetworking.decodeCommand(buf);
					server.execute(() -> navManager.handleClientCommand(server, player, cmd));
				}
		);

		// 2. /nav command tree
		CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
				NavCommands.register(dispatcher, navManager));

		// 3. Shift + Right-Click on any of the 9 supported sign families (zero interference otherwise!)
		UseBlockCallback.EVENT.register((player, world, hand, hitResult) -> {
			if (world.isClient() || hand != Hand.MAIN_HAND || !player.isSneaking()) {
				return ActionResult.PASS;
			}
			if (!(player instanceof ServerPlayerEntity sp)) {
				return ActionResult.PASS;
			}
			var pos = hitResult.getBlockPos();
			if (!WorldSignReader.isPotentialSignBlock(world.getBlockState(pos), world.getBlockEntity(pos))) {
				return ActionResult.PASS;
			}
			boolean handled = navManager.handleSignShiftInteract(sp.getServer(), sp, pos);
			return handled ? ActionResult.SUCCESS : ActionResult.PASS;
		});

		// 4. Adventure-safe right-click on 「出行导航仪」 compass item
		UseItemCallback.EVENT.register((player, world, hand) -> {
			ItemStack stack = player.getStackInHand(hand);
			if (!NavItemHelper.isNavItem(stack)) {
				return TypedActionResult.pass(stack);
			}
			if (!world.isClient() && player instanceof ServerPlayerEntity sp) {
				navManager.openNavigationMenu(sp, "");
			}
			return TypedActionResult.success(stack);
		});

		// 5. Server lifecycle, 4-Hz nav tick + rate-limited blob streaming tick
		ServerLifecycleEvents.SERVER_STARTED.register(server -> {
			syncServer.start();
			navManager.start(server);
		});

		ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
			navManager.stop();
			syncServer.stop();
		});

		ServerTickEvents.END_SERVER_TICK.register(server -> {
			syncServer.tick(server);
			navManager.onServerTick(server);
		});

		// 6. Player join, world change & disconnect cleanup
		ServerPlayConnectionEvents.JOIN.register((handler, sender, server) ->
				navManager.onPlayerJoin(handler.getPlayer(), server));

		ServerEntityWorldChangeEvents.AFTER_PLAYER_CHANGE_WORLD.register((player, origin, destination) ->
				navManager.onPlayerWorldChange(player, player.getServer()));

		ServerPlayConnectionEvents.DISCONNECT.register((handler, server) ->
				navManager.onPlayerDisconnect(handler.getPlayer()));

		LOGGER.info("FrankRail Navigation mod initialized (id={})", NavNetworking.MOD_ID);
	}
}
