package ai.frankrail.nav.net;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java client sync protocol helpers shared between {@code ClientUnifiedSyncManager}
 * and headless JUnit tests.
 */
public final class SyncProtocolHelper {

    public static final int NEIGHBORHOOD_RADIUS = 4; // 9x9 region tiles around player

    public record RegionEntry(int rx, int rz, String blobKey, String sha256, int sizeBytes) {}

    private SyncProtocolHelper() {
    }

    /**
     * Builds the {@code op="request_sync"} command payload.
     * Always reports the client's own local hashes (empty when refresh is needed),
     * NEVER the server's hashes from {@code S2C_SYNC_HELLO}.
     */
    public static JsonObject buildSyncRequestCommand(
            boolean needGraph,
            boolean needManifest,
            boolean needLod,
            String localGraphHash,
            String localManifestHash
    ) {
        JsonObject cmd = new JsonObject();
        cmd.addProperty("op", "request_sync");
        cmd.addProperty("client_hud", true);
        cmd.addProperty("graph_hash", needGraph ? "" : (localGraphHash == null ? "" : localGraphHash));
        cmd.addProperty("manifest_hash", needManifest ? "" : (localManifestHash == null ? "" : localManifestHash));
        cmd.addProperty("need_graph", needGraph);
        cmd.addProperty("need_manifest", needManifest);
        cmd.addProperty("need_lod", needLod);
        return cmd;
    }

    public static String normalizeRegionBlobKey(String rawKey, int rx, int rz) {
        String fallback = "regions/" + rx + "," + rz + ".zip";
        if (rawKey == null || rawKey.isBlank()) {
            return fallback;
        }
        String k = rawKey.trim().replace('\\', '/');
        while (k.startsWith("/")) {
            k = k.substring(1);
        }
        if (k.startsWith("region/")) {
            k = "regions/" + k.substring("region/".length());
        } else if (!k.startsWith("regions/")) {
            k = "regions/" + k;
        }
        return k.endsWith(".zip") ? k : fallback;
    }

    /**
     * Parses both JSON-array ({@code [{rx, rz, sha256, size, blob_key}, ...]}) and JSON-object
     * ({@code {"rx,rz": ...}}) {@code region_manifest.json} formats into normalized {@link RegionEntry} entries.
     */
    public static Map<String, RegionEntry> parseManifestRegions(byte[] manifestBytes) {
        Map<String, RegionEntry> out = new HashMap<>();
        if (manifestBytes == null || manifestBytes.length == 0) {
            return out;
        }
        JsonObject root = NavNetworking.parseJsonObject(new String(manifestBytes, StandardCharsets.UTF_8));
        if (!root.has("regions")) {
            return out;
        }
        JsonElement regionsElem = root.get("regions");
        if (regionsElem.isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : regionsElem.getAsJsonObject().entrySet()) {
                String[] parts = e.getKey().split(",");
                if (parts.length != 2) continue;
                int rx = Integer.parseInt(parts[0].trim());
                int rz = Integer.parseInt(parts[1].trim());
                String tileSha = "";
                int size = 0;
                String rawKey = "";
                if (e.getValue().isJsonObject()) {
                    JsonObject ro = e.getValue().getAsJsonObject();
                    if (ro.has("sha256")) tileSha = ro.get("sha256").getAsString();
                    if (ro.has("size")) size = ro.get("size").getAsInt();
                    if (ro.has("blob_key")) rawKey = ro.get("blob_key").getAsString();
                    else if (ro.has("path")) rawKey = ro.get("path").getAsString();
                } else if (e.getValue().isJsonPrimitive()) {
                    tileSha = e.getValue().getAsString();
                }
                String blobKey = normalizeRegionBlobKey(rawKey, rx, rz);
                out.put(rx + "," + rz, new RegionEntry(rx, rz, blobKey, tileSha, size));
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
                out.put(rx + "," + rz, new RegionEntry(rx, rz, blobKey, tileSha, size));
            }
        }
        return out;
    }

    /**
     * Selects priority tile fetches in strict order:
     * 1) dirty regions, 2) explicit viewport regions ({@code frankrail_nav:request_regions}),
     * 3) expanded 9x9 player neighborhood sorted nearest-first.
     */
    public static List<RegionEntry> selectPriorityFetches(
            Map<String, RegionEntry> manifestRegions,
            Set<String> dirtyKeys,
            List<int[]> viewportCoords,
            Path voxelCache,
            int playerRx,
            int playerRz
    ) {
        List<RegionEntry> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        if (dirtyKeys != null) {
            for (String coordKey : dirtyKeys) {
                RegionEntry entry = manifestRegions.get(coordKey);
                if (entry == null) continue;
                int dist = Math.max(Math.abs(entry.rx() - playerRx), Math.abs(entry.rz() - playerRz));
                Path existing = voxelCache.resolve(coordKey + ".zip");
                if ((dist <= NEIGHBORHOOD_RADIUS || Files.isRegularFile(existing)) && seen.add(coordKey)) {
                    result.add(entry);
                }
            }
        }

        if (viewportCoords != null) {
            for (int[] c : viewportCoords) {
                if (c == null || c.length < 2) continue;
                String coordKey = c[0] + "," + c[1];
                RegionEntry entry = manifestRegions.get(coordKey);
                if (entry != null && !Files.isRegularFile(voxelCache.resolve(coordKey + ".zip")) && seen.add(coordKey)) {
                    result.add(entry);
                }
            }
        }

        List<RegionEntry> nearby = new ArrayList<>();
        for (int dx = -NEIGHBORHOOD_RADIUS; dx <= NEIGHBORHOOD_RADIUS; dx++) {
            for (int dz = -NEIGHBORHOOD_RADIUS; dz <= NEIGHBORHOOD_RADIUS; dz++) {
                String coordKey = (playerRx + dx) + "," + (playerRz + dz);
                if (seen.contains(coordKey)) continue;
                RegionEntry entry = manifestRegions.get(coordKey);
                if (entry != null && !Files.isRegularFile(voxelCache.resolve(coordKey + ".zip")) && seen.add(coordKey)) {
                    nearby.add(entry);
                }
            }
        }
        nearby.sort(Comparator.comparingInt(e -> {
            int ddx = e.rx() - playerRx;
            int ddz = e.rz() - playerRz;
            return ddx * ddx + ddz * ddz;
        }));
        result.addAll(nearby);
        return result;
    }

    /**
     * Client-side cache prune policy: NEVER passes a manifest whitelist to orphan-delete
     * user-explored or valid manifest VoxelMap {@code X,Z.zip} tiles; enforces only temp cleanup,
     * TTL expiration, and LRU quota while sparing protected vicinity/viewport keys.
     */
    public static DiskCachePruner.PruneResult pruneClientTileDir(
            Path voxelCache,
            ClientCacheConfig cfg,
            Set<String> protectedKeys,
            long nowMillis
    ) {
        ClientCacheConfig c = cfg == null ? ClientCacheConfig.defaults() : cfg;
        return DiskCachePruner.pruneTileDirectory(
                voxelCache,
                c.cacheExpireDays(),
                c.maxTileCacheMb(),
                null,
                protectedKeys,
                nowMillis
        );
    }
}
