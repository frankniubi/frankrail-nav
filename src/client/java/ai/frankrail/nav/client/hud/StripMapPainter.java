package ai.frankrail.nav.client.hud;

import ai.frankrail.nav.client.MtrStripMapModel;
import ai.frankrail.nav.client.MtrStripMapModel.DoorSide;
import ai.frankrail.nav.client.MtrStripMapModel.InterchangeBadge;
import ai.frankrail.nav.client.MtrStripMapModel.LiveTransitRideState;
import ai.frankrail.nav.client.MtrStripMapModel.MotionState;
import ai.frankrail.nav.client.MtrStripMapModel.NavOverlayContext;
import ai.frankrail.nav.client.MtrStripMapModel.StripStop;
import ai.frankrail.nav.client.MtrStripMapModel.StripTransportMode;
import ai.frankrail.nav.client.hud.HudCopy.Pair;
import ai.frankrail.nav.client.hud.StripLayout.Frame;
import ai.frankrail.nav.client.hud.StripLayout.Label;
import ai.frankrail.nav.client.hud.StripLayout.Viewport;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.GradientPaint;
import java.awt.Shape;
import java.awt.geom.AffineTransform;
import java.awt.geom.Area;
import java.awt.geom.Path2D;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;

/** Draws the ride panel for every transport mode, in both positions. Pure Java2D: no game classes. */
public final class StripMapPainter {

    public record Placed(Frame frame, HudScene scene) {}

    private static final double BEZEL = 3;
    private static final double RADIUS = 11;

    private final LiveTransitRideState ride;
    private final NavOverlayContext nav;
    private final StripTransportMode mode;
    private final List<StripStop> stops;
    private final boolean zhFirst;
    private final HudInk ink;
    private final int rgb;
    private final int focus;
    private final int target;
    private final boolean dwelling;
    private final boolean guided;

    private Frame f;
    private HudScene scene;
    private Pen p;

    private StripMapPainter(LiveTransitRideState ride, NavOverlayContext nav, boolean zhFirst, HudInk ink) {
        this.ride = ride;
        this.nav = nav == null ? NavOverlayContext.NONE : nav;
        this.mode = ride.mode();
        this.stops = ride.stops();
        this.zhFirst = zhFirst;
        this.ink = ink;
        this.rgb = ride.routeColorRgb() & 0xFFFFFF;
        this.focus = ride.focusStopIndex();
        this.target = MtrStripMapModel.findNavTargetStopIndex(ride, this.nav);
        this.dwelling = ride.motionState() == MotionState.DOORS_OPEN || ride.motionState() == MotionState.STOPPED;
        this.guided = this.nav.active() && target >= focus;
    }

    // =====================================================================================================
    // Top panel
    // =====================================================================================================

    public static Placed top(Viewport v, int y, LiveTransitRideState ride, NavOverlayContext nav, boolean zhFirst, HudInk ink) {
        StripMapPainter s = new StripMapPainter(ride, nav, zhFirst, ink);
        return switch (ride.mode()) {
            case LIGHT_RAIL, BUS -> s.topBoard(v, y);
            case CABLE_CAR -> s.topCable(v, y);
            case AIRPLANE -> s.topFlight(v, y);
            default -> s.topStrip(v, y);
        };
    }

    private void open(Frame frame, int top, int bottom) {
        open(frame, top, bottom, 0, 0);
    }

    /** Face first, then any full-height field, then the bezel over both. */
    private void open(Frame frame, int top, int bottom, float board, float guideDp) {
        f = frame;
        scene = new HudScene(f.pxW(), f.pxH());
        scene.frame = f;
        p = new Pen(scene.still, f.k(), ink, 0xFFFFFF);
        Shape face = p.face(f.pxW(), f.pxH(), BEZEL, RADIUS);
        p.fill(face, new GradientPaint(0, 0, ink.face(top), 0, f.pxH(), ink.face(bottom)));
        float guideTop = f.pxH() - p.u(guideDp + BEZEL);
        if (board > 0) {
            Area a = new Area(face);
            a.intersect(new Area(Pen.rr(0, 0, board, guideDp > 0 ? guideTop : f.pxH(), 0)));
            p.fill(a, HudInk.rgba(mode == StripTransportMode.BUS ? 0x0D0F12 : 0xFFD200, Math.max(0.90f, ink.face)));
        }
        if (guideDp > 0) {
            Area a = new Area(face);
            a.intersect(new Area(Pen.rr(0, guideTop, f.pxW(), f.pxH(), 0)));
            p.fill(a, HudInk.rgba(HudInk.GUIDE_PALE, Math.max(0.92f, ink.face)));
            Area rule = new Area(face);
            rule.intersect(new Area(Pen.rr(0, guideTop, f.pxW(), Math.max(2, p.u(2.4)), 0)));
            p.fill(rule, HudInk.GUIDE_AMBER);
        }
        p.bezel(f.pxW(), f.pxH(), BEZEL, RADIUS);
    }

    /** Per-visible-stop column layout: variable widths expand around heavy interchange stations so zero badges truncate. */
    private record StripCols(
            int start,
            int shown,
            float[] colW,
            float[] xs,
            List<List<List<LineCode.Chip>>> chipRows,
            int maxChipRows
    ) {}

    private static final float CHIP_H_DP = 18f;
    private static final float CHIP_GAP_DP = 3f;
    private static final float CHIP_ROW_STEP_DP = 21f;

    private float chipMaxPx(int count, float k) {
        return (count <= 2 ? 88f : 78f) * k;
    }

    private float singleRowChipsWidth(List<LineCode.Chip> all, float k) {
        if (all.isEmpty()) {
            return 0f;
        }
        float h = CHIP_H_DP * k;
        float gap = CHIP_GAP_DP * k;
        float maxC = chipMaxPx(all.size(), k);
        float w = -gap;
        for (LineCode.Chip c : all) {
            w += Pen.chipWidth(c, h, maxC) + gap;
        }
        return Math.max(0f, w);
    }

    /** Packs ALL interchange chips into balanced horizontal rows fitting {@code maxRowW}; never drops a chip or emits "+N". */
    private List<List<LineCode.Chip>> wrapAllChips(List<LineCode.Chip> all, float maxRowW, float h, float gap, float maxChip) {
        if (all.isEmpty()) {
            return List.of();
        }
        float[] widths = new float[all.size()];
        float totalW = -gap;
        for (int i = 0; i < all.size(); i++) {
            widths[i] = Pen.chipWidth(all.get(i), h, maxChip);
            totalW += widths[i] + gap;
        }
        if (totalW <= maxRowW || all.size() == 1) {
            return List.of(all);
        }
        // Greedy pack to find minimum row count, then balance widths across rows for cleaner symmetry
        List<List<LineCode.Chip>> rows = new ArrayList<>();
        List<LineCode.Chip> cur = new ArrayList<>();
        float curW = 0f;
        for (int i = 0; i < all.size(); i++) {
            float add = cur.isEmpty() ? widths[i] : (gap + widths[i]);
            if (!cur.isEmpty() && curW + add > maxRowW) {
                rows.add(cur);
                cur = new ArrayList<>();
                curW = 0f;
                add = widths[i];
            }
            cur.add(all.get(i));
            curW += add;
        }
        if (!cur.isEmpty()) {
            rows.add(cur);
        }
        return rows;
    }

    private float desiredStopWidth(int stopIdx, float baseColW, float k, boolean chipRow) {
        float need = baseColW;
        if (!chipRow) {
            return need;
        }
        boolean isTarget = guided && stopIdx == target;
        if (isTarget) {
            return need;
        }
        List<LineCode.Chip> all = chips(stops.get(stopIdx));
        if (!all.isEmpty()) {
            float rw = singleRowChipsWidth(all, k) + 16f * k;
            if (rw > need) {
                need = rw;
            }
        }
        return need;
    }

    private StripCols buildStripColumns(int start, int shown, float left, float totalRoomW, float k, boolean chipRow) {
        float[] colW = new float[shown];
        float[] needW = new float[shown];
        float minCol = Math.min(108f * k, totalRoomW / Math.max(1, shown));
        float sumBase = 0f;
        for (int i = 0; i < shown; i++) {
            colW[i] = minCol;
            sumBase += minCol;
            needW[i] = desiredStopWidth(start + i, minCol, k, chipRow);
        }
        float extra = Math.max(0f, totalRoomW - sumBase);
        // Pass 1: expand heavy interchange stations up to their full single-row chip width ("给这个站点拉全了")
        float totalDeficit = 0f;
        for (int i = 0; i < shown; i++) {
            if (needW[i] > colW[i]) {
                totalDeficit += (needW[i] - colW[i]);
            }
        }
        if (extra > 0f && totalDeficit > 0f) {
            float grantRatio = Math.min(1f, extra / totalDeficit);
            float used = 0f;
            for (int i = 0; i < shown; i++) {
                if (needW[i] > colW[i]) {
                    float add = (needW[i] - colW[i]) * grantRatio;
                    colW[i] += add;
                    used += add;
                }
            }
            extra = Math.max(0f, extra - used);
        }
        // Pass 2: distribute remaining breathing room evenly across all columns
        if (extra > 0f && shown > 0) {
            float share = extra / shown;
            for (int i = 0; i < shown; i++) {
                colW[i] += share;
            }
        }

        float[] xs = new float[shown];
        float cursor = left;
        List<List<List<LineCode.Chip>>> chipRows = new ArrayList<>(shown);
        int maxRows = 0;
        float h = CHIP_H_DP * k;
        float gap = CHIP_GAP_DP * k;
        for (int i = 0; i < shown; i++) {
            xs[i] = Math.round(cursor + colW[i] / 2f);
            cursor += colW[i];
            int s = start + i;
            if (!chipRow || (guided && s == target)) {
                chipRows.add(List.of());
            } else {
                List<LineCode.Chip> all = chips(stops.get(s));
                List<List<LineCode.Chip>> packed = wrapAllChips(all, Math.max(40f * k, colW[i] - 10f * k), h, gap, chipMaxPx(all.size(), k));
                chipRows.add(packed);
                if (packed.size() > maxRows) {
                    maxRows = packed.size();
                }
            }
        }
        return new StripCols(start, shown, colW, xs, chipRows, maxRows);
    }

