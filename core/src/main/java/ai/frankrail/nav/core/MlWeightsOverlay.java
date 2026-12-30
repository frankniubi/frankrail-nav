package ai.frankrail.nav.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Layer 3 immutable runtime overlay carrying learned continuous-ML routing weights
 * synced silently from {@code GET /nav-judge/api/ml-weights}.
 *
 * <p>All values are defensively clamped so malformed or adversarial payloads can never break
 * pathfinding invariants, and {@link #EMPTY} ensures zero overhead when offline or unconfigured.
 */
public final class MlWeightsOverlay {

    public static final double MIN_EDGE_PENALTY = 0.85;
    public static final double MAX_EDGE_PENALTY = 6.0;
    public static final double QUARANTINE_PENALTY = 12.0;
    public static final double MIN_TRANSFER_SEC = 15.0;
    public static final double MAX_TRANSFER_SEC = 420.0;
    public static final double MAX_BRIDGE_LENGTH_M = 28.0;

    public record LearnedBridge(
            int fromNodeId,
            int toNodeId,
            boolean drivable,
            double lengthM
    ) {}

    public static final MlWeightsOverlay EMPTY = new MlWeightsOverlay(
            "", 0L, "", Map.of(), Set.of(), Map.of(), Map.of(), List.of()
    );

    private final String graphHash;
    private final long updatedAt;
    private final String etag;
    private final Map<Integer, Double> edgePenalties;
    private final Set<Integer> quarantinedEdges;
    private final Map<String, Double> exitScores;
    private final Map<String, Double> transferSec;
    private final List<LearnedBridge> learnedBridges;
    private final Map<Integer, List<LearnedBridge>> bridgesByNode;

    public MlWeightsOverlay(
            String graphHash,
            long updatedAt,
            String etag,
            Map<Integer, Double> edgePenalties,
            Set<Integer> quarantinedEdges,
            Map<String, Double> exitScores,
            Map<String, Double> transferSec,
            List<LearnedBridge> learnedBridges
    ) {
        this.graphHash = graphHash == null ? "" : graphHash;
        this.updatedAt = updatedAt;
        this.etag = etag == null ? "" : etag;

        if (edgePenalties == null || edgePenalties.isEmpty()) {
            this.edgePenalties = Map.of();
        } else {
            Map<Integer, Double> clamped = new HashMap<>(edgePenalties.size() * 4 / 3 + 4);
            for (Map.Entry<Integer, Double> e : edgePenalties.entrySet()) {
                if (e.getKey() != null && e.getValue() != null && Double.isFinite(e.getValue())) {
                    clamped.put(e.getKey(), clamp(e.getValue(), MIN_EDGE_PENALTY, MAX_EDGE_PENALTY));
                }
            }
            this.edgePenalties = Collections.unmodifiableMap(clamped);
        }

        this.quarantinedEdges = (quarantinedEdges == null || quarantinedEdges.isEmpty())
                ? Set.of() : Collections.unmodifiableSet(new HashSet<>(quarantinedEdges));

        if (exitScores == null || exitScores.isEmpty()) {
            this.exitScores = Map.of();
        } else {
            Map<String, Double> norm = new HashMap<>(exitScores.size() * 4 / 3 + 4);
            for (Map.Entry<String, Double> e : exitScores.entrySet()) {
                if (e.getKey() != null && e.getValue() != null && Double.isFinite(e.getValue())) {
                    norm.put(normalizeExitKey(e.getKey()), clamp(e.getValue(), 0.0, 1.0));
                }
            }
            this.exitScores = Collections.unmodifiableMap(norm);
        }

        if (transferSec == null || transferSec.isEmpty()) {
            this.transferSec = Map.of();
        } else {
            Map<String, Double> norm = new HashMap<>(transferSec.size() * 4 / 3 + 4);
            for (Map.Entry<String, Double> e : transferSec.entrySet()) {
                if (e.getKey() != null && e.getValue() != null && Double.isFinite(e.getValue())) {
                    norm.put(e.getKey().trim(), clamp(e.getValue(), MIN_TRANSFER_SEC, MAX_TRANSFER_SEC));
                }
            }
            this.transferSec = Collections.unmodifiableMap(norm);
        }

        if (learnedBridges == null || learnedBridges.isEmpty()) {
            this.learnedBridges = List.of();
            this.bridgesByNode = Map.of();
        } else {
            List<LearnedBridge> valid = new ArrayList<>(learnedBridges.size());
            Map<Integer, List<LearnedBridge>> byNode = new HashMap<>(learnedBridges.size() * 2 + 4);
            for (LearnedBridge b : learnedBridges) {
                if (b == null || b.fromNodeId() < 0 || b.toNodeId() < 0 || b.fromNodeId() == b.toNodeId()) continue;
                if (!Double.isFinite(b.lengthM()) || b.lengthM() <= 0.1 || b.lengthM() > MAX_BRIDGE_LENGTH_M) continue;
                valid.add(b);
                byNode.computeIfAbsent(b.fromNodeId(), k -> new ArrayList<>(2)).add(b);
                byNode.computeIfAbsent(b.toNodeId(), k -> new ArrayList<>(2))
                        .add(new LearnedBridge(b.toNodeId(), b.fromNodeId(), b.drivable(), b.lengthM()));
            }
            this.learnedBridges = Collections.unmodifiableList(valid);
            Map<Integer, List<LearnedBridge>> frozen = new HashMap<>(byNode.size() * 4 / 3 + 4);
            for (Map.Entry<Integer, List<LearnedBridge>> e : byNode.entrySet()) {
                frozen.put(e.getKey(), List.copyOf(e.getValue()));
            }
            this.bridgesByNode = Collections.unmodifiableMap(frozen);
        }
    }

    public boolean isEmpty() {
        return edgePenalties.isEmpty() && quarantinedEdges.isEmpty()
                && exitScores.isEmpty() && transferSec.isEmpty() && learnedBridges.isEmpty();
    }

    public String graphHash() {
        return graphHash;
    }

    public long updatedAt() {
        return updatedAt;
    }

    public String etag() {
        return etag;
    }

    public double edgePenaltyMultiplier(int edgeId) {
        if (quarantinedEdges.contains(edgeId)) {
            return QUARANTINE_PENALTY;
        }
        Double v = edgePenalties.get(edgeId);
        return v != null ? v : 1.0;
    }

    public boolean isEdgeQuarantined(int edgeId) {
        return quarantinedEdges.contains(edgeId);
    }

    public double exitUsabilityScore(long stationId, String exitCode) {
        if (exitScores.isEmpty() || exitCode == null) {
            return 1.0;
        }
        Double v = exitScores.get(stationId + ":" + exitCode.trim().toUpperCase(Locale.ROOT));
        return v != null ? v : 1.0;
    }

    public double transferSecOrDefault(long fromStationId, long toStationId, double defaultSec) {
        if (transferSec.isEmpty()) {
            return defaultSec;
        }
        Double v = transferSec.get(fromStationId + "->" + toStationId);
        if (v == null) {
            v = transferSec.get(toStationId + "->" + fromStationId);
        }
        return v != null ? v : defaultSec;
    }

    public List<LearnedBridge> learnedBridges() {
        return learnedBridges;
    }

    public List<LearnedBridge> learnedBridgesFrom(int nodeId) {
        if (bridgesByNode.isEmpty()) {
            return List.of();
        }
        return bridgesByNode.getOrDefault(nodeId, List.of());
    }

    // ---- Zero-Dependency Resilient JSON Parser ----

    private static final Pattern STR_FIELD = Pattern.compile("\"graph_hash\"\\s*:\\s*\"([^\"]*)\"");
    private static final Pattern LONG_FIELD = Pattern.compile("\"updated_at\"\\s*:\\s*(\\d+)");
    private static final Pattern KV_NUM = Pattern.compile("\"([^\"]+)\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?)");
    private static final Pattern INT_VAL = Pattern.compile("-?\\d+");
    private static final Pattern BRIDGE_OBJ = Pattern.compile("\\{[^}]*\\}");
    private static final Pattern FROM_NODE = Pattern.compile("\"from_node\"\\s*:\\s*(\\d+)");
    private static final Pattern TO_NODE = Pattern.compile("\"to_node\"\\s*:\\s*(\\d+)");
    private static final Pattern LEN_M = Pattern.compile("\"length_m\"\\s*:\\s*(\\d+(?:\\.\\d+)?)");
    private static final Pattern MODE_STR = Pattern.compile("\"mode\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern PASS_INT = Pattern.compile("\"passability\"\\s*:\\s*(\\d+)");

    public static MlWeightsOverlay parseJson(String json, String etag) {
        if (json == null || json.isBlank()) {
            return EMPTY;
        }
        try {
            String hash = "";
            Matcher mh = STR_FIELD.matcher(json);
            if (mh.find()) hash = mh.group(1);

            long updated = 0L;
            Matcher mu = LONG_FIELD.matcher(json);
            if (mu.find()) updated = Long.parseLong(mu.group(1));

            Map<Integer, Double> penalties = new HashMap<>();
            String penBlock = extractSection(json, "edge_penalties", '{', '}');
            if (penBlock != null) {
                Matcher m = KV_NUM.matcher(penBlock);
                while (m.find()) {
                    try {
                        penalties.put(Integer.parseInt(m.group(1).trim()), Double.parseDouble(m.group(2)));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }

            Set<Integer> quarantined = new HashSet<>();
            String qBlock = extractSection(json, "quarantined_edges", '[', ']');
            if (qBlock != null) {
                Matcher m = INT_VAL.matcher(qBlock);
                while (m.find()) {
                    try {
                        quarantined.add(Integer.parseInt(m.group()));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }

            Map<String, Double> exScores = new HashMap<>();
            String exBlock = extractSection(json, "exit_scores", '{', '}');
            if (exBlock != null) {
                Matcher m = KV_NUM.matcher(exBlock);
                while (m.find()) {
                    try {
                        exScores.put(m.group(1), Double.parseDouble(m.group(2)));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }

            Map<String, Double> xferMap = new HashMap<>();
            String xBlock = extractSection(json, "transfer_sec", '{', '}');
            if (xBlock != null) {
                Matcher m = KV_NUM.matcher(xBlock);
                while (m.find()) {
                    try {
                        xferMap.put(m.group(1), Double.parseDouble(m.group(2)));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }

            List<LearnedBridge> bridges = new ArrayList<>();
            String bBlock = extractSection(json, "learned_bridges", '[', ']');
            if (bBlock != null) {
                Matcher mb = BRIDGE_OBJ.matcher(bBlock);
                while (mb.find()) {
                    String obj = mb.group();
                    Matcher mf = FROM_NODE.matcher(obj);
                    Matcher mt = TO_NODE.matcher(obj);
                    Matcher ml = LEN_M.matcher(obj);
                    if (mf.find() && mt.find() && ml.find()) {
                        int fn = Integer.parseInt(mf.group(1));
                        int tn = Integer.parseInt(mt.group(1));
                        double len = Double.parseDouble(ml.group(1));
                        boolean drv = false;
                        Matcher mm = MODE_STR.matcher(obj);
                        if (mm.find()) {
                            drv = "DRIVE".equalsIgnoreCase(mm.group(1).trim());
                        } else {
                            Matcher mp = PASS_INT.matcher(obj);
                            if (mp.find()) {
                                int pOrd = Integer.parseInt(mp.group(1));
                                drv = (pOrd == Passability.DRIVABLE_STANDARD.ordinal()
                                        || pOrd == Passability.DRIVABLE_OFFROAD.ordinal());
                            }
                        }
                        bridges.add(new LearnedBridge(fn, tn, drv, len));
                    }
                }
            }

            return new MlWeightsOverlay(hash, updated, etag, penalties, quarantined, exScores, xferMap, bridges);
        } catch (Exception e) {
            return EMPTY;
        }
    }

    private static String extractSection(String json, String key, char open, char close) {
        String needle = "\"" + key + "\"";
        int kIdx = json.indexOf(needle);
        if (kIdx < 0) return null;
        int colon = json.indexOf(':', kIdx + needle.length());
        if (colon < 0) return null;
        int start = -1;
        for (int i = colon + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (Character.isWhitespace(c)) continue;
            if (c == open) {
                start = i;
            }
            break;
        }
        if (start < 0) return null;
        int depth = 0;
        boolean inStr = false;
        boolean esc = false;
        for (int i = start; i < json.length(); i++) {
            char c = json.charAt(i);
            if (esc) {
                esc = false;
                continue;
            }
            if (c == '\\' && inStr) {
                esc = true;
                continue;
            }
            if (c == '"') {
                inStr = !inStr;
                continue;
            }
            if (!inStr) {
                if (c == open) depth++;
                else if (c == close) {
                    depth--;
                    if (depth == 0) {
                        return json.substring(start + 1, i);
                    }
                }
            }
        }
        return null;
    }

    private static String normalizeExitKey(String raw) {
        int c = raw.indexOf(':');
        if (c <= 0) return raw.trim().toUpperCase(Locale.ROOT);
        return raw.substring(0, c).trim() + ":" + raw.substring(c + 1).trim().toUpperCase(Locale.ROOT);
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
