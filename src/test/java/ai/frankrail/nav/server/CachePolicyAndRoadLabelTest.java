package ai.frankrail.nav.server;

import ai.frankrail.nav.core.NavGraph;
import ai.frankrail.nav.core.NavGraphCodec;
import ai.frankrail.nav.core.RoadLabelBuilder;
import ai.frankrail.nav.net.ClientCacheConfig;
import ai.frankrail.nav.net.DiskCachePruner;
import ai.frankrail.nav.net.NavNetworking;
import ai.frankrail.nav.net.TileNotificationQueue;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies client cache expiration/quota LRU, old nav_graph auto-deletion,
 * 2-regions/tick notification throttling, road label anchor generation against the real
 * {@code nav_graph.bin.gz}, and zh_cn/en_us lang file key alignment.
 */
final class CachePolicyAndRoadLabelTest {

    private static final String[] FORBIDDEN_UI_TERMS = {
            "ObjectShare", "BufferBuilder", "jemalloc", "NBT", "JSON", "API", "SQL", "LRU"
    };

    @Test
    void clientCacheConfigPersistsCyclesAndNormalizesMapLabelMode(@TempDir Path tempDir) throws Exception {
        Path cfgFile = tempDir.resolve("client.json");
        ClientCacheConfig def = ClientCacheConfig.load(cfgFile);
        assertEquals(ClientCacheConfig.MODE_ROADS, def.mapLabelMode());
        assertEquals(30, def.cacheExpireDays());
        assertEquals(256, def.maxTileCacheMb());
        assertEquals(30, def.maxHistoryEntries());
        assertTrue(Files.isRegularFile(cfgFile), "Default client.json should be created on first load");

        // Cycle presets: 30 -> 90 -> 0 -> 7 -> 14 -> 30
        ClientCacheConfig c1 = def.cycleExpireDays();
        assertEquals(90, c1.cacheExpireDays());
        assertEquals(0, c1.cycleExpireDays().cacheExpireDays());
        assertEquals(7, c1.cycleExpireDays().cycleExpireDays().cacheExpireDays());

        // Cycle MB quota: 256 -> 512 -> 0 -> 64 -> 128 -> 256
        ClientCacheConfig q1 = def.cycleMaxTileCacheMb();
        assertEquals(512, q1.maxTileCacheMb());
        assertEquals(0, q1.cycleMaxTileCacheMb().maxTileCacheMb());
        assertEquals(64, q1.cycleMaxTileCacheMb().cycleMaxTileCacheMb().maxTileCacheMb());

        // Normalize label modes
        assertEquals(ClientCacheConfig.MODE_NONE, ClientCacheConfig.normalizeMapLabelMode("none"));
        assertEquals(ClientCacheConfig.MODE_NONE, ClientCacheConfig.normalizeMapLabelMode("OFF"));
        assertEquals(ClientCacheConfig.MODE_NONE, ClientCacheConfig.normalizeMapLabelMode("不显示"));
        assertEquals(ClientCacheConfig.MODE_ROADS, ClientCacheConfig.normalizeMapLabelMode("roads"));
        assertEquals(ClientCacheConfig.MODE_ROADS, ClientCacheConfig.normalizeMapLabelMode("unknown"));

        // Persist and reload
        ClientCacheConfig custom = def.withMapLabelMode("NONE").withCacheExpireDays(14).withMaxTileCacheMb(128).withMaxHistoryEntries(20);
        custom.save(cfgFile);
        ClientCacheConfig reloaded = ClientCacheConfig.load(cfgFile);
        assertEquals(custom, reloaded);
    }

    @Test
    void oldNavGraphAutoDeletionAlwaysKeepsAtMostOneGraph(@TempDir Path tempDir) throws Exception {
        Path cacheDir = tempDir.resolve("cache");
        Files.createDirectories(cacheDir);

        Path g1 = cacheDir.resolve("nav_graph_aaaa1111.bin.gz");
        Path g2 = cacheDir.resolve("nav_graph_bbbb2222.bin.gz");
        Path g3 = cacheDir.resolve("nav_graph_cccc3333.bin.gz");
        Path tmp = cacheDir.resolve("nav_graph_dddd4444.bin.gz.tmp.12345678");
        Path ptr = cacheDir.resolve("latest_graph_hash.txt");

        Files.write(g1, new byte[]{1, 2, 3});
        Files.write(g2, new byte[]{4, 5, 6});
        Files.write(g3, new byte[]{7, 8, 9});
        Files.write(tmp, new byte[]{0});
        Files.writeString(ptr, "cccc3333", StandardCharsets.UTF_8);

        int removed = DiskCachePruner.pruneOldNavGraphs(cacheDir, g3);
        assertEquals(3, removed, "Should remove 2 older graphs + 1 temp artifact");
        assertFalse(Files.exists(g1));
        assertFalse(Files.exists(g2));
        assertFalse(Files.exists(tmp));
        assertTrue(Files.exists(g3), "Active newest nav graph must be kept");
        assertTrue(Files.exists(ptr), "latest_graph_hash.txt pointer must be preserved");
    }

