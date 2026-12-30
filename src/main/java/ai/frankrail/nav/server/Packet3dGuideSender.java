package ai.frankrail.nav.server;

import net.minecraft.entity.EntityType;
import net.minecraft.entity.data.DataTracker;
import net.minecraft.entity.decoration.DisplayEntity;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtFloat;
import net.minecraft.nbt.NbtList;
import net.minecraft.network.packet.s2c.play.EntitiesDestroyS2CPacket;
import net.minecraft.network.packet.s2c.play.EntitySpawnS2CPacket;
import net.minecraft.network.packet.s2c.play.EntityTrackerUpdateS2CPacket;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Style;
import net.minecraft.text.Text;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-player isolated 3D world guidance renderer using vanilla {@code TEXT_DISPLAY} packets.
 *
 * <p>Zero real entities are added to the server world: every spawn, metadata update, and destroy
 * packet uses reserved negative virtual entity IDs and is sent exclusively through
 * {@code player.networkHandler.sendPacket(...)}, guaranteeing zero visibility to other players
 * and instant cleanup on pause, stop, arrival, or disconnect.
 */
public final class Packet3dGuideSender {

	/** Reserved negative virtual ID base (guaranteed never to collide with server entity IDs). */
	public static final int VIRTUAL_ID_BASE = -910_000;
	public static final int MAX_ENTITIES_PER_PLAYER = 24;

	private static final int BG_CHEVRON = 0x55061820;
	private static final int BG_TURN_LABEL = 0xAA1F1505;
	private static final int BG_PORTAL_BEACON = 0xBB091826;

	private final Map<UUID, int[]> activeIds = new ConcurrentHashMap<>();

	public record DisplaySpec(
			int virtualId,
			double x,
			double y,
			double z,
			float yawDeg,
			String text,
			int rgbColor,
			boolean bold,
			float scale,
			int backgroundArgb,
			String billboardMode,
			boolean seeThrough
	) {
	}

	/**
	 * Pure-Java layout builder producing virtual {@link DisplaySpec} markers for a single frame.
	 * Testable headless without a running Minecraft server.
	 */
	public static List<DisplaySpec> buildDisplaySpecs(
			boolean active,
			boolean paused,
			boolean hideRoadChevrons,
			boolean minimalStyle,
			int maxChevrons,
			List<double[]> upcomingChevrons,
			double[] turnHighlightXyz,
			String turnHighlightLabel,
			double[] portalBeaconXyz,
			String portalBeaconLabel,
			int accentRgb
	) {
		if (!active || paused) {
			return List.of();
		}
		List<DisplaySpec> specs = new ArrayList<>();
		int nextId = VIRTUAL_ID_BASE;

		// 1. Road chevrons at y + 1.7 (skipped in MINIMAL style or when ON_BOARD)
		if (!hideRoadChevrons && !minimalStyle && upcomingChevrons != null) {
			int limit = Math.min(Math.max(0, maxChevrons), MAX_ENTITIES_PER_PLAYER - 4);
			int emitted = 0;
			for (double[] c : upcomingChevrons) {
				if (c == null || c.length < 6 || emitted >= limit) {
					break;
				}
				double cx = c[0];
				double cy = c[1] + 1.7;
				double cz = c[2];
				float yaw = (float) c[3];
				boolean isTurn = c[4] >= 0.5;
				int color = ((int) c[5]) & 0xFFFFFF;
				if (color == 0) {
					color = isTurn ? 0xFFB020 : 0x2EE6D6;
				}
				String glyph = isTurn ? "❯❯" : "❯";
				float scale = isTurn ? 1.85f : 1.45f;
				specs.add(new DisplaySpec(
						nextId--, cx, cy, cz, yaw,
						glyph, color, true, scale,
						isTurn ? BG_TURN_LABEL : BG_CHEVRON,
						"vertical", false
				));
				emitted++;
			}
		}

		// 2. Upcoming amber junction turn floater (shown in STANDARD, MINIMAL, FULL)
		if (!hideRoadChevrons && turnHighlightXyz != null && turnHighlightXyz.length >= 3
				&& turnHighlightLabel != null && !turnHighlightLabel.isBlank()
				&& specs.size() < MAX_ENTITIES_PER_PLAYER - 2) {
			specs.add(new DisplaySpec(
					nextId--,
					turnHighlightXyz[0], turnHighlightXyz[1] + 2.45, turnHighlightXyz[2],
					0f,
					turnHighlightLabel,
					0xFFBF3C, true, 1.35f,
					BG_TURN_LABEL,
					"center", false
			));
		}

		// 3. Station exit / destination vertical marker beacon (shown in all styles)
		if (portalBeaconXyz != null && portalBeaconXyz.length >= 3
				&& portalBeaconLabel != null && !portalBeaconLabel.isBlank()
				&& specs.size() < MAX_ENTITIES_PER_PLAYER - 1) {
			int beaconColor = (accentRgb & 0xFFFFFF) != 0 ? (accentRgb & 0xFFFFFF) : 0x38D9A9;
			specs.add(new DisplaySpec(
					nextId--,
					portalBeaconXyz[0], portalBeaconXyz[1] + 2.9, portalBeaconXyz[2],
					0f,
					portalBeaconLabel,
					beaconColor, true, 1.55f,
					BG_PORTAL_BEACON,
					"center", true
			));
			specs.add(new DisplaySpec(
					nextId--,
					portalBeaconXyz[0], portalBeaconXyz[1] + 1.85, portalBeaconXyz[2],
					0f,
					"▼\n┃",
					beaconColor, true, 1.45f,
					0x00000000,
					"vertical", false
			));
		}

		return specs;
	}

