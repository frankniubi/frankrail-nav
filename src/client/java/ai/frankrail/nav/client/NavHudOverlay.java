package ai.frankrail.nav.client;

import ai.frankrail.nav.client.hud.PlatePainter;
import ai.frankrail.nav.client.hud.PlatformSignHud;
import ai.frankrail.nav.client.hud.StripMapHud;
import ai.frankrail.nav.core.FareControl;
import ai.frankrail.nav.core.HudStyle;
import ai.frankrail.nav.core.NavHudLayout;
import ai.frankrail.nav.core.NavLeg;
import ai.frankrail.nav.core.NavRoute;
import ai.frankrail.nav.core.NavSession;
import ai.frankrail.nav.core.NavStage;
import ai.frankrail.nav.core.NavTextFormatter;
import ai.frankrail.nav.core.NavTurnSimplifier;
import ai.frankrail.nav.core.PlatformGuidanceInfo;
import ai.frankrail.nav.core.StationExit;
import ai.frankrail.nav.core.TurnAction;
import ai.frankrail.nav.core.TurnInstruction;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.text.Text;

import java.util.List;

/**
 * Top-Center Navigation HUD rendered via {@code HudRenderCallback}.
 *
 * <p>P0-6 clean 2-line Standard layout:
 * <pre>
 * [36px badge / 32px icon]  65m  Turn right                 ~2m 50s
 *                           乡山道 Shiangsai Drv              1.6 km
 * </pre>
 *
 * <p>Uses 100% pure {@link DrawContext} primitives with ZERO raw {@code RenderSystem} or {@code GL11}
 * state manipulation (Sodium, Iris, ImmediatelyFast, and VulkanMod safe).
 */
public final class NavHudOverlay {

    private static final int CARD_BG = 0xEE0C131E;
    private static final int SUB_BG = 0xDC0F1724;
    private static final int COLOR_CRUISE = 0xFF10B981;
    private static final int COLOR_TURN_AMBER = 0xFFF59E0B;
    private static final int COLOR_WALK_BLUE = 0xFF38BDF8;
    private static final int COLOR_TRANSIT_DEFAULT = 0xFF00A878;
    private static final int COLOR_PAUSED_BORDER = 0x9994A3B8;
    private static final int COLOR_DIVIDER = 0x4094A3B8;
    private static final int MTR_AMBER_BG = 0xFFFFFBEB;
    private static final int MTR_AMBER_BORDER = 0xFFD97706;
    private static final int MTR_AMBER_TEXT = 0xFF92400E;

    private static long hudShowStartNs = 0L;
    private static boolean wasVisible = false;
    private static volatile int lastBottomY = 0;

    private NavHudOverlay() {}

    public static int lastRenderedBottomY() {
        return lastBottomY;
    }

    public static void render(DrawContext ctx, float tickDelta) {
        boolean drewCard = false;
        try {
            MinecraftClient mc = MinecraftClient.getInstance();
            if (mc == null || mc.player == null || mc.world == null || mc.options.hudHidden) {
                lastBottomY = 0;
                return;
            }
            if (mc.currentScreen instanceof NavMainScreen) {
                lastBottomY = 0;
                return;
            }

            ClientNavState state = ClientNavState.get();
            ClientNavState.HudViewModel vm = state.buildHudViewModel(mc, tickDelta);
            boolean shouldShow = vm.showArrivalBanner() || vm.active() || vm.hasToast();

            if (!shouldShow) {
                wasVisible = false;
                lastBottomY = 0;
                return;
            }
            long nowNs = System.nanoTime();
            if (!wasVisible) {
                wasVisible = true;
                hudShowStartNs = nowNs;
            }

            float slideT = NavDrawUtil.easeOutCubic((nowNs - hudShowStartNs) / 180_000_000.0f);
            int slideOffsetY = Math.round((1.0f - slideT) * -10.0f);

            TextRenderer tr = mc.textRenderer;
            int sw = ctx.getScaledWindowWidth();
            double guiScale = NavDrawUtil.guiScale();
            int cx = sw / 2;
            int topY = 8 + slideOffsetY;

            // P0-6: Safe horizontal width = min(460, sw - 2 * (minimapWidth + 8))
            int maxSafeWidth = NavHudLayout.computeHudMaxWidth(sw);
            int nextY = topY;

            // When riding ON_BOARD with Top Horizontal Strip Map enabled, MtrStripMapRenderer owns the fused
            // HK MTR top strip map + docked transfer/alight bar so there is ZERO duplication or overlap!
            boolean fusedWithTopStrip = MtrStripMapRenderer.shouldFuseWithTopNavHud(state);

            if (vm.showArrivalBanner()) {
                nextY = renderArrivalBanner(ctx, tr, cx, topY, Math.min(390, maxSafeWidth), guiScale, vm);
            } else if (vm.active() && vm.paused()) {
                nextY = renderPausedCapsule(ctx, tr, cx, topY, Math.min(390, maxSafeWidth), guiScale, vm);
            } else if (vm.active() && fusedWithTopStrip) {
                int stripBottom = StripMapHud.bottom();
                nextY = stripBottom > 0 ? stripBottom : topY;
            } else if (vm.active()) {
                HudStyle style = vm.hudStyle() == null ? HudStyle.STANDARD : vm.hudStyle();
                if (shouldUseMtrPlatformGuidanceCard(vm)) {
                    drewCard = true;
                    nextY = renderPlatformGuidanceHud(ctx, tr, cx, 8, vm);
                } else {
                    nextY = switch (style) {
                        case MINIMAL -> renderMinimalHud(ctx, tr, cx, topY, Math.min(380, maxSafeWidth), guiScale, vm);
                        case STANDARD -> renderStandardHud(ctx, tr, cx, topY, maxSafeWidth, guiScale, vm, false);
                        case FULL -> renderStandardHud(ctx, tr, cx, topY, Math.min(480, Math.max(maxSafeWidth, sw - 164)), guiScale, vm, true);
                    };
                }
            }

            if (vm.hasToast()) {
                renderToastPill(ctx, tr, cx, nextY + 4, Math.min(360, maxSafeWidth), vm.toastText(), vm.toastAccentColor());
                nextY += 20;
            }
            lastBottomY = nextY;
        } finally {
            PlatformSignHud.releaseUnused(
                    PlatformBeaconRenderer.drewSignThisFrame(),
                    PlatformBeaconRenderer.drewPointerThisFrame(),
                    drewCard
            );
        }
    }

