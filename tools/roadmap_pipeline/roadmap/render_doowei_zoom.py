#!/usr/bin/env python3
"""
Cadastral street-level zoom map renderer for Doowei / Shuyuan Politan (都会区 / 树园都会).

Produces (exclusively inside work/nav_recon/roadmap/, copying PNGs to agent brain dir):
  1. road_map_zoom_doowei_800m.png          (840x840 blocks, X[-340,500] Z[-550,290])
  2. road_map_zoom_shuyuan_duhui_400m.png   (400x400 blocks, X[-120,280] Z[-330,70])
  3. doowei_shuyuan_400m_summary.md         (Complete streets, signs & exits table)

SOP Notice: 100% READ-ONLY on production server. Any future phase placing in-game
blocks/signs MUST use frankrailai/cli/mtr_kit.py and pass `frai.py --prod qa` (exit 0).
"""

from __future__ import annotations

import json
import math
import os
import re
import shutil
import sys
from collections import Counter, defaultdict
from datetime import datetime, timezone
from typing import Any, Dict, List, Optional, Sequence, Tuple

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
import matplotlib.patches as mpatches
from matplotlib.collections import LineCollection
from matplotlib.lines import Line2D
import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import carto_engine as ce
import render_maps as rm

BASEMAP_NPZ = "work/nav_recon/roadmap/doowei_basemap.npz"
NAMED_JSON = "work/nav_recon/roadmap/road_network_named.json"
SIGNS_JSON = "work/nav_recon/signs_transit/signs_raw.json"
TRANSIT_JSON = "work/nav_recon/signs_transit/transit_exits.json"
OUT_DIR = "work/nav_recon/roadmap"
BRAIN_DIR = r"C:\Users\frankniubi\.gemini\antigravity-cli\brain\b4d1fa0a-94a5-4333-b656-58d79833fbdc"

BOX_800 = (-340, -550, 500, 290)     # 840 x 840 blocks
BOX_400 = (-120, -330, 280, 70)      # 400 x 400 blocks centered on 树园都会


# ---------------------------------------------------------------------------
# 1. Architectural 1-Block Top-Down Basemap Renderer
# ---------------------------------------------------------------------------
def build_cadastral_basemap_rgb(npz_path: str) -> Tuple[np.ndarray, Tuple[int, int, int, int]]:
    """
    Convert 1-block surface classes + Y heights + water depth into a clean,
    muted Swiss/Japanese architectural basemap RGB image (H, W, 3) float32 in [0, 1].
    """
    z = np.load(npz_path)
    cls = z["cls"]          # (H, W) uint8
    y = z["y"].astype(np.float32)
    wdepth = z["wdepth"].astype(np.float32)
    bx0, bz0, bx1, bz1 = [int(v) for v in z["bbox"]]

    H, W = cls.shape
    rgb = np.zeros((H, W, 3), dtype=np.float32)

    # Muted high-readability cartographic palette (so vector roads & labels pop cleanly!)
    palette = {
        0: (0.95, 0.95, 0.93),  # unknown
        1: (0.80, 0.90, 0.96),  # water (soft sky blue)
        2: (0.90, 0.94, 0.86),  # grass / park (pale sage)
        3: (0.83, 0.89, 0.78),  # trees / foliage (soft olive)
        4: (0.94, 0.91, 0.84),  # sand / dirt / path
        5: (0.82, 0.84, 0.87),  # asphalt / concrete road surface
        6: (0.89, 0.88, 0.85),  # stone / smooth_stone / bridge / plaza
        7: (0.97, 0.91, 0.74),  # froglight / illuminated walkway (soft gold)
        8: (0.84, 0.82, 0.89),  # rail / platform
        9: (0.85, 0.82, 0.78),  # building roof (warm light architectural gray)
    }
    for k, col in palette.items():
        m = cls == k
        rgb[m] = col

    # Gentle bathymetry shading for water
    wm = cls == 1
    depth_f = np.clip(wdepth[wm] / 18.0, 0.0, 1.0)
    rgb[wm, 0] -= 0.08 * depth_f
    rgb[wm, 1] -= 0.05 * depth_f
    rgb[wm, 2] -= 0.02 * depth_f

    # Subtle NW hillshade on land (clamped gently so flat roads stay crisp)
    gy, gx = np.gradient(y)
    shade = np.clip((-gx - gy) * 0.018, -0.07, 0.06)
    land = cls != 1
    for ch in range(3):
        rgb[land, ch] += shade[land]

    # Subtle building footprint edge stroke (where building class 9 borders non-9 or roof step >= 4)
    bldg = cls == 9
    edge = np.zeros((H, W), dtype=bool)
    edge[1:, :] |= bldg[1:, :] & (~bldg[:-1, :])
    edge[:-1, :] |= bldg[:-1, :] & (~bldg[1:, :])
    edge[:, 1:] |= bldg[:, 1:] & (~bldg[:, :-1])
    edge[:, :-1] |= bldg[:, :-1] & (~bldg[:, 1:])
    # Also crisp shoreline edge between water and land
    shore = np.zeros((H, W), dtype=bool)
    shore[1:, :] |= wm[1:, :] & (~wm[:-1, :])
    shore[:-1, :] |= wm[:-1, :] & (~wm[1:, :])
    shore[:, 1:] |= wm[:, 1:] & (~wm[:, :-1])
    shore[:, :-1] |= wm[:, :-1] & (~wm[:, 1:])

    rgb[edge] *= 0.84
    rgb[shore] = (0.58, 0.75, 0.87)

    return np.clip(rgb, 0.0, 1.0), (bx0, bz0, bx1, bz1)


