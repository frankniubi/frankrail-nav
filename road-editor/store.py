#!/usr/bin/env python3
"""
In-memory atlas store, compact binary geometry packager, atomic override persistence,
terrain basemap tile renderer, and safe background compile/publish job runner.
"""

from __future__ import annotations

import array
import collections
import datetime
import gzip
import hashlib
import io
import json
import math
import os
import re
import shutil
import struct
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
import uuid
import zipfile
from pathlib import Path
from typing import Any, Optional

import fast_patch_nav_graph
from pinyin_util import to_pinyin_forms

GEOM_MAGIC = 0x46524544  # "FRED"
GEOM_VERSION = 1

# Style class ordinals packed in geometry.bin flags[0..3]
STYLE_HIGHWAY = 0
STYLE_ARTERIAL = 1
STYLE_BRIDGE = 2
STYLE_TUNNEL = 3
STYLE_RAMP = 4
STYLE_LOCAL = 5
STYLE_PEDESTRIAN = 6
STYLE_FROGLIGHT = 7
STYLE_CANAL = 8

# Layer ordinals packed in flags[4..5]
LAYER_TUNNEL = 0
LAYER_SURFACE = 1
LAYER_ELEVATED = 2

# Original naming status packed in flags[6..7]
ORIG_UNNAMED = 0
ORIG_DIRECT_SIGN = 1
ORIG_INHERITED = 2
ORIG_PROPOSED = 3

# Passability ordinals packed in flags[8..9]
PASS_DRIVABLE_STD = 0
PASS_DRIVABLE_OFF = 1
PASS_PEDESTRIAN = 2
PASS_WATER = 3

PASSABILITY_MAP = {
    "drivable_standard": PASS_DRIVABLE_STD,
    "drivable_offroad_only": PASS_DRIVABLE_OFF,
    "pedestrian_only": PASS_PEDESTRIAN,
    "watercraft_or_iceboat": PASS_WATER,
}

# Natural Chinese labels (ZERO developer/internal jargon)
GEOM_LABELS_ZH = {
    "multi_lane_highway": "高速 / 快速路",
    "flat_avenue": "城市主干道",
    "historic_street": "街区道路",
    "narrow_alley": "街巷支路",
    "elevated_viaduct": "高架道路",
    "bridge": "跨线 / 跨水桥梁",
    "road_tunnel": "地下隧道",
    "underwater_glass_tunnel": "海底观光隧道",
    "underpass": "下穿通道",
    "ramp_sloped_hill": "匝道 / 坡道",
    "froglight_promenade": "观景灯带步道",
    "pedestrian_footpath": "步行小径",
    "pedestrian_plaza": "步行广场",
    "stairway": "步行阶梯",
    "urban_boat_canal": "城市水路",
    "ice_boat_track": "冰道航线",
}

ARCH_LABELS_ZH = {
    "automobility_highway": "高速 / 快速路",
    "urban_marked_avenue": "城市主干道",
    "historic_masonry_street": "街区道路",
    "bridge_viaduct": "高架 / 桥梁",
    "road_tunnel_underpass": "地下隧道",
    "ramp_sloped_hill": "匝道 / 坡道",
    "froglight_promenade": "观景灯带步道",
    "pedestrian_footpath_plaza": "步行小径",
    "boat_canal_iceway": "水上航道",
}

PASS_LABELS_ZH = {
    "drivable_standard": "常规行车",
    "drivable_offroad_only": "坡道 / 越野行车",
    "pedestrian_only": "仅限步行",
    "watercraft_or_iceboat": "水路 / 冰船",
}

LAYER_LABELS_ZH = {
    LAYER_TUNNEL: "地下 / 隧道",
    LAYER_SURFACE: "地面",
    LAYER_ELEVATED: "高架 / 桥梁",
}

ORIGIN_LABELS_ZH = {
    "DIRECT_SIGN": "实景路牌",
    "CORRIDOR_PROPAGATED": "沿线继承",
    "TRUNK_BRIDGED": "干线贯通",
    "TUNNEL_INHERITED": "隧道沿线",
    "PROPOSED_LOCAL": "智能建议",
    "STANDALONE_LONG_TUNNEL": "智能建议",
    "UNMARKED_LOCAL_NO_SIGN": "智能建议",
    "UNMARKED_RAMP_OR_TRUNK": "智能建议",
    "UNMARKED_TUNNEL_OR_UNDERPASS": "未命名",
    "ISOLATED_VIADUCT_EXCLUDED": "未命名",
    "RAIL_VIADUCT_EXCLUDED": "未命名",
    "MINOR_UNLISTED": "未命名",
}

CLUSTER_SHORT_ZH = {
    "C01_licity_core": "鲤城核心区",
    "C02_licity_airport_beihai_ftz": "鲤城机场 · 北海",
    "C03_yongxincun_leewoowae_undercity": "永兴屯 · 鲤湖地心城",
    "C04_leewoowae_binoeden_fuyuanshan": "鲤湖湾州 · 富源山",
    "C05_iven_airport_diamond_bay": "十六机场 · 钻石湾",
    "C06_doowei_shuyuan_tonlaan": "树园都会区",
    "C07_doyuesai_city1": "桃源山 · 第一城",
    "C08_city2_world_tower_greenland": "第二城",
    "C09_kulangsu_desert_chungsin": "沙城 · 鼓浪屿",
    "C10_third_city_broville": "第三城 · 航天湾北",
    "C11_sinwoo_hydro_yeasai_feein": "心湖 · 光福",
    "C12_c3_east_highway_lavaland": "东线高速 · 岩形礁",
    "C13_doondee_west_union": "铜钿城西",
    "C14_doondee_east_dawson_gia": "铜钿城东 · 碧坪机场",
    "C15_south_commonwealth_blackforest": "南部疆域",
    "C16_outer_islands": "外围群岛与远郊",
}

REGION_SPECS = [
    ("树园都会", "Shuyuan Politan", ["树园都会", "树园"], 0.95),
    ("鲤城", "Li City", ["鲤城"], 0.55),
    ("第三城", "City Three", ["第三城"], 0.60),
    ("铜钿城", "Doondee City", ["铜钿城", "火车铜钿城"], 0.45),
    ("桃源山", "Doyuesai", ["桃源山"], 0.70),
    ("心湖", "Sinwoo", ["心湖"], 0.75),
    ("鲤湖湾", "Leewoowae", ["鲤湖湾"], 0.65),
    ("十六机场", "Iven Airport", ["十六机场T1", "十六机场空港", "十六机场T2"], 0.80),
]

COORD_QUERY_RE = re.compile(r"^\s*(-?\d+(?:\.\d+)?)\s*[,，\s]+\s*(-?\d+(?:\.\d+)?)\s*$")
PROD_NAV_GRAPH_REMOTE = "/home/minecraft/multicraft/servers/server1/config/frankrail_nav/nav_graph.bin.gz"
PROD_FRAI_CONFIG_REMOTE = "/home/minecraft/multicraft/servers/server1/config/frankrailai.json"
PROD_BACKUP_DIR_REMOTE = "/root/frankrail-backups"


def _classify_style(rd: dict) -> tuple[int, int]:
    """Return `(style_class, layer_ord)` for cartographic rendering."""
    geom = str(rd.get("geometry_type") or "")
    arch = str(rd.get("archetype") or "")
    passab = str(rd.get("passability") or "")

    if geom in ("road_tunnel", "underwater_glass_tunnel", "underpass") or arch == "road_tunnel_underpass":
        layer = LAYER_TUNNEL
    elif geom in ("elevated_viaduct", "bridge") or arch == "bridge_viaduct":
        layer = LAYER_ELEVATED
    else:
        layer = LAYER_SURFACE

    if passab == "watercraft_or_iceboat" or geom in ("urban_boat_canal", "ice_boat_track") or arch == "boat_canal_iceway":
        return STYLE_CANAL, layer
    if layer == LAYER_TUNNEL:
        return STYLE_TUNNEL, layer
    if layer == LAYER_ELEVATED:
        return STYLE_BRIDGE, layer
    if geom == "multi_lane_highway" or arch == "automobility_highway":
        return STYLE_HIGHWAY, layer
    if geom == "ramp_sloped_hill" or arch == "ramp_sloped_hill":
        return STYLE_RAMP, layer
    if geom == "froglight_promenade" or arch == "froglight_promenade":
        return STYLE_FROGLIGHT, layer
    if passab == "pedestrian_only" or geom in ("pedestrian_footpath", "pedestrian_plaza", "stairway") or arch == "pedestrian_footpath_plaza":
        return STYLE_PEDESTRIAN, layer
    if geom == "flat_avenue" or arch == "urban_marked_avenue":
        return STYLE_ARTERIAL, layer
    return STYLE_LOCAL, layer


def _classify_orig_status(rd: dict) -> int:
    name_zh = (rd.get("name_zh") or "").strip()
    name_en = (rd.get("name_en") or "").strip()
    if not name_zh and not name_en:
        return ORIG_UNNAMED
    status = str(rd.get("name_status") or "")
    origin = str(rd.get("name_origin") or "")
    if status == "PROPOSED":
        return ORIG_PROPOSED
    if status == "EXISTING":
        if origin == "DIRECT_SIGN":
            return ORIG_DIRECT_SIGN
        return ORIG_INHERITED
    return ORIG_PROPOSED


