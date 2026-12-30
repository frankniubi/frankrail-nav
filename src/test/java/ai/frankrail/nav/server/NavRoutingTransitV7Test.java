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
import ai.frankrail.nav.core.RailHopGeometry;
import ai.frankrail.nav.core.RoadEdge;
import ai.frankrail.nav.core.SearchCandidate;
import ai.frankrail.nav.core.StationExit;
import ai.frankrail.nav.core.TransitGeometryResolver;
import ai.frankrail.nav.core.TransitMode;
import ai.frankrail.nav.core.TransitRoute;
import ai.frankrail.nav.core.TransitStop;
import ai.frankrail.nav.core.TravelProfile;
import ai.frankrail.nav.core.TurnAction;
import ai.frankrail.nav.core.TurnInstruction;
import ai.frankrail.nav.net.ClientCacheConfig;
import ai.frankrail.nav.net.NavClientProtocolHelper;
import ai.frankrail.nav.net.NavPushReconciler;
import ai.frankrail.nav.net.NavStateCodec;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive verification suite for P0.2, P0.3, P1.1 (TGE0 + ObjectShare), P1.2 (Locked Station &
 * Missed-Train Roll-Forward), and P1.3 (WALK_PLUS_TRANSIT backward-compatible profile).
 */
final class NavRoutingTransitV7Test {

    private static NavGraph realGraph;
    private static NavTextFormatter.BilingualLookup lookup;

    @BeforeAll
    static void loadRealGraph() throws Exception {
        Path p = Path.of("src/main/resources/assets/frankrail_nav/data/nav_graph.bin.gz");
        assertTrue(Files.exists(p), "Compiled nav_graph.bin.gz must exist");
        try (InputStream in = Files.newInputStream(p)) {
            realGraph = NavGraphCodec.loadFromGzip(in);
        }
        lookup = NavTextFormatter.BilingualLookup.fromGraph(realGraph);
    }

    /**
     * P0.2: Exact replay of 眷山湖路 (725,65,-1698) -> 古城快速路 under all 4 profiles,
     * plus (973.5,103,-5321.5) & (1317.5,73,-4994.5) with both known-Y and unknown-Y clicks.
     */
    @Test
    void p02_juanshanToGuchengAndReproClicksHaveZeroUncappedChords() {
        // 1. Road search picks nearest usable road points along 古城快速路
        List<SearchCandidate> gcTargets = NavSearch.search(realGraph, "古城快速路", 725, -1698, 5, TravelProfile.DRIVE_ONLY);
        assertFalse(gcTargets.isEmpty(), "古城快速路 must appear in DRIVE_ONLY search");

        for (int ti = 0; ti < Math.min(3, gcTargets.size()); ti++) {
            SearchCandidate target = gcTargets.get(ti);
            for (TravelProfile prof : TravelProfile.values()) {
                NavPlanResult res = NavRouter.plan(realGraph,
                        725, 65, -1698, target.x(), target.y(), target.z(),
                        target.titleZh(), NavPreferences.defaults().withProfile(prof));
                assertTrue(res.ok(), "眷山湖路 -> 古城快速路 #" + ti + " under " + prof
                        + " must succeed: " + res.failureReasonZh());
                for (NavRoute r : res.routes()) {
                    assertTrue(NavRouter.passesHardGeometryGate(r),
                            "Route must pass P0.3 geometry gate: " + r.summaryZh());
                    assertNoUncappedWalkOrDriveChord(r, prof + " -> " + target.titleZh());
                }
            }
            // Verify 0m start chord on DRIVE_ONLY from 眷山湖路 (725,65,-1698)
            NavPlanResult drvRes = NavRouter.plan(realGraph,
                    725, 65, -1698, target.x(), target.y(), target.z(),
                    target.titleZh(), NavPreferences.driveOnly());
            assertTrue(drvRes.ok());
            List<double[]> poly = drvRes.routes().get(0).legs().get(0).polylineXyz();
            assertTrue(poly.size() > 10, "Drive leg must follow real road geometry, not a chord");
            double firstSegLen = Math.hypot(poly.get(1)[0] - poly.get(0)[0], poly.get(1)[2] - poly.get(0)[2]);
            assertTrue(firstSegLen <= 25.0, "Start segment must not contain an off-road snap chord: " + firstSegLen);
        }

        // 2. Rooftop click (973.5, 103, -5321.5):
        //    - known Y (unknownY=false): MUST refuse cleanly and name nearest usable road (NO 243m/37-block chord!)
        NavPlanResult roofExactDrive = NavRouter.plan(realGraph, 725, 65, -1698, false,
                973.5, 103.0, -5321.5, false, "高楼屋顶", NavPreferences.driveOnly());
        assertFalse(roofExactDrive.ok(), "Known-Y rooftop (973.5,103,-5321.5) must be refused under DRIVE_ONLY");
        assertTrue(roofExactDrive.failureReasonZh().contains("最近可用道路") || roofExactDrive.failureReasonZh().contains("最近车站"),
                "Refusal must name nearest usable road or exit: " + roofExactDrive.failureReasonZh());

        NavPlanResult roofExactTransit = NavRouter.plan(realGraph, 725, 65, -1698, false,
                973.5, 103.0, -5321.5, false, "高楼屋顶", NavPreferences.defaults());
        if (roofExactTransit.ok()) {
            for (NavRoute r : roofExactTransit.routes()) {
                assertNoUncappedWalkOrDriveChord(r, "roof exact transit");
            }
        }

        //    - unknown Y (M-map click, unknownY=true): selects usable street deck (~Y=63) by XZ cleanly!
        for (TravelProfile prof : new TravelProfile[]{TravelProfile.DRIVE_PLUS_TRANSIT, TravelProfile.WALK_PLUS_TRANSIT}) {
            NavPlanResult mapClick = NavRouter.plan(realGraph, 725, 65, -1698, false,
                    973.5, 103.0, -5321.5, true, "地图点击", NavPreferences.defaults().withProfile(prof));
            assertTrue(mapClick.ok(), "Unknown-Y M-map click at (973.5,103,-5321.5) must resolve street layer under " + prof);
            for (NavRoute r : mapClick.routes()) {
                assertNoUncappedWalkOrDriveChord(r, "mapClick unkY " + prof);
                // Last vertex must be at street level (~Y=63), NOT rooftop Y=103!
                NavLeg lastLeg = r.legs().get(r.legs().size() - 1);
                double[] endPt = lastLeg.polylineXyz().get(lastLeg.polylineXyz().size() - 1);
                assertTrue(endPt[1] < 85.0, "Unknown-Y click must land on street deck, not Y=103 roof: " + endPt[1]);
            }
        }
        // Within Broville island, DRIVE_ONLY to unknown-Y rooftop (973.5,103,-5321.5) also resolves street deck cleanly!
        NavPlanResult broDriveClick = NavRouter.plan(realGraph, 1317.5, 73.0, -4994.5, false,
                973.5, 103.0, -5321.5, true, "地图点击", NavPreferences.driveOnly());
        assertTrue(broDriveClick.ok(), "Local Broville DRIVE_ONLY unknown-Y click at (973.5,103,-5321.5) must resolve street deck");
        assertNoUncappedWalkOrDriveChord(broDriveClick.routes().get(0), "broDriveClick unkY");
        double[] broEnd = broDriveClick.routes().get(0).legs().get(0).polylineXyz()
                .get(broDriveClick.routes().get(0).legs().get(0).polylineXyz().size() - 1);
        assertTrue(broEnd[1] < 85.0, "DRIVE_ONLY unknown-Y click must land on street deck, not Y=103 roof: " + broEnd[1]);

        // 3. Repro click (1317.5, 73, -4994.5): transit profiles return clean verified routes, zero 374m/16-block unmapped chords
        for (TravelProfile prof : new TravelProfile[]{TravelProfile.DRIVE_PLUS_TRANSIT, TravelProfile.WALK_PLUS_TRANSIT}) {
            NavPlanResult res1317 = NavRouter.plan(realGraph, 725, 65, -1698,
                    1317.5, 73.0, -4994.5, "布罗街", NavPreferences.defaults().withProfile(prof));
            assertTrue(res1317.ok(), "(1317.5,73,-4994.5) must succeed under " + prof + ": " + res1317.failureReasonZh());
            for (NavRoute r : res1317.routes()) {
                assertNoUncappedWalkOrDriveChord(r, "1317.5 " + prof);
            }
        }
    }

