package ai.frankrail.nav.server;

import ai.frankrail.nav.client.NavMiniMapOverlay;
import ai.frankrail.nav.core.*;
import ai.frankrail.nav.net.RouteJudgeClient;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression suite for the 4 playtest bugs + OSS Multimodal Routing Upgrade (Layers 1-3):
 * <ul>
 *   <li>Bug 1: In-station direct boarding at 十六机场铁路站 Plat E -> C43 联邦废墟 (0 outdoor exit walk)</li>
 *   <li>Bug 2: NavMiniMapOverlay suppression during in-station &amp; transit phases</li>
 *   <li>Bug 3 &amp; 4: 树园都会 (Y=11..112) -> 东滨站 / 桃北大道 / 桃源山坡道 under HSR+Metro (no Air/Boat)</li>
 *   <li>ExitRole semantics (1,213 exits): 树园北 non-exit guard &amp; dual-purpose street exits</li>
 *   <li>Truthful PlanDiagnostics explainFailure &amp; Layer 2/3 fail-open hooks</li>
 * </ul>
 */
class NavInStationAndRaptorUpgradeTest {

    private static NavGraph realGraph;

    @BeforeAll
    static void loadRealGraph() throws Exception {
        try (InputStream in = NavInStationAndRaptorUpgradeTest.class.getResourceAsStream(
                "/assets/frankrail_nav/data/nav_graph.bin.gz")) {
            assertNotNull(in, "Bundled nav_graph.bin.gz must be present on test classpath");
            realGraph = NavGraphCodec.loadFromGzip(in);
        }
        assertTrue(realGraph.nodes().size() > 50_000, "Expected full v5 real-world graph");
        assertTrue(realGraph.exitSemantics().explicitEntryCount() >= 1200,
                "Expected bundled 1,213-exit exit_semantics.json to load automatically, got "
                        + realGraph.exitSemantics().explicitEntryCount());
    }

    @Test
    void bug1_inStationDirectBoardingAtIvenAirportRailsPlatEToCommonwealthViaC43() {
        List<SearchCandidate> hits = NavSearch.search(realGraph, "联邦废墟", -744, -103, 5);
        assertFalse(hits.isEmpty(), "Search must find 联邦废墟站");
        NavTarget commonwealth = NavTarget.fromSearchCandidate(hits.get(0), false);

        // Player standing right on 十六机场铁路站 Platform E looking at C43
        NavPlanResult res = NavRouter.plan(realGraph, -744.0, 64.0, -103.0, false,
                commonwealth, NavPreferences.defaults());
        assertTrue(res.ok(), "In-station trip to 联邦废墟 must succeed: " + res.failureReasonZh());
        NavRoute best = res.routes().get(0);
        assertFalse(best.legs().isEmpty());

        // Must skip outdoor Exit A1 road leg completely and start directly on TRANSIT C43!
        NavLeg firstLeg = best.legs().get(0);
        assertEquals(NavLeg.LegKind.TRANSIT, firstLeg.kind(),
                "Player already on Platform E must NOT get an outdoor walk leg to Exit A1; legs=" + best.legs());
        assertTrue(firstLeg.titleZh().contains("C43"),
                "Expected direct C43 HSR boarding, got: " + firstLeg.titleZh());
        assertEquals("E", firstLeg.boardPlatformName(),
                "Expected boarding Platform E for C43");

        // Verify NavSession immediately shows in-station Platform Guidance (and WAITING_PLATFORM near Plat E)
        NavSession session = new NavSession(res.routes(), 0, NavPreferences.defaults(),
                HudStyle.STANDARD, commonwealth.labelZh(), realGraph);
        NavGuidanceSnapshot snapAtPlayer = session.update(-744.0, 64.0, -103.0, 0f, 0.0, false, null, null, 47, 1000L);
        assertNotNull(snapAtPlayer.platformGuidance(), "Platform guidance must be active immediately");
        assertTrue(snapAtPlayer.platformGuidance().insideStation(),
                "Player at (-744,64,-103) must be detected inside 十六机场铁路站");
        assertEquals("E", snapAtPlayer.platformGuidance().platformName());
        assertTrue(snapAtPlayer.stage() == NavStage.ENTERING_STATION || snapAtPlayer.stage() == NavStage.WAITING_PLATFORM);

        // Stepping within 18m of Platform E center (-751, 63, -122) transitions directly to WAITING_PLATFORM
        NavGuidanceSnapshot snapOnPlat = session.update(-751.0, 63.0, -120.0, 0f, 0.0, false, null, null, 42, 2000L);
        assertEquals(NavStage.WAITING_PLATFORM, snapOnPlat.stage());
        assertTrue(snapOnPlat.platformGuidance() != null && snapOnPlat.platformGuidance().insideStation());

        // Also verify WALK_PLUS_TRANSIT produces 0 outdoor access leg
        NavPlanResult wt = NavRouter.plan(realGraph, -744.0, 64.0, -103.0, false,
                commonwealth, NavPreferences.defaults().withProfile(TravelProfile.WALK_PLUS_TRANSIT));
        assertTrue(wt.ok());
        assertEquals(NavLeg.LegKind.TRANSIT, wt.routes().get(0).legs().get(0).kind());
    }

