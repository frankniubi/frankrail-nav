package ai.frankrail.nav.client;

import ai.frankrail.nav.core.HudStyle;
import ai.frankrail.nav.core.NavGraph;
import ai.frankrail.nav.core.NavLeg;
import ai.frankrail.nav.core.NavPlanResult;
import ai.frankrail.nav.core.NavPreferences;
import ai.frankrail.nav.core.NavRoute;
import ai.frankrail.nav.core.NavRouter;
import ai.frankrail.nav.core.NavSearch;
import ai.frankrail.nav.core.NavTarget;
import ai.frankrail.nav.core.NavTextFormatter;
import ai.frankrail.nav.core.RoadEdge;
import ai.frankrail.nav.core.SearchCandidate;
import ai.frankrail.nav.core.StationExit;
import ai.frankrail.nav.core.TravelProfile;
import ai.frankrail.nav.net.RouteJudgeClient;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.text.OrderedText;
import net.minecraft.text.Text;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Primary Travel Navigation Screen ({@code J} key, Navigator item, or map shortcut).
 *
 * <p>Features instant local search (Chinese, English, Pinyin full/initials, {@code X Z} coords),
 * category tabs ({@code 车站出入口 / 道路目录 / 常用收藏 / 最近历史}), mode &amp; avoidance pills
 * with immediate Top-3 re-planning, route comparison cards, and an interactive zoomable/pannable
 * 2D route overview canvas. Pure {@link DrawContext} rendering (100% Sodium &amp; VulkanMod safe).
 */
public final class NavMainScreen extends Screen {

    private enum CategoryTab {
        EXITS("screen.frankrail_nav.tab.exits"),
        ROADS("screen.frankrail_nav.tab.roads"),
        FAVORITES("screen.frankrail_nav.tab.favorites"),
        RECENT("screen.frankrail_nav.tab.recent");

        final String langKey;

        CategoryTab(String langKey) {
            this.langKey = langKey;
        }
    }

    private record HitRect(int x, int y, int w, int h, Runnable onClick) {
        boolean contains(double mx, double my) {
            return mx >= x && mx <= x + w && my >= y && my <= y + h;
        }
    }

