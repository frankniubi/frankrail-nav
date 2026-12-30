package ai.frankrail.nav.client.hud;

import ai.frankrail.nav.client.MtrStripMapModel.DoorSide;
import ai.frankrail.nav.client.MtrStripMapModel.InterchangeBadge;
import ai.frankrail.nav.client.MtrStripMapModel.LiveTransitRideState;
import ai.frankrail.nav.client.MtrStripMapModel.MotionState;
import ai.frankrail.nav.client.MtrStripMapModel.NavOverlayContext;
import ai.frankrail.nav.client.MtrStripMapModel.StripStop;
import ai.frankrail.nav.client.MtrStripMapModel.StripTransportMode;
import ai.frankrail.nav.client.hud.StripLayout.Frame;
import ai.frankrail.nav.client.hud.StripLayout.Viewport;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.awt.Font;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Headless painter, ink-box zero-collision probe, and screen-control geometry verification for
 * {@link StripMapPainter}, {@link PlatePainter}, and {@link MtrScreenControls}.
 */
final class StripMapHudIntegrationTest {

    private record Ink(String text, float x0, float y0, float x1, float y1) {}

    @BeforeAll
    static void installTestFonts() {
        System.setProperty("java.awt.headless", "true");
        Font latin = new Font(Font.SANS_SERIF, Font.BOLD, 12);
        Font cjk = latin;
        for (String family : new String[]{"Microsoft YaHei", "SimSun", "Noto Serif CJK SC", "PingFang SC", "Dialog"}) {
            Font f = new Font(family, Font.BOLD, 12);
            if (f.canDisplay('桃') && f.canDisplay('站')) {
                cjk = f;
                break;
            }
        }
        HudType.install(latin, cjk);
    }

    @Test
    void allSevenModesAndHeldStatePaintCleanlyInBothLayoutsWithZeroStringCollisions() {
        List<StripStop> stops = List.of(
                new StripStop(1, 101, "1", "航天湾北", "Ongteewai N.", 0, 64, 0, List.of()),
                new StripStop(2, 201, "2", "南方廷", "Axon Suite", 400, 68, 0, List.of(
                        new InterchangeBadge("10号线", "Line 10", 0x00A878, false, false, false),
                        new InterchangeBadge("T4线", "Line T4", 0x8B5CF6, false, false, false),
                        new InterchangeBadge("铁路", "Railway", 0x4A5564, true, false, false),
                        new InterchangeBadge("公交", "Bus", 0x4C7F48, false, false, true)
                )),
                new StripStop(3, 301, "ED3", "心湖", "Sinwoo", 800, 76, 0, List.of(
                        new InterchangeBadge("3号线快线", "Line 3 Express", 0xFE7802, false, false, false)
                )),
                new StripStop(4, 401, "1", "飞行游场", "Fee'in Ground", 1200, 92, 0, List.of())
        );

        NavOverlayContext transferNav = new NavOverlayContext(
                true, 14L, 301L, 3L, "心湖 Sinwoo", "", "", true,
                "3号线快线 Line 3 Express", "ED3", "桃源山 Doyue Sai", 0xFE7802, 45, 1
        );
        NavOverlayContext exitNav = new NavOverlayContext(
                true, 14L, 301L, 3L, "心湖 Sinwoo", "A1", "广渠道", false,
                "", "", "", 0, -1, 1
        );

        Viewport[] viewports = {
                new Viewport(1844, 1495, 2, StripLayout.minimapReach(1844, 1495, 1)),
                new Viewport(1920, 1080, 3, StripLayout.minimapReach(1920, 1080, 1))
        };
        HudInk ink = new HudInk(15);

        for (Viewport vp : viewports) {
            for (StripTransportMode mode : StripTransportMode.values()) {
                for (MotionState ms : new MotionState[]{MotionState.IN_MOTION, MotionState.ARRIVING, MotionState.DOORS_OPEN, MotionState.HELD}) {
                    LiveTransitRideState ride = new LiveTransitRideState(
                            true, 1L, 1L, 14L, "14号线", "Line 14", "", 0x00A878,
                            "飞行游场", "Fee'in Ground", mode, stops, false,
                            1, 2, ms, DoorSide.LEFT, ms == MotionState.HELD ? 0.0 : 88.0,
                            15, 240.0, 1200.0, 0.45, 72.0, 2, 6, false, 0L
                    );
                    for (NavOverlayContext nav : new NavOverlayContext[]{NavOverlayContext.NONE, transferNav, exitNav}) {
                        assertZeroOverlap("top " + mode + " " + ms, () -> {
                            var placed = StripMapPainter.top(vp, 8, ride, nav, true, ink);
                            assertNotNull(placed.scene().flatten(0.3));
                            return placed.frame();
                        });
                        assertZeroOverlap("corner " + mode + " " + ms, () -> {
                            var placed = StripMapPainter.corner(vp, ride, nav, false, ink);
                            assertNotNull(placed.scene().flatten(0.3));
                            return placed.frame();
                        });
                    }
                }
            }
        }
    }

