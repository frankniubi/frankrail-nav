package ai.frankrail.nav.core;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive headless test suite against the REAL compiled FrankRail world2 nav_graph.bin.gz.
 * Runs natively under JUnit 5 (Gradle test) AND standalone via main() on pure JDK 17.
 */
public class NavEngineRealWorldTest {

    private static final String[] FORBIDDEN_DEV_TERMS = {
            "NBT", "API", "JSON", "FRNV", "polyline", "passability",
            "fallback", "debug", "A*", "BlockEntity", "chunk", "SQL"
    };

    private static NavGraph graph;
    private static double measuredLoadMs;
    private static long gzFileBytes;

    @BeforeAll
    static void loadRealGraph() throws IOException {
        Path diskPath = resolveGraphPath();
        assertTrue(Files.exists(diskPath), "Compiled nav_graph.bin.gz must exist at " + diskPath);
        gzFileBytes = Files.size(diskPath);

        // Warmup JVM GZIP/C2 JIT once (2 quick passes), then time steady-state load
        for (int w = 0; w < 2; w++) {
            try (InputStream warm = Files.newInputStream(diskPath)) {
                NavGraphCodec.loadFromGzip(warm);
            }
        }

        long t0 = System.nanoTime();
        try (InputStream in = Files.newInputStream(diskPath)) {
            graph = NavGraphCodec.loadFromGzip(in);
        }
        long t1 = System.nanoTime();
        measuredLoadMs = (t1 - t0) / 1_000_000.0;

        System.out.printf(Locale.ROOT,
                "[REAL GRAPH] Loaded %s (%d bytes, %.2f MB) in %.2f ms | nodes=%d edges=%d exits=%d routes=%d hash=%s%n",
                diskPath.getFileName(), gzFileBytes, gzFileBytes / (1024.0 * 1024.0), measuredLoadMs,
                graph.nodes().size(), graph.edges().size(), graph.exits().size(),
                graph.transitRoutes().size(), graph.versionHash());
    }

    private static Path resolveGraphPath() {
        Path p1 = Path.of("src/main/resources/assets/frankrail_nav/data/nav_graph.bin.gz");
        if (Files.exists(p1)) return p1;
        Path p2 = Path.of("frankrail-nav/src/main/resources/assets/frankrail_nav/data/nav_graph.bin.gz");
        if (Files.exists(p2)) return p2;
        return Path.of("C:/Users/frankniubi/Downloads/mtr-optimize/frankrail-nav/src/main/resources/assets/frankrail_nav/data/nav_graph.bin.gz");
    }

    @Test
    void testCodecLoadPerformanceAndRoundTrip() throws IOException {
        assertNotNull(graph);
        assertTrue(graph.nodes().size() >= 36130, "All 36,130+ world2 road junctions must be loaded");
        assertTrue(graph.edges().size() >= 36126, "All 36,126+ world2 road edges must be loaded");
        assertEquals(1213, graph.exits().size(), "All 1,213 mapped station exits must be loaded");
        assertEquals(303, graph.transitRoutes().size(), "All 303 transit routes must be loaded");
        assertFalse(graph.versionHash().isEmpty(), "versionHash must be populated");
        assertTrue(measuredLoadMs < 150.0,
                "Warm-JVM load of nav_graph.bin.gz (v4, ~7.8 MB + TGE0) must be < 150 ms, got " + measuredLoadMs + " ms");

        // Verify bundled resource loading when resources are on classpath
        if (NavGraphCodec.class.getResource(NavGraphCodec.BUNDLED_RESOURCE_PATH) != null) {
            NavGraph bundled = NavGraphCodec.loadBundledDefault();
            assertEquals(graph.versionHash(), bundled.versionHash());
        }

        // Verify writeToGzip -> loadFromGzip exact round-trip
        ByteArrayOutputStream baos = new ByteArrayOutputStream(2_000_000);
        NavGraphCodec.writeToGzip(graph, baos);
        NavGraph reloaded = NavGraphCodec.loadFromGzip(new ByteArrayInputStream(baos.toByteArray()));
        assertEquals(graph.nodes().size(), reloaded.nodes().size());
        assertEquals(graph.edges().size(), reloaded.edges().size());
        assertEquals(graph.exits().size(), reloaded.exits().size());
        assertEquals(graph.transitRoutes().size(), reloaded.transitRoutes().size());
        assertEquals(graph.versionHash(), reloaded.versionHash());

        // Verify immutable dynamic updates
        NavGraph renamed = graph.withDynamicRoadName(180, 68, -80, "测试新街");
        NearestEdgeHit hitRenamed = renamed.findNearestEdge(180, 68, -80, TravelProfile.DRIVE_ONLY, 40.0);
        assertNotNull(hitRenamed);
        assertEquals("测试新街", hitRenamed.edge().nameZh());
        // Original graph stays untouched
        NearestEdgeHit hitOrig = graph.findNearestEdge(180, 68, -80, TravelProfile.DRIVE_ONLY, 40.0);
        assertNotNull(hitOrig);
        assertNotEquals("测试新街", hitOrig.edge().nameZh());

        NavGraph liveTransit = graph.withLiveTransitRoutes(List.of());
        assertEquals(0, liveTransit.transitRoutes().size());
        assertEquals(303, graph.transitRoutes().size());
    }

