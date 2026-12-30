package ai.frankrail.nav.client.hud;

import ai.frankrail.nav.client.MtrStripMapModel.StripMapPosition;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.tooltip.Tooltip;
import net.minecraft.client.gui.widget.ClickableWidget;
import net.minecraft.client.gui.widget.CyclingButtonWidget;
import net.minecraft.client.gui.widget.SliderWidget;
import net.minecraft.text.Text;

import java.util.List;

/**
 * Adds the strip map's position and transparency to MTR's Dashboard and to the options screen it opens.
 *
 * <p>MTR passes its screens around in a holder, but the holder unwraps before {@code setScreen}: the current screen is
 * the {@code DashboardScreen} or {@code ConfigScreen} object itself. Names are compared as text so that nothing here
 * needs MTR to be installed. Fabric fires AFTER_INIT again after every resize and every return to a screen, with the
 * old widgets already cleared, so widgets are simply added each time.
 */
public final class MtrScreenControls {

    private static final String DASHBOARD = "org.mtr.mod.screen.DashboardScreen";
    private static final String OPTIONS = "org.mtr.mod.screen.ConfigScreen";

    private MtrScreenControls() {}

    public static void register(StripMapPrefs prefs) {
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            String name = screen.getClass().getName();
            if (name.equals(DASHBOARD)) {
                dashboard(screen, width, height, prefs);
            } else if (name.equals(OPTIONS)) {
                options(screen, width, prefs);
            } else {
                return;
            }
            ScreenEvents.remove(screen).register(s -> prefs.saveStripMap());
        });
    }

    /** Dashboard: two rows on top of MTR's own bottom-right block, exactly as wide as that block (140). */
    static int[][] dashboardSlots(int width, int height) {
        return new int[][]{{width - 140, height - 80, 140, 20}, {width - 140, height - 60, 140, 20}};
    }

    private static void dashboard(Screen screen, int width, int height, StripMapPrefs prefs) {
        int[][] at = dashboardSlots(width, height);
        Glass glass = new Glass(at[1], prefs, true);
        // Screens.getButtons inserts ahead of MTR's map, which is the last child and swallows every click it receives.
        List<ClickableWidget> list = Screens.getButtons(screen);
        list.add(position(at[0], prefs, glass, true));
        list.add(glass);
    }

    /** Options: the free 16-unit row between the last setting and the list of supporters. */
    static int[][] optionSlots(int width, int rowY) {
        return new int[][]{{width - 92, rowY, 72, 16}, {width - 188, rowY, 92, 16}};
    }

    private static void options(Screen screen, int width, StripMapPrefs prefs) {
        List<ClickableWidget> list = Screens.getButtons(screen);
        int rowY = 0;
        for (ClickableWidget w : list) {
            rowY = Math.max(rowY, w.getY() + w.getHeight());
        }
        int[][] at = optionSlots(width, rowY);
        Glass glass = new Glass(at[1], prefs, false);
        list.add(position(at[0], prefs, glass, false));
        list.add(glass);
        int textY = rowY + 3;
        ScreenEvents.afterRender(screen).register((s, ctx, mouseX, mouseY, delta) ->
                ctx.drawText(Screens.getTextRenderer(s), Text.translatable("screen.frankrail_nav.stripmap"), 20, textY, 0xFFFFFFFF, false));
    }

    private static CyclingButtonWidget<StripMapPosition> position(int[] at, StripMapPrefs prefs, Glass glass, boolean named) {
        CyclingButtonWidget.Builder<StripMapPosition> b = CyclingButtonWidget
                .<StripMapPosition>builder(p -> Text.translatable(switch (p) {
                    case TOP_HORIZONTAL -> "screen.frankrail_nav.stripmap.top";
                    case BOTTOM_RIGHT -> "screen.frankrail_nav.stripmap.corner";
                    case OFF -> "screen.frankrail_nav.stripmap.hidden";
                }))
                .values(StripMapPosition.values())
                .initially(prefs.stripMapPosition());
        if (!named) {
            b.omitKeyText();
        }
        glass.active = prefs.stripMapPosition() != StripMapPosition.OFF;
        return b.build(at[0], at[1], at[2], at[3], Text.translatable("screen.frankrail_nav.stripmap"), (button, p) -> {
            prefs.previewStripMap(p, prefs.stripMapTransparency());
            prefs.saveStripMap();
            glass.active = p != StripMapPosition.OFF;
        });
    }

    /**
     * 0-80 % in steps of 5. Behind the options screen the panel follows while dragging; the Dashboard's map covers it, so
     * there the change shows on closing. Releasing the handle or leaving the screen saves.
     */
    private static final class Glass extends SliderWidget {
        private final StripMapPrefs prefs;
        private final boolean named;

        Glass(int[] at, StripMapPrefs prefs, boolean named) {
            super(at[0], at[1], at[2], at[3], Text.empty(), prefs.stripMapTransparency() / (double) HudInk.MAX_TRANSPARENCY);
            this.prefs = prefs;
            this.named = named;
            setTooltip(Tooltip.of(Text.translatable("screen.frankrail_nav.stripmap.transparency.hint")));
            updateMessage();
        }

        private int percent() {
            return (int) Math.round(value * HudInk.MAX_TRANSPARENCY / 5) * 5;
        }

        @Override
        protected void updateMessage() {
            int p = percent();
            Text v = p == 0 ? Text.translatable("screen.frankrail_nav.stripmap.solid") : Text.literal(p + "%");
            setMessage(named ? Text.translatable("screen.frankrail_nav.stripmap.transparency", v) : v);
        }

        @Override
        protected void applyValue() {
            prefs.previewStripMap(prefs.stripMapPosition(), percent());
        }

        @Override
        public void onRelease(double mouseX, double mouseY) {
            super.onRelease(mouseX, mouseY);
            value = percent() / (double) HudInk.MAX_TRANSPARENCY;
            prefs.saveStripMap();
        }
    }
}
