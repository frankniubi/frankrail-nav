package ai.frankrail.nav.server;

import ai.frankrail.nav.client.MtrStripMapModel;
import ai.frankrail.nav.client.MtrStripMapModel.DoorSide;
import ai.frankrail.nav.client.MtrStripMapModel.InterchangeBadge;
import ai.frankrail.nav.client.MtrStripMapModel.InterchangeCandidate;
import ai.frankrail.nav.client.MtrStripMapModel.LiveTransitRideState;
import ai.frankrail.nav.client.MtrStripMapModel.MotionState;
import ai.frankrail.nav.client.MtrStripMapModel.NavOverlayContext;
import ai.frankrail.nav.client.MtrStripMapModel.StripMapPosition;
import ai.frankrail.nav.client.MtrStripMapModel.StripStop;
import ai.frankrail.nav.client.MtrStripMapModel.StripTransportMode;
import ai.frankrail.nav.client.PlatformBeaconRenderer;
import ai.frankrail.nav.client.hud.HudInk;
import ai.frankrail.nav.client.hud.LineCode;
import ai.frankrail.nav.client.hud.StripLayout;
import ai.frankrail.nav.client.hud.StripLayout.Frame;
import ai.frankrail.nav.client.hud.StripLayout.Slot;
import ai.frankrail.nav.client.hud.StripLayout.Viewport;
import ai.frankrail.nav.client.hud.StripMapPainter;
import ai.frankrail.nav.core.FareControl;
import ai.frankrail.nav.core.HudStyle;
import ai.frankrail.nav.core.NavGuidanceSnapshot;
import ai.frankrail.nav.core.NavLeg;
import ai.frankrail.nav.core.NavPreferences;
import ai.frankrail.nav.core.NavRoute;
import ai.frankrail.nav.core.NavSession;
import ai.frankrail.nav.core.NavStage;
import ai.frankrail.nav.core.StationExit;
import ai.frankrail.nav.core.TransitMode;
import ai.frankrail.nav.core.TravelProfile;
import ai.frankrail.nav.net.ClientCacheConfig;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pure-Java headless tests for HK MTR Dynamic Route Strip Map ("灯闪图"), Platform Beacon,
 * {@link StripLayout}, {@link ClientCacheConfig} transparency persistence, and lang parity.
 */
final class MtrStripMapLogicTest {

    @Test
    void sixModePlusBoatClassificationCoversAllFrankRailRoutes() {
        // 1. Native BUS
        assertEquals(StripTransportMode.BUS,
                MtrStripMapModel.classifyMode("BUS", "NORMAL", List.of("mtr_bus_01"), "B1", "B1"));

        // 2. FrankRail Y1/Y2 legacy TRAIN/LIGHT_RAIL running yutong_zk6108 or kia_granbird
        assertEquals(StripTransportMode.BUS,
                MtrStripMapModel.classifyMode("TRAIN", "LIGHT_RAIL", List.of("yutong_zk6108"), "Y1路|Route Y1||湖湾快速路", "Y1"));
        assertEquals(StripTransportMode.BUS,
                MtrStripMapModel.classifyMode("TRAIN", "NORMAL", List.of("kia_granbird_silkroad"), "机场巴士", "AB1"));
        // Vehicle-list-absent guard for Y1路 / 公交 on LIGHT_RAIL
        assertEquals(StripTransportMode.BUS,
                MtrStripMapModel.classifyMode("TRAIN", "LIGHT_RAIL", List.of(), "Y2路|Route Y2||永兴公交", "Y2"));

        // 3. Airplane
        assertEquals(StripTransportMode.AIRPLANE,
                MtrStripMapModel.classifyMode("AIRPLANE", "NORMAL", List.of("a320_lufthansa"), "LCY-IVN", ""));

        // 4. Cable Car
        assertEquals(StripTransportMode.CABLE_CAR,
                MtrStripMapModel.classifyMode("CABLE_CAR", "NORMAL", List.of("ngong_ping_360_crystal_plus_rht"), "恶魔岛环|Deviland Loop", ""));

        // 5. Boat / Ferry (even when HIGH_SPEED)
        assertEquals(StripTransportMode.BOAT,
                MtrStripMapModel.classifyMode("BOAT", "HIGH_SPEED", List.of("boat_01"), "河湾轮船|Hauwae Lenzur", "HWL"));

        // 6. High-Speed Rail
        assertEquals(StripTransportMode.HSR,
                MtrStripMapModel.classifyMode("TRAIN", "HIGH_SPEED", List.of("cr400af"), "G2", "G2"));

        // 7. Light Rail (LITRAM / 灰地電車)
        assertEquals(StripTransportMode.LIGHT_RAIL,
                MtrStripMapModel.classifyMode("TRAIN", "LIGHT_RAIL", List.of("light_rail_1"), "LITRAM|鯉城電車||斗星>角斗场", ""));

        // 8. Metro default
        assertEquals(StripTransportMode.METRO,
                MtrStripMapModel.classifyMode("TRAIN", "NORMAL", List.of("q_train"), "14号线|Line 14||往鲤城", ""));
    }