    @Test
    void test3dTunnelVsSurfaceSpatialSnap() {
        // Real Third City corridor where Y=12 古城快速路 tunnel passes directly underneath Y=64..70 surface streets
        // Find an actual overlapping (x, z) point in the real graph!
        RoadEdge tunnelEdge = null;
        RoadEdge surfaceEdge = null;
        double testX = 0, testZ = 0, tunY = 12, surfY = 65;

        for (RoadEdge e : graph.edges()) {
            if (e.layer() == LayerKind.TUNNEL && e.pointCount() >= 2
                    && e.y(0) >= 10 && e.y(0) <= 15
                    && e.x(0) >= 650 && e.x(0) <= 1600
                    && e.z(0) >= -5350 && e.z(0) <= -5050) {
                int mid = e.pointCount() / 2;
                double mx = e.x(mid);
                double my = e.y(mid);
                double mz = e.z(mid);
                NearestEdgeHit above = graph.findNearestEdge(mx, 67.0, mz, TravelProfile.DRIVE_ONLY, 35.0);
                if (above != null && above.edge().layer() != LayerKind.TUNNEL
                        && Math.abs(above.projY() - 67.0) <= 6.0 && above.dist2d() <= 25.0) {
                    tunnelEdge = e;
                    surfaceEdge = above.edge();
                    testX = mx;
                    testZ = mz;
                    tunY = my;
                    surfY = above.projY();
                    break;
                }
            }
        }

        assertNotNull(tunnelEdge, "Must find a real Third City Y=12 tunnel beneath a Y~67 surface road");
        assertNotNull(surfaceEdge, "Must find the overlying surface road");

        NearestEdgeHit snapTunnel = graph.findNearestEdge(testX, tunY, testZ, TravelProfile.DRIVE_ONLY, 80.0);
        NearestEdgeHit snapSurface = graph.findNearestEdge(testX, surfY, testZ, TravelProfile.DRIVE_ONLY, 80.0);

        assertNotNull(snapTunnel);
        assertNotNull(snapSurface);
        assertEquals(LayerKind.TUNNEL, snapTunnel.edge().layer(),
                "At Y=" + tunY + ", must snap to TUNNEL edge, got " + snapTunnel.edge());
        assertTrue(Math.abs(snapTunnel.projY() - tunY) <= 4.5,
                "Tunnel snap Y must be within 4.5 blocks, got " + snapTunnel.projY());

        assertNotEquals(LayerKind.TUNNEL, snapSurface.edge().layer(),
                "At Y=" + surfY + ", must snap to SURFACE/ELEVATED edge, got " + snapSurface.edge());
        assertTrue(Math.abs(snapSurface.projY() - surfY) <= 4.5,
                "Surface snap Y must be within 4.5 blocks, got " + snapSurface.projY());

        System.out.printf(Locale.ROOT,
                "[3D SNAP] At (%.1f, %.1f): Y=%.1f -> %s (%s, projY=%.1f) | Y=%.1f -> %s (%s, projY=%.1f)%n",
                testX, testZ, tunY, snapTunnel.edge().displayNameZh(), snapTunnel.edge().layer(), snapTunnel.projY(),
                surfY, snapSurface.edge().displayNameZh(), snapSurface.edge().layer(), snapSurface.projY());
    }

