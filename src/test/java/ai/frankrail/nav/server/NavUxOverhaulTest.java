package ai.frankrail.nav.server;

import ai.frankrail.nav.core.HudStyle;
import ai.frankrail.nav.core.LayerKind;
import ai.frankrail.nav.core.NavGraph;
import ai.frankrail.nav.core.NavGraphCodec;
import ai.frankrail.nav.core.NavGuidanceSnapshot;
import ai.frankrail.nav.core.NavLeg;
import ai.frankrail.nav.core.NavMiniMapProjection;
import ai.frankrail.nav.core.NavPlanResult;
import ai.frankrail.nav.core.NavPreferences;
import ai.frankrail.nav.core.NavRoute;
import ai.frankrail.nav.core.NavRouter;
import ai.frankrail.nav.core.NavSearch;
import ai.frankrail.nav.core.NavSession;
import ai.frankrail.nav.core.NavStage;
import ai.frankrail.nav.core.NavTextFormatter;
import ai.frankrail.nav.core.NavTurnSimplifier;
import ai.frankrail.nav.core.RoadEdge;
import ai.frankrail.nav.core.SearchCandidate;
import ai.frankrail.nav.core.TravelProfile;
import ai.frankrail.nav.core.TurnAction;
import ai.frankrail.nav.core.TurnInstruction;
import ai.frankrail.nav.net.ClientCacheConfig;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Headless verification of the 3 UX overhauls:
 * <ol>
 *   <li>Same-road turn suppression &amp; short unnamed-bridge stitching ({@link NavTurnSimplifier},
 *       {@link NavRouter}, {@link NavSession}, {@link NavTextFormatter}) on synthetic routes and
 *       real {@code world2} corridors ({@code 树园北 -> 北铁站路 -> 玻璃大隧道 -> 桃花坞}).</li>
 *   <li>{@link ClientCacheConfig} persistence for {@code showRoadMiniMap} (backward-compatible default {@code true}).</li>
 *   <li>Bottom-right road-only mini-map heading-up projection math ({@link NavMiniMapProjection}) and
 *       O(1)-grid nearby-road spatial query performance ({@link NavGraph#collectNearbyRoads}).</li>
 * </ol>
 */
final class NavUxOverhaulTest {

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
    void navTurnSimplifierCollapsesSameRoadCurvesAndShortBridgesWhilePreservingRealTurnsAndHudCopy() {
        // Synthetic road corridor:
        // 0m..450m: 北铁站路 (with gentle curve at 120m, 45° bend at 210m, 30m unnamed stitch at 290m->320m)
        // 450m: REAL 90° RIGHT turn onto 玻璃大隧道
        // 600m: gentle curve on 玻璃大隧道 (suppressed)
        // 720m: REAL 75° sharp fork LEFT on 玻璃大隧道 (preserved, never "进入 玻璃大隧道")
        // 900m: REAL 85° LEFT turn onto 桃花坞路
        // 1050m: ARRIVE at 桃花坞
        List<TurnInstruction> raw = List.of(
                new TurnInstruction(0, 0, 64, 0, TurnAction.STRAIGHT, "北铁站路", "出发沿当前道路行驶", 0.0, 0f),
                new TurnInstruction(1, 0, 64, 120, TurnAction.SLIGHT_LEFT, "北铁站路 Beitie Station Rd", "继续沿 北铁站路行驶", 120.0, -35f),
                new TurnInstruction(2, 10, 64, 210, TurnAction.LEFT, "北铁站路", "进入 北铁站路", 210.0, -80f),
                new TurnInstruction(3, 15, 64, 290, TurnAction.SLIGHT_RIGHT, "无名道路", "进入 无名道路", 290.0, -50f),
                new TurnInstruction(4, 15, 64, 320, TurnAction.SLIGHT_LEFT, "北铁站路", "进入 北铁站路", 320.0, -65f),
                new TurnInstruction(5, 15, 64, 450, TurnAction.RIGHT, "玻璃大隧道", "进入 玻璃大隧道", 450.0, 25f),
                new TurnInstruction(6, 115, 64, 570, TurnAction.SLIGHT_RIGHT, "玻璃大隧道", "继续沿 玻璃大隧道行驶", 600.0, 55f),
                new TurnInstruction(7, 210, 64, 650, TurnAction.LEFT, "玻璃大隧道", "进入 玻璃大隧道", 720.0, -20f),
                new TurnInstruction(8, 300, 64, 800, TurnAction.LEFT, "桃花坞路", "进入 桃花坞路", 900.0, -105f),
                new TurnInstruction(9, 420, 64, 800, TurnAction.ARRIVE, "桃花坞", "到达目的地", 1050.0, -105f)
        );

        List<TurnInstruction> simplified = NavTurnSimplifier.simplifyInstructions(raw, List.of());

        // Expect ONLY: start(0m) -> RIGHT 玻璃大隧道(450m) -> sharp fork LEFT 玻璃大隧道(720m) -> LEFT 桃花坞路(900m) -> ARRIVE(1050m)
        assertEquals(5, simplified.size(), "Expected 5 clean instructions, got: " + simplified);
        assertEquals(TurnAction.STRAIGHT, simplified.get(0).action());
        assertEquals("北铁站路", simplified.get(0).roadOrTargetZh());

        assertEquals(TurnAction.RIGHT, simplified.get(1).action());
        assertEquals("玻璃大隧道", simplified.get(1).roadOrTargetZh());
        assertEquals(450.0, simplified.get(1).distFromLegStartM(), 0.1);

        assertEquals(TurnAction.LEFT, simplified.get(2).action());
        assertEquals("玻璃大隧道", simplified.get(2).roadOrTargetZh());
        assertEquals(720.0, simplified.get(2).distFromLegStartM(), 0.1);
        assertFalse(simplified.get(2).subHintZh().contains("进入 玻璃大隧道"),
                "Same-road fork turn must never say '进入 <sameRoad>'");

        assertEquals(TurnAction.LEFT, simplified.get(3).action());
        assertEquals("桃花坞路", simplified.get(3).roadOrTargetZh());

        assertEquals(TurnAction.ARRIVE, simplified.get(4).action());

        // Verify NavSession + NavTextFormatter HUD copy at >120m (continue on road) and <=120m (approaching turn)
        List<double[]> straightPoly = List.of(
                new double[]{0, 64, 0},
                new double[]{0, 64, 450},
                new double[]{450, 64, 450},
                new double[]{450, 64, 1050}
        );
        List<TurnInstruction> simpleForSession = List.of(
                new TurnInstruction(0, 0, 64, 0, TurnAction.STRAIGHT, "北铁站路", "出发沿当前道路行驶", 0.0, 0f),
                new TurnInstruction(1, 0, 64, 450, TurnAction.RIGHT, "玻璃大隧道", "进入 玻璃大隧道", 450.0, -90f),
                new TurnInstruction(3, 450, 64, 1050, TurnAction.ARRIVE, "桃花坞", "到达目的地", 1050.0, 0f)
        );
        NavLeg leg = new NavLeg(NavLeg.LegKind.DRIVE, null, 0L, 0L, 0L,
                "驾车前往 桃花坞", "经 北铁站路", 0x06B6D4, 1050.0, 75.0, 0,
                null, null, List.of(), straightPoly, simpleForSession);
        NavRoute route = new NavRoute("推荐 · 最快驾车", "", 1050.0, 75.0, 0, List.of(leg), List.of());
        NavSession session = new NavSession(List.of(route), NavPreferences.driveOnly(), "桃花坞");
        NavTextFormatter.BilingualLookup dict = NavTextFormatter.BilingualLookup.fromGraph(realGraph);

        // At z=30 (420m before real turn at z=450) -> > 120m straight continuation on 北铁站路
        NavGuidanceSnapshot farSnap = session.update(0, 64, 30, 0f, 15.0, true, null, null, null, 1000L);
        assertEquals(TurnAction.STRAIGHT, farSnap.action());
        assertEquals(420.0, farSnap.distToNextTurnM(), 1.5);
        assertTrue(farSnap.primaryTextZh().contains("沿 北铁站路 直行"), farSnap.primaryTextZh());
        assertTrue(farSnap.secondaryTextZh().contains("下一路口：右转进入 玻璃大隧道"), farSnap.secondaryTextZh());

        String farEnPrimary = NavTextFormatter.localizePrimaryText(
                farSnap.stage(), farSnap.action(), farSnap.primaryTextZh(), farSnap.distToNextTurnM(),
                route, "桃花坞", 0, dict, false);
        String farEnSecondary = NavTextFormatter.localizeSecondaryText(
                farSnap.stage(), farSnap.secondaryTextZh(), route, "桃花坞", null, dict, false);
        assertTrue(farEnPrimary.startsWith("Continue on 北铁站路") && farEnPrimary.contains("420m"), farEnPrimary);
        assertTrue(farEnSecondary.startsWith("Next: Turn right onto 玻璃大隧道"), farEnSecondary);

        // At z=385 (65m before real turn at z=450) -> <= 120m approaching real turn
        NavGuidanceSnapshot nearSnap = session.update(0, 64, 385, 0f, 15.0, true, null, null, null, 2000L);
        assertEquals(TurnAction.RIGHT, nearSnap.action());
        assertEquals(65.0, nearSnap.distToNextTurnM(), 1.5);
        assertTrue(nearSnap.primaryTextZh().contains("前方 65m 右转 · 玻璃大隧道"), nearSnap.primaryTextZh());
        assertFalse(nearSnap.primaryTextZh().contains("北铁站路"), "Approaching turn must not mention current road");

        String nearEnPrimary = NavTextFormatter.localizePrimaryText(
                nearSnap.stage(), nearSnap.action(), nearSnap.primaryTextZh(), nearSnap.distToNextTurnM(),
                route, "桃花坞", 0, dict, false);
        assertTrue(nearEnPrimary.startsWith("In 65m turn right · 玻璃大隧道"), nearEnPrimary);

        // 3D virtual turn billboard suppression check:
        assertTrue(NavTextFormatter.is3dTurnBillboard("↖ 6m 稍向左转 · 北铁站路"));
        assertNull(NavTurnSimplifier.findRealTurnNear(route, 0, 64, 120, 25.0),
                "Suppressed same-road fake split at z=120 must have NO real turn nearby -> billboard hidden!");
        TurnInstruction nearReal = NavTurnSimplifier.findRealTurnNear(route, 0, 64, 452, 25.0);
        assertNotNull(nearReal, "Real junction at z=450 must match billboard");
        String cleanBb = NavTextFormatter.format3dTurnBillboard(nearReal, 65.0, dict, false);
        assertTrue(cleanBb.startsWith("65m Turn right · 玻璃大隧道"), cleanBb);
    }

    @Test
    void realWorldShuyuanNorthToTaohuawuSuppressesSpuriousSameRoadTurns() {
        // Locate real ground-level road at 树园北 (北铁站路) and 桃花坞 in the real compiled world2 nav_graph.bin.gz
        List<SearchCandidate> starts = NavSearch.search(realGraph, "北铁站路", 92, -306, 8, TravelProfile.DRIVE_ONLY);
        List<SearchCandidate> goals = NavSearch.search(realGraph, "桃花坞路", 596, -1704, 8, TravelProfile.DRIVE_ONLY);
        assertFalse(starts.isEmpty(), "Real world2 graph must contain 北铁站路");
        assertFalse(goals.isEmpty(), "Real world2 graph must contain 桃花坞路");

        SearchCandidate s = starts.get(0);
        SearchCandidate g = goals.get(0);
        NavPlanResult res = NavRouter.plan(realGraph, s.x(), s.y(), s.z(), 596, 73, -1704,
                g.titleZh(), NavPreferences.driveOnly());
        assertTrue(res.ok(), "DRIVE_ONLY from " + s.titleZh() + " to " + g.titleZh()
                + " must succeed: " + res.failureReasonZh());

        NavRoute primary = res.routes().get(0);
        NavLeg driveLeg = primary.legs().get(0);
        List<TurnInstruction> turns = driveLeg.instructions();
        assertTrue(turns.size() >= 2, "Route must have at least start + arrival");

        System.out.printf(Locale.ROOT, "[REAL CORRIDOR] %s -> %s | %s | turns=%d%n",
                s.titleZh(), g.titleZh(), primary.summaryZh(), turns.size());
        String prevRoadKey = "";
        for (int i = 0; i < turns.size(); i++) {
            TurnInstruction ti = turns.get(i);
            System.out.printf(Locale.ROOT, "    @%.0fm %-12s %s (%s)%n",
                    ti.distFromLegStartM(), ti.action(), ti.roadOrTargetZh(), ti.subHintZh());
            String key = NavTurnSimplifier.canonicalRoadKey(ti.roadOrTargetZh());
            if (i > 0 && ti.action() != TurnAction.ARRIVE && !prevRoadKey.isEmpty() && prevRoadKey.equals(key)) {
                assertNotEquals(TurnAction.SLIGHT_LEFT, ti.action(),
                        "No spurious same-road SLIGHT_LEFT allowed on " + ti.roadOrTargetZh());
                assertNotEquals(TurnAction.SLIGHT_RIGHT, ti.action(),
                        "No spurious same-road SLIGHT_RIGHT allowed on " + ti.roadOrTargetZh());
                assertFalse(ti.subHintZh().startsWith("进入 "),
                        "Same-road instruction must never say '进入 <sameRoad>': " + ti.subHintZh());
            }
            if (!key.isEmpty() && ti.action() != TurnAction.ARRIVE) {
                prevRoadKey = key;
            }
        }

        // Simulate an already-running server sending noisy same-road turns on this exact real route ->
        // verify client-side NavTurnSimplifier.simplifyRoute strips 100% of injected noise!
        List<TurnInstruction> noisy = new ArrayList<>();
        noisy.add(turns.get(0));
        double[] p0 = driveLeg.polylineXyz().get(0);
        String firstRoad = turns.get(0).roadOrTargetZh();
        if (!NavTurnSimplifier.isPlaceholderOrBlank(firstRoad)) {
            noisy.add(new TurnInstruction(1, p0[0], p0[1], p0[2], TurnAction.SLIGHT_LEFT,
                    firstRoad, "继续沿 " + firstRoad + "行驶", 25.0, turns.get(0).headingDeg() - 32f));
            noisy.add(new TurnInstruction(2, p0[0], p0[1], p0[2], TurnAction.SLIGHT_RIGHT,
                    "无名道路", "进入 无名道路", 45.0, turns.get(0).headingDeg() - 10f));
            noisy.add(new TurnInstruction(3, p0[0], p0[1], p0[2], TurnAction.SLIGHT_LEFT,
                    firstRoad, "进入 " + firstRoad, 65.0, turns.get(0).headingDeg() - 28f));
        }
        for (int i = 1; i < turns.size(); i++) {
            noisy.add(turns.get(i));
        }
        NavLeg noisyLeg = new NavLeg(driveLeg.kind(), null, 0L, 0L, 0L,
                driveLeg.titleZh(), driveLeg.detailZh(), driveLeg.colorRgb(),
                driveLeg.distanceM(), driveLeg.durationSec(), 0,
                null, null, List.of(), driveLeg.polylineXyz(), noisy);
        NavRoute noisyRoute = new NavRoute(primary.labelZh(), primary.summaryZh(),
                primary.totalDistanceM(), primary.totalDurationSec(), 0, List.of(noisyLeg), primary.smoothedMapPoints());

        NavRoute cleaned = NavTurnSimplifier.simplifyRoute(noisyRoute, realGraph);
        assertEquals(turns.size(), cleaned.legs().get(0).instructions().size(),
                "Client-side NavTurnSimplifier must strip all injected same-road noise from server routes");
    }

    @Test
    void clientCacheConfigPersistsShowRoadMiniMapWithBackwardCompatibleDefault(@TempDir Path tempDir) throws Exception {
        // Legacy client.json without showRoadMiniMap -> defaults cleanly to true
        Path legacyFile = tempDir.resolve("legacy.json");
        Files.writeString(legacyFile,
                "{\"mapLabelMode\":\"ROADS\",\"cacheExpireDays\":30,\"maxTileCacheMb\":256,\"maxHistoryEntries\":30,\"hudStyle\":\"STANDARD\"}",
                StandardCharsets.UTF_8);
        ClientCacheConfig legacy = ClientCacheConfig.load(legacyFile);
        assertTrue(legacy.showRoadMiniMap(), "Legacy client.json lacking showRoadMiniMap must default to true");

        // Save false -> reloads false
        Path cfgFile = tempDir.resolve("client.json");
        ClientCacheConfig disabled = ClientCacheConfig.defaults().withShowRoadMiniMap(false);
        disabled.save(cfgFile);
        ClientCacheConfig reloadedOff = ClientCacheConfig.load(cfgFile);
        assertFalse(reloadedOff.showRoadMiniMap());
        assertEquals(disabled, reloadedOff);

        // Save true -> reloads true
        ClientCacheConfig enabled = reloadedOff.withShowRoadMiniMap(true);
        enabled.save(cfgFile);
        assertTrue(ClientCacheConfig.load(cfgFile).showRoadMiniMap());
    }

    @Test
    void miniMapHeadingUpProjectionAndNearbyRoadSpatialQueryPerformance() {
        float mapX = 400f, mapY = 200f, size = 128f, ppm = 1.0f;

        // 1. Facing North (yaw = 180°): North (0, -40) is straight UP, East (+30, 0) is straight RIGHT
        NavMiniMapProjection northProj = new NavMiniMapProjection(0, 0, 180f, mapX, mapY, size, ppm);
        float[] aheadN = northProj.worldToScreen(0, -40);
        float[] rightN = northProj.worldToScreen(30, 0);
        assertEquals(northProj.anchorScreenX(), aheadN[0], 0.01f);
        assertEquals(northProj.anchorScreenY() - 40f, aheadN[1], 0.01f);
        assertEquals(northProj.anchorScreenX() + 30f, rightN[0], 0.01f);
        assertEquals(northProj.anchorScreenY(), rightN[1], 0.01f);
        float[] nDirFacingN = northProj.northScreenUnitDir();
        assertEquals(0.0f, nDirFacingN[0], 0.01f);
        assertEquals(-1.0f, nDirFacingN[1], 0.01f); // North is UP

        // 2. Facing South (yaw = 0°): South (0, +40) is straight UP, West (-30, 0) is straight RIGHT
        NavMiniMapProjection southProj = new NavMiniMapProjection(0, 0, 0f, mapX, mapY, size, ppm);
        float[] aheadS = southProj.worldToScreen(0, 40);
        float[] rightS = southProj.worldToScreen(-30, 0);
        assertEquals(southProj.anchorScreenX(), aheadS[0], 0.01f);
        assertEquals(southProj.anchorScreenY() - 40f, aheadS[1], 0.01f);
        assertEquals(southProj.anchorScreenX() + 30f, rightS[0], 0.01f);
        assertEquals(southProj.anchorScreenY(), rightS[1], 0.01f);
        float[] nDirFacingS = southProj.northScreenUnitDir();
        assertEquals(0.0f, nDirFacingS[0], 0.01f);
        assertEquals(1.0f, nDirFacingS[1], 0.01f); // North is DOWN

        // 3. Facing East (yaw = -90°): East (+40, 0) is straight UP, South (0, +30) is straight RIGHT
        NavMiniMapProjection eastProj = new NavMiniMapProjection(0, 0, -90f, mapX, mapY, size, ppm);
        float[] aheadE = eastProj.worldToScreen(40, 0);
        float[] rightE = eastProj.worldToScreen(0, 30);
        assertEquals(eastProj.anchorScreenX(), aheadE[0], 0.01f);
        assertEquals(eastProj.anchorScreenY() - 40f, aheadE[1], 0.01f);
        assertEquals(eastProj.anchorScreenX() + 30f, rightE[0], 0.01f);
        assertEquals(eastProj.anchorScreenY(), rightE[1], 0.01f);
        float[] nDirFacingE = eastProj.northScreenUnitDir();
        assertEquals(-1.0f, nDirFacingE[0], 0.01f); // North is LEFT
        assertEquals(0.0f, nDirFacingE[1], 0.01f);

        // 4. Facing West (yaw = 90°): West (-40, 0) is straight UP, North (0, -30) is straight RIGHT
        NavMiniMapProjection westProj = new NavMiniMapProjection(0, 0, 90f, mapX, mapY, size, ppm);
        float[] aheadW = westProj.worldToScreen(-40, 0);
        float[] rightW = westProj.worldToScreen(0, -30);
        assertEquals(westProj.anchorScreenX(), aheadW[0], 0.01f);
        assertEquals(westProj.anchorScreenY() - 40f, aheadW[1], 0.01f);
        assertEquals(westProj.anchorScreenX() + 30f, rightW[0], 0.01f);
        assertEquals(westProj.anchorScreenY(), rightW[1], 0.01f);
        float[] nDirFacingW = westProj.northScreenUnitDir();
        assertEquals(1.0f, nDirFacingW[0], 0.01f); // North is RIGHT
        assertEquals(0.0f, nDirFacingW[1], 0.01f);

        // 5. Shortest-arc yaw smoothing across ±180° wrap
        float smoothed = NavMiniMapProjection.smoothYawDeg(175f, -175f, 0.5f);
        assertTrue(Math.abs(Math.abs(smoothed) - 180f) < 0.01f,
                "175 -> -175 midpoint must wrap through ±180°, got " + smoothed);

        // 6. Real-world nearby-road spatial query speed & vertical layer filtering
        // Warmup
        for (int i = 0; i < 5; i++) {
            realGraph.collectNearbyRoads(180, 68, -80, 142.0, 18.0, 220);
        }
        long t0 = System.nanoTime();
        int totalEdges = 0;
        for (int i = 0; i < 20; i++) {
            List<RoadEdge> near = realGraph.collectNearbyRoads(180 + i * 5, 68, -80, 142.0, 18.0, 220);
            totalEdges += near.size();
            assertFalse(near.isEmpty(), "Dense Shuyuan road area must return nearby roads");
            assertTrue(near.size() <= 220);
        }
        double avgMs = (System.nanoTime() - t0) / 1_000_000.0 / 20.0;
        System.out.printf(Locale.ROOT, "[MINIMAP QUERY] avg=%.3f ms over 20 queries (avgEdges=%.1f)%n",
                avgMs, totalEdges / 20.0);
        assertTrue(avgMs < 2.5, "Spatial road query must be < 2.5 ms for 0 FPS impact, got " + avgMs + " ms");

        // Verify Y=12 tunnel filtering doesn't leak into Y=67 surface mini-map
        List<RoadEdge> surfaceNear = realGraph.collectNearbyRoads(1050, 67, -5180, 120.0, 18.0, 220);
        for (RoadEdge e : surfaceNear) {
            int mid = e.pointCount() / 2;
            assertTrue(Math.abs(e.y(0) - 67) <= 18.0 || Math.abs(e.y(mid) - 67) <= 18.0 || Math.abs(e.y(e.pointCount() - 1) - 67) <= 18.0,
                    "Deep Y=12 tunnel must be excluded from Y=67 surface mini-map: " + e);
            if (e.layer() == LayerKind.TUNNEL) {
                assertTrue(e.y(mid) > 45.0, "Deep tunnel should not appear at Y=67");
            }
        }
    }
}
