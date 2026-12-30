package ai.frankrail.nav.server;

import ai.frankrail.nav.core.FareControl;
import ai.frankrail.nav.core.NavGraph;
import ai.frankrail.nav.core.NavGraphCodec;
import ai.frankrail.nav.core.NavLeg;
import ai.frankrail.nav.core.NavRoute;
import ai.frankrail.nav.core.NavStage;
import ai.frankrail.nav.core.NavTextFormatter;
import ai.frankrail.nav.core.RoadLabelBuilder;
import ai.frankrail.nav.core.StationExit;
import ai.frankrail.nav.core.TransitMode;
import ai.frankrail.nav.core.TurnAction;
import ai.frankrail.nav.core.TurnInstruction;
import ai.frankrail.nav.net.ClientCacheConfig;
import ai.frankrail.nav.net.DiskCachePruner;
import ai.frankrail.nav.net.NavNetworking;
import ai.frankrail.nav.net.SyncProtocolHelper;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies:
 * 1) Bilingual 中 + EN road formatting (including 乡山道 -> Shiangsai Drv, deduplication, and RoadLabelBuilder output).
 * 2) Client-side EN vs ZH localization of route summaries, route labels, HUD turn prompts, and server-spawned 3D billboards.
 * 3) X,Z.zip tile sync handshake (request_sync must send client hash, never server hash), manifest parsing,
 *    9x9 + viewport request_regions selection, and non-deletion of valid/user-explored tiles by client pruning.
 */
final class BilingualAndSyncProtocolTest {

    @Test
    void bilingualRoadFormattingPairsDistinctNamesAndNeverDuplicates() {
        assertEquals("通南大道 Tonlaan Ave", NavTextFormatter.formatBilingualRoad("通南大道", "Tonlaan Ave"));
        assertEquals("市野路 Rural Drive", NavTextFormatter.formatBilingualRoad("市野路", "Rural Drive"));
        assertEquals("桃深潭道 Dosendae Ave", NavTextFormatter.formatBilingualRoad("桃深潭道", "Dosendae Ave"));
        assertEquals("龙门大道 LongMen Ave.", NavTextFormatter.formatBilingualRoad("龙门大道", "LongMen Ave."));
        // Official verified in-world sign override for 乡山道
        assertEquals("乡山道 Shiangsai Drv", NavTextFormatter.formatBilingualRoad("乡山道", "Xiangshan Ave"));
        assertEquals("乡山道 Shiangsai Drv", NavTextFormatter.formatBilingualRoad("乡山道", ""));
        // Deduplication when equal or already contained
        assertEquals("Main St", NavTextFormatter.formatBilingualRoad("Main St", "main st"));
        assertEquals("市野路 Rural Drive", NavTextFormatter.formatBilingualRoad("市野路 Rural Drive", "Rural Drive"));
        assertEquals("横桥路", NavTextFormatter.formatBilingualRoad("横桥路", ""));
        assertEquals("Only En Rd", NavTextFormatter.formatBilingualRoad("", "Only En Rd"));
        assertEquals("", NavTextFormatter.formatBilingualRoad("", ""));
    }