    private static boolean shouldUseMtrPlatformGuidanceCard(ClientNavState.HudViewModel vm) {
        if (vm == null || vm.platformGuidance() == null) {
            return false;
        }
        NavStage stage = vm.stage();
        PlatformGuidanceInfo pg = vm.platformGuidance();
        if (stage == NavStage.WAITING_PLATFORM) {
            return true;
        }
        return stage == NavStage.ENTERING_STATION && (pg.insideStation() || pg.isTransfer());
    }

    /**
     * Hanging-sign black Platform Guidance card via {@link PlatformSignHud#card}.
     */
    private static int renderPlatformGuidanceHud(
            DrawContext ctx, TextRenderer tr, int cx, int y, ClientNavState.HudViewModel vm
    ) {
        PlatformGuidanceInfo pg = vm.platformGuidance();
        ClientNavState state = ClientNavState.get();
        int lineColor = NavDrawUtil.ensureOpaqueRgb(
                pg.lineColorRgb() != 0 ? pg.lineColorRgb() : vm.lineColorRgb(), COLOR_TRANSIT_DEFAULT) & 0xFFFFFF;

        String pNum = pg.platformName();
        if (pNum.isEmpty() && pg.platformId() != 0L) {
            MtrClientTelemetryBridge.LivePlatformInfo live = MtrClientTelemetryBridge.lookupPlatform(pg.platformId());
            if (live != null) {
                pNum = live.platformName();
            }
        }

        var mode = vm.activeTransitLeg() != null ? vm.activeTransitLeg().transitMode() : null;
        String rawLine = !pg.routeNameZh().isEmpty()
                ? state.bilingualLookup().formatTransitLine(pg.routeNameZh(), mode, false)
                : pg.routeNumber();
        String[] line = MtrStripMapModel.splitMtrBilingual(rawLine);

        String rawTerm = pg.terminusNameZh().isEmpty()
                ? ""
                : state.bilingualLookup().formatPlace(pg.terminusNameZh(), false);
        String[] term = MtrStripMapModel.splitMtrBilingual(rawTerm);

        PlatePainter.Step step = vm.stage() == NavStage.WAITING_PLATFORM
                ? PlatePainter.Step.WAIT
                : (pg.isTransfer() ? PlatePainter.Step.CHANGE : PlatePainter.Step.GO);

        PlatePainter.Info info = new PlatePainter.Info(
                pNum,
                line[0],
                line[1],
                term[0],
                term[1],
                lineColor,
                pg.playerDy(),
                Math.max(0.0, pg.dist3dM()),
                pg.nextTrainEtaSec()
        );

        int bottomY = PlatformSignHud.card(
                ctx,
                y,
                info,
                step,
                (int) Math.max(0L, Math.round(vm.remainingSec())),
                Math.max(0.0, vm.remainingDistanceM()),
                NavDrawUtil.isChineseLocale(),
                state.stripMapTransparency()
        );
        if (vm.showKeyHints() && bottomY > y) {
            bottomY = renderKeycapHintRow(ctx, tr, cx, bottomY + 3, vm.totalCandidates() > 1);
        }
        return bottomY;
    }

    // ---- Arrival Banner (3-second auto-dismiss) ----

    private static int renderArrivalBanner(DrawContext ctx, TextRenderer tr, int cx, int y, int maxW,
                                           double guiScale, ClientNavState.HudViewModel vm) {
        String title = Text.translatable("hud.frankrail_nav.arrived", vm.arrivalDestName()).getString();
        String sub = Text.translatable("hud.frankrail_nav.arrived_sub").getString();
        float titleScale = NavHudLayout.snapScale(1.25f, guiScale);
        float subScale = 1.0f;
        int titleW = NavDrawUtil.scaledWidth(tr, title, titleScale);
        int subW = NavDrawUtil.scaledWidth(tr, sub, subScale);
        int w = Math.max(220, Math.min(maxW, Math.max(titleW, subW) + 58));
        int h = 44;
        int x = cx - w / 2;

        NavDrawUtil.fillRoundedPanel(ctx, x, y, w, h, 0xEC09201A, 0xEE10B981);
        NavDrawUtil.fillRoundedPanel(ctx, x + 6, y + 6, 30, 30, 0xFF10B981, 0x55FFFFFF);
        NavManeuverIcons.drawManeuverIcon(ctx, NavStage.ARRIVED, TurnAction.ARRIVE, x + 8, y + 8, 26,
                NavDrawUtil.contrastingTextColor(0xFF10B981));

        int textX = x + 42;
        int textMaxW = w - 50;
        NavDrawUtil.drawScaledText(ctx, tr, NavDrawUtil.trimToWidthScaled(tr, title, textMaxW, titleScale),
                textX, y + 7, titleScale, 0xFF6EE7B7);
        NavDrawUtil.drawScaledText(ctx, tr, NavDrawUtil.trimToWidthScaled(tr, sub, textMaxW, subScale),
                textX, y + 25, subScale, 0xFFCBD5E1);

        int barW = Math.max(0, Math.round((w - 8) * Math.max(0.0f, Math.min(1.0f, vm.arrivalProgress()))));
        ctx.fill(x + 4, y + h - 3, x + w - 4, y + h - 1, 0x3310B981);
        if (barW > 0) {
            ctx.fill(x + 4, y + h - 3, x + 4 + barW, y + h - 1, 0xFF34D399);
        }
        return y + h;
    }