    /**
     * P0.2: DRIVE_ONLY search excludes bare platform centroids / stations lacking drivable road access.
     */
    @Test
    void p02_driveOnlySearchExcludesBarePlatformCentroids() {
        NavNode n0 = new NavNode(0, 0, 64, 0, LayerKind.SURFACE);
        NavNode n1 = new NavNode(1, 100, 64, 0, LayerKind.SURFACE);
        RoadEdge road = new RoadEdge(0, 0, 1, new float[]{0, 64, 0, 100, 64, 0},
                100f, 8f, Passability.DRIVABLE_STANDARD, LayerKind.SURFACE, "flat_avenue", "滨海大道", "Binhai Ave", false);
        StationExit roadExit = new StationExit(1, 101L, "滨海站", "Binhai", "A1", 10, 64, 5, 0, 5f, FareControl.GATED, "滨海大道");
        StationExit bareCentroid = new StationExit(2, 202L, "孤岛站", "Island", "", 500, 30, 500, -1, 300f, FareControl.GATELESS, "");

        NavGraph g = new NavGraph(List.of(n0, n1), List.of(road), List.of(roadExit, bareCentroid), List.of(), "test-centroid");
        List<SearchCandidate> driveHits = NavSearch.search(g, "孤岛", 0, 0, 5, TravelProfile.DRIVE_ONLY);
        assertTrue(driveHits.isEmpty(), "Bare platform centroid with no road within 60m must be excluded from DRIVE_ONLY search");

        List<SearchCandidate> transitHits = NavSearch.search(g, "孤岛", 0, 0, 5, TravelProfile.DRIVE_PLUS_TRANSIT);
        assertFalse(transitHits.isEmpty(), "Transit search may still find the station");

        List<SearchCandidate> accessibleDriveHits = NavSearch.search(g, "滨海", 0, 0, 5, TravelProfile.DRIVE_ONLY);
        assertFalse(accessibleDriveHits.isEmpty(), "Road-connected station exit must remain searchable in DRIVE_ONLY");
    }