    @Test
    void realGraphProducesBilingualRoadLabelsAndEnrichesServerChineseText() throws Exception {
        Path graphPath = Path.of("src/main/resources/assets/frankrail_nav/data/nav_graph.bin.gz");
        assertTrue(Files.exists(graphPath));
        NavGraph graph;
        try (InputStream in = Files.newInputStream(graphPath)) {
            graph = NavGraphCodec.loadFromGzip(in);
        }

        NavTextFormatter.BilingualLookup lookup = NavTextFormatter.BilingualLookup.fromGraph(graph);
        assertEquals("市野路 Rural Drive", lookup.enrichRoadName("市野路"));
        assertEquals("通南大道 Tonlaan Ave", lookup.enrichRoadName("通南大道"));
        assertEquals("桃深潭道 Dosendae Ave", lookup.enrichRoadName("桃深潭道"));
        assertEquals("龙门大道 LongMen Ave.", lookup.enrichRoadName("龙门大道"));
        assertEquals("乡山道 Shiangsai Drv", lookup.enrichRoadName("乡山道"));

        // Verify RoadLabelBuilder ObjectShare anchors carry bilingual names
        List<Object[]> anchors = RoadLabelBuilder.buildShareAnchors(graph);
        boolean foundShiyelu = false;
        boolean foundTonlaan = false;
        boolean foundXiangshan = false;
        for (Object[] row : anchors) {
            String label = (String) row[3];
            if ("市野路 Rural Drive".equals(label)) foundShiyelu = true;
            if ("通南大道 Tonlaan Ave".equals(label)) foundTonlaan = true;
            if ("乡山道 Shiangsai Drv".equals(label)) foundXiangshan = true;
        }
        assertTrue(foundShiyelu, "Road labels must publish '市野路 Rural Drive'");
        assertTrue(foundTonlaan, "Road labels must publish '通南大道 Tonlaan Ave'");
        assertTrue(foundXiangshan, "Road labels must publish '乡山道 Shiangsai Drv'");
    }

    @Test
    void clientLocalizesServerChineseSummariesTurnsAnd3dBillboardsForEnUsAndZhCn() throws Exception {
        Path graphPath = Path.of("src/main/resources/assets/frankrail_nav/data/nav_graph.bin.gz");
        NavGraph graph;
        try (InputStream in = Files.newInputStream(graphPath)) {
            graph = NavGraphCodec.loadFromGzip(in);
        }
        NavTextFormatter.BilingualLookup lookup = NavTextFormatter.BilingualLookup.fromGraph(graph);

        NavLeg driveLeg = new NavLeg(
                NavLeg.LegKind.DRIVE, null, 0L, 0L, 0L,
                "驾车前往 桃深潭站", "经 桃深潭道", 0x06B6D4, 2100.0, 226.0, 0,
                null, null, List.of(),
                List.of(new double[]{0, 64, 0}, new double[]{100, 64, 0}),
                List.of(new TurnInstruction(0, 0, 64, 0, TurnAction.SLIGHT_LEFT, "乡山道", "进入 乡山道", 0.0, 0f))
        );
        NavRoute route = new NavRoute(
                "推荐 · 最快驾车", "约 3 分 46 秒 · 2.1 公里 · 经 桃深潭道",
                2100.0, 226.0, 0, List.of(driveLeg), List.of()
        );

        // 1. Summary localization (en_us vs zh_cn)
        String sumEn = NavTextFormatter.formatRouteSummary(route, lookup, false);
        assertEquals("~3m 46s · 2.1 km · via 桃深潭道 Dosendae Ave", sumEn);
        assertFalse(sumEn.contains("约 "), "English summary must not contain Chinese '约'");
        assertFalse(sumEn.contains("公里"), "English summary must not contain Chinese '公里'");
        assertFalse(sumEn.contains("经 "), "English summary must not contain Chinese '经'");

        String sumZh = NavTextFormatter.formatRouteSummary(route, lookup, true);
        assertEquals("约 3 分 46 秒 · 2.1 公里 · 经 桃深潭道 Dosendae Ave", sumZh);

        // 2. Route card label localization
        assertEquals("Fastest Drive", NavTextFormatter.formatRouteLabel(route, 0, false));
        assertEquals("推荐 · 最快驾车", NavTextFormatter.formatRouteLabel(route, 0, true));
        assertEquals("Drive Only", NavTextFormatter.formatRouteLabel(
                new NavRoute("纯地面驾车", "", 100, 10, 0, List.of(), List.of()), 2, false));

        // 3. HUD primary & secondary turn prompt localization (from running server's Chinese S2C_NAV_STATE!)
        String primEnNow = NavTextFormatter.localizePrimaryText(
                NavStage.DRIVING_DIRECT, TurnAction.SLIGHT_LEFT, "立即稍向左转 · 乡山道",
                6.0, route, "桃深潭站", 0, lookup, false);
        assertEquals("Bear left now · 乡山道 Shiangsai Drv", primEnNow);

        String primEnDist = NavTextFormatter.localizePrimaryText(
                NavStage.DRIVING_DIRECT, TurnAction.RIGHT, "前方 65m 右转 → 桃深潭道",
                65.0, route, "桃深潭站", 0, lookup, false);
        assertEquals("In 65m turn right → 桃深潭道 Dosendae Ave", primEnDist);

        String secEn = NavTextFormatter.localizeSecondaryText(
                NavStage.DRIVING_DIRECT, "进入 乡山道", route, "桃深潭站", null, lookup, false);
        assertEquals("Onto 乡山道 Shiangsai Drv", secEn);

        String primZhDist = NavTextFormatter.localizePrimaryText(
                NavStage.DRIVING_DIRECT, TurnAction.RIGHT, "前方 65m 右转 → 桃深潭道",
                65.0, route, "桃深潭站", 0, lookup, true);
        assertEquals("前方 65m 右转 → 桃深潭道 Dosendae Ave", primZhDist);

        // 4. Server-spawned 3D floating turn billboard & portal beacon localization
        String bbEn = NavTextFormatter.localize3dWorldText("↖ 6m 稍向左转 · 乡山道", lookup, false);
        assertEquals("↖ 6m Bear left · 乡山道 Shiangsai Drv", bbEn);

        String bbZh = NavTextFormatter.localize3dWorldText("↖ 6m 稍向左转 · 乡山道", lookup, true);
        assertEquals("↖ 6m 稍向左转 · 乡山道 Shiangsai Drv", bbZh);

        String destBeaconEn = NavTextFormatter.localize3dWorldText("目的地 · 桃深潭站", lookup, false);
        assertEquals("Destination · 桃深潭站 Dosendae", destBeaconEn);

        // Chevron glyphs stay untouched
        assertEquals("❯❯", NavTextFormatter.localize3dWorldText("❯❯", lookup, false));

        // 5. Transit stage localization
        StationExit entry = new StationExit(1, 1L, "鲤城", "Li City", "C1", 0, 64, 0, 0, 1f, FareControl.GATED, "");
        StationExit alight = new StationExit(2, 2L, "心湖", "Sinwoo", "A1", 100, 64, 0, 0, 1f, FareControl.GATED, "");
        NavLeg tLeg = new NavLeg(NavLeg.LegKind.TRANSIT, TransitMode.METRO, 14L, 1L, 2L,
                "乘坐 14号线（地铁）", "鲤城站 上车", 0x00A878, 5000, 240, 5, entry, alight, List.of(), List.of(), List.of());
        NavRoute tRoute = new NavRoute("推荐 · 最快到达", "", 5000, 240, 0, List.of(tLeg), List.of());
        String enterEn = NavTextFormatter.localizePrimaryText(
                NavStage.ENTERING_STATION, TurnAction.ENTER_STATION, "请从 鲤城站 C1口 刷卡过闸进站",
                12.0, tRoute, "心湖站", 5, lookup, false);
        assertTrue(enterEn.startsWith("Enter ") && enterEn.contains("Exit C1") && enterEn.contains("gates"), enterEn);
    }