	/**
	 * Replaces the virtual 3D guidance entities currently visible to {@code player}.
	 */
	public void sendGuides(ServerPlayerEntity player, List<DisplaySpec> specs) {
		if (player == null || player.networkHandler == null) {
			return;
		}
		clear(player);
		if (specs == null || specs.isEmpty()) {
			return;
		}
		int[] spawned = new int[specs.size()];
		for (int i = 0; i < specs.size(); i++) {
			DisplaySpec spec = specs.get(i);
			spawned[i] = spec.virtualId();
			sendSingleTextDisplay(player, spec);
		}
		activeIds.put(player.getUuid(), spawned);
	}

	/**
	 * Immediately destroys all virtual 3D guidance entities for {@code player}.
	 */
	public void clear(ServerPlayerEntity player) {
		if (player == null) {
			return;
		}
		int[] previous = activeIds.remove(player.getUuid());
		if (previous != null && previous.length > 0 && player.networkHandler != null) {
			player.networkHandler.sendPacket(new EntitiesDestroyS2CPacket(previous));
		}
	}

	public void onDisconnect(UUID playerId) {
		activeIds.remove(playerId);
	}

	public int activeCount(UUID playerId) {
		int[] ids = activeIds.get(playerId);
		return ids == null ? 0 : ids.length;
	}

	private static void sendSingleTextDisplay(ServerPlayerEntity player, DisplaySpec spec) {
		// Transient in-memory entity used purely to encode valid 1.20.1 DataTracker entries (never added to world!)
		DisplayEntity.TextDisplayEntity dummy = new DisplayEntity.TextDisplayEntity(
				EntityType.TEXT_DISPLAY, player.getServerWorld());
		dummy.setId(spec.virtualId());
		NbtCompound nbt = buildTextDisplayNbt(spec);
		dummy.readNbt(nbt);

		UUID virtualUuid = new UUID(0x46524E4156L, Integer.toUnsignedLong(spec.virtualId()) ^ player.getUuid().getLeastSignificantBits());
		EntitySpawnS2CPacket spawnPacket = new EntitySpawnS2CPacket(
				spec.virtualId(),
				virtualUuid,
				spec.x(),
				spec.y(),
				spec.z(),
				0.0f,
				spec.yawDeg(),
				EntityType.TEXT_DISPLAY,
				0,
				Vec3d.ZERO,
				spec.yawDeg()
		);
		player.networkHandler.sendPacket(spawnPacket);

		List<DataTracker.SerializedEntry<?>> tracked = dummy.getDataTracker().getChangedEntries();
		if (tracked != null && !tracked.isEmpty()) {
			player.networkHandler.sendPacket(new EntityTrackerUpdateS2CPacket(spec.virtualId(), tracked));
		}
	}

	public static NbtCompound buildTextDisplayNbt(DisplaySpec spec) {
		NbtCompound nbt = new NbtCompound();
		Text styled = Text.literal(spec.text()).setStyle(
				Style.EMPTY.withColor(spec.rgbColor() & 0xFFFFFF).withBold(spec.bold()));
		nbt.putString(DisplayEntity.TextDisplayEntity.TEXT_NBT_KEY, Text.Serializer.toJson(styled));
		nbt.putString(DisplayEntity.BILLBOARD_NBT_KEY, spec.billboardMode());
		nbt.putFloat(DisplayEntity.VIEW_RANGE_NBT_KEY, 2.0f);
		nbt.putInt("line_width", 260);
		nbt.putInt("background", spec.backgroundArgb());
		nbt.putBoolean("shadow", true);
		nbt.putBoolean("see_through", spec.seeThrough());
		nbt.putBoolean("default_background", false);
		nbt.putString("alignment", "center");

		// Full-bright Brightness(15, 15) so arrows stay crisp in tunnels and at night
		NbtCompound brightness = new NbtCompound();
		brightness.putInt("block", 15);
		brightness.putInt("sky", 15);
		nbt.put(DisplayEntity.BRIGHTNESS_NBT_KEY, brightness);

		// Transformation with scale
		NbtCompound transform = new NbtCompound();
		transform.put("translation", floatList(0f, 0f, 0f));
		transform.put("left_rotation", floatList(0f, 0f, 0f, 1f));
		transform.put("scale", floatList(spec.scale(), spec.scale(), spec.scale()));
		transform.put("right_rotation", floatList(0f, 0f, 0f, 1f));
		nbt.put(DisplayEntity.TRANSFORMATION_NBT_KEY, transform);
		return nbt;
	}

	private static NbtList floatList(float... vals) {
		NbtList list = new NbtList();
		for (float v : vals) {
			list.add(NbtFloat.of(v));
		}
		return list;
	}
}
