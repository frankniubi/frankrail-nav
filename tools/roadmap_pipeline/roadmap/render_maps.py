#!/usr/bin/env python3
"""
FrankRail Phase 1 Cartographic Atlas Renderer.

Generates:
  - work/nav_recon/roadmap/road_map.svg                     (Crisp vector master overview)
  - work/nav_recon/roadmap/road_map_overview.png            (High-res full-server overview)
  - work/nav_recon/roadmap/road_map_region_01_licity.png
  - work/nav_recon/roadmap/road_map_region_02_doowei_iven.png
  - work/nav_recon/roadmap/road_map_region_03_leewoowae_yongshin.png
  - work/nav_recon/roadmap/road_map_region_04_city3_broville.png
  - work/nav_recon/roadmap/road_map_region_05_sinwoo_feein.png
  - work/nav_recon/roadmap/road_map_region_06_city1_city2.png
  - work/nav_recon/roadmap/road_map_region_07_doondee_west.png
  - work/nav_recon/roadmap/road_map_region_08_doondee_east_gia.png

And copies all rendered PNGs to the agent brain directory for Swarm UI inspection.
"""

from __future__ import annotations

import json
import math
import os
import shutil
import sys
from collections import defaultdict
from typing import Any, Dict, List, Optional, Sequence, Tuple

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
import matplotlib.patches as mpatches
from matplotlib.collections import LineCollection
import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import carto_engine as ce

NAMED_JSON = "work/nav_recon/roadmap/road_network_named.json"
TRANSIT_JSON = "work/nav_recon/signs_transit/transit_exits.json"
OUT_DIR = "work/nav_recon/roadmap"
BRAIN_DIR = r"C:\Users\frankniubi\.gemini\antigravity-cli\brain\b4d1fa0a-94a5-4333-b656-58d79833fbdc"


# Map raw archetype_id from roads_raw.json -> carto_engine style key
ARCH_MAP = {
    "automobility_highway": "highway",
    "urban_marked_avenue": "arterial",
    "historic_masonry_street": "street",
    "bridge_viaduct": "bridge",
    "road_tunnel_underpass": "tunnel",
    "ramp_sloped_hill": "ramp",
    "froglight_promenade": "froglight",
    "pedestrian_footpath_plaza": "pedestrian",
    "boat_canal_iceway": "canal",
}


# Eight carefully framed zoomed regional detail maps covering all major cities/clusters
REGIONS: List[Dict[str, Any]] = [
    {
        "code": "R1",
        "slug": "01_licity",
        "title": "分区详图 R1 · 鲤城核心区 (Li City Core)",
        "subtitle": "鲤城 · 铁堂 · 斗星公园北 · 别墅区 · 广场前地 · 特洛伊 · 三岛山 · 龙门大道 / 八一路 / 六一路",
        "bbox": (-4380, -6400, -2350, -2480),
        "figsize": (16.5, 22.0),
        "dpi": 170,
        "max_road_labels": 78,
        "max_station_labels": 36,
        "max_exit_labels": 48,
    },
    {
        "code": "R2",
        "slug": "02_doowei_iven",
        "title": "分区详图 R2 · 都会区与十六机场 (Greater Politan & Iven Airport)",
        "subtitle": "十六机场 · 钻石湾 · 树园 · 都会中心 · 通南大道 · 桃源山 · 南中心 · 井行支路 / 鲤湖快速路",
        "bbox": (-1720, -1820, 1120, 420),
        "figsize": (20.0, 16.2),
        "dpi": 175,
        "max_road_labels": 92,
        "max_station_labels": 40,
        "max_exit_labels": 55,
    },
    {
        "code": "R3",
        "slug": "03_leewoowae_yongshin",
        "title": "分区详图 R3 · 鲤湖湾州 · 永兴屯 · 富源山 (Leewoowae State & Yongshincun)",
        "subtitle": "平安屯 · 鲤湖湾州政 · 永兴屯 · 鲤湖地心城 · 水库瀑 · 富源山 · 鲤大 · 城南大道 / 鲤湖湾环线快速",
        "bbox": (-3400, -2680, -320, -120),
        "figsize": (20.0, 16.5),
        "dpi": 175,
        "max_road_labels": 68,
        "max_station_labels": 34,
        "max_exit_labels": 46,
    },
    {
        "code": "R4",
        "slug": "04_city3_broville",
        "title": "分区详图 R4 · 第三城 (Broville) · 沙城 · 鼓浪屿 · 航天湾北",
        "subtitle": "沙城 · 冲扇 · 鼓浪屿 · 航天湾北 · 南方廷 · 好爆污 · 海鷟路 · 古城快速路 / 北城快速路 / Bro St / Avista Blvd",
        "bbox": (-1620, -5960, 2020, -4420),
        "figsize": (22.0, 13.0),
        "dpi": 175,
        "max_road_labels": 86,
        "max_station_labels": 36,
        "max_exit_labels": 52,
    },
    {
        "code": "R5",
        "slug": "05_sinwoo_feein",
        "title": "分区详图 R5 · 海鷟路 · 心湖 (Sinwoo) · 光福 · 岩山原 · 飞行游场",
        "subtitle": "海鷟路 · 行胜桥 · 坝防山步 · 心湖 (Sinwoo) · 光福 · 梅友机场 · 岩山原 · 飞行游场 · 岩形礁",
        "bbox": (1520, -6460, 4380, -3780),
        "figsize": (19.0, 17.5),
        "dpi": 175,
        "max_road_labels": 68,
        "max_station_labels": 34,
        "max_exit_labels": 48,
        "legend_loc": "upper left",
    },
    {
        "code": "R6",
        "slug": "06_city1_city2",
        "title": "分区详图 R6 · 第一城与第二城 (City One & City Two · World Temple)",
        "subtitle": "第一城 · 第一城中 · 世纪大道 · 双塔大道 · 蜘蛛街 · 世界塔 · 中梃街 · 第二城 · 北港路 · 后城大道",
        "bbox": (1120, -2880, 3960, -740),
        "figsize": (20.0, 15.8),
        "dpi": 175,
        "max_road_labels": 76,
        "max_station_labels": 38,
        "max_exit_labels": 48,
    },
    {
        "code": "R7",
        "slug": "07_doondee_west",
        "title": "分区详图 R7 · 铜钿城西 · 铜钿水 · 联合中心 · 灰地 (Doondee City West)",
        "subtitle": "铜钿水 · 火车铜钿城 · 铜钿灰地 · 联合中心 · 公园大道 · 弥敦道 · 春域大道 · 市场街 / 庭街 / 桥街",
        "bbox": (3850, -10560, 8480, -7520),
        "figsize": (21.0, 15.2),
        "dpi": 170,
        "max_road_labels": 84,
        "max_station_labels": 38,
        "max_exit_labels": 46,
    },
    {
        "code": "R8",
        "slug": "08_doondee_east_gia",
        "title": "分区详图 R8 · 铜钿城东 · 道生 · 册那河湾 · 碧坪国际机场 (Doondee East & GIA)",
        "subtitle": "道生 · 道生大桥道 · 东西高架 · 册那河湾 · 铜钿东 · 碧坪国际机场 (GIA) · 长段公园 · 滨空大道",
        "bbox": (8340, -11180, 12360, -7140),
        "figsize": (18.5, 18.0),
        "dpi": 170,
        "max_road_labels": 78,
        "max_station_labels": 34,
        "max_exit_labels": 44,
        "legend_loc": "upper left",
    },
    {
        "code": "R9",
        "slug": "09_licity_airport_beihai",
        "title": "分区详图 R9 · 鲤城国际机场 · 北海 · 自贸港 (Li City Airport, Beihai & FTZ)",
        "subtitle": "C02 全区 109.87 km · 上图 R9a：鲤城机场 T1/T2/S1/S2 · 北海 · 北境 · 若水 ｜ 下图 R9b：自贸港 · 保税区 · 龙门寨",
        "bbox": (-6300, -9050, -2050, -6380),
        "sub_panels": [
            {
                "code": "R9a",
                "title": "R9a · 鲤城国际机场 · 北海 · 北境 · 若水 (Li City Airport & Beihai)",
                "subtitle": "鲤城机场 T1/T2/S1/S2 · 北海 · 北境 · 若水 · 东沼 · 西沼 · 桃林谷 · 北海滨海路 / 鲤城机场北快线",
                "bbox": (-6300, -9050, -2050, -6380),
                "max_road_labels": 58,
                "max_station_labels": 22,
                "max_exit_labels": 34,
                "legend_loc": "lower left",
            },
            {
                "code": "R9b",
                "title": "R9b · 自贸港 · 保税区 · 龙门寨 (Free Trade Port & LongMen Village)",
                "subtitle": "自贸港 · 保税区 · 龙门寨 · 城湾大道 / 滨海大道 / 海角路 / 绕城东道 / 城南大道",
                "bbox": (-6420, -3420, -3750, -820),
                "max_road_labels": 36,
                "max_station_labels": 14,
                "max_exit_labels": 22,
                "legend_loc": "lower left",
            },
        ],
        "figsize": (20.5, 22.0),
        "dpi": 168,
        "max_road_labels": 68,
        "max_station_labels": 24,
        "max_exit_labels": 36,
    },
]