    /**
     * P0.3: Hard geometry rejection, wheel capability (step-free default vs off-road fallback),
     * and truthful transit wait time (no artificial 240/420s HSR cap!).
     */
    @Test
    void p03_wheelCapabilityGeometryRejectionAndTruthfulHsrWait() {
        // Synthetic graph:
        //   0 (0,64,0) --[OFFROAD 100m]--> 1 (100,64,0)
        //   0 (0,64,0) --[STANDARD 180m]--> 2 (50,64,80) --[STANDARD 180m]--> 1 (100,64,0)
        //   0 (0,64,0) --[BROKEN CLIFF dy=20]--> 1 (100,64,0)
        NavNode n0 = new NavNode(0, 0, 64, 0, LayerKind.SURFACE);
        NavNode n1 = new NavNode(1, 100, 64, 0, LayerKind.SURFACE);
        NavNode n2 = new NavNode(2, 50, 64, 80, LayerKind.SURFACE);

        RoadEdge offroadShort = new RoadEdge(0, 0, 1, new float[]{0, 64, 0, 50, 64, 0, 100, 64, 0},
                100f, 6f, Passability.DRIVABLE_OFFROAD, LayerKind.SURFACE, "dirt_path", "越野土路", "Offroad Track", false);
        RoadEdge stdA = new RoadEdge(1, 0, 2, new float[]{0, 64, 0, 25, 64, 40, 50, 64, 80},
                95f, 10f, Passability.DRIVABLE_STANDARD, LayerKind.SURFACE, "urban_marked_avenue", "平坦大道", "Smooth Ave", false);
        RoadEdge stdB = new RoadEdge(2, 2, 1, new float[]{50, 64, 80, 75, 64, 40, 100, 64, 0},
                95f, 10f, Passability.DRIVABLE_STANDARD, LayerKind.SURFACE, "urban_marked_avenue", "平坦大道", "Smooth Ave", false);
        RoadEdge brokenCliff = new RoadEdge(3, 0, 1, new float[]{0, 64, 0, 50, 88, 0, 100, 64, 0},
                100f, 10f, Passability.DRIVABLE_STANDARD, LayerKind.SURFACE, "automobility_highway", "断崖路", "Cliff Rd", false);

        assertTrue(brokenCliff.hasBrokenGeometry(true), "24-block cliff edge must be flagged broken");

        NavGraph g = new NavGraph(List.of(n0, n1, n2), List.of(offroadShort, stdA, stdB, brokenCliff),
                List.of(), List.of(), "test-p03");

        // Default (allowOffroadWheels = false): MUST pick step-free 平坦大道 (never 越野土路 or 断崖路!)
        NavPlanResult stdPlan = NavRouter.plan(g, 0, 64, 0, 100, 64, 0, "终点", NavPreferences.driveOnly());
        assertTrue(stdPlan.ok());
        assertTrue(stdPlan.routes().get(0).summaryZh().contains("平坦大道"),
                "Default standard wheels must prefer step-free DRIVABLE_STANDARD: " + stdPlan.routes().get(0).summaryZh());
        assertFalse(stdPlan.routes().get(0).summaryZh().contains("断崖路"),
                "Broken cliff edge must NEVER be selected");

        // With allowOffroadWheels = true: shorter off-road track is allowed
        NavPlanResult offroadPlan = NavRouter.plan(g, 0, 64, 0, 100, 64, 0, "终点",
                NavPreferences.driveOnly().withAllowOffroadWheels(true));
        assertTrue(offroadPlan.ok());
        assertTrue(offroadPlan.routes().get(0).summaryZh().contains("越野土路"),
                "With off-road wheels enabled, shorter off-road track may be selected: " + offroadPlan.routes().get(0).summaryZh());

        // Truthful HSR headway wait (no artificial 240/420s cap!):
        // Road: 4000m @ 20 m/s = 200s. HSR: 4000m @ 50 m/s = 80s ride, headway = 1600s -> 800s wait -> 894s total!
        NavNode h0 = new NavNode(0, 0, 64, 0, LayerKind.SURFACE);
        NavNode h1 = new NavNode(1, 4000, 64, 0, LayerKind.SURFACE);
        RoadEdge hwy = new RoadEdge(0, 0, 1, new float[]{0, 64, 0, 2000, 64, 0, 4000, 64, 0},
                4000f, 12f, Passability.DRIVABLE_STANDARD, LayerKind.SURFACE, "automobility_highway", "高速干线", "Expressway", false);
        StationExit exA = new StationExit(1, 10L, "起点高铁", "Start HSR", "A1", 5, 64, 0, 0, 5f, FareControl.GATED, "");
        StationExit exB = new StationExit(2, 20L, "终点高铁", "End HSR", "A1", 3995, 64, 0, 1, 5f, FareControl.GATED, "");
        TransitRoute longGapHsr = new TransitRoute(
                999L, "长间隔高铁", "Long Gap HSR", TransitMode.HSR, 0xFF0000, 50f, 1600f,
                List.of(
                        new TransitStop(1001L, "1", 10L, "起点高铁", 5, 64, 0, 10f),
                        new TransitStop(1002L, "1", 20L, "终点高铁", 3995, 64, 0, 10f)
                )
        );
        NavGraph hsrGraph = new NavGraph(List.of(h0, h1), List.of(hwy), List.of(exA, exB), List.of(longGapHsr), "test-hsr-wait");
        NavPlanResult hsrCompare = NavRouter.plan(hsrGraph, 0, 64, 0, 4000, 64, 0, "终点", NavPreferences.defaults());
        assertTrue(hsrCompare.ok());
        // Reliable 200s highway MUST beat 1600s-headway HSR (~894s total)!
        assertEquals(NavLeg.LegKind.DRIVE, hsrCompare.routes().get(0).legs().get(0).kind(),
                "Reliable 200s road must rank #1 over 1600s-headway HSR (no 240/420s wait cap): " + hsrCompare.routes().get(0).summaryZh());
        // And if HSR is included as an alternate, its duration MUST reflect truthful ~800s wait (> 700s, NOT capped at 240s!)
        for (NavRoute r : hsrCompare.routes()) {
            boolean hasHsr = r.legs().stream().anyMatch(l -> l.kind() == NavLeg.LegKind.TRANSIT);
            if (hasHsr) {
                assertTrue(r.totalDurationSec() > 700.0,
                        "1600s-headway HSR duration must reflect ~800s expected wait, got " + r.totalDurationSec() + "s");
            }
        }
    }

