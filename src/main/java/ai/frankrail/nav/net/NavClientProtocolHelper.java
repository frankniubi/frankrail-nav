package ai.frankrail.nav.net;

import ai.frankrail.nav.core.HudStyle;
import ai.frankrail.nav.core.NavPreferences;
import ai.frankrail.nav.core.TravelProfile;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.List;
import java.util.Locale;

/**
 * Pure-Java client C2S command builders and preference reconciliation rules shared between
 * {@code ClientNavState} / {@code FrankRailNavClientMod} and headless JUnit tests.
 *
 * <p>Strictly matches the live {@code PlayerNavManager.handleClientCommand} wire schema:
 * <ul>
 *   <li>{@code op="hello"} with {@code client_hud}, {@code graph_hash}, {@code style}, {@code prefs}</li>
 *   <li>{@code op="update_prefs"} with {@code client_hud}, {@code style}, {@code prefs}</li>
 *   <li>{@code op="start"} with {@code client_hud}, {@code dest_x/y/z}, {@code dest_label}, {@code route_index}, {@code style}, {@code prefs}, optional {@code start_x/y/z} &amp; {@code via}</li>
 * </ul>
 */
public final class NavClientProtocolHelper {

    public record ViaCoord(double x, double y, double z, String label) {
        public ViaCoord {
            label = label == null ? "" : label;
        }
    }

    public record ChatPrefUpdate(
            NavPreferences preferences,
            TravelProfile directSubProfile,
            HudStyle hudStyle,
            boolean changed
    ) {}

    private NavClientProtocolHelper() {
    }

    public static JsonObject buildHelloCommand(String loadedGraphHash, HudStyle style, NavPreferences prefs) {
        NavPreferences safePrefs = prefs == null ? NavPreferences.defaults() : prefs;
        HudStyle safeStyle = style == null ? HudStyle.STANDARD : style;
        JsonObject cmd = new JsonObject();
        cmd.addProperty("op", "hello");
        cmd.addProperty("client_hud", true);
        cmd.addProperty("graph_hash", loadedGraphHash == null ? "" : loadedGraphHash);
        cmd.addProperty("style", safeStyle.name());
        cmd.add("prefs", NavStateCodec.encodePreferences(safePrefs));
        return cmd;
    }

    public static JsonObject buildUpdatePrefsCommand(HudStyle style, NavPreferences prefs) {
        NavPreferences safePrefs = prefs == null ? NavPreferences.defaults() : prefs;
        HudStyle safeStyle = style == null ? HudStyle.STANDARD : style;
        JsonObject cmd = new JsonObject();
        cmd.addProperty("op", "update_prefs");
        cmd.addProperty("client_hud", true);
        cmd.addProperty("style", safeStyle.name());
        cmd.add("prefs", NavStateCodec.encodePreferences(safePrefs));
        return cmd;
    }

    /**
     * Builds the ordered C2S commands for starting navigation (including from VoxelMap M-map
     * {@code "navigate_to"} and {@code "add_via"} actions):
     * <ol>
     *   <li>{@code update_prefs} carrying the player's current local {@link NavPreferences} and {@link HudStyle}</li>
     *   <li>{@code start} carrying destination, optional origin/via points, and the same embedded {@code prefs}</li>
     * </ol>
     */
    public static List<JsonObject> buildStartCommands(
            double destX,
            double destY,
            double destZ,
            String destLabel,
            int routeIndex,
            HudStyle style,
            NavPreferences prefs,
            double[] customStartXyz,
            List<ViaCoord> viaPoints
    ) {
        NavPreferences safePrefs = prefs == null ? NavPreferences.defaults() : prefs;
        HudStyle safeStyle = style == null ? HudStyle.STANDARD : style;
        String safeLabel = (destLabel == null || destLabel.isBlank())
                ? String.format(Locale.ROOT, "(%.0f, %.0f)", destX, destZ)
                : destLabel.trim();

        JsonObject prefsCmd = buildUpdatePrefsCommand(safeStyle, safePrefs);

        JsonObject startCmd = new JsonObject();
        startCmd.addProperty("op", "start");
        startCmd.addProperty("client_hud", true);
        startCmd.addProperty("dest_x", destX);
        startCmd.addProperty("dest_y", destY);
        startCmd.addProperty("dest_z", destZ);
        startCmd.addProperty("dest_label", safeLabel);
        startCmd.addProperty("route_index", Math.max(0, routeIndex));
        startCmd.addProperty("style", safeStyle.name());
        startCmd.add("prefs", NavStateCodec.encodePreferences(safePrefs));

        if (customStartXyz != null && customStartXyz.length >= 3) {
            startCmd.addProperty("start_x", customStartXyz[0]);
            startCmd.addProperty("start_y", customStartXyz[1]);
            startCmd.addProperty("start_z", customStartXyz[2]);
        }
        if (viaPoints != null && !viaPoints.isEmpty()) {
            JsonArray viaArr = new JsonArray();
            for (ViaCoord v : viaPoints) {
                if (v == null) continue;
                JsonObject vo = new JsonObject();
                vo.addProperty("x", v.x());
                vo.addProperty("y", v.y());
                vo.addProperty("z", v.z());
                vo.addProperty("label", v.label());
                viaArr.add(vo);
            }
            if (!viaArr.isEmpty()) {
                startCmd.add("via", viaArr);
            }
        }
        return List.of(prefsCmd, startCmd);
    }

