package ai.frankrail.nav.sign;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.HangingSignBlockEntity;
import net.minecraft.block.entity.SignBlockEntity;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtList;
import net.minecraft.nbt.NbtLong;
import net.minecraft.registry.Registries;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Live 9-family in-world sign &amp; transit display decoder for FrankRail.
 *
 * <p>Supports:
 * <ol>
 *   <li>{@code minecraft:sign} (1.20+ {@code front_text}/{@code back_text} and legacy {@code Text1..4})</li>
 *   <li>{@code minecraft:hanging_sign}</li>
 *   <li>{@code clicksigns:road_sign} ({@code template}, {@code texts})</li>
 *   <li>{@code mtrsignage:exit_board} ({@code header_text}, {@code all_exits}, {@code selected_exit_*})</li>
 *   <li>{@code mtr:railway_sign_*} ({@code sign_length*}, {@code selected_ids} big-endian ASCII exit decode, {@code custom_text_*}, {@code mtrsignage_*} slots)</li>
 *   <li>{@code mtr:route_sign_*} ({@code platform_id}, {@code platform_id_*}, {@code custom_platform_header})</li>
 *   <li>{@code mtr:destination_station_sign} ({@code source_station_id}, {@code destination_station_id*}, {@code custom_header})</li>
 *   <li>{@code mtr:station_name_*} &amp; {@code jsblock:*name_sign*} (enclosing station lookup)</li>
 *   <li>{@code jsblock:*} ({@code rv_pids}, {@code lcd_pids}, {@code pids_1a}, {@code exit_sign_*}, {@code departure_timer}) &amp; {@code mtr:pids_*}</li>
 * </ol>
 */
public final class WorldSignReader {

	private static final Pattern FORMATTING_PATTERN = Pattern.compile("§[0-9a-fk-orA-FK-OR]");
	private static final Pattern PURE_NUMBER_PATTERN = Pattern.compile("^\\d+(?:\\s*(?:m|km|km/h))?$", Pattern.CASE_INSENSITIVE);
	private static final Pattern NOISE_LINE_PATTERN = Pattern.compile("^[\\s\\-=_•·|/\\\\<>←→↑↓⬆⬇⬅➡↱↰↗↘↺▲▼◆■□○●*+~]+$");
	private static final Pattern ZH_ROAD_PATTERN = Pattern.compile(
			"([\\u4e00-\\u9fa5A-Za-z0-9]{1,14}(?:快速路|快路|环线快速|环线|高架路|高架|大道|大街|支路|侧路|中路|东路|西路|南路|北路|路|街|道|径|步|弄|巷|大桥|桥|隧道))");
	private static final Pattern EN_ROAD_PATTERN = Pattern.compile(
			"\\b([A-Z][A-Za-z0-9'\\- ]{1,26}\\s+(?:Ave\\.?|Avenue|Rd\\.?|Road|St\\.?|Street|Blvd\\.?|Boulevard|Way|Ln\\.?|Lane|Drive|Dr\\.?|Path|Walk|Bridge|Highway|Hy\\.?|Branch))\\b");
	private static final Pattern EXIT_CODE_PATTERN = Pattern.compile(
			"(?:^|[\\s（(])([A-Z]\\d{0,2}|MAIN|ENTRY_\\d+)(?:口|出口|Exit)?(?:$|[\\s）)口])");
	private static final Pattern PREFIX_STRIP_PATTERN = Pattern.compile(
			"^(?:本出口[:：\\s]*|下一出口[:：\\s]*|出口[:：\\s]*|往\\s*|前方\\s*|Next\\s+Exit[:：\\s]*|Exit[:：\\s]*|To\\s+)",
			Pattern.CASE_INSENSITIVE);

	private WorldSignReader() {
	}

	/**
	 * Quick block-level filter so non-sign blocks return immediately without reading NBT.
	 */
	public static boolean isPotentialSignBlock(BlockState state, BlockEntity be) {
		if (state == null) {
			return false;
		}
		Identifier id = Registries.BLOCK.getId(state.getBlock());
		if (id == null) {
			return false;
		}
		return isSupportedSignId(id.toString(), be != null ? idOfBlockEntity(be) : "");
	}