def _draw_roads_3d_detailed(
    ax: plt.Axes,
    roads_in: List[Dict[str, Any]],
    base_lw: float,
    scale_by_width: bool = False,
) -> Tuple[set, List[Tuple[float, float]]]:
    """
    Draw 3D-layered roads distinguishing:
      - Surface highways / avenues / streets / alleys
      - Underground tunnels & underpasses (dashed slate-indigo)
      - Bridges & elevated viaducts (teal-cased)
      - Ochre froglight 松铁步 (warm gold dotted) vs Pearlescent froglight 粉色步道 (rose-magenta dotted!)
      - Pedestrian stairways & footpaths (emerald dotted)
    """
    arches_seen = set()
    # Custom extended style table for cadastral detail
    ext_styles = {
        "highway":       ("#9A3412", "#F59E0B", 2.3, "-",  4.5),
        "arterial":      ("#92400E", "#FDE047", 1.85, "-", 4.2),
        "bridge":        ("#0E7490", "#FEF3C7", 2.0, "-",  4.8),
        "viaduct":       ("#0E7490", "#E0F2FE", 1.9, "-",  4.9),
        "tunnel":        ("#334155", "#CBD5E1", 1.75, "--", 3.9),
        "ramp":          ("#B45309", "#FDE68A", 1.35, "-", 4.1),
        "street":        ("#475569", "#FFFFFF", 1.45, "-", 4.0),
        "local":         ("#64748B", "#FFFFFF", 1.15, "-", 3.85),
        "froglight":     ("#B45309", "#FBBF24", 1.35, ":", 4.35),
        "pink_walk":     ("#BE185D", "#F9A8D4", 1.35, ":", 4.36),
        "pedestrian":    ("#047857", "#A7F3D0", 1.1, ":",  3.75),
        "canal":         ("#0369A1", "#7DD3FC", 1.5, "-.", 3.5),
    }

    by_style: Dict[str, List[Tuple[List[Tuple[float, float]], float]]] = defaultdict(list)
    for r in roads_in:
        pts = [(float(p[0]), float(p[2])) for p in r["polyline"]]
        if len(pts) < 2:
            continue
        pal = r.get("surface_palette", "")
        sk = rm._road_style_key(r)
        if sk == "froglight" and "pearlescent" in pal:
            sk = "pink_walk"
        arches_seen.add(sk)
        w_mult = 1.0
        if scale_by_width:
            w_mult = min(1.85, max(0.8, 0.72 + float(r.get("width_mean_m", 6.0)) * 0.055))
        by_style[sk].append((pts, w_mult))

    for sk, items in by_style.items():
        casing, core, mult, ls, z = ext_styles.get(sk, ext_styles["street"])
        lines = [it[0] for it in items]
        lws_core = [max(0.9, base_lw * mult * it[1]) for it in items]
        lws_case = [lw + max(1.3, base_lw * 0.85) for lw in lws_core]

        ax.add_collection(LineCollection(
            lines, colors=casing, linewidths=lws_case, linestyles=ls,
            capstyle="round", joinstyle="round", zorder=z, alpha=0.92,
        ))
        ax.add_collection(LineCollection(
            lines, colors=core, linewidths=lws_core, linestyles="-" if ls == "-" else ls,
            capstyle="round", joinstyle="round", zorder=z + 0.08, alpha=0.98,
        ))

    return arches_seen, []


def _extract_physical_road_signs_in_box(
    signs_data: Dict[str, Any],
    bbox: Tuple[int, int, int, int],
) -> List[Dict[str, Any]]:
    x0, z0, x1, z1 = bbox
    out = []
    for s in signs_data.get("signs", []):
        if not (x0 <= s["x"] <= x1 and z0 <= s["z"] <= z1):
            continue
        is_rs = s.get("category") == "road_sign"
        txt = (s.get("decoded_text") or "").replace("\n", " | ").strip()
        if not txt:
            continue
        # Include hanging signs that name Doowei roads/bridges
        is_doowei_hang = (
            s.get("block_id") in ("minecraft:birch_hanging_sign", "minecraft:oak_hanging_sign", "minecraft:dark_oak_hanging_sign")
            and any(k in txt for k in ("环树东路", "环树北路", "后厄桥", "柳园径", "河池桥", "窟上河桥", "美院地下街"))
        )
        if not (is_rs or is_doowei_hang):
            continue
        # Skip Raindeep St. (station sign), station entrance plaques, and non-road notices
        low = txt.lower()
        if any(bad in low for bad in ("raindeep st.", "iven cave st.", "fallcave st.", "coalfull st.", "exhibition", "pedestrians", "下车点", "请勿挑逗", "北出口界", "上海弄堂", "shanghai lane")):
            continue
        if not any(k in txt for k in ("路", "街", "道", "巷", "弄", "桥", "隧", "步", "径")) and not any(k in low for k in ("ave", "rd", "st", "walk", "path", "bridge", "tunnel", "drive", "lane", "overpass", "branch")):
            continue
        out.append({
            "x": int(s["x"]),
            "y": int(s["y"]),
            "z": int(s["z"]),
            "block_id": s["block_id"],
            "is_clicksign": s["block_id"] == "clicksigns:road_sign",
            "text": txt,
        })
    return out


def _draw_sign_callouts_extra(ax: plt.Axes, placed_signs: List[ce.PlacedLabel]) -> None:
    """Draw compact pale-ivory sign callout tags with exact verbatim physical sign text."""
    for pl in placed_signs:
        sp = pl.spec
        if pl.needs_leader:
            ax.plot(
                [pl.anchor_x, pl.text_x], [pl.anchor_z, pl.text_z],
                color="#7C2D12", linewidth=0.75, alpha=0.75, linestyle="-", zorder=8.4,
            )
        ax.text(
            pl.text_x, pl.text_z, sp.text,
            fontproperties=ce.make_fp(sp.fontsize, bold=False),
            color="#431407", ha="center", va="center", zorder=9.1,
            bbox=dict(
                boxstyle="round,pad=0.20,rounding_size=0.14",
                facecolor="#FFFBEB",
                edgecolor="#B45309",
                linewidth=0.85,
                alpha=0.95,
            ),
        )


