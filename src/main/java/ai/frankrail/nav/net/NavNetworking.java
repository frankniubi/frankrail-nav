package ai.frankrail.nav.net;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.util.Identifier;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Shared networking identifiers and binary/JSON packet codecs for {@code frankrail_nav}.
 * Used by both server ({@code ai.frankrail.nav.server}) and client ({@code ai.frankrail.nav.client}).
 */
public final class NavNetworking {

	public static final String MOD_ID = "frankrail_nav";

	public static final Identifier C2S_NAV_COMMAND = new Identifier(MOD_ID, "c2s_cmd");
	public static final Identifier S2C_NAV_STATE = new Identifier(MOD_ID, "s2c_state");
	public static final Identifier S2C_SYNC_HELLO = new Identifier(MOD_ID, "s2c_sync_hello");
	public static final Identifier S2C_BLOB_CHUNK = new Identifier(MOD_ID, "s2c_blob_chunk");
	public static final Identifier S2C_NAV_DELTA = new Identifier(MOD_ID, "s2c_nav_delta");

	/** Maximum payload bytes per single S2C_BLOB_CHUNK packet (16 KiB). */
	public static final int MAX_CHUNK_BYTES = 16_384;

	/** Maximum blob bytes streamed per tick per player (24 KiB). */
	public static final int MAX_BYTES_PER_TICK_PER_PLAYER = 24_576;

	/** Maximum compressed state payload size (900 KiB, safely under MC 1 MiB S2C limit). */
	public static final int MAX_STATE_PAYLOAD_BYTES = 921_600;

	/** Maximum UTF-8 JSON command/delta length. */
	public static final int MAX_JSON_STRING_LEN = 65_536;

	/** Compression threshold for S2C_NAV_STATE payloads. */
	private static final int GZIP_THRESHOLD_BYTES = 512;

	public static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

	private NavNetworking() {
	}

	/**
	 * Handshake packet for unified graph &amp; map tile synchronization.
	 * Empty {@code httpBaseUrl} indicates built-in rate-limited {@link #S2C_BLOB_CHUNK} streaming.
	 */
	public record SyncHello(
			String graphVersionHash,
			int graphByteLen,
			String httpBaseUrl,
			String bearerToken,
			String worldFolder,
			String manifestHash
	) {
		public SyncHello {
			graphVersionHash = safe(graphVersionHash);
			httpBaseUrl = safe(httpBaseUrl);
			bearerToken = safe(bearerToken);
			worldFolder = safe(worldFolder);
			manifestHash = safe(manifestHash);
		}
	}

	/**
	 * Single chunk of a rate-limited server-to-client binary blob transfer.
	 */
	public record BlobChunk(
			String blobKey,
			int totalBytes,
			int offset,
			byte[] data,
			String sha256
	) {
		public BlobChunk {
			blobKey = safe(blobKey);
			data = data == null ? new byte[0] : data;
			sha256 = safe(sha256);
		}
	}

	// ---- C2S_NAV_COMMAND ----

	public static PacketByteBuf encodeCommand(JsonObject json) {
		return encodeCommand(GSON.toJson(json));
	}

	public static PacketByteBuf encodeCommand(String json) {
		PacketByteBuf buf = PacketByteBufs.create();
		buf.writeString(json == null ? "{}" : json, MAX_JSON_STRING_LEN);
		return buf;
	}

	public static JsonObject decodeCommand(PacketByteBuf buf) {
		String raw = buf.readString(MAX_JSON_STRING_LEN);
		return parseJsonObject(raw);
	}

	// ---- S2C_NAV_STATE ----

	public static PacketByteBuf encodeNavState(JsonObject stateJson) {
		return encodeNavState(GSON.toJson(stateJson));
	}

	public static PacketByteBuf encodeNavState(String json) {
		byte[] raw = (json == null ? "{}" : json).getBytes(StandardCharsets.UTF_8);
		boolean compressed = false;
		byte[] payload = raw;
		if (raw.length >= GZIP_THRESHOLD_BYTES) {
			byte[] gz = gzip(raw);
			if (gz != null && gz.length < raw.length) {
				payload = gz;
				compressed = true;
			}
		}
		if (payload.length > MAX_STATE_PAYLOAD_BYTES) {
			throw new IllegalArgumentException("Nav state payload exceeds safe packet limit: " + payload.length);
		}
		PacketByteBuf buf = PacketByteBufs.create();
		buf.writeBoolean(compressed);
		buf.writeByteArray(payload);
		return buf;
	}

