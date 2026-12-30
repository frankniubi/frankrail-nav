package ai.frankrail.nav.server;

import ai.frankrail.nav.core.FareControl;
import ai.frankrail.nav.core.HudStyle;
import ai.frankrail.nav.core.NavGraph;
import ai.frankrail.nav.core.NavGraphCodec;
import ai.frankrail.nav.core.NavGuidanceSnapshot;
import ai.frankrail.nav.core.NavHudLayout;
import ai.frankrail.nav.core.NavLeg;
import ai.frankrail.nav.core.NavMiniMapProjection;
import ai.frankrail.nav.core.NavPlanResult;
import ai.frankrail.nav.core.NavPreferences;
import ai.frankrail.nav.core.NavRoute;
import ai.frankrail.nav.core.NavRouter;
import ai.frankrail.nav.core.NavSession;
import ai.frankrail.nav.core.NavStage;
import ai.frankrail.nav.core.NavTextFormatter;
import ai.frankrail.nav.core.NavTurnSimplifier;
import ai.frankrail.nav.core.RoadEdge;
import ai.frankrail.nav.core.StationExit;
import ai.frankrail.nav.core.TransitMode;
import ai.frankrail.nav.core.TurnAction;
import ai.frankrail.nav.core.TurnInstruction;
import ai.frankrail.nav.net.NavPushReconciler;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.function.ToIntFunction;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Complete headless audit verification covering all 6 mandatory audit suites plus P0/P1 regressions:
 * <ol>
 *   <li>4 Hz server push replay (every 5 ticks): &lt;= 2 wrong-way flips, 0 returned passed turns, live nextTurn/turnAfterNext.</li>
 *   <li>No premature "Arrived" / "已到达" before {@code stage == ARRIVED}; station approach names the exit.</li>
 *   <li>Multi-leg transit hand-offs: leg 2 shows its own line &amp; stop, 2-stop ride shows "2 stops left", final walk shows walking guidance.</li>
 *   <li>Real {@code world2} replay {@code (185,64,-310) -> (583,91,-1555)} ({@code DRIVE_ONLY}): junction prompts, no post-tunnel spam, road-end walk + 3s park arrival.</li>
 *   <li>Unnamed edge returns empty current road (never trip's first road) + 0.6s label hysteresis.</li>
 *   <li>HUD layout width &amp; text fitting at 1280x720, 960x540, 640x360, 480x270 in EN &amp; ZH with ZERO mid-name cuts + P0-1/P1 checks.</li>
 * </ol>
 */
final class NavAuditVerificationTest {

    private static NavGraph realGraph;
    private static NavTextFormatter.BilingualLookup lookup;

    @BeforeAll
    static void loadGraph() throws Exception {
        Path p = Path.of("src/main/resources/assets/frankrail_nav/data/nav_graph.bin.gz");
        assertTrue(Files.exists(p), "Compiled nav_graph.bin.gz must exist");
        try (InputStream in = Files.newInputStream(p)) {
            realGraph = NavGraphCodec.loadFromGzip(in);
        }
        lookup = NavTextFormatter.BilingualLookup.fromGraph(realGraph);
    }

    /**
     * Audit Suite #1 (P0-2 + P1-7 + P1-8):
     * Replay with 4Hz server push every 5 ticks -> <= 2 wrong-way flips and 0 returned passed turns.
     */
    @Test
    void suite1_replayWith4HzServerPushNeverResetsTurnsOrStrobesWrongWay() {
        List<double[]> poly = List.of(
                new double[]{0, 64, 0},
                new double[]{0, 64, 150},
                new double[]{150, 64, 150},
                new double[]{150, 64, 400}
        );
        List<TurnInstruction> instrs = List.of(
                new TurnInstruction(0, 0, 64, 0, TurnAction.STRAIGHT, "乡山道", "出发", 0.0, 0f),
                new TurnInstruction(1, 0, 64, 150, TurnAction.LEFT, "横断大道", "进入 横断大道", 150.0, -90f),
                new TurnInstruction(2, 150, 64, 150, TurnAction.RIGHT, "桃深潭道", "进入 桃深潭道", 300.0, 0f),
                new TurnInstruction(3, 150, 64, 400, TurnAction.ARRIVE, "桃深潭站", "到达目的地", 550.0, 0f)
        );
        NavLeg leg = new NavLeg(NavLeg.LegKind.DRIVE, null, 0L, 0L, 0L,
                "驾车前往 桃深潭站", "经 乡山道", 0x10B981, 550.0, 40.0, 0,
                null, null, List.of(), poly, instrs);
        NavRoute route = new NavRoute("推荐 · 最快驾车", "", 550.0, 40.0, 0, List.of(leg), List.of());

        NavSession session = new NavSession(List.of(route), 0, NavPreferences.driveOnly(), HudStyle.STANDARD, "桃深潭站");
        NavPushReconciler.HotkeyGuard guard = new NavPushReconciler.HotkeyGuard();

        // Phase A: Drive past Turn 1 (z=150, turning East yaw=-90°) while receiving 4Hz server pushes every 5 ticks!
        int returnedPassedTurns = 0;
        boolean passedTurn1 = false;
        long now = 10_000L;
        for (int tick = 0; tick < 80; tick++) {
            now += 50L;
            double px, pz;
            float yaw;
            if (tick < 30) {
                // Approaching z=150 heading South (yaw=0)
                px = 0.0;
                pz = 105.0 + tick * 1.5;
                yaw = 0.0f;
            } else {
                // Turned East along x=0..100, z=150 (yaw=-90)
                px = (tick - 30) * 1.5;
                pz = 150.0;
                yaw = -90.0f;
            }
            if (tick % 5 == 0) {
                // 4Hz server push with same activeRouteIndex = 0 and empty routes list
                NavPushReconciler.PushOutcome out = NavPushReconciler.reconcileServerPush(
                        session, List.of(), true, false, 0, NavStage.DRIVING_DIRECT,
                        true, HudStyle.FULL, HudStyle.STANDARD, guard, now
                );
                assertFalse(out.shouldPlayServerTurnCue(), "Server playTurnCue must be ignored while local session active");
                assertFalse(out.shouldAcceptHudStyle(), "Server hudStyle echo must be dropped during active trip (P1-8)");
            }
            session.update(px, 64, pz, yaw, 12.0, true, null, null, null, now);
            TurnInstruction nt = session.nextTurn();
            assertNotNull(nt);
            if (nt.distFromLegStartM() >= 299.0) {
                passedTurn1 = true;
            } else if (passedTurn1 && nt.distFromLegStartM() < 200.0) {
                returnedPassedTurns++;
            }
        }
        assertTrue(passedTurn1, "Turn 1 should have been passed cleanly");
        assertEquals(0, returnedPassedTurns, "Zero passed turns may ever return under 4Hz server pushes");

        // Verify Full View "Then ..." reflects live turnAfterNext (not stuck on turn 1!)
        String fullHint = NavTextFormatter.formatNextManeuverHint(
                route, NavStage.DRIVING_DIRECT, session.nextTurn(), session.turnAfterNext(),
                session.currentLegIndex(), lookup, false);
        assertFalse(fullHint.contains("横断大道"), "Full View hint must not stick on passed Turn 1: " + fullHint);

        // Phase B: Drive the wrong way (heading West yaw=+90° on an Eastbound segment) for 5 seconds (100 ticks)
        // with a 4Hz server push every 5 ticks -> <= 2 wrong-way flips (ideally 1!)
        int wrongWayFlips = 0;
        boolean prevWrongWay = false;
        for (int tick = 0; tick < 100; tick++) {
            now += 50L;
            double px = Math.max(10.0, 90.0 - tick * 0.6);
            if (tick % 5 == 0) {
                NavPushReconciler.reconcileServerPush(
                        session, List.of(), true, false, 0, NavStage.DRIVING_DIRECT,
                        false, HudStyle.STANDARD, HudStyle.STANDARD, guard, now
                );
            }
            NavGuidanceSnapshot snap = session.update(px, 64, 150.0, 90.0f, 10.0, true, null, null, null, now);
            boolean isWrongWay = snap.action() == TurnAction.U_TURN && snap.primaryTextZh().contains("方向相反");
            if (isWrongWay != prevWrongWay) {
                wrongWayFlips++;
                prevWrongWay = isWrongWay;
            }
        }
        assertTrue(wrongWayFlips >= 1 && wrongWayFlips <= 2,
                "Wrong-way banner must engage steadily with <= 2 flips in 5s, got " + wrongWayFlips);

        // Phase C: P1-7 Hotkey echo guard (800ms or until matching)
        guard.arm(now, true, true, 0);
        NavPushReconciler.PushOutcome stale = NavPushReconciler.reconcileServerPush(
                session, List.of(), true, false, 0, NavStage.DRIVING_DIRECT,
                false, HudStyle.STANDARD, HudStyle.STANDARD, guard, now + 200L);
        assertTrue(stale.ignoredByHotkeyGuard(), "Stale unpaused push within 800ms must be ignored");
        NavPushReconciler.PushOutcome matched = NavPushReconciler.reconcileServerPush(
                session, List.of(), true, true, 0, NavStage.DRIVING_DIRECT,
                false, HudStyle.STANDARD, HudStyle.STANDARD, guard, now + 300L);
        assertFalse(matched.ignoredByHotkeyGuard(), "Matching paused push must clear guard and be accepted");
    }

    /**
     * Audit Suite #2 (P0-3):
     * "Arrived" / "已到达" NEVER appears before stage == ARRIVED; station approach names the exit.
     */
    @Test
    void suite2_neverSaysArrivedBeforeStageArrivedAndStationApproachNamesExit() {
        StationExit b1 = new StationExit(1, 1001L, "鲤城", "Li City", "B1", 0, 64, 200, 1, 1.0f, FareControl.GATED, "龙门大道");
        StationExit destEx = new StationExit(2, 2002L, "心湖", "Sinwoo", "A1", 0, 64, 2000, 2, 1.0f, FareControl.GATED, "广渠道");

        // Multi-modal route: Drive to 鲤城站 B1口 -> 14号线 -> Walk
        NavLeg driveApproach = new NavLeg(
                NavLeg.LegKind.DRIVE, null, 0L, 0L, 0L,
                "驾车前往 鲤城站 B1口", "经 龙门大道", 0x10B981, 200.0, 20.0, 0,
                b1, null, List.of(),
                List.of(new double[]{0, 64, 0}, new double[]{0, 64, 200}),
                List.of(
                        new TurnInstruction(0, 0, 64, 0, TurnAction.STRAIGHT, "龙门大道", "出发", 0.0, 0f),
                        new TurnInstruction(1, 0, 64, 200, TurnAction.ARRIVE, "鲤城站 B1口", "到达进站口", 200.0, 0f)
                )
        );
        NavLeg transitLeg = new NavLeg(
                NavLeg.LegKind.TRANSIT, TransitMode.METRO, 14L, 101L, 102L,
                "乘坐 14号线（地铁）", "鲤城站 上车", 0x00A878, 1800.0, 120.0, 3,
                b1, destEx, List.of("航天湾北", "海鷟路"),
                List.of(new double[]{0, 50, 200}, new double[]{0, 50, 2000}),
                List.of()
        );
        NavRoute multiRoute = new NavRoute("推荐 · 最快到达", "", 2000.0, 140.0, 0,
                List.of(driveApproach, transitLeg), List.of());

        NavSession multiSession = new NavSession(List.of(multiRoute), 0, NavPreferences.defaults(), HudStyle.STANDARD, "心湖站");
        // 120m before 鲤城站 B1口
        NavGuidanceSnapshot approachSnap = multiSession.update(0, 64, 80, 0f, 12.0, true, null, null, null, 1000L);
        assertNotEquals(NavStage.ARRIVED, approachSnap.stage());
        String zhPrim = NavTextFormatter.localizePrimaryText(
                approachSnap.stage(), approachSnap.action(), approachSnap.primaryTextZh(), approachSnap.secondaryTextZh(),
                approachSnap.distToNextTurnM(), multiRoute, 0, "心湖站", 0, lookup, true);
        String zhSec = NavTextFormatter.localizeSecondaryText(
                approachSnap.stage(), approachSnap.primaryTextZh(), approachSnap.secondaryTextZh(),
                multiRoute, 0, "心湖站", null, lookup, true);
        String enPrim = NavTextFormatter.localizePrimaryText(
                approachSnap.stage(), approachSnap.action(), approachSnap.primaryTextZh(), approachSnap.secondaryTextZh(),
                approachSnap.distToNextTurnM(), multiRoute, 0, "心湖站", 0, lookup, false);
        String enSec = NavTextFormatter.localizeSecondaryText(
                approachSnap.stage(), approachSnap.primaryTextZh(), approachSnap.secondaryTextZh(),
                multiRoute, 0, "心湖站", null, lookup, false);

        assertFalse(zhPrim.contains("已到达"), "Must not say 已到达 before stage==ARRIVED: " + zhPrim);
        assertFalse(enPrim.contains("Arrived"), "Must not say Arrived before stage==ARRIVED: " + enPrim);
        assertTrue(zhPrim.contains("120m") && zhPrim.contains("鲤城站 B1口"), "ZH station approach must name exit: " + zhPrim);
        assertTrue(zhSec.contains("随后乘坐") && zhSec.contains("14号线"), "ZH secondary must name transit line: " + zhSec);
        assertTrue(enPrim.contains("120m") && enPrim.contains("Exit B1") && enPrim.contains("鲤城站 Li City"),
                "EN station approach must name exit code first: " + enPrim);
        assertTrue(enSec.contains("Then take") && enSec.contains("14号线 Line 14"),
                "EN secondary must say Then take 14号线 Line 14: " + enSec);

        // Single-leg drive 160m out -> NEVER says "Arrived" or "Arriving at destination"!
        NavLeg finalDrive = new NavLeg(
                NavLeg.LegKind.DRIVE, null, 0L, 0L, 0L,
                "驾车前往 桃深潭站", "经 桃深潭道", 0x10B981, 300.0, 30.0, 0,
                null, null, List.of(),
                List.of(new double[]{0, 64, 0}, new double[]{0, 64, 300}),
                List.of(
                        new TurnInstruction(0, 0, 64, 0, TurnAction.STRAIGHT, "桃深潭道", "出发", 0.0, 0f),
                        new TurnInstruction(1, 0, 64, 300, TurnAction.ARRIVE, "桃深潭站", "到达目的地", 300.0, 0f)
                )
        );
        NavRoute driveRoute = new NavRoute("推荐 · 最快驾车", "", 300.0, 30.0, 0, List.of(finalDrive), List.of());
        NavSession driveSession = new NavSession(List.of(driveRoute), 0, NavPreferences.driveOnly(), HudStyle.STANDARD, "桃深潭站");

        NavGuidanceSnapshot snap160 = driveSession.update(0, 64, 140, 0f, 15.0, true, null, null, null, 2000L);
        assertEquals(TurnAction.ARRIVE, snap160.action());
        assertNotEquals(NavStage.ARRIVED, snap160.stage());
        String en160 = NavTextFormatter.localizePrimaryText(
                snap160.stage(), snap160.action(), snap160.primaryTextZh(), snap160.distToNextTurnM(),
                driveRoute, "桃深潭站", 0, lookup, false);
        String zh160 = NavTextFormatter.localizePrimaryText(
                snap160.stage(), snap160.action(), snap160.primaryTextZh(), snap160.distToNextTurnM(),
                driveRoute, "桃深潭站", 0, lookup, true);
        String sec160En = NavTextFormatter.localizeSecondaryText(
                snap160.stage(), snap160.secondaryTextZh(), driveRoute, "桃深潭站", null, lookup, false);
        assertFalse(en160.contains("Arrived"), "160m out must NEVER say Arrived: " + en160);
        assertFalse(zh160.contains("已到达"), "160m out must NEVER say 已到达: " + zh160);
        assertFalse(sec160En.contains("Arriving at destination"), "160m out must not say Arriving at destination: " + sec160En);

        // Within 45m (<= 60m) -> "Arriving at destination" allowed, still NOT "Arrived"
        NavGuidanceSnapshot snap45 = driveSession.update(0, 64, 255, 0f, 10.0, true, null, null, null, 3000L);
        String sec45En = NavTextFormatter.localizeSecondaryText(
                snap45.stage(), snap45.secondaryTextZh(), driveRoute, "桃深潭站", null, lookup, false);
        assertEquals("Arriving at destination", sec45En);

        // Only when stage == ARRIVED does "Arrived" / "已到达" appear!
        String arrivedEn = NavTextFormatter.localizePrimaryText(
                NavStage.ARRIVED, TurnAction.ARRIVE, "已到达 桃深潭站", 0.0,
                driveRoute, "桃深潭站", 0, lookup, false);
        String arrivedZh = NavTextFormatter.localizePrimaryText(
                NavStage.ARRIVED, TurnAction.ARRIVE, "已到达 桃深潭站", 0.0,
                driveRoute, "桃深潭站", 0, lookup, true);
        assertTrue(arrivedEn.startsWith("Arrived at "), arrivedEn);
        assertTrue(arrivedZh.startsWith("已到达 "), arrivedZh);
    }

    /**
     * Audit Suite #3 (P0-5):
     * Two-line transfer route shows leg 2's own line & stop; 2-stop ride shows "2 stops left" at boarding;
     * final walk shows walking guidance and clears riding telemetry.
     */
    @Test
    void suite3_transitHandoffsSecondLineTwoStopRideAndFinalWalk() {
        StationExit s1 = new StationExit(1, 1L, "鲤城", "Li City", "A1", 0, 64, 0, 0, 1f, FareControl.GATED, "");
        StationExit s2 = new StationExit(2, 2L, "十六机场空港", "Sixteen Airport", "B1", 1000, 64, 0, 0, 1f, FareControl.GATED, "");
        StationExit s3 = new StationExit(3, 3L, "梅友机场", "Meiyou Airport", "C1", 2000, 64, 0, 0, 1f, FareControl.GATED, "");

        NavLeg leg1 = new NavLeg(NavLeg.LegKind.TRANSIT, TransitMode.METRO, 14L, 10L, 11L,
                "乘坐 14号线（地铁）", "鲤城站 上车", 0x00A878, 1000, 90, 4,
                s1, s2, List.of("航天湾北", "好爆污", "海鷟路"),
                List.of(new double[]{0, 50, 0}, new double[]{1000, 50, 0}), List.of());

        NavLeg leg2 = new NavLeg(NavLeg.LegKind.TRANSIT, TransitMode.METRO, 99L, 20L, 21L,
                "乘坐 机场线（地铁）", "十六机场空港站 上车", 0x38BDF8, 1000, 80, 2,
                s2, s3, List.of("保税区"),
                List.of(new double[]{1000, 50, 0}, new double[]{2000, 50, 0}), List.of());

        NavLeg finalWalk = new NavLeg(NavLeg.LegKind.WALK, null, 0L, 0L, 0L,
                "步行前往 航站楼", "沿步行通道前往", 0x38BDF8, 120, 30, 0,
                null, null, List.of(),
                List.of(new double[]{2000, 64, 0}, new double[]{2120, 64, 0}),
                List.of(
                        new TurnInstruction(0, 2000, 64, 0, TurnAction.STRAIGHT, "", "出发沿步道前行", 0.0, -90f),
                        new TurnInstruction(1, 2120, 64, 0, TurnAction.ARRIVE, "航站楼", "到达目的地", 120.0, -90f)
                ));

        NavRoute transferRoute = new NavRoute("推荐 · 最快到达", "", 2120, 200, 1,
                List.of(leg1, leg2, finalWalk), List.of());

        // 1. On leg 2 (机场线), raw server says "下一站 梅友机场站 · 请准备下车" + "乘坐 机场线（地铁） · 由 C1口 出站"
        String leg2PrimEn = NavTextFormatter.localizePrimaryText(
                NavStage.ON_BOARD, TurnAction.EXIT_STATION,
                "下一站 梅友机场站 · 请准备下车", "乘坐 机场线（地铁） · 由 C1口 出站",
                50.0, transferRoute, 1, "航站楼", 1, lookup, false);
        String leg2SecEn = NavTextFormatter.localizeSecondaryText(
                NavStage.ON_BOARD,
                "下一站 梅友机场站 · 请准备下车", "乘坐 机场线（地铁） · 由 C1口 出站",
                transferRoute, 1, "航站楼", null, lookup, false);
        assertTrue(leg2PrimEn.contains("梅友机场") && !leg2PrimEn.contains("十六机场"),
                "Leg 2 must show 梅友机场 (not leg 1's 十六机场): " + leg2PrimEn);
        assertTrue(leg2SecEn.contains("梅友机场") && leg2SecEn.contains("Exit C1"),
                "Leg 2 secondary must show 梅友机场 Exit C1: " + leg2SecEn);

        // 2. Two-stop ride (intermediate=["橄榄球场"], alight="保税区"):
        // Stop list = intermediate + alight (size 2!), and at boarding shows "2 stops left" (NOT early alight!)
        StationExit cBoard = new StationExit(4, 4L, "起点", "Start", "A1", 0, 64, 0, 0, 1f, FareControl.GATELESS, "");
        StationExit cAlight = new StationExit(5, 5L, "保税区", "Bonded Zone", "A1", 500, 64, 0, 0, 1f, FareControl.GATELESS, "");
        NavLeg twoStopLeg = new NavLeg(NavLeg.LegKind.TRANSIT, TransitMode.METRO, 77L, 30L, 31L,
                "乘坐 C线（地铁）", "起点站 上车", 0xF59E0B, 500, 60, 2,
                cBoard, cAlight, List.of("橄榄球场"),
                List.of(new double[]{0, 50, 0}, new double[]{250, 50, 0}, new double[]{500, 50, 0}), List.of());
        NavRoute twoStopRoute = new NavRoute("推荐", "", 500, 60, 0, List.of(twoStopLeg), List.of());

        List<String> stopBar = NavTextFormatter.buildOnBoardStopList(twoStopLeg);
        assertEquals(List.of("橄榄球场", "保税区"), stopBar,
                "Stop bar list must be intermediate stops + alighting station");
        int parsed2 = NavTextFormatter.parseRemainingStops("正在乘坐 C线（地铁） · 剩余 2 站", "至 保税区站 下车", stopBar.size());
        assertEquals(2, parsed2);
        String twoStopBoardingEn = NavTextFormatter.localizePrimaryText(
                NavStage.ON_BOARD, TurnAction.BOARD_TRANSIT,
                "正在乘坐 C线（地铁） · 剩余 2 站", "至 保税区站 下车",
                500.0, twoStopRoute, 0, "保税区站", stopBar.size(), lookup, false);
        assertTrue(twoStopBoardingEn.contains("2 stops left") && !twoStopBoardingEn.contains("Alight"),
                "2-stop ride at boarding must show '2 stops left', NOT early alight: " + twoStopBoardingEn);

        // 3. Final walk after leaving train: stage changes to WALKING_FROM_EXIT -> clears riding telemetry & shows walk guidance
        NavPushReconciler.PushOutcome walkPush = NavPushReconciler.reconcileServerPush(
                null, List.of(), true, false, 0, NavStage.WALKING_FROM_EXIT,
                false, HudStyle.STANDARD, HudStyle.STANDARD, null, 5000L);
        assertTrue(walkPush.shouldClearTransitTelemetry(),
                "Leaving train to WALKING_FROM_EXIT must clear serverRidingRouteId/nextPlatform/nextDeparture");
        String finalWalkEn = NavTextFormatter.localizePrimaryText(
                NavStage.WALKING_FROM_EXIT, TurnAction.ARRIVE,
                "前方 90m 到达 · 航站楼", "前往 航站楼",
                90.0, transferRoute, 2, "航站楼", 0, lookup, false);
        assertFalse(finalWalkEn.contains("Alight") || finalWalkEn.contains("Next stop"),
                "Final walk must show walking guidance, not stuck transit prompt: " + finalWalkEn);
    }

    /**
     * Audit Suite #4 (P0-4 + P0-8):
     * Real world2 route (185,64,-310) -> (583,91,-1555) (DRIVE_ONLY):
     * - Clean junction prompts: RIGHT 横桥树弄, keep right 横桥路, LEFT 横断大道, keep left 桃深潭道
     * - NOTHING about 桃深潭道 after 桃源山隧道
     * - Road-end walk detection (~152m walk) + road-end prompt within 12m + 3s parked arrival.
     */
    @Test
    void suite4_realWorldReplayJunctionPromptsNoPostTunnelSpamAndRoadEndWalk() {
        // P0.2: Exact 3D click on hilltop (583, 91, -1555) (>60m / 21-block cliff above road) MUST be
        // cleanly refused with nearest road named, while unknown-Y M-map click selects the usable road layer!
        NavPlanResult exactCliffRefusal = NavRouter.plan(realGraph, 92, 68, -306, 583, 91, -1555, "桃深潭站", NavPreferences.driveOnly());
        assertFalse(exactCliffRefusal.ok(), "Off-road hilltop (583,91,-1555) with known Y must be refused under P0.2 60m/4dy cap");
        assertTrue(exactCliffRefusal.failureReasonZh().contains("桃源山隧道"),
                "Refusal must name nearest usable road: " + exactCliffRefusal.failureReasonZh());

        NavPlanResult plan = NavRouter.plan(realGraph, 92, 68, -306, false,
                583, 91, -1555, true, "桃深潭站", NavPreferences.driveOnly());
        assertTrue(plan.ok(), "DRIVE_ONLY (92,68,-306) -> (583,91,-1555, unknownY=true) must succeed: " + plan.failureReasonZh());

        NavRoute route = plan.routes().get(0);
        NavLeg driveLeg = route.legs().get(0);
        List<TurnInstruction> turns = driveLeg.instructions();

        System.out.println("=== Audit Suite #4 Real Route (92,68,-306) -> (583,91,-1555, unknownY) ===");
        for (TurnInstruction ti : turns) {
            System.out.printf(Locale.ROOT, "  @%6.1fm %-13s %-24s (%s)%n",
                    ti.distFromLegStartM(), ti.action(), ti.roadOrTargetZh(), ti.subHintZh());
        }

        double tunnelDistM = Double.POSITIVE_INFINITY;

        // Locate 桃源山隧道 along polyline
        List<double[]> poly = driveLeg.polylineXyz();
        double cum = 0.0;
        for (int i = 0; i < poly.size(); i++) {
            if (i > 0) {
                double[] a = poly.get(i - 1);
                double[] b = poly.get(i);
                double dx = b[0] - a[0], dy = b[1] - a[1], dz = b[2] - a[2];
                cum += Math.sqrt(dx * dx + dy * dy + dz * dz);
            }
            double[] p = poly.get(i);
            var hit = realGraph.findNearestEdge(p[0], p[1], p[2], null, 10.0);
            if (hit != null && hit.edge() != null && hit.edge().nameZh().contains("桃源山隧道")) {
                tunnelDistM = Math.min(tunnelDistM, cum);
            }
        }

        assertTrue(turns.size() >= 3, "Real 2km corridor must emit genuine junction prompts");
        for (TurnInstruction ti : turns) {
            String r = ti.roadOrTargetZh();
            if (ti.distFromLegStartM() > tunnelDistM + 5.0 && ti.action() != TurnAction.ARRIVE) {
                assertFalse(r.contains("桃深潭道"),
                        "Must NOT emit any prompt about 桃深潭道 after 桃源山隧道 (at " + ti.distFromLegStartM() + "m): " + ti);
            }
            // P0-4 wording check
            assertFalse(ti.subHintZh().contains("进入隧道进入"), "Never say 进入隧道进入: " + ti);
        }

        // Verify tunnel wording formatter never says "进入隧道进入" or "Enter tunnel onto"
        String tunnelZh = NavTextFormatter.localizePrimaryText(
                NavStage.DRIVING_DIRECT, TurnAction.TUNNEL_DOWN, "前方 80m 进入隧道 · 桃源山隧道",
                80.0, route, "桃深潭站", 0, lookup, true);
        String tunnelEn = NavTextFormatter.localizePrimaryText(
                NavStage.DRIVING_DIRECT, TurnAction.TUNNEL_DOWN, "前方 80m 进入隧道 · 桃源山隧道",
                80.0, route, "桃深潭站", 0, lookup, false);
        assertFalse(tunnelZh.contains("进入隧道进入"), tunnelZh);
        assertTrue(tunnelZh.contains("进入 桃源山隧道"), tunnelZh);
        assertFalse(tunnelEn.contains("Enter tunnel onto"), tunnelEn);
        assertTrue(tunnelEn.contains("enter 桃源山隧道"), tunnelEn);

        // P0-8: Road-end walk detection with P0.2-compliant <= 45m off-road walk tail + 3s parked arrival!
        double[] roadEndPt = poly.get(poly.size() - 1);
        double[] offRoadDest = new double[]{roadEndPt[0] + 42.0, roadEndPt[1], roadEndPt[2] + 15.0};
        List<double[]> polyWithWalkTail = new java.util.ArrayList<>(poly);
        polyWithWalkTail.add(offRoadDest);
        NavLeg legWithTail = new NavLeg(driveLeg.kind(), null, 0L, 0L, 0L,
                driveLeg.titleZh(), driveLeg.detailZh(), driveLeg.colorRgb(),
                driveLeg.distanceM() + 45.0, driveLeg.durationSec() + 12.0, 0,
                null, null, List.of(), polyWithWalkTail, driveLeg.instructions());
        NavRoute routeWithTail = new NavRoute(route.labelZh(), route.summaryZh(),
                route.totalDistanceM() + 45.0, route.totalDurationSec() + 12.0, 0,
                List.of(legWithTail), route.smoothedMapPoints());

        int roadEndIdx = NavTurnSimplifier.findRoadEndVertexIndex(polyWithWalkTail, realGraph);
        assertTrue(roadEndIdx >= 0 && roadEndIdx < polyWithWalkTail.size() - 1,
                "Route to off-road destination must detect road end before final vertex");
        double[] detectedRoadEnd = polyWithWalkTail.get(roadEndIdx);
        double walkGapM = Math.hypot(offRoadDest[0] - detectedRoadEnd[0], offRoadDest[2] - detectedRoadEnd[2]);
        assertTrue(walkGapM > 20.0 && walkGapM <= 60.0,
                "Expected P0.2-compliant road-end walk gap (20..60m), got " + walkGapM + "m");

        // Drive to within 5m of road end -> shows road-end walk prompt, then 3s parked finishes arrival!
        NavSession session = new NavSession(List.of(routeWithTail), 0, NavPreferences.driveOnly(), HudStyle.STANDARD, "桃深潭站", realGraph);
        NavGuidanceSnapshot atEnd = session.update(detectedRoadEnd[0], detectedRoadEnd[1], detectedRoadEnd[2], 0f, 0.2, true, null, null, null, 1000L);
        assertTrue(session.isAtRoadEnd(), "Within 12m of road end must enter road-end state");
        assertTrue(atEnd.primaryTextZh().contains("车行道到此为止") && atEnd.primaryTextZh().contains("步行"),
                "ZH road-end prompt expected: " + atEnd.primaryTextZh());
        String enEnd = NavTextFormatter.localizePrimaryText(
                atEnd.stage(), atEnd.action(), atEnd.primaryTextZh(), atEnd.distToNextTurnM(),
                routeWithTail, "桃深潭站", 0, lookup, false);
        assertTrue(enEnd.contains("Road ends here · walk"), "EN road-end prompt expected: " + enEnd);
        assertFalse(atEnd.arrivedNow(), "Must not finish immediately at t=0s");

        // Still parked at t+2.0s -> not finished yet
        NavGuidanceSnapshot at2s = session.update(detectedRoadEnd[0], detectedRoadEnd[1], detectedRoadEnd[2], 0f, 0.0, true, null, null, null, 3000L);
        assertFalse(at2s.arrivedNow());

        // Still parked at t+3.1s -> finishes arrival cleanly!
        NavGuidanceSnapshot at3s = session.update(detectedRoadEnd[0], detectedRoadEnd[1], detectedRoadEnd[2], 0f, 0.0, true, null, null, null, 4100L);
        assertTrue(at3s.arrivedNow(), "Parking 3s at road end must complete arrival");
        assertEquals(NavStage.ARRIVED, at3s.stage());
    }

    /**
     * Audit Suite #5 (P0-7):
     * Unnamed edge returns empty current road (NEVER trip's first road!) + 0.6s label hysteresis.
     */
    @Test
    void suite5_unnamedEdgeReturnsEmptyCurrentRoadAndHysteresisHoldsFor600ms() {
        // Find a genuinely unnamed drivable edge in realGraph that isn't adjacent to a named edge
        RoadEdge unnamed = null;
        for (RoadEdge e : realGraph.edges()) {
            if (e.passability().isDrivable() && e.nameZh().isBlank() && e.nameEn().isBlank() && e.pointCount() >= 2 && e.lengthM() >= 30.0f) {
                int mid = e.pointCount() / 2;
                var hit = realGraph.findNearestEdge(e.x(mid), e.y(mid), e.z(mid), null, 24.0);
                if (hit != null && hit.edge() != null && hit.edge().bilingualName().isEmpty()) {
                    unnamed = e;
                    break;
                }
            }
        }
        assertNotNull(unnamed, "world2 graph must contain unnamed drivable edges");
        int mid = unnamed.pointCount() / 2;

        // Even with trip instructions that started on "乡山道", actual-edge lookup MUST return ""!
        List<TurnInstruction> fakeInstrs = List.of(
                new TurnInstruction(0, 0, 64, 0, TurnAction.STRAIGHT, "乡山道", "出发", 0.0, 0f)
        );
        String resolved = NavTurnSimplifier.resolveCurrentRoadName(
                realGraph, fakeInstrs, unnamed.x(mid), unnamed.y(mid), unnamed.z(mid), 500.0, true);
        assertEquals("", resolved, "Unnamed edge must return empty road name, never trip's first road");

        // Also check instruction-only fallback never uses fallbackDetail ("经 乡山道") when unnamed
        List<TurnInstruction> unnamedStart = List.of(
                new TurnInstruction(0, 0, 64, 0, TurnAction.STRAIGHT, "", "出发", 0.0, 0f)
        );
        assertEquals("", NavTurnSimplifier.currentRoadAtDistance(unnamedStart, 50.0, "经 乡山道"));

        // 0.6s label hysteresis check
        NavPushReconciler.RoadLabelHysteresis hyst = new NavPushReconciler.RoadLabelHysteresis();
        assertEquals("", hyst.update("乡山道 Shiangsai Drv", 1000L));
        assertEquals("", hyst.update("乡山道 Shiangsai Drv", 1500L), "Must hold previous label before 600ms");
        assertEquals("乡山道 Shiangsai Drv", hyst.update("乡山道 Shiangsai Drv", 1600L), "Must switch at 600ms");
        // Brief 300ms unnamed blip must NOT clear the road name
        assertEquals("乡山道 Shiangsai Drv", hyst.update("", 2000L));
        assertEquals("乡山道 Shiangsai Drv", hyst.update("", 2300L));
        assertEquals("乡山道 Shiangsai Drv", hyst.update("乡山道 Shiangsai Drv", 2400L));
        // Sustained 600ms unnamed stretch clears cleanly to ""
        assertEquals("乡山道 Shiangsai Drv", hyst.update("", 3000L));
        assertEquals("", hyst.update("", 3600L));
    }

    /**
     * Audit Suite #6 (P0-6 + P0-1 + P1-2/3/4/5 + TRAP 4):
     * HUD layout width verification at 1280x720, 960x540, 640x360, and 480x270 in both EN & ZH
     * with ZERO mid-name cuts.
     */
    @Test
    void suite6_hudLayoutAtAllFourResolutionsZeroMidNameCutsAndP0P1Guards() throws Exception {
        // Exact vanilla Minecraft 1.20.1 glyph widths (CJK = 9px, Latin = exact vanilla font table)
        ToIntFunction<String> mcFontWidth = NavAuditVerificationTest::vanillaMcTextWidth;

        int[][] screens = {
                {1280, 720, 2},
                {960, 540, 2},
                {640, 360, 3},
                {480, 270, 4}
        };
        String[] testRoads = {
                "丽乡山径 Leeshiangsai Path",
                "乡山道 Shiangsai Drv",
                "桃深潭道 Dosendae Ave",
                "龙门大道 LongMen Ave.",
                "横断大道 Hengduan Ave"
        };

        // Verify exact audit width formula at 1080p Auto (480x270): 480 - 2*(74+8) = 316px!
        assertEquals(316, NavHudLayout.computeHudMaxWidth(480));
        assertEquals(460, NavHudLayout.computeHudMaxWidth(1280));
        assertEquals(460, NavHudLayout.computeHudMaxWidth(960));
        assertEquals(460, NavHudLayout.computeHudMaxWidth(640));

        for (int[] sc : screens) {
            int sw = sc[0];
            int guiScale = sc[2];
            for (boolean zh : new boolean[]{true, false}) {
                String action = zh ? "右转" : "Turn right";
                String eta = zh ? "约 2分50秒" : "~2m 50s";
                String dist = "1.6 km";
                for (String road : testRoads) {
                    NavHudLayout.StandardLayout layout = NavHudLayout.computeStandardLayout(
                            sw, guiScale, zh, "65m", action, road, eta, dist, mcFontWidth);
                    assertFalse(layout.line2Road().truncated(),
                            String.format("Road '%s' must NOT be truncated at %dx%d (scale %d, zh=%s), got '%s' (infoMaxW=%d)",
                                    road, sw, sc[1], guiScale, zh, layout.line2Road().text(), layout.infoMaxW()));
                    assertFalse(layout.line2Road().text().contains("…"),
                            "No mid-word ellipsis allowed on road name: " + layout.line2Road().text());
                    assertTrue(NavHudLayout.scaledWidth(mcFontWidth, layout.line2Road().text(), layout.line2Road().scale())
                            <= layout.infoMaxW(), "Fitted road must strictly fit within infoMaxW");
                    // Verify device-pixel scale snapping (scale * guiScale is an integer!)
                    double snappedCheck = layout.line2Road().scale() * guiScale;
                    assertEquals(Math.round(snappedCheck), snappedCheck, 1e-3,
                            "Scale must snap to whole device pixels");
                }
            }
        }

        // P0-1: Virtual 3D entity removal filter (removes chevrons & turn billboards, KEEPS all 5 beacons!)
        assertTrue(NavTextFormatter.shouldRemoveVirtual3dEntity("❯"));
        assertTrue(NavTextFormatter.shouldRemoveVirtual3dEntity("❯❯"));
        assertTrue(NavTextFormatter.shouldRemoveVirtual3dEntity("↖ 6m 稍向左转 · 乡山道"));
        assertFalse(NavTextFormatter.shouldRemoveVirtual3dEntity("由此进站 · 鲤城站 B1口"));
        assertFalse(NavTextFormatter.shouldRemoveVirtual3dEntity("候车站台 · 14号线"));
        assertFalse(NavTextFormatter.shouldRemoveVirtual3dEntity("下车出站 · 心湖站 A1口"));
        assertFalse(NavTextFormatter.shouldRemoveVirtual3dEntity("目的地 · 桃深潭站"));
        assertFalse(NavTextFormatter.shouldRemoveVirtual3dEntity("▼"));

        // P1-2: Speed-adaptive thresholds
        assertEquals(120.0, NavSession.approachThresholdM(5.0), 0.01);
        assertEquals(240.0, NavSession.approachThresholdM(20.0), 0.01);
        assertEquals(300.0, NavSession.approachThresholdM(30.0), 0.01);
        assertEquals(35.0, NavSession.amberThresholdM(5.0), 0.01);
        assertEquals(100.0, NavSession.amberThresholdM(20.0), 0.01);
        assertEquals(110.0, NavSession.amberThresholdM(30.0), 0.01);

        // P1-5: Mini-map zoom fits upcoming turn within viewport & time smoothing is FPS-independent
        float ppmNormal = NavMiniMapProjection.adaptivePixelsPerMeter(15.0, 116f, -1.0);
        float ppmTurn = NavMiniMapProjection.adaptivePixelsPerMeter(15.0, 116f, 150.0);
        assertTrue(ppmTurn < ppmNormal, "Upcoming 150m turn must zoom out mini-map so turn fits in view");
        assertTrue(NavMiniMapProjection.timeSmoothAlpha(1.0 / 30.0) > NavMiniMapProjection.timeSmoothAlpha(1.0 / 180.0));

        // P1-9: Server Chinese re-plan failure chat detection
        assertTrue(NavTextFormatter.isServerReplanFailureChat("⚠ 暂时无法规划前往「桃深潭站」的路线，请调整出行方式或避让偏好后重试。"));
        assertFalse(NavTextFormatter.isServerReplanFailureChat("<Player> hello world"));

        // TRAP 4: Lang files must rename "本地缓存 / Local Cache" -> "离线地图 / Offline maps" with zero dev jargon
        String enLang = Files.readString(Path.of("src/main/resources/assets/frankrail_nav/lang/en_us.json"), StandardCharsets.UTF_8);
        String zhLang = Files.readString(Path.of("src/main/resources/assets/frankrail_nav/lang/zh_cn.json"), StandardCharsets.UTF_8);
        assertTrue(enLang.contains("Offline maps"), "en_us.json must use 'Offline maps'");
        assertFalse(enLang.contains("Local Cache"), "en_us.json must not contain 'Local Cache'");
        assertTrue(zhLang.contains("离线地图"), "zh_cn.json must use '离线地图'");
        assertFalse(zhLang.contains("本地缓存"), "zh_cn.json must not contain '本地缓存'");
    }

    /** Exact vanilla Minecraft 1.20.1 character width approximation (CJK = 9px, ASCII per default.json). */
    private static int vanillaMcTextWidth(String s) {
        if (s == null || s.isEmpty()) return 0;
        int w = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x3000) {
                w += 9;
            } else if (c == 'i' || c == '!' || c == '.' || c == ',' || c == ':' || c == ';' || c == '|') {
                w += 2;
            } else if (c == 'l' || c == '\'' || c == '·') {
                w += 3;
            } else if (c == ' ' || c == 't' || c == 'I' || c == '[' || c == ']') {
                w += 4;
            } else if (c == 'f' || c == 'k' || c == '(' || c == ')' || c == '<' || c == '>') {
                w += 5;
            } else if (c == '~' || c == '@') {
                w += 7;
            } else {
                w += 6;
            }
        }
        return w;
    }
}