    private static final ExecutorService PLAN_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "frankrail-nav-screen-plan");
        t.setDaemon(true);
        return t;
    });

    private final ClientNavState state = ClientNavState.get();
    private final NavRouteMapCanvas mapCanvas = new NavRouteMapCanvas();
    private final List<HitRect> clickTargets = new ArrayList<>();
    private final AtomicInteger planSeq = new AtomicInteger();

    private TextFieldWidget searchField;
    private String pendingSearchPrefill;
    private CategoryTab activeTab = CategoryTab.EXITS;
    private boolean moreOptionsExpanded = false;
    private boolean settingsOpen = false;

    // Search / Browse state
    private List<SearchCandidate> displayCandidates = List.of();
    private int listScrollOffset = 0;
    private boolean showingRoutes = false;

    // Destination & Top-3 Plan state
    private SearchCandidate selectedDest;
    private boolean selectedDestUnknownY = false;
    private boolean selectedDestIsStationExit = false;
    private boolean planningInProgress = false;
    private String planFailureReason = "";
    private List<NavRoute> plannedRoutes = List.of();
    private Set<Integer> verifiedRouteIndices = Set.of();
    private int previewRouteIndex = 0;

    // Layout geometry
    private int panelX, panelY, panelW, panelH;
    private int leftColX, leftColY, leftColW, leftColH;
    private int rightColX, rightColY, rightColW, rightColH;

    public NavMainScreen() {
        super(Text.translatable("screen.frankrail_nav.title"));
    }

    public void prefillSearch(String query) {
        this.pendingSearchPrefill = query;
        this.showingRoutes = false;
    }

    public void preselectDestination(double x, double y, double z, String label) {
        preselectDestination(x, y, z, label, false);
    }

    public void preselectDestination(double x, double y, double z, String label, boolean unknownY) {
        String safe = (label == null || label.isBlank())
                ? String.format(java.util.Locale.ROOT, "(%.0f, %.0f)", x, z)
                : label.trim();
        this.selectedDest = new SearchCandidate(
                "coord:" + Math.round(x) + "," + Math.round(z),
                SearchCandidate.Category.COORDINATE,
                safe,
                String.format(java.util.Locale.ROOT, "X %.0f, Y %.0f, Z %.0f", x, y, z),
                x, y, z, 0L, ""
        );
        this.selectedDestUnknownY = unknownY;
        this.selectedDestIsStationExit = false;
        this.showingRoutes = true;
    }

    @Override
    public boolean shouldPause() {
        return false;
    }

    @Override
    protected void init() {
        super.init();
        computeLayout();
        state.syncManager().refreshDiskUsageAsync();

        String prevText = searchField != null ? searchField.getText()
                : (pendingSearchPrefill != null ? pendingSearchPrefill : "");
        pendingSearchPrefill = null;

        int searchW = Math.max(120, leftColW);
        searchField = new TextFieldWidget(
                this.textRenderer,
                leftColX,
                panelY + 28,
                searchW,
                18,
                Text.translatable("screen.frankrail_nav.search_placeholder")
        );
        searchField.setMaxLength(80);
        searchField.setPlaceholder(Text.translatable("screen.frankrail_nav.search_placeholder"));
        searchField.setText(prevText);
        searchField.setChangedListener(text -> {
            listScrollOffset = 0;
            if (text != null && !text.isBlank()) {
                showingRoutes = false;
            }
            refreshCandidateList();
        });
        addDrawableChild(searchField);

        // If already actively navigating and no explicit destination was preselected, show active routes immediately
        if (selectedDest == null && state.isActive() && !state.candidates().isEmpty()) {
            double[] dxyz = state.destXyz();
            double dx = dxyz != null ? dxyz[0] : 0.0;
            double dy = dxyz != null ? dxyz[1] : 64.0;
            double dz = dxyz != null ? dxyz[2] : 0.0;
            this.selectedDest = new SearchCandidate(
                    "active",
                    SearchCandidate.Category.LANDMARK,
                    state.destNameZh(),
                    String.format(java.util.Locale.ROOT, "X %.0f, Z %.0f", dx, dz),
                    dx, dy, dz, 0L, ""
            );
            this.plannedRoutes = state.candidates();
            this.previewRouteIndex = state.activeRouteIndex();
            this.showingRoutes = true;
            mapCanvas.setRoutes(plannedRoutes, previewRouteIndex, true, playerX(), playerZ());
        } else if (selectedDest != null && plannedRoutes.isEmpty()) {
            triggerRoutePlan();
        } else {
            mapCanvas.setRoutes(plannedRoutes, previewRouteIndex, true, playerX(), playerZ());
        }

        refreshCandidateList();
        if (!showingRoutes) {
            setInitialFocus(searchField);
        }
    }

    private void computeLayout() {
        panelW = Math.max(360, Math.min(this.width - 20, 620));
        panelH = Math.max(210, Math.min(this.height - 20, 346));
        panelX = (this.width - panelW) / 2;
        panelY = (this.height - panelH) / 2;

        int innerX = panelX + 10;
        int innerW = panelW - 20;
        int splitGap = 10;
        leftColW = Math.max(190, (int) (innerW * 0.56));
        rightColW = Math.max(130, innerW - leftColW - splitGap);
        leftColX = innerX;
        rightColX = leftColX + leftColW + splitGap;

        boolean showTransitRow = state.preferences().profile().isTransitProfile();
        int transitRowH = showTransitRow ? 21 : 0;
        int filterExtraH = (showTransitRow && moreOptionsExpanded) ? 21 : 0;
        int settingsExtraH = settingsOpen ? 58 : 0;
        int bodyTop = panelY + 73 + transitRowH + filterExtraH + settingsExtraH;
        int bodyBottom = panelY + panelH - 10;
        leftColY = bodyTop;
        leftColH = Math.max(72, bodyBottom - bodyTop);
        rightColY = bodyTop;
        rightColH = leftColH;

        mapCanvas.setBounds(rightColX, rightColY, rightColW, rightColH);
    }

    @Override
    public void tick() {
        super.tick();
        if (searchField != null) {
            searchField.tick();
        }
    }

    // ---- Candidate Search & Category Browsing ----

    private void refreshCandidateList() {
        String query = searchField == null ? "" : searchField.getText().trim();
        NavGraph graph = state.graph();
        double px = playerX();
        double pz = playerZ();

        if (!query.isEmpty()) {
            if (graph != null) {
                this.displayCandidates = NavSearch.search(graph, query, px, pz, 40, state.preferences().profile());
            } else {
                this.displayCandidates = List.of();
            }
            return;
        }

        switch (activeTab) {
            case FAVORITES -> {
                List<SearchCandidate> list = new ArrayList<>();
                for (NavFavoritesStore.SavedPlace p : state.favorites().getFavorites()) {
                    list.add(new SearchCandidate(
                            p.id(),
                            p.stationId() != 0 ? SearchCandidate.Category.STATION_EXIT : SearchCandidate.Category.LANDMARK,
                            p.titleZh(), p.subtitleZh(), p.x(), p.y(), p.z(), p.stationId(), p.exitCode()
                    ));
                }
                this.displayCandidates = list;
            }
            case RECENT -> {
                List<SearchCandidate> list = new ArrayList<>();
                for (NavFavoritesStore.SavedPlace p : state.favorites().getRecent()) {
                    list.add(new SearchCandidate(
                            p.id(),
                            p.stationId() != 0 ? SearchCandidate.Category.STATION_EXIT : SearchCandidate.Category.LANDMARK,
                            p.titleZh(), p.subtitleZh(), p.x(), p.y(), p.z(), p.stationId(), p.exitCode()
                    ));
                }
                this.displayCandidates = list;
            }
            case EXITS -> {
                if (graph == null || graph.exits().isEmpty()) {
                    this.displayCandidates = List.of();
                    return;
                }
                List<StationExit> sorted = new ArrayList<>(graph.exits());
                sorted.sort(Comparator.comparingDouble(e -> Math.hypot(e.x() - px, e.z() - pz)));
                List<SearchCandidate> list = new ArrayList<>(Math.min(60, sorted.size()));
                for (int i = 0; i < Math.min(60, sorted.size()); i++) {
                    StationExit e = sorted.get(i);
                    String title = e.displayLabelZh();
                    String sub = e.roadHint().isBlank() ? e.stationNameEn() : e.roadHint();
                    list.add(new SearchCandidate(
                            "exit:" + e.id(),
                            SearchCandidate.Category.STATION_EXIT,
                            title, sub, e.x(), e.y(), e.z(), e.stationId(), e.exitCode()
                    ));
                }
                this.displayCandidates = list;
            }
            case ROADS -> {
                if (graph == null || graph.edges().isEmpty()) {
                    this.displayCandidates = List.of();
                    return;
                }
                // Deduplicate road names picking the segment closest to player
                Map<String, RoadEdge> nearestByName = new LinkedHashMap<>();
                Map<String, Double> nearestDist = new LinkedHashMap<>();
                for (RoadEdge edge : graph.edges()) {
                    if (edge.nameZh().isBlank() || edge.pointCount() == 0) continue;
                    int mid = edge.pointCount() / 2;
                    double d = Math.hypot(edge.x(mid) - px, edge.z(mid) - pz);
                    Double prev = nearestDist.get(edge.nameZh());
                    if (prev == null || d < prev) {
                        nearestDist.put(edge.nameZh(), d);
                        nearestByName.put(edge.nameZh(), edge);
                    }
                }
                List<RoadEdge> roads = new ArrayList<>(nearestByName.values());
                roads.sort(Comparator.comparingDouble(e -> nearestDist.getOrDefault(e.nameZh(), Double.MAX_VALUE)));
                List<SearchCandidate> list = new ArrayList<>(Math.min(60, roads.size()));
                for (int i = 0; i < Math.min(60, roads.size()); i++) {
                    RoadEdge e = roads.get(i);
                    int mid = e.pointCount() / 2;
                    list.add(new SearchCandidate(
                            "road:" + e.nameZh(),
                            SearchCandidate.Category.ROAD,
                            e.bilingualName(),
                            NavDrawUtil.isChineseLocale() ? e.nameEn() : "",
                            e.x(mid), e.y(mid), e.z(mid),
                            0L, ""
                    ));
                }
                this.displayCandidates = list;
            }
        }
    }

    // ---- Async Top-3 Planning ----

    private void selectDestinationCandidate(SearchCandidate candidate) {
        if (candidate == null) return;
        this.selectedDest = candidate;
        this.selectedDestUnknownY = false;
        this.selectedDestIsStationExit = (candidate.category() == SearchCandidate.Category.STATION_EXIT);
        this.showingRoutes = true;
        this.previewRouteIndex = 0;
        triggerRoutePlan();
    }

    private void triggerRoutePlan() {
        SearchCandidate dest = this.selectedDest;
        if (dest == null) {
            return;
        }
        NavGraph graph = state.graph();
        if (graph == null) {
            this.planFailureReason = Text.translatable("screen.frankrail_nav.graph_loading").getString();
            this.plannedRoutes = List.of();
            this.planningInProgress = false;
            return;
        }

        double[] customStart = state.customStartXyz();
        double sx = customStart != null ? customStart[0] : playerX();
        double sy = customStart != null ? customStart[1] : playerY();
        double sz = customStart != null ? customStart[2] : playerZ();
        boolean startUnknownY = customStart != null && state.customStartUnknownY();
        boolean goalUnknownY = this.selectedDestUnknownY;
        NavTarget navTarget = NavTarget.fromSearchCandidate(dest, goalUnknownY);
        NavPreferences prefs = ClientNavState.effectivePreferencesForPlayer(this.client, state.preferences());

        int seq = planSeq.incrementAndGet();
        final long genId = state.nextPlanGenerationId();
        this.planningInProgress = true;
        this.planFailureReason = "";
        this.verifiedRouteIndices = Set.of();

        PLAN_EXECUTOR.execute(() -> {
            NavPlanResult result;
            try {
                result = NavRouter.plan(graph, sx, sy, sz, startUnknownY, navTarget, prefs);
            } catch (Exception e) {
                result = NavPlanResult.failure("暂时无法规划前往目的地的路线");
            }
            final NavPlanResult finalResult = result;
            MinecraftClient mc = MinecraftClient.getInstance();
            if (mc != null) {
                mc.execute(() -> {
                    if (planSeq.get() != seq) {
                        return;
                    }
                    this.planningInProgress = false;
                    if (finalResult != null && finalResult.ok() && !finalResult.routes().isEmpty()) {
                        List<NavRoute> initialRoutes = List.copyOf(finalResult.routes());
                        this.plannedRoutes = initialRoutes;
                        this.verifiedRouteIndices = Set.of();
                        this.previewRouteIndex = Math.min(this.previewRouteIndex, this.plannedRoutes.size() - 1);
                        this.planFailureReason = "";
                        mapCanvas.setRoutes(this.plannedRoutes, this.previewRouteIndex, true, sx, sz);

                        // Non-blocking Layer 2 route verification (zero UI freeze; seamless update if still current)
                        state.evaluateRoutesAsync(
                                genId, prefs, sx, sy, sz, startUnknownY,
                                dest.x(), dest.y(), dest.z(), dest.titleZh(),
                                initialRoutes,
                                verdict -> {
                                    if (planSeq.get() != seq) {
                                        return;
                                    }
                                    RouteJudgeClient.VerdictApplyResult applied =
                                            RouteJudgeClient.applyVerdictToRoutes(initialRoutes, verdict);
                                    if (!applied.routes().isEmpty()) {
                                        int prevOrig = Math.max(0, Math.min(this.previewRouteIndex, initialRoutes.size() - 1));
                                        int mappedSel = applied.originalIndices().indexOf(prevOrig);
                                        this.plannedRoutes = applied.routes();
                                        this.verifiedRouteIndices = applied.verifiedNewIndices();
                                        this.previewRouteIndex = mappedSel >= 0 ? mappedSel : 0;
                                        if (applied.changed() || applied.filteredAny()) {
                                            mapCanvas.setRoutes(this.plannedRoutes, this.previewRouteIndex, false, sx, sz);
                                        }
                                    }
                                }
                        );
                    } else {
                        this.plannedRoutes = List.of();
                        this.verifiedRouteIndices = Set.of();
                        String rawErr = (finalResult != null && !finalResult.failureReasonZh().isBlank())
                                ? finalResult.failureReasonZh() : "";
                        this.planFailureReason = NavTextFormatter.localizeFailureReason(
                                rawErr, NavDrawUtil.isChineseLocale());
                        mapCanvas.setRoutes(List.of(), 0, true, dest.x(), dest.z());
                    }
                });
            }
        });
    }

    private void onPreferencesChanged(NavPreferences updated, TravelProfile directSub) {
        // P1-11: Do not re-plan an active live trip to route #1 on preference toggle;
        // apply updated preferences locally and re-plan only this screen's preview cards.
        state.setPreferencesLocalOnly(updated, directSub);
        ClientNavState.playUiCue(this.client, 1.15f, 0.35f);
        if (selectedDest != null) {
            NavGraph g = state.graph();
            if (g != null && (selectedDest.category() == SearchCandidate.Category.STATION_EXIT
                    || selectedDest.category() == SearchCandidate.Category.ROAD)) {
                SearchCandidate resolved = NavSearch.resolveForProfile(
                        g, selectedDest, playerX(), playerY(), playerZ(), updated.profile());
                if (resolved != null) {
                    selectedDest = resolved;
                    selectedDestIsStationExit = (resolved.category() == SearchCandidate.Category.STATION_EXIT);
                }
            }
            showingRoutes = true;
            triggerRoutePlan();
        }
    }

    // ---- Rendering (Pure DrawContext) ----

    @Override
    public void render(DrawContext ctx, int mouseX, int mouseY, float delta) {
        computeLayout();
        clickTargets.clear();

        // Dim backdrop
        ctx.fill(0, 0, this.width, this.height, 0x99060A12);

        // Main dialog card
        NavDrawUtil.fillRoundedPanel(ctx, panelX, panelY, panelW, panelH, 0xF5111927, 0xFF2B3E57);

        // Header bar
        renderHeader(ctx, mouseX, mouseY);

        // Tabs right of search box
        renderCategoryTabs(ctx, mouseX, mouseY);

        // Mode switch + conditional transit filter pills (+ expandable settings drawer)
        renderControlsBar(ctx, mouseX, mouseY);

        // Optional Settings sub-panel (offline maps + map label toggle)
        if (settingsOpen) {
            renderSettingsSubPanel(ctx, mouseX, mouseY);
        }

        // Left column: Search list OR Top-3 route comparison cards
        renderLeftColumn(ctx, mouseX, mouseY);

        // Right column: Interactive 2D route overview canvas
        double[] destCoords = selectedDest != null ? new double[]{selectedDest.x(), selectedDest.y(), selectedDest.z()} : null;
        String destTitle = selectedDest != null ? state.formatCandidateTitle(selectedDest) : "";
        mapCanvas.render(
                ctx, this.textRenderer, state.graph(),
                playerX(), playerZ(), this.client != null && this.client.player != null,
                state.customStartXyz(), state.customStartLabel(),
                state.viaPoints(),
                destCoords, destTitle,
                mouseX, mouseY
        );

        // Render child widgets (TextFieldWidget)
        if (searchField != null) {
            searchField.setX(leftColX);
            searchField.setY(panelY + 28);
            searchField.setWidth(leftColW);
        }
        super.render(ctx, mouseX, mouseY, delta);
    }

    private void renderHeader(DrawContext ctx, int mouseX, int mouseY) {
        int hx = panelX + 10;
        int hy = panelY + 7;
        ctx.fill(panelX + 1, panelY + 23, panelX + panelW - 1, panelY + 24, 0x3894A3B8);

        String titleStr = "🧭 " + Text.translatable("screen.frankrail_nav.title").getString();
        ctx.drawTextWithShadow(this.textRenderer, titleStr, hx, hy + 2, 0xFFF8FAFC);

        // Subtle player-facing sync status indicator
        String syncStr = Text.translatable(state.syncManager().isSyncInProgress()
                ? "screen.frankrail_nav.sync.updating"
                : "screen.frankrail_nav.sync.ready").getString();
        int syncX = hx + this.textRenderer.getWidth(titleStr) + 10;
        if (syncX + this.textRenderer.getWidth(syncStr) < panelX + panelW - 180) {
            int dotCol = state.syncManager().isSyncInProgress() ? 0xFFF59E0B : 0xFF10B981;
            ctx.fill(syncX, hy + 5, syncX + 4, hy + 9, dotCol);
            ctx.drawTextWithShadow(this.textRenderer, syncStr, syncX + 7, hy + 2, 0xFF94A3B8);
        }

        // Right-aligned header controls (Close, Stop/Pause if active, Style cycle)
        int curRight = panelX + panelW - 10;

        // Close button
        int closeW = 16;
        curRight -= closeW;
        drawActionButton(ctx, curRight, hy, closeW, 14, "✕", false, 0xFF334155, 0xFF64748B, mouseX, mouseY, this::close);
        curRight -= 5;

        // Settings sub-panel toggle button (Offline maps & display settings)
        String settingsTxt = "⚙ " + Text.translatable("screen.frankrail_nav.action.settings").getString();
        int settingsW = this.textRenderer.getWidth(settingsTxt) + 10;
        curRight -= settingsW;
        drawActionButton(ctx, curRight, hy, settingsW, 14, settingsTxt, settingsOpen,
                settingsOpen ? 0x4438BDF8 : 0xFF1E293B,
                settingsOpen ? 0xFF38BDF8 : 0xFF64748B, mouseX, mouseY, () -> {
                    settingsOpen = !settingsOpen;
                    if (settingsOpen) {
                        state.syncManager().refreshDiskUsageAsync();
                    }
                    computeLayout();
                    ClientNavState.playUiCue(this.client, 1.15f, 0.35f);
                });
        curRight -= 5;

        // Style cycle pill
        String styleName = Text.translatable(styleLangKey(state.hudStyle())).getString();
        String styleBtnTxt = Text.translatable("screen.frankrail_nav.action.style", styleName).getString();
        int styleW = this.textRenderer.getWidth(styleBtnTxt) + 12;
        curRight -= styleW;
        drawActionButton(ctx, curRight, hy, styleW, 14, styleBtnTxt, false, 0xFF1E293B, 0xFF38BDF8, mouseX, mouseY, () -> {
            state.cycleHudStyle();
            ClientNavState.playUiCue(this.client, 1.15f, 0.35f);
        });
        curRight -= 5;

        // Bottom-right Road Mini-Map toggle pill
        boolean miniMapOn = state.isShowRoadMiniMap();
        String miniMapTxt = Text.translatable(miniMapOn
                ? "screen.frankrail_nav.action.minimap_on"
                : "screen.frankrail_nav.action.minimap_off").getString();
        int miniMapW = this.textRenderer.getWidth(miniMapTxt) + 12;
        curRight -= miniMapW;
        drawActionButton(ctx, curRight, hy, miniMapW, 14, miniMapTxt, miniMapOn,
                miniMapOn ? 0x3322D3EE : 0xFF1E293B,
                miniMapOn ? 0xFF22D3EE : 0xFF64748B, mouseX, mouseY, () -> {
                    state.toggleShowRoadMiniMap();
                    ClientNavState.playUiCue(this.client, 1.15f, 0.35f);
                });
        curRight -= 5;

        // Active navigation Pause & Stop buttons
        if (state.isActive()) {
            String stopTxt = Text.translatable("screen.frankrail_nav.action.stop").getString();
            int stopW = this.textRenderer.getWidth(stopTxt) + 10;
            curRight -= stopW;
            drawActionButton(ctx, curRight, hy, stopW, 14, stopTxt, false, 0x55EF4444, 0xFFEF4444, mouseX, mouseY, () -> {
                state.stopNavigation();
                this.showingRoutes = false;
                this.plannedRoutes = List.of();
            });
            curRight -= 4;

            String pauseTxt = Text.translatable(state.isPaused()
                    ? "screen.frankrail_nav.action.resume"
                    : "screen.frankrail_nav.action.pause").getString();
            int pauseW = this.textRenderer.getWidth(pauseTxt) + 10;
            curRight -= pauseW;
            drawActionButton(ctx, curRight, hy, pauseW, 14, pauseTxt, false, 0xFF1E293B, 0xFF94A3B8, mouseX, mouseY, state::togglePause);
        }
    }

    private void renderCategoryTabs(DrawContext ctx, int mouseX, int mouseY) {
        int tx = rightColX;
        int ty = panelY + 28;
        int availW = rightColW;
        CategoryTab[] tabs = CategoryTab.values();
        int gap = 3;
        int tabW = Math.max(28, (availW - gap * (tabs.length - 1)) / tabs.length);

        for (int i = 0; i < tabs.length; i++) {
            CategoryTab tab = tabs[i];
            int bx = tx + i * (tabW + gap);
            int bw = (i == tabs.length - 1) ? (rightColX + rightColW - bx) : tabW;
            boolean sel = (tab == activeTab && !showingRoutes);
            String label = NavDrawUtil.trimToWidth(this.textRenderer, Text.translatable(tab.langKey).getString(), bw - 6);
            int bg = sel ? 0x400EA5E9 : 0xCC1B2638;
            int border = sel ? 0xFF38BDF8 : 0x4494A3B8;
            int txtCol = sel ? 0xFF7DD3FC : 0xFF94A3B8;
            boolean hovered = isHovered(mouseX, mouseY, bx, ty, bw, 18);
            if (hovered && !sel) {
                bg = 0xCC24344D;
                txtCol = 0xFFE2E8F0;
            }
            NavDrawUtil.fillRoundedPanel(ctx, bx, ty, bw, 18, bg, border);
            ctx.drawCenteredTextWithShadow(this.textRenderer, label, bx + bw / 2, ty + 5, txtCol);
            clickTargets.add(new HitRect(bx, ty, bw, 18, () -> {
                activeTab = tab;
                showingRoutes = false;
                listScrollOffset = 0;
                if (searchField != null) {
                    searchField.setText("");
                }
                refreshCandidateList();
                ClientNavState.playUiCue(this.client, 1.1f, 0.3f);
            }));
        }
    }

    private void renderControlsBar(DrawContext ctx, int mouseX, int mouseY) {
        NavPreferences prefs = state.preferences();
        TravelProfile directSub = state.directSubProfile();
        TravelProfile profile = prefs.profile();

        int row1Y = panelY + 51;
        int curX = panelX + 10;

        // P1.3: Clean 4-mode row: Drive | Walk | Drive+Transit | Least Walk
        String driveLbl = Text.translatable("screen.frankrail_nav.mode.drive_only").getString();
        String walkLbl = Text.translatable("screen.frankrail_nav.mode.walk_only").getString();
        String transitLbl = Text.translatable("screen.frankrail_nav.mode.drive_transit").getString();
        String walkTransitLbl = Text.translatable("screen.frankrail_nav.mode.walk_transit").getString();
        int driveW = this.textRenderer.getWidth(driveLbl) + 12;
        int walkW = this.textRenderer.getWidth(walkLbl) + 12;
        int transitW = this.textRenderer.getWidth(transitLbl) + 12;
        int walkTransitW = this.textRenderer.getWidth(walkTransitLbl) + 12;

        drawModePill(ctx, curX, row1Y, driveW, 17, driveLbl, profile == TravelProfile.DRIVE_ONLY, mouseX, mouseY, () ->
                onPreferencesChanged(prefs.withProfile(TravelProfile.DRIVE_ONLY), TravelProfile.DRIVE_ONLY));
        curX += driveW + 3;

        drawModePill(ctx, curX, row1Y, walkW, 17, walkLbl, profile == TravelProfile.WALK_ONLY, mouseX, mouseY, () ->
                onPreferencesChanged(prefs.withProfile(TravelProfile.WALK_ONLY), TravelProfile.WALK_ONLY));
        curX += walkW + 3;

        drawModePill(ctx, curX, row1Y, transitW, 17, transitLbl, profile == TravelProfile.DRIVE_PLUS_TRANSIT, mouseX, mouseY, () ->
                onPreferencesChanged(prefs.withProfile(TravelProfile.DRIVE_PLUS_TRANSIT), directSub));
        curX += transitW + 3;

        drawModePill(ctx, curX, row1Y, walkTransitW, 17, walkTransitLbl, profile == TravelProfile.WALK_PLUS_TRANSIT, mouseX, mouseY, () ->
                onPreferencesChanged(prefs.withProfile(TravelProfile.WALK_PLUS_TRANSIT), directSub));
        curX += walkTransitW + 6;

        // Off-road wheels pill inline when Drive mode is active
        if (profile == TravelProfile.DRIVE_ONLY) {
            String offroadLbl = Text.translatable("screen.frankrail_nav.avoid.offroad").getString();
            int ow = this.textRenderer.getWidth((prefs.allowOffroadWheels() ? "✓ " : "") + offroadLbl) + 10;
            if (curX + ow <= panelX + panelW - 10) {
                drawSubPillInline(ctx, curX, row1Y, offroadLbl, prefs.allowOffroadWheels(), 0xFFF59E0B, mouseX, mouseY, () ->
                        onPreferencesChanged(prefs.withAllowOffroadWheels(!prefs.allowOffroadWheels()), directSub));
            }
        }

        // P1-11 + P1.3: Transit preference pills shown for BOTH Drive+Transit and Walk+Transit (positive ✓ / ✕)
        if (!profile.isTransitProfile()) {
            return;
        }

        int row2Y = panelY + 72;
        int ax = panelX + 10;
        String transitRowLbl = Text.translatable("screen.frankrail_nav.avoid.label").getString();
        ctx.drawTextWithShadow(this.textRenderer, transitRowLbl, ax, row2Y + 4, 0xFF94A3B8);
        ax += this.textRenderer.getWidth(transitRowLbl) + 4;

        ax = drawTransitTogglePill(ctx, ax, row2Y, Text.translatable("screen.frankrail_nav.avoid.hsr").getString(),
                !prefs.avoidHsr(), mouseX, mouseY, () -> onPreferencesChanged(prefs.withAvoidHsr(!prefs.avoidHsr()), directSub));
        ax = drawTransitTogglePill(ctx, ax, row2Y, Text.translatable("screen.frankrail_nav.avoid.airplane").getString(),
                !prefs.avoidAirplane(), mouseX, mouseY, () -> onPreferencesChanged(prefs.withAvoidAirplane(!prefs.avoidAirplane()), directSub));
        ax = drawTransitTogglePill(ctx, ax, row2Y, Text.translatable("screen.frankrail_nav.avoid.metro").getString(),
                !prefs.avoidMetro(), mouseX, mouseY, () -> onPreferencesChanged(prefs.withAvoidMetro(!prefs.avoidMetro()), directSub));

        String boatLbl = Text.translatable("screen.frankrail_nav.avoid.boat").getString();
        String moreLbl = (moreOptionsExpanded ? "▴ " : "+ ")
                + Text.translatable(moreOptionsExpanded ? "screen.frankrail_nav.avoid.less" : "screen.frankrail_nav.avoid.more").getString();
        int boatPillW = this.textRenderer.getWidth(boatLbl + " ✓") + 10;
        int moreW = this.textRenderer.getWidth(moreLbl) + 12;
        boolean boatInRow2 = (ax + boatPillW + 4 + moreW) <= (panelX + panelW - 10);
        if (boatInRow2) {
            ax = drawTransitTogglePill(ctx, ax, row2Y, boatLbl,
                    !prefs.avoidBoat(), mouseX, mouseY, () -> onPreferencesChanged(prefs.withAvoidBoat(!prefs.avoidBoat()), directSub));
        }

        boolean moreHover = isHovered(mouseX, mouseY, ax, row2Y, moreW, 16);
        NavDrawUtil.fillRoundedPanel(ctx, ax, row2Y, moreW, 16, moreHover ? 0x3338BDF8 : 0x1838BDF8, 0x8838BDF8);
        ctx.drawCenteredTextWithShadow(this.textRenderer, moreLbl, ax + moreW / 2, row2Y + 4, 0xFF7DD3FC);
        clickTargets.add(new HitRect(ax, row2Y, moreW, 16, () -> {
            moreOptionsExpanded = !moreOptionsExpanded;
            computeLayout();
            ClientNavState.playUiCue(this.client, 1.15f, 0.3f);
        }));

        if (moreOptionsExpanded) {
            int row3Y = panelY + 93;
            int mx = panelX + 10;
            mx = drawTransitTogglePill(ctx, mx, row3Y, Text.translatable("screen.frankrail_nav.avoid.light_rail").getString(),
                    !prefs.avoidLightRail(), mouseX, mouseY, () -> onPreferencesChanged(prefs.withAvoidLightRail(!prefs.avoidLightRail()), directSub));
            mx = drawTransitTogglePill(ctx, mx, row3Y, Text.translatable("screen.frankrail_nav.avoid.bus").getString(),
                    !prefs.avoidBus(), mouseX, mouseY, () -> onPreferencesChanged(prefs.withAvoidBus(!prefs.avoidBus()), directSub));
            if (!boatInRow2) {
                mx = drawTransitTogglePill(ctx, mx, row3Y, boatLbl,
                        !prefs.avoidBoat(), mouseX, mouseY, () -> onPreferencesChanged(prefs.withAvoidBoat(!prefs.avoidBoat()), directSub));
            }
            mx = drawTransitTogglePill(ctx, mx, row3Y, Text.translatable("screen.frankrail_nav.avoid.cable_car").getString(),
                    !prefs.avoidCableCar(), mouseX, mouseY, () -> onPreferencesChanged(prefs.withAvoidCableCar(!prefs.avoidCableCar()), directSub));
            mx = drawSubPillInline(ctx, mx, row3Y, Text.translatable("screen.frankrail_nav.avoid.fewer_transfers").getString(),
                    prefs.fewerTransfers(), 0xFF38BDF8, mouseX, mouseY, () -> onPreferencesChanged(prefs.withFewerTransfers(!prefs.fewerTransfers()), directSub));
            if (mx + 60 < panelX + panelW - 8) {
                drawSubPillInline(ctx, mx, row3Y, Text.translatable("screen.frankrail_nav.avoid.offroad").getString(),
                        prefs.allowOffroadWheels(), 0xFFF59E0B, mouseX, mouseY, () -> onPreferencesChanged(prefs.withAllowOffroadWheels(!prefs.allowOffroadWheels()), directSub));
            }
        }
    }

    /**
     * Settings sub-panel containing Offline maps / Map Labels row + dedicated Strip Map position &amp; transparency row.
     */
    private void renderSettingsSubPanel(DrawContext ctx, int mouseX, int mouseY) {
        int sy = leftColY - 56;
        int sx = panelX + 10;
        int sw = panelW - 20;
        int sh = 52;
        NavDrawUtil.fillRoundedPanel(ctx, sx, sy, sw, sh, 0xE60D1624, 0x8838BDF8);

        var cfg = state.cacheConfig();
        String clearTxt = Text.translatable("screen.frankrail_nav.cache.clear").getString();
        String quotaTxt = Text.translatable("screen.frankrail_nav.cache.quota",
                ClientNavState.formatMaxMbText(cfg.maxTileCacheMb())).getString();
        String expireTxt = Text.translatable("screen.frankrail_nav.cache.expire",
                ClientNavState.formatExpireDaysText(cfg.cacheExpireDays())).getString();

        boolean showRoads = state.isShowingRoadLabels();
        String labelBtnTxt = Text.translatable(showRoads
                ? "screen.frankrail_nav.labels.roads"
                : "screen.frankrail_nav.labels.none").getString();

        int curRight = sx + sw - 6;
        int btnY = sy + 7;

        int clearW = this.textRenderer.getWidth(clearTxt) + 10;
        curRight -= clearW;
        drawActionButton(ctx, curRight, btnY, clearW, 15, clearTxt, false, 0x44EF4444, 0xFFF87171, mouseX, mouseY, () -> {
            state.clearLocalCacheNow(false);
            ClientNavState.playUiCue(this.client, 0.95f, 0.4f);
        });
        curRight -= 4;

        int quotaW = this.textRenderer.getWidth(quotaTxt) + 10;
        curRight -= quotaW;
        drawActionButton(ctx, curRight, btnY, quotaW, 15, quotaTxt, false, 0xCC162235, 0x8838BDF8, mouseX, mouseY, () -> {
            state.cycleMaxTileCacheMb();
            ClientNavState.playUiCue(this.client, 1.12f, 0.35f);
        });
        curRight -= 4;

        int expireW = this.textRenderer.getWidth(expireTxt) + 10;
        curRight -= expireW;
        drawActionButton(ctx, curRight, btnY, expireW, 15, expireTxt, false, 0xCC162235, 0x8838BDF8, mouseX, mouseY, () -> {
            state.cycleCacheExpireDays();
            ClientNavState.playUiCue(this.client, 1.12f, 0.35f);
        });
        curRight -= 6;

        int labelW = this.textRenderer.getWidth(labelBtnTxt) + 10;
        if (curRight - labelW > sx + 96) {
            curRight -= labelW;
            drawSubPill(ctx, curRight, btnY, labelW, 15, labelBtnTxt, showRoads,
                    showRoads ? 0xFF10B981 : 0xFF64748B, mouseX, mouseY, () -> {
                        state.toggleMapLabelMode();
                        ClientNavState.playUiCue(this.client, 1.15f, 0.35f);
                    });
            curRight -= 4;
        }

        String usageTxt = Text.translatable("screen.frankrail_nav.cache.usage",
                ClientNavState.formatBytesMb(state.syncManager().getCachedDiskUsageBytes())).getString();
        int maxUsageW = Math.max(40, curRight - (sx + 8));
        ctx.drawTextWithShadow(this.textRenderer,
                NavDrawUtil.trimToWidth(this.textRenderer, usageTxt, maxUsageW),
                sx + 8, sy + 11, 0xFFE2E8F0);

        // Row 2 (sy + 29): Route strip position segments + right-aligned transparency - / +
        int row2Y = sy + 29;
        MtrStripMapModel.StripMapPosition curPos = state.stripMapPosition();
        int curTrans = state.stripMapTransparency();
        boolean stripVisible = curPos != MtrStripMapModel.StripMapPosition.OFF;

        String stripLbl = Text.translatable("screen.frankrail_nav.stripmap").getString();
        ctx.drawTextWithShadow(this.textRenderer, stripLbl, sx + 8, row2Y + 4, 0xFFE2E8F0);
        int segX = sx + 8 + this.textRenderer.getWidth(stripLbl) + 8;

        MtrStripMapModel.StripMapPosition[] positions = {
                MtrStripMapModel.StripMapPosition.TOP_HORIZONTAL,
                MtrStripMapModel.StripMapPosition.BOTTOM_RIGHT,
                MtrStripMapModel.StripMapPosition.OFF
        };
        String[] segKeys = {
                "screen.frankrail_nav.stripmap.top",
                "screen.frankrail_nav.stripmap.corner",
                "screen.frankrail_nav.stripmap.hidden"
        };
        for (int i = 0; i < positions.length; i++) {
            final MtrStripMapModel.StripMapPosition targetPos = positions[i];
            String segTxt = Text.translatable(segKeys[i]).getString();
            int segW = this.textRenderer.getWidth(segTxt) + 10;
            boolean active = (curPos == targetPos);
            boolean hovered = isHovered(mouseX, mouseY, segX, row2Y, segW, 15);
            int segBg = active ? 0xFF00A878 : (hovered ? 0xCC24344D : 0xCC162235);
            int segBorder = active ? 0xFF34D399 : (hovered ? 0x8838BDF8 : 0x5594A3B8);
            int segCol = active ? 0xFFFFFFFF : (hovered ? 0xFFE2E8F0 : 0xFF94A3B8);
            NavDrawUtil.fillRoundedPanel(ctx, segX, row2Y, segW, 15, segBg, segBorder);
            ctx.drawCenteredTextWithShadow(this.textRenderer, segTxt, segX + segW / 2, row2Y + 4, segCol);
            clickTargets.add(new HitRect(segX, row2Y, segW, 15, () -> {
                state.previewStripMap(targetPos, state.stripMapTransparency());
                state.saveStripMap();
                ClientNavState.playUiCue(this.client, targetPos == MtrStripMapModel.StripMapPosition.OFF ? 1.0f : 1.15f, 0.35f);
            }));
            segX += segW + 2;
        }

        // Right-aligned: transparency value + "−" and "+" buttons (steps of 5, disabled when hidden)
        int stepBtnW = 15;
        int plusX = sx + sw - 6 - stepBtnW;
        int minusX = plusX - 2 - stepBtnW;
        boolean canInc = stripVisible && curTrans < 80;
        boolean canDec = stripVisible && curTrans > 0;

        drawStepButton(ctx, minusX, row2Y, stepBtnW, 15, "−", canDec, mouseX, mouseY, () -> {
            state.previewStripMap(curPos, Math.max(0, state.stripMapTransparency() - 5));
            state.saveStripMap();
            ClientNavState.playUiCue(this.client, 1.08f, 0.35f);
        });
        drawStepButton(ctx, plusX, row2Y, stepBtnW, 15, "+", canInc, mouseX, mouseY, () -> {
            state.previewStripMap(curPos, Math.min(80, state.stripMapTransparency() + 5));
            state.saveStripMap();
            ClientNavState.playUiCue(this.client, 1.18f, 0.35f);
        });

        String valOnly = state.stripMapTransparencyValue();
        String fullTrans = Text.translatable("screen.frankrail_nav.stripmap.transparency", valOnly).getString();
        int transRight = minusX - 6;
        int transAvail = transRight - (segX + 6);
        String transShown;
        if (this.textRenderer.getWidth(fullTrans) <= transAvail) {
            transShown = fullTrans;
        } else if (this.textRenderer.getWidth(valOnly) <= transAvail) {
            transShown = valOnly;
        } else {
            transShown = curTrans + "%";
        }
        int transW = this.textRenderer.getWidth(transShown);
        if (transRight - transW >= segX + 2) {
            ctx.drawTextWithShadow(this.textRenderer, transShown, transRight - transW, row2Y + 4,
                    stripVisible ? 0xFFE2E8F0 : 0xFF64748B);
        }
    }

    private void drawStepButton(DrawContext ctx, int x, int y, int w, int h, String label, boolean enabled,
                                int mx, int my, Runnable action) {
        boolean hover = enabled && isHovered(mx, my, x, y, w, h);
        int bg = !enabled ? 0x88101824 : (hover ? 0x4438BDF8 : 0xCC162235);
        int border = !enabled ? 0x3364748B : (hover ? 0xFFFFFFFF : 0x8838BDF8);
        int txtCol = !enabled ? 0xFF475569 : (hover ? 0xFFFFFFFF : 0xFFE2E8F0);
        NavDrawUtil.fillRoundedPanel(ctx, x, y, w, h, bg, border);
        ctx.drawCenteredTextWithShadow(this.textRenderer, label, x + w / 2, y + (h - this.textRenderer.fontHeight) / 2 + 1, txtCol);
        if (enabled) {
            clickTargets.add(new HitRect(x, y, w, h, action));
        }
    }

    private void renderLeftColumn(DrawContext ctx, int mouseX, int mouseY) {
        NavDrawUtil.fillRoundedPanel(ctx, leftColX, leftColY, leftColW, leftColH, 0xCC0C1420, 0x4494A3B8);

        int curY = leftColY + 5;
        int innerX = leftColX + 6;
        int innerW = leftColW - 12;

        // Optional custom origin / via summary bar
        boolean hasCustomOrigin = state.customStartXyz() != null;
        boolean hasVia = !state.viaPoints().isEmpty();
        if (hasCustomOrigin || hasVia) {
            int barH = 16;
            NavDrawUtil.fillRoundedPanel(ctx, innerX, curY, innerW, barH, 0xCC162235, 0x5538BDF8);
            int bx = innerX + 5;
            if (hasCustomOrigin) {
                String origTxt = Text.translatable("screen.frankrail_nav.origin_custom", state.customStartLabel()).getString();
                ctx.drawTextWithShadow(this.textRenderer, NavDrawUtil.trimToWidth(this.textRenderer, origTxt, innerW - 80),
                        bx, curY + 4, 0xFF7DD3FC);
                String resetTxt = Text.translatable("screen.frankrail_nav.action.reset_origin").getString();
                int rw = this.textRenderer.getWidth(resetTxt) + 8;
                drawActionButton(ctx, innerX + innerW - rw - 2, curY + 1, rw, 14, resetTxt, false,
                        0xFF1E293B, 0xFF64748B, mouseX, mouseY, () -> {
                            state.clearCustomStart();
                            if (selectedDest != null) triggerRoutePlan();
                        });
            } else if (hasVia) {
                String viaTxt = Text.translatable("screen.frankrail_nav.via_count", state.viaPoints().size()).getString();
                ctx.drawTextWithShadow(this.textRenderer, viaTxt, bx, curY + 4, 0xFFD8B4FE);
                String clearTxt = Text.translatable("screen.frankrail_nav.action.clear_via").getString();
                int cw = this.textRenderer.getWidth(clearTxt) + 8;
                drawActionButton(ctx, innerX + innerW - cw - 2, curY + 1, cw, 14, clearTxt, false,
                        0xFF1E293B, 0xFF64748B, mouseX, mouseY, () -> {
                            state.clearViaPoints();
                            if (selectedDest != null) triggerRoutePlan();
                        });
            }
            curY += barH + 4;
        }

        int listH = Math.max(40, (leftColY + leftColH - 5) - curY);
        if (showingRoutes && selectedDest != null) {
            renderTop3RouteCards(ctx, innerX, curY, innerW, listH, mouseX, mouseY);
        } else {
            renderCandidateList(ctx, innerX, curY, innerW, listH, mouseX, mouseY);
        }
    }

    private void renderCandidateList(DrawContext ctx, int x, int y, int w, int h, int mouseX, int mouseY) {
        if (state.graph() == null && displayCandidates.isEmpty()) {
            ctx.drawCenteredTextWithShadow(this.textRenderer,
                    NavDrawUtil.trimToWidth(this.textRenderer, Text.translatable("screen.frankrail_nav.graph_loading").getString(), w - 10),
                    x + w / 2, y + h / 2 - 4, 0xFF94A3B8);
            return;
        }
        if (displayCandidates.isEmpty()) {
            String emptyKey = switch (activeTab) {
                case FAVORITES -> "screen.frankrail_nav.empty_favorites";
                case RECENT -> "screen.frankrail_nav.empty_recent";
                default -> "screen.frankrail_nav.no_results";
            };
            ctx.drawCenteredTextWithShadow(this.textRenderer,
                    NavDrawUtil.trimToWidth(this.textRenderer, Text.translatable(emptyKey).getString(), w - 12),
                    x + w / 2, y + h / 2 - 4, 0xFF64748B);
            return;
        }

        int rowH = 26;
        int visibleRows = Math.max(1, h / rowH);
        int maxScroll = Math.max(0, displayCandidates.size() - visibleRows);
        listScrollOffset = Math.max(0, Math.min(listScrollOffset, maxScroll));

        double px = playerX();
        double pz = playerZ();

        ctx.enableScissor(x, y, x + w, y + h);
        try {
            for (int i = 0; i < visibleRows; i++) {
                int idx = listScrollOffset + i;
                if (idx >= displayCandidates.size()) break;
                SearchCandidate cand = displayCandidates.get(idx);
                int ry = y + i * rowH;
                boolean hovered = isHovered(mouseX, mouseY, x, ry, w, rowH - 2);

                int rowBg = hovered ? 0xE01B293E : 0xB8131D2D;
                int rowBorder = hovered ? 0xAA38BDF8 : 0x3394A3B8;
                NavDrawUtil.fillRoundedPanel(ctx, x, ry, w, rowH - 2, rowBg, rowBorder);

                // Category badge
                String catTxt = categoryLabel(cand.category());
                int catCol = categoryColor(cand.category());
                int badgeW = NavDrawUtil.drawBadgePill(ctx, this.textRenderer, x + 5, ry + 6, catTxt, catCol,
                        NavDrawUtil.contrastingTextColor(catCol));

                // Right-side favorite star button
                int starSize = 16;
                int starX = x + w - starSize - 4;
                int starY = ry + 4;
                boolean isFav = state.favorites().isFavorite(cand.id(), cand.x(), cand.z());
                boolean starHover = isHovered(mouseX, mouseY, starX, starY, starSize, starSize);
                NavDrawUtil.fillRoundedPanel(ctx, starX, starY, starSize, starSize,
                        starHover ? 0x44F59E0B : 0x221E293B, isFav ? 0xAAF59E0B : 0x3394A3B8);
                ctx.drawCenteredTextWithShadow(this.textRenderer, isFav ? "★" : "☆",
                        starX + starSize / 2, starY + 4, isFav ? 0xFFFBBF24 : 0xFF64748B);
                clickTargets.add(new HitRect(starX, starY, starSize, starSize, () -> {
                    state.favorites().toggleFavorite(new NavFavoritesStore.SavedPlace(
                            cand.id(), cand.titleZh(), cand.subtitleZh(),
                            cand.x(), cand.y(), cand.z(), cand.stationId(), cand.exitCode(),
                            System.currentTimeMillis()
                    ));
                    ClientNavState.playUiCue(this.client, 1.2f, 0.35f);
                    if (activeTab == CategoryTab.FAVORITES) {
                        refreshCandidateList();
                    }
                }));

                // Distance tag left of star
                String distStr = NavDrawUtil.formatDistance(Math.hypot(cand.x() - px, cand.z() - pz));
                int distW = this.textRenderer.getWidth(distStr);
                int distX = starX - distW - 6;
                ctx.drawTextWithShadow(this.textRenderer, distStr, distX, ry + 8, 0xFF64748B);

                // Title & Subtitle (bilingual road names + active client locale)
                int textX = x + 5 + badgeW + 6;
                int textMaxW = Math.max(40, distX - textX - 4);
                String candTitle = state.formatCandidateTitle(cand);
                String candSub = state.formatCandidateSubtitle(cand);
                ctx.drawTextWithShadow(this.textRenderer,
                        NavDrawUtil.trimToWidth(this.textRenderer, candTitle, textMaxW),
                        textX, ry + 3, 0xFFF8FAFC);
                ctx.drawTextWithShadow(this.textRenderer,
                        NavDrawUtil.trimToWidth(this.textRenderer, candSub, textMaxW),
                        textX, ry + 13, 0xFF94A3B8);

                // Row click (excluding star area)
                clickTargets.add(new HitRect(x, ry, starX - x - 2, rowH - 2, () -> {
                    ClientNavState.playUiCue(this.client, 1.15f, 0.35f);
                    selectDestinationCandidate(cand);
                }));
            }
        } finally {
            ctx.disableScissor();
        }
    }

    private void renderTop3RouteCards(DrawContext ctx, int x, int y, int w, int h, int mouseX, int mouseY) {
        // Destination header bar
        int hdrH = 18;
        NavDrawUtil.fillRoundedPanel(ctx, x, y, w, hdrH, 0xDD152336, 0x6610B981);

        String backTxt = Text.translatable("screen.frankrail_nav.action.back_search").getString();
        int backW = this.textRenderer.getWidth(backTxt) + 10;
        drawActionButton(ctx, x + w - backW - 2, y + 2, backW, 14, backTxt, false,
                0xFF1E293B, 0xFF64748B, mouseX, mouseY, () -> {
                    showingRoutes = false;
                    refreshCandidateList();
                });

        // Favorite star for destination
        int starX = x + w - backW - 20;
        boolean isFav = state.favorites().isFavorite(selectedDest.id(), selectedDest.x(), selectedDest.z());
        drawActionButton(ctx, starX, y + 2, 15, 14, isFav ? "★" : "☆", isFav,
                isFav ? 0x44F59E0B : 0xFF1E293B, isFav ? 0xFFF59E0B : 0xFF64748B, mouseX, mouseY, () -> {
                    state.favorites().toggleFavorite(new NavFavoritesStore.SavedPlace(
                            selectedDest.id(), selectedDest.titleZh(), selectedDest.subtitleZh(),
                            selectedDest.x(), selectedDest.y(), selectedDest.z(),
                            selectedDest.stationId(), selectedDest.exitCode(), System.currentTimeMillis()
                    ));
                    ClientNavState.playUiCue(this.client, 1.2f, 0.35f);
                });

        String destHdr = Text.translatable("screen.frankrail_nav.dest_label",
                state.formatCandidateTitle(selectedDest)).getString();
        ctx.drawTextWithShadow(this.textRenderer,
                NavDrawUtil.trimToWidth(this.textRenderer, destHdr, Math.max(40, starX - x - 8)),
                x + 6, y + 5, 0xFF6EE7B7);

        int cardsTop = y + hdrH + 5;
        int cardsAvailH = Math.max(40, h - hdrH - 5);

        if (planningInProgress) {
            ctx.drawCenteredTextWithShadow(this.textRenderer,
                    Text.translatable("screen.frankrail_nav.planning").getString(),
                    x + w / 2, cardsTop + cardsAvailH / 2 - 4, 0xFF7DD3FC);
            return;
        }

        if (plannedRoutes.isEmpty()) {
            String err = Text.translatable("screen.frankrail_nav.plan_failed",
                    planFailureReason.isBlank() ? "—" : planFailureReason).getString();
            List<OrderedText> wrapped = this.textRenderer.wrapLines(Text.literal(err), Math.max(80, w - 16));
            int lineCount = Math.min(3, wrapped.size());
            int blockH = lineCount * 11;
            int startY = cardsTop + Math.max(4, (cardsAvailH - blockH) / 2);
            for (int li = 0; li < lineCount; li++) {
                OrderedText line = wrapped.get(li);
                int lw = this.textRenderer.getWidth(line);
                ctx.drawTextWithShadow(this.textRenderer, line, x + (w - lw) / 2, startY + li * 11, 0xFFFCA5A5);
            }
            return;
        }

        int count = Math.min(3, plannedRoutes.size());
        int gap = 5;
        int cardH = Math.max(42, Math.min(58, (cardsAvailH - gap * (count - 1)) / count));

        for (int i = 0; i < count; i++) {
            final int routeIdx = i;
            NavRoute route = plannedRoutes.get(i);
            int cy = cardsTop + i * (cardH + gap);
            boolean selected = (i == previewRouteIndex);
            boolean isCurrentlyRunning = state.isActive()
                    && state.destNameZh().equals(selectedDest.titleZh())
                    && state.activeRouteIndex() == i
                    && state.candidates().size() == plannedRoutes.size();

            int bg = selected ? 0x2600A878 : 0xD0121C2B;
            int border = selected ? 0xFF00A878 : (isHovered(mouseX, mouseY, x, cy, w, cardH) ? 0x8838BDF8 : 0x4494A3B8);
            NavDrawUtil.fillRoundedPanel(ctx, x, cy, w, cardH, bg, border);

            // Action button on right of card
            String btnKey = isCurrentlyRunning ? "screen.frankrail_nav.action.active"
                    : (state.isActive() ? "screen.frankrail_nav.action.switch" : "screen.frankrail_nav.action.start");
            String btnLabel = (isCurrentlyRunning ? "✓ " : "▶ ") + Text.translatable(btnKey).getString();
            int btnW = Math.max(54, this.textRenderer.getWidth(btnLabel) + 12);
            int btnX = x + w - btnW - 6;
            int btnY = cy + (cardH - 18) / 2;
            int btnBg = selected ? 0xFF059669 : 0xFF1E293B;
            int btnBorder = selected ? 0xFF34D399 : 0x6694A3B8;

            drawActionButton(ctx, btnX, btnY, btnW, 18, btnLabel, selected, btnBg, btnBorder, mouseX, mouseY, () -> {
                if (isCurrentlyRunning) {
                    close();
                    return;
                }
                boolean sameActiveTrip = state.isActive()
                        && state.destNameZh().equals(selectedDest.titleZh())
                        && state.candidates().size() == plannedRoutes.size();
                if (sameActiveTrip) {
                    state.selectRouteIndex(routeIdx);
                } else {
                    state.startNavigation(
                            NavTarget.fromSearchCandidate(selectedDest, selectedDestUnknownY),
                            plannedRoutes, routeIdx
                    );
                }
                close();
            });

            // Left info area
            int infoX = x + 7;
            int infoMaxW = Math.max(60, btnX - infoX - 6);

            // Row 1: Route Badge + optional subtle Verified pill + ETA + Dist + Transfers
            String badgeTxt = state.formatRouteLabel(route, i);
            int bCol = (i == 0) ? 0xFF00A878 : 0xFF334155;
            int bw = NavDrawUtil.drawBadgePill(ctx, this.textRenderer, infoX, cy + 5,
                    NavDrawUtil.trimToWidth(this.textRenderer, badgeTxt, Math.min(82, infoMaxW / 2)),
                    bCol, 0xFFFFFFFF);

            int ex = infoX + bw + 5;
            if (verifiedRouteIndices.contains(i)) {
                String verTxt = "✓ " + Text.translatable("screen.frankrail_nav.route_verified").getString();
                int vw = this.textRenderer.getWidth(verTxt) + 6;
                if (ex + vw + 44 < infoX + infoMaxW) {
                    int drawnVw = NavDrawUtil.drawBadgePill(ctx, this.textRenderer, ex, cy + 5,
                            verTxt, 0xFF065F46, 0xFFA7F3D0);
                    ex += drawnVw + 5;
                }
            }

            String etaStr = Text.translatable("hud.frankrail_nav.eta_prefix",
                    NavDrawUtil.formatDuration(route.totalDurationSec())).getString();
            ctx.drawTextWithShadow(this.textRenderer, etaStr, ex, cy + 7, 0xFFF8FAFC);
            ex += this.textRenderer.getWidth(etaStr) + 6;

            String transfers = route.transferCount() <= 0
                    ? Text.translatable("screen.frankrail_nav.transfers_zero").getString()
                    : Text.translatable("screen.frankrail_nav.transfers_count", route.transferCount()).getString();
            String metaStr = NavDrawUtil.formatDistance(route.totalDistanceM()) + " · " + transfers;
            int metaRemW = (infoX + infoMaxW) - ex;
            if (metaRemW > 28) {
                ctx.drawTextWithShadow(this.textRenderer,
                        NavDrawUtil.trimToWidth(this.textRenderer, metaStr, metaRemW),
                        ex, cy + 7, 0xFF94A3B8);
            }

            // Row 2: Colored Leg Chain Badges
            renderRouteLegChain(ctx, infoX, cy + 23, infoMaxW, route);

            // Row 3 (when space allows): Boarding platform & terminus preview ("2号月台 · 往 鲤城")
            if (cardH >= 48) {
                String platHint = buildFirstTransitPlatformHint(route);
                if (!platHint.isEmpty()) {
                    float ps = NavDrawUtil.snapScale(0.85f);
                    NavDrawUtil.drawScaledText(ctx, this.textRenderer,
                            NavDrawUtil.trimToWidthScaled(this.textRenderer, platHint, infoMaxW, ps),
                            infoX, cy + 38, ps, 0xFF94A3B8);
                }
            }

            // Card click selects preview on right map canvas
            clickTargets.add(new HitRect(x, cy, btnX - x - 3, cardH, () -> {
                if (previewRouteIndex != routeIdx) {
                    previewRouteIndex = routeIdx;
                    mapCanvas.setSelectedIndex(routeIdx);
                    ClientNavState.playUiCue(this.client, 1.1f, 0.3f);
                }
            }));
        }
    }

    private void renderRouteLegChain(DrawContext ctx, int x, int y, int maxW, NavRoute route) {
        List<NavLeg> legs = route.legs();
        if (legs == null || legs.isEmpty()) {
            ctx.drawTextWithShadow(this.textRenderer,
                    NavDrawUtil.trimToWidth(this.textRenderer, state.formatRouteSummary(route), maxW),
                    x, y + 2, 0xFFCBD5E1);
            return;
        }
        boolean zh = NavDrawUtil.isChineseLocale();
        int curX = x;
        int endX = x + maxW;
        for (int i = 0; i < legs.size(); i++) {
            NavLeg leg = legs.get(i);
            if (i > 0) {
                if (curX + 10 >= endX) break;
                ctx.drawTextWithShadow(this.textRenderer, "→", curX, y + 2, 0xFF64748B);
                curX += 10;
            }
            int chipCol;
            String chipTxt;
            if (leg.kind() == NavLeg.LegKind.TRANSIT) {
                chipCol = NavDrawUtil.ensureOpaqueRgb(leg.colorRgb(), 0xFF00A878);
                String stopsStr = leg.stopCount() > 0
                        ? " · " + Text.translatable("screen.frankrail_nav.stops_badge", leg.stopCount()).getString()
                        : "";
                String lineName = state.bilingualLookup().formatTransitLine(leg.titleZh(), leg.transitMode(), zh);
                chipTxt = lineName + stopsStr;
            } else if (leg.kind() == NavLeg.LegKind.DRIVE) {
                chipCol = 0xFF0F766E;
                chipTxt = "🚗 " + NavDrawUtil.formatDistance(leg.distanceM());
            } else {
                chipCol = 0xFF1D4ED8;
                chipTxt = "🚶 " + NavDrawUtil.formatDistance(leg.distanceM());
            }

            int rem = endX - curX;
            if (rem < 22) break;
            String trimmed = NavDrawUtil.trimToWidth(this.textRenderer, chipTxt, rem - 8);
            int w = NavDrawUtil.drawBadgePill(ctx, this.textRenderer, curX, y, trimmed, chipCol,
                    NavDrawUtil.contrastingTextColor(chipCol));
            curX += w + 3;
        }
    }

    private String buildFirstTransitPlatformHint(NavRoute route) {
        if (route == null || route.legs() == null) return "";
        boolean zh = NavDrawUtil.isChineseLocale();
        for (NavLeg leg : route.legs()) {
            if (leg.kind() != NavLeg.LegKind.TRANSIT) continue;
            String pName = leg.boardPlatformName();
            if (pName.isEmpty() && leg.boardPlatformId() != 0L) {
                MtrClientTelemetryBridge.LivePlatformInfo live = MtrClientTelemetryBridge.lookupPlatform(leg.boardPlatformId());
                if (live != null) pName = live.platformName();
            }
            String term = leg.terminusNameZh().isEmpty() ? "" : state.bilingualLookup().formatPlace(leg.terminusNameZh(), zh);
            if (pName.isEmpty() && term.isEmpty()) continue;
            StringBuilder sb = new StringBuilder();
            if (!pName.isEmpty()) {
                sb.append(zh ? (pName + "号月台") : ("Plat " + pName));
            }
            if (!term.isEmpty()) {
                if (!sb.isEmpty()) sb.append(" · ");
                sb.append(zh ? ("往 " + term) : ("to " + term));
            }
            return sb.toString();
        }
        return "";
    }

    // ---- Pill & Button Helpers ----

    private void drawModePill(DrawContext ctx, int x, int y, int w, int h, String label, boolean active,
                              int mx, int my, Runnable action) {
        boolean hover = isHovered(mx, my, x, y, w, h);
        int bg = active ? 0xFF00A878 : (hover ? 0xCC1E293B : 0xCC0D1521);
        int border = active ? 0xFF34D399 : 0x5594A3B8;
        int txt = active ? 0xFFFFFFFF : 0xFFCBD5E1;
        NavDrawUtil.fillRoundedPanel(ctx, x, y, w, h, bg, border);
        ctx.drawCenteredTextWithShadow(this.textRenderer, label, x + w / 2, y + 4, txt);
        clickTargets.add(new HitRect(x, y, w, h, action));
    }

    private void drawSubPill(DrawContext ctx, int x, int y, int w, int h, String label, boolean active,
                             int accent, int mx, int my, Runnable action) {
        boolean hover = isHovered(mx, my, x, y, w, h);
        int bg = active ? NavDrawUtil.withAlpha(accent, 64) : (hover ? 0xCC1E293B : 0xAA0D1521);
        int border = active ? accent : 0x4494A3B8;
        int txt = active ? 0xFFFFFFFF : 0xFF94A3B8;
        NavDrawUtil.fillRoundedPanel(ctx, x, y, w, h, bg, border);
        ctx.drawCenteredTextWithShadow(this.textRenderer, label, x + w / 2, y + 4, txt);
        clickTargets.add(new HitRect(x, y, w, h, action));
    }

    private int drawSubPillInline(DrawContext ctx, int x, int y, String label, boolean active,
                                  int accent, int mx, int my, Runnable action) {
        String txt = (active ? "✓ " : "") + label;
        int w = this.textRenderer.getWidth(txt) + 10;
        drawSubPill(ctx, x, y, w, 16, txt, active, accent, mx, my, action);
        return x + w + 4;
    }

    /**
     * P1-11: Positive toggle pill ({@code HSR ✓} when allowed vs {@code HSR ✕} when avoided) — zero double negatives!
     */
    private int drawTransitTogglePill(DrawContext ctx, int x, int y, String label, boolean enabled,
                                      int mx, int my, Runnable action) {
        String txt = label + (enabled ? " ✓" : " ✕");
        int w = this.textRenderer.getWidth(txt) + 10;
        boolean hover = isHovered(mx, my, x, y, w, 16);
        int bg = enabled
                ? (hover ? 0x4410B981 : 0x2A10B981)
                : (hover ? 0x44EF4444 : 0x33EF4444);
        int border = enabled ? 0xCC34D399 : 0xCCF87171;
        int col = enabled ? 0xFFA7F3D0 : 0xFFFCA5A5;
        NavDrawUtil.fillRoundedPanel(ctx, x, y, w, 16, bg, border);
        ctx.drawCenteredTextWithShadow(this.textRenderer, txt, x + w / 2, y + 4, col);
        clickTargets.add(new HitRect(x, y, w, 16, action));
        return x + w + 4;
    }

    private void drawActionButton(DrawContext ctx, int x, int y, int w, int h, String label, boolean emphasized,
                                  int baseBg, int baseBorder, int mx, int my, Runnable action) {
        boolean hover = isHovered(mx, my, x, y, w, h);
        int bg = hover ? NavDrawUtil.withAlpha(baseBorder, 120) : baseBg;
        int border = hover ? 0xFFFFFFFF : baseBorder;
        NavDrawUtil.fillRoundedPanel(ctx, x, y, w, h, bg, border);
        ctx.drawCenteredTextWithShadow(this.textRenderer, label, x + w / 2, y + (h - this.textRenderer.fontHeight) / 2 + 1,
                emphasized || hover ? 0xFFFFFFFF : 0xFFE2E8F0);
        clickTargets.add(new HitRect(x, y, w, h, action));
    }

    // ---- Mouse & Keyboard Input ----

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (searchField != null && searchField.mouseClicked(mouseX, mouseY, button)) {
            setFocused(searchField);
            return true;
        }
        if (mapCanvas.mouseClicked(mouseX, mouseY, button)) {
            if (searchField != null) {
                searchField.setFocused(false);
            }
            return true;
        }
        if (button == 0) {
            if (searchField != null) {
                searchField.setFocused(false);
            }
            // Iterate in reverse so top-most buttons (e.g. star / action buttons inside rows) match first
            for (int i = clickTargets.size() - 1; i >= 0; i--) {
                HitRect hit = clickTargets.get(i);
                if (hit.contains(mouseX, mouseY)) {
                    hit.onClick().run();
                    return true;
                }
            }
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        if (mapCanvas.mouseReleased(mouseX, mouseY, button)) {
            return true;
        }
        return super.mouseReleased(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double deltaX, double deltaY) {
        if (mapCanvas.mouseDragged(mouseX, mouseY, button, deltaX, deltaY)) {
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, deltaX, deltaY);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double amount) {
        if (mapCanvas.mouseScrolled(mouseX, mouseY, amount)) {
            return true;
        }
        if (!showingRoutes && mouseX >= leftColX && mouseX <= leftColX + leftColW
                && mouseY >= leftColY && mouseY <= leftColY + leftColH) {
            listScrollOffset = Math.max(0, listScrollOffset + (amount < 0 ? 1 : -1));
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, amount);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
            close();
            return true;
        }
        if ((keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER)
                && !showingRoutes && !displayCandidates.isEmpty()) {
            selectDestinationCandidate(displayCandidates.get(0));
            return true;
        }
        if (searchField != null && searchField.isFocused()) {
            if (searchField.keyPressed(keyCode, scanCode, modifiers)) {
                return true;
            }
        } else if (keyCode == GLFW.GLFW_KEY_J) {
            close();
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    // ---- Utility Helpers ----

    private double playerX() {
        return (this.client != null && this.client.player != null) ? this.client.player.getX() : 0.0;
    }

    private double playerY() {
        return (this.client != null && this.client.player != null) ? this.client.player.getY() : 64.0;
    }

    private double playerZ() {
        return (this.client != null && this.client.player != null) ? this.client.player.getZ() : 0.0;
    }

    private static boolean isHovered(double mx, double my, int x, int y, int w, int h) {
        return mx >= x && mx <= x + w && my >= y && my <= y + h;
    }

    private static String styleLangKey(HudStyle style) {
        if (style == null) return "hud.frankrail_nav.style.standard";
        return switch (style) {
            case STANDARD -> "hud.frankrail_nav.style.standard";
            case MINIMAL -> "hud.frankrail_nav.style.minimal";
            case FULL -> "hud.frankrail_nav.style.full";
        };
    }

    private static String categoryLabel(SearchCandidate.Category cat) {
        if (cat == null) return Text.translatable("screen.frankrail_nav.cat.landmark").getString();
        return switch (cat) {
            case STATION_EXIT -> Text.translatable("screen.frankrail_nav.cat.exit").getString();
            case ROAD -> Text.translatable("screen.frankrail_nav.cat.road").getString();
            case LANDMARK -> Text.translatable("screen.frankrail_nav.cat.landmark").getString();
            case COORDINATE -> Text.translatable("screen.frankrail_nav.cat.coord").getString();
        };
    }

    private static int categoryColor(SearchCandidate.Category cat) {
        if (cat == null) return 0xFF334155;
        return switch (cat) {
            case STATION_EXIT -> 0xFF00A878;
            case ROAD -> 0xFF0EA5E9;
            case LANDMARK -> 0xFF8B5CF6;
            case COORDINATE -> 0xFFD97706;
        };
    }
}