    @Test
    void circularRouteDetectionHandlesNoneStateWithRepeatTerminusOrLoopName() {
        List<StripStop> loopStops = List.of(
                stop(100, 1001, "1", "恶魔岛", "Deviland", 80),
                stop(200, 2001, "1", "岛码头", "Land Transit", 70),
                stop(300, 3001, "1", "舰港", "Jeagun", 71),
                stop(100, 1002, "2", "恶魔岛", "Deviland", 80)
        );
        List<StripStop> linearStops = List.of(
                stop(1, 11, "1", "沙城", "Desert Town", 64),
                stop(2, 12, "1", "冲扇", "Chung Sin", 64),
                stop(3, 13, "1", "心湖", "Sinwoo", 64)
        );

        assertTrue(MtrStripMapModel.isCircularRoute("CLOCKWISE", linearStops, "普通线"));
        assertTrue(MtrStripMapModel.isCircularRoute("NONE", loopStops, "X线"));
        assertTrue(MtrStripMapModel.isCircularRoute("NONE", linearStops, "北环|North Loop Line||顺"));
        assertTrue(MtrStripMapModel.isCircularRoute("NONE", linearStops, "銅鈿鐵路環綫|Doondee Rail Loop"));
        assertFalse(MtrStripMapModel.isCircularRoute("NONE", linearStops, "14号线|Line 14||往飞行游场"));
    }

    @Test
    void stopIndexingHonorsMtrOffByOneAndHeldBetweenStations() {
        List<StripStop> stops = List.of(
                stop(10, 101, "1", "航天湾北", "Ongteewai N.", 64),
                stop(20, 201, "1", "南方廷", "Axon Suite", 64),
                stop(30, 301, "1", "好爆污", "Harbourwood", 64),
                stop(40, 401, "1", "心湖", "Sinwoo", 64)
        );

        // 1. Departed stop 0, cruising toward stop 1 (hasStoppingDetails=false, doorsOpen=false, moving=true)
        int[] cruise = MtrStripMapModel.resolveStopIndices(stops, 101, 201, 10, 20, false, false, true, false);
        assertArrayEquals(new int[]{0, 1}, cruise);
        MotionState mCruise = MtrStripMapModel.resolveMotionState(true, 0.0, -1, false, 25_000L, false);
        assertEquals(MotionState.IN_MOTION, mCruise);

        // 1b. Held at red signal between stop 0 and stop 1 (!moving && !hasStoppingDetails && !doorsOpen)
        int[] heldIdxs = MtrStripMapModel.resolveStopIndices(stops, 101, 201, 10, 20, false, false, false, false);
        assertArrayEquals(new int[]{0, 1}, heldIdxs);
        MotionState mHeld = MtrStripMapModel.resolveMotionState(false, 0.0, -1, false, -1L, false);
        assertEquals(MotionState.HELD, mHeld, "Stopped between stations without stopping details must be HELD");

        LiveTransitRideState heldRide = new LiveTransitRideState(
                true, 1L, 1L, 14L, "14号线", "Line 14", "14号线", 0x00A878,
                "心湖", "Sinwoo", StripTransportMode.METRO, stops, false,
                heldIdxs[0], heldIdxs[1], mHeld, DoorSide.RIGHT, 0.0, 20, 160.0, 1200.0, 0.18, 64.0, 1, 4, false, 0L
        );
        assertEquals(1, heldRide.focusStopIndex(), "HELD between stations must highlight upcoming stop (1), not departed stop (0)");
        assertEquals(0, heldRide.lastPassedIndex());

        // 2. Entered stop 1 platform (MTR increments stopIndex -> thisPlat=201, nextPlat=301, hasStoppingDetails=true!)
        int[] arriving = MtrStripMapModel.resolveStopIndices(stops, 201, 301, 20, 30, true, false, true, false);
        assertArrayEquals(new int[]{0, 1}, arriving);
        MotionState mArriving = MtrStripMapModel.resolveMotionState(true, 0.0, -1, true, 3_000L, false);
        assertEquals(MotionState.ARRIVING, mArriving);

        // 2b. Stopped at platform with doors still closed (!moving && hasStoppingDetails)
        MotionState mStopped = MtrStripMapModel.resolveMotionState(false, 0.0, -1, true, 0L, false);
        assertEquals(MotionState.STOPPED, mStopped);

        // 3. Stopped & doors open at stop 1 (thisPlat=201, nextPlat=301, doorsOpen=true, moving=false)
        int[] dwelling = MtrStripMapModel.resolveStopIndices(stops, 201, 301, 20, 30, true, true, false, false);
        assertArrayEquals(new int[]{1, 2}, dwelling);
        MotionState mDoors = MtrStripMapModel.resolveMotionState(false, 0.8, 1, true, 0L, false);
        assertEquals(MotionState.DOORS_OPEN, mDoors);

        LiveTransitRideState dwellRide = new LiveTransitRideState(
                true, 1L, 1L, 14L, "14号线", "Line 14", "14号线", 0x00A878,
                "心湖", "Sinwoo", StripTransportMode.METRO, stops, false,
                dwelling[0], dwelling[1], mDoors, DoorSide.RIGHT, 0.0, 0, 0.0, 1200.0, 0.33, 64.0, 1, 4, false, 0L
        );
        assertEquals(1, dwellRide.focusStopIndex(), "While doors open at stop 1, focus LED must stay on stop 1");
        assertEquals(0, dwellRide.lastPassedIndex(), "Only stop 0 should be marked passed while dwelling at stop 1");

        // 4. Departed stop 1, cruising toward stop 2
        int[] departed = MtrStripMapModel.resolveStopIndices(stops, 201, 301, 20, 30, false, false, true, false);
        assertArrayEquals(new int[]{1, 2}, departed);
        LiveTransitRideState depRide = new LiveTransitRideState(
                true, 1L, 1L, 14L, "14号线", "Line 14", "14号线", 0x00A878,
                "心湖", "Sinwoo", StripTransportMode.METRO, stops, false,
                departed[0], departed[1], MotionState.IN_MOTION, DoorSide.RIGHT, 62.0, 18, 220.0, 1200.0, 0.5, 64.0, 1, 4, false, 0L
        );
        assertEquals(2, depRide.focusStopIndex(), "After departing stop 1, focus LED advances to stop 2");
        assertEquals(1, depRide.lastPassedIndex(), "Stops 0..1 are passed after departing stop 1");
    }

