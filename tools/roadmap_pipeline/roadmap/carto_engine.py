#!/usr/bin/env python3
"""
Cartographic layout, collision-free label placement, and high-resolution map
rendering engine for FrankRail Phase 1 Road Network & Natural Naming.

Coordinate convention (Minecraft Overworld):
  X increases East  (right on map)
  Z increases South (down on map, so matplotlib Y-axis is inverted -> North = -Z is UP)
  1 block = 1 meter.
"""

from __future__ import annotations

import math
import os
from dataclasses import dataclass, field
from typing import Any, Dict, List, Optional, Sequence, Tuple

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
import matplotlib.patches as mpatches
from matplotlib.collections import LineCollection
from matplotlib.lines import Line2D
from matplotlib.font_manager import FontProperties
import numpy as np


# ---------------------------------------------------------------------------
# Font setup (Windows CJK support)
# ---------------------------------------------------------------------------
FONT_CANDIDATES = [
    r"C:\Windows\Fonts\msyh.ttc",       # Microsoft YaHei Regular
    r"C:\Windows\Fonts\NotoSansSC-VF.ttf",
    r"C:\Windows\Fonts\Deng.ttf",       # DengXian
    r"C:\Windows\Fonts\simhei.ttf",     # SimHei
]
FONT_BOLD_CANDIDATES = [
    r"C:\Windows\Fonts\msyhbd.ttc",     # Microsoft YaHei Bold
    r"C:\Windows\Fonts\Dengb.ttf",
    r"C:\Windows\Fonts\msyh.ttc",
    r"C:\Windows\Fonts\simhei.ttf",
]


def _pick_font(paths: Sequence[str]) -> Optional[str]:
    for p in paths:
        if os.path.exists(p):
            return p
    return None


FONT_REG_PATH = _pick_font(FONT_CANDIDATES)
FONT_BOLD_PATH = _pick_font(FONT_BOLD_CANDIDATES) or FONT_REG_PATH


def make_fp(size: float, bold: bool = False) -> FontProperties:
    path = FONT_BOLD_PATH if bold else FONT_REG_PATH
    if path:
        return FontProperties(fname=path, size=size)
    return FontProperties(family=["Microsoft YaHei", "SimHei", "DejaVu Sans"], size=size, weight="bold" if bold else "normal")


def configure_matplotlib() -> None:
    plt.rcParams["font.sans-serif"] = ["Microsoft YaHei", "Noto Sans SC", "DengXian", "SimHei", "DejaVu Sans"]
    plt.rcParams["axes.unicode_minus"] = False
    plt.rcParams["svg.fonttype"] = "none"  # Keep crisp selectable text in SVG


# ---------------------------------------------------------------------------
# Visual styling palette (clean warm-ivory atlas style)
# ---------------------------------------------------------------------------
ATLAS_BG = "#F5F4EE"
WATER_TINT = "#DCEBF5"
GRID_COLOR = "#D8D6CC"
INK_DARK = "#111827"
INK_MUTED = "#4B5563"

# Road archetype styling: (casing_color, core_color, width_mult, linestyle, z_order, cn_label)
ROAD_STYLES: Dict[str, Tuple[str, str, float, str, float, str]] = {
    "highway":       ("#9A3412", "#F59E0B", 2.4, "-",  4.5, "高速 / 快速路 (Highway)"),
    "expressway":    ("#9A3412", "#F59E0B", 2.4, "-",  4.5, "高速 / 快速路 (Expressway)"),
    "arterial":      ("#92400E", "#FDE047", 1.9, "-",  4.2, "主干大道 (Arterial)"),
    "boulevard":     ("#92400E", "#FDE047", 1.9, "-",  4.2, "主干大道 (Boulevard)"),
    "bridge":        ("#0E7490", "#FEF3C7", 2.1, "-",  4.6, "跨海/跨河桥梁 (Bridge)"),
    "viaduct":       ("#0E7490", "#FEF3C7", 2.0, "-",  4.6, "高架路 (Viaduct)"),
    "tunnel":        ("#334155", "#94A3B8", 1.8, "--", 3.9, "地下/海底隧道 (Tunnel)"),
    "ramp":          ("#B45309", "#FDE68A", 1.3, "-",  4.1, "匝道 / 坡道 (Ramp/Slope)"),
    "street":        ("#64748B", "#FFFFFF", 1.4, "-",  4.0, "城市街道 (Urban Street)"),
    "local":         ("#64748B", "#FFFFFF", 1.2, "-",  3.8, "支路 / 街巷 (Local Street)"),
    "busway":        ("#166534", "#4ADE80", 1.6, "-",  4.3, "公交专用道 (Busway)"),
    "froglight":     ("#B45309", "#FCD34D", 1.2, ":",  3.7, "松铁步 / 蛙明灯步道 (Froglight)"),
    "pedestrian":    ("#047857", "#A7F3D0", 1.0, ":",  3.6, "步行道 / 广场 (Pedestrian)"),
    "canal":         ("#0369A1", "#7DD3FC", 1.5, "-.", 3.5, "水上航道 (Boat Canal)"),
}