    // ---- Compact Paused Capsule ----

    private static int renderPausedCapsule(DrawContext ctx, TextRenderer tr, int cx, int y, int maxW,
                                           double guiScale, ClientNavState.HudViewModel vm) {
        String title = Text.translatable("hud.frankrail_nav.paused_title",
                vm.destName().isEmpty() ? "—" : vm.destName()).getString();
        String hint = Text.translatable("hud.frankrail_nav.paused_hint",
                NavKeybinds.togglePauseLabel(), NavKeybinds.stopNavLabel()).getString();

        float titleScale = NavHudLayout.snapScale(1.2f, guiScale);
        int titleW = NavDrawUtil.scaledWidth(tr, title, titleScale);
        int hintW = tr.getWidth(hint);
        int contentW = Math.max(titleW, hintW) + 42;
        int w = Math.max(210, Math.min(maxW, contentW));
        int h = 36;
        int x = cx - w / 2;

        NavDrawUtil.fillRoundedPanel(ctx, x, y, w, h, 0xE0111B2B, COLOR_PAUSED_BORDER);
        NavDrawUtil.fillRoundedPanel(ctx, x + 7, y + 7, 22, 22, 0xFF334155, 0x6694A3B8);
        NavManeuverIcons.drawPauseIcon(ctx, x + 10, y + 10, 16, 0xFFE2E8F0);

        int tx = x + 35;
        int maxTW = w - 42;
        NavDrawUtil.drawScaledText(ctx, tr, NavDrawUtil.trimToWidthScaled(tr, title, maxTW, titleScale),
                tx, y + 6, titleScale, 0xFFE2E8F0);
        ctx.drawTextWithShadow(tr, NavDrawUtil.trimToWidth(tr, hint, maxTW), tx, y + 22, 0xFF94A3B8);
        return y + h;
    }

    // ---- Minimal Style (极简观光) ----

    private static int renderMinimalHud(DrawContext ctx, TextRenderer tr, int cx, int y, int maxW,
                                        double guiScale, ClientNavState.HudViewModel vm) {
        int accent = resolveAccentColor(vm);
        boolean zh = NavDrawUtil.isChineseLocale();
        String primary = vm.primaryText();
        String meta = NavDrawUtil.formatDistance(NavTextFormatter.roundDisplayDistanceM(vm.remainingDistanceM()))
                + " · " + Text.translatable("hud.frankrail_nav.eta_prefix", NavDrawUtil.formatDuration(vm.remainingSec())).getString();

        float minPrimaryScale = NavHudLayout.snapScale(1.25f, guiScale);
        float metaScale = 1.0f;
        int metaW = NavDrawUtil.scaledWidth(tr, meta, metaScale);
        int primW = NavDrawUtil.scaledWidth(tr, primary, minPrimaryScale);
        int desiredW = 36 + primW + 16 + metaW + 14;
        int w = Math.max(216, Math.min(maxW, desiredW));
        int h = 30;
        int x = cx - w / 2;

        NavDrawUtil.fillRoundedPanel(ctx, x, y, w, h, 0xE60C131E, NavDrawUtil.withAlpha(accent, 185));
        NavDrawUtil.fillRoundedPanel(ctx, x + 4, y + 4, 22, 22, accent, 0x44FFFFFF);
        NavManeuverIcons.drawManeuverIcon(ctx, vm.stage(), vm.displayIconAction(), x + 6, y + 6, 18,
                NavDrawUtil.contrastingTextColor(accent));

        int metaX = x + w - metaW - 8;
        int primMaxW = Math.max(50, metaX - (x + 32) - 8);
        NavHudLayout.FittedText fit = NavHudLayout.fitLine2RoadName(primary, primMaxW, guiScale, zh, tr::getWidth);
        NavDrawUtil.drawScaledText(ctx, tr, fit.text(), x + 32, y + 10, Math.min(minPrimaryScale, fit.scale()), 0xFFFFFFFF);
        NavDrawUtil.drawScaledText(ctx, tr, meta, metaX, y + 11, metaScale, 0xFF6EE7B7);
        return y + h;
    }

    // ---- Standard & Full Styles (P0-6 Clean 2-Line Layout) ----