    @Test
    void stripLayoutWindowingKeepsPassedFocusUpcomingAndPullsInNearbyNavTarget() {
        // 13-stop route (Line 14), focus at index 4, nav target at index 10, shown=6
        int startFar = StripLayout.windowStart(13, 4, 10, 6);
        assertEquals(3, startFar, "Default window keeps 1 passed stop before focus=4");
        assertTrue(startFar <= 4 && 4 < startFar + 6);

        // Nav target 9 is 1 past default end (3+6=9), so window pulls it in while still keeping focus=4 visible
        int startPulled = StripLayout.windowStart(13, 4, 9, 6);
        assertEquals(4, startPulled);
        assertTrue(4 >= startPulled && 9 < startPulled + 6);

        // Short route fits entirely starting at 0
        assertEquals(0, StripLayout.windowStart(4, 2, 3, 6));

        // Corner 5-stop window
        assertEquals(4, StripLayout.windowStart(13, 5, 8, 5));
    }

    @Test
    void stripLayoutHasZeroCollisionWithVoxelMapHotbarAndDrivingGuiRenderer() {
        int[][] viewports = {
                {1844, 1495, 2}, {1920, 1080, 2}, {1920, 1080, 3}, {1920, 1080, 4},
                {2560, 1440, 3}, {3840, 2160, 4}, {1280, 720, 2}, {1280, 720, 3}
        };
        for (int[] vp : viewports) {
            int fbW = vp[0], fbH = vp[1], scale = vp[2];
            int reach = StripLayout.minimapReach(fbW, fbH, 1);
            Viewport v = new Viewport(fbW, fbH, scale, reach);

            // Top Horizontal must stay inside framebuffer and clear VoxelMap minimap on both sides
            Frame top = StripLayout.top(v, 13, 8);
            int topX0 = top.x() * scale;
            int topX1 = topX0 + top.pxW();
            assertTrue(topX0 >= 0 && topX1 <= fbW, "Top panel out of bounds at " + fbW + "x" + fbH + " s" + scale);
            assertTrue(topX1 <= fbW - reach, "Top panel collided with VoxelMap at " + fbW + "x" + fbH + " s" + scale);
            assertTrue(top.stops() >= StripLayout.MIN_STOPS && top.stops() <= StripLayout.MAX_STOPS);

            // Corner slot must clear vanilla hotbar, VoxelMap minimap, and DrivingGuiRenderer when driving
            int hotbarRight = v.guiW() / 2 + 91 + 29;
            for (boolean driving : new boolean[]{false, true}) {
                Slot slot = StripLayout.corner(v, driving);
                Frame card = slot.frame(Math.min(280f * StripLayout.unit(scale), slot.room() * scale), scale, StripLayout.unit(scale));
                assertTrue(card.x() >= 0 && card.x() + card.w() <= v.guiW());
                assertTrue(card.y() >= 0 && card.y() + card.h() <= v.guiH());
                boolean hitsHotbar = card.x() < hotbarRight && card.y() + card.h() > v.guiH() - 41;
                assertFalse(hitsHotbar, "Corner card hit hotbar at " + fbW + "x" + fbH + " s" + scale + " driving=" + driving);
                if (driving) {
                    boolean hitsSpeedo = card.x() + card.w() > v.guiW() - 112 && card.y() + card.h() > v.guiH() - 112;
                    assertFalse(hitsSpeedo, "Corner card hit speedometer at " + fbW + "x" + fbH + " s" + scale);
                }
                int cardTopPx = card.y() * scale;
                int cardRightPx = (card.x() + card.w()) * scale;
                assertFalse(cardRightPx > fbW - reach && cardTopPx < reach,
                        "Corner card hit VoxelMap at " + fbW + "x" + fbH + " s" + scale);
            }
        }
    }

    @Test
    void stripMapPositionParsingAndCyclingAcceptsHiddenAndChinese() {
        assertEquals(StripMapPosition.TOP_HORIZONTAL, StripMapPosition.parse("top"));
        assertEquals(StripMapPosition.BOTTOM_RIGHT, StripMapPosition.parse("corner"));
        assertEquals(StripMapPosition.BOTTOM_RIGHT, StripMapPosition.parse("BOTTOM_RIGHT"));
        assertEquals(StripMapPosition.OFF, StripMapPosition.parse("off"));
        assertEquals(StripMapPosition.OFF, StripMapPosition.parse("hide"));
        assertEquals(StripMapPosition.OFF, StripMapPosition.parse("hidden"));
        assertEquals(StripMapPosition.OFF, StripMapPosition.parse("HIDDEN"));
        assertEquals(StripMapPosition.OFF, StripMapPosition.parse("隐藏"));
        assertEquals(StripMapPosition.BOTTOM_RIGHT, StripMapPosition.TOP_HORIZONTAL.next());
        assertEquals(StripMapPosition.OFF, StripMapPosition.BOTTOM_RIGHT.next());
        assertEquals(StripMapPosition.TOP_HORIZONTAL, StripMapPosition.OFF.next());
    }