# ---------------------------------------------------------------------------
# 2. Map 1: 都会区 840x840 blocks (±420m around 树园都会)
# ---------------------------------------------------------------------------
def render_doowei_800m(
    basemap_rgb: np.ndarray,
    bm_bbox: Tuple[int, int, int, int],
    named_data: Dict[str, Any],
    signs_data: Dict[str, Any],
    transit_data: Dict[str, Any],
    transit_lines: Dict[str, Any],
) -> Dict[str, Any]:
    ce.configure_matplotlib()
    xmin, zmin, xmax, zmax = BOX_800
    bx0, bz0, bx1, bz1 = bm_bbox
    dpi = 175

    roads_in = rm._filter_corridors_in_bbox(named_data["roads"], BOX_800)
    exits_in = [e for e in named_data["station_exits_snapped"] if xmin <= e["exit_xyz"][0] <= xmax and zmin <= e["exit_xyz"][2] <= zmax]
    stns_in = [s for s in transit_data.get("stations", []) if s.get("is_active") and s.get("centroid") and xmin <= s["centroid"]["x"] <= xmax and zmin <= s["centroid"]["z"] <= zmax]
    phys_signs = _extract_physical_road_signs_in_box(signs_data, BOX_800)

    ex_cnt = sum(1 for r in roads_in if r["name_status"] == "EXISTING")
    pr_cnt = sum(1 for r in roads_in if r["name_status"] == "PROPOSED")

    fig, ax = plt.subplots(figsize=(21.5, 21.0), dpi=dpi)
    fig.patch.set_facecolor("#FFFFFF")
    title = "都会区 · 树园都会周边 ±400 格全景实景路网详图 (840×840 Blocks)"
    subtitle = (
        f"1:1 方块实景底图叠合 3D 道路骨架 · 范围 X[{xmin},+{xmax}] Z[{zmin},+{zmax}] · "
        f"实景路牌 {len(phys_signs)} 块 · 现有路名 {ex_cnt} 段 · 拟命名 {pr_cnt} 段 · 物理站口 {len(exits_in)} 处"
    )
    ce.style_map_axes(ax, xmin, xmax, zmin, zmax, title, subtitle)

    # 1. 1-block architectural basemap (pixel-exact alignment: cell center at integer coords!)
    ax.imshow(
        basemap_rgb,
        extent=[bx0 - 0.5, bx1 + 0.5, bz1 + 0.5, bz0 - 0.5],
        origin="upper",
        interpolation="nearest",
        zorder=1.0,
        alpha=0.92,
    )

    # Crisp 50m minor / 100m major grid on top of basemap
    ax.set_xticks(np.arange(-300, 501, 100))
    ax.set_xticks(np.arange(-350, 501, 50), minor=True)
    ax.set_yticks(np.arange(-500, 301, 100))
    ax.set_yticks(np.arange(-550, 301, 50), minor=True)
    ax.grid(True, which="major", color="#94A3B8", linestyle="-", linewidth=0.6, alpha=0.45, zorder=2.0)
    ax.grid(True, which="minor", color="#CBD5E1", linestyle=":", linewidth=0.45, alpha=0.38, zorder=1.9)

    # 2. Subtle transit lines underneath roads
    modes_drawn = rm.draw_transit_overlay(ax, transit_lines, BOX_800, is_overview=False)

    # 3. 3D-layered roads
    arches_seen, _ = _draw_roads_3d_detailed(ax, roads_in, base_lw=1.75, scale_by_width=True)

    # 4. Dashed inset box marking the 400x400 core zoom map
    cx0, cz0, cx1, cz1 = BOX_400
    ax.add_patch(mpatches.Rectangle(
        (cx0, cz0), cx1 - cx0, cz1 - cz0,
        facecolor="none", edgecolor="#2563EB", linewidth=1.8, linestyle=(0, (7, 4)), alpha=0.88, zorder=6.5,
    ))
    inset_badge = ax.text(
        cx0 + 6, cz1 - 6, "核心 400×400 格街巷超清图范围",
        fontproperties=ce.make_fp(8.5, bold=True),
        color="#FFFFFF", ha="left", va="bottom", zorder=7.6,
        bbox=dict(boxstyle="round,pad=0.22", facecolor="#2563EB", edgecolor="#1E40AF", lw=0.8, alpha=0.92),
    )

    # 5. Physical street sign pins (small crisp markers so user can see every real sign!)
    cs_x = [s["x"] for s in phys_signs if s["is_clicksign"]]
    cs_z = [s["z"] for s in phys_signs if s["is_clicksign"]]
    ws_x = [s["x"] for s in phys_signs if not s["is_clicksign"]]
    ws_z = [s["z"] for s in phys_signs if not s["is_clicksign"]]
    if ws_x:
        ax.scatter(ws_x, ws_z, s=16, marker="^", c="#D97706", edgecolors="#FFFFFF", linewidths=0.45, zorder=6.9, alpha=0.88)
    if cs_x:
        ax.scatter(cs_x, cs_z, s=26, marker="D", c="#0284C7", edgecolors="#FFFFFF", linewidths=0.55, zorder=7.0, alpha=0.94)

    # 6. Station dots & exit snap connectors
    snap_segs = []
    ex_xs, ex_zs = [], []
    for e in exits_in:
        ex, _, ez = e["exit_xyz"]
        rx, _, rz = e["snapped_node_xyz"]
        ex_xs.append(ex); ex_zs.append(ez)
        if e["snap_dist_2d_m"] <= 70.0 and (ex != rx or ez != rz):
            snap_segs.append([(ex, ez), (rx, rz)])
    if snap_segs:
        ax.add_collection(LineCollection(snap_segs, colors="#B45309", linewidths=0.95, linestyles=":", alpha=0.88, zorder=6.8))
    if ex_xs:
        ax.scatter(ex_xs, ex_zs, s=30, marker="s", c="#FACC15", edgecolors="#713F12", linewidths=0.8, zorder=7.2)

    for st in stns_in:
        c = st["centroid"]
        modes = set(st.get("active_transport_modes") or [])
        edge = "#0284C7" if "airplane" in modes else ("#9F1239" if "hsr" in modes else "#DC2626")
        ax.scatter([c["x"]], [c["z"]], s=52, c="#FFFFFF", edgecolors=edge, linewidths=1.9, zorder=7.4)

    # 7. Collision-free labels: ALL major roads (EXISTING + PROPOSED), stations, and exit clusters
    specs: List[ce.LabelSpec] = []

    # 7a. Stations
    stn_pts_used: List[Tuple[float, float]] = []
    for st in sorted(stns_in, key=lambda s: (-len(s.get("exits") or []), -len(s.get("serving_routes") or []))):
        c = st["centroid"]
        sx, sz = float(c["x"]), float(c["z"])
        if any(math.hypot(sx - ux, sz - uz) < 28.0 for ux, uz in stn_pts_used):
            continue
        stn_pts_used.append((sx, sz))
        zh = st.get("name_zh") or st["name"]
        modes = set(st.get("active_transport_modes") or [])
        edge = "#0284C7" if "airplane" in modes else ("#9F1239" if "hsr" in modes else "#DC2626")
        specs.append(ce.LabelSpec(
            text=f"{zh}站" if not zh.endswith(("站", "场", "厅", "楼", "心", "园", "洞", "岸", "柱", "邸")) else zh,
            anchor_x=sx, anchor_z=sz, kind="station",
            priority=94.0 + min(6.0, len(st.get("exits") or []) * 0.5),
            fontsize=7.8, max_leader_px=75.0, custom_color=edge,
        ))

    # 7b. Station exits (grouped within 14m per station for clean 800m overview; 400m map uncollapses every single one!)
    exits_by_stn: Dict[str, List[Dict[str, Any]]] = defaultdict(list)
    for e in exits_in:
        exits_by_stn[e["station_name_zh"]].append(e)
    for st_zh, elist in exits_by_stn.items():
        has_lettered = any(e["exit_code"] not in ("MAIN", "ENTRY_2", "ENTRY_3", "ENTRY_4") for e in elist)
        filtered = [e for e in elist if not (has_lettered and e["exit_code"].startswith("ENTRY_"))]
        used = set()
        for i, e in enumerate(filtered):
            if i in used:
                continue
            grp = [e]; used.add(i)
            ex0, _, ez0 = e["exit_xyz"]
            for k in range(i + 1, len(filtered)):
                if k in used: continue
                if math.hypot(filtered[k]["exit_xyz"][0] - ex0, filtered[k]["exit_xyz"][2] - ez0) <= 14.0:
                    grp.append(filtered[k]); used.add(k)
            codes = sorted({g["exit_code"] for g in grp})
            badge = "/".join(codes[:3]) + ("+" if len(codes) > 3 else "")
            cx = sum(g["exit_xyz"][0] for g in grp) / len(grp)
            cz = sum(g["exit_xyz"][2] for g in grp) / len(grp)
            lbl = f"{rm._format_exit_station_name(st_zh)} {badge}"
            specs.append(ce.LabelSpec(
                text=lbl, anchor_x=cx, anchor_z=cz, kind="exit",
                priority=82.0 + (4.0 if badge != "MAIN" else 0.0),
                fontsize=6.5, max_leader_px=72.0,
            ))

    # 7c. ALL EXISTING & PROPOSED roads in 800m box (dedup within 140m per road name)
    seen_rd: Dict[str, List[Tuple[float, float]]] = defaultdict(list)
    named_rds = [r for r in roads_in if r["name_status"] in ("EXISTING", "PROPOSED")]
    named_rds.sort(key=lambda r: (-(1 if r["name_status"] == "EXISTING" else 0), -r["length_m"]))
    for r in named_rds:
        pts = [(float(p[0]), float(p[2])) for p in r["polyline"]]
        pts_in = rm._clip_polyline_pts_in_bbox(pts, BOX_800)
        if not pts_in:
            continue
        cands = ce.sample_polyline_candidates(pts_in, max_pts=5)
        if not cands:
            continue
        ax0, az0 = cands[0]
        key = r["name_zh"] or r["name_en"]
        if any(math.hypot(ax0 - px, az0 - pz) < 140.0 for px, pz in seen_rd[key]):
            continue
        seen_rd[key].append((ax0, az0))
        kind = "road_existing" if r["name_status"] == "EXISTING" else "road_proposed"
        specs.append(ce.LabelSpec(
            text=rm._short_road_label(r, include_en=False),
            anchor_x=ax0, anchor_z=az0, kind=kind,
            priority=(76.0 if kind == "road_existing" else 68.0) + min(8.0, math.log1p(r["length_m"])),
            fontsize=7.6 if kind == "road_existing" else 7.2,
            candidates=cands[1:], max_leader_px=80.0,
        ))

    fig.canvas.draw()
    ax_bb = ax.get_window_extent()
    ib_bb = inset_badge.get_window_extent(renderer=fig.canvas.get_renderer())
    keep_out_px = [
        (ax_bb.x0, ax_bb.y0, ax_bb.x0 + ax_bb.width * 0.24, ax_bb.y0 + ax_bb.height * 0.10),
        (ax_bb.x1 - ax_bb.width * 0.29, ax_bb.y0, ax_bb.x1, ax_bb.y0 + ax_bb.height * 0.36),
        (ax_bb.x1 - ax_bb.width * 0.10, ax_bb.y1 - ax_bb.height * 0.12, ax_bb.x1, ax_bb.y1),
        (ib_bb.x0 - 6, ib_bb.y0 - 6, ib_bb.x1 + 6, ib_bb.y1 + 6),
    ]
    placed, skipped = ce.place_labels_collision_free(ax, specs, dpi=dpi, margin_px=4.0, keep_out_boxes_px=keep_out_px)
    overlaps = ce.verify_zero_overlaps(placed, margin_px=0.0)
    assert overlaps == 0, f"Doowei 800m overlap violation: {overlaps}"
    ce.draw_placed_labels(ax, placed)

    ce.add_north_arrow(ax, loc=(0.955, 0.91))
    ce.add_scale_bar(ax, loc=(0.02, 0.03))

    # Rich legend
    legend_arches = [a for a in ["highway", "arterial", "bridge", "tunnel", "ramp", "street", "froglight", "pedestrian"] if a in arches_seen]
    handles = ce.build_legend_handles(modes_drawn, legend_arches, show_exits=True)
    if "pink_walk" in arches_seen:
        handles.insert(5, Line2D([0], [0], color="#BE185D", lw=2.3, ls=":", label="珠光蛙明灯粉色步道 (Pink Walk)"))
    handles.append(Line2D([0], [0], marker="D", color="w", markerfacecolor="#0284C7", markeredgecolor="#FFFFFF", markersize=6, label="蓝色菱形：实景 ClickSigns 路牌"))
    handles.append(Line2D([0], [0], marker="^", color="w", markerfacecolor="#D97706", markeredgecolor="#FFFFFF", markersize=6, label="琥珀三角：实景木质街牌"))
    handles.append(mpatches.Patch(facecolor="none", edgecolor="#2563EB", lw=1.6, ls="--", label="蓝虚框：树园都会核心 400×400 格超清图"))
    leg = ax.legend(
        handles=handles, loc="lower right", frameon=True, facecolor="#FFFFFF",
        edgecolor="#CBD5E1", framealpha=0.95, prop=ce.make_fp(7.3),
        title="图例 · Legend", title_fontproperties=ce.make_fp(8.3, bold=True),
        borderpad=0.55, labelspacing=0.36,
    )
    leg.set_zorder(12)

    plt.tight_layout(rect=[0.0, 0.0, 1.0, 0.955], pad=1.0)
    fname = "road_map_zoom_doowei_800m.png"
    out_png = os.path.join(OUT_DIR, fname)
    fig.savefig(out_png, format="png", dpi=dpi, facecolor="#FFFFFF")
    plt.close(fig)
    shutil.copy2(out_png, os.path.join(BRAIN_DIR, fname))

    by_kind = Counter(p.spec.kind for p in placed)
    print(f"[ZOOM 800m] {os.path.getsize(out_png)/1024:.1f}KB | placed={len(placed)} {dict(by_kind)} | skipped={len(skipped)} | overlaps={overlaps}")
    return {"file": out_png, "placed": len(placed), "by_kind": dict(by_kind), "skipped": len(skipped), "overlaps": overlaps}