    @Test
    void clientTilePrunerEnforcesTtlLruOrphansAndProtectsPlayerVicinity(@TempDir Path tempDir) throws Exception {
        long now = 1_750_000_000_000L;
        long dayMs = 86_400_000L;

        Path tProtectedOld = tempDir.resolve("0,0.zip"); // old, but inside player vicinity -> MUST KEEP!
        Path tExpired = tempDir.resolve("5,5.zip");      // 40 days old -> EXPIRED
        Path tLruOld = tempDir.resolve("6,6.zip");       // 15 days old -> EVICTED BY LRU
        Path tLruMid = tempDir.resolve("7,7.zip");       // 5 days old -> KEPT
        Path tNewest = tempDir.resolve("8,8.zip");       // 1 day old -> KEPT
        Path tOrphan = tempDir.resolve("99,99.zip");     // not in manifest -> ORPHAN DELETED
        Path tPending = tempDir.resolve("3,3.zip.pending");

        byte[] chunk = new byte[5000];
        for (Path p : List.of(tProtectedOld, tExpired, tLruOld, tLruMid, tNewest, tOrphan, tPending)) {
            Files.write(p, chunk);
        }
        Files.setLastModifiedTime(tProtectedOld, FileTime.fromMillis(now - 60 * dayMs));
        Files.setLastModifiedTime(tExpired, FileTime.fromMillis(now - 40 * dayMs));
        Files.setLastModifiedTime(tLruOld, FileTime.fromMillis(now - 15 * dayMs));
        Files.setLastModifiedTime(tLruMid, FileTime.fromMillis(now - 5 * dayMs));
        Files.setLastModifiedTime(tNewest, FileTime.fromMillis(now - 1 * dayMs));
        Files.setLastModifiedTime(tOrphan, FileTime.fromMillis(now - 1 * dayMs));

        Set<String> manifestKeys = Set.of("0,0", "5,5", "6,6", "7,7", "8,8");
        Set<String> protectedKeys = Set.of("0,0");

        // Budget 16,000 bytes allows 3 x 5,000 = 15,000 bytes (protected 0,0 + 7,7 + 8,8 -> evicts 6,6 by LRU!)
        DiskCachePruner.PruneResult res = DiskCachePruner.pruneTileDirectoryBytes(
                tempDir, 30, 16_000L, manifestKeys, protectedKeys, now);

        assertEquals(1, res.deletedTemp());
        assertEquals(1, res.deletedOrphans());
        assertEquals(1, res.deletedExpired());
        assertEquals(1, res.deletedLru());
        assertEquals(3, res.remainingRegionFiles());

        assertTrue(Files.exists(tProtectedOld), "Player vicinity tile must be protected from TTL & LRU");
        assertTrue(Files.exists(tLruMid));
        assertTrue(Files.exists(tNewest));
        assertFalse(Files.exists(tExpired));
        assertFalse(Files.exists(tLruOld));
        assertFalse(Files.exists(tOrphan));
        assertFalse(Files.exists(tPending));

        // Explicit [清理缓存] removes remaining region tiles cleanly
        DiskCachePruner.PruneResult cleared = DiskCachePruner.clearTileDirectory(tempDir);
        assertEquals(3, cleared.totalDeleted());
        assertEquals(0, DiskCachePruner.countRegionFiles(tempDir));
    }

    @Test
    void tileNotificationQueueThrottlesToAtMostTwoRegionsPerTickAndDeduplicates() {
        TileNotificationQueue queue = new TileNotificationQueue();
        // Enqueue 7 distinct regions + duplicates + multiple LOD refreshes
        for (int i = 0; i < 7; i++) {
            queue.enqueueRegion(i, -i);
            queue.enqueueRegion(i, -i); // duplicate must coalesce
        }
        queue.enqueueLodRefresh();
        queue.enqueueLodRefresh();

        assertEquals(7, queue.pendingRegionCount());
        assertTrue(queue.isLodRefreshPending());

        List<int[]> received = new ArrayList<>();
        int tick1 = queue.drainForTick(TileNotificationQueue.MAX_REGIONS_PER_TICK, received::add);
        assertEquals(2, tick1);
        assertEquals(2, received.size());

        int tick2 = queue.drainForTick(TileNotificationQueue.MAX_REGIONS_PER_TICK, received::add);
        assertEquals(2, tick2);

        int tick3 = queue.drainForTick(TileNotificationQueue.MAX_REGIONS_PER_TICK, received::add);
        assertEquals(2, tick3);

        // Tick 4 drains last 1 region + 1 coalesced null LOD notification
        int tick4 = queue.drainForTick(TileNotificationQueue.MAX_REGIONS_PER_TICK, received::add);
        assertEquals(1, tick4);
        assertEquals(8, received.size(), "7 unique regions + 1 coalesced null LOD refresh");
        assertNull(received.get(7), "Coalesced LOD refresh must emit null once");

        // Tick 5 has nothing left
        assertEquals(0, queue.drainForTick(TileNotificationQueue.MAX_REGIONS_PER_TICK, received::add));
    }

