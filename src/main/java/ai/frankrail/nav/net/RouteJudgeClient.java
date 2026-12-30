package ai.frankrail.nav.net;

import ai.frankrail.nav.core.MlWeightsOverlay;
import ai.frankrail.nav.core.NavLeg;
import ai.frankrail.nav.core.NavPreferences;
import ai.frankrail.nav.core.NavRoute;
import ai.frankrail.nav.core.StationExit;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.zip.GZIPInputStream;

/**
 * Non-blocking, fail-open HTTP client for the Layer 2 AI Route Judge and
 * Layer 3 Silent Continuous ML Road Optimizer ({@code /nav-judge/api/...}).
 *
 * <p>Never stores or transmits API keys; all LLM credentials live strictly on the backend sidecar.
 * When unconfigured (blank URL) or unreachable, every method degrades cleanly in {@code 0 ms} / fail-open.
 */
public final class RouteJudgeClient {

    public static final Duration CONNECT_TIMEOUT = Duration.ofMillis(2500);
    /** Allows first-time live claude-haiku-4-5 calls (~7-9s) to populate SQLite + 192D cache without blocking UI. */
    public static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(14);
    /** Fast budget for conditional ETag ML weight sync and fire-and-forget telemetry flushes. */
    public static final Duration FAST_REQUEST_TIMEOUT = Duration.ofSeconds(5);
    public static final String USER_AGENT = "FrankRailNav/0.1.0 (Fabric 1.20.1)";

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    public record FlaggedNonExit(long stationId, String exitCode, String category) {
        public FlaggedNonExit {
            exitCode = exitCode == null ? "" : exitCode.trim();
            category = category == null ? "NON_EXIT_SIGN" : category.trim().toUpperCase(Locale.ROOT);
        }

        public String exitKey() {
            return stationId + ":" + exitCode.toUpperCase(Locale.ROOT);
        }
    }