def _road_centroid(rd: dict) -> list[float]:
    pts = rd.get("polyline") or []
    if pts:
        mid = pts[len(pts) // 2]
        return [round(float(mid[0]), 1), round(float(mid[1]), 1), round(float(mid[2]), 1)]
    bb = rd.get("bbox")
    if bb and len(bb) >= 6:
        return [
            round(0.5 * (float(bb[0]) + float(bb[3])), 1),
            round(0.5 * (float(bb[1]) + float(bb[4])), 1),
            round(0.5 * (float(bb[2]) + float(bb[5])), 1),
        ]
    return [0.0, round(float(rd.get("y_mean") or 64.0), 1), 0.0]


def _clean_naming_basis(text: str) -> str:
    """Humanize naming rationale completely (zero mod/block IDs, underscores, or internal tags)."""
    if not text:
        return ""
    s = str(text).strip()
    # Replace internal block/entity/mod identifiers with crisp natural Chinese
    replacements = [
        (r"(?:sign:)?clicksigns:road_sign", "街道路牌"),
        (r"(?:sign:)?mtr:railway_sign_[a-z0-9_]+", "轨道站口指引牌"),
        (r"surface_portal_railway_sign", "轨道站口指引牌"),
        (r"(?:sign:)?mtr:station_name_[a-z0-9_]+", "车站站名牌"),
        (r"mtr_station_name_entrance", "车站站名入口牌"),
        (r"mtr_data:station_exit", "轨道车站出入口"),
        (r"mtr:station\b", "轨道交通车站"),
        (r"platform_surface_access", "站台地面通道"),
        (r"station_platform_centroid", "车站中心区域"),
        (r"lift(?:_top)?(?::\d+)?", "车站无障碍电梯口"),
        (r"(?:sign:)?minecraft:[a-z0-9_]*sign[a-z0-9_]*", "实景木质路牌"),
        (r"\bENTRY_(\d+)\b", r"\1号出入口"),
        (r"@\s*\(\s*(-?\d+)\s*,\s*(-?\d+)\s*,\s*(-?\d+)\s*\)", r"位于坐标 (X \1, Y \2, Z \3)"),
    ]
    for pat, repl in replacements:
        s = re.sub(pat, repl, s, flags=re.IGNORECASE)

    # Strip any remaining status/compiler jargon
    for bad in (
        "PROPOSED",
        "EXISTING",
        "MINOR_UNLISTED",
        "DIRECT_SIGN",
        "CORRIDOR_PROPAGATED",
        "TRUNK_BRIDGED",
        "TUNNEL_INHERITED",
        "FRNV",
        "TGE0",
        "MCA",
    ):
        s = s.replace(bad, "")

    # Catch-all scrub for any unexpected namespace:id or snake_case identifier
    s = re.sub(r"\b(?:[a-z0-9_]+:)+[a-z0-9_]+\b", "实景标识", s, flags=re.IGNORECASE)
    s = re.sub(r"\b[a-z][a-z0-9]*(?:_[a-z0-9]+)+\b", "道路设施", s, flags=re.IGNORECASE)
    return re.sub(r"\s{2,}", " ", s).strip(" ·-:")


class RoadAtlasStore:
    """Thread-safe atlas index, binary geometry cache, and atomic override store."""

    def __init__(
        self,
        repo_root: Path,
        overrides_path: Optional[Path] = None,
        tiles_dir: Optional[Path] = None,
        readonly: bool = False,
        local_server1: bool = False,
        compile_mode: str = "auto",
        server1_nav_graph: Optional[Path] = None,
        server1_frai_config: Optional[Path] = None,
        server1_backup_dir: Optional[Path] = None,
    ) -> None:
        t0 = time.perf_counter()
        self.repo_root = repo_root.resolve()
        self.readonly = bool(readonly)
        self.local_server1 = bool(local_server1)
        self.compile_mode = str(compile_mode or "auto").strip().lower()
        self.server1_nav_graph = (
            server1_nav_graph.resolve()
            if server1_nav_graph is not None
            else Path(PROD_NAV_GRAPH_REMOTE)
        )
        self.server1_frai_config = (
            server1_frai_config.resolve()
            if server1_frai_config is not None
            else Path(PROD_FRAI_CONFIG_REMOTE)
        )
        self.server1_backup_dir = (
            server1_backup_dir.resolve()
            if server1_backup_dir is not None
            else Path(PROD_BACKUP_DIR_REMOTE)
        )

        # Support both standalone deployment layout (`<root>/data/...`) and monorepo layout (`<root>/work/nav_recon/...`)
        self.data_dir = self.repo_root / "data"
        self.named_path = self._resolve_data_path(
            "road_network_named.json", "work/nav_recon/roadmap/road_network_named.json"
        )
        self.transit_path = self._resolve_data_path(
            "transit_exits.json", "work/nav_recon/signs_transit/transit_exits.json"
        )
        self.tge0_path = self._resolve_data_path(
            "_tge0_rail_hops.json", "work/nav_recon/roads/_tge0_rail_hops.json"
        )
        self.base_graph_path = self._resolve_data_path(
            "nav_graph_base.bin.gz", "work/nav_recon/nav_graph_base.bin.gz"
        )
        if not self.base_graph_path.is_file():
            alt_base = self.repo_root / "work/nav_recon/nav_graph_v5.bin.gz"
            if alt_base.is_file():
                self.base_graph_path = alt_base
        self.edge_map_path = self._resolve_data_path(
            "nav_graph_edge_map.json.gz", "work/nav_recon/nav_graph_edge_map.json.gz"
        )
        if overrides_path is not None:
            self.overrides_path = overrides_path.resolve()
        elif self.data_dir.is_dir() and not (self.repo_root / "work/nav_recon/roadmap").is_dir():
            self.overrides_path = self.data_dir / "road_name_overrides.json"
        else:
            self.overrides_path = self.repo_root / "work/nav_recon/roadmap/road_name_overrides.json"

        self.backup_dir = self.overrides_path.parent / "override_backups"
        if self.data_dir.is_dir() and not (self.repo_root / "work/nav_recon").is_dir():
            self.graph_out_path = self.data_dir / "nav_graph_v5.bin.gz"
        else:
            self.graph_out_path = self.repo_root / "work/nav_recon/nav_graph_v5.bin.gz"
        self.tiles_dir = tiles_dir.resolve() if tiles_dir is not None else None

        self._lock = threading.RLock()
        self._basemap_png_cache: dict[str, bytes] = {}

        # Load core datasets
        with self.named_path.open("r", encoding="utf-8") as f:
            named_doc = json.load(f)
        self.roads: list[dict] = named_doc.get("roads") or []
        self.clusters_raw: list[dict] = named_doc.get("clusters") or []

        self.transit_doc: dict = {}
        if self.transit_path.is_file():
            with self.transit_path.open("r", encoding="utf-8") as f:
                self.transit_doc = json.load(f)

        self.tge0_doc: dict = {}
        if self.tge0_path.is_file():
            with self.tge0_path.open("r", encoding="utf-8") as f:
                self.tge0_doc = json.load(f)

        # Build road indexes & compact pre-compressed blobs
        self.road_id_to_idx: dict[str, int] = {}
        self.road_centroids: list[list[float]] = []
        self.road_styles: list[int] = []
        self.road_layers: list[int] = []
        self.road_orig_statuses: list[int] = []
        self.road_bboxes: list[tuple[int, int, int, int]] = []
        self.junction_to_roads: dict[str, list[int]] = collections.defaultdict(list)
        self.endpoint_grid: Optional[dict[tuple[int, int], list[tuple[int, float, float, float]]]] = None

        self._geometry_raw: bytes = b""
        self._geometry_gz: bytes = b""
        self._meta_raw: bytes = b""
        self._meta_gz: bytes = b""
        self._transit_raw: bytes = b""
        self._transit_gz: bytes = b""

        self.world_bbox = [0, 0, 0, 0]
        self.regions: list[dict[str, Any]] = []
        self.basemaps: list[dict[str, Any]] = []
        self._basemap_sources: dict[str, tuple[str, Path]] = {}
        self.station_search_rows: list[dict[str, Any]] = []

        self._geom_gz_lock = threading.Lock()
        self._build_road_indexes_and_blobs()
        self._build_transit_and_regions()
        self._discover_basemaps()

        # Pre-compress blobs asynchronously so HTTP port binds in ~1.2s
        threading.Thread(target=self._warm_gzip_blobs, daemon=True).start()

        # Overrides state & last compile timestamp
        self.overrides: dict[str, dict[str, Any]] = {}
        self.overrides_updated_at: Optional[str] = None
        self._load_overrides_from_disk()
        self._rebuild_search_cache()

        # Background jobs state
        self._jobs_lock = threading.Lock()
        self._jobs: dict[str, dict[str, Any]] = {}
        self._active_job_id: Optional[str] = None
        self.last_compile_at: Optional[str] = None
        if self.graph_out_path.is_file():
            ts = datetime.datetime.fromtimestamp(self.graph_out_path.stat().st_mtime, tz=datetime.timezone.utc)
            self.last_compile_at = ts.isoformat()

        self.startup_ms = round((time.perf_counter() - t0) * 1000.0, 1)

    def _resolve_data_path(self, data_rel: str, repo_rel: str) -> Path:
        cand_data = self.data_dir / data_rel
        if cand_data.is_file():
            return cand_data
        return self.repo_root / repo_rel

    def _build_road_indexes_and_blobs(self) -> None:
        roads = self.roads
        n = len(roads)

        zh_dict = [""]
        zh_idx_map = {"": 0}
        en_dict = [""]
        en_idx_map = {"": 0}
        cl_dict: list[str] = []
        cl_idx_map: dict[str, int] = {}
        gm_dict: list[str] = []
        gm_idx_map: dict[str, int] = {}

        # Cluster full names from clusters_raw
        cluster_label_lookup: dict[str, str] = dict(CLUSTER_SHORT_ZH)
        for c in self.clusters_raw:
            cid = str(c.get("cluster_id") or "")
            if cid and cid not in cluster_label_lookup:
                nm = str(c.get("name") or cid).split("(")[0].strip()
                cluster_label_lookup[cid] = nm

        ids_arr: list[str] = []
        zh_arr: list[int] = []
        en_arr: list[int] = []
        cl_arr: list[int] = []
        gm_arr: list[int] = []

        desc_buf = bytearray()
        pts_arr = array.array("i")
        pts_append = pts_arr.append
        total_pts = 0
        min_wx, min_wz = 10**9, 10**9
        max_wx, max_wz = -(10**9), -(10**9)

        pack_desc = struct.Struct("<IHHiiiiffhH").pack
        style_fn = _classify_style
        orig_fn = _classify_orig_status
        pass_get = PASSABILITY_MAP.get
        geom_get = GEOM_LABELS_ZH.get
        arch_get = ARCH_LABELS_ZH.get
        road_id_to_idx = self.road_id_to_idx
        road_styles = self.road_styles
        road_layers = self.road_layers
        road_orig_statuses = self.road_orig_statuses
        road_bboxes = self.road_bboxes
        road_centroids = self.road_centroids

        for idx, rd in enumerate(roads):
            rid = rd.get("road_id") or f"RD{idx + 1:05d}"
            road_id_to_idx[rid] = idx
            ids_arr.append(rid)

            style_cls, layer_ord = style_fn(rd)
            orig_st = orig_fn(rd)
            pass_ord = pass_get(rd.get("passability") or "", PASS_PEDESTRIAN)
            has_exits = 1 if rd.get("connected_exits") else 0
            has_signs = 1 if rd.get("sign_evidence") else 0

            road_styles.append(style_cls)
            road_layers.append(layer_ord)
            road_orig_statuses.append(orig_st)

            pts = rd.get("polyline")
            if not pts or len(pts) < 2:
                bb = rd.get("bbox") or [0, 64, 0, 0, 64, 0]
                pts = [[bb[0], bb[1], bb[2]], [bb[3], bb[4], bb[5]]]

            pt_offset = total_pts
            pt_count = len(pts)
            if pt_count > 65535:
                pt_count = 65535
                pts_iter = pts[:65535]
            else:
                pts_iter = pts

            bb_raw = rd.get("bbox")
            if bb_raw and len(bb_raw) >= 6:
                r_min_x = int(bb_raw[0])
                r_min_z = int(bb_raw[2])
                r_max_x = int(bb_raw[3])
                r_max_z = int(bb_raw[5])
                for p in pts_iter:
                    pts_append(int(p[0]))
                    pts_append(int(p[2]))
            else:
                r_min_x = 10**9
                r_min_z = 10**9
                r_max_x = -(10**9)
                r_max_z = -(10**9)
                for p in pts_iter:
                    px = int(p[0])
                    pz = int(p[2])
                    pts_append(px)
                    pts_append(pz)
                    if px < r_min_x:
                        r_min_x = px
                    if px > r_max_x:
                        r_max_x = px
                    if pz < r_min_z:
                        r_min_z = pz
                    if pz > r_max_z:
                        r_max_z = pz
            total_pts += pt_count

            if r_min_x < min_wx:
                min_wx = r_min_x
            if r_max_x > max_wx:
                max_wx = r_max_x
            if r_min_z < min_wz:
                min_wz = r_min_z
            if r_max_z > max_wz:
                max_wz = r_max_z

            road_bboxes.append((r_min_x, r_min_z, r_max_x, r_max_z))
            mid_p = pts[pt_count >> 1]
            road_centroids.append([float(mid_p[0]), float(mid_p[1]), float(mid_p[2])])

            flags = (
                (style_cls & 0x0F)
                | ((layer_ord & 0x03) << 4)
                | ((orig_st & 0x03) << 6)
                | ((pass_ord & 0x03) << 8)
                | (has_exits << 10)
                | (has_signs << 11)
            )
            length_m = float(rd.get("length_m") or 0.0)
            width_m = float(rd.get("width_mean_m") or 4.0)
            y_mean = int(round(float(rd.get("y_mean") or 64.0)))
            if y_mean < -32768:
                y_mean = -32768
            elif y_mean > 32767:
                y_mean = 32767
            seg_count = int(rd.get("segment_count") or 1)
            if seg_count > 65535:
                seg_count = 65535

            desc_buf.extend(
                pack_desc(
                    pt_offset,
                    pt_count,
                    flags,
                    r_min_x,
                    r_min_z,
                    r_max_x,
                    r_max_z,
                    length_m,
                    width_m,
                    y_mean,
                    seg_count,
                )
            )

            n_zh = (rd.get("name_zh") or "").strip()
            n_en = (rd.get("name_en") or "").strip()
            zi = zh_idx_map.get(n_zh)
            if zi is None:
                zi = len(zh_dict)
                zh_dict.append(n_zh)
                zh_idx_map[n_zh] = zi
            zh_arr.append(zi)

            ei = en_idx_map.get(n_en)
            if ei is None:
                ei = len(en_dict)
                en_dict.append(n_en)
                en_idx_map[n_en] = ei
            en_arr.append(ei)

            cid = rd.get("cluster_id") or ""
            cl_lbl = cluster_label_lookup.get(cid, "其他片区")
            ci = cl_idx_map.get(cl_lbl)
            if ci is None:
                ci = len(cl_dict)
                cl_dict.append(cl_lbl)
                cl_idx_map[cl_lbl] = ci
            cl_arr.append(ci)

            g_type = rd.get("geometry_type") or ""
            arch = rd.get("archetype") or ""
            gm_lbl = geom_get(g_type) or arch_get(arch) or "普通道路"
            gi = gm_idx_map.get(gm_lbl)
            if gi is None:
                gi = len(gm_dict)
                gm_dict.append(gm_lbl)
                gm_idx_map[gm_lbl] = gi
            gm_arr.append(gi)

        if n > 0:
            self.world_bbox = [min_wx, min_wz, max_wx, max_wz]
        else:
            self.world_bbox = [-1000, -1000, 1000, 1000]

        if sys.byteorder != "little":
            pts_arr.byteswap()
        header = struct.pack("<IIII", GEOM_MAGIC, GEOM_VERSION, n, total_pts)
        self._geometry_raw = header + bytes(desc_buf) + pts_arr.tobytes()
        self._geometry_gz = b""

        meta_obj = {
            "count": n,
            "world_bbox": self.world_bbox,
            "ids": ids_arr,
            "zh_dict": zh_dict,
            "en_dict": en_dict,
            "zh_idx": zh_arr,
            "en_idx": en_arr,
            "cl_dict": cl_dict,
            "cl_idx": cl_arr,
            "gm_dict": gm_dict,
            "gm_idx": gm_arr,
        }
        self._meta_raw = json.dumps(meta_obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        self._meta_gz = b""

    def _build_transit_and_regions(self) -> None:
        stations_raw = self.transit_doc.get("stations") or []
        routes_raw = self.transit_doc.get("routes") or []

        # Map platform_id -> (x, z)
        plat_xz: dict[int, tuple[int, int]] = {}
        stations_compact: list[list[Any]] = []
        st_by_name: dict[str, tuple[float, float]] = {}

        for st in stations_raw:
            nm_zh = (st.get("name_zh") or "").strip()
            nm_en = (st.get("name_en") or "").strip()
            cent = st.get("centroid") or {}
            sx = float(cent.get("x", 0.0))
            sz = float(cent.get("z", 0.0))
            is_active = bool(st.get("is_active", True))
            modes = st.get("active_transport_modes") or st.get("transport_modes") or ["metro"]
            primary_mode = str(modes[0]) if modes else "metro"
            color_hex = str(st.get("color_hex") or "#2563EB")
            # Prefer a serving route color if station color is missing/black
            for sr in st.get("serving_routes") or ():
                if sr.get("is_active") and sr.get("color_hex"):
                    color_hex = str(sr["color_hex"])
                    break

            for p in st.get("platforms") or ():
                plat_xz[int(p["platform_id"])] = (int(round(float(p["x"]))), int(round(float(p["z"]))))

            stations_compact.append([
                nm_zh,
                nm_en,
                int(round(sx)),
                int(round(sz)),
                color_hex,
                primary_mode,
                1 if is_active else 0,
            ])
            if nm_zh and nm_zh not in st_by_name:
                st_by_name[nm_zh] = (sx, sz)

            py_full, py_init = to_pinyin_forms(nm_zh)
            self.station_search_rows.append({
                "name_zh": nm_zh,
                "name_en": nm_en,
                "x": int(round(sx)),
                "z": int(round(sz)),
                "mode": primary_mode,
                "color": color_hex,
                "zh_lo": nm_zh.lower(),
                "en_lo": nm_en.lower(),
                "py_full": py_full,
                "py_init": py_init,
            })

        # Build curved rail hop lookup from _tge0_rail_hops.json
        hop_pts: dict[tuple[int, int], list[int]] = {}
        for h in self.tge0_doc.get("hops") or ():
            pts_h = h.get("pts") or []
            if len(pts_h) < 2:
                continue
            flat: list[int] = []
            for p in pts_h:
                flat.append(int(round(float(p[0]))))
                flat.append(int(round(float(p[2]))))
            hop_pts[(int(h["from_pid"]), int(h["to_pid"]))] = flat

        # Emit deduplicated colored curved transit segments (skip airplane arcs to avoid sky clutter)
        lines_compact: list[dict[str, Any]] = []
        seen_hops: set[tuple[int, int, str]] = set()
        for rt in routes_raw:
            mode = str(rt.get("nav_mode") or "metro")
            if mode == "airplane" or bool(rt.get("hidden")) or bool(rt.get("is_test_route")):
                continue
            if not bool(rt.get("is_active", True)):
                continue
            color_hex = str(rt.get("color_hex") or "#2563EB")
            stops = rt.get("stops") or []
            for i in range(len(stops) - 1):
                p1 = int(stops[i]["platform_id"])
                p2 = int(stops[i + 1]["platform_id"])
                if p1 == p2:
                    continue
                undir = (p1, p2, mode) if p1 < p2 else (p2, p1, mode)
                if undir in seen_hops:
                    continue
                seen_hops.add(undir)
                flat = hop_pts.get((p1, p2)) or hop_pts.get((p2, p1))
                if not flat:
                    c1 = plat_xz.get(p1)
                    c2 = plat_xz.get(p2)
                    if c1 and c2:
                        flat = [c1[0], c1[1], c2[0], c2[1]]
                if flat and len(flat) >= 4:
                    lines_compact.append({"c": color_hex, "m": mode, "p": flat})

        transit_payload = {"stations": stations_compact, "lines": lines_compact}
        self._transit_raw = json.dumps(transit_payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        self._transit_gz = b""

        # Compute exact quick-jump region centroids dynamically from transit_exits.json
        regions: list[dict[str, Any]] = []
        for label_zh, label_en, candidates, default_zoom in REGION_SPECS:
            matched_pts: list[tuple[float, float]] = []
            for cand in candidates:
                if cand in st_by_name:
                    matched_pts.append(st_by_name[cand])
            if not matched_pts:
                # Substring fallback over station names
                for st in stations_raw:
                    if label_zh[:2] in (st.get("name_zh") or ""):
                        cent = st.get("centroid") or {}
                        matched_pts.append((float(cent.get("x", 0.0)), float(cent.get("z", 0.0))))
            if matched_pts:
                # For multi-terminal hubs (e.g. 十六机场), average matched candidates; for single cities use primary station
                if len(candidates) > 1 and label_zh == "十六机场":
                    ax = sum(p[0] for p in matched_pts) / len(matched_pts)
                    az = sum(p[1] for p in matched_pts) / len(matched_pts)
                else:
                    ax, az = matched_pts[0]
            else:
                ax, az = 0.0, 0.0
            regions.append({
                "name_zh": label_zh,
                "name_en": label_en,
                "x": int(round(ax)),
                "z": int(round(az)),
                "zoom": default_zoom,
            })
        self.regions = regions

    @staticmethod
    def _read_npz_bbox_fast(path: Path) -> Optional[list[int]]:
        """Read 4-int32 bbox.npy from .npz zip without importing numpy at startup."""
        try:
            with zipfile.ZipFile(path, "r") as zf:
                raw = zf.read("bbox.npy")
            if not raw.startswith(b"\x93NUMPY"):
                return None
            major = raw[6]
            if major == 1:
                hlen = struct.unpack("<H", raw[8:10])[0]
                off = 10 + hlen
            else:
                hlen = struct.unpack("<I", raw[8:12])[0]
                off = 12 + hlen
            vals = struct.unpack("<4i", raw[off : off + 16])
            return [int(v) for v in vals]
        except Exception:
            return None

    def _discover_basemaps(self) -> None:
        """Locate local surface terrain basemaps (.npz) and any baked overview PNG tiles (L2..L4)."""
        self.basemaps = []
        self._basemap_sources = {}

        # 1. Local pre-scanned cadastral terrain maps (zero-numpy fast header read!)
        npz_candidates = [
            (
                "doowei",
                "都会区地形底图",
                self._resolve_data_path("doowei_basemap.npz", "work/nav_recon/roadmap/doowei_basemap.npz"),
            ),
            (
                "leewoowae",
                "鲤湖湾州地形底图",
                self._resolve_data_path("leewoowae_basemap.npz", "work/nav_recon/roadmap/leewoowae_basemap.npz"),
            ),
        ]
        for bm_id, label, path in npz_candidates:
            if path.is_file():
                bb = self._read_npz_bbox_fast(path)
                if bb:
                    self.basemaps.append({
                        "id": bm_id,
                        "label": label,
                        "bbox": bb,
                        "url": f"./api/basemap/{bm_id}.png",
                    })
                    prebaked_png = path.with_suffix(".png")
                    if prebaked_png.is_file():
                        self._basemap_sources[bm_id] = ("png", prebaked_png)
                    else:
                        self._basemap_sources[bm_id] = ("npz", path)

        # 2. Optional baked overview LOD PNG tiles (L2..L4) if present locally
        tile_roots = []
        if self.tiles_dir is not None:
            tile_roots.append(self.tiles_dir)
        tile_roots.extend([
            self.data_dir / "sync/lod",
            self.repo_root / "work/nav_recon/sync/lod",
            self.repo_root / "config/frankrail_nav/sync/lod",
            self.repo_root / "frankrail-nav/sync/lod",
        ])
        for root in tile_roots:
            if not root.is_dir():
                continue
            for lvl in (4, 3, 2):
                ldir = root / f"L{lvl}"
                if not ldir.is_dir():
                    continue
                span = 256 * (1 << lvl)
                for png in sorted(ldir.glob("*.png")):
                    m = re.match(r"^(-?\d+),(-?\d+)\.png$", png.name)
                    if not m:
                        continue
                    tx, tz = int(m.group(1)), int(m.group(2))
                    tid = f"lod_L{lvl}_{tx}_{tz}"
                    if tid in self._basemap_sources:
                        continue
                    self.basemaps.append({
                        "id": tid,
                        "label": f"全图概览 L{lvl}",
                        "bbox": [tx * span, tz * span, (tx + 1) * span, (tz + 1) * span],
                        "url": f"./api/basemap/{tid}.png",
                    })
                    self._basemap_sources[tid] = ("png", png)

    def get_basemap_png(self, bm_id: str) -> Optional[bytes]:
        if bm_id in self._basemap_png_cache:
            return self._basemap_png_cache[bm_id]
        src = self._basemap_sources.get(bm_id)
        if src is None:
            return None
        kind, path = src
        if kind == "png":
            data = path.read_bytes()
            self._basemap_png_cache[bm_id] = data
            return data
        if kind == "npz":
            try:
                import numpy as np  # type: ignore
                from PIL import Image  # type: ignore

                z = np.load(path)
                cls = z["cls"]
                y = z["y"].astype(np.float32)
                wdepth = z["wdepth"].astype(np.float32)
                h, w = cls.shape
                rgb = np.zeros((h, w, 3), dtype=np.float32)
                palette = {
                    0: (0.95, 0.95, 0.93),
                    1: (0.80, 0.90, 0.96),
                    2: (0.90, 0.94, 0.86),
                    3: (0.83, 0.89, 0.78),
                    4: (0.94, 0.91, 0.84),
                    5: (0.82, 0.84, 0.87),
                    6: (0.89, 0.88, 0.85),
                    7: (0.97, 0.91, 0.74),
                    8: (0.84, 0.82, 0.89),
                    9: (0.85, 0.82, 0.78),
                }
                for k, col in palette.items():
                    rgb[cls == k] = col
                wm = cls == 1
                depth_f = np.clip(wdepth[wm] / 18.0, 0.0, 1.0)
                rgb[wm, 0] -= 0.08 * depth_f
                rgb[wm, 1] -= 0.05 * depth_f
                rgb[wm, 2] -= 0.02 * depth_f
                gy, gx = np.gradient(y)
                shade = np.clip((-gx - gy) * 0.018, -0.07, 0.06)
                land = cls != 1
                for ch in range(3):
                    rgb[land, ch] += shade[land]
                # Subtle building outline
                bldg = cls == 9
                edge = np.zeros((h, w), dtype=bool)
                edge[1:, :] |= bldg[1:, :] & (~bldg[:-1, :])
                edge[:-1, :] |= bldg[:-1, :] & (~bldg[1:, :])
                edge[:, 1:] |= bldg[:, 1:] & (~bldg[:, :-1])
                edge[:, :-1] |= bldg[:, :-1] & (~bldg[:, 1:])
                rgb[edge] *= 0.88
                # Downscale very large arrays cleanly so browser upload is fast & crisp
                arr8 = np.clip(rgb * 255.0, 0, 255).astype(np.uint8)
                img = Image.fromarray(arr8, mode="RGB")
                max_dim = 1600
                if max(img.width, img.height) > max_dim:
                    scale = max_dim / max(img.width, img.height)
                    img = img.resize((int(img.width * scale), int(img.height * scale)), Image.Resampling.BILINEAR)
                buf = io.BytesIO()
                img.save(buf, format="PNG", optimize=True)
                data = buf.getvalue()
                self._basemap_png_cache[bm_id] = data
                return data
            except Exception:
                return None
        return None

    # ------------------------------------------------------------------
    # Overrides persistence (atomic write + centroid matching + backups)
    # ------------------------------------------------------------------
    def _load_overrides_from_disk(self) -> None:
        self.overrides = {}
        self.overrides_updated_at = None
        if not self.overrides_path.is_file():
            return
        try:
            raw = self.overrides_path.read_text(encoding="utf-8").strip()
            if not raw:
                return
            doc = json.loads(raw)
            if not isinstance(doc, dict):
                return
            self.overrides_updated_at = doc.get("updated_at")
            entries = doc.get("overrides") if isinstance(doc.get("overrides"), dict) else doc
            for rid, ov in entries.items():
                if not isinstance(ov, dict) or rid not in self.road_id_to_idx:
                    continue
                self.overrides[rid] = {
                    "name_zh": str(ov.get("name_zh", "")).strip(),
                    "name_en": str(ov.get("name_en", "")).strip(),
                    "hidden": bool(ov.get("hidden", False)),
                    "centroid": ov.get("centroid") or self.road_centroids[self.road_id_to_idx[rid]],
                    "updated_at": str(ov.get("updated_at") or ""),
                }
        except Exception:
            self.overrides = {}

    def _write_overrides_atomic(self) -> None:
        self.overrides_path.parent.mkdir(parents=True, exist_ok=True)
        now_iso = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        self.overrides_updated_at = now_iso
        payload = {
            "version": 1,
            "updated_at": now_iso,
            "overrides": dict(sorted(self.overrides.items())),
        }
        tmp_path = self.overrides_path.with_suffix(".json.tmp")
        data = json.dumps(payload, ensure_ascii=False, indent=2) + "\n"
        with tmp_path.open("w", encoding="utf-8", newline="\n") as f:
            f.write(data)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp_path, self.overrides_path)

    def create_backup(self) -> Optional[Path]:
        with self._lock:
            if not self.overrides_path.is_file():
                self._write_overrides_atomic()
            self.backup_dir.mkdir(parents=True, exist_ok=True)
            stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%d_%H%M%S")
            dst = self.backup_dir / f"road_name_overrides_{stamp}.json"
            shutil.copy2(self.overrides_path, dst)
            return dst

    def effective_name(self, idx: int) -> tuple[str, str, bool, bool]:
        """Return `(name_zh, name_en, hidden, is_modified)` for road index `idx`."""
        rd = self.roads[idx]
        rid = str(rd.get("road_id") or "")
        ov = self.overrides.get(rid)
        if ov is not None:
            return ov["name_zh"], ov["name_en"], bool(ov["hidden"]), True
        return (rd.get("name_zh") or "").strip(), (rd.get("name_en") or "").strip(), False, False

    def _rebuild_search_cache(self) -> None:
        """Build fast search lookup arrays reflecting current effective names."""
        # Group-level & road-level pinyin forms cached by unique Chinese string
        py_cache: dict[str, tuple[str, str]] = {}
        self._py_cache = py_cache
        for idx in range(len(self.roads)):
            zh, _, _, _ = self.effective_name(idx)
            if zh and zh not in py_cache:
                py_cache[zh] = to_pinyin_forms(zh)

    def get_override_summary(self) -> dict[str, Any]:
        with self._lock:
            renamed = 0
            hidden = 0
            grouped_preview: dict[tuple[str, str, str, bool], dict[str, Any]] = {}
            for rid, ov in sorted(self.overrides.items(), key=lambda kv: kv[1].get("updated_at", ""), reverse=True):
                idx = self.road_id_to_idx.get(rid)
                if idx is None:
                    continue
                rd = self.roads[idx]
                orig_zh = (rd.get("name_zh") or "").strip()
                orig_en = (rd.get("name_en") or "").strip()
                is_hid = bool(ov.get("hidden", False))
                new_zh = ov.get("name_zh", "")
                new_en = ov.get("name_en", "")
                if is_hid:
                    hidden += 1
                else:
                    renamed += 1
                gkey = (orig_zh, new_zh, new_en, is_hid)
                entry = grouped_preview.get(gkey)
                if entry is None:
                    grouped_preview[gkey] = {
                        "id": rid,
                        "count": 1,
                        "orig_zh": orig_zh,
                        "orig_en": orig_en,
                        "name_zh": new_zh,
                        "name_en": new_en,
                        "hidden": is_hid,
                        "updated_at": ov.get("updated_at", ""),
                    }
                else:
                    entry["count"] += 1
            preview = list(grouped_preview.values())[:40]
            return {
                "total": len(self.overrides),
                "renamed": renamed,
                "hidden": hidden,
                "updated_at": self.overrides_updated_at,
                "last_compile_at": self.last_compile_at,
                "preview": preview,
            }

    def apply_edits(self, items: list[dict[str, Any]]) -> dict[str, Any]:
        if self.readonly:
            raise PermissionError("当前处于只读浏览模式，无法保存修改")
        if not isinstance(items, list) or not items:
            raise ValueError("请先选择至少一条路段")

        now_iso = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        with self._lock:
            changed: dict[str, Optional[dict[str, Any]]] = {}
            for item in items:
                rid = str(item.get("id") or "").strip()
                idx = self.road_id_to_idx.get(rid)
                if idx is None:
                    raise KeyError(f"未找到编号为 {rid} 的路段")
                rd = self.roads[idx]
                orig_zh = (rd.get("name_zh") or "").strip()
                orig_en = (rd.get("name_en") or "").strip()
                cur_zh, cur_en, cur_hidden, _ = self.effective_name(idx)

                new_zh = cur_zh if "name_zh" not in item else str(item.get("name_zh") or "").strip()
                new_en = cur_en if "name_en" not in item else str(item.get("name_en") or "").strip()
                new_hidden = cur_hidden if "hidden" not in item else bool(item.get("hidden"))

                # Protect official Sinwoo naming convention
                if "heart lake" in new_en.lower():
                    raise ValueError("“心湖”官方英文译名为 Sinwoo，请勿填写 Heart Lake")

                if new_zh == orig_zh and new_en == orig_en and not new_hidden:
                    self.overrides.pop(rid, None)
                    changed[rid] = None
                else:
                    entry = {
                        "name_zh": new_zh,
                        "name_en": new_en,
                        "hidden": new_hidden,
                        "centroid": self.road_centroids[idx],
                        "updated_at": now_iso,
                    }
                    self.overrides[rid] = entry
                    changed[rid] = entry
                    if new_zh and new_zh not in self._py_cache:
                        self._py_cache[new_zh] = to_pinyin_forms(new_zh)

            self._write_overrides_atomic()
            return {
                "ok": True,
                "changed": changed,
                "summary": self.get_override_summary(),
            }

    def reset_corridors(self, ids: list[str]) -> dict[str, Any]:
        if self.readonly:
            raise PermissionError("当前处于只读浏览模式，无法恢复修改")
        if not isinstance(ids, list) or not ids:
            raise ValueError("请先选择要恢复的路段")
        with self._lock:
            changed: dict[str, None] = {}
            for raw_id in ids:
                rid = str(raw_id).strip()
                if rid in self.road_id_to_idx:
                    self.overrides.pop(rid, None)
                    changed[rid] = None
            self._write_overrides_atomic()
            return {
                "ok": True,
                "changed": changed,
                "summary": self.get_override_summary(),
            }

    def restore_snapshot(self, items: list[dict[str, Any]]) -> dict[str, Any]:
        """Exact state restoration used by Undo/Redo stacks."""
        if self.readonly:
            raise PermissionError("当前处于只读浏览模式，无法撤销或重做")
        if not isinstance(items, list):
            raise ValueError("记录格式无效")
        now_iso = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        with self._lock:
            changed: dict[str, Optional[dict[str, Any]]] = {}
            for item in items:
                rid = str(item.get("id") or "").strip()
                idx = self.road_id_to_idx.get(rid)
                if idx is None:
                    continue
                ov = item.get("override")
                if ov is None:
                    self.overrides.pop(rid, None)
                    changed[rid] = None
                else:
                    new_zh = str(ov.get("name_zh") or "").strip()
                    new_en = str(ov.get("name_en") or "").strip()
                    if "heart lake" in new_en.lower():
                        raise ValueError("“心湖”官方英文译名为 Sinwoo，请勿填写 Heart Lake")
                    entry = {
                        "name_zh": new_zh,
                        "name_en": new_en,
                        "hidden": bool(ov.get("hidden", False)),
                        "centroid": self.road_centroids[idx],
                        "updated_at": str(ov.get("updated_at") or now_iso),
                    }
                    self.overrides[rid] = entry
                    changed[rid] = entry
                    if new_zh and new_zh not in self._py_cache:
                        self._py_cache[new_zh] = to_pinyin_forms(new_zh)
            self._write_overrides_atomic()
            return {
                "ok": True,
                "changed": changed,
                "summary": self.get_override_summary(),
            }

    # ------------------------------------------------------------------
    # Rich Corridor Details, Same-Name & Connected Neighbor Selection
    # ------------------------------------------------------------------
    def get_corridor_detail(self, road_id: str) -> Optional[dict[str, Any]]:
        with self._lock:
            idx = self.road_id_to_idx.get(road_id)
            if idx is None:
                return None
            rd = self.roads[idx]
            eff_zh, eff_en, hidden, is_mod = self.effective_name(idx)
            orig_zh = (rd.get("name_zh") or "").strip()
            orig_en = (rd.get("name_en") or "").strip()

            style_cls = self.road_styles[idx]
            layer_ord = self.road_layers[idx]
            geom_type = str(rd.get("geometry_type") or "")
            arch = str(rd.get("archetype") or "")
            passab = str(rd.get("passability") or "")
            orig_origin = str(rd.get("name_origin") or "")
            orig_status = str(rd.get("name_status") or "")

            if hidden:
                badge_kind = "hidden"
                badge_label = "已移出路网"
            elif is_mod:
                badge_kind = "modified"
                badge_label = "已手动审定"
            elif orig_status == "EXISTING":
                badge_kind = "sign" if orig_origin == "DIRECT_SIGN" else "inherited"
                badge_label = ORIGIN_LABELS_ZH.get(orig_origin, "实景路牌")
            elif orig_status == "PROPOSED" and (orig_zh or orig_en):
                badge_kind = "proposed"
                badge_label = "智能建议"
            else:
                badge_kind = "unnamed"
                badge_label = "未命名"

            # Count same-name siblings (using effective Chinese name!)
            same_name_ids: list[str] = []
            if eff_zh:
                for j in range(len(self.roads)):
                    jzh, _, _, _ = self.effective_name(j)
                    if jzh == eff_zh:
                        same_name_ids.append(str(self.roads[j].get("road_id") or ""))

            # Clean street sign records (strip internal block IDs!)
            signs_clean = []
            for s in (rd.get("sign_evidence") or [])[:8]:
                raw_text = str(s.get("raw_text") or "").strip()
                if not raw_text:
                    continue
                signs_clean.append({
                    "x": int(round(float(s.get("x", 0)))),
                    "y": int(round(float(s.get("y", 64)))),
                    "z": int(round(float(s.get("z", 0)))),
                    "dist_m": round(float(s.get("dist_m", 0.0)), 1),
                    "text": raw_text,
                })

            exits_clean = []
            for ex in (rd.get("connected_exits") or [])[:12]:
                xyz = ex.get("exit_xyz") or [0, 64, 0]
                exits_clean.append({
                    "station_zh": str(ex.get("station_name_zh") or ""),
                    "station_en": str(ex.get("station_name_en") or ""),
                    "exit_code": str(ex.get("exit_code") or "MAIN"),
                    "x": int(round(float(xyz[0]))),
                    "y": int(round(float(xyz[1]))),
                    "z": int(round(float(xyz[2]))),
                    "dist_m": round(float(ex.get("snap_dist_2d_m", 0.0)), 1),
                })

            cid = str(rd.get("cluster_id") or "")
            return {
                "id": road_id,
                "idx": idx,
                "name_zh": eff_zh,
                "name_en": eff_en,
                "orig_zh": orig_zh,
                "orig_en": orig_en,
                "hidden": hidden,
                "modified": is_mod,
                "badge_kind": badge_kind,
                "badge_label": badge_label,
                "orig_badge_label": ORIGIN_LABELS_ZH.get(orig_origin, "未命名"),
                "road_type": GEOM_LABELS_ZH.get(geom_type) or ARCH_LABELS_ZH.get(arch) or "普通道路",
                "layer_label": LAYER_LABELS_ZH.get(layer_ord, "地面"),
                "layer": layer_ord,
                "style": style_cls,
                "passability_label": PASS_LABELS_ZH.get(passab, "仅限步行"),
                "cluster_label": CLUSTER_SHORT_ZH.get(cid, "其他片区"),
                "length_m": round(float(rd.get("length_m") or 0.0), 1),
                "width_mean_m": round(float(rd.get("width_mean_m") or 4.0), 1),
                "width_max_m": round(float(rd.get("width_max_m") or rd.get("width_mean_m") or 4.0), 1),
                "y_min": int(round(float(rd.get("y_min") or 64))),
                "y_max": int(round(float(rd.get("y_max") or 64))),
                "y_mean": round(float(rd.get("y_mean") or 64.0), 1),
                "segment_count": int(rd.get("segment_count") or len(rd.get("segment_ids") or []) or 1),
                "orientation": str(rd.get("orientation") or ""),
                "naming_basis": _clean_naming_basis(str(rd.get("naming_basis") or "")),
                "centroid": self.road_centroids[idx],
                "bbox": list(self.road_bboxes[idx]),
                "same_name_count": len(same_name_ids),
                "same_name_ids": same_name_ids,
                "connected_exits": exits_clean,
                "sign_evidence": signs_clean,
            }

    def _ensure_adjacency_index(self) -> None:
        if self.endpoint_grid is not None:
            return
        ep_grid: dict[tuple[int, int], list[tuple[int, float, float, float]]] = collections.defaultdict(list)
        j_to_r = self.junction_to_roads
        j_to_r.clear()
        for idx, rd in enumerate(self.roads):
            for jid in rd.get("junction_ids") or ():
                j_to_r[str(jid)].append(idx)
            pts = rd.get("polyline") or []
            if pts:
                for ep in (pts[0], pts[-1]):
                    ex, ey, ez = float(ep[0]), float(ep[1]), float(ep[2])
                    ep_grid[(int(math.floor(ex / 16.0)), int(math.floor(ez / 16.0)))].append((idx, ex, ey, ez))
        self.endpoint_grid = ep_grid

    def get_connected_corridors(self, road_id: str, mode: str = "same_name", max_count: int = 250) -> list[str]:
        """Find related corridor IDs:
        - mode='same_name': all corridors sharing the exact same effective Chinese name
        - mode='adjacent': spatially connected same-layer/same-name chain (great for multi-segment viaducts!)
        """
        with self._lock:
            start_idx = self.road_id_to_idx.get(road_id)
            if start_idx is None:
                return []
            start_zh, _, _, _ = self.effective_name(start_idx)
            if mode == "same_name":
                if not start_zh:
                    return [road_id]
                out = [
                    str(self.roads[j].get("road_id") or "")
                    for j in range(len(self.roads))
                    if self.effective_name(j)[0] == start_zh
                ]
                return out

            self._ensure_adjacency_index()
            assert self.endpoint_grid is not None
            # Spatially connected BFS along shared junctions or close endpoints (<= 10m XZ, <= 4m Y)
            start_layer = self.road_layers[start_idx]
            visited = {start_idx}
            queue = collections.deque([start_idx])
            while queue and len(visited) < max_count:
                cur = queue.popleft()
                cur_rd = self.roads[cur]
                cand_idxs: set[int] = set()
                for jid in cur_rd.get("junction_ids") or ():
                    for nb in self.junction_to_roads.get(str(jid), ()):
                        cand_idxs.add(nb)
                pts = cur_rd.get("polyline") or []
                if pts:
                    for ep in (pts[0], pts[-1]):
                        ex, ey, ez = float(ep[0]), float(ep[1]), float(ep[2])
                        gx, gz = int(math.floor(ex / 16.0)), int(math.floor(ez / 16.0))
                        for dgx in (-1, 0, 1):
                            for dgz in (-1, 0, 1):
                                for nb, nx, ny, nz in self.endpoint_grid.get((gx + dgx, gz + dgz), ()):
                                    if nb not in visited and abs(ny - ey) <= 4.0 and (nx - ex) ** 2 + (nz - ez) ** 2 <= 10.0 ** 2:
                                        cand_idxs.add(nb)
                for nb in cand_idxs:
                    if nb in visited:
                        continue
                    if self.road_layers[nb] != start_layer:
                        continue
                    nb_zh, _, _, _ = self.effective_name(nb)
                    # If starting on a named corridor, stay within same name; if unnamed, stay within unnamed same-layer chain
                    if start_zh:
                        if nb_zh != start_zh:
                            continue
                    else:
                        if nb_zh:
                            continue
                    visited.add(nb)
                    queue.append(nb)
                    if len(visited) >= max_count:
                        break

            return [str(self.roads[i].get("road_id") or "") for i in sorted(visited)]

    # ------------------------------------------------------------------
    # Search endpoint (Chinese, English, Pinyin, ID, Coordinates, Stations)
    # ------------------------------------------------------------------
    def search(self, query: str = "", flt: str = "all", limit: int = 80) -> dict[str, Any]:
        q = (query or "").strip()
        ql = q.lower()
        limit = max(1, min(300, int(limit)))

        # Check coordinate jump query like "677 -1686" or "677, -1686"
        coord_hit = None
        m = COORD_QUERY_RE.match(q)
        if m:
            coord_hit = {
                "x": round(float(m.group(1)), 1),
                "z": round(float(m.group(2)), 1),
            }

        with self._lock:
            groups: dict[str, dict[str, Any]] = {}
            unnamed_hits: list[dict[str, Any]] = []
            station_hits: list[dict[str, Any]] = []

            if ql and not coord_hit:
                for st in self.station_search_rows:
                    if (
                        ql in st["zh_lo"]
                        or ql in st["en_lo"]
                        or (st["py_full"] and ql in st["py_full"])
                        or (st["py_init"] and ql in st["py_init"])
                    ):
                        station_hits.append({
                            "name_zh": st["name_zh"],
                            "name_en": st["name_en"],
                            "x": st["x"],
                            "z": st["z"],
                            "mode": st["mode"],
                            "color": st["color"],
                        })
                        if len(station_hits) >= 8:
                            break

            for idx, rd in enumerate(self.roads):
                rid = str(rd.get("road_id") or "")
                eff_zh, eff_en, hidden, is_mod = self.effective_name(idx)
                orig_st = self.road_orig_statuses[idx]
                layer_ord = self.road_layers[idx]

                # Apply filter pill
                if flt == "modified" and not is_mod:
                    continue
                elif flt == "proposed" and not (not is_mod and orig_st == ORIG_PROPOSED):
                    continue
                elif flt == "elevated" and layer_ord != LAYER_ELEVATED:
                    continue
                elif flt == "unnamed" and (eff_zh or eff_en):
                    continue
                elif flt == "hidden" and not hidden:
                    continue
                elif flt == "all" and hidden and not ql:
                    # Keep hidden visible when explicitly searched or under modified/hidden filters
                    pass

                # Query matching
                if ql and not coord_hit:
                    zh_lo = eff_zh.lower()
                    en_lo = eff_en.lower()
                    rid_lo = rid.lower()
                    py_full, py_init = self._py_cache.get(eff_zh, ("", "")) if eff_zh else ("", "")
                    if not (
                        ql in zh_lo
                        or ql in en_lo
                        or ql in rid_lo
                        or (py_full and ql in py_full)
                        or (py_init and ql in py_init)
                    ):
                        continue

                bb = self.road_bboxes[idx]
                length_m = float(rd.get("length_m") or 0.0)
                if eff_zh:
                    g = groups.get(eff_zh)
                    if g is None:
                        groups[eff_zh] = {
                            "key": eff_zh,
                            "name_zh": eff_zh,
                            "name_en": eff_en,
                            "ids": [rid],
                            "count": 1,
                            "length_m": length_m,
                            "bbox": [bb[0], bb[1], bb[2], bb[3]],
                            "modified_count": 1 if is_mod else 0,
                            "hidden_count": 1 if hidden else 0,
                            "elevated": layer_ord == LAYER_ELEVATED,
                            "orig_status": orig_st,
                        }
                    else:
                        g["ids"].append(rid)
                        g["count"] += 1
                        g["length_m"] += length_m
                        if bb[0] < g["bbox"][0]:
                            g["bbox"][0] = bb[0]
                        if bb[1] < g["bbox"][1]:
                            g["bbox"][1] = bb[1]
                        if bb[2] > g["bbox"][2]:
                            g["bbox"][2] = bb[2]
                        if bb[3] > g["bbox"][3]:
                            g["bbox"][3] = bb[3]
                        if is_mod:
                            g["modified_count"] += 1
                        if hidden:
                            g["hidden_count"] += 1
                        if eff_en and not g["name_en"]:
                            g["name_en"] = eff_en
                else:
                    if len(unnamed_hits) < limit:
                        unnamed_hits.append({
                            "key": rid,
                            "name_zh": "",
                            "name_en": eff_en,
                            "ids": [rid],
                            "count": 1,
                            "length_m": round(length_m, 1),
                            "bbox": [bb[0], bb[1], bb[2], bb[3]],
                            "modified_count": 1 if is_mod else 0,
                            "hidden_count": 1 if hidden else 0,
                            "elevated": layer_ord == LAYER_ELEVATED,
                            "orig_status": orig_st,
                        })

            grouped_list = list(groups.values())
            for g in grouped_list:
                g["length_m"] = round(g["length_m"], 1)
            grouped_list.sort(key=lambda g: (-g["modified_count"], -g["length_m"], g["name_zh"]))

            results = grouped_list[:limit]
            if len(results) < limit and unnamed_hits:
                unnamed_hits.sort(key=lambda u: (-u["modified_count"], -u["length_m"]))
                results.extend(unnamed_hits[: limit - len(results)])

            return {
                "query": q,
                "filter": flt,
                "coord": coord_hit,
                "stations": station_hits,
                "total_groups": len(grouped_list) + len(unnamed_hits),
                "results": results,
            }

    # ------------------------------------------------------------------
    # Bootstrap / payload getters
    # ------------------------------------------------------------------
    def get_bootstrap(self) -> dict[str, Any]:
        with self._lock:
            elev_count = sum(1 for l in self.road_layers if l == LAYER_ELEVATED)
            prop_count = sum(1 for s in self.road_orig_statuses if s == ORIG_PROPOSED)
            unnamed_count = sum(1 for s in self.road_orig_statuses if s == ORIG_UNNAMED)
            return {
                "readonly": self.readonly,
                "total_roads": len(self.roads),
                "elevated_count": elev_count,
                "proposed_count": prop_count,
                "unnamed_count": unnamed_count,
                "world_bbox": self.world_bbox,
                "regions": self.regions,
                "basemaps": self.basemaps,
                "overrides": self.overrides,
                "summary": self.get_override_summary(),
                "startup_ms": self.startup_ms,
            }

    def _warm_gzip_blobs(self) -> None:
        self.get_geometry_bytes(gzipped=True)
        self.get_meta_bytes(gzipped=True)
        self.get_transit_bytes(gzipped=True)

    def get_geometry_bytes(self, gzipped: bool = True) -> bytes:
        if not gzipped:
            return self._geometry_raw
        if not self._geometry_gz:
            with self._geom_gz_lock:
                if not self._geometry_gz:
                    self._geometry_gz = gzip.compress(self._geometry_raw, compresslevel=1)
        return self._geometry_gz

    def get_meta_bytes(self, gzipped: bool = True) -> bytes:
        if not gzipped:
            return self._meta_raw
        if not self._meta_gz:
            with self._geom_gz_lock:
                if not self._meta_gz:
                    self._meta_gz = gzip.compress(self._meta_raw, compresslevel=1)
        return self._meta_gz

    def get_transit_bytes(self, gzipped: bool = True) -> bytes:
        if not gzipped:
            return self._transit_raw
        if not self._transit_gz:
            with self._geom_gz_lock:
                if not self._transit_gz:
                    self._transit_gz = gzip.compress(self._transit_raw, compresslevel=1)
        return self._transit_gz

    # ------------------------------------------------------------------
    # Safe Background Compile & Live Server Publish Jobs
    # ------------------------------------------------------------------
    def get_job(self, job_id: str) -> Optional[dict[str, Any]]:
        with self._jobs_lock:
            j = self._jobs.get(job_id)
            return dict(j) if j is not None else None

    def start_compile_job(self) -> dict[str, Any]:
        if self.readonly:
            raise PermissionError("当前处于只读浏览模式，无法更新本地路网")
        with self._jobs_lock:
            if self._active_job_id:
                cur = self._jobs.get(self._active_job_id)
                if cur and cur.get("status") == "running":
                    return dict(cur)
            job_id = uuid.uuid4().hex[:12]
            job = {
                "id": job_id,
                "kind": "compile",
                "status": "running",
                "progress": 5,
                "stage": "正在准备路网数据与修改记录…",
                "started_at": time.time(),
                "elapsed_sec": 0.0,
                "result": None,
                "error": None,
            }
            self._jobs[job_id] = job
            self._active_job_id = job_id

        th = threading.Thread(target=self._run_compile_worker, args=(job_id,), daemon=True)
        th.start()
        return dict(job)

    def _update_job(self, job_id: str, **kwargs: Any) -> None:
        with self._jobs_lock:
            job = self._jobs.get(job_id)
            if job is None:
                return
            job.update(kwargs)
            job["elapsed_sec"] = round(time.time() - job["started_at"], 1)

    def _can_use_fast_patch(self) -> bool:
        return self.base_graph_path.is_file() and self.edge_map_path.is_file()

    def _should_use_fast_patch(self) -> bool:
        if self.compile_mode == "fast":
            return True
        if self.compile_mode == "full":
            return False
        # Auto mode: prefer ultra-fast (< 1.5s, < 50 MB RAM) patcher when running on production server
        # or whenever the 470 MB 3D voxel archive is absent, provided base graph + edge map exist.
        vox_archive = self.repo_root / "work/nav_recon/roads/_verified_road_voxels.npz"
        if self._can_use_fast_patch() and (self.local_server1 or not vox_archive.is_file()):
            return True
        return False

    def _execute_compile_subprocess(self, job_id: str, base_pct: int, span_pct: int) -> dict[str, Any]:
        if self._should_use_fast_patch():
            if not self._can_use_fast_patch():
                raise FileNotFoundError("未找到基准导航图谱与路段索引，无法生成图谱")

            def _prog(sub_pct: int, stage: str) -> None:
                self._update_job(job_id, progress=base_pct + int(span_pct * (sub_pct / 100.0)), stage=stage)

            try:
                summary_raw = fast_patch_nav_graph.patch_nav_graph(
                    base_graph_path=self.base_graph_path,
                    edge_map_path=self.edge_map_path,
                    named_path=self.named_path,
                    overrides_path=self.overrides_path,
                    out_path=self.graph_out_path,
                    progress_cb=_prog,
                    roads_list=self.roads,
                )
            except ValueError as exc:
                if "heart lake" in str(exc).lower():
                    raise RuntimeError("路名中存在不规范英文译名（心湖应使用 Sinwoo），已中止生成") from exc
                raise

            ov = summary_raw.get("overrides_applied") or {}
            ts_now = datetime.datetime.now(datetime.timezone.utc).isoformat()
            with self._lock:
                self.last_compile_at = ts_now
            return {
                "total_edges": int(summary_raw.get("total_edges") or 0),
                "total_nodes": int(summary_raw.get("nodes") or 0),
                "total_exits": int(summary_raw.get("exits") or 0),
                "renamed_count": int(ov.get("renamed") or 0),
                "hidden_corridors": int(ov.get("hidden_corridors") or 0),
                "hidden_segments": int(ov.get("hidden_segments") or 0),
                "compile_sec": float(summary_raw.get("compile_sec") or 0.0),
                "file_size_kb": round(int(summary_raw.get("gzip_bytes") or 0) / 1024.0, 1),
            }

        compiler = self.repo_root / "frankrail-nav/tools/compile_nav_graph.py"
        if not compiler.is_file():
            compiler = self.repo_root / "data/compile_nav_graph.py"
        if not compiler.is_file():
            raise FileNotFoundError("未找到本地路网生成工具，请检查工作区目录")

        cmd = [
            sys.executable,
            str(compiler),
            str(self.graph_out_path),
            "--overrides",
            str(self.overrides_path),
            "--repo-root",
            str(self.repo_root),
        ]
        proc = subprocess.Popen(
            cmd,
            cwd=str(self.repo_root),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        stdout_lines: list[str] = []
        assert proc.stdout is not None
        for raw_line in proc.stdout:
            line = raw_line.rstrip()
            stdout_lines.append(line)
            if "[p0.1-init]" in line:
                self._update_job(job_id, progress=base_pct + int(span_pct * 0.15), stage="正在读取地形与道路几何索引…")
            elif "[overrides]" in line:
                self._update_job(job_id, progress=base_pct + int(span_pct * 0.25), stage="正在合并人工路名与移出记录…")
            elif "[stage 3]" in line:
                self._update_job(job_id, progress=base_pct + int(span_pct * 0.45), stage="正在校验全服道路通行连贯性…")
            elif "[stage 3b]" in line:
                self._update_job(job_id, progress=base_pct + int(span_pct * 0.58), stage="正在整理交叉口拓扑连接…")
            elif "[stage 4-t1]" in line:
                self._update_job(job_id, progress=base_pct + int(span_pct * 0.68), stage="正在衔接近距路口与步道…")
            elif "[stage 4-t2]" in line or "[stage 4-t3]" in line:
                self._update_job(job_id, progress=base_pct + int(span_pct * 0.78), stage="正在贯通主干道与隧道出入口…")
            elif "[stage 4-t4]" in line:
                self._update_job(job_id, progress=base_pct + int(span_pct * 0.86), stage="正在优化匝道与立交衔接…")
            elif "[f1-f7-purge]" in line:
                self._update_job(job_id, progress=base_pct + int(span_pct * 0.94), stage="正在清理站台冗余路段并打包数据…")

        stderr_text = proc.stderr.read() if proc.stderr else ""
        rc = proc.wait()
        if rc != 0:
            if "heart lake" in stderr_text.lower():
                raise RuntimeError("路名中存在不规范英文译名（心湖应使用 Sinwoo），已中止生成")
            raise RuntimeError("本地路网生成过程中出现异常，请检查数据完整性后重试")

        # Parse trailing JSON summary object emitted by compiler
        full_out = "\n".join(stdout_lines)
        brace_idx = full_out.rfind("\n{")
        summary_raw: dict[str, Any] = {}
        if brace_idx >= 0:
            try:
                summary_raw = json.loads(full_out[brace_idx + 1 :])
            except Exception:
                summary_raw = {}

        ov = summary_raw.get("overrides_applied") or {}
        ts_now = datetime.datetime.now(datetime.timezone.utc).isoformat()
        with self._lock:
            self.last_compile_at = ts_now

        return {
            "total_edges": int(summary_raw.get("total_edges") or 0),
            "total_nodes": int(summary_raw.get("nodes") or 0),
            "total_exits": int(summary_raw.get("exits") or 0),
            "renamed_count": int(ov.get("renamed") or 0),
            "hidden_corridors": int(ov.get("hidden_corridors") or 0),
            "hidden_segments": int(ov.get("hidden_segments") or 0),
            "compile_sec": float(summary_raw.get("compile_sec") or 0.0),
            "file_size_kb": round(int(summary_raw.get("gzip_bytes") or 0) / 1024.0, 1),
        }

    def _run_compile_worker(self, job_id: str) -> None:
        try:
            res = self._execute_compile_subprocess(job_id, base_pct=10, span_pct=85)
            self._update_job(
                job_id,
                status="done",
                progress=100,
                stage="本地路网已更新完成",
                result=res,
            )
        except Exception as exc:
            self._update_job(
                job_id,
                status="error",
                progress=100,
                stage="本地路网更新失败",
                error=str(exc),
            )

    def start_publish_job(self, confirm: bool) -> dict[str, Any]:
        if self.readonly:
            raise PermissionError("当前处于只读浏览模式，无法同步至服务器")
        if confirm is not True:
            raise ValueError("请先核对修改清单并勾选确认选项，再执行热更新同步")

        with self._jobs_lock:
            if self._active_job_id:
                cur = self._jobs.get(self._active_job_id)
                if cur and cur.get("status") == "running":
                    return dict(cur)
            job_id = uuid.uuid4().hex[:12]
            job = {
                "id": job_id,
                "kind": "publish",
                "status": "running",
                "progress": 5,
                "stage": "正在创建历史修改备份…",
                "started_at": time.time(),
                "elapsed_sec": 0.0,
                "result": None,
                "error": None,
            }
            self._jobs[job_id] = job
            self._active_job_id = job_id

        th = threading.Thread(target=self._run_publish_worker, args=(job_id,), daemon=True)
        th.start()
        return dict(job)

    def _load_prod_ssh_cmd(self) -> list[str]:
        cfg_path = self.repo_root / "server-ops/game-server.json"
        cfg = json.loads(cfg_path.read_text(encoding="utf-8")) if cfg_path.is_file() else {}
        host = os.environ.get("FRAI_SSH_HOST", cfg.get("host", ""))
        port = str(os.environ.get("FRAI_SSH_PORT", cfg.get("port", 22)))
        user = os.environ.get("FRAI_SSH_USER", cfg.get("user", "root"))
        pw = os.environ.get("FRAI_SSH_PASSWORD", cfg.get("password", ""))
        hostkey = os.environ.get("FRAI_SSH_HOSTKEY", cfg.get("hostkey_ed25519_sha256", ""))
        if not host or not pw:
            raise RuntimeError("未检测到线上服务器连接配置，无法执行同步")
        cmd = ["plink", "-P", port, "-pw", pw, "-batch"]
        if hostkey:
            cmd += ["-hostkey", hostkey]
        cmd.append(f"{user}@{host}")
        return cmd

    def _trigger_local_frai_cmd(self, command_text: str) -> str:
        """Send a command directly to local server1 FrankRailAI HTTP API (zero server restart)."""
        if not self.server1_frai_config.is_file():
            raise RuntimeError("未检测到本机游戏服务器指令接口配置，无法自动重载")
        cfg = json.loads(self.server1_frai_config.read_text(encoding="utf-8"))
        port = int(cfg.get("apiPort") or 25590)
        token = str(cfg.get("apiToken") or "")
        if not token:
            raise RuntimeError("本机游戏服务器指令凭证缺失，无法自动重载")
        url = f"http://127.0.0.1:{port}/cmd"
        req = urllib.request.Request(
            url,
            data=command_text.encode("utf-8"),
            headers={"X-Token": token, "Content-Type": "text/plain; charset=utf-8"},
            method="POST",
        )
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                body = resp.read().decode("utf-8", "replace").strip()
                if not (200 <= resp.status < 300):
                    raise RuntimeError(f"游戏服务器重载响应异常 ({resp.status})")
                return body
        except urllib.error.HTTPError as exc:
            raise RuntimeError(f"游戏服务器拒绝重载请求 ({exc.code})") from exc
        except Exception as exc:
            raise RuntimeError("无法连接本机游戏服务器执行热更新，请确认服务器运行正常") from exc

    def _swap_local_server1_graph(self, blob: bytes) -> str:
        """Atomically back up and replace server1 nav_graph.bin.gz (preserving mc1:minecraft 0664)."""
        target = self.server1_nav_graph
        target.parent.mkdir(parents=True, exist_ok=True)

        # 1. Timestamped server backup (keep latest 20 auto-backups)
        stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%d_%H%M%S")
        backup_name = ""
        if target.is_file():
            self.server1_backup_dir.mkdir(parents=True, exist_ok=True)
            b_path = self.server1_backup_dir / f"nav_graph_auto_{stamp}.bin.gz"
            shutil.copy2(target, b_path)
            backup_name = b_path.name
            old_backups = sorted(self.server1_backup_dir.glob("nav_graph_auto_*.bin.gz"))
            for stale in old_backups[:-20]:
                try:
                    stale.unlink()
                except OSError:
                    pass

        # 2. Preserve existing owner (mc1:minecraft) when running as root on Linux
        orig_uid, orig_gid = -1, -1
        if target.is_file():
            try:
                st = target.stat()
                orig_uid, orig_gid = st.st_uid, st.st_gid
            except OSError:
                pass
        elif target.parent.is_dir():
            try:
                st = target.parent.stat()
                orig_uid, orig_gid = st.st_uid, st.st_gid
            except OSError:
                pass

        # 3. Atomic write + SHA-256 verification + mode 0664
        local_sha = hashlib.sha256(blob).hexdigest()
        tmp_path = target.with_suffix(".gz.tmp")
        with tmp_path.open("wb") as f:
            f.write(blob)
            f.flush()
            os.fsync(f.fileno())
        if hashlib.sha256(tmp_path.read_bytes()).hexdigest() != local_sha:
            try:
                tmp_path.unlink()
            except OSError:
                pass
            raise RuntimeError("图谱文件写入校验失败，已自动保留原版本")
        try:
            os.chmod(tmp_path, 0o664)
        except OSError:
            pass
        if orig_uid >= 0 and orig_gid >= 0 and hasattr(os, "chown"):
            try:
                os.chown(tmp_path, orig_uid, orig_gid)
            except OSError:
                pass
        os.replace(tmp_path, target)
        return backup_name

    def _run_publish_worker(self, job_id: str) -> None:
        try:
            # 1. Timestamped backup
            self._update_job(job_id, progress=8, stage="正在保存当前路名修改历史备份…")
            backup_path = self.create_backup()

            # 2. Compile / fast-patch fresh local graph with latest overrides
            self._update_job(job_id, progress=12, stage="正在基于最新修改生成路网图谱…")
            compile_res = self._execute_compile_subprocess(job_id, base_pct=12, span_pct=63)

            if not self.graph_out_path.is_file():
                raise RuntimeError("路网图谱文件未生成，已中止同步")

            blob = self.graph_out_path.read_bytes()

            if self.local_server1:
                # 3a. Local atomic backup + swap into server1 config directory
                self._update_job(job_id, progress=80, stage="正在备份旧版本并原子替换游戏服路网…")
                srv_backup = self._swap_local_server1_graph(blob)

                # 4a. Direct localhost FrankRailAI hot-reload (ZERO server1 restart!)
                self._update_job(job_id, progress=92, stage="正在通知游戏服务器执行无重启热更新…")
                self._trigger_local_frai_cmd("nav reload")

                self._update_job(
                    job_id,
                    status="done",
                    progress=100,
                    stage="已成功同步并热更新至游戏服务器！",
                    result={
                        **compile_res,
                        "backup_created": srv_backup or (backup_path.name if backup_path else ""),
                        "reloaded": True,
                    },
                )
                return

            # 3b. Remote SSH atomic upload with SHA-256 verification
            self._update_job(job_id, progress=80, stage="正在安全上传最新路网至游戏服务器…")
            local_sha = hashlib.sha256(blob).hexdigest()
            remote_dir = os.path.dirname(PROD_NAV_GRAPH_REMOTE)
            remote_tmp = PROD_NAV_GRAPH_REMOTE + ".tmp"
            upload_script = (
                f"set -e; mkdir -p '{remote_dir}'; cat > '{remote_tmp}'; "
                f"RSHA=$(sha256sum '{remote_tmp}' | awk '{{print $1}}'); "
                f"if [ \"$RSHA\" != \"{local_sha}\" ]; then rm -f '{remote_tmp}'; exit 11; fi; "
                f"mv -f '{remote_tmp}' '{PROD_NAV_GRAPH_REMOTE}'; echo OK"
            )
            ssh_cmd = self._load_prod_ssh_cmd()
            up_proc = subprocess.run(
                ssh_cmd + [upload_script],
                input=blob,
                capture_output=True,
                timeout=180,
            )
            if up_proc.returncode != 0:
                raise RuntimeError("上传路网文件至服务器时连接异常，已自动保留原版本")

            # 4b. Hot-reload via frai.py --prod cmd "nav reload"
            self._update_job(job_id, progress=92, stage="正在通知服务器执行无重启热更新…")
            frai_cli = self.repo_root / "frankrailai/cli/frai.py"
            rel_proc = subprocess.run(
                [sys.executable, str(frai_cli), "--prod", "cmd", "nav reload"],
                cwd=str(self.repo_root),
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=90,
            )
            if rel_proc.returncode != 0:
                raise RuntimeError("路网文件已上传，但触发服务器热更新指令失败，请稍后重试")

            self._update_job(
                job_id,
                status="done",
                progress=100,
                stage="已成功同步并热更新至游戏服务器！",
                result={
                    **compile_res,
                    "backup_created": backup_path.name if backup_path else "",
                    "reloaded": True,
                },
            )
        except Exception as exc:
            self._update_job(
                job_id,
                status="error",
                progress=100,
                stage="同步至服务器未完成",
                error=str(exc),
            )