def get_road_style(archetype: str) -> Tuple[str, str, float, str, float, str]:
    key = (archetype or "street").lower().strip()
    if key in ROAD_STYLES:
        return ROAD_STYLES[key]
    for k, v in ROAD_STYLES.items():
        if k in key:
            return v
    return ROAD_STYLES["street"]


# Transit mode styling
TRANSIT_STYLES: Dict[str, Dict[str, Any]] = {
    "metro":    {"color": "#2563EB", "lw": 1.4, "ls": "-",  "alpha": 0.55, "z": 2.4, "label": "地铁 / 轻轨 (Metro / Tram)"},
    "hsr":      {"color": "#9F1239", "lw": 2.0, "ls": "-",  "alpha": 0.65, "z": 2.6, "label": "高速铁路 (HSR)"},
    "airplane": {"color": "#0284C7", "lw": 1.3, "ls": "--", "alpha": 0.55, "z": 2.2, "label": "航空航线 (Airplane)"},
    "boat":     {"color": "#0D9488", "lw": 1.2, "ls": ":",  "alpha": 0.55, "z": 2.1, "label": "水运 / 渡轮 (Boat)"},
    "cablecar": {"color": "#7C3AED", "lw": 1.2, "ls": "-.", "alpha": 0.60, "z": 2.3, "label": "缆车 (Cable Car)"},
    "bus":      {"color": "#16A34A", "lw": 1.3, "ls": "-",  "alpha": 0.60, "z": 2.5, "label": "公交线路 (Bus)"},
}


# ---------------------------------------------------------------------------
# Collision-free label placement (in normalized display/figure pixel coords)
# ---------------------------------------------------------------------------
@dataclass
class LabelSpec:
    text: str
    anchor_x: float
    anchor_z: float
    kind: str                 # "road_existing", "road_proposed", "station", "exit", "region"
    priority: float           # higher = placed first
    fontsize: float = 8.0
    subtext: str = ""
    candidates: List[Tuple[float, float]] = field(default_factory=list)  # extra (x, z) along polyline
    max_leader_px: float = 95.0
    custom_color: Optional[str] = None
    always_place: bool = False


@dataclass
class PlacedLabel:
    spec: LabelSpec
    text_x: float             # data X of label center
    text_z: float             # data Z of label center
    anchor_x: float           # exact point connected by leader
    anchor_z: float
    bbox_px: Tuple[float, float, float, float]  # (x0, y0, x1, y1) in display pixels
    needs_leader: bool


def estimate_text_size_px(text: str, fontsize: float, dpi: float, pad_x: float = 10.0, pad_y: float = 6.0) -> Tuple[float, float]:
    """Conservative pixel width/height estimate for CJK + Latin text inside a pill."""
    lines = text.split("\n")
    px_per_pt = dpi / 72.0
    max_w = 0.0
    for ln in lines:
        w_units = 0.0
        for ch in ln:
            code = ord(ch)
            if code > 0x2E80:   # CJK / full-width
                w_units += 1.08
            elif ch in "MW@#%&":
                w_units += 0.85
            elif ch in "ilI1.,|:; '":
                w_units += 0.38
            else:
                w_units += 0.64
        max_w = max(max_w, w_units * fontsize * px_per_pt)
    h = (len(lines) * 1.28 * fontsize * px_per_pt) + pad_y
    w = max_w + pad_x
    return w, h


def boxes_overlap(a: Tuple[float, float, float, float], b: Tuple[float, float, float, float], margin: float = 3.0) -> bool:
    return not (
        a[2] + margin <= b[0]
        or b[2] + margin <= a[0]
        or a[3] + margin <= b[1]
        or b[3] + margin <= a[1]
    )


