package ai.frankrail.nav.client;

import ai.frankrail.nav.core.NavGraph;
import ai.frankrail.nav.core.NavHudLayout;
import ai.frankrail.nav.core.NavLeg;
import ai.frankrail.nav.core.NavMiniMapProjection;
import ai.frankrail.nav.core.NavRoute;
import ai.frankrail.nav.core.NavStage;
import ai.frankrail.nav.core.Passability;
import ai.frankrail.nav.core.PlatformGuidanceInfo;
import ai.frankrail.nav.core.RoadEdge;
import ai.frankrail.nav.core.TurnAction;
import ai.frankrail.nav.core.TurnInstruction;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.network.ClientPlayerEntity;

import java.util.List;

/**
 * Clean, high-contrast bottom-right road-only vector navigation mini-map.
 *
 * <p>Features (P0-2, P0-7, P0-8, P1-1, P1-4, P1-5, P1-6):
 * <ul>
 *   <li>Vehicle travel-direction heading with time-based smoothing ({@code 1 - exp(-dt/0.12)})</li>
 *   <li>High-contrast palette ({@code 0xF2} card alpha, {@code #8496AE} local, {@code #C2CEDD} arterial)</li>
 *   <li>Current leg only (no transit chords), travelled tail dropped, road-end walk tail dotted</li>
 *   <li>Hides footpaths while driving, dims roads &gt; 7 blocks above/below, hides on board transit</li>
 *   <li>Obeys toggle in all HUD styles including Minimal, fits zoom dynamically to next turn</li>
 *   <li>Uses {@link NavSession#nextTurn()} for the turn ring and batches fills via {@code ctx.draw(...)}</li>
 * </ul>
 */
public final class NavMiniMapOverlay {

    // P1-4: High contrast over bright scenery (white froglight roads, etc.)
    private static final int CARD_BG = 0xF20D131F;
    private static final int CARD_BORDER = 0xFF334760;
    private static final int STRIP_BG = 0xF40A101B;
    private static final int STRIP_DIVIDER = 0x66334760;

    private static final int ROAD_CASING = 0xDD111A28;
    private static final int ROAD_FILL_LOCAL = 0xFF8496AE;
    private static final int ROAD_FILL_ARTERIAL = 0xFFC2CEDD;
    private static final int ROAD_FILL_PEDESTRIAN = 0xFF56687E;
    private static final int ROAD_FILL_DIM_LAYER = 0x5C53647A;
    private static final int ROAD_CASING_DIM_LAYER = 0x440D1420;

    private static final int ROUTE_OUTER_CASING = 0xEE07121E;
    private static final int ROUTE_WHITE_CASING = 0xDCF0FDFA;
    private static final int ROUTE_DRIVE_CYAN = 0xFF22D3EE;
    private static final int ROUTE_WALK_BLUE = 0xFF38BDF8;
    private static final int ROUTE_CHEVRON_COLOR = 0xE6FFFFFF;
    private static final int TURN_RING_OUTER = 0x99F59E0B;
    private static final int TURN_RING_CORE = 0xFFFBBF24;
    private static final int DEST_PIN_COLOR = 0xFF10B981;

    private static final int MARGIN_RIGHT = 10;
    private static final int MARGIN_BOTTOM = 10;
    private static final int BOTTOM_STRIP_H = 16;
    private static final double ROAD_QUERY_RADIUS_M = 165.0;
    private static final double ROAD_QUERY_MAX_DY = 18.0;
    private static final double LAYER_DIM_DY_M = 7.0;
    private static final int ROAD_QUERY_MAX_EDGES = 220;
    private static final long ROAD_CACHE_TTL_MS = 250L;

    // Cached spatial road query
    private static NavGraph cachedGraphRef;
    private static List<RoadEdge> cachedNearbyRoads = List.of();
    private static String cachedRoadLabel = "";
    private static double cachedQueryX;
    private static double cachedQueryY;
    private static double cachedQueryZ;
    private static long cachedQueryMs;

    // Frame-rate-independent heading smoothing (P1-1)
    private static boolean hasSmoothedYaw = false;
    private static float smoothedYawDeg = 0.0f;
    private static long lastRenderNs = 0L;

