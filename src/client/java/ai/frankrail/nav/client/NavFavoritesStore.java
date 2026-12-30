package ai.frankrail.nav.client;

import ai.frankrail.nav.core.HudStyle;
import ai.frankrail.nav.core.TravelProfile;
import ai.frankrail.nav.net.NavNetworking;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Persists player favorite destinations, recent history, display style, and routing preferences
 * to {@code config/frankrail_nav_favorites.json} with atomic file writes.
 */
public final class NavFavoritesStore {

    private static final Logger LOGGER = LoggerFactory.getLogger("frankrail_nav/favorites");
    private static final int MAX_FAVORITES = 64;
    private static final int DEFAULT_MAX_RECENT = 30;

    public record SavedPlace(
            String id,
            String titleZh,
            String subtitleZh,
            double x,
            double y,
            double z,
            long stationId,
            String exitCode,
            long savedAtMs
    ) {
        public SavedPlace {
            id = id == null ? "" : id;
            titleZh = titleZh == null ? "" : titleZh;
            subtitleZh = subtitleZh == null ? "" : subtitleZh;
            exitCode = exitCode == null ? "" : exitCode;
        }
    }

    public static final class StoredPrefs {
        public TravelProfile profile = TravelProfile.DRIVE_PLUS_TRANSIT;
        public TravelProfile directSubProfile = TravelProfile.DRIVE_ONLY;
        public boolean avoidHsr = false;
        public boolean avoidAirplane = false;
        public boolean avoidMetro = false;
        public boolean avoidLightRail = false;
        public boolean avoidBus = false;
        public boolean avoidBoat = false;
        public boolean avoidCableCar = false;
        public boolean fewerTransfers = false;
        public boolean allowOffroadWheels = false;
        public HudStyle hudStyle = HudStyle.STANDARD;

        public StoredPrefs copy() {
            StoredPrefs c = new StoredPrefs();
            c.profile = this.profile;
            c.directSubProfile = this.directSubProfile;
            c.avoidHsr = this.avoidHsr;
            c.avoidAirplane = this.avoidAirplane;
            c.avoidMetro = this.avoidMetro;
            c.avoidLightRail = this.avoidLightRail;
            c.avoidBus = this.avoidBus;
            c.avoidBoat = this.avoidBoat;
            c.avoidCableCar = this.avoidCableCar;
            c.fewerTransfers = this.fewerTransfers;
            c.allowOffroadWheels = this.allowOffroadWheels;
            c.hudStyle = this.hudStyle;
            return c;
        }
    }

    private final Path filePath;
    private final ExecutorService saveExecutor;
    private final List<SavedPlace> favorites = new ArrayList<>();
    private final List<SavedPlace> recent = new ArrayList<>();
    private StoredPrefs prefs = new StoredPrefs();
    private int maxRecentEntries = DEFAULT_MAX_RECENT;