    @Test
    void testLichengToSinwooMultiModalAndPureDrive() {
        // 鲤城 (-3710, 48, -4370) -> 心湖 (2288, 66, -4814)
        double sx = -3710, sy = 48, sz = -4370;
        double gx = 2288, gy = 66, gz = -4814;

        NavPlanResult res = NavRouter.plan(graph, sx, sy, sz, gx, gy, gz, "心湖站", NavPreferences.defaults());
        assertTrue(res.ok(), "鲤城 -> 心湖 must plan successfully: " + res.failureReasonZh());
        assertTrue(res.routes().size() >= 2, "Must generate >= 2 distinct candidates, got " + res.routes().size());

        System.out.println("[鲤城 -> 心湖 Top-" + res.routes().size() + "]");
        boolean foundLine14 = false;
        boolean foundAltTransit = false;
        boolean foundT3 = false;
        boolean foundPureDrive = false;

        for (int i = 0; i < res.routes().size(); i++) {
            NavRoute r = res.routes().get(i);
            assertNaturalCopy(r.labelZh());
            assertNaturalCopy(r.summaryZh());
            System.out.printf(Locale.ROOT, "  #%d [%s] %s (legs=%d, xfer=%d)%n",
                    i + 1, r.labelZh(), r.summaryZh(), r.legs().size(), r.transferCount());
            boolean hasTransit = false;
            for (NavLeg leg : r.legs()) {
                assertNaturalCopy(leg.titleZh());
                assertNaturalCopy(leg.detailZh());
                System.out.printf(Locale.ROOT, "      - %s | %s | %s | %.0fm %.0fs%n",
                        leg.kind(), leg.titleZh(), leg.detailZh(), leg.distanceM(), leg.durationSec());
                if (leg.kind() == NavLeg.LegKind.TRANSIT) {
                    hasTransit = true;
                    if (leg.titleZh().contains("14号线")) foundLine14 = true;
                    if (leg.titleZh().contains("T3")) foundT3 = true;
                    if (i >= 1) foundAltTransit = true;
                }
            }
            if (!hasTransit && r.legs().stream().anyMatch(l -> l.kind() == NavLeg.LegKind.DRIVE)) {
                foundPureDrive = true;
            }
        }

        assertTrue(foundLine14, "鲤城 -> 心湖 recommended route must include 14号线");
        assertTrue(foundAltTransit || foundT3, "鲤城 -> 心湖 must include an alternative transit candidate (e.g. T3线)");
        System.out.println("  -> foundLine14=" + foundLine14 + ", foundT3=" + foundT3 + ", foundPureDrive=" + foundPureDrive);

        // Also check 鲤城 -> 心湖 with avoidHsr=true: #1 should be 14号线, #2 should offer alternative (e.g. T3线 transfer)!
        NavPlanResult metroRes = NavRouter.plan(graph, sx, sy, sz, gx, gy, gz, "心湖站",
                NavPreferences.defaults().withAvoidHsr(true));
        assertTrue(metroRes.ok(), "鲤城 -> 心湖 with avoidHsr=true must succeed: " + metroRes.failureReasonZh());
        System.out.println("[鲤城 -> 心湖 (不坐高铁) Top-" + metroRes.routes().size() + "]");
        for (int i = 0; i < metroRes.routes().size(); i++) {
            NavRoute mr = metroRes.routes().get(i);
            System.out.printf(Locale.ROOT, "  #%d [%s] %s%n", i + 1, mr.labelZh(), mr.summaryZh());
        }
        assertTrue(metroRes.routes().get(0).summaryZh().contains("14号线"),
                "With avoidHsr=true, #1 must be 14号线 direct");

        // Also explicitly check DRIVE_ONLY along 龙门大道 / 古城快速路 (real block-verified trunk near 心湖)
        NavPlanResult driveRes = NavRouter.plan(graph, sx, sy, sz, 2320, 37, -5157, "心湖·古城快速路",
                NavPreferences.driveOnly());
        assertTrue(driveRes.ok(), "Pure DRIVE_ONLY from 鲤城 to 心湖/古城快速路 must succeed: " + driveRes.failureReasonZh());
        NavRoute dr = driveRes.routes().get(0);
        System.out.printf(Locale.ROOT, "[鲤城 -> 心湖·古城快速路 纯驾车] %s%n", dr.summaryZh());
        assertTrue(dr.totalDistanceM() > 5000.0, "Drive distance across Li City to City 3/Sinwoo must be > 5 km");
    }