	public static boolean isSupportedSignId(String blockId, String blockEntityId) {
		String b = normalizeId(blockId);
		String be = normalizeId(blockEntityId);
		if (b.isEmpty() && be.isEmpty()) {
			return false;
		}
		if (b.startsWith("minecraft:") && (b.endsWith("_sign") || b.endsWith("_wall_sign")
				|| b.endsWith("_hanging_sign") || b.endsWith("_wall_hanging_sign"))) {
			return true;
		}
		if ("minecraft:sign".equals(be) || "minecraft:hanging_sign".equals(be)) {
			return true;
		}
		if (b.equals("clicksigns:road_sign") || be.equals("clicksigns:road_sign")) {
			return true;
		}
		if (b.equals("mtrsignage:exit_board") || be.equals("mtrsignage:exit_board")) {
			return true;
		}
		if (b.startsWith("mtr:railway_sign") || be.startsWith("mtr:railway_sign")) {
			return true;
		}
		if (b.startsWith("mtr:route_sign") || be.startsWith("mtr:route_sign")) {
			return true;
		}
		if (b.equals("mtr:destination_station_sign") || be.equals("mtr:destination_station_sign")) {
			return true;
		}
		if (b.startsWith("mtr:station_name") || be.startsWith("mtr:station_name")) {
			return true;
		}
		if (b.startsWith("mtr:pids_") || be.startsWith("mtr:pids_")) {
			return true;
		}
		if (b.startsWith("jsblock:") || be.startsWith("jsblock:")) {
			return b.contains("pids") || b.contains("exit_sign") || b.contains("name_sign")
					|| b.contains("station_name") || b.contains("departure_timer")
					|| be.contains("pids") || be.contains("exit_sign") || be.contains("station_name");
		}
		return false;
	}

	/**
	 * Reads and decodes a live sign block in a Minecraft world.
	 */
	public static Optional<DecodedSign> readSign(World world, BlockPos pos, StationContextLookup lookup) {
		if (world == null || pos == null) {
			return Optional.empty();
		}
		BlockState state = world.getBlockState(pos);
		BlockEntity be = world.getBlockEntity(pos);
		if (!isPotentialSignBlock(state, be)) {
			return Optional.empty();
		}
		String blockId = Registries.BLOCK.getId(state.getBlock()).toString();
		String beId = be != null ? idOfBlockEntity(be) : "";

		// Direct live API read for vanilla SignBlockEntity / HangingSignBlockEntity
		if (be instanceof SignBlockEntity signBe) {
			DecodedSign.SignFamily fam = (be instanceof HangingSignBlockEntity)
					? DecodedSign.SignFamily.VANILLA_HANGING_SIGN
					: DecodedSign.SignFamily.VANILLA_SIGN;
			List<String> lines = new ArrayList<>();
			collectSignTextLines(signBe.getFrontText().getMessages(false), lines);
			collectSignTextLines(signBe.getBackText().getMessages(false), lines);
			return Optional.of(buildVanillaDecoded(fam, blockId, pos, lines, lookup));
		}

		NbtCompound nbt = be != null ? be.createNbt() : new NbtCompound();
		return decodeFromNbt(blockId, beId, pos, nbt, lookup == null ? StationContextLookup.EMPTY : lookup);
	}

	/**
	 * Pure NBT decoder for all 9 sign families (unit-testable without a live world).
	 */
	public static Optional<DecodedSign> decodeFromNbt(
			String blockId,
			String blockEntityId,
			BlockPos pos,
			NbtCompound nbt,
			StationContextLookup lookup
	) {
		String b = normalizeId(blockId);
		String be = normalizeId(blockEntityId);
		if (!isSupportedSignId(b, be)) {
			return Optional.empty();
		}
		NbtCompound tag = nbt == null ? new NbtCompound() : nbt;
		StationContextLookup ctx = lookup == null ? StationContextLookup.EMPTY : lookup;

		// 1 & 2. Vanilla sign & hanging sign
		if (b.contains("hanging_sign") || "minecraft:hanging_sign".equals(be)) {
			List<String> lines = extractVanillaSignNbtLines(tag);
			return Optional.of(buildVanillaDecoded(DecodedSign.SignFamily.VANILLA_HANGING_SIGN, b, pos, lines, ctx));
		}
		if (b.startsWith("minecraft:") || "minecraft:sign".equals(be)) {
			List<String> lines = extractVanillaSignNbtLines(tag);
			return Optional.of(buildVanillaDecoded(DecodedSign.SignFamily.VANILLA_SIGN, b, pos, lines, ctx));
		}

		// 3. clicksigns:road_sign
		if ("clicksigns:road_sign".equals(b) || "clicksigns:road_sign".equals(be)) {
			return Optional.of(decodeClickSignsRoad(b, pos, tag));
		}

		// 4. mtrsignage:exit_board
		if ("mtrsignage:exit_board".equals(b) || "mtrsignage:exit_board".equals(be)) {
			return Optional.of(decodeMtrSignageExitBoard(b, pos, tag, ctx));
		}

		// 5. mtr:railway_sign_*
		if (b.startsWith("mtr:railway_sign") || be.startsWith("mtr:railway_sign")) {
			return Optional.of(decodeMtrRailwaySign(b, pos, tag, ctx));
		}

		// 6. mtr:route_sign_*
		if (b.startsWith("mtr:route_sign") || be.startsWith("mtr:route_sign")) {
			return Optional.of(decodeMtrRouteSign(b, pos, tag, ctx));
		}

		// 7. mtr:destination_station_sign
		if ("mtr:destination_station_sign".equals(b) || "mtr:destination_station_sign".equals(be)) {
			return Optional.of(decodeMtrDestinationSign(b, pos, tag, ctx));
		}

		// 8. mtr:station_name_* & jsblock:*name_sign*
		if (b.startsWith("mtr:station_name") || be.startsWith("mtr:station_name")
				|| b.contains("name_sign") || b.contains("station_name") || be.contains("station_name")) {
			return Optional.of(decodeStationNameSign(b, pos, ctx));
		}

		// 9. jsblock:* & mtr:pids_*
		return Optional.of(decodeJsBlockOrPids(b, pos, tag, ctx));
	}