    /**
     * P1.1: Optional trailing TGE0 binary codec round-trip, backward compatibility with old graphs,
     * NavLeg stop-list preservation, dense rail display polyline derivation, and #182/#187 ObjectShare payload.
     */
    @Test
    void p11_tge0CodecRoundTripOldGraphCompatAndObjectSharePayload() throws Exception {
        // 1. Existing v3 graph (no TGE0 tail) loads gracefully with empty railHopGeometries
        assertNotNull(realGraph.railHopGeometries());

        // 2. Round-trip graph with TGE0 curved rail hop + airplane fallback hop
        TransitStop s1 = new TransitStop(1001L, "1", 10L, "鲤城", 0, 40, 0, 10f);
        TransitStop s2 = new TransitStop(1002L, "1", 20L, "航天湾北", 500, 40, 500, 10f);
        TransitStop s3 = new TransitStop(1003L, "1", 30L, "心湖", 1000, 40, 0, 10f);
        TransitRoute line14 = new TransitRoute(14L, "14号线", "Line 14", TransitMode.METRO, 0x00A878,
                25f, 120f, List.of(s1, s2, s3));
        TransitRoute flight = new TransitRoute(88L, "LCY-DDC", "LCY-DDC", TransitMode.AIRPLANE, 0x38BDF8,
                60f, 300f, List.of(
                new TransitStop(2001L, "T1", 40L, "鲤城机场", -4000, 52, -7000, 20f),
                new TransitStop(2002L, "T3", 50L, "碧坪机场", 10000, 80, -10000, 20f)
        ));

        RailHopGeometry hop1 = new RailHopGeometry(1001L, 1002L, RailHopGeometry.FLAG_TRACED,
                new float[]{0, 40, 0, 100, 40, 300, 300, 40, 450, 500, 40, 500});
        RailHopGeometry hop2 = new RailHopGeometry(1002L, 1003L, RailHopGeometry.FLAG_TRACED | RailHopGeometry.FLAG_INVISIBLE_RAIL,
                new float[]{500, 40, 500, 750, 40, 350, 1000, 40, 0});
        RailHopGeometry hopAir = new RailHopGeometry(2001L, 2002L, RailHopGeometry.FLAG_DASHED_FALLBACK,
                new float[]{-4000, 52, -7000, 10000, 80, -10000});

        NavGraph withTge = new NavGraph(List.of(), List.of(), List.of(), List.of(line14, flight),
                List.of(hop1, hop2, hopAir), "test-tge0-v4");

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        NavGraphCodec.writeToGzip(withTge, baos);
        NavGraph reloaded = NavGraphCodec.loadFromGzip(new ByteArrayInputStream(baos.toByteArray()));

        assertEquals(3, reloaded.railHopGeometries().size(), "All 3 TGE0 hops must survive GZIP round-trip");
        RailHopGeometry r1 = reloaded.railHopGeometry(1001L, 1002L);
        assertNotNull(r1);
        assertTrue(r1.isTraced());
        assertFalse(r1.isDashedFallback());
        assertEquals(4, r1.pointCount());
        assertEquals(300.0, r1.z(1), 1e-3);

        RailHopGeometry r2 = reloaded.railHopGeometry(1002L, 1003L);
        assertNotNull(r2);
        assertTrue(r2.isTraced());
        assertTrue(r2.isInvisibleRail());

        RailHopGeometry rAir = reloaded.railHopGeometry(2001L, 2002L);
        assertNotNull(rAir);
        assertFalse(rAir.isTraced());
        assertTrue(rAir.isDashedFallback());

        // 3. Verify NavLeg.polylineXyz stays 3 stops while TransitGeometryResolver emits 6 dense curved points!
        NavLeg metroLeg = new NavLeg(NavLeg.LegKind.TRANSIT, TransitMode.METRO, 14L, 1001L, 1003L,
                "乘坐 14号线（地铁）", "鲤城站 上车 · 2 站至 心湖站", 0x00A878, 1414.0, 90.0, 2,
                null, null, List.of("航天湾北"),
                List.of(new double[]{0, 40, 0}, new double[]{500, 40, 500}, new double[]{1000, 40, 0}),
                List.of());
        NavLeg airLeg = new NavLeg(NavLeg.LegKind.TRANSIT, TransitMode.AIRPLANE, 88L, 2001L, 2002L,
                "乘坐 LCY-DDC（飞机）", "鲤城机场 上车", 0x38BDF8, 14300.0, 260.0, 1,
                null, null, List.of(),
                List.of(new double[]{-4000, 52, -7000}, new double[]{10000, 80, -10000}),
                List.of());

        assertEquals(3, metroLeg.polylineXyz().size(), "NavLeg.polylineXyz must keep stop list untouched for NavSession");

        NavRoute route = new NavRoute("推荐", "", 15714.0, 350.0, 1, List.of(metroLeg, airLeg), List.of());
        NavTextFormatter.BilingualLookup dict = NavTextFormatter.BilingualLookup.fromGraph(reloaded);
        TransitGeometryResolver.ObjectShareTransitPayload payload =
                TransitGeometryResolver.buildObjectSharePayload(reloaded, route, dict, false);

        assertEquals(2, payload.legPolylines().size());
        Map<String, Object> leg0Map = payload.legPolylines().get(0);
        assertEquals("TRANSIT", leg0Map.get("kind"));
        assertEquals("METRO", leg0Map.get("transitMode"));
        assertEquals(0x00A878, leg0Map.get("colorRgb"));
        assertEquals(Boolean.TRUE, leg0Map.get("traced"));
        assertEquals(Boolean.FALSE, leg0Map.get("dashed"));
        assertEquals("14号线 Line 14", leg0Map.get("label"));
        @SuppressWarnings("unchecked")
        List<double[]> denseMetroPts = (List<double[]>) leg0Map.get("points");
        assertEquals(6, denseMetroPts.size(), "Dense TGE0 metro polyline must stitch 4+3-1=6 curved points");

        Map<String, Object> leg1Map = payload.legPolylines().get(1);
        assertEquals("AIRPLANE", leg1Map.get("transitMode"));
        assertEquals(Boolean.FALSE, leg1Map.get("traced"));
        assertEquals(Boolean.TRUE, leg1Map.get("dashed"));

        assertEquals(2, payload.transitBadges().size());
        Map<String, Object> b0 = payload.transitBadges().get(0);
        assertEquals("14号线 Line 14", b0.get("label"));
        assertEquals("14号线", b0.get("shortLabel"));
        assertEquals(0x00A878, b0.get("colorRgb"));
        assertEquals(0, b0.get("legIndex"));
        assertEquals(14L, b0.get("routeId"));
    }

