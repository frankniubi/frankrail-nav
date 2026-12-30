package ai.frankrail.nav.server;

import ai.frankrail.nav.sign.DecodedSign;
import ai.frankrail.nav.sign.StationContextLookup;
import ai.frankrail.nav.sign.WorldSignReader;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtList;
import net.minecraft.nbt.NbtLong;
import net.minecraft.nbt.NbtString;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies live NBT decoding for all 9 FrankRail in-world sign families.
 */
final class WorldSignReaderTest {

	private static final StationContextLookup MOCK_CTX = new StationContextLookup() {
		@Override
		public Optional<StationInfo> findEnclosingStation(int x, int y, int z) {
			return Optional.of(new StationInfo(1001L, "鲤城", "Li City", -3710, 40, -4430));
		}

		@Override
		public Optional<StationInfo> findStationById(long stationId) {
			if (stationId == 2002L) {
				return Optional.of(new StationInfo(2002L, "心湖", "Sinwoo", 2340, 72, -4700));
			}
			if (stationId == 1001L) {
				return Optional.of(new StationInfo(1001L, "鲤城", "Li City", -3710, 40, -4430));
			}
			return Optional.empty();
		}

		@Override
		public Optional<PlatformInfo> findPlatformById(long platformId) {
			if (platformId == 9001L) {
				return Optional.of(new PlatformInfo(9001L, "2", 1001L, "鲤城", "14号线", -3710, 30, -4430));
			}
			return Optional.empty();
		}
	};

	@Test
	void decodesVanillaSignModernAndLegacy() {
		// 1a. 1.20+ front_text/back_text JSON messages
		NbtCompound modern = new NbtCompound();
		NbtCompound front = new NbtCompound();
		NbtList msgs = new NbtList();
		msgs.add(NbtString.of("{\"text\":\"龙门大道\"}"));
		msgs.add(NbtString.of("{\"text\":\"LongMen Ave\"}"));
		msgs.add(NbtString.of("{\"text\":\"\"}"));
		msgs.add(NbtString.of("{\"text\":\"C1口\"}"));
		front.put("messages", msgs);
		modern.put("front_text", front);

		DecodedSign s1 = WorldSignReader.decodeFromNbt(
				"minecraft:oak_wall_sign", "minecraft:sign", new BlockPos(-3713, 51, -4430), modern, MOCK_CTX).orElseThrow();
		assertEquals(DecodedSign.SignFamily.VANILLA_SIGN, s1.family());
		assertTrue(s1.meaningful());
		assertEquals("龙门大道", s1.roadName());
		assertTrue(s1.exitCodes().contains("C1"));

		// 1b. Pre-1.20 legacy Text1..4
		NbtCompound legacy = new NbtCompound();
		legacy.putString("Text1", "{\"text\":\"市野路\"}");
		legacy.putString("Text2", "{\"text\":\"Rural Drive\"}");
		DecodedSign s2 = WorldSignReader.decodeFromNbt(
				"minecraft:birch_sign", "minecraft:sign", new BlockPos(227, 69, -178), legacy, StationContextLookup.EMPTY).orElseThrow();
		assertTrue(s2.meaningful());
		assertEquals("市野路", s2.roadName());

		// 1c. Blank furniture sign is rejected as not meaningful
		NbtCompound blank = new NbtCompound();
		DecodedSign s3 = WorldSignReader.decodeFromNbt(
				"minecraft:oak_wall_sign", "minecraft:sign", BlockPos.ORIGIN, blank, StationContextLookup.EMPTY).orElseThrow();
		assertFalse(s3.meaningful());
	}

	@Test
	void decodesVanillaHangingSign() {
		NbtCompound nbt = new NbtCompound();
		NbtCompound front = new NbtCompound();
		NbtList msgs = new NbtList();
		msgs.add(NbtString.of("{\"text\":\"通南大道\"}"));
		msgs.add(NbtString.of("{\"text\":\"Tonlaan Ave\"}"));
		front.put("messages", msgs);
		nbt.put("front_text", front);

		DecodedSign s = WorldSignReader.decodeFromNbt(
				"minecraft:birch_hanging_sign", "minecraft:hanging_sign", new BlockPos(347, 72, -263), nbt, MOCK_CTX).orElseThrow();
		assertEquals(DecodedSign.SignFamily.VANILLA_HANGING_SIGN, s.family());
		assertTrue(s.meaningful());
		assertEquals("通南大道", s.roadName());
	}

	@Test
	void decodesClickSignsRoadSignAndSkipsPureSpeedLimit() {
		NbtCompound highway = new NbtCompound();
		highway.putString("template", "clicksigns:4x3_highway_right");
		NbtList texts = new NbtList();
		texts.add(NbtString.of("出口：绕城东道"));
		texts.add(NbtString.of("Roundcity E Ave"));
		texts.add(NbtString.of("往市区方向"));
		highway.put("texts", texts);

		DecodedSign s = WorldSignReader.decodeFromNbt(
				"clicksigns:road_sign", "clicksigns:road_sign", new BlockPos(-3788, 71, -1465), highway, MOCK_CTX).orElseThrow();
		assertEquals(DecodedSign.SignFamily.CLICKSIGNS_ROAD, s.family());
		assertTrue(s.meaningful());
		assertEquals("绕城东道", s.roadName());

		// Speed limit sign ("120") should not be treated as a navigable destination
		NbtCompound speed = new NbtCompound();
		speed.putString("template", "clicksigns:1x1_speed");
		NbtList spTexts = new NbtList();
		spTexts.add(NbtString.of("120"));
		speed.put("texts", spTexts);
		DecodedSign sSpeed = WorldSignReader.decodeFromNbt(
				"clicksigns:road_sign", "clicksigns:road_sign", BlockPos.ORIGIN, speed, MOCK_CTX).orElseThrow();
		assertFalse(sSpeed.meaningful());
	}

