package ai.frankrail.nav.core;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Semantic classification of MTR {@link StationExit} entries (Layer 1B/1C + Layer 2).
 *
 * <p>Builders frequently store indoor platform halls ({@code 树园北 A1 上行月台厅A}), transfer corridors
 * ({@code 树园北 E7 转乘高速铁路}), concourses, or notice signs ({@code 豫园 N1 注意：D4快捷电梯暂停运行})
 * inside MTR's station-exit dictionary. Classifying each exit separates outdoor street portals from
 * indoor station facilities while preserving dual-purpose street exits ({@code 册那河湾 E1 大东方道 | 换乘黄线}).
 */
public enum ExitRole {
    /** Genuine outdoor street entrance/exit (including dual-purpose street exits that mention transfers). */
    STREET_EXIT(true, true, false),
    /** Pedestrian walkway, underpass, or skywalk tunnel (walk-usable, not drivable drop-off). */
    WALKWAY_TUNNEL(true, false, false),
    /** Indoor concourse / ticket hall (street-usable only if directly adjacent to a main road). */
    CONCOURSE(false, false, false),
    /** Indoor transfer corridor / liaison passage (mined into INDOOR_HUB transfer edges, never a street exit). */
    TRANSFER_CORRIDOR(false, false, true),
    /** Indoor platform hall / boarding deck (strictly forbidden as outdoor street access/egress). */
    PLATFORM_HALL(false, false, false),
    /** Out-of-service notice, terminus-only sign, raw railway sign slot, or airside-only port (excluded everywhere). */
    NON_EXIT_SIGN(false, false, false);

    public static final String BUNDLED_SEMANTICS_RESOURCE = "/assets/frankrail_nav/data/exit_semantics.json";

    private final boolean walkUsable;
    private final boolean driveUsable;
    private final boolean transferCorridor;

    ExitRole(boolean walkUsable, boolean driveUsable, boolean transferCorridor) {
        this.walkUsable = walkUsable;
        this.driveUsable = driveUsable;
        this.transferCorridor = transferCorridor;
    }

    public boolean isWalkUsable() {
        return walkUsable;
    }

    public boolean isDriveUsable() {
        return driveUsable;
    }

    public boolean isTransferCorridor() {
        return transferCorridor;
    }

    public boolean isStrictlyNonStreet() {
        return this == PLATFORM_HALL || this == NON_EXIT_SIGN || this == TRANSFER_CORRIDOR;
    }