# Clean natural station names for yellow exit badges (NEVER blindly slice mid-word!)
EXIT_STATION_ABBR: Dict[str, str] = {
    "特洛伊角斗场": "特洛伊",
    "十六机场空港": "十六机场",
    "十六机场一号航站楼": "十六机场T1",
    "碧坪国际机场": "碧坪机场",
    "碧坪国际机场T2": "碧坪机场T2",
    "碧坪国际机场T3": "碧坪机场T3",
    "碧坪國際機場": "碧坪机场",
    "鲤城机场1号航站楼": "鲤城机场T1",
    "鲤城机场2号航站楼": "鲤城机场T2",
    "鲤城机场1号卫星厅": "鲤城机场S1",
    "鲤城机场2号卫星厅": "鲤城机场S2",
    "小火煲饭国际公共大学": "公共大学",
    "市第二人民医院": "第二医院",
    "大祭·绿宝石交易所": "大祭交易所",
    "怡鸑教大教堂": "怡鸑教堂",
    "体育馆·中心铁路": "体育馆",
    "穿山·北国冰原": "北国冰原",
    "红河谷自然公园": "红河谷",
    "冻原自然保护区": "冻原保护区",
    "梅友机场交运": "梅友交运",
    "树园飞车中心": "树园飞车",
    "东城邻里中心": "东城邻里",
    "北城邻里中心": "北城邻里",
    "热带草原领地": "热带草原",
    "水浸谷·都会": "水浸谷",
    "东西高架东": "东西高架",
    "理桥购物中心": "理桥购物",
    "樘顾国立博物馆": "樘顾博物馆",
    "鲤湖湾州政": "鲤湖湾州政",
    "斗星公园北": "斗星公园北",
    "鲤城火车站": "鲤城火车站",
    "鲤城车厂": "鲤城车厂",
    "橄榄球场北": "橄榄球场北",
    "东城轻铁中心": "东城轻铁",
    "航站楼3·地铁": "航站楼3",
    "机场航站楼1": "机场T1",
    "机场航站楼2": "机场T2",
    "南中心机场": "南中心机场",
    "平安屯枢纽": "平安屯",
    "州政府火车站": "州政府站",
    "城中車站": "城中车站",
    "暢春園": "畅春园",
    "鄉關": "乡关",
    "梅友機場": "梅友机场",
    "世界塔出入口": "世界塔",
    "艇仔·奧體": "艇仔奥体",
}


def _format_exit_station_name(st_zh: str) -> str:
    """Return full station name (up to 5 chars) or clean natural whole-word abbreviation."""
    s = (st_zh or "").strip()
    if s in EXIT_STATION_ABBR:
        return EXIT_STATION_ABBR[s]
    if len(s) <= 5:
        return s
    # Fallback: strip trailing generic suffix without ever slicing mid-word
    for suf in ("国际机场", "火车站", "中心", "公园", "广场", "航站楼", "卫星厅", "保护区"):
        if s.endswith(suf) and len(s) - len(suf) >= 2:
            return s[:-len(suf)]
    return s


def _bbox_intersects(a: Tuple[float, float, float, float], b: Tuple[float, float, float, float]) -> bool:
    return not (a[2] < b[0] or b[2] < a[0] or a[3] < b[1] or b[3] < a[1])


