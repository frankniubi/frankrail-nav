package ai.frankrail.nav.net;

import ai.frankrail.nav.core.HudStyle;
import ai.frankrail.nav.core.NavPreferences;
import ai.frankrail.nav.core.TravelProfile;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * User-configurable client cache expiration, disk quota, history cap, map label mode,
 * and persistent routing preferences ({@link NavPreferences} + {@link HudStyle}).
 * Persisted atomically to {@code config/frankrail_nav/client.json} with full backward compatibility
 * for legacy {@code client.json} files lacking preference keys.
 */
public record ClientCacheConfig(
        String mapLabelMode,
        int cacheExpireDays,
        int maxTileCacheMb,
        int maxHistoryEntries,
        NavPreferences navPreferences,
        TravelProfile directSubProfile,
        HudStyle hudStyle,
        boolean showRoadMiniMap,
        boolean stripMapEnabled,
        String stripMapPosition,
        int stripMapTransparency,
        String navJudgeUrl
) {
    public static final String MODE_ROADS = "ROADS";
    public static final String MODE_NONE = "NONE";

    public static final String STRIP_MAP_TOP_HORIZONTAL = "TOP_HORIZONTAL";
    public static final String STRIP_MAP_BOTTOM_RIGHT = "BOTTOM_RIGHT";
    public static final String STRIP_MAP_OFF = "OFF";

    public static final int DEFAULT_EXPIRE_DAYS = 30;
    public static final int DEFAULT_MAX_TILE_CACHE_MB = 256;
    public static final int DEFAULT_MAX_HISTORY_ENTRIES = 30;
    public static final boolean DEFAULT_SHOW_ROAD_MINIMAP = true;
    public static final boolean DEFAULT_STRIP_MAP_ENABLED = true;
    public static final String DEFAULT_STRIP_MAP_POSITION = STRIP_MAP_TOP_HORIZONTAL;
    public static final int DEFAULT_STRIP_MAP_TRANSPARENCY = 15;
    public static final String DEFAULT_NAV_JUDGE_URL = "https://mtrmap.mcbar.cc/nav-judge";

    public static final int[] EXPIRE_DAY_PRESETS = {7, 14, 30, 90, 0};
    public static final int[] MAX_CACHE_MB_PRESETS = {64, 128, 256, 512, 0};

    public ClientCacheConfig {
        mapLabelMode = normalizeMapLabelMode(mapLabelMode);
        cacheExpireDays = Math.max(0, cacheExpireDays);
        maxTileCacheMb = Math.max(0, maxTileCacheMb);
        maxHistoryEntries = Math.max(5, Math.min(200, maxHistoryEntries));
        navPreferences = navPreferences == null ? NavPreferences.defaults() : navPreferences;
        directSubProfile = directSubProfile == TravelProfile.WALK_ONLY
                ? TravelProfile.WALK_ONLY : TravelProfile.DRIVE_ONLY;
        hudStyle = hudStyle == null ? HudStyle.STANDARD : hudStyle;
        stripMapPosition = normalizeStripMapPosition(stripMapPosition);
        stripMapTransparency = Math.max(0, Math.min(80, Math.round(stripMapTransparency / 5f) * 5));
        navJudgeUrl = navJudgeUrl == null ? DEFAULT_NAV_JUDGE_URL : navJudgeUrl.trim();
    }

    public ClientCacheConfig(
            String mapLabelMode,
            int cacheExpireDays,
            int maxTileCacheMb,
            int maxHistoryEntries,
            NavPreferences navPreferences,
            TravelProfile directSubProfile,
            HudStyle hudStyle,
            boolean showRoadMiniMap,
            boolean stripMapEnabled,
            String stripMapPosition,
            int stripMapTransparency
    ) {
        this(
                mapLabelMode,
                cacheExpireDays,
                maxTileCacheMb,
                maxHistoryEntries,
                navPreferences,
                directSubProfile,
                hudStyle,
                showRoadMiniMap,
                stripMapEnabled,
                stripMapPosition,
                stripMapTransparency,
                DEFAULT_NAV_JUDGE_URL
        );
    }

    public ClientCacheConfig(
            String mapLabelMode,
            int cacheExpireDays,
            int maxTileCacheMb,
            int maxHistoryEntries
    ) {
        this(
                mapLabelMode,
                cacheExpireDays,
                maxTileCacheMb,
                maxHistoryEntries,
                NavPreferences.defaults(),
                TravelProfile.DRIVE_ONLY,
                HudStyle.STANDARD,
                DEFAULT_SHOW_ROAD_MINIMAP,
                DEFAULT_STRIP_MAP_ENABLED,
                DEFAULT_STRIP_MAP_POSITION,
                DEFAULT_STRIP_MAP_TRANSPARENCY
        );
    }

    public ClientCacheConfig(
            String mapLabelMode,
            int cacheExpireDays,
            int maxTileCacheMb,
            int maxHistoryEntries,
            NavPreferences navPreferences,
            TravelProfile directSubProfile,
            HudStyle hudStyle
    ) {
        this(
                mapLabelMode,
                cacheExpireDays,
                maxTileCacheMb,
                maxHistoryEntries,
                navPreferences,
                directSubProfile,
                hudStyle,
                DEFAULT_SHOW_ROAD_MINIMAP,
                DEFAULT_STRIP_MAP_ENABLED,
                DEFAULT_STRIP_MAP_POSITION,
                DEFAULT_STRIP_MAP_TRANSPARENCY
        );
    }

    public ClientCacheConfig(
            String mapLabelMode,
            int cacheExpireDays,
            int maxTileCacheMb,
            int maxHistoryEntries,
            NavPreferences navPreferences,
            TravelProfile directSubProfile,
            HudStyle hudStyle,
            boolean showRoadMiniMap
    ) {
        this(
                mapLabelMode,
                cacheExpireDays,
                maxTileCacheMb,
                maxHistoryEntries,
                navPreferences,
                directSubProfile,
                hudStyle,
                showRoadMiniMap,
                DEFAULT_STRIP_MAP_ENABLED,
                DEFAULT_STRIP_MAP_POSITION,
                DEFAULT_STRIP_MAP_TRANSPARENCY
        );
    }

    public ClientCacheConfig(
            String mapLabelMode,
            int cacheExpireDays,
            int maxTileCacheMb,
            int maxHistoryEntries,
            NavPreferences navPreferences,
            TravelProfile directSubProfile,
            HudStyle hudStyle,
            boolean showRoadMiniMap,
            boolean stripMapEnabled,
            String stripMapPosition
    ) {
        this(
                mapLabelMode,
                cacheExpireDays,
                maxTileCacheMb,
                maxHistoryEntries,
                navPreferences,
                directSubProfile,
                hudStyle,
                showRoadMiniMap,
                stripMapEnabled,
                stripMapPosition,
                DEFAULT_STRIP_MAP_TRANSPARENCY
        );
    }

    public static ClientCacheConfig defaults() {
        return new ClientCacheConfig(
                MODE_ROADS,
                DEFAULT_EXPIRE_DAYS,
                DEFAULT_MAX_TILE_CACHE_MB,
                DEFAULT_MAX_HISTORY_ENTRIES,
                NavPreferences.defaults(),
                TravelProfile.DRIVE_ONLY,
                HudStyle.STANDARD,
                DEFAULT_SHOW_ROAD_MINIMAP,
                DEFAULT_STRIP_MAP_ENABLED,
                DEFAULT_STRIP_MAP_POSITION,
                DEFAULT_STRIP_MAP_TRANSPARENCY,
                DEFAULT_NAV_JUDGE_URL
        );
    }

    public static String normalizeMapLabelMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return MODE_ROADS;
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        if ("none".equals(lower) || "off".equals(lower) || "hide".equals(lower)
                || "false".equals(lower) || "关闭".equals(lower) || "不显示".equals(lower)) {
            return MODE_NONE;
        }
        return MODE_ROADS;
    }

    public static String normalizeStripMapPosition(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_STRIP_MAP_POSITION;
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        if ("bottom_right".equals(lower) || "bottomright".equals(lower) || "corner".equals(lower)
                || "br".equals(lower) || "右下角".equals(lower) || "右下".equals(lower)) {
            return STRIP_MAP_BOTTOM_RIGHT;
        }
        if ("off".equals(lower) || "none".equals(lower) || "hide".equals(lower) || "hidden".equals(lower)
                || "false".equals(lower) || "关闭".equals(lower) || "隐藏".equals(lower) || "不显示".equals(lower)) {
            return STRIP_MAP_OFF;
        }
        return STRIP_MAP_TOP_HORIZONTAL;
    }

    public boolean isStripMapVisible() {
        return stripMapEnabled && !STRIP_MAP_OFF.equals(stripMapPosition);
    }

    public ClientCacheConfig withMapLabelMode(String mode) {
        return new ClientCacheConfig(normalizeMapLabelMode(mode), cacheExpireDays, maxTileCacheMb, maxHistoryEntries,
                navPreferences, directSubProfile, hudStyle, showRoadMiniMap, stripMapEnabled, stripMapPosition, stripMapTransparency, navJudgeUrl);
    }

    public ClientCacheConfig withCacheExpireDays(int days) {
        return new ClientCacheConfig(mapLabelMode, Math.max(0, days), maxTileCacheMb, maxHistoryEntries,
                navPreferences, directSubProfile, hudStyle, showRoadMiniMap, stripMapEnabled, stripMapPosition, stripMapTransparency, navJudgeUrl);
    }

    public ClientCacheConfig withMaxTileCacheMb(int mb) {
        return new ClientCacheConfig(mapLabelMode, cacheExpireDays, Math.max(0, mb), maxHistoryEntries,
                navPreferences, directSubProfile, hudStyle, showRoadMiniMap, stripMapEnabled, stripMapPosition, stripMapTransparency, navJudgeUrl);
    }

    public ClientCacheConfig withMaxHistoryEntries(int entries) {
        return new ClientCacheConfig(mapLabelMode, cacheExpireDays, maxTileCacheMb, entries,
                navPreferences, directSubProfile, hudStyle, showRoadMiniMap, stripMapEnabled, stripMapPosition, stripMapTransparency, navJudgeUrl);
    }

    public ClientCacheConfig withNavPreferences(NavPreferences prefs) {
        return new ClientCacheConfig(mapLabelMode, cacheExpireDays, maxTileCacheMb, maxHistoryEntries,
                prefs, directSubProfile, hudStyle, showRoadMiniMap, stripMapEnabled, stripMapPosition, stripMapTransparency, navJudgeUrl);
    }

    public ClientCacheConfig withDirectSubProfile(TravelProfile directSub) {
        return new ClientCacheConfig(mapLabelMode, cacheExpireDays, maxTileCacheMb, maxHistoryEntries,
                navPreferences, directSub, hudStyle, showRoadMiniMap, stripMapEnabled, stripMapPosition, stripMapTransparency, navJudgeUrl);
    }

    public ClientCacheConfig withHudStyle(HudStyle style) {
        return new ClientCacheConfig(mapLabelMode, cacheExpireDays, maxTileCacheMb, maxHistoryEntries,
                navPreferences, directSubProfile, style, showRoadMiniMap, stripMapEnabled, stripMapPosition, stripMapTransparency, navJudgeUrl);
    }

    public ClientCacheConfig withShowRoadMiniMap(boolean show) {
        return new ClientCacheConfig(mapLabelMode, cacheExpireDays, maxTileCacheMb, maxHistoryEntries,
                navPreferences, directSubProfile, hudStyle, show, stripMapEnabled, stripMapPosition, stripMapTransparency, navJudgeUrl);
    }

    public ClientCacheConfig withStripMapEnabled(boolean enabled) {
        return new ClientCacheConfig(mapLabelMode, cacheExpireDays, maxTileCacheMb, maxHistoryEntries,
                navPreferences, directSubProfile, hudStyle, showRoadMiniMap, enabled, stripMapPosition, stripMapTransparency, navJudgeUrl);
    }

    public ClientCacheConfig withStripMapPosition(String position) {
        return new ClientCacheConfig(mapLabelMode, cacheExpireDays, maxTileCacheMb, maxHistoryEntries,
                navPreferences, directSubProfile, hudStyle, showRoadMiniMap, stripMapEnabled, normalizeStripMapPosition(position), stripMapTransparency, navJudgeUrl);
    }

    public ClientCacheConfig withStripMapTransparency(int transparency) {
        return new ClientCacheConfig(mapLabelMode, cacheExpireDays, maxTileCacheMb, maxHistoryEntries,
                navPreferences, directSubProfile, hudStyle, showRoadMiniMap, stripMapEnabled, stripMapPosition, transparency, navJudgeUrl);
    }

    public ClientCacheConfig withStripMap(String position, int transparency) {
        String norm = normalizeStripMapPosition(position);
        boolean enabled = !STRIP_MAP_OFF.equals(norm);
        return new ClientCacheConfig(mapLabelMode, cacheExpireDays, maxTileCacheMb, maxHistoryEntries,
                navPreferences, directSubProfile, hudStyle, showRoadMiniMap, enabled, norm, transparency, navJudgeUrl);
    }

    public ClientCacheConfig withNavJudgeUrl(String url) {
        return new ClientCacheConfig(mapLabelMode, cacheExpireDays, maxTileCacheMb, maxHistoryEntries,
                navPreferences, directSubProfile, hudStyle, showRoadMiniMap, stripMapEnabled, stripMapPosition, stripMapTransparency,
                url == null ? "" : url.trim());
    }

    /** Immutable fluent setter matching the strip-map config contract. */
    public ClientCacheConfig setStripMapEnabled(boolean enabled) {
        return withStripMapEnabled(enabled);
    }

    /** Immutable fluent setter matching the strip-map config contract. */
    public ClientCacheConfig setStripMapPosition(String position) {
        return withStripMapPosition(position);
    }

    public ClientCacheConfig cycleStripMapPosition() {
        String next = switch (stripMapPosition) {
            case STRIP_MAP_TOP_HORIZONTAL -> STRIP_MAP_BOTTOM_RIGHT;
            case STRIP_MAP_BOTTOM_RIGHT -> STRIP_MAP_OFF;
            default -> STRIP_MAP_TOP_HORIZONTAL;
        };
        boolean enabled = !STRIP_MAP_OFF.equals(next);
        return new ClientCacheConfig(mapLabelMode, cacheExpireDays, maxTileCacheMb, maxHistoryEntries,
                navPreferences, directSubProfile, hudStyle, showRoadMiniMap, enabled, next, stripMapTransparency, navJudgeUrl);
    }

    public ClientCacheConfig withPreferences(NavPreferences prefs, TravelProfile directSub, HudStyle style) {
        return new ClientCacheConfig(mapLabelMode, cacheExpireDays, maxTileCacheMb, maxHistoryEntries,
                prefs, directSub, style, showRoadMiniMap, stripMapEnabled, stripMapPosition, stripMapTransparency, navJudgeUrl);
    }

    public ClientCacheConfig cycleExpireDays() {
        return withCacheExpireDays(nextPreset(EXPIRE_DAY_PRESETS, cacheExpireDays));
    }

    public ClientCacheConfig cycleMaxTileCacheMb() {
        return withMaxTileCacheMb(nextPreset(MAX_CACHE_MB_PRESETS, maxTileCacheMb));
    }

    private static int nextPreset(int[] presets, int current) {
        for (int i = 0; i < presets.length; i++) {
            if (presets[i] == current) {
                return presets[(i + 1) % presets.length];
            }
        }
        return presets[0];
    }

    /**
     * Checks whether an existing {@code client.json} already contains saved navigation preferences.
     * Used on client startup to migrate legacy {@code frankrail_nav_favorites.json} preferences once.
     */
    public static boolean hasStoredPreferences(Path configFile) {
        if (configFile == null || !Files.isRegularFile(configFile)) {
            return false;
        }
        try {
            String raw = Files.readString(configFile, StandardCharsets.UTF_8);
            JsonObject obj = NavNetworking.parseJsonObject(raw);
            return (obj.has("navPreferences") && obj.get("navPreferences").isJsonObject())
                    || obj.has("travelProfile")
                    || obj.has("profile");
        } catch (Exception ignored) {
            return false;
        }
    }

    public static ClientCacheConfig load(Path configFile) {
        if (configFile == null || !Files.isRegularFile(configFile)) {
            ClientCacheConfig def = defaults();
            if (configFile != null) {
                try {
                    def.save(configFile);
                } catch (IOException ignored) {
                }
            }
            return def;
        }
        try {
            String raw = Files.readString(configFile, StandardCharsets.UTF_8);
            JsonObject obj = NavNetworking.parseJsonObject(raw);
            String mode = obj.has("mapLabelMode") && obj.get("mapLabelMode").isJsonPrimitive()
                    ? obj.get("mapLabelMode").getAsString() : MODE_ROADS;
            int expireDays = obj.has("cacheExpireDays") && obj.get("cacheExpireDays").isJsonPrimitive()
                    ? obj.get("cacheExpireDays").getAsInt() : DEFAULT_EXPIRE_DAYS;
            int maxMb = obj.has("maxTileCacheMb") && obj.get("maxTileCacheMb").isJsonPrimitive()
                    ? obj.get("maxTileCacheMb").getAsInt() : DEFAULT_MAX_TILE_CACHE_MB;
            int maxHist = obj.has("maxHistoryEntries") && obj.get("maxHistoryEntries").isJsonPrimitive()
                    ? obj.get("maxHistoryEntries").getAsInt() : DEFAULT_MAX_HISTORY_ENTRIES;

            NavPreferences prefs = NavPreferences.defaults();
            if (obj.has("navPreferences") && obj.get("navPreferences").isJsonObject()) {
                prefs = NavStateCodec.decodePreferences(obj.getAsJsonObject("navPreferences"));
            } else if (obj.has("travelProfile") || obj.has("profile") || obj.has("avoidHsr") || obj.has("avoidMetro")) {
                prefs = NavStateCodec.decodePreferences(obj);
            }

            TravelProfile directSub = parseEnum(TravelProfile.class,
                    obj.has("directSubProfile") && obj.get("directSubProfile").isJsonPrimitive()
                            ? obj.get("directSubProfile").getAsString() : "",
                    prefs.profile() == TravelProfile.WALK_ONLY ? TravelProfile.WALK_ONLY : TravelProfile.DRIVE_ONLY);
            if (directSub != TravelProfile.WALK_ONLY) {
                directSub = TravelProfile.DRIVE_ONLY;
            }

            HudStyle style = parseEnum(HudStyle.class,
                    obj.has("hudStyle") && obj.get("hudStyle").isJsonPrimitive()
                            ? obj.get("hudStyle").getAsString() : "",
                    HudStyle.STANDARD);

            boolean showMiniMap = !obj.has("showRoadMiniMap") || !obj.get("showRoadMiniMap").isJsonPrimitive()
                    || obj.get("showRoadMiniMap").getAsBoolean();

            boolean stripEnabled = !obj.has("stripMapEnabled") || !obj.get("stripMapEnabled").isJsonPrimitive()
                    || obj.get("stripMapEnabled").getAsBoolean();

            String stripPos = obj.has("stripMapPosition") && obj.get("stripMapPosition").isJsonPrimitive()
                    ? obj.get("stripMapPosition").getAsString() : DEFAULT_STRIP_MAP_POSITION;

            int stripTransparency = DEFAULT_STRIP_MAP_TRANSPARENCY;
            if (obj.has("stripMapTransparency") && obj.get("stripMapTransparency").isJsonPrimitive()
                    && obj.get("stripMapTransparency").getAsJsonPrimitive().isNumber()) {
                try {
                    stripTransparency = (int) Math.round(obj.get("stripMapTransparency").getAsDouble());
                } catch (Exception ignored) {
                    stripTransparency = DEFAULT_STRIP_MAP_TRANSPARENCY;
                }
            }

            String judgeUrl = obj.has("navJudgeUrl") && obj.get("navJudgeUrl").isJsonPrimitive()
                    ? obj.get("navJudgeUrl").getAsString() : DEFAULT_NAV_JUDGE_URL;

            return new ClientCacheConfig(mode, expireDays, maxMb, maxHist, prefs, directSub, style,
                    showMiniMap, stripEnabled, stripPos, stripTransparency, judgeUrl);
        } catch (Exception ignored) {
            return defaults();
        }
    }

    public void save(Path configFile) throws IOException {
        if (configFile == null) {
            return;
        }
        JsonObject obj = new JsonObject();
        obj.addProperty("mapLabelMode", mapLabelMode);
        obj.addProperty("cacheExpireDays", cacheExpireDays);
        obj.addProperty("maxTileCacheMb", maxTileCacheMb);
        obj.addProperty("maxHistoryEntries", maxHistoryEntries);
        obj.add("navPreferences", NavStateCodec.encodePreferences(navPreferences));
        obj.addProperty("directSubProfile", directSubProfile.name());
        obj.addProperty("hudStyle", hudStyle.name());
        obj.addProperty("showRoadMiniMap", showRoadMiniMap);
        obj.addProperty("stripMapEnabled", stripMapEnabled);
        obj.addProperty("stripMapPosition", stripMapPosition);
        obj.addProperty("stripMapTransparency", stripMapTransparency);
        obj.addProperty("navJudgeUrl", navJudgeUrl);
        DiskCachePruner.atomicWrite(configFile, NavNetworking.GSON.toJson(obj).getBytes(StandardCharsets.UTF_8));
    }

    private static <E extends Enum<E>> E parseEnum(Class<E> cls, String raw, E fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Enum.valueOf(cls, raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return fallback;
        }
    }
}