    @Test
    void bug2_miniMapHiddenOnInStationAndTransitLegsAndVisibleOnOutdoorRoads() {
        NavLeg outdoorDrive = new NavLeg(NavLeg.LegKind.DRIVE, null, 0L, 0L, 0L,
                "驾车前往 东滨站", "经 桃深潭道", 0x06B6D4, 500, 40, 0, null, null, List.of(), List.of(), List.of());
        NavLeg outdoorWalk = new NavLeg(NavLeg.LegKind.WALK, null, 0L, 0L, 0L,
                "步行前往 桃北大道", "经 桃北大道 步行前往", 0x38BDF8, 120, 30, 0, null, null, List.of(), List.of(), List.of());
        NavLeg indoorTransfer = new NavLeg(NavLeg.LegKind.WALK, null, 0L, 0L, 0L,
                "站内换乘至 十六机场空港站 E4口", "站内换乘通道约 33m", 0x38BDF8, 33, 35, 0, null, null, List.of(), List.of(), List.of());
        NavLeg transitLeg = new NavLeg(NavLeg.LegKind.TRANSIT, TransitMode.METRO, 1L, 2L, 3L,
                "乘坐 3X（地铁）", "树园南站 上车", 0x00A878, 1200, 90, 2, null, null, List.of(), List.of(), List.of());
        PlatformGuidanceInfo inStationPg = new PlatformGuidanceInfo(
                10L, "E3", 100, 84, 150, 1L, "3X", "3X", "沙毁", 0x00A878,
                "GATED", 0.0, "同层", "Same level", 65.0, true, 40, false, "", "", "", true);
        PlatformGuidanceInfo outsidePg = new PlatformGuidanceInfo(
                10L, "E3", 100, 84, 150, 1L, "3X", "3X", "沙毁", 0x00A878,
                "GATED", 0.0, "同层", "Same level", 220.0, false, 40, false, "", "", "", false);

        // Must hide on ALL in-station / platform / transfer / on-board / arrived states
        assertTrue(NavMiniMapOverlay.shouldHideForNavigationState(NavStage.ENTERING_STATION, transitLeg, inStationPg));
        assertTrue(NavMiniMapOverlay.shouldHideForNavigationState(NavStage.WAITING_PLATFORM, transitLeg, inStationPg));
        assertTrue(NavMiniMapOverlay.shouldHideForNavigationState(NavStage.ON_BOARD, transitLeg, null));
        assertTrue(NavMiniMapOverlay.shouldHideForNavigationState(NavStage.ARRIVED, outdoorWalk, null));
        assertTrue(NavMiniMapOverlay.shouldHideForNavigationState(NavStage.WALKING_DIRECT, indoorTransfer, null));
        assertTrue(NavMiniMapOverlay.shouldHideForNavigationState(NavStage.WALKING_DIRECT, outdoorWalk, inStationPg));

        // Must stay visible on outdoor roads
        assertFalse(NavMiniMapOverlay.shouldHideForNavigationState(NavStage.DRIVING_DIRECT, outdoorDrive, null));
        assertFalse(NavMiniMapOverlay.shouldHideForNavigationState(NavStage.DRIVING_TO_EXIT, outdoorDrive, outsidePg));
        assertFalse(NavMiniMapOverlay.shouldHideForNavigationState(NavStage.WALKING_DIRECT, outdoorWalk, null));
        assertFalse(NavMiniMapOverlay.shouldHideForNavigationState(NavStage.WALKING_FROM_EXIT, outdoorWalk, null));
    }