    /** Metro, high speed and ferry: header row above a full-width line. Heavy interchange stations expand to show all lines. */
    private Placed topStrip(Viewport v, int y) {
        Frame plan = StripLayout.top(v, stops.size(), y);
        float k = plan.k();
        int freePx = StripLayout.topMaxWidthPx(v);
        int capStops = plan.stops();
        int shown = Math.min(capStops, stops.size());
        int start = StripLayout.windowStart(stops.size(), focus, target, shown);

        // Compute total single-row width needed for all visible stops (including full interchanges)
        float needTotal = 2 * StripLayout.SIDE * k;
        for (int i = 0; i < shown; i++) {
            needTotal += desiredStopWidth(start + i, StripLayout.PITCH_MIN * k, k, true);
        }
        // If heavy interchanges need more width than freePx, drop shown stops (down to MIN_STOPS) so each hub gets full width
        while (needTotal > freePx && shown > StripLayout.MIN_STOPS) {
            shown--;
            start = StripLayout.windowStart(stops.size(), focus, target, shown);
            needTotal = 2 * StripLayout.SIDE * k;
            for (int i = 0; i < shown; i++) {
                needTotal += desiredStopWidth(start + i, StripLayout.PITCH_MIN * k, k, true);
            }
        }
        // Expand panel up to freePx whenever interchanges want extra room
        float targetPanelW = Math.max(plan.pxW(), Math.min(freePx, needTotal));
        plan = StripLayout.topWithWidthPx(v, shown, y, targetPanelW);

        float innerW = plan.pxW() - 2 * StripLayout.SIDE * k;
        float defaultPitch = innerW / Math.max(1, shown);
        float stripLeft = StripLayout.SIDE * k;
        float stripRoomW = innerW;
        if (shown < StripLayout.MIN_STOPS && stops.size() < StripLayout.MIN_STOPS) {
            float wantInner = 0f;
            for (int i = 0; i < shown; i++) {
                wantInner += desiredStopWidth(start + i, StripLayout.PITCH * k, k, true);
            }
            stripRoomW = Math.min(innerW, Math.max(wantInner, shown * StripLayout.PITCH * k));
            stripLeft = StripLayout.SIDE * k + (innerW - stripRoomW) / 2f;
        }
        StripCols cols = buildStripColumns(start, shown, stripLeft, stripRoomW, k, true);
        Labels labels = new Labels(defaultPitch - 12 * k, k, 2, cols);
        boolean chips = anyInterchange() || guided;
        float drop = chips ? 0 : -13;
        float extraChipH = cols.maxChipRows > 1 ? (cols.maxChipRows - 1) * CHIP_ROW_STEP_DP : 0f;
        float railDp = 94 + drop + extraChipH;
        float h = 163 + drop + extraChipH + (labels.deep ? 16 : 0) + (guided ? GUIDE_H : 0);
        open(plan.withHeightPx(h * k), top(), bottom(), 0, guided ? GUIDE_H : 0);

        header(p.u(14), f.pxW() - p.u(14));
        strip(cols, railDp, 0, f.pxW(), labels, true);
        if (guided) {
            guide(f.pxH() - p.u(GUIDE_H + BEZEL), 0, f.pxW());
        }
        return new Placed(f, scene);
    }

    /** Light rail and bus: a "next stop" board first, then the stops that follow, as street vehicles show it. */
    private Placed topBoard(Viewport v, int y) {
        Frame plan = StripLayout.top(v, 6, y);
        float k = plan.k();
        int freePx = StripLayout.topMaxWidthPx(v);
        float board = Math.max(236 * k, plan.pxW() * 0.29f);
        int ahead = Math.max(0, stops.size() - 1 - focus);
        int start = Math.min(focus + 1, stops.size() - 1);

        // Expand panel up to freePx if upcoming stops carry wide interchanges
        float availRight = freePx - board - StripLayout.SIDE * k;
        int cols = Math.max(2, Math.min(Math.min(4, Math.max(2, ahead)), (int) (availRight / (StripLayout.PITCH_MIN * k))));
        int shown = Math.min(cols, ahead);
        float needRight = 0f;
        for (int i = 0; i < shown; i++) {
            needRight += desiredStopWidth(start + i, StripLayout.PITCH_MIN * k, k, true);
        }
        while (shown > 2 && needRight > availRight) {
            shown--;
            needRight = 0f;
            for (int i = 0; i < shown; i++) {
                needRight += desiredStopWidth(start + i, StripLayout.PITCH_MIN * k, k, true);
            }
        }
        float wantW = Math.max(plan.pxW(), Math.min(freePx, board + needRight + StripLayout.SIDE * k));
        plan = StripLayout.topWithWidthPx(v, Math.max(shown, 2), y, wantW);
        float room = plan.pxW() - board - StripLayout.SIDE * k;

        StripCols stripCols = shown > 0 ? buildStripColumns(start, shown, board, room, k, true) : null;
        Labels labels = new Labels((room / Math.max(1, shown)) - 12 * k, k, 2, stripCols);
        // Check if nextStopBoard's focus stop wraps its own interchanges onto multiple rows
        List<LineCode.Chip> focusChips = chips(stops.get(focus));
        List<List<LineCode.Chip>> focusChipRows = wrapAllChips(focusChips, board - 30f * k, 19f * k, 5f * k, 84f * k);
        float boardExtraH = focusChipRows.size() > 1 ? (focusChipRows.size() - 1) * 23f : 0f;
        float stripExtraH = (stripCols != null && stripCols.maxChipRows > 1) ? (stripCols.maxChipRows - 1) * CHIP_ROW_STEP_DP : 0f;
        float extraH = Math.max(boardExtraH, stripExtraH);
        float h = 163 + extraH + (labels.deep ? 16 : 0) + (guided ? GUIDE_H : 0);
        open(plan.withHeightPx(h * k), top(), bottom(), board, guided ? GUIDE_H : 0);

        nextStopBoard(board, focusChipRows);
        header(board + p.u(14), f.pxW() - p.u(14));
        if (stripCols != null && shown > 0) {
            strip(stripCols, 94 + stripExtraH, board, f.pxW(), labels, true);
        } else {
            HudType.Line z = p.line("终点站", 20);
            HudType.Line e = p.line("Last stop", 15);
            p.text(z, board + p.u(16), p.u(98), HudInk.INK);
            p.text(e, board + p.u(16), p.u(118), HudInk.INK_SOFT);
        }
        if (guided) {
            guide(f.pxH() - p.u(GUIDE_H + BEZEL), 0, f.pxW());
        }
        return new Placed(f, scene);
    }

    private void nextStopBoard(float w, List<List<LineCode.Chip>> chipRows) {
        boolean bus = mode == StripTransportMode.BUS;
        int main = bus ? 0xFFB52E : HudInk.INK;
        int soft = bus ? 0xD8A24A : 0x4A3C00;
        float x = p.u(16);
        float maxW = w - p.u(30);
        StripStop s = stops.get(focus);
        Pair cap = ride.motionState() == MotionState.IN_MOTION ? HudCopy.NEXT
                : dwelling ? HudCopy.STOPPED : HudCopy.ARRIVING;
        HudType.Line c1 = p.line(cap.zh(), 15);
        HudType.Line c2 = p.line(cap.en(), 13);
        p.plain(c1, x, p.u(29), soft);
        p.plain(c2, x + c1.width + p.u(7), p.u(29), soft);
        if (bus && !(ride.motionState() == MotionState.IN_MOTION)) {
            stopLamp(w - p.u(14), p.u(23));
        }

        Label l = StripLayout.label(s.nameZh(), s.nameEn(), p.u(zhFirst ? 30 : 27), p.u(zhFirst ? 18 : 20), p.u(17), p.u(14), maxW, 2);
        float base = p.u(chipRows.isEmpty() ? 80 : 72) - (l.en().size() > 1 ? p.u(6) : 0);
        p.plain(l.zh(), x, base, main);
        float ey = base + p.u(24);
        for (HudType.Line e : l.en()) {
            p.plain(e, x, ey, main);
            ey += p.u(19);
        }
        if (!chipRows.isEmpty()) {
            float cy = Math.max(ey - p.u(10), p.u(108));
            for (List<LineCode.Chip> row : chipRows) {
                float cx = x;
                for (LineCode.Chip c : row) {
                    cx += p.chip(c, cx, cy, p.u(19), p.u(84), false) + p.u(5);
                }
                cy += p.u(23);
            }
        }
    }

    /** The red STOP lamp above a bus door, lit whenever the bus is pulling in. */
    private void stopLamp(float right, float cy) {
        HudType.Line l = p.line("停 STOP", 13);
        float h = p.u(22);
        float w = l.width + p.u(16);
        BufferedImage lamp = new BufferedImage((int) Math.ceil(w), (int) Math.ceil(h), BufferedImage.TYPE_INT_ARGB);
        Pen q = Pen.sprite(lamp, p.k);
        q.fill(Pen.rr(0, 0, w, h, p.u(4)), 0xE1251B);
        q.plain(l, (w - l.width) / 2, (h + HudType.capHeight(l.px)) / 2, 0xFFFFFF);
        p.fill(Pen.rr(right - w, cy - h / 2, w, h, p.u(4)), 0x4B1512);
        p.plain(l, right - w + (w - l.width) / 2, cy + HudType.capHeight(l.px) / 2, 0xA98784);
        scene.sprites.add(new HudScene.Sprite(lamp, right - w, cy - h / 2, 0, 0, HudScene.Motion.BLINK));
    }

    // ---- header ----

    /** A block at the right of the header. When the destination runs short of room the highest rank gives way first. */
    private record Item(int rank, float width, Item smaller, java.util.function.Consumer<Float> draw) {}

    private void header(float left, float right) {
        float y = p.u(12);
        float h = p.u(34);
        float x = left + badge(left, y, h) + p.u(11);
        Pair to = destination();
        float gap = p.u(18);
        float want = Math.min(p.u(270), stackWidth(to));
        List<Item> items = items(y, h);
        while (!items.isEmpty()) {
            float used = 0;
            for (Item it : items) {
                used += it.width + gap;
            }
            if (right - used - x >= want) {
                break;
            }
            int worst = 0;
            for (int i = 1; i < items.size(); i++) {
                if (items.get(i).rank > items.get(worst).rank) {
                    worst = i;
                }
            }
            Item it = items.remove(worst);
            if (it.smaller != null) {
                items.add(worst, it.smaller);
            }
        }
        float edge = right;
        for (Item it : items) {
            it.draw.accept(edge);
            edge -= it.width + gap;
        }
        stack(to, x, y, edge - x);
    }