    @Test
    void splitMtrBilingualSkipsBopomofoAndPreservesRealNamesWithoutFiltering() {
        String[] line14 = MtrStripMapModel.splitMtrBilingual("14号线|Line 14||往鲤城");
        assertEquals("14号线", line14[0]);
        assertEquals("Line 14", line14[1]);
        assertEquals("鲤城", MtrStripMapModel.extractPipeDestinationHint("14号线|Line 14||往鲤城"));

        // Bopomofo-only English part must be skipped so Bopomofo never shows as English
        String[] bopoOnly = MtrStripMapModel.splitMtrBilingual("小河湾北|ㄒㄧㄠㄏㄜㄨㄢㄅㄟ");
        assertEquals("小河湾北", bopoOnly[0]);
        assertEquals("", bopoOnly[1]);

        // Bopomofo followed by real English must pick the real English part
        String[] bopoWithEn = MtrStripMapModel.splitMtrBilingual("小河湾北|ㄒㄧㄠㄏㄜㄨㄢㄅㄟ|Xiaohewan North");
        assertEquals("小河湾北", bopoWithEn[0]);
        assertEquals("Xiaohewan North", bopoWithEn[1]);

        // Space-separated bilingual from formatPlace(..., false) / formatTransitLine(..., false)
        String[] spacedLine = MtrStripMapModel.splitMtrBilingual("14号线 Line 14");
        assertEquals("14号线", spacedLine[0]);
        assertEquals("Line 14", spacedLine[1]);
        String[] spacedStation = MtrStripMapModel.splitMtrBilingual("心湖 Sinwoo");
        assertEquals("心湖", spacedStation[0]);
        assertEquals("Sinwoo", spacedStation[1]);

        // Per explicit user approval ("不用屏蔽"), station names are never censored
        String[] unfiltered = MtrStripMapModel.splitMtrBilingual("尼格湾|Nigger Bay");
        assertEquals("尼格湾", unfiltered[0]);
        assertEquals("Nigger Bay", unfiltered[1]);

        assertEquals("LCY", MtrStripMapModel.deriveAirportCode("鲤城机场1号航站楼", "LiCity Airport T1", "LCY-IVN", true));
        assertEquals("IVN", MtrStripMapModel.deriveAirportCode("十六机场T2", "Iven Intl Airport T2", "LCY-IVN", false));

        List<StripStop> stops = List.of(
                stop(1, 101, "1", "南方廷", "Axon Suite", 64),
                stop(2, 201, "2", "心湖", "Sinwoo", 64),
                stop(3, 301, "1", "飞行游场", "Fee'in Ground", 64)
        );
        LiveTransitRideState ride = new LiveTransitRideState(
                true, 1L, 1L, 14L, "14号线", "Line 14", "14号线", 0x00A878,
                "飞行游场", "Fee'in Ground", StripTransportMode.METRO, stops, false,
                0, 1, MotionState.IN_MOTION, DoorSide.RIGHT, 55.0, 20, 180.0, 2000.0, 0.3, 64.0, 1, 4, false, 0L
        );
        NavOverlayContext nav = new NavOverlayContext(
                true, 14L, 201L, 2L, "心湖 Sinwoo", "A1", "广渠道", false, "", "", "", 0, -1, 1
        );
        assertEquals(1, MtrStripMapModel.findNavTargetStopIndex(ride, nav));
    }

    @Test
    void interchangeSortingRetainsAllItemsWithoutFourCapAndFollowsSpecOrder() {
        List<InterchangeCandidate> input = List.of(
                // Adjoining station lines (must come AFTER all of this station's entries)
                new InterchangeCandidate(new InterchangeBadge("1号线", "Line 1", 0xE60012, false, false, false), true, false),
                new InterchangeCandidate(new InterchangeBadge("北环", "North Loop", 0x112233, false, false, false), true, false),
                // This station's entries in scrambled order
                new InterchangeCandidate(new InterchangeBadge("公交", "Bus", 0x4C7F48, false, false, true), false, false),
                new InterchangeCandidate(new InterchangeBadge("航班", "Flights", 0x00757D, false, true, false), false, false),
                new InterchangeCandidate(new InterchangeBadge("河湾轮船", "Hauwae Ferry", 0x0284C7, false, false, false), false, true),
                new InterchangeCandidate(new InterchangeBadge("铁路", "Railway", 0x4A5564, true, false, false), false, false),
                new InterchangeCandidate(new InterchangeBadge("机场快线", "Airport Express", 0x00888A, false, false, false), false, false),
                new InterchangeCandidate(new InterchangeBadge("T4线", "Line T4", 0xAA33CC, false, false, false), false, false),
                new InterchangeCandidate(new InterchangeBadge("X4", "X4", 0x5588AA, false, false, false), false, false),
                new InterchangeCandidate(new InterchangeBadge("10号线", "Line 10", 0x00A878, false, false, false), false, false),
                new InterchangeCandidate(new InterchangeBadge("2号线", "Line 2", 0x0077CC, false, false, false), false, false)
        );

        List<InterchangeBadge> sorted = MtrStripMapModel.sortAndDeduplicateInterchanges(input);
        // Must retain ALL 11 distinct interchanges (NO 4-item cap!)
        assertEquals(11, sorted.size());
        List<String> names = sorted.stream().map(InterchangeBadge::labelZh).toList();
        assertEquals(
                List.of(
                        // This station: numbered (2 < 10) -> lettered (T4 < X4) -> named -> railway -> ferry -> flights -> bus
                        "2号线", "10号线",
                        "T4线", "X4",
                        "机场快线",
                        "铁路",
                        "河湾轮船",
                        "航班",
                        "公交",
                        // Adjoining station: numbered -> named
                        "1号线", "北环"
                ),
                names
        );
    }