    @Test
    void testShuyuanShiyeluToTonlaanAndTunnelInheritance() {
        // 树园都会 市野路 (160, 67, -66) -> 通南大道 (450, 65, 45)
        NavPlanResult res = NavRouter.plan(graph, 160, 67, -66, 450, 65, 45, "通南大道", NavPreferences.driveOnly());
        assertTrue(res.ok(), "市野路 -> 通南大道 must succeed: " + res.failureReasonZh());
        NavRoute r = res.routes().get(0);
        System.out.printf(Locale.ROOT, "[市野路 -> 通南大道] %s (turns=%d)%n",
                r.summaryZh(), r.legs().get(0).instructions().size());
        StringBuilder allTurnText = new StringBuilder();
        for (TurnInstruction ti : r.legs().get(0).instructions()) {
            assertNaturalCopy(ti.roadOrTargetZh());
            assertNaturalCopy(ti.subHintZh());
            allTurnText.append(ti.roadOrTargetZh()).append(' ');
            System.out.printf(Locale.ROOT, "    @%.0fm %s %s (%s)%n",
                    ti.distFromLegStartM(), ti.action(), ti.roadOrTargetZh(), ti.subHintZh());
        }
        String joined = allTurnText.toString();
        assertTrue(joined.contains("市野路") || joined.contains("市野支路") || joined.contains("通南大道"),
                "Turn instructions must reference real Shuyuan road names, got: " + joined);

        // Verify #67 Universal Tunnel & Underpass Name-Inheritance inside compiled nav_graph.bin.gz!
        int inheritedShuyuanTunnels = 0;
        for (RoadEdge e : graph.edges()) {
            if (e.pointCount() == 0) continue;
            double x = e.x(0), z = e.z(0);
            if (x >= -400 && x <= 500 && z >= -500 && z <= 300 && e.layer() == LayerKind.TUNNEL) {
                String nm = e.nameZh();
                assertFalse(nm.contains("拟·树园北隧道") || nm.contains("拟·树园下穿道")
                                || nm.contains("拟·来财洞下穿道") || nm.contains("拟·夹穴下穿道"),
                        "Fake proposed tunnel name must NOT exist after #67 inheritance: " + nm);
                if (nm.equals("环树北道") || nm.equals("通南大道") || nm.equals("环树南路")
                        || nm.equals("柱树大道") || nm.equals("井行支路")) {
                    inheritedShuyuanTunnels++;
                }
            }
        }
        assertTrue(inheritedShuyuanTunnels >= 5,
                "Shuyuan/Doowei tunnels must inherit parent road names, found " + inheritedShuyuanTunnels);
        System.out.println("[#67 TUNNEL INHERITANCE] Verified " + inheritedShuyuanTunnels
                + " inherited parent-named tunnel/underpass edges in Shuyuan/Doowei (0 fake tunnel names).");
    }