    public static ExitRole parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return STREET_EXIT;
        }
        String norm = raw.trim().toUpperCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        return switch (norm) {
            case "STREET_EXIT", "STREET", "EXIT", "DUAL_STREET_WITH_TRANSFER_HINT" -> STREET_EXIT;
            case "WALKWAY_TUNNEL", "WALKWAY", "TUNNEL", "SKYWALK" -> WALKWAY_TUNNEL;
            case "CONCOURSE", "HALL", "PURE_CONCOURSE" -> CONCOURSE;
            case "TRANSFER_CORRIDOR", "TRANSFER", "PURE_TRANSFER_CORRIDOR" -> TRANSFER_CORRIDOR;
            case "PLATFORM_HALL", "PLATFORM", "PURE_PLATFORM_HALL" -> PLATFORM_HALL;
            case "NON_EXIT_SIGN", "NOTICE", "NON_EXIT", "LIFT_OR_NOTICE_SIGN", "AIRPORT_GATE_OR_DIR_PLAT" -> NON_EXIT_SIGN;
            default -> STREET_EXIT;
        };
    }

    // ---- Deterministic Structural Fallback Classifier (calibrated on full 1,213-exit census) ----

    private static final Pattern PAT_NON_EXIT_SIGN = Pattern.compile(
            "(Slots\\[|暂停运行|暫停運行|暂未开放|暫未開放|敬请谅解|终到|終到|无车辆|無車輛|No\\s+Trains|Terminus|仅特许|特许专属|之[A-Z,]+埠口|/[A-Z,]+埠口|登机口|停机坪)",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern PAT_WALKWAY_TUNNEL = Pattern.compile(
            "(东西通行隧道|東西通行隧道|walkby\\s*tunnel|空中连廊|空中連廊|skywalk|地下通道|进站通道|進站通道|plaza\\s*walkway)",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern PAT_PLATFORM_HALL = Pattern.compile(
            "(月台[厅廳]|站台[厅廳]|platfo?rm\\s*hall|platfrom\\s*hall|上行月台|下行月台|月台层|站台层|月台\\(|月台,|便捷站台|高架快线站台|候车大厅|候車大廳|候车$|departure\\s*hall)",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern PAT_CONCOURSE = Pattern.compile(
            "(站厅|站廳|concourse|乘车大堂|乘車大堂|候机大厅|候機大廳|terminal\\s*hall|接待大厅|机场大厅|機場大廳)",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern PAT_TRANSFER = Pattern.compile(
            "(转乘|轉乘|换乘|換乘|transfer|interchange|联络处|聯絡處|liaison|contact\\s*office|距离\\d+号线|distance\\s+from\\s+line)",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern PAT_PURE_LIFT = Pattern.compile(
            "(快速升降机|湖景升降机|^升降机$|^电梯$|^lift$|^elevator$)",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern PAT_DIR_PLATFORM_HINT = Pattern.compile(
            "^往\\s*\\S+.*\\bTo\\s+\\S+",
            Pattern.CASE_INSENSITIVE
    );

    // Real outdoor street/landmark cues that distinguish dual-purpose street exits
    // (e.g. "大东方道 | 换乘黄线", "穿林路 | 换乘10号线", "古洞道 · 古洞站大厅", "沙海绿洲东亭 · T1换乘")
    // while carefully NOT matching "铁路", "线路", "高速铁路", "东户街站".
    private static final Pattern PAT_OUTDOOR_STREET_CUE = Pattern.compile(
            "(大道(?!站)|大街(?!站)|大路(?!站)|(?<![铁線线高公水])路(?!线|口?站)|(?<![铁線线])道(?!站)|林道|步道|广场|公園|公园|东亭|西村|南桥|西岸|码头|停车场|社区|医院|学校|商场|大街|Ave\\b|Road\\b|Rd\\b|Walk\\b|Plaza\\b|Terrace\\b|Village\\b)",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern PAT_STREET_PREFIX_BEFORE_HALL = Pattern.compile(
            "(大道|大街|大路|(?<![铁线])路|(?<![铁线])道)\\s*[·•,，|/]",
            Pattern.CASE_INSENSITIVE
    );

    /**
     * Deterministic fallback role classifier used when an exit is not explicitly listed in
     * {@code exit_semantics.json}. Preserves dual-purpose street exits while rejecting indoor
     * platform halls, transfer corridors, and notice signs.
     */
    public static ExitRole inferFallback(StationExit exit) {
        if (exit == null) {
            return STREET_EXIT;
        }
        String code = exit.exitCode().trim();
        String hint = exit.roadHint().trim();
        String stName = exit.stationNameZh().trim();
        if (hint.isEmpty() || hint.equals(stName)) {
            return STREET_EXIT;
        }

        // 1. Notice signs, terminus-only signs, raw sign slots, airside ports (never match station's own name like 长滩埠口)
        if (PAT_NON_EXIT_SIGN.matcher(hint).find()) {
            return NON_EXIT_SIGN;
        }
        if ((code.equalsIgnoreCase("D0") || code.equalsIgnoreCase("U0")) && PAT_DIR_PLATFORM_HINT.matcher(hint).find()) {
            return PLATFORM_HALL;
        }

        // 2. Pedestrian tunnels / skywalks / underwalks
        if (PAT_WALKWAY_TUNNEL.matcher(hint).find()) {
            return WALKWAY_TUNNEL;
        }

        // 3. Indoor platform halls (树园北 A1/A2/B1/B2/C1/O0/XU1, 第一城中 C1..C5/X1, 第三城军 O1..O3, 恶灵笼, 树园南 M2/S2/S4)
        if (PAT_PLATFORM_HALL.matcher(hint).find()) {
            return PLATFORM_HALL;
        }

        // 4. Indoor concourses (unless preceded by a street road name like "古洞道 · 古洞站大厅")
        if (PAT_CONCOURSE.matcher(hint).find()) {
            if (PAT_STREET_PREFIX_BEFORE_HALL.matcher(hint).find()) {
                return STREET_EXIT;
            }
            return CONCOURSE;
        }

        // 5. Transfer corridors — preserve genuine dual-purpose street exits (册那河湾 E1, 天然公园 E1, 州政府火车站 A1, 沙城 B1, 鼓浪屿 E3)
        if (PAT_TRANSFER.matcher(hint).find()) {
            // Strip any "换乘/转乘/往...站" transfer clauses before checking for an outdoor street/landmark cue
            String streetCandidate = stripTransferClauses(hint);
            if (!streetCandidate.isEmpty() && PAT_OUTDOOR_STREET_CUE.matcher(streetCandidate).find()) {
                return STREET_EXIT;
            }
            return TRANSFER_CORRIDOR;
        }

        // 6. Pure indoor lift markers without street context
        if (PAT_PURE_LIFT.matcher(hint).find()) {
            return CONCOURSE;
        }

        return STREET_EXIT;
    }

    private static String stripTransferClauses(String hint) {
        // Split on major separators and keep segments that are NOT pure transfer/line-transfer notes
        String[] parts = hint.split("[|;；·•]");
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            String p = part.trim();
            if (p.isEmpty()) continue;
            if (PAT_TRANSFER.matcher(p).find()) continue;
            if (p.matches("^(往|通往|去往)?.*(线|線|高铁|高鐵|铁路|鐵路|电车|電車|站)$")) continue;
            if (!sb.isEmpty()) sb.append(' ');
            sb.append(p);
        }
        return sb.toString().trim();
    }

    /**
     * Immutable runtime lookup table mapping station exits to their AI-verified {@link ExitRole},
     * with deterministic fallback for any unindexed or newly built exits.
     */
    public static final class ExitSemantics {
        public static final ExitSemantics FALLBACK_ONLY = new ExitSemantics(Map.of(), Map.of());

        private static volatile ExitSemantics cachedBundled;

        private final Map<String, ExitRole> byStationAndCode;
        private final Map<Integer, ExitRole> byExitId;

        public ExitSemantics(Map<String, ExitRole> byStationAndCode, Map<Integer, ExitRole> byExitId) {
            this.byStationAndCode = byStationAndCode == null || byStationAndCode.isEmpty()
                    ? Map.of() : Collections.unmodifiableMap(new HashMap<>(byStationAndCode));
            this.byExitId = byExitId == null || byExitId.isEmpty()
                    ? Map.of() : Collections.unmodifiableMap(new HashMap<>(byExitId));
        }

        public int explicitEntryCount() {
            return byStationAndCode.size() + byExitId.size();
        }

        /** Returns an immutable copy applying runtime-verified {@code stationId:exitCode -> ExitRole} overrides. */
        public ExitSemantics withOverrides(Map<String, ExitRole> overrides) {
            if (overrides == null || overrides.isEmpty()) {
                return this;
            }
            Map<String, ExitRole> merged = new HashMap<>(byStationAndCode.size() + overrides.size() + 8);
            merged.putAll(byStationAndCode);
            boolean changed = false;
            for (Map.Entry<String, ExitRole> e : overrides.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) continue;
                String normKey = normalizeStationCodeKey(e.getKey());
                if (normKey.isEmpty()) continue;
                ExitRole prev = merged.put(normKey, e.getValue());
                if (prev != e.getValue()) {
                    changed = true;
                }
            }
            return changed ? new ExitSemantics(merged, byExitId) : this;
        }

        public ExitRole roleOf(StationExit exit) {
            if (exit == null) {
                return STREET_EXIT;
            }
            if (!byStationAndCode.isEmpty()) {
                String key = exit.stationId() + ":" + exit.exitCode().trim().toUpperCase(Locale.ROOT);
                ExitRole found = byStationAndCode.get(key);
                if (found != null) {
                    return found;
                }
            }
            if (!byExitId.isEmpty()) {
                ExitRole found = byExitId.get(exit.id());
                if (found != null) {
                    return found;
                }
            }
            return inferFallback(exit);
        }

        /** Loads bundled {@code exit_semantics.json} once (cached, `< 3 ms`), degrading cleanly to fallback priors. */
        public static ExitSemantics loadBundledOrFallback() {
            ExitSemantics cached = cachedBundled;
            if (cached != null) {
                return cached;
            }
            ExitSemantics loaded = FALLBACK_ONLY;
            try (InputStream in = ExitRole.class.getResourceAsStream(BUNDLED_SEMANTICS_RESOURCE)) {
                if (in != null) {
                    StringBuilder sb = new StringBuilder(32768);
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            sb.append(line).append('\n');
                        }
                    }
                    loaded = parseJson(sb.toString());
                }
            } catch (Exception ignored) {
                loaded = FALLBACK_ONLY;
            }
            cachedBundled = loaded;
            return loaded;
        }

        // Matches: "<stationId>:<exitCode>" : { ... "role"|"category" : "<ROLE>" ... }
        private static final Pattern ENTRY_OBJ_PAT = Pattern.compile(
                "\"(-?\\d+:[^\"]+)\"\\s*:\\s*\\{[^}]*?\"(?:role|category)\"\\s*:\\s*\"([^\"]+)\"",
                Pattern.DOTALL
        );
        // Matches flat string form: "<stationId>:<exitCode>" : "<ROLE>"
        private static final Pattern ENTRY_STR_PAT = Pattern.compile(
                "\"(-?\\d+:[^\"]+)\"\\s*:\\s*\"([A-Z_]+)\""
        );
        // Matches exitId form: "exit:<id>" : { ... "role"|"category" : "<ROLE>" } or "exit:<id>" : "<ROLE>"
        private static final Pattern EXIT_ID_OBJ_PAT = Pattern.compile(
                "\"exit:(\\d+)\"\\s*:\\s*\\{[^}]*?\"(?:role|category)\"\\s*:\\s*\"([^\"]+)\"",
                Pattern.DOTALL
        );
        private static final Pattern EXIT_ID_STR_PAT = Pattern.compile(
                "\"exit:(\\d+)\"\\s*:\\s*\"([A-Z_]+)\""
        );

        /**
         * Zero-dependency parser accepting compact runtime {@code exit_semantics.json} in either
         * object form ({@code "stationId:code": {"role": "PLATFORM_HALL", "conf": 0.99}}) or
         * flat string form ({@code "stationId:code": "PLATFORM_HALL"}).
         */
        public static ExitSemantics parseJson(String json) {
            if (json == null || json.isBlank()) {
                return FALLBACK_ONLY;
            }
            Map<String, ExitRole> byKey = new HashMap<>(1536);
            Map<Integer, ExitRole> byId = new HashMap<>(64);

            Matcher mObj = ENTRY_OBJ_PAT.matcher(json);
            while (mObj.find()) {
                String normKey = normalizeStationCodeKey(mObj.group(1));
                if (!normKey.isEmpty()) {
                    byKey.put(normKey, ExitRole.parse(mObj.group(2)));
                }
            }
            Matcher mStr = ENTRY_STR_PAT.matcher(json);
            while (mStr.find()) {
                String normKey = normalizeStationCodeKey(mStr.group(1));
                if (!normKey.isEmpty()) {
                    byKey.putIfAbsent(normKey, ExitRole.parse(mStr.group(2)));
                }
            }
            Matcher mIdObj = EXIT_ID_OBJ_PAT.matcher(json);
            while (mIdObj.find()) {
                try {
                    byId.put(Integer.parseInt(mIdObj.group(1)), ExitRole.parse(mIdObj.group(2)));
                } catch (NumberFormatException ignored) {
                }
            }
            Matcher mIdStr = EXIT_ID_STR_PAT.matcher(json);
            while (mIdStr.find()) {
                try {
                    byId.putIfAbsent(Integer.parseInt(mIdStr.group(1)), ExitRole.parse(mIdStr.group(2)));
                } catch (NumberFormatException ignored) {
                }
            }
            if (byKey.isEmpty() && byId.isEmpty()) {
                return FALLBACK_ONLY;
            }
            return new ExitSemantics(byKey, byId);
        }

        private static String normalizeStationCodeKey(String raw) {
            if (raw == null) return "";
            int colon = raw.indexOf(':');
            if (colon <= 0) return "";
            String st = raw.substring(0, colon).trim();
            String code = raw.substring(colon + 1).trim().toUpperCase(Locale.ROOT);
            return st + ":" + code;
        }
    }
}