    @Test
    void clientCacheConfigStripMapTransparencyClampsPreservesAcrossAllMutatorsAndLoadsCompatibly(@TempDir Path tempDir) throws Exception {
        // Default & clamping / rounding to step 5
        assertEquals(15, ClientCacheConfig.defaults().stripMapTransparency());
        assertEquals(0, ClientCacheConfig.defaults().withStripMapTransparency(-10).stripMapTransparency());
        assertEquals(5, ClientCacheConfig.defaults().withStripMapTransparency(3).stripMapTransparency());
        assertEquals(10, ClientCacheConfig.defaults().withStripMapTransparency(12).stripMapTransparency());
        assertEquals(15, ClientCacheConfig.defaults().withStripMapTransparency(13).stripMapTransparency());
        assertEquals(80, ClientCacheConfig.defaults().withStripMapTransparency(78).stripMapTransparency());
        assertEquals(80, ClientCacheConfig.defaults().withStripMapTransparency(95).stripMapTransparency());

        // 10-arg backward-compatible constructor delegates default 15
        ClientCacheConfig tenArg = new ClientCacheConfig(
                ClientCacheConfig.MODE_ROADS, 30, 256, 30,
                NavPreferences.defaults(), TravelProfile.DRIVE_ONLY, HudStyle.STANDARD,
                true, true, ClientCacheConfig.STRIP_MAP_TOP_HORIZONTAL
        );
        assertEquals(15, tenArg.stripMapTransparency());

        // Hidden / 隐藏 normalization & withStripMap
        assertEquals(ClientCacheConfig.STRIP_MAP_OFF, ClientCacheConfig.normalizeStripMapPosition("hidden"));
        assertEquals(ClientCacheConfig.STRIP_MAP_OFF, ClientCacheConfig.normalizeStripMapPosition("隐藏"));
        ClientCacheConfig hidden = ClientCacheConfig.defaults().withStripMap("隐藏", 60);
        assertEquals(ClientCacheConfig.STRIP_MAP_OFF, hidden.stripMapPosition());
        assertFalse(hidden.stripMapEnabled());
        assertFalse(hidden.isStripMapVisible());
        assertEquals(60, hidden.stripMapTransparency());

        ClientCacheConfig corner = hidden.withStripMap("corner", 45);
        assertEquals(ClientCacheConfig.STRIP_MAP_BOTTOM_RIGHT, corner.stripMapPosition());
        assertTrue(corner.stripMapEnabled());
        assertTrue(corner.isStripMapVisible());
        assertEquals(45, corner.stripMapTransparency());

        // Changing ANY other setting must preserve stripMapTransparency = 45
        assertEquals(45, corner.withMapLabelMode("NONE").stripMapTransparency());
        assertEquals(45, corner.withCacheExpireDays(7).stripMapTransparency());
        assertEquals(45, corner.withMaxTileCacheMb(128).stripMapTransparency());
        assertEquals(45, corner.withMaxHistoryEntries(50).stripMapTransparency());
        assertEquals(45, corner.withNavPreferences(NavPreferences.defaults().withAvoidHsr(true)).stripMapTransparency());
        assertEquals(45, corner.withDirectSubProfile(TravelProfile.WALK_ONLY).stripMapTransparency());
        assertEquals(45, corner.withHudStyle(HudStyle.MINIMAL).stripMapTransparency());
        assertEquals(45, corner.withShowRoadMiniMap(false).stripMapTransparency());
        assertEquals(45, corner.withStripMapEnabled(false).stripMapTransparency());
        assertEquals(45, corner.withStripMapPosition("top").stripMapTransparency());
        assertEquals(45, corner.cycleStripMapPosition().stripMapTransparency());
        assertEquals(45, corner.withPreferences(NavPreferences.defaults(), TravelProfile.WALK_ONLY, HudStyle.FULL).stripMapTransparency());
        assertEquals(45, corner.cycleExpireDays().stripMapTransparency());
        assertEquals(45, corner.cycleMaxTileCacheMb().stripMapTransparency());

        // Save / reload round-trip
        Path cfgPath = tempDir.resolve("client.json");
        corner.save(cfgPath);
        ClientCacheConfig reloaded = ClientCacheConfig.load(cfgPath);
        assertEquals(45, reloaded.stripMapTransparency());
        assertEquals(ClientCacheConfig.STRIP_MAP_BOTTOM_RIGHT, reloaded.stripMapPosition());

        // Legacy JSON missing stripMapTransparency -> default 15
        Path legacyPath = tempDir.resolve("legacy.json");
        Files.writeString(legacyPath, "{\"mapLabelMode\":\"ROADS\",\"stripMapPosition\":\"TOP_HORIZONTAL\"}", StandardCharsets.UTF_8);
        assertEquals(15, ClientCacheConfig.load(legacyPath).stripMapTransparency());

        // Corrupted/non-numeric stripMapTransparency -> default 15 without breaking other fields
        Path badTypePath = tempDir.resolve("bad_type.json");
        Files.writeString(badTypePath, "{\"mapLabelMode\":\"NONE\",\"stripMapTransparency\":\"invalid\"}", StandardCharsets.UTF_8);
        ClientCacheConfig badLoaded = ClientCacheConfig.load(badTypePath);
        assertEquals(ClientCacheConfig.MODE_NONE, badLoaded.mapLabelMode());
        assertEquals(15, badLoaded.stripMapTransparency());
    }