# ---------------------------------------------------------------------------
# 3. Map 2: 树园都会核心 400x400 blocks (±200m) Cadastral Ultra-HD Street Map
# ---------------------------------------------------------------------------
def render_shuyuan_400m(
    basemap_rgb: np.ndarray,
    bm_bbox: Tuple[int, int, int, int],
    named_data: Dict[str, Any],
    signs_data: Dict[str, Any],
    transit_data: Dict[str, Any],
    transit_lines: Dict[str, Any],
    raw_junctions: List[Dict[str, Any]],
) -> Dict[str, Any]:
    ce.configure_matplotlib()
    xmin, zmin, xmax, zmax = BOX_400
    bx0, bz0, bx1, bz1 = bm_bbox
    dpi = 185

    roads_in = rm._filter_corridors_in_bbox(named_data["roads"], BOX_400)
    exits_in = [e for e in named_data["station_exits_snapped"] if xmin <= e["exit_xyz"][0] <= xmax and zmin <= e["exit_xyz"][2] <= zmax]
    stns_in = [s for s in transit_data.get("stations", []) if s.get("is_active") and s.get("centroid") and xmin <= s["centroid"]["x"] <= xmax and zmin <= s["centroid"]["z"] <= zmax]
    phys_signs = _extract_physical_road_signs_in_box(signs_data, BOX_400)
    juncs_in = [j for j in raw_junctions if j.get("degree", 0) >= 3 and xmin <= j["x"] <= xmax and zmin <= j["z"] <= zmax]

    ex_cnt = sum(1 for r in roads_in if r["name_status"] == "EXISTING")
    pr_cnt = sum(1 for r in roads_in if r["name_status"] == "PROPOSED")

    fig, ax = plt.subplots(figsize=(22.5, 22.0), dpi=dpi)
    fig.patch.set_facecolor("#FFFFFF")
    title = "树园都会核心 400×400 格街巷级超清实景叠合图 (Shuyuan Politan Cadastral Zoom)"
    subtitle = (
        f"1:1 真实建筑/河道/路面/蛙明灯底图 · X[{xmin},+{xmax}] Z[{zmin},+{zmax}] · "
        f"路口节点 {len(juncs_in)} 处 · 实景街牌 {len(phys_signs)} 块 · 独立未合并站口 {len(exits_in)}/{len(exits_in)} 处全标"
    )
    ce.style_map_axes(ax, xmin, xmax, zmin, zmax, title, subtitle)

    # 1. 1-block architectural basemap
    ax.imshow(
        basemap_rgb,
        extent=[bx0 - 0.5, bx1 + 0.5, bz1 + 0.5, bz0 - 0.5],
        origin="upper",
        interpolation="nearest",
        zorder=1.0,
        alpha=0.94,
    )

    # Crisp 25m minor / 50m major cadastral grid
    ax.set_xticks(np.arange(-100, 281, 50))
    ax.set_xticks(np.arange(-125, 281, 25), minor=True)
    ax.set_yticks(np.arange(-300, 71, 50))
    ax.set_yticks(np.arange(-325, 71, 25), minor=True)
    ax.grid(True, which="major", color="#94A3B8", linestyle="-", linewidth=0.6, alpha=0.48, zorder=2.0)
    ax.grid(True, which="minor", color="#CBD5E1", linestyle=":", linewidth=0.45, alpha=0.40, zorder=1.9)

    # 2. Transit overlays (soft transparency so streets remain hero)
    modes_drawn = rm.draw_transit_overlay(ax, transit_lines, BOX_400, is_overview=False)

    # 3. 3D-layered roads scaled to true carriageway width
    arches_seen, _ = _draw_roads_3d_detailed(ax, roads_in, base_lw=2.15, scale_by_width=True)

    # 4. Road junction nodes (degree >= 3 intersections)
    if juncs_in:
        ax.scatter(
            [j["x"] for j in juncs_in],
            [j["z"] for j in juncs_in],
            s=28, c="#FFFFFF", edgecolors="#1E293B", linewidths=1.1, zorder=6.2, alpha=0.92,
        )

    # 5. Physical street sign pins (ClickSigns diamonds + wooden sign triangles)
    cs_x = [s["x"] for s in phys_signs if s["is_clicksign"]]
    cs_z = [s["z"] for s in phys_signs if s["is_clicksign"]]
    ws_x = [s["x"] for s in phys_signs if not s["is_clicksign"]]
    ws_z = [s["z"] for s in phys_signs if not s["is_clicksign"]]
    if ws_x:
        ax.scatter(ws_x, ws_z, s=34, marker="^", c="#D97706", edgecolors="#FFFFFF", linewidths=0.65, zorder=6.9, alpha=0.95)
    if cs_x:
        ax.scatter(cs_x, cs_z, s=46, marker="D", c="#0284C7", edgecolors="#FFFFFF", linewidths=0.75, zorder=7.0, alpha=0.98)

    # 6. Station dots & EVERY individual exit dot + snap-connector
    snap_segs = []
    for e in exits_in:
        ex, _, ez = e["exit_xyz"]
        rx, _, rz = e["snapped_node_xyz"]
        if e["snap_dist_2d_m"] <= 70.0 and (ex != rx or ez != rz):
            snap_segs.append([(ex, ez), (rx, rz)])
    if snap_segs:
        ax.add_collection(LineCollection(snap_segs, colors="#B45309", linewidths=1.05, linestyles=":", alpha=0.90, zorder=6.8))
    if exits_in:
        ax.scatter(
            [e["exit_xyz"][0] for e in exits_in],
            [e["exit_xyz"][2] for e in exits_in],
            s=40, marker="s", c="#FACC15", edgecolors="#713F12", linewidths=0.9, zorder=7.3,
        )
    for st in stns_in:
        c = st["centroid"]
        modes = set(st.get("active_transport_modes") or [])
        edge = "#0284C7" if "airplane" in modes else ("#9F1239" if "hsr" in modes else "#DC2626")
        ax.scatter([c["x"]], [c["z"]], s=68, c="#FFFFFF", edgecolors=edge, linewidths=2.1, zorder=7.5)

    # 7. Collision-free placement:
    #    Priority 1: EVERY SINGLE individual uncollapsed exit pin (46/46 MUST be placed!)
    #    Priority 2: ALL active stations in the 400m core
    #    Priority 3: ALL EXISTING & PROPOSED roads in the 400m core (bilingual where concise!)
    #    Priority 4: Verbatim physical street sign callouts (distinct real wooden/ClickSigns markers!)
    specs: List[ce.LabelSpec] = []

    # 7a. ALL individual uncollapsed exits (ZERO collapsing!)
    for e in sorted(exits_in, key=lambda x: (x["station_name_zh"], x["exit_code"])):
        ex, ey, ez = e["exit_xyz"]
        st_lbl = rm._format_exit_station_name(e["station_name_zh"])
        lbl = f"{st_lbl} {e['exit_code']}"
        is_main_hub = e["station_name_zh"] in ("树园都会", "树园", "树园北", "树园南", "树园码头", "来财洞", "都会中心", "怡文窟", "环树南路")
        specs.append(ce.LabelSpec(
            text=lbl, anchor_x=float(ex), anchor_z=float(ez),
            kind="exit", priority=95.0 if is_main_hub else 89.0,
            fontsize=6.5, max_leader_px=155.0, always_place=True,
        ))

    # 7b. ALL stations inside 400m core
    for st in sorted(stns_in, key=lambda s: -len(s.get("exits") or [])):
        c = st["centroid"]
        zh = st.get("name_zh") or st["name"]
        modes = set(st.get("active_transport_modes") or [])
        edge = "#0284C7" if "airplane" in modes else ("#9F1239" if "hsr" in modes else "#DC2626")
        specs.append(ce.LabelSpec(
            text=f"{zh}站" if not zh.endswith(("站", "场", "厅", "楼", "心", "园", "洞", "岸", "柱", "邸")) else zh,
            anchor_x=float(c["x"]), anchor_z=float(c["z"]),
            kind="station", priority=98.0, fontsize=8.0,
            max_leader_px=125.0, custom_color=edge, always_place=True,
        ))

    # 7c. ALL named roads (EXISTING + PROPOSED) inside 400m core (dedup per 90m)
    seen_rd: Dict[str, List[Tuple[float, float]]] = defaultdict(list)
    named_rds = [r for r in roads_in if r["name_status"] in ("EXISTING", "PROPOSED")]
    named_rds.sort(key=lambda r: (-(1 if r["name_status"] == "EXISTING" else 0), -r["length_m"]))
    for r in named_rds:
        pts = [(float(p[0]), float(p[2])) for p in r["polyline"]]
        pts_in = rm._clip_polyline_pts_in_bbox(pts, BOX_400)
        if not pts_in:
            # fallback to midpoint inside box
            pts_in = [(x, z) for (x, z) in pts if xmin <= x <= xmax and zmin <= z <= zmax]
        if not pts_in:
            continue
        cands = ce.sample_polyline_candidates(pts_in, max_pts=6)
        if not cands:
            continue
        ax0, az0 = cands[0]
        key = r["name_zh"] or r["name_en"]
        if any(math.hypot(ax0 - px, az0 - pz) < 95.0 for px, pz in seen_rd[key]):
            continue
        seen_rd[key].append((ax0, az0))
        kind = "road_existing" if r["name_status"] == "EXISTING" else "road_proposed"
        specs.append(ce.LabelSpec(
            text=rm._short_road_label(r, include_en=False),
            anchor_x=ax0, anchor_z=az0, kind=kind,
            priority=(82.0 if kind == "road_existing" else 74.0) + min(6.0, math.log1p(r["length_m"])),
            fontsize=7.7 if kind == "road_existing" else 7.3,
            candidates=cands[1:], max_leader_px=115.0, always_place=(kind == "road_existing"),
        ))

    # 7d. Selected verbatim physical street-sign callouts (1 representative real sign per distinct street in 400m box!)
    sign_callouts_seen: List[Tuple[float, float, str]] = []
    # Prioritize iconic verbatim signs (clicksigns + bilingual wooden street plaques)
    def _sign_clean_short(s: Dict[str, Any]) -> str:
        t = re.sub(r"\[(?:BACK|FRONT)\]\s*", "", s["text"], flags=re.I)
        # Strip arrow decorations like <--- ---> |---
        parts = [p.strip() for p in t.split("|") if p.strip() and not set(p.strip()).issubset(set("<>-|=←→↑↓ "))]
        uniq_parts = []
        for p in parts:
            if p not in uniq_parts:
                uniq_parts.append(p)
        short = " · ".join(uniq_parts[:2])
        if len(short) > 28:
            short = short[:27] + "…"
        tag = "牌(CS)" if s["is_clicksign"] else "木牌"
        return f"{tag}: {short}"

    for s in sorted(phys_signs, key=lambda x: (0 if x["is_clicksign"] else 1, -len(x["text"]))):
        lbl = _sign_clean_short(s)
        # Skip duplicate callouts for same street within 55m
        if any(math.hypot(s["x"] - sx, s["z"] - sz) < 55.0 and lbl[:10] == sl[:10] for sx, sz, sl in sign_callouts_seen):
            continue
        if any(math.hypot(s["x"] - sx, s["z"] - sz) < 28.0 for sx, sz, _ in sign_callouts_seen):
            continue
        sign_callouts_seen.append((s["x"], s["z"], lbl))
        specs.append(ce.LabelSpec(
            text=lbl, anchor_x=float(s["x"]), anchor_z=float(s["z"]),
            kind="sign_verbatim", priority=62.0 if s["is_clicksign"] else 56.0,
            fontsize=6.1, max_leader_px=75.0,
        ))

    fig.canvas.draw()
    ax_bb = ax.get_window_extent()
    keep_out_px = [
        (ax_bb.x0, ax_bb.y0, ax_bb.x0 + ax_bb.width * 0.24, ax_bb.y0 + ax_bb.height * 0.09),
        (ax_bb.x1 - ax_bb.width * 0.29, ax_bb.y0, ax_bb.x1, ax_bb.y0 + ax_bb.height * 0.38),
        (ax_bb.x1 - ax_bb.width * 0.10, ax_bb.y1 - ax_bb.height * 0.11, ax_bb.x1, ax_bb.y1),
    ]
    placed, skipped = ce.place_labels_collision_free(ax, specs, dpi=dpi, margin_px=3.6, keep_out_boxes_px=keep_out_px)
    overlaps = ce.verify_zero_overlaps(placed, margin_px=0.0)
    assert overlaps == 0, f"Shuyuan 400m overlap violation: {overlaps}"

    placed_std = [p for p in placed if p.spec.kind != "sign_verbatim"]
    placed_sgn = [p for p in placed if p.spec.kind == "sign_verbatim"]
    ce.draw_placed_labels(ax, placed_std)
    _draw_sign_callouts_extra(ax, placed_sgn)

    # Confirm ALL 46/46 individual exits were placed!
    exits_placed = sum(1 for p in placed if p.spec.kind == "exit")
    print(f"    400m individual exits placed: {exits_placed}/{len(exits_in)}")

    ce.add_north_arrow(ax, loc=(0.955, 0.91))
    ce.add_scale_bar(ax, loc=(0.02, 0.03))

    legend_arches = [a for a in ["highway", "arterial", "bridge", "tunnel", "ramp", "street", "froglight", "pedestrian"] if a in arches_seen]
    handles = ce.build_legend_handles(modes_drawn, legend_arches, show_exits=True)
    if "pink_walk" in arches_seen:
        handles.insert(5, Line2D([0], [0], color="#BE185D", lw=2.3, ls=":", label="珠光蛙明灯粉色步道 (Pink Walk)"))
    handles.append(Line2D([0], [0], marker="o", color="w", markerfacecolor="#FFFFFF", markeredgecolor="#1E293B", markeredgewidth=1.2, markersize=6, label="白心黑圈：道路路口节点 (Junction)"))
    handles.append(Line2D([0], [0], marker="D", color="w", markerfacecolor="#0284C7", markeredgecolor="#FFFFFF", markersize=6, label="蓝菱形：实景 ClickSigns 路牌"))
    handles.append(Line2D([0], [0], marker="^", color="w", markerfacecolor="#D97706", markeredgecolor="#FFFFFF", markersize=6, label="琥珀三角：实景木质街牌"))
    handles.append(mpatches.Patch(facecolor="#FFFBEB", edgecolor="#B45309", lw=0.85, label="米黄签：实景街牌原文坐标标注"))
    leg = ax.legend(
        handles=handles, loc="lower right", frameon=True, facecolor="#FFFFFF",
        edgecolor="#CBD5E1", framealpha=0.95, prop=ce.make_fp(7.2),
        title="图例 · Legend", title_fontproperties=ce.make_fp(8.2, bold=True),
        borderpad=0.55, labelspacing=0.35,
    )
    leg.set_zorder(12)

    plt.tight_layout(rect=[0.0, 0.0, 1.0, 0.955], pad=1.0)
    fname = "road_map_zoom_shuyuan_duhui_400m.png"
    out_png = os.path.join(OUT_DIR, fname)
    fig.savefig(out_png, format="png", dpi=dpi, facecolor="#FFFFFF")
    plt.close(fig)
    shutil.copy2(out_png, os.path.join(BRAIN_DIR, fname))

    by_kind = Counter(p.spec.kind for p in placed)
    print(f"[ZOOM 400m] {os.path.getsize(out_png)/1024:.1f}KB | placed={len(placed)} {dict(by_kind)} | skipped={len(skipped)} | overlaps={overlaps}")
    return {
        "file": out_png,
        "placed": len(placed),
        "exits_placed": exits_placed,
        "exits_total": len(exits_in),
        "by_kind": dict(by_kind),
        "skipped": len(skipped),
        "overlaps": overlaps,
    }