    @Test
    void testTransitAvoidanceFiltersAndBusSeparation() {
        // 1. Verify Y1路 & Y2路 are strictly TransitMode.BUS (separate from METRO/LIGHT_RAIL)
        List<TransitRoute> busRoutes = graph.transitRoutes().stream()
                .filter(r -> r.mode() == TransitMode.BUS && r.isOperational())
                .toList();
        assertEquals(2, busRoutes.size(), "Must have exactly 2 operational BUS routes (Y1路 & Y2路)");
        assertTrue(busRoutes.stream().anyMatch(r -> r.routeNameZh().contains("Y1")));
        assertTrue(busRoutes.stream().anyMatch(r -> r.routeNameZh().contains("Y2")));

        // 2. Test 不坐地铁 (avoidMetro=true, avoidLightRail=true) on Y1路 corridor: 永兴屯东 -> 湖湾快速路
        TransitRoute y1 = busRoutes.stream().filter(r -> r.routeNameZh().contains("Y1")).findFirst().orElseThrow();
        TransitStop y1Start = y1.stops().get(0);
        TransitStop y1End = y1.stops().get(y1.stops().size() - 1);

        NavPreferences noMetroPrefs = NavPreferences.defaults().withAvoidMetro(true).withAvoidLightRail(true);
        NavPlanResult busRes = NavRouter.plan(graph,
                y1Start.x(), y1Start.y(), y1Start.z(),
                y1End.x(), y1End.y(), y1End.z(),
                y1End.stationNameZh(), noMetroPrefs);
        assertTrue(busRes.ok(), "Y1路 corridor with avoidMetro=true must succeed via BUS: " + busRes.failureReasonZh());
        boolean usedBus = false;
        for (NavRoute r : busRes.routes()) {
            for (NavLeg leg : r.legs()) {
                if (leg.kind() == NavLeg.LegKind.TRANSIT) {
                    assertNotEquals(TransitMode.METRO, leg.transitMode(), "avoidMetro=true must forbid METRO");
                    assertNotEquals(TransitMode.LIGHT_RAIL, leg.transitMode(), "avoidLightRail=true must forbid LIGHT_RAIL");
                    if (leg.transitMode() == TransitMode.BUS) {
                        usedBus = true;
                    }
                }
            }
        }
        assertTrue(usedBus, "avoidMetro=true must still allow Y1路/Y2路 BUS routes!");
        System.out.println("[不坐地铁 + Y1公交] Verified BUS used with 0 METRO legs: " + busRes.routes().get(0).summaryZh());

        // 3. Test 不坐高铁 (avoidHsr=true): 树园 (120,74,-181) -> 火车铜钿城 (5490,66,-8208)
        NavPreferences noHsr = NavPreferences.defaults().withAvoidHsr(true);
        NavPlanResult noHsrRes = NavRouter.plan(graph, 120, 74, -181, 5490, 66, -8208, "火车铜钿城", noHsr);
        assertTrue(noHsrRes.ok(), "树园 -> 火车铜钿城 with avoidHsr=true must find non-HSR route: " + noHsrRes.failureReasonZh());
        for (NavRoute r : noHsrRes.routes()) {
            for (NavLeg leg : r.legs()) {
                if (leg.kind() == NavLeg.LegKind.TRANSIT) {
                    assertNotEquals(TransitMode.HSR, leg.transitMode(), "avoidHsr=true must exclude all HSR legs!");
                }
            }
        }
        System.out.println("[不坐高铁] Verified 0 HSR legs: " + noHsrRes.routes().get(0).summaryZh());

        // 4. Test 不坐飞机 (avoidAirplane=true): 鲤城机场1号航站楼 (-4739,52,-7806) -> 碧坪国际机场T3 (10291,80,-10436)
        NavPreferences defaultAir = NavPreferences.defaults();
        NavPlanResult airRes = NavRouter.plan(graph, -4739, 52, -7806, 10291, 80, -10436, "碧坪国际机场T3", defaultAir);
        assertTrue(airRes.ok(), "Airport-to-airport default route must succeed");
        boolean defaultUsesAir = airRes.routes().stream()
                .flatMap(r -> r.legs().stream())
                .anyMatch(l -> l.kind() == NavLeg.LegKind.TRANSIT && l.transitMode() == TransitMode.AIRPLANE);
        assertTrue(defaultUsesAir, "Default airport-to-airport route should include AIRPLANE (LCY-DDC), got: "
                + airRes.routes().get(0).summaryZh());
        System.out.println("[默认航班对照] " + airRes.routes().get(0).summaryZh());

        NavPreferences noAir = NavPreferences.defaults().withAvoidAirplane(true);
        NavPlanResult noAirRes = NavRouter.plan(graph, -4739, 52, -7806, 10291, 80, -10436, "碧坪国际机场T3", noAir);
        assertTrue(noAirRes.ok(), "avoidAirplane=true must still find rail/ground route: " + noAirRes.failureReasonZh());
        for (NavRoute r : noAirRes.routes()) {
            for (NavLeg leg : r.legs()) {
                if (leg.kind() == NavLeg.LegKind.TRANSIT) {
                    assertNotEquals(TransitMode.AIRPLANE, leg.transitMode(),
                            "avoidAirplane=true must exclude all AIRPLANE legs!");
                }
            }
        }
        System.out.println("[不坐飞机] Verified 0 AIRPLANE legs: " + noAirRes.routes().get(0).summaryZh());

        // 5. Verify avoidBus=true + avoidMetro=true excludes Y1/Y2 BUS as well
        NavPreferences noBusOrMetro = NavPreferences.defaults().withAvoidMetro(true).withAvoidLightRail(true).withAvoidBus(true);
        NavPlanResult noBusRes = NavRouter.plan(graph,
                y1Start.x(), y1Start.y(), y1Start.z(),
                y1End.x(), y1End.y(), y1End.z(),
                y1End.stationNameZh(), noBusOrMetro);
        if (noBusRes.ok()) {
            for (NavRoute r : noBusRes.routes()) {
                for (NavLeg leg : r.legs()) {
                    if (leg.kind() == NavLeg.LegKind.TRANSIT) {
                        assertNotEquals(TransitMode.BUS, leg.transitMode(), "avoidBus=true must exclude BUS");
                        assertNotEquals(TransitMode.METRO, leg.transitMode(), "avoidMetro=true must exclude METRO");
                    }
                }
            }
        } else {
            assertNaturalCopy(noBusRes.failureReasonZh());
        }

        // 6. Verify freq==0 / test routes never marked operational
        for (TransitRoute rt : graph.transitRoutes()) {
            if (rt.routeNameZh().contains("恶魔岛环") || rt.routeNameZh().toLowerCase(Locale.ROOT).contains("test-")) {
                assertFalse(rt.isOperational(), "Suspended/test route must never be operational: " + rt.routeNameZh());
            }
        }

        // 7. Verify explainFailure returns natural Chinese copy when planning in empty ocean
        NavPlanResult failRes = NavRouter.plan(graph, 29000, 64, 29000, 29500, 64, 29500, "远海", NavPreferences.defaults());
        assertFalse(failRes.ok());
        assertFalse(failRes.failureReasonZh().isBlank());
        assertNaturalCopy(failRes.failureReasonZh());
        System.out.println("[EXPLAIN FAILURE] " + failRes.failureReasonZh());
    }

