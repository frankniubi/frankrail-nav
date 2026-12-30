package ai.frankrail.nav.server;

import ai.frankrail.nav.core.FareControl;
import ai.frankrail.nav.core.HudStyle;
import ai.frankrail.nav.core.NavGuidanceSnapshot;
import ai.frankrail.nav.core.NavLeg;
import ai.frankrail.nav.core.NavPreferences;
import ai.frankrail.nav.core.NavRoute;
import ai.frankrail.nav.core.NavStage;
import ai.frankrail.nav.core.StationExit;
import ai.frankrail.nav.core.TransitMode;
import ai.frankrail.nav.core.TravelProfile;
import ai.frankrail.nav.core.TurnAction;
import ai.frankrail.nav.core.TurnInstruction;
import ai.frankrail.nav.net.NavNetworking;
import ai.frankrail.nav.net.NavStateCodec;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests {@link LiveMtrBridge} bus classification, {@link Packet3dGuideSender} virtual display
 * layout/styles, and {@link NavStateCodec} round-trip serialization.
 */
final class ServerGuidanceAndBridgeTest {

	@Test
	void liveMtrBridgeClassifiesYutongBusSeparatelyFromMetroAndLightRail() {
		// FrankRail Y1路/Y2路 run yutong_zk6108 on invisible TRAIN/LIGHT_RAIL tracks -> MUST be BUS!
		assertEquals(TransitMode.BUS, LiveMtrBridge.classifyTransitMode(
				"TRAIN", "LIGHT_RAIL", List.of("yutong_zk6108_green"), "Y1路|Route Y1"));
		assertEquals(TransitMode.BUS, LiveMtrBridge.classifyTransitMode(
				"TRAIN", "LIGHT_RAIL", List.of("kia_granbird_parkway"), "Y2路|Route Y2"));
		assertEquals(TransitMode.BUS, LiveMtrBridge.classifyTransitMode(
				"BUS", "NORMAL", List.of(), "新公交"));

		assertEquals(TransitMode.METRO, LiveMtrBridge.classifyTransitMode(
				"TRAIN", "NORMAL", List.of("mlr"), "14号线|Line 14"));
		assertEquals(TransitMode.LIGHT_RAIL, LiveMtrBridge.classifyTransitMode(
				"TRAIN", "LIGHT_RAIL", List.of("light_rail_1"), "LITRAM 鲤城电车"));
		assertEquals(TransitMode.HSR, LiveMtrBridge.classifyTransitMode(
				"TRAIN", "HIGH_SPEED", List.of("cr400bf"), "G101"));
		assertEquals(TransitMode.AIRPLANE, LiveMtrBridge.classifyTransitMode(
				"AIRPLANE", "NORMAL", List.of("a320"), "LCY-IVN"));
		assertEquals(TransitMode.BOAT, LiveMtrBridge.classifyTransitMode(
				"BOAT", "NORMAL", List.of("ferry"), "欢迎轮渡"));
		assertEquals(TransitMode.CABLE_CAR, LiveMtrBridge.classifyTransitMode(
				"CABLE_CAR", "NORMAL", List.of("cable_car"), "恶魔岛环"));
	}

	@Test
	void packet3dGuideSenderUsesNegativeVirtualIdsAndHonorsPauseAndMinimalStyle() {
		List<double[]> chevrons = List.of(
				new double[]{10.0, 64.0, 20.0, 90.0, 0.0, 0x2EE6D6},
				new double[]{18.0, 64.0, 20.0, 90.0, 1.0, 0xFFB020}
		);
		double[] turnPt = new double[]{25.0, 64.0, 20.0};
		double[] portalPt = new double[]{40.0, 64.0, 20.0};

		// Paused -> zero entities
		assertTrue(Packet3dGuideSender.buildDisplaySpecs(
				true, true, false, false, 14, chevrons, turnPt, "↱ 65m 右转 · 龙门大道", portalPt, "由此进站 · C1口", 0x00A878
		).isEmpty());

		// Standard -> chevrons + turn label + 2 portal beacon markers, all negative virtual IDs
		var std = Packet3dGuideSender.buildDisplaySpecs(
				true, false, false, false, 14, chevrons, turnPt, "↱ 65m 右转 · 龙门大道", portalPt, "由此进站 · C1口", 0x00A878
		);
		assertEquals(5, std.size());
		for (var spec : std) {
			assertTrue(spec.virtualId() < 0, "Virtual entity ID must be negative");
		}
		assertEquals(65.7, std.get(0).y(), 0.01); // y + 1.7

		// Minimal -> hides continuous road chevrons, keeps turn highlight + portal beacon
		var min = Packet3dGuideSender.buildDisplaySpecs(
				true, false, false, true, 14, chevrons, turnPt, "↱ 65m 右转 · 龙门大道", portalPt, "由此进站 · C1口", 0x00A878
		);
		assertEquals(3, min.size());

		// On-board transit -> hides road chevrons & turn label, keeps optional portal beacon only
		var onboard = Packet3dGuideSender.buildDisplaySpecs(
				true, false, true, false, 14, chevrons, turnPt, "↱ 65m 右转 · 龙门大道", portalPt, "准备下车 · 心湖站", 0x00A878
		);
		assertEquals(2, onboard.size());
	}