    /** Right to left. */
    private List<Item> items(float y, float h) {
        List<Item> l = new ArrayList<>();
        if (showDoors()) {
            Item small = doors(3, y, h, false, null);
            l.add(doors(8, y, h, true, small));
        }
        String d = HudCopy.distance(ride.distToNextStopM());
        String t = HudCopy.time(ride.etaToNextStopSec());
        if (mode == StripTransportMode.AIRPLANE) {
            readout(l, 4, HudCopy.TIME, t, y);
            readout(l, 5, HudCopy.TO_GO, d, y);
            readout(l, 6, HudCopy.SPEED, Math.round(ride.speedKmh()) + " km/h", y);
            readout(l, 7, HudCopy.HEIGHT, Math.round(ride.headY()) + " m", y);
            return l;
        }
        if (!dwelling) {
            // The board of a tram or bus already says next / arriving, so its header only counts down.
            boolean board = mode == StripTransportMode.LIGHT_RAIL || mode == StripTransportMode.BUS;
            Pair cap = board ? HudCopy.TO_GO : ride.motionState() == MotionState.ARRIVING ? HudCopy.ARRIVING : HudCopy.NEXT;
            readout(l, 4, cap, d.isEmpty() ? t : t.isEmpty() ? d : d + " · " + t, y);
        }
        if (dwelling && !showDoors() && mode != StripTransportMode.LIGHT_RAIL && mode != StripTransportMode.BUS) {
            // Which side opens is not always known; then the pill would guess, so plain words say what is certain.
            Pair now = ride.motionState() == MotionState.DOORS_OPEN ? HudCopy.DOORS_OPEN : HudCopy.STOPPED;
            HudType.Line z = p.line(now.zh(), 16);
            HudType.Line e = p.line(now.en(), 14);
            l.add(new Item(4, Math.max(z.width, e.width), null, right -> {
                p.textEnd(z, right, y + p.u(15), HudInk.INK);
                p.textEnd(e, right, y + p.u(32), HudInk.INK_SOFT);
            }));
        }
        if (mode == StripTransportMode.CABLE_CAR) {
            readout(l, 6, HudCopy.HEIGHT, Math.round(ride.headY()) + " m", y);
        }
        if (mode == StripTransportMode.HSR) {
            readout(l, 9, HudCopy.CAR, String.valueOf(ride.carNumber()), y);
            l.add(new Item(7, lampWidth(), null, right -> lampSpeed(right, y)));
        }
        return l;
    }

    private void readout(List<Item> l, int rank, Pair label, String value, float y) {
        if (value.isEmpty()) {
            return;
        }
        HudType.Line a = p.line(label.zh(), 14);
        HudType.Line b = p.line(label.en(), 13);
        HudType.Line v = p.line(value, 18);
        float lw = a.width + p.u(5) + b.width;
        l.add(new Item(rank, Math.max(lw, v.width), null, right -> {
            p.text(a, right - lw, y + p.u(12), HudInk.INK_SOFT);
            p.text(b, right - b.width, y + p.u(12), HudInk.INK_SOFT);
            p.text(v, right - v.width, y + p.u(33), HudInk.INK);
        }));
    }

    private float badge(float x, float y, float h) {
        if (mode == StripTransportMode.BUS) {
            return ledBadge(x, y, h);
        }
        LineCode.Mark icon = mode == StripTransportMode.AIRPLANE ? LineCode.Mark.AIR : null;
        if (icon != null || mode == StripTransportMode.CABLE_CAR || mode == StripTransportMode.BOAT) {
            float w = Math.round(h * 1.16f);
            Shape box = Pen.rr(x, y, w, h, p.u(5));
            p.mark(box, rgb);
            double s = h * 0.78;
            Shape glyph = mode == StripTransportMode.CABLE_CAR ? Icons.gondola()
                    : mode == StripTransportMode.BOAT ? Icons.ferry() : Icons.plane();
            p.fill(Icons.at(glyph, x + (w - s) / 2, y + (h - s) / 2, s), HudInk.on(rgb));
            return w;
        }
        return p.badge(routeForms(), x, y, h, p.u(116), rgb);
    }

    /** Amber lamps on black, like a bus blind. */
    private float ledBadge(float x, float y, float h) {
        HudType.Line l = HudType.fitForms(routeForms(), h * 0.72f, h * 0.5f, 0.84f, p.u(90));
        float w = Math.round(Math.max(h * 1.3f, l.width + h * 0.56f));
        p.mark(Pen.rr(x, y, w, h, p.u(4)), 0x0D0F12);
        p.stroke(Pen.rr(x + 1, y + 1, w - 2, h - 2, p.u(3.4)), 1.4 * p.k, rgb);
        p.plainMid(l, x + w / 2, y + (h + HudType.capHeight(l.px)) / 2, 0xFFB52E);
        return w;
    }

    private List<String> routeForms() {
        if (!ride.routeNumber().isEmpty()) {
            return List.of(ride.routeNumber());
        }
        String zh = ride.routeNameZh().replaceAll("路$", "");
        String en = ride.routeNameEn().replaceAll("^Route\\s+", "");
        // Trams go by their brand in either language.
        boolean brand = mode == StripTransportMode.LIGHT_RAIL && !en.isEmpty() && en.indexOf(' ') < 0 && en.length() <= 8;
        return LineCode.forms(zh, en, zhFirst && !brand);
    }

    private Pair destination() {
        if (mode == StripTransportMode.AIRPLANE) {
            return new Pair("飞往 " + last().nameZh(), "To " + last().nameEn());
        }
        if (ride.circular()) {
            String zh = ride.routeNameZh();
            String en = ride.routeNameEn();
            return new Pair(zh.matches(".*[环環圈].*") ? zh : zh + " " + HudCopy.LOOP.zh(),
                    en.toLowerCase().contains("loop") ? en : (en + " " + HudCopy.LOOP.en()).trim());
        }
        return HudCopy.to(ride.terminusZh(), ride.terminusEn());
    }

    private float stackWidth(Pair d) {
        return Math.max(p.line(d.zh(), zhFirst ? 20 : 18).width, p.line(d.en(), zhFirst ? 14 : 16).width);
    }

    /** Chinese over English, sharing the header's two baselines. */
    private float stack(Pair d, float x, float y, float maxW) {
        HudType.Line z = p.fit(d.zh(), zhFirst ? 20 : 18, 15, maxW);
        HudType.Line e = p.fit(d.en(), zhFirst ? 14 : 16, 13, maxW);
        p.text(z, x, y + p.u(16), HudInk.INK);
        p.text(e, x, y + p.u(33), HudInk.INK_SOFT);
        return Math.max(z.width, e.width);
    }

    private boolean showDoors() {
        return ride.doorSide() != DoorSide.UNKNOWN && ride.motionState() != MotionState.IN_MOTION
                && mode != StripTransportMode.CABLE_CAR && mode != StripTransportMode.BOAT && mode != StripTransportMode.AIRPLANE;
    }

    /** Green pill, arrow at the end that opens. Sides are as seen facing the way the vehicle travels. */
    private Item doors(int rank, float y, float h, boolean english, Item smaller) {
        DoorSide side = ride.doorSide();
        Pair t = side == DoorSide.LEFT ? HudCopy.DOORS_LEFT : side == DoorSide.RIGHT ? HudCopy.DOORS_RIGHT : HudCopy.DOORS_BOTH;
        HudType.Line z = p.line(t.zh(), 15);
        HudType.Line e = p.line(t.en(), 13);
        boolean l = side != DoorSide.RIGHT;
        boolean r = side != DoorSide.LEFT;
        float disc = h * 0.74f;
        float pad = (h - disc) / 2;
        float tw = english ? Math.max(z.width, e.width) : z.width;
        float lead = l ? h + p.u(2) : p.u(16);
        float w = Math.round(lead + tw + (r ? h + p.u(2) : p.u(16)));
        return new Item(rank, w, smaller, right -> {
            float x = Math.round(right - w);
            float cy = y + h / 2;
            p.mark(Pen.rr(x, y, w, h, h / 2), HudInk.DOOR_GREEN);
            if (l) p.arrowDisc(x + pad + disc / 2, cy, disc / 2, true, HudInk.DOOR_GREEN);
            if (r) p.arrowDisc(x + w - pad - disc / 2, cy, disc / 2, false, HudInk.DOOR_GREEN);
            if (english) {
                p.plain(z, x + lead + (tw - z.width) / 2, cy - p.u(1.5), 0xFFFFFF);
                p.plain(e, x + lead + (tw - e.width) / 2, cy + p.u(12), 0xFFFFFF);
            } else {
                p.plain(z, x + lead, cy + p.u(5.4), 0xFFFFFF);
            }
        });
    }

    private double lampPitch() {
        return Math.max(2, Math.round(p.u(3)));
    }

    private float lampWidth() {
        return Math.round(p.u(26) + (float) Icons.digitsWidth(3, lampPitch()) + p.line("km/h", 13).width);
    }

    /** Red lamp digits, the way high-speed coaches show their speed above the door. */
    private void lampSpeed(float right, float y) {
        String s = String.valueOf(Math.min(999, Math.round(ride.speedKmh())));
        double pitch = lampPitch();
        float h = p.u(34);
        float w = lampWidth();
        float x = Math.round(right - w);
        p.mark(Pen.rr(x, y, w, h, p.u(4)), 0x140C0B);
        double dx = x + p.u(10);
        double dy = Math.round(y + (h - 7 * pitch) / 2);
        Icons.digits(p.g, "888", dx, dy, pitch, 0x2B1613);
        Icons.digits(p.g, s, dx + (3 - s.length()) * 6 * pitch, dy, pitch, 0xFF5A3C);
        p.plain(p.line("km/h", 13), (float) (dx + Icons.digitsWidth(3, pitch) + p.u(7)), (float) (dy + 7 * pitch), 0xF0A493);
    }

    // ---- the line ----

    /** Labels fitted strictly to each stop's allocated column width. */
    private final class Labels {
        final Label[] near = new Label[stops.size()];
        final Label[] big = new Label[stops.size()];
        boolean deep;

