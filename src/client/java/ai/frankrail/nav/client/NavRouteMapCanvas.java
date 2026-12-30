package ai.frankrail.nav.client;

import ai.frankrail.nav.core.NavGraph;
import ai.frankrail.nav.core.NavLeg;
import ai.frankrail.nav.core.NavRoute;
import ai.frankrail.nav.core.RoadEdge;
import ai.frankrail.nav.core.StationExit;
import ai.frankrail.nav.core.TransitGeometryResolver;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.text.Text;

import java.util.ArrayList;
import java.util.List;

/**
 * Interactive zoomable & pannable 2D route overview canvas embedded inside {@link NavMainScreen}.
 * Pure {@link DrawContext} rendering (100% Sodium & VulkanMod safe: zero raw GL11 / RenderSystem).
 */
public final class NavRouteMapCanvas {

    private static final int BG_COLOR = 0xFF0A121D;
    private static final int BORDER_COLOR = 0xFF283A52;
    private static final int GRID_COLOR = 0x1F94A3B8;
    private static final int ROAD_CONTEXT_COLOR = 0xFF1E2D40;
    private static final int ALT_ROUTE_COLOR = 0xA864748B;
    private static final int DRIVE_COLOR = 0xFF10B981;
    private static final int WALK_COLOR = 0xFF60A5FA;
    private static final int DEFAULT_TRANSIT_COLOR = 0xFF00A878;
    private static final int CASING_COLOR = 0xD0070D16;

    private static final double MIN_ZOOM = 0.012;
    private static final double MAX_ZOOM = 4.5;

    private int x;
    private int y;
    private int w;
    private int h;

    private double centerX = 0.0;
    private double centerZ = 0.0;
    private double zoom = 0.25; // GUI pixels per world block
    private boolean dragging;
    private double lastDragX;
    private double lastDragY;
    private long lastClickMs;

    private List<NavRoute> routes = List.of();
    private int selectedIndex = 0;
    private List<TransitGeometryResolver.ResolvedLegDisplay> cachedActiveLegDisplays = List.of();
    private NavRoute cachedCurveRoute;
    private NavGraph cachedCurveGraph;
    private boolean cachedCurveZh;

    // Control button hitboxes (computed on layout)
    private int btnZoomInX, btnZoomInY, btnZoomOutX, btnZoomOutY, btnFitX, btnFitY;
    private static final int CTRL_SIZE = 16;

    public void setBounds(int x, int y, int w, int h) {
        this.x = x;
        this.y = y;
        this.w = Math.max(40, w);
        this.h = Math.max(40, h);
        this.btnZoomInX = this.x + this.w - CTRL_SIZE - 6;
        this.btnZoomInY = this.y + 6;
        this.btnZoomOutX = this.btnZoomInX;
        this.btnZoomOutY = this.btnZoomInY + CTRL_SIZE + 3;
        this.btnFitX = this.btnZoomInX - 24;
        this.btnFitY = this.btnZoomInY;
    }

    public boolean contains(double mx, double my) {
        return mx >= x && mx <= x + w && my >= y && my <= y + h;
    }

    public void setRoutes(List<NavRoute> routes, int selectedIndex, boolean autoFit,
                          double fallbackX, double fallbackZ) {
        this.routes = routes == null ? List.of() : routes;
        this.selectedIndex = Math.max(0, Math.min(selectedIndex, Math.max(0, this.routes.size() - 1)));
        this.cachedCurveRoute = null;
        if (autoFit) {
            if (!this.routes.isEmpty()) {
                fitToRoutes();
            } else {
                this.centerX = fallbackX;
                this.centerZ = fallbackZ;
                this.zoom = 0.35;
            }
        }
    }

    public void setSelectedIndex(int idx) {
        if (routes.isEmpty()) return;
        int clamped = Math.max(0, Math.min(idx, routes.size() - 1));
        if (clamped != this.selectedIndex) {
            this.selectedIndex = clamped;
            this.cachedCurveRoute = null;
        }
    }