    // Reusable scratch buffers
    private static final float[] SCRATCH_A = new float[2];
    private static final float[] SCRATCH_B = new float[2];

    private NavMiniMapOverlay() {
    }

    /**
     * Pure-Java visibility gate for the bottom-right outdoor road mini-map.
     *
     * <p>Returns {@code true} (hide mini-map) whenever the active navigation phase or leg is
     * in-station, transferring indoors, waiting on a platform, riding transit, or arrived —
     * ensuring the road mini-map ONLY appears while driving or walking on outdoor roads and
     * NEVER overlaps with the Opus 5.6 Platform Guidance card / 3D Platform Signpost / Strip Map.
     */
    public static boolean shouldHideForNavigationState(
            NavStage stage,
            NavLeg currentLeg,
            PlatformGuidanceInfo platformGuidance
    ) {
        if (stage == NavStage.ENTERING_STATION
                || stage == NavStage.WAITING_PLATFORM
                || stage == NavStage.ON_BOARD
                || stage == NavStage.ARRIVED) {
            return true;
        }
        if (currentLeg != null) {
            if (currentLeg.kind() == NavLeg.LegKind.TRANSIT) {
                return true;
            }
            if (currentLeg.kind() == NavLeg.LegKind.WALK
                    && (currentLeg.detailZh().startsWith("站内") || currentLeg.titleZh().startsWith("站内"))) {
                return true;
            }
        }
        return platformGuidance != null && (platformGuidance.insideStation() || platformGuidance.isTransfer());
    }