        Labels(float defaultMaxW, float k, int maxLines, StripCols cols) {
            for (int i = 0; i < stops.size(); i++) {
                float maxW = defaultMaxW;
                if (cols != null && i >= cols.start && i < cols.start + cols.shown) {
                    maxW = Math.max(48f * k, cols.colW[i - cols.start] - 12f * k);
                }
                StripStop s = stops.get(i);
                near[i] = StripLayout.label(s.nameZh(), s.nameEn(), (zhFirst ? 20 : 18) * k, (zhFirst ? 14 : 16) * k, (zhFirst ? 14 : 15) * k, 13 * k, maxW, maxLines);
                big[i] = StripLayout.label(s.nameZh(), s.nameEn(), (zhFirst ? 25 : 22) * k, (zhFirst ? 16 : 18) * k, (zhFirst ? 14 : 15) * k, 13 * k, maxW, maxLines);
                deep |= near[i].en().size() > 1 || big[i].en().size() > 1;
            }
        }
    }

    private float nodeHalf(int i) {
        if (platformNodes()) {
            return Pen.platformWidth(platformOf(i), p.u(i == focus ? 26 : 23)) / 2;
        }
        return p.u(i == focus ? 11.5 : 9.5);
    }

    private boolean platformNodes() {
        return mode == StripTransportMode.HSR || mode == StripTransportMode.BOAT;
    }

    private String platformOf(int i) {
        String n = stops.get(i).platformName();
        return n.isEmpty() || "#".equals(n) ? "–" : n;
    }

    private void strip(StripCols cols, float railDp, float clipL, float clipR, Labels labels, boolean chipRow) {
        int start = cols.start;
        int shown = cols.shown;
        float[] xs = cols.xs;
        float cy = Math.round(p.u(railDp));
        boolean moreLeft = start > 0;
        boolean moreRight = start + shown < stops.size() || ride.circular();
        int focusAt = focus - start;
        float inset = p.u(BEZEL);

        if (focusAt >= 0 && focusAt < shown) {
            float w = cols.colW[focusAt] - p.u(4);
            float chipExtraPx = cols.maxChipRows > 1 ? p.u((cols.maxChipRows - 1) * CHIP_ROW_STEP_DP) : 0f;
            float top = p.u(railDp - 41) - chipExtraPx;
            float bot = f.pxH() - p.u(BEZEL + 5) - (guided ? p.u(GUIDE_H) : 0);
            spot(xs[focusAt] - w / 2, top, w, bot - top);
        }

        // Track first, stations on top.
        float bar = p.u(mode == StripTransportMode.BOAT ? 12 : mode == StripTransportMode.LIGHT_RAIL ? 8 : 10);
        Shape clip = p.g.getClip();
        p.g.clip(p.inner(f.pxW(), f.pxH(), BEZEL, RADIUS));
        float x0 = moreLeft || clipL > 0 ? (clipL > 0 ? clipL : inset) : xs[0];
        float x1 = moreRight ? clipR - inset : xs[shown - 1];
        rail(p, x0, x1, cy, bar, false);
        int passedUpTo = Math.min(focusAt - (dwelling ? 0 : 1), shown - 1);
        if (passedUpTo >= 0) {
            float past = passedUpTo == focusAt ? 0 : nodeHalf(start + passedUpTo) + 1;
            rail(p, x0, xs[passedUpTo] + past, cy, bar, true);
        }
        p.g.setClip(clip);
        if (moreRight) {
            tail(clipR - inset, cy, bar);
        }
        travel(start, shown, xs, cy, bar);

        for (int i = 0; i < shown; i++) {
            int s = start + i;
            boolean passed = s < focus;
            boolean isTarget = guided && s == target;
            if (chipRow) {
                if (isTarget) {
                    flag(xs[i], cy, cols.colW[i], s);
                } else {
                    plug(xs[i], cy, s, passed, cols.chipRows.get(i));
                }
            }
            node(xs[i], cy, s, passed, isTarget);
            Label l = s == focus ? labels.big[s] : labels.near[s];
            int c1 = passed ? ink.passedInk() : HudInk.INK;
            int c2 = passed ? ink.passedInk() : s == focus ? HudInk.INK : HudInk.INK_SOFT;
            float base = p.u(railDp + 37);
            p.textMid(l.zh(), xs[i], base, c1);
            float ey = base + p.u(18.5);
            for (HudType.Line e : l.en()) {
                p.textMid(e, xs[i], ey, c2);
                ey += p.u(16);
            }
        }
    }

    /** Lit field behind the next station, edged in the line colour. */
    private void spot(float x, float y, float w, float h) {
        double t = p.u(1.8);
        p.fill(Pen.rr(x, y, w, h, p.u(7)), HudInk.rgba(HudInk.mix(0xFFFFFF, rgb, 0.05f), 0.94f));
        int edge = HudInk.needsEdge(rgb) ? HudInk.edge(rgb) : HudInk.mix(rgb, 0xFFFFFF, 0.25f);
        p.stroke(Pen.rr(x + t / 2, y + t / 2, w - t, h - t, p.u(6.2)), t, edge);
    }

    /** The bar itself: solid for metro, hollow for high speed, rippled water ahead of a ferry and calm behind it. */
    private void rail(Pen q, float x0, float x1, float cy, float h, boolean passed) {
        int c = passed ? HudInk.PASSED_BAR : rgb;
        Shape s = Pen.rr(x0, cy - h / 2, x1 - x0, h, 0);
        if (!passed) {
            q.rim(s);
        }
        q.fill(s, c);
        if (!passed && HudInk.needsEdge(rgb)) {
            int e = HudInk.edge(rgb);
            q.fill(Pen.rr(x0, cy - h / 2, x1 - x0, Math.max(1, q.u(1)), 0), e);
            q.fill(Pen.rr(x0, cy + h / 2 - Math.max(1, q.u(1)), x1 - x0, Math.max(1, q.u(1)), 0), e);
        }
        if (mode == StripTransportMode.HSR) {
            float in = Math.max(2, Math.round(h * 0.36f));
            q.fill(Pen.rr(x0, Math.round(cy - in / 2), x1 - x0, in, 0), passed ? 0xE9EDF2 : 0xFFFFFF);
        } else if (mode == StripTransportMode.BOAT && !passed) {
            Path2D wave = new Path2D.Double();
            double step = q.u(9);
            double from = Math.floor(x0 / step) * step;
            for (double x = from; x <= x1 + step; x += 1) {
                double yy = cy + Math.sin(x / step * Math.PI) * h * 0.17;
                if (x == from) wave.moveTo(x, yy); else wave.lineTo(x, yy);
            }
            Shape old = q.g.getClip();
            q.g.clip(s);
            q.stroke(wave, q.u(1.7), 0xFFFFFF);
            q.g.setClip(old);
        }
    }

    /** Where the line runs on past the panel it breaks up into three blocks. */
    private void tail(float right, float cy, float h) {
        for (int i = 0; i < 3; i++) {
            float x = right - p.u(6 + i * 11);
            p.fill(Pen.rr(x - p.u(5), cy - h / 2 - 1, p.u(5), h + 2, 0), backdrop(cy));
        }
    }

    /** Panel colour at a given height, for cutting gaps into opaque marks. */
    private int backdrop(float y) {
        return HudInk.mix(top(), bottom(), Math.max(0, Math.min(1, y / f.pxH())));
    }

    /** Sprites for the hop under way: covered track and the arrow that rides on it. */
    private void travel(int start, int shown, float[] xs, float cy, float bar) {
        int at = focus - start;
        if (dwelling) {
            if (at >= 0 && at + 1 < shown) {
                BufferedImage car = marker(false);
                p.g.drawImage(car, Math.round(xs[at] + nodeHalf(focus) + p.u(9)), Math.round(cy - car.getHeight() / 2f), null);
            }
            return;
        }
        if (at < 1 || at >= shown) {
            return;
        }
        float from = xs[at - 1] + nodeHalf(focus - 1);
        float to = xs[at] - nodeHalf(focus);
        int colH = Math.round(bar);
        BufferedImage col = new BufferedImage(1, colH, BufferedImage.TYPE_INT_ARGB);
        Pen q = Pen.sprite(col, p.k);
        rail(q, 0, 1, bar / 2, bar, true);
        scene.sprites.add(new HudScene.Sprite(col, from, cy - bar / 2, to - from, 0, HudScene.Motion.COVER));
        BufferedImage car = marker(false);
        scene.sprites.add(new HudScene.Sprite(car, from + p.u(1), cy - car.getHeight() / 2f,
                Math.max(0, to - from - car.getWidth() - p.u(2)), 0, HudScene.Motion.RUN));
        scene.progress = hopProgress(ride);
    }

    /** 0..1 along the hop to the next stop. The game passes the live value every frame. */
    public static float hopProgress(LiveTransitRideState r) {
        int n = r.stops().size();
        int focus = r.focusStopIndex();
        if (n < 2 || focus < 1) {
            return 0.5f;
        }
        return (float) Math.max(0, Math.min(1, r.routeProgress01() * (n - 1) - (focus - 1)));
    }

    /** The train itself: a dark capsule whose two chevrons point the way it is going. */
    private BufferedImage marker(boolean down) {
        int w = Math.round(p.u(down ? 20 : 28));
        int h = Math.round(p.u(18));
        BufferedImage im = new BufferedImage(down ? h : w, down ? w : h, BufferedImage.TYPE_INT_ARGB);
        Pen q = Pen.sprite(im, p.k);
        if (down) {
            q.g.translate(h, 0);
            q.g.rotate(Math.PI / 2);
        }
        q.fill(Pen.rr(0, 0, w, h, h / 2.0), 0xFFFFFF);
        q.fill(Pen.rr(1.2, 1.2, w - 2.4, h - 2.4, h / 2.0 - 1.2), HudInk.INK);
        chevrons(q, w / 2f, h / 2f, h * (down ? 0.58f : 0.66f));
        return im;
    }

    private static void chevrons(Pen q, float cx, float cy, float h) {
        double a = h * 0.30;
        for (int i = -1; i <= 1; i += 2) {
            double x = cx + i * h * 0.27;
            Path2D c = new Path2D.Double();
            c.moveTo(x - a / 2, cy - a);
            c.lineTo(x + a / 2, cy);
            c.lineTo(x - a / 2, cy + a);
            q.stroke(c, Math.max(1.4, h * 0.17), 0xFFFFFF);
        }
    }

