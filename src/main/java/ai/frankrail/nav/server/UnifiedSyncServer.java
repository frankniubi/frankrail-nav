package ai.frankrail.nav.server;

import ai.frankrail.nav.net.BlobStreamQueue;
import ai.frankrail.nav.net.DiskCachePruner;
import ai.frankrail.nav.net.NavNetworking;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Unified server-side distribution hub for both {@code nav_graph.bin.gz} and VoxelMap surface tiles
 * ({@code region_manifest.json}, {@code lod/L2..L4/*.png}, {@code regions/X,Z.zip}).
 *
 * <p>Supports dual transport out of the box:
 * <ul>
 *   <li>Zero-config built-in rate-limited {@code S2C_BLOB_CHUNK} streaming (&lt;= 24 KiB/tick/player),
 *       requiring zero extra firewall ports on Multicraft hosts.</li>
 *   <li>Optional embedded async JDK {@link HttpServer} authenticated by 15-minute stateless
 *       HMAC-SHA256 Bearer tokens for high-throughput off-Netty tile retrieval.</li>
 * </ul>
 */
public final class UnifiedSyncServer {

	private static final Logger LOGGER = LoggerFactory.getLogger("frankrail_nav");

	public static final long TOKEN_TTL_SECONDS = 900L; // 15 minutes
	public static final int DEFAULT_TILE_MAX_AGE_DAYS = 30;
	public static final int DEFAULT_MAX_SYNC_DISK_MB = 512;
	private static final String BUNDLED_GRAPH_RESOURCE = "/assets/frankrail_nav/data/nav_graph.bin.gz";
	private static final Pattern SAFE_BLOB_KEY = Pattern.compile("^[a-zA-Z0-9_.,/\\-]+$");

	private final Path configDir;
	private final Path syncDir;
	private final BlobStreamQueue blobStreamQueue;
	private final byte[] hmacSecret;
	private final SecureRandom secureRandom = new SecureRandom();
	private final Set<UUID> revokedPlayers = ConcurrentHashMap.newKeySet();

	private volatile ServerSyncConfig config = ServerSyncConfig.defaults();
	private volatile byte[] graphBytes = new byte[0];
	private volatile String graphHash = "";
	private volatile byte[] manifestBytes = new byte[0];
	private volatile String manifestHash = "";
	private volatile Map<String, String> manifestBlobHashes = Map.of();

	private HttpServer httpServer;
	private ExecutorService httpExecutor;

	public record ServerSyncConfig(
			boolean httpEnabled,
			String httpBindHost,
			int httpPort,
			String httpPublicBaseUrl,
			String worldFolder,
			boolean enableChunkFallback,
			long tokenTtlSeconds,
			int tileMaxAgeDays,
			int maxSyncDiskMb,
			boolean pruneOrphansOnStartup
	) {
		public ServerSyncConfig {
			httpBindHost = (httpBindHost == null || httpBindHost.isBlank()) ? "127.0.0.1" : httpBindHost;
			httpPublicBaseUrl = httpPublicBaseUrl == null ? "" : httpPublicBaseUrl;
			worldFolder = (worldFolder == null || worldFolder.isBlank()) ? "world2" : worldFolder;
			tokenTtlSeconds = tokenTtlSeconds <= 0L ? TOKEN_TTL_SECONDS : tokenTtlSeconds;
			tileMaxAgeDays = Math.max(0, tileMaxAgeDays);
			maxSyncDiskMb = Math.max(0, maxSyncDiskMb);
		}

		public static ServerSyncConfig defaults() {
			return new ServerSyncConfig(
					false, "127.0.0.1", 25580, "", "world2", true,
					TOKEN_TTL_SECONDS, DEFAULT_TILE_MAX_AGE_DAYS, DEFAULT_MAX_SYNC_DISK_MB, true
			);
		}

		public ServerSyncConfig withCacheLimits(int newMaxDiskMb, int newMaxAgeDays) {
			return new ServerSyncConfig(
					httpEnabled, httpBindHost, httpPort, httpPublicBaseUrl, worldFolder, enableChunkFallback,
					tokenTtlSeconds, Math.max(0, newMaxAgeDays), Math.max(0, newMaxDiskMb), pruneOrphansOnStartup
			);
		}
	}

	public record ServerCacheStatus(
			int regionTileCount,
			long regionBytes,
			int tileMaxAgeDays,
			int maxSyncDiskMb,
			long tokenTtlSeconds,
			boolean pruneOrphansOnStartup
	) {}

	public UnifiedSyncServer(Path configDir) {
		this.configDir = configDir;
		this.syncDir = configDir.resolve("sync");
		this.blobStreamQueue = new BlobStreamQueue();
		this.hmacSecret = new byte[32];
		this.secureRandom.nextBytes(this.hmacSecret);
	}

	public Path configDir() {
		return configDir;
	}

	public Path syncDir() {
		return syncDir;
	}

	public String graphHash() {
		return graphHash;
	}

	public int graphByteLength() {
		return graphBytes.length;
	}

	public String manifestHash() {
		return manifestHash;
	}

	public ServerSyncConfig config() {
		return config;
	}

	public void start() {
		try {
			Files.createDirectories(configDir);
			Files.createDirectories(syncDir);
		} catch (IOException e) {
			LOGGER.warn("Failed to create frankrail_nav sync directories: {}", e.getMessage());
		}
		loadConfig();
		reloadAssets();
		DiskCachePruner.PruneResult startupPrune = pruneSyncCache(config.pruneOrphansOnStartup());
		if (startupPrune.totalDeleted() > 0) {
			LOGGER.info("Startup sync cache prune removed {} files (temp={}, orphans={}, expired={}, lru={}), freed {} bytes",
					startupPrune.totalDeleted(), startupPrune.deletedTemp(), startupPrune.deletedOrphans(),
					startupPrune.deletedExpired(), startupPrune.deletedLru(), startupPrune.bytesFreed());
		}
		if (config.httpEnabled()) {
			startHttpServer();
		}
	}

	public void stop() {
		if (httpServer != null) {
			httpServer.stop(0);
			httpServer = null;
		}
		if (httpExecutor != null) {
			httpExecutor.shutdownNow();
			httpExecutor = null;
		}
	}

	public void loadConfig() {
		Path cfgPath = configDir.resolve("server.json");
		if (!Files.exists(cfgPath)) {
			this.config = ServerSyncConfig.defaults();
			saveConfig();
			return;
		}
		try {
			JsonObject obj = NavNetworking.parseJsonObject(Files.readString(cfgPath, StandardCharsets.UTF_8));
			boolean httpEnabled = obj.has("httpEnabled") && obj.get("httpEnabled").getAsBoolean();
			String bindHost = obj.has("httpBindHost") ? obj.get("httpBindHost").getAsString() : "127.0.0.1";
			int port = obj.has("httpPort") ? obj.get("httpPort").getAsInt() : 25580;
			String publicUrl = obj.has("httpPublicBaseUrl") ? obj.get("httpPublicBaseUrl").getAsString().trim() : "";
			while (publicUrl.endsWith("/")) {
				publicUrl = publicUrl.substring(0, publicUrl.length() - 1);
			}
			String worldFolder = obj.has("worldFolder") ? obj.get("worldFolder").getAsString() : "world2";
			boolean fallback = !obj.has("enableChunkFallback") || obj.get("enableChunkFallback").getAsBoolean();
			long tokenTtl = obj.has("tokenTtlSeconds") ? obj.get("tokenTtlSeconds").getAsLong() : TOKEN_TTL_SECONDS;
			int maxAgeDays = obj.has("tileMaxAgeDays") ? obj.get("tileMaxAgeDays").getAsInt() : DEFAULT_TILE_MAX_AGE_DAYS;
			int maxDiskMb = obj.has("maxSyncDiskMb") ? obj.get("maxSyncDiskMb").getAsInt() : DEFAULT_MAX_SYNC_DISK_MB;
			boolean pruneOrphans = !obj.has("pruneOrphansOnStartup") || obj.get("pruneOrphansOnStartup").getAsBoolean();
			this.config = new ServerSyncConfig(
					httpEnabled, bindHost, port, publicUrl, worldFolder, fallback,
					tokenTtl, maxAgeDays, maxDiskMb, pruneOrphans
			);
		} catch (Exception e) {
			LOGGER.warn("Failed to parse server.json, using defaults: {}", e.getMessage());
			this.config = ServerSyncConfig.defaults();
		}
	}

	public void saveConfig() {
		Path cfgPath = configDir.resolve("server.json");
		ServerSyncConfig cur = this.config;
		JsonObject obj = new JsonObject();
		obj.addProperty("httpEnabled", cur.httpEnabled());
		obj.addProperty("httpBindHost", cur.httpBindHost());
		obj.addProperty("httpPort", cur.httpPort());
		obj.addProperty("httpPublicBaseUrl", cur.httpPublicBaseUrl());
		obj.addProperty("worldFolder", cur.worldFolder());
		obj.addProperty("enableChunkFallback", cur.enableChunkFallback());
		obj.addProperty("tokenTtlSeconds", cur.tokenTtlSeconds());
		obj.addProperty("tileMaxAgeDays", cur.tileMaxAgeDays());
		obj.addProperty("maxSyncDiskMb", cur.maxSyncDiskMb());
		obj.addProperty("pruneOrphansOnStartup", cur.pruneOrphansOnStartup());
		try {
			DiskCachePruner.atomicWrite(cfgPath, NavNetworking.GSON.toJson(obj).getBytes(StandardCharsets.UTF_8));
		} catch (IOException e) {
			LOGGER.warn("Failed to save server.json: {}", e.getMessage());
		}
	}

	public ServerCacheStatus getCacheStatus() {
		Path regionsDir = syncDir.resolve("regions");
		ServerSyncConfig cur = this.config;
		return new ServerCacheStatus(
				DiskCachePruner.countRegionFiles(regionsDir),
				DiskCachePruner.measureRegionDirBytes(regionsDir),
				cur.tileMaxAgeDays(),
				cur.maxSyncDiskMb(),
				cur.tokenTtlSeconds(),
				cur.pruneOrphansOnStartup()
		);
	}

	public DiskCachePruner.PruneResult updateCacheLimits(Integer newMaxDiskMb, Integer newMaxAgeDays) {
		ServerSyncConfig cur = this.config;
		int mb = newMaxDiskMb != null ? Math.max(0, newMaxDiskMb) : cur.maxSyncDiskMb();
		int days = newMaxAgeDays != null ? Math.max(0, newMaxAgeDays) : cur.tileMaxAgeDays();
		this.config = cur.withCacheLimits(mb, days);
		saveConfig();
		return pruneSyncCache(this.config.pruneOrphansOnStartup());
	}

	/**
	 * Enforces server-side temp/orphan cleanup, {@code tileMaxAgeDays} TTL expiration, and
	 * {@code maxSyncDiskMb} LRU quota eviction, rebuilding {@code region_manifest.json} in memory
	 * and on disk cleanly whenever any region tile is removed.
	 */
	public DiskCachePruner.PruneResult pruneSyncCache(boolean includeOrphans) {
		return pruneSyncCacheAt(includeOrphans, -1L, System.currentTimeMillis());
	}

	/**
	 * Deterministic time/quota overload for unit testing and controlled maintenance.
	 * Pass {@code maxDiskBytesOverride < 0} to use configured {@code maxSyncDiskMb}.
	 */
	public synchronized DiskCachePruner.PruneResult pruneSyncCacheAt(
			boolean includeOrphans,
			long maxDiskBytesOverride,
			long nowMillis
	) {
		int extraTemp = DiskCachePruner.cleanTempFiles(syncDir);
		Path lodDir = syncDir.resolve("lod");
		if (Files.isDirectory(lodDir)) {
			extraTemp += DiskCachePruner.cleanTempFiles(lodDir);
		}
		Path regionsDir = syncDir.resolve("regions");
		if (!Files.isDirectory(regionsDir)) {
			return extraTemp > 0
					? new DiskCachePruner.PruneResult(extraTemp, 0, 0, 0, 0L, 0L, 0, Set.of())
					: DiskCachePruner.PruneResult.EMPTY;
		}

		Set<String> manifestRegionKeys = includeOrphans ? extractManifestRegionKeys() : null;
		ServerSyncConfig cur = this.config;
		long maxBytes = maxDiskBytesOverride >= 0L
				? maxDiskBytesOverride
				: (cur.maxSyncDiskMb() <= 0 ? 0L : cur.maxSyncDiskMb() * 1024L * 1024L);

		DiskCachePruner.PruneResult res = DiskCachePruner.pruneTileDirectoryBytes(
				regionsDir,
				cur.tileMaxAgeDays(),
				maxBytes,
				manifestRegionKeys,
				Set.of(),
				nowMillis
		);

		if (!res.removedRegionKeys().isEmpty()) {
			rebuildManifestExcluding(res.removedRegionKeys());
		}
		if (extraTemp > 0) {
			return new DiskCachePruner.PruneResult(
					res.deletedTemp() + extraTemp,
					res.deletedOrphans(),
					res.deletedExpired(),
					res.deletedLru(),
					res.bytesFreed(),
					res.remainingBytes(),
					res.remainingRegionFiles(),
					res.removedRegionKeys()
			);
		}
		return res;
	}

	private Set<String> extractManifestRegionKeys() {
		Set<String> keys = new HashSet<>();
		for (String blobKey : this.manifestBlobHashes.keySet()) {
			if (blobKey.startsWith("regions/") && blobKey.endsWith(".zip")) {
				keys.add(blobKey.substring("regions/".length(), blobKey.length() - 4));
			}
		}
		return keys;
	}

	private void rebuildManifestExcluding(Set<String> removedRegionKeys) {
		if (removedRegionKeys == null || removedRegionKeys.isEmpty() || this.manifestBytes.length == 0) {
			return;
		}
		try {
			JsonObject root = NavNetworking.parseJsonObject(new String(this.manifestBytes, StandardCharsets.UTF_8));
			boolean changed = false;
			if (root.has("regions")) {
				JsonElement regionsElem = root.get("regions");
				if (regionsElem.isJsonArray()) {
					JsonArray kept = new JsonArray();
					for (JsonElement el : regionsElem.getAsJsonArray()) {
						if (el.isJsonObject()) {
							JsonObject ro = el.getAsJsonObject();
							if (ro.has("rx") && ro.has("rz")) {
								String rk = ro.get("rx").getAsInt() + "," + ro.get("rz").getAsInt();
								if (removedRegionKeys.contains(rk)) {
									changed = true;
									continue;
								}
							}
						}
						kept.add(el);
					}
					root.add("regions", kept);
				} else if (regionsElem.isJsonObject()) {
					JsonObject oldObj = regionsElem.getAsJsonObject();
					JsonObject keptObj = new JsonObject();
					for (Map.Entry<String, JsonElement> e : oldObj.entrySet()) {
						if (removedRegionKeys.contains(e.getKey().trim())) {
							changed = true;
							continue;
						}
						keptObj.add(e.getKey(), e.getValue());
					}
					root.add("regions", keptObj);
				}
			}
			if (changed) {
				root.remove("manifest_hash");
				byte[] raw = NavNetworking.GSON.toJson(root).getBytes(StandardCharsets.UTF_8);
				String newHash = NavNetworking.sha256Hex(raw);
				root.addProperty("manifest_hash", newHash);
				byte[] finalBytes = NavNetworking.GSON.toJson(root).getBytes(StandardCharsets.UTF_8);
				this.manifestBytes = finalBytes;
				this.manifestHash = NavNetworking.sha256Hex(finalBytes);
				this.manifestBlobHashes = indexManifestHashes(finalBytes);
				Path manifestPath = syncDir.resolve("region_manifest.json");
				if (Files.isRegularFile(manifestPath)) {
					DiskCachePruner.atomicWrite(manifestPath, finalBytes);
				}
			}
		} catch (Exception e) {
			LOGGER.warn("Failed rebuilding region_manifest.json after cache prune: {}", e.getMessage());
		}
	}

	/**
	 * Hot-reloads {@code nav_graph.bin.gz} (disk override first, else bundled classpath resource)
	 * and {@code sync/region_manifest.json}.
	 */
	public void reloadAssets() {
		// 1. Load nav_graph.bin.gz bytes
		byte[] loadedGraph = new byte[0];
		Path overrideGraph = configDir.resolve("nav_graph.bin.gz");
		if (Files.isRegularFile(overrideGraph)) {
			try {
				loadedGraph = Files.readAllBytes(overrideGraph);
			} catch (IOException e) {
				LOGGER.warn("Could not read disk nav_graph.bin.gz: {}", e.getMessage());
			}
		}
		if (loadedGraph.length == 0) {
			try (InputStream in = UnifiedSyncServer.class.getResourceAsStream(BUNDLED_GRAPH_RESOURCE)) {
				if (in != null) {
					loadedGraph = in.readAllBytes();
				}
			} catch (IOException e) {
				LOGGER.warn("Could not read bundled nav_graph.bin.gz: {}", e.getMessage());
			}
		}
		this.graphBytes = loadedGraph;
		this.graphHash = loadedGraph.length > 0 ? NavNetworking.sha256Hex(loadedGraph) : "";

		// 2. Load region_manifest.json if present
		Path manifestPath = syncDir.resolve("region_manifest.json");
		if (Files.isRegularFile(manifestPath)) {
			try {
				byte[] raw = Files.readAllBytes(manifestPath);
				this.manifestBytes = raw;
				this.manifestHash = NavNetworking.sha256Hex(raw);
				this.manifestBlobHashes = indexManifestHashes(raw);
			} catch (IOException e) {
				LOGGER.warn("Could not read region_manifest.json: {}", e.getMessage());
			}
		} else {
			JsonObject emptyManifest = new JsonObject();
			emptyManifest.addProperty("version", 1);
			emptyManifest.add("regions", new JsonArray());
			emptyManifest.add("lods", new JsonArray());
			byte[] raw = NavNetworking.GSON.toJson(emptyManifest).getBytes(StandardCharsets.UTF_8);
			this.manifestBytes = raw;
			this.manifestHash = NavNetworking.sha256Hex(raw);
			this.manifestBlobHashes = Map.of();
		}
	}

	private static Map<String, String> indexManifestHashes(byte[] raw) {
		Map<String, String> out = new HashMap<>();
		JsonObject obj = NavNetworking.parseJsonObject(new String(raw, StandardCharsets.UTF_8));
		if (obj.has("lods") && obj.get("lods").isJsonArray()) {
			for (JsonElement el : obj.getAsJsonArray("lods")) {
				if (!el.isJsonObject()) continue;
				JsonObject o = el.getAsJsonObject();
				if (o.has("path") && o.has("sha256")) {
					out.put(normalizeBlobKey(o.get("path").getAsString()), o.get("sha256").getAsString());
				}
			}
		}
		if (obj.has("regions")) {
			JsonElement regElem = obj.get("regions");
			if (regElem.isJsonArray()) {
				for (JsonElement el : regElem.getAsJsonArray()) {
					if (!el.isJsonObject()) continue;
					JsonObject o = el.getAsJsonObject();
					if (o.has("rx") && o.has("rz") && o.has("sha256")) {
						String key = "regions/" + o.get("rx").getAsInt() + "," + o.get("rz").getAsInt() + ".zip";
						out.put(key, o.get("sha256").getAsString());
					}
				}
			} else if (regElem.isJsonObject()) {
				for (Map.Entry<String, JsonElement> e : regElem.getAsJsonObject().entrySet()) {
					String[] parts = e.getKey().split(",");
					if (parts.length != 2) continue;
					String sha = "";
					if (e.getValue().isJsonPrimitive()) {
						sha = e.getValue().getAsString();
					} else if (e.getValue().isJsonObject() && e.getValue().getAsJsonObject().has("sha256")) {
						sha = e.getValue().getAsJsonObject().get("sha256").getAsString();
					}
					String key = "regions/" + parts[0].trim() + "," + parts[1].trim() + ".zip";
					out.put(key, sha);
				}
			}
		}
		return Map.copyOf(out);
	}

	// ---- Sync Hello & Rate-Limited Chunk Streaming ----

	public NavNetworking.SyncHello buildSyncHello(UUID playerId, String resolvedWorldFolder) {
		String httpBase = (config.httpEnabled() && !config.httpPublicBaseUrl().isEmpty())
				? config.httpPublicBaseUrl()
				: "";
		String token = httpBase.isEmpty() ? "" : issueBearerToken(playerId, Instant.now().getEpochSecond());
		String folder = (resolvedWorldFolder != null && !resolvedWorldFolder.isBlank())
				? resolvedWorldFolder
				: config.worldFolder();
		return new NavNetworking.SyncHello(
				graphHash,
				graphBytes.length,
				httpBase,
				token,
				folder,
				manifestHash
		);
	}

	public void sendSyncHello(ServerPlayerEntity player, String worldFolder) {
		if (player == null || !ServerPlayNetworking.canSend(player, NavNetworking.S2C_SYNC_HELLO)) {
			return;
		}
		NavNetworking.SyncHello hello = buildSyncHello(player.getUuid(), worldFolder);
		ServerPlayNetworking.send(player, NavNetworking.S2C_SYNC_HELLO, NavNetworking.encodeSyncHello(hello));
	}

	/**
	 * Queues a blob for rate-limited {@code S2C_BLOB_CHUNK} streaming to {@code playerId}.
	 */
	public boolean requestBlob(UUID playerId, String rawBlobKey, boolean highPriority) {
		String key = normalizeBlobKey(rawBlobKey);
		if (key == null) {
			return false;
		}
		byte[] bytes = loadBlobBytes(key);
		if (bytes == null) {
			return false;
		}
		String sha = hashForBlob(key, bytes);
		return blobStreamQueue.enqueue(playerId, key, bytes, sha, highPriority);
	}

	/**
	 * Handles a client {@code request_sync} command: enqueues graph, manifest, and L2..L4 bootstrap LODs if stale.
	 */
	public void handleSyncRequest(UUID playerId, JsonObject cmd) {
		if (!config.enableChunkFallback()) {
			return;
		}
		String clientGraphHash = cmd.has("graph_hash") ? cmd.get("graph_hash").getAsString() : "";
		String clientManifestHash = cmd.has("manifest_hash") ? cmd.get("manifest_hash").getAsString() : "";
		boolean needGraph = !cmd.has("need_graph") || cmd.get("need_graph").getAsBoolean();
		boolean needManifest = !cmd.has("need_manifest") || cmd.get("need_manifest").getAsBoolean();
		boolean needLod = cmd.has("need_lod") && cmd.get("need_lod").getAsBoolean();

		if (needGraph && graphBytes.length > 0 && !graphHash.equals(clientGraphHash)) {
			blobStreamQueue.enqueue(playerId, "nav_graph.bin.gz", graphBytes, graphHash, true);
		}
		if (needManifest && manifestBytes.length > 0 && !manifestHash.equals(clientManifestHash)) {
			blobStreamQueue.enqueue(playerId, "region_manifest.json", manifestBytes, manifestHash, true);
		}
		if (needLod) {
			for (String key : manifestBlobHashes.keySet()) {
				if (key.startsWith("lod/L2/") || key.startsWith("lod/L3/") || key.startsWith("lod/L4/")
						|| key.startsWith("lod/2/") || key.startsWith("lod/3/") || key.startsWith("lod/4/")) {
					requestBlob(playerId, key, false);
				}
			}
		}
	}

	public void onPlayerDisconnect(UUID playerId) {
		blobStreamQueue.removePlayer(playerId);
	}

	public void revokePlayer(UUID playerId) {
		revokedPlayers.add(playerId);
		blobStreamQueue.removePlayer(playerId);
	}

	/**
	 * Pumps rate-limited {@code S2C_BLOB_CHUNK} packets on server tick (&lt;= 24 KiB/tick/player).
	 */
	public void tick(MinecraftServer server) {
		blobStreamQueue.tick((playerId, chunk) -> {
			ServerPlayerEntity player = server.getPlayerManager().getPlayer(playerId);
			if (player != null && ServerPlayNetworking.canSend(player, NavNetworking.S2C_BLOB_CHUNK)) {
				ServerPlayNetworking.send(player, NavNetworking.S2C_BLOB_CHUNK, NavNetworking.encodeBlobChunk(chunk));
			}
		});
	}

	/**
	 * Broadcasts dirty surface region notifications to online players via {@code S2C_NAV_DELTA}.
	 */
	public void broadcastDirtyRegions(MinecraftServer server, List<int[]> dirtyRegions) {
		if (server == null || dirtyRegions == null || dirtyRegions.isEmpty()) {
			return;
		}
		JsonObject delta = new JsonObject();
		delta.addProperty("kind", "dirty_regions");
		delta.addProperty("manifest_hash", manifestHash);
		JsonArray arr = new JsonArray();
		for (int[] rz : dirtyRegions) {
			if (rz != null && rz.length >= 2) {
				JsonArray pair = new JsonArray();
				pair.add(rz[0]);
				pair.add(rz[1]);
				arr.add(pair);
			}
		}
		delta.add("regions", arr);
		for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
			if (ServerPlayNetworking.canSend(player, NavNetworking.S2C_NAV_DELTA)) {
				ServerPlayNetworking.send(player, NavNetworking.S2C_NAV_DELTA, NavNetworking.encodeDelta(delta));
			}
		}
	}

	// ---- Blob Resolution & Strict Path Validation ----

	public static String normalizeBlobKey(String raw) {
		if (raw == null || raw.isBlank()) {
			return null;
		}
		String key = raw.trim().replace('\\', '/');
		while (key.startsWith("/")) {
			key = key.substring(1);
		}
		if (key.startsWith("region/")) {
			key = "regions/" + key.substring("region/".length());
		}
		if (key.contains("..") || key.startsWith("/") || !SAFE_BLOB_KEY.matcher(key).matches()) {
			return null;
		}
		// Whitelist strictly safe data-domain prefixes
		if ("nav_graph.bin.gz".equals(key)
				|| "region_manifest.json".equals(key)
				|| key.startsWith("lod/")
				|| key.startsWith("regions/")) {
			return key;
		}
		return null;
	}

	public byte[] loadBlobBytes(String normalizedKey) {
		if (normalizedKey == null) {
			return null;
		}
		if ("nav_graph.bin.gz".equals(normalizedKey)) {
			return graphBytes.length > 0 ? graphBytes : null;
		}
		if ("region_manifest.json".equals(normalizedKey)) {
			return manifestBytes.length > 0 ? manifestBytes : null;
		}
		Path resolved = syncDir.resolve(normalizedKey).normalize();
		if (!resolved.startsWith(syncDir.normalize()) || !Files.isRegularFile(resolved)) {
			return null;
		}
		try {
			return Files.readAllBytes(resolved);
		} catch (IOException e) {
			return null;
		}
	}

	private String hashForBlob(String normalizedKey, byte[] bytes) {
		if ("nav_graph.bin.gz".equals(normalizedKey)) {
			return graphHash;
		}
		if ("region_manifest.json".equals(normalizedKey)) {
			return manifestHash;
		}
		String cached = manifestBlobHashes.get(normalizedKey);
		return (cached != null && !cached.isEmpty()) ? cached : NavNetworking.sha256Hex(bytes);
	}

	// ---- Stateless 15-min HMAC-SHA256 Bearer Tokens ----

	public String issueBearerToken(UUID playerId, long nowEpochSec) {
		long ttl = config.tokenTtlSeconds() > 0L ? config.tokenTtlSeconds() : TOKEN_TTL_SECONDS;
		long exp = nowEpochSec + ttl;
		byte[] nonceBytes = new byte[6];
		secureRandom.nextBytes(nonceBytes);
		String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(nonceBytes);
		String payload = "v1." + playerId.toString() + "." + exp + "." + nonce;
		String sig = computeHmacBase64Url(payload);
		return payload + "." + sig;
	}

	public boolean verifyBearerToken(String token, long nowEpochSec) {
		if (token == null || token.isBlank()) {
			return false;
		}
		int lastDot = token.lastIndexOf('.');
		if (lastDot <= 0 || lastDot >= token.length() - 1) {
			return false;
		}
		String payload = token.substring(0, lastDot);
		String providedSig = token.substring(lastDot + 1);
		String expectedSig = computeHmacBase64Url(payload);
		if (!MessageDigest.isEqual(
				providedSig.getBytes(StandardCharsets.UTF_8),
				expectedSig.getBytes(StandardCharsets.UTF_8))) {
			return false;
		}
		String[] parts = payload.split("\\.");
		if (parts.length != 4 || !"v1".equals(parts[0])) {
			return false;
		}
		try {
			UUID uuid = UUID.fromString(parts[1]);
			if (revokedPlayers.contains(uuid)) {
				return false;
			}
			long exp = Long.parseLong(parts[2]);
			return nowEpochSec <= exp;
		} catch (Exception e) {
			return false;
		}
	}

	private String computeHmacBase64Url(String payload) {
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(new SecretKeySpec(hmacSecret, "HmacSHA256"));
			byte[] raw = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
			return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
		} catch (Exception e) {
			throw new IllegalStateException("HMAC-SHA256 unavailable", e);
		}
	}

	// ---- Embedded Async JDK HttpServer (Optional) ----

	public int startHttpServerForTest(String bindHost, int port) throws IOException {
		startHttpServerInternal(bindHost, port);
		int actualPort = httpServer.getAddress().getPort();
		ServerSyncConfig cur = this.config;
		this.config = new ServerSyncConfig(true, bindHost, actualPort,
				"http://" + bindHost + ":" + actualPort + "/v1", cur.worldFolder(), true,
				cur.tokenTtlSeconds(), cur.tileMaxAgeDays(), cur.maxSyncDiskMb(), cur.pruneOrphansOnStartup());
		return actualPort;
	}

	private void startHttpServer() {
		try {
			startHttpServerInternal(config.httpBindHost(), config.httpPort());
			LOGGER.info("FrankRail Nav sync HTTP endpoint listening on {}:{}", config.httpBindHost(), httpServer.getAddress().getPort());
		} catch (IOException e) {
			LOGGER.warn("Could not start optional sync HTTP server ({}), falling back to packet chunk streaming.", e.getMessage());
		}
	}

	private void startHttpServerInternal(String host, int port) throws IOException {
		stop();
		HttpServer srv = HttpServer.create(new InetSocketAddress(host, port), 32);
		AtomicInteger threadId = new AtomicInteger(1);
		ExecutorService exec = Executors.newFixedThreadPool(4, r -> {
			Thread t = new Thread(r, "frankrail-nav-http-" + threadId.getAndIncrement());
			t.setDaemon(true);
			return t;
		});
		srv.setExecutor(exec);
		srv.createContext("/v1/", this::handleHttpRequest);
		srv.start();
		this.httpServer = srv;
		this.httpExecutor = exec;
	}

	private void handleHttpRequest(HttpExchange ex) throws IOException {
		try {
			if (!"GET".equalsIgnoreCase(ex.getRequestMethod()) && !"HEAD".equalsIgnoreCase(ex.getRequestMethod())) {
				sendEmptyStatus(ex, 405);
				return;
			}
			String auth = ex.getRequestHeaders().getFirst("Authorization");
			if (auth == null || !auth.startsWith("Bearer ")) {
				sendEmptyStatus(ex, 401);
				return;
			}
			String token = auth.substring("Bearer ".length()).trim();
			if (!verifyBearerToken(token, Instant.now().getEpochSecond())) {
				sendEmptyStatus(ex, 401);
				return;
			}

			String path = ex.getRequestURI().getPath();
			if ("/v1/health".equals(path)) {
				sendEmptyStatus(ex, 204);
				return;
			}
			String rel = path.startsWith("/v1/blob/") ? path.substring("/v1/blob/".length())
					: path.startsWith("/v1/") ? path.substring("/v1/".length())
					: "";
			String blobKey = normalizeBlobKey(rel);
			if (blobKey == null) {
				sendEmptyStatus(ex, 400);
				return;
			}
			byte[] data = loadBlobBytes(blobKey);
			if (data == null) {
				sendEmptyStatus(ex, 404);
				return;
			}
			String etag = "\"" + hashForBlob(blobKey, data) + "\"";
			String ifNoneMatch = ex.getRequestHeaders().getFirst("If-None-Match");
			if (etag.equals(ifNoneMatch)) {
				ex.getResponseHeaders().set("ETag", etag);
				sendEmptyStatus(ex, 304);
				return;
			}

			ex.getResponseHeaders().set("Content-Type", contentTypeFor(blobKey));
			ex.getResponseHeaders().set("ETag", etag);
			ex.getResponseHeaders().set("Cache-Control",
					blobKey.endsWith(".json") ? "private, max-age=30" : "private, max-age=3600");
			if ("HEAD".equalsIgnoreCase(ex.getRequestMethod())) {
				ex.sendResponseHeaders(200, -1);
				return;
			}
			ex.sendResponseHeaders(200, data.length);
			try (OutputStream os = ex.getResponseBody()) {
				os.write(data);
			}
		} finally {
			ex.close();
		}
	}

	private static void sendEmptyStatus(HttpExchange ex, int code) throws IOException {
		ex.sendResponseHeaders(code, -1);
	}

	private static String contentTypeFor(String blobKey) {
		if (blobKey.endsWith(".json")) return "application/json; charset=utf-8";
		if (blobKey.endsWith(".png")) return "image/png";
		if (blobKey.endsWith(".zip")) return "application/zip";
		if (blobKey.endsWith(".gz")) return "application/gzip";
		return "application/octet-stream";
	}
}