    @Test
    void bug3And4_shuyuanMetroAllLevelsToDongbinAndDoyueSaiCorridorsSucceedWithoutAirOrBoat() {
        NavPreferences wtNoAirBoat = NavPreferences.defaults()
                .withProfile(TravelProfile.WALK_PLUS_TRANSIT)
                .withAvoidAirplane(true)
                .withAvoidBoat(true);
        NavPreferences dtNoAirBoat = NavPreferences.defaults()
                .withProfile(TravelProfile.DRIVE_PLUS_TRANSIT)
                .withAvoidAirplane(true)
                .withAvoidBoat(true);

        List<SearchCandidate> dbHits = NavSearch.search(realGraph, "东滨", 40, -172, 5);
        assertFalse(dbHits.isEmpty(), "Search must find 东滨站");
        NavTarget dongbin = NavTarget.fromSearchCandidate(dbHits.get(0), false);

        // All vertical layers of 树园都会 Metropolitan: FA(Y=11), L4(26/28), L10(34), Concourse(48), Mid(64), Sky(112)
        double[][] shuyuanLevels = {
                {18.5, 11.0, -172.0},
                {22.0, 28.0, -172.0},
                {22.0, 34.0, -172.0},
                {22.0, 48.0, -172.0},
                {22.0, 64.0, -172.0},
                {40.0, 112.0, -212.0}
        };
        for (double[] pos : shuyuanLevels) {
            NavPlanResult rw = NavRouter.plan(realGraph, pos[0], pos[1], pos[2], false, dongbin, wtNoAirBoat);
            assertTrue(rw.ok(), "Shuyuan Y=" + pos[1] + " -> Dongbin WALK_PLUS_TRANSIT failed: " + rw.failureReasonZh());
            assertTrue(NavRouter.passesHardGeometryGate(rw.routes().get(0)));

            NavPlanResult rd = NavRouter.plan(realGraph, pos[0], pos[1], pos[2], false, dongbin, dtNoAirBoat);
            assertTrue(rd.ok(), "Shuyuan Y=" + pos[1] + " -> Dongbin DRIVE_PLUS_TRANSIT failed: " + rd.failureReasonZh());
            assertTrue(NavRouter.passesHardGeometryGate(rd.routes().get(0)));
        }

        // Named-road corridor targets: 桃北大道 (Doyuesai Ave) AND isolated 桃源山坡道 (Doyue Sai Hill Rd)
        for (String roadQuery : new String[]{"桃北大道", "桃源山坡道"}) {
            List<SearchCandidate> roadHits = NavSearch.search(realGraph, roadQuery, 40, -172, 5);
            assertFalse(roadHits.isEmpty(), "Search must find " + roadQuery);
            NavTarget roadTarget = NavTarget.fromSearchCandidate(roadHits.get(0), false);
            assertEquals(NavTarget.Kind.ROAD_CORRIDOR, roadTarget.kind());

            for (double[] pos : new double[][]{{18.5, 11.0, -172.0}, {22.0, 34.0, -172.0}, {22.0, 48.0, -172.0}, {22.0, 64.0, -172.0}}) {
                NavPlanResult rw = NavRouter.plan(realGraph, pos[0], pos[1], pos[2], false, roadTarget, wtNoAirBoat);
                assertTrue(rw.ok(), "Shuyuan Y=" + pos[1] + " -> " + roadQuery + " WT failed: " + rw.failureReasonZh());

                NavPlanResult rd = NavRouter.plan(realGraph, pos[0], pos[1], pos[2], false, roadTarget, dtNoAirBoat);
                assertTrue(rd.ok(), "Shuyuan Y=" + pos[1] + " -> " + roadQuery + " DT failed: " + rd.failureReasonZh());
            }
        }

        // Surface DRIVE_ONLY to 桃北大道 multi-segment corridor succeeds cleanly
        NavTarget doyuesaiAve = NavTarget.fromSearchCandidate(
                NavSearch.search(realGraph, "桃北大道", 92, -306, 5).get(0), false);
        NavPlanResult driveAve = NavRouter.plan(realGraph, 92.0, 68.0, -306.0, false,
                doyuesaiAve, NavPreferences.driveOnly());
        assertTrue(driveAve.ok(), "Surface DRIVE_ONLY -> 桃北大道 must succeed: " + driveAve.failureReasonZh());
    }