	/**
	 * Decodes MTR's big-endian ASCII exit code representation ({@code EditStationScreen.deserializeExit}).
	 */
	public static String deserializeMtrExit(long code) {
		if (code <= 0L) {
			return "";
		}
		StringBuilder sb = new StringBuilder(8);
		long v = code;
		int guard = 0;
		while (v > 0L && guard++ < 8) {
			int ch = (int) (v & 0xFFL);
			if (ch >= 0x20 && ch <= 0x7E) {
				sb.insert(0, (char) ch);
			} else {
				return "";
			}
			v >>>= 8;
		}
		String out = sb.toString().trim();
		return isValidExitCode(out) ? out : "";
	}

	/**
	 * Encodes an ASCII exit code to MTR's big-endian {@code long} format (useful for testing).
	 */
	public static long serializeMtrExit(String code) {
		if (code == null || code.isEmpty()) {
			return 0L;
		}
		long val = 0L;
		for (int i = 0; i < Math.min(8, code.length()); i++) {
			val = (val << 8) | (code.charAt(i) & 0xFFL);
		}
		return val;
	}

	// ---- Family Decoders ----

	private static DecodedSign buildVanillaDecoded(
			DecodedSign.SignFamily family,
			String blockId,
			BlockPos pos,
			List<String> rawLines,
			StationContextLookup ctx
	) {
		List<String> cleaned = cleanLines(rawLines);
		if (cleaned.isEmpty()) {
			return emptySign(family, blockId, pos);
		}

		String roadName = extractBestRoadName(cleaned);
		List<String> exits = extractExitCodes(cleaned);
		String stationName = "";
		List<Long> stationIds = new ArrayList<>();
		if (!exits.isEmpty() || containsStationCue(cleaned)) {
			var enclosing = ctx.findEnclosingStation(pos.getX(), pos.getY(), pos.getZ());
			if (enclosing.isPresent()) {
				stationName = enclosing.get().primaryName();
				stationIds.add(enclosing.get().stationId());
			}
		}

		String primary = !roadName.isEmpty() ? roadName
				: !stationName.isEmpty() ? stationName
				: pickBestMeaningfulLine(cleaned);

		boolean meaningful = !primary.isEmpty() && !PURE_NUMBER_PATTERN.matcher(primary).matches();
		return new DecodedSign(
				family, blockId, pos.getX(), pos.getY(), pos.getZ(),
				cleaned, primary, roadName, stationName, exits,
				stationIds, List.of(), List.of(), meaningful
		);
	}

	private static DecodedSign decodeClickSignsRoad(String blockId, BlockPos pos, NbtCompound tag) {
		String template = tag.getString("template");
		List<String> raw = new ArrayList<>();
		if (tag.contains("texts", NbtElement.LIST_TYPE)) {
			NbtList list = tag.getList("texts", NbtElement.STRING_TYPE);
			for (int i = 0; i < list.size(); i++) {
				raw.add(list.getString(i));
			}
		}
		List<String> cleaned = cleanLines(raw);
		if (cleaned.isEmpty()) {
			return emptySign(DecodedSign.SignFamily.CLICKSIGNS_ROAD, blockId, pos);
		}
		boolean isSpeedSign = template != null && template.toLowerCase(Locale.ROOT).contains("speed");
		String roadName = extractBestRoadName(cleaned);
		List<String> exits = extractExitCodes(cleaned);
		String primary = !roadName.isEmpty() ? roadName : pickBestMeaningfulLine(cleaned);
		boolean meaningful = !primary.isEmpty() && !(isSpeedSign && PURE_NUMBER_PATTERN.matcher(primary).matches());
		return new DecodedSign(
				DecodedSign.SignFamily.CLICKSIGNS_ROAD, blockId, pos.getX(), pos.getY(), pos.getZ(),
				cleaned, primary, roadName, "", exits,
				List.of(), List.of(), List.of(), meaningful
		);
	}