    private void node(float x, float cy, int i, boolean passed, boolean isTarget) {
        boolean now = i == focus;
        int ring = passed ? HudInk.PASSED_RING : HudInk.INK;
        double t = p.u(now ? 3 : 2.6);
        if (platformNodes()) {
            float h = p.u(now ? 26 : 23);
            String name = platformOf(i);
            float w = Pen.platformWidth(name, h);
            Shape outer = Pen.rr(x - w / 2, cy - h / 2, w, h, h / 2);
            Shape in = Pen.rr(x - w / 2 + t, cy - h / 2 + t, w - 2 * t, h - 2 * t, h / 2 - t);
            p.mark(outer, isTarget ? HudInk.GUIDE_AMBER : ring);
            p.fill(in, passed ? 0xEEF1F5 : 0xFFFFFF);
            HudType.Line l = Pen.badgeText(name, h);
            float base = cy + HudType.capHeight(l.px) / 2;
            p.plainMid(l, x, base, passed ? HudInk.INK_PASSED : HudInk.INK);
            if (now) {
                lamp(outer, in, l, x, base);
            }
            return;
        }
        double r = p.u(now ? 11.5 : 9.5);
        Shape outer;
        Shape in;
        if (mode == StripTransportMode.BUS) {
            outer = Pen.rr(x - r, cy - r, r * 2, r * 2, r * 0.42);
            in = Pen.rr(x - r + t, cy - r + t, (r - t) * 2, (r - t) * 2, r * 0.2);
        } else if (chips(stops.get(i)).size() > 1 && mode == StripTransportMode.METRO && !(guided && i == target)) {
            // Several lines meet here: the marker grows into the tall interchange capsule.
            // Its top edge meets the foot of the chips exactly.
            double up = p.u(18) - r;
            outer = Pen.rr(x - r, cy - r - up, r * 2, r * 2 + up, r);
            in = Pen.rr(x - r + t, cy - r - up + t, (r - t) * 2, (r - t) * 2 + up, r - t);
        } else {
            outer = Pen.disc(x, cy, r);
            in = Pen.disc(x, cy, r - t);
        }
        p.mark(outer, isTarget ? 0xB36B00 : ring);
        p.fill(in, passed ? 0xF4F7FA : now ? 0xFFFFFF : isTarget ? HudInk.GUIDE_AMBER
                : mode == StripTransportMode.METRO ? HudInk.LIT : 0xFFFFFF);
        if (now) {
            lamp(outer, in, null, x, cy);
        }
    }

    /** The lit state of the next station, kept as its own sprite so it can blink for free. */
    private void lamp(Shape outer, Shape in, HudType.Line label, float x, float base) {
        var b = outer.getBounds();
        BufferedImage im = new BufferedImage(b.width + 2, b.height + 2, BufferedImage.TYPE_INT_ARGB);
        Pen q = Pen.sprite(im, p.k);
        q.g.translate(-b.x, -b.y);
        q.fill(outer, HudInk.INK);
        q.fill(in, mode == StripTransportMode.METRO || platformNodes() ? HudInk.LIT
                : mode == StripTransportMode.BUS ? 0xFFB52E : 0xFFD200);
        if (label != null) {
            q.plainMid(label, x, base, HudInk.INK);
        }
        scene.sprites.add(new HudScene.Sprite(im, b.x, b.y, 0, 0, HudScene.Motion.BLINK));
    }

    // ---- interchanges ----