def place_labels_collision_free(
    ax: plt.Axes,
    specs: List[LabelSpec],
    dpi: float,
    margin_px: float = 4.0,
    keep_out_boxes_px: Optional[List[Tuple[float, float, float, float]]] = None,
) -> Tuple[List[PlacedLabel], List[LabelSpec]]:
    """
    Greedy + multi-anchor radial spiral placement in exact display pixels.
    Guarantees 0 overlap between all returned PlacedLabels and keep_out_boxes_px.
    """
    fig = ax.figure
    fig.canvas.draw()
    trans = ax.transData
    inv_trans = trans.inverted()

    ax_bbox = ax.get_window_extent()
    ax_x0, ax_y0, ax_x1, ax_y1 = ax_bbox.x0 + 6, ax_bbox.y0 + 6, ax_bbox.x1 - 6, ax_bbox.y1 - 6

    occupied: List[Tuple[float, float, float, float]] = list(keep_out_boxes_px or [])
    placed: List[PlacedLabel] = []
    skipped: List[LabelSpec] = []

    # Sort descending by priority
    ordered = sorted(specs, key=lambda s: (-s.priority, s.kind, s.text))

    # Spiral offset template (dx_px, dy_px)
    angles_8 = [0, 45, 90, 135, 180, 225, 270, 315]
    angles_16 = [k * 22.5 for k in range(16)]

    for sp in ordered:
        w, h = estimate_text_size_px(sp.text, sp.fontsize, dpi, pad_x=11.0, pad_y=6.0)
        anchors = [(sp.anchor_x, sp.anchor_z)] + list(sp.candidates)

        # Build candidate (px_x, px_y, anchor_data_x, anchor_data_z, dist_px)
        found = None

        # First pass: try right on each polyline anchor point (0 leader!)
        for ax_d, az_d in anchors:
            px, py = trans.transform((ax_d, az_d))
            box = (px - w / 2, py - h / 2, px + w / 2, py + h / 2)
            if box[0] < ax_x0 or box[2] > ax_x1 or box[1] < ax_y0 or box[3] > ax_y1:
                continue
            if not any(boxes_overlap(box, ob, margin_px) for ob in occupied):
                found = (px, py, ax_d, az_d, box, False)
                break

        # Second pass: radial rings around anchors (starting closest first)
        if found is None:
            radii = [18, 28, 40, 54, 70, 88, 108, 130]
            if sp.always_place:
                radii += [155, 185, 220]
            for r in radii:
                if r > sp.max_leader_px and not sp.always_place:
                    break
                angs = angles_8 if r <= 30 else angles_16
                for ax_d, az_d in anchors[:4]:
                    apx, apy = trans.transform((ax_d, az_d))
                    for deg in angs:
                        rad = math.radians(deg)
                        # Elliptical ring scaled slightly with pill aspect so wide labels clear quickly
                        rx = r + (w * 0.25 if abs(math.cos(rad)) > 0.5 else 0.0)
                        ry = r + (h * 0.25 if abs(math.sin(rad)) > 0.5 else 0.0)
                        px = apx + rx * math.cos(rad)
                        py = apy + ry * math.sin(rad)
                        box = (px - w / 2, py - h / 2, px + w / 2, py + h / 2)
                        if box[0] < ax_x0 or box[2] > ax_x1 or box[1] < ax_y0 or box[3] > ax_y1:
                            continue
                        if not any(boxes_overlap(box, ob, margin_px) for ob in occupied):
                            found = (px, py, ax_d, az_d, box, True)
                            break
                    if found is not None:
                        break
                if found is not None:
                    break

        if found is not None:
            px, py, ax_d, az_d, box, needs_leader = found
            tx, tz = inv_trans.transform((px, py))
            occupied.append(box)
            placed.append(PlacedLabel(
                spec=sp,
                text_x=float(tx),
                text_z=float(tz),
                anchor_x=float(ax_d),
                anchor_z=float(az_d),
                bbox_px=box,
                needs_leader=needs_leader,
            ))
        else:
            skipped.append(sp)

    return placed, skipped


def verify_zero_overlaps(placed: List[PlacedLabel], margin_px: float = 0.0) -> int:
    """Verify mathematically that zero rendered label boxes overlap."""
    n = len(placed)
    overlaps = 0
    for i in range(n):
        for j in range(i + 1, n):
            if boxes_overlap(placed[i].bbox_px, placed[j].bbox_px, margin=margin_px):
                overlaps += 1
    return overlaps