	@Test
	void decodesMtrSignageExitBoard() {
		NbtCompound nbt = new NbtCompound();
		nbt.putString("header_text", "出口|Exit");
		nbt.putBoolean("all_exits", false);
		nbt.putInt("selected_exit_count", 2);
		nbt.putString("selected_exit_0", "C1");
		nbt.putString("selected_exit_1", "D1");

		DecodedSign s = WorldSignReader.decodeFromNbt(
				"mtrsignage:exit_board", "mtrsignage:exit_board", new BlockPos(-3710, 40, -4430), nbt, MOCK_CTX).orElseThrow();
		assertEquals(DecodedSign.SignFamily.MTRSIGNAGE_EXIT_BOARD, s.family());
		assertTrue(s.meaningful());
		assertEquals("鲤城", s.stationName());
		assertEquals(java.util.List.of("C1", "D1"), s.exitCodes());
		assertEquals("鲤城 C1", s.bestSearchQuery());
	}

	@Test
	void decodesMtrRailwaySignWithBigEndianExitsAndPerSlotMtrSignage() {
		long c1Encoded = WorldSignReader.serializeMtrExit("C1");
		assertEquals("C1", WorldSignReader.deserializeMtrExit(c1Encoded));
		long a1Encoded = WorldSignReader.serializeMtrExit("A1");
		assertEquals("A1", WorldSignReader.deserializeMtrExit(a1Encoded));

		NbtCompound nbt = new NbtCompound();
		nbt.putString("sign_length0", "exit_letter");
		nbt.putString("sign_length1", "mtrsignage_exit");
		nbt.putString("sign_length2", "mtrsignage_platform");
		nbt.putLongArray("selected_ids", new long[]{c1Encoded});
		nbt.putString("custom_text_1", String.valueOf(a1Encoded));
		nbt.putString("custom_text_2", "9001");

		DecodedSign s = WorldSignReader.decodeFromNbt(
				"mtr:railway_sign_5_odd", "mtr:railway_sign_5_odd", new BlockPos(-3710, 40, -4430), nbt, MOCK_CTX).orElseThrow();
		assertEquals(DecodedSign.SignFamily.MTR_RAILWAY_SIGN, s.family());
		assertTrue(s.meaningful());
		assertTrue(s.exitCodes().contains("C1"));
		assertTrue(s.exitCodes().contains("A1"));
		assertTrue(s.platformIds().contains(9001L));
		assertEquals("鲤城", s.stationName());
	}

	@Test
	void decodesMtrRouteSign() {
		NbtCompound nbt = new NbtCompound();
		nbt.putLong("platform_id", 9001L);
		nbt.putInt("platform_ids_count", 1);
		nbt.putLong("platform_id_0", 9001L);

		DecodedSign s = WorldSignReader.decodeFromNbt(
				"mtr:route_sign_standing_light", "mtr:route_sign_standing_light", new BlockPos(-3710, 30, -4430), nbt, MOCK_CTX).orElseThrow();
		assertEquals(DecodedSign.SignFamily.MTR_ROUTE_SIGN, s.family());
		assertTrue(s.meaningful());
		assertEquals("鲤城", s.stationName());
		assertTrue(s.platformIds().contains(9001L));
	}

	@Test
	void decodesMtrDestinationStationSign() {
		NbtCompound nbt = new NbtCompound();
		nbt.putLong("source_station_id", 1001L);
		nbt.putLong("destination_station_id", 2002L);
		nbt.putInt("destination_station_ids_count", 1);
		nbt.putLong("destination_station_id_0", 2002L);

		DecodedSign s = WorldSignReader.decodeFromNbt(
				"mtr:destination_station_sign", "mtr:destination_station_sign", new BlockPos(-3710, 35, -4430), nbt, MOCK_CTX).orElseThrow();
		assertEquals(DecodedSign.SignFamily.MTR_DESTINATION_SIGN, s.family());
		assertTrue(s.meaningful());
		assertEquals("心湖", s.stationName());
		assertTrue(s.stationIds().contains(2002L));
	}

	@Test
	void decodesMtrStationNameSign() {
		DecodedSign s = WorldSignReader.decodeFromNbt(
				"mtr:station_name_entrance", "mtr:station_name_entrance", new BlockPos(-3710, 40, -4430), new NbtCompound(), MOCK_CTX).orElseThrow();
		assertEquals(DecodedSign.SignFamily.MTR_STATION_NAME, s.family());
		assertTrue(s.meaningful());
		assertEquals("鲤城", s.stationName());
	}

	@Test
	void decodesJsBlockPidsAndExitSign() {
		NbtCompound nbt = new NbtCompound();
		NbtList pids = new NbtList();
		pids.add(NbtLong.of(9001L));
		nbt.put("platform_ids", pids);
		nbt.putString("preset_id", "jcm:default");
		nbt.putString("message0", "往 心湖|To Sinwoo");

		DecodedSign s = WorldSignReader.decodeFromNbt(
				"jsblock:rv_pids", "jsblock:pids_5", new BlockPos(-3710, 32, -4430), nbt, MOCK_CTX).orElseThrow();
		assertEquals(DecodedSign.SignFamily.JSBLOCK_DISPLAY, s.family());
		assertTrue(s.meaningful());
		assertEquals("鲤城", s.stationName());
		assertTrue(s.platformIds().contains(9001L));
	}
}
