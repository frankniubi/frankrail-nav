package ai.frankrail.nav.net;

import ai.frankrail.nav.core.MlWeightsOverlay;
import ai.frankrail.nav.core.NavLeg;
import ai.frankrail.nav.core.NavRoute;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.zip.GZIPInputStream;

/**
 * Non-blocking, fail-open HTTP client for the optional Layer 2 AI Route Judge and
 * Layer 3 Silent Continuous ML Road Optimizer ({@code /nav-judge/api/...}).
 *
 * <p>Never stores or transmits API keys; all LLM credentials live strictly on the backend sidecar.
 * When unconfigured (blank URL) or unreachable, every method degrades cleanly in {@code 0 ms} / fail-open.
 */
public final class RouteJudgeClient {

    public static final Duration CONNECT_TIMEOUT = Duration.ofMillis(1500);
    public static final Duration REQUEST_TIMEOUT = Duration.ofMillis(4500);
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    public record JudgeVerdict(
            boolean applied,
            List<Integer> approvedIndices,
            Map<Integer, String> rejectedReasons,
            List<String> flaggedNonExits,
            boolean cached,
            String cacheTier,
            double latencyMs
    ) {
        public static final JudgeVerdict SKIPPED = new JudgeVerdict(
                false, List.of(), Map.of(), List.of(), false, "skipped", 0.0
        );
    }

    public record MlWeightsSyncResult(
            boolean updated,
            boolean notModified,
            String etag,
            MlWeightsOverlay overlay
    ) {
        public static final MlWeightsSyncResult UNCHANGED = new MlWeightsSyncResult(false, true, "", MlWeightsOverlay.EMPTY);
        public static final MlWeightsSyncResult UNAVAILABLE = new MlWeightsSyncResult(false, false, "", MlWeightsOverlay.EMPTY);
    }

    private final String baseUrl;
    private final HttpClient http;

    public RouteJudgeClient(String baseUrl) {
        this.baseUrl = normalizeBaseUrl(baseUrl);
        this.http = this.baseUrl.isEmpty() ? null : HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    public boolean isEnabled() {
        return !baseUrl.isEmpty() && http != null;
    }

    public String baseUrl() {
        return baseUrl;
    }

    /**
     * Fetches the latest Layer 3 {@link MlWeightsOverlay} using conditional {@code If-None-Match} ETag.
     * Strictly fail-open: returns {@link MlWeightsSyncResult#UNAVAILABLE} on any network/timeout error.
     */
    public CompletableFuture<MlWeightsSyncResult> fetchMlWeightsAsync(String currentEtag) {
        if (!isEnabled()) {
            return CompletableFuture.completedFuture(MlWeightsSyncResult.UNAVAILABLE);
        }
        try {
            HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(baseUrl + "/api/ml-weights"))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Accept", "application/json")
                    .header("Accept-Encoding", "gzip")
                    .GET();
            if (currentEtag != null && !currentEtag.isBlank()) {
                rb.header("If-None-Match", currentEtag.trim());
            }
            return http.sendAsync(rb.build(), HttpResponse.BodyHandlers.ofByteArray())
                    .handle((resp, err) -> {
                        if (err != null || resp == null) {
                            return MlWeightsSyncResult.UNAVAILABLE;
                        }
                        if (resp.statusCode() == 304) {
                            String etag = resp.headers().firstValue("ETag").orElse(currentEtag == null ? "" : currentEtag);
                            return new MlWeightsSyncResult(false, true, etag, MlWeightsOverlay.EMPTY);
                        }
                        if (resp.statusCode() != 200) {
                            return MlWeightsSyncResult.UNAVAILABLE;
                        }
                        try {
                            String body = decodeBody(resp);
                            String etag = resp.headers().firstValue("ETag").orElse("");
                            MlWeightsOverlay overlay = MlWeightsOverlay.parseJson(body, etag);
                            return new MlWeightsSyncResult(true, false, etag, overlay);
                        } catch (Exception e) {
                            return MlWeightsSyncResult.UNAVAILABLE;
                        }
                    });
        } catch (Exception e) {
            return CompletableFuture.completedFuture(MlWeightsSyncResult.UNAVAILABLE);
        }
    }