    public static void render(DrawContext ctx, float tickDelta) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc == null || mc.player == null || mc.world == null || mc.options.hudHidden) {
            return;
        }
        if (mc.currentScreen instanceof NavMainScreen) {
            return;
        }

        ClientNavState state = ClientNavState.get();
        // Suppress bottom-right road mini-map whenever riding ANY MTR vehicle so the Strip Map NEVER overlaps!
        if (MtrClientTelemetryBridge.isRidingAnyVehicle()) {
            hasSmoothedYaw = false;
            lastRenderNs = 0L;
            return;
        }
        // P1-5: Obey toggle even in Minimal style!
        if (!state.isActive() || state.isPaused() || !state.isShowRoadMiniMap()) {
            hasSmoothedYaw = false;
            lastRenderNs = 0L;
            return;
        }

        NavRoute activeRoute = state.activeRouteSnapshot();
        if (activeRoute == null || activeRoute.legs().isEmpty()) {
            hasSmoothedYaw = false;
            lastRenderNs = 0L;
            return;
        }

        int legIdx = Math.max(0, Math.min(state.currentLegIndex(), activeRoute.legs().size() - 1));
        NavLeg currentLeg = activeRoute.legs().get(legIdx);
        NavStage stage = state.currentStage();
        PlatformGuidanceInfo platGuidance = state.currentPlatformGuidance();
        if (shouldHideForNavigationState(stage, currentLeg, platGuidance)) {
            hasSmoothedYaw = false;
            lastRenderNs = 0L;
            return;
        }

        ClientPlayerEntity player = mc.player;
        double px = player.prevX + (player.getX() - player.prevX) * tickDelta;
        double py = player.prevY + (player.getY() - player.prevY) * tickDelta;
        double pz = player.prevZ + (player.getZ() - player.prevZ) * tickDelta;

        // P1-1: Use vehicle travel direction (held below 0.5 m/s) + time-based smoothing 1 - exp(-dt/0.12)
        float targetYaw = state.effectiveHeadingYaw(player, tickDelta);
        long nowNs = System.nanoTime();
        if (!hasSmoothedYaw || lastRenderNs == 0L) {
            smoothedYawDeg = NavMiniMapProjection.wrap180(targetYaw);
            hasSmoothedYaw = true;
        } else {
            double dtSec = (nowNs - lastRenderNs) / 1_000_000_000.0;
            float alpha = NavMiniMapProjection.timeSmoothAlpha(dtSec);
            smoothedYawDeg = NavMiniMapProjection.smoothYawDeg(smoothedYawDeg, targetYaw, alpha);
        }
        lastRenderNs = nowNs;

        int sw = ctx.getScaledWindowWidth();
        int sh = ctx.getScaledWindowHeight();

        int hotbarRight = sw / 2 + 95;
        int availRightOfHotbar = sw - hotbarRight - MARGIN_RIGHT;
        int maxByHeight = Math.max(96, sh - 156);
        int size = Math.min(132, maxByHeight);
        int mapX;
        int mapY;
        if (availRightOfHotbar >= 104) {
            size = Math.min(size, availRightOfHotbar);
            mapX = sw - MARGIN_RIGHT - size;
            mapY = sh - MARGIN_BOTTOM - size;
        } else {
            size = Math.min(size, 118);
            mapX = sw - MARGIN_RIGHT - size;
            mapY = Math.max(120, sh - 28 - size);
        }

        int viewH = size - BOTTOM_STRIP_H;
        // P1-5: Dynamically fit zoom so upcoming turn is visible inside the viewport
        double nextTurnDist = state.currentNextTurnDistanceM();
        float ppm = NavMiniMapProjection.adaptivePixelsPerMeter(state.smoothedSpeedMps(), viewH, nextTurnDist);
        NavMiniMapProjection proj = new NavMiniMapProjection(px, pz, smoothedYawDeg, mapX, mapY, viewH, ppm);

        List<RoadEdge> nearbyRoads = getCachedNearbyRoads(state, px, py, pz);
        boolean hideFootpaths = player.hasVehicle() || currentLeg.kind() == NavLeg.LegKind.DRIVE;
        int startSegIdx = Math.max(0, state.lastProjectedSegIndex());
        int roadEndIdx = state.roadEndVertexIndex();
        TurnInstruction sessionNextTurn = state.currentNextTurn();

        // 1. High-contrast translucent rounded card
        NavDrawUtil.fillRoundedPanel(ctx, mapX, mapY, size, size, CARD_BG, CARD_BORDER);

        // 2. Scissored vector map viewport
        int vx1 = mapX + 1;
        int vy1 = mapY + 1;
        int vx2 = mapX + size - 1;
        int vy2 = mapY + viewH;

        ctx.enableScissor(vx1, vy1, vx2, vy2);
        try {
            // P1-6: Batch all road & route fills inside ctx.draw(() -> ...) (pure DrawContext!)
            ctx.draw(() -> {
                drawNearbyRoads(ctx, proj, nearbyRoads, py, hideFootpaths, vx1, vy1, vx2, vy2);
                drawCurrentLegRibbon(ctx, proj, currentLeg, startSegIdx, roadEndIdx, vx1, vy1, vx2, vy2);
                drawNextTurnAndDest(ctx, proj, currentLeg, sessionNextTurn, vx1, vy1, vx2, vy2);
                drawPlayerChevron(ctx, Math.round(proj.anchorScreenX()), Math.round(proj.anchorScreenY()));
            });

            drawOrbitingNorth(ctx, mc.textRenderer, proj, mapX, mapY, size, viewH);
        } finally {
            ctx.disableScissor();
        }

        // 3. Clean bottom road strip (0.85x + single-language fallback, P0-7 & P1-5)
        drawBottomRoadStrip(ctx, mc.textRenderer, mapX, mapY + viewH, size, BOTTOM_STRIP_H);
    }

    private static List<RoadEdge> getCachedNearbyRoads(ClientNavState state, double px, double py, double pz) {
        NavGraph graph = state.graph();
        if (graph == null) {
            cachedGraphRef = null;
            cachedNearbyRoads = List.of();
            cachedRoadLabel = "";
            return List.of();
        }
        long now = System.currentTimeMillis();
        boolean stale = (graph != cachedGraphRef)
                || (now - cachedQueryMs >= ROAD_CACHE_TTL_MS)
                || (Math.hypot(px - cachedQueryX, pz - cachedQueryZ) >= 12.0)
                || (Math.abs(py - cachedQueryY) >= 5.0);
        if (stale) {
            cachedGraphRef = graph;
            cachedQueryX = px;
            cachedQueryY = py;
            cachedQueryZ = pz;
            cachedQueryMs = now;
            cachedNearbyRoads = graph.collectNearbyRoads(
                    px, py, pz, ROAD_QUERY_RADIUS_M, ROAD_QUERY_MAX_DY, ROAD_QUERY_MAX_EDGES);
            cachedRoadLabel = state.currentRoadDisplayName(px, py, pz);
        }
        return cachedNearbyRoads;
    }

    private static void drawNearbyRoads(
            DrawContext ctx,
            NavMiniMapProjection proj,
            List<RoadEdge> edges,
            double playerY,
            boolean hideFootpaths,
            int vx1, int vy1, int vx2, int vy2
    ) {
        if (edges == null || edges.isEmpty()) {
            return;
        }
        float pad = 16.0f;

        // Pass 1: dimmed off-level roads (> 7 blocks above/below player) drawn underneath
        for (int i = 0; i < edges.size(); i++) {
            RoadEdge e = edges.get(i);
            if (hideFootpaths && e.passability() == Passability.PEDESTRIAN) continue;
            if (!isDimmedLayer(e, playerY)) continue;
            float w = roadRibbonWidth(e);
            drawEdgePolyline(ctx, proj, e, w + 1.4f, ROAD_CASING_DIM_LAYER, vx1 - pad, vy1 - pad, vx2 + pad, vy2 + pad);
            drawEdgePolyline(ctx, proj, e, w, ROAD_FILL_DIM_LAYER, vx1 - pad, vy1 - pad, vx2 + pad, vy2 + pad);
        }

        // Pass 2: same-level road casing
        for (int i = 0; i < edges.size(); i++) {
            RoadEdge e = edges.get(i);
            if (hideFootpaths && e.passability() == Passability.PEDESTRIAN) continue;
            if (isDimmedLayer(e, playerY)) continue;
            float w = roadRibbonWidth(e) + 1.8f;
            drawEdgePolyline(ctx, proj, e, w, ROAD_CASING, vx1 - pad, vy1 - pad, vx2 + pad, vy2 + pad);
        }

        // Pass 3: high-contrast same-level road fill
        for (int i = 0; i < edges.size(); i++) {
            RoadEdge e = edges.get(i);
            if (hideFootpaths && e.passability() == Passability.PEDESTRIAN) continue;
            if (isDimmedLayer(e, playerY)) continue;
            float w = roadRibbonWidth(e);
            int fill = roadRibbonColor(e);
            drawEdgePolyline(ctx, proj, e, w, fill, vx1 - pad, vy1 - pad, vx2 + pad, vy2 + pad);
        }
    }

    private static boolean isDimmedLayer(RoadEdge e, double playerY) {
        int n = e.pointCount();
        if (n <= 0) return false;
        double midY = e.y(n / 2);
        return Math.abs(midY - playerY) > LAYER_DIM_DY_M
                && Math.abs(e.y(0) - playerY) > LAYER_DIM_DY_M
                && Math.abs(e.y(n - 1) - playerY) > LAYER_DIM_DY_M;
    }

    private static void drawEdgePolyline(
            DrawContext ctx,
            NavMiniMapProjection proj,
            RoadEdge e,
            float width,
            int color,
            float minX, float minY, float maxX, float maxY
    ) {
        int n = e.pointCount();
        if (n < 2) return;
        int step = n > 14 ? 2 : 1;
        proj.worldToScreen(e.x(0), e.z(0), SCRATCH_A);
        float ax = SCRATCH_A[0];
        float ay = SCRATCH_A[1];
        for (int p = step; p < n; p += step) {
            int idx = (p + step >= n) ? (n - 1) : p;
            proj.worldToScreen(e.x(idx), e.z(idx), SCRATCH_B);
            float bx = SCRATCH_B[0];
            float by = SCRATCH_B[1];
            if (!(Math.max(ax, bx) < minX || Math.min(ax, bx) > maxX
                    || Math.max(ay, by) < minY || Math.min(ay, by) > maxY)) {
                NavDrawUtil.drawRotatedRibbon(ctx, ax, ay, bx, by, width, color);
            }
            ax = bx;
            ay = by;
            if (idx == n - 1) break;
        }
    }

    /**
     * P1-5 &amp; P0-8: Draws ONLY the current road leg from {@code startSegIdx} forward
     * (dropping the travelled tail &amp; omitting transit chords), and renders any off-road walk tail
     * past {@code roadEndIdx} as a crisp dotted ribbon.
     */
    private static void drawCurrentLegRibbon(
            DrawContext ctx,
            NavMiniMapProjection proj,
            NavLeg leg,
            int startSegIdx,
            int roadEndIdx,
            int vx1, int vy1, int vx2, int vy2
    ) {
        if (leg == null || leg.kind() == NavLeg.LegKind.TRANSIT) {
            return;
        }
        List<double[]> pts = leg.polylineXyz();
        if (pts == null || pts.size() < 2) {
            return;
        }
        float minX = vx1 - 16.0f;
        float minY = vy1 - 16.0f;
        float maxX = vx2 + 16.0f;
        float maxY = vy2 + 16.0f;

        int fromIdx = Math.max(0, Math.min(startSegIdx, pts.size() - 2));
        int solidEndIdx = (leg.kind() == NavLeg.LegKind.DRIVE && roadEndIdx >= 0 && roadEndIdx < pts.size() - 1)
                ? roadEndIdx
                : (pts.size() - 1);

        int coreColor = (leg.kind() == NavLeg.LegKind.WALK) ? ROUTE_WALK_BLUE : ROUTE_DRIVE_CYAN;

        // Solid drivable / walkable portion from current segment to solidEndIdx
        if (fromIdx < solidEndIdx) {
            drawSegmentRange(ctx, proj, pts, fromIdx, solidEndIdx, 6.8f, ROUTE_OUTER_CASING, minX, minY, maxX, maxY, false);
            drawSegmentRange(ctx, proj, pts, fromIdx, solidEndIdx, 5.4f, ROUTE_WHITE_CASING, minX, minY, maxX, maxY, false);
            drawSegmentRange(ctx, proj, pts, fromIdx, solidEndIdx, 3.8f, coreColor, minX, minY, maxX, maxY, false);
            drawRouteChevrons(ctx, proj, pts, fromIdx, solidEndIdx, vx1, vy1, vx2, vy2);
        }

        // P0-8: Dotted walk tail from roadEndIdx to final destination
        if (solidEndIdx < pts.size() - 1) {
            int tailStart = Math.max(fromIdx, solidEndIdx);
            drawSegmentRange(ctx, proj, pts, tailStart, pts.size() - 1, 3.2f, ROUTE_WALK_BLUE, minX, minY, maxX, maxY, true);
        }
    }

    private static void drawSegmentRange(
            DrawContext ctx,
            NavMiniMapProjection proj,
            List<double[]> pts,
            int fromIdx,
            int toIdx,
            float width,
            int color,
            float minX, float minY, float maxX, float maxY,
            boolean dotted
    ) {
        if (fromIdx >= toIdx) return;
        proj.worldToScreen(pts.get(fromIdx)[0], pts.get(fromIdx)[2], SCRATCH_A);
        float ax = SCRATCH_A[0];
        float ay = SCRATCH_A[1];
        for (int i = fromIdx + 1; i <= toIdx; i++) {
            double[] b = pts.get(i);
            proj.worldToScreen(b[0], b[2], SCRATCH_B);
            float bx = SCRATCH_B[0];
            float by = SCRATCH_B[1];
            if (!(Math.max(ax, bx) < minX || Math.min(ax, bx) > maxX
                    || Math.max(ay, by) < minY || Math.min(ay, by) > maxY)) {
                if (dotted) {
                    NavDrawUtil.drawDashedRotatedRibbon(ctx, ax, ay, bx, by, width, 4.0f, 3.5f, color);
                } else {
                    NavDrawUtil.drawRotatedRibbon(ctx, ax, ay, bx, by, width, color);
                }
            }
            ax = bx;
            ay = by;
        }
    }

    private static void drawRouteChevrons(
            DrawContext ctx,
            NavMiniMapProjection proj,
            List<double[]> pts,
            int fromIdx,
            int toIdx,
            int vx1, int vy1, int vx2, int vy2
    ) {
        if (fromIdx >= toIdx) return;
        float spacingPx = 22.0f;
        float accum = 11.0f;
        proj.worldToScreen(pts.get(fromIdx)[0], pts.get(fromIdx)[2], SCRATCH_A);
        float ax = SCRATCH_A[0];
        float ay = SCRATCH_A[1];
        int drawn = 0;

        for (int i = fromIdx + 1; i <= toIdx && drawn < 16; i++) {
            double[] b = pts.get(i);
            proj.worldToScreen(b[0], b[2], SCRATCH_B);
            float bx = SCRATCH_B[0];
            float by = SCRATCH_B[1];
            float dx = bx - ax;
            float dy = by - ay;
            float segLen = (float) Math.hypot(dx, dy);
            if (segLen < 0.5f) {
                ax = bx;
                ay = by;
                continue;
            }
            float ux = dx / segLen;
            float uy = dy / segLen;
            float px = -uy;
            float py = ux;

            float d = spacingPx - accum;
            while (d <= segLen && drawn < 16) {
                float cx = ax + ux * d;
                float cy = ay + uy * d;
                if (cx > vx1 + 4 && cx < vx2 - 4 && cy > vy1 + 4 && cy < vy2 - 4) {
                    float tipX = cx + ux * 1.6f;
                    float tipY = cy + uy * 1.6f;
                    float tailX = cx - ux * 1.6f;
                    float tailY = cy - uy * 1.6f;
                    NavDrawUtil.drawRotatedRibbon(ctx, tailX + px * 2.1f, tailY + py * 2.1f, tipX, tipY, 1.15f, ROUTE_CHEVRON_COLOR);
                    NavDrawUtil.drawRotatedRibbon(ctx, tailX - px * 2.1f, tailY - py * 2.1f, tipX, tipY, 1.15f, ROUTE_CHEVRON_COLOR);
                    drawn++;
                }
                d += spacingPx;
            }
            accum = segLen - (d - spacingPx);
            ax = bx;
            ay = by;
        }
    }

    private static void drawNextTurnAndDest(
            DrawContext ctx,
            NavMiniMapProjection proj,
            NavLeg currentLeg,
            TurnInstruction sessionNextTurn,
            int vx1, int vy1, int vx2, int vy2
    ) {
        // P0-2: Highlight the EXACT nextTurn() from NavSession (never guess by distance!)
        if (sessionNextTurn != null
                && sessionNextTurn.action() != TurnAction.ARRIVE
                && sessionNextTurn.action() != TurnAction.STRAIGHT) {
            proj.worldToScreen(sessionNextTurn.x(), sessionNextTurn.z(), SCRATCH_A);
            int tx = Math.round(SCRATCH_A[0]);
            int ty = Math.round(SCRATCH_A[1]);
            if (tx >= vx1 - 6 && tx <= vx2 + 6 && ty >= vy1 - 6 && ty <= vy2 + 6) {
                NavDrawUtil.drawCircleDot(ctx, tx, ty, 5, TURN_RING_OUTER, 0);
                NavDrawUtil.drawCircleDot(ctx, tx, ty, 3, TURN_RING_CORE, 0xFFFFFFFF);
            }
        }

        // Current leg endpoint pin
        if (currentLeg != null && !currentLeg.polylineXyz().isEmpty()) {
            double[] end = currentLeg.polylineXyz().get(currentLeg.polylineXyz().size() - 1);
            proj.worldToScreen(end[0], end[2], SCRATCH_B);
            int dx = Math.round(SCRATCH_B[0]);
            int dy = Math.round(SCRATCH_B[1]);
            if (dx >= vx1 - 6 && dx <= vx2 + 6 && dy >= vy1 - 6 && dy <= vy2 + 6) {
                NavDrawUtil.drawCircleDot(ctx, dx, dy, 4, DEST_PIN_COLOR, 0xFFFFFFFF);
            }
        }
    }

    private static void drawPlayerChevron(DrawContext ctx, int cx, int cy) {
        NavDrawUtil.drawCircleDot(ctx, cx, cy, 6, 0xCC09101C, 0x5538BDF8);
        NavDrawUtil.drawRotatedRibbon(ctx, cx - 3.6f, cy + 3.2f, cx, cy - 4.2f, 2.2f, 0xFFFFFFFF);
        NavDrawUtil.drawRotatedRibbon(ctx, cx + 3.6f, cy + 3.2f, cx, cy - 4.2f, 2.2f, 0xFFFFFFFF);
        NavDrawUtil.drawRotatedRibbon(ctx, cx - 2.6f, cy + 2.4f, cx, cy + 0.6f, 1.8f, ROUTE_DRIVE_CYAN);
        NavDrawUtil.drawRotatedRibbon(ctx, cx + 2.6f, cy + 2.4f, cx, cy + 0.6f, 1.8f, ROUTE_DRIVE_CYAN);
        ctx.fill(cx - 1, cy - 2, cx + 2, cy + 1, 0xFFFFFFFF);
    }

    private static void drawOrbitingNorth(
            DrawContext ctx,
            TextRenderer tr,
            NavMiniMapProjection proj,
            int mapX, int mapY, int size, int viewH
    ) {
        float[] dir = proj.northScreenUnitDir();
        float centerX = mapX + size * 0.5f;
        float centerY = mapY + viewH * 0.5f;
        float rx = size * 0.5f - 10.0f;
        float ry = viewH * 0.5f - 10.0f;

        int nx = Math.round(centerX + dir[0] * rx);
        int ny = Math.round(centerY + dir[1] * ry);
        nx = Math.max(mapX + 9, Math.min(mapX + size - 9, nx));
        ny = Math.max(mapY + 9, Math.min(mapY + viewH - 9, ny));

        NavDrawUtil.drawCircleDot(ctx, nx, ny, 6, 0xDD0B1220, 0x77475569);
        NavDrawUtil.drawScaledCenteredText(ctx, tr, "N", nx, ny - 3, NavDrawUtil.snapScale(0.85f), 0xFFF87171);
    }

    /**
     * P0-7 &amp; P1-5: Shows ONLY the actual current road under the car at 0.85x with single-language
     * fallback (NEVER falls back to the trip's first road; unnamed edges show {@code 当前道路} / {@code This road}).
     */
    private static void drawBottomRoadStrip(
            DrawContext ctx,
            TextRenderer tr,
            int x, int y, int w, int h
    ) {
        ctx.fill(x + 1, y, x + w - 1, y + 1, STRIP_DIVIDER);
        ctx.fill(x + 1, y + 1, x + w - 1, y + h - 1, STRIP_BG);

        boolean zh = NavDrawUtil.isChineseLocale();
        String label = cachedRoadLabel;
        if (label == null || label.isBlank()) {
            label = zh ? "当前道路" : "This road";
        }

        NavHudLayout.FittedText fit = NavHudLayout.fitMiniMapStripLabel(
                label, w - 8, NavDrawUtil.guiScale(), zh, tr::getWidth);

        ctx.enableScissor(x + 3, y + 1, x + w - 3, y + h - 1);
        try {
            int color = (cachedRoadLabel == null || cachedRoadLabel.isBlank()) ? 0xFF94A3B8 : 0xFFF1F5F9;
            NavDrawUtil.drawScaledCenteredText(ctx, tr, fit.text(), x + w / 2, y + 4, fit.scale(), color);
        } finally {
            ctx.disableScissor();
        }
    }

    private static float roadRibbonWidth(RoadEdge e) {
        if (e.isHighway() || e.widthM() >= 10.0f) return 5.2f;
        if (e.widthM() >= 6.0f) return 4.0f;
        if (e.passability() == Passability.PEDESTRIAN) return 2.1f;
        return 3.0f;
    }

    private static int roadRibbonColor(RoadEdge e) {
        if (e.isHighway() || e.widthM() >= 8.0f) return ROAD_FILL_ARTERIAL;
        if (e.passability() == Passability.PEDESTRIAN) return ROAD_FILL_PEDESTRIAN;
        return ROAD_FILL_LOCAL;
    }
}