def draw_placed_labels(ax: plt.Axes, placed: List[PlacedLabel]) -> None:
    """Render placed labels with clean leader lines and unmistakable styling."""
    for pl in placed:
        sp = pl.spec
        if pl.needs_leader:
            lcolor = {
                "road_existing": "#1E3A8A",
                "road_proposed": "#0F766E",
                "station":       "#111827",
                "exit":          "#B45309",
                "region":        "#475569",
            }.get(sp.kind, "#475569")
            ax.plot(
                [pl.anchor_x, pl.text_x],
                [pl.anchor_z, pl.text_z],
                color=lcolor,
                linewidth=0.85,
                alpha=0.75,
                zorder=8.5,
                solid_capstyle="round",
            )
            ax.scatter(
                [pl.anchor_x], [pl.anchor_z],
                s=14 if sp.kind != "exit" else 18,
                color=lcolor,
                edgecolors="#FFFFFF",
                linewidths=0.6,
                zorder=8.6,
            )

        if sp.kind == "road_existing":
            # Solid deep-navy pill with crisp white bold text = [现有路名]
            fp = make_fp(sp.fontsize, bold=True)
            ax.text(
                pl.text_x, pl.text_z, sp.text,
                fontproperties=fp,
                color="#FFFFFF",
                ha="center", va="center",
                zorder=9.4,
                bbox=dict(
                    boxstyle="round,pad=0.26,rounding_size=0.22",
                    facecolor="#1E3A8A",
                    edgecolor="#0F172A",
                    linewidth=1.0,
                    alpha=0.96,
                ),
            )
        elif sp.kind == "road_proposed":
            # Warm cream/mint pill with dashed teal border = [拟命名]
            fp = make_fp(sp.fontsize, bold=False)
            ax.text(
                pl.text_x, pl.text_z, sp.text,
                fontproperties=fp,
                color="#115E59",
                ha="center", va="center",
                zorder=9.2,
                bbox=dict(
                    boxstyle="round,pad=0.24,rounding_size=0.22",
                    facecolor="#F0FDFA",
                    edgecolor="#0D9488",
                    linewidth=1.1,
                    linestyle="--",
                    alpha=0.95,
                ),
            )
        elif sp.kind == "exit":
            # Classic bright transit-exit yellow square badge
            fp = make_fp(sp.fontsize, bold=True)
            ax.text(
                pl.text_x, pl.text_z, sp.text,
                fontproperties=fp,
                color="#111827",
                ha="center", va="center",
                zorder=9.6,
                bbox=dict(
                    boxstyle="square,pad=0.20",
                    facecolor="#FACC15",
                    edgecolor="#854D0E",
                    linewidth=0.95,
                    alpha=0.98,
                ),
            )
        elif sp.kind == "station":
            fp = make_fp(sp.fontsize, bold=True)
            edge = sp.custom_color or "#DC2626"
            ax.text(
                pl.text_x, pl.text_z, sp.text,
                fontproperties=fp,
                color="#111827",
                ha="center", va="center",
                zorder=9.5,
                bbox=dict(
                    boxstyle="round,pad=0.26,rounding_size=0.18",
                    facecolor="#FFFFFF",
                    edgecolor=edge,
                    linewidth=1.4,
                    alpha=0.97,
                ),
            )
        elif sp.kind == "region":
            fp = make_fp(sp.fontsize, bold=True)
            ax.text(
                pl.text_x, pl.text_z, sp.text,
                fontproperties=fp,
                color="#334155",
                ha="center", va="center",
                zorder=9.8,
                bbox=dict(
                    boxstyle="round,pad=0.35,rounding_size=0.25",
                    facecolor="#FFFFFF",
                    edgecolor="#94A3B8",
                    linewidth=1.2,
                    alpha=0.92,
                ),
            )


# ---------------------------------------------------------------------------
# Map chrome: North arrow, scale bar, grid, legend
# ---------------------------------------------------------------------------
def add_north_arrow(ax: plt.Axes, loc: Tuple[float, float] = (0.955, 0.92)) -> None:
    """Draw a crisp cartographic North (-Z) arrow in axes fraction coordinates."""
    x, y = loc
    ax.annotate(
        "",
        xy=(x, y + 0.055), xytext=(x, y - 0.015),
        xycoords="axes fraction", textcoords="axes fraction",
        arrowprops=dict(arrowstyle="-|>,head_width=0.45,head_length=0.7", color=INK_DARK, lw=2.0),
        zorder=11,
    )
    ax.text(
        x, y + 0.068, "N (-Z)",
        transform=ax.transAxes,
        fontproperties=make_fp(9.0, bold=True),
        color=INK_DARK, ha="center", va="bottom",
        zorder=11,
        bbox=dict(boxstyle="round,pad=0.16", facecolor="#FFFFFF", edgecolor="none", alpha=0.8),
    )


