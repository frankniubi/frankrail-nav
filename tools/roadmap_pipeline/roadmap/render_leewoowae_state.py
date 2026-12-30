#!/usr/bin/env python3
"""
High-resolution 1-block basemap + sparse-sign trunk continuity map renderer
for Leewoowae State (excluding Li City / 鲤湖湾州·不含鲤城).

Produces (exclusively inside work/nav_recon/roadmap/, copying PNG to agent brain dir):
  1. road_map_zoom_leewoowae_state.png  (1-block terrain/water/road basemap, Li City
     masked out cleanly, Governor sparse-sign pins & verbatim callouts, continuous
     [现有·实牌] & [现有·干线贯通] trunks, zero fake [拟·...] overrides, overlaps == 0)
  2. leewoowae_state_summary.md         (Complete Governor road & sign anchor audit)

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
import render_doowei_zoom as rdz

BASEMAP_NPZ = "work/nav_recon/roadmap/leewoowae_basemap.npz"
NAMED_JSON = "work/nav_recon/roadmap/road_network_named.json"
LW_LABELS_JSON = "work/nav_recon/signs_transit/leewoowae_all_labels.json"
TRANSIT_JSON = "work/nav_recon/signs_transit/transit_exits.json"
OUT_DIR = "work/nav_recon/roadmap"
BRAIN_DIR = r"C:\Users\frankniubi\.gemini\antigravity-cli\brain\b4d1fa0a-94a5-4333-b656-58d79833fbdc"

# Full Leewoowae State frame (strictly masks out NW Li City Villahood & West Li City!)
BOX_LW = (-3500, -2750, -150, 150)

# Verified East Border Line (Doowei District <-> Leewoowae State, 4 road gates from leewoowae_all_labels.json)
EAST_BORDER_PTS: List[Tuple[float, float]] = [
    (-283.0, -2750.0),
    (-283.0, -1691.0),   # Gate 1: 桃源山州界门 (湖湾快速环线)
    (-518.0, -1055.0),   # Gate 2: 区(州)界 (垦林路 / 大学南)
    (-1212.0, -313.0),   # Gate 3: 东南州界门 (湾南↔十六机场西)
    (-1158.0, 25.0),     # Gate 4: 鲤湖快速路超长隧道口州界门
    (-1158.0, 150.0),
]

BORDER_GATES = [
    (-283, -1691, "州界门: 桃源山 · 湖湾快速环线"),
    (-518, -1055, "区(州)界: 垦林路 · 大学南"),
    (-1212, -313, "州界门: 鲤湖湾 / 大都会"),
    (-1158, 25,   "州界门: 鲤湖快速路隧道口"),
]


def is_licity_excluded(x: float, z: float) -> bool:
    """Official Li City exclusion predicate from deep sign audit (`leewoowae_all_labels.json`)."""
    return (x < -3480.0) or (x < -2780.0 and z < -2350.0)


def is_east_of_doowei_border(x: float, z: float) -> bool:
    """True when (x, z) lies strictly east of the verified 4-gate Leewoowae <-> Doowei state border."""
    # Piecewise-linear X threshold interpolated along EAST_BORDER_PTS (monotone in Z)
    zs = [p[1] for p in EAST_BORDER_PTS]
    xs = [p[0] for p in EAST_BORDER_PTS]
    xb = float(np.interp(z, zs, xs))
    return x > xb


def build_masked_leewoowae_basemap(npz_path: str) -> Tuple[np.ndarray, Tuple[int, int, int, int]]:
    """
    Render 1-block basemap RGB, then:
      - Mask NW Li City (`x < -2780 and z < -2350` or `x < -3480`) cleanly to soft cool slate-white
      - Gently mute SE Doowei side (east of verified state border) by 38% toward off-white so
        Leewoowae State pops clearly while cross-border road connections stay legible!
    """
    rgb, (bx0, bz0, bx1, bz1) = rdz.build_cadastral_basemap_rgb(npz_path)
    H, W, _ = rgb.shape
    xs_1d = np.arange(bx0, bx1 + 1, dtype=np.float32)
    zs_1d = np.arange(bz0, bz1 + 1, dtype=np.float32)

    # 1. Li City exclusion mask (100% vectorized, instant!)
    li_x = xs_1d < -2780.0
    li_z = zs_1d < -2350.0
    li_mask = np.outer(li_z, li_x) | (xs_1d[None, :] < -3480.0)
    rgb[li_mask] = rgb[li_mask] * 0.18 + np.array([0.93, 0.95, 0.97], dtype=np.float32) * 0.82

    # 2. East Doowei border gentle veil (vectorized piecewise interp along Z)
    b_zs = np.array([p[1] for p in EAST_BORDER_PTS], dtype=np.float32)
    b_xs = np.array([p[0] for p in EAST_BORDER_PTS], dtype=np.float32)
    xb_per_row = np.interp(zs_1d, b_zs, b_xs)
    doowei_mask = xs_1d[None, :] > xb_per_row[:, None]
    rgb[doowei_mask] = rgb[doowei_mask] * 0.62 + np.array([0.97, 0.97, 0.95], dtype=np.float32) * 0.38

    return np.clip(rgb, 0.0, 1.0), (bx0, bz0, bx1, bz1)


def _draw_leewoowae_roads(ax: plt.Axes, roads_in: List[Dict[str, Any]]) -> set:
    """
    Draw Leewoowae State roads with clear visual hierarchy:
      - Signed / Trunk-Bridged Expressways & Arterials: crisp bold cased styling
      - Unmarked ramps/connectors (`UNMARKED_RAMP_OR_TRUNK`): clean muted warm-gray cased lines
      - Pedestrian / Froglight walkways: delicate dotted lines
    """
    arches_seen = set()
    by_bucket: Dict[str, List[Tuple[List[Tuple[float, float]], float]]] = defaultdict(list)

    for r in roads_in:
        pts = [(float(p[0]), float(p[2])) for p in r["polyline"]]
        if len(pts) < 2:
            continue
        # Clip points strictly outside Li City exclusion zone
        pts_ok = [(x, z) for (x, z) in pts if not is_licity_excluded(x, z)]
        if len(pts_ok) < 2:
            continue

        orig = r.get("name_origin", "")
        if orig == "RAIL_VIADUCT_EXCLUDED":
            continue

        st = r["name_status"]
        sk = rm._road_style_key(r)
        arches_seen.add(sk)
        w_mult = min(1.75, max(0.85, 0.78 + float(r.get("width_mean_m", 6.0)) * 0.032))

        if st == "EXISTING" and orig == "TRUNK_BRIDGED":
            bucket = f"{sk}__bridged"
        elif st == "EXISTING":
            bucket = f"{sk}__direct"
        elif orig == "UNMARKED_RAMP_OR_TRUNK":
            bucket = "unmarked_ramp"
        else:
            bucket = f"{sk}__other"
        by_bucket[bucket].append((pts_ok, w_mult))

    # Color table: keep expressways / bridges / tunnels razor-sharp over the 1-block basemap
    style_def = {
        "highway":    ("#9A3412", "#F59E0B", 2.25, "-",  4.6),
        "arterial":   ("#92400E", "#FDE047", 1.80, "-",  4.3),
        "bridge":     ("#0E7490", "#FEF3C7", 1.95, "-",  4.8),
        "viaduct":    ("#0E7490", "#E0F2FE", 1.85, "-",  4.9),
        "tunnel":     ("#334155", "#CBD5E1", 1.85, "--", 4.1),
        "ramp":       ("#B45309", "#FDE68A", 1.30, "-",  4.2),
        "street":     ("#475569", "#FFFFFF", 1.35, "-",  4.0),
        "local":      ("#64748B", "#FFFFFF", 1.05, "-",  3.8),
        "froglight":  ("#B45309", "#FBBF24", 1.30, ":",  4.4),
        "pedestrian": ("#047857", "#A7F3D0", 1.00, ":",  3.7),
        "canal":      ("#0369A1", "#7DD3FC", 1.40, "-.", 3.5),
    }

    # Draw unmarked ramps/connectors first (muted slate-tan so they don't compete with hero trunks!)
    if "unmarked_ramp" in by_bucket:
        lines = [it[0] for it in by_bucket["unmarked_ramp"]]
        lws = [max(0.95, 1.45 * it[1]) for it in by_bucket["unmarked_ramp"]]
        ax.add_collection(LineCollection(
            lines, colors="#64748B", linewidths=[lw + 1.1 for lw in lws],
            capstyle="round", joinstyle="round", zorder=3.6, alpha=0.68,
        ))
        ax.add_collection(LineCollection(
            lines, colors="#E2E8F0", linewidths=lws,
            capstyle="round", joinstyle="round", zorder=3.65, alpha=0.88,
        ))

    for bucket, items in by_bucket.items():
        if bucket == "unmarked_ramp":
            continue
        sk, sub = bucket.split("__", 1)
        casing, core, mult, ls, z = style_def.get(sk, style_def["street"])
        lines = [it[0] for it in items]
        lws_core = [max(0.9, 1.45 * mult * it[1]) for it in items]
        lws_case = [lw + 1.35 for lw in lws_core]
        alpha_c = 0.96 if sub in ("direct", "bridged") else 0.78
        z_adj = z + (0.25 if sub == "direct" else (0.18 if sub == "bridged" else -0.15))

        ax.add_collection(LineCollection(
            lines, colors=casing, linewidths=lws_case, linestyles=ls,
            capstyle="round", joinstyle="round", zorder=z_adj, alpha=alpha_c,
        ))
        ax.add_collection(LineCollection(
            lines, colors=core, linewidths=lws_core, linestyles="-" if ls == "-" else ls,
            capstyle="round", joinstyle="round", zorder=z_adj + 0.05, alpha=0.98,
        ))

    return arches_seen


def _draw_custom_badges(ax: plt.Axes, placed: List[ce.PlacedLabel]) -> None:
    """Render custom Leewoowae badge variants (`road_bridged`, `sign_pin_callout`, `border_gate`)."""
    for pl in placed:
        sp = pl.spec
        k = sp.kind
        if k == "road_bridged":
            if pl.needs_leader:
                ax.plot([pl.anchor_x, pl.text_x], [pl.anchor_z, pl.text_z], color="#1D4ED8", lw=0.8, alpha=0.75, zorder=8.5)
            ax.text(
                pl.text_x, pl.text_z, sp.text,
                fontproperties=ce.make_fp(sp.fontsize, bold=True),
                color="#FFFFFF", ha="center", va="center", zorder=9.3,
                bbox=dict(
                    boxstyle="round,pad=0.22,rounding_size=0.16",
                    facecolor="#1D4ED8",
                    edgecolor="#93C5FD",
                    linewidth=1.1,
                    alpha=0.95,
                ),
            )
        elif k == "sign_pin_callout":
            if pl.needs_leader:
                ax.plot([pl.anchor_x, pl.text_x], [pl.anchor_z, pl.text_z], color="#92400E", lw=0.85, alpha=0.82, zorder=8.4)
            ax.text(
                pl.text_x, pl.text_z, sp.text,
                fontproperties=ce.make_fp(sp.fontsize, bold=False),
                color="#451A03", ha="center", va="center", zorder=9.15,
                bbox=dict(
                    boxstyle="round,pad=0.20,rounding_size=0.14",
                    facecolor="#FFFBEB",
                    edgecolor="#D97706",
                    linewidth=0.95,
                    alpha=0.96,
                ),
            )
        elif k == "border_gate":
            if pl.needs_leader:
                ax.plot([pl.anchor_x, pl.text_x], [pl.anchor_z, pl.text_z], color="#7E22CE", lw=0.9, ls="--", alpha=0.85, zorder=8.6)
            ax.text(
                pl.text_x, pl.text_z, sp.text,
                fontproperties=ce.make_fp(sp.fontsize, bold=True),
                color="#FFFFFF", ha="center", va="center", zorder=9.5,
                bbox=dict(
                    boxstyle="round,pad=0.22,rounding_size=0.15",
                    facecolor="#7E22CE",
                    edgecolor="#F3E8FF",
                    linewidth=1.0,
                    alpha=0.94,
                ),
            )


def render_leewoowae_map(
    basemap_rgb: np.ndarray,
    bm_bbox: Tuple[int, int, int, int],
    named_data: Dict[str, Any],
    lw_labels: Dict[str, Any],
    transit_data: Dict[str, Any],
    transit_lines: Dict[str, Any],
) -> Dict[str, Any]:
    ce.configure_matplotlib()
    xmin, zmin, xmax, zmax = BOX_LW
    bx0, bz0, bx1, bz1 = bm_bbox
    dpi = 180

    # Filter roads, stations, exits strictly excluding Li City!
    all_roads_in = rm._filter_corridors_in_bbox(named_data["roads"], BOX_LW)
    roads_in = []
    for r in all_roads_in:
        b = r["bbox"]
        cx, cz = (b[0] + b[3]) / 2.0, (b[2] + b[5]) / 2.0
        if is_licity_excluded(cx, cz):
            continue
        roads_in.append(r)

    exits_in = [
        e for e in named_data["station_exits_snapped"]
        if xmin <= e["exit_xyz"][0] <= xmax and zmin <= e["exit_xyz"][2] <= zmax
        and not is_licity_excluded(e["exit_xyz"][0], e["exit_xyz"][2])
    ]
    stns_in = [
        s for s in transit_data.get("stations", [])
        if s.get("is_active") and s.get("centroid")
        and xmin <= s["centroid"]["x"] <= xmax and zmin <= s["centroid"]["z"] <= zmax
        and not is_licity_excluded(s["centroid"]["x"], s["centroid"]["z"])
    ]

    # Collect physical Governor road sign anchors from leewoowae_all_labels.json (strictly excluding Li City!)
    phys_anchors: List[Dict[str, Any]] = []
    seen_pin_xyz = set()
    for grp in lw_labels.get("governor_trunk_roads_and_sparse_anchors", []):
        if grp.get("jurisdiction") == "licity_exclude":
            continue
        for a in grp.get("sign_anchors", []):
            ax_, ay_, az_ = int(a["x"]), int(a["y"]), int(a["z"])
            if not (xmin <= ax_ <= xmax and zmin <= az_ <= zmax):
                continue
            if is_licity_excluded(ax_, az_):
                continue
            st_t = a.get("source_type", "")
            if st_t not in ("clicksigns_road_sign", "mtr_railway_sign", "jsblock_pids", "vanilla_sign"):
                continue
            # Skip station-name entrance blocks & internal platform signs
            bid = a.get("block_id", "")
            if "station_name" in bid or "lift_track" in bid or "route_sign" in bid:
                continue
            pk = (ax_, az_)
            if pk in seen_pin_xyz:
                continue
            seen_pin_xyz.add(pk)
            phys_anchors.append({
                "x": ax_, "y": ay_, "z": az_,
                "source_type": st_t, "block_id": bid,
                "trunk_zh": grp.get("canonical_zh", ""),
                "text": a.get("decoded_text", ""),
                "east_side": is_east_of_doowei_border(ax_, az_),
            })

    # Count stats strictly inside Leewoowae State (west of east border, excluding Li City)
    lw_strict_roads = [
        r for r in roads_in
        if not is_east_of_doowei_border((r["bbox"][0] + r["bbox"][3]) / 2.0, (r["bbox"][2] + r["bbox"][5]) / 2.0)
    ]
    ex_direct = sum(1 for r in lw_strict_roads if r["name_status"] == "EXISTING" and r.get("name_origin") != "TRUNK_BRIDGED")
    ex_bridged = sum(1 for r in lw_strict_roads if r["name_status"] == "EXISTING" and r.get("name_origin") == "TRUNK_BRIDGED")
    pr_local = sum(1 for r in lw_strict_roads if r["name_status"] == "PROPOSED")
    un_ramp = sum(1 for r in lw_strict_roads if r.get("name_origin") == "UNMARKED_RAMP_OR_TRUNK")

    fig, ax = plt.subplots(figsize=(23.5, 20.8), dpi=dpi)
    fig.patch.set_facecolor("#FFFFFF")
    title = "鲤湖湾州（不含鲤城）干线实景路网与稀疏路牌贯通详图 (Leewoowae State Road Atlas)"
    subtitle = (
        f"1:1 实景地形/水系/路基底图 · 严格裁除西北鲤城界 · 范围 X[{xmin},{xmax}] Z[{zmin},+{zmax}] · "
        f"州内实景路牌 {sum(1 for p in phys_anchors if not p['east_side'])} 处 · 实牌直绑 {ex_direct} 段 · "
        f"干线贯通 {ex_bridged} 段 · 独立无牌地方路 {pr_local} 段（匝道/无牌高架 {un_ramp} 段不臆造路名）"
    )
    ce.style_map_axes(ax, xmin, xmax, zmin, zmax, title, subtitle)

    # 1. 1-block masked basemap
    ax.imshow(
        basemap_rgb,
        extent=[bx0 - 0.5, bx1 + 0.5, bz1 + 0.5, bz0 - 0.5],
        origin="upper",
        interpolation="nearest",
        zorder=1.0,
        alpha=0.93,
    )

    # 200m minor / 500m major coordinate grid
    ax.set_xticks(np.arange(-3500, -100, 500))
    ax.set_xticks(np.arange(-3500, -100, 200), minor=True)
    ax.set_yticks(np.arange(-2500, 200, 500))
    ax.set_yticks(np.arange(-2700, 200, 200), minor=True)
    ax.grid(True, which="major", color="#94A3B8", linestyle="-", linewidth=0.55, alpha=0.45, zorder=2.0)
    ax.grid(True, which="minor", color="#CBD5E1", linestyle=":", linewidth=0.40, alpha=0.35, zorder=1.9)

    # 2. State Border Lines & Li City Exclusion Hatch/Banner
    # 2a. Northwest Li City Exclusion Border
    ax.add_patch(mpatches.Rectangle(
        (-3500, -2750), 720, 400,
        facecolor="#E2E8F0", edgecolor="#64748B", linewidth=1.6, linestyle=(0, (8, 4)),
        hatch="///", alpha=0.42, zorder=6.1,
    ))
    ax.plot([-3480, -3480], [-2750, 150], color="#475569", lw=1.8, ls=(0, (8, 4)), alpha=0.82, zorder=6.2)
    li_excl_badge = ax.text(
        -3140, -2550, "鲤城界（图外不计）\nLi City Excluded\n（别墅区 / 八一路 / 七一路 / 十一路）",
        fontproperties=ce.make_fp(9.2, bold=True),
        color="#334155", ha="center", va="center", zorder=8.2,
        bbox=dict(boxstyle="round,pad=0.42", facecolor="#F8FAFC", edgecolor="#64748B", lw=1.3, alpha=0.95),
    )

    # 2b. East State Border Line (鲤湖湾州 ↔ 大都会辖地)
    ax.plot(
        [p[0] for p in EAST_BORDER_PTS],
        [p[1] for p in EAST_BORDER_PTS],
        color="#7E22CE", linewidth=2.2, linestyle=(0, (10, 4, 2, 4)), alpha=0.82, zorder=6.4,
    )
    east_ctx_badge = ax.text(
        -290, -140, "大都会辖地界外参照区\n(Doowei District · East of State Border)",
        fontproperties=ce.make_fp(8.0, bold=True),
        color="#581C87", ha="right", va="center", zorder=7.9,
        bbox=dict(boxstyle="round,pad=0.30", facecolor="#FAF5FF", edgecolor="#A855F7", lw=1.0, alpha=0.90),
    )

    # 3. Subtle transit network overlay (clipped to non-Li-City)
    modes_drawn = rm.draw_transit_overlay(ax, transit_lines, BOX_LW, is_overview=False)

    # 4. Roads (distinguishing DIRECT_SIGN, TRUNK_BRIDGED, UNMARKED_RAMP, and local streets)
    arches_seen = _draw_leewoowae_roads(ax, roads_in)

    # 5. Physical Governor Road Sign Pins (exact coordinates!)
    cs_pins = [p for p in phys_anchors if p["source_type"] == "clicksigns_road_sign"]
    mtr_pins = [p for p in phys_anchors if p["source_type"] in ("mtr_railway_sign", "jsblock_pids")]
    van_pins = [p for p in phys_anchors if p["source_type"] == "vanilla_sign"]
    if van_pins:
        ax.scatter([p["x"] for p in van_pins], [p["z"] for p in van_pins], s=22, marker="^", c="#D97706", edgecolors="#FFFFFF", lw=0.45, zorder=7.0, alpha=0.90)
    if mtr_pins:
        ax.scatter([p["x"] for p in mtr_pins], [p["z"] for p in mtr_pins], s=32, marker="s", c="#0D9488", edgecolors="#FFFFFF", lw=0.55, zorder=7.1, alpha=0.94)
    if cs_pins:
        ax.scatter([p["x"] for p in cs_pins], [p["z"] for p in cs_pins], s=42, marker="D", c="#0284C7", edgecolors="#FFFFFF", lw=0.65, zorder=7.2, alpha=0.97)

    # State Border Gate stars
    ax.scatter(
        [g[0] for g in BORDER_GATES], [g[1] for g in BORDER_GATES],
        s=115, marker="*", c="#9333EA", edgecolors="#FFFFFF", lw=0.8, zorder=7.8,
    )

    # 6. Active stations & exit pins inside Leewoowae State
    lw_exits = [e for e in exits_in if not is_east_of_doowei_border(e["exit_xyz"][0], e["exit_xyz"][2])]
    snap_segs = []
    for e in lw_exits:
        ex, _, ez = e["exit_xyz"]
        rx, _, rz = e["snapped_node_xyz"]
        if e["snap_dist_2d_m"] <= 80.0 and (ex != rx or ez != rz):
            snap_segs.append([(ex, ez), (rx, rz)])
    if snap_segs:
        ax.add_collection(LineCollection(snap_segs, colors="#B45309", lw=0.75, ls=":", alpha=0.75, zorder=6.7))
    if lw_exits:
        ax.scatter([e["exit_xyz"][0] for e in lw_exits], [e["exit_xyz"][2] for e in lw_exits], s=22, marker="s", c="#FACC15", edgecolors="#713F12", lw=0.6, zorder=7.3)

    for st in stns_in:
        c = st["centroid"]
        in_east = is_east_of_doowei_border(c["x"], c["z"])
        modes = set(st.get("active_transport_modes") or [])
        edge = "#0284C7" if "airplane" in modes else ("#9F1239" if "hsr" in modes else "#DC2626")
        ax.scatter([c["x"]], [c["z"]], s=42 if not in_east else 28, c="#FFFFFF", edgecolors=edge, lw=1.7 if not in_east else 1.1, alpha=1.0 if not in_east else 0.65, zorder=7.5)

    # 7. Collision-free labels (overlaps == 0 mandatory!)
    specs: List[ce.LabelSpec] = []

    # 7a. Hero stations in Leewoowae State (guarantee all 25+ core state stations!)
    MUST_SHOW_STATIONS = {
        "州政府", "鲤湖湾州政", "平安屯", "平安岛西", "永兴屯", "永兴", "冰原",
        "水库瀑", "天穹东殿", "天穹", "百米天坑", "瓶鸽溶洞", "水坑岔", "富源山",
        "火山口", "西鲤", "鲤大", "水窟", "大学南", "豫园", "豫园火车站",
        "大角屿", "湾南", "小河湾北", "鲤鱼岸", "绿洞", "椅子圈", "潮湾", "恐龙汀",
        "向林观", "湖湾快速路", "十六机场西", "恶谷", "热带草原领地",
    }
    stn_pts_used: List[Tuple[float, float]] = []
    for st in sorted(
        stns_in,
        key=lambda s: (
            0 if not is_east_of_doowei_border(s["centroid"]["x"], s["centroid"]["z"]) else 1,
            0 if (s.get("name_zh") or "") in MUST_SHOW_STATIONS else 1,
            -len(s.get("exits") or []),
        ),
    ):
        c = st["centroid"]
        sx, sz = float(c["x"]), float(c["z"])
        zh = st.get("name_zh") or st["name"]
        in_east = is_east_of_doowei_border(sx, sz)
        if in_east and zh not in ("十六机场T1", "十六机场T2", "十六机场铁路", "钻石湾", "井村", "桑田"):
            continue
        min_sep = 65.0 if zh in MUST_SHOW_STATIONS else 115.0
        if any(math.hypot(sx - ux, sz - uz) < min_sep for ux, uz in stn_pts_used):
            continue
        stn_pts_used.append((sx, sz))
        modes = set(st.get("active_transport_modes") or [])
        edge = "#0284C7" if "airplane" in modes else ("#9F1239" if "hsr" in modes else "#DC2626")
        lbl = f"{zh}站" if not zh.endswith(("站", "场", "厅", "心", "园", "洞", "岸", "路", "山", "原", "瀑", "殿", "坑", "屯", "岔", "圈", "岛", "屿", "湾", "南", "西", "北", "东", "谷", "地", "窟", "政", "府", "大", "鲤", "汀", "观")) else zh
        specs.append(ce.LabelSpec(
            text=lbl, anchor_x=sx, anchor_z=sz, kind="station",
            priority=93.0 if (not in_east and zh in MUST_SHOW_STATIONS) else (78.0 if not in_east else 55.0),
            fontsize=7.6 if not in_east else 6.6,
            max_leader_px=80.0, custom_color=edge,
            always_place=(not in_east and zh in MUST_SHOW_STATIONS),
        ))

    # 7b. Key State Border Gate Callouts
    for gx, gz, gtxt in BORDER_GATES:
        specs.append(ce.LabelSpec(
            text=gtxt, anchor_x=float(gx), anchor_z=float(gz), kind="border_gate",
            priority=91.0, fontsize=6.7, max_leader_px=95.0, always_place=True,
        ))

    # 7c. Key Sparse Governor Physical Sign Callouts (`实牌: ...`) showing EVERY strategic node the Governor signed!
    KEY_SIGN_CALLOUTS = [
        (-3440, -1445, "实牌(-3659,-1438): 城南快速 | 往鲤湖湾州"),
        (-2354, -1443, "实牌(-2354,-1443): 城南大道 / 鲤湖湾环线快速"),
        (-2185, -1500, "实牌(-2185,-1500): 平安立交 · 鲤湖湾环线快速"),
        (-2209, -942,  "实牌(-2209,-942): 湖湾快速路枢纽"),
        (-3040, -1003, "实牌(-3040,-1003): 冰河拱桥 Glacier Bridge"),
        (-2398, -2613, "实牌(-2398,-2613): 椅子圈 · 城湾大道"),
        (-1463, -2089, "实牌(-1463,-2089): 州府路北口 State Gov Rd"),
        (-1370, -1663, "实牌(-1370,-1663): 北大道 / 东大道(-1264)"),
        (-832,  -2217, "实牌(-832,-2217): 环线快速 60km/h 隧道口"),
        (-476,  -1930, "实牌(-476,-1930): 鲤湖湾环线快速 120km/h"),
        (-186,  -1694, "实牌(-186,-1694): 湖湾快速环线 北 · 往州政府"),
        (-931,  -1542, "实牌(-931,-1542): 环湖路(西/东) Lakeshore Rd"),
        (-548,  -1582, "实牌(-548,-1582): 鲤大路 / 东路 / 西路"),
        (-545,  -1328, "实牌(-545,-1328): 大学南路 S Uni Rd"),
        (-997,  -904,  "实牌(-997,-904): 鲤大南路 / 垦林路 / 豫园立交"),
        (-931,  -880,  "实牌(-931,-880): 湖湾环线快速入口 · 学泽路"),
        (-629,  -492,  "实牌(-629,-492): 学泽路 Xueze Rd 往豫园站"),
        (-1594, -735,  "实牌(-1594,-735): 鲤湖快速路 · 大角屿"),
        (-1645, -433,  "实牌(-1645,-433): 鲤湖快速路 Leewoo Hwy"),
        (-1257, -175,  "实牌(-1257,-175): 湖东路(往豫园·鲤大) / 环线快速"),
        (-1000, -40,   "实牌(-1000,-40): 鲤湖快速路17号 · 十六机场西"),
        (-300,  -1055, "实牌(-300,-1055): 垦林路 · 菇涌桥 Koo Chung"),
    ]
    for sx, sz, stxt in KEY_SIGN_CALLOUTS:
        specs.append(ce.LabelSpec(
            text=stxt, anchor_x=float(sx), anchor_z=float(sz), kind="sign_pin_callout",
            priority=86.0, fontsize=6.4, max_leader_px=115.0,
        ))

    # 7d. Continuous Trunk & Road Labels (EXISTING DIRECT_SIGN vs EXISTING TRUNK_BRIDGED vs modest local PROPOSED)
    # Place strategic repeated labels along the giant 9.7km 鲤湖湾环线快速 & 2.8km 城南大道 & 2.2km 鲤湖快速路 & 1.4km 湖东路!
    seen_rd: Dict[str, List[Tuple[float, float]]] = defaultdict(list)
    named_rds = [
        r for r in roads_in
        if r["name_status"] in ("EXISTING", "PROPOSED")
        and r.get("name_origin") != "RAIL_VIADUCT_EXCLUDED"
    ]
    # Prioritize long Leewoowae trunks first
    named_rds.sort(key=lambda r: (
        0 if not is_east_of_doowei_border((r["bbox"][0] + r["bbox"][3]) / 2.0, (r["bbox"][2] + r["bbox"][5]) / 2.0) else 1,
        0 if r["name_status"] == "EXISTING" else 1,
        -r["length_m"],
    ))
    for r in named_rds:
        b = r["bbox"]
        in_east = is_east_of_doowei_border((b[0] + b[3]) / 2.0, (b[2] + b[5]) / 2.0)
        if in_east and r["name_status"] != "EXISTING":
            continue
        if in_east and r["length_m"] < 140.0:
            continue
        pts = [(float(p[0]), float(p[2])) for p in r["polyline"] if not is_licity_excluded(p[0], p[2])]
        pts_in = rm._clip_polyline_pts_in_bbox(pts, BOX_LW)
        if not pts_in:
            continue
        cands = ce.sample_polyline_candidates(pts_in, max_pts=6)
        if not cands:
            continue
        ax0, az0 = cands[0]
        key = r["name_zh"] or r["name_en"]
        dedup_r = 620.0 if key == "鲤湖湾环线快速" else (550.0 if key in ("城南大道", "鲤湖快速路", "湖东路", "城湾大道") else 340.0)
        if any(math.hypot(ax0 - px, az0 - pz) < dedup_r for px, pz in seen_rd[key]):
            continue
        seen_rd[key].append((ax0, az0))

        orig = r.get("name_origin", "")
        if r["name_status"] == "EXISTING":
            if orig == "TRUNK_BRIDGED":
                kind = "road_bridged"
                txt = f"{r['name_zh']} [贯通]"
            else:
                kind = "road_existing"
                txt = r["name_zh"] or r["name_en"]
            prio = (84.0 if not in_east else 60.0) + min(7.0, math.log1p(r["length_m"]))
            fs = 8.0 if key in ("鲤湖湾环线快速", "城南大道", "鲤湖快速路", "湖东路", "城湾大道") else 7.2
        else:
            # Only label genuine standalone local streets >= 55m inside Leewoowae State, honestly marked `无牌·拟`!
            if r["length_m"] < 55.0:
                continue
            kind = "road_proposed"
            txt = f"无牌·拟:{r['name_zh']}"
            prio = 64.0 + min(4.0, math.log1p(r["length_m"]))
            fs = 6.7

        specs.append(ce.LabelSpec(
            text=txt, anchor_x=ax0, anchor_z=az0, kind=kind,
            priority=prio, fontsize=fs, candidates=cands[1:], max_leader_px=95.0,
        ))

    # 7e. Key station exit badges (grouped cleanly within 45m per station inside Leewoowae State!)
    exits_by_stn: Dict[str, List[Dict[str, Any]]] = defaultdict(list)
    for e in lw_exits:
        exits_by_stn[e["station_name_zh"]].append(e)
    for st_zh, elist in exits_by_stn.items():
        has_lettered = any(e["exit_code"] not in ("MAIN", "ENTRY_2", "ENTRY_3", "ENTRY_4") for e in elist)
        filtered = [e for e in elist if not (has_lettered and e["exit_code"].startswith("ENTRY_"))]
        used = set()
        for i, e in enumerate(filtered):
            if i in used: continue
            grp = [e]; used.add(i)
            ex0, _, ez0 = e["exit_xyz"]
            for k in range(i + 1, len(filtered)):
                if k in used: continue
                if math.hypot(filtered[k]["exit_xyz"][0] - ex0, filtered[k]["exit_xyz"][2] - ez0) <= 55.0:
                    grp.append(filtered[k]); used.add(k)
            codes = sorted({g["exit_code"] for g in grp})
            badge = "/".join(codes[:3]) + ("+" if len(codes) > 3 else "")
            if badge == "MAIN" and len(elist) == 1:
                continue  # station dot already covers single MAIN
            cx = sum(g["exit_xyz"][0] for g in grp) / len(grp)
            cz = sum(g["exit_xyz"][2] for g in grp) / len(grp)
            specs.append(ce.LabelSpec(
                text=f"{rm._format_exit_station_name(st_zh)} {badge}",
                anchor_x=cx, anchor_z=cz, kind="exit",
                priority=73.0 + (4.0 if st_zh in ("平安屯", "州政府", "鲤湖湾州政", "鲤大", "西鲤", "大学南", "豫园火车站", "水库瀑", "永兴屯", "大角屿") else 0.0),
                fontsize=6.2, max_leader_px=78.0,
            ))

    # Create legend BEFORE label placement so we measure its exact pixel bbox for keep-out!
    handles = [
        Line2D([0], [0], color="#F59E0B", lw=3.0, label="高速 / 快速干线 (Expressway)"),
        Line2D([0], [0], color="#0E7490", lw=2.6, label="跨湾桥梁 / 高架 (Bridge / Viaduct)"),
        Line2D([0], [0], color="#334155", lw=2.4, ls="--", label="穿山 / 湖底隧道 (Tunnel)"),
        Line2D([0], [0], color="#94A3B8", lw=2.0, label="无牌立交匝道/支段（不臆造路名）"),
        mpatches.Patch(facecolor="#1E3A8A", edgecolor="#FFFFFF", lw=0.8, label="深蓝实心牌：[现有·实牌] 直接绑定"),
        mpatches.Patch(facecolor="#1D4ED8", edgecolor="#93C5FD", lw=1.1, label="亮蓝框牌：[现有·干线贯通] 稀疏路牌桥接"),
        mpatches.Patch(facecolor="#F0FDFA", edgecolor="#0F766E", lw=1.1, ls="--", label="青绿虚线牌：无牌地方路（待考/拟名）"),
        mpatches.Patch(facecolor="#FFFBEB", edgecolor="#D97706", lw=0.9, label="米黄签：州长实景路牌精确坐标原文"),
        Line2D([0], [0], marker="D", color="w", markerfacecolor="#0284C7", markeredgecolor="#FFFFFF", markersize=6, label="蓝菱形：ClickSigns 跨路实牌"),
        Line2D([0], [0], marker="s", color="w", markerfacecolor="#0D9488", markeredgecolor="#FFFFFF", markersize=6, label="青方块：MTR/JSBlock 龙门架路牌"),
        Line2D([0], [0], marker="^", color="w", markerfacecolor="#D97706", markeredgecolor="#FFFFFF", markersize=6, label="琥珀三角：木质/悬挂路牌"),
        Line2D([0], [0], marker="*", color="w", markerfacecolor="#9333EA", markeredgecolor="#FFFFFF", markersize=9, label="紫星 / 紫虚线：官方法定州界门与州界"),
        mpatches.Patch(facecolor="#E2E8F0", edgecolor="#64748B", hatch="///", lw=1.0, label="灰斜纹区：鲤城界（不含鲤城·图外不计）"),
        Line2D([0], [0], marker="s", color="w", markerfacecolor="#FACC15", markeredgecolor="#713F12", markersize=5.5, label="黄方标：站口出入口 (A1/B1/E1...)"),
    ]
    leg = ax.legend(
        handles=handles, loc="lower left", bbox_to_anchor=(0.012, 0.088),
        frameon=True, facecolor="#FFFFFF", edgecolor="#CBD5E1", framealpha=0.96,
        prop=ce.make_fp(7.0), title="图例 · 鲤湖湾州稀疏路牌贯通图例",
        title_fontproperties=ce.make_fp(8.0, bold=True), borderpad=0.50, labelspacing=0.32,
    )
    leg.set_zorder(12)

    fig.canvas.draw()
    rend = fig.canvas.get_renderer()
    ax_bb = ax.get_window_extent()
    li_bb = li_excl_badge.get_window_extent(renderer=rend)
    ec_bb = east_ctx_badge.get_window_extent(renderer=rend)
    lg_bb = leg.get_window_extent(renderer=rend)
    keep_out_px = [
        (ax_bb.x0, ax_bb.y0, ax_bb.x0 + ax_bb.width * 0.22, ax_bb.y0 + ax_bb.height * 0.085),  # scale bar
        (lg_bb.x0 - 8, lg_bb.y0 - 8, lg_bb.x1 + 8, lg_bb.y1 + 8),                              # exact legend bbox!
        (ax_bb.x1 - ax_bb.width * 0.09, ax_bb.y1 - ax_bb.height * 0.11, ax_bb.x1, ax_bb.y1),   # north arrow
        (li_bb.x0 - 8, li_bb.y0 - 8, li_bb.x1 + 8, li_bb.y1 + 8),
        (ec_bb.x0 - 6, ec_bb.y0 - 6, ec_bb.x1 + 6, ec_bb.y1 + 6),
    ]
    placed, skipped = ce.place_labels_collision_free(ax, specs, dpi=dpi, margin_px=3.8, keep_out_boxes_px=keep_out_px)
    overlaps = ce.verify_zero_overlaps(placed, margin_px=0.0)
    assert overlaps == 0, f"Leewoowae State overlap violation: {overlaps}"

    custom_kinds = {"road_bridged", "sign_pin_callout", "border_gate"}
    ce.draw_placed_labels(ax, [p for p in placed if p.spec.kind not in custom_kinds])
    _draw_custom_badges(ax, [p for p in placed if p.spec.kind in custom_kinds])

    ce.add_north_arrow(ax, loc=(0.955, 0.91))
    ce.add_scale_bar(ax, loc=(0.018, 0.025))

    plt.tight_layout(rect=[0.0, 0.0, 1.0, 0.955], pad=1.0)
    fname = "road_map_zoom_leewoowae_state.png"
    out_png = os.path.join(OUT_DIR, fname)
    fig.savefig(out_png, format="png", dpi=dpi, facecolor="#FFFFFF")
    plt.close(fig)
    shutil.copy2(out_png, os.path.join(BRAIN_DIR, fname))

    by_kind = Counter(p.spec.kind for p in placed)
    print(f"[ZOOM LEEWOOWAE] {os.path.getsize(out_png)/1024:.1f}KB | placed={len(placed)} {dict(by_kind)} | skipped={len(skipped)} | overlaps={overlaps}")
    return {
        "file": out_png,
        "placed": len(placed),
        "by_kind": dict(by_kind),
        "skipped": len(skipped),
        "overlaps": overlaps,
        "ex_direct": ex_direct,
        "ex_bridged": ex_bridged,
        "pr_local": pr_local,
        "un_ramp": un_ramp,
        "phys_signs_in_state": sum(1 for p in phys_anchors if not p["east_side"]),
        "stations_in_state": sum(1 for s in stns_in if not is_east_of_doowei_border(s["centroid"]["x"], s["centroid"]["z"])),
        "exits_in_state": len(lw_exits),
    }


def write_leewoowae_summary_md(
    named_data: Dict[str, Any],
    lw_labels: Dict[str, Any],
    stats: Dict[str, Any],
) -> None:
    roads_lw = []
    for r in rm._filter_corridors_in_bbox(named_data["roads"], BOX_LW):
        b = r["bbox"]
        cx, cz = (b[0] + b[3]) / 2.0, (b[2] + b[5]) / 2.0
        if is_licity_excluded(cx, cz):
            continue
        if is_east_of_doowei_border(cx, cz):
            continue
        if b[5] <= -2740:
            continue
        roads_lw.append(r)

    ex_rds = [r for r in roads_lw if r["name_status"] == "EXISTING"]
    pr_rds = [r for r in roads_lw if r["name_status"] == "PROPOSED"]
    un_rds = [r for r in roads_lw if r.get("name_origin") == "UNMARKED_RAMP_OR_TRUNK"]

    lines: List[str] = []
    lines.append("# 鲤湖湾州（不含鲤城）干线路网、稀疏路牌贯通与边界核定详表")
    lines.append("")
    lines.append(f"- **生成时间 (UTC)**: `{datetime.now(timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ')}` · **100% 纯只读 `.mca` 实景底图 + 全量方块/实体牌匾核查**")
    lines.append("- **后续施工规范提醒 (Repo SOP)**: 本阶段完全只读；若后续阶段在游戏内增补路牌或调整方块，**必须**使用 `frankrailai/cli/mtr_kit.py` 并通过 `python frankrailai/cli/frai.py --prod qa`（确认 `exit 0`）。")
    lines.append(f"- **配套超清图件 (`0` 文字重叠)**: **`road_map_zoom_leewoowae_state.png`**（`X[-3500,-150] Z[-2750,+150]`，1:1 实景地形/水系/建筑/路基底图，严格排除西北鲤城界，已标注 `{stats['placed']}` 处，重叠 `0`）")
    lines.append(f"- **本州核心统计（不含鲤城、不含东界外都会辖地）**: 州内实景路牌 **{stats['phys_signs_in_state']}** 处 · `[现有·实牌]` 直绑 **{stats['ex_direct']}** 段 · `[现有·干线贯通]` 稀疏路牌桥接 **{stats['ex_bridged']}** 段 · 独立无牌地方路（待考/拟名）**{stats['pr_local']}** 段 · 保持无名不臆造的高速匝道/高架支段 **{stats['un_ramp']}** 段 · 州内车站 **{stats['stations_in_state']}** 座 / 物理站口 **{stats['exits_in_state']}** 处。")
    lines.append("")

    lines.append("## 1. 精确边界裁切依据（严格「不含鲤城」）")
    lines.append("")
    lines.append("- **西侧 / 西北侧鲤城界（已灰斜纹遮罩并完全排除）**: `(x < -3480) or (x < -2780 and z < -2350)`，严格排除鲤城 `别墅区 / 别墅区东 / 七一路 / 八一路 / 十一路` 及西侧 `绕城东道 / 龙门大道`，完整保留本州 `冰原 / 冻原自然保护区 / 永兴屯 / 椅子圈`。")
    lines.append("- **东侧 / 东南侧大都会辖地界（已沿 4 座官方州界门绘紫虚线界）**:")
    lines.append("  1. `(-283, 83, -1691)` — 桃源山州界门（`湖湾快速环线`：`欢迎来到鲤湖湾州` ↔ `大都会辖地 · 桃源山`）")
    lines.append("  2. `(-518, 75, -1055)` — 垦林路区(州)界门（`Ahead to Leewoowae 前方鲤湖湾` ↔ `Ahead to Doowei 前方都会辖地`）")
    lines.append("  3. `(-1212, 67, -313)` — 东南连接路州界门（`欢迎来到鲤湖湾州！` ↔ `欢迎来到大都会！`）")
    lines.append("  4. `(-1158, 87, 25)` — 鲤湖快速路超长隧道口州界门（`Welcome to Lihuwan!!!` ↔ `欢迎来到大都会辖地！`）")
    lines.append("")

    lines.append("## 2. 修正前后对比：已消除的干线 `[拟·...]` 幻觉命名清单")
    lines.append("")
    lines.append("| 原误判 `[拟·...]` 名称 | 现已恢复的州长真实路名 | 现场实景路牌依据 |")
    lines.append("|---|---|---|")
    lines.append("| `拟·富源山隧道` / `拟·瓶鸽溶洞西路` / `拟·水坑岔高架` / `拟·水坑岔路` | **`鲤湖湾环线快速` [干线贯通]** | 平安立交 `(-2185,-1500)` ↔ 北山 60km/h `(-832,-2217)` ↔ 120km/h `(-476,-1930)` 闭合环线 |")
    lines.append("| `拟·鲤湖湾西线隧道` / `拟·潮湾大桥` / `拟·向林观坡道` / `拟·小河湾大道` / `拟·豫园北高架` / `拟·豫园东高架` / `拟·垦望高架` | **`鲤湖湾环线快速` [干线贯通]** | 桃源山口 `(-186,-1694)` ↔ 大学南 `(-511,-1044)` ↔ 豫园立交 `(-931,-880)` ↔ 南立交 `(-1247,-165)` ↔ 平安立交 |")
    lines.append("| `拟·永兴屯大桥`（及误绑 `龙门大道` 的北幅） | **`城南大道 / 城南快速` [干线贯通]** | 城南快速西口 `(-3659,71,-1438)` ↔ 1,038m 双幅大桥 ↔ 平安立交 `(-2354,79,-1443)` |")
    lines.append(r"| `拟·水窟高架` / `拟·豫园大桥` / `拟·向林观隧道` / `拟·小河湾隧道` | **`湖东路 (Hudong Rd)` [干线贯通]** | 南立交 ClickSign `(-1257,89,-175)` 明示「`途径: 豫园火车站 \| 终点：鲤鱼大学 \| 湖东路`」 |")
    lines.append("| `拟·大角屿桥` / `拟·湾南大桥` / `拟·鲤鱼西岸隧道` / `拟·绿洞隧道` | **`鲤湖快速路 (Leewoo Highway)` [干线贯通]** | 大角屿 `(-1594,-735)` ↔ 鲤鱼岸 `(-1645,-433)` ↔ 南立交 `(-1281,-159)` ↔ 十六机场西 `(-1000,-40)` |")
    lines.append(r"| `拟·滴星路` / `拟·水坑岔西路` | **`城湾大道 (Urban Bay Ave.)` [干线贯通]** | 椅子圈站官方站口 `(-2398,20,-2613)` `城湾大道 \| Urban Bay Ave.` 沿 16m 大道贯通至水坑岔 |")
    lines.append("| `拟·王龙头步道` | **`学泽路 (Xueze Road)` [干线贯通]** | 豫园 MTR 龙门架 `(-931,74,-880)` ↔ 学泽湖 MTR 龙门架 `(-629,74,-492)` |")
    lines.append("| `拟·平安屯大道` / `拟·平安屯湖底隧道` | **`东大道 / 北大道` [实牌] & `州府路` [干线贯通]** | 平安屯 E3/E4 `(-1370,-1663 / -1264,-1556)` 与州政府 `(-1438,-1906)` |")
    lines.append("| `拟·大学南步道`（及原 `大学南路` 错绑至高架） | **`大学南路` 回归地面，高架回归 `鲤湖湾环线快速`** | `(-545,74,-1328)` `大学南路 S Uni Rd` 与 `(-511,73,-1044)` `鲤湾快速环线` 高程分离 |")
    lines.append("")

    lines.append("## 3. 鲤湖湾州本州 `[现有]` 实牌直绑与稀疏路牌贯通道路总表")
    lines.append("")
    lines.append("| 路名（中 / EN） | 段数 & 总长 | 来源构成（实牌/贯通/顺延） | 标高 `Y` | 坐标跨度 `(X, Z)` | 代表实景路牌依据 |")
    lines.append("|---|---:|---|---:|---|---|")
    by_name: Dict[str, List[Dict[str, Any]]] = defaultdict(list)
    for r in ex_rds:
        by_name[r["display_name"]].append(r)
    for dname, grp in sorted(by_name.items(), key=lambda kv: -sum(x["length_m"] for x in kv[1])):
        tot_l = sum(x["length_m"] for x in grp)
        oc = Counter(x.get("name_origin", "DIRECT_SIGN") for x in grp)
        oc_str = " / ".join(f"{ {'DIRECT_SIGN':'实牌','TRUNK_BRIDGED':'贯通','CORRIDOR_PROPAGATED':'顺延'}.get(k,k)}×{v}" for k, v in oc.items())
        x0 = min(x["bbox"][0] for x in grp); x1 = max(x["bbox"][3] for x in grp)
        z0 = min(x["bbox"][2] for x in grp); z1 = max(x["bbox"][5] for x in grp)
        y0 = min(x["y_min"] for x in grp); y1 = max(x["y_max"] for x in grp)
        ev_cands = []
        gcx, gcz = (x0 + x1) / 2.0, (z0 + z1) / 2.0
        for x in grp:
            for ev in x.get("sign_evidence") or []:
                ev_cands.append((math.hypot(ev["x"] - gcx, ev["z"] - gcz), ev))
        if ev_cands:
            e0 = min(ev_cands, key=lambda t: t[0])[1]
            raw = (e0.get("raw_text") or "").replace("|", "¦").replace("\n", " ")[:48]
            ev_str = f"`({e0['x']},{e0['y']},{e0['z']})` `{e0['block_id']}` · `{raw}`"
        else:
            ev_str = "—"
        lines.append(f"| **{dname}** | {len(grp)}段 / {tot_l:.0f}m | {oc_str} | `{y0}..{y1}` | `X[{x0},{x1}] Z[{z0},{z1}]` | {ev_str} |")
    lines.append("")

    lines.append(f"## 4. 仅存的无牌独立地方街巷（`[无牌待考 / 拟命名]`，共 {len(pr_rds)} 段）")
    lines.append("")
    lines.append("> 注：州内另有 **" + str(len(un_rds)) + "** 段无牌高速匝道/跨线支段保留为无名拓扑几何，**绝不强行编造 `[拟·...]` 路名**。")
    lines.append("")
    lines.append("| 待考拟名（中 / EN） | 编号 | 长度 & 宽度 | 路形 | 坐标跨度 `(X, Z)` | 说明 |")
    lines.append("|---|---|---:|---|---|---|")
    for r in sorted(pr_rds, key=lambda x: -x["length_m"]):
        b = r["bbox"]
        lines.append(f"| `无牌·拟:` **{r['display_name']}** | `{r['road_id']}` | {r['length_m']:.0f}m / {r['width_mean_m']:.1f}m | `{r['geometry_type']}` | `X[{b[0]},{b[3]}] Z[{b[2]},{b[5]}]` | {r['naming_basis']} |")
    lines.append("")

    out_md = os.path.join(OUT_DIR, "leewoowae_state_summary.md")
    with open(out_md, "w", encoding="utf-8") as f:
        f.write("\n".join(lines))
    print(f"Wrote {out_md} ({len(lines)} lines)")


def main() -> None:
    print("Loading Leewoowae 1-block basemap, fused road network & deep sign audit...")
    bm_rgb, bm_bbox = build_masked_leewoowae_basemap(BASEMAP_NPZ)
    with open(NAMED_JSON, encoding="utf-8") as f:
        named_data = json.load(f)
    with open(LW_LABELS_JSON, encoding="utf-8") as f:
        lw_labels = json.load(f)
    with open(TRANSIT_JSON, encoding="utf-8") as f:
        transit_data = json.load(f)

    transit_lines = rm.build_transit_lines(transit_data)
    stats = render_leewoowae_map(bm_rgb, bm_bbox, named_data, lw_labels, transit_data, transit_lines)
    write_leewoowae_summary_md(named_data, lw_labels, stats)
    print("Done! Leewoowae State zoom map & summary ready.")


if __name__ == "__main__":
    main()