    /**
     * Evaluates Top-K candidate routes asynchronously via {@code POST /api/judge}.
     * Always fails open to {@link JudgeVerdict#SKIPPED} if offline, slow, or invalid.
     */
    public CompletableFuture<JudgeVerdict> judgeRoutesAsync(
            String profile,
            double sx, double sy, double sz, boolean insideStation,
            double gx, double gy, double gz, String destLabel,
            List<NavRoute> candidates
    ) {
        if (!isEnabled() || candidates == null || candidates.isEmpty()) {
            return CompletableFuture.completedFuture(JudgeVerdict.SKIPPED);
        }
        try {
            JsonObject payload = buildJudgePayload(profile, sx, sy, sz, insideStation, gx, gy, gz, destLabel, candidates);
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/judge"))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(payload), StandardCharsets.UTF_8))
                    .build();
            return http.sendAsync(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                    .handle((resp, err) -> {
                        if (err != null || resp == null || resp.statusCode() != 200) {
                            return JudgeVerdict.SKIPPED;
                        }
                        return parseJudgeResponse(resp.body(), candidates.size());
                    });
        } catch (Exception e) {
            return CompletableFuture.completedFuture(JudgeVerdict.SKIPPED);
        }
    }

    /**
     * Sends a compact anonymized batch of Layer 3 telemetry events via {@code POST /api/telemetry}.
     * Fire-and-forget; never blocks gameplay or throws.
     */
    public CompletableFuture<Boolean> sendTelemetryBatchAsync(String graphHash, List<Map<String, Object>> events) {
        if (!isEnabled() || events == null || events.isEmpty()) {
            return CompletableFuture.completedFuture(false);
        }
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("graph_hash", graphHash == null ? "" : graphHash);
            body.put("events", events);
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/telemetry"))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body), StandardCharsets.UTF_8))
                    .build();
            return http.sendAsync(req, HttpResponse.BodyHandlers.discarding())
                    .handle((resp, err) -> err == null && resp != null && resp.statusCode() == 200);
        } catch (Exception e) {
            return CompletableFuture.completedFuture(false);
        }
    }

    public static JsonObject buildJudgePayload(
            String profile,
            double sx, double sy, double sz, boolean insideStation,
            double gx, double gy, double gz, String destLabel,
            List<NavRoute> candidates
    ) {
        JsonObject root = new JsonObject();
        root.addProperty("profile", profile == null ? "DRIVE_PLUS_TRANSIT" : profile);
        JsonObject orig = new JsonObject();
        orig.addProperty("x", Math.round(sx));
        orig.addProperty("y", Math.round(sy));
        orig.addProperty("z", Math.round(sz));
        orig.addProperty("inside_station", insideStation);
        root.add("origin", orig);

        JsonObject dest = new JsonObject();
        dest.addProperty("x", Math.round(gx));
        dest.addProperty("y", Math.round(gy));
        dest.addProperty("z", Math.round(gz));
        dest.addProperty("label", destLabel == null ? "" : destLabel);
        root.add("destination", dest);

        JsonArray candArr = new JsonArray();
        for (int i = 0; i < candidates.size(); i++) {
            NavRoute r = candidates.get(i);
            JsonObject c = new JsonObject();
            c.addProperty("index", i);
            c.addProperty("label", r.labelZh());
            c.addProperty("total_dist_m", Math.round(r.totalDistanceM()));
            c.addProperty("total_sec", Math.round(r.totalDurationSec()));
            c.addProperty("transfers", r.transferCount());
            JsonArray legsArr = new JsonArray();
            for (NavLeg l : r.legs()) {
                JsonObject lo = new JsonObject();
                lo.addProperty("kind", l.kind().name());
                lo.addProperty("title", l.titleZh());
                lo.addProperty("detail", l.detailZh());
                lo.addProperty("dist_m", Math.round(l.distanceM()));
                lo.addProperty("sec", Math.round(l.durationSec()));
                if (l.transitMode() != null) lo.addProperty("mode", l.transitMode().name());
                if (l.entryExit() != null) {
                    lo.addProperty("entry_station_id", l.entryExit().stationId());
                    lo.addProperty("entry_exit", l.entryExit().exitCode());
                    lo.addProperty("entry_hint", l.entryExit().roadHint());
                }
                if (l.alightExit() != null) {
                    lo.addProperty("alight_station_id", l.alightExit().stationId());
                    lo.addProperty("alight_exit", l.alightExit().exitCode());
                    lo.addProperty("alight_hint", l.alightExit().roadHint());
                }
                legsArr.add(lo);
            }
            c.add("legs", legsArr);
            candArr.add(c);
        }
        root.add("candidates", candArr);
        return root;
    }

