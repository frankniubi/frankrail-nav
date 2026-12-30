package ai.frankrail.nav.server;

import ai.frankrail.nav.client.NavTelemetryCollector;
import ai.frankrail.nav.core.*;
import ai.frankrail.nav.net.ClientCacheConfig;
import ai.frankrail.nav.net.RouteJudgeClient;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end integration tests for the complete live client <-> {@code nav-judge} AI + ML loop:
 * <ul>
 *   <li>{@link ClientCacheConfig#navJudgeUrl()} defaults, legacy JSON migration, and blank disable</li>
 *   <li>{@link RouteJudgeClient} exact {@code judge_engine.py} schema, timeouts, verdict filtering &amp; flagged non-exits</li>
 *   <li>{@link NavTelemetryCollector} emitting all 6 {@code ml_road_optimizer.py} event schemas &amp; async batching</li>
 *   <li>Conditional ETag + gzip {@code GET /api/ml-weights} -> {@link NavGraph#withMlWeights(MlWeightsOverlay)}</li>
 * </ul>
 */
final class LiveAiMlLoopTest {

    @Test
    void clientCacheConfigNavJudgeUrlDefaultsAndBlankDisables(@TempDir Path tempDir) throws Exception {
        // Legacy client.json missing navJudgeUrl key -> must default to production nav-judge URL
        Path legacyFile = tempDir.resolve("legacy_client.json");
        Files.writeString(legacyFile, "{\"mapLabelMode\":\"ROADS\",\"cacheExpireDays\":30}", StandardCharsets.UTF_8);
        ClientCacheConfig legacy = ClientCacheConfig.load(legacyFile);
        assertEquals(ClientCacheConfig.DEFAULT_NAV_JUDGE_URL, legacy.navJudgeUrl());
        assertEquals("https://mtrmap.mcbar.cc/nav-judge", legacy.navJudgeUrl());

        // Backward-compatible 11-arg constructor preserves default navJudgeUrl
        ClientCacheConfig elevenArg = new ClientCacheConfig(
                ClientCacheConfig.MODE_ROADS, 30, 256, 30,
                NavPreferences.defaults(), TravelProfile.DRIVE_ONLY, HudStyle.STANDARD,
                true, true, ClientCacheConfig.STRIP_MAP_TOP_HORIZONTAL, 15
        );
        assertEquals(ClientCacheConfig.DEFAULT_NAV_JUDGE_URL, elevenArg.navJudgeUrl());

        // Explicit blank "" disables RouteJudgeClient cleanly and persists across save/load
        Path disabledFile = tempDir.resolve("disabled_client.json");
        ClientCacheConfig disabled = ClientCacheConfig.defaults().withNavJudgeUrl("");
        disabled.save(disabledFile);
        ClientCacheConfig reloadedDisabled = ClientCacheConfig.load(disabledFile);
        assertEquals("", reloadedDisabled.navJudgeUrl());
        assertFalse(new RouteJudgeClient(reloadedDisabled.navJudgeUrl()).isEnabled());

        // Custom URL persists & reloads cleanly
        Path customFile = tempDir.resolve("custom_client.json");
        ClientCacheConfig custom = ClientCacheConfig.defaults().withNavJudgeUrl("http://127.0.0.1:18421/nav-judge");
        custom.save(customFile);
        assertEquals("http://127.0.0.1:18421/nav-judge", ClientCacheConfig.load(customFile).navJudgeUrl());
    }

    @Test
    void endToEndJudgeClientSchemaVerdictFilteringAndRuntimeFlaggedNonExit() throws Exception {
        assertEquals(Duration.ofSeconds(14), RouteJudgeClient.REQUEST_TIMEOUT);
        assertEquals(Duration.ofSeconds(5), RouteJudgeClient.FAST_REQUEST_TIMEOUT);

        AtomicReference<JsonObject> capturedJudgeReq = new AtomicReference<>();
        AtomicInteger callNum = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/nav-judge/api/judge", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            capturedJudgeReq.set(JsonParser.parseString(body).getAsJsonObject());
            int n = callNum.incrementAndGet();
            String resp;
            if (n == 1) {
                resp = """
                        {
                          "approved_indices": [1],
                          "rejected": [{"index": 0, "reason_zh": "该方案误用站内月台厅出口绕行。", "reason_en": "Detours via an indoor platform hall exit."}],
                          "flagged_non_exits": [{"station_id": 4521694476361415476, "exit_code": "A1", "category": "PLATFORM_HALL"}],
                          "cached": false,
                          "cache_tier": "llm",
                          "model": "claude-haiku-4-5",
                          "latency_ms": 6200.5
                        }
                        """;
            } else {
                resp = """
                        {
                          "approved_indices": [0, 1],
                          "rejected": [],
                          "flagged_non_exits": [],
                          "cached": false,
                          "cache_tier": "fallback_offline",
                          "degraded": true,
                          "latency_ms": 4.2
                        }
                        """;
            }
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/nav-judge";
            RouteJudgeClient client = new RouteJudgeClient(baseUrl);
            assertTrue(client.isEnabled());

            long shuyuanNorthId = 4521694476361415476L;
            StationExit badA1 = new StationExit(1, shuyuanNorthId, "树园北", "Shuyuan North", "A1",
                    10, 64, 10, 0, 1f, FareControl.GATED, "上行月台厅A");
            StationExit badE7 = new StationExit(2, shuyuanNorthId, "树园北", "Shuyuan North", "E7",
                    40, 64, 10, 1, 1f, FareControl.GATED, "转乘高速铁路");
            StationExit dongbinE2 = new StationExit(3, 900100L, "东滨", "Dongbin", "E2",
                    500, 64, 10, 2, 1f, FareControl.GATED, "东滨南路");

            // Candidate 0 (bogus): exits 树园北 via A1, walks, re-enters via E7
            NavRoute bogus = new NavRoute(
                    "方案 1", "10号线 → 2号线", 4650, 490, 1,
                    List.of(
                            new NavLeg(NavLeg.LegKind.TRANSIT, TransitMode.METRO, 10L, 101L, 102L,
                                    "乘坐 10号线（地铁）", "树园都会 上车 · 2 站至 树园北", 0x00A878,
                                    1800, 150, 2, null, badA1, List.of(), List.of(), List.of(),
                                    "1", 0, 34, 0, "树园北", "2"),
                            new NavLeg(NavLeg.LegKind.WALK, null, 0L, 0L, 0L,
                                    "步行换乘至 树园北站 E7口", "出站步行约 165m", 0x38BDF8,
                                    165, 140, 0, badE7, badA1, List.of(), List.of(), List.of()),
                            new NavLeg(NavLeg.LegKind.TRANSIT, TransitMode.METRO, 20L, 201L, 202L,
                                    "乘坐 2号线（地铁）", "树园北 上车 · 3 站至 东滨", 0x0EA5E9,
                                    2600, 180, 3, badE7, dongbinE2, List.of(), List.of(), List.of(),
                                    "3", 40, 48, 10, "东滨", "1")
                    ),
                    List.of()
            );

            // Candidate 1 (clean): direct in-station transfer at 树园北
            NavRoute clean = new NavRoute(
                    "方案 2", "10号线 → 2号线（站内换乘）", 4200, 310, 1,
                    List.of(
                            new NavLeg(NavLeg.LegKind.TRANSIT, TransitMode.METRO, 10L, 101L, 102L,
                                    "乘坐 10号线（地铁）", "树园都会 上车 · 2 站至 树园北", 0x00A878,
                                    1800, 150, 2, null, badA1, List.of(), List.of(), List.of(),
                                    "1", 0, 34, 0, "树园北", "2"),
                            new NavLeg(NavLeg.LegKind.TRANSIT, TransitMode.METRO, 20L, 201L, 202L,
                                    "乘坐 2号线（地铁）", "树园北 上车 · 3 站至 东滨", 0x0EA5E9,
                                    2400, 160, 3, badA1, dongbinE2, List.of(), List.of(), List.of(),
                                    "3", 40, 48, 10, "东滨", "1")
                    ),
                    List.of()
            );

            NavPreferences prefs = NavPreferences.defaults()
                    .withAvoidAirplane(true)
                    .withAvoidBoat(true);

            RouteJudgeClient.JudgeVerdict verdict = client.judgeRoutesAsync(
                    prefs, 22, 34, -172, true, "树园都会", 500, 64, 10, "东滨",
                    List.of(bogus, clean)
            ).join();

            // 1. Verify exact request schema alignment with judge_engine.py
            JsonObject req = capturedJudgeReq.get();
            assertNotNull(req);
            assertEquals("DRIVE_PLUS_TRANSIT", req.get("profile").getAsString());
            assertTrue(req.get("inside_start").getAsBoolean());
            JsonArray avoid = req.getAsJsonArray("avoid");
            assertEquals(2, avoid.size());
            assertEquals("AIRPLANE", avoid.get(0).getAsString());
            assertEquals("BOAT", avoid.get(1).getAsString());
            assertTrue(req.getAsJsonObject("origin").get("inside_station").getAsBoolean());
            assertEquals("东滨", req.getAsJsonObject("destination").get("label").getAsString());

            JsonArray cands = req.getAsJsonArray("candidates");
            assertEquals(2, cands.size());
            JsonArray bogusLegs = cands.get(0).getAsJsonObject().getAsJsonArray("legs");
            boolean sawExitStation = false;
            boolean sawEnterStation = false;
            for (JsonElement el : bogusLegs) {
                JsonObject lo = el.getAsJsonObject();
                assertTrue(lo.has("type") && lo.has("station_id") && lo.has("station")
                        && lo.has("exit_code") && lo.has("exit_label") && lo.has("line")
                        && lo.has("walk_m") && lo.has("eta_sec") && lo.has("summary"),
                        "Leg missing required judge_engine schema keys: " + lo);
                if ("exit_station".equals(lo.get("type").getAsString())
                        && "A1".equals(lo.get("exit_code").getAsString())) {
                    sawExitStation = true;
                }
                if ("enter_station".equals(lo.get("type").getAsString())
                        && "E7".equals(lo.get("exit_code").getAsString())) {
                    sawEnterStation = true;
                }
            }
            assertTrue(sawExitStation, "Outdoor transfer must expose exit_station A1 for judge_engine");
            assertTrue(sawEnterStation, "Outdoor transfer must expose enter_station E7 for judge_engine");

            JsonArray cleanLegs = cands.get(1).getAsJsonObject().getAsJsonArray("legs");
            boolean sawInStationTransfer = false;
            for (JsonElement el : cleanLegs) {
                if ("in_station_transfer".equals(el.getAsJsonObject().get("type").getAsString())) {
                    sawInStationTransfer = true;
                }
            }
            assertTrue(sawInStationTransfer, "Consecutive TRANSIT legs must emit in_station_transfer marker");

            // 2. Verify verdict parsing & route filtering
            assertTrue(verdict.applied());
            assertEquals(List.of(1), verdict.approvedIndices());
            assertTrue(verdict.rejectedReasons().containsKey(0));
            assertTrue(verdict.rejectedReasons().get(0).contains("月台厅"));
            assertEquals(1, verdict.flaggedExitDetails().size());
            assertEquals(shuyuanNorthId, verdict.flaggedExitDetails().get(0).stationId());
            assertEquals("A1", verdict.flaggedExitDetails().get(0).exitCode());
            assertEquals("PLATFORM_HALL", verdict.flaggedExitDetails().get(0).category());

            RouteJudgeClient.VerdictApplyResult applied =
                    RouteJudgeClient.applyVerdictToRoutes(List.of(bogus, clean), verdict);
            assertTrue(applied.filteredAny());
            assertEquals(1, applied.routes().size());
            assertSame(clean, applied.routes().get(0));
            assertTrue(applied.verifiedNewIndices().contains(0));

            // 3. Verify runtime ExitSemantics override applies flagged non-exit cleanly
            StationExit unknownEx = new StationExit(99, 77777L, "测试站", "Test", "Z9",
                    0, 64, 0, 0, 1f, FareControl.GATED, "测试口");
            ExitRole.ExitSemantics sem = ExitRole.ExitSemantics.FALLBACK_ONLY;
            assertEquals(ExitRole.STREET_EXIT, sem.roleOf(unknownEx));
            ExitRole.ExitSemantics updatedSem = sem.withOverrides(Map.of("77777:Z9", ExitRole.PLATFORM_HALL));
            assertEquals(ExitRole.PLATFORM_HALL, updatedSem.roleOf(unknownEx));

            // 4. Verify degraded fallback_offline fails open (applied=false)
            RouteJudgeClient.JudgeVerdict degraded = client.judgeRoutesAsync(
                    prefs, 22, 34, -172, true, "树园都会", 500, 64, 10, "东滨",
                    List.of(bogus, clean)
            ).join();
            assertFalse(degraded.applied());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void endToEndTelemetryCollectorEmitsAllSixMlOptimizerEventTypesAndFlushes() throws Exception {
        List<JsonObject> receivedBatches = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/nav-judge/api/telemetry", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            receivedBatches.add(JsonParser.parseString(body).getAsJsonObject());
            byte[] resp = "{\"ok\":true,\"accepted\":1}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/nav-judge";
            RouteJudgeClient client = new RouteJudgeClient(baseUrl);

            // Synthetic graph:
            // Component A: node 0 (0,64,0) -> node 1 (50,64,0) [edge 10], node 1 -> node 2 (100,64,0) [edge 11]
            // Component B (12m gap from node 2): node 3 (112,64,0) -> node 4 (180,64,0) [edge 12]
            // Station 5000 at (300, 64, 0) with exit E1 at (295, 64, 0) and two transit routes 701, 702
            NavNode n0 = new NavNode(0, 0, 64, 0, LayerKind.SURFACE);
            NavNode n1 = new NavNode(1, 50, 64, 0, LayerKind.SURFACE);
            NavNode n2 = new NavNode(2, 100, 64, 0, LayerKind.SURFACE);
            NavNode n3 = new NavNode(3, 112, 64, 0, LayerKind.SURFACE);
            NavNode n4 = new NavNode(4, 180, 64, 0, LayerKind.SURFACE);

            RoadEdge e10 = new RoadEdge(10, 0, 1, new float[]{0, 64, 0, 50, 64, 0},
                    50f, 6f, Passability.DRIVABLE_STANDARD, LayerKind.SURFACE, "flat_avenue", "一路", "Rd 1", false);
            RoadEdge e11 = new RoadEdge(11, 1, 2, new float[]{50, 64, 0, 100, 64, 0},
                    50f, 6f, Passability.DRIVABLE_STANDARD, LayerKind.SURFACE, "flat_avenue", "二路", "Rd 2", false);
            RoadEdge e12 = new RoadEdge(12, 3, 4, new float[]{112, 64, 0, 180, 64, 0},
                    68f, 6f, Passability.DRIVABLE_STANDARD, LayerKind.SURFACE, "flat_avenue", "三路", "Rd 3", false);

            StationExit stExit = new StationExit(1, 5000L, "测试枢纽", "Test Hub", "E1",
                    295, 64, 0, 4, 10f, FareControl.GATED, "三路");
            TransitStop stopA1 = new TransitStop(5001L, "1", 5000L, "测试枢纽", 300, 64, 0, 10.0f);
            TransitStop stopA2 = new TransitStop(6001L, "1", 6000L, "终点站", 1000, 64, 0, 10.0f);
            TransitStop stopB1 = new TransitStop(5002L, "2", 5000L, "测试枢纽", 302, 64, 2, 10.0f);
            TransitStop stopB2 = new TransitStop(7001L, "1", 7000L, "北站", 300, 64, -800, 10.0f);

            TransitRoute r1 = new TransitRoute(701L, "1号线", "Line 1", TransitMode.METRO, 0x00A878,
                    15.0f, 120.0f, List.of(stopA1, stopA2));
            TransitRoute r2 = new TransitRoute(702L, "2号线", "Line 2", TransitMode.METRO, 0x0EA5E9,
                    15.0f, 120.0f, List.of(stopB1, stopB2));

            NavGraph graph = new NavGraph(
                    List.of(n0, n1, n2, n3, n4),
                    List.of(e10, e11, e12),
                    List.of(stExit),
                    List.of(r1, r2),
                    "hash-tele-test"
            );

            NavRoute dummyRoute = new NavRoute("推荐", "一路", 180, 30, 0, List.of(), List.of());
            NavTelemetryCollector collector = new NavTelemetryCollector("testsession1");

            long t = 1_735_560_000_000L;
            // 1. route_selected_vs_abandoned (selected)
            collector.onTripStarted(dummyRoute, 0, 2, NavPreferences.driveOnly(), t);

            // 2. edge_traversal: drive cleanly along edge 10 (x=5 -> 45) then transition to edge 11 (x=55)
            for (int step = 0; step <= 8; step++) {
                t += 600L;
                collector.tick(graph, 5 + step * 5.0, 64, 0, 8.5, true, false, 0L, 0L,
                        true, false, false, NavStage.DRIVING_DIRECT, dummyRoute, 0, t);
            }
            t += 600L;
            collector.tick(graph, 55, 64, 0, 8.5, true, false, 0L, 0L,
                    true, false, false, NavStage.DRIVING_DIRECT, dummyRoute, 0, t);

            // 3. stuck_or_backtrack: stall (< 0.4 m/s) for >= 12s on edge 11 + explicit off-route reroute
            for (int s = 0; s < 24; s++) {
                t += 600L;
                collector.tick(graph, 60, 64, 0, 0.05, true, false, 0L, 0L,
                        true, false, false, NavStage.DRIVING_DIRECT, dummyRoute, 0, t);
            }
            collector.onOffRouteReroute(graph, 60, 64, 0, true, t + 100L);

            // Complete first trip, start and abandon second trip
            t += 1000L;
            collector.onTripArrived(t);
            t += 1000L;
            collector.onTripStarted(dummyRoute, 0, 1, NavPreferences.driveOnly(), t);
            t += 1000L;
            collector.onTripAbandoned(t, NavStage.DRIVING_DIRECT, dummyRoute, 0);

            // 4. offroad_gap_crossed DURING FREE DRIVING (navActive == false!) from node 2 (100,64,0) -> node 3 (112,64,0)
            t += 1000L;
            collector.tick(graph, 99, 64, 0, 7.0, true, false, 0L, 0L,
                    false, false, false, NavStage.ARRIVED, null, 0, t);
            t += 700L;
            collector.tick(graph, 106, 64, 0, 7.0, true, false, 0L, 0L,
                    false, false, false, NavStage.ARRIVED, null, 0, t);
            t += 700L;
            collector.tick(graph, 113, 64, 0, 7.0, true, false, 0L, 0L,
                    false, false, false, NavStage.ARRIVED, null, 0, t);

            // 5. station_exit_used: transition from outdoor point (240,64,0) into station 5000 (298,64,0)
            t += 1000L;
            collector.tick(graph, 240, 64, 0, 4.0, false, false, 0L, 0L,
                    false, false, false, NavStage.ARRIVED, null, 0, t);
            t += 1000L;
            collector.tick(graph, 298, 64, 0, 4.0, false, false, 0L, 0L,
                    false, false, false, NavStage.ARRIVED, null, 0, t);

            // 6. transfer_duration: ride route 701 -> alight at station 5000 -> board route 702 after 35s
            t += 1000L;
            collector.tick(graph, 300, 64, 0, 12.0, false, true, 701L, 5000L,
                    false, false, false, NavStage.ARRIVED, null, 0, t);
            t += 1000L;
            collector.tick(graph, 300, 64, 0, 2.0, false, false, 0L, 0L,
                    false, false, false, NavStage.ARRIVED, null, 0, t);
            t += 35_000L;
            collector.tick(graph, 302, 64, 2, 10.0, false, true, 702L, 5000L,
                    false, false, false, NavStage.ARRIVED, null, 0, t);

            assertTrue(collector.bufferedCount() <= NavTelemetryCollector.MAX_BUFFER_SIZE);
            assertTrue(collector.bufferedCount() >= 6, "Expected >= 6 buffered events, got " + collector.bufferedCount());

            collector.flushNow(client, "hash-tele-test", t + 100L);
            assertEquals(0, collector.bufferedCount(), "Buffer must empty after flushNow");

            // Wait briefly for async HTTP send to complete
            long deadline = System.currentTimeMillis() + 3000L;
            while (receivedBatches.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(25L);
            }
            assertFalse(receivedBatches.isEmpty(), "Telemetry HTTP POST must reach server");

            Set<String> seenTypes = new HashSet<>();
            List<JsonObject> allEvents = new ArrayList<>();
            for (JsonObject batch : receivedBatches) {
                assertEquals("hash-tele-test", batch.get("graph_hash").getAsString());
                for (JsonElement el : batch.getAsJsonArray("events")) {
                    JsonObject ev = el.getAsJsonObject();
                    seenTypes.add(ev.get("type").getAsString());
                    allEvents.add(ev);
                }
            }

            assertTrue(seenTypes.contains("route_selected_vs_abandoned"), "Missing route_selected_vs_abandoned: " + seenTypes);
            assertTrue(seenTypes.contains("edge_traversal"), "Missing edge_traversal: " + seenTypes);
            assertTrue(seenTypes.contains("stuck_or_backtrack"), "Missing stuck_or_backtrack: " + seenTypes);
            assertTrue(seenTypes.contains("offroad_gap_crossed"), "Missing offroad_gap_crossed: " + seenTypes);
            assertTrue(seenTypes.contains("station_exit_used"), "Missing station_exit_used: " + seenTypes);
            assertTrue(seenTypes.contains("transfer_duration"), "Missing transfer_duration: " + seenTypes);

            // Spot-check exact ml_road_optimizer.py keys on key events
            JsonObject gapEv = allEvents.stream().filter(e -> "offroad_gap_crossed".equals(e.get("type").getAsString())).findFirst().orElseThrow();
            assertTrue(gapEv.has("from_node") && gapEv.has("to_node") && gapEv.has("start_xyz")
                    && gapEv.has("end_xyz") && gapEv.has("dist_m") && gapEv.has("dy") && gapEv.has("max_grade"));
            assertEquals("DRIVE", gapEv.get("mode").getAsString());

            JsonObject exitEv = allEvents.stream().filter(e -> "station_exit_used".equals(e.get("type").getAsString())).findFirst().orElseThrow();
            assertEquals(5000L, exitEv.get("station_id").getAsLong());
            assertEquals("E1", exitEv.get("exit_code").getAsString());
            assertTrue(exitEv.get("usable").getAsBoolean());
            assertTrue(exitEv.get("succeeded").getAsBoolean());

            JsonObject xferEv = allEvents.stream().filter(e -> "transfer_duration".equals(e.get("type").getAsString())).findFirst().orElseThrow();
            assertEquals(5000L, xferEv.get("from_station_id").getAsLong());
            assertEquals(5000L, xferEv.get("to_station_id").getAsLong());
            assertEquals(35.0, xferEv.get("duration_sec").getAsDouble(), 0.5);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void endToEndMlWeightsSyncGzipEtag304AndApplyToNavGraph() throws Exception {
        String etagVal = "W/\"ml-v4-67af41028feb274b\"";
        String liveFormatJson = """
                {
                  "version": 4,
                  "graph_hash": "test-live-ml",
                  "updated_at": 1767090000,
                  "edge_penalties": {"10": 12.0},
                  "quarantined_edges": [10],
                  "exit_scores": {"4521694476361415476:A1": 0.005, "4521694476361415476:E2": 0.9412},
                  "transfer_sec": {"5000->5000": 48.5},
                  "learned_bridges": [
                    {
                      "from_node": 2,
                      "to_node": 3,
                      "mode": "DRIVE",
                      "length_m": 10.0,
                      "passability": 0,
                      "max_grade": 0.05,
                      "passes": 4,
                      "start_xyz": [200.0, 64.0, 0.0],
                      "end_xyz": [210.0, 64.0, 0.0]
                    }
                  ],
                  "model_stats": {"total_events": 12, "tracked_edges": 1, "verified_bridges": 1}
                }
                """;

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/nav-judge/api/ml-weights", ex -> {
            String inm = ex.getRequestHeaders().getFirst("If-None-Match");
            if (etagVal.equals(inm)) {
                ex.getResponseHeaders().set("ETag", etagVal);
                ex.sendResponseHeaders(304, -1);
                ex.close();
                return;
            }
            byte[] gz = gzip(liveFormatJson.getBytes(StandardCharsets.UTF_8));
            ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            ex.getResponseHeaders().set("Content-Encoding", "gzip");
            ex.getResponseHeaders().set("ETag", etagVal);
            ex.sendResponseHeaders(200, gz.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(gz);
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/nav-judge";
            RouteJudgeClient client = new RouteJudgeClient(baseUrl);

            // 1. First sync returns 200 gzipped JSON + weak ETag
            RouteJudgeClient.MlWeightsSyncResult r1 = client.fetchMlWeightsAsync("").join();
            assertTrue(r1.updated());
            assertFalse(r1.notModified());
            assertEquals(etagVal, r1.etag());
            assertTrue(r1.overlay().isEdgeQuarantined(10));
            assertEquals(0.005, r1.overlay().exitUsabilityScore(4521694476361415476L, "A1"), 1e-4);
            assertEquals(48.5, r1.overlay().transferSecOrDefault(5000L, 5000L, 90.0), 1e-4);
            assertEquals(1, r1.overlay().learnedBridges().size());

            // 2. Apply via NavGraph.withMlWeights(...) and verify routing immediately respects quarantine + bridge
            NavNode n0 = new NavNode(0, 0, 64, 0, LayerKind.SURFACE);
            NavNode n1 = new NavNode(1, 100, 64, 30, LayerKind.SURFACE);
            NavNode n2 = new NavNode(2, 200, 64, 0, LayerKind.SURFACE);
            NavNode n3 = new NavNode(3, 210, 64, 0, LayerKind.SURFACE);
            NavNode n4 = new NavNode(4, 350, 64, 0, LayerKind.SURFACE);
            RoadEdge direct = new RoadEdge(10, 0, 2, new float[]{0, 64, 0, 200, 64, 0},
                    200f, 8f, Passability.DRIVABLE_STANDARD, LayerKind.SURFACE, "flat_avenue", "旧路", "Old Rd", false);
            RoadEdge altA = new RoadEdge(11, 0, 1, new float[]{0, 64, 0, 100, 64, 30},
                    105f, 8f, Passability.DRIVABLE_STANDARD, LayerKind.SURFACE, "flat_avenue", "新路", "New Rd", false);
            RoadEdge altB = new RoadEdge(12, 1, 2, new float[]{100, 64, 30, 200, 64, 0},
                    105f, 8f, Passability.DRIVABLE_STANDARD, LayerKind.SURFACE, "flat_avenue", "新路", "New Rd", false);
            RoadEdge isl = new RoadEdge(13, 3, 4, new float[]{210, 64, 0, 350, 64, 0},
                    140f, 8f, Passability.DRIVABLE_STANDARD, LayerKind.SURFACE, "flat_avenue", "东岛路", "Island Rd", false);

            NavGraph base = new NavGraph(List.of(n0, n1, n2, n3, n4), List.of(direct, altA, altB, isl),
                    List.of(), List.of(), "test-live-ml");
            NavGraph appliedGraph = base.withMlWeights(r1.overlay());

            NavPlanResult res = NavRouter.plan(appliedGraph, 0, 64, 0, 350, 64, 0, "东岛", NavPreferences.driveOnly());
            assertTrue(res.ok(), "Graph with synced ML weights must bridge 2<->3 and avoid quarantined edge 10");
            assertTrue(res.routes().get(0).summaryZh().contains("新路"), res.routes().get(0).summaryZh());

            // 3. Second sync with ETag gets 304 Not Modified cleanly
            RouteJudgeClient.MlWeightsSyncResult r2 = client.fetchMlWeightsAsync(r1.etag()).join();
            assertFalse(r2.updated());
            assertTrue(r2.notModified());
            assertEquals(etagVal, r2.etag());
        } finally {
            server.stop(0);
        }
    }

    private static byte[] gzip(byte[] raw) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(baos)) {
            gz.write(raw);
        }
        return baos.toByteArray();
    }
}