    @Test
    void exitSemanticsGuardBlocksShuyuanNorthNonExitsAndPreservesDualPurposeStreetExits() {
        long shuyuanNorthId = 4521694476361415476L;
        Set<String> platformHallCodes = Set.of("A1", "A2", "B1", "B2", "C1", "O0", "XU1");
        Set<String> streetExitCodes = Set.of("E1", "E2", "E3", "E4", "E5", "E6", "E8");

        for (StationExit ex : realGraph.exitsForStation(shuyuanNorthId)) {
            ExitRole role = realGraph.exitRoleOf(ex);
            String code = ex.exitCode().toUpperCase();
            if (platformHallCodes.contains(code)) {
                assertEquals(ExitRole.PLATFORM_HALL, role, "树园北 " + code + " must be PLATFORM_HALL");
            } else if ("E7".equals(code)) {
                assertEquals(ExitRole.TRANSFER_CORRIDOR, role, "树园北 E7 must be TRANSFER_CORRIDOR");
            } else if ("B0".equals(code)) {
                assertEquals(ExitRole.WALKWAY_TUNNEL, role, "树园北 B0 must be WALKWAY_TUNNEL");
            } else if (streetExitCodes.contains(code)) {
                assertEquals(ExitRole.STREET_EXIT, role, "树园北 " + code + " must remain STREET_EXIT");
            }
        }

        // Hub search for 树园北 must NEVER select A1/A2/B1/B2/C1/O0/XU1/E7 as its representative exit
        List<SearchCandidate> snSearch = NavSearch.search(realGraph, "树园北", 92, -306, 5);
        assertFalse(snSearch.isEmpty());
        for (SearchCandidate c : snSearch) {
            if (c.stationId() == shuyuanNorthId && !c.exitCode().isEmpty()) {
                assertFalse(platformHallCodes.contains(c.exitCode().toUpperCase()),
                        "Search must never pick platform hall as street exit: " + c.exitCode());
                assertNotEquals("E7", c.exitCode().toUpperCase());
            }
        }

        // Verify a real route arriving at 树园北 street area never uses platform halls or E7 as street exit
        NavPlanResult toSn = NavRouter.plan(realGraph, 92.0, 68.0, -306.0, false,
                NavTarget.fromSearchCandidate(snSearch.get(0), false), NavPreferences.defaults());
        assertTrue(toSn.ok(), "Route to 树园北 must succeed: " + toSn.failureReasonZh());
        for (NavLeg l : toSn.routes().get(0).legs()) {
            if (l.kind() != NavLeg.LegKind.TRANSIT && l.entryExit() != null && l.entryExit().stationId() == shuyuanNorthId) {
                assertFalse(platformHallCodes.contains(l.entryExit().exitCode().toUpperCase()));
            }
            if (l.kind() != NavLeg.LegKind.TRANSIT && l.alightExit() != null && l.alightExit().stationId() == shuyuanNorthId) {
                assertFalse(platformHallCodes.contains(l.alightExit().exitCode().toUpperCase()));
            }
        }

        // Dual-purpose street exits must remain STREET_EXIT (never over-filtered)
        int verifiedDual = 0;
        for (StationExit ex : realGraph.exits()) {
            String st = ex.stationNameZh();
            String code = ex.exitCode().toUpperCase();
            if ((st.contains("册那河湾") && "E1".equals(code))
                    || (st.contains("天然公园") && "E1".equals(code))
                    || (st.contains("沙城") && "B1".equals(code))
                    || (st.contains("鼓浪屿") && "E3".equals(code))
                    || (st.contains("古洞") && "A1".equals(code))) {
                assertEquals(ExitRole.STREET_EXIT, realGraph.exitRoleOf(ex),
                        "Dual-purpose street exit must stay STREET_EXIT: " + st + " " + code);
                verifiedDual++;
            }
        }
        assertTrue(verifiedDual >= 4, "Expected to verify dual-purpose street exits, checked=" + verifiedDual);
    }