def _simplify_2d(pts: Sequence[Sequence[float]], tol: float = 2.0) -> List[Tuple[float, float]]:
    """Fast distance-decimation keeping endpoints for crisp lightweight SVG/PNG drawing."""
    if len(pts) <= 2:
        return [(float(p[0]), float(p[2])) for p in pts]
    out = [(float(pts[0][0]), float(pts[0][2]))]
    lx, lz = out[0]
    for p in pts[1:-1]:
        x, z = float(p[0]), float(p[2])
        if abs(x - lx) + abs(z - lz) >= tol:
            out.append((x, z))
            lx, lz = x, z
    ex, ez = float(pts[-1][0]), float(pts[-1][2])
    if (ex, ez) != out[-1]:
        out.append((ex, ez))
    return out


def _road_style_key(r: Dict[str, Any]) -> str:
    geom = r.get("geometry_type", "")
    if geom == "bridge":
        return "bridge"
    if geom == "elevated_viaduct":
        return "viaduct"
    if geom in ("road_tunnel", "underwater_glass_tunnel", "underpass"):
        return "tunnel"
    if geom == "ramp_sloped_hill":
        return "ramp"
    if geom == "narrow_alley":
        return "local"
    return ARCH_MAP.get(r.get("archetype", ""), "street")


def build_transit_lines(transit_data: Dict[str, Any]) -> Dict[str, List[Tuple[List[Tuple[float, float]], str]]]:
    """Build station-to-station polylines grouped by nav_mode ('metro','hsr','airplane','boat','bus','cablecar')."""
    stn_xy: Dict[int, Tuple[float, float]] = {}
    for st in transit_data.get("stations", []):
        c = st.get("centroid") or {}
        if "x" in c and "z" in c:
            stn_xy[int(st["station_id"])] = (float(c["x"]), float(c["z"]))

    by_mode: Dict[str, List[Tuple[List[Tuple[float, float]], str]]] = defaultdict(list)
    seen_pairs: Dict[str, set] = defaultdict(set)

    for rt in transit_data.get("routes", []):
        if rt.get("hidden") or rt.get("is_test_route") or not rt.get("is_active"):
            continue
        mode = rt.get("nav_mode", "metro")
        if mode == "light_rail":
            mode = "metro"
        col = rt.get("color_hex") or ce.TRANSIT_STYLES.get(mode, {}).get("color", "#2563EB")
        stops = rt.get("stops") or []
        coords: List[Tuple[float, float]] = []
        for sp in stops:
            sid = sp.get("station_id")
            if sid in stn_xy:
                pt = stn_xy[sid]
                if not coords or coords[-1] != pt:
                    coords.append(pt)
        if len(coords) >= 2:
            # Deduplicate identical reverse-direction segments to keep SVG crisp
            seg_pts: List[Tuple[float, float]] = []
            for i in range(len(coords) - 1):
                a, b = coords[i], coords[i + 1]
                key = (a, b) if a < b else (b, a)
                if key not in seen_pairs[mode]:
                    seen_pairs[mode].add(key)
                    by_mode[mode].append(([a, b], col))
    return by_mode


def draw_transit_overlay(
    ax: plt.Axes,
    transit_lines: Dict[str, List[Tuple[List[Tuple[float, float]], str]]],
    bbox: Tuple[float, float, float, float],
    is_overview: bool = False,
) -> List[str]:
    """Draw MTR Metro/HSR/Airplane/Bus/Boat overlays cleanly underneath roads."""
    modes_drawn: List[str] = []
    mode_order = ["airplane", "boat", "metro", "bus", "hsr"]
    for mode in mode_order:
        items = transit_lines.get(mode, [])
        if not items:
            continue
        st = ce.TRANSIT_STYLES.get(mode, ce.TRANSIT_STYLES["metro"])
        segs = []
        cols = []
        for pts, col in items:
            xs = [p[0] for p in pts]
            zs = [p[1] for p in pts]
            if not _bbox_intersects((min(xs), min(zs), max(xs), max(zs)), bbox):
                continue
            segs.append(pts)
            # On overview use crisp mode palette so Metro vs HSR vs Air pops cleanly; on region detail use actual route hex for metro!
            if mode == "metro" and not is_overview:
                cols.append(col)
            else:
                cols.append(st["color"])
        if not segs:
            continue
        modes_drawn.append(mode)
        lw = st["lw"] * (0.95 if is_overview else 1.25)
        alpha = st["alpha"] * (0.85 if is_overview else 0.72)
        if mode == "hsr":
            # Double-rail HSR casing
            lc_bg = LineCollection(segs, colors="#FFFFFF", linewidths=lw + 1.4, linestyles="-", alpha=alpha * 0.85, zorder=st["z"] - 0.05)
            ax.add_collection(lc_bg)
            lc = LineCollection(segs, colors=st["color"], linewidths=lw, linestyles="-", alpha=alpha, zorder=st["z"])
            ax.add_collection(lc)
            lc_dash = LineCollection(segs, colors="#FFFFFF", linewidths=lw * 0.45, linestyles=(0, (4, 4)), alpha=0.85, zorder=st["z"] + 0.03)
            ax.add_collection(lc_dash)
        else:
            lc = LineCollection(segs, colors=cols, linewidths=lw, linestyles=st["ls"], alpha=alpha, zorder=st["z"], capstyle="round")
            ax.add_collection(lc)
    return modes_drawn


def _short_road_label(r: Dict[str, Any], include_en: bool = False) -> str:
    nz = (r.get("name_zh") or "").strip()
    ne = (r.get("name_en") or "").strip()
    is_prop = r["name_status"] == "PROPOSED"
    prefix = "拟·" if is_prop else ""
    if nz and ne and include_en and len(nz) <= 7 and len(ne) <= 18 and not is_prop:
        return f"{nz}\n{ne}"
    base = nz or ne
    if len(base) > 16:
        base = base[:15] + "…"
    return f"{prefix}{base}"


def _filter_corridors_in_bbox(roads: List[Dict[str, Any]], bbox: Tuple[float, float, float, float]) -> List[Dict[str, Any]]:
    out = []
    for r in roads:
        b = r["bbox"]
        if _bbox_intersects((b[0], b[2], b[3], b[5]), bbox):
            out.append(r)
    return out