    private static int renderStandardHud(DrawContext ctx, TextRenderer tr, int cx, int y, int maxW,
                                         double guiScale, ClientNavState.HudViewModel vm, boolean fullMode) {
        int accent = resolveAccentColor(vm);
        boolean zh = NavDrawUtil.isChineseLocale();
        boolean isOnBoard = vm.stage() == NavStage.ON_BOARD;
        // Suppress redundant embedded stop bar whenever the HK MTR Dynamic Route Strip Map is visible!
        boolean stripActive = MtrStripMapRenderer.isActiveForHud(ClientNavState.get());
        boolean hasStopsBar = isOnBoard && !stripActive && vm.onBoardStops() != null && !vm.onBoardStops().isEmpty();

        // Build structured Line 1 (distance + action) & Line 2 (road name / hint alone)
        TwoLineContent content = buildTwoLineContent(vm, zh);

        String etaText = Text.translatable("hud.frankrail_nav.eta_prefix",
                NavDrawUtil.formatDuration(vm.remainingSec())).getString();
        String remDistText = NavDrawUtil.formatDistance(
                NavTextFormatter.roundDisplayDistanceM(vm.remainingDistanceM()));

        NavHudLayout.StandardLayout layout = NavHudLayout.computeStandardLayout(
                ctx.getScaledWindowWidth(), guiScale, zh,
                content.line1Dist, content.line1Action, content.line2Road,
                etaText, remDistText, tr::getWidth
        );

        int w = Math.min(maxW, layout.hudWidth());
        int baseH = 52;
        int extraOnBoardH = hasStopsBar ? 20 : 0;
        int totalH = baseH + extraOnBoardH;
        int x = cx - w / 2;

        // Card backdrop & accent border
        NavDrawUtil.fillRoundedPanel(ctx, x, y, w, totalH, CARD_BG, NavDrawUtil.withAlpha(accent, 200));
        if (isTransitStage(vm.stage())) {
            ctx.fill(x + 1, y + 2, x + 4, y + totalH - 2, accent);
        }

        // Left Maneuver Badge: 36x36 holding 32x32 icon with contrasting dark/light ink (P1-3)
        int badgeX = x + (isTransitStage(vm.stage()) ? 8 : 7);
        int badgeY = y + (baseH - NavHudLayout.BADGE_SIZE) / 2;
        NavDrawUtil.fillRoundedPanel(ctx, badgeX, badgeY, NavHudLayout.BADGE_SIZE, NavHudLayout.BADGE_SIZE,
                accent, 0x44FFFFFF);
        int iconColor = NavDrawUtil.contrastingTextColor(accent);
        NavManeuverIcons.drawManeuverIcon(ctx, vm.stage(), vm.displayIconAction(),
                badgeX + 2, badgeY + 2, NavHudLayout.ICON_SIZE, iconColor);

        // Right Meta Column (~60px): ETA & remaining distance ONLY (no permanent key hints!)
        int rightColW = layout.rightColW();
        int dividerX = x + w - rightColW - 8;
        ctx.fill(dividerX, y + 7, dividerX + 1, y + baseH - 7, COLOR_DIVIDER);

        int rightEdge = x + w - 7;
        float rightScale = NavHudLayout.snapScale(1.0f, guiScale);
        String trimEta = NavDrawUtil.trimToWidthScaled(tr, layout.rightEta(), rightColW, rightScale);
        String trimRem = NavDrawUtil.trimToWidthScaled(tr, layout.rightDist(), rightColW, rightScale);
        NavDrawUtil.drawScaledText(ctx, tr, trimEta,
                rightEdge - NavDrawUtil.scaledWidth(tr, trimEta, rightScale), y + 11, rightScale, 0xFF34D399);
        NavDrawUtil.drawScaledText(ctx, tr, trimRem,
                rightEdge - NavDrawUtil.scaledWidth(tr, trimRem, rightScale), y + 29, rightScale, 0xFF94A3B8);

        // Center 2-Line Area
        int infoX = badgeX + NavHudLayout.BADGE_SIZE + 8;
        int infoMaxW = Math.max(80, dividerX - infoX - 6);

        // Line 1: big Distance (1.6x) + Action (1.25x)
        int curX = infoX;
        if (!layout.line1Distance().isEmpty()) {
            int distColor = (accent == COLOR_TURN_AMBER) ? 0xFFFDE68A : 0xFFFFFFFF;
            NavDrawUtil.drawScaledText(ctx, tr, layout.line1Distance(), curX, y + 8, layout.line1DistScale(), distColor);
            curX += NavDrawUtil.scaledWidth(tr, layout.line1Distance(), layout.line1DistScale()) + 7;
        }
        if (!layout.line1Action().isEmpty()) {
            int actY = layout.line1Distance().isEmpty() ? (y + 10) : (y + 11);
            NavDrawUtil.drawScaledText(ctx, tr, layout.line1Action(), curX, actY, layout.line1ActionScale(), 0xFFF1F5F9);
        }

        // Line 2: optional transit line chip + Road name / hint ALONE (1.25x -> 1.0x -> single-language, NEVER mid-word cut)
        int secX = infoX;
        int secAvailW = infoMaxW;
        if (vm.transitLineChip() != null && !vm.transitLineChip().isBlank()) {
            int chipColor = NavDrawUtil.ensureOpaqueRgb(vm.lineColorRgb(), COLOR_TRANSIT_DEFAULT);
            String chipTxt = NavDrawUtil.trimToWidth(tr, vm.transitLineChip(), Math.min(86, infoMaxW / 2));
            int chipW = NavDrawUtil.drawBadgePill(ctx, tr, secX, y + 31, chipTxt, chipColor,
                    NavDrawUtil.contrastingTextColor(chipColor));
            secX += chipW + 6;
            secAvailW = Math.max(24, infoMaxW - chipW - 6);
        }
        if (!content.line2Road.isEmpty()) {
            NavHudLayout.FittedText fitted = (secAvailW == infoMaxW)
                    ? layout.line2Road()
                    : NavHudLayout.fitLine2RoadName(content.line2Road, secAvailW, guiScale, zh, tr::getWidth);
            int l2Color = content.line2AccentColor != 0 ? content.line2AccentColor : 0xFFE2E8F0;
            NavDrawUtil.drawScaledText(ctx, tr, fitted.text(), secX, y + 32, fitted.scale(), l2Color);
        }

        // On-board Stage 4: Stop Countdown Bar (when Strip Map is off/unavailable)
        if (hasStopsBar) {
            renderOnBoardStopBar(ctx, tr, x + 8, y + baseH + 2, w - 16, accent, vm);
        }

        int bottomY = y + totalH;

        // 1-stop-before-transfer amber preview banner under top Nav HUD when the strip map is hidden
        if (isOnBoard && !stripActive && vm.platformGuidance() != null && vm.platformGuidance().hasNextTransferPreview()) {
            PlatformGuidanceInfo pg = vm.platformGuidance();
            String trPlat = pg.nextTransferPlatformName().isEmpty() ? "—" : pg.nextTransferPlatformName();
            String trTerm = pg.nextTransferTerminus().isEmpty()
                    ? "—"
                    : ClientNavState.get().bilingualLookup().formatPlace(pg.nextTransferTerminus(), zh);
            String trMsg = zh
                    ? ("下站换乘 · 前往 " + trPlat + "号月台 · " + pg.nextTransferRouteName() + "（往 " + trTerm + "）")
                    : ("Next stop transfer · Plat " + trPlat + " · " + pg.nextTransferRouteName() + " (to " + trTerm + ")");
            bottomY = renderTransferPreviewBar(ctx, tr, cx, bottomY + 3, Math.min(w, 380), trMsg);
        }

        // P1-2: Short follow-up turn pill ("随后左转" / "then turn left" when following turn is < 80m away)
        if (!fullMode && vm.followingShortTurnHint() != null && !vm.followingShortTurnHint().isBlank()) {
            bottomY = renderFollowUpPill(ctx, tr, cx, bottomY + 3, Math.min(w - 16, 260), vm.followingShortTurnHint());
        }

        // FULL Style: Next maneuver preview pill + multi-leg progress bar
        if (fullMode) {
            bottomY = renderFullModeExtension(ctx, tr, cx, bottomY + 3, w, vm);
        }

        // P0-6: Separate keycap row visible for 8s after start / resume / route switch
        if (vm.showKeyHints()) {
            bottomY = renderKeycapHintRow(ctx, tr, cx, bottomY + 3, vm.totalCandidates() > 1);
        }

        return bottomY;
    }