    @Test
    void roadLabelBuilderProducesCleanSpacedTieredAnchorsFromRealWorldGraph() throws Exception {
        Path graphPath = Path.of("src/main/resources/assets/frankrail_nav/data/nav_graph.bin.gz");
        assertTrue(Files.exists(graphPath));
        NavGraph graph;
        try (InputStream in = Files.newInputStream(graphPath)) {
            graph = NavGraphCodec.loadFromGzip(in);
        }

        long t0 = System.nanoTime();
        List<Object[]> packed = RoadLabelBuilder.buildShareAnchors(graph);
        double elapsedMs = (System.nanoTime() - t0) / 1_000_000.0;

        assertFalse(packed.isEmpty(), "Real world graph must produce road label anchors");
        assertTrue(packed.size() >= 400 && packed.size() <= 4000,
                "Expected deduplicated anchor count between 400 and 4000, got " + packed.size());
        assertTrue(elapsedMs < 350.0, "Road label anchor precomputation should be fast, took " + elapsedMs + " ms");

        int[] tierCounts = new int[3];
        Map<String, List<double[]>> byName = new HashMap<>();
        boolean sawLongmenTier0 = false;
        boolean sawGuchengTier0 = false;

        for (Object[] row : packed) {
            assertEquals(6, row.length, "Each road anchor must be Object[6]");
            assertInstanceOf(Double.class, row[0]);
            assertInstanceOf(Double.class, row[1]);
            assertInstanceOf(Double.class, row[2]);
            assertInstanceOf(String.class, row[3]);
            assertInstanceOf(Integer.class, row[4]);
            assertInstanceOf(Float.class, row[5]);

            double x = (Double) row[0];
            double z = (Double) row[2];
            String name = (String) row[3];
            int tier = (Integer) row[4];
            float heading = (Float) row[5];

            assertTrue(Double.isFinite(x) && Double.isFinite(z));
            assertFalse(name.isBlank(), "Unnamed roads must be skipped");
            assertTrue(tier >= 0 && tier <= 2, "Tier must be 0, 1, or 2");
            assertTrue(heading >= 0.0f && heading < 180.0f);
            tierCounts[tier]++;

            if (name.startsWith("龙门大道") && name.contains("LongMen") && tier == 0) sawLongmenTier0 = true;
            if (name.startsWith("古城快速路") && name.contains("Middle Highway") && tier == 0) sawGuchengTier0 = true;

            byName.computeIfAbsent(name, k -> new ArrayList<>()).add(new double[]{x, z});
        }

        assertTrue(tierCounts[0] > 50, "Must have tier 0 highways/expressways/major avenues");
        assertTrue(tierCounts[1] > 50, "Must have tier 1 avenues/bridges/named roads");
        assertTrue(tierCounts[2] > 20, "Must have tier 2 local streets");
        assertTrue(sawLongmenTier0, "龙门大道 must be classified as Tier 0 major avenue");
        assertTrue(sawGuchengTier0, "古城快速路 must be classified as Tier 0 expressway");

        // Verify strict >= 300m deduplication between any two anchors sharing the same road name
        for (Map.Entry<String, List<double[]>> en : byName.entrySet()) {
            List<double[]> pts = en.getValue();
            for (int i = 0; i < pts.size(); i++) {
                for (int j = i + 1; j < pts.size(); j++) {
                    double dist = Math.hypot(pts.get(i)[0] - pts.get(j)[0], pts.get(i)[1] - pts.get(j)[1]);
                    assertTrue(dist >= RoadLabelBuilder.MIN_SAME_ROAD_SPACING_M - 1e-3,
                            "Road '" + en.getKey() + "' has duplicate anchors too close (" + dist + "m)");
                }
            }
        }
    }

    @Test
    void langFilesAre100PercentKeyAlignedAndUseNaturalPlayerCopy() throws Exception {
        Path zhPath = Path.of("src/main/resources/assets/frankrail_nav/lang/zh_cn.json");
        Path enPath = Path.of("src/main/resources/assets/frankrail_nav/lang/en_us.json");
        JsonObject zh = NavNetworking.parseJsonObject(Files.readString(zhPath, StandardCharsets.UTF_8));
        JsonObject en = NavNetworking.parseJsonObject(Files.readString(enPath, StandardCharsets.UTF_8));

        assertEquals(zh.keySet(), en.keySet(), "zh_cn.json and en_us.json must have identical key sets");
        assertTrue(zh.has("screen.frankrail_nav.labels.roads"));
        assertTrue(zh.has("screen.frankrail_nav.labels.none"));
        assertTrue(zh.has("screen.frankrail_nav.cache.clear"));

        for (String key : zh.keySet()) {
            String zVal = zh.get(key).getAsString();
            String eVal = en.get(key).getAsString();
            for (String bad : FORBIDDEN_UI_TERMS) {
                assertFalse(zVal.contains(bad), "zh_cn.json key " + key + " leaks internal term: " + zVal);
                assertFalse(eVal.contains(bad), "en_us.json key " + key + " leaks internal term: " + eVal);
            }
        }
    }
}