    /**
     * Decides whether an incoming {@code S2C_NAV_STATE} {@code prefs} object should update
     * the client's local preferences.
     *
     * <p>Prevents stale server default preferences (before join handshake completes, while
     * awaiting a client-initiated {@code start} response, or on inactive/stop packets) from
     * silently overwriting the user's saved local preferences.
     */
    public static boolean shouldAcceptServerPrefs(
            NavPreferences localPrefs,
            NavPreferences serverPrefs,
            boolean serverActive,
            boolean prefsSyncedToServer,
            boolean awaitingClientStartResponse
    ) {
        return shouldAcceptServerPrefs(localPrefs, serverPrefs, serverActive,
                prefsSyncedToServer, awaitingClientStartResponse, false);
    }

    /**
     * P1.3 overload: never overwrites local {@link TravelProfile#WALK_PLUS_TRANSIT} with an older
     * server echo lacking {@code profile_ex}.
     */
    public static boolean shouldAcceptServerPrefs(
            NavPreferences localPrefs,
            NavPreferences serverPrefs,
            boolean serverActive,
            boolean prefsSyncedToServer,
            boolean awaitingClientStartResponse,
            boolean serverHasProfileEx
    ) {
        if (serverPrefs == null) {
            return false;
        }
        NavPreferences local = localPrefs == null ? NavPreferences.defaults() : localPrefs;
        if (serverPrefs.equals(local)) {
            return false;
        }
        // P1.3: Never let an old server (lacking profile_ex) downgrade local WALK_PLUS_TRANSIT!
        if (local.profile() == TravelProfile.WALK_PLUS_TRANSIT
                && serverPrefs.profile() != TravelProfile.WALK_PLUS_TRANSIT
                && !serverHasProfileEx) {
            return false;
        }
        if (!prefsSyncedToServer || awaitingClientStartResponse || !serverActive) {
            return false;
        }
        // Never allow a fresh/reset server default state to silently erase customized local prefs.
        // Intentional "/nav mode transit" commands are already mirrored locally via applyChatCommandToPreferences.
        if (serverPrefs.equals(NavPreferences.defaults()) && !local.equals(NavPreferences.defaults())) {
            return false;
        }
        return true;
    }