    private record TwoLineContent(String line1Dist, String line1Action, String line2Road, int line2AccentColor) {}

    private static TwoLineContent buildTwoLineContent(ClientNavState.HudViewModel vm, boolean zh) {
        NavStage stage = vm.stage();
        TurnAction action = vm.action();
        String raw = vm.rawPrimaryZh() == null ? "" : vm.rawPrimaryZh();

        // Wrong way
        if (action == TurnAction.U_TURN && raw.contains("方向相反")) {
            return new TwoLineContent(
                    "",
                    zh ? "行驶方向相反 · 请掉头" : "Wrong way · Make a U-turn",
                    vm.secondaryText(),
                    0xFFFCA5A5
            );
        }

        // P0-8: Road-end walking arrival prompt
        if (vm.atRoadEnd() || raw.startsWith("车行道到此为止")) {
            String walkDist = NavDrawUtil.formatDistance(NavTextFormatter.roundDisplayDistanceM(vm.distToNextTurnM()));
            return new TwoLineContent(
                    walkDist,
                    zh ? "车行道到此为止" : "Road ends here",
                    zh ? ("步行 " + walkDist + " 到 " + vm.destName()) : ("Walk " + walkDist + " to " + vm.destName()),
                    0xFF7DD3FC
            );
        }

        // P0-6 Station entry prompt: exit code first on line 1, gate/card + platform preview on line 2
        if (stage == NavStage.ENTERING_STATION) {
            NavLeg tLeg = vm.activeTransitLeg();
            StationExit entryEx = tLeg != null ? tLeg.entryExit() : null;
            String exitHeader = entryEx != null
                    ? ClientNavState.get().bilingualLookup().formatStationExitCodeFirst(entryEx, zh)
                    : vm.primaryText();
            FareControl fc = entryEx != null ? entryEx.fareControl() : FareControl.GATELESS;
            PlatformGuidanceInfo pg = vm.platformGuidance();
            String platPreview = "";
            if (pg != null && !pg.platformName().isEmpty()) {
                String pLbl = zh ? pg.displayPlatformZh() : pg.displayPlatformEn();
                String rLbl = pg.routeNameZh().isEmpty() ? "" : ClientNavState.get().bilingualLookup().formatPlace(pg.routeNameZh(), zh);
                String tLbl = pg.terminusNameZh().isEmpty() ? "" : ClientNavState.get().bilingualLookup().formatPlace(pg.terminusNameZh(), zh);
                if (zh) {
                    platPreview = "进站前往 " + pLbl + (rLbl.isEmpty() ? "" : (" · " + rLbl)) + (tLbl.isEmpty() ? "" : ("（往 " + tLbl + "）"));
                } else {
                    platPreview = "To " + pLbl + (rLbl.isEmpty() ? "" : (" · " + rLbl)) + (tLbl.isEmpty() ? "" : (" (" + tLbl + ")"));
                }
            }
            String gateHint;
            if (zh) {
                String tail = !platPreview.isEmpty() ? platPreview : vm.secondaryText();
                gateHint = switch (fc) {
                    case GATED -> "刷卡过闸进站 · " + tail;
                    case VALIDATOR_ONLY -> "刷卡器打卡进站 · " + tail;
                    case GATELESS -> "免闸机直接进站 · " + tail;
                };
            } else {
                String base = switch (fc) {
                    case GATED -> "Tap card at gates";
                    case VALIDATOR_ONLY -> "Tap card at validator";
                    case GATELESS -> "Direct entry (no gates)";
                };
                gateHint = !platPreview.isEmpty() ? (base + " · " + platPreview) : base;
            }
            return new TwoLineContent("", exitHeader, gateHint, 0xFFCBD5E1);
        }

        if (stage == NavStage.WAITING_PLATFORM || stage == NavStage.ON_BOARD) {
            return new TwoLineContent("", vm.primaryText(), vm.secondaryText(), 0xFFCBD5E1);
        }

        // Road stages (Driving / Walking)
        double roundedDist = NavTextFormatter.roundDisplayDistanceM(vm.distToNextTurnM());
        String distStr = roundedDist >= 1.0 ? NavDrawUtil.formatDistance(roundedDist) : "";

        // P0-3 Station approach / Arrival on road
        if (action == TurnAction.ARRIVE) {
            if (vm.secondaryText() != null && (vm.secondaryText().startsWith("随后乘坐") || vm.secondaryText().startsWith("Then take"))) {
                // Station approach leg
                String exitPart = vm.primaryText();
                int idxDot = exitPart.indexOf(" · ");
                if (!zh && idxDot > 0) {
                    exitPart = exitPart.substring(idxDot + 3).trim();
                } else if (zh && exitPart.contains("到达 ")) {
                    exitPart = exitPart.substring(exitPart.indexOf("到达 ") + 3).trim();
                }
                return new TwoLineContent(
                        distStr,
                        exitPart,
                        vm.secondaryText(),
                        0xFF6EE7B7
                );
            }
            String arriveVerb = roundedDist <= 60.0
                    ? (zh ? "即将到达" : "Arriving")
                    : (zh ? "到达" : "Arrive");
            return new TwoLineContent(distStr, arriveVerb, vm.destName(), 0xFF6EE7B7);
        }

        // Straight continuation (> approach window)
        if (action == TurnAction.STRAIGHT) {
            TurnInstruction nt = vm.nextTurn();
            // P1-2: When next turn is within 600m, show next turn's action + target road!
            if (nt != null && nt.action() != TurnAction.STRAIGHT && nt.action() != TurnAction.ARRIVE
                    && vm.distToNextTurnM() <= 600.0) {
                String targetRoad = NavTurnSimplifier.isPlaceholderOrBlank(nt.roadOrTargetZh())
                        ? ""
                        : ClientNavState.get().formatPlaceForDisplay(nt.roadOrTargetZh());
                String verb = nt.action() == TurnAction.TUNNEL_DOWN && !targetRoad.isEmpty()
                        ? (zh ? "进入" : "Enter")
                        : nt.action().label(zh);
                String l2 = !targetRoad.isEmpty() ? targetRoad : vm.secondaryText();
                return new TwoLineContent(distStr, verb, l2, 0xFFE2E8F0);
            }
            // Far straight: extract current road name for Line 2 (or secondary if unnamed)
            String l2 = vm.secondaryText();
            if (raw.startsWith("沿 ") && raw.contains(" 直行")) {
                String roadRaw = raw.substring(2, raw.indexOf(" 直行")).trim();
                if (!NavTurnSimplifier.isPlaceholderOrBlank(roadRaw)) {
                    l2 = ClientNavState.get().bilingualLookup().enrichRoadName(roadRaw);
                }
            }
            return new TwoLineContent(distStr, zh ? "直行" : "Continue", l2, 0xFFE2E8F0);
        }

        // Active Turn (LEFT / RIGHT / SLIGHT / SHARP / U_TURN / RAMP_UP / TUNNEL_DOWN)
        String targetRoad = "";
        TurnInstruction nt = vm.nextTurn();
        if (nt != null && !NavTurnSimplifier.isPlaceholderOrBlank(nt.roadOrTargetZh())) {
            targetRoad = ClientNavState.get().formatPlaceForDisplay(nt.roadOrTargetZh());
        } else {
            int dot = vm.primaryText().indexOf(" · ");
            if (dot > 0) {
                targetRoad = vm.primaryText().substring(dot + 3).trim();
            } else {
                int arr = vm.primaryText().indexOf(" → ");
                if (arr > 0) {
                    targetRoad = vm.primaryText().substring(arr + 3).trim();
                }
            }
        }
        String actVerb;
        if (action == TurnAction.TUNNEL_DOWN && !targetRoad.isEmpty()) {
            actVerb = zh ? "进入" : "Enter";
        } else if (roundedDist <= 8.0) {
            actVerb = zh ? ("立即" + action.labelZh()) : (action.labelEn() + " now");
            distStr = "";
        } else {
            actVerb = action.label(zh);
        }
        String line2 = !targetRoad.isEmpty() ? targetRoad : vm.secondaryText();
        return new TwoLineContent(distStr, actVerb, line2, 0xFFF8FAFC);
    }

