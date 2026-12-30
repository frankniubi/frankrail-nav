package ai.frankrail.nav.client;

import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import org.lwjgl.glfw.GLFW;

/**
 * Zero-conflict default keybindings for FrankRail Navigation.
 * Verified clear against Vanilla, VoxelMap (M/U/N/H/V/B), MTR (Z/G), JCM (R/[/]),
 * Automobility (WASD/Space/Shift), Edifice, and VulkanMod.
 */
public final class NavKeybinds {

    public static final String CATEGORY = "category.frankrail_nav";

    private static KeyBinding openMenuKey;
    private static KeyBinding togglePauseKey;
    private static KeyBinding switchRouteKey;
    private static KeyBinding stopNavKey;

    private NavKeybinds() {}

    public static void register() {
        openMenuKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.frankrail_nav.open_menu",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_J,
                CATEGORY
        ));
        togglePauseKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.frankrail_nav.toggle_pause",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_COMMA,
                CATEGORY
        ));
        switchRouteKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.frankrail_nav.switch_route",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_PERIOD,
                CATEGORY
        ));
        stopNavKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.frankrail_nav.stop_nav",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_BACKSLASH,
                CATEGORY
        ));
    }

    public static boolean consumeOpenMenu() {
        return openMenuKey != null && openMenuKey.wasPressed();
    }

    public static boolean consumeTogglePause() {
        return togglePauseKey != null && togglePauseKey.wasPressed();
    }

    public static boolean consumeSwitchRoute() {
        return switchRouteKey != null && switchRouteKey.wasPressed();
    }

    public static boolean consumeStopNav() {
        return stopNavKey != null && stopNavKey.wasPressed();
    }

    public static String openMenuLabel() {
        return shortKeyLabel(openMenuKey, "J");
    }

    public static String togglePauseLabel() {
        return shortKeyLabel(togglePauseKey, ",");
    }

    public static String switchRouteLabel() {
        return shortKeyLabel(switchRouteKey, ".");
    }

    public static String stopNavLabel() {
        return shortKeyLabel(stopNavKey, "\\");
    }

    private static String shortKeyLabel(KeyBinding binding, String fallback) {
        if (binding == null) {
            return fallback;
        }
        String localized = binding.getBoundKeyLocalizedText().getString();
        if (localized == null || localized.isBlank()) {
            return fallback;
        }
        String lower = localized.trim().toLowerCase();
        if ("comma".equals(lower) || "逗号".equals(lower)) {
            return ",";
        }
        if ("period".equals(lower) || "句号".equals(lower)) {
            return ".";
        }
        if ("backslash".equals(lower) || "反斜杠".equals(lower)) {
            return "\\";
        }
        return localized.trim();
    }
}