    /**
     * P1.2: Locked boarding station, off-route access-only replanning (never switching stations!),
     * missed-train roll-forward on same route/platform, no-remaining-service handling, route-filtered
     * LiveMtrBridge arrival selection, and client-authoritative push guard.
     */
    @Test
    void p12_lockedStationOffRouteReplanMissedTrainRollForwardAndClientAuthority() {
        StationExit lockExit = new StationExit(1, 100L, "桃源山北", "Doyuesai North", "E2",
                707, 66, -1696, 1, 5f, FareControl.GATED, "眷山湖路");
        StationExit alightExit = new StationExit(2, 200L, "心湖", "Sinwoo", "A1",
                2282, 62, -4853, 2, 5f, FareControl.GATED, "广渠道");

        NavLeg initialAccess = new NavLeg(NavLeg.LegKind.WALK, null, 0L, 0L, 0L,
                "步行至 桃源山北站 E2口", "经 眷山湖路", 0x38BDF8, 25.0, 6.0, 0,
                lockExit, null, List.of(),
                List.of(new double[]{725, 65, -1698}, new double[]{707, 66, -1696}),
                List.of(
                        new TurnInstruction(0, 725, 65, -1698, TurnAction.STRAIGHT, "眷山湖路", "出发", 0.0, 90f),
                        new TurnInstruction(1, 707, 66, -1696, TurnAction.ARRIVE, "桃源山北站 E2口", "到达进站口", 25.0, 90f)
                ));
        NavLeg lockedHsr = new NavLeg(NavLeg.LegKind.TRANSIT, TransitMode.HSR, 505L, 9001L, 9002L,
                "乘坐 京鲤高铁（高铁）", "桃源山北站 上车 · 2 站至 心湖站", 0xE11D48, 3500.0, 120.0, 2,
                lockExit, alightExit, List.of("航天湾北"),
                List.of(new double[]{707, 50, -1696}, new double[]{1500, 50, -3200}, new double[]{2282, 50, -4853}),
                List.of());
        NavLeg finalWalk = new NavLeg(NavLeg.LegKind.WALK, null, 0L, 0L, 0L,
                "步行前往 目的地", "步行前往 目的地", 0x38BDF8, 40.0, 10.0, 0,
                null, alightExit, List.of(),
                List.of(new double[]{2282, 62, -4853}, new double[]{2310, 62, -4830}),
                List.of(
                        new TurnInstruction(0, 2282, 62, -4853, TurnAction.STRAIGHT, "", "出发", 0.0, -45f),
                        new TurnInstruction(1, 2310, 62, -4830, TurnAction.ARRIVE, "目的地", "到达", 40.0, -45f)
                ));

        NavRoute route = new NavRoute("推荐 · 最快到达", "", 3565.0, 136.0, 0,
                List.of(initialAccess, lockedHsr, finalWalk), List.of());
        NavSession session = new NavSession(List.of(route), 0, NavPreferences.defaults(), HudStyle.STANDARD, "目的地", realGraph);

        // 1. Boarding station is locked from trip start!
        LockedTransitLeg locked = session.lockedTransitLeg();
        assertNotNull(locked);
        assertEquals(100L, locked.boardStationId());
        assertEquals(9001L, locked.boardPlatformId());
        assertEquals(505L, locked.routeId());

        // 2. Forced off-route BEFORE boarding -> replaces ONLY leg 0, NEVER changes locked station!
        boolean replaced = session.replanAccessLegToLockedStation(realGraph, 735, 65, -1695, false);
        assertTrue(replaced, "Off-route before boarding must replace access leg to locked station");
        assertEquals(100L, session.lockedTransitLeg().boardStationId(), "Locked station ID must NEVER change");
        assertEquals(505L, session.activeRoute().legs().get(1).routeId(), "Locked transit leg must remain untouched");
        assertEquals(9001L, session.activeRoute().legs().get(1).boardPlatformId());

        // 3. Client-owned local trip authority: 4Hz stale server push with different route MUST be ignored!
        NavPushReconciler.PushOutcome blocked = NavPushReconciler.reconcileServerPush(
                session, List.of(), true, true, 0, NavStage.DRIVING_DIRECT,
                true, HudStyle.STANDARD, HudStyle.MINIMAL, null, 2000L, true);
        assertTrue(blocked.ignoredByHotkeyGuard(), "Client-authoritative local trip must ignore stale server pushes");
        assertFalse(session.isPaused(), "Ignored server push must not mutate local session pause state");

        // 4. Enter station & wait on platform -> miss HSR train (countdown jumps 8s -> 420s)!
        session.update(707, 66, -1696, 0f, 0.5, false, null, null, null, 3000L);
        assertEquals(NavStage.ENTERING_STATION, session.lastSnapshot().stage());
        NavGuidanceSnapshot wait1 = session.update(707, 50, -1696, 0f, 0.0, false, null, null, 8, 4000L);
        assertEquals(NavStage.WAITING_PLATFORM, wait1.stage());
        assertEquals(0, session.missedTrainCount());

        // Train departs before player boards -> next departure on SAME route is in 420s!
        NavGuidanceSnapshot missedSnap = session.update(707, 50, -1696, 0f, 0.0, false, null, null, 420, 15_000L);
        assertEquals(NavStage.WAITING_PLATFORM, missedSnap.stage());
        assertEquals(1, session.missedTrainCount());
        assertTrue(session.hasMissedTrainNotice(15_000L));
        assertEquals(100L, session.lockedTransitLeg().boardStationId(), "Missing train must NEVER switch stations");
        assertTrue(missedSnap.primaryTextZh().contains("已错过上一班，已为您改导同站下一班"), missedSnap.primaryTextZh());
        assertTrue(missedSnap.secondaryTextZh().contains("420"), missedSnap.secondaryTextZh());
        String missedEn = NavTextFormatter.localizePrimaryText(
                missedSnap.stage(), missedSnap.action(), missedSnap.primaryTextZh(), missedSnap.secondaryTextZh(),
                0.0, session.activeRoute(), session.currentLegIndex(), "目的地", 0, lookup, false);
        assertTrue(missedEn.contains("Missed previous train"), missedEn);

        // 5. No remaining service -> informs user cleanly without switching stations!
        NavGuidanceSnapshot noSvc = session.update(707, 50, -1696, 0f, 0.0, false, null, null, -1, 30_000L);
        assertTrue(session.isLockedRouteNoRemainingService());
        assertEquals(100L, session.lockedTransitLeg().boardStationId());
        assertTrue(noSvc.primaryTextZh().contains("暂无后续班次"), noSvc.primaryTextZh());

        // 6. Board train -> off-route after boarding cannot change station -> alight clears lock to final walk!
        NavGuidanceSnapshot riding = session.update(1500, 50, -3200, 0f, 35.0, true, 505L, 9002L, null, 40_000L);
        assertEquals(NavStage.ON_BOARD, riding.stage());
        assertFalse(session.replanAccessLegToLockedStation(realGraph, 1500, 50, -3200, false),
                "Off-route after boarding must never replace legs or switch stations");

        NavGuidanceSnapshot alighted = session.update(2282, 62, -4853, 0f, 1.0, false, null, null, null, 50_000L);
        assertEquals(NavStage.WALKING_FROM_EXIT, alighted.stage());
        assertNull(session.lockedTransitLeg(), "Alighting final transit leg must clear locked transit state");

        // 7. LiveMtrBridge route-filtered arrival lookup ignores unrelated routes on same platform!
        long nowMs = 1_000_000L;
        List<LiveMtrBridge.ArrivalSample> samples = List.of(
                new LiveMtrBridge.ArrivalSample(999L, nowMs + 15_000L),  // unrelated route in 15s
                new LiveMtrBridge.ArrivalSample(505L, nowMs + 420_000L), // locked HSR route in 420s
                new LiveMtrBridge.ArrivalSample(505L, nowMs + 900_000L)
        );
        assertEquals(420, LiveMtrBridge.selectNextArrivalForRoute(samples, nowMs, 505L));
        assertNull(LiveMtrBridge.selectNextArrivalForRoute(samples, nowMs, 777L),
                "Missing service for route 777 must return null rather than another route's train");
    }