    @Test
    void platformBeaconProjectionCentersTargetDirectlyAheadAndFlipsTargetBehind() {
        // Camera at (0, 64, 0) looking due South (+Z, yaw=0, pitch=0), 90 deg vertical FOV (m11=1.0), 16:9 (m00=9/16)
        var cam = new PlatformBeaconRenderer.CameraSnapshot(true, 0.0, 64.0, 0.0, 0.0f, 0.0f, 9.0f / 16.0f, 1.0f);

        var ahead = PlatformBeaconRenderer.projectWorldToScreen(cam, 0.0, 64.0, 20.0, 640, 360);
        assertTrue(ahead.valid());
        assertTrue(ahead.inFront());
        assertTrue(ahead.onScreen());
        assertEquals(320.0f, ahead.screenX(), 0.5f);
        assertEquals(180.0f, ahead.screenY(), 0.5f);

        // Target to the right of South is West (-X)
        var rightOfCam = PlatformBeaconRenderer.projectWorldToScreen(cam, -10.0, 64.0, 20.0, 640, 360);
        assertTrue(rightOfCam.inFront());
        assertTrue(rightOfCam.screenX() > 320.0f, "West (-X) must project to right half when facing South (+Z)");

        // Target directly behind camera (-Z) must report inFront=false & onScreen=false
        var behind = PlatformBeaconRenderer.projectWorldToScreen(cam, 0.0, 64.0, -20.0, 640, 360);
        assertTrue(behind.valid());
        assertFalse(behind.inFront());
        assertFalse(behind.onScreen());
    }

    @Test
    void langFilesHaveExactKeyParityNewStripKeysAndZeroDeveloperJargon() throws Exception {
        Path zhPath = Path.of("src/main/resources/assets/frankrail_nav/lang/zh_cn.json");
        Path enPath = Path.of("src/main/resources/assets/frankrail_nav/lang/en_us.json");
        assertTrue(Files.exists(zhPath), "zh_cn.json missing");
        assertTrue(Files.exists(enPath), "en_us.json missing");

        JsonObject zh = JsonParser.parseString(Files.readString(zhPath, StandardCharsets.UTF_8)).getAsJsonObject();
        JsonObject en = JsonParser.parseString(Files.readString(enPath, StandardCharsets.UTF_8)).getAsJsonObject();

        Set<String> zhKeys = new TreeSet<>(zh.keySet());
        Set<String> enKeys = new TreeSet<>(en.keySet());
        assertEquals(zhKeys, enKeys, "zh_cn.json and en_us.json must have 100% identical keys");

        List<String> forbidden = List.of("/api/", "nbt", "json", "voxel", "railprogress", "debug", "telemetry", "schema");
        for (String key : zhKeys) {
            String zv = zh.get(key).getAsString();
            String ev = en.get(key).getAsString();
            assertFalse(zv.isBlank(), "Blank zh_cn value for " + key);
            assertFalse(ev.isBlank(), "Blank en_us value for " + key);
            for (String bad : forbidden) {
                assertFalse(zv.toLowerCase().contains(bad), "Internal jargon '" + bad + "' in zh_cn key " + key);
                assertFalse(ev.toLowerCase().contains(bad), "Internal jargon '" + bad + "' in en_us key " + key);
            }
        }

        // All 7 new DESIGN_SPEC §9.5 strip map settings keys
        List<String> requiredStripKeys = List.of(
                "screen.frankrail_nav.stripmap",
                "screen.frankrail_nav.stripmap.top",
                "screen.frankrail_nav.stripmap.corner",
                "screen.frankrail_nav.stripmap.hidden",
                "screen.frankrail_nav.stripmap.transparency",
                "screen.frankrail_nav.stripmap.solid",
                "screen.frankrail_nav.stripmap.transparency.hint"
        );
        for (String k : requiredStripKeys) {
            assertTrue(zh.has(k), "Missing zh_cn key: " + k);
            assertTrue(en.has(k), "Missing en_us key: " + k);
        }
        assertEquals("隐藏", zh.get("screen.frankrail_nav.stripmap.hidden").getAsString());
        assertEquals("Hidden", en.get("screen.frankrail_nav.stripmap.hidden").getAsString());
        assertTrue(zh.get("screen.frankrail_nav.action.stripmap.off").getAsString().contains("隐藏"));
        assertTrue(en.get("screen.frankrail_nav.action.stripmap.off").getAsString().contains("Hidden"));
        assertTrue(zh.has("hud.frankrail_nav.platform.go_to"));
        assertTrue(zh.has("message.frankrail_nav.stripmap_corner"));
    }