    @Test
    void truthfulExplainFailureNeverBlamesAvoidanceWhenUnfilteredPathAlsoImpossible() {
        NavPreferences avoidAirBoat = NavPreferences.defaults()
                .withProfile(TravelProfile.WALK_PLUS_TRANSIT)
                .withAvoidAirplane(true)
                .withAvoidBoat(true);

        // Truly unreachable coordinates far out in empty ocean/void
        NavPlanResult voidRes = NavRouter.plan(realGraph, 22.0, 34.0, -172.0, false,
                99999.0, 64.0, 99999.0, false, "远海测试点", avoidAirBoat);
        assertFalse(voidRes.ok());
        assertFalse(voidRes.failureReasonZh().contains("避开偏好"),
                "Must NOT falsely blame avoidance settings when no route exists even unfiltered: "
                        + voidRes.failureReasonZh());
        assertFalse(voidRes.failureReasonZh().contains("component") || voidRes.failureReasonZh().contains("RAPTOR"),
                "Failure copy must contain zero dev jargon: " + voidRes.failureReasonZh());

        // Conversely, when an unfiltered transit route DOES exist (树园都会 -> 东滨) and user blocks Metro/HSR/LRT/Bus:
        NavTarget dongbin = NavTarget.fromSearchCandidate(
                NavSearch.search(realGraph, "东滨", 40, -172, 5).get(0), false);
        NavPreferences onlyAir = NavPreferences.defaults()
                .withProfile(TravelProfile.WALK_PLUS_TRANSIT)
                .withAvoidMetro(true)
                .withAvoidHsr(true)
                .withAvoidLightRail(true)
                .withAvoidBus(true)
                .withAvoidBoat(true)
                .withAvoidCableCar(true);
        NavPlanResult filteredOut = NavRouter.plan(realGraph, 22.0, 34.0, -172.0, false, dongbin, onlyAir);
        assertFalse(filteredOut.ok());
        assertTrue(filteredOut.failureReasonZh().contains("避开偏好"),
                "When unfiltered transit path DOES exist, failure MUST honestly report avoidance filter: "
                        + filteredOut.failureReasonZh());
    }