	public static JsonObject decodeNavState(PacketByteBuf buf) {
		boolean compressed = buf.readBoolean();
		byte[] payload = buf.readByteArray(MAX_STATE_PAYLOAD_BYTES);
		byte[] raw = compressed ? gunzip(payload) : payload;
		return parseJsonObject(new String(raw, StandardCharsets.UTF_8));
	}

	// ---- S2C_SYNC_HELLO ----

	public static PacketByteBuf encodeSyncHello(SyncHello hello) {
		PacketByteBuf buf = PacketByteBufs.create();
		buf.writeString(hello.graphVersionHash(), 128);
		buf.writeVarInt(hello.graphByteLen());
		buf.writeString(hello.httpBaseUrl(), 512);
		buf.writeString(hello.bearerToken(), 512);
		buf.writeString(hello.worldFolder(), 256);
		buf.writeString(hello.manifestHash(), 128);
		return buf;
	}

	public static SyncHello decodeSyncHello(PacketByteBuf buf) {
		String graphHash = buf.readString(128);
		int graphLen = buf.readVarInt();
		String httpBaseUrl = buf.readString(512);
		String bearerToken = buf.readString(512);
		String worldFolder = buf.readString(256);
		String manifestHash = buf.readString(128);
		return new SyncHello(graphHash, graphLen, httpBaseUrl, bearerToken, worldFolder, manifestHash);
	}

	// ---- S2C_BLOB_CHUNK ----

	public static PacketByteBuf encodeBlobChunk(BlobChunk chunk) {
		PacketByteBuf buf = PacketByteBufs.create();
		buf.writeString(chunk.blobKey(), 256);
		buf.writeVarInt(chunk.totalBytes());
		buf.writeVarInt(chunk.offset());
		buf.writeByteArray(chunk.data());
		buf.writeString(chunk.sha256(), 128);
		return buf;
	}

	public static BlobChunk decodeBlobChunk(PacketByteBuf buf) {
		String blobKey = buf.readString(256);
		int totalBytes = buf.readVarInt();
		int offset = buf.readVarInt();
		byte[] data = buf.readByteArray(MAX_CHUNK_BYTES * 2);
		String sha256 = buf.readString(128);
		return new BlobChunk(blobKey, totalBytes, offset, data, sha256);
	}

	// ---- S2C_NAV_DELTA ----

	public static PacketByteBuf encodeDelta(JsonObject json) {
		return encodeDelta(GSON.toJson(json));
	}

	public static PacketByteBuf encodeDelta(String json) {
		PacketByteBuf buf = PacketByteBufs.create();
		buf.writeString(json == null ? "{}" : json, MAX_JSON_STRING_LEN);
		return buf;
	}

	public static JsonObject decodeDelta(PacketByteBuf buf) {
		String raw = buf.readString(MAX_JSON_STRING_LEN);
		return parseJsonObject(raw);
	}

	// ---- Pure byte helpers (also testable headless) ----

	public static JsonObject parseJsonObject(String raw) {
		if (raw == null || raw.isBlank()) {
			return new JsonObject();
		}
		try {
			var elem = JsonParser.parseString(raw);
			return elem != null && elem.isJsonObject() ? elem.getAsJsonObject() : new JsonObject();
		} catch (Exception e) {
			return new JsonObject();
		}
	}

	public static byte[] gzip(byte[] raw) {
		try {
			ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(64, raw.length / 3));
			try (GZIPOutputStream gzos = new GZIPOutputStream(baos)) {
				gzos.write(raw);
			}
			return baos.toByteArray();
		} catch (IOException e) {
			return null;
		}
	}

	public static byte[] gunzip(byte[] gz) {
		try (GZIPInputStream gzis = new GZIPInputStream(new ByteArrayInputStream(gz))) {
			ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(256, gz.length * 3));
			byte[] tmp = new byte[4096];
			int n;
			int total = 0;
			int maxExpanded = 8 * 1024 * 1024;
			while ((n = gzis.read(tmp)) >= 0) {
				total += n;
				if (total > maxExpanded) {
					throw new IOException("Decompressed payload exceeds safety limit");
				}
				baos.write(tmp, 0, n);
			}
			return baos.toByteArray();
		} catch (IOException e) {
			return "{}".getBytes(StandardCharsets.UTF_8);
		}
	}

	public static String sha256Hex(byte[] data) {
		try {
			MessageDigest md = MessageDigest.getInstance("SHA-256");
			byte[] digest = md.digest(data);
			StringBuilder sb = new StringBuilder(digest.length * 2);
			for (byte b : digest) {
				sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
				sb.append(Character.forDigit(b & 0xF, 16));
			}
			return sb.toString();
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	private static String safe(String s) {
		return s == null ? "" : s;
	}
}