def add_scale_bar(ax: plt.Axes, loc: Tuple[float, float] = (0.025, 0.04)) -> None:
    """Draw an automatic rounded scale bar in blocks (meters)."""
    x0, x1 = ax.get_xlim()
    span = abs(x1 - x0)
    target = span * 0.16
    nice_vals = [20, 50, 100, 200, 250, 500, 1000, 2000, 2500, 5000]
    bar_m = min(nice_vals, key=lambda v: abs(v - target))
    frac_w = bar_m / max(span, 1e-6)

    bx, by = loc
    # Background card
    card = mpatches.FancyBboxPatch(
        (bx - 0.008, by - 0.014), frac_w + 0.020, 0.046,
        transform=ax.transAxes,
        boxstyle="round,pad=0.004,rounding_size=0.006",
        facecolor="#FFFFFF", edgecolor="#CBD5E1", linewidth=0.9, alpha=0.92,
        zorder=10.5,
    )
    ax.add_patch(card)

    # Two alternating black/white segments
    half = frac_w / 2.0
    ax.add_patch(mpatches.Rectangle((bx, by), half, 0.010, transform=ax.transAxes, facecolor=INK_DARK, edgecolor=INK_DARK, lw=0.7, zorder=11))
    ax.add_patch(mpatches.Rectangle((bx + half, by), half, 0.010, transform=ax.transAxes, facecolor="#FFFFFF", edgecolor=INK_DARK, lw=0.7, zorder=11))

    label_str = f"{bar_m} m ({bar_m} 格)" if bar_m < 1000 else f"{bar_m/1000:.1f} km ({bar_m} 格)"
    ax.text(
        bx + frac_w / 2.0, by + 0.015, label_str,
        transform=ax.transAxes,
        fontproperties=make_fp(8.2, bold=True),
        color=INK_DARK, ha="center", va="bottom", zorder=11,
    )


def style_map_axes(ax: plt.Axes, xmin: float, xmax: float, zmin: float, zmax: float, title: str, subtitle: str) -> None:
    ax.set_facecolor(ATLAS_BG)
    ax.set_xlim(xmin, xmax)
    ax.set_ylim(zmax, zmin)  # INVERTED Z so North (-Z) is UP!
    ax.set_aspect("equal", adjustable="box")

    ax.grid(True, which="major", color=GRID_COLOR, linestyle="-", linewidth=0.65, alpha=0.85, zorder=0.5)
    ax.set_axisbelow(True)

    fp_tick = make_fp(8.0)
    for lbl in ax.get_xticklabels() + ax.get_yticklabels():
        lbl.set_fontproperties(fp_tick)
        lbl.set_color(INK_MUTED)

    ax.set_xlabel("X 坐标（东向 +X · 1 格 = 1 米）", fontproperties=make_fp(9.0, bold=True), color=INK_DARK, labelpad=6)
    ax.set_ylabel("Z 坐标（北向 -Z ↑ / 南向 +Z ↓）", fontproperties=make_fp(9.0, bold=True), color=INK_DARK, labelpad=6)

    # Use exact point offsets above axes top so title & subtitle NEVER overlap on any aspect ratio
    ax.annotate(
        title,
        xy=(0.0, 1.0), xycoords="axes fraction",
        xytext=(0, 26), textcoords="offset points",
        fontproperties=make_fp(15.0, bold=True),
        color=INK_DARK, ha="left", va="bottom",
    )
    ax.annotate(
        subtitle,
        xy=(0.0, 1.0), xycoords="axes fraction",
        xytext=(0, 7), textcoords="offset points",
        fontproperties=make_fp(9.0, bold=False),
        color=INK_MUTED, ha="left", va="bottom",
    )

    for spine in ax.spines.values():
        spine.set_edgecolor("#94A3B8")
        spine.set_linewidth(1.1)