    @Test
    void mlWeightsOverlayQuarantineLearnedBridgeAndOfflineFailOpen() {
        // Synthetic graph with two parallel roads (edge 0 direct 200m, edge 1 detour 260m)
        // plus a disconnected island (node 3 -> node 4, 10m gap from node 2 to node 3)
        NavNode n0 = new NavNode(0, 0, 64, 0, LayerKind.SURFACE);
        NavNode n1 = new NavNode(1, 100, 64, 30, LayerKind.SURFACE);
        NavNode n2 = new NavNode(2, 200, 64, 0, LayerKind.SURFACE);
        NavNode n3 = new NavNode(3, 210, 64, 0, LayerKind.SURFACE);
        NavNode n4 = new NavNode(4, 360, 64, 0, LayerKind.SURFACE);

        RoadEdge direct = new RoadEdge(10, 0, 2, new float[]{0, 64, 0, 100, 64, 0, 200, 64, 0},
                200f, 8f, Passability.DRIVABLE_STANDARD, LayerKind.SURFACE, "flat_avenue", "直达路", "Direct Ave", false);
        RoadEdge detourA = new RoadEdge(11, 0, 1, new float[]{0, 64, 0, 100, 64, 30},
                105f, 8f, Passability.DRIVABLE_STANDARD, LayerKind.SURFACE, "flat_avenue", "绕行路", "Detour Rd", false);
        RoadEdge detourB = new RoadEdge(12, 1, 2, new float[]{100, 64, 30, 200, 64, 0},
                105f, 8f, Passability.DRIVABLE_STANDARD, LayerKind.SURFACE, "flat_avenue", "绕行路", "Detour Rd", false);
        RoadEdge islandEdge = new RoadEdge(13, 3, 4, new float[]{210, 64, 0, 360, 64, 0},
                150f, 8f, Passability.DRIVABLE_STANDARD, LayerKind.SURFACE, "flat_avenue", "岛屿路", "Island Rd", false);

        NavGraph base = new NavGraph(List.of(n0, n1, n2, n3, n4),
                List.of(direct, detourA, detourB, islandEdge), List.of(), List.of(), "test-ml");

        // 1. Without ML overlay: direct edge 10 wins (0 -> 2), and 0 -> 4 fails due to 10m gap
        NavPlanResult baseDirect = NavRouter.plan(base, 0, 64, 0, 200, 64, 0, "终点", NavPreferences.driveOnly());
        assertTrue(baseDirect.ok());
        assertTrue(baseDirect.routes().get(0).summaryZh().contains("直达路"), baseDirect.routes().get(0).summaryZh());

        NavPlanResult baseDisconnected = NavRouter.plan(base, 0, 64, 0, 360, 64, 0, "岛屿", NavPreferences.driveOnly());
        assertFalse(baseDisconnected.ok(), "Disconnected island must fail without learned bridge");

        // 2. Apply parsed Layer 3 ML weights JSON: quarantine edge 10 + add learned bridge 2 <-> 3
        String mlJson = """
                {
                  "graph_hash": "test-ml",
                  "updated_at": 1735560000,
                  "edge_penalties": {"10": 5.5, "11": 0.9},
                  "quarantined_edges": [10],
                  "exit_scores": {"100:A1": 0.05},
                  "transfer_sec": {"10->20": 42},
                  "learned_bridges": [{"from_node": 2, "to_node": 3, "length_m": 10.0, "mode": "DRIVE"}]
                }
                """;
        MlWeightsOverlay overlay = MlWeightsOverlay.parseJson(mlJson, "\"v1\"");
        assertEquals(MlWeightsOverlay.QUARANTINE_PENALTY, overlay.edgePenaltyMultiplier(10), 1e-6);
        assertEquals(0.9, overlay.edgePenaltyMultiplier(11), 1e-6);
        assertEquals(0.05, overlay.exitUsabilityScore(100L, "a1"), 1e-6);
        assertEquals(42.0, overlay.transferSecOrDefault(20L, 10L, 99.0), 1e-6);
        assertEquals(1, overlay.learnedBridges().size());

        NavGraph withMl = base.withMlWeights(overlay);
        NavPlanResult rerouted = NavRouter.plan(withMl, 0, 64, 0, 200, 64, 0, "终点", NavPreferences.driveOnly());
        assertTrue(rerouted.ok());
        assertTrue(rerouted.routes().get(0).summaryZh().contains("绕行路"),
                "Quarantined edge 10 must be avoided in favor of 绕行路: " + rerouted.routes().get(0).summaryZh());

        NavPlanResult bridged = NavRouter.plan(withMl, 0, 64, 0, 360, 64, 0, "岛屿", NavPreferences.driveOnly());
        assertTrue(bridged.ok(), "Learned bridge 2<->3 must connect 0 -> 4 cleanly: " + bridged.failureReasonZh());

        // 3. RouteJudgeClient offline / blank URL must fail open cleanly without throwing
        RouteJudgeClient disabled = new RouteJudgeClient("");
        assertFalse(disabled.isEnabled());
        assertFalse(disabled.fetchMlWeightsAsync("").join().updated());
        assertFalse(disabled.judgeRoutesAsync("DRIVE_ONLY", 0, 64, 0, false, 200, 64, 0, "终点",
                baseDirect.routes()).join().applied());

        RouteJudgeClient offline = new RouteJudgeClient("http://127.0.0.1:1");
        assertTrue(offline.isEnabled());
        assertFalse(offline.fetchMlWeightsAsync("").join().updated());
    }

    @Test
    void warmMcRaptorMultimodalQueryLatencyUnderBudget() {
        // Warm up CSR TransitNetworkIndex once
        NavTarget dongbin = NavTarget.fromSearchCandidate(
                NavSearch.search(realGraph, "东滨", 40, -172, 5).get(0), false);
        NavTarget commonwealth = NavTarget.fromSearchCandidate(
                NavSearch.search(realGraph, "联邦废墟", -744, -103, 5).get(0), false);
        NavPreferences dt = NavPreferences.defaults();
        assertTrue(NavRouter.plan(realGraph, 22, 34, -172, false, dongbin, dt).ok());

        long t0 = System.nanoTime();
        int runs = 20;
        for (int i = 0; i < runs; i++) {
            NavTarget t = (i % 2 == 0) ? dongbin : commonwealth;
            double sx = (i % 2 == 0) ? 22.0 : -744.0;
            double sy = (i % 2 == 0) ? 34.0 : 64.0;
            double sz = (i % 2 == 0) ? -172.0 : -103.0;
            NavPlanResult r = NavRouter.plan(realGraph, sx, sy, sz, false, t, dt);
            assertTrue(r.ok());
        }
        double avgMs = (System.nanoTime() - t0) / 1_000_000.0 / runs;
        assertTrue(avgMs < 25.0, "Warm McRAPTOR multimodal planning avg should be < 25 ms, got " + avgMs + " ms");
    }
}
