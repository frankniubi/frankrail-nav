package ai.frankrail.nav.server;

import ai.frankrail.nav.net.BlobStreamQueue;
import ai.frankrail.nav.net.DiskCachePruner;
import ai.frankrail.nav.net.NavNetworking;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests rate-limited S2C_BLOB_CHUNK streaming, HMAC-SHA256 bearer auth, path sanitization,
 * and embedded async JDK HttpServer serving in {@link UnifiedSyncServer}.
 */
final class UnifiedSyncServerTest {

	@Test
	void blobStreamQueueEnforces24KbPerTickPerPlayerAndReassemblesExactPayload() {
		BlobStreamQueue queue = new BlobStreamQueue();
		UUID player = UUID.randomUUID();
		byte[] payload = new byte[70_000];
		new Random(42L).nextBytes(payload);
		String expectedSha = NavNetworking.sha256Hex(payload);

		assertTrue(queue.enqueue(player, "nav_graph.bin.gz", payload, expectedSha, true));
		// Duplicate enqueue for same key is coalesced
		assertFalse(queue.enqueue(player, "nav_graph.bin.gz", payload, expectedSha, true));

		ByteArrayOutputStream reassembled = new ByteArrayOutputStream();
		List<Integer> bytesPerTick = new ArrayList<>();
		int ticks = 0;
		while (queue.pendingBlobCount(player) > 0 && ticks < 20) {
			ticks++;
			int sent = queue.tick((uid, chunk) -> {
				assertEquals(player, uid);
				assertEquals("nav_graph.bin.gz", chunk.blobKey());
				assertEquals(payload.length, chunk.totalBytes());
				assertEquals(expectedSha, chunk.sha256());
				assertEquals(reassembled.size(), chunk.offset());
				reassembled.writeBytes(chunk.data());
			});
			assertTrue(sent <= NavNetworking.MAX_BYTES_PER_TICK_PER_PLAYER,
					"Exceeded 24 KiB/tick/player cap: " + sent);
			bytesPerTick.add(sent);
		}
		assertEquals(0, queue.pendingBlobCount(player));
		assertArrayEquals(payload, reassembled.toByteArray());
		assertTrue(bytesPerTick.size() >= 3, "70 KB payload should stream across >= 3 ticks");
	}

	@Test
	void hmacBearerTokenVerificationAndExpiryAndRevocation(@TempDir Path tempDir) {
		UnifiedSyncServer server = new UnifiedSyncServer(tempDir);
		UUID player = UUID.randomUUID();
		long now = 1_700_000_000L;

		String token = server.issueBearerToken(player, now);
		assertTrue(server.verifyBearerToken(token, now));
		assertTrue(server.verifyBearerToken(token, now + UnifiedSyncServer.TOKEN_TTL_SECONDS));
		// Expired by 1 second
		assertFalse(server.verifyBearerToken(token, now + UnifiedSyncServer.TOKEN_TTL_SECONDS + 1));
		// Tampered signature
		assertFalse(server.verifyBearerToken(token + "x", now));
		// Revoked player immediately rejected
		server.revokePlayer(player);
		assertFalse(server.verifyBearerToken(token, now));
	}

	@Test
	void normalizeBlobKeyBlocksPathTraversalAndUnknownPrefixes() {
		assertEquals("nav_graph.bin.gz", UnifiedSyncServer.normalizeBlobKey("nav_graph.bin.gz"));
		assertEquals("region_manifest.json", UnifiedSyncServer.normalizeBlobKey("/region_manifest.json"));
		assertEquals("regions/0,-1.zip", UnifiedSyncServer.normalizeBlobKey("region/0,-1.zip"));
		assertEquals("lod/L2/0,0.png", UnifiedSyncServer.normalizeBlobKey("lod/L2/0,0.png"));

		assertNull(UnifiedSyncServer.normalizeBlobKey("../server.json"));
		assertNull(UnifiedSyncServer.normalizeBlobKey("regions/../../etc/passwd"));
		assertNull(UnifiedSyncServer.normalizeBlobKey("3d/0,0.col"));
		assertNull(UnifiedSyncServer.normalizeBlobKey("server.properties"));
	}

