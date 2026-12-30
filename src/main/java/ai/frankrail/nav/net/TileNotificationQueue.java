package ai.frankrail.nav.net;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Thread-safe, deduplicating, per-tick throttled queue for VoxelMap synced tile notifications.
 *
 * <p>Incoming {@code S2C_BLOB_CHUNK} / HTTP tile completions enqueue {@code (rx, rz)} region
 * coordinates from the background sync worker, while the Minecraft client tick drains at most
 * {@link #MAX_REGIONS_PER_TICK} (2) regions per tick into {@code frankrail_nav:tile_sync_listener}.
 * This prevents bursty {@code CachedRegion.refresh()} spikes across VoxelMap calculation threads.
 */
public final class TileNotificationQueue {

    public static final int MAX_REGIONS_PER_TICK = 2;

    private final Map<String, int[]> pendingRegions = new LinkedHashMap<>();
    private boolean lodRefreshPending = false;

    public synchronized void enqueueRegion(int rx, int rz) {
        String key = rx + "," + rz;
        pendingRegions.putIfAbsent(key, new int[]{rx, rz});
    }

    public synchronized void enqueueLodRefresh() {
        lodRefreshPending = true;
    }

    public synchronized int pendingRegionCount() {
        return pendingRegions.size();
    }

    public synchronized boolean isLodRefreshPending() {
        return lodRefreshPending;
    }

    public synchronized void clear() {
        pendingRegions.clear();
        lodRefreshPending = false;
    }

    /**
     * Drains up to {@code maxRegions} queued region notifications (plus at most one coalesced
     * LOD {@code null} refresh when budget permits) and delivers them synchronously on the caller
     * thread (the Minecraft client thread).
     *
     * @return number of region notifications emitted during this tick.
     */
    public int drainForTick(int maxRegions, Consumer<int[]> listener) {
        if (listener == null || maxRegions <= 0) {
            return 0;
        }
        List<int[]> batch;
        boolean fireLod = false;
        synchronized (this) {
            if (pendingRegions.isEmpty() && !lodRefreshPending) {
                return 0;
            }
            batch = new ArrayList<>(Math.min(maxRegions, pendingRegions.size()));
            Iterator<Map.Entry<String, int[]>> it = pendingRegions.entrySet().iterator();
            while (it.hasNext() && batch.size() < maxRegions) {
                batch.add(it.next().getValue());
                it.remove();
            }
            if (lodRefreshPending && batch.size() < maxRegions) {
                fireLod = true;
                lodRefreshPending = false;
            }
        }
        for (int[] coord : batch) {
            listener.accept(coord);
        }
        if (fireLod) {
            listener.accept(null);
        }
        return batch.size();
    }
}