    /**
     * P1.3: WALK_PLUS_TRANSIT enum ordering, backward-compatible wire serialization (profile=WALK_ONLY +
     * profile_ex=WALK_PLUS_TRANSIT), old-server echo protection, persistence, and walking distance reduction.
     */
    @Test
    void p13_walkPlusTransitWireCompatPersistenceAndWalkReduction(@TempDir Path tempDir) throws Exception {
        // 1. Enum ordinals preserved, WALK_PLUS_TRANSIT appended LAST
        assertEquals(0, TravelProfile.DRIVE_ONLY.ordinal());
        assertEquals(1, TravelProfile.WALK_ONLY.ordinal());
        assertEquals(2, TravelProfile.DRIVE_PLUS_TRANSIT.ordinal());
        assertEquals(3, TravelProfile.WALK_PLUS_TRANSIT.ordinal());
        assertTrue(TravelProfile.WALK_PLUS_TRANSIT.isTransitProfile());
        assertTrue(NavPreferences.walkPlusTransit().allowsAnyTransitMode());

        // 2. Wire format: sends profile="WALK_ONLY" + profile_ex="WALK_PLUS_TRANSIT"
        NavPreferences wp = NavPreferences.walkPlusTransit().withAvoidAirplane(true);
        JsonObject encoded = NavStateCodec.encodePreferences(wp);
        assertEquals("WALK_ONLY", encoded.get("profile").getAsString(),
                "Legacy profile field must be safe WALK_ONLY for old 20261229-3 servers");
        assertEquals("WALK_PLUS_TRANSIT", encoded.get("profile_ex").getAsString());
        assertTrue(NavStateCodec.hasExtendedProfile(encoded));

        // New peer reads profile_ex first -> recovers WALK_PLUS_TRANSIT
        NavPreferences decodedNew = NavStateCodec.decodePreferences(encoded);
        assertEquals(wp, decodedNew);

        // Simulate old server stripping profile_ex and echoing only profile="WALK_ONLY" (or fallback DRIVE_PLUS_TRANSIT)
        JsonObject oldServerEcho = new JsonObject();
        oldServerEcho.addProperty("profile", "WALK_ONLY");
        oldServerEcho.addProperty("avoidAirplane", true);
        assertFalse(NavStateCodec.hasExtendedProfile(oldServerEcho));
        NavPreferences decodedOldEcho = NavStateCodec.decodePreferences(oldServerEcho);
        assertEquals(TravelProfile.WALK_ONLY, decodedOldEcho.profile());

        // Client MUST reject old-server echo lacking profile_ex so local WALK_PLUS_TRANSIT is NEVER clobbered!
        assertFalse(NavClientProtocolHelper.shouldAcceptServerPrefs(wp, decodedOldEcho, true, true, false, false),
                "Old server echo lacking profile_ex must NEVER overwrite local WALK_PLUS_TRANSIT");
        assertFalse(NavClientProtocolHelper.shouldAcceptServerPrefs(
                wp, NavPreferences.defaults(), true, true, false, false),
                "Old server DRIVE_PLUS_TRANSIT fallback must NEVER overwrite local WALK_PLUS_TRANSIT");

        // Local client.json persistence round-trip preserves WALK_PLUS_TRANSIT
        Path cfgFile = tempDir.resolve("client.json");
        ClientCacheConfig.defaults().withNavPreferences(wp).save(cfgFile);
        ClientCacheConfig reloadedCfg = ClientCacheConfig.load(cfgFile);
        assertEquals(TravelProfile.WALK_PLUS_TRANSIT, reloadedCfg.navPreferences().profile());
        assertTrue(reloadedCfg.navPreferences().avoidAirplane());

        // Chat command mirror
        var chatUpd = NavClientProtocolHelper.applyChatCommandToPreferences(
                "/nav mode walk_transit", NavPreferences.defaults(), TravelProfile.DRIVE_ONLY, HudStyle.STANDARD);
        assertTrue(chatUpd.changed());
        assertEquals(TravelProfile.WALK_PLUS_TRANSIT, chatUpd.preferences().profile());

        // 3. Real-world walk distance check: 眷山湖路主线 (721,64,-1678) -> 树园都会·市野路 (160,67,-66)
        //    WALK_PLUS_TRANSIT must have ZERO DRIVE legs and walk far less than WALK_ONLY!
        NavPlanResult walkOnly = NavRouter.plan(realGraph, 721, 64, -1678, 160.0, 67.0, -66.0,
                "市野路", NavPreferences.walkOnly());
        NavPlanResult walkTransit = NavRouter.plan(realGraph, 721, 64, -1678, 160.0, 67.0, -66.0,
                "市野路", NavPreferences.walkPlusTransit());
        assertTrue(walkOnly.ok() && walkTransit.ok(),
                "walkOnly=" + walkOnly.failureReasonZh() + " walkTransit=" + walkTransit.failureReasonZh());
        NavRoute wtRoute = walkTransit.routes().get(0);
        double wtWalkM = 0.0;
        boolean hasTransit = false;
        for (NavLeg leg : wtRoute.legs()) {
            assertNotEquals(NavLeg.LegKind.DRIVE, leg.kind(), "WALK_PLUS_TRANSIT must NEVER contain DRIVE legs");
            if (leg.kind() == NavLeg.LegKind.WALK) wtWalkM += leg.distanceM();
            if (leg.kind() == NavLeg.LegKind.TRANSIT) hasTransit = true;
        }
        assertTrue(hasTransit, "WALK_PLUS_TRANSIT must use transit on cross-district trips");
        assertTrue(wtWalkM < walkOnly.routes().get(0).totalDistanceM() * 0.35,
                "WALK_PLUS_TRANSIT must sharply reduce walking distance vs WALK_ONLY: wtWalk="
                        + wtWalkM + "m vs walkOnly=" + walkOnly.routes().get(0).totalDistanceM() + "m");

        // Also verify DRIVE_PLUS_TRANSIT succeeds wherever WALK_PLUS_TRANSIT succeeds (e.g. 鲤城 -> 光福大道)
        NavPlanResult lcGfDriveTransit = NavRouter.plan(realGraph, -3713, 47, -4340, 2387, 59, -5093,
                "光福大道", NavPreferences.defaults());
        assertTrue(lcGfDriveTransit.ok(),
                "DRIVE_PLUS_TRANSIT from 鲤城 to 光福大道 must succeed via transit: " + lcGfDriveTransit.failureReasonZh());
    }