	@Test
	void embeddedHttpServerAuthenticatesAndServesBlobs(@TempDir Path tempDir) throws Exception {
		Path syncDir = tempDir.resolve("sync");
		Files.createDirectories(syncDir.resolve("regions"));
		byte[] fakeGraph = "FAKE-GZIP-GRAPH-DATA".getBytes(StandardCharsets.UTF_8);
		byte[] fakeTile = "PK\003\004FAKE-TILE".getBytes(StandardCharsets.UTF_8);
		Files.write(tempDir.resolve("nav_graph.bin.gz"), fakeGraph);
		Files.write(syncDir.resolve("regions/1,-2.zip"), fakeTile);

		UnifiedSyncServer server = new UnifiedSyncServer(tempDir);
		server.reloadAssets();
		int port = server.startHttpServerForTest("127.0.0.1", 0);
		try {
			HttpClient client = HttpClient.newHttpClient();
			String base = "http://127.0.0.1:" + port + "/v1";

			// Missing token -> 401
			HttpResponse<Void> unauth = client.send(
					HttpRequest.newBuilder(URI.create(base + "/health")).GET().build(),
					HttpResponse.BodyHandlers.discarding());
			assertEquals(401, unauth.statusCode());

			String token = server.issueBearerToken(UUID.randomUUID(), Instant.now().getEpochSecond());

			// Valid health check -> 204
			HttpResponse<Void> health = client.send(
					HttpRequest.newBuilder(URI.create(base + "/health"))
							.header("Authorization", "Bearer " + token).GET().build(),
					HttpResponse.BodyHandlers.discarding());
			assertEquals(204, health.statusCode());

			// Fetch nav_graph.bin.gz -> 200 + matching bytes + ETag 304
			HttpResponse<byte[]> graphResp = client.send(
					HttpRequest.newBuilder(URI.create(base + "/blob/nav_graph.bin.gz"))
							.header("Authorization", "Bearer " + token).GET().build(),
					HttpResponse.BodyHandlers.ofByteArray());
			assertEquals(200, graphResp.statusCode());
			assertArrayEquals(fakeGraph, graphResp.body());
			String etag = graphResp.headers().firstValue("ETag").orElse("");
			assertFalse(etag.isEmpty());

			HttpResponse<Void> cachedResp = client.send(
					HttpRequest.newBuilder(URI.create(base + "/blob/nav_graph.bin.gz"))
							.header("Authorization", "Bearer " + token)
							.header("If-None-Match", etag).GET().build(),
					HttpResponse.BodyHandlers.discarding());
			assertEquals(304, cachedResp.statusCode());

			// Fetch region tile -> 200
			HttpResponse<byte[]> tileResp = client.send(
					HttpRequest.newBuilder(URI.create(base + "/regions/1,-2.zip"))
							.header("Authorization", "Bearer " + token).GET().build(),
					HttpResponse.BodyHandlers.ofByteArray());
			assertEquals(200, tileResp.statusCode());
			assertArrayEquals(fakeTile, tileResp.body());

			// Disallowed path -> 400
			HttpResponse<Void> badPath = client.send(
					HttpRequest.newBuilder(URI.create(base + "/blob/3d/0,0.col"))
							.header("Authorization", "Bearer " + token).GET().build(),
					HttpResponse.BodyHandlers.discarding());
			assertEquals(400, badPath.statusCode());
		} finally {
			server.stop();
		}
	}