    private static int renderKeycapHintRow(DrawContext ctx, TextRenderer tr, int cx, int y, boolean hasAlternates) {
        String p = Text.translatable("hud.frankrail_nav.key_pause", NavKeybinds.togglePauseLabel()).getString();
        String s = Text.translatable("hud.frankrail_nav.key_stop", NavKeybinds.stopNavLabel()).getString();
        String sw = hasAlternates
                ? Text.translatable("hud.frankrail_nav.key_switch", NavKeybinds.switchRouteLabel()).getString()
                : "";

        int h = 14;
        int gap = 5;
        int pw = tr.getWidth(p) + 10;
        int swW = hasAlternates ? (tr.getWidth(sw) + 10) : 0;
        int stopW = tr.getWidth(s) + 10;
        int totalW = pw + stopW + gap + (hasAlternates ? (swW + gap) : 0);

        int curX = cx - totalW / 2;
        curX += NavDrawUtil.drawBorderedPill(ctx, tr, curX, y, h, p, 0xD4111B2B, 0x6694A3B8, 0xFFCBD5E1) + gap;
        if (hasAlternates) {
            curX += NavDrawUtil.drawBorderedPill(ctx, tr, curX, y, h, sw, 0xD4111B2B, 0x6638BDF8, 0xFF7DD3FC) + gap;
        }
        NavDrawUtil.drawBorderedPill(ctx, tr, curX, y, h, s, 0xD4111B2B, 0x66F87171, 0xFFFCA5A5);
        return y + h;
    }