def draw_roads_layer(
    ax: plt.Axes,
    polylines: List[Dict[str, Any]],
    base_lw: float = 1.6,
) -> None:
    """Draw roads with double-pass casing + core for publication-grade road atlas clarity."""
    # Group by archetype for fast LineCollection rendering
    by_arch: Dict[str, List[List[Tuple[float, float]]]] = {}
    for seg in polylines:
        pts = seg.get("points") or []
        if len(pts) < 2:
            continue
        arch = seg.get("archetype", "street")
        by_arch.setdefault(arch, []).append([(float(p[0]), float(p[1])) for p in pts])

    for arch, lines in by_arch.items():
        casing, core, mult, ls, z, _ = get_road_style(arch)
        lw_core = max(0.7, base_lw * mult)
        lw_case = lw_core + max(1.1, base_lw * 0.75)

        # Casing pass
        lc_case = LineCollection(
            lines,
            colors=casing,
            linewidths=lw_case,
            linestyles=ls,
            capstyle="round",
            joinstyle="round",
            zorder=z,
            alpha=0.92,
        )
        ax.add_collection(lc_case)

        # Core pass
        lc_core = LineCollection(
            lines,
            colors=core,
            linewidths=lw_core,
            linestyles="-" if ls == "-" else ls,
            capstyle="round",
            joinstyle="round",
            zorder=z + 0.08,
            alpha=0.98,
        )
        ax.add_collection(lc_core)


def build_legend_handles(include_modes: Sequence[str], include_arches: Sequence[str], show_exits: bool = True) -> List[Any]:
    handles: List[Any] = []
    seen_labels = set()
    for arch in include_arches:
        casing, core, mult, ls, _, lbl = get_road_style(arch)
        if lbl in seen_labels:
            continue
        seen_labels.add(lbl)
        handles.append(Line2D([0], [0], color=casing, lw=max(2.2, mult * 1.6), ls=ls, label=lbl))

    for mode in include_modes:
        st = TRANSIT_STYLES.get(mode)
        if not st or st["label"] in seen_labels:
            continue
        seen_labels.add(st["label"])
        handles.append(Line2D([0], [0], color=st["color"], lw=st["lw"] * 1.2, ls=st["ls"], alpha=0.85, label=st["label"]))

    # Label type legend entries
    handles.append(mpatches.Patch(facecolor="#1E3A8A", edgecolor="#0F172A", lw=1.0, label="深蓝实心牌：[现有路名] 实景路牌/站名依据"))
    handles.append(mpatches.Patch(facecolor="#F0FDFA", edgecolor="#0D9488", lw=1.1, ls="--", label="青绿虚线牌：[拟·拟命名] 待确认自然命名"))
    handles.append(Line2D([0], [0], marker="o", color="w", markerfacecolor="#FFFFFF", markeredgecolor="#DC2626", markeredgewidth=1.6, markersize=7, label="轨道/机场站点 (Station)"))
    if show_exits:
        handles.append(mpatches.Patch(facecolor="#FACC15", edgecolor="#854D0E", lw=1.0, label="黄底方标：站口出入口 (A1/B1/MAIN)"))
    return handles


def sample_polyline_candidates(points: Sequence[Tuple[float, float]], max_pts: int = 5) -> List[Tuple[float, float]]:
    """Return midpoint + well-spaced interior points along a polyline as label anchor candidates."""
    if not points:
        return []
    if len(points) == 1:
        return [(float(points[0][0]), float(points[0][1]))]
    # Compute cumulative arc length
    cum = [0.0]
    for i in range(1, len(points)):
        dx = points[i][0] - points[i - 1][0]
        dz = points[i][1] - points[i - 1][1]
        cum.append(cum[-1] + math.hypot(dx, dz))
    total = cum[-1]
    if total < 1e-6:
        return [(float(points[0][0]), float(points[0][1]))]

    # Fractions prioritized from center outward
    fracs = [0.5, 0.35, 0.65, 0.22, 0.78][:max_pts]
    out: List[Tuple[float, float]] = []
    for f in fracs:
        target = total * f
        for i in range(1, len(cum)):
            if cum[i] >= target:
                seg_len = cum[i] - cum[i - 1]
                t = (target - cum[i - 1]) / seg_len if seg_len > 1e-6 else 0.0
                x = points[i - 1][0] + t * (points[i][0] - points[i - 1][0])
                z = points[i - 1][1] + t * (points[i][1] - points[i - 1][1])
                out.append((float(x), float(z)))
                break
    return out