	@Test
	void serverCachePruningEnforcesTtlLruOrphansAndRebuildsManifest(@TempDir Path tempDir) throws Exception {
		Path syncDir = tempDir.resolve("sync");
		Path regionsDir = syncDir.resolve("regions");
		Files.createDirectories(regionsDir);

		long now = 1_750_000_000_000L;
		long dayMs = 86_400_000L;

		byte[] tileA = new byte[4096];
		byte[] tileB = new byte[4096];
		byte[] tileC = new byte[4096];
		byte[] tileD = new byte[4096];
		byte[] orphan = new byte[2048];
		tileA[0] = 'P'; tileA[1] = 'K';
		tileB[0] = 'P'; tileB[1] = 'K';
		tileC[0] = 'P'; tileC[1] = 'K';
		tileD[0] = 'P'; tileD[1] = 'K';

		Path fA = regionsDir.resolve("0,0.zip");   // expired (45 days old)
		Path fB = regionsDir.resolve("1,0.zip");   // older non-expired (10 days old) -> evicted by LRU
		Path fC = regionsDir.resolve("2,0.zip");   // newer (2 days old) -> kept
		Path fD = regionsDir.resolve("3,0.zip");   // newest (1 day old) -> kept
		Path fOrphan = regionsDir.resolve("9,9.zip"); // not in manifest -> deleted
		Path fTmp = regionsDir.resolve("1,0.zip.tmp.12345678");

		Files.write(fA, tileA);
		Files.write(fB, tileB);
		Files.write(fC, tileC);
		Files.write(fD, tileD);
		Files.write(fOrphan, orphan);
		Files.write(fTmp, orphan);

		Files.setLastModifiedTime(fA, FileTime.fromMillis(now - 45 * dayMs));
		Files.setLastModifiedTime(fB, FileTime.fromMillis(now - 10 * dayMs));
		Files.setLastModifiedTime(fC, FileTime.fromMillis(now - 2 * dayMs));
		Files.setLastModifiedTime(fD, FileTime.fromMillis(now - 1 * dayMs));
		Files.setLastModifiedTime(fOrphan, FileTime.fromMillis(now - 1 * dayMs));

		JsonObject manifest = new JsonObject();
		manifest.addProperty("version", 1);
		JsonArray regs = new JsonArray();
		for (int rx = 0; rx <= 3; rx++) {
			JsonObject r = new JsonObject();
			r.addProperty("rx", rx);
			r.addProperty("rz", 0);
			r.addProperty("sha256", NavNetworking.sha256Hex(tileA));
			regs.add(r);
		}
		manifest.add("regions", regs);
		manifest.add("lods", new JsonArray());
		Files.writeString(syncDir.resolve("region_manifest.json"), NavNetworking.GSON.toJson(manifest), StandardCharsets.UTF_8);

		UnifiedSyncServer server = new UnifiedSyncServer(tempDir);
		server.loadConfig();
		assertEquals(30, server.config().tileMaxAgeDays());
		assertEquals(512, server.config().maxSyncDiskMb());
		assertEquals(900L, server.config().tokenTtlSeconds());
		assertTrue(server.config().pruneOrphansOnStartup());

		server.reloadAssets();
		String hashBefore = server.manifestHash();

		// Budget = 9000 bytes (fits 2 x 4096 = 8192 bytes, forces LRU eviction of fB after fA expires!)
		DiskCachePruner.PruneResult res = server.pruneSyncCacheAt(true, 9000L, now);
		assertEquals(1, res.deletedTemp());
		assertEquals(1, res.deletedOrphans());
		assertEquals(1, res.deletedExpired());
		assertEquals(1, res.deletedLru());
		assertEquals(2, res.remainingRegionFiles());

		assertFalse(Files.exists(fTmp));
		assertFalse(Files.exists(fOrphan));
		assertFalse(Files.exists(fA), "45-day-old tile must expire under 30-day TTL");
		assertFalse(Files.exists(fB), "Oldest remaining tile must be evicted by LRU quota");
		assertTrue(Files.exists(fC), "Newer tile must survive LRU");
		assertTrue(Files.exists(fD), "Newest tile must survive LRU");

		assertNotEquals(hashBefore, server.manifestHash(), "Manifest hash must update after tile eviction");
		assertNull(server.loadBlobBytes("regions/0,0.zip"));
		assertNull(server.loadBlobBytes("regions/1,0.zip"));
		assertNotNull(server.loadBlobBytes("regions/2,0.zip"));
		assertNotNull(server.loadBlobBytes("regions/3,0.zip"));

		// Verify config update persists to server.json
		server.updateCacheLimits(128, 14);
		UnifiedSyncServer reloaded = new UnifiedSyncServer(tempDir);
		reloaded.loadConfig();
		assertEquals(128, reloaded.config().maxSyncDiskMb());
		assertEquals(14, reloaded.config().tileMaxAgeDays());
	}
}