    /**
     * Rendering & Copy Guard: 0 raw GL11 / RenderSystem in client UI canvases and 0 dev jargon in lang files.
     */
    @Test
    void renderingSafetyZeroRawGl11AndCleanLangFiles() throws Exception {
        for (String rel : new String[]{
                "src/client/java/ai/frankrail/nav/client/NavRouteMapCanvas.java",
                "src/client/java/ai/frankrail/nav/client/NavMainScreen.java",
                "src/client/java/ai/frankrail/nav/client/NavHudOverlay.java"
        }) {
            String src = Files.readString(Path.of(rel), StandardCharsets.UTF_8);
            assertFalse(src.contains("import org.lwjgl.opengl.GL11") || src.contains("GL11."),
                    rel + " must not import or invoke raw GL11");
            assertFalse(src.contains("import com.mojang.blaze3d.systems.RenderSystem") || src.contains("RenderSystem."),
                    rel + " must not import or invoke RenderSystem directly");
        }
        String enLang = Files.readString(Path.of("src/main/resources/assets/frankrail_nav/lang/en_us.json"), StandardCharsets.UTF_8);
        String zhLang = Files.readString(Path.of("src/main/resources/assets/frankrail_nav/lang/zh_cn.json"), StandardCharsets.UTF_8);
        for (String forbidden : new String[]{"TGE0", "FRNV", "ObjectShare", "y_unknown", "profile_ex", "polyline", "A*"}) {
            assertFalse(enLang.contains(forbidden), "en_us.json must not contain dev jargon: " + forbidden);
            assertFalse(zhLang.contains(forbidden), "zh_cn.json must not contain dev jargon: " + forbidden);
        }
    }