	@Test
	void navStateCodecRoundTripsFullMultiModalRouteAndCompression() {
		StationExit c1 = new StationExit(1, 1001L, "鲤城", "Li City", "C1", -3710, 40, -4430, 12, 4.2f, FareControl.GATED, "龙门大道");
		StationExit a1 = new StationExit(2, 2002L, "心湖", "Sinwoo", "A1", 2340, 72, -4700, 99, 3.0f, FareControl.GATED, "广渠道");

		NavLeg driveLeg = new NavLeg(
				NavLeg.LegKind.DRIVE, null, 0L, 0L, 0L,
				"驾车前往 鲤城站 C1口", "沿龙门大道行驶 180m", 0x06B6D4, 180.0, 20.0, 0,
				c1, null, List.of(),
				List.of(new double[]{-3890, 40, -4430}, new double[]{-3710, 40, -4430}),
				List.of(new TurnInstruction(1, -3710, 40, -4430, TurnAction.RIGHT, "龙门大道", "前往 鲤城站 C1口", 180.0, 90f))
		);
		NavLeg transitLeg = new NavLeg(
				NavLeg.LegKind.TRANSIT, TransitMode.METRO, 14001L, 9001L, 9010L,
				"14号线（往 心湖）", "乘坐 10 站至 心湖站", 0x00A878, 5880.0, 290.0, 10,
				c1, a1, List.of("航天湾北", "好爆污", "海鷟路"),
				List.of(new double[]{-3710, 30, -4430}, new double[]{2340, 50, -4700}),
				List.of()
		);
		NavRoute route = new NavRoute(
				"推荐 · 最快到达", "驾车 180m → 14号线 10站 → 心湖站 A1口",
				6120.0, 330.0, 0,
				List.of(driveLeg, transitLeg),
				List.of(new double[]{-3890, 40, -4430, 0, 0x06B6D4}, new double[]{2340, 72, -4700, 2, 0x00A878})
		);
		NavGuidanceSnapshot snap = new NavGuidanceSnapshot(
				true, false, NavStage.DRIVING_TO_EXIT, TurnAction.RIGHT,
				"前方 65m 右转 → 龙门大道", "往 鲤城站 C1口 · 换乘 14号线",
				65.0, 6120.0, 330.0, 0, 1, 0x00A878, "心湖站 A1口",
				false, true, false, 1, List.of(), new double[]{-3710, 40, -4430}, "鲤城站 C1口 · 由此进站"
		);
		NavPreferences prefs = NavPreferences.defaults().withAvoidHsr(true).withAvoidAirplane(true);

		JsonObject encoded = NavStateCodec.encodeState(
				true, false, false, 0, "心湖站 A1口", 2340, 72, -4700,
				HudStyle.FULL, snap, prefs, List.of(route),
				List.of(new NavStateCodec.WaypointInfo(2340, 72, -4700, 2, "心湖站 A1口")),
				false
		);

		// Verify GZIP compression helper round-trip
		byte[] rawJson = NavNetworking.GSON.toJson(encoded).getBytes(java.nio.charset.StandardCharsets.UTF_8);
		byte[] gz = NavNetworking.gzip(rawJson);
		assertNotNull(gz);
		assertTrue(gz.length < rawJson.length);
		assertArrayEquals(rawJson, NavNetworking.gunzip(gz));

		NavStateCodec.DecodedNavState decoded = NavStateCodec.decodeState(encoded);
		assertTrue(decoded.active());
		assertFalse(decoded.paused());
		assertEquals(HudStyle.FULL, decoded.hudStyle());
		assertTrue(decoded.prefs().avoidHsr());
		assertTrue(decoded.prefs().avoidAirplane());
		assertFalse(decoded.prefs().avoidBus());
		assertEquals(1, decoded.routes().size());
		assertEquals("推荐 · 最快到达", decoded.routes().get(0).labelZh());
		assertEquals(2, decoded.routes().get(0).legs().size());
		assertEquals(TransitMode.METRO, decoded.routes().get(0).legs().get(1).transitMode());
		assertEquals("前方 65m 右转 → 龙门大道", decoded.snapshot().primaryTextZh());
		assertEquals("鲤城站 C1口 · 由此进站", decoded.snapshot().portalBeaconLabelZh());
	}
}