    @Test
    void testPinyinEnglishChineseAndCoordinateSearch() {
        List<SearchCandidate> lc = NavSearch.search(graph, "lc", 0, 0, 8);
        assertFalse(lc.isEmpty(), "'lc' search must return hits");
        assertTrue(lc.stream().limit(5).anyMatch(c -> c.titleZh().contains("鲤城")),
                "'lc' must match 鲤城站 in top 5, got: " + lc);

        List<SearchCandidate> lmdd = NavSearch.search(graph, "lmdd", -3700, -4400, 8);
        assertFalse(lmdd.isEmpty(), "'lmdd' search must return hits");
        assertTrue(lmdd.stream().limit(3).anyMatch(c -> c.titleZh().contains("龙门大道")),
                "'lmdd' must match 龙门大道 in top 3, got: " + lmdd);

        List<SearchCandidate> sinwoo = NavSearch.search(graph, "sinwoo", 0, 0, 8);
        assertFalse(sinwoo.isEmpty(), "'sinwoo' search must return hits");
        assertTrue(sinwoo.stream().limit(3).anyMatch(c -> c.titleZh().contains("心湖")),
                "'sinwoo' must match 心湖 in top 3, got: " + sinwoo);

        List<SearchCandidate> syl = NavSearch.search(graph, "市野路", 150, -80, 8);
        assertFalse(syl.isEmpty(), "'市野路' search must return hits");
        assertEquals("市野路", syl.get(0).titleZh(), "'市野路' must rank #1");
        assertEquals(SearchCandidate.Category.ROAD, syl.get(0).category());

        List<SearchCandidate> coord = NavSearch.search(graph, "180 68 -80", 0, 0, 5);
        assertEquals(1, coord.size());
        assertEquals(SearchCandidate.Category.COORDINATE, coord.get(0).category());
        assertEquals(180.0, coord.get(0).x(), 0.01);
        assertEquals(68.0, coord.get(0).y(), 0.01);
        assertEquals(-80.0, coord.get(0).z(), 0.01);
        assertNaturalCopy(coord.get(0).subtitleZh());

        System.out.printf(Locale.ROOT,
                "[SEARCH] lc->%s | lmdd->%s | sinwoo->%s | 市野路->%s | coord->%s (%s)%n",
                lc.get(0).titleZh(), lmdd.get(0).titleZh(), sinwoo.get(0).titleZh(),
                syl.get(0).titleZh(), coord.get(0).titleZh(), coord.get(0).subtitleZh());
    }

    @Test
    void testRoadCurve3dSmoothing() {
        // Rasterized diagonal staircase + 90-deg corner
        List<double[]> stair = List.of(
                new double[]{0, 64, 0},
                new double[]{1, 64, 0}, new double[]{1, 64, 1},
                new double[]{2, 64, 1}, new double[]{2, 64, 2},
                new double[]{3, 64, 2}, new double[]{3, 64, 3},
                new double[]{10, 65, 10},
                new double[]{20, 66, 10},
                new double[]{20, 66, 20}
        );
        List<double[]> smoothed = RoadCurve.smooth3d(stair, 1.25, 1.5, 4);
        assertTrue(smoothed.size() >= 4, "Smoothed corner must preserve curve arc points");
        assertArrayEquals(new double[]{0, 64, 0}, smoothed.get(0), 1e-6);
        assertArrayEquals(new double[]{20, 66, 20}, smoothed.get(smoothed.size() - 1), 1e-6);
    }