    public void fitToRoutes() {
        double minX = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY;
        double minZ = Double.POSITIVE_INFINITY;
        double maxZ = Double.NEGATIVE_INFINITY;

        if (!routes.isEmpty()) {
            // Fit tightly around the selected route, while still respecting bounds
            NavRoute focus = routes.get(Math.min(selectedIndex, routes.size() - 1));
            for (double[] pt : focus.smoothedMapPoints()) {
                if (pt.length < 3) continue;
                minX = Math.min(minX, pt[0]);
                maxX = Math.max(maxX, pt[0]);
                minZ = Math.min(minZ, pt[2]);
                maxZ = Math.max(maxZ, pt[2]);
            }
            if (!Double.isFinite(minX)) {
                for (NavLeg leg : focus.legs()) {
                    for (double[] pt : leg.polylineXyz()) {
                        if (pt.length < 3) continue;
                        minX = Math.min(minX, pt[0]);
                        maxX = Math.max(maxX, pt[0]);
                        minZ = Math.min(minZ, pt[2]);
                        maxZ = Math.max(maxZ, pt[2]);
                    }
                }
            }
        }
        if (!Double.isFinite(minX)) {
            return;
        }
        this.centerX = (minX + maxX) * 0.5;
        this.centerZ = (minZ + maxZ) * 0.5;
        double spanX = Math.max(40.0, maxX - minX);
        double spanZ = Math.max(40.0, maxZ - minZ);
        double usableW = Math.max(40.0, w - 56.0);
        double usableH = Math.max(40.0, h - 64.0);
        double zx = usableW / spanX;
        double zz = usableH / spanZ;
        this.zoom = Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, Math.min(zx, zz)));
    }

    private void ensureActiveDisplays(NavGraph graph) {
        if (routes.isEmpty()) {
            cachedActiveLegDisplays = List.of();
            cachedCurveRoute = null;
            cachedCurveGraph = null;
            return;
        }
        NavRoute active = routes.get(Math.min(selectedIndex, routes.size() - 1));
        boolean zh = NavDrawUtil.isChineseLocale();
        if (active == cachedCurveRoute && graph == cachedCurveGraph && zh == cachedCurveZh) {
            return;
        }
        cachedCurveRoute = active;
        cachedCurveGraph = graph;
        cachedCurveZh = zh;
        var dict = ClientNavState.get().bilingualLookup();
        List<TransitGeometryResolver.ResolvedLegDisplay> resolved = new ArrayList<>(active.legs().size());
        for (NavLeg leg : active.legs()) {
            resolved.add(TransitGeometryResolver.resolveLegDisplay(graph, leg, dict, zh));
        }
        cachedActiveLegDisplays = resolved;
    }

    // ---- Input Handlers ----

    public boolean mouseClicked(double mx, double my, int button) {
        if (!contains(mx, my)) {
            return false;
        }
        if (button == 0) {
            if (hit(mx, my, btnZoomInX, btnZoomInY, CTRL_SIZE, CTRL_SIZE)) {
                zoomBy(1.35, x + w * 0.5, y + h * 0.5);
                return true;
            }
            if (hit(mx, my, btnZoomOutX, btnZoomOutY, CTRL_SIZE, CTRL_SIZE)) {
                zoomBy(1.0 / 1.35, x + w * 0.5, y + h * 0.5);
                return true;
            }
            if (hit(mx, my, btnFitX, btnFitY, 21, CTRL_SIZE)) {
                fitToRoutes();
                return true;
            }
            long now = System.currentTimeMillis();
            if (now - lastClickMs < 320L) {
                fitToRoutes();
                lastClickMs = 0L;
                return true;
            }
            lastClickMs = now;
            dragging = true;
            lastDragX = mx;
            lastDragY = my;
            return true;
        }
        return false;
    }

    public boolean mouseReleased(double mx, double my, int button) {
        if (button == 0 && dragging) {
            dragging = false;
            return true;
        }
        return false;
    }

    public boolean mouseDragged(double mx, double my, int button, double dx, double dy) {
        if (dragging && button == 0) {
            double moveX = mx - lastDragX;
            double moveY = my - lastDragY;
            lastDragX = mx;
            lastDragY = my;
            centerX -= moveX / zoom;
            centerZ -= moveY / zoom;
            return true;
        }
        return false;
    }

    public boolean mouseScrolled(double mx, double my, double amount) {
        if (!contains(mx, my)) {
            return false;
        }
        double factor = amount > 0 ? 1.22 : (1.0 / 1.22);
        zoomBy(factor, mx, my);
        return true;
    }

    private void zoomBy(double factor, double anchorScreenX, double anchorScreenY) {
        double wxBefore = screenToWorldX(anchorScreenX);
        double wzBefore = screenToWorldZ(anchorScreenY);
        zoom = Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, zoom * factor));
        double wxAfter = screenToWorldX(anchorScreenX);
        double wzAfter = screenToWorldZ(anchorScreenY);
        centerX += (wxBefore - wxAfter);
        centerZ += (wzBefore - wzAfter);
    }

    private float worldToScreenX(double wx) {
        return (float) (x + w * 0.5 + (wx - centerX) * zoom);
    }

    private float worldToScreenY(double wz) {
        return (float) (y + h * 0.5 + (wz - centerZ) * zoom);
    }

    private double screenToWorldX(double sx) {
        return centerX + (sx - (x + w * 0.5)) / zoom;
    }

    private double screenToWorldZ(double sy) {
        return centerZ + (sy - (y + h * 0.5)) / zoom;
    }

    // ---- Rendering (Pure DrawContext) ----

    public void render(DrawContext ctx, TextRenderer tr, NavGraph graph,
                       double playerX, double playerZ, boolean hasPlayer,
                       double[] customStartXyz, String customStartLabel,
                       List<ClientNavState.ViaPoint> viaPoints,
                       double[] destXyz, String destLabel,
                       int mouseX, int mouseY) {
        NavDrawUtil.fillRoundedPanel(ctx, x, y, w, h, BG_COLOR, BORDER_COLOR);

        int ix1 = x + 1;
        int iy1 = y + 1;
        int ix2 = x + w - 1;
        int iy2 = y + h - 1;

        ctx.enableScissor(ix1, iy1, ix2, iy2);
        try {
            // P1-6: Batch map grid, background roads, and route line fills in one DrawContext pass
            ctx.draw(() -> {
                drawGrid(ctx, ix1, iy1, ix2, iy2);
                if (graph != null) {
                    drawBackgroundRoads(ctx, graph, ix1, iy1, ix2, iy2);
                }
                if (!routes.isEmpty()) {
                    for (int i = 0; i < routes.size(); i++) {
                        if (i == selectedIndex) continue;
                        drawCandidatePolyline(ctx, graph, routes.get(i), ix1, iy1, ix2, iy2);
                    }
                }
            });
            if (routes.isEmpty()) {
                // Draw player & destination marker even before routes exist
                if (hasPlayer) {
                    drawPlayerDot(ctx, playerX, playerZ);
                }
                if (destXyz != null && destXyz.length >= 3) {
                    drawPin(ctx, tr, destXyz[0], destXyz[2], 0xFFF59E0B,
                            Text.translatable("screen.frankrail_nav.map.pin_dest").getString(),
                            destLabel, ix1, iy1, ix2, iy2);
                }
                String emptyMsg = Text.translatable("screen.frankrail_nav.no_route_selected").getString();
                ctx.drawCenteredTextWithShadow(tr, NavDrawUtil.trimToWidth(tr, emptyMsg, w - 20),
                        x + w / 2, y + h / 2 - 4, 0xFF64748B);
            } else {
                // 2) Active / selected route (batched TGE0 curved polylines + transit line badges)
                NavRoute active = routes.get(Math.min(selectedIndex, routes.size() - 1));
                drawActiveRoute(ctx, tr, graph, active, ix1, iy1, ix2, iy2);

                // 3) Live player position
                if (hasPlayer) {
                    drawPlayerDot(ctx, playerX, playerZ);
                }

                // 4) Start / Via / Destination pins
                drawRouteEndpoints(ctx, tr, active, customStartXyz, customStartLabel,
                        viaPoints, destXyz, destLabel, ix1, iy1, ix2, iy2);
            }

            // Bottom legend & scale bar
            drawLegendAndScale(ctx, tr);
            // Top-right zoom / recenter controls
            drawControls(ctx, tr, mouseX, mouseY);
        } finally {
            ctx.disableScissor();
        }
    }

    private void drawGrid(DrawContext ctx, int x1, int y1, int x2, int y2) {
        double rawStep = 64.0 / zoom;
        double step = pickNiceStep(rawStep);
        double minW = screenToWorldX(x1);
        double maxW = screenToWorldX(x2);
        double minN = screenToWorldZ(y1);
        double maxN = screenToWorldZ(y2);

        double startX = Math.floor(minW / step) * step;
        for (double wx = startX; wx <= maxW; wx += step) {
            int sx = Math.round(worldToScreenX(wx));
            if (sx > x1 && sx < x2) {
                ctx.fill(sx, y1, sx + 1, y2, GRID_COLOR);
            }
        }
        double startZ = Math.floor(minN / step) * step;
        for (double wz = startZ; wz <= maxN; wz += step) {
            int sy = Math.round(worldToScreenY(wz));
            if (sy > y1 && sy < y2) {
                ctx.fill(x1, sy, x2, sy + 1, GRID_COLOR);
            }
        }
    }

    private void drawBackgroundRoads(DrawContext ctx, NavGraph graph, int x1, int y1, int x2, int y2) {
        List<RoadEdge> edges = graph.edges();
        if (edges == null || edges.isEmpty()) {
            return;
        }
        double minX = screenToWorldX(x1) - 64.0;
        double maxX = screenToWorldX(x2) + 64.0;
        double minZ = screenToWorldZ(y1) - 64.0;
        double maxZ = screenToWorldZ(y2) + 64.0;

        int drawn = 0;
        int stride = zoom < 0.08 ? 4 : (zoom < 0.18 ? 2 : 1);
        int thickness = zoom >= 0.6 ? 2 : 1;
        for (int i = 0; i < edges.size() && drawn < 520; i += stride) {
            RoadEdge edge = edges.get(i);
            float[] xyz = edge.xyz();
            if (xyz == null || xyz.length < 6) continue;
            float ax = xyz[0];
            float az = xyz[2];
            float bx = xyz[xyz.length - 3];
            float bz = xyz[xyz.length - 1];
            if (Math.max(ax, bx) < minX || Math.min(ax, bx) > maxX
                    || Math.max(az, bz) < minZ || Math.min(az, bz) > maxZ) {
                continue;
            }
            if (zoom < 0.12 && edge.widthM() < 5.0f) {
                continue;
            }
            NavDrawUtil.drawThickLine(ctx,
                    worldToScreenX(ax), worldToScreenY(az),
                    worldToScreenX(bx), worldToScreenY(bz),
                    thickness, ROAD_CONTEXT_COLOR, x1, y1, x2, y2);
            drawn++;
        }
    }

    private void drawCandidatePolyline(DrawContext ctx, NavGraph graph, NavRoute route, int x1, int y1, int x2, int y2) {
        List<double[]> pts = TransitGeometryResolver.buildDisplayMapPoints(graph, route);
        if (pts == null || pts.size() < 2) {
            pts = route.smoothedMapPoints();
        }
        if (pts == null || pts.size() < 2) {
            return;
        }
        for (int i = 0; i + 1 < pts.size(); i++) {
            double[] a = pts.get(i);
            double[] b = pts.get(i + 1);
            if (a.length < 3 || b.length < 3) continue;
            NavDrawUtil.drawDashedLine(ctx,
                    worldToScreenX(a[0]), worldToScreenY(a[2]),
                    worldToScreenX(b[0]), worldToScreenY(b[2]),
                    2, 5.0f, 4.0f, ALT_ROUTE_COLOR, x1, y1, x2, y2);
        }
    }

    private void drawActiveRoute(DrawContext ctx, TextRenderer tr, NavGraph graph, NavRoute active,
                                 int x1, int y1, int x2, int y2) {
        List<NavLeg> legs = active.legs();
        if (legs == null || legs.isEmpty()) {
            // Fallback to smoothedMapPoints directly
            List<double[]> pts = active.smoothedMapPoints();
            for (int i = 0; i + 1 < pts.size(); i++) {
                double[] a = pts.get(i);
                double[] b = pts.get(i + 1);
                if (a.length < 3 || b.length < 3) continue;
                int rgb = a.length >= 5 ? NavDrawUtil.ensureOpaqueRgb((int) a[4], DRIVE_COLOR) : DRIVE_COLOR;
                NavDrawUtil.drawThickLine(ctx,
                        worldToScreenX(a[0]), worldToScreenY(a[2]),
                        worldToScreenX(b[0]), worldToScreenY(b[2]),
                        3, rgb, x1, y1, x2, y2);
            }
            return;
        }

        ensureActiveDisplays(graph);

        // Pass 1 & Pass 2: batched dark casing + mode-colored core fills (TGE0 curved rails + dashed air/fallback)
        ctx.draw(() -> {
            for (int li = 0; li < legs.size(); li++) {
                TransitGeometryResolver.ResolvedLegDisplay disp = li < cachedActiveLegDisplays.size()
                        ? cachedActiveLegDisplays.get(li) : null;
                List<double[]> pts = disp != null ? disp.points() : legs.get(li).polylineXyz();
                if (pts == null || pts.size() < 2) continue;
                if (disp != null && disp.dashed() && legs.get(li).kind() == NavLeg.LegKind.TRANSIT) {
                    continue; // Dashed air/fallback hops don't draw solid casing
                }
                int casingWidth = legs.get(li).kind() == NavLeg.LegKind.TRANSIT ? 6 : 5;
                for (int i = 0; i + 1 < pts.size(); i++) {
                    double[] a = pts.get(i);
                    double[] b = pts.get(i + 1);
                    if (a.length < 3 || b.length < 3) continue;
                    NavDrawUtil.drawThickLine(ctx,
                            worldToScreenX(a[0]), worldToScreenY(a[2]),
                            worldToScreenX(b[0]), worldToScreenY(b[2]),
                            casingWidth, CASING_COLOR, x1, y1, x2, y2);
                }
            }
            for (int li = 0; li < legs.size(); li++) {
                NavLeg leg = legs.get(li);
                TransitGeometryResolver.ResolvedLegDisplay disp = li < cachedActiveLegDisplays.size()
                        ? cachedActiveLegDisplays.get(li) : null;
                List<double[]> pts = disp != null ? disp.points() : leg.polylineXyz();
                if (pts == null || pts.size() < 2) continue;

                int color = switch (leg.kind()) {
                    case DRIVE -> DRIVE_COLOR;
                    case WALK -> WALK_COLOR;
                    case TRANSIT -> NavDrawUtil.ensureOpaqueRgb(leg.colorRgb(), DEFAULT_TRANSIT_COLOR);
                };
                int width = leg.kind() == NavLeg.LegKind.TRANSIT ? 4 : 3;
                boolean dashed = (leg.kind() == NavLeg.LegKind.WALK) || (disp != null && disp.dashed());

                for (int i = 0; i + 1 < pts.size(); i++) {
                    double[] a = pts.get(i);
                    double[] b = pts.get(i + 1);
                    if (a.length < 3 || b.length < 3) continue;
                    if (dashed) {
                        NavDrawUtil.drawDashedLine(ctx,
                                worldToScreenX(a[0]), worldToScreenY(a[2]),
                                worldToScreenX(b[0]), worldToScreenY(b[2]),
                                leg.kind() == NavLeg.LegKind.TRANSIT ? 3 : 2,
                                6.0f, 4.0f, color, x1, y1, x2, y2);
                    } else {
                        NavDrawUtil.drawThickLine(ctx,
                                worldToScreenX(a[0]), worldToScreenY(a[2]),
                                worldToScreenX(b[0]), worldToScreenY(b[2]),
                                width, color, x1, y1, x2, y2);
                    }
                }
            }
        });

        // Pass 3: station transfer rings, exit labels, and P1.1 collision-aware colored transit line badges
        List<int[]> placedLabels = new ArrayList<>();
        for (int li = 0; li < legs.size(); li++) {
            NavLeg leg = legs.get(li);
            if (leg.kind() == NavLeg.LegKind.TRANSIT) {
                int color = NavDrawUtil.ensureOpaqueRgb(leg.colorRgb(), DEFAULT_TRANSIT_COLOR);
                StationExit entry = leg.entryExit();
                if (entry != null) {
                    drawTransferNode(ctx, tr, entry.x(), entry.z(), color,
                            formatExitBadge(entry), placedLabels, x1, y1, x2, y2);
                }
                StationExit alight = leg.alightExit();
                if (alight != null) {
                    drawTransferNode(ctx, tr, alight.x(), alight.z(), color,
                            formatExitBadge(alight), placedLabels, x1, y1, x2, y2);
                }
            }
        }
        for (int li = 0; li < legs.size(); li++) {
            NavLeg leg = legs.get(li);
            if (leg.kind() != NavLeg.LegKind.TRANSIT || li >= cachedActiveLegDisplays.size()) {
                continue;
            }
            TransitGeometryResolver.ResolvedLegDisplay disp = cachedActiveLegDisplays.get(li);
            if (disp.label() == null || disp.label().isBlank() || disp.badgeMidpoint() == null) {
                continue;
            }
            double[] mid = visiblePolylineMidpoint(disp.points(), x1, y1, x2, y2, disp.badgeMidpoint());
            int color = NavDrawUtil.ensureOpaqueRgb(disp.colorRgb(), DEFAULT_TRANSIT_COLOR);
            drawTransitLineBadge(ctx, tr, mid[0], mid[2], color, disp.label(), disp.shortLabel(),
                    placedLabels, x1, y1, x2, y2);
        }
    }

    private double[] visiblePolylineMidpoint(List<double[]> pts, int x1, int y1, int x2, int y2, double[] fallback) {
        if (pts == null || pts.isEmpty()) return fallback;
        List<double[]> visible = new ArrayList<>();
        for (double[] p : pts) {
            if (p == null || p.length < 3) continue;
            float sx = worldToScreenX(p[0]);
            float sy = worldToScreenY(p[2]);
            if (sx >= x1 + 8 && sx <= x2 - 8 && sy >= y1 + 18 && sy <= y2 - 22) {
                visible.add(p);
            }
        }
        if (visible.isEmpty()) return fallback;
        return visible.get(visible.size() / 2);
    }

    private void drawTransitLineBadge(DrawContext ctx, TextRenderer tr, double wx, double wz,
                                      int lineColor, String label, String shortLabel,
                                      List<int[]> placedLabels, int x1, int y1, int x2, int y2) {
        int sx = Math.round(worldToScreenX(wx));
        int sy = Math.round(worldToScreenY(wz));
        if (sx < x1 - 4 || sx > x2 + 4 || sy < y1 - 4 || sy > y2 + 4) {
            return;
        }
        String text = NavDrawUtil.trimToWidth(tr, label, Math.min(118, Math.max(48, (x2 - x1) / 2)));
        int pw = tr.getWidth(text) + 8;
        int ph = 12;
        int[][] offsets = {{0, -ph / 2}, {0, -ph - 5}, {0, 6}, {pw / 2 + 6, -ph / 2}, {-pw / 2 - 6, -ph / 2}};
        int chosenX = -1;
        int chosenY = -1;
        for (int[] off : offsets) {
            int cx = Math.max(x1 + 4, Math.min(x2 - pw - 4, sx - pw / 2 + off[0]));
            int cy = Math.max(y1 + 20, Math.min(y2 - ph - 22, sy + off[1]));
            if (!overlapsAny(cx, cy, pw, ph, placedLabels)) {
                chosenX = cx;
                chosenY = cy;
                break;
            }
        }
        if (chosenX < 0 && shortLabel != null && !shortLabel.isBlank() && !shortLabel.equals(label)) {
            text = NavDrawUtil.trimToWidth(tr, shortLabel, 76);
            pw = tr.getWidth(text) + 8;
            int cx = Math.max(x1 + 4, Math.min(x2 - pw - 4, sx - pw / 2));
            int cy = Math.max(y1 + 20, Math.min(y2 - ph - 22, sy - ph / 2));
            if (!overlapsAny(cx, cy, pw, ph, placedLabels)) {
                chosenX = cx;
                chosenY = cy;
            }
        }
        if (chosenX < 0) {
            return;
        }
        placedLabels.add(new int[]{chosenX, chosenY, pw, ph});
        NavDrawUtil.fillRoundedPanel(ctx, chosenX, chosenY, pw, ph,
                NavDrawUtil.withAlpha(lineColor, 240), 0xCCFFFFFF);
        ctx.drawTextWithShadow(tr, text, chosenX + 4, chosenY + 2, NavDrawUtil.contrastingTextColor(lineColor));
    }

    private static boolean overlapsAny(int lx, int ly, int pw, int ph, List<int[]> placed) {
        for (int[] r : placed) {
            if (rectsOverlap(lx, ly, pw, ph, r[0], r[1], r[2], r[3])) {
                return true;
            }
        }
        return false;
    }

    private void drawTransferNode(DrawContext ctx, TextRenderer tr, double wx, double wz,
                                  int lineColor, String label, List<int[]> placedLabels,
                                  int x1, int y1, int x2, int y2) {
        int sx = Math.round(worldToScreenX(wx));
        int sy = Math.round(worldToScreenY(wz));
        if (sx < x1 - 20 || sx > x2 + 20 || sy < y1 - 20 || sy > y2 + 20) {
            return;
        }
        NavDrawUtil.drawCircleDot(ctx, sx, sy, 4, 0xFF0F172A, lineColor);
        if (label == null || label.isBlank()) {
            return;
        }
        String clean = NavDrawUtil.trimToWidth(tr, label, 96);
        int pw = tr.getWidth(clean) + 8;
        int ph = 12;
        int lx = Math.max(x1 + 3, Math.min(x2 - pw - 3, sx - pw / 2));
        int ly = sy - ph - 7;
        if (ly < y1 + 4) {
            ly = sy + 7;
        }
        for (int[] rect : placedLabels) {
            if (rectsOverlap(lx, ly, pw, ph, rect[0], rect[1], rect[2], rect[3])) {
                ly = sy + 8;
                break;
            }
        }
        placedLabels.add(new int[]{lx, ly, pw, ph});
        NavDrawUtil.fillRoundedPanel(ctx, lx, ly, pw, ph, NavDrawUtil.withAlpha(lineColor, 232), 0x60FFFFFF);
        ctx.drawTextWithShadow(tr, clean, lx + 4, ly + 2, NavDrawUtil.contrastingTextColor(lineColor));
    }

    private void drawRouteEndpoints(DrawContext ctx, TextRenderer tr, NavRoute active,
                                    double[] customStartXyz, String customStartLabel,
                                    List<ClientNavState.ViaPoint> viaPoints,
                                    double[] destXyz, String destLabel,
                                    int x1, int y1, int x2, int y2) {
        double[] startPt = customStartXyz;
        double[] endPt = destXyz;

        List<double[]> pts = active.smoothedMapPoints();
        if (pts != null && !pts.isEmpty()) {
            if (startPt == null) startPt = pts.get(0);
            if (endPt == null) endPt = pts.get(pts.size() - 1);
        }

        if (viaPoints != null) {
            for (ClientNavState.ViaPoint via : viaPoints) {
                drawPin(ctx, tr, via.x(), via.z(), 0xFFA855F7,
                        Text.translatable("screen.frankrail_nav.map.pin_via").getString(),
                        via.label(), x1, y1, x2, y2);
            }
        }
        if (startPt != null && startPt.length >= 3) {
            drawPin(ctx, tr, startPt[0], startPt[2], 0xFF38BDF8,
                    Text.translatable("screen.frankrail_nav.map.pin_start").getString(),
                    customStartLabel, x1, y1, x2, y2);
        }
        if (endPt != null && endPt.length >= 3) {
            drawPin(ctx, tr, endPt[0], endPt[2], 0xFFF59E0B,
                    Text.translatable("screen.frankrail_nav.map.pin_dest").getString(),
                    destLabel, x1, y1, x2, y2);
        }
    }

    private void drawPin(DrawContext ctx, TextRenderer tr, double wx, double wz,
                         int color, String tag, String label,
                         int x1, int y1, int x2, int y2) {
        int sx = Math.round(worldToScreenX(wx));
        int sy = Math.round(worldToScreenY(wz));
        if (sx < x1 - 12 || sx > x2 + 12 || sy < y1 - 12 || sy > y2 + 12) {
            return;
        }
        NavDrawUtil.drawCircleDot(ctx, sx, sy, 5, color, 0xFFFFFFFF);
        if (tag != null && !tag.isEmpty()) {
            ctx.drawCenteredTextWithShadow(tr, tag, sx, sy - 4, NavDrawUtil.contrastingTextColor(color));
        }
        if (label != null && !label.isBlank()) {
            String trimmed = NavDrawUtil.trimToWidth(tr, label, 100);
            int lw = tr.getWidth(trimmed) + 8;
            int lx = Math.max(x1 + 3, Math.min(x2 - lw - 3, sx - lw / 2));
            int ly = Math.max(y1 + 3, sy - 20);
            NavDrawUtil.fillRoundedPanel(ctx, lx, ly, lw, 12, 0xDD0F172A, NavDrawUtil.withAlpha(color, 180));
            ctx.drawTextWithShadow(tr, trimmed, lx + 4, ly + 2, 0xFFF8FAFC);
        }
    }

    private void drawPlayerDot(DrawContext ctx, double px, double pz) {
        int sx = Math.round(worldToScreenX(px));
        int sy = Math.round(worldToScreenY(pz));
        if (sx >= x + 4 && sx <= x + w - 4 && sy >= y + 4 && sy <= y + h - 4) {
            NavDrawUtil.drawCircleDot(ctx, sx, sy, 3, 0xFF38BDF8, 0xFFFFFFFF);
        }
    }

    private void drawLegendAndScale(DrawContext ctx, TextRenderer tr) {
        // Bottom-left compact legend
        int lx = x + 6;
        int ly = y + h - 18;
        String dLbl = Text.translatable("screen.frankrail_nav.legend.drive").getString();
        String tLbl = Text.translatable("screen.frankrail_nav.legend.transit").getString();
        String wLbl = Text.translatable("screen.frankrail_nav.legend.walk").getString();
        String aLbl = Text.translatable("screen.frankrail_nav.legend.alt").getString();

        int legW = 14 + tr.getWidth(dLbl) + 18 + tr.getWidth(tLbl) + 18 + tr.getWidth(wLbl) + 18 + tr.getWidth(aLbl);
        if (legW + 76 < w) {
            NavDrawUtil.fillRoundedPanel(ctx, lx, ly, legW, 13, 0xD80B111A, 0x4494A3B8);
            int cx = lx + 5;
            cx = drawLegendItem(ctx, tr, cx, ly + 2, DRIVE_COLOR, dLbl);
            cx = drawLegendItem(ctx, tr, cx, ly + 2, DEFAULT_TRANSIT_COLOR, tLbl);
            cx = drawLegendItem(ctx, tr, cx, ly + 2, WALK_COLOR, wLbl);
            drawLegendItem(ctx, tr, cx, ly + 2, ALT_ROUTE_COLOR, aLbl);
        }

        // Bottom-right scale bar
        double targetBlocks = 48.0 / zoom;
        double scaleBlocks = pickNiceStep(targetBlocks);
        int barPx = Math.max(16, Math.min(80, (int) Math.round(scaleBlocks * zoom)));
        String scaleText = NavDrawUtil.formatDistance(scaleBlocks);
        int sbW = Math.max(barPx, tr.getWidth(scaleText)) + 10;
        int sbX = x + w - sbW - 6;
        int sbY = y + h - 19;
        NavDrawUtil.fillRoundedPanel(ctx, sbX, sbY, sbW, 14, 0xD80B111A, 0x4494A3B8);
        ctx.drawCenteredTextWithShadow(tr, scaleText, sbX + sbW / 2, sbY + 2, 0xFFCBD5E1);
        int barLeft = sbX + (sbW - barPx) / 2;
        ctx.fill(barLeft, sbY + 11, barLeft + barPx, sbY + 12, 0xFFE2E8F0);
        ctx.fill(barLeft, sbY + 9, barLeft + 1, sbY + 12, 0xFFE2E8F0);
        ctx.fill(barLeft + barPx - 1, sbY + 9, barLeft + barPx, sbY + 12, 0xFFE2E8F0);
    }

    private int drawLegendItem(DrawContext ctx, TextRenderer tr, int cx, int ty, int color, String label) {
        ctx.fill(cx, ty + 3, cx + 8, ty + 6, color);
        ctx.drawTextWithShadow(tr, label, cx + 10, ty, 0xFFCBD5E1);
        return cx + 14 + tr.getWidth(label);
    }

    private void drawControls(DrawContext ctx, TextRenderer tr, int mx, int my) {
        drawMiniBtn(ctx, tr, btnZoomInX, btnZoomInY, CTRL_SIZE, CTRL_SIZE, "+",
                hit(mx, my, btnZoomInX, btnZoomInY, CTRL_SIZE, CTRL_SIZE));
        drawMiniBtn(ctx, tr, btnZoomOutX, btnZoomOutY, CTRL_SIZE, CTRL_SIZE, "-",
                hit(mx, my, btnZoomOutX, btnZoomOutY, CTRL_SIZE, CTRL_SIZE));
        String fitText = Text.translatable("screen.frankrail_nav.action.recenter").getString();
        drawMiniBtn(ctx, tr, btnFitX, btnFitY, 21, CTRL_SIZE, NavDrawUtil.trimToWidth(tr, fitText, 19),
                hit(mx, my, btnFitX, btnFitY, 21, CTRL_SIZE));

        // Top-left subtle interaction hint
        String hint = Text.translatable("screen.frankrail_nav.map.hint").getString();
        int maxHintW = Math.max(0, btnFitX - x - 14);
        if (maxHintW > 48) {
            String tHint = NavDrawUtil.trimToWidth(tr, hint, maxHintW);
            int hw = tr.getWidth(tHint) + 8;
            NavDrawUtil.fillRoundedPanel(ctx, x + 6, y + 6, hw, 12, 0xB80B111A, 0x3394A3B8);
            ctx.drawTextWithShadow(tr, tHint, x + 10, y + 8, 0xFF94A3B8);
        }
    }

    private void drawMiniBtn(DrawContext ctx, TextRenderer tr, int bx, int by, int bw, int bh,
                             String label, boolean hovered) {
        int bg = hovered ? 0xE625354C : 0xCC131E2E;
        int border = hovered ? 0xFF38BDF8 : 0x6694A3B8;
        NavDrawUtil.fillRoundedPanel(ctx, bx, by, bw, bh, bg, border);
        ctx.drawCenteredTextWithShadow(tr, label, bx + bw / 2, by + (bh - tr.fontHeight) / 2 + 1, 0xFFF1F5F9);
    }

    private static String formatExitBadge(StationExit exit) {
        if (NavDrawUtil.isChineseLocale()) {
            String st = exit.stationNameZh() == null ? "" : exit.stationNameZh().trim();
            String code = exit.exitCode() == null ? "" : exit.exitCode().trim();
            if (code.isEmpty()) return st;
            if (st.isEmpty()) return code;
            return st + " " + code + (code.endsWith("口") ? "" : "口");
        }
        return ClientNavState.get().bilingualLookup().formatStationExit(exit, false);
    }

    private static boolean rectsOverlap(int ax, int ay, int aw, int ah, int bx, int by, int bw, int bh) {
        return ax < bx + bw + 3 && ax + aw + 3 > bx && ay < by + bh + 3 && ay + ah + 3 > by;
    }

    private static boolean hit(double mx, double my, int rx, int ry, int rw, int rh) {
        return mx >= rx && mx <= rx + rw && my >= ry && my <= ry + rh;
    }

    private static double pickNiceStep(double raw) {
        double[] nice = {10, 20, 50, 100, 200, 500, 1000, 2000, 5000, 10000};
        for (double n : nice) {
            if (n >= raw) return n;
        }
        return 10000;
    }
}