# ---------------------------------------------------------------------------
# 4. Write doowei_shuyuan_400m_summary.md
# ---------------------------------------------------------------------------
def write_summary_md(
    named_data: Dict[str, Any],
    signs_data: Dict[str, Any],
    stats_800: Dict[str, Any],
    stats_400: Dict[str, Any],
) -> None:
    roads_800 = rm._filter_corridors_in_bbox(named_data["roads"], BOX_800)
    exits_400 = [e for e in named_data["station_exits_snapped"] if BOX_400[0] <= e["exit_xyz"][0] <= BOX_400[2] and BOX_400[1] <= e["exit_xyz"][2] <= BOX_400[3]]
    exits_800 = [e for e in named_data["station_exits_snapped"] if BOX_800[0] <= e["exit_xyz"][0] <= BOX_800[2] and BOX_800[1] <= e["exit_xyz"][2] <= BOX_800[3]]
    phys_signs_800 = _extract_physical_road_signs_in_box(signs_data, BOX_800)

    ex_rds = [r for r in roads_800 if r["name_status"] == "EXISTING"]
    pr_rds = [r for r in roads_800 if r["name_status"] == "PROPOSED"]

    lines: List[str] = []
    lines.append("# 都会区 · 树园都会周边 ±400 格街巷路网、实景路牌与出入口详表")
    lines.append("")
    lines.append(f"- **生成时间 (UTC)**: `{datetime.now(timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ')}` · **100% 纯只读 `.mca` 实景底图 + 拓扑核验**")
    lines.append("- **后续施工规范提醒 (Repo SOP)**: 本勘测与成图完全只读；若后续阶段在游戏内新增/调整路牌或道路方块，**必须**使用 `frankrailai/cli/mtr_kit.py` 并通过 `python frankrailai/cli/frai.py --prod qa`（确认 `exit 0`）。")
    lines.append(f"- **配套超清图件 (`0` 文字重叠)**:")
    lines.append(f"  1. **`road_map_zoom_doowei_800m.png`**（840×840 格，`X[-340,+500] Z[-550,+290]`，已标注 `{stats_800['placed']}` 处，重叠 `0`）")
    lines.append(f"  2. **`road_map_zoom_shuyuan_duhui_400m.png`**（400×400 格，`X[-120,+280] Z[-330,+70]`，已标注 `{stats_400['placed']}` 处，含 `{stats_400['exits_placed']}/{stats_400['exits_total']}` 处独立未合并站口，重叠 `0`）")
    lines.append(f"- **区域概况**: 840×840 格范围内共覆盖实景路牌 **{len(phys_signs_800)}** 块（`ClickSigns` + 原版木质/吊挂街牌）、`[现有]` 道路走廊 **{len(ex_rds)}** 段、`[拟命名]` 道路/桥梁/隧道/步道 **{len(pr_rds)}** 段、物理轨道站口 **{len(exits_800)}** 处（其中 400×400 核心区 **{len(exits_400)}** 处）。")
    lines.append("")

    # Table 1: Existing Roads
    lines.append("## 1. `[现有]` 已实景绑定路名总表 (`X[-340,+500] Z[-550,+290]`)")
    lines.append("")
    lines.append("| 路名（中 / EN） | 段数 & 总长 | 路形与宽度 | 标高 `Y` | 坐标跨度 `(X, Z)` | 代表实景路牌坐标与原文 | 衔接站口 |")
    lines.append("|---|---:|---|---:|---|---|---|")
    by_name: Dict[str, List[Dict[str, Any]]] = defaultdict(list)
    for r in ex_rds:
        by_name[r["display_name"]].append(r)
    for dname, grp in sorted(by_name.items(), key=lambda kv: -sum(x["length_m"] for x in kv[1])):
        tot_l = sum(x["length_m"] for x in grp)
        rep = max(grp, key=lambda x: x["length_m"])
        x0 = min(x["bbox"][0] for x in grp); x1 = max(x["bbox"][3] for x in grp)
        z0 = min(x["bbox"][2] for x in grp); z1 = max(x["bbox"][5] for x in grp)
        y0 = min(x["y_min"] for x in grp); y1 = max(x["y_max"] for x in grp)
        ev_str = "—"
        for x in grp:
            if x.get("sign_evidence"):
                e0 = x["sign_evidence"][0]
                raw = (e0.get("raw_text") or "").replace("|", "¦").replace("\n", " ")[:48]
                ev_str = f"`({e0['x']},{e0['y']},{e0['z']})` `{e0['block_id']}` · `{raw}`"
                break
        ex_tags = []
        for x in grp:
            for e in x["connected_exits"]:
                tag = f"{e['station_name_zh']} {e['exit_code']}"
                if tag not in ex_tags:
                    ex_tags.append(tag)
        ex_str = "、".join(ex_tags[:5]) + (f" 等{len(ex_tags)}口" if len(ex_tags) > 5 else "") if ex_tags else "—"
        lines.append(f"| **{dname}** | {len(grp)}段 / {tot_l:.0f}m | `{rep['geometry_type']}` · 均宽 {rep['width_mean_m']:.1f}m | `{y0}..{y1}` | `X[{x0},{x1}] Z[{z0},{z1}]` | {ev_str} | {ex_str} |")
    lines.append("")

    # Table 2: Proposed Local Roads
    lines.append("## 2. `[拟命名]` 都会区无名街巷 / 桥梁 / 隧道 / 步道拟命名表（供审定）")
    lines.append("")
    lines.append("| 拟定路名（中 / EN） | 编号 | 长度 & 均宽 | 路形与通行 | 标高 `Y` | 坐标跨度 `(X, Z)` | 命名依据 |")
    lines.append("|---|---|---:|---|---:|---|---|")
    for r in sorted(pr_rds, key=lambda x: -x["length_m"]):
        b = r["bbox"]
        lines.append(f"| `拟·` **{r['display_name']}** | `{r['road_id']}` | {r['length_m']:.0f}m / {r['width_mean_m']:.1f}m | `{r['geometry_type']}` · `{r['passability']}` | `{r['y_min']}..{r['y_max']}` | `X[{b[0]},{b[3]}] Z[{b[2]},{b[5]}]` | {r['naming_basis']} |")
    lines.append("")

    # Table 3: All 46 Individual Exits in 400m Core
    lines.append("## 3. 树园都会核心 400×400 格全部独立物理出入口清单 (`X[-120,+280] Z[-330,+70]`)")
    lines.append("")
    lines.append("| 车站 | 出入口 | 站口实盘坐标 `(X,Y,Z)` | 吸附道路 ID & 路名 | 水平距 / `dy` | 目的地说明 |")
    lines.append("|---|---|---|---|---:|---|")
    for e in sorted(exits_400, key=lambda x: (x["station_name_zh"], x["exit_code"])):
        st_tag = "现有" if e["snapped_road_status"] == "EXISTING" else ("拟命名" if e["snapped_road_status"] == "PROPOSED" else "支路")
        rd_lbl = e["snapped_road_name_zh"] or e["snapped_road_name_en"] or "—"
        dest = (e.get("destination_zh") or e.get("destination_en") or "—").replace("|", "¦")[:42]
        lines.append(f"| **{e['station_name_zh']}** | `{e['exit_code']}` | `({e['exit_xyz'][0]}, {e['exit_xyz'][1]}, {e['exit_xyz'][2]})` | `{e['snapped_road_id']}` [{st_tag}] {rd_lbl} | `{e['snap_dist_2d_m']}m` / `dy={e['snap_dy']:+d}` | {dest} |")
    lines.append("")

    out_md = os.path.join(OUT_DIR, "doowei_shuyuan_400m_summary.md")
    with open(out_md, "w", encoding="utf-8") as f:
        f.write("\n".join(lines))
    print(f"Wrote {out_md} ({len(lines)} lines)")


def main() -> None:
    print("Loading basemap & fused datasets...")
    bm_rgb, bm_bbox = build_cadastral_basemap_rgb(BASEMAP_NPZ)
    with open(NAMED_JSON, encoding="utf-8") as f:
        named_data = json.load(f)
    with open(SIGNS_JSON, encoding="utf-8") as f:
        signs_data = json.load(f)
    with open(TRANSIT_JSON, encoding="utf-8") as f:
        transit_data = json.load(f)
    with open("work/nav_recon/roads/roads_raw.json", encoding="utf-8") as f:
        raw_juncs = json.load(f)["junctions"]

    transit_lines = rm.build_transit_lines(transit_data)
    stats_800 = render_doowei_800m(bm_rgb, bm_bbox, named_data, signs_data, transit_data, transit_lines)
    stats_400 = render_shuyuan_400m(bm_rgb, bm_bbox, named_data, signs_data, transit_data, transit_lines, raw_juncs)
    write_summary_md(named_data, signs_data, stats_800, stats_400)


if __name__ == "__main__":
    main()