def _clip_polyline_pts_in_bbox(pts: List[Tuple[float, float]], bbox: Tuple[float, float, float, float]) -> List[Tuple[float, float]]:
    x0, z0, x1, z1 = bbox
    margin_x = (x1 - x0) * 0.04
    margin_z = (z1 - z0) * 0.04
    return [(x, z) for (x, z) in pts if (x0 + margin_x <= x <= x1 - margin_x and z0 + margin_z <= z <= z1 - margin_z)]


# ---------------------------------------------------------------------------
# Render Full-Server Master Overview (both SVG + PNG)
# ---------------------------------------------------------------------------
def render_overview(
    named_data: Dict[str, Any],
    transit_data: Dict[str, Any],
    transit_lines: Dict[str, List[Tuple[List[Tuple[float, float]], str]]],
) -> Dict[str, Any]:
    ce.configure_matplotlib()
    roads = named_data["roads"]
    sm = named_data["metadata"]["summary"]

    # Frame the full developed world tightly (trimming empty deep ocean far north/south)
    bbox = (-6600, -12600, 13700, 4900)
    xmin, zmin, xmax, zmax = bbox

    fig, ax = plt.subplots(figsize=(24.0, 20.5), dpi=165)
    fig.patch.set_facecolor("#FFFFFF")

    title = "FrankRail 全服道路与综合交通总图 (Full-Server Road & Transit Atlas)"
    subtitle = (
        f"总里程 {sm['km_total']:.1f} km（{sm['corridors_total']:,} 条连续走廊） · "
        f"现有路名 {sm['unique_existing_road_names']} 个（深蓝实心） · "
        f"拟命名 {sm['unique_proposed_road_names']} 个（青绿虚线） · "
        f"吸附物理站口 {sm['physical_exits_snapped']:,} 处 · 含地铁/高铁/航空/公交/轮渡叠层"
    )
    ce.style_map_axes(ax, xmin, xmax, zmin, zmax, title, subtitle)

    # 1. Transit overlays (Metro, HSR, Airplane, Boat, Bus)
    modes_drawn = draw_transit_overlay(ax, transit_lines, bbox, is_overview=True)

    # 2. Road layers (decimate slightly for snappy crisp SVG, draw all corridors >= 25m or named)
    draw_list = []
    arches_seen = set()
    for r in roads:
        if r["name_status"] == "MINOR_UNLISTED" and r["length_m"] < 45.0:
            continue
        pts = _simplify_2d(r["polyline"], tol=10.0)
        if len(pts) < 2:
            continue
        ak = _road_style_key(r)
        arches_seen.add(ak)
        draw_list.append({"points": pts, "archetype": ak})
    ce.draw_roads_layer(ax, draw_list, base_lw=0.85)

    # 3. Region index frames R1..R9 (dashed steel-blue boxes with corner tags)
    keep_out_px: List[Tuple[float, float, float, float]] = []
    fig.canvas.draw()
    trans = ax.transData
    for reg in REGIONS:
        boxes_to_draw = [(sp["code"], sp["bbox"]) for sp in reg["sub_panels"]] if "sub_panels" in reg else [(reg["code"], reg["bbox"])]
        for code, (rx0, rz0, rx1, rz1) in boxes_to_draw:
            rect = mpatches.Rectangle(
                (rx0, rz0), rx1 - rx0, rz1 - rz0,
                facecolor="none", edgecolor="#2563EB", linewidth=1.35, linestyle=(0, (6, 4)), alpha=0.72, zorder=6.5,
            )
            ax.add_patch(rect)
            ax.text(
                rx0 + 90, rz0 + 130, f"{code}",
                fontproperties=ce.make_fp(9.0, bold=True),
                color="#FFFFFF", ha="left", va="top", zorder=7.5,
                bbox=dict(boxstyle="round,pad=0.22", facecolor="#2563EB", edgecolor="#1E40AF", lw=0.8, alpha=0.90),
            )

    # 4. Plot active station dots (subtle so major roads & hubs stay hero)
    hsr_x, hsr_z, air_x, air_z, met_x, met_z = [], [], [], [], [], []
    major_hubs: List[Dict[str, Any]] = []
    for st in transit_data.get("stations", []):
        if not st.get("is_active"):
            continue
        c = st.get("centroid") or {}
        if "x" not in c or "z" not in c:
            continue
        sx, sz = float(c["x"]), float(c["z"])
        modes = set(st.get("active_transport_modes") or [])
        if "airplane" in modes:
            air_x.append(sx); air_z.append(sz)
        elif "hsr" in modes:
            hsr_x.append(sx); hsr_z.append(sz)
        else:
            met_x.append(sx); met_z.append(sz)
        # Pick major multi-route hubs for overview callouts
        rcnt = len(st.get("serving_routes") or [])
        if rcnt >= 6 or ("airplane" in modes and "T2" not in st["name"] and "T3" not in st["name"]) or any(
            k == (st.get("name_zh") or "") for k in (
                "鲤城", "树园", "都会中心", "十六机场空港", "心湖", "好爆污", "航天湾北",
                "飞行游场", "世界塔", "第一城中", "平安屯", "永兴屯", "富源山",
                "铜钿水", "铜钿城", "铜钿灰地", "道生", "铜钿东", "碧坪国际机场",
                "联邦废墟", "黑森林", "北海", "鲤城机场", "春域镇",
            )
        ):
            major_hubs.append(st)

    ax.scatter(met_x, met_z, s=7, c="#FFFFFF", edgecolors="#2563EB", linewidths=0.65, zorder=5.8, alpha=0.82)
    ax.scatter(hsr_x, hsr_z, s=20, c="#FFFFFF", edgecolors="#9F1239", linewidths=1.1, zorder=6.0, alpha=0.92)
    ax.scatter(air_x, air_z, s=36, marker="^", c="#0284C7", edgecolors="#FFFFFF", linewidths=0.8, zorder=6.2, alpha=0.95)

    # 5. Build collision-free overview labels:
    #    - 8 major city/region titles
    #    - ~26 major hub stations
    #    - ~42 major intercity trunk highways / boulevards (both EXISTING and PROPOSED!)
    specs: List[ce.LabelSpec] = []

    city_titles = [
        ("R1 鲤城区 (Li City)", -3450, -4300),
        ("R9a 鲤城国际机场 · 北海", -4800, -8100),
        ("R9b 自贸港 · 龙门寨", -5200, -2400),
        ("R2 都会区 · 十六机场", -300, -520),
        ("R3 鲤湖湾州 · 永兴屯 · 富源山", -1850, -1450),
        ("R4 第三城 (Broville)", 950, -5180),
        ("R5 心湖 (Sinwoo) · 飞行游场", 3000, -4550),
        ("R6 第一城 · 第二城", 2550, -1750),
        ("R7 铜钿城西 · 灰地", 6150, -9050),
        ("R8 铜钿城东 · 碧坪机场", 10450, -9200),
        ("南部疆域 (黑森林 · 联邦废墟)", -150, 3250),
    ]
    for lbl, cx, cz in city_titles:
        specs.append(ce.LabelSpec(text=lbl, anchor_x=cx, anchor_z=cz, kind="region", priority=100.0, fontsize=9.8, max_leader_px=65.0))

    # Deduplicate close hub stations on overview
    hub_pts_used: List[Tuple[float, float]] = []
    for st in sorted(major_hubs, key=lambda s: -len(s.get("serving_routes") or [])):
        c = st["centroid"]
        sx, sz = float(c["x"]), float(c["z"])
        if any(math.hypot(sx - ux, sz - uz) < 420.0 for ux, uz in hub_pts_used):
            continue
        hub_pts_used.append((sx, sz))
        zh = st.get("name_zh") or st["name"]
        modes = set(st.get("active_transport_modes") or [])
        edge = "#0284C7" if "airplane" in modes else ("#9F1239" if "hsr" in modes else "#2563EB")
        specs.append(ce.LabelSpec(
            text=zh, anchor_x=sx, anchor_z=sz, kind="station",
            priority=75.0 + min(15.0, len(st.get("serving_routes") or [])),
            fontsize=7.8, max_leader_px=80.0, custom_color=edge,
        ))

    # Major trunk roads for overview: balance ~38 EXISTING + ~18 major PROPOSED intercity arterials!
    seen_overview_names: Dict[str, List[Tuple[float, float]]] = defaultdict(list)
    ex_trunks = [r for r in roads if r["name_status"] == "EXISTING" and (r["length_m"] >= 260.0 or r["name_zh"] in (
        "龙门大道", "通南大道", "古城快速路", "北城快速路", "东线高速", "鲤湖快速路",
        "鲤湖湾环线快速", "湖湾快速路", "城南大道", "铜钿水大道", "道生大桥道",
        "心湖桥湾路", "海鷟路", "桃深潭道", "八一路", "灰地大道", "春域大道",
        "东西高架", "世纪大道", "中梃街",
    ))]
    pr_trunks = [r for r in roads if r["name_status"] == "PROPOSED" and (r["length_m"] >= 340.0 or r["name_zh"] in (
        "北海滨海路", "鲤城机场北快线", "鲤城机场北滨大道", "鲤城机场航站楼高架", "富源山隧道",
        "东山跨海高架", "铜钿水南线公路", "铜钿城站前大道", "册那河畔大道",
        "南澳长滩大道", "联邦废墟主街", "飞行游场东通道", "沙城绿洲街", "灰地滨水大道",
        "三岛山大道", "潮湾大桥", "鲤湖湾西线隧道",
    ))]
    ex_trunks.sort(key=lambda r: -r["length_m"] * (1.8 if r["archetype"] in ("automobility_highway", "bridge_viaduct", "road_tunnel_underpass") else 1.0))
    pr_trunks.sort(key=lambda r: -r["length_m"] * (1.8 if r["archetype"] in ("automobility_highway", "bridge_viaduct", "road_tunnel_underpass") else 1.0))

    def _add_ov(rlist: List[Dict[str, Any]], cap: int, kind: str, base_prio: float) -> None:
        cnt = 0
        for r in rlist:
            if cnt >= cap:
                break
            pts = _simplify_2d(r["polyline"], tol=15.0)
            cands = ce.sample_polyline_candidates(pts, max_pts=5)
            if not cands:
                continue
            ax0, az0 = cands[0]
            key = r["name_zh"] or r["name_en"]
            if any(math.hypot(ax0 - px, az0 - pz) < 1600.0 for px, pz in seen_overview_names[key]):
                continue
            seen_overview_names[key].append((ax0, az0))
            prio = base_prio + min(12.0, r["length_m"] / 400.0)
            specs.append(ce.LabelSpec(
                text=_short_road_label(r, include_en=False),
                anchor_x=ax0, anchor_z=az0,
                kind=kind, priority=prio, fontsize=7.6,
                candidates=cands[1:], max_leader_px=85.0,
            ))
            cnt += 1

    _add_ov(ex_trunks, 38, "road_existing", 62.0)
    _add_ov(pr_trunks, 18, "road_proposed", 56.0)

    # Reserve bottom-left & bottom-right corners for scale bar & legend
    ax_bb = ax.get_window_extent()
    keep_out_px.append((ax_bb.x0, ax_bb.y0, ax_bb.x0 + ax_bb.width * 0.24, ax_bb.y0 + ax_bb.height * 0.12))
    keep_out_px.append((ax_bb.x1 - ax_bb.width * 0.28, ax_bb.y0, ax_bb.x1, ax_bb.y0 + ax_bb.height * 0.34))
    keep_out_px.append((ax_bb.x1 - ax_bb.width * 0.10, ax_bb.y1 - ax_bb.height * 0.12, ax_bb.x1, ax_bb.y1))

    placed, skipped = ce.place_labels_collision_free(ax, specs, dpi=165, margin_px=4.5, keep_out_boxes_px=keep_out_px)
    overlaps = ce.verify_zero_overlaps(placed, margin_px=0.0)
    assert overlaps == 0, f"Overview overlap violation: {overlaps}"
    ce.draw_placed_labels(ax, placed)

    # 6. Chrome: North arrow, scale bar, comprehensive legend
    ce.add_north_arrow(ax, loc=(0.96, 0.91))
    ce.add_scale_bar(ax, loc=(0.02, 0.035))

    legend_arches = [a for a in ["highway", "arterial", "bridge", "tunnel", "ramp", "street", "froglight", "pedestrian", "canal"] if a in arches_seen]
    handles = ce.build_legend_handles(modes_drawn, legend_arches, show_exits=True)
    handles.append(mpatches.Patch(facecolor="none", edgecolor="#2563EB", lw=1.3, ls="--", label="蓝虚框 R1–R9：分区高清放大详图范围"))
    leg = ax.legend(
        handles=handles,
        loc="lower right",
        frameon=True,
        facecolor="#FFFFFF",
        edgecolor="#CBD5E1",
        framealpha=0.95,
        prop=ce.make_fp(8.0),
        title="图例 · Legend",
        title_fontproperties=ce.make_fp(9.0, bold=True),
        ncol=1,
        borderpad=0.7,
        labelspacing=0.45,
    )
    leg.set_zorder(12)

    plt.tight_layout(rect=[0.0, 0.0, 1.0, 0.955], pad=1.2)
    svg_path = os.path.join(OUT_DIR, "road_map.svg")
    png_path = os.path.join(OUT_DIR, "road_map_overview.png")
    fig.savefig(svg_path, format="svg", facecolor="#FFFFFF")
    fig.savefig(png_path, format="png", dpi=165, facecolor="#FFFFFF")
    plt.close(fig)

    os.makedirs(BRAIN_DIR, exist_ok=True)
    shutil.copy2(png_path, os.path.join(BRAIN_DIR, "road_map_overview.png"))

    stats = {
        "file": png_path,
        "svg": svg_path,
        "placed_labels": len(placed),
        "skipped_labels": len(skipped),
        "overlaps": overlaps,
        "png_kb": round(os.path.getsize(png_path) / 1024, 1),
        "svg_kb": round(os.path.getsize(svg_path) / 1024, 1),
    }
    print(f"[OVERVIEW] PNG={stats['png_kb']}KB SVG={stats['svg_kb']}KB | labels={len(placed)} (skipped={len(skipped)}) | overlaps={overlaps}")
    return stats


