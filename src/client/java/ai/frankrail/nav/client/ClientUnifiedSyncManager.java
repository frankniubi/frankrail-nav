package ai.frankrail.nav.client;

import ai.frankrail.nav.core.NavGraph;
import ai.frankrail.nav.core.NavGraphCodec;
import ai.frankrail.nav.net.ClientCacheConfig;
import ai.frankrail.nav.net.DiskCachePruner;
import ai.frankrail.nav.net.NavNetworking;
import ai.frankrail.nav.net.SyncProtocolHelper;
import ai.frankrail.nav.net.TileNotificationQueue;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Client-side unified retriever &amp; local disk cache for:
 *  1) NavGraph binary archives ({@code config/frankrail_nav/cache/nav_graph_<sha256>.bin.gz})
 *  2) VoxelMap zero-void LOD tiles ({@code lod/v3/default/<level>/<tx>,<tz>.png}) and
 *     surface-only region tiles ({@code <rx>,<rz>.zip}), written atomically into the directory
 *     provided by VoxelMap via ObjectShare ({@code frankrail_nav:voxelmap_cache_dir}) and
 *     signaled smoothly on the Minecraft client thread via {@code frankrail_nav:tile_sync_listener}
 *     at most {@value TileNotificationQueue#MAX_REGIONS_PER_TICK} regions per tick.
 *
 * <p>Uses a single static shared daemon {@link ScheduledExecutorService} (never spawning extra
 * sync threads per world join/reconnect) and enforces user-configurable TTL expiration and
 * LRU disk quotas via {@link DiskCachePruner}.
 */
public final class ClientUnifiedSyncManager {

    private static final Logger LOGGER = LoggerFactory.getLogger("frankrail_nav/sync");

    public static final String SHARE_VOXELMAP_CACHE_DIR = "frankrail_nav:voxelmap_cache_dir";
    public static final String SHARE_TILE_SYNC_LISTENER = "frankrail_nav:tile_sync_listener";
    public static final String SHARE_CACHE_PURGE_LISTENER = "frankrail_nav:cache_purge_listener";
    public static final String SHARE_REQUEST_REGIONS = "frankrail_nav:request_regions";

    private static final int MAX_BLOB_BYTES = 32 * 1024 * 1024;
    private static final int MAX_CONCURRENT_TILE_REQUESTS = 8;
    private static final int MAX_ACTIVE_ASSEMBLERS = 16;
    private static final long IN_FLIGHT_TIMEOUT_MS = 12_000L;
    private static final long VIEWPORT_TRIGGER_COOLDOWN_MS = 250L;
    private static final long MANIFEST_RETRY_INTERVAL_MS = 4_000L;
    private static final int MAX_MANIFEST_RETRIES = 3;
    private static final int MAX_VIEWPORT_QUEUE = 160;
    private static final int NEIGHBORHOOD_RADIUS = 4; // 9x9 regions around player
    private static final long PERIODIC_PRUNE_INTERVAL_MS = 300_000L; // 5 minutes

    private static final Pattern REGION_FILE_PATTERN = Pattern.compile("(?:^|/)([-]?\\d+),([-]?\\d+)\\.zip$");
    private static final Pattern LOD_PATH_PATTERN = Pattern.compile("(?i)(?:^|/)lod/(?:v3/[^/]+/)?L?(\\d+)/([-]?\\d+,[-]?\\d+\\.png)$");

    /** Single static shared daemon executor across the entire client JVM lifetime. */
    private static final ScheduledExecutorService SHARED_SYNC_EXECUTOR = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "frankrail-nav-sync");
        t.setDaemon(true);
        return t;
    });

    private static final HttpClient SHARED_HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(2500))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private final Path navCacheDir;
    private final Consumer<NavGraph> graphCallback;
    private final TileNotificationQueue tileNotificationQueue = new TileNotificationQueue();

    private volatile ClientCacheConfig cacheConfig = ClientCacheConfig.defaults();
    private volatile NavNetworking.SyncHello activeHello;
    private volatile boolean httpAvailable;
    private volatile String loadedGraphHash = "";
    private volatile String loadedManifestHash = "";
    private volatile boolean syncInProgress;
    private volatile long cachedDiskUsageBytes = 0L;
    private volatile long lastPruneMs = 0L;
    private volatile long lastManifestReqMs = 0L;
    private volatile int manifestRetryCount = 0;
    private volatile long lastViewportTriggerMs = 0L;
    private volatile boolean hasPlayerRegion = false;
    private volatile int lastPlayerRx = 0;
    private volatile int lastPlayerRz = 0;
    private volatile Path lastKnownVoxelCacheDir = null;

    private final Map<String, RegionManifestEntry> manifestRegions = new ConcurrentHashMap<>();
    private final List<LodManifestEntry> manifestLods = new ArrayList<>();
    private final Map<String, String> localSyncedHashes = new ConcurrentHashMap<>();
    private final Set<String> touchedRegionsThisSession = ConcurrentHashMap.newKeySet();
    private final Map<String, Long> inFlightRequests = new ConcurrentHashMap<>();
    private final Set<String> dirtyPriorityRegions = ConcurrentHashMap.newKeySet();
    private final List<int[]> viewportPriorityRegions = new ArrayList<>();
    private final Set<String> recentViewportProtectedKeys = ConcurrentHashMap.newKeySet();
    private final Map<String, ChunkAssembler> assemblers = new ConcurrentHashMap<>();
    private final AtomicInteger tickCounter = new AtomicInteger();

    public record RegionManifestEntry(int rx, int rz, String blobKey, String sha256, int sizeBytes) {}

    public record LodManifestEntry(String blobKey, int level, String fileName, String sha256) {}

    public ClientUnifiedSyncManager(Consumer<NavGraph> graphCallback) {
        this.graphCallback = graphCallback;
        this.navCacheDir = FabricLoader.getInstance().getConfigDir()
                .resolve("frankrail_nav")
                .resolve("cache");
    }

    public static ScheduledExecutorService sharedExecutor() {
        return SHARED_SYNC_EXECUTOR;
    }

    public void setCacheConfig(ClientCacheConfig config) {
        if (config != null) {
            this.cacheConfig = config;
        }
    }

    public ClientCacheConfig getCacheConfig() {
        return cacheConfig;
    }

    public long getCachedDiskUsageBytes() {
        return cachedDiskUsageBytes;
    }

    public boolean isSyncInProgress() {
        return syncInProgress || !inFlightRequests.isEmpty();
    }

    public String getLoadedGraphHash() {
        return loadedGraphHash;
    }

    public void refreshDiskUsageAsync() {
        Path voxelDir = resolveOrRememberVoxelCacheDir();
        SHARED_SYNC_EXECUTOR.execute(() -> {
            cachedDiskUsageBytes = DiskCachePruner.measureClientCacheBytes(navCacheDir, voxelDir);
        });
    }

    /**
     * Loads the newest cached graph from disk if available, falling back to the bundled resource graph.
     * Runs off the render thread on the single shared daemon executor so Minecraft startup has zero hitch.
     */
    public void loadInitialGraphAsync() {
        SHARED_SYNC_EXECUTOR.execute(() -> {
            try {
                Path latestPtr = navCacheDir.resolve("latest_graph_hash.txt");
                if (Files.isRegularFile(latestPtr)) {
                    String savedHash = sanitizeHash(Files.readString(latestPtr, StandardCharsets.UTF_8));
                    if (!savedHash.isEmpty()) {
                        Path cached = graphPathForHash(savedHash);
                        if (Files.isRegularFile(cached)) {
                            NavGraph graph = readGraphFromDisk(cached);
                            if (graph != null) {
                                loadedGraphHash = savedHash;
                                DiskCachePruner.pruneOldNavGraphs(navCacheDir, cached);
                                cachedDiskUsageBytes = DiskCachePruner.measureClientCacheBytes(navCacheDir, resolveOrRememberVoxelCacheDir());
                                deliverGraph(graph);
                                LOGGER.info("Loaded cached nav graph ({})", shortHash(savedHash));
                                return;
                            }
                        }
                    }
                }
            } catch (Exception e) {
                LOGGER.warn("Failed reading cached nav graph, falling back to bundled default", e);
            }
            try (InputStream res = ClientUnifiedSyncManager.class.getResourceAsStream("/assets/frankrail_nav/data/nav_graph.bin.gz")) {
                if (res != null) {
                    byte[] raw = res.readAllBytes();
                    if (raw.length > 0) {
                        NavGraph bundled = NavGraphCodec.loadFromGzip(new ByteArrayInputStream(raw));
                        if (bundled != null) {
                            loadedGraphHash = NavNetworking.sha256Hex(raw);
                            DiskCachePruner.pruneOldNavGraphs(navCacheDir, null);
                            cachedDiskUsageBytes = DiskCachePruner.measureClientCacheBytes(navCacheDir, resolveOrRememberVoxelCacheDir());
                            deliverGraph(bundled);
                            LOGGER.info("Loaded bundled default nav graph ({}, {} edges, {} exits)",
                                    shortHash(loadedGraphHash), bundled.edges().size(), bundled.exits().size());
                            return;
                        }
                    }
                }
            } catch (Exception e) {
                LOGGER.debug("Direct bundled stream load failed, trying NavGraphCodec.loadBundledDefault(): {}", e.getMessage());
            }
            try {
                NavGraph bundled = NavGraphCodec.loadBundledDefault();
                if (bundled != null) {
                    loadedGraphHash = sanitizeHash(bundled.versionHash());
                    DiskCachePruner.pruneOldNavGraphs(navCacheDir, null);
                    cachedDiskUsageBytes = DiskCachePruner.measureClientCacheBytes(navCacheDir, resolveOrRememberVoxelCacheDir());
                    deliverGraph(bundled);
                    LOGGER.info("Loaded bundled default nav graph ({} edges, {} exits)",
                            bundled.edges().size(), bundled.exits().size());
                }
            } catch (Exception e) {
                LOGGER.warn("Bundled nav graph not yet available: {}", e.getMessage());
            }
        });
    }

    /**
     * Handles {@code S2C_SYNC_HELLO} sent by the server on join or graph/map reload.
     */
    public void onSyncHello(NavNetworking.SyncHello hello) {
        if (hello == null) {
            return;
        }
        this.activeHello = hello;
        this.assemblers.clear();
        this.inFlightRequests.clear();
        this.manifestRetryCount = 0;
        this.lastManifestReqMs = System.currentTimeMillis();
        this.syncInProgress = true;

        SHARED_SYNC_EXECUTOR.execute(() -> {
            try {
                String serverGraphHash = sanitizeHash(hello.graphVersionHash());
                boolean needGraph = false;

                if (!serverGraphHash.isEmpty() && serverGraphHash.equals(loadedGraphHash)) {
                    needGraph = false;
                } else if (!serverGraphHash.isEmpty()) {
                    Path cached = graphPathForHash(serverGraphHash);
                    if (Files.isRegularFile(cached)) {
                        NavGraph fromDisk = readGraphFromDisk(cached);
                        if (fromDisk != null) {
                            loadedGraphHash = serverGraphHash;
                            writeLatestHashPointer(serverGraphHash);
                            DiskCachePruner.pruneOldNavGraphs(navCacheDir, cached);
                            deliverGraph(fromDisk);
                            LOGGER.info("Nav graph cache hit on disk ({}), 0 bytes downloaded", shortHash(serverGraphHash));
                            needGraph = false;
                        } else {
                            needGraph = true;
                        }
                    } else {
                        needGraph = true;
                    }
                }

                String serverManifestHash = sanitizeHash(hello.manifestHash());
                boolean needManifest = !serverManifestHash.isEmpty()
                        && (!serverManifestHash.equals(loadedManifestHash) || manifestRegions.isEmpty());

                // CRITICAL: Always send CLIENT's own local hashes (empty when refresh is needed),
                // NEVER the server's hashes, otherwise UnifiedSyncServer thinks client is already up to date!
                String clientGraphHashForReq = needGraph ? "" : loadedGraphHash;
                String clientManifestHashForReq = needManifest ? "" : loadedManifestHash;

                boolean useHttp = !hello.httpBaseUrl().isBlank() && probeHttpEndpoint(hello);
                this.httpAvailable = useHttp;

                if (useHttp) {
                    if (needGraph) {
                        boolean ok = fetchGraphViaHttp(hello, serverGraphHash);
                        if (!ok) {
                            requestViaPacketFallback(true, false, false, clientGraphHashForReq, clientManifestHashForReq);
                        }
                    }
                    if (needManifest) {
                        boolean ok = fetchManifestViaHttp(hello, serverManifestHash);
                        if (!ok) {
                            requestViaPacketFallback(false, true, true, clientGraphHashForReq, clientManifestHashForReq);
                        }
                    }
                } else if (needGraph || needManifest) {
                    requestViaPacketFallback(needGraph, needManifest, needManifest, clientGraphHashForReq, clientManifestHashForReq);
                }

                // Startup housekeeping & usage refresh (never orphan-delete client tiles!)
                Path voxelCache = resolveOrRememberVoxelCacheDir();
                if (voxelCache != null) {
                    runTileCachePruneInternal(voxelCache, false);
                } else {
                    cachedDiskUsageBytes = DiskCachePruner.measureClientCacheBytes(navCacheDir, null);
                }
            } catch (Exception e) {
                LOGGER.warn("Error handling sync hello", e);
            } finally {
                syncInProgress = false;
            }
        });
    }

    /**
     * Handles {@code S2C_BLOB_CHUNK} for zero-config packet streaming fallback.
     */
    public void onBlobChunk(NavNetworking.BlobChunk chunk) {
        if (chunk == null || chunk.blobKey().isEmpty() || chunk.totalBytes() <= 0
                || chunk.totalBytes() > MAX_BLOB_BYTES) {
            return;
        }
        String key = chunk.blobKey();
        if (!assemblers.containsKey(key) && assemblers.size() >= MAX_ACTIVE_ASSEMBLERS) {
            assemblers.clear();
        }
        ChunkAssembler assembler = assemblers.compute(key, (k, existing) -> {
            if (existing == null || existing.totalBytes != chunk.totalBytes()
                    || (!chunk.sha256().isEmpty() && !chunk.sha256().equals(existing.expectedSha256))) {
                return new ChunkAssembler(chunk.totalBytes(), chunk.sha256());
            }
            return existing;
        });

        byte[] completed = assembler.accept(chunk.offset(), chunk.data());
        if (completed != null) {
            assemblers.remove(key);
            inFlightRequests.remove(key);
            String expectedSha = chunk.sha256();
            SHARED_SYNC_EXECUTOR.execute(() -> handleCompletedBlob(key, completed, expectedSha));
        }
    }

    /**
     * Handles {@code dirty_regions} delta notifications so modified tiles refresh promptly.
     */
    public void onDirtyRegions(JsonArray regionsArray) {
        if (regionsArray == null || regionsArray.isEmpty()) {
            return;
        }
        for (JsonElement elem : regionsArray) {
            int rx;
            int rz;
            String sha = "";
            if (elem.isJsonObject()) {
                JsonObject obj = elem.getAsJsonObject();
                if (!obj.has("rx") || !obj.has("rz")) continue;
                rx = obj.get("rx").getAsInt();
                rz = obj.get("rz").getAsInt();
                if (obj.has("sha256")) {
                    sha = obj.get("sha256").getAsString();
                }
            } else if (elem.isJsonArray() && elem.getAsJsonArray().size() >= 2) {
                JsonArray pair = elem.getAsJsonArray();
                rx = pair.get(0).getAsInt();
                rz = pair.get(1).getAsInt();
            } else if (elem.isJsonPrimitive()) {
                String[] parts = elem.getAsString().split(",");
                if (parts.length != 2) continue;
                try {
                    rx = Integer.parseInt(parts[0].trim());
                    rz = Integer.parseInt(parts[1].trim());
                } catch (NumberFormatException ignored) {
                    continue;
                }
            } else {
                continue;
            }
            String coordKey = rx + "," + rz;
            localSyncedHashes.remove(coordKey);
            String blobKey = "regions/" + coordKey + ".zip";
            manifestRegions.put(coordKey, new RegionManifestEntry(rx, rz, blobKey, sha, 0));
            dirtyPriorityRegions.add(coordKey);
        }
    }

    /**
     * ObjectShare hook ({@code frankrail_nav:request_regions}) invoked by VoxelMap when the player
     * opens, pans, or zooms the fullscreen map so visible missing {@code X,Z.zip} tiles are fetched
     * with high priority.
     *
     * @param packedRxRz Even-length packed coordinate array {@code [rx0, rz0, rx1, rz1, ...]}.
     */
    public void requestRegions(int[] packedRxRz) {
        if (packedRxRz == null || packedRxRz.length < 2) {
            return;
        }
        int pairCount = Math.min(packedRxRz.length / 2, MAX_VIEWPORT_QUEUE);
        List<int[]> batch = new ArrayList<>(pairCount);
        for (int i = 0; i < pairCount; i++) {
            int rx = packedRxRz[i * 2];
            int rz = packedRxRz[i * 2 + 1];
            batch.add(new int[]{rx, rz});
            recentViewportProtectedKeys.add(rx + "," + rz);
        }
        synchronized (viewportPriorityRegions) {
            viewportPriorityRegions.clear();
            viewportPriorityRegions.addAll(batch);
        }
        // Cap protected viewport history so memory stays tiny over long sessions
        if (recentViewportProtectedKeys.size() > 512) {
            recentViewportProtectedKeys.clear();
            for (int[] c : batch) {
                recentViewportProtectedKeys.add(c[0] + "," + c[1]);
            }
        }

        NavNetworking.SyncHello hello = this.activeHello;
        Path voxelCache = resolveOrRememberVoxelCacheDir();
        long now = System.currentTimeMillis();
        if (hello != null && voxelCache != null && !manifestRegions.isEmpty()
                && now - lastViewportTriggerMs >= VIEWPORT_TRIGGER_COOLDOWN_MS) {
            lastViewportTriggerMs = now;
            int prx = lastPlayerRx;
            int prz = lastPlayerRz;
            SHARED_SYNC_EXECUTOR.execute(() -> scheduleNearbyTileFetches(hello, voxelCache, prx, prz));
        }
    }

    /**
     * Per-client-tick maintenance:
     * <ol>
     *   <li>Drains at most {@value TileNotificationQueue#MAX_REGIONS_PER_TICK} synced regions per tick
     *       into {@code frankrail_nav:tile_sync_listener} on the Minecraft client thread.</li>
     *   <li>Schedules nearby (9x9) and map-viewport missing/outdated tile fetches on the single shared daemon worker.</li>
     * </ol>
     */
    public void tick(MinecraftClient client) {
        if (client == null || client.player == null || client.world == null) {
            return;
        }

        // 1. Always drain at most 2 synced region notifications per client tick on the client thread
        drainTileNotificationsOnClientThread();

        int playerRx = Math.floorDiv((int) Math.floor(client.player.getX()), 256);
        int playerRz = Math.floorDiv((int) Math.floor(client.player.getZ()), 256);
        this.lastPlayerRx = playerRx;
        this.lastPlayerRz = playerRz;
        this.hasPlayerRegion = true;

        int t = tickCounter.incrementAndGet();
        boolean hasViewportBacklog;
        synchronized (viewportPriorityRegions) {
            hasViewportBacklog = !viewportPriorityRegions.isEmpty();
        }
        int interval = (hasViewportBacklog || !dirtyPriorityRegions.isEmpty()) ? 10 : 20;
        if (t % interval != 0) {
            return;
        }

        NavNetworking.SyncHello hello = this.activeHello;
        if (hello == null) {
            return;
        }

        long now = System.currentTimeMillis();
        // Safeguard: if manifest hasn't arrived after join race, retry up to 3 times cleanly
        if (manifestRegions.isEmpty() && !hello.manifestHash().isBlank()
                && manifestRetryCount < MAX_MANIFEST_RETRIES
                && now - lastManifestReqMs >= MANIFEST_RETRY_INTERVAL_MS) {
            manifestRetryCount++;
            lastManifestReqMs = now;
            requestViaPacketFallback(false, true, false, loadedGraphHash, "");
            return;
        }

        Path voxelCache = resolveOrRememberVoxelCacheDir();
        if (voxelCache == null) {
            return;
        }

        if (now - lastPruneMs >= PERIODIC_PRUNE_INTERVAL_MS) {
            lastPruneMs = now;
            SHARED_SYNC_EXECUTOR.execute(() -> runTileCachePruneInternal(voxelCache, false));
        }

        if (manifestRegions.isEmpty() && dirtyPriorityRegions.isEmpty()) {
            return;
        }

        SHARED_SYNC_EXECUTOR.execute(() -> scheduleNearbyTileFetches(hello, voxelCache, playerRx, playerRz));
    }

    public void onDisconnect() {
        Path voxelCache = resolveOrRememberVoxelCacheDir();

        this.activeHello = null;
        this.httpAvailable = false;
        this.syncInProgress = false;
        this.tileNotificationQueue.clear();
        this.assemblers.clear();
        this.inFlightRequests.clear();
        this.dirtyPriorityRegions.clear();
        synchronized (viewportPriorityRegions) {
            viewportPriorityRegions.clear();
        }
        this.manifestRegions.clear();
        synchronized (manifestLods) {
            manifestLods.clear();
        }
        this.localSyncedHashes.clear();
        this.touchedRegionsThisSession.clear();
        this.loadedManifestHash = "";
        this.manifestRetryCount = 0;

        // Enforce client cache TTL & LRU quota cleanly on disconnect (never orphan-delete user-explored tiles!)
        if (voxelCache != null) {
            ClientCacheConfig cfg = this.cacheConfig;
            Set<String> protectedKeys = computeProtectedPlayerVicinity();
            SHARED_SYNC_EXECUTOR.execute(() -> {
                DiskCachePruner.pruneOldNavGraphs(navCacheDir, activeGraphFileOrNull());
                DiskCachePruner.pruneTileDirectory(
                        voxelCache,
                        cfg.cacheExpireDays(),
                        cfg.maxTileCacheMb(),
                        null,
                        protectedKeys,
                        System.currentTimeMillis()
                );
                cachedDiskUsageBytes = DiskCachePruner.measureClientCacheBytes(navCacheDir, voxelCache);
            });
        }
        this.recentViewportProtectedKeys.clear();
        this.hasPlayerRegion = false;
    }

    /**
     * Immediately enforces configured TTL expiration, MB LRU quota, &amp; old-graph cleanup off-thread,
     * notifying VoxelMap via {@code frankrail_nav:cache_purge_listener} if any cached tiles were removed.
     */
    public void pruneCacheNowAsync(Consumer<DiskCachePruner.PruneResult> onComplete) {
        Path voxelCache = resolveOrRememberVoxelCacheDir();
        SHARED_SYNC_EXECUTOR.execute(() -> {
            DiskCachePruner.PruneResult res = runTileCachePruneInternal(voxelCache, true);
            if (onComplete != null) {
                MinecraftClient mc = MinecraftClient.getInstance();
                if (mc != null) {
                    mc.execute(() -> onComplete.accept(res));
                } else {
                    onComplete.accept(res);
                }
            }
        });
    }

    /**
     * Explicit user-initiated {@code [清理缓存]} action: removes all cached region tiles and superseded
     * nav graphs, resets local sync hashes, and triggers VoxelMap {@code frankrail_nav:cache_purge_listener}.
     */
    public void clearTileCacheNowAsync(Consumer<DiskCachePruner.PruneResult> onComplete) {
        Path voxelCache = resolveOrRememberVoxelCacheDir();
        SHARED_SYNC_EXECUTOR.execute(() -> {
            DiskCachePruner.pruneOldNavGraphs(navCacheDir, activeGraphFileOrNull());
            DiskCachePruner.PruneResult res = voxelCache != null
                    ? DiskCachePruner.clearTileDirectory(voxelCache)
                    : DiskCachePruner.PruneResult.EMPTY;
            localSyncedHashes.clear();
            touchedRegionsThisSession.clear();
            tileNotificationQueue.clear();
            cachedDiskUsageBytes = DiskCachePruner.measureClientCacheBytes(navCacheDir, voxelCache);
            notifyVoxelMapCachePurge();
            if (onComplete != null) {
                MinecraftClient mc = MinecraftClient.getInstance();
                if (mc != null) {
                    mc.execute(() -> onComplete.accept(res));
                } else {
                    onComplete.accept(res);
                }
            }
        });
    }

    private DiskCachePruner.PruneResult runTileCachePruneInternal(
            Path voxelCache,
            boolean forceNotifyListener
    ) {
        DiskCachePruner.pruneOldNavGraphs(navCacheDir, activeGraphFileOrNull());
        if (voxelCache == null) {
            cachedDiskUsageBytes = DiskCachePruner.measureClientCacheBytes(navCacheDir, null);
            return DiskCachePruner.PruneResult.EMPTY;
        }
        ClientCacheConfig cfg = this.cacheConfig;
        Set<String> protectedKeys = computeProtectedPlayerVicinity();

        // Client NEVER passes manifestKeys as an orphan-deletion whitelist: VoxelMap stores both
        // server-synced tiles and locally explored tiles in the same directory!
        DiskCachePruner.PruneResult res = SyncProtocolHelper.pruneClientTileDir(
                voxelCache, cfg, protectedKeys, System.currentTimeMillis());
        for (String removed : res.removedRegionKeys()) {
            localSyncedHashes.remove(removed);
            touchedRegionsThisSession.remove(removed);
        }
        cachedDiskUsageBytes = DiskCachePruner.measureClientCacheBytes(navCacheDir, voxelCache);
        if (forceNotifyListener || !res.removedRegionKeys().isEmpty()) {
            notifyVoxelMapCachePurge();
        }
        return res;
    }

    private Set<String> computeProtectedPlayerVicinity() {
        Set<String> keys = new HashSet<>(recentViewportProtectedKeys);
        if (hasPlayerRegion) {
            int prx = lastPlayerRx;
            int prz = lastPlayerRz;
            for (int dx = -NEIGHBORHOOD_RADIUS; dx <= NEIGHBORHOOD_RADIUS; dx++) {
                for (int dz = -NEIGHBORHOOD_RADIUS; dz <= NEIGHBORHOOD_RADIUS; dz++) {
                    keys.add((prx + dx) + "," + (prz + dz));
                }
            }
        }
        return keys;
    }

    private Path activeGraphFileOrNull() {
        String h = loadedGraphHash;
        if (h == null || h.isBlank()) {
            return null;
        }
        Path p = graphPathForHash(h);
        return Files.isRegularFile(p) ? p : null;
    }

    // ---- Internal HTTP & Packet Fallback Logic ----

    private boolean probeHttpEndpoint(NavNetworking.SyncHello hello) {
        try {
            String v1Base = resolveV1Base(hello.httpBaseUrl());
            HttpRequest.Builder req = HttpRequest.newBuilder()
                    .uri(URI.create(v1Base + "/health"))
                    .timeout(Duration.ofMillis(1800))
                    .GET();
            if (!hello.bearerToken().isBlank()) {
                req.header("Authorization", "Bearer " + hello.bearerToken());
            }
            HttpResponse<Void> resp = SHARED_HTTP_CLIENT.send(req.build(), HttpResponse.BodyHandlers.discarding());
            return resp.statusCode() >= 200 && resp.statusCode() < 300;
        } catch (Exception e) {
            LOGGER.debug("Sync HTTP endpoint unavailable, using packet stream fallback: {}", e.getMessage());
            return false;
        }
    }

    private boolean fetchGraphViaHttp(NavNetworking.SyncHello hello, String expectedHash) {
        String key = "nav_graph.bin.gz";
        if (inFlightRequests.putIfAbsent(key, System.currentTimeMillis()) != null) {
            return true;
        }
        try {
            byte[] data = httpGetBlob(hello, key);
            if (data == null || data.length == 0) {
                return false;
            }
            handleCompletedBlob(key, data, expectedHash);
            return true;
        } finally {
            inFlightRequests.remove(key);
        }
    }

    private boolean fetchManifestViaHttp(NavNetworking.SyncHello hello, String expectedManifestHash) {
        String key = "region_manifest.json";
        if (inFlightRequests.putIfAbsent(key, System.currentTimeMillis()) != null) {
            return true;
        }
        try {
            byte[] data = httpGetBlob(hello, key);
            if (data == null || data.length == 0) {
                return false;
            }
            handleCompletedBlob(key, data, expectedManifestHash);
            return true;
        } finally {
            inFlightRequests.remove(key);
        }
    }

    private byte[] httpGetBlob(NavNetworking.SyncHello hello, String blobKey) {
        String v1Base = resolveV1Base(hello.httpBaseUrl());
        String encodedPath = encodeBlobKeyPath(blobKey);
        String[] candidates = new String[]{
                v1Base + "/blob/" + encodedPath,
                v1Base + "/" + encodedPath
        };
        for (String url : candidates) {
            try {
                HttpRequest.Builder req = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .timeout(Duration.ofSeconds(8))
                        .GET();
                if (!hello.bearerToken().isBlank()) {
                    req.header("Authorization", "Bearer " + hello.bearerToken());
                }
                HttpResponse<byte[]> resp = SHARED_HTTP_CLIENT.send(req.build(), HttpResponse.BodyHandlers.ofByteArray());
                if (resp.statusCode() == 200 && resp.body() != null && resp.body().length > 0) {
                    return resp.body();
                }
                if (resp.statusCode() == 401 || resp.statusCode() == 403) {
                    this.httpAvailable = false;
                    return null;
                }
            } catch (Exception e) {
                LOGGER.debug("HTTP fetch failed for {}: {}", blobKey, e.getMessage());
            }
        }
        return null;
    }

    /**
     * Pure-Java request builder for {@code op="request_sync"} (unit-tested against {@code UnifiedSyncServer}).
     * Always reports the client's own local hashes (empty when a fresh copy is needed), never the server's hashes.
     */
    public static JsonObject buildSyncRequestCommand(
            boolean needGraph,
            boolean needManifest,
            boolean needLod,
            String localGraphHash,
            String localManifestHash
    ) {
        return SyncProtocolHelper.buildSyncRequestCommand(
                needGraph, needManifest, needLod, localGraphHash, localManifestHash);
    }

    private void requestViaPacketFallback(boolean needGraph, boolean needManifest, boolean needLod,
                                          String localGraphHash, String localManifestHash) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc == null) {
            return;
        }
        JsonObject cmd = buildSyncRequestCommand(needGraph, needManifest, needLod, localGraphHash, localManifestHash);
        mc.execute(() -> {
            if (!ClientPlayNetworking.canSend(NavNetworking.C2S_NAV_COMMAND)) {
                return;
            }
            ClientPlayNetworking.send(NavNetworking.C2S_NAV_COMMAND, NavNetworking.encodeCommand(cmd));
        });
    }

    private void requestTileViaPacket(RegionManifestEntry entry) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc == null) {
            inFlightRequests.remove(entry.blobKey());
            return;
        }
        mc.execute(() -> {
            if (!ClientPlayNetworking.canSend(NavNetworking.C2S_NAV_COMMAND)) {
                inFlightRequests.remove(entry.blobKey());
                return;
            }
            JsonObject cmd = new JsonObject();
            cmd.addProperty("op", "request_tile");
            cmd.addProperty("rx", entry.rx());
            cmd.addProperty("rz", entry.rz());
            cmd.addProperty("blob_key", entry.blobKey());
            ClientPlayNetworking.send(NavNetworking.C2S_NAV_COMMAND, NavNetworking.encodeCommand(cmd));
        });
    }

    private void handleCompletedBlob(String blobKey, byte[] data, String expectedSha) {
        if (data == null || data.length == 0) {
            return;
        }
        String actualSha = NavNetworking.sha256Hex(data);
        if (expectedSha != null && !expectedSha.isBlank() && expectedSha.length() == 64
                && !expectedSha.equalsIgnoreCase(actualSha)) {
            LOGGER.warn("Integrity mismatch for blob {}, discarding", blobKey);
            return;
        }

        if ("nav_graph.bin.gz".equals(blobKey) || blobKey.startsWith("nav_graph")) {
            processNavGraphBlob(data, actualSha);
            return;
        }
        if ("region_manifest.json".equals(blobKey) || blobKey.endsWith("manifest.json")) {
            processManifestBlob(data, actualSha);
            return;
        }
        if (blobKey.startsWith("lod/") || blobKey.contains("/lod/")) {
            processLodBlob(blobKey, data);
            return;
        }
        Matcher regionMatcher = REGION_FILE_PATTERN.matcher(blobKey);
        if (regionMatcher.find()) {
            int rx = Integer.parseInt(regionMatcher.group(1));
            int rz = Integer.parseInt(regionMatcher.group(2));
            processRegionTileBlob(rx, rz, data, actualSha);
        }
    }

    private void processNavGraphBlob(byte[] gzipBytes, String sha256) {
        try {
            NavGraph parsed;
            try (InputStream in = new ByteArrayInputStream(gzipBytes)) {
                parsed = NavGraphCodec.loadFromGzip(in);
            }
            if (parsed == null) {
                return;
            }
            String fileKey = sanitizeHash(sha256);
            if (fileKey.isEmpty()) {
                fileKey = sanitizeHash(parsed.versionHash());
            }
            Path dst = graphPathForHash(fileKey);
            atomicWrite(dst, gzipBytes);
            writeLatestHashPointer(fileKey);
            // Immediately delete all superseded nav_graph_*.bin.gz (keeping at most 1 graph file on disk)
            DiskCachePruner.pruneOldNavGraphs(navCacheDir, dst);

            loadedGraphHash = fileKey;
            cachedDiskUsageBytes = DiskCachePruner.measureClientCacheBytes(navCacheDir, resolveOrRememberVoxelCacheDir());
            deliverGraph(parsed);
            LOGGER.info("Synced nav graph ({}, {} edges, {} exits)",
                    shortHash(fileKey), parsed.edges().size(), parsed.exits().size());
        } catch (Exception e) {
            LOGGER.warn("Failed decoding synced nav graph blob", e);
        }
    }

    private void processManifestBlob(byte[] jsonBytes, String sha256) {
        try {
            JsonObject root = NavNetworking.parseJsonObject(new String(jsonBytes, StandardCharsets.UTF_8));
            manifestRegions.clear();
            List<LodManifestEntry> parsedLods = new ArrayList<>();

            if (root.has("regions")) {
                JsonElement regionsElem = root.get("regions");
                if (regionsElem.isJsonObject()) {
                    for (Map.Entry<String, JsonElement> e : regionsElem.getAsJsonObject().entrySet()) {
                        String[] parts = e.getKey().split(",");
                        if (parts.length != 2) continue;
                        int rx = Integer.parseInt(parts[0].trim());
                        int rz = Integer.parseInt(parts[1].trim());
                        String tileSha = "";
                        int size = 0;
                        String blobKey = "regions/" + rx + "," + rz + ".zip";
                        if (e.getValue().isJsonObject()) {
                            JsonObject ro = e.getValue().getAsJsonObject();
                            if (ro.has("sha256")) tileSha = ro.get("sha256").getAsString();
                            if (ro.has("size")) size = ro.get("size").getAsInt();
                            if (ro.has("blob_key")) blobKey = normalizeRegionBlobKey(ro.get("blob_key").getAsString(), rx, rz);
                            else if (ro.has("path")) blobKey = normalizeRegionBlobKey(ro.get("path").getAsString(), rx, rz);
                        } else if (e.getValue().isJsonPrimitive()) {
                            tileSha = e.getValue().getAsString();
                        }
                        manifestRegions.put(rx + "," + rz, new RegionManifestEntry(rx, rz, blobKey, tileSha, size));
                    }
                } else if (regionsElem.isJsonArray()) {
                    for (JsonElement item : regionsElem.getAsJsonArray()) {
                        if (!item.isJsonObject()) continue;
                        JsonObject ro = item.getAsJsonObject();
                        if (!ro.has("rx") || !ro.has("rz")) continue;
                        int rx = ro.get("rx").getAsInt();
                        int rz = ro.get("rz").getAsInt();
                        String tileSha = ro.has("sha256") ? ro.get("sha256").getAsString() : "";
                        int size = ro.has("size") ? ro.get("size").getAsInt() : 0;
                        String rawKey = ro.has("blob_key") ? ro.get("blob_key").getAsString()
                                : (ro.has("path") ? ro.get("path").getAsString() : "");
                        String blobKey = normalizeRegionBlobKey(rawKey, rx, rz);
                        manifestRegions.put(rx + "," + rz, new RegionManifestEntry(rx, rz, blobKey, tileSha, size));
                    }
                }
            }

            if (root.has("lods")) {
                JsonElement lodsElem = root.get("lods");
                if (lodsElem.isJsonArray()) {
                    for (JsonElement item : lodsElem.getAsJsonArray()) {
                        if (item.isJsonObject()) {
                            JsonObject lo = item.getAsJsonObject();
                            String path = lo.has("blob_key") ? lo.get("blob_key").getAsString()
                                    : (lo.has("path") ? lo.get("path").getAsString() : "");
                            String lsha = lo.has("sha256") ? lo.get("sha256").getAsString() : "";
                            LodManifestEntry entry = parseLodEntry(path, lsha);
                            if (entry != null) parsedLods.add(entry);
                        } else if (item.isJsonPrimitive()) {
                            LodManifestEntry entry = parseLodEntry(item.getAsString(), "");
                            if (entry != null) parsedLods.add(entry);
                        }
                    }
                } else if (lodsElem.isJsonObject()) {
                    for (Map.Entry<String, JsonElement> e : lodsElem.getAsJsonObject().entrySet()) {
                        String lsha = e.getValue().isJsonPrimitive() ? e.getValue().getAsString() : "";
                        if (e.getValue().isJsonObject() && e.getValue().getAsJsonObject().has("sha256")) {
                            lsha = e.getValue().getAsJsonObject().get("sha256").getAsString();
                        }
                        LodManifestEntry entry = parseLodEntry(e.getKey(), lsha);
                        if (entry != null) parsedLods.add(entry);
                    }
                }
            }

            synchronized (manifestLods) {
                manifestLods.clear();
                manifestLods.addAll(parsedLods);
            }
            // Use wire SHA-256 so subsequent SyncHello comparisons match UnifiedSyncServer.manifestHash()
            loadedManifestHash = sha256;
            manifestRetryCount = 0;
            LOGGER.info("Synced region manifest ({} regions, {} lods)", manifestRegions.size(), parsedLods.size());

            // Housekeeping without orphan-deleting local VoxelMap tiles
            Path voxelCache = resolveOrRememberVoxelCacheDir();
            if (voxelCache != null) {
                runTileCachePruneInternal(voxelCache, false);
            }

            // Bootstrap L2..L4 zero-void LODs immediately via HTTP if available
            NavNetworking.SyncHello hello = activeHello;
            if (hello != null && httpAvailable && !parsedLods.isEmpty()) {
                bootstrapLodsViaHttp(hello, parsedLods);
            }

            // Immediately start fetching nearby 9x9 + viewport X,Z.zip tiles right after manifest arrives
            if (hello != null && voxelCache != null && !manifestRegions.isEmpty()) {
                scheduleNearbyTileFetches(hello, voxelCache, lastPlayerRx, lastPlayerRz);
            }
        } catch (Exception e) {
            LOGGER.warn("Failed parsing region manifest", e);
        }
    }

    private static String normalizeRegionBlobKey(String rawKey, int rx, int rz) {
        return SyncProtocolHelper.normalizeRegionBlobKey(rawKey, rx, rz);
    }

    private void bootstrapLodsViaHttp(NavNetworking.SyncHello hello, List<LodManifestEntry> lods) {
        Path voxelCache = resolveOrRememberVoxelCacheDir();
        if (voxelCache == null) {
            return;
        }
        List<LodManifestEntry> sorted = new ArrayList<>(lods);
        sorted.sort(Comparator.comparingInt(LodManifestEntry::level).reversed());
        boolean anyWritten = false;
        for (LodManifestEntry entry : sorted) {
            if (entry.level() < 2) {
                continue;
            }
            Path dst = voxelCache.resolve("lod").resolve("v3").resolve("default")
                    .resolve(String.valueOf(entry.level())).resolve(entry.fileName());
            if (Files.isRegularFile(dst) && !entry.sha256().isEmpty()) {
                try {
                    String diskSha = NavNetworking.sha256Hex(Files.readAllBytes(dst));
                    if (diskSha.equalsIgnoreCase(entry.sha256())) {
                        continue;
                    }
                } catch (IOException ignored) {
                }
            }
            byte[] png = httpGetBlob(hello, entry.blobKey());
            if (png != null && isValidPng(png)) {
                try {
                    atomicWrite(dst, png);
                    anyWritten = true;
                } catch (IOException e) {
                    LOGGER.debug("Failed writing LOD tile {}: {}", dst, e.getMessage());
                }
            }
        }
        if (anyWritten) {
            tileNotificationQueue.enqueueLodRefresh();
            cachedDiskUsageBytes = DiskCachePruner.measureClientCacheBytes(navCacheDir, voxelCache);
        }
    }

    private void processLodBlob(String blobKey, byte[] pngBytes) {
        if (!isValidPng(pngBytes)) {
            return;
        }
        Path voxelCache = resolveOrRememberVoxelCacheDir();
        if (voxelCache == null) {
            return;
        }
        LodManifestEntry entry = parseLodEntry(blobKey, "");
        if (entry == null) {
            return;
        }
        Path dst = voxelCache.resolve("lod").resolve("v3").resolve("default")
                .resolve(String.valueOf(entry.level())).resolve(entry.fileName());
        try {
            atomicWrite(dst, pngBytes);
            tileNotificationQueue.enqueueLodRefresh();
        } catch (IOException e) {
            LOGGER.warn("Failed writing synced LOD tile {}", blobKey, e);
        }
    }

    private void processRegionTileBlob(int rx, int rz, byte[] zipBytes, String actualSha) {
        if (!isValidZip(zipBytes)) {
            LOGGER.warn("Discarding invalid region zip for {},{}", rx, rz);
            return;
        }
        Path voxelCache = resolveOrRememberVoxelCacheDir();
        if (voxelCache == null) {
            return;
        }
        String coordKey = rx + "," + rz;
        Path dst = voxelCache.resolve(coordKey + ".zip");
        try {
            atomicWrite(dst, zipBytes);
            localSyncedHashes.put(coordKey, actualSha);
            touchedRegionsThisSession.add(coordKey);
            dirtyPriorityRegions.remove(coordKey);
            // Enqueue for smooth <= 2 regions/tick client-thread drain (never burst-firing VoxelMap!)
            tileNotificationQueue.enqueueRegion(rx, rz);
            cachedDiskUsageBytes += zipBytes.length;
        } catch (IOException e) {
            LOGGER.warn("Failed writing synced region tile {},{}", rx, rz, e);
        }
    }

    private void scheduleNearbyTileFetches(NavNetworking.SyncHello hello, Path voxelCache, int prx, int prz) {
        long now = System.currentTimeMillis();
        // Evict stale in-flight requests so a missing server tile can never deadlock concurrency slots
        inFlightRequests.entrySet().removeIf(e -> now - e.getValue() > IN_FLIGHT_TIMEOUT_MS);

        if (inFlightRequests.size() >= MAX_CONCURRENT_TILE_REQUESTS) {
            return;
        }
        List<RegionManifestEntry> candidates = new ArrayList<>();
        Set<String> seenKeys = new HashSet<>();

        // Priority 1: dirty regions notified by server (if already cached locally or within 9x9)
        for (String coordKey : dirtyPriorityRegions) {
            RegionManifestEntry entry = manifestRegions.get(coordKey);
            if (entry == null) continue;
            int dist = Math.max(Math.abs(entry.rx() - prx), Math.abs(entry.rz() - prz));
            Path existing = voxelCache.resolve(coordKey + ".zip");
            if ((dist <= NEIGHBORHOOD_RADIUS || Files.isRegularFile(existing)) && seenKeys.add(coordKey)) {
                candidates.add(entry);
            }
        }

        // Priority 2: VoxelMap fullscreen map viewport regions (frankrail_nav:request_regions)
        List<int[]> viewportSnapshot;
        synchronized (viewportPriorityRegions) {
            viewportSnapshot = viewportPriorityRegions.isEmpty()
                    ? List.of()
                    : new ArrayList<>(viewportPriorityRegions);
        }
        if (!viewportSnapshot.isEmpty()) {
            List<int[]> stillNeeded = new ArrayList<>();
            for (int[] coord : viewportSnapshot) {
                String coordKey = coord[0] + "," + coord[1];
                RegionManifestEntry entry = manifestRegions.get(coordKey);
                if (entry == null) {
                    continue;
                }
                if (needsTileSync(voxelCache, coordKey, entry)) {
                    stillNeeded.add(coord);
                    if (seenKeys.add(coordKey)) {
                        candidates.add(entry);
                    }
                }
            }
            synchronized (viewportPriorityRegions) {
                if (viewportPriorityRegions.size() == viewportSnapshot.size()) {
                    viewportPriorityRegions.clear();
                    viewportPriorityRegions.addAll(stillNeeded);
                }
            }
        }

        // Priority 3: Expanded 9x9 region neighborhood around player
        List<RegionManifestEntry> nearby = new ArrayList<>();
        for (int dx = -NEIGHBORHOOD_RADIUS; dx <= NEIGHBORHOOD_RADIUS; dx++) {
            for (int dz = -NEIGHBORHOOD_RADIUS; dz <= NEIGHBORHOOD_RADIUS; dz++) {
                int rx = prx + dx;
                int rz = prz + dz;
                String coordKey = rx + "," + rz;
                if (seenKeys.contains(coordKey)) {
                    continue;
                }
                RegionManifestEntry entry = manifestRegions.get(coordKey);
                if (entry == null) {
                    continue;
                }
                if (needsTileSync(voxelCache, coordKey, entry) && seenKeys.add(coordKey)) {
                    nearby.add(entry);
                }
            }
        }
        nearby.sort(Comparator.comparingInt(e -> {
            int ddx = e.rx() - prx;
            int ddz = e.rz() - prz;
            return ddx * ddx + ddz * ddz;
        }));
        candidates.addAll(nearby);

        int slots = MAX_CONCURRENT_TILE_REQUESTS - inFlightRequests.size();
        for (RegionManifestEntry entry : candidates) {
            if (slots <= 0) break;
            if (inFlightRequests.putIfAbsent(entry.blobKey(), now) != null) continue;
            slots--;

            if (httpAvailable && !hello.httpBaseUrl().isBlank()) {
                SHARED_SYNC_EXECUTOR.execute(() -> {
                    try {
                        byte[] zipBytes = httpGetBlob(hello, entry.blobKey());
                        if (zipBytes != null) {
                            handleCompletedBlob(entry.blobKey(), zipBytes, entry.sha256());
                        } else {
                            requestTileViaPacket(entry);
                        }
                    } finally {
                        inFlightRequests.remove(entry.blobKey());
                    }
                });
            } else {
                requestTileViaPacket(entry);
            }
        }
    }

    private boolean needsTileSync(Path voxelCache, String coordKey, RegionManifestEntry entry) {
        String knownSynced = localSyncedHashes.get(coordKey);
        Path file = voxelCache.resolve(coordKey + ".zip");
        if (knownSynced != null && (entry.sha256().isEmpty() || knownSynced.equalsIgnoreCase(entry.sha256()))) {
            if (touchedRegionsThisSession.add(coordKey)) {
                DiskCachePruner.touchQuietly(file, System.currentTimeMillis());
            }
            return false;
        }
        if (!Files.isRegularFile(file)) {
            return true;
        }
        if (!entry.sha256().isEmpty()) {
            try {
                if (entry.sizeBytes() > 0 && Files.size(file) != entry.sizeBytes()) {
                    return true;
                }
                String diskSha = NavNetworking.sha256Hex(Files.readAllBytes(file));
                localSyncedHashes.put(coordKey, diskSha);
                boolean matches = diskSha.equalsIgnoreCase(entry.sha256());
                if (matches && touchedRegionsThisSession.add(coordKey)) {
                    DiskCachePruner.touchQuietly(file, System.currentTimeMillis());
                }
                return !matches;
            } catch (IOException ignored) {
                return true;
            }
        }
        localSyncedHashes.put(coordKey, "present");
        if (touchedRegionsThisSession.add(coordKey)) {
            DiskCachePruner.touchQuietly(file, System.currentTimeMillis());
        }
        return false;
    }

    // ---- ObjectShare Hooks with voxelmap-1.20.1 ----

    @SuppressWarnings("unchecked")
    private Path getVoxelMapCacheDir() {
        try {
            Object raw = FabricLoader.getInstance().getObjectShare().get(SHARE_VOXELMAP_CACHE_DIR);
            if (raw instanceof Supplier<?> supplier) {
                Object val = supplier.get();
                if (val instanceof Path p) {
                    return p;
                }
            }
        } catch (Exception e) {
            LOGGER.debug("Could not query VoxelMap cache dir: {}", e.getMessage());
        }
        return null;
    }

    private Path resolveOrRememberVoxelCacheDir() {
        Path active = getVoxelMapCacheDir();
        if (active != null) {
            this.lastKnownVoxelCacheDir = active;
            return active;
        }
        return this.lastKnownVoxelCacheDir;
    }

    @SuppressWarnings("unchecked")
    private void drainTileNotificationsOnClientThread() {
        if (tileNotificationQueue.pendingRegionCount() == 0 && !tileNotificationQueue.isLodRefreshPending()) {
            return;
        }
        try {
            Object raw = FabricLoader.getInstance().getObjectShare().get(SHARE_TILE_SYNC_LISTENER);
            if (raw instanceof Consumer<?> consumer) {
                Consumer<int[]> typed = (Consumer<int[]>) consumer;
                tileNotificationQueue.drainForTick(TileNotificationQueue.MAX_REGIONS_PER_TICK, coord -> {
                    try {
                        typed.accept(coord);
                    } catch (Exception e) {
                        LOGGER.debug("VoxelMap tile sync listener threw: {}", e.getMessage());
                    }
                });
            }
        } catch (Exception e) {
            LOGGER.debug("Could not notify VoxelMap tile sync listener: {}", e.getMessage());
        }
    }

    private void notifyVoxelMapCachePurge() {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc == null) {
            return;
        }
        mc.execute(() -> {
            try {
                Object raw = FabricLoader.getInstance().getObjectShare().get(SHARE_CACHE_PURGE_LISTENER);
                if (raw instanceof Runnable runnable) {
                    runnable.run();
                }
            } catch (Exception e) {
                LOGGER.debug("Could not notify VoxelMap cache purge listener: {}", e.getMessage());
            }
        });
    }

    // ---- Disk & Validation Helpers ----

    private void deliverGraph(NavGraph graph) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc != null) {
            mc.execute(() -> graphCallback.accept(graph));
        } else {
            graphCallback.accept(graph);
        }
    }

    private NavGraph readGraphFromDisk(Path path) {
        try (InputStream in = Files.newInputStream(path)) {
            return NavGraphCodec.loadFromGzip(in);
        } catch (Exception e) {
            LOGGER.warn("Cached graph {} unreadable: {}", path.getFileName(), e.getMessage());
            return null;
        }
    }

    private Path graphPathForHash(String safeHash) {
        return navCacheDir.resolve("nav_graph_" + safeHash + ".bin.gz");
    }

    private void writeLatestHashPointer(String safeHash) {
        try {
            atomicWrite(navCacheDir.resolve("latest_graph_hash.txt"), safeHash.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            LOGGER.debug("Failed writing latest graph pointer: {}", e.getMessage());
        }
    }

    public static void atomicWrite(Path target, byte[] bytes) throws IOException {
        DiskCachePruner.atomicWrite(target, bytes);
    }

    private static LodManifestEntry parseLodEntry(String path, String sha256) {
        if (path == null || path.isBlank()) {
            return null;
        }
        Matcher m = LOD_PATH_PATTERN.matcher(path.replace('\\', '/'));
        if (!m.find()) {
            return null;
        }
        int level = Integer.parseInt(m.group(1));
        String fileName = m.group(2);
        return new LodManifestEntry(path, level, fileName, sha256 == null ? "" : sha256);
    }

    private static boolean isValidZip(byte[] bytes) {
        return bytes != null && bytes.length >= 22
                && bytes[0] == 'P' && bytes[1] == 'K'
                && (bytes[2] == 3 || bytes[2] == 5) && (bytes[3] == 4 || bytes[3] == 6);
    }

    private static boolean isValidPng(byte[] bytes) {
        return bytes != null && bytes.length >= 24
                && (bytes[0] & 0xFF) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G';
    }

    private static String sanitizeHash(String raw) {
        if (raw == null) return "";
        String cleaned = raw.trim().replaceAll("[^a-zA-Z0-9_-]", "");
        return cleaned.length() > 64 ? cleaned.substring(0, 64) : cleaned;
    }

    private static String shortHash(String hash) {
        return hash.length() > 10 ? hash.substring(0, 10) : hash;
    }

    private static String trimTrailingSlash(String url) {
        String s = url.trim();
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static String resolveV1Base(String httpBaseUrl) {
        String base = trimTrailingSlash(httpBaseUrl);
        return base.endsWith("/v1") ? base : (base + "/v1");
    }

    private static String encodeBlobKeyPath(String blobKey) {
        String[] parts = blobKey.replace('\\', '/').split("/");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append('/');
            sb.append(URLEncoder.encode(parts[i], StandardCharsets.UTF_8).replace("+", "%20"));
        }
        return sb.toString();
    }

    private static final class ChunkAssembler {
        final int totalBytes;
        final String expectedSha256;
        final byte[] buffer;
        final boolean[] written;
        int receivedCount;

        ChunkAssembler(int totalBytes, String expectedSha256) {
            this.totalBytes = totalBytes;
            this.expectedSha256 = expectedSha256 == null ? "" : expectedSha256;
            this.buffer = new byte[totalBytes];
            this.written = new boolean[totalBytes];
        }

        synchronized byte[] accept(int offset, byte[] data) {
            if (offset < 0 || data == null || offset + data.length > totalBytes) {
                return null;
            }
            for (int i = 0; i < data.length; i++) {
                int idx = offset + i;
                buffer[idx] = data[i];
                if (!written[idx]) {
                    written[idx] = true;
                    receivedCount++;
                }
            }
            return receivedCount >= totalBytes ? buffer : null;
        }
    }
}