    @Test
    void line3ExpressShortCodeIs3EAndDoyueSaiAirportIataIsDYS() {
        assertEquals(List.of("3E"), LineCode.forms("3号线快线", "Line 3 Express", false));
        assertEquals(List.of("3E"), LineCode.forms("Line 3 Express", "Line 3 Express", false));
        assertEquals(List.of("3快"), LineCode.forms("3号线快线", "Line 3 Express", true));
        assertFalse(LineCode.forms("3号线快线", "Line 3 Express", false).contains("3X"));

        assertEquals("DYS", MtrStripMapModel.deriveAirportCode("桃源山机场", "Doyuesai Airport", "桃源山航线", true));
        assertEquals("DYS", MtrStripMapModel.deriveAirportCode("桃源山", "Doyue Sai", "", false));
        assertEquals("DYS", MtrStripMapModel.deriveAirportCode("桃源山国际机场", "Doyue Sai Intl", "IVN-DYS", false));
    }

    @Test
    void reversedPathDataTravelDirectionFlipsRightVectorForTurnbackTrains() {
        // Track runs East-West between X=50 (p1=min) and X=100 (p2=max); platform blocks are on South (+Z) side.
        // Forward train (X=50 -> X=100, reversePositions=false): moving East (+1, 0) => RIGHT is South (0, +1) => RIGHT doors!
        double[] fwdEast = MtrStripMapModel.travelDirectionFromOrderedEndpoints(50, 0, 100, 0, false);
        assertEquals(1.0, fwdEast[0], 1e-6);
        assertEquals(0.0, fwdEast[1], 1e-6);
        double[] rightEast = MtrStripMapModel.rightVectorXZ(fwdEast[0], fwdEast[1]);
        assertEquals(0.0, rightEast[0], 1e-6);
        assertEquals(1.0, rightEast[1], 1e-6);

        // Return train after reversing at terminus (X=100 -> X=50, reversePositions=true):
        // p1/p2 from getOrderedPosition1/2 are STILL (50,0) and (100,0), so reversePositions=true MUST flip travel to West (-1, 0)
        // => RIGHT is North (0, -1), so South (+Z) platform is now on the LEFT!
        double[] fwdWest = MtrStripMapModel.travelDirectionFromOrderedEndpoints(50, 0, 100, 0, true);
        assertEquals(-1.0, fwdWest[0], 1e-6);
        assertEquals(0.0, fwdWest[1], 1e-6);
        double[] rightWest = MtrStripMapModel.rightVectorXZ(fwdWest[0], fwdWest[1]);
        assertEquals(0.0, rightWest[0], 1e-6);
        assertEquals(-1.0, rightWest[1], 1e-6);

        // North-South track: p1=(0,-100), p2=(0,-50). Moving North (reversePositions=true) => fwd=(0,-1), RIGHT=East(+1,0)
        double[] fwdNorth = MtrStripMapModel.travelDirectionFromOrderedEndpoints(0, -100, 0, -50, true);
        assertEquals(0.0, fwdNorth[0], 1e-6);
        assertEquals(-1.0, fwdNorth[1], 1e-6);
        double[] rightNorth = MtrStripMapModel.rightVectorXZ(fwdNorth[0], fwdNorth[1]);
        assertEquals(1.0, rightNorth[0], 1e-6);
        assertEquals(0.0, rightNorth[1], 1e-6);
    }

    @Test
    void stripMapPainterExpandsWideInterchangeStationWithoutTruncationOrBoundsOverflow() {
        List<InterchangeBadge> megaHubBadges = List.of(
                new InterchangeBadge("2号线", "Line 2", 0x0077CC, false, false, false),
                new InterchangeBadge("3号线快线", "Line 3 Express", 0x009944, false, false, false),
                new InterchangeBadge("10号线", "Line 10", 0xE67E22, false, false, false),
                new InterchangeBadge("13号线", "Line 13", 0xE84393, false, false, false),
                new InterchangeBadge("14号线", "Line 14", 0x00A878, false, false, false),
                new InterchangeBadge("T4线", "Line T4", 0x8E44AD, false, false, false),
                new InterchangeBadge("铁路", "Railway", 0x4A5564, true, false, false),
                new InterchangeBadge("公交", "Bus", 0x4C7F48, false, false, true)
        );
        List<StripStop> hubStops = List.of(
                stop(1, 101, "1", "沙城", "Desert Town", 64),
                new StripStop(2, 201, "2", "树园都会", "Treetrunk Central", 0, 64, 0, megaHubBadges),
                stop(3, 301, "1", "心湖", "Sinwoo", 64),
                stop(4, 401, "1", "东滨", "East Coast", 64)
        );
        List<StripStop> plainStops = List.of(
                stop(1, 101, "1", "沙城", "Desert Town", 64),
                stop(2, 201, "2", "树园都会", "Treetrunk Central", 64),
                stop(3, 301, "1", "心湖", "Sinwoo", 64),
                stop(4, 401, "1", "东滨", "East Coast", 64)
        );

        LiveTransitRideState hubRide = new LiveTransitRideState(
                true, 1L, 1L, 14L, "14号线", "Line 14", "14", 0x00A878,
                "东滨", "East Coast", StripTransportMode.METRO, hubStops, false,
                0, 1, MotionState.IN_MOTION, DoorSide.RIGHT, 55.0, 20, 180.0, 2000.0, 0.2, 64.0, 1, 4, false, 0L
        );
        LiveTransitRideState plainRide = new LiveTransitRideState(
                true, 1L, 1L, 14L, "14号线", "Line 14", "14", 0x00A878,
                "东滨", "East Coast", StripTransportMode.METRO, plainStops, false,
                0, 1, MotionState.IN_MOTION, DoorSide.RIGHT, 55.0, 20, 180.0, 2000.0, 0.2, 64.0, 1, 4, false, 0L
        );

        HudInk ink = new HudInk(15);
        int[][] viewports = {{1920, 1080, 2}, {1844, 1495, 2}, {1280, 720, 2}, {2560, 1440, 3}};
        for (int[] vp : viewports) {
            int reach = StripLayout.minimapReach(vp[0], vp[1], 1);
            Viewport v = new Viewport(vp[0], vp[1], vp[2], reach);
            StripMapPainter.Placed placedHub = StripMapPainter.top(v, 8, hubRide, NavOverlayContext.NONE, true, ink);
            StripMapPainter.Placed placedPlain = StripMapPainter.top(v, 8, plainRide, NavOverlayContext.NONE, true, ink);
            assertNotNull(placedHub.scene());
            assertTrue(placedHub.frame().pxW() >= placedPlain.frame().pxW(),
                    "Mega-interchange panel should expand at least as wide as plain panel");
            int x0 = placedHub.frame().x() * vp[2];
            int x1 = x0 + placedHub.frame().pxW();
            assertTrue(x0 >= 0 && x1 <= vp[0] - reach, "Expanded top panel must stay clear of VoxelMap");

            // Corner card must also render all 8 badges cleanly without crashing or overflowing viewport
            StripMapPainter.Placed cornerHub = StripMapPainter.corner(v, hubRide, NavOverlayContext.NONE, true, ink);
            assertNotNull(cornerHub.scene());
            assertTrue(cornerHub.frame().y() >= 0 && cornerHub.frame().y() + cornerHub.frame().h() <= v.guiH());
        }
    }