	private static DecodedSign decodeMtrSignageExitBoard(
			String blockId, BlockPos pos, NbtCompound tag, StationContextLookup ctx
	) {
		String header = cleanBilingual(tag.getString("header_text"));
		boolean allExits = tag.getBoolean("all_exits");
		int count = Math.max(0, Math.min(256, tag.getInt("selected_exit_count")));
		List<String> exits = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			String code = sanitizeText(tag.getString("selected_exit_" + i));
			if (!code.isEmpty()) {
				exits.add(code);
			}
		}
		List<String> lines = new ArrayList<>();
		if (!header.isEmpty()) {
			lines.add(header);
		}
		if (!exits.isEmpty()) {
			lines.add("出口 " + String.join(" / ", exits));
		} else if (allExits) {
			lines.add("全部出入口");
		}

		String stationName = "";
		List<Long> stationIds = new ArrayList<>();
		var enclosing = ctx.findEnclosingStation(pos.getX(), pos.getY(), pos.getZ());
		if (enclosing.isPresent()) {
			stationName = enclosing.get().primaryName();
			stationIds.add(enclosing.get().stationId());
		}

		String primary = !stationName.isEmpty()
				? (exits.isEmpty() ? stationName : stationName + " " + exits.get(0) + "口")
				: (!exits.isEmpty() ? "出口 " + exits.get(0) : header);
		boolean meaningful = !primary.isEmpty() || !exits.isEmpty() || allExits;
		return new DecodedSign(
				DecodedSign.SignFamily.MTRSIGNAGE_EXIT_BOARD, blockId, pos.getX(), pos.getY(), pos.getZ(),
				lines, primary, "", stationName, exits,
				stationIds, List.of(), List.of(), meaningful
		);
	}

	private static DecodedSign decodeMtrRailwaySign(
			String blockId, BlockPos pos, NbtCompound tag, StationContextLookup ctx
	) {
		List<Long> sharedSelectedIds = readLongListOrArray(tag, "selected_ids");
		Set<String> exitCodes = new LinkedHashSet<>();
		Set<Long> stationIds = new LinkedHashSet<>();
		Set<Long> platformIds = new LinkedHashSet<>();
		Set<Integer> lineColors = new LinkedHashSet<>();
		List<String> lines = new ArrayList<>();

		// Inspect sign_length0..15 and matching custom_text_0..15
		int maxSlots = 16;
		for (int i = 0; i < maxSlots; i++) {
			String slotKey = "sign_length" + i;
			String slotType = tag.contains(slotKey) ? sanitizeText(tag.getString(slotKey)) : "";
			String customText = tag.contains("custom_text_" + i) ? sanitizeText(tag.getString("custom_text_" + i)) : "";

			if (slotType.isEmpty() && customText.isEmpty()) {
				continue;
			}
			String lowerSlot = slotType.toLowerCase(Locale.ROOT);
			if (lowerSlot.startsWith("mtrsignage_exit")) {
				for (long id : parseCommaLongs(customText)) {
					String code = deserializeMtrExit(id);
					if (!code.isEmpty()) {
						exitCodes.add(code);
					}
				}
			} else if (lowerSlot.startsWith("mtrsignage_platform")) {
				platformIds.addAll(parseCommaLongs(customText));
			} else if (lowerSlot.startsWith("mtrsignage_line")) {
				for (long id : parseCommaLongs(customText)) {
					lineColors.add((int) (id & 0xFFFFFFL));
				}
			} else if (lowerSlot.startsWith("exit_letter")) {
				for (long id : sharedSelectedIds) {
					String code = deserializeMtrExit(id);
					if (!code.isEmpty()) {
						exitCodes.add(code);
					}
				}
			} else if (lowerSlot.equals("station") || lowerSlot.equals("station_flipped")) {
				stationIds.addAll(sharedSelectedIds);
			} else if (lowerSlot.equals("platform") || lowerSlot.equals("platform_flipped")) {
				platformIds.addAll(sharedSelectedIds);
			} else if (lowerSlot.equals("line") || lowerSlot.equals("line_flipped")) {
				for (long id : sharedSelectedIds) {
					lineColors.add((int) (id & 0xFFFFFFL));
				}
			} else if (!customText.isEmpty()) {
				String clean = cleanBilingual(customText);
				if (!clean.isEmpty()) {
					lines.add(clean);
				}
			}
		}

		// Also try decoding any direct free-text / station resolution
		String stationName = "";
		for (long sid : stationIds) {
			var info = ctx.findStationById(sid);
			if (info.isPresent()) {
				stationName = info.get().primaryName();
				lines.add(stationName);
				break;
			}
		}
		if (stationName.isEmpty()) {
			for (long pid : platformIds) {
				var pInfo = ctx.findPlatformById(pid);
				if (pInfo.isPresent()) {
					stationName = pInfo.get().stationNameZh();
					if (pInfo.get().stationId() != 0L) {
						stationIds.add(pInfo.get().stationId());
					}
					if (!pInfo.get().routeSummaryZh().isEmpty()) {
						lines.add(pInfo.get().routeSummaryZh());
					}
					break;
				}
			}
		}
		if (stationName.isEmpty()) {
			var enclosing = ctx.findEnclosingStation(pos.getX(), pos.getY(), pos.getZ());
			if (enclosing.isPresent()) {
				stationName = enclosing.get().primaryName();
				stationIds.add(enclosing.get().stationId());
			}
		}

		List<String> exitList = new ArrayList<>(exitCodes);
		if (!exitList.isEmpty()) {
			lines.add("出口 " + String.join(" / ", exitList));
		}
		String roadName = extractBestRoadName(lines);
		String primary = !stationName.isEmpty()
				? (exitList.isEmpty() ? stationName : stationName + " " + exitList.get(0) + "口")
				: (!roadName.isEmpty() ? roadName : pickBestMeaningfulLine(lines));
		boolean meaningful = !primary.isEmpty() || !exitList.isEmpty() || !platformIds.isEmpty() || !stationIds.isEmpty();

		return new DecodedSign(
				DecodedSign.SignFamily.MTR_RAILWAY_SIGN, blockId, pos.getX(), pos.getY(), pos.getZ(),
				cleanLines(lines), primary, roadName, stationName, exitList,
				new ArrayList<>(stationIds), new ArrayList<>(platformIds), new ArrayList<>(lineColors),
				meaningful
		);
	}

	private static DecodedSign decodeMtrRouteSign(
			String blockId, BlockPos pos, NbtCompound tag, StationContextLookup ctx
	) {
		Set<Long> platformIds = new LinkedHashSet<>();
		long primaryPid = tag.getLong("platform_id");
		if (primaryPid != 0L) {
			platformIds.add(primaryPid);
		}
		int count = Math.max(0, Math.min(64, tag.getInt("platform_ids_count")));
		for (int i = 0; i < count; i++) {
			long pid = tag.getLong("platform_id_" + i);
			if (pid != 0L) {
				platformIds.add(pid);
			}
		}
		String header = cleanBilingual(tag.getString("custom_platform_header"));
		List<String> lines = new ArrayList<>();
		if (!header.isEmpty()) {
			lines.add(header);
		}

		String stationName = "";
		Set<Long> stationIds = new LinkedHashSet<>();
		for (long pid : platformIds) {
			var pInfo = ctx.findPlatformById(pid);
			if (pInfo.isPresent()) {
				var pi = pInfo.get();
				if (stationName.isEmpty()) {
					stationName = pi.stationNameZh();
				}
				if (pi.stationId() != 0L) {
					stationIds.add(pi.stationId());
				}
				String detail = pi.stationNameZh()
						+ (pi.platformName().isEmpty() ? "" : " " + pi.platformName() + "号站台")
						+ (pi.routeSummaryZh().isEmpty() ? "" : " · " + pi.routeSummaryZh());
				lines.add(detail.trim());
			}
		}
		if (stationName.isEmpty()) {
			var enclosing = ctx.findEnclosingStation(pos.getX(), pos.getY(), pos.getZ());
			if (enclosing.isPresent()) {
				stationName = enclosing.get().primaryName();
				stationIds.add(enclosing.get().stationId());
			}
		}

		String primary = !stationName.isEmpty() ? stationName : header;
		boolean meaningful = !primary.isEmpty() || !platformIds.isEmpty();
		return new DecodedSign(
				DecodedSign.SignFamily.MTR_ROUTE_SIGN, blockId, pos.getX(), pos.getY(), pos.getZ(),
				cleanLines(lines), primary, "", stationName, List.of(),
				new ArrayList<>(stationIds), new ArrayList<>(platformIds), List.of(), meaningful
		);
	}

	private static DecodedSign decodeMtrDestinationSign(
			String blockId, BlockPos pos, NbtCompound tag, StationContextLookup ctx
	) {
		Set<Long> destStationIds = new LinkedHashSet<>();
		long singleDest = tag.getLong("destination_station_id");
		if (singleDest != 0L) {
			destStationIds.add(singleDest);
		}
		int count = Math.max(0, Math.min(64, tag.getInt("destination_station_ids_count")));
		for (int i = 0; i < count; i++) {
			long sid = tag.getLong("destination_station_id_" + i);
			if (sid != 0L) {
				destStationIds.add(sid);
			}
		}
		String header = cleanBilingual(tag.getString("custom_header"));
		List<String> lines = new ArrayList<>();
		if (!header.isEmpty()) {
			lines.add(header);
		}

		String stationName = "";
		for (long sid : destStationIds) {
			var info = ctx.findStationById(sid);
			if (info.isPresent()) {
				String name = info.get().primaryName();
				if (stationName.isEmpty()) {
					stationName = name;
				}
				lines.add("往 " + name);
			}
		}
		String primary = !stationName.isEmpty() ? stationName : header;
		boolean meaningful = !primary.isEmpty() || !destStationIds.isEmpty();
		return new DecodedSign(
				DecodedSign.SignFamily.MTR_DESTINATION_SIGN, blockId, pos.getX(), pos.getY(), pos.getZ(),
				cleanLines(lines), primary, "", stationName, List.of(),
				new ArrayList<>(destStationIds), List.of(), List.of(), meaningful
		);
	}

	private static DecodedSign decodeStationNameSign(String blockId, BlockPos pos, StationContextLookup ctx) {
		var enclosing = ctx.findEnclosingStation(pos.getX(), pos.getY(), pos.getZ());
		if (enclosing.isEmpty()) {
			return emptySign(DecodedSign.SignFamily.MTR_STATION_NAME, blockId, pos);
		}
		var st = enclosing.get();
		String name = st.primaryName();
		List<String> lines = name.isEmpty() ? List.of() : List.of(name);
		return new DecodedSign(
				DecodedSign.SignFamily.MTR_STATION_NAME, blockId, pos.getX(), pos.getY(), pos.getZ(),
				lines, name, "", name, List.of(),
				List.of(st.stationId()), List.of(), List.of(), !name.isEmpty()
		);
	}

	private static DecodedSign decodeJsBlockOrPids(
			String blockId, BlockPos pos, NbtCompound tag, StationContextLookup ctx
	) {
		List<Long> platformIds = readLongListOrArray(tag, "platform_ids");
		List<String> lines = new ArrayList<>();
		for (int i = 0; i < 8; i++) {
			String msg = cleanBilingual(tag.getString("message" + i));
			if (!msg.isEmpty()) {
				lines.add(msg);
			}
		}

		String stationName = "";
		Set<Long> stationIds = new LinkedHashSet<>();
		for (long pid : platformIds) {
			var pInfo = ctx.findPlatformById(pid);
			if (pInfo.isPresent()) {
				if (stationName.isEmpty()) {
					stationName = pInfo.get().stationNameZh();
				}
				if (pInfo.get().stationId() != 0L) {
					stationIds.add(pInfo.get().stationId());
				}
				if (!pInfo.get().routeSummaryZh().isEmpty()) {
					lines.add(pInfo.get().routeSummaryZh());
				}
			}
		}
		if (stationName.isEmpty()) {
			var enclosing = ctx.findEnclosingStation(pos.getX(), pos.getY(), pos.getZ());
			if (enclosing.isPresent()) {
				stationName = enclosing.get().primaryName();
				stationIds.add(enclosing.get().stationId());
			}
		}

		List<String> cleaned = cleanLines(lines);
		List<String> exits = extractExitCodes(cleaned);
		String roadName = extractBestRoadName(cleaned);
		String primary = !stationName.isEmpty() ? stationName
				: !roadName.isEmpty() ? roadName
				: pickBestMeaningfulLine(cleaned);
		boolean meaningful = !primary.isEmpty() || !platformIds.isEmpty();

		return new DecodedSign(
				DecodedSign.SignFamily.JSBLOCK_DISPLAY, blockId, pos.getX(), pos.getY(), pos.getZ(),
				cleaned, primary, roadName, stationName, exits,
				new ArrayList<>(stationIds), platformIds, List.of(), meaningful
		);
	}

	// ---- NBT & Text Parsing Utilities ----

	private static List<String> extractVanillaSignNbtLines(NbtCompound tag) {
		List<String> out = new ArrayList<>(8);
		extractSideMessages(tag, "front_text", out);
		extractSideMessages(tag, "back_text", out);
		if (out.isEmpty()) {
			// Legacy pre-1.20 fallback: Text1..Text4
			for (int i = 1; i <= 4; i++) {
				String key = "Text" + i;
				if (tag.contains(key, NbtElement.STRING_TYPE)) {
					String text = extractPlainFromJsonComponent(tag.getString(key));
					if (!text.isEmpty()) {
						out.add(text);
					}
				}
			}
		}
		return out;
	}

	private static void extractSideMessages(NbtCompound tag, String sideKey, List<String> out) {
		if (!tag.contains(sideKey, NbtElement.COMPOUND_TYPE)) {
			return;
		}
		NbtCompound side = tag.getCompound(sideKey);
		if (!side.contains("messages", NbtElement.LIST_TYPE)) {
			return;
		}
		NbtList messages = side.getList("messages", NbtElement.STRING_TYPE);
		for (int i = 0; i < messages.size(); i++) {
			String plain = extractPlainFromJsonComponent(messages.getString(i));
			if (!plain.isEmpty()) {
				out.add(plain);
			}
		}
	}

	private static void collectSignTextLines(Text[] messages, List<String> out) {
		if (messages == null) {
			return;
		}
		for (Text t : messages) {
			if (t != null) {
				String s = sanitizeText(t.getString());
				if (!s.isEmpty()) {
					out.add(s);
				}
			}
		}
	}

	/**
	 * Parses Minecraft JSON Text Component strings (without needing a Minecraft registry context)
	 * and strips color formatting codes.
	 */
	public static String extractPlainFromJsonComponent(String raw) {
		if (raw == null || raw.isBlank()) {
			return "";
		}
		String trimmed = raw.trim();
		if (trimmed.startsWith("{") || trimmed.startsWith("[") || trimmed.startsWith("\"")) {
			try {
				JsonElement elem = JsonParser.parseString(trimmed);
				StringBuilder sb = new StringBuilder();
				appendJsonComponentText(elem, sb);
				return sanitizeText(sb.toString());
			} catch (Exception ignored) {
				// Fall back to raw text
			}
		}
		return sanitizeText(trimmed);
	}

	private static void appendJsonComponentText(JsonElement elem, StringBuilder sb) {
		if (elem == null || elem.isJsonNull()) {
			return;
		}
		if (elem.isJsonPrimitive()) {
			sb.append(elem.getAsString());
			return;
		}
		if (elem.isJsonArray()) {
			JsonArray arr = elem.getAsJsonArray();
			for (JsonElement item : arr) {
				appendJsonComponentText(item, sb);
			}
			return;
		}
		if (elem.isJsonObject()) {
			JsonObject obj = elem.getAsJsonObject();
			if (obj.has("text") && obj.get("text").isJsonPrimitive()) {
				sb.append(obj.get("text").getAsString());
			}
			if (obj.has("extra")) {
				appendJsonComponentText(obj.get("extra"), sb);
			}
		}
	}

	private static List<Long> readLongListOrArray(NbtCompound tag, String key) {
		List<Long> out = new ArrayList<>();
		if (!tag.contains(key)) {
			return out;
		}
		byte type = tag.getType(key);
		if (type == NbtElement.LONG_ARRAY_TYPE) {
			for (long v : tag.getLongArray(key)) {
				if (v != 0L) {
					out.add(v);
				}
			}
		} else if (type == NbtElement.LIST_TYPE) {
			NbtList list = tag.getList(key, NbtElement.LONG_TYPE);
			for (int i = 0; i < list.size(); i++) {
				NbtElement el = list.get(i);
				if (el instanceof NbtLong nl && nl.longValue() != 0L) {
					out.add(nl.longValue());
				}
			}
		}
		return out;
	}

	private static List<Long> parseCommaLongs(String text) {
		List<Long> out = new ArrayList<>();
		if (text == null || text.isBlank()) {
			return out;
		}
		for (String part : text.split(",")) {
			String s = part.trim();
			if (s.isEmpty()) {
				continue;
			}
			try {
				long v = Long.parseLong(s);
				if (v != 0L) {
					out.add(v);
				}
			} catch (NumberFormatException ignored) {
			}
		}
		return out;
	}

	private static String extractBestRoadName(List<String> lines) {
		for (String line : lines) {
			String stripped = PREFIX_STRIP_PATTERN.matcher(line).replaceFirst("").trim();
			Matcher zh = ZH_ROAD_PATTERN.matcher(stripped);
			if (zh.find()) {
				return zh.group(1).trim();
			}
		}
		for (String line : lines) {
			String stripped = PREFIX_STRIP_PATTERN.matcher(line).replaceFirst("").trim();
			Matcher en = EN_ROAD_PATTERN.matcher(stripped);
			if (en.find()) {
				return en.group(1).trim();
			}
		}
		return "";
	}

	private static List<String> extractExitCodes(List<String> lines) {
		Set<String> out = new LinkedHashSet<>();
		for (String line : lines) {
			Matcher m = EXIT_CODE_PATTERN.matcher(line);
			while (m.find()) {
				String code = m.group(1).trim();
				if (isValidExitCode(code)) {
					out.add(code);
				}
			}
		}
		return new ArrayList<>(out);
	}

	private static boolean isValidExitCode(String s) {
		if (s == null || s.isEmpty() || s.length() > 8) {
			return false;
		}
		if ("MAIN".equalsIgnoreCase(s)) {
			return true;
		}
		if (s.startsWith("ENTRY_")) {
			return true;
		}
		// Single letter or letter + 1-2 digits (e.g. A, A1, C1, X5, B0)
		char c0 = s.charAt(0);
		if (c0 < 'A' || c0 > 'Z') {
			return false;
		}
		if (s.length() == 1) {
			return true;
		}
		for (int i = 1; i < s.length(); i++) {
			char c = s.charAt(i);
			if (!Character.isDigit(c)) {
				return false;
			}
		}
		return s.length() <= 3;
	}

	private static boolean containsStationCue(List<String> lines) {
		for (String s : lines) {
			if (s.contains("站") || s.contains("出口") || s.contains("入口")
					|| s.toLowerCase(Locale.ROOT).contains("station")
					|| s.toLowerCase(Locale.ROOT).contains("exit")) {
				return true;
			}
		}
		return false;
	}

	private static String pickBestMeaningfulLine(List<String> lines) {
		for (String s : lines) {
			String stripped = PREFIX_STRIP_PATTERN.matcher(s).replaceFirst("").trim();
			if (!stripped.isEmpty() && !PURE_NUMBER_PATTERN.matcher(stripped).matches()) {
				return stripped;
			}
		}
		return lines.isEmpty() ? "" : lines.get(0);
	}

	private static List<String> cleanLines(List<String> rawLines) {
		Set<String> dedup = new LinkedHashSet<>();
		for (String raw : rawLines) {
			String clean = cleanBilingual(raw);
			if (!clean.isEmpty() && !NOISE_LINE_PATTERN.matcher(clean).matches()) {
				dedup.add(clean);
			}
		}
		return new ArrayList<>(dedup);
	}

	private static String cleanBilingual(String raw) {
		String s = sanitizeText(raw);
		if (s.isEmpty()) {
			return "";
		}
		if (s.contains("|")) {
			String[] parts = s.split("\\|");
			// Prefer first non-empty Chinese part, else first non-empty part
			for (String p : parts) {
				String trimmed = p.trim();
				if (!trimmed.isEmpty() && containsCjk(trimmed)) {
					return trimmed;
				}
			}
			for (String p : parts) {
				String trimmed = p.trim();
				if (!trimmed.isEmpty()) {
					return trimmed;
				}
			}
		}
		return s;
	}

	private static boolean containsCjk(String s) {
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (c >= '\u4e00' && c <= '\u9fff') {
				return true;
			}
		}
		return false;
	}

	private static String sanitizeText(String raw) {
		if (raw == null) {
			return "";
		}
		String stripped = FORMATTING_PATTERN.matcher(raw).replaceAll("");
		return stripped.replace('\r', ' ').replace('\n', ' ').trim();
	}

	private static String normalizeId(String id) {
		return id == null ? "" : id.trim().toLowerCase(Locale.ROOT);
	}

	private static String idOfBlockEntity(BlockEntity be) {
		Identifier id = Registries.BLOCK_ENTITY_TYPE.getId(be.getType());
		return id == null ? "" : id.toString();
	}

	private static DecodedSign emptySign(DecodedSign.SignFamily family, String blockId, BlockPos pos) {
		return new DecodedSign(
				family, blockId, pos.getX(), pos.getY(), pos.getZ(),
				List.of(), "", "", "", List.of(),
				List.of(), List.of(), List.of(), false
		);
	}
}