    public static JudgeVerdict parseJudgeResponse(String json, int candidateCount) {
        if (json == null || json.isBlank()) {
            return JudgeVerdict.SKIPPED;
        }
        try {
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            List<Integer> approved = new ArrayList<>();
            if (obj.has("approved_indices") && obj.get("approved_indices").isJsonArray()) {
                for (JsonElement el : obj.getAsJsonArray("approved_indices")) {
                    int idx = el.getAsInt();
                    if (idx >= 0 && idx < candidateCount && !approved.contains(idx)) {
                        approved.add(idx);
                    }
                }
            }
            Map<Integer, String> rejected = new LinkedHashMap<>();
            if (obj.has("rejected") && obj.get("rejected").isJsonArray()) {
                for (JsonElement el : obj.getAsJsonArray("rejected")) {
                    if (!el.isJsonObject()) continue;
                    JsonObject ro = el.getAsJsonObject();
                    int idx = ro.has("index") ? ro.get("index").getAsInt() : -1;
                    String reason = ro.has("reason") ? ro.get("reason").getAsString() : "";
                    if (idx >= 0 && idx < candidateCount) {
                        rejected.put(idx, reason);
                    }
                }
            }
            List<String> flagged = new ArrayList<>();
            if (obj.has("flagged_non_exits") && obj.get("flagged_non_exits").isJsonArray()) {
                for (JsonElement el : obj.getAsJsonArray("flagged_non_exits")) {
                    if (el.isJsonPrimitive()) flagged.add(el.getAsString());
                }
            }
            boolean cached = obj.has("cached") && obj.get("cached").getAsBoolean();
            String tier = obj.has("cache_tier") ? obj.get("cache_tier").getAsString() : "";
            double latency = obj.has("latency_ms") ? obj.get("latency_ms").getAsDouble() : 0.0;
            // Fail-open safety: never reject ALL candidates if approved list is empty
            if (approved.isEmpty()) {
                return JudgeVerdict.SKIPPED;
            }
            return new JudgeVerdict(true, List.copyOf(approved), Map.copyOf(rejected),
                    List.copyOf(flagged), cached, tier, latency);
        } catch (Exception e) {
            return JudgeVerdict.SKIPPED;
        }
    }

    private static String decodeBody(HttpResponse<byte[]> resp) throws Exception {
        byte[] raw = resp.body();
        if (raw == null || raw.length == 0) return "";
        Optional<String> enc = resp.headers().firstValue("Content-Encoding");
        if (enc.isPresent() && enc.get().toLowerCase(java.util.Locale.ROOT).contains("gzip")) {
            try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(raw))) {
                return new String(gz.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
        return new String(raw, StandardCharsets.UTF_8);
    }

    private static String normalizeBaseUrl(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        while (t.endsWith("/")) {
            t = t.substring(0, t.length() - 1);
        }
        return t;
    }
}