    @Test
    void navSessionDetectsAlreadyInsideIvenAirportRailsEvenFarFromExitA1() {
        long iarStationId = -6857034324936018467L;
        StationExit exitA1 = new StationExit(
                1, iarStationId, "十六机场铁路", "Iven Airport Rails", "A1",
                -786.0, 68.0, -135.0, -1, 0.0f, FareControl.GATED, "2号3号航站楼"
        );
        NavLeg walkToA1 = new NavLeg(
                NavLeg.LegKind.WALK, null, 0L, 0L, 0L,
                "步行至 A1口", "前往十六机场铁路站", 0x3B82F6, 55.0, 40.0, 0,
                exitA1, null, List.of(),
                List.of(new double[]{-830.0, 68.0, -145.0}, new double[]{-786.0, 68.0, -135.0}),
                List.of()
        );
        NavLeg transitT4 = new NavLeg(
                NavLeg.LegKind.TRANSIT, TransitMode.METRO, 404L, 4850625064699984490L, 0L,
                "乘坐 T4", "十六机场铁路 D月台 上车", 0x00A878, 5000.0, 500.0, 5,
                exitA1, null, List.of(),
                List.of(new double[]{-755.0, 63.0, -115.5}, new double[]{200.0, 63.0, -115.5}),
                List.of(),
                "D", -755.0, 63.0, -115.5, "树园都会", ""
        );
        NavRoute route = new NavRoute(
                "T4联运", "十六机场铁路 -> 树园都会", 5055.0, 540.0, 0,
                List.of(walkToA1, transitT4),
                List.of(new double[]{-830.0, 68.0, -145.0}, new double[]{-786.0, 68.0, -135.0}, new double[]{-755.0, 63.0, -115.5})
        );

        // 1. Outside station: stays on walk leg 0
        NavSession sess = new NavSession(List.of(route), 0, NavPreferences.defaults(), HudStyle.STANDARD, "树园都会", null);
        NavGuidanceSnapshot outside = sess.update(-825.0, 68.0, -142.0, 0f, 1.5, false, null, null, null, null, 1000L);
        assertEquals(0, sess.currentLegIndex());
        assertEquals(NavStage.WALKING_DIRECT, outside.stage());

        // 2. Player walks onto platform (-760, 64, -104), 40.5m from Exit A1 but 12.5m from Platform D:
        // MUST immediately advance out of "Enter station Exit A1" into WAITING_PLATFORM!
        NavGuidanceSnapshot onPlatform = sess.update(-760.0, 64.0, -104.0, 0f, 0.5, false, null, null, 45, null, 2000L);
        assertEquals(1, sess.currentLegIndex(), "Standing on Platform C/D must advance past Exit A1 walk leg");
        assertEquals(NavStage.WAITING_PLATFORM, onPlatform.stage());
        assertNotNull(onPlatform.platformGuidance());
        assertTrue(onPlatform.platformGuidance().insideStation());

        // 3. Player inside station concourse (far from BOTH Exit A1 and Platform D, e.g. 48m away) detected via live MTR Station.inArea:
        NavSession sessLive = new NavSession(List.of(route), 0, NavPreferences.defaults(), HudStyle.STANDARD, "树园都会", null);
        NavGuidanceSnapshot inConcourse = sessLive.update(-730.0, 72.0, -75.0, 0f, 1.0, false, null, null, 60, iarStationId, 3000L);
        assertEquals(1, sessLive.currentLegIndex(), "Live MTR station containment must advance past Exit A1 approach leg");
        assertEquals(NavStage.ENTERING_STATION, inConcourse.stage());
        assertNotNull(inConcourse.platformGuidance());
        assertTrue(inConcourse.platformGuidance().insideStation(), "Must show in-station platform guidance, never 'Enter station Exit A1'");
    }

    private static StripStop stop(long stId, long pId, String pName, String zh, String en, double y) {
        return new StripStop(stId, pId, pName, zh, en, 0.0, y, 0.0, List.of());
    }
}