    public NavFavoritesStore() {
        this.filePath = FabricLoader.getInstance().getConfigDir().resolve("frankrail_nav_favorites.json");
        this.saveExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "frankrail-nav-prefs");
            t.setDaemon(true);
            return t;
        });
    }

    public synchronized void load() {
        favorites.clear();
        recent.clear();
        prefs = new StoredPrefs();
        if (!Files.isRegularFile(filePath)) {
            return;
        }
        try {
            String raw = Files.readString(filePath, StandardCharsets.UTF_8);
            JsonObject root = NavNetworking.parseJsonObject(raw);
            if (root.has("favorites") && root.get("favorites").isJsonArray()) {
                readPlaces(root.getAsJsonArray("favorites"), favorites, MAX_FAVORITES);
            }
            if (root.has("recent") && root.get("recent").isJsonArray()) {
                readPlaces(root.getAsJsonArray("recent"), recent, maxRecentEntries);
            }
            if (root.has("prefs") && root.get("prefs").isJsonObject()) {
                JsonObject po = root.getAsJsonObject("prefs");
                prefs.profile = parseEnum(TravelProfile.class, str(po, "profile"), TravelProfile.DRIVE_PLUS_TRANSIT);
                prefs.directSubProfile = parseEnum(TravelProfile.class, str(po, "directSubProfile"), TravelProfile.DRIVE_ONLY);
                if (prefs.directSubProfile != TravelProfile.WALK_ONLY) {
                    prefs.directSubProfile = TravelProfile.DRIVE_ONLY;
                }
                prefs.avoidHsr = bool(po, "avoidHsr", false);
                prefs.avoidAirplane = bool(po, "avoidAirplane", false);
                prefs.avoidMetro = bool(po, "avoidMetro", false);
                prefs.avoidLightRail = bool(po, "avoidLightRail", false);
                prefs.avoidBus = bool(po, "avoidBus", false);
                prefs.avoidBoat = bool(po, "avoidBoat", false);
                prefs.avoidCableCar = bool(po, "avoidCableCar", false);
                prefs.fewerTransfers = bool(po, "fewerTransfers", false);
                prefs.allowOffroadWheels = bool(po, "allowOffroadWheels", false);
                prefs.hudStyle = parseEnum(HudStyle.class, str(po, "hudStyle"), HudStyle.STANDARD);
            }
        } catch (Exception e) {
            LOGGER.warn("Failed reading favorites file {}, starting with defaults", filePath, e);
        }
    }

    public synchronized List<SavedPlace> getFavorites() {
        return Collections.unmodifiableList(new ArrayList<>(favorites));
    }

    public synchronized List<SavedPlace> getRecent() {
        return Collections.unmodifiableList(new ArrayList<>(recent));
    }

    public synchronized StoredPrefs getPrefs() {
        return prefs.copy();
    }

    public synchronized void updatePrefs(StoredPrefs updated) {
        if (updated == null) return;
        this.prefs = updated.copy();
        saveAsync();
    }

    public synchronized HudStyle getHudStyle() {
        return prefs.hudStyle;
    }

    public synchronized void setHudStyle(HudStyle style) {
        if (style == null) return;
        prefs.hudStyle = style;
        saveAsync();
    }

    public synchronized boolean isFavorite(String id, double x, double z) {
        for (SavedPlace p : favorites) {
            if ((!id.isEmpty() && id.equals(p.id())) || Math.hypot(p.x() - x, p.z() - z) < 4.0) {
                return true;
            }
        }
        return false;
    }

    public synchronized boolean toggleFavorite(SavedPlace place) {
        if (place == null) return false;
        for (int i = 0; i < favorites.size(); i++) {
            SavedPlace existing = favorites.get(i);
            if ((!place.id().isEmpty() && place.id().equals(existing.id()))
                    || Math.hypot(existing.x() - place.x(), existing.z() - place.z()) < 4.0) {
                favorites.remove(i);
                saveAsync();
                return false;
            }
        }
        favorites.add(0, new SavedPlace(
                place.id(), place.titleZh(), place.subtitleZh(),
                place.x(), place.y(), place.z(),
                place.stationId(), place.exitCode(), System.currentTimeMillis()
        ));
        while (favorites.size() > MAX_FAVORITES) {
            favorites.remove(favorites.size() - 1);
        }
        saveAsync();
        return true;
    }

    public synchronized void setMaxRecentEntries(int limit) {
        this.maxRecentEntries = Math.max(5, Math.min(200, limit));
        boolean trimmed = false;
        while (recent.size() > maxRecentEntries) {
            recent.remove(recent.size() - 1);
            trimmed = true;
        }
        if (trimmed) {
            saveAsync();
        }
    }

    public synchronized void recordRecent(SavedPlace place) {
        if (place == null || place.titleZh().isBlank()) return;
        recent.removeIf(existing ->
                (!place.id().isEmpty() && place.id().equals(existing.id()))
                        || Math.hypot(existing.x() - place.x(), existing.z() - place.z()) < 12.0);
        recent.add(0, new SavedPlace(
                place.id(), place.titleZh(), place.subtitleZh(),
                place.x(), place.y(), place.z(),
                place.stationId(), place.exitCode(), System.currentTimeMillis()
        ));
        while (recent.size() > maxRecentEntries) {
            recent.remove(recent.size() - 1);
        }
        saveAsync();
    }

    public void saveAsync() {
        final String serialized;
        synchronized (this) {
            JsonObject root = new JsonObject();
            root.add("favorites", writePlaces(favorites));
            root.add("recent", writePlaces(recent));
            JsonObject po = new JsonObject();
            po.addProperty("profile", prefs.profile.name());
            po.addProperty("directSubProfile", prefs.directSubProfile.name());
            po.addProperty("avoidHsr", prefs.avoidHsr);
            po.addProperty("avoidAirplane", prefs.avoidAirplane);
            po.addProperty("avoidMetro", prefs.avoidMetro);
            po.addProperty("avoidLightRail", prefs.avoidLightRail);
            po.addProperty("avoidBus", prefs.avoidBus);
            po.addProperty("avoidBoat", prefs.avoidBoat);
            po.addProperty("avoidCableCar", prefs.avoidCableCar);
            po.addProperty("fewerTransfers", prefs.fewerTransfers);
            po.addProperty("allowOffroadWheels", prefs.allowOffroadWheels);
            po.addProperty("hudStyle", prefs.hudStyle.name());
            root.add("prefs", po);
            serialized = NavNetworking.GSON.toJson(root);
        }
        saveExecutor.execute(() -> {
            try {
                ClientUnifiedSyncManager.atomicWrite(filePath, serialized.getBytes(StandardCharsets.UTF_8));
            } catch (Exception e) {
                LOGGER.warn("Failed saving favorites file {}", filePath, e);
            }
        });
    }

    private static void readPlaces(JsonArray arr, List<SavedPlace> target, int limit) {
        for (JsonElement elem : arr) {
            if (target.size() >= limit) break;
            if (!elem.isJsonObject()) continue;
            JsonObject o = elem.getAsJsonObject();
            String title = str(o, "titleZh");
            if (title.isBlank()) continue;
            target.add(new SavedPlace(
                    str(o, "id"),
                    title,
                    str(o, "subtitleZh"),
                    dbl(o, "x", 0.0),
                    dbl(o, "y", 64.0),
                    dbl(o, "z", 0.0),
                    lng(o, "stationId", 0L),
                    str(o, "exitCode"),
                    lng(o, "savedAtMs", 0L)
            ));
        }
    }

    private static JsonArray writePlaces(List<SavedPlace> list) {
        JsonArray arr = new JsonArray();
        for (SavedPlace p : list) {
            JsonObject o = new JsonObject();
            o.addProperty("id", p.id());
            o.addProperty("titleZh", p.titleZh());
            o.addProperty("subtitleZh", p.subtitleZh());
            o.addProperty("x", p.x());
            o.addProperty("y", p.y());
            o.addProperty("z", p.z());
            o.addProperty("stationId", p.stationId());
            o.addProperty("exitCode", p.exitCode());
            o.addProperty("savedAtMs", p.savedAtMs());
            arr.add(o);
        }
        return arr;
    }

    private static String str(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
    }

    private static boolean bool(JsonObject o, String k, boolean def) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsBoolean() : def;
    }

    private static double dbl(JsonObject o, String k, double def) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsDouble() : def;
    }

    private static long lng(JsonObject o, String k, long def) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsLong() : def;
    }

    private static <E extends Enum<E>> E parseEnum(Class<E> cls, String val, E def) {
        if (val == null || val.isBlank()) return def;
        try {
            return Enum.valueOf(cls, val);
        } catch (IllegalArgumentException ignored) {
            return def;
        }
    }
}