    private boolean anyInterchange() {
        for (StripStop s : stops) {
            if (!chips(s).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private List<LineCode.Chip> chips(StripStop s) {
        List<LineCode.Chip> out = new ArrayList<>();
        for (InterchangeBadge b : s.interchanges()) {
            if (b.railway() && mode == StripTransportMode.HSR || b.airport() && mode == StripTransportMode.AIRPLANE) {
                continue;
            }
            LineCode.Chip c = LineCode.chip(b, zhFirst);
            if (!out.contains(c)) {
                out.add(c);
            }
        }
        return out;
    }

    /** Interchange lines plug in from above, showing EVERY line in full (never truncating to "+N"). */
    private void plug(float x, float cy, int stopIdx, boolean passed, List<List<LineCode.Chip>> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        List<LineCode.Chip> all = chips(stops.get(stopIdx));
        float h = p.u(CHIP_H_DP);
        float gap = p.u(CHIP_GAP_DP);
        float maxChip = chipMaxPx(all.size(), p.k);
        float bottom = cy - p.u(17.5);
        if (all.size() == 1) {
            p.mark(Pen.rr(x - p.u(4.5), bottom - 1, p.u(9), cy - bottom + 1, 0),
                    passed ? HudInk.mix(all.get(0).rgb(), 0xC4CCD6, 0.62f) : all.get(0).rgb());
        }
        // Draw rows from bottom row upward so the primary row anchors directly above the station node
        for (int r = 0; r < rows.size(); r++) {
            List<LineCode.Chip> row = rows.get(r);
            if (row.isEmpty()) continue;
            float rw = -gap;
            for (LineCode.Chip c : row) {
                rw += Pen.chipWidth(c, h, maxChip) + gap;
            }
            float rowBottom = bottom - r * p.u(CHIP_ROW_STEP_DP);
            float cx = Math.round(x - rw / 2f);
            for (LineCode.Chip c : row) {
                cx += p.chip(c, cx, rowBottom - h, h, maxChip, passed) + gap;
            }
        }
    }

    // ---- guidance ----

    private static final float GUIDE_H = 44;

    /** Amber flag over the stop where the player leaves this vehicle. */
    private void flag(float x, float cy, float pitch, int i) {
        boolean change = nav.transferAlight();
        Pair t = change ? HudCopy.CHANGE : HudCopy.GET_OFF;
        HudType.Line z = p.line(t.zh(), 15);
        HudType.Line e = p.line(t.en(), 13);
        float h = p.u(25);
        float w = Math.round(z.width + p.u(6) + e.width + p.u(20));
        if (w > pitch - p.u(4)) {
            e = p.line("", 13);
            w = Math.round(z.width + p.u(22));
        }
        float bottom = cy - p.u(18);
        Area a = new Area(Pen.rr(x - w / 2, bottom - h, w, h, p.u(5)));
        Path2D tip = new Path2D.Double();
        tip.moveTo(x - p.u(7), bottom - 1);
        tip.lineTo(x + p.u(7), bottom - 1);
        tip.lineTo(x, bottom + p.u(6));
        tip.closePath();
        a.add(new Area(tip));
        p.mark(a, HudInk.GUIDE_AMBER);
        float base = bottom - h / 2 + p.u(5.4);
        float tx = x - (z.width + (e.width > 0 ? p.u(6) + e.width : 0)) / 2;
        p.plain(z, tx, base, HudInk.INK);
        p.plain(e, tx + z.width + p.u(6), base, HudInk.INK);
    }

    /** One amber strip along the bottom edge: how many stops, where, then which line and platform. */
    private void guide(float y, float x0, float x1) {
        int left = Math.max(0, target - focus);
        StripStop s = stops.get(target);
        float cy = y + p.u(GUIDE_H / 2 + 1);
        float x = x0 + p.u(16);
        Pair count = left == 0 ? (dwelling ? new Pair("请在本站下车", "Get off now") : new Pair("请准备下车", "Next stop is yours"))
                : new Pair("再坐 " + left + " 站", left + (left == 1 ? " more stop" : " more stops"));
        x += guideStack(count, x, cy, p.u(190)) + p.u(18);
        x += divider(x, cy) + p.u(18);

        boolean change = nav.transferAlight() && !nav.nextTransferRouteName().isEmpty();
        float right = x1 - p.u(16);
        float ph = p.u(26);
        Pair where = new Pair("在" + s.nameZh() + (change ? "换乘" : "下车"), (change ? "Change at " : "Get off at ") + s.nameEn());
        float whereW = guideWidth(where);
        if (change) {
            String[] line = MtrStripMapModel.splitMtrBilingual(nav.nextTransferRouteName());
            String[] term = MtrStripMapModel.splitMtrBilingual(nav.nextTransferTerminus());
            Pair to = HudCopy.to(term[0], term[1]);
            List<String> forms = LineCode.forms(line[0], line[1], zhFirst);
            String plat = nav.nextTransferPlatformName();
            float fixed = p.u(37) + Pen.badgeWidth(forms, ph, p.u(92)) + p.u(8) + (plat.isEmpty() ? 0 : Pen.platformWidth(plat, ph) + p.u(10));
            float toW = guideWidth(to);
            float spare = right - x - fixed;
            if (whereW + toW > spare) {
                // Whichever name is longer gives up width first; both keep at least a third.
                float even = spare / 2;
                if (toW > even && whereW > even) {
                    toW = whereW = even;
                } else if (toW > even) {
                    toW = spare - whereW;
                } else {
                    whereW = spare - toW;
                }
            }
            guideStack(where, x, cy, whereW + 1);
            x += whereW + p.u(18);
            x += divider(x, cy) + p.u(18);
            int c = nav.nextTransferColorRgb() & 0xFFFFFF;
            x += p.badge(forms, x, cy - ph / 2, ph, p.u(92), c) + p.u(8);
            if (!plat.isEmpty()) {
                x += p.platform(plat, x, cy, ph, c, -1) + p.u(10);
            }
            guideStack(to, x, cy, right - x);
        } else {
            boolean exit = !nav.alightExitCode().isEmpty();
            float spare = right - x - (exit ? p.u(37) + exitWidth(nav.alightExitCode(), ph) : 0);
            x += guideStack(where, x, cy, spare) + p.u(18);
            if (exit) {
                x += divider(x, cy) + p.u(18);
                exitBadge(nav.alightExitCode(), x, cy, ph);
            }
        }
    }

    private float guideWidth(Pair t) {
        return Math.max(p.line(t.zh(), 17).width, p.line(t.en(), 13).width);
    }

    private float exitWidth(String code, float h) {
        return Math.max(h, p.line(code, 17).width + p.u(14)) + p.u(9) + guideWidth(new Pair("出口", "Exit"));
    }

    /** Yellow letter on black, as on the exit signs. */
    private void exitBadge(String code, float x, float cy, float h) {
        HudType.Line l = p.line(code, 17);
        float w = Math.max(h, l.width + p.u(14));
        p.mark(Pen.rr(x, cy - h / 2, w, h, p.u(4)), HudInk.INK);
        p.plainMid(l, x + w / 2, cy + HudType.capHeight(l.px) / 2, 0xFFE000);
        guideStack(new Pair("出口", "Exit"), x + w + p.u(9), cy, p.u(80));
    }

    private float guideStack(Pair t, float x, float cy, float maxW) {
        HudType.Line z = p.fit(t.zh(), 17, 13, maxW);
        HudType.Line e = p.fit(t.en(), 13, 13, maxW);
        p.plain(z, x, cy - p.u(1.5), HudInk.INK);
        p.plain(e, x, cy + p.u(14.5), HudInk.INK_SOFT);
        return Math.max(z.width, e.width);
    }

    private float divider(float x, float cy) {
        p.fill(Pen.rr(x, cy - p.u(13), Math.max(1, p.u(1.4)), p.u(26), 0), HudInk.rgba(0x8A5A00, 0.45f));
        return p.u(1.4);
    }

    // =====================================================================================================
    // Cable car
    // =====================================================================================================

    private Placed topCable(Viewport v, int y) {
        Frame plan = StripLayout.top(v, 6, y);
        open(plan.withHeightPx(180 * plan.k()), 0xF6FBFF, 0xDCEBF6);
        header(p.u(14), f.pxW() - p.u(14));
        profile(p.u(14), f.pxW() - p.u(14), p.u(62), p.u(100), p.u(146), true);
        return new Placed(f, scene);
    }

    /** Stations at their true relative heights, the rope sagging between them and the cabin where it really is. */
    private void profile(float x0, float x1, float yTop, float yBottom, float nameBase, boolean wide) {
        int n = stops.size();
        float pitch = (x1 - x0) / n;
        double lo = Double.MAX_VALUE;
        double hi = -Double.MAX_VALUE;
        for (StripStop s : stops) {
            lo = Math.min(lo, s.y());
            hi = Math.max(hi, s.y());
        }
        double span = Math.max(8, hi - lo);
        float[] xs = new float[n];
        float[] ys = new float[n];
        for (int i = 0; i < n; i++) {
            xs[i] = Math.round(x0 + pitch * (i + 0.5f));
            ys[i] = (float) (yBottom - (stops.get(i).y() - lo) / span * (yBottom - yTop - p.u(10)));
        }
        float ground = yBottom + p.u(24);

        Path2D land = new Path2D.Double();
        land.moveTo(xs[0], ground);
        for (int i = 0; i < n; i++) {
            if (i == 0) land.lineTo(xs[0], ys[0]);
            else land.append(rope(xs[i - 1], ys[i - 1], xs[i], ys[i]).getPathIterator(null), true);
        }
        land.lineTo(xs[n - 1], ground);
        land.closePath();
        p.fill(land, new GradientPaint(0, yTop, HudInk.rgba(HudInk.mix(rgb, 0x5FA8D8, 0.55f), 0.30f), 0, ground, HudInk.rgba(0x5FA8D8, 0.05f)));

        for (int i = 0; i < n; i++) {
            p.g.setColor(HudInk.rgba(HudInk.INK_SOFT, 0.55f));
            p.g.setStroke(new BasicStroke(Math.max(1, p.u(1.2)), BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 1, new float[]{p.u(3), p.u(3)}, 0));
            p.g.draw(seg(xs[i], ys[i], xs[i], ground));
        }
        for (int i = 1; i < n; i++) {
            boolean passed = i < focus || dwelling && i == focus;
            Path2D r = rope(xs[i - 1], ys[i - 1], xs[i], ys[i]);
            p.rim(r);
            p.stroke(r, p.u(4), passed ? 0x9AA7B5 : rgb);
        }

        for (int i = 0; i < n; i++) {
            boolean passed = i < focus;
            node(xs[i], ys[i], i, passed, false);
            StripStop s = stops.get(i);
            boolean now = i == focus;
            Label l = StripLayout.label(s.nameZh(), s.nameEn(), p.u(now ? (zhFirst ? 23 : 21) : (zhFirst ? 19 : 17)),
                    p.u(now ? (zhFirst ? 15 : 17) : (zhFirst ? 14 : 15)), p.u(13), p.u(13), pitch - p.u(12), 1);
            int c = passed ? ink.passedInk() : HudInk.INK;
            if (wide) {
                // Height sits beside the name so the two never compete for the same line.
                HudType.Line m = p.line(Math.round(s.y()) + " m", 14);
                float w = l.zh().width + p.u(8) + m.width;
                p.text(l.zh(), xs[i] - w / 2, nameBase, c);
                p.text(m, xs[i] - w / 2 + l.zh().width + p.u(8), nameBase, passed ? ink.passedInk() : HudInk.INK_SOFT);
            } else {
                p.textMid(l.zh(), xs[i], nameBase, c);
            }
            if (!l.en().isEmpty()) {
                p.textMid(l.en().get(0), xs[i], nameBase + p.u(18), passed ? ink.passedInk() : HudInk.INK_SOFT);
            }
        }

        if (!dwelling && focus > 0) {
            float t = hopProgress(ride);
            double cx = xs[focus - 1] + (xs[focus] - xs[focus - 1]) * t;
            double cy = ropeY(ys[focus - 1], ys[focus], xs[focus] - xs[focus - 1], t);
            double s = p.u(23);
            Shape cabin = Icons.at(Icons.gondola(), cx - s / 2, cy - s * 0.10, s);
            p.stroke(cabin, p.u(3.4), 0xFFFFFF);
            p.fill(cabin, HudInk.INK);
        }
    }

    private static Path2D seg(double x0, double y0, double x1, double y1) {
        Path2D s = new Path2D.Double();
        s.moveTo(x0, y0);
        s.lineTo(x1, y1);
        return s;
    }

    private double ropeY(double y0, double y1, double dx, double t) {
        return y0 + (y1 - y0) * t + Math.min(p.u(9), Math.abs(dx) * 0.05) * 4 * t * (1 - t);
    }

    private Path2D rope(double x0, double y0, double x1, double y1) {
        Path2D s = new Path2D.Double();
        s.moveTo(x0, y0);
        for (int i = 1; i <= 24; i++) {
            double t = i / 24.0;
            s.lineTo(x0 + (x1 - x0) * t, ropeY(y0, y1, x1 - x0, t));
        }
        return s;
    }

    // =====================================================================================================
    // Airplane
    // =====================================================================================================

    private static final int AIR_TEAL = 0x00757D;

    private Placed topFlight(Viewport v, int y) {
        Frame plan = StripLayout.top(v, 6, y);
        open(plan.withHeightPx(163 * plan.k()), 0xF7FCFD, 0xDDEDF0);
        header(p.u(14), f.pxW() - p.u(14));
        float side = Math.min(p.u(228), f.pxW() * 0.27f);
        airport(first(), true, p.u(16), side - p.u(16), p.u(90), false);
        airport(last(), false, f.pxW() - p.u(16), side - p.u(16), p.u(90), true);
        arc(side + p.u(24), f.pxW() - side - p.u(24), p.u(72), p.u(132));
        return new Placed(f, scene);
    }

    private void airport(StripStop s, boolean origin, float x, float maxW, float base, boolean rightAlign) {
        String code = MtrStripMapModel.deriveAirportCode(s.nameZh(), s.nameEn(), ride.routeNameZh(), origin);
        HudType.Line c = p.line(code, 36);
        float gateH = p.u(24);
        String gate = s.platformName();
        float gw = gate.isEmpty() ? 0 : Pen.platformWidth(gate, gateH);
        HudType.Line g1 = p.line(HudCopy.GATE.zh(), 13);
        HudType.Line g2 = p.line(HudCopy.GATE.en(), 13);
        float gl = Math.max(g1.width, g2.width);
        float mid = base - HudType.capHeight(c.px) / 2;
        if (rightAlign) {
            p.text(c, x - c.width, base, HudInk.INK);
            if (gw > 0) {
                float gx = x - c.width - p.u(14) - gw;
                p.platform(gate, gx, mid, gateH, AIR_TEAL, -1);
                p.textEnd(g1, gx - p.u(6), mid - p.u(1), HudInk.INK_SOFT);
                p.textEnd(g2, gx - p.u(6), mid + p.u(12.5), HudInk.INK_SOFT);
            }
        } else {
            p.text(c, x, base, HudInk.INK);
            if (gw > 0) {
                float gx = x + c.width + p.u(14);
                p.platform(gate, gx, mid, gateH, AIR_TEAL, -1);
                p.text(g1, gx + gw + p.u(6), mid - p.u(1), HudInk.INK_SOFT);
                p.text(g2, gx + gw + p.u(6), mid + p.u(12.5), HudInk.INK_SOFT);
            }
        }
        HudType.Line z = p.fit(s.nameZh(), zhFirst ? 19 : 17, 14, maxW);
        HudType.Line e = p.fit(s.nameEn(), zhFirst ? 14 : 15, 13, maxW);
        if (rightAlign) {
            p.textEnd(z, x, base + p.u(27), HudInk.INK);
            p.textEnd(e, x, base + p.u(45), HudInk.INK_SOFT);
        } else {
            p.text(z, x, base + p.u(27), HudInk.INK);
            p.text(e, x, base + p.u(45), HudInk.INK_SOFT);
        }
    }

    private void arc(float x0, float x1, float yTop, float yBase) {
        double t = Math.max(0, Math.min(1, ride.routeProgress01()));
        Path2D whole = arcPath(x0, x1, yTop, yBase, 0, 1);
        p.rim(whole);
        p.g.setColor(new Color(0x93A5B0));
        p.g.setStroke(new BasicStroke(p.u(2.6), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND, 1, new float[]{p.u(1), p.u(7)}, 0));
        p.g.draw(whole);
        p.stroke(arcPath(x0, x1, yTop, yBase, 0, t), p.u(4), AIR_TEAL);
        for (int i = 0; i < 2; i++) {
            float x = i == 0 ? x0 : x1;
            p.mark(Pen.disc(x, yBase, p.u(8.5)), HudInk.INK);
            p.fill(Pen.disc(x, yBase, p.u(5.9)), i == 0 ? 0xF4F7FA : 0xFFFFFF);
        }
        BufferedImage lit = new BufferedImage(Math.round(p.u(20)), Math.round(p.u(20)), BufferedImage.TYPE_INT_ARGB);
        Pen q = Pen.sprite(lit, p.k);
        q.fill(Pen.disc(lit.getWidth() / 2.0, lit.getHeight() / 2.0, p.u(5.9)), HudInk.LIT);
        scene.sprites.add(new HudScene.Sprite(lit, x1 - lit.getWidth() / 2f, yBase - lit.getHeight() / 2f, 0, 0, HudScene.Motion.BLINK));

        double px = x0 + (x1 - x0) * t;
        double py = arcY(yTop, yBase, t);
        double angle = Math.atan2(arcY(yTop, yBase, Math.min(1, t + 0.02)) - arcY(yTop, yBase, Math.max(0, t - 0.02)), (x1 - x0) * 0.04);
        double s = p.u(34);
        AffineTransform at = AffineTransform.getTranslateInstance(px, py);
        at.rotate(angle + Math.PI / 2);
        Shape plane = at.createTransformedShape(Icons.at(Icons.plane(), -s / 2, -s / 2, s));
        p.stroke(plane, p.u(4.5), 0xFFFFFF);
        p.fill(plane, HudInk.INK);
    }

    private static double arcY(double top, double base, double t) {
        return base - (base - top) * Math.sin(Math.PI * t);
    }

    private static Path2D arcPath(double x0, double x1, double top, double base, double a, double b) {
        Path2D s = new Path2D.Double();
        for (int i = 0; i <= 48; i++) {
            double t = a + (b - a) * i / 48;
            double x = x0 + (x1 - x0) * t;
            if (i == 0) s.moveTo(x, arcY(top, base, t)); else s.lineTo(x, arcY(top, base, t));
        }
        return s;
    }

    // =====================================================================================================
    // Corner card
    // =====================================================================================================

    public static Placed corner(Viewport v, LiveTransitRideState ride, NavOverlayContext nav, boolean zhFirst, HudInk ink) {
        return new StripMapPainter(ride, nav, zhFirst, ink).cornerCard(v);
    }

    private record CornerRowPlan(boolean inlineChips, List<List<LineCode.Chip>> chipRows, float heightDp) {}

    private List<CornerRowPlan> planCornerRows(int start, int rows, float cardPxW, float k) {
        float nameX = (platformNodes() ? 66f : 50f) * k;
        float right = cardPxW - 14f * k;
        float ch = 18f * k;
        float gap = 3f * k;
        float maxC = CHIP_MAX * k;
        List<CornerRowPlan> out = new ArrayList<>(rows);
        for (int i = 0; i < rows; i++) {
            int s = start + i;
            StripStop st = stops.get(s);
            boolean now = s == focus;
            float baseDp = now ? FOCUS_ROW : ROW;
            List<LineCode.Chip> all = chips(st);
            if (all.isEmpty()) {
                out.add(new CornerRowPlan(true, List.of(), baseDp));
                continue;
            }
            float natural = Math.max(
                    HudType.line(st.nameZh(), (now ? (zhFirst ? 22 : 20) : (zhFirst ? 18 : 16)) * k).width,
                    HudType.line(st.nameEn(), (now ? (zhFirst ? 15 : 17) : (zhFirst ? 13 : 14)) * k).width
            );
            float limit = nameX + Math.min(natural, (right - nameX) * 0.68f) + 6f * k;
            float allW = -gap;
            for (LineCode.Chip c : all) {
                allW += Pen.chipWidth(c, ch, maxC) + gap;
            }
            if (right - allW >= limit) {
                out.add(new CornerRowPlan(true, List.of(all), baseDp));
            } else {
                // Expand this station row height to display ALL interchange chips cleanly below the station name
                List<List<LineCode.Chip>> wrapped = wrapAllChips(all, Math.max(60f * k, right - nameX), ch, gap, maxC);
                float extraDp = wrapped.size() * 21f + 4f;
                out.add(new CornerRowPlan(false, wrapped, baseDp + extraDp));
            }
        }
        return out;
    }

    private float cornerLadderHeightDp(int start, List<CornerRowPlan> plans) {
        boolean hop = start < focus;
        float sum = hop ? HOP : 0f;
        for (CornerRowPlan rp : plans) {
            sum += rp.heightDp();
        }
        return sum;
    }

    private Placed cornerCard(Viewport v) {
        float k = StripLayout.unit(v.guiScale());
        StripLayout.Slot slot = StripLayout.corner(v, ride.driverHoldingKey());
        float cardPxW = slot.w() * v.guiScale();
        float guide = guided ? 92 : 0;
        float room = slot.room() * v.guiScale() / k;
        float status = mode == StripTransportMode.AIRPLANE ? 0 : 42;
        float art = mode == StripTransportMode.AIRPLANE ? 166 : mode == StripTransportMode.CABLE_CAR ? 128 : 0;
        // Small windows: a drawn profile gives way to the plain list, then the list shortens, then the status row goes.
        boolean picture = art > 0 && 66 + status + art + guide <= room;
        int rows = Math.min(stops.size(), 5);
        int start = StripLayout.windowStart(stops.size(), focus, target, rows);
        List<CornerRowPlan> rowPlans = picture ? List.of() : planCornerRows(start, rows, cardPxW, k);
        while (!picture && rows > 2 && 66 + status + cornerLadderHeightDp(start, rowPlans) + guide > room) {
            rows--;
            start = StripLayout.windowStart(stops.size(), focus, target, rows);
            rowPlans = planCornerRows(start, rows, cardPxW, k);
        }
        float body = picture ? art : cornerLadderHeightDp(start, rowPlans);
        if (66 + status + body + guide > room) {
            status = 0;
        }
        open(slot.frame((66 + status + body + guide) * k, v.guiScale(), k), top(), bottom(), 0, guide);

        float right = f.pxW() - p.u(13);
        float x = p.u(13);
        float bw = badge(x, p.u(12), p.u(34));
        Pair to = destination();
        if (mode == StripTransportMode.HSR && right - lampWidth() - p.u(8) - x - bw - p.u(10) >= Math.min(p.u(140), stackWidth(to))) {
            lampSpeed(right, p.u(12));
            right -= lampWidth() + p.u(8);
        }
        stack(to, x + bw + p.u(10), p.u(12), right - x - bw - p.u(10));
        float y = p.u(56);
        if (status > 0) {
            statusRow(y);
            y += p.u(status);
        }
        if (!picture) {
            ladder(y, start, rows, rowPlans);
        } else if (mode == StripTransportMode.CABLE_CAR) {
            cornerCable(y);
        } else {
            cornerFlight(y);
        }
        if (guided) {
            cornerGuide(f.pxH() - p.u(92 + BEZEL));
        }
        return new Placed(f, scene);
    }

    private static final float CHIP_MAX = 86;
    private static final float ROW = 39;
    private static final float FOCUS_ROW = 47;
    /** Extra height before the next station, so the train has somewhere to run. */
    private static final float HOP = 12;

    private void statusRow(float y) {
        float x = p.u(13);
        float right = f.pxW() - p.u(13);
        p.fill(Pen.rr(p.u(BEZEL), y - p.u(1), f.pxW() - 2 * p.u(BEZEL), Math.max(1, p.u(1)), 0), HudInk.rgba(HudInk.INK, 0.16f));
        if (!dwelling) {
            Pair cap = ride.motionState() == MotionState.ARRIVING ? HudCopy.ARRIVING : HudCopy.NEXT;
            HudType.Line a = p.line(cap.zh(), 15);
            HudType.Line b = p.line(cap.en(), 13);
            p.text(a, x, y + p.u(17), HudInk.INK);
            p.text(b, x, y + p.u(33), HudInk.INK_SOFT);
            String d = HudCopy.distance(ride.distToNextStopM());
            String t = HudCopy.time(ride.etaToNextStopSec());
            HudType.Line v = p.line(d.isEmpty() ? t : t.isEmpty() ? d : d + " · " + t, 18);
            p.text(v, x + Math.max(a.width, b.width) + p.u(12), y + p.u(26), HudInk.INK);
            if (showDoors()) {
                doors(0, y + p.u(5), p.u(32), false, null).draw.accept(right);
            } else if (mode == StripTransportMode.CABLE_CAR) {
                HudType.Line m = p.line(Math.round(ride.headY()) + " m", 18);
                p.textEnd(m, right, y + p.u(26), HudInk.INK);
                HudType.Line hz = p.line(HudCopy.HEIGHT.zh(), 15);
                HudType.Line he = p.line(HudCopy.HEIGHT.en(), 13);
                p.textEnd(hz, right - m.width - p.u(8), y + p.u(17), HudInk.INK_SOFT);
                p.textEnd(he, right - m.width - p.u(8), y + p.u(33), HudInk.INK_SOFT);
            } else if (mode == StripTransportMode.HSR) {
                HudType.Line m = p.line(String.valueOf(ride.carNumber()), 18);
                p.textEnd(m, right, y + p.u(26), HudInk.INK);
                HudType.Line cz = p.line(HudCopy.CAR.zh(), 15);
                HudType.Line ce = p.line(HudCopy.CAR.en(), 13);
                p.textEnd(cz, right - m.width - p.u(8), y + p.u(17), HudInk.INK_SOFT);
                p.textEnd(ce, right - m.width - p.u(8), y + p.u(33), HudInk.INK_SOFT);
            }
            return;
        }
        if (showDoors()) {
            doors(0, y + p.u(4), p.u(34), true, null).draw.accept(right);
        }
        Pair cap = ride.motionState() == MotionState.DOORS_OPEN ? HudCopy.DOORS_OPEN : HudCopy.STOPPED;
        p.text(p.line(cap.zh(), 15), x, y + p.u(17), HudInk.INK);
        p.text(p.line(cap.en(), 13), x, y + p.u(33), HudInk.INK_SOFT);
    }

    private void ladder(float y, int start, int rows, List<CornerRowPlan> rowPlans) {
        float rail = p.u(platformNodes() ? 34 : 27);
        float nameX = p.u(platformNodes() ? 66 : 50);
        float[] cy = new float[rows];
        float[] top = new float[rows];
        float[] rowH = new float[rows];
        float at = y;
        for (int i = 0; i < rows; i++) {
            CornerRowPlan rp = rowPlans.get(i);
            float baseH = p.u(start + i == focus ? FOCUS_ROW : ROW);
            float h = p.u(rp.heightDp());
            if (start + i == focus && i > 0) {
                // The train runs here.
                at += p.u(HOP);
            }
            top[i] = at;
            rowH[i] = h;
            cy[i] = Math.round(at + baseH / 2f);
            at += h;
        }
        int focusAt = focus - start;
        if (focusAt >= 0 && focusAt < rows) {
            spot(p.u(7), top[focusAt] + 1, f.pxW() - p.u(14), rowH[focusAt] - 2);
        }
        if (guided && target > focus && target - start < rows) {
            int ti = target - start;
            p.fill(Pen.rr(p.u(7), top[ti] + 1, f.pxW() - p.u(14), rowH[ti] - 2, p.u(7)), HudInk.rgba(HudInk.GUIDE_PALE, 0.95f));
        }

        float bar = p.u(mode == StripTransportMode.LIGHT_RAIL ? 8 : 10);
        boolean above = start > 0;
        boolean below = start + rows < stops.size() || ride.circular();
        float y0 = above ? y : cy[0];
        float y1 = below ? at + p.u(4) : cy[rows - 1];
        post(rail, y0, y1, bar, false);
        int passed = focusAt - (dwelling ? 0 : 1);
        if (passed >= 0) {
            int at0 = Math.min(passed, rows - 1);
            post(rail, y0, cy[at0] + (at0 == focusAt ? 0 : p.u(platformNodes() ? 14 : 12)), bar, true);
        }
        if (!dwelling && focusAt >= 1) {
            float a = cy[focusAt - 1];
            float b = cy[focusAt];
            float t = hopProgress(ride);
            float reach = p.u(platformNodes() ? 13.5 : 11.5);
            float from = a + reach;
            float to = b - reach;
            int bw = Math.round(bar);
            BufferedImage row = new BufferedImage(bw, 1, BufferedImage.TYPE_INT_ARGB);
            Pen q = Pen.sprite(row, p.k);
            q.g.translate(bw, 0);
            q.g.rotate(Math.PI / 2);
            rail(q, 0, 1, bar / 2, bar, true);
            scene.sprites.add(new HudScene.Sprite(row, rail - bar / 2, from, 0, to - from, HudScene.Motion.COVER));
            BufferedImage car = marker(true);
            scene.sprites.add(new HudScene.Sprite(car, rail - car.getWidth() / 2f, from, 0,
                    Math.max(0, to - from - car.getHeight()), HudScene.Motion.RUN));
            scene.progress = t;
        }

        for (int i = 0; i < rows; i++) {
            int s = start + i;
            StripStop st = stops.get(s);
            CornerRowPlan rp = rowPlans.get(i);
            boolean gone = s < focus;
            boolean now = s == focus;
            boolean goal = guided && s == target;
            node(rail, cy[i], s, gone, goal);

            float right = f.pxW() - p.u(14);
            float ch = p.u(18);
            float cx = right;
            if (rp.inlineChips() && !rp.chipRows().isEmpty()) {
                List<LineCode.Chip> use = rp.chipRows().get(0);
                for (int j = use.size() - 1; j >= 0; j--) {
                    float cw = Pen.chipWidth(use.get(j), ch, p.u(CHIP_MAX));
                    p.chip(use.get(j), cx - cw, cy[i] - ch / 2, ch, p.u(CHIP_MAX), gone);
                    cx -= cw + p.u(3);
                }
            }
            float room = Math.max(p.u(40), cx - nameX - p.u(5));
            HudType.Line z = p.fit(st.nameZh(), now ? (zhFirst ? 22 : 20) : (zhFirst ? 18 : 16), 14, room);
            HudType.Line e = p.fit(st.nameEn(), now ? (zhFirst ? 15 : 17) : (zhFirst ? 13 : 14), 13, room);
            int c1 = gone ? ink.passedInk() : HudInk.INK;
            int c2 = gone ? ink.passedInk() : HudInk.INK_SOFT;
            p.text(z, nameX, cy[i] - p.u(1), c1);
            p.text(e, nameX, cy[i] + p.u(now ? 16.5 : 14.5), c2);

            if (!rp.inlineChips() && !rp.chipRows().isEmpty()) {
                float chipY = cy[i] + p.u(now ? 22 : 20);
                for (List<LineCode.Chip> cRow : rp.chipRows()) {
                    float rx = nameX;
                    for (LineCode.Chip c : cRow) {
                        rx += p.chip(c, rx, chipY, ch, p.u(CHIP_MAX), gone) + p.u(3);
                    }
                    chipY += p.u(21);
                }
            }
        }
    }

    private void post(float x, float y0, float y1, float w, boolean passed) {
        AffineTransform saved = p.g.getTransform();
        p.g.translate(x, 0);
        p.g.rotate(Math.PI / 2);
        rail(p, y0, y1, 0, w, passed);
        p.g.setTransform(saved);
    }

    private void cornerGuide(float y) {
        int left = Math.max(0, target - focus);
        StripStop s = stops.get(target);
        boolean change = nav.transferAlight() && !nav.nextTransferRouteName().isEmpty();
        float x = p.u(15);
        float room = f.pxW() - p.u(30);
        String verbZh = change ? "换乘" : "下车";
        String verbEn = change ? "change at " : "get off at ";
        Pair t = left == 0
                ? new Pair("请在" + s.nameZh() + verbZh, (change ? "Change at " : "Get off at ") + s.nameEn())
                : new Pair("再坐 " + left + " 站 · 在" + s.nameZh() + verbZh, left + (left == 1 ? " more stop, " : " more stops, ") + verbEn + s.nameEn());
        guideStack(t, x, y + p.u(24), room);
        float cy = y + p.u(66);
        float ph = p.u(26);
        if (change) {
            String[] line = MtrStripMapModel.splitMtrBilingual(nav.nextTransferRouteName());
            String[] term = MtrStripMapModel.splitMtrBilingual(nav.nextTransferTerminus());
            float cx = x + p.badge(LineCode.forms(line[0], line[1], zhFirst), x, cy - ph / 2, ph, p.u(92), nav.nextTransferColorRgb() & 0xFFFFFF) + p.u(8);
            if (!nav.nextTransferPlatformName().isEmpty()) {
                cx += p.platform(nav.nextTransferPlatformName(), cx, cy, ph, nav.nextTransferColorRgb() & 0xFFFFFF, -1) + p.u(10);
            }
            guideStack(HudCopy.to(term[0], term[1]), cx, cy, x + room - cx);
        } else if (!nav.alightExitCode().isEmpty()) {
            exitBadge(nav.alightExitCode(), x, cy, ph);
        }
    }

    private void cornerCable(float y) {
        profile(p.u(8), f.pxW() - p.u(8), y + p.u(12), y + p.u(56), y + p.u(104), false);
    }

    private void cornerFlight(float y) {
        float side = f.pxW() - p.u(28);
        StripStop a = first();
        StripStop b = last();
        String ca = MtrStripMapModel.deriveAirportCode(a.nameZh(), a.nameEn(), ride.routeNameZh(), true);
        String cb = MtrStripMapModel.deriveAirportCode(b.nameZh(), b.nameEn(), ride.routeNameZh(), false);
        HudType.Line la = p.line(ca, 30);
        HudType.Line lb = p.line(cb, 30);
        float base = y + p.u(62);
        p.text(la, p.u(14), base, HudInk.INK);
        p.textEnd(lb, f.pxW() - p.u(14), base, HudInk.INK);
        arc(p.u(14) + la.width + p.u(24), f.pxW() - p.u(14) - lb.width - p.u(24), y + p.u(16), base - p.u(9));
        float half = side / 2 - p.u(6);
        HudType.Line az = p.fit(a.nameZh(), zhFirst ? 16 : 15, 13, half);
        HudType.Line ae = p.fit(a.nameEn(), 13, 13, half);
        HudType.Line bz = p.fit(b.nameZh(), zhFirst ? 16 : 15, 13, half);
        HudType.Line be = p.fit(b.nameEn(), 13, 13, half);
        p.text(az, p.u(14), base + p.u(22), HudInk.INK);
        p.text(ae, p.u(14), base + p.u(38), HudInk.INK_SOFT);
        p.textEnd(bz, f.pxW() - p.u(14), base + p.u(22), HudInk.INK);
        p.textEnd(be, f.pxW() - p.u(14), base + p.u(38), HudInk.INK_SOFT);

        float ty = base + p.u(52);
        p.fill(Pen.rr(p.u(BEZEL), ty - p.u(3), f.pxW() - 2 * p.u(BEZEL), Math.max(1, p.u(1)), 0), HudInk.rgba(HudInk.INK, 0.16f));
        Pair[] caps = {HudCopy.HEIGHT, HudCopy.SPEED, HudCopy.TO_GO, HudCopy.TIME};
        String[] vals = {Math.round(ride.headY()) + " m", Math.round(ride.speedKmh()) + " km/h",
                HudCopy.distance(ride.distToNextStopM()), HudCopy.time(ride.etaToNextStopSec())};
        float cell = (f.pxW() - p.u(20)) / 4;
        for (int i = 0; i < 4; i++) {
            float cx = p.u(10) + cell * (i + 0.5f);
            HudType.Line cap = p.fit(caps[i].zh() + " " + caps[i].en(), 13, 13, cell - p.u(4));
            HudType.Line val = p.fit(vals[i].isEmpty() ? "–" : vals[i], 17, 13, cell - p.u(4));
            p.textMid(cap, cx, ty + p.u(15), HudInk.INK_SOFT);
            p.textMid(val, cx, ty + p.u(35), HudInk.INK);
        }
    }

    // ---- shared ----

    private int top() {
        return switch (mode) {
            case HSR -> 0xFCFBF9;
            case BUS -> 0xFAFCF9;
            case CABLE_CAR -> 0xF6FBFF;
            case AIRPLANE -> 0xF7FCFD;
            case BOAT -> 0xF6FAFE;
            default -> HudInk.LCD_TOP;
        };
    }

    private int bottom() {
        return switch (mode) {
            case HSR -> 0xECE9E3;
            case BUS -> 0xE8EEE4;
            case CABLE_CAR -> 0xDCEBF6;
            case AIRPLANE -> 0xDDEDF0;
            case BOAT -> 0xDCE7F3;
            default -> HudInk.LCD_BOTTOM;
        };
    }

    private StripStop first() {
        return stops.get(0);
    }

    private StripStop last() {
        return stops.get(stops.size() - 1);
    }
}
