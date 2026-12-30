package ai.frankrail.nav.net;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;

/**
 * Per-player rate-limited blob chunk streaming scheduler.
 * Guarantees at most {@code maxBytesPerTickPerPlayer} (default {@value NavNetworking#MAX_BYTES_PER_TICK_PER_PLAYER},
 * &lt;= 24 KiB/tick) per player so Minecraft Netty traffic never stalls gameplay packets.
 */
public final class BlobStreamQueue {

	private final int maxChunkBytes;
	private final int maxBytesPerTickPerPlayer;
	private final int maxGlobalBytesPerTick;
	private final Map<UUID, PlayerQueue> queues = new HashMap<>();

	public BlobStreamQueue() {
		this(NavNetworking.MAX_CHUNK_BYTES, NavNetworking.MAX_BYTES_PER_TICK_PER_PLAYER, 131_072);
	}

	public BlobStreamQueue(int maxChunkBytes, int maxBytesPerTickPerPlayer, int maxGlobalBytesPerTick) {
		this.maxChunkBytes = Math.max(1024, Math.min(maxChunkBytes, maxBytesPerTickPerPlayer));
		this.maxBytesPerTickPerPlayer = Math.max(1024, maxBytesPerTickPerPlayer);
		this.maxGlobalBytesPerTick = Math.max(this.maxBytesPerTickPerPlayer, maxGlobalBytesPerTick);
	}

	private static final class PendingBlob {
		final String blobKey;
		final byte[] payload;
		final String sha256;
		int offset;

		PendingBlob(String blobKey, byte[] payload, String sha256) {
			this.blobKey = blobKey;
			this.payload = payload;
			this.sha256 = sha256;
			this.offset = 0;
		}
	}

	private static final class PlayerQueue {
		final Deque<PendingBlob> pending = new ArrayDeque<>();
		final Set<String> queuedKeys = new HashSet<>();
	}

	/**
	 * Enqueues a binary blob for rate-limited streaming to {@code playerId}.
	 * Duplicate keys already queued for the same player are coalesced.
	 */
	public synchronized boolean enqueue(UUID playerId, String blobKey, byte[] payload, String sha256, boolean highPriority) {
		if (playerId == null || blobKey == null || blobKey.isEmpty() || payload == null) {
			return false;
		}
		PlayerQueue pq = queues.computeIfAbsent(playerId, ignored -> new PlayerQueue());
		if (pq.queuedKeys.contains(blobKey)) {
			return false;
		}
		String hash = (sha256 == null || sha256.isEmpty()) ? NavNetworking.sha256Hex(payload) : sha256;
		PendingBlob job = new PendingBlob(blobKey, payload, hash);
		if (highPriority) {
			pq.pending.addFirst(job);
		} else {
			pq.pending.addLast(job);
		}
		pq.queuedKeys.add(blobKey);
		return true;
	}

	public synchronized void removePlayer(UUID playerId) {
		queues.remove(playerId);
	}

	public synchronized int pendingBlobCount(UUID playerId) {
		PlayerQueue pq = queues.get(playerId);
		return pq == null ? 0 : pq.pending.size();
	}

	/**
	 * Advances all active player queues for one server tick, emitting chunks via {@code sender}.
	 *
	 * @return total payload bytes emitted during this tick.
	 */
	public int tick(BiConsumer<UUID, NavNetworking.BlobChunk> sender) {
		int globalSent = 0;
		synchronized (this) {
			var it = queues.entrySet().iterator();
			while (it.hasNext() && globalSent < maxGlobalBytesPerTick) {
				var entry = it.next();
				UUID playerId = entry.getKey();
				PlayerQueue pq = entry.getValue();
				int playerSent = 0;

				while (!pq.pending.isEmpty()
						&& playerSent < maxBytesPerTickPerPlayer
						&& globalSent < maxGlobalBytesPerTick) {
					PendingBlob blob = pq.pending.peekFirst();
					int remaining = blob.payload.length - blob.offset;

					if (blob.payload.length == 0) {
						// Send a single zero-byte completion marker
						NavNetworking.BlobChunk chunk = new NavNetworking.BlobChunk(
								blob.blobKey, 0, 0, new byte[0], blob.sha256);
						pq.pending.pollFirst();
						pq.queuedKeys.remove(blob.blobKey);
						sender.accept(playerId, chunk);
						continue;
					}

					int playerBudget = maxBytesPerTickPerPlayer - playerSent;
					int globalBudget = maxGlobalBytesPerTick - globalSent;
					int len = Math.min(remaining, Math.min(maxChunkBytes, Math.min(playerBudget, globalBudget)));
					if (len <= 0) {
						break;
					}

					byte[] slice = Arrays.copyOfRange(blob.payload, blob.offset, blob.offset + len);
					NavNetworking.BlobChunk chunk = new NavNetworking.BlobChunk(
							blob.blobKey,
							blob.payload.length,
							blob.offset,
							slice,
							blob.sha256
					);
					blob.offset += len;
					playerSent += len;
					globalSent += len;

					if (blob.offset >= blob.payload.length) {
						pq.pending.pollFirst();
						pq.queuedKeys.remove(blob.blobKey);
					}
					sender.accept(playerId, chunk);
				}

				if (pq.pending.isEmpty()) {
					it.remove();
				}
			}
		}
		return globalSent;
	}
}