    /**
     * Mirrors player-issued {@code /nav mode ...}, {@code /nav avoid ...}, and {@code /nav style ...}
     * chat commands onto local client preferences so client GUI and M-map {@code "Navigate to..."}
     * never overwrite a chat-configured preference with stale state.
     */
    public static ChatPrefUpdate applyChatCommandToPreferences(
            String rawCommand,
            NavPreferences currentPrefs,
            TravelProfile currentDirectSub,
            HudStyle currentStyle
    ) {
        NavPreferences prefs = currentPrefs == null ? NavPreferences.defaults() : currentPrefs;
        TravelProfile directSub = currentDirectSub == TravelProfile.WALK_ONLY
                ? TravelProfile.WALK_ONLY : TravelProfile.DRIVE_ONLY;
        HudStyle style = currentStyle == null ? HudStyle.STANDARD : currentStyle;

        if (rawCommand == null || rawCommand.isBlank()) {
            return new ChatPrefUpdate(prefs, directSub, style, false);
        }
        String trimmed = rawCommand.trim();
        if (trimmed.startsWith("/")) {
            trimmed = trimmed.substring(1).trim();
        }
        String[] parts = trimmed.split("\\s+");
        if (parts.length < 3 || !"nav".equalsIgnoreCase(parts[0])) {
            return new ChatPrefUpdate(prefs, directSub, style, false);
        }
        String sub = parts[1].toLowerCase(Locale.ROOT);
        String arg = parts[2].toLowerCase(Locale.ROOT);

        return switch (sub) {
            case "mode" -> switch (arg) {
                case "drive" -> new ChatPrefUpdate(prefs.withProfile(TravelProfile.DRIVE_ONLY), TravelProfile.DRIVE_ONLY, style, true);
                case "walk" -> new ChatPrefUpdate(prefs.withProfile(TravelProfile.WALK_ONLY), TravelProfile.WALK_ONLY, style, true);
                case "transit" -> new ChatPrefUpdate(prefs.withProfile(TravelProfile.DRIVE_PLUS_TRANSIT), directSub, style, true);
                case "walk_transit", "least_walk", "walk_plus_transit" ->
                        new ChatPrefUpdate(prefs.withProfile(TravelProfile.WALK_PLUS_TRANSIT), directSub, style, true);
                default -> new ChatPrefUpdate(prefs, directSub, style, false);
            };
            case "avoid" -> switch (arg) {
                case "hsr" -> new ChatPrefUpdate(prefs.withAvoidHsr(!prefs.avoidHsr()), directSub, style, true);
                case "air", "airplane" -> new ChatPrefUpdate(prefs.withAvoidAirplane(!prefs.avoidAirplane()), directSub, style, true);
                case "metro" -> new ChatPrefUpdate(prefs.withAvoidMetro(!prefs.avoidMetro()), directSub, style, true);
                case "tram", "light_rail" -> new ChatPrefUpdate(prefs.withAvoidLightRail(!prefs.avoidLightRail()), directSub, style, true);
                case "bus" -> new ChatPrefUpdate(prefs.withAvoidBus(!prefs.avoidBus()), directSub, style, true);
                case "boat", "ferry" -> new ChatPrefUpdate(prefs.withAvoidBoat(!prefs.avoidBoat()), directSub, style, true);
                case "cable_car", "cable" -> new ChatPrefUpdate(prefs.withAvoidCableCar(!prefs.avoidCableCar()), directSub, style, true);
                case "transfers", "fewer_transfers" -> new ChatPrefUpdate(prefs.withFewerTransfers(!prefs.fewerTransfers()), directSub, style, true);
                default -> new ChatPrefUpdate(prefs, directSub, style, false);
            };
            case "style" -> switch (arg) {
                case "standard" -> new ChatPrefUpdate(prefs, directSub, HudStyle.STANDARD, true);
                case "minimal" -> new ChatPrefUpdate(prefs, directSub, HudStyle.MINIMAL, true);
                case "full" -> new ChatPrefUpdate(prefs, directSub, HudStyle.FULL, true);
                default -> new ChatPrefUpdate(prefs, directSub, style, false);
            };
            default -> new ChatPrefUpdate(prefs, directSub, style, false);
        };
    }

    /**
     * Returns {@code true} when a chat command invokes server-side routing ({@code /nav <x> <z>},
     * {@code /nav <x> <y> <z>}, or {@code /nav <destination>}), allowing the client to ensure
     * saved local preferences are pushed to the server first.
     */
    public static boolean isNavRoutingCommand(String rawCommand) {
        if (rawCommand == null || rawCommand.isBlank()) {
            return false;
        }
        String trimmed = rawCommand.trim();
        if (trimmed.startsWith("/")) {
            trimmed = trimmed.substring(1).trim();
        }
        String[] parts = trimmed.split("\\s+");
        if (parts.length < 2 || !"nav".equalsIgnoreCase(parts[0])) {
            return false;
        }
        String sub = parts[1].toLowerCase(Locale.ROOT);
        return switch (sub) {
            case "pause", "resume", "switch", "stop", "item", "avoid", "mode", "style", "labels", "cache", "reload" -> false;
            default -> true;
        };
    }
}