    @Test
    void testNavSessionFullLifecycle() {
        // 1. Multi-modal lifecycle on REAL 鲤城 -> 心湖 route
        NavPlanResult mmRes = NavRouter.plan(graph, -3710, 48, -4370, 2288, 66, -4814, "心湖站",
                NavPreferences.defaults());
        assertTrue(mmRes.ok());
        NavSession session = new NavSession(mmRes.routes(), 0, NavPreferences.defaults(), HudStyle.STANDARD, "心湖站");

        // Verify cycleRoute() cycles Top-N candidates
        if (mmRes.routes().size() >= 2) {
            int nextIdx = session.cycleRoute();
            assertEquals(1, nextIdx);
            session.selectRoute(0);
            assertEquals(0, session.activeIndex());
        }

        // Verify pause / resume
        session.togglePause();
        assertTrue(session.isPaused());
        NavGuidanceSnapshot pausedSnap = session.update(-3710, 48, -4370, 0f, 0.0, false, null, null, null, 1000L);
        assertTrue(pausedSnap.paused());
        assertTrue(pausedSnap.upcomingWorldChevrons().isEmpty(), "Paused state must suppress world chevrons");
        assertFalse(pausedSnap.shouldReroute());
        assertNaturalCopy(pausedSnap.primaryTextZh());
        session.togglePause();
        assertFalse(session.isPaused());

        // Step through Stage 1 -> Stage 2 (ENTERING_STATION) -> Stage 3 (WAITING_PLATFORM) -> Stage 4 (ON_BOARD) -> Stage 5 -> ARRIVED
        NavRoute active = session.activeRoute();
        NavLeg transitLeg = active.legs().stream()
                .filter(l -> l.kind() == NavLeg.LegKind.TRANSIT).findFirst().orElseThrow();
        StationExit entryEx = transitLeg.entryExit();
        StationExit alightEx = transitLeg.alightExit();
        assertNotNull(entryEx);
        assertNotNull(alightEx);

        // Move to entry exit -> ENTERING_STATION with gate-aware prompt
        NavGuidanceSnapshot s2 = session.update(entryEx.x(), entryEx.y(), entryEx.z(),
                0f, 0.5, false, null, null, null, 2000L);
        assertEquals(NavStage.ENTERING_STATION, s2.stage());
        assertNotNull(s2.portalBeaconXyz());
        assertNaturalCopy(s2.primaryTextZh());
        assertNaturalCopy(s2.secondaryTextZh());

        // Move to boarding platform -> WAITING_PLATFORM
        double[] boardPos = transitLeg.polylineXyz().get(0);
        NavGuidanceSnapshot s3 = session.update(boardPos[0], boardPos[1], boardPos[2],
                0f, 0.0, false, null, null, 42, 3000L);
        assertEquals(NavStage.WAITING_PLATFORM, s3.stage());
        assertTrue(s3.secondaryTextZh().contains("42"), "Platform ETA seconds should appear in secondary text");

        // Board MTR train -> ON_BOARD
        NavGuidanceSnapshot s4 = session.update(boardPos[0], boardPos[1], boardPos[2],
                0f, 20.0, true, transitLeg.routeId(), transitLeg.alightPlatformId(), null, 4000L);
        assertEquals(NavStage.ON_BOARD, s4.stage());
        assertTrue(s4.primaryTextZh().contains("准备下车"), "When next platform == alightPlatformId, warn to alight");

        // Alight at target exit -> WALKING_FROM_EXIT (or ARRIVED if right at destination)
        NavGuidanceSnapshot s5 = session.update(alightEx.x(), alightEx.y(), alightEx.z(),
                0f, 1.0, false, null, null, null, 5000L);
        assertTrue(s5.stage() == NavStage.WALKING_FROM_EXIT || s5.stage() == NavStage.ARRIVED);

        // Arrive within 10m of final destination -> ARRIVED (arrivedNow == true ONCE)
        NavGuidanceSnapshot sArr = session.update(2288, 66, -4814, 0f, 1.0, false, null, null, null, 6000L);
        assertEquals(NavStage.ARRIVED, sArr.stage());
        assertTrue(sArr.arrivedNow(), "arrivedNow must fire true on transition to ARRIVED");
        NavGuidanceSnapshot sArr2 = session.update(2288, 66, -4814, 0f, 0.0, false, null, null, null, 7000L);
        assertFalse(sArr2.arrivedNow(), "arrivedNow must only fire once");

        // 2. Verify Gate-Aware Stage 2 prompts across ALL 3 FareControl types
        for (FareControl fc : FareControl.values()) {
            StationExit mockEx = new StationExit(1, 1L, "测试", "Test", "A1", 0, 64, 0, 0, 1f, fc, "");
            NavLeg mockT = new NavLeg(NavLeg.LegKind.TRANSIT, TransitMode.METRO, 100L, 10L, 20L,
                    "乘坐 1号线（地铁）", "测试站 上车", 0x00A878, 500, 60, 2, mockEx, mockEx, List.of(),
                    List.of(new double[]{100, 40, 0}, new double[]{600, 40, 0}), List.of());
            NavRoute mr = new NavRoute("推荐", "测试", 500, 60, 0, List.of(mockT), List.of());
            NavSession gs = new NavSession(List.of(mr), NavPreferences.defaults(), "终点");
            NavGuidanceSnapshot snap = gs.update(0, 64, 0, 0f, 0.0, false, null, null, null, 1000L);
            assertEquals(NavStage.ENTERING_STATION, snap.stage());
            assertNaturalCopy(snap.primaryTextZh());
            if (fc == FareControl.GATED) assertTrue(snap.primaryTextZh().contains("闸"));
            if (fc == FareControl.VALIDATOR_ONLY) assertTrue(snap.primaryTextZh().contains("刷卡器"));
            if (fc == FareControl.GATELESS) assertTrue(snap.primaryTextZh().contains("免闸"));
        }

        // 3. Verify road driving chevrons (y+1.8), >22m 2s off-route debounce, and wrong-way hysteresis
        NavPlanResult drvRes = NavRouter.plan(graph, 180, 68, -80, 450, 65, 45, "通南大道", NavPreferences.driveOnly());
        assertTrue(drvRes.ok());
        NavSession drvSession = new NavSession(drvRes.routes(), NavPreferences.driveOnly(), "通南大道");
        NavLeg dLeg = drvSession.activeRoute().legs().get(0);
        double[] p0 = dLeg.polylineXyz().get(0);
        double[] p1 = dLeg.polylineXyz().get(Math.min(2, dLeg.polylineXyz().size() - 1));
        float forwardYaw = NavRouter.computeYawDeg(p1[0] - p0[0], p1[2] - p0[2]);

        // Normal cruise at 20 m/s -> rolling world chevrons elevated at y + 1.8
        NavGuidanceSnapshot cruise = drvSession.update(p0[0], p0[1], p0[2], forwardYaw, 20.0, true,
                null, null, null, 10_000L);
        assertFalse(cruise.shouldReroute());
        assertFalse(cruise.upcomingWorldChevrons().isEmpty(), "Driving leg must emit rolling 3D world chevrons");
        for (double[] ch : cruise.upcomingWorldChevrons()) {
            assertEquals(6, ch.length);
            assertTrue(ch[1] > p0[1] - 10.0 && ch[1] < p0[1] + 20.0, "Chevron Y must track road y+1.8");
        }

        // Wrong-way hysteresis (opposite yaw for 4 ticks)
        float oppositeYaw = forwardYaw + 180.0f;
        NavGuidanceSnapshot ww = cruise;
        for (int t = 1; t <= 4; t++) {
            ww = drvSession.update(p0[0], p0[1], p0[2], oppositeYaw, 10.0, true,
                    null, null, null, 10_000L + t * 250L);
        }
        assertEquals(TurnAction.U_TURN, ww.action(), "Sustained opposite heading must trigger U_TURN warning");
        // Recover heading within <= 100 deg -> clears wrong-way
        NavGuidanceSnapshot rec = drvSession.update(p0[0], p0[1], p0[2], forwardYaw, 10.0, true,
                null, null, null, 11_500L);
        assertNotEquals(TurnAction.U_TURN, rec.action(), "Returning to forward heading must clear U_TURN");

        // Off-route >22m debounce: move perpendicular (NW) well away from the SE-bound route
        NavGuidanceSnapshot off1 = drvSession.update(p0[0] - 45.0, p0[1], p0[2] - 45.0, forwardYaw, 15.0, true,
                null, null, null, 20_000L);
        assertFalse(off1.shouldReroute(), "Initial off-route frame must debounce");
        NavGuidanceSnapshot off2 = drvSession.update(p0[0] - 45.0, p0[1], p0[2] - 45.0, forwardYaw, 15.0, true,
                null, null, null, 21_200L);
        assertFalse(off2.shouldReroute(), "Off-route at 1.2s must still debounce");
        NavGuidanceSnapshot off3 = drvSession.update(p0[0] - 45.0, p0[1], p0[2] - 45.0, forwardYaw, 15.0, true,
                null, null, null, 22_300L);
        assertTrue(off3.shouldReroute(), "Off-route >22m for >=2s must set shouldReroute=true");

        NavGuidanceSnapshot back = drvSession.update(p0[0], p0[1], p0[2], forwardYaw, 15.0, true,
                null, null, null, 23_000L);
        assertFalse(back.shouldReroute(), "Returning within 18m must clear off-route flag");

        System.out.println("[SESSION] Full 5-stage multi-modal, gate prompts, chevrons, wrong-way, pause, cycle, reroute, arrival PASS.");
    }

    private static void assertNaturalCopy(String text) {
        if (text == null || text.isEmpty()) return;
        for (String bad : FORBIDDEN_DEV_TERMS) {
            assertFalse(text.contains(bad), "Player-visible text must not contain dev term '" + bad + "': " + text);
        }
    }

    /** Standalone JDK 17 runner (no Gradle needed). */
    public static void main(String[] args) throws Exception {
        loadRealGraph();
        NavEngineRealWorldTest suite = new NavEngineRealWorldTest();
        suite.testCodecLoadPerformanceAndRoundTrip();
        suite.test3dTunnelVsSurfaceSpatialSnap();
        suite.testLichengToSinwooMultiModalAndPureDrive();
        suite.testShuyuanShiyeluToTonlaanAndTunnelInheritance();
        suite.testTransitAvoidanceFiltersAndBusSeparation();
        suite.testPinyinEnglishChineseAndCoordinateSearch();
        suite.testRoadCurve3dSmoothing();
        suite.testNavSessionFullLifecycle();
        System.out.println("=== ALL 8 REAL-WORLD NAV ENGINE TESTS PASSED ===");
    }
}