    private static int renderFollowUpPill(DrawContext ctx, TextRenderer tr, int cx, int y, int maxW, String hint) {
        String clean = NavDrawUtil.trimToWidth(tr, hint, maxW - 14);
        int w = Math.min(maxW, tr.getWidth(clean) + 16);
        int h = 14;
        int x = cx - w / 2;
        NavDrawUtil.fillRoundedPanel(ctx, x, y, w, h, SUB_BG, 0x77F59E0B);
        ctx.drawCenteredTextWithShadow(tr, clean, cx, y + 3, 0xFFFDE68A);
        return y + h;
    }

    private static int renderTransferPreviewBar(DrawContext ctx, TextRenderer tr, int cx, int y, int maxW, String text) {
        String clean = NavDrawUtil.trimToWidth(tr, text, maxW - 18);
        int w = Math.min(maxW, Math.max(160, tr.getWidth(clean) + 20));
        int h = 15;
        int x = cx - w / 2;
        NavDrawUtil.fillRoundedPanel(ctx, x, y, w, h, MTR_AMBER_BG, MTR_AMBER_BORDER);
        NavDrawUtil.drawCircleDot(ctx, x + 8, y + h / 2, 3, MTR_AMBER_BORDER, 0xFFFFFFFF);
        boolean shadow = NavDrawUtil.relativeLuminance(MTR_AMBER_TEXT) > 0.35;
        ctx.drawText(tr, clean, x + 15, y + 4, MTR_AMBER_TEXT, shadow);
        return y + h;
    }

    private static void renderOnBoardStopBar(DrawContext ctx, TextRenderer tr, int x, int y, int w,
                                             int lineColor, ClientNavState.HudViewModel vm) {
        ctx.fill(x, y, x + w, y + 1, 0x2694A3B8);
        List<String> stops = vm.onBoardStops();
        int total = stops.size();
        // P0-5: stops = intermediate + alight; remainingStops = total at boarding, 1 on final stop
        int rem = Math.max(1, Math.min(total, vm.remainingStops()));
        int nextIdx = Math.max(0, Math.min(total - 1, total - rem));

        int maxShown = Math.min(4, total);
        int startIdx = Math.max(0, Math.min(nextIdx, total - maxShown));
        int shownCount = Math.min(maxShown, total - startIdx);
        if (shownCount <= 0) return;

        int cy = y + 8;
        int lineLeft = x + 10;
        int lineRight = x + w - 10;
        if (shownCount > 1) {
            ctx.fill(lineLeft, cy, lineRight, cy + 2, NavDrawUtil.withAlpha(lineColor, 130));
        }

        for (int i = 0; i < shownCount; i++) {
            int idx = startIdx + i;
            boolean isTarget = (idx == total - 1);
            boolean isNext = (idx == nextIdx);
            boolean isPassed = (idx < nextIdx);
            int px = shownCount == 1 ? (x + w / 2)
                    : lineLeft + Math.round((float) i / (shownCount - 1) * (lineRight - lineLeft));

            int dotFill = isTarget ? COLOR_TURN_AMBER : (isNext ? 0xFFFFFFFF : (isPassed ? lineColor : 0xFF1E293B));
            int dotRing = isTarget ? 0xFFFDE68A : lineColor;
            NavDrawUtil.drawCircleDot(ctx, px, cy + 1, (isTarget || isNext) ? 3 : 2, dotFill, dotRing);

            String stopName = NavDrawUtil.trimToWidth(tr, stops.get(idx), Math.max(36, (w / shownCount) - 8));
            int tw = tr.getWidth(stopName);
            int lx = Math.max(x, Math.min(x + w - tw, px - tw / 2));
            if (isTarget || isNext || shownCount <= 3) {
                int labelColor = isTarget ? 0xFFFCD34D : (isNext ? 0xFFFFFFFF : (isPassed ? 0xFF64748B : 0xFFCBD5E1));
                ctx.drawTextWithShadow(tr, stopName, lx, y + 4, labelColor);
            }
        }
    }

