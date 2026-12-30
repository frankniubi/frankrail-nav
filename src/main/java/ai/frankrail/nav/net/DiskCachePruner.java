package ai.frankrail.nav.net;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Shared pure-Java disk cache expiration, LRU quota enforcement, orphan cleanup,
 * and atomic file I/O utility used by both client ({@code ClientUnifiedSyncManager})
 * and server ({@code UnifiedSyncServer}).
 */
public final class DiskCachePruner {

    private static final long MILLIS_PER_DAY = 86_400_000L;
    private static final Pattern REGION_ZIP_NAME = Pattern.compile("^(-?\\d+),(-?\\d+)\\.zip$");

    private DiskCachePruner() {
    }

    public record PruneResult(
            int deletedTemp,
            int deletedOrphans,
            int deletedExpired,
            int deletedLru,
            long bytesFreed,
            long remainingBytes,
            int remainingRegionFiles,
            Set<String> removedRegionKeys
    ) {
        public static final PruneResult EMPTY = new PruneResult(0, 0, 0, 0, 0L, 0L, 0, Set.of());

        public int totalDeleted() {
            return deletedTemp + deletedOrphans + deletedExpired + deletedLru;
        }
    }

    private record RegionFileInfo(Path path, String regionKey, long sizeBytes, long lastModifiedMs) {}

    /**
     * Deletes every superseded {@code nav_graph_*.bin.gz} file in {@code navCacheDir} except {@code keepFile},
     * guaranteeing at most 1 cached navigation graph file remains on disk, and removes leftover temp files.
     *
     * @return number of deleted files.
     */
    public static int pruneOldNavGraphs(Path navCacheDir, Path keepFile) {
        if (navCacheDir == null || !Files.isDirectory(navCacheDir)) {
            return 0;
        }
        Path keepNorm = keepFile == null ? null : keepFile.toAbsolutePath().normalize();
        int deleted = 0;
        List<Path> graphFiles = new ArrayList<>();
        try (Stream<Path> stream = Files.list(navCacheDir)) {
            for (Path p : stream.toList()) {
                if (!Files.isRegularFile(p)) {
                    continue;
                }
                String name = p.getFileName().toString();
                if (isTempArtifact(name)) {
                    if (deleteQuietly(p)) {
                        deleted++;
                    }
                    continue;
                }
                if (name.startsWith("nav_graph_") && name.endsWith(".bin.gz")) {
                    graphFiles.add(p);
                }
            }
        } catch (IOException ignored) {
            return deleted;
        }

        if (keepNorm == null && !graphFiles.isEmpty()) {
            graphFiles.sort(Comparator.comparingLong(DiskCachePruner::safeLastModifiedMs).reversed());
            keepNorm = graphFiles.get(0).toAbsolutePath().normalize();
        }
        for (Path p : graphFiles) {
            Path norm = p.toAbsolutePath().normalize();
            if (keepNorm != null && norm.equals(keepNorm)) {
                continue;
            }
            if (deleteQuietly(p)) {
                deleted++;
            }
        }
        return deleted;
    }