    @Test
    void platformSignPointerAndCardPaintCleanlyAtMultipleTransparencies() {
        Viewport vp = new Viewport(1920, 1080, 2, StripLayout.minimapReach(1920, 1080, 1));
        PlatePainter.Info info = new PlatePainter.Info(
                "ED3", "14号线", "Line 14", "心湖", "Sinwoo", 0x00A878, -12.0, 48.0, 95
        );
        for (int glass : new int[]{0, 15, 45, 80}) {
            HudInk ink = new HudInk(glass);
            assertZeroOverlapScene("sign@" + glass, () -> PlatePainter.sign(2, info, true, ink));
            assertZeroOverlapScene("pointer@" + glass, () -> PlatePainter.pointer(2, info, Math.PI / 4, false, ink));

            for (PlatePainter.Step step : PlatePainter.Step.values()) {
                assertZeroOverlap("card " + step + "@" + glass, () ->
                        PlatePainter.card(vp, 8, info, step, 320, 1850.0, true, ink).frame());
            }
        }
    }

    @Test
    void mtrScreenControlsSlotsStayClearOfMtrWidgetsAcrossWindowSizes() {
        int[][] sizes = {{320, 240}, {480, 270}, {640, 360}, {960, 540}, {1280, 720}, {1920, 1080}};
        for (int[] sz : sizes) {
            int w = sz[0], h = sz[1];
            int[][] d = MtrScreenControls.dashboardSlots(w, h);
            assertEquals(2, d.length);
            for (int[] s : d) {
                assertTrue(s[0] >= 144 && s[1] >= 20 && s[0] + s[2] <= w && s[1] + s[3] <= h - 40,
                        "Dashboard control out of free bottom-right slot at " + w + "x" + h);
            }
            assertFalse(overlaps(d[0], d[1]));

            int[][] opts = MtrScreenControls.optionSlots(w, 218);
            assertEquals(2, opts.length);
            for (int[] s : opts) {
                assertTrue(s[0] >= 98 && s[0] + s[2] <= w - 20 && s[1] + s[3] <= 237,
                        "Options control out of free row at " + w + "x" + h);
            }
            assertFalse(overlaps(opts[0], opts[1]));
        }
    }

    private static void assertZeroOverlap(String label, java.util.function.Supplier<Frame> draw) {
        List<Ink> inks = new ArrayList<>();
        Pen.PROBE.set((l, x, b, rgb, face) -> {
            var r = l.ink();
            inks.add(new Ink(l.text, x + (float) r.getMinX(), b + (float) r.getMinY(), x + (float) r.getMaxX(), b + (float) r.getMaxY()));
        });
        Frame f;
        try {
            f = draw.get();
        } finally {
            Pen.PROBE.remove();
        }
        assertTrue(f.pxW() > 0 && f.pxH() > 0, label + " empty frame");
        verifyInks(label, inks, f.pxW(), f.pxH());
    }

    private static void assertZeroOverlapScene(String label, java.util.function.Supplier<HudScene> draw) {
        List<Ink> inks = new ArrayList<>();
        Pen.PROBE.set((l, x, b, rgb, face) -> {
            var r = l.ink();
            inks.add(new Ink(l.text, x + (float) r.getMinX(), b + (float) r.getMinY(), x + (float) r.getMaxX(), b + (float) r.getMaxY()));
        });
        HudScene s;
        try {
            s = draw.get();
        } finally {
            Pen.PROBE.remove();
        }
        assertTrue(s.width > 0 && s.height > 0, label + " empty scene");
        verifyInks(label, inks, s.width, s.height);
    }

    private static void verifyInks(String label, List<Ink> inks, int w, int h) {
        for (int i = 0; i < inks.size(); i++) {
            Ink a = inks.get(i);
            assertTrue(a.x0 >= 0 && a.y0 >= 0 && a.x1 <= w && a.y1 <= h,
                    label + " string outside surface: " + a + " in " + w + "x" + h);
            for (int j = i + 1; j < inks.size(); j++) {
                Ink b = inks.get(j);
                float dx = Math.max(a.x0, b.x0) - Math.min(a.x1, b.x1);
                float dy = Math.max(a.y0, b.y0) - Math.min(a.y1, b.y1);
                assertFalse(dx < -0.6f && dy < -0.6f,
                        label + " overlapping strings: " + a + " / " + b);
            }
        }
    }

    private static boolean overlaps(int[] a, int[] b) {
        return a[0] < b[0] + b[2] && b[0] < a[0] + a[2] && a[1] < b[1] + b[3] && b[1] < a[1] + a[3];
    }
}