    private static int renderFullModeExtension(DrawContext ctx, TextRenderer tr, int cx, int y, int maxW,
                                               ClientNavState.HudViewModel vm) {
        String nextText = vm.nextManeuverHint();
        NavRoute route = vm.activeRoute();
        boolean hasNext = nextText != null && !nextText.isBlank();
        boolean hasLegs = route != null && route.legs() != null && route.legs().size() > 1;
        if (!hasNext && !hasLegs) {
            return y - 3;
        }

        int extW = Math.min(maxW - 12, 376);
        int extH = (hasNext ? 14 : 0) + (hasLegs ? 8 : 0) + 4;
        int x = cx - extW / 2;

        NavDrawUtil.fillRoundedPanel(ctx, x, y, extW, extH, SUB_BG, 0x5500A878);
        int curY = y + 3;
        if (hasNext) {
            String fullNext = Text.translatable("hud.frankrail_nav.next_maneuver", nextText).getString();
            ctx.drawCenteredTextWithShadow(tr, NavDrawUtil.trimToWidth(tr, fullNext, extW - 12),
                    cx, curY, 0xFFA7F3D0);
            curY += 13;
        }
        if (hasLegs) {
            drawMultiLegProgressBar(ctx, x + 8, curY + 1, extW - 16, route, vm.remainingDistanceM());
        }
        return y + extH;
    }

    private static void drawMultiLegProgressBar(DrawContext ctx, int x, int y, int w, NavRoute route,
                                                double remainingDistM) {
        List<NavLeg> legs = route.legs();
        double totalDist = Math.max(1.0, route.totalDistanceM());
        double covered = Math.max(0.0, Math.min(totalDist, totalDist - remainingDistM));

        int curX = x;
        for (int i = 0; i < legs.size(); i++) {
            NavLeg leg = legs.get(i);
            int segW = (i == legs.size() - 1)
                    ? Math.max(2, (x + w) - curX)
                    : Math.max(4, (int) Math.round((leg.distanceM() / totalDist) * w));
            int col = switch (leg.kind()) {
                case DRIVE -> COLOR_CRUISE;
                case WALK -> COLOR_WALK_BLUE;
                case TRANSIT -> NavDrawUtil.ensureOpaqueRgb(leg.colorRgb(), COLOR_TRANSIT_DEFAULT);
            };
            ctx.fill(curX, y, Math.min(x + w, curX + segW - 1), y + 4, col);
            curX += segW;
        }

        int markerX = x + (int) Math.round((covered / totalDist) * w);
        ctx.fill(Math.max(x, markerX - 1), y - 1, Math.min(x + w, markerX + 2), y + 5, 0xFFFFFFFF);
    }

    private static void renderToastPill(DrawContext ctx, TextRenderer tr, int cx, int y, int maxW,
                                        String text, int accentColor) {
        String clean = NavDrawUtil.trimToWidth(tr, text, maxW - 16);
        int w = Math.min(maxW, tr.getWidth(clean) + 18);
        int h = 16;
        int x = cx - w / 2;
        NavDrawUtil.fillRoundedPanel(ctx, x, y, w, h, 0xE6101B2D, NavDrawUtil.withAlpha(accentColor, 200));
        ctx.drawCenteredTextWithShadow(tr, clean, cx, y + 4, 0xFFF8FAFC);
    }

    // ---- Color & Glyph Helpers ----

    private static int resolveAccentColor(ClientNavState.HudViewModel vm) {
        NavStage stage = vm.stage();
        if (stage == NavStage.ENTERING_STATION || stage == NavStage.WAITING_PLATFORM || stage == NavStage.ON_BOARD) {
            return NavDrawUtil.ensureOpaqueRgb(vm.lineColorRgb(), COLOR_TRANSIT_DEFAULT);
        }
        if (stage == NavStage.ARRIVED) {
            return COLOR_CRUISE;
        }
        if (vm.offRoutePending()) {
            return COLOR_TURN_AMBER;
        }
        TurnAction action = vm.action();
        // P1-2: Speed-adaptive amber threshold clamp(speed*5, 35, 110)
        double amberDist = NavSession.amberThresholdM(vm.speedMps());
        if (isTurnAction(action) && (vm.distToNextTurnM() <= amberDist || action == TurnAction.U_TURN)) {
            return COLOR_TURN_AMBER;
        }
        if (stage == NavStage.WALKING_DIRECT || stage == NavStage.WALKING_FROM_EXIT || vm.atRoadEnd()) {
            return COLOR_WALK_BLUE;
        }
        return COLOR_CRUISE;
    }

    private static boolean isTransitStage(NavStage stage) {
        return stage == NavStage.ENTERING_STATION
                || stage == NavStage.WAITING_PLATFORM
                || stage == NavStage.ON_BOARD;
    }

    private static boolean isTurnAction(TurnAction action) {
        if (action == null) return false;
        return switch (action) {
            case SLIGHT_LEFT, LEFT, SHARP_LEFT, SLIGHT_RIGHT, RIGHT, SHARP_RIGHT, U_TURN, RAMP_UP, TUNNEL_DOWN -> true;
            default -> false;
        };
    }
}