    public record JudgeVerdict(
            boolean applied,
            List<Integer> approvedIndices,
            Map<Integer, String> rejectedReasons,
            Map<Integer, String> rejectedReasonsEn,
            List<String> flaggedNonExits,
            List<FlaggedNonExit> flaggedExitDetails,
            boolean cached,
            String cacheTier,
            double latencyMs
    ) {
        public static final JudgeVerdict SKIPPED = new JudgeVerdict(
                false, List.of(), Map.of(), Map.of(), List.of(), List.of(), false, "skipped", 0.0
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

    public record VerdictApplyResult(
            List<NavRoute> routes,
            List<Integer> originalIndices,
            Set<Integer> verifiedNewIndices,
            boolean changed,
            boolean filteredAny
    ) {}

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
                    .timeout(FAST_REQUEST_TIMEOUT)
                    .header("User-Agent", USER_AGENT)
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
     * Backward-compatible 10-argument overload evaluating candidate routes via {@code POST /api/judge}.
     */
    public CompletableFuture<JudgeVerdict> judgeRoutesAsync(
            String profile,
            double sx, double sy, double sz, boolean insideStation,
            double gx, double gy, double gz, String destLabel,
            List<NavRoute> candidates
    ) {
        return judgeRoutesAsync(profile, List.of(), sx, sy, sz, insideStation, "", gx, gy, gz, destLabel, candidates);
    }

    /**
     * Evaluates Top-K candidate routes asynchronously using full {@link NavPreferences} avoidance list.
     */
    public CompletableFuture<JudgeVerdict> judgeRoutesAsync(
            NavPreferences prefs,
            double sx, double sy, double sz, boolean insideStation, String originLabel,
            double gx, double gy, double gz, String destLabel,
            List<NavRoute> candidates
    ) {
        NavPreferences safe = prefs == null ? NavPreferences.defaults() : prefs;
        return judgeRoutesAsync(
                safe.profile().name(),
                extractAvoidModes(safe),
                sx, sy, sz, insideStation, originLabel,
                gx, gy, gz, destLabel,
                candidates
        );
    }

    /**
     * Evaluates Top-K candidate routes asynchronously via {@code POST /api/judge}.
     * Always fails open to {@link JudgeVerdict#SKIPPED} if offline, slow, or invalid.
     */
    public CompletableFuture<JudgeVerdict> judgeRoutesAsync(
            String profile,
            List<String> avoidModes,
            double sx, double sy, double sz, boolean insideStation, String originLabel,
            double gx, double gy, double gz, String destLabel,
            List<NavRoute> candidates
    ) {
        if (!isEnabled() || candidates == null || candidates.isEmpty()) {
            return CompletableFuture.completedFuture(JudgeVerdict.SKIPPED);
        }
        try {
            JsonObject payload = buildJudgePayload(
                    profile, avoidModes, sx, sy, sz, insideStation, originLabel, gx, gy, gz, destLabel, candidates);
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/judge"))
                    .timeout(REQUEST_TIMEOUT)
                    .header("User-Agent", USER_AGENT)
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
                    .timeout(FAST_REQUEST_TIMEOUT)
                    .header("User-Agent", USER_AGENT)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body), StandardCharsets.UTF_8))
                    .build();
            return http.sendAsync(req, HttpResponse.BodyHandlers.discarding())
                    .handle((resp, err) -> err == null && resp != null && resp.statusCode() == 200);
        } catch (Exception e) {
            return CompletableFuture.completedFuture(false);
        }
    }

    public static List<String> extractAvoidModes(NavPreferences prefs) {
        if (prefs == null) return List.of();
        List<String> out = new ArrayList<>(4);
        if (prefs.avoidHsr()) out.add("HSR");
        if (prefs.avoidAirplane()) out.add("AIRPLANE");
        if (prefs.avoidMetro()) out.add("METRO");
        if (prefs.avoidLightRail()) out.add("LIGHT_RAIL");
        if (prefs.avoidBus()) out.add("BUS");
        if (prefs.avoidBoat()) out.add("BOAT");
        if (prefs.avoidCableCar()) out.add("CABLE_CAR");
        return out;
    }

    /** Backward-compatible 10-arg builder delegating to the full schema-aligned builder. */
    public static JsonObject buildJudgePayload(
            String profile,
            double sx, double sy, double sz, boolean insideStation,
            double gx, double gy, double gz, String destLabel,
            List<NavRoute> candidates
    ) {
        return buildJudgePayload(profile, List.of(), sx, sy, sz, insideStation, "", gx, gy, gz, destLabel, candidates);
    }

    /**
     * Emits the exact JSON schema consumed by {@code nav-judge/judge_engine.py} and {@code embeddings.py}:
     * top-level {@code profile}, {@code avoid}, {@code inside_start}, {@code origin}, {@code destination},
     * and {@code candidates} with rich leg records ({@code type}, {@code station_id}, {@code station},
     * {@code exit_code}, {@code exit_label}, {@code exit_name}, {@code line}, {@code walk_m}, {@code eta_sec}, {@code summary}).
     */
    public static JsonObject buildJudgePayload(
            String profile,
            List<String> avoidModes,
            double sx, double sy, double sz, boolean insideStation, String originLabel,
            double gx, double gy, double gz, String destLabel,
            List<NavRoute> candidates
    ) {
        String safeOrigin = originLabel == null ? "" : originLabel.trim();
        String safeDest = destLabel == null ? "" : destLabel.trim();

        JsonObject root = new JsonObject();
        root.addProperty("profile", (profile == null || profile.isBlank()) ? "DRIVE_PLUS_TRANSIT" : profile);

        JsonArray avoidArr = new JsonArray();
        if (avoidModes != null) {
            for (String m : avoidModes) {
                if (m != null && !m.isBlank()) {
                    avoidArr.add(m.trim().toUpperCase(Locale.ROOT));
                }
            }
        }
        root.add("avoid", avoidArr);
        root.addProperty("inside_start", insideStation);

        JsonObject orig = new JsonObject();
        orig.addProperty("x", Math.round(sx));
        orig.addProperty("y", Math.round(sy));
        orig.addProperty("z", Math.round(sz));
        orig.addProperty("inside_station", insideStation);
        if (!safeOrigin.isEmpty()) {
            orig.addProperty("label", safeOrigin);
        }
        root.add("origin", orig);

        JsonObject dest = new JsonObject();
        dest.addProperty("x", Math.round(gx));
        dest.addProperty("y", Math.round(gy));
        dest.addProperty("z", Math.round(gz));
        dest.addProperty("label", safeDest);
        root.add("destination", dest);

        JsonArray candArr = new JsonArray();
        if (candidates != null) {
            for (int i = 0; i < candidates.size(); i++) {
                NavRoute r = candidates.get(i);
                if (r == null) continue;
                JsonObject c = new JsonObject();
                c.addProperty("index", i);
                c.addProperty("label", r.labelZh());
                c.addProperty("summary", r.summaryZh());
                c.addProperty("total_dist_m", Math.round(r.totalDistanceM()));
                c.addProperty("total_sec", Math.round(r.totalDurationSec()));
                c.addProperty("transfers", r.transferCount());
                c.add("legs", buildLegsArray(r.legs(), insideStation, safeOrigin, safeDest));
                candArr.add(c);
            }
        }
        root.add("candidates", candArr);
        return root;
    }

    private static JsonArray buildLegsArray(
            List<NavLeg> legs, boolean insideStation, String originLabel, String destLabel
    ) {
        JsonArray legsArr = new JsonArray();
        if (legs == null || legs.isEmpty()) {
            return legsArr;
        }
        for (int li = 0; li < legs.size(); li++) {
            NavLeg l = legs.get(li);
            NavLeg prev = li > 0 ? legs.get(li - 1) : null;
            NavLeg next = (li + 1 < legs.size()) ? legs.get(li + 1) : null;

            // Emit explicit in_station_transfer marker between two directly consecutive TRANSIT legs
            if (l.kind() == NavLeg.LegKind.TRANSIT && prev != null && prev.kind() == NavLeg.LegKind.TRANSIT) {
                JsonObject xfer = new JsonObject();
                StationExit hub = l.entryExit() != null ? l.entryExit() : prev.alightExit();
                long stId = hub != null ? hub.stationId() : 0L;
                String stName = hub != null ? hub.stationNameZh() : "";
                xfer.addProperty("type", "in_station_transfer");
                xfer.addProperty("kind", "TRANSFER");
                xfer.addProperty("station_id", stId);
                xfer.addProperty("station", stName);
                xfer.addProperty("exit_code", "");
                xfer.addProperty("exit_label", "");
                xfer.addProperty("line", l.titleZh());
                xfer.addProperty("from_line", prev.titleZh());
                xfer.addProperty("to_line", l.titleZh());
                xfer.addProperty("walk_m", 0);
                xfer.addProperty("eta_sec", 30);
                xfer.addProperty("summary", stName.isEmpty() ? "站内换乘" : (stName + " 站内换乘"));
                legsArr.add(xfer);
            }

            if (l.kind() == NavLeg.LegKind.TRANSIT) {
                legsArr.add(buildTransitLegJson(l, li == 0 && insideStation));
            } else {
                boolean isIndoorTransfer = l.kind() == NavLeg.LegKind.WALK
                        && (l.titleZh().contains("站内换乘") || l.detailZh().contains("站内换乘"));
                boolean isOutdoorTransfer = l.kind() == NavLeg.LegKind.WALK
                        && !isIndoorTransfer
                        && l.alightExit() != null && l.entryExit() != null;
                if (isOutdoorTransfer) {
                    // Explicit exit_station -> walk -> enter_station sequence so judge_engine detects
                    // both non-street exit roles AND same-station exit+reenter flaws cleanly.
                    legsArr.add(buildStationPortalLegJson("exit_station", l.alightExit()));
                    legsArr.add(buildRoadLegJson("walk", l,
                            formatExitLabel(l.alightExit()),
                            formatExitLabel(l.entryExit()),
                            l.entryExit()));
                    legsArr.add(buildStationPortalLegJson("enter_station", l.entryExit()));
                } else if (isIndoorTransfer) {
                    JsonObject xfer = new JsonObject();
                    StationExit hub = l.entryExit() != null ? l.entryExit() : l.alightExit();
                    xfer.addProperty("type", "in_station_transfer");
                    xfer.addProperty("kind", l.kind().name());
                    xfer.addProperty("mode", "WALK");
                    xfer.addProperty("station_id", hub != null ? hub.stationId() : 0L);
                    xfer.addProperty("station", hub != null ? hub.stationNameZh() : "");
                    xfer.addProperty("exit_code", "");
                    xfer.addProperty("exit_label", "");
                    xfer.addProperty("line", "");
                    xfer.addProperty("from", l.alightExit() != null ? l.alightExit().stationNameZh() : "");
                    xfer.addProperty("to", l.entryExit() != null ? l.entryExit().stationNameZh() : "");
                    xfer.addProperty("walk_m", Math.round(l.distanceM()));
                    xfer.addProperty("meters", Math.round(l.distanceM()));
                    xfer.addProperty("eta_sec", Math.round(l.durationSec()));
                    xfer.addProperty("sec", Math.round(l.durationSec()));
                    xfer.addProperty("summary", combineSummary(l.titleZh(), l.detailZh()));
                    legsArr.add(xfer);
                } else {
                    String type = l.kind() == NavLeg.LegKind.DRIVE ? "drive" : "walk";
                    StationExit portal = l.entryExit() != null ? l.entryExit() : l.alightExit();
                    String fromLbl = l.alightExit() != null
                            ? formatExitLabel(l.alightExit())
                            : (originLabel.isEmpty() ? "起点" : originLabel);
                    String toLbl = l.entryExit() != null
                            ? formatExitLabel(l.entryExit())
                            : (destLabel.isEmpty() ? "终点" : destLabel);
                    // When entering a station right before a TRANSIT leg, expose the exit on the access leg
                    // (and if coming right after a TRANSIT leg at the same station, emit exit_station before walk)
                    if (prev != null && prev.kind() == NavLeg.LegKind.TRANSIT && l.alightExit() != null) {
                        legsArr.add(buildStationPortalLegJson("exit_station", l.alightExit()));
                    }
                    legsArr.add(buildRoadLegJson(type, l, fromLbl, toLbl, portal));
                    if (next != null && next.kind() == NavLeg.LegKind.TRANSIT && l.entryExit() != null) {
                        legsArr.add(buildStationPortalLegJson("enter_station", l.entryExit()));
                    }
                }
            }
        }
        return legsArr;
    }

    private static JsonObject buildTransitLegJson(NavLeg l, boolean insideStart) {
        JsonObject lo = new JsonObject();
        lo.addProperty("type", "ride");
        lo.addProperty("kind", l.kind().name());
        if (l.transitMode() != null) {
            lo.addProperty("mode", l.transitMode().name());
        }
        String line = cleanLineName(l.titleZh());
        lo.addProperty("line", line);
        StationExit boardEx = l.entryExit();
        StationExit alightEx = l.alightExit();
        lo.addProperty("station_id", boardEx != null ? boardEx.stationId() : (alightEx != null ? alightEx.stationId() : 0L));
        lo.addProperty("station", boardEx != null ? boardEx.stationNameZh() : (alightEx != null ? alightEx.stationNameZh() : ""));
        lo.addProperty("exit_code", "");
        lo.addProperty("exit_label", "");
        String fromSt = boardEx != null ? boardEx.stationNameZh() : "";
        if (!l.boardPlatformName().isEmpty()) {
            fromSt = fromSt.isEmpty() ? ("Plat " + l.boardPlatformName()) : (fromSt + "(Plat " + l.boardPlatformName() + ")");
        }
        String toSt = alightEx != null ? alightEx.stationNameZh() : "";
        if (!l.alightPlatformName().isEmpty()) {
            toSt = toSt.isEmpty() ? ("Plat " + l.alightPlatformName()) : (toSt + "(Plat " + l.alightPlatformName() + ")");
        }
        lo.addProperty("from", fromSt);
        lo.addProperty("to", toSt);
        if (!l.boardPlatformName().isEmpty()) {
            lo.addProperty("board_platform", l.boardPlatformName());
        }
        if (!l.alightPlatformName().isEmpty()) {
            lo.addProperty("alight_platform", l.alightPlatformName());
        }
        lo.addProperty("stops", l.stopCount());
        lo.addProperty("walk_m", 0);
        lo.addProperty("dist_m", Math.round(l.distanceM()));
        lo.addProperty("meters", Math.round(l.distanceM()));
        lo.addProperty("eta_sec", Math.round(l.durationSec()));
        lo.addProperty("sec", Math.round(l.durationSec()));
        lo.addProperty("summary", combineSummary(l.titleZh(), l.detailZh()));
        if (insideStart) {
            lo.addProperty("inside_start", true);
        }
        return lo;
    }

    private static JsonObject buildRoadLegJson(
            String type, NavLeg l, String fromLbl, String toLbl, StationExit portal
    ) {
        JsonObject lo = new JsonObject();
        lo.addProperty("type", type);
        lo.addProperty("kind", l.kind().name());
        lo.addProperty("mode", l.kind().name());
        lo.addProperty("line", "");
        lo.addProperty("station_id", portal != null ? portal.stationId() : 0L);
        lo.addProperty("station", portal != null ? portal.stationNameZh() : "");
        lo.addProperty("exit_code", portal != null ? portal.exitCode() : "");
        lo.addProperty("exit_label", portal != null ? formatExitLabel(portal) : "");
        if (portal != null && !portal.roadHint().isEmpty()) {
            lo.addProperty("exit_name", portal.roadHint());
        }
        lo.addProperty("from", fromLbl);
        lo.addProperty("to", toLbl);
        long dist = Math.round(l.distanceM());
        long sec = Math.round(l.durationSec());
        lo.addProperty("walk_m", l.kind() == NavLeg.LegKind.WALK ? dist : 0L);
        lo.addProperty("dist_m", dist);
        lo.addProperty("meters", dist);
        lo.addProperty("eta_sec", sec);
        lo.addProperty("sec", sec);
        lo.addProperty("summary", combineSummary(l.titleZh(), l.detailZh()));
        return lo;
    }

    private static JsonObject buildStationPortalLegJson(String type, StationExit ex) {
        JsonObject lo = new JsonObject();
        lo.addProperty("type", type);
        lo.addProperty("station_id", ex.stationId());
        lo.addProperty("station", ex.stationNameZh());
        lo.addProperty("exit_code", ex.exitCode());
        lo.addProperty("exit_label", formatExitLabel(ex));
        lo.addProperty("exit_name", ex.roadHint());
        lo.addProperty("line", "");
        lo.addProperty("walk_m", 0);
        lo.addProperty("eta_sec", 0);
        lo.addProperty("summary", ("exit_station".equals(type) ? "出站 " : "进站 ") + formatExitLabel(ex));
        return lo;
    }

    private static String formatExitLabel(StationExit ex) {
        if (ex == null) return "";
        String base = ex.displayLabelZh();
        if (ex.roadHint() != null && !ex.roadHint().isBlank()) {
            return base + " (" + ex.roadHint().trim() + ")";
        }
        return base;
    }

    private static String cleanLineName(String rawTitle) {
        if (rawTitle == null) return "";
        String s = rawTitle.trim();
        if (s.startsWith("乘坐 ")) {
            s = s.substring(3).trim();
        }
        int lp = s.indexOf('（');
        if (lp > 0) {
            s = s.substring(0, lp).trim();
        }
        return s;
    }

    private static String combineSummary(String title, String detail) {
        String t = title == null ? "" : title.trim();
        String d = detail == null ? "" : detail.trim();
        if (t.isEmpty()) return d;
        if (d.isEmpty() || d.equals(t)) return t;
        return t + " · " + d;
    }

    public static JudgeVerdict parseJudgeResponse(String json, int candidateCount) {
        if (json == null || json.isBlank()) {
            return JudgeVerdict.SKIPPED;
        }
        try {
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            String tier = obj.has("cache_tier") && obj.get("cache_tier").isJsonPrimitive()
                    ? obj.get("cache_tier").getAsString() : "";
            boolean degraded = (obj.has("degraded") && obj.get("degraded").isJsonPrimitive()
                    && obj.get("degraded").getAsBoolean())
                    || "fallback_offline".equalsIgnoreCase(tier)
                    || "empty".equalsIgnoreCase(tier);
            if (degraded) {
                return JudgeVerdict.SKIPPED;
            }

            List<Integer> approved = new ArrayList<>();
            if (obj.has("approved_indices") && obj.get("approved_indices").isJsonArray()) {
                for (JsonElement el : obj.getAsJsonArray("approved_indices")) {
                    if (!el.isJsonPrimitive()) continue;
                    int idx = el.getAsInt();
                    if (idx >= 0 && idx < candidateCount && !approved.contains(idx)) {
                        approved.add(idx);
                    }
                }
            }

            Map<Integer, String> rejectedZh = new LinkedHashMap<>();
            Map<Integer, String> rejectedEn = new LinkedHashMap<>();
            if (obj.has("rejected") && obj.get("rejected").isJsonArray()) {
                for (JsonElement el : obj.getAsJsonArray("rejected")) {
                    if (!el.isJsonObject()) continue;
                    JsonObject ro = el.getAsJsonObject();
                    int idx = ro.has("index") && ro.get("index").isJsonPrimitive() ? ro.get("index").getAsInt() : -1;
                    if (idx < 0 || idx >= candidateCount) continue;
                    String rZh = optStr(ro, "reason_zh");
                    String rEn = optStr(ro, "reason_en");
                    String rFallback = optStr(ro, "reason");
                    if (rZh.isEmpty()) rZh = !rFallback.isEmpty() ? rFallback : rEn;
                    if (rEn.isEmpty()) rEn = !rFallback.isEmpty() ? rFallback : rZh;
                    rejectedZh.put(idx, rZh);
                    rejectedEn.put(idx, rEn);
                }
            }

            List<String> flaggedKeys = new ArrayList<>();
            List<FlaggedNonExit> flaggedDetails = new ArrayList<>();
            if (obj.has("flagged_non_exits") && obj.get("flagged_non_exits").isJsonArray()) {
                for (JsonElement el : obj.getAsJsonArray("flagged_non_exits")) {
                    if (el.isJsonObject()) {
                        JsonObject fo = el.getAsJsonObject();
                        long sid = fo.has("station_id") && fo.get("station_id").isJsonPrimitive()
                                ? fo.get("station_id").getAsLong() : 0L;
                        String ec = optStr(fo, "exit_code");
                        String cat = optStr(fo, "category");
                        if (!ec.isEmpty()) {
                            FlaggedNonExit detail = new FlaggedNonExit(sid, ec, cat.isEmpty() ? "NON_EXIT_SIGN" : cat);
                            flaggedDetails.add(detail);
                            if (!flaggedKeys.contains(detail.exitKey())) {
                                flaggedKeys.add(detail.exitKey());
                            }
                        }
                    } else if (el.isJsonPrimitive()) {
                        String raw = el.getAsString().trim();
                        if (!raw.isEmpty() && !flaggedKeys.contains(raw)) {
                            flaggedKeys.add(raw);
                            int colon = raw.indexOf(':');
                            if (colon > 0) {
                                try {
                                    long sid = Long.parseLong(raw.substring(0, colon).trim());
                                    String ec = raw.substring(colon + 1).trim();
                                    if (!ec.isEmpty()) {
                                        flaggedDetails.add(new FlaggedNonExit(sid, ec, "NON_EXIT_SIGN"));
                                    }
                                } catch (NumberFormatException ignored) {
                                }
                            }
                        }
                    }
                }
            }

            boolean cached = obj.has("cached") && obj.get("cached").isJsonPrimitive() && obj.get("cached").getAsBoolean();
            double latency = obj.has("latency_ms") && obj.get("latency_ms").isJsonPrimitive()
                    ? obj.get("latency_ms").getAsDouble() : 0.0;

            // Fail-open safety: never reject ALL candidates if approved list is empty
            if (approved.isEmpty()) {
                return JudgeVerdict.SKIPPED;
            }
            return new JudgeVerdict(
                    true,
                    List.copyOf(approved),
                    Map.copyOf(rejectedZh),
                    Map.copyOf(rejectedEn),
                    List.copyOf(flaggedKeys),
                    List.copyOf(flaggedDetails),
                    cached,
                    tier,
                    latency
            );
        } catch (Exception e) {
            return JudgeVerdict.SKIPPED;
        }
    }

    /**
     * Applies a verified {@link JudgeVerdict} to candidate routes:
     * prioritizes approved indices, filters out explicitly rejected routes whenever at least one
     * approved route remains, and records which resulting indices are verified.
     */
    public static VerdictApplyResult applyVerdictToRoutes(List<NavRoute> candidates, JudgeVerdict verdict) {
        if (candidates == null || candidates.isEmpty()) {
            return new VerdictApplyResult(List.of(), List.of(), Set.of(), false, false);
        }
        if (verdict == null || !verdict.applied() || verdict.approvedIndices().isEmpty()) {
            List<Integer> orig = new ArrayList<>(candidates.size());
            for (int i = 0; i < candidates.size(); i++) orig.add(i);
            return new VerdictApplyResult(List.copyOf(candidates), List.copyOf(orig), Set.of(), false, false);
        }

        List<NavRoute> outRoutes = new ArrayList<>(candidates.size());
        List<Integer> origIndices = new ArrayList<>(candidates.size());
        Set<Integer> verifiedNew = new LinkedHashSet<>();
        Set<Integer> placed = new LinkedHashSet<>();
        Set<Integer> rejectedSet = verdict.rejectedReasons().keySet();

        for (int idx : verdict.approvedIndices()) {
            if (idx >= 0 && idx < candidates.size() && placed.add(idx)) {
                verifiedNew.add(outRoutes.size());
                outRoutes.add(candidates.get(idx));
                origIndices.add(idx);
            }
        }

        boolean filteredAny = false;
        for (int i = 0; i < candidates.size(); i++) {
            if (placed.contains(i)) continue;
            if (rejectedSet.contains(i) && !outRoutes.isEmpty()) {
                filteredAny = true;
                continue;
            }
            if (outRoutes.isEmpty() || !rejectedSet.contains(i)) {
                outRoutes.add(candidates.get(i));
                origIndices.add(i);
                placed.add(i);
            }
        }

        if (outRoutes.isEmpty()) {
            // Defensive fail-open fallback
            List<Integer> orig = new ArrayList<>(candidates.size());
            for (int i = 0; i < candidates.size(); i++) orig.add(i);
            return new VerdictApplyResult(List.copyOf(candidates), List.copyOf(orig), Set.of(), false, false);
        }

        boolean orderChanged = outRoutes.size() != candidates.size();
        if (!orderChanged) {
            for (int i = 0; i < origIndices.size(); i++) {
                if (origIndices.get(i) != i) {
                    orderChanged = true;
                    break;
                }
            }
        }
        return new VerdictApplyResult(
                List.copyOf(outRoutes),
                List.copyOf(origIndices),
                Set.copyOf(verifiedNew),
                orderChanged,
                filteredAny
        );
    }

    private static String optStr(JsonObject obj, String key) {
        return obj.has(key) && obj.get(key).isJsonPrimitive() ? obj.get(key).getAsString().trim() : "";
    }

    private static String decodeBody(HttpResponse<byte[]> resp) throws Exception {
        byte[] raw = resp.body();
        if (raw == null || raw.length == 0) return "";
        Optional<String> enc = resp.headers().firstValue("Content-Encoding");
        if (enc.isPresent() && enc.get().toLowerCase(Locale.ROOT).contains("gzip")) {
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