    /**
     * Removes any leftover {@code *.tmp}, {@code *.tmp.*}, or {@code *.pending} files in {@code dir}.
     */
    public static int cleanTempFiles(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return 0;
        }
        int deleted = 0;
        try (Stream<Path> stream = Files.list(dir)) {
            for (Path p : stream.toList()) {
                if (Files.isRegularFile(p) && isTempArtifact(p.getFileName().toString())) {
                    if (deleteQuietly(p)) {
                        deleted++;
                    }
                }
            }
        } catch (IOException ignored) {
        }
        return deleted;
    }

    /**
     * Enforces temp cleanup, orphan removal (when {@code manifestRegionKeysOrNull} is non-null and non-empty),
     * TTL expiration ({@code maxAgeDays}), and total disk quota LRU eviction ({@code maxDiskMb}, oldest
     * {@code lastModifiedTime} evicted first) on a directory containing {@code rx,rz.zip} region tiles.
     *
     * @param tileDir                  Directory containing {@code X,Z.zip} region files.
     * @param maxAgeDays               TTL in days; {@code <= 0} disables age expiration.
     * @param maxDiskMb                Maximum disk budget in MiB; {@code <= 0} disables quota eviction.
     * @param manifestRegionKeysOrNull Optional set of valid {@code "rx,rz"} keys; unlisted files are pruned as orphans.
     * @param protectedRegionKeys      Optional set of {@code "rx,rz"} keys spared from eviction (e.g. player vicinity).
     * @param nowMillis                Current wall-clock timestamp in epoch milliseconds.
     */
    public static PruneResult pruneTileDirectory(
            Path tileDir,
            int maxAgeDays,
            int maxDiskMb,
            Set<String> manifestRegionKeysOrNull,
            Set<String> protectedRegionKeys,
            long nowMillis
    ) {
        long maxBytes = maxDiskMb <= 0 ? 0L : maxDiskMb * 1024L * 1024L;
        return pruneTileDirectoryBytes(tileDir, maxAgeDays, maxBytes, manifestRegionKeysOrNull, protectedRegionKeys, nowMillis);
    }

    /**
     * Byte-granular overload of {@link #pruneTileDirectory} for exact quota testing and enforcement.
     */
    public static PruneResult pruneTileDirectoryBytes(
            Path tileDir,
            int maxAgeDays,
            long maxDiskBytes,
            Set<String> manifestRegionKeysOrNull,
            Set<String> protectedRegionKeys,
            long nowMillis
    ) {
        if (tileDir == null || !Files.isDirectory(tileDir)) {
            return PruneResult.EMPTY;
        }
        Set<String> protectedSet = protectedRegionKeys == null ? Set.of() : protectedRegionKeys;
        boolean checkOrphans = manifestRegionKeysOrNull != null && !manifestRegionKeysOrNull.isEmpty();

        int deletedTemp = 0;
        int deletedOrphans = 0;
        int deletedExpired = 0;
        int deletedLru = 0;
        long bytesFreed = 0L;
        Set<String> removedKeys = new HashSet<>();
        List<RegionFileInfo> liveTiles = new ArrayList<>();

        try (Stream<Path> stream = Files.list(tileDir)) {
            for (Path p : stream.toList()) {
                if (!Files.isRegularFile(p)) {
                    continue;
                }
                String name = p.getFileName().toString();
                if (isTempArtifact(name)) {
                    long sz = safeSize(p);
                    if (deleteQuietly(p)) {
                        deletedTemp++;
                        bytesFreed += sz;
                    }
                    continue;
                }
                Matcher m = REGION_ZIP_NAME.matcher(name);
                if (!m.matches()) {
                    continue;
                }
                String key = m.group(1) + "," + m.group(2);
                long sz = safeSize(p);
                long mtime = safeLastModifiedMs(p);

                // 1. Unlisted orphan cleanup (sparing protected active vicinity)
                if (checkOrphans && !manifestRegionKeysOrNull.contains(key) && !protectedSet.contains(key)) {
                    if (deleteQuietly(p)) {
                        deletedOrphans++;
                        bytesFreed += sz;
                        removedKeys.add(key);
                        continue;
                    }
                }
                liveTiles.add(new RegionFileInfo(p, key, sz, mtime));
            }
        } catch (IOException ignored) {
            return PruneResult.EMPTY;
        }

        // 2. TTL expiration (sparing protected active vicinity)
        List<RegionFileInfo> afterTtl = new ArrayList<>(liveTiles.size());
        long cutoffMs = maxAgeDays > 0 ? (nowMillis - maxAgeDays * MILLIS_PER_DAY) : Long.MIN_VALUE;
        for (RegionFileInfo tile : liveTiles) {
            if (maxAgeDays > 0 && tile.lastModifiedMs() < cutoffMs && !protectedSet.contains(tile.regionKey())) {
                if (deleteQuietly(tile.path())) {
                    deletedExpired++;
                    bytesFreed += tile.sizeBytes();
                    removedKeys.add(tile.regionKey());
                    continue;
                }
            }
            afterTtl.add(tile);
        }

        // 3. LRU disk quota enforcement (evict oldest lastModifiedTime first)
        long totalBytes = 0L;
        for (RegionFileInfo tile : afterTtl) {
            totalBytes += tile.sizeBytes();
        }
        int remainingFiles = afterTtl.size();

        if (maxDiskBytes > 0L && totalBytes > maxDiskBytes) {
            List<RegionFileInfo> evictable = new ArrayList<>(afterTtl.size());
            for (RegionFileInfo tile : afterTtl) {
                if (!protectedSet.contains(tile.regionKey())) {
                    evictable.add(tile);
                }
            }
            evictable.sort(Comparator
                    .comparingLong(RegionFileInfo::lastModifiedMs)
                    .thenComparing(RegionFileInfo::regionKey));

            for (RegionFileInfo tile : evictable) {
                if (totalBytes <= maxDiskBytes) {
                    break;
                }
                if (deleteQuietly(tile.path())) {
                    deletedLru++;
                    bytesFreed += tile.sizeBytes();
                    totalBytes -= tile.sizeBytes();
                    remainingFiles--;
                    removedKeys.add(tile.regionKey());
                }
            }
        }

        return new PruneResult(
                deletedTemp,
                deletedOrphans,
                deletedExpired,
                deletedLru,
                bytesFreed,
                Math.max(0L, totalBytes),
                Math.max(0, remainingFiles),
                Set.copyOf(removedKeys)
        );
    }

    /**
     * Explicit user-initiated cache clear: deletes all cached {@code rx,rz.zip} region tiles and temp files.
     */
    public static PruneResult clearTileDirectory(Path tileDir) {
        if (tileDir == null || !Files.isDirectory(tileDir)) {
            return PruneResult.EMPTY;
        }
        int deletedTemp = 0;
        int deletedTiles = 0;
        long bytesFreed = 0L;
        Set<String> removedKeys = new HashSet<>();
        try (Stream<Path> stream = Files.list(tileDir)) {
            for (Path p : stream.toList()) {
                if (!Files.isRegularFile(p)) {
                    continue;
                }
                String name = p.getFileName().toString();
                if (isTempArtifact(name)) {
                    long sz = safeSize(p);
                    if (deleteQuietly(p)) {
                        deletedTemp++;
                        bytesFreed += sz;
                    }
                    continue;
                }
                Matcher m = REGION_ZIP_NAME.matcher(name);
                if (m.matches()) {
                    long sz = safeSize(p);
                    if (deleteQuietly(p)) {
                        deletedTiles++;
                        bytesFreed += sz;
                        removedKeys.add(m.group(1) + "," + m.group(2));
                    }
                }
            }
        } catch (IOException ignored) {
        }
        return new PruneResult(deletedTemp, 0, 0, deletedTiles, bytesFreed, 0L, 0, Set.copyOf(removedKeys));
    }

    /**
     * Measures total cached bytes across {@code navCacheDir} and optional {@code voxelCacheDir}
     * (including {@code X,Z.zip} tiles and {@code lod/} PNGs). Safe to call off the render thread.
     */
    public static long measureClientCacheBytes(Path navCacheDir, Path voxelCacheDir) {
        long total = 0L;
        if (navCacheDir != null && Files.isDirectory(navCacheDir)) {
            total += sumRegularFiles(navCacheDir, 2);
        }
        if (voxelCacheDir != null && Files.isDirectory(voxelCacheDir)) {
            try (Stream<Path> stream = Files.list(voxelCacheDir)) {
                for (Path p : stream.toList()) {
                    if (Files.isRegularFile(p)) {
                        String name = p.getFileName().toString();
                        if (REGION_ZIP_NAME.matcher(name).matches()) {
                            total += safeSize(p);
                        }
                    }
                }
            } catch (IOException ignored) {
            }
            Path lodDir = voxelCacheDir.resolve("lod");
            if (Files.isDirectory(lodDir)) {
                total += sumRegularFiles(lodDir, 6);
            }
        }
        return total;
    }

    public static long measureRegionDirBytes(Path regionDir) {
        if (regionDir == null || !Files.isDirectory(regionDir)) {
            return 0L;
        }
        long total = 0L;
        try (Stream<Path> stream = Files.list(regionDir)) {
            for (Path p : stream.toList()) {
                if (Files.isRegularFile(p) && REGION_ZIP_NAME.matcher(p.getFileName().toString()).matches()) {
                    total += safeSize(p);
                }
            }
        } catch (IOException ignored) {
        }
        return total;
    }

    public static int countRegionFiles(Path regionDir) {
        if (regionDir == null || !Files.isDirectory(regionDir)) {
            return 0;
        }
        int count = 0;
        try (Stream<Path> stream = Files.list(regionDir)) {
            for (Path p : stream.toList()) {
                if (Files.isRegularFile(p) && REGION_ZIP_NAME.matcher(p.getFileName().toString()).matches()) {
                    count++;
                }
            }
        } catch (IOException ignored) {
        }
        return count;
    }

    public static void touchQuietly(Path file, long epochMillis) {
        if (file == null || !Files.isRegularFile(file)) {
            return;
        }
        try {
            Files.setLastModifiedTime(file, FileTime.fromMillis(epochMillis));
        } catch (IOException ignored) {
        }
    }

    public static void atomicWrite(Path target, byte[] bytes) throws IOException {
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = parent.resolve(target.getFileName().toString() + ".tmp." + UUID.randomUUID().toString().substring(0, 8));
        try {
            Files.write(tmp, bytes);
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            deleteQuietly(tmp);
            throw e;
        }
    }

    public static boolean isTempArtifact(String fileName) {
        if (fileName == null) {
            return false;
        }
        return fileName.endsWith(".tmp")
                || fileName.contains(".tmp.")
                || fileName.endsWith(".pending");
    }

    private static long sumRegularFiles(Path dir, int maxDepth) {
        long sum = 0L;
        try (Stream<Path> walk = Files.walk(dir, maxDepth)) {
            for (Path p : walk.toList()) {
                if (Files.isRegularFile(p)) {
                    sum += safeSize(p);
                }
            }
        } catch (IOException ignored) {
        }
        return sum;
    }

    private static long safeSize(Path p) {
        try {
            return Files.size(p);
        } catch (IOException e) {
            return 0L;
        }
    }

    private static long safeLastModifiedMs(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    private static boolean deleteQuietly(Path p) {
        try {
            return Files.deleteIfExists(p);
        } catch (IOException e) {
            return false;
        }
    }
}
