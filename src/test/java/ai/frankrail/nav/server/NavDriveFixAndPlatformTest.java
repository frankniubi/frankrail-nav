package ai.frankrail.nav.server;

import ai.frankrail.nav.core.FareControl;
import ai.frankrail.nav.core.HudStyle;
import ai.frankrail.nav.core.LayerKind;
import ai.frankrail.nav.core.LockedTransitLeg;
import ai.frankrail.nav.core.NavGraph;
import ai.frankrail.nav.core.NavGraphCodec;
import ai.frankrail.nav.core.NavGuidanceSnapshot;
import ai.frankrail.nav.core.NavLeg;
import ai.frankrail.nav.core.NavNode;
import ai.frankrail.nav.core.NavPlanResult;
import ai.frankrail.nav.core.NavPreferences;
import ai.frankrail.nav.core.NavRoute;
import ai.frankrail.nav.core.NavRouter;
import ai.frankrail.nav.core.NavSearch;
import ai.frankrail.nav.core.NavSession;
import ai.frankrail.nav.core.NavStage;
import ai.frankrail.nav.core.NavTextFormatter;
import ai.frankrail.nav.core.Passability;
import ai.frankrail.nav.core.PlatformGuidanceInfo;
import ai.frankrail.nav.core.RoadEdge;
import ai.frankrail.nav.core.SearchCandidate;
import ai.frankrail.nav.core.StationExit;
import ai.frankrail.nav.core.TransitMode;
import ai.frankrail.nav.core.TransitRoute;
import ai.frankrail.nav.core.TransitStop;
import ai.frankrail.nav.core.TravelProfile;
import ai.frankrail.nav.core.TurnAction;
import ai.frankrail.nav.net.ClientCacheConfig;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies Phase 1 Drive/Walk reachability fixes (#240) and Part 2 Platform Guidance + Strip Map Config (#233).
 */
final class NavDriveFixAndPlatformTest {

    private static NavGraph realGraph;

    @BeforeAll
    static void loadGraph() throws Exception {
        Path p = Path.of("src/main/resources/assets/frankrail_nav/data/nav_graph.bin.gz");
        assertTrue(Files.exists(p), "Compiled nav_graph.bin.gz must exist at " + p);
        try (InputStream in = Files.newInputStream(p)) {
            realGraph = NavGraphCodec.loadFromGzip(in);
        }
    }

    @Test
    void graphComponentSizesPlatformIndexAndCircularTerminusWork() {
        assertTrue(realGraph.nodeCount() > 36_000);
        // Sample connected main road near (677, 66, -1686) -> large connected component (> 10,000 nodes)
        var hit = realGraph.findNearestEdge(677, 66, -1686, TravelProfile.DRIVE_ONLY, 40.0);
        assertNotNull(hit);
        int nid = hit.edge().fromNode();
        assertTrue(realGraph.driveComponentSizeOf(nid) >= 10_000,
                "Main road component size should be large, got " + realGraph.driveComponentSizeOf(nid));
        assertTrue(realGraph.walkComponentSizeOf(nid) >= 10_000,
                "Main walk component size should be large, got " + realGraph.walkComponentSizeOf(nid));
        assertEquals(0, realGraph.driveComponentSizeOf(-1));
        assertEquals(0, realGraph.walkComponentSizeOf(999_999_999));

        // Platform index lookup
        TransitRoute anyOp = realGraph.transitRoutes().stream()
                .filter(TransitRoute::isOperational)
                .findFirst().orElseThrow();
        TransitStop firstStop = anyOp.stops().get(0);
        TransitStop resolved = realGraph.transitPlatformById(firstStop.platformId());
        assertNotNull(resolved, "transitPlatformById must resolve real platform IDs");
        assertEquals(firstStop.stationId(), resolved.stationId());
        assertNull(realGraph.transitPlatformById(-999999999L));

        // Linear terminus vs circular/loop terminus
        TransitRoute linear = new TransitRoute(1L, "14号线", "Line 14", TransitMode.METRO, 0x00A878, 25f, 120f,
                List.of(
                        new TransitStop(101L, "1", 10L, "鲤城", 0, 40, 0, 10f),
                        new TransitStop(102L, "1", 20L, "心湖", 500, 40, 0, 10f),
                        new TransitStop(103L, "1", 30L, "飞行游场", 1000, 40, 0, 10f)
                ));
        assertEquals("飞行游场", linear.terminusNameZh(0));
        assertEquals("飞行游场", linear.terminusNameZh(1));
        assertEquals("14", linear.routeNumber());

        TransitRoute loopCw = new TransitRoute(2L, "北环", "North Loop Line", TransitMode.METRO, 0x3B82F6, 20f, 150f,
                List.of(
                        new TransitStop(201L, "1", 10L, "洞天", 0, 40, 0, 10f),
                        new TransitStop(202L, "1", 20L, "无想山", 500, 40, 0, 10f),
                        new TransitStop(203L, "1", 30L, "丽都", 500, 40, 500, 10f),
                        new TransitStop(204L, "1", 10L, "洞天", 0, 40, 0, 10f)
                ));
        TransitRoute loopCcw = new TransitRoute(3L, "北环", "North Loop Line", TransitMode.METRO, 0x3B82F6, 20f, 150f,
                List.of(
                        new TransitStop(301L, "2", 10L, "洞天", 0, 40, 0, 10f),
                        new TransitStop(302L, "2", 30L, "丽都", 500, 40, 500, 10f),
                        new TransitStop(303L, "2", 20L, "无想山", 500, 40, 0, 10f),
                        new TransitStop(304L, "2", 10L, "洞天", 0, 40, 0, 10f)
                ));
        assertTrue(loopCw.isCircular());
        assertEquals("无想山", loopCw.terminusNameZh(0), "Loop clockwise from 洞天 must show next station 无想山");
        assertEquals("丽都", loopCcw.terminusNameZh(0), "Loop anticlockwise from 洞天 must distinguish direction 丽都");
        assertNotEquals(loopCw.terminusNameZh(0), loopCcw.terminusNameZh(0));
    }

    @Test
    void taohuawuExitA1SucceedsInWalkOnlyAndDriveOnlyFrom677_66_neg1686() {
        // Exact user repro #230: (677, 66, -1686) -> Exit A1 · 桃花坞站 (596, 77, -1704)
        double sx = 677.0, sy = 66.0, sz = -1686.0;
        double gx = 596.0, gy = 77.0, gz = -1704.0;

        // 1. With goalIsStationExit = true
        NavPlanResult walkExit = NavRouter.plan(realGraph, sx, sy, sz, false, gx, gy, gz, false, true,
                "桃花坞站 A1口", NavPreferences.walkOnly());
        assertTrue(walkExit.ok(), "WALK_ONLY to 桃花坞 A1 (goalIsStationExit=true) must succeed: " + walkExit.failureReasonZh());
        assertTrue(NavRouter.passesHardGeometryGate(walkExit.routes().get(0)));
        assertTrue(walkExit.routes().get(0).totalDistanceM() < 250.0,
                "Route along 桃北大道 should be short (~90m), got " + walkExit.routes().get(0).totalDistanceM());

        NavPlanResult driveExit = NavRouter.plan(realGraph, sx, sy, sz, false, gx, gy, gz, false, true,
                "桃花坞站 A1口", NavPreferences.driveOnly());
        assertTrue(driveExit.ok(), "DRIVE_ONLY to 桃花坞 A1 (goalIsStationExit=true) must succeed: " + driveExit.failureReasonZh());
        assertTrue(NavRouter.passesHardGeometryGate(driveExit.routes().get(0)));
        assertTrue(driveExit.routes().get(0).totalDistanceM() < 250.0,
                "Drive route along 桃北大道 should be short (~90m), got " + driveExit.routes().get(0).totalDistanceM());

        // 2. Even via raw coordinates (goalIsStationExit = false), Anti-Island-Trap rescues 桃花坞 A1!
        NavPlanResult walkRaw = NavRouter.plan(realGraph, sx, sy, sz, gx, gy, gz, "桃花坞站 A1口", NavPreferences.walkOnly());
        assertTrue(walkRaw.ok(), "WALK_ONLY to 桃花坞 A1 via raw coords must succeed via Anti-Island-Trap: " + walkRaw.failureReasonZh());
        NavPlanResult driveRaw = NavRouter.plan(realGraph, sx, sy, sz, gx, gy, gz, "桃花坞站 A1口", NavPreferences.driveOnly());
        assertTrue(driveRaw.ok(), "DRIVE_ONLY to 桃花坞 A1 via raw coords must succeed via Anti-Island-Trap: " + driveRaw.failureReasonZh());
    }

    @Test
    void shuyuanDuhuiSearchAndModeSwitchResolveConnectedRoadDropoffWithoutStubTrap() {
        // 1. Search "树园都会" in Transit, Drive, and Walk must prefer connected surface exit (Y >= 70), NEVER underground MAIN Y=34!
        List<SearchCandidate> transitRes = NavSearch.search(realGraph, "树园都会", 677, -1686, 10, TravelProfile.DRIVE_PLUS_TRANSIT);
        assertFalse(transitRes.isEmpty());
        SearchCandidate hubTransit = transitRes.get(0);
        assertTrue(hubTransit.titleZh().contains("树园都会"), "Top result should be 树园都会站, got " + hubTransit.titleZh());
        assertTrue(hubTransit.y() >= 60.0,
                "Hub representative must prefer surface connected exit over underground MAIN Y=34, got Y=" + hubTransit.y());

        // DRIVE_ONLY search must exclude underground 2-node stub exits like F1 (Y=26) & B2 (Y=26)
        List<SearchCandidate> driveSearch = NavSearch.search(realGraph, "树园都会", 677, -1686, 20, TravelProfile.DRIVE_ONLY);
        assertFalse(driveSearch.isEmpty());
        for (SearchCandidate c : driveSearch) {
            if (c.stationId() == hubTransit.stationId()) {
                assertTrue(c.y() >= 60.0, "DRIVE_ONLY search must not return underground stub exit: " + c);
                assertNotEquals("F1", c.exitCode(), "Underground stub F1 must be excluded in DRIVE_ONLY");
                assertNotEquals("B2", c.exitCode(), "Underground stub B2 must be excluded in DRIVE_ONLY");
            }
        }

        // 2. Simulate stale MAIN Y=34 target from an earlier Transit search / saved favorite, then switch mode!
        SearchCandidate staleMain = new SearchCandidate(
                "station:" + hubTransit.stationId(),
                SearchCandidate.Category.STATION_EXIT,
                "树园都会站",
                "Shuyuan Metropolis",
                94.0, 34.0, -144.0,
                hubTransit.stationId(),
                "MAIN"
        );
        SearchCandidate resolvedDrive = NavSearch.resolveForProfile(
                realGraph, staleMain, 160.0, 67.0, -66.0, TravelProfile.DRIVE_ONLY);
        assertNotNull(resolvedDrive);
        assertTrue(resolvedDrive.y() >= 60.0,
                "Switching Transit -> Drive must resolve stale MAIN Y=34 to surface connected exit, got Y=" + resolvedDrive.y());

        SearchCandidate resolvedWalk = NavSearch.resolveForProfile(
                realGraph, staleMain, 160.0, 67.0, -66.0, TravelProfile.WALK_ONLY);
        assertNotNull(resolvedWalk);
        assertTrue(resolvedWalk.y() >= 60.0,
                "Switching Transit -> Walk must resolve stale MAIN Y=34 to surface connected exit, got Y=" + resolvedWalk.y());

        // Plan from nearby 市野路 (160, 67, -66) to resolvedDrive AND directly to stale MAIN with goalIsStationExit=true
        NavPlanResult driveToResolved = NavRouter.plan(realGraph, 160, 67, -66, false,
                resolvedDrive.x(), resolvedDrive.y(), resolvedDrive.z(), false, true,
                resolvedDrive.titleZh(), NavPreferences.driveOnly());
        assertTrue(driveToResolved.ok(), "DRIVE_ONLY to resolved 树园都会 must succeed: " + driveToResolved.failureReasonZh());
        assertTrue(NavRouter.passesHardGeometryGate(driveToResolved.routes().get(0)));

        NavPlanResult driveToMainDropoff = NavRouter.plan(realGraph, 160, 67, -66, false,
                94.0, 34.0, -144.0, false, true,
                "树园都会站", NavPreferences.driveOnly());
        assertTrue(driveToMainDropoff.ok(),
                "goalIsStationExit=true on 树园都会 MAIN (94,34,-144) must snap onto 环树南路 drop-off: "
                        + driveToMainDropoff.failureReasonZh());
        assertTrue(NavRouter.passesHardGeometryGate(driveToMainDropoff.routes().get(0)));

        NavPlanResult walkToMainDropoff = NavRouter.plan(realGraph, 160, 67, -66, false,
                94.0, 34.0, -144.0, false, true,
                "树园都会站", NavPreferences.walkOnly());
        assertTrue(walkToMainDropoff.ok(),
                "WALK_ONLY with goalIsStationExit=true on 树园都会 MAIN must succeed: "
                        + walkToMainDropoff.failureReasonZh());
    }

    @Test
    void cliffAndRooftopRefusalsRemainGreenAndFailureReasonLocalizesNaturally() {
        // Known-Y rooftop (973.5, 103, -5321.5) MUST stay refused
        NavPlanResult roofRefused = NavRouter.plan(realGraph, 725, 65, -1698, false,
                973.5, 103.0, -5321.5, false, "高楼屋顶", NavPreferences.driveOnly());
        assertFalse(roofRefused.ok(), "Known-Y rooftop must stay refused");

        // Known-Y cliff hilltop (583, 91, -1555) MUST stay refused
        NavPlanResult cliffRefused = NavRouter.plan(realGraph, 92, 68, -306, false,
                583.0, 91.0, -1555.0, false, "桃深潭站", NavPreferences.driveOnly());
        assertFalse(cliffRefused.ok(), "Known-Y cliff hilltop must stay refused");
        assertTrue(cliffRefused.failureReasonZh().contains("桃源山隧道"), cliffRefused.failureReasonZh());

        // Disconnected failure English localization (zero developer jargon!)
        String enWithRoad = NavTextFormatter.localizeFailureReason(
                "起终点位于暂未连通的道路片区，最近连通道路为「桃北大道」（约 12 米），建议开启「驾车+公交」跨区出行", false);
        assertTrue(enWithRoad.contains("separate road areas"), enWithRoad);
        assertTrue(enWithRoad.contains("桃北大道"), enWithRoad);
        assertFalse(enWithRoad.contains("component") || enWithRoad.contains("node") || enWithRoad.contains("stub"),
                "English failure message must contain zero dev jargon: " + enWithRoad);

        String enPlain = NavTextFormatter.localizeFailureReason(
                "起终点位于暂未连通的道路片区，建议开启「驾车+公交」跨区出行", false);
        assertTrue(enPlain.contains("Drive + Transit"), enPlain);
        assertTrue(NavTextFormatter.isServerReplanFailureChat("⚠ 起终点位于暂未连通的道路片区，建议开启「驾车+公交」跨区出行"));
    }

    @Test
    void unifiedOffroadRoutingAndStartDriveCompsAllowOffroad() {
        // Synthetic graph: start on an OFFROAD street -> connects to a station -> transit to destination!
        NavNode n0 = new NavNode(0, 0, 64, 0, LayerKind.SURFACE);
        NavNode n1 = new NavNode(1, 400, 64, 0, LayerKind.SURFACE);
        NavNode n2 = new NavNode(2, 4400, 64, 0, LayerKind.SURFACE);
        RoadEdge offroadAccess = new RoadEdge(0, 0, 1, new float[]{0, 64, 0, 200, 64, 0, 400, 64, 0},
                400f, 6f, Passability.DRIVABLE_OFFROAD, LayerKind.SURFACE, "dirt_path", "村道", "Village Rd", false);
        StationExit exStart = new StationExit(1, 10L, "起点站", "Start", "A1", 400, 64, 2, 1, 2f, FareControl.GATELESS, "村道");
        StationExit exEnd = new StationExit(2, 20L, "终点站", "End", "A1", 4400, 64, 2, 2, 2f, FareControl.GATELESS, "");
        TransitRoute rt = new TransitRoute(100L, "1号线", "Line 1", TransitMode.METRO, 0x00A878, 30f, 120f,
                List.of(
                        new TransitStop(1001L, "1", 10L, "起点站", 400, 50, 2, 10f),
                        new TransitStop(1002L, "1", 20L, "终点站", 4400, 50, 2, 10f)
                ));
        NavGraph g = new NavGraph(List.of(n0, n1, n2), List.of(offroadAccess), List.of(exStart, exEnd), List.of(rt), "test-offroad-hub");

        // 1. DRIVE_ONLY along offroad street tags offroad label ONLY when !allowOffroadWheels
        NavPlanResult drvDefault = NavRouter.plan(g, 0, 64, 0, 400, 64, 0, "起点站", NavPreferences.driveOnly());
        assertTrue(drvDefault.ok());
        assertTrue(drvDefault.routes().get(0).labelZh().contains("越野"), drvDefault.routes().get(0).labelZh());

        NavPlanResult drvOffroad = NavRouter.plan(g, 0, 64, 0, 400, 64, 0, "起点站",
                NavPreferences.driveOnly().withAllowOffroadWheels(true));
        assertTrue(drvOffroad.ok());
        assertFalse(drvOffroad.routes().get(0).labelZh().contains("越野"), drvOffroad.routes().get(0).labelZh());

        // 2. DRIVE_PLUS_TRANSIT starting on offroad street drives to hub & boards transit!
        NavPlanResult dtRes = NavRouter.plan(g, 0, 64, 0, 4400, 64, 2, "终点站", NavPreferences.defaults());
        assertTrue(dtRes.ok(), "DRIVE_PLUS_TRANSIT starting on offroad street must succeed: " + dtRes.failureReasonZh());
        assertEquals(NavLeg.LegKind.DRIVE, dtRes.routes().get(0).legs().get(0).kind(),
                "Should drive 400m on offroad street to transit hub");
        assertEquals(NavLeg.LegKind.TRANSIT, dtRes.routes().get(0).legs().get(1).kind());
    }

    @Test
    void platformGuidanceFloorHintsDyGuardTransferModeAndOneStopPreview() {
        // 1. Floor hint formatting rules
        assertEquals("同层", PlatformGuidanceInfo.formatFloorHintZh(0.0));
        assertEquals("Same level", PlatformGuidanceInfo.formatFloorHintEn(3.4));
        assertEquals("同层", PlatformGuidanceInfo.formatFloorHintZh(-3.4));
        assertEquals("下楼 15m (B3层)", PlatformGuidanceInfo.formatFloorHintZh(-15.0));
        assertEquals("Down 15m (B3)", PlatformGuidanceInfo.formatFloorHintEn(-15.0));
        assertEquals("下楼 4m (B1层)", PlatformGuidanceInfo.formatFloorHintZh(-3.6));
        assertEquals("Down 4m (B1)", PlatformGuidanceInfo.formatFloorHintEn(-3.6));
        assertEquals("下楼 60m (B9层)", PlatformGuidanceInfo.formatFloorHintZh(-60.0));
        assertEquals("上楼 10m (3F)", PlatformGuidanceInfo.formatFloorHintZh(10.0));
        assertEquals("Up 10m (3F)", PlatformGuidanceInfo.formatFloorHintEn(10.0));
        assertEquals("上楼 4m (2F)", PlatformGuidanceInfo.formatFloorHintZh(3.6));
        assertEquals("Up 4m (2F)", PlatformGuidanceInfo.formatFloorHintEn(3.6));

        // 2. Build a 2-leg in-station transfer route (Line 14 -> Line 13 at 鲤城站)
        StationExit exStart = new StationExit(1, 100L, "航天湾北", "Hangtianwan N", "A1",
                0, 64, 0, 0, 2f, FareControl.GATED, "航天路");
        StationExit exXfer = new StationExit(2, 200L, "鲤城", "Li City", "B1",
                1000, 64, 0, 0, 2f, FareControl.GATED, "龙门大道");
        StationExit exEnd = new StationExit(3, 300L, "十六机场空港", "Sixteen Airport", "A1",
                2000, 64, 0, 0, 2f, FareControl.GATED, "空港大道");

        NavLeg leg1 = new NavLeg(
                NavLeg.LegKind.TRANSIT, TransitMode.METRO, 14L, 1401L, 1403L,
                "乘坐 14号线（地铁）", "航天湾北站 上车 · 2 站至 鲤城站", 0x00A878,
                1000.0, 90.0, 2, exStart, exXfer, List.of("海鷟路"),
                List.of(new double[]{20, 44, 0}, new double[]{500, 44, 0}, new double[]{1000, 44, 0}),
                List.of(),
                "1", 20.0, 44.0, 0.0, "飞行游场", "2"
        );
        NavLeg leg2 = new NavLeg(
                NavLeg.LegKind.TRANSIT, TransitMode.METRO, 13L, 1301L, 1302L,
                "乘坐 13号线（地铁）", "鲤城站 上车 · 1 站至 十六机场空港站", 0xE84393,
                1000.0, 80.0, 1, exXfer, exEnd, List.of(),
                List.of(new double[]{1020, 54, 0}, new double[]{2000, 54, 0}),
                List.of(),
                "3", 1020.0, 54.0, 0.0, "十六机场空港", "1"
        );
        NavRoute route = new NavRoute("推荐 · 最快到达", "", 2000.0, 170.0, 1, List.of(leg1, leg2), List.of());
        NavSession session = new NavSession(List.of(route), 0, NavPreferences.defaults(), HudStyle.STANDARD, "十六机场空港");

        // Verify LockedTransitLeg carries enriched platform fields
        LockedTransitLeg locked = session.lockedTransitLeg();
        assertNotNull(locked);
        assertEquals("1", locked.boardPlatformName());
        assertEquals("飞行游场", locked.terminusNameZh());
        assertEquals(1403L, locked.alightPlatformId());
        assertEquals("2", locked.alightPlatformName());

        // 3. Approaching exit (20m away from A1): insideStation=false, gate prompt shown
        NavGuidanceSnapshot approach = session.update(-20, 64, 0, 0f, 1.5, false, null, null, null, 1000L);
        assertEquals(NavStage.ENTERING_STATION, approach.stage());
        assertNotNull(approach.platformGuidance());
        assertFalse(approach.platformGuidance().insideStation());
        assertFalse(approach.platformGuidance().isTransfer());
        assertEquals("1", approach.platformGuidance().platformName());
        assertEquals("飞行游场", approach.platformGuidance().terminusNameZh());
        assertEquals("14", approach.platformGuidance().routeNumber());
        assertEquals(0.0, approach.portalBeaconXyz()[0], 0.01); // points to exit A1

        // 4. Upper concourse directly ABOVE platform (horiz=0 <= 18, BUT dy = -20 -> |dy| = 20 > 3.5!)
        //    EVEN WITH nextDepartureSec = 25, MUST STAY ENTERING_STATION (no premature WAITING_PLATFORM!)
        NavGuidanceSnapshot upperConcourse = session.update(20, 64, 0, 0f, 1.0, false, null, null, 25, 2000L);
        assertEquals(NavStage.ENTERING_STATION, upperConcourse.stage(),
                "Upper concourse (|dy|=20 > 3.5) must NOT prematurely switch to WAITING_PLATFORM!");
        assertNotNull(upperConcourse.platformGuidance());
        assertTrue(upperConcourse.platformGuidance().insideStation(),
                "Past exit moving toward platform must set insideStation=true");
        assertEquals(20.0, upperConcourse.portalBeaconXyz()[0], 0.01);
        assertEquals(44.0, upperConcourse.portalBeaconXyz()[1], 0.01);
        assertEquals("下楼 20m (B4层)", upperConcourse.platformGuidance().floorHintZh());
        assertTrue(upperConcourse.primaryTextZh().contains("1号月台"), upperConcourse.primaryTextZh());
        assertTrue(upperConcourse.primaryTextZh().contains("往 飞行游场"), upperConcourse.primaryTextZh());

        // 5. Descend to platform level (horiz=5 <= 18, dy=-1.0 -> |dy| <= 3.5) -> transitions to WAITING_PLATFORM!
        NavGuidanceSnapshot atPlat = session.update(25, 45, 0, 0f, 0.0, false, null, null, 25, 3000L);
        assertEquals(NavStage.WAITING_PLATFORM, atPlat.stage());
        assertNotNull(atPlat.platformGuidance());
        assertEquals(25, atPlat.platformGuidance().nextTrainEtaSec());
        assertEquals("同层", atPlat.platformGuidance().floorHintZh());

        // 6. Board Line 14 -> 2 stops left -> NO 1-stop transfer preview yet
        NavGuidanceSnapshot onBoard2 = session.update(30, 44, 0, 0f, 20.0, true, 14L, 9999L, null, 4000L);
        assertEquals(NavStage.ON_BOARD, onBoard2.stage());
        assertNotNull(onBoard2.platformGuidance());
        assertEquals("", onBoard2.platformGuidance().nextTransferRouteName(),
                "Transfer preview should only populate 1 stop before transfer alight");

        // 7. 1 stop before transfer alight (nextPlatform == leg1.alightPlatformId) -> 1-stop transfer preview populated!
        NavGuidanceSnapshot onBoard1 = session.update(550, 44, 0, 0f, 20.0, true, 14L, 1403L, null, 5000L);
        assertEquals(NavStage.ON_BOARD, onBoard1.stage());
        PlatformGuidanceInfo pg1 = onBoard1.platformGuidance();
        assertNotNull(pg1);
        assertEquals("3", pg1.nextTransferPlatformName());
        assertEquals("13号线", pg1.nextTransferRouteName());
        assertEquals("十六机场空港", pg1.nextTransferTerminus());
        assertTrue(pg1.hasNextTransferPreview());

        // 8. Alight at 鲤城站 (1000, 44, 0) -> in-station transfer to Line 13 (plat at 1020, 54, 0 -> Up 10m 3F)!
        NavGuidanceSnapshot transferSnap = session.update(1000, 44, 0, 0f, 1.0, false, null, null, null, 6000L);
        assertEquals(NavStage.ENTERING_STATION, transferSnap.stage());
        PlatformGuidanceInfo pgXfer = transferSnap.platformGuidance();
        assertNotNull(pgXfer);
        assertTrue(pgXfer.isTransfer(), "Consecutive same-station transit leg must set isTransfer=true");
        assertTrue(pgXfer.insideStation(), "In-station transfer must set insideStation=true");
        assertEquals("3", pgXfer.platformName());
        assertEquals("13号线", pgXfer.routeNameZh());
        assertEquals("十六机场空港", pgXfer.terminusNameZh());
        assertEquals("上楼 10m (3F)", pgXfer.floorHintZh());
        assertEquals("Up 10m (3F)", pgXfer.floorHintEn());
        assertFalse(transferSnap.primaryTextZh().contains("刷卡过闸"),
                "In-station transfer must NEVER say 刷卡过闸进站: " + transferSnap.primaryTextZh());
        assertTrue(transferSnap.primaryTextZh().contains("下车后换乘") && transferSnap.primaryTextZh().contains("3号月台"),
                "In-station transfer must show transfer platform prompt: " + transferSnap.primaryTextZh());
        assertEquals(1020.0, transferSnap.portalBeaconXyz()[0], 0.01);
        assertEquals(54.0, transferSnap.portalBeaconXyz()[1], 0.01);
    }

    @Test
    void clientCacheConfigPersistsStripMapFieldsWithLegacyBackwardCompatibility(@TempDir Path tempDir) throws Exception {
        // Legacy client.json without stripMapEnabled / stripMapPosition -> defaults to true + TOP_HORIZONTAL
        Path legacyFile = tempDir.resolve("legacy_strip.json");
        Files.writeString(legacyFile,
                "{\"mapLabelMode\":\"ROADS\",\"cacheExpireDays\":30,\"maxTileCacheMb\":256,\"maxHistoryEntries\":30,\"showRoadMiniMap\":true}",
                StandardCharsets.UTF_8);
        ClientCacheConfig legacy = ClientCacheConfig.load(legacyFile);
        assertTrue(legacy.stripMapEnabled());
        assertEquals(ClientCacheConfig.STRIP_MAP_TOP_HORIZONTAL, legacy.stripMapPosition());
        assertTrue(legacy.isStripMapVisible());

        // Fluent setters / withers + persistence round-trip
        Path cfgFile = tempDir.resolve("client.json");
        ClientCacheConfig updated = legacy
                .setStripMapPosition("BOTTOM_RIGHT")
                .setStripMapEnabled(true);
        assertEquals("BOTTOM_RIGHT", updated.stripMapPosition());
        assertTrue(updated.stripMapEnabled());
        updated.save(cfgFile);

        ClientCacheConfig reloaded = ClientCacheConfig.load(cfgFile);
        assertEquals(updated, reloaded);
        assertEquals("BOTTOM_RIGHT", reloaded.stripMapPosition());
        assertTrue(reloaded.stripMapEnabled());

        // Disable / OFF normalization + cycle
        ClientCacheConfig off = reloaded.setStripMapPosition("off").setStripMapEnabled(false);
        assertEquals("OFF", off.stripMapPosition());
        assertFalse(off.stripMapEnabled());
        assertFalse(off.isStripMapVisible());
        off.save(cfgFile);
        ClientCacheConfig reloadedOff = ClientCacheConfig.load(cfgFile);
        assertEquals("OFF", reloadedOff.stripMapPosition());
        assertFalse(reloadedOff.stripMapEnabled());

        // Cycle: TOP_HORIZONTAL -> BOTTOM_RIGHT -> OFF -> TOP_HORIZONTAL
        ClientCacheConfig c0 = ClientCacheConfig.defaults();
        ClientCacheConfig c1 = c0.cycleStripMapPosition();
        assertEquals("BOTTOM_RIGHT", c1.stripMapPosition());
        assertTrue(c1.stripMapEnabled());
        ClientCacheConfig c2 = c1.cycleStripMapPosition();
        assertEquals("OFF", c2.stripMapPosition());
        assertFalse(c2.stripMapEnabled());
        ClientCacheConfig c3 = c2.cycleStripMapPosition();
        assertEquals("TOP_HORIZONTAL", c3.stripMapPosition());
        assertTrue(c3.stripMapEnabled());
    }
}