# ---------------------------------------------------------------------------
# Render Zoomed High-Res Regional Detail Maps (R1..R9, single or dual-panel)
# ---------------------------------------------------------------------------
def _render_region_panel(
    ax: plt.Axes,
    panel_cfg: Dict[str, Any],
    named_data: Dict[str, Any],
    transit_data: Dict[str, Any],
    transit_lines: Dict[str, List[Tuple[List[Tuple[float, float]], str]]],
    dpi: int,
    show_legend: bool = True,
) -> Tuple[List[ce.PlacedLabel], List[ce.LabelSpec], int]:
    bbox = panel_cfg["bbox"]
    xmin, zmin, xmax, zmax = bbox

    roads_in = _filter_corridors_in_bbox(named_data["roads"], bbox)
    exits_in = [
        e for e in named_data["station_exits_snapped"]
        if xmin <= e["exit_xyz"][0] <= xmax and zmin <= e["exit_xyz"][2] <= zmax
    ]
    stns_in = [
        s for s in transit_data.get("stations", [])
        if s.get("is_active") and s.get("centroid")
        and xmin <= s["centroid"]["x"] <= xmax and zmin <= s["centroid"]["z"] <= zmax
    ]

    ex_cnt = sum(1 for r in roads_in if r["name_status"] == "EXISTING")
    pr_cnt = sum(1 for r in roads_in if r["name_status"] == "PROPOSED")
    full_sub = (
        f"{panel_cfg['subtitle']}  |  范围 X[{xmin},{xmax}] Z[{zmin},{zmax}]  ·  "
        f"现有路名 {ex_cnt} 段 · 拟命名 {pr_cnt} 段 · 物理站口 {len(exits_in)} 处"
    )
    ce.style_map_axes(ax, xmin, xmax, zmin, zmax, panel_cfg["title"], full_sub)

    modes_drawn = draw_transit_overlay(ax, transit_lines, bbox, is_overview=False)

    draw_list = []
    arches_seen = set()
    for r in roads_in:
        pts = _simplify_2d(r["polyline"], tol=1.8)
        if len(pts) < 2:
            continue
        ak = _road_style_key(r)
        arches_seen.add(ak)
        draw_list.append({"points": pts, "archetype": ak})
    ce.draw_roads_layer(ax, draw_list, base_lw=1.55)

    snap_segs = []
    exit_xs, exit_zs = [], []
    for e in exits_in:
        ex, _, ez = e["exit_xyz"]
        rx, _, rz = e["snapped_node_xyz"]
        exit_xs.append(ex); exit_zs.append(ez)
        if e["snap_dist_2d_m"] <= 80.0 and (ex != rx or ez != rz):
            snap_segs.append([(ex, ez), (rx, rz)])
    if snap_segs:
        ax.add_collection(LineCollection(snap_segs, colors="#B45309", linewidths=0.95, linestyles=":", alpha=0.85, zorder=6.8))
    if exit_xs:
        ax.scatter(exit_xs, exit_zs, s=28, marker="s", c="#FACC15", edgecolors="#713F12", linewidths=0.8, zorder=7.2)

    for st in stns_in:
        c = st["centroid"]
        modes = set(st.get("active_transport_modes") or [])
        edge = "#0284C7" if "airplane" in modes else ("#9F1239" if "hsr" in modes else "#DC2626")
        ax.scatter([c["x"]], [c["z"]], s=48, c="#FFFFFF", edgecolors=edge, linewidths=1.8, zorder=7.4)

    specs: List[ce.LabelSpec] = []

    stn_pts_used: List[Tuple[float, float]] = []
    min_stn_gap = max(90.0, (xmax - xmin) * 0.032)
    for st in sorted(stns_in, key=lambda s: (-len(s.get("exits") or []), -len(s.get("serving_routes") or []))):
        if len(stn_pts_used) >= panel_cfg["max_station_labels"]:
            break
        c = st["centroid"]
        sx, sz = float(c["x"]), float(c["z"])
        if any(math.hypot(sx - ux, sz - uz) < min_stn_gap for ux, uz in stn_pts_used):
            continue
        stn_pts_used.append((sx, sz))
        zh = st.get("name_zh") or st["name"]
        modes = set(st.get("active_transport_modes") or [])
        edge = "#0284C7" if "airplane" in modes else ("#9F1239" if "hsr" in modes else "#DC2626")
        specs.append(ce.LabelSpec(
            text=f"{zh}站" if not zh.endswith(("站", "场", "厅", "楼", "心", "园")) else zh,
            anchor_x=sx, anchor_z=sz, kind="station",
            priority=92.0 + min(6.0, len(st.get("exits") or []) * 0.6),
            fontsize=8.0, max_leader_px=75.0, custom_color=edge,
        ))

    exits_by_stn: Dict[str, List[Dict[str, Any]]] = defaultdict(list)
    for e in exits_in:
        exits_by_stn[e["station_name_zh"]].append(e)

    exit_clusters: List[Tuple[float, float, str, float]] = []
    cluster_r = max(22.0, (xmax - xmin) * 0.012)
    for st_zh, elist in exits_by_stn.items():
        has_lettered = any(e["exit_code"] not in ("MAIN", "ENTRY_2", "ENTRY_3", "ENTRY_4") for e in elist)
        filtered = [e for e in elist if not (has_lettered and e["exit_code"].startswith("ENTRY_"))]
        used_idx = set()
        for i, e in enumerate(filtered):
            if i in used_idx:
                continue
            grp = [e]
            used_idx.add(i)
            ex0, _, ez0 = e["exit_xyz"]
            for k in range(i + 1, len(filtered)):
                if k in used_idx:
                    continue
                exk, _, ezk = filtered[k]["exit_xyz"]
                if math.hypot(exk - ex0, ezk - ez0) <= cluster_r:
                    grp.append(filtered[k])
                    used_idx.add(k)
            codes = []
            for g in grp:
                cd = g["exit_code"]
                if cd not in codes:
                    codes.append(cd)
            codes.sort()
            cx = sum(g["exit_xyz"][0] for g in grp) / len(grp)
            cz = sum(g["exit_xyz"][2] for g in grp) / len(grp)
            badge = "/".join(codes[:3]) + ("+" if len(codes) > 3 else "")
            short_st = _format_exit_station_name(st_zh)
            label = f"{short_st} {badge}"
            sig_hub = 5.0 if st_zh in (
                "鲤城", "心湖", "飞行游场", "好爆污", "航天湾北", "海鷟路", "沙城", "冲扇", "鼓浪屿",
                "树园", "树园北", "树园南", "通南大道", "都会中心", "十六机场空港", "平安屯",
                "鲤湖湾州政", "永兴屯", "道生", "道生大桥南", "铜钿城", "铜钿水", "铜钿灰地",
                "碧坪国际机场", "世界塔", "第二城", "第一城中", "岩山原", "鲤城机场", "北海", "自贸港", "龙门寨",
            ) else 0.0
            prio = 82.0 + sig_hub + (6.0 if badge != "MAIN" else 0.0) + min(4.0, len(grp))
            exit_clusters.append((cx, cz, label, prio))

    exit_clusters.sort(key=lambda x: -x[3])
    for cx, cz, lbl, prio in exit_clusters[:panel_cfg["max_exit_labels"]]:
        specs.append(ce.LabelSpec(
            text=lbl, anchor_x=cx, anchor_z=cz, kind="exit",
            priority=prio, fontsize=6.7, max_leader_px=72.0,
        ))

    dedup_r = max(240.0, (xmax - xmin) * 0.14)
    seen_road_pos: Dict[str, List[Tuple[float, float]]] = defaultdict(list)

    ex_roads = [r for r in roads_in if r["name_status"] == "EXISTING"]
    pr_roads = [r for r in roads_in if r["name_status"] == "PROPOSED"]

    def _road_rank(r: Dict[str, Any]) -> float:
        w_bonus = 1.4 if r["archetype"] in ("automobility_highway", "bridge_viaduct", "road_tunnel_underpass") else 1.0
        ex_bonus = 240.0 if r["connected_exits"] else 0.0
        sig_bonus = 900.0 if r["name_zh"] in (
            "通南大道", "龙门大道", "古城快速路", "北城快速路", "东线高速", "鲤湖快速路",
            "海鷟路", "行胜桥", "坝防山步", "心湖桥湾路", "心湖西径", "飞行大道",
            "道生大桥道", "铜钿水大道", "八一路", "桃深潭道", "中梃街", "世纪大道",
            "飞行游场东通道", "沙城绿洲街", "鼓浪屿南岸桥", "富源山隧道", "永兴北原街",
            "北海滨海路", "鲤城机场北快线", "鲤城机场北滨大道", "鲤城机场航站楼高架",
            "绕城东道", "城南大道", "城湾大道", "滨海大道", "海角路",
        ) else 0.0
        return r["length_m"] * w_bonus + ex_bonus + sig_bonus + r["width_mean_m"] * 8.0

    ex_roads.sort(key=_road_rank, reverse=True)
    pr_roads.sort(key=_road_rank, reverse=True)

    max_r = panel_cfg["max_road_labels"]
    ex_budget = int(max_r * 0.62)
    pr_budget = max_r - min(len(ex_roads), ex_budget)
    if len(pr_roads) < pr_budget:
        ex_budget = max_r - len(pr_roads)

    def _enqueue_roads(rlist: List[Dict[str, Any]], budget: int, base_prio: float, kind: str) -> None:
        cnt = 0
        for r in rlist:
            if cnt >= budget:
                break
            pts = _simplify_2d(r["polyline"], tol=3.0)
            pts_in = _clip_polyline_pts_in_bbox(pts, bbox)
            if not pts_in:
                continue
            cands = ce.sample_polyline_candidates(pts_in, max_pts=5)
            if not cands:
                continue
            ax0, az0 = cands[0]
            key = r["name_zh"] or r["name_en"]
            if any(math.hypot(ax0 - px, az0 - pz) < dedup_r for px, pz in seen_road_pos[key]):
                continue
            seen_road_pos[key].append((ax0, az0))
            lbl = _short_road_label(r, include_en=False)
            prio = base_prio + min(12.0, math.log1p(r["length_m"]) * 1.5) + (4.0 if r["connected_exits"] else 0.0)
            specs.append(ce.LabelSpec(
                text=lbl, anchor_x=ax0, anchor_z=az0, kind=kind,
                priority=prio, fontsize=7.6 if kind == "road_existing" else 7.3,
                candidates=cands[1:], max_leader_px=75.0,
            ))
            cnt += 1

    _enqueue_roads(ex_roads, ex_budget, 72.0, "road_existing")
    _enqueue_roads(pr_roads, pr_budget, 64.0, "road_proposed")

    ax.figure.canvas.draw()
    ax_bb = ax.get_window_extent()
    leg_loc = panel_cfg.get("legend_loc", "lower right")
    keep_out_px = [
        (ax_bb.x0, ax_bb.y0, ax_bb.x0 + ax_bb.width * 0.25, ax_bb.y0 + ax_bb.height * 0.11),
        (ax_bb.x1 - ax_bb.width * 0.10, ax_bb.y1 - ax_bb.height * 0.14, ax_bb.x1, ax_bb.y1),
    ]
    if show_legend:
        if leg_loc == "upper left":
            keep_out_px.append((ax_bb.x0, ax_bb.y1 - ax_bb.height * 0.36, ax_bb.x0 + ax_bb.width * 0.30, ax_bb.y1))
        elif leg_loc == "lower left":
            keep_out_px.append((ax_bb.x0, ax_bb.y0, ax_bb.x0 + ax_bb.width * 0.30, ax_bb.y0 + ax_bb.height * 0.42))
        else:
            keep_out_px.append((ax_bb.x1 - ax_bb.width * 0.30, ax_bb.y0, ax_bb.x1, ax_bb.y0 + ax_bb.height * 0.34))

    placed, skipped = ce.place_labels_collision_free(ax, specs, dpi=dpi, margin_px=4.5, keep_out_boxes_px=keep_out_px)
    overlaps = ce.verify_zero_overlaps(placed, margin_px=0.0)
    assert overlaps == 0, f"Panel {panel_cfg['title']} overlap violation: {overlaps}"
    ce.draw_placed_labels(ax, placed)

    ce.add_north_arrow(ax, loc=(0.955, 0.89))
    scale_loc = (0.34, 0.035) if (show_legend and leg_loc == "lower left") else (0.02, 0.032)
    ce.add_scale_bar(ax, loc=scale_loc)

    if show_legend:
        legend_arches = [a for a in ["highway", "arterial", "bridge", "tunnel", "ramp", "street", "froglight", "pedestrian", "canal"] if a in arches_seen]
        handles = ce.build_legend_handles(modes_drawn, legend_arches, show_exits=True)
        leg = ax.legend(
            handles=handles,
            loc=leg_loc,
            frameon=True,
            facecolor="#FFFFFF",
            edgecolor="#CBD5E1",
            framealpha=0.95,
            prop=ce.make_fp(7.4),
            title="图例 · Legend",
            title_fontproperties=ce.make_fp(8.3, bold=True),
            ncol=1,
            borderpad=0.55,
            labelspacing=0.35,
        )
        leg.set_zorder(12)

    return placed, skipped, overlaps