    @Test
    void syncRequestSendsClientHashNotServerHashSoManifestAndTilesActuallyTransfer(@TempDir Path tempDir) throws Exception {
        // Set up real UnifiedSyncServer with manifest containing 9x9 + remote viewport regions
        Path serverCfg = tempDir.resolve("server_cfg");
        Path syncDir = serverCfg.resolve("sync");
        Path regionsDir = syncDir.resolve("regions");
        Files.createDirectories(regionsDir);

        byte[] fakeZip = new byte[64];
        fakeZip[0] = 'P'; fakeZip[1] = 'K'; fakeZip[2] = 3; fakeZip[3] = 4;
        String zipSha = NavNetworking.sha256Hex(fakeZip);

        JsonArray regions = new JsonArray();
        // Player vicinity (0,-1) & (-4,4) inside 9x9, plus distant viewport region (12,-9)
        int[][] coords = {{0, -1}, {-1, -1}, {-4, 4}, {12, -9}};
        for (int[] c : coords) {
            Files.write(regionsDir.resolve(c[0] + "," + c[1] + ".zip"), fakeZip);
            JsonObject ro = new JsonObject();
            ro.addProperty("rx", c[0]);
            ro.addProperty("rz", c[1]);
            ro.addProperty("sha256", zipSha);
            ro.addProperty("size", fakeZip.length);
            ro.addProperty("blob_key", "regions/" + c[0] + "," + c[1] + ".zip");
            regions.add(ro);
        }
        JsonObject manifestJson = new JsonObject();
        manifestJson.addProperty("version", 1);
        manifestJson.add("regions", regions);
        manifestJson.add("lods", new JsonArray());
        byte[] manifestBytes = NavNetworking.GSON.toJson(manifestJson).getBytes(StandardCharsets.UTF_8);
        Files.write(syncDir.resolve("region_manifest.json"), manifestBytes);

        UnifiedSyncServer server = new UnifiedSyncServer(serverCfg);
        server.reloadAssets();
        UUID playerId = UUID.randomUUID();
        NavNetworking.SyncHello hello = server.buildSyncHello(playerId, "world2");
        assertFalse(hello.manifestHash().isEmpty());

        // Regression test for exact root cause of 0 X,Z.zip:
        // buildSyncRequestCommand MUST send "" (client hash), NOT hello.manifestHash()!
        JsonObject req = SyncProtocolHelper.buildSyncRequestCommand(false, true, true, "client_graph", "old_manifest");
        assertEquals("", req.get("manifest_hash").getAsString(),
                "When needManifest=true, request_sync must send empty manifest_hash so server streams region_manifest.json!");
        assertNotEquals(hello.manifestHash(), req.get("manifest_hash").getAsString());

        // Verify server actually enqueues region_manifest.json when receiving this request
        server.handleSyncRequest(playerId, req);
        assertNotNull(server.loadBlobBytes("region_manifest.json"));

        // Verify client parses manifest regions & schedules BOTH viewport (12,-9) AND 9x9 (-4,4) tiles
        Map<String, SyncProtocolHelper.RegionEntry> parsed = SyncProtocolHelper.parseManifestRegions(manifestBytes);
        assertEquals(4, parsed.size());
        assertEquals("regions/0,-1.zip", parsed.get("0,-1").blobKey());

        Path voxelCache = tempDir.resolve("voxel_cache");
        Files.createDirectories(voxelCache);

        List<SyncProtocolHelper.RegionEntry> planned = SyncProtocolHelper.selectPriorityFetches(
                parsed, Set.of(), List.of(new int[]{12, -9}), voxelCache, 0, 0);
        assertEquals(4, planned.size(), "Should schedule viewport (12,-9) + all 3 9x9 tiles");
        assertEquals("regions/12,-9.zip", planned.get(0).blobKey(),
                "Viewport region from frankrail_nav:request_regions must be prioritized first");
        assertEquals("regions/0,-1.zip", planned.get(1).blobKey(),
                "Closest 9x9 player tile should come next");

        // Verify client DiskCachePruner policy NEVER deletes valid manifest tiles OR user-explored tiles!
        long now = 1_750_000_000_000L;
        Path manifestTile = voxelCache.resolve("0,-1.zip");
        Path userExploredTile = voxelCache.resolve("77,-88.zip"); // NOT in manifest!
        Files.write(manifestTile, fakeZip);
        Files.write(userExploredTile, fakeZip);
        Files.setLastModifiedTime(manifestTile, FileTime.fromMillis(now - 2 * 86_400_000L));
        Files.setLastModifiedTime(userExploredTile, FileTime.fromMillis(now - 2 * 86_400_000L));

        DiskCachePruner.PruneResult pruneRes = SyncProtocolHelper.pruneClientTileDir(
                voxelCache, ClientCacheConfig.defaults(), Set.of("0,-1"), now);
        assertEquals(0, pruneRes.totalDeleted(), "Fresh manifest & user-explored tiles must NOT be deleted");
        assertTrue(Files.exists(manifestTile), "Synced manifest tile must survive client prune");
        assertTrue(Files.exists(userExploredTile), "User-explored VoxelMap tile must survive client prune");
    }
}