    /**
     * Real-world v4 graph verification (read-only against work/nav_recon/nav_graph_v4.bin.gz when present):
     * verifies TGE0 parsing, GZIP round-trip, zero RoadEdge.hasBrokenGeometry hits, curved rail display
     * polyline resolution + ObjectShare badges, and real v4 routing for all 4 profiles.
     */
    @Test
    void realV4GraphTge0RoundTripAndRoutingVerification() throws Exception {
        Path v4Path = Path.of("../work/nav_recon/nav_graph_v4.bin.gz").normalize();
        Assumptions.assumeTrue(Files.isRegularFile(v4Path), "Real nav_graph_v4.bin.gz not present; skipping");

        long t0 = System.nanoTime();
        NavGraph v4;
        try (InputStream in = Files.newInputStream(v4Path)) {
            v4 = NavGraphCodec.loadFromGzip(in);
        }
        long loadMs = (System.nanoTime() - t0) / 1_000_000L;
        assertNotNull(v4.versionHash());
        assertFalse(v4.versionHash().isBlank());
        assertTrue(v4.nodes().size() > 50_000, "Expected v4 node count > 50k, got " + v4.nodes().size());
        assertTrue(v4.edges().size() > 65_000, "Expected v4 edge count > 65k, got " + v4.edges().size());
        assertTrue(v4.railHopGeometries().size() > 1_500,
                "Expected v4 TGE0 hops > 1500, got " + v4.railHopGeometries().size());

        // 1. Zero RoadEdge.hasBrokenGeometry hits across all 70k+ v4 edges
        int brokenDrive = 0;
        int brokenWalk = 0;
        for (RoadEdge e : v4.edges()) {
            if (e.hasBrokenGeometry(true)) brokenDrive++;
            if (e.hasBrokenGeometry(false)) brokenWalk++;
        }
        assertEquals(0, brokenDrive, "v4 must have 0 broken driving edges");
        assertEquals(0, brokenWalk, "v4 must have 0 broken walking edges");

        // 2. Count traced vs dashed TGE0 hops and verify GZIP round-trip preserves exact counts
        int tracedCount = 0;
        int dashedCount = 0;
        int totalPts = 0;
        for (RailHopGeometry hop : v4.railHopGeometries()) {
            if (hop.isTraced()) tracedCount++;
            if (hop.isDashedFallback()) dashedCount++;
            totalPts += hop.pointCount();
        }
        assertTrue(tracedCount > 1_500, "Expected >1500 traced rail hops, got " + tracedCount);
        assertTrue(totalPts > 40_000, "Expected >40k TGE0 3D points, got " + totalPts);

        ByteArrayOutputStream rtOut = new ByteArrayOutputStream();
        NavGraphCodec.writeToGzip(v4, rtOut);
        NavGraph v4Rt = NavGraphCodec.loadFromGzip(new ByteArrayInputStream(rtOut.toByteArray()));
        assertEquals(v4.versionHash(), v4Rt.versionHash());
        assertEquals(v4.nodes().size(), v4Rt.nodes().size());
        assertEquals(v4.edges().size(), v4Rt.edges().size());
        assertEquals(v4.railHopGeometries().size(), v4Rt.railHopGeometries().size());
        RailHopGeometry sampleHop = v4.railHopGeometries().get(0);
        RailHopGeometry sampleRt = v4Rt.railHopGeometry(sampleHop.fromPlatformId(), sampleHop.toPlatformId());
        assertNotNull(sampleRt);
        assertEquals(sampleHop.flags(), sampleRt.flags());
        assertEquals(sampleHop.pointCount(), sampleRt.pointCount());

        // 3. Real v4 routing on 眷山湖路主线 (721,64,-1678) -> 古城快速路 under all 4 profiles
        List<SearchCandidate> gcTargets = NavSearch.search(v4, "古城快速路", 721, -1678, 5, TravelProfile.DRIVE_ONLY);
        assertFalse(gcTargets.isEmpty(), "古城快速路 must appear in v4 DRIVE_ONLY search");
        SearchCandidate gc0 = gcTargets.get(0);
        for (TravelProfile prof : TravelProfile.values()) {
            NavPlanResult res = NavRouter.plan(v4, 721, 64, -1678, gc0.x(), gc0.y(), gc0.z(),
                    gc0.titleZh(), NavPreferences.defaults().withProfile(prof));
            assertTrue(res.ok(), "v4 眷山湖路主线 -> 古城快速路 under " + prof + " failed: " + res.failureReasonZh());
            for (NavRoute r : res.routes()) {
                assertTrue(NavRouter.passesHardGeometryGate(r));
                assertNoUncappedWalkOrDriveChord(r, "v4 " + prof);
            }
        }

        // 4. Real v4 transit + TGE0 curved rail geometry verification:
        //    眷山湖路主线 (721,64,-1678) -> (1317.5,73,-4994.5) under DRIVE_PLUS_TRANSIT & WALK_PLUS_TRANSIT
        NavTextFormatter.BilingualLookup v4Lookup = NavTextFormatter.BilingualLookup.fromGraph(v4);
        int tracedTransitLegs = 0;
        for (TravelProfile prof : new TravelProfile[]{TravelProfile.DRIVE_PLUS_TRANSIT, TravelProfile.WALK_PLUS_TRANSIT}) {
            NavPlanResult res = NavRouter.plan(v4, 721, 64, -1678, 1317.5, 73.0, -4994.5,
                    "布罗街", NavPreferences.defaults().withProfile(prof));
            assertTrue(res.ok(), "v4 眷山湖路主线 -> 布罗街 under " + prof + " failed: " + res.failureReasonZh());
            NavRoute best = res.routes().get(0);
            assertTrue(NavRouter.passesHardGeometryGate(best));
            assertNoUncappedWalkOrDriveChord(best, "v4 transit " + prof);
            TransitGeometryResolver.ObjectShareTransitPayload payload =
                    TransitGeometryResolver.buildObjectSharePayload(v4, best, v4Lookup, false);
            assertFalse(payload.transitBadges().isEmpty(), "v4 transit route must emit ObjectShare transitBadges");
            for (int li = 0; li < best.legs().size(); li++) {
                NavLeg leg = best.legs().get(li);
                if (leg.kind() == NavLeg.LegKind.TRANSIT && leg.transitMode() != TransitMode.AIRPLANE) {
                    Map<String, Object> legMap = payload.legPolylines().get(li);
                    @SuppressWarnings("unchecked")
                    List<double[]> pts = (List<double[]>) legMap.get("points");
                    assertEquals(Boolean.TRUE, legMap.get("traced"),
                            "v4 rail leg must be TGE0-traced: " + leg.titleZh());
                    assertTrue(pts.size() > leg.polylineXyz().size(),
                            "v4 TGE0 rail polyline must be denser than stop list: "
                                    + pts.size() + " vs " + leg.polylineXyz().size());
                    tracedTransitLegs++;
                }
            }
        }
        assertTrue(tracedTransitLegs >= 3,
                "Expected >=3 TGE0-traced curved rail legs across DRIVE_PLUS_TRANSIT + WALK_PLUS_TRANSIT, got " + tracedTransitLegs);

        // 5. Rooftop (973.5, 103, -5321.5): known-Y refused, unknown-Y resolves street deck (~Y=63) cleanly
        NavPlanResult roofRefused = NavRouter.plan(v4, 721, 64, -1678, false,
                973.5, 103.0, -5321.5, false, "高楼屋顶", NavPreferences.driveOnly());
        assertFalse(roofRefused.ok(), "v4 known-Y rooftop must be refused");
        NavPlanResult roofMapTransit = NavRouter.plan(v4, 721, 64, -1678, false,
                973.5, 103.0, -5321.5, true, "地图点击", NavPreferences.defaults());
        assertTrue(roofMapTransit.ok(), "v4 unknown-Y map click at (973.5,103,-5321.5) must succeed under transit: " + roofMapTransit.failureReasonZh());
        assertNoUncappedWalkOrDriveChord(roofMapTransit.routes().get(0), "v4 unkY roof transit");
        NavLeg roofLastLeg = roofMapTransit.routes().get(0).legs().get(roofMapTransit.routes().get(0).legs().size() - 1);
        double[] roofEnd = roofLastLeg.polylineXyz().get(roofLastLeg.polylineXyz().size() - 1);
        assertTrue(roofEnd[1] < 85.0, "v4 unknown-Y click must resolve street deck, not Y=103 roof: " + roofEnd[1]);

        System.out.printf("[v4-verify] hash=%s loadMs=%d nodes=%d edges=%d exits=%d routes=%d tge0=%d (traced=%d dashed=%d pts=%d)%n",
                v4.versionHash(), loadMs, v4.nodes().size(), v4.edges().size(), v4.exits().size(),
                v4.transitRoutes().size(), v4.railHopGeometries().size(), tracedCount, dashedCount, totalPts);
    }

    private static void assertNoUncappedWalkOrDriveChord(NavRoute route, String ctx) {
        for (NavLeg leg : route.legs()) {
            if (leg.kind() == NavLeg.LegKind.TRANSIT) continue;
            List<double[]> poly = leg.polylineXyz();
            assertNotNull(poly);
            assertTrue(poly.size() >= 2, ctx + ": leg polyline empty");
            boolean isRoadBacked = leg.detailZh().startsWith("经 ")
                    || leg.detailZh().contains("沿地面道路")
                    || leg.detailZh().contains("沿步行通道");
            boolean isIndoorHub = leg.detailZh().startsWith("站内");
            if (poly.size() == 2 && !isRoadBacked && !isIndoorHub) {
                double[] a = poly.get(0);
                double[] b = poly.get(1);
                double h = Math.hypot(b[0] - a[0], b[2] - a[2]);
                double dy = Math.abs(b[1] - a[1]);
                boolean ok = (h <= NavRouter.MAX_ROAD_SNAP_M && dy <= NavRouter.MAX_SNAP_DY)
                        || (h <= 12.0 && dy <= 10.0);
                assertTrue(ok, ctx + ": uncapped 2-point chord h=" + h + "m dy=" + dy + " in " + leg.detailZh());
            }
        }
    }
}