def render_region_map(
    reg: Dict[str, Any],
    named_data: Dict[str, Any],
    transit_data: Dict[str, Any],
    transit_lines: Dict[str, List[Tuple[List[Tuple[float, float]], str]]],
) -> Dict[str, Any]:
    ce.configure_matplotlib()
    dpi = reg["dpi"]
    all_placed: List[ce.PlacedLabel] = []
    all_skipped: List[ce.LabelSpec] = []
    total_overlaps = 0

    if "sub_panels" in reg:
        panels = reg["sub_panels"]
        fig, axes = plt.subplots(
            len(panels), 1,
            figsize=reg["figsize"], dpi=dpi,
            gridspec_kw={"height_ratios": [1.05, 1.0], "hspace": 0.22},
        )
        fig.patch.set_facecolor("#FFFFFF")
        fig.suptitle(reg["title"], fontproperties=ce.make_fp(16.0, bold=True), color=ce.INK_DARK, x=0.04, y=0.985, ha="left")
        fig.text(0.04, 0.963, reg["subtitle"], fontproperties=ce.make_fp(9.2), color=ce.INK_MUTED, ha="left")
        plt.subplots_adjust(left=0.055, right=0.975, top=0.925, bottom=0.045, hspace=0.22)
        for idx, (ax, pcfg) in enumerate(zip(axes, panels)):
            pl, sk, ov = _render_region_panel(ax, pcfg, named_data, transit_data, transit_lines, dpi=dpi, show_legend=(idx == 0))
            all_placed.extend(pl)
            all_skipped.extend(sk)
            total_overlaps += ov
    else:
        fig, ax = plt.subplots(figsize=reg["figsize"], dpi=dpi)
        fig.patch.set_facecolor("#FFFFFF")
        pl, sk, ov = _render_region_panel(ax, reg, named_data, transit_data, transit_lines, dpi=dpi, show_legend=True)
        all_placed.extend(pl)
        all_skipped.extend(sk)
        total_overlaps += ov
        plt.tight_layout(rect=[0.0, 0.0, 1.0, 0.955], pad=1.0)

    fname = f"road_map_region_{reg['slug']}.png"
    out_png = os.path.join(OUT_DIR, fname)
    fig.savefig(out_png, format="png", dpi=dpi, facecolor="#FFFFFF")
    plt.close(fig)

    shutil.copy2(out_png, os.path.join(BRAIN_DIR, fname))

    by_kind = defaultdict(int)
    for pl in all_placed:
        by_kind[pl.spec.kind] += 1

    stats = {
        "region": reg["slug"],
        "file": out_png,
        "png_kb": round(os.path.getsize(out_png) / 1024, 1),
        "placed_total": len(all_placed),
        "placed_by_kind": dict(by_kind),
        "skipped": len(all_skipped),
        "overlaps": total_overlaps,
    }
    print(f"[{reg['code']} {reg['slug']:25s}] {stats['png_kb']:6.1f}KB | placed={len(all_placed):3d} {dict(by_kind)} | skipped={len(all_skipped):2d} | overlaps={total_overlaps}")
    return stats


def main() -> None:
    print("Loading road_network_named.json & transit_exits.json...")
    with open(NAMED_JSON, encoding="utf-8") as f:
        named_data = json.load(f)
    with open(TRANSIT_JSON, encoding="utf-8") as f:
        transit_data = json.load(f)

    transit_lines = build_transit_lines(transit_data)
    all_stats = []
    all_stats.append(render_overview(named_data, transit_data, transit_lines))
    for reg in REGIONS:
        all_stats.append(render_region_map(reg, named_data, transit_data, transit_lines))

    summary_path = os.path.join(OUT_DIR, "render_audit.json")
    with open(summary_path, "w", encoding="utf-8") as f:
        json.dump(all_stats, f, ensure_ascii=False, indent=2)
    print(f"\nALL {len(all_stats)} MAPS RENDERED WITH 0 OVERLAPS! Summary: {summary_path}")


if __name__ == "__main__":
    main()
