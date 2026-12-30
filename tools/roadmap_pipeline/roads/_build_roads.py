#!/usr/bin/env python3
"""Local 3D Hybrid Road Network, Seeded Palette Learner, Urban-Canyon Morphology Filter,
Polyline & Junction Extractor for FrankRail (world2) — v4 Production Builder.

Consumes:
  - _world2_hybrid_voxels.bin + _world2_hybrid_meta.json (7-byte `<BhHH` material-agnostic walkable columns)
  - _stations_ref.json (516 live MTR stations)
  - _rails_ref.json (14,704 live MTR rail splines for exact 3D RailMath railway & airport-runway subtraction)
  - ../signs_transit/signs_raw.json & ../signs_transit/transit_exits.json (ground-truth palette seeds)
Produces:
  - work/nav_recon/roads/roads_raw.json
  - work/nav_recon/roads/_verified_road_voxels.npz (3D verified road voxels for P0.1 compiler corridor test)
"""
from __future__ import annotations

import collections
import datetime
import gc
import gzip
import json
import math
import os
import struct
import sys
import time
import zlib
from typing import Any, Dict, List, Optional, Sequence, Set, Tuple

import numpy as np
from scipy import ndimage as ndi
from scipy.sparse import coo_matrix
from scipy.sparse.csgraph import connected_components
from skimage.morphology import skeletonize

HERE = os.path.dirname(os.path.abspath(__file__))
RECON = os.path.abspath(os.path.join(HERE, ".."))
ROOT = os.path.abspath(os.path.join(HERE, "..", "..", ".."))
HSR_DIR = os.path.join(ROOT, "frankrailai", "work", "hsr")
if HSR_DIR not in sys.path:
    sys.path.insert(0, HSR_DIR)
from railmath import DEG, RailMath  # type: ignore  # noqa: E402

BIN_PATH = os.path.join(HERE, "_world2_hybrid_voxels.bin")
META_PATH = os.path.join(HERE, "_world2_hybrid_meta.json")
STATIONS_PATH = os.path.join(HERE, "_stations_ref.json")
RAILS_PATH = os.path.join(HERE, "_rails_ref.json")
SIGNS_PATH = os.path.join(RECON, "signs_transit", "signs_raw.json")
TRANSIT_PATH = os.path.join(RECON, "signs_transit", "transit_exits.json")
RAW_PULL_PATH = os.path.join(RECON, "signs_transit", "_raw_pull.json.gz")
OUT_JSON = os.path.join(HERE, "roads_raw.json")
OUT_VERIFIED_NPZ = os.path.join(HERE, "_verified_road_voxels.npz")

LAWN_TURF_MIMICS: Set[str] = {
    "minecraft:green_wool", "minecraft:lime_wool",
    "minecraft:green_terracotta", "minecraft:lime_terracotta",
    "minecraft:green_concrete_powder", "minecraft:lime_concrete_powder",
}

RAW_CAVE_ROCK_BLOCKS: Set[str] = {
    "minecraft:stone", "minecraft:deepslate", "minecraft:tuff",
    "minecraft:granite", "minecraft:diorite", "minecraft:andesite",
    "minecraft:gravel", "minecraft:dirt", "minecraft:coarse_dirt",
}

BIOME_TERRAIN_BLOCKS: Set[str] = RAW_CAVE_ROCK_BLOCKS | {
    "minecraft:calcite", "minecraft:smooth_basalt", "minecraft:obsidian", "minecraft:crying_obsidian",
    "minecraft:magma_block", "minecraft:rooted_dirt", "minecraft:podzol",
    "minecraft:sandstone", "minecraft:red_sandstone",
    "minecraft:terracotta", "minecraft:white_terracotta", "minecraft:orange_terracotta",
    "minecraft:yellow_terracotta", "minecraft:red_terracotta", "minecraft:brown_terracotta",
    "minecraft:light_gray_terracotta",
    "minecraft:raw_iron_block", "minecraft:raw_copper_block", "minecraft:bone_block",
}

ANCHOR_ROAD_PRIORS: Set[str] = {
    "minecraft:gray_concrete", "minecraft:black_concrete", "minecraft:light_gray_concrete",
    "minecraft:gray_concrete_powder", "minecraft:black_concrete_powder", "minecraft:light_gray_concrete_powder",
    "minecraft:gray_wool", "minecraft:black_wool",
    "minecraft:cyan_terracotta", "minecraft:gray_terracotta", "minecraft:black_terracotta",
    "minecraft:ochre_froglight", "minecraft:pearlescent_froglight", "minecraft:verdant_froglight",
    "minecraft:dirt_path",
    "automobility:grass_off_road", "automobility:dirt_off_road",
    "automobility:sand_off_road", "automobility:snow_off_road",
}

URBAN_PAVING_PRIORS: Set[str] = {
    "minecraft:white_concrete", "minecraft:yellow_concrete",
    "minecraft:white_concrete_powder", "minecraft:yellow_concrete_powder",
    "minecraft:white_wool", "minecraft:yellow_wool",
    "minecraft:smooth_stone", "minecraft:smooth_stone_slab", "minecraft:stone_slab",
    "minecraft:cobblestone", "minecraft:mossy_cobblestone", "minecraft:cobblestone_slab", "minecraft:mossy_cobblestone_slab",
    "minecraft:infested_cobblestone",
    "minecraft:stone_bricks", "minecraft:mossy_stone_bricks", "minecraft:cracked_stone_bricks",
    "minecraft:chiseled_stone_bricks", "minecraft:stone_brick_slab", "minecraft:mossy_stone_brick_slab",
    "minecraft:polished_andesite", "minecraft:polished_andesite_slab", "minecraft:andesite_slab",
    "minecraft:polished_diorite", "minecraft:polished_diorite_slab",
    "minecraft:polished_deepslate", "minecraft:polished_deepslate_slab",
    "minecraft:deepslate_bricks", "minecraft:deepslate_brick_slab",
    "minecraft:deepslate_tiles", "minecraft:deepslate_tile_slab", "minecraft:cobbled_deepslate_slab",
    "minecraft:polished_blackstone", "minecraft:polished_blackstone_slab",
    "minecraft:polished_blackstone_bricks", "minecraft:polished_blackstone_brick_slab",
    "minecraft:cracked_polished_blackstone_bricks", "minecraft:blackstone_slab",
    "minecraft:mud_bricks", "minecraft:mud_brick_slab", "minecraft:packed_mud",
    "minecraft:bricks", "minecraft:brick_slab",
    "minecraft:smooth_sandstone", "minecraft:smooth_sandstone_slab", "minecraft:sandstone_slab",
    "minecraft:cut_sandstone", "minecraft:cut_sandstone_slab",
    "minecraft:quartz_slab", "minecraft:smooth_quartz_slab",
    "minecraft:iron_block",
}

ENGINEERED_TUNNEL_BLOCKS: Set[str] = ANCHOR_ROAD_PRIORS | URBAN_PAVING_PRIORS | {
    "minecraft:light_gray_wool", "minecraft:calcite", "minecraft:red_nether_bricks",
    "minecraft:warped_hyphae", "minecraft:crimson_hyphae", "minecraft:quartz_block",
}

LOG_PAVE_BLOCKS: Set[str] = {
    "minecraft:oak_log", "minecraft:birch_log", "minecraft:spruce_log",
    "minecraft:dark_oak_log", "minecraft:jungle_log", "minecraft:acacia_log",
    "minecraft:mangrove_log", "minecraft:cherry_log",
    "minecraft:stripped_oak_log", "minecraft:stripped_birch_log",
    "minecraft:stripped_spruce_log", "minecraft:stripped_dark_oak_log",
}

MARKING_BLOCKS: Set[str] = {
    "minecraft:white_concrete", "minecraft:yellow_concrete",
    "minecraft:white_concrete_powder", "minecraft:yellow_concrete_powder",
    "minecraft:white_wool", "minecraft:yellow_wool",
    "minecraft:white_terracotta", "minecraft:yellow_terracotta",
}


def base_prior(nm: str) -> float:
    if nm in ANCHOR_ROAD_PRIORS:
        return 0.92
    if nm in URBAN_PAVING_PRIORS:
        return 0.65
    if nm.endswith("_slab") or nm.endswith("_stairs"):
        return 0.35
    return 0.16


def semantic_bucket(nm: str, is_stair: bool = False) -> int:
    """Semantic palette category (1..25) for downstream surface_palette & archetype labels."""
    if nm in ("minecraft:gray_concrete", "minecraft:black_concrete", "minecraft:light_gray_concrete", "minecraft:cyan_concrete"):
        return 1
    if nm in ("minecraft:gray_concrete_powder", "minecraft:black_concrete_powder", "minecraft:light_gray_concrete_powder"):
        return 2
    if nm in ("minecraft:cyan_terracotta", "minecraft:gray_terracotta", "minecraft:black_terracotta", "minecraft:light_gray_terracotta"):
        return 3
    if nm in ("minecraft:gray_wool", "minecraft:black_wool", "minecraft:light_gray_wool"):
        return 4
    if nm in MARKING_BLOCKS:
        return 5
    if "blackstone" in nm or "deepslate" in nm or nm in ("minecraft:warped_hyphae", "minecraft:crimson_hyphae", "minecraft:smooth_basalt", "minecraft:ancient_debris"):
        return 6
    if nm == "minecraft:ochre_froglight":
        return 7
    if nm in ("minecraft:pearlescent_froglight", "minecraft:verdant_froglight"):
        return 8
    if nm == "minecraft:dirt_path":
        return 9
    if "cobblestone" in nm:
        return 10
    if "stone_brick" in nm and not is_stair:
        return 11
    if nm in ("minecraft:smooth_stone", "minecraft:smooth_stone_slab", "minecraft:stone_slab"):
        return 12
    if "andesite" in nm and nm != "minecraft:andesite":
        return 13
    if "diorite" in nm or "quartz" in nm or nm == "minecraft:calcite":
        return 14
    if "sandstone" in nm or "mud" in nm or "brick" in nm or nm == "minecraft:brown_mushroom_block":
        return 15
    if any(w in nm for w in ("spruce_", "oak_", "dark_oak_", "birch_", "acacia_", "jungle_", "mangrove_", "bamboo_", "cherry_")) and ("_slab" in nm or "_planks" in nm):
        return 16
    if nm == "minecraft:iron_block" or "copper" in nm:
        return 17
    if nm in ("minecraft:stone", "minecraft:andesite", "minecraft:tuff"):
        return 18
    if nm in ("minecraft:gravel", "minecraft:coarse_dirt", "minecraft:rooted_dirt", "minecraft:podzol"):
        return 19
    if is_stair or nm.endswith("_stairs"):
        return 20
    if nm in ("minecraft:ice", "minecraft:packed_ice", "minecraft:blue_ice"):
        return 21
    if nm.startswith("automobility:"):
        return 22
    if nm == "minecraft:water":
        return 23
    if nm in LOG_PAVE_BLOCKS:
        return 24
    return 25


def pack_keys(x: np.ndarray, z: np.ndarray, y: np.ndarray) -> np.ndarray:
    return (
        ((x.astype(np.int64) + 65536) << 32)
        | ((z.astype(np.int64) + 65536) << 12)
        | (y.astype(np.int64) + 512)
    )


def load_hybrid_voxels() -> Dict[str, Any]:
    t0 = time.time()
    with open(META_PATH, encoding="utf-8") as f:
        meta = json.load(f)

    hdr_unpack = struct.Struct("<iiI").unpack_from
    vox_dtype = np.dtype([("lxz", "<u1"), ("y", "<i2"), ("pid", "<u2"), ("flags", "<u2")])

    global_pal: List[str] = ["minecraft:air"]
    global_pmap: Dict[str, int] = {"minecraft:air": 0}

    def intern_blk(nm: str) -> int:
        gid = global_pmap.get(nm)
        if gid is None:
            gid = len(global_pal)
            global_pal.append(nm)
            global_pmap[nm] = gid
        return gid

    tot_vox = int(sum(int(r["voxels"]) for r in meta["regions"] if r["length"] > 0 and r["voxels"] > 0))
    x = np.empty(tot_vox, dtype=np.int32)
    y = np.empty(tot_vox, dtype=np.int16)
    z = np.empty(tot_vox, dtype=np.int32)
    fid = np.empty(tot_vox, dtype=np.uint16)
    flags = np.empty(tot_vox, dtype=np.uint16)
    tidx = np.empty(tot_vox, dtype=np.int16)
    tiles_meta: List[Dict[str, Any]] = []
    wpos = 0

    with open(BIN_PATH, "rb") as bf:
        for reg in meta["regions"]:
            if reg["length"] <= 0 or reg["voxels"] <= 0:
                continue
            t_idx = len(tiles_meta)
            rx = int(reg.get("rx", int(reg["mca"].split(".")[1])))
            rz = int(reg.get("rz", int(reg["mca"].split(".")[2])))
            tiles_meta.append({"mca": reg["mca"], "rx": rx, "rz": rz})

            local_pal = reg.get("pal") or ["minecraft:air"]
            l2g = np.array([intern_blk(str(s)) for s in local_pal], dtype=np.uint16)

            bf.seek(reg["offset"])
            rbuf = zlib.decompress(bf.read(reg["length"]))
            pos = 0
            n_rbuf = len(rbuf)
            c_cxs: List[int] = []
            c_czs: List[int] = []
            c_ns: List[int] = []
            c_slices: List[bytes] = []
            while pos < n_rbuf:
                cx, cz, nv = hdr_unpack(rbuf, pos)
                pos += 12
                end = pos + nv * 7
                c_cxs.append(cx)
                c_czs.append(cz)
                c_ns.append(nv)
                c_slices.append(rbuf[pos:end])
                pos = end

            if not c_slices:
                continue
            vox = np.frombuffer(b"".join(c_slices), dtype=vox_dtype)
            n_cur = len(vox)
            ns_arr = np.array(c_ns, dtype=np.int32)
            cx_rep = np.repeat(np.array(c_cxs, dtype=np.int32), ns_arr)
            cz_rep = np.repeat(np.array(c_czs, dtype=np.int32), ns_arr)

            w_end = wpos + n_cur
            x[wpos:w_end] = (cx_rep << 4) + (vox["lxz"].astype(np.int32) >> 4)
            z[wpos:w_end] = (cz_rep << 4) + (vox["lxz"].astype(np.int32) & 15)
            y[wpos:w_end] = vox["y"].astype(np.int16)
            fid[wpos:w_end] = l2g[np.minimum(vox["pid"], len(l2g) - 1)]
            flags[wpos:w_end] = vox["flags"].astype(np.uint16)
            tidx[wpos:w_end] = t_idx
            wpos = w_end

    if wpos < tot_vox:
        x, y, z = x[:wpos], y[:wpos], z[:wpos]
        fid, flags, tidx = fid[:wpos], flags[:wpos], tidx[:wpos]

    print(
        f"[load] Unpacked {len(x):,d} hybrid voxels across {len(tiles_meta):,d} active MCAs "
        f"(global palette={len(global_pal):,d} blocks) in {time.time()-t0:.2f}s",
        flush=True,
    )
    return {
        "x": x, "y": y, "z": z, "fid": fid, "flags": flags, "tidx": tidx,
        "pal": global_pal, "pmap": global_pmap, "tiles": tiles_meta, "meta": meta,
    }


def subtract_mtr_rail_envelopes(
    x: np.ndarray,
    y: np.ndarray,
    z: np.ndarray,
    flags: np.ndarray,
    fid: Optional[np.ndarray] = None,
    mark_gids: Optional[np.ndarray] = None,
) -> Tuple[np.ndarray, np.ndarray]:
    t0 = time.time()
    keep_rail = np.ones(len(x), dtype=bool)
    keep_plat = np.ones(len(x), dtype=bool)
    preserve_crossing = ((flags & 3) != 0) | ((flags & 1024) != 0)
    if fid is not None and mark_gids is not None:
        preserve_crossing = preserve_crossing | mark_gids[fid]

    if os.path.isfile(RAILS_PATH):
        with open(RAILS_PATH, encoding="utf-8") as f:
            rails = json.load(f)

        train_q: List[Tuple[int, int, int]] = []
        air_q: List[Tuple[int, int, int]] = []

        for r in rails:
            x1, y1, z1, a1, x2, y2, z2, a2, shape, vr, mode, is_inv = r[:12]
            pts: List[Tuple[float, float, float]] = []
            if a1 in DEG and a2 in DEG and (x1 != x2 or z1 != z2):
                try:
                    rm = RailMath((x1, y1, z1), a1, (x2, y2, z2), a2, shape=shape, vr=float(vr or 0.0))
                    if rm.valid and rm.length() < 8000:
                        step = 6.0 if mode == "AIRPLANE" else 2.0
                        pts = rm.samples(step=step)
                except Exception:
                    pts = []
            if not pts:
                dist = max(1.0, math.hypot(x2 - x1, z2 - z1))
                step = 6.0 if mode == "AIRPLANE" else 2.0
                n_st = max(1, int(math.ceil(dist / step)))
                pts = [(x1 + (x2 - x1) * i / n_st, y1 + (y2 - y1) * i / n_st, z1 + (z2 - z1) * i / n_st) for i in range(n_st + 1)]

            if mode == "AIRPLANE":
                if min(y1, y2) <= 165 and abs(y2 - y1) <= 12:
                    for px, py, pz in pts:
                        bx, by, bz = int(px) >> 3, int(py) >> 2, int(pz) >> 3
                        for dx in range(-2, 3):
                            for dz in range(-2, 3):
                                for dy in (-1, 0):
                                    air_q.append((bx + dx, bz + dz, by + dy))
            else:
                if is_inv:
                    continue
                for px, py, pz in pts:
                    bx, by, bz = int(px) >> 1, int(round(py)), int(pz) >> 1
                    for dx in (-1, 0, 1):
                        for dz in (-1, 0, 1):
                            for dy in (-1, 0, 1):
                                train_q.append((bx + dx, bz + dz, by + dy))

        if train_q:
            tq_arr = np.array(train_q, dtype=np.int64)
            t_keys = np.unique(((tq_arr[:, 0] + 65536) << 32) | ((tq_arr[:, 1] + 65536) << 12) | (tq_arr[:, 2] + 512))
            vq_keys = (((x.astype(np.int64) >> 1) + 65536) << 32) | (((z.astype(np.int64) >> 1) + 65536) << 12) | (y.astype(np.int64) + 512)
            idx = np.searchsorted(t_keys, vq_keys)
            valid = idx < len(t_keys)
            hit_train = valid & (t_keys[np.where(valid, idx, 0)] == vq_keys) & (~preserve_crossing)
            keep_rail &= ~hit_train

        if air_q:
            aq_arr = np.array(air_q, dtype=np.int64)
            a_keys = np.unique(((aq_arr[:, 0] + 65536) << 32) | ((aq_arr[:, 1] + 65536) << 12) | (aq_arr[:, 2] + 512))
            va_keys = (((x.astype(np.int64) >> 3) + 65536) << 32) | (((z.astype(np.int64) >> 3) + 65536) << 12) | (((y.astype(np.int64) >> 2) + 512))
            idx_a = np.searchsorted(a_keys, va_keys)
            valid_a = idx_a < len(a_keys)
            hit_air = valid_a & (a_keys[np.where(valid_a, idx_a, 0)] == va_keys) & (~preserve_crossing)
            keep_rail &= ~hit_air

    # Layer 1 (#239): Subtract MTR station platform decks/islands & elevated station canopies
    if os.path.isfile(RAW_PULL_PATH):
        street_mode_pids: Set[int] = set()
        if os.path.isfile(TRANSIT_PATH):
            with open(TRANSIT_PATH, encoding="utf-8") as tf:
                tr_d = json.load(tf)
            for rt in tr_d.get("routes", []):
                if rt.get("nav_mode") in ("light_rail", "bus"):
                    for stp in rt.get("stops", []):
                        street_mode_pids.add(int(stp["platform_id"]))

        with gzip.open(RAW_PULL_PATH, "rt", encoding="utf-8") as rpf:
            md = json.load(rpf).get("mtr_data") or {}
        st_boxes: List[Tuple[int, int, int, int, int, int]] = []  # (area, sid, x1, x2, z1, z2)
        for st in md.get("stations", []):
            p1, p2 = st.get("position1") or {}, st.get("position2") or {}
            sx1, sx2 = min(int(p1.get("x", 0)), int(p2.get("x", 0))), max(int(p1.get("x", 0)), int(p2.get("x", 0)))
            sz1, sz2 = min(int(p1.get("z", 0)), int(p2.get("z", 0))), max(int(p1.get("z", 0)), int(p2.get("z", 0)))
            dx_s, dz_s = sx2 - sx1, sz2 - sz1
            if dx_s <= 300 and dz_s <= 300:
                st_boxes.append(((dx_s + 1) * (dz_s + 1), int(st["id"]), sx1, sx2, sz1, sz2))
        st_boxes.sort(key=lambda t: t[0])

        st_plats: Dict[int, List[Tuple[int, int, int, int, int, bool]]] = collections.defaultdict(list)
        for pl in md.get("platforms", []):
            pid = int(pl["id"])
            p1, p2 = pl.get("position1") or {}, pl.get("position2") or {}
            px1, px2 = min(int(p1.get("x", 0)), int(p2.get("x", 0))), max(int(p1.get("x", 0)), int(p2.get("x", 0)))
            pz1, pz2 = min(int(p1.get("z", 0)), int(p2.get("z", 0))), max(int(p1.get("z", 0)), int(p2.get("z", 0)))
            py = int(round(0.5 * (int(p1.get("y", 0)) + int(p2.get("y", 0)))))
            pmx, pmz = 0.5 * (px1 + px2), 0.5 * (pz1 + pz2)
            owner_sid = -pid
            for _, sid, sx1, sx2, sz1, sz2 in st_boxes:
                if sx1 - 6 <= pmx <= sx2 + 6 and sz1 - 6 <= pmz <= sz2 + 6:
                    owner_sid = sid
                    break
            is_street_mode = (pid in street_mode_pids) or (pl.get("transportMode") == "BUS")
            st_plats[owner_sid].append((px1, px2, pz1, pz2, py, is_street_mode))

        # Group platforms per station by |dy| <= 4 into cluster boxes: (x1, x2, z1, z2, by1, by2, all_street)
        plat_clusters: List[Tuple[int, int, int, int, int, int, bool]] = []
        for sid, plist in st_plats.items():
            plist.sort(key=lambda t: t[4])
            groups: List[List[Tuple[int, int, int, int, int, bool]]] = []
            for item in plist:
                if not groups or abs(item[4] - groups[-1][-1][4]) > 4:
                    groups.append([item])
                else:
                    groups[-1].append(item)
            for grp in groups:
                bx1 = min(g[0] for g in grp) - 5
                bx2 = max(g[1] for g in grp) + 5
                bz1 = min(g[2] for g in grp) - 5
                bz2 = max(g[3] for g in grp) + 5
                by1 = min(g[4] for g in grp)
                by2 = max(g[4] for g in grp)
                if bx2 - bx1 > 260 or bz2 - bz1 > 260:
                    for g in grp:
                        plat_clusters.append((g[0] - 5, g[1] + 5, g[2] - 5, g[3] + 5, g[4], g[4], g[5]))
                else:
                    plat_clusters.append((bx1, bx2, bz1, bz2, by1, by2, all(g[5] for g in grp)))

        # Fast chunk-indexed subtraction for platform decks & elevated canopies
        ch_key = (((x >> 4).astype(np.int64) + 32768) << 16) | ((z >> 4).astype(np.int64) + 32768)
        c_ord = np.argsort(ch_key)
        c_s = ch_key[c_ord]
        u_ck, st_ck = np.unique(c_s, return_index=True)
        en_ck = np.append(st_ck[1:], len(c_ord))
        ck_map = {int(k): (int(s), int(e)) for k, s, e in zip(u_ck.tolist(), st_ck.tolist(), en_ck.tolist())}

        is_hollow_v = (flags & 32) != 0
        for bx1, bx2, bz1, bz2, by1, by2, all_street in plat_clusters:
            for cx in range(bx1 >> 4, (bx2 >> 4) + 1):
                for cz in range(bz1 >> 4, (bz2 >> 4) + 1):
                    sl_pair = ck_map.get(((cx + 32768) << 16) | (cz + 32768))
                    if sl_pair is None:
                        continue
                    sl = c_ord[sl_pair[0] : sl_pair[1]]
                    in_xz = (x[sl] >= bx1) & (x[sl] <= bx2) & (z[sl] >= bz1) & (z[sl] <= bz2) & (~preserve_crossing[sl])
                    if not np.any(in_xz):
                        continue
                    sub_sl = sl[in_xz]
                    ys_s = y[sub_sl]
                    # Platform deck band [by1-2, by2+3]: exempt street-level light_rail/bus ONLY when ground-level (not elevated!)
                    in_deck = (ys_s >= by1 - 2) & (ys_s <= by2 + 3)
                    if all_street and by2 < 68:
                        in_deck &= is_hollow_v[sub_sl]
                    hit_p = in_deck
                    # Elevated station canopies [by2+4, by2+18] for platforms at y >= 62 (hollow roofs above air)
                    if by2 >= 62:
                        hit_p = hit_p | ((ys_s >= by2 + 4) & (ys_s <= by2 + 18) & is_hollow_v[sub_sl])
                    if np.any(hit_p):
                        keep_plat[sub_sl[hit_p]] = False
        del ch_key, c_ord, c_s, u_ck, st_ck, en_ck, ck_map

    print(
        f"[rail-sub] Subtracted {int(np.sum(~keep_rail)):,d} MTR track-bed/runway + "
        f"{int(np.sum(~keep_plat)):,d} station platform/canopy voxels in {time.time()-t0:.2f}s",
        flush=True,
    )
    return keep_rail, keep_plat


def build_3d_edges(
    x: np.ndarray,
    y: np.ndarray,
    z: np.ndarray,
    is_stair_or_slope: np.ndarray,
    allow_diag: bool = True,
) -> Tuple[np.ndarray, np.ndarray]:
    n = len(x)
    if n == 0:
        return np.empty(0, dtype=np.int32), np.empty(0, dtype=np.int32)
    keys = pack_keys(x, z, y)
    order = np.argsort(keys).astype(np.int32)
    s_keys = keys[order]
    del keys

    dirs = [(1, 0), (0, 1)]
    if allow_diag:
        dirs += [(1, 1), (1, -1)]

    us: List[np.ndarray] = []
    vs: List[np.ndarray] = []

    for dx, dz in dirs:
        for dy in (-1, 0, 1):
            t_keys = pack_keys(x + dx, z + dz, y + dy)
            idx = np.searchsorted(s_keys, t_keys)
            valid = idx < n
            idx_v = np.where(valid, idx, 0)
            hit = valid & (s_keys[idx_v] == t_keys)
            del t_keys, idx, valid
            if np.any(hit):
                us.append(np.nonzero(hit)[0].astype(np.int32))
                vs.append(order[idx_v[hit]])
            del idx_v, hit

        if np.any(is_stair_or_slope):
            st_idx = np.nonzero(is_stair_or_slope)[0].astype(np.int32)
            for dy in (-2, 2):
                t_keys = pack_keys(x[st_idx] + dx, z[st_idx] + dz, y[st_idx] + dy)
                idx = np.searchsorted(s_keys, t_keys)
                valid = idx < n
                idx_v = np.where(valid, idx, 0)
                hit = valid & (s_keys[idx_v] == t_keys)
                del t_keys, idx, valid
                if np.any(hit):
                    us.append(st_idx[hit])
                    vs.append(order[idx_v[hit]])
                del idx_v, hit

    del s_keys, order
    if not us:
        return np.empty(0, dtype=np.int32), np.empty(0, dtype=np.int32)
    u_out = np.concatenate(us)
    del us
    v_out = np.concatenate(vs)
    del vs
    return u_out, v_out


def components_from_edges(n: int, u: np.ndarray, v: np.ndarray) -> Tuple[int, np.ndarray]:
    if n == 0:
        return 0, np.empty(0, dtype=np.int32)
    if len(u) == 0:
        return n, np.arange(n, dtype=np.int32)
    g = coo_matrix((np.ones(len(u), dtype=np.uint8), (u, v)), shape=(n, n))
    n_comp, labels = connected_components(g, directed=False)
    return int(n_comp), labels.astype(np.int32)


def discover_land_road_voxels_hybrid(data: Dict[str, Any]) -> Tuple[np.ndarray, np.ndarray]:
    """Server-wide Hybrid Seeded-Palette + 3D Urban-Canyon + Ground-Portal Rooftop Discovery."""
    t0 = time.time()
    x, y, z = data["x"], data["y"], data["z"]
    fid, flg, tidx_arr = data["fid"], data["flags"], data["tidx"]
    pal, pmap, tiles = data["pal"], data["pmap"], data["tiles"]
    n_pal = len(pal)

    non_land_gids = np.array([
        nm in ("minecraft:water", "minecraft:ice", "minecraft:packed_ice", "minecraft:blue_ice")
        for nm in pal
    ], dtype=bool)
    turf_mimic_gids = np.array([nm in LAWN_TURF_MIMICS for nm in pal], dtype=bool)
    anchor_gids = np.array([nm in ANCHOR_ROAD_PRIORS for nm in pal], dtype=bool)
    mark_gids = np.array([nm in ("minecraft:white_concrete", "minecraft:yellow_concrete", "minecraft:white_concrete_powder", "minecraft:yellow_concrete_powder", "minecraft:white_wool", "minecraft:yellow_wool") for nm in pal], dtype=bool)

    rail_ok, plat_ok = subtract_mtr_rail_envelopes(x, y, z, flg, fid=fid, mark_gids=mark_gids)
    frog_gids = np.array([nm in ("minecraft:ochre_froglight", "minecraft:pearlescent_froglight", "minecraft:verdant_froglight") for nm in pal], dtype=bool)
    log_gids = np.array([nm in LOG_PAVE_BLOCKS for nm in pal], dtype=bool)
    raw_cave_gids = np.array([nm in RAW_CAVE_ROCK_BLOCKS for nm in pal], dtype=bool)
    biome_gids = np.array([nm in BIOME_TERRAIN_BLOCKS for nm in pal], dtype=bool)
    eng_tun_gids = np.array([nm in ENGINEERED_TUNNEL_BLOCKS for nm in pal], dtype=bool)
    priors_vec = np.array([base_prior(nm) for nm in pal], dtype=np.float32)
    snow_block_gid = pmap.get("minecraft:snow_block", -1)

    near_grass = ((flg & 32768) != 0) & ((flg & 8) == 0)
    in_facade = ((flg & 2048) != 0) & ((flg & 8) == 0)
    in_curb = ((flg & 4096) != 0) & ((flg & 8) == 0)

    # Immediately reject covered/underground raw 1.18 cave rock (45M+ deepslate/stone/tuff/andesite cave voxels)
    cave_floor_gids = np.array([
        nm in (RAW_CAVE_ROCK_BLOCKS | {"minecraft:calcite", "minecraft:smooth_basalt", "minecraft:obsidian", "minecraft:magma_block", "minecraft:rooted_dirt", "minecraft:podzol"})
        for nm in pal
    ], dtype=bool)
    is_raw_underground_cave = ((flg & 8) != 0) & cave_floor_gids[fid] & ((flg & 3) == 0)
    # Also reject deep Y<45 raw cave rock where ceil_dy was 15..28 (solid_above in 1..3 -> bit 13 == 0)
    is_deep_overhang_cave = ((flg & 8192) == 0) & (y < 48) & cave_floor_gids[fid] & ((flg & 3) == 0)

    phys_cand = (
        rail_ok
        & plat_ok
        & (~non_land_gids[fid])
        & (fid > 0)
        & (~(turf_mimic_gids[fid] & near_grass))
        & (~is_raw_underground_cave)
        & (~is_deep_overhang_cave)
    )
    print(
        f"[cave-shield] Rejected {int(np.sum(is_raw_underground_cave | is_deep_overhang_cave)):,d} underground raw cave voxels; "
        f"remaining phys_cand={int(np.sum(phys_cand)):,d}",
        flush=True,
    )

    # Load street signs & station exits as ground-truth seeds
    seed_grid: Dict[Tuple[int, int], List[Tuple[int, int, int]]] = collections.defaultdict(list)
    if os.path.isfile(SIGNS_PATH):
        with open(SIGNS_PATH, encoding="utf-8") as sf:
            for s in json.load(sf).get("signs", []):
                if s.get("category") == "road_sign" or s.get("sub_category") in (
                    "clicksigns_road_sign", "vanilla_street_sign", "vanilla_wayfinding"
                ):
                    sx, sy, sz = int(s.get("x", 0)), int(s.get("y", 0)), int(s.get("z", 0))
                    seed_grid[(sx >> 4, sz >> 4)].append((sx, sy, sz))
    if os.path.isfile(TRANSIT_PATH):
        with open(TRANSIT_PATH, encoding="utf-8") as tf:
            for st in json.load(tf).get("stations", []):
                for ex in st.get("exits", []):
                    ex_x, ex_y, ex_z = int(ex["x"]), int(ex["y"]), int(ex["z"])
                    seed_grid[(ex_x >> 4, ex_z >> 4)].append((ex_x, ex_y, ex_z))

    cidx = np.nonzero(phys_cand)[0]
    cx, cy, cz = x[cidx], y[cidx], z[cidx]
    cfid, cflg, ctidx = fid[cidx], flg[cidx], tidx_arr[cidx]
    c_fac, c_curb, c_grass = in_facade[cidx], in_curb[cidx], near_grass[cidx]

    # Vectorized spatial seed proximity check (`<= 14m XZ, <= 5m Y`) via packed chunk grid
    near_se = np.zeros(len(cidx), dtype=bool)
    c_chx = cx >> 4
    c_chz = cz >> 4
    ch_key = ((c_chx.astype(np.int64) + 32768) << 16) | (c_chz.astype(np.int64) + 32768)
    ch_ord = np.argsort(ch_key)
    ch_s = ch_key[ch_ord]
    uk_ch, st_ch = np.unique(ch_s, return_index=True)
    en_ch = np.append(st_ch[1:], len(ch_ord))
    for uk, st_i, en_i in zip(uk_ch.tolist(), st_ch.tolist(), en_ch.tolist()):
        bx_i = (uk >> 16) - 32768
        bz_i = (uk & 0xFFFF) - 32768
        local_pts = []
        for dbx in (-1, 0, 1):
            for dbz in (-1, 0, 1):
                local_pts.extend(seed_grid.get((bx_i + dbx, bz_i + dbz), ()))
        if not local_pts:
            continue
        sl = ch_ord[st_i:en_i]
        vx_s, vy_s, vz_s = cx[sl], cy[sl], cz[sl]
        hit = np.zeros(len(sl), dtype=bool)
        for sx, sy, sz in local_pts:
            hit |= (np.abs(vx_s - sx) <= 14) & (np.abs(vz_s - sz) <= 14) & (np.abs(vy_s - sy) <= 5)
        near_se[sl[hit]] = True

    # Restrict snow_block strictly to building-lined town street canyons (`隆福镇`) or station exits (rejects `隆福雪场` ski slopes)
    if snow_block_gid >= 0:
        drop_snow = (cfid == snow_block_gid) & (~c_fac) & (~near_se)
        if np.any(drop_snow):
            ks = ~drop_snow
            cidx = cidx[ks]
            cx, cy, cz = cx[ks], cy[ks], cz[ks]
            cfid, cflg, ctidx = cfid[ks], cflg[ks], ctidx[ks]
            c_fac, c_curb, c_grass, near_se = c_fac[ks], c_curb[ks], c_grass[ks], near_se[ks]

    # Contextual timber-log drive validation (`市野路`, `北铁站路`, `水浸街`, `十六机场 井行支路`):
    # keep `*_log` when within <= 2 blocks (`|dy| <= 1`) of froglight / asphalt / dirt_path / stairs!
    log_mask = log_gids[cfid]
    valid_log_vox = np.zeros(len(cidx), dtype=bool)
    if np.any(log_mask):
        log_anch = anchor_gids[cfid] | ((cflg & 259) != 0)
        la_keys = np.sort(pack_keys(cx[log_anch], cz[log_anch], cy[log_anch]))
        l_idx = np.nonzero(log_mask)[0]
        lx_l, ly_l, lz_l = cx[l_idx], cy[l_idx], cz[l_idx]
        l_ok = np.zeros(len(l_idx), dtype=bool)
        if len(la_keys) > 0:
            for dx in range(-2, 3):
                for dz in range(-2, 3):
                    for dy in (-1, 0, 1):
                        tk = pack_keys(lx_l + dx, lz_l + dz, ly_l + dy)
                        si = np.searchsorted(la_keys, tk)
                        v_si = si < len(la_keys)
                        l_ok |= v_si & (la_keys[np.where(v_si, si, 0)] == tk)
        valid_log_vox[l_idx[l_ok]] = True
        # Drop wild unanchored logs not in urban facade canyons
        drop_wild_log = log_mask & (~valid_log_vox) & (~c_fac)
        if np.any(drop_wild_log):
            kl = ~drop_wild_log
            cidx = cidx[kl]
            cx, cy, cz = cx[kl], cy[kl], cz[kl]
            cfid, cflg, ctidx = cfid[kl], cflg[kl], ctidx[kl]
            c_fac, c_curb, c_grass, near_se = c_fac[kl], c_curb[kl], c_grass[kl], near_se[kl]
            valid_log_vox = valid_log_vox[kl]

    # Pre-graph natural biome terrain shield: reject massive un-curbed bare mountain/badlands/desert sheets
    # BEFORE building 3D graphs, while preserving curbed/canyon/seeded/marked gravel, stone, and sandstone highways (e.g. 城湾大道)!
    is_biome_v = biome_gids[cfid]
    if np.any(is_biome_v):
        b_ch_key = (((cx >> 4).astype(np.int64) + 32768) << 16) | ((cz >> 4).astype(np.int64) + 32768)
        u_bck, inv_bck = np.unique(b_ch_key, return_inverse=True)
        raw_b_cnt = np.bincount(inv_bck, weights=(is_biome_v & (~c_fac) & (~near_se)).astype(np.float32), minlength=len(u_bck))
        anch_b_cnt = np.bincount(
            inv_bck,
            weights=(anchor_gids[cfid] | mark_gids[cfid] | near_se | ((cflg & 3) != 0)).astype(np.float32),
            minlength=len(u_bck),
        )
        chunk_has_pave = anch_b_cnt >= 10
        has_road_ctx = c_fac | c_curb | near_se | ((cflg & 1587) != 0) | (chunk_has_pave[inv_bck] & ((cflg & 8) == 0))
        flooded_wild_chunk = (raw_b_cnt >= 175) & (~chunk_has_pave)
        drop_biome = is_biome_v & ((~has_road_ctx) | (flooded_wild_chunk[inv_bck] & (~c_fac) & (~near_se)))
        del b_ch_key, u_bck, inv_bck, raw_b_cnt, anch_b_cnt, chunk_has_pave, flooded_wild_chunk
        if np.any(drop_biome):
            kb = ~drop_biome
            print(f"[biome-shield] Dropped {int(np.sum(drop_biome)):,d} wild mountain/mesa/desert terrain voxels pre-graph", flush=True)
            cidx = cidx[kb]
            cx, cy, cz = cx[kb], cy[kb], cz[kb]
            cfid, cflg, ctidx = cfid[kb], cflg[kb], ctidx[kb]
            c_fac, c_curb, c_grass, near_se = c_fac[kb], c_curb[kb], c_grass[kb], near_se[kb]
            valid_log_vox = valid_log_vox[kb]
            gc.collect()

    # Co-planar Seeded Local-Palette Learning per MCA tile
    is_over_air_hollow = ((cflg & 32) != 0) & ((cflg & 16) == 0) & ((cflg & 3) == 0)
    u_ortho, v_ortho = build_3d_edges(cx, cy, cz, ((cflg & 259) != 0), allow_diag=False)
    gentle_e = np.abs(cy[u_ortho] - cy[v_ortho]) <= 1
    gu, gv = u_ortho[gentle_e], v_ortho[gentle_e]

    seeded_reach = (anchor_gids[cfid] | ((cflg & 3) != 0) | near_se | valid_log_vox) & (~is_over_air_hollow | near_se)
    can_grow = (~is_over_air_hollow) | near_se | ((cflg & 16) != 0)
    for _ in range(12):
        grow_u = seeded_reach[gu] & can_grow[gv]
        grow_v = seeded_reach[gv] & can_grow[gu]
        if not (np.any(grow_u) or np.any(grow_v)):
            break
        seeded_reach[gv[grow_u]] = True
        seeded_reach[gu[grow_v]] = True

    n_tiles = len(tiles)
    tile_aff = np.tile(priors_vec[None, :], (max(1, n_tiles), 1))
    # Group candidate indices by tile index in O(N log N)
    t_ord = np.argsort(ctidx)
    t_sorted = ctidx[t_ord]
    t_uniq, t_st = np.unique(t_sorted, return_index=True)
    t_en = np.append(t_st[1:], len(t_ord))
    promoted_tiles = 0

    for t_i, st_i, en_i in zip(t_uniq.tolist(), t_st.tolist(), t_en.tolist()):
        sl = t_ord[st_i:en_i]
        f_t = cfid[sl]
        sr_t = seeded_reach[sl] & (c_fac[sl] | c_curb[sl] | near_se[sl])
        rf_t = is_over_air_hollow[sl] & (~c_fac[sl]) & (~near_se[sl])
        wd_t = c_grass[sl] & (~sr_t)

        n_rd = np.bincount(f_t[sr_t], minlength=n_pal).astype(np.float32)
        n_rf = np.bincount(f_t[rf_t], minlength=n_pal).astype(np.float32)
        n_wd = np.bincount(f_t[wd_t], minlength=n_pal).astype(np.float32)

        log_lift = np.log((n_rd + 6.0) / (1.25 * n_rf + 0.9 * n_wd + 12.0))
        sig = 1.0 / (1.0 + np.exp(-1.35 * log_lift))
        w_s = np.clip(n_rd / 28.0, 0.0, 1.0)
        aff = np.clip(priors_vec + w_s * 0.72 * (sig - 0.32), 0.05, 0.97)
        aff = np.where(anchor_gids, np.maximum(aff, 0.92), aff)
        tile_aff[t_i] = aff
        if np.any((priors_vec < 0.50) & (aff >= 0.48) & (n_rd >= 20)):
            promoted_tiles += 1

    t_by_rxz = {(t["rx"], t["rz"]): i for i, t in enumerate(tiles)}
    smoothed_aff = tile_aff.copy()
    for i, t in enumerate(tiles):
        nbs = [t_by_rxz[(t["rx"] + dx, t["rz"] + dz)] for dx, dz in ((-1, 0), (1, 0), (0, -1), (0, 1)) if (t["rx"] + dx, t["rz"] + dz) in t_by_rxz]
        if nbs:
            smoothed_aff[i] = np.maximum(tile_aff[i], 0.78 * np.max(tile_aff[nbs], axis=0))

    c_aff = np.where(valid_log_vox, 0.90, smoothed_aff[ctidx, cfid])
    print(f"[palette] Learned district road palettes across {n_tiles} active MCAs (promoted in {promoted_tiles} tiles) in {time.time()-t0:.2f}s", flush=True)

    # -----------------------------------------------------------------------
    # Stage C1: Doorway-Severed Covered Engineered-Tunnel & Underpass Filter
    # (Preserves 桃源第一城大隧道, 玻璃大隧道, 海鷟路地下通道, 鲤大东路 tunnel & Doondee sunken highways;
    #  rejects pre-1.13/1.18 natural caves and ground-floor building interiors)
    # -----------------------------------------------------------------------
    t1 = time.time()
    is_cov = (cflg & 8) != 0
    cov_idx = np.nonzero(is_cov)[0]
    cov_map = np.full(len(cidx), -1, dtype=np.int32)
    cov_map[cov_idx] = np.arange(len(cov_idx), dtype=np.int32)

    both_cov_o = is_cov[gu] & is_cov[gv]
    cov_deg = np.zeros(len(cov_idx), dtype=np.int32)
    if np.any(both_cov_o):
        np.add.at(cov_deg, cov_map[gu[both_cov_o]], 1)
        np.add.at(cov_deg, cov_map[gv[both_cov_o]], 1)
    del u_ortho, v_ortho, gu, gv, both_cov_o, cov_map, seeded_reach, can_grow
    gc.collect()

    cov_strong = anchor_gids[cfid[cov_idx]] | valid_log_vox[cov_idx] | ((cflg[cov_idx] & 259) != 0)
    is_doorway_pinch = (cov_deg <= 2) & (~cov_strong)

    c_wx, c_wy, c_wz = cx[cov_idx], cy[cov_idx], cz[cov_idx]
    cu_d, cv_d = build_3d_edges(c_wx, c_wy, c_wz, ((cflg[cov_idx] & 259) != 0), allow_diag=True)
    keep_ce = ~(is_doorway_pinch[cu_d] | is_doorway_pinch[cv_d])
    n_cc, clbl = components_from_edges(len(cov_idx), cu_d[keep_ce], cv_d[keep_ce])
    del cu_d, cv_d, keep_ce
    gc.collect()

    cov_portal = np.zeros(len(cov_idx), dtype=bool)
    open_mask = ~is_cov
    if len(cov_idx) > 0 and np.any(open_mask):
        open_keys = np.sort(pack_keys(cx[open_mask], cz[open_mask], cy[open_mask]))
        np_c = np.nonzero(~is_doorway_pinch)[0]
        if len(np_c) > 0:
            px_c, py_c, pz_c = c_wx[np_c], c_wy[np_c], c_wz[np_c]
            hit_p = np.zeros(len(np_c), dtype=bool)
            for dx_p, dz_p in ((1, 0), (-1, 0), (0, 1), (0, -1), (1, 1), (1, -1), (-1, 1), (-1, -1)):
                for dy_p in (-1, 0, 1):
                    tk_p = pack_keys(px_c + dx_p, pz_c + dz_p, py_c + dy_p)
                    si_p = np.searchsorted(open_keys, tk_p)
                    v_p = si_p < len(open_keys)
                    hit_p |= v_p & (open_keys[np.where(v_p, si_p, 0)] == tk_p)
            st_sub = np.nonzero((cflg[cov_idx[np_c]] & 259) != 0)[0]
            if len(st_sub) > 0:
                sx_p, sy_p, sz_p = px_c[st_sub], py_c[st_sub], pz_c[st_sub]
                hit_st = np.zeros(len(st_sub), dtype=bool)
                for dx_p, dz_p in ((1, 0), (-1, 0), (0, 1), (0, -1), (1, 1), (1, -1), (-1, 1), (-1, -1)):
                    for dy_p in (-2, 2):
                        tk_p = pack_keys(sx_p + dx_p, sz_p + dz_p, sy_p + dy_p)
                        si_p = np.searchsorted(open_keys, tk_p)
                        v_p = si_p < len(open_keys)
                        hit_st |= v_p & (open_keys[np.where(v_p, si_p, 0)] == tk_p)
                hit_p[st_sub] |= hit_st
            cov_portal[np_c[hit_p]] = True
        del open_keys
        gc.collect()

    csz = np.bincount(clbl, minlength=n_cc)
    c_auto = np.bincount(clbl, weights=((cflg[cov_idx] & 3) != 0).astype(np.float64), minlength=n_cc)
    c_uw = np.bincount(clbl, weights=((cflg[cov_idx] & 64) != 0).astype(np.float64), minlength=n_cc)
    c_frog = np.bincount(clbl, weights=(frog_gids[cfid[cov_idx]] | valid_log_vox[cov_idx]).astype(np.float64), minlength=n_cc)
    c_stairs = np.bincount(clbl, weights=((cflg[cov_idx] & 256) != 0).astype(np.float64), minlength=n_cc)
    c_raw_rock = np.bincount(clbl, weights=raw_cave_gids[cfid[cov_idx]].astype(np.float64), minlength=n_cc) / np.maximum(1, csz)
    c_eng_tun = np.bincount(clbl, weights=eng_tun_gids[cfid[cov_idx]].astype(np.float64), minlength=n_cc) / np.maximum(1, csz)
    c_cave_air = np.bincount(clbl, weights=((cflg[cov_idx] & 16384) != 0).astype(np.float64), minlength=n_cc) / np.maximum(1, csz)
    c_exit = np.bincount(clbl, weights=near_se[cov_idx].astype(np.float64), minlength=n_cc)
    c_port_cnt = np.bincount(clbl, weights=cov_portal.astype(np.float64), minlength=n_cc)
    c_ymax = np.full(n_cc, -9999, dtype=np.int32)
    c_xmin = np.full(n_cc, 1_000_000, dtype=np.int32); c_xmax = np.full(n_cc, -1_000_000, dtype=np.int32)
    c_zmin = np.full(n_cc, 1_000_000, dtype=np.int32); c_zmax = np.full(n_cc, -1_000_000, dtype=np.int32)
    if len(cov_idx) > 0:
        np.maximum.at(c_ymax, clbl, c_wy)
        np.minimum.at(c_xmin, clbl, c_wx); np.maximum.at(c_xmax, clbl, c_wx)
        np.minimum.at(c_zmin, clbl, c_wz); np.maximum.at(c_zmax, clbl, c_wz)
    c_diag = np.where(csz > 0, np.hypot(c_xmax - c_xmin + 1, c_zmax - c_zmin + 1), 0.0)
    c_west = csz / np.maximum(1.0, c_diag)

    p_i = np.nonzero(cov_portal)[0]
    p_xmin = np.full(n_cc, 1_000_000, dtype=np.int32); p_xmax = np.full(n_cc, -1_000_000, dtype=np.int32)
    p_zmin = np.full(n_cc, 1_000_000, dtype=np.int32); p_zmax = np.full(n_cc, -1_000_000, dtype=np.int32)
    if len(p_i) > 0:
        np.minimum.at(p_xmin, clbl[p_i], c_wx[p_i]); np.maximum.at(p_xmax, clbl[p_i], c_wx[p_i])
        np.minimum.at(p_zmin, clbl[p_i], c_wz[p_i]); np.maximum.at(p_zmax, clbl[p_i], c_wz[p_i])
    p_span = np.where(c_port_cnt > 0, np.hypot(np.maximum(0, p_xmax - p_xmin), np.maximum(0, p_zmax - p_zmin)), 0.0)

    is_nat_cave = (
        ((c_raw_rock >= 0.48) | (c_cave_air >= 0.25))
        & (c_eng_tun < 0.25)
        & (c_frog < 10)
        & (c_auto == 0)
        & ((p_span < 12.0) | (c_ymax < 48))
    )

    keep_cov = (~is_nat_cave) & (
        ((c_port_cnt >= 2) & (p_span >= 4.0) & (csz <= 4500) & ((csz / np.maximum(1.0, p_span)) <= 38.0))
        | ((c_port_cnt >= 2) & (csz <= 120) & (c_ymax >= 48))
        | ((c_frog >= 4) & (p_span >= 4.0) & (csz <= 1800))
        | ((c_frog >= 1) & (c_port_cnt >= 1) & (csz <= 140))
        # Deep froglight/stair vehicular tunnels entering underground cities (e.g. 桃源第一城大隧道 484m!)
        | ((c_frog >= 20) & (((c_frog + c_stairs) / np.maximum(1, csz)) >= 0.40) & (c_diag >= 26.0) & (c_west <= 15.0))
        | (
            (c_diag >= 24.0)
            & (c_west <= 52.0)
            & ((c_diag / np.maximum(1.0, c_west)) >= 2.2)
            & (
                ((p_span >= 14.0) & ((c_eng_tun >= 0.22) | (c_raw_rock < 0.65)))
                | (c_auto >= 3)
                | ((c_uw >= 10) & (c_eng_tun >= 0.25))
                | ((c_exit >= 3) & (c_eng_tun >= 0.30))
                | ((c_eng_tun >= 0.55) & (c_diag >= 32.0))
            )
        )
        | ((c_exit >= 4) & (c_port_cnt >= 1) & (csz <= 2200) & (c_west <= 24.0))
    )
    surv_cov = np.ones(len(cidx), dtype=bool)
    surv_cov[cov_idx[~keep_cov[clbl] | is_doorway_pinch]] = False

    # -----------------------------------------------------------------------
    # Stage C2: Ground-Portal Span Rooftop Filter (`hp_span`, Material-Agnostic!)
    # -----------------------------------------------------------------------
    s1 = np.nonzero(surv_cov)[0]
    x1, y1, z1 = cx[s1], cy[s1], cz[s1]
    fid1, flg1, aff1 = cfid[s1], cflg[s1], c_aff[s1]
    fac1, curb1, se1, vlog1 = c_fac[s1], c_curb[s1], near_se[s1], valid_log_vox[s1]

    is_hollow_elev = ((flg1 & 32) != 0) & ((flg1 & 16) == 0) & ((flg1 & 3) == 0) & (~frog_gids[fid1]) & (~vlog1)
    he_idx = np.nonzero(is_hollow_elev)[0]
    h_wx, h_wy, h_wz = x1[he_idx], y1[he_idx], z1[he_idx]
    h_flg = flg1[he_idx]
    hu, hv = build_3d_edges(h_wx, h_wy, h_wz, np.zeros(len(he_idx), dtype=bool), allow_diag=False)
    hg = (np.abs(h_wy[hu] - h_wy[hv]) <= 1) & ((h_flg[hu] & 256) == 0) & ((h_flg[hv] & 256) == 0)
    n_he, hlbl = components_from_edges(len(he_idx), hu[hg], hv[hg])
    del hu, hv, hg
    gc.collect()

    he_portal = np.zeros(len(he_idx), dtype=bool)
    gr_mask = ~is_hollow_elev
    if len(he_idx) > 0 and np.any(gr_mask):
        gr_x, gr_y, gr_z, gr_flg = x1[gr_mask], y1[gr_mask], z1[gr_mask], flg1[gr_mask]
        gr_k_all = np.sort(pack_keys(gr_x, gr_z, gr_y))
        gr_auto = (gr_flg & 3) != 0
        gr_k_auto = np.sort(pack_keys(gr_x[gr_auto], gr_z[gr_auto], gr_y[gr_auto])) if np.any(gr_auto) else np.empty(0, dtype=np.int64)
        no_st_h = (h_flg & 256) == 0
        for dx_h, dz_h in ((1, 0), (-1, 0), (0, 1), (0, -1)):
            for dy_h in (-1, 0, 1):
                tk_h = pack_keys(h_wx + dx_h, h_wz + dz_h, h_wy + dy_h)
                si_h = np.searchsorted(gr_k_all, tk_h)
                v_h = si_h < len(gr_k_all)
                hit_all = v_h & (gr_k_all[np.where(v_h, si_h, 0)] == tk_h)
                he_portal |= hit_all & no_st_h
                if len(gr_k_auto) > 0:
                    si_a = np.searchsorted(gr_k_auto, tk_h)
                    v_a = si_a < len(gr_k_auto)
                    he_portal |= v_a & (gr_k_auto[np.where(v_a, si_a, 0)] == tk_h)
        del gr_k_all, gr_k_auto
        gc.collect()

    hsz = np.bincount(hlbl, minlength=n_he)
    h_xmin = np.full(n_he, 1_000_000, dtype=np.int32); h_xmax = np.full(n_he, -1_000_000, dtype=np.int32)
    h_zmin = np.full(n_he, 1_000_000, dtype=np.int32); h_zmax = np.full(n_he, -1_000_000, dtype=np.int32)
    if len(he_idx) > 0:
        np.minimum.at(h_xmin, hlbl, h_wx); np.maximum.at(h_xmax, hlbl, h_wx)
        np.minimum.at(h_zmin, hlbl, h_wz); np.maximum.at(h_zmax, hlbl, h_wz)
    h_diag = np.where(hsz > 0, np.hypot(h_xmax - h_xmin + 1, h_zmax - h_zmin + 1), 0.0)
    h_west = hsz / np.maximum(1.0, h_diag)

    hp_i = np.nonzero(he_portal)[0]
    hp_cnt = np.bincount(hlbl, weights=he_portal.astype(np.float64), minlength=n_he)
    hp_xmin = np.full(n_he, 1_000_000, dtype=np.int32); hp_xmax = np.full(n_he, -1_000_000, dtype=np.int32)
    hp_zmin = np.full(n_he, 1_000_000, dtype=np.int32); hp_zmax = np.full(n_he, -1_000_000, dtype=np.int32)
    if len(hp_i) > 0:
        np.minimum.at(hp_xmin, hlbl[hp_i], h_wx[hp_i]); np.maximum.at(hp_xmax, hlbl[hp_i], h_wx[hp_i])
        np.minimum.at(hp_zmin, hlbl[hp_i], h_wz[hp_i]); np.maximum.at(hp_zmax, hlbl[hp_i], h_wz[hp_i])
    hp_span = np.where(hp_cnt > 0, np.hypot(np.maximum(0, hp_xmax - hp_xmin), np.maximum(0, hp_zmax - hp_zmin)), 0.0)

    h_exit = np.bincount(hlbl, weights=se1[he_idx].astype(np.float64), minlength=n_he)
    h_aff = np.bincount(hlbl, weights=aff1[he_idx].astype(np.float64), minlength=n_he) / np.maximum(1, hsz)
    h_can = np.bincount(hlbl, weights=fac1[he_idx].astype(np.float64), minlength=n_he) / np.maximum(1, hsz)

    # Stage C2 (#239 Layer 1): Remove h_exit >= 3 rooftop rescues so station canopies/decks cannot bypass rooftop filter
    keep_he = (
        ((hsz <= 14) & (hp_cnt >= 2))
        | ((hp_span >= 11.0) & (h_west <= 26.0))
        | ((hp_span >= 22.0) & (h_west <= 68.0) & (((h_diag / np.maximum(1.0, h_west)) >= 2.2) | (hp_span >= 0.45 * h_diag)))
        | ((hp_span >= 6.0) & (h_can >= 0.45) & (h_west <= 24.0))
        | ((h_diag >= 24.0) & (h_west <= 22.0) & ((hp_span >= 10.0) | ((hp_cnt >= 2) & (h_aff >= 0.65))))
    )
    surv_roof = np.ones(len(s1), dtype=bool)
    surv_roof[he_idx[~keep_he[hlbl]]] = False

    # -----------------------------------------------------------------------
    # Stage C3: Global 3D Component Network-Grounding & Wild-Terrain Rejection
    # -----------------------------------------------------------------------
    vox_aff = np.zeros(len(x), dtype=np.float32)
    vox_aff[cidx] = c_aff

    s2 = s1[surv_roof]
    final_cidx_s2 = cidx[s2]
    x2, y2, z2 = cx[s2], cy[s2], cz[s2]
    fid2, flg2, aff2 = cfid[s2], cflg[s2], c_aff[s2]
    fac2, curb2, se2, vlog2 = c_fac[s2], c_curb[s2], near_se[s2], valid_log_vox[s2]
    del cx, cy, cz, cfid, cflg, ctidx, c_aff, c_fac, c_curb, c_grass, near_se, valid_log_vox
    del s1, surv_cov, surv_roof, x1, y1, z1, fid1, flg1, aff1, fac1, curb1, se1, vlog1, cidx
    gc.collect()

    u2, v2 = build_3d_edges(x2, y2, z2, ((flg2 & 259) != 0), allow_diag=True)
    n_c2, lbl2 = components_from_edges(len(s2), u2, v2)
    del u2, v2
    gc.collect()

    sz2 = np.bincount(lbl2, minlength=n_c2)
    xmin2 = np.full(n_c2, 1_000_000, dtype=np.int32); xmax2 = np.full(n_c2, -1_000_000, dtype=np.int32)
    zmin2 = np.full(n_c2, 1_000_000, dtype=np.int32); zmax2 = np.full(n_c2, -1_000_000, dtype=np.int32)
    if len(s2) > 0:
        np.minimum.at(xmin2, lbl2, x2); np.maximum.at(xmax2, lbl2, x2)
        np.minimum.at(zmin2, lbl2, z2); np.maximum.at(zmax2, lbl2, z2)
    diag2 = np.where(sz2 > 0, np.hypot(xmax2 - xmin2 + 1, zmax2 - zmin2 + 1), 0.0)
    west2 = sz2 / np.maximum(1.0, diag2)

    aff_m2 = np.bincount(lbl2, weights=aff2.astype(np.float64), minlength=n_c2) / np.maximum(1, sz2)
    can_m2 = np.bincount(lbl2, weights=fac2.astype(np.float64), minlength=n_c2) / np.maximum(1, sz2)
    curb_m2 = np.bincount(lbl2, weights=curb2.astype(np.float64), minlength=n_c2) / np.maximum(1, sz2)
    se_c2 = np.bincount(lbl2, weights=se2.astype(np.float64), minlength=n_c2)
    anch_c2 = np.bincount(lbl2, weights=(anchor_gids[fid2] | vlog2).astype(np.float64), minlength=n_c2)
    frog_dp2 = np.bincount(lbl2, weights=(frog_gids[fid2] | vlog2 | (fid2 == pmap.get("minecraft:dirt_path", -1))).astype(np.float64), minlength=n_c2) / np.maximum(1, sz2)
    wat_m2 = np.bincount(lbl2, weights=((flg2 & 16) != 0).astype(np.float64), minlength=n_c2) / np.maximum(1, sz2)
    auto_c2 = np.bincount(lbl2, weights=((flg2 & 3) != 0).astype(np.float64), minlength=n_c2)

    big_ok = (
        ((sz2 >= 55) & (diag2 >= 24.0))
        | ((frog_dp2 >= 0.25) & (sz2 >= 18) & (diag2 >= 16.0))
        | ((se_c2 >= 3) & (sz2 >= 20) & (diag2 >= 14.0))
    )
    is_ungrounded_island = (
        (diag2 < 110.0)
        & (anch_c2 < 8)
        & (se_c2 < 2)
        & (auto_c2 == 0)
        & (wat_m2 < 0.25)
    )
    is_wild_sheet = (
        (aff_m2 < 0.48)
        & (can_m2 < 0.32)
        & (se_c2 < 2)
        & (auto_c2 == 0)
        & (wat_m2 < 0.20)
        & ((west2 > 11.0) | (curb_m2 < 0.45) | (diag2 < 40.0))
    )
    is_fat_courtyard = (
        (diag2 < 95.0)
        & (west2 > 16.5)
        & (se_c2 < 2)
        & (auto_c2 == 0)
        & (aff_m2 < 0.75)
    )

    keep_c2 = big_ok & (~is_ungrounded_island) & (~is_wild_sheet) & (~is_fat_courtyard)
    final_cidx = final_cidx_s2[keep_c2[lbl2]]

    keep_mask = np.zeros(len(x), dtype=bool)
    keep_mask[final_cidx] = True
    n_cand_kept = len(s2)
    del s2, final_cidx_s2, x2, y2, z2, fid2, flg2, aff2, fac2, curb2, se2, vlog2, lbl2
    gc.collect()

    # Build safe P0.1 physical margin mask (vkind=2): ONLY at-grade MTR rail-envelope crossings (~rail_ok)
    # and open-sky / over-water paved micro-islands (NOT covered interiors, NOT hollow roofs, NOT wild grass/rock)
    # within the +-1-chunk halo of verified keep_mask road chunks.
    road_chx = x[keep_mask] >> 4
    road_chz = z[keep_mask] >> 4
    halo_cks: List[np.ndarray] = []
    for dcx in (-1, 0, 1):
        for dcz in (-1, 0, 1):
            halo_cks.append((((road_chx + dcx).astype(np.int64) + 32768) << 16) | ((road_chz + dcz).astype(np.int64) + 32768))
    valid_halo_ck = np.unique(np.concatenate(halo_cks)) if halo_cks else np.empty(0, dtype=np.int64)

    all_ck = (((x >> 4).astype(np.int64) + 32768) << 16) | ((z >> 4).astype(np.int64) + 32768)
    si_ck = np.searchsorted(valid_halo_ck, all_ck)
    in_road_halo = (si_ck < len(valid_halo_ck)) & (
        valid_halo_ck[np.where(si_ck < len(valid_halo_ck), si_ck, 0)] == all_ck
    ) if len(valid_halo_ck) > 0 else np.zeros(len(x), dtype=bool)

    base_walkable = (~keep_mask) & plat_ok & in_road_halo & (~non_land_gids[fid]) & (fid > 0) & (~(turf_mimic_gids[fid] & near_grass))
    is_rail_x = (~rail_ok) & (~(((flg & 8) != 0) & cave_floor_gids[fid] & ((flg & 3) == 0)))
    is_open_paved_island = ((flg & 8) == 0) & ((flg & 8192) != 0) & (((flg & 32) == 0) | ((flg & 16) != 0)) & (priors_vec[fid] >= 0.35)
    margin_mask = base_walkable & (is_rail_x | is_open_paved_island)

    print(
        f"[morph] Kept {int(np.sum(keep_mask)):,d}/{n_cand_kept:,d} verified land road voxels "
        f"(+{int(np.sum(margin_mask)):,d} rail-crossing/island margin voxels) "
        f"across {int(np.sum(keep_c2)):,d} 3D components in {time.time()-t1:.2f}s",
        flush=True,
    )
    return keep_mask, vox_aff, margin_mask


def assign_2d_sheets(x: np.ndarray, y: np.ndarray, z: np.ndarray, flags: np.ndarray) -> np.ndarray:
    n = len(x)
    sheet = np.ones(n, dtype=np.uint8)
    is_cov = (flags & 8) != 0

    xz_key = ((x.astype(np.int64) + 65536) << 20) | (z.astype(np.int64) + 65536)
    order = np.argsort(xz_key * 4096 + (y.astype(np.int64) + 512))
    s_xz = xz_key[order]
    dup = np.zeros(n, dtype=bool)
    dup[1:] = (s_xz[1:] == s_xz[:-1])
    dup[:-1] |= (s_xz[:-1] == s_xz[1:])

    cov_idx = np.nonzero(is_cov)[0]
    if len(cov_idx) > 0:
        cu, cv = build_3d_edges(x[cov_idx], y[cov_idx], z[cov_idx], np.zeros(len(cov_idx), dtype=bool), allow_diag=False)
        nc, cl = components_from_edges(len(cov_idx), cu, cv)
        csz = np.bincount(cl, minlength=nc)
        in_dup = np.zeros(n, dtype=bool)
        in_dup[order[dup]] = True
        c_has_dup = np.bincount(cl, weights=in_dup[cov_idx].astype(np.float64), minlength=nc) > 0
        to_sheet0 = (csz >= 55) | c_has_dup
        sheet[cov_idx[to_sheet0[cl]]] = 0

    for target_s, next_s in ((1, 2), (0, 3), (2, 3)):
        m_s = np.nonzero(sheet == target_s)[0]
        if len(m_s) <= 1:
            continue
        k_s = xz_key[m_s]
        ord_s = np.argsort(k_s * 4096 + (y[m_s].astype(np.int64) + 512))
        ks_sorted = k_s[ord_s]
        is_upper = np.zeros(len(m_s), dtype=bool)
        is_upper[1:] = (ks_sorted[1:] == ks_sorted[:-1])
        if np.any(is_upper):
            sheet[m_s[ord_s[is_upper]]] = next_s

    for s_id in range(4):
        cnt = int(np.sum(sheet == s_id))
        if cnt:
            print(f"  [sheet {s_id}] {cnt:,d} voxels", flush=True)
    return sheet


def extract_skeleton_pixels(
    x: np.ndarray,
    y: np.ndarray,
    z: np.ndarray,
    fid: np.ndarray,
    mat: np.ndarray,
    flags: np.ndarray,
    aff: np.ndarray,
    sheet: np.ndarray,
) -> Tuple[Dict[Tuple[int, int, int], Dict[str, Any]], Tuple[np.ndarray, np.ndarray, np.ndarray, np.ndarray]]:
    t0 = time.time()
    TILE = 1024
    HALO = 56
    W = TILE + 2 * HALO
    struct5 = np.ones((5, 5), dtype=bool)
    DEDICATED_THIN_MATS = {1, 2, 3, 4, 5, 7, 8, 9, 16, 17, 22, 24}

    skel_nodes: Dict[Tuple[int, int, int], Dict[str, Any]] = {}
    hole_xs: List[np.ndarray] = []
    hole_ys: List[np.ndarray] = []
    hole_zs: List[np.ndarray] = []
    hole_fs: List[np.ndarray] = []

    for s_id in range(4):
        idx_s = np.nonzero(sheet == s_id)[0]
        if len(idx_s) == 0:
            continue
        xs, ys, zs = x[idx_s], y[idx_s], z[idx_s]
        fids_s, ms, fs, affs_s = fid[idx_s], mat[idx_s], flags[idx_s], aff[idx_s]

        b64_x = xs >> 6
        b64_z = zs >> 6
        bkey = ((b64_x.astype(np.int64) + 4096) << 16) | (b64_z.astype(np.int64) + 4096)
        bord = np.argsort(bkey)
        bkey_s = bkey[bord]
        uniq_k, starts = np.unique(bkey_s, return_index=True)
        ends = np.append(starts[1:], len(bord))
        bmap: Dict[Tuple[int, int], np.ndarray] = {}
        for uk, st, en in zip(uniq_k, starts, ends):
            bmap[(int((uk >> 16) - 4096), int((uk & 0xFFFF) - 4096))] = bord[st:en]

        core_tiles = sorted({(int(bx >> 4), int(bz >> 4)) for (bx, bz) in bmap.keys()})
        for tx, tz in core_tiles:
            x_orig = tx * TILE - HALO
            z_orig = tz * TILE - HALO
            bx0, bx1 = (tx * TILE - HALO) >> 6, ((tx + 1) * TILE + HALO) >> 6
            bz0, bz1 = (tz * TILE - HALO) >> 6, ((tz + 1) * TILE + HALO) >> 6

            sub_lists = [bmap[(bx, bz)] for bx in range(bx0, bx1 + 1) for bz in range(bz0, bz1 + 1) if (bx, bz) in bmap]
            if not sub_lists:
                continue
            sub = np.concatenate(sub_lists)
            lx = xs[sub] - x_orig
            lz = zs[sub] - z_orig
            in_box = (lx >= 0) & (lx < W) & (lz >= 0) & (lz < W)
            if not np.any(in_box):
                continue
            sub, lx, lz = sub[in_box], lx[in_box], lz[in_box]

            raw_mask = np.zeros((W, W), dtype=bool)
            y_grid = np.full((W, W), -9999, dtype=np.int16)
            m_grid = np.zeros((W, W), dtype=np.uint8)
            fid_grid = np.zeros((W, W), dtype=np.uint16)
            f_grid = np.zeros((W, W), dtype=np.uint16)
            aff_grid = np.zeros((W, W), dtype=np.float32)

            raw_mask[lz, lx] = True
            y_grid[lz, lx] = ys[sub]
            m_grid[lz, lx] = ms[sub]
            fid_grid[lz, lx] = fids_s[sub]
            f_grid[lz, lx] = fs[sub]
            aff_grid[lz, lx] = affs_s[sub]

            mask = raw_mask.copy()
            closed = ndi.binary_closing(mask, structure=struct5)
            holes = closed & (~mask)
            if np.any(holes):
                y_max_nb = ndi.maximum_filter(np.where(mask, y_grid, -9999), size=5)
                y_min_nb = ndi.minimum_filter(np.where(mask, y_grid, 9999), size=5)
                # Strictly <= 1 block co-planar closing so adjacent dy>=2 ramps/tunnels never bleed across walls,
                # while 1-2 block overhead gantry / overpass-arch shadow slits (e.g. 鲤大东路 x=-283) heal cleanly!
                valid_hole = holes & (y_max_nb > -9000) & ((y_max_nb - y_min_nb) <= 1)
                if np.any(valid_hole):
                    mask |= valid_hole
                    y_grid = np.where(valid_hole, y_max_nb, y_grid)
                    f_grid = np.where(valid_hole, ndi.maximum_filter(f_grid, size=5), f_grid)
                    m_grid = np.where(valid_hole, ndi.maximum_filter(m_grid, size=5), m_grid)
                    fid_grid = np.where(valid_hole, ndi.maximum_filter(fid_grid, size=5), fid_grid)
                    aff_grid = np.where(valid_hole, ndi.maximum_filter(aff_grid, size=5), aff_grid)
                    core_vh = np.zeros_like(valid_hole)
                    core_vh[HALO : HALO + TILE, HALO : HALO + TILE] = valid_hole[HALO : HALO + TILE, HALO : HALO + TILE]
                    hz, hx = np.nonzero(core_vh)
                    if len(hx) > 0:
                        hole_xs.append((hx + x_orig).astype(np.int32))
                        hole_zs.append((hz + z_orig).astype(np.int32))
                        hole_ys.append(y_grid[hz, hx].astype(np.int16))
                        hole_fs.append(f_grid[hz, hx].astype(np.uint16))

            # Separate side-by-side grade-separated carriageways (|dy| >= 3, e.g. 鲤大东路 ramp)
            cliff_cut = np.zeros_like(mask)
            for dz_c, dx_c in ((-1, 0), (1, 0), (0, -1), (0, 1)):
                nb_mask = np.roll(np.roll(mask, -dz_c, axis=0), -dx_c, axis=1)
                nb_y = np.roll(np.roll(y_grid, -dz_c, axis=0), -dx_c, axis=1)
                opp_mask = np.roll(np.roll(mask, dz_c, axis=0), dx_c, axis=1)
                opp_y = np.roll(np.roll(y_grid, dz_c, axis=0), dx_c, axis=1)
                cliff_cut |= mask & nb_mask & ((nb_y - y_grid) >= 3) & opp_mask & (np.abs(opp_y - y_grid) <= 2)
            if np.any(cliff_cut):
                mask &= ~cliff_cut

            # Trim wide raw rock/gravel sheets (EDT > 8.5m without markings); never donut-punch wide paved bridges (龙门大道 43.5m)!
            edt = ndi.distance_transform_edt(mask)
            if np.any(edt > 8.5):
                is_mark = (m_grid == 5) | ((f_grid & 3) != 0)
                near_mark = ndi.maximum_filter(is_mark, size=15)
                raw_wide = (edt > 8.5) & ((m_grid == 18) | (m_grid == 19)) & (~near_mark)
                if np.any(raw_wide):
                    mask &= ~raw_wide
                    edt = ndi.distance_transform_edt(mask)

            skel = skeletonize(mask)
            core_skel = np.zeros_like(skel)
            core_skel[HALO : HALO + TILE, HALO : HALO + TILE] = skel[HALO : HALO + TILE, HALO : HALO + TILE]
            sz_arr, sx_arr = np.nonzero(core_skel)
            if len(sx_arr) == 0:
                continue

            for pz, px in zip(sz_arr.tolist(), sx_arr.tolist()):
                hw = float(edt[pz, px])
                wy = int(y_grid[pz, px])
                rad = min(7, max(1, int(math.ceil(hw))))
                z0w, z1w = max(0, pz - rad), min(W, pz + rad + 1)
                x0w, x1w = max(0, px - rad), min(W, px + rad + 1)

                # Measure REAL non-closed-hole road voxels in cross-section for genuine P0.1 headroom check!
                win_raw = raw_mask[z0w:z1w, x0w:x1w]
                win_m = m_grid[z0w:z1w, x0w:x1w]
                win_fid = fid_grid[z0w:z1w, x0w:x1w]
                win_f = f_grid[z0w:z1w, x0w:x1w]
                win_y = y_grid[z0w:z1w, x0w:x1w]
                win_aff = aff_grid[z0w:z1w, x0w:x1w]

                same_lvl = win_raw & (win_m > 0) & (np.abs(win_y - wy) <= 2)
                real_vox_cnt = int(np.sum(same_lvl))
                if real_vox_cnt == 0:
                    # Completely unsupported closing artifact with 0 real pass_run>=2 voxels!
                    continue

                mats_here = win_m[same_lvl]
                fids_here = win_fid[same_lvl]
                flgs_here = win_f[same_lvl]
                aff_mean = float(np.mean(win_aff[same_lvl]))

                bc = np.bincount(mats_here, minlength=26)
                f_or = int(np.bitwise_or.reduce(flgs_here))

                if hw < 1.40 and (f_or & 3) == 0 and aff_mean < 0.80:
                    thin_ded = sum(int(bc[m_i]) for m_i in DEDICATED_THIN_MATS)
                    if thin_ded < 0.25 * len(mats_here):
                        continue

                hr3_cnt = int(np.sum((flgs_here & 128) != 0))
                top_fids = collections.Counter(fids_here.tolist()).most_common(3)
                # v5 Cross-Section Carriageway Height Band (eliminates 1-pixel centerline curb/median false lip=1.0!)
                rad_l = min(3, max(1, int(math.floor(hw))))
                lz0, lz1 = max(0, pz - rad_l), min(W, pz + rad_l + 1)
                lx0, lx1 = max(0, px - rad_l), min(W, px + rad_l + 1)
                l_raw = raw_mask[lz0:lz1, lx0:lx1]
                l_m = m_grid[lz0:lz1, lx0:lx1]
                l_y = y_grid[lz0:lz1, lx0:lx1]
                l_f = f_grid[lz0:lz1, lx0:lx1]
                l_ok = l_raw & (l_m > 0) & (np.abs(l_y - wy) <= 2)
                if np.any(l_ok):
                    lh2 = ((l_y[l_ok].astype(np.int32) << 1) + np.where((l_f[l_ok] & 4) != 0, 1, 2)).tolist()
                    if hw >= 1.8 and len(lh2) >= 2:
                        cnt_d = {}
                        for v2 in lh2:
                            cnt_d[v2] = cnt_d.get(v2, 0) + 1
                        ge2 = [v2 for v2, c2 in cnt_d.items() if c2 >= 2]
                        if ge2:
                            h_min_cs = min(ge2) * 0.5
                            h_max_cs = max(ge2) * 0.5
                        else:
                            h_min_cs = min(lh2) * 0.5
                            h_max_cs = max(lh2) * 0.5
                    else:
                        h_min_cs = min(lh2) * 0.5
                        h_max_cs = max(lh2) * 0.5
                else:
                    h0_c = wy + (0.5 if (int(f_grid[pz, px]) & 4) else 1.0)
                    h_min_cs = h0_c
                    h_max_cs = h0_c
                wx = x_orig + px
                wz = z_orig + pz
                skel_nodes[(wx, wz, s_id)] = {
                    "x": wx,
                    "y": wy,
                    "z": wz,
                    "s": s_id,
                    "hw": hw,
                    "m0": int(m_grid[pz, px]),
                    "f0": int(f_grid[pz, px]),
                    "h_min": h_min_cs,
                    "h_max": h_max_cs,
                    "bc": bc,
                    "top_fids": top_fids,
                    "f_or": f_or,
                    "real_lane_vox": real_vox_cnt,
                    "hr3_ratio": hr3_cnt / max(1, len(flgs_here)),
                }

    hx_all = np.concatenate(hole_xs) if hole_xs else np.empty(0, dtype=np.int32)
    hy_all = np.concatenate(hole_ys) if hole_ys else np.empty(0, dtype=np.int16)
    hz_all = np.concatenate(hole_zs) if hole_zs else np.empty(0, dtype=np.int32)
    hf_all = np.concatenate(hole_fs) if hole_fs else np.empty(0, dtype=np.uint16)
    print(
        f"[skel] Extracted {len(skel_nodes):,d} clean 3D skeleton pixels "
        f"(+{len(hx_all):,d} co-planar gantry/median slits) in {time.time()-t0:.2f}s",
        flush=True,
    )
    return skel_nodes, (hx_all, hy_all, hz_all, hf_all)


def rdp_3d(pts: List[Tuple[int, int, int]], eps_xz: float = 1.8, eps_y: float = 0.8) -> List[List[int]]:
    if len(pts) <= 2:
        return [[int(p[0]), int(p[1]), int(p[2])] for p in pts]

    stack = [(0, len(pts) - 1)]
    keep = np.zeros(len(pts), dtype=bool)
    keep[0] = True
    keep[-1] = True

    while stack:
        i0, i1 = stack.pop()
        if i1 - i0 <= 1:
            continue
        x0, y0, z0 = pts[i0]
        x1, y1, z1 = pts[i1]
        dx, dy, dz = x1 - x0, y1 - y0, z1 - z0
        l2 = dx * dx + dz * dz
        best_score = -1.0
        best_idx = -1
        for k in range(i0 + 1, i1):
            xk, yk, zk = pts[k]
            if l2 < 1e-9:
                d_xz = math.hypot(xk - x0, zk - z0)
                t = 0.0
            else:
                t = max(0.0, min(1.0, ((xk - x0) * dx + (zk - z0) * dz) / l2))
                d_xz = math.hypot(xk - (x0 + t * dx), zk - (z0 + t * dz))
            d_y = abs(yk - (y0 + t * dy))
            score = max(d_xz / eps_xz, d_y / eps_y)
            if score > best_score:
                best_score = score
                best_idx = k
        if best_score > 1.0 and best_idx != -1:
            keep[best_idx] = True
            stack.append((i0, best_idx))
            stack.append((best_idx, i1))

    return [[int(pts[i][0]), int(pts[i][1]), int(pts[i][2])] for i in np.nonzero(keep)[0]]


def classify_segment(nodes: List[Dict[str, Any]], arc_len: float, pal: List[str]) -> Dict[str, Any]:
    n = len(nodes)
    widths = [max(1.0, 2.0 * nd["hw"] - 0.5) for nd in nodes]
    w_mean = float(np.median(widths))
    w_max = float(np.max(widths))
    ys = [nd["y"] for nd in nodes]
    y_min, y_max = int(min(ys)), int(max(ys))
    y_mean = round(float(np.mean(ys)), 1)

    bc_tot = np.zeros(26, dtype=np.int64)
    fid_cnt = collections.Counter()
    cov_n = wat_n = air_n = uw_n = auto_s_n = auto_d_n = tram_n = 0
    hr3_sum = 0.0
    min_lane_vox = 9999

    for nd in nodes:
        bc_tot += nd["bc"]
        for f_id, c_f in nd["top_fids"]:
            fid_cnt[f_id] += c_f
        f0 = nd["f0"]
        fo = nd["f_or"]
        if f0 & 8: cov_n += 1
        if (f0 & 16) or (fo & 16): wat_n += 1
        if f0 & 32: air_n += 1
        if (f0 & 64) or (fo & 64): uw_n += 1
        if fo & 1: auto_s_n += 1
        if fo & 2: auto_d_n += 1
        if fo & 1024: tram_n += 1
        hr3_sum += nd["hr3_ratio"]
        if nd["real_lane_vox"] < min_lane_vox:
            min_lane_vox = nd["real_lane_vox"]

    hr3_ratio = round(hr3_sum / max(1, n), 3)
    # Non-trivial physical headroom check (P0.1 fix for dead min_hr < 2 check):
    if min_lane_vox <= 0:
        min_hr = 0
    elif min_lane_vox == 1 and w_mean >= 3.2 and hr3_ratio < 0.15:
        min_hr = 1
    else:
        min_hr = 3 if hr3_ratio >= 0.85 else 2

    tot_blk = max(1, int(np.sum(bc_tot)))
    asph_conc, asph_pow, terra, wool, mark = int(bc_tot[1]), int(bc_tot[2]), int(bc_tot[3]), int(bc_tot[4]), int(bc_tot[5])
    dark_st, ochre_f, pearl_f, dpath = int(bc_tot[6]), int(bc_tot[7]), int(bc_tot[8]), int(bc_tot[9])
    cobble, sbrick, sstone, andes, dior = int(bc_tot[10]), int(bc_tot[11]), int(bc_tot[12]), int(bc_tot[13]), int(bc_tot[14])
    warm, timber, iron_d, log_pave = int(bc_tot[15]), int(bc_tot[16]), int(bc_tot[17]), int(bc_tot[24])

    has_markings = (mark >= max(4, int(0.025 * tot_blk)))
    has_auto = (auto_s_n + auto_d_n) > 0
    has_tram = tram_n >= max(3, int(0.08 * n))

    dom_blocks = [pal[f_id] for f_id, _ in fid_cnt.most_common(4) if 0 < f_id < len(pal)]
    if auto_s_n > 0 and "automobility:slope" not in dom_blocks:
        dom_blocks.append("automobility:slope")
    if auto_d_n > 0 and "automobility:steep_slope" not in dom_blocks:
        dom_blocks.append("automobility:steep_slope")

    asph_sum = asph_conc + asph_pow + terra + wool
    frog_sum = ochre_f + pearl_f
    if asph_sum >= 0.22 * tot_blk:
        surf_pal = max([(asph_conc, "concrete_asphalt"), (asph_pow, "concrete_powder_asphalt"), (terra, "terracotta_highway"), (wool, "wool_asphalt")])[1]
    elif dark_st >= 0.25 * tot_blk:
        surf_pal = "blackstone_deepslate_asphalt"
    elif ochre_f >= 0.08 * tot_blk or (ochre_f > 0 and ochre_f >= pearl_f and frog_sum >= 0.06 * tot_blk):
        surf_pal = "ochre_froglight_songtiebu"
    elif (pearl_f > 0 and log_pave >= 0.18 * tot_blk) or (ochre_f > 0 and log_pave >= 0.25 * tot_blk):
        surf_pal = "timber_log_froglight_drive"
    elif pearl_f >= 0.08 * tot_blk:
        surf_pal = "pearlescent_froglight_promenade"
    elif dpath >= 0.20 * tot_blk:
        surf_pal = "vanilla_dirt_path"
    elif iron_d >= 0.15 * tot_blk:
        surf_pal = "steel_iron_bridge_deck"
    elif timber >= 0.28 * tot_blk:
        surf_pal = "timber_boardwalk"
    elif cobble >= max(sbrick, sstone, andes, warm) and cobble >= 0.15 * tot_blk:
        surf_pal = "cobblestone_masonry"
    elif warm >= 0.22 * tot_blk:
        surf_pal = "sandstone_mud_brick_street"
    elif sbrick >= max(sstone, andes) and sbrick >= 0.18 * tot_blk:
        surf_pal = "stone_brick_avenue"
    elif andes >= 0.18 * tot_blk:
        surf_pal = "polished_andesite_street"
    elif dior >= 0.20 * tot_blk:
        surf_pal = "diorite_calcite_plaza"
    else:
        surf_pal = "smooth_stone_boulevard"

    # v5 Cross-Section Minimum-Lip Verification (#240):
    # Checks continuous carriageway height bands [h_min, h_max] + cross-section slopes/stairs/slabs
    # so 1-pixel centerline sidewalk/median curb grazes and double-slab ramps stop causing mass OFFROAD downgrades!
    grades: List[float] = []
    max_lip = 0.0
    unsloped_full_steps = 0
    unsloped_cliff_steps = 0
    for i in range(n - 1):
        a, b = nodes[i], nodes[i + 1]
        ds = math.hypot(b["x"] - a["x"], b["z"] - a["z"])
        if ds < 1e-6:
            continue
        dy = abs(b["y"] - a["y"])
        grades.append(dy / ds)
        a_lo = a.get("h_min", a["y"] + (0.5 if (a["f0"] & 4) else 1.0))
        a_hi = a.get("h_max", a_lo)
        b_lo = b.get("h_min", b["y"] + (0.5 if (b["f0"] & 4) else 1.0))
        b_hi = b.get("h_max", b_lo)
        # If cross-section carriageway bands overlap within <= 0.5 blocks, a step-free lane exists!
        if max(a_lo, b_lo) <= min(a_hi, b_hi) + 0.5:
            dh = max(0.0, max(a_lo, b_lo) - min(a_hi, b_hi))
            lip = dh
        else:
            if a_hi < b_lo:
                lo_nd, hi_nd, dh = a, b, b_lo - a_hi
            else:
                lo_nd, hi_nd, dh = b, a, a_lo - b_hi
            both_f_or = lo_nd["f_or"] | hi_nd["f_or"]
            if dh <= 0.5:
                lip = dh
            elif dh <= 1.05:
                # Automobility slope (bits 0-1), carriageway stair transition (bit 8 on either side),
                # or slab transition strip (bit 2; fixes v4 both_center_slab false-positive bug!)
                if (both_f_or & 3) or (both_f_or & 256) or (both_f_or & 4):
                    lip = 0.5
                else:
                    lip = 1.0
                    unsloped_full_steps += 1
            elif dh <= 1.55:
                if (lo_nd["f_or"] & 2) or (both_f_or & 256):
                    lip = 1.0
                    unsloped_full_steps += 1
                else:
                    lip = 1.5
                    unsloped_cliff_steps += 1
            elif dh <= 2.05 and ((lo_nd["f_or"] & 2) or ((lo_nd["f_or"] & 256) and (hi_nd["f_or"] & 256))):
                lip = 1.0
                unsloped_full_steps += 1
            else:
                lip = float(dh)
                unsloped_cliff_steps += 1
        if lip > max_lip:
            max_lip = lip

    mean_grade = round(float(np.mean(grades)) if grades else 0.0, 4)
    max_grade = round(float(np.max(grades)) if grades else 0.0, 4)
    # Ignore a single 1-pixel stray curb glitch on long flat paved avenues (n>=20, total Y-span<=1, mean_grade<0.02)
    if (
        unsloped_full_steps == 1
        and unsloped_cliff_steps == 0
        and n >= 20
        and (y_max - y_min) <= 1
        and mean_grade < 0.02
        and w_mean >= 3.5
        and (has_markings or asph_sum >= 0.22 * tot_blk or has_auto or frog_sum >= 0.12 * tot_blk)
    ):
        unsloped_full_steps = 0
        max_lip = 0.5

    cov_ratio = cov_n / max(1, n)
    wat_ratio = wat_n / max(1, n)
    air_ratio = air_n / max(1, n)
    uw_ratio = uw_n / max(1, n)
    stair_ratio = int(bc_tot[20]) / tot_blk

    if cov_ratio >= 0.45 and uw_ratio >= 0.20:
        geom = "underwater_glass_tunnel"
    elif cov_ratio >= 0.45 and (arc_len >= 40.0 or asph_sum >= 0.25 * tot_blk or has_auto):
        geom = "road_tunnel"
    elif cov_ratio >= 0.35:
        geom = "underpass"
    elif wat_ratio >= 0.30:
        geom = "bridge"
    elif air_ratio >= 0.40 and w_mean >= 3.0 and y_max > 45:
        geom = "elevated_viaduct"
    elif (
        (stair_ratio >= 0.35 and (mean_grade >= 0.24 or w_mean < 3.0))
        or (stair_ratio >= 0.25 and mean_grade >= 0.30)
        or (y_max - y_min >= 4 and w_mean < 3.0 and mean_grade >= 0.24 and not has_auto and asph_sum < 0.15 * tot_blk)
    ):
        geom = "stairway"
    elif y_max - y_min >= 4 and (mean_grade >= 0.06 or auto_s_n >= 3):
        geom = "ramp_sloped_hill"
    elif surf_pal in ("ochre_froglight_songtiebu", "pearlescent_froglight_promenade", "timber_log_froglight_drive") and w_mean < 9.5:
        geom = "froglight_promenade"
    elif surf_pal in ("vanilla_dirt_path", "timber_boardwalk") or w_mean < 3.2:
        geom = "pedestrian_footpath" if surf_pal in ("vanilla_dirt_path", "timber_boardwalk") or w_mean < 2.6 else "narrow_alley"
    elif w_mean >= 23.0 and not has_markings and asph_sum < 0.20 * tot_blk:
        geom = "pedestrian_plaza"
    elif has_auto or (asph_sum >= 0.25 * tot_blk and has_markings and w_mean >= 9.5):
        geom = "multi_lane_highway"
    elif (asph_sum + dark_st >= 0.22 * tot_blk) or (w_mean >= 8.0 and has_markings):
        geom = "flat_avenue"
    elif w_mean < 5.0:
        geom = "narrow_alley"
    else:
        geom = "historic_street"

    if geom in ("underwater_glass_tunnel", "road_tunnel", "underpass"):
        arch = "road_tunnel_underpass"
    elif geom in ("bridge", "elevated_viaduct"):
        arch = "bridge_viaduct"
    elif has_auto or geom == "multi_lane_highway":
        arch = "automobility_highway"
    elif surf_pal in ("ochre_froglight_songtiebu", "pearlescent_froglight_promenade", "timber_log_froglight_drive") or frog_sum >= 0.12 * tot_blk:
        arch = "froglight_promenade"
    elif geom == "ramp_sloped_hill":
        arch = "ramp_sloped_hill"
    elif geom in ("pedestrian_footpath", "stairway", "pedestrian_plaza"):
        arch = "pedestrian_footpath_plaza"
    elif asph_sum + dark_st >= 0.22 * tot_blk or has_markings:
        arch = "urban_marked_avenue"
    else:
        arch = "historic_masonry_street"

    # P0.1 Strict wheel-capability passability (0% unverified 1-block climbs in drivable_standard!)
    if (
        geom in ("stairway", "pedestrian_footpath")
        or w_mean < 2.8
        or min_hr < 2
        or (surf_pal == "vanilla_dirt_path" and w_mean < 3.5)
        or unsloped_cliff_steps > 0
    ):
        passability = "pedestrian_only"
        drivable = False
    elif unsloped_full_steps == 0 and max_lip <= 0.55:
        passability = "drivable_standard"
        drivable = True
    elif max_lip <= 1.05:
        passability = "drivable_offroad_only"
        drivable = True
    else:
        passability = "pedestrian_only"
        drivable = False

    dx_e = nodes[-1]["x"] - nodes[0]["x"]
    dz_e = nodes[-1]["z"] - nodes[0]["z"]
    chord = math.hypot(dx_e, dz_e)
    heading = round((math.degrees(math.atan2(dz_e, dx_e)) + 360.0) % 180.0, 1)
    if arc_len > 25.0 and chord / max(1.0, arc_len) < 0.62:
        orient = "CURVED"
    elif heading <= 22.5 or heading >= 157.5:
        orient = "E-W"
    elif 67.5 <= heading <= 112.5:
        orient = "N-S"
    elif 22.5 < heading < 67.5:
        orient = "NW-SE"
    else:
        orient = "NE-SW"

    return {
        "archetype": arch,
        "geometry_type": geom,
        "surface_palette": surf_pal,
        "dominant_blocks": dom_blocks,
        "has_lane_markings": bool(has_markings),
        "has_automobility_slope": bool(has_auto),
        "has_tram_rail": bool(has_tram),
        "passability": passability,
        "drivable": drivable,
        "length_m": round(arc_len, 1),
        "width_mean_m": round(w_mean, 1),
        "width_max_m": round(w_max, 1),
        "y_min": y_min,
        "y_max": y_max,
        "y_mean": y_mean,
        "min_headroom_blocks": min_hr,
        "headroom_ge_3_ratio": hr3_ratio,
        "mean_grade_dy_dx": mean_grade,
        "max_grade_dy_dx": max_grade,
        "max_step_lip_blocks": round(max_lip, 2),
        "orientation": orient,
        "heading_deg": heading,
    }


def extract_canals_and_iceways(x: np.ndarray, y: np.ndarray, z: np.ndarray, mat: np.ndarray) -> List[Dict[str, Any]]:
    out_segs: List[Dict[str, Any]] = []
    for target_m, sub_kind, dom_blk in (
        (21, "ice_boat_track", "minecraft:packed_ice"),
        (23, "urban_boat_canal", "minecraft:water"),
    ):
        idx = np.nonzero(mat == target_m)[0]
        if len(idx) < 80:
            continue
        xm, ym, zm = x[idx], y[idx], z[idx]
        u, v = build_3d_edges(xm, ym, zm, np.zeros(len(idx), dtype=bool), allow_diag=True)
        nc, lbl = components_from_edges(len(idx), u, v)
        sz = np.bincount(lbl, minlength=nc)
        for cid in np.nonzero(sz >= 90)[0]:
            c_idx = np.nonzero(lbl == cid)[0]
            xc, yc, zc = xm[c_idx], ym[c_idx], zm[c_idx]
            xmin, xmax = int(xc.min()), int(xc.max())
            zmin, zmax = int(zc.min()), int(zc.max())
            diag = math.hypot(xmax - xmin + 1, zmax - zmin + 1)
            est_w = len(c_idx) / max(1.0, diag)
            if diag < 40.0 or est_w > 13.5 or est_w < 1.8 or (xmax - xmin > 900) or (zmax - zmin > 900):
                continue
            w = xmax - xmin + 3
            h = zmax - zmin + 3
            mask = np.zeros((h, w), dtype=bool)
            yg = np.full((h, w), int(np.median(yc)), dtype=np.int16)
            mask[zc - zmin + 1, xc - xmin + 1] = True
            yg[zc - zmin + 1, xc - xmin + 1] = yc
            edt = ndi.distance_transform_edt(mask)
            sk = skeletonize(mask)
            pz, px = np.nonzero(sk)
            if len(px) < 25:
                continue
            pts_raw = [(xmin + int(x_i) - 1, int(yg[z_i, x_i]), zmin + int(z_i) - 1) for z_i, x_i in zip(pz, px)]
            binned: List[Tuple[int, int, int]] = []
            step_b = 4
            if (xmax - xmin) >= (zmax - zmin):
                for b0 in range(xmin, xmax + 1, step_b):
                    grp = [p for p in pts_raw if b0 <= p[0] < b0 + step_b]
                    if grp:
                        binned.append((int(np.mean([p[0] for p in grp])), int(np.median([p[1] for p in grp])), int(np.median([p[2] for p in grp]))))
            else:
                for b0 in range(zmin, zmax + 1, step_b):
                    grp = [p for p in pts_raw if b0 <= p[2] < b0 + step_b]
                    if grp:
                        binned.append((int(np.median([p[0] for p in grp])), int(np.median([p[1] for p in grp])), int(np.mean([p[2] for p in grp]))))
            if len(binned) < 3:
                continue
            arc = sum(math.hypot(binned[i + 1][0] - binned[i][0], binned[i + 1][2] - binned[i][2]) for i in range(len(binned) - 1))
            if arc < 38.0:
                continue
            w_mean = round(float(np.median(2.0 * edt[pz, px] - 0.5)), 1)
            poly = rdp_3d(binned, eps_xz=2.0, eps_y=1.0)
            out_segs.append({
                "archetype": "boat_canal_iceway",
                "geometry_type": sub_kind,
                "surface_palette": sub_kind,
                "dominant_blocks": [dom_blk],
                "has_lane_markings": False,
                "has_automobility_slope": False,
                "has_tram_rail": False,
                "passability": "watercraft_or_iceboat",
                "drivable": False,
                "length_m": round(arc, 1),
                "width_mean_m": max(2.0, w_mean),
                "width_max_m": round(float(np.max(2.0 * edt[pz, px] - 0.5)), 1),
                "y_min": int(yc.min()),
                "y_max": int(yc.max()),
                "y_mean": round(float(np.mean(yc)), 1),
                "min_headroom_blocks": 3,
                "headroom_ge_3_ratio": 1.0,
                "mean_grade_dy_dx": 0.0,
                "max_grade_dy_dx": 0.0,
                "max_step_lip_blocks": 0.0,
                "orientation": "E-W" if (xmax - xmin) >= (zmax - zmin) else "N-S",
                "heading_deg": 0.0 if (xmax - xmin) >= (zmax - zmin) else 90.0,
                "bbox": [xmin, int(yc.min()), zmin, xmax, int(yc.max()), zmax],
                "polyline": poly,
            })
    return out_segs


MACRO_REGIONS: List[Tuple[str, str, Tuple[int, int, int, int]]] = [
    ("C01_licity_core", "鲤城区 (鲤城 · 铁堂 · 斗星 · 别墅区 · 广场前地 · 特洛伊)", (-4600, -6400, -2550, -2300)),
    ("C02_licity_airport_beihai_ftz", "鲤城国际机场 · 北海 · 自贸港 · 龙门寨", (-6200, -9200, -4600, -2300)),
    ("C03_yongxincun_leewoowae_undercity", "永兴屯 · 鲤湖地心城 · 水库瀑", (-3500, -1500, -2100, -400)),
    ("C04_leewoowae_binoeden_fuyuanshan", "鲤湖湾州 · 平安屯 · 富源山 · 豫园 · 西鲤", (-2100, -2600, -550, -500)),
    ("C05_iven_airport_diamond_bay", "十六机场 · 钻石湾 · 钻石山", (-1500, -500, -250, 700)),
    ("C06_doowei_shuyuan_tonlaan", "都会区 (树园 · 都会中心 · 通南半岛 · 平底滩 · 南中心 · 古洞)", (-550, -1050, 1200, 900)),
    ("C07_doyuesai_city1", "桃源山区 · 第一城 · 车坊", (500, -2200, 3800, -400)),
    ("C08_city2_world_tower_greenland", "第二城 (世界塔 · 绿洲园)", (2100, -2900, 4000, -1400)),
    ("C09_kulangsu_desert_chungsin", "沙城 · 冲扇 · 鼓浪屿 · 釒字塔", (-2550, -5600, -350, -3800)),
    ("C10_third_city_broville", "第三城 · 好爆污 · 南方廷 · 航天湾北 · 恶魔岛", (-350, -6400, 2100, -4100)),
    ("C11_sinwoo_hydro_yeasai_feein", "心湖 · 海鷟路 · 光福 · 岩山原 · 飞行游场", (1800, -5500, 5500, -3400)),
    ("C12_c3_east_highway_lavaland", "东线高速 · 岩形礁 · 海底玻璃隧道走廊", (1800, -7800, 4500, -5500)),
    ("C13_doondee_west_union", "铜钿城西 · 铜钿水 · 火车铜钿城 · 联合中心 · 铜钿厂", (3800, -9800, 8400, -7600)),
    ("C14_doondee_east_dawson_gia", "铜钿城东 · 道生 · 铜钿灰地 · 册那河湾 · 碧坪机场", (8400, -12000, 13500, -7600)),
    ("C15_south_commonwealth_blackforest", "南部疆域 (联邦废墟 · 黑森林)", (-2000, 900, 3000, 4800)),
]


def assign_cluster(mx: float, mz: float, stations: List[Dict[str, Any]]) -> Tuple[str, str, str, float]:
    best_st = ""
    best_d = 1e9
    for st in stations:
        d = math.hypot(mx - st["x"], mz - st["z"])
        if d < best_d:
            best_d = d
            best_st = st["name"]

    for cid, cname, (x0, z0, x1, z1) in MACRO_REGIONS:
        if x0 <= mx <= x1 and z0 <= mz <= z1:
            return cid, cname, best_st, round(best_d, 1)

    best_cid, best_cname, best_rd = "C16_outer_islands", "外围群岛与远郊联络线 (Outer Islands & Outlying Corridors)", 1e9
    for cid, cname, (x0, z0, x1, z1) in MACRO_REGIONS:
        cx = min(max(mx, x0), x1)
        cz = min(max(mz, z0), z1)
        rd = math.hypot(mx - cx, mz - cz)
        if rd < best_rd:
            best_rd = rd
            best_cid, best_cname = cid, cname
    if best_rd <= 650.0:
        return best_cid, best_cname, best_st, round(best_d, 1)
    return "C16_outer_islands", "外围群岛与远郊联络线 (Outer Islands & Outlying Corridors)", best_st, round(best_d, 1)


def build_skeleton_graph_and_segments(
    skel_nodes: Dict[Tuple[int, int, int], Dict[str, Any]],
    pal: List[str],
) -> Tuple[List[Dict[str, Any]], List[Dict[str, Any]]]:
    t0 = time.time()
    adj: Dict[Tuple[int, int, int], Set[Tuple[int, int, int]]] = {k: set() for k in skel_nodes}

    for k, nd in skel_nodes.items():
        wx, wz, s_id = k
        wy = nd["y"]
        for dx, dz in ((1, 0), (0, 1)):
            nb = (wx + dx, wz + dz, s_id)
            if nb in skel_nodes:
                dy_nb = abs(skel_nodes[nb]["y"] - wy)
                if dy_nb <= 1 or (dy_nb == 2 and ((nd["f_or"] | skel_nodes[nb]["f_or"]) & 258) != 0):
                    adj[k].add(nb); adj[nb].add(k)
        for dx, dz in ((1, 1), (1, -1)):
            nb = (wx + dx, wz + dz, s_id)
            if nb in skel_nodes:
                dy_nb = abs(skel_nodes[nb]["y"] - wy)
                if dy_nb <= 1 or (dy_nb == 2 and ((nd["f_or"] | skel_nodes[nb]["f_or"]) & 258) != 0):
                    if not ((wx + dx, wz, s_id) in adj[k] or (wx, wz + dz, s_id) in adj[k]):
                        adj[k].add(nb); adj[nb].add(k)

    by_xz: Dict[Tuple[int, int], List[Tuple[int, int, int]]] = collections.defaultdict(list)
    for k in skel_nodes:
        by_xz[(k[0], k[1])].append(k)

    portal_keys: Set[Tuple[int, int, int]] = set()
    for k, nd in skel_nodes.items():
        wx, wz, s_id = k
        wy = nd["y"]
        best_nb = None
        best_d2 = 42.25  # 6.5m cross-sheet portal transition
        for dx in range(-6, 7):
            for dz in range(-6, 7):
                d2 = dx * dx + dz * dz
                if d2 > best_d2:
                    continue
                for nb in by_xz.get((wx + dx, wz + dz), ()):
                    if nb[2] != s_id and abs(skel_nodes[nb]["y"] - wy) <= 2:
                        if d2 < best_d2:
                            best_d2 = d2
                            best_nb = nb
        if best_nb is not None:
            if best_d2 <= 9.0 or (len(adj[k]) <= 2 or len(adj[best_nb]) <= 2):
                adj[k].add(best_nb); adj[best_nb].add(k)
                portal_keys.add(k); portal_keys.add(best_nb)

    def _near_other_sheet(pt: Tuple[int, int, int]) -> bool:
        px, pz, ps = pt
        py = skel_nodes[pt]["y"]
        for dx in range(-6, 7):
            for dz in range(-6, 7):
                if dx * dx + dz * dz > 36:
                    continue
                for nb in by_xz.get((px + dx, pz + dz), ()):
                    if nb[2] != ps and abs(skel_nodes[nb]["y"] - py) <= 2:
                        return True
        return False

    pruned_total = 0
    for _ in range(4):
        leaves = [k for k, nbs in adj.items() if len(nbs) == 1 and k not in portal_keys]
        for lf in leaves:
            if lf not in adj or len(adj[lf]) != 1:
                continue
            if _near_other_sheet(lf):
                continue
            chain = [lf]
            cur, prev, arc, hit_junc = lf, None, 0.0, None
            while True:
                nbs = [x_n for x_n in adj[cur] if x_n != prev]
                if not nbs:
                    break
                nxt = nbs[0]
                arc += math.hypot(nxt[0] - cur[0], nxt[1] - cur[1])
                if len(adj[nxt]) >= 3 or nxt in portal_keys:
                    hit_junc = nxt; break
                if len(adj[nxt]) == 1:
                    break
                chain.append(nxt)
                prev, cur = cur, nxt
                if arc > 38.0:
                    break
            if hit_junc is not None:
                jw = max(1.0, 2.0 * skel_nodes[hit_junc]["hw"] - 0.5)
                if arc < min(36.0, max(12.0, 1.65 * jw)):
                    for cnode in chain:
                        for nb in list(adj[cnode]):
                            adj[nb].discard(cnode)
                        del adj[cnode]
                        pruned_total += 1

    visited_cc: Set[Tuple[int, int, int]] = set()
    for k in list(adj.keys()):
        if k in visited_cc or k not in adj:
            continue
        comp_k = []
        q = [k]; visited_cc.add(k)
        while q:
            cur = q.pop(); comp_k.append(cur)
            for nb in adj[cur]:
                if nb not in visited_cc:
                    visited_cc.add(nb); q.append(nb)
        if len(comp_k) < 22:
            for cnode in comp_k:
                del adj[cnode]

    print(f"[graph] Clean skeleton graph: {len(adj):,d} nodes (pruned {pruned_total:,d} whiskers) in {time.time()-t0:.2f}s", flush=True)

    special = {k for k, nbs in adj.items() if len(nbs) != 2}
    visited_edges: Set[Tuple[Tuple[int, int, int], Tuple[int, int, int]]] = set()
    raw_chains: List[List[Tuple[int, int, int]]] = []

    def edge_key(a, b):
        return (a, b) if a <= b else (b, a)

    for sp in sorted(special):
        for nb in sorted(adj[sp]):
            ek = edge_key(sp, nb)
            if ek in visited_edges:
                continue
            chain = [sp, nb]; visited_edges.add(ek)
            prev, cur = sp, nb
            while cur not in special:
                nbs = [x_n for x_n in adj[cur] if x_n != prev]
                if not nbs:
                    break
                nxt = nbs[0]
                ek2 = edge_key(cur, nxt)
                if ek2 in visited_edges:
                    break
                visited_edges.add(ek2); chain.append(nxt)
                prev, cur = cur, nxt
            raw_chains.append(chain)

    for k in sorted(adj.keys()):
        for nb in sorted(adj[k]):
            ek = edge_key(k, nb)
            if ek in visited_edges:
                continue
            chain = [k, nb]; visited_edges.add(ek)
            prev, cur = k, nb
            while True:
                nbs = [x_n for x_n in adj[cur] if x_n != prev]
                if not nbs:
                    break
                nxt = nbs[0]
                ek2 = edge_key(cur, nxt)
                if ek2 in visited_edges:
                    if nxt == k:
                        chain.append(k)
                    break
                visited_edges.add(ek2); chain.append(nxt)
                prev, cur = cur, nxt
            if len(chain) >= 22:
                raw_chains.append(chain)

    def node_struct_mode(nd: Dict[str, Any]) -> int:
        f0, fo = nd["f0"], nd["f_or"]
        if (f0 & 8) and ((f0 & 64) or (fo & 64)): return 4
        if f0 & 8: return 3
        if (f0 & 16) or (fo & 16): return 2
        if f0 & 32: return 1
        return 0

    split_chains: List[List[Tuple[int, int, int]]] = []
    MIN_RUN = 26
    for ch in raw_chains:
        if len(ch) < MIN_RUN * 2 + 6:
            split_chains.append(ch)
            continue
        sm = [node_struct_mode(skel_nodes[k]) for k in ch]
        i = 0
        while i < len(sm):
            j = i
            while j < len(sm) and sm[j] == sm[i]:
                j += 1
            if (j - i) < MIN_RUN and i > 0 and j < len(sm) and sm[i - 1] == sm[j]:
                for k_i in range(i, j):
                    sm[k_i] = sm[i - 1]
            i = j
        cuts = [0]
        i = 0
        while i < len(sm):
            j = i
            while j < len(sm) and sm[j] == sm[i]:
                j += 1
            if i > 0 and (i - cuts[-1]) >= MIN_RUN and (len(sm) - i) >= MIN_RUN:
                cuts.append(i)
            i = j
        cuts.append(len(ch) - 1)
        if len(cuts) == 2:
            split_chains.append(ch)
        else:
            for c_i in range(len(cuts) - 1):
                split_chains.append(ch[cuts[c_i] : cuts[c_i + 1] + 1])

    endpoint_keys = sorted({ch[0] for ch in split_chains} | {ch[-1] for ch in split_chains})
    ep_parent = {k: k for k in endpoint_keys}

    def ep_find(a):
        while ep_parent[a] != a:
            ep_parent[a] = ep_parent[ep_parent[a]]
            a = ep_parent[a]
        return a

    ep_grid: Dict[Tuple[int, int], List[Tuple[int, int, int]]] = collections.defaultdict(list)
    for k in endpoint_keys:
        ep_grid[(k[0] >> 4, k[1] >> 4)].append(k)

    for k in endpoint_keys:
        gx, gz = k[0] >> 4, k[1] >> 4
        r_merge = min(9.0, max(4.5, 0.72 * skel_nodes[k]["hw"]))
        for dgx in (-1, 0, 1):
            for dgz in (-1, 0, 1):
                for nb in ep_grid.get((gx + dgx, gz + dgz), ()):
                    if nb <= k:
                        continue
                    if nb[2] == k[2] and abs(skel_nodes[nb]["y"] - skel_nodes[k]["y"]) <= 2:
                        if math.hypot(nb[0] - k[0], nb[1] - k[1]) <= r_merge:
                            ra, rb = ep_find(k), ep_find(nb)
                            if ra != rb:
                                ep_parent[rb] = ra

    junc_groups: Dict[Tuple[int, int, int], List[Tuple[int, int, int]]] = collections.defaultdict(list)
    for k in endpoint_keys:
        junc_groups[ep_find(k)].append(k)

    key_to_jid: Dict[Tuple[int, int, int], str] = {}
    junctions_dict: Dict[str, Dict[str, Any]] = {}
    for j_idx, (root_k, members) in enumerate(sorted(junc_groups.items()), start=1):
        jid = f"J{j_idx:05d}"
        jx = int(round(np.mean([m[0] for m in members])))
        jz = int(round(np.mean([m[1] for m in members])))
        jy = int(round(np.median([skel_nodes[m]["y"] for m in members])))
        s_id = root_k[2]
        layer_str = "tunnel" if s_id == 0 else ("elevated" if s_id >= 2 or (skel_nodes[root_k]["f0"] & 48) else "surface")
        junctions_dict[jid] = {
            "id": jid, "x": jx, "y": jy, "z": jz,
            "degree": 0, "kind": "dead_end", "layer": layer_str,
            "cluster_id": "", "connected_segments": [],
        }
        for m in members:
            key_to_jid[m] = jid

    valid_chains: List[Tuple[str, str, List[Tuple[int, int, int]]]] = []
    j_inc: Dict[str, List[int]] = collections.defaultdict(list)
    for ch in split_chains:
        js, je = key_to_jid[ch[0]], key_to_jid[ch[-1]]
        arc = sum(math.hypot(ch[i + 1][0] - ch[i][0], ch[i + 1][1] - ch[i][1]) for i in range(len(ch) - 1))
        if (js == je and arc < 26.0) or arc < 9.0:
            continue
        cid_i = len(valid_chains)
        valid_chains.append((js, je, ch))
        j_inc[js].append(cid_i)
        if je != js:
            j_inc[je].append(cid_i)

    active_c = [True] * len(valid_chains)
    chains_mut = [list(vc) for vc in valid_chains]
    for jid, inc in list(j_inc.items()):
        live_inc = [ci for ci in inc if active_c[ci]]
        if len(live_inc) != 2 or live_inc[0] == live_inc[1]:
            continue
        c1, c2 = live_inc[0], live_inc[1]
        js1, je1, ch1 = chains_mut[c1]
        js2, je2, ch2 = chains_mut[c2]
        if js1 == je1 or js2 == je2:
            continue
        if node_struct_mode(skel_nodes[ch1[len(ch1) // 2]]) != node_struct_mode(skel_nodes[ch2[len(ch2) // 2]]):
            continue
        if js1 == jid:
            ch1 = list(reversed(ch1)); js1, je1 = je1, js1
        if je2 == jid:
            ch2 = list(reversed(ch2)); js2, je2 = je2, js2
        if je1 == jid and js2 == jid and js1 != je2:
            chains_mut[c1] = [js1, je2, ch1 + ch2[1:]]
            active_c[c2] = False
            j_inc[je2] = [c1 if x_c == c2 else x_c for x_c in j_inc[je2]]

    segments: List[Dict[str, Any]] = []
    for ci, (js, je, ch) in enumerate(chains_mut):
        if not active_c[ci]:
            continue
        arc = sum(math.hypot(ch[i + 1][0] - ch[i][0], ch[i + 1][1] - ch[i][1]) for i in range(len(ch) - 1))
        nd_list = [skel_nodes[k] for k in ch]
        info = classify_segment(nd_list, arc, pal)

        js_obj, je_obj = junctions_dict[js], junctions_dict[je]
        pts_3d: List[Tuple[int, int, int]] = [(js_obj["x"], js_obj["y"], js_obj["z"])]
        for nd in nd_list[1:-1]:
            pts_3d.append((nd["x"], nd["y"], nd["z"]))
        pts_3d.append((je_obj["x"], je_obj["y"], je_obj["z"]))
        poly = rdp_3d(pts_3d, eps_xz=1.8, eps_y=0.8)

        xs_c = [p[0] for p in pts_3d]
        ys_c = [p[1] for p in pts_3d]
        zs_c = [p[2] for p in pts_3d]
        pad_w = int(math.ceil(info["width_mean_m"] * 0.5))

        segments.append({
            "id": "", "cluster_id": "", "cluster_name": "",
            **info,
            "start_junction": js, "end_junction": je,
            "bbox": [min(xs_c) - pad_w, min(ys_c), min(zs_c) - pad_w, max(xs_c) + pad_w, max(ys_c), max(zs_c) + pad_w],
            "nearest_station": "", "nearest_station_dist_m": 0.0,
            "polyline": poly,
        })

    return segments, list(junctions_dict.values())


def write_compact_roads_json(path: str, dataset: Dict[str, Any]) -> None:
    with open(path, "w", encoding="utf-8") as f:
        f.write("{\n")
        f.write('  "metadata": ' + json.dumps(dataset["metadata"], ensure_ascii=False, indent=2).replace("\n", "\n  ") + ",\n")
        f.write('  "archetype_catalog": [\n')
        ac_list = dataset["archetype_catalog"]
        for i, ac in enumerate(ac_list):
            f.write("    " + json.dumps(ac, ensure_ascii=False) + ("," if i + 1 < len(ac_list) else "") + "\n")
        f.write("  ],\n")
        f.write('  "clusters": [\n')
        cl_list = dataset["clusters"]
        for i, cl in enumerate(cl_list):
            f.write("    " + json.dumps(cl, ensure_ascii=False) + ("," if i + 1 < len(cl_list) else "") + "\n")
        f.write("  ],\n")
        f.write('  "junctions": [\n')
        jn_list = dataset["junctions"]
        for i, jn in enumerate(jn_list):
            f.write("    " + json.dumps(jn, ensure_ascii=False) + ("," if i + 1 < len(jn_list) else "") + "\n")
        f.write("  ],\n")
        f.write('  "segments": [\n')
        sg_list = dataset["segments"]
        for i, sg in enumerate(sg_list):
            f.write("    " + json.dumps(sg, ensure_ascii=False) + ("," if i + 1 < len(sg_list) else "") + "\n")
        f.write("  ]\n}\n")


def main():
    t_all = time.time()
    with open(STATIONS_PATH, encoding="utf-8") as f:
        stations = json.load(f)

    data = load_hybrid_voxels()
    x, y, z, fid, flags, pal, meta = data["x"], data["y"], data["z"], data["fid"], data["flags"], data["pal"], data["meta"]

    # Map global palette IDs to semantic buckets (1..25)
    pal_buckets = np.array([semantic_bucket(nm, False) for nm in pal], dtype=np.uint8)
    mat = np.where((flags & 256) != 0, np.uint8(20), pal_buckets[fid])

    land_mask, vox_aff, margin_mask = discover_land_road_voxels_hybrid(data)
    xl, yl, zl = x[land_mask], y[land_mask], z[land_mask]
    fidl, ml, fl, affl = fid[land_mask], mat[land_mask], flags[land_mask], vox_aff[land_mask]

    sheets = assign_2d_sheets(xl, yl, zl, fl)
    skel_nodes, (hx_h, hy_h, hz_h, hf_h) = extract_skeleton_pixels(xl, yl, zl, fidl, ml, fl, affl, sheets)

    # Save verified 3D road voxels (+ safe level-crossing/island margin, co-planar gantry slits & narrow-stair bit)!
    t_npz = time.time()
    all_v = land_mask | margin_mask
    xv = np.concatenate([x[all_v], hx_h]) if len(hx_h) > 0 else x[all_v]
    yv = np.concatenate([y[all_v], hy_h]) if len(hy_h) > 0 else y[all_v]
    zv = np.concatenate([z[all_v], hz_h]) if len(hz_h) > 0 else z[all_v]
    fv = np.concatenate([flags[all_v], hf_h]) if len(hf_h) > 0 else flags[all_v]
    vk_base = np.where(land_mask[all_v], np.uint8(1), np.uint8(2))
    vkind = np.concatenate([vk_base, np.full(len(hx_h), 2, dtype=np.uint8)]) if len(hx_h) > 0 else vk_base
    st_i = np.nonzero((fv & 256) != 0)[0]
    if len(st_i) > 0:
        all_keys = np.sort(pack_keys(xv, zv, yv))
        sx_s, sy_s, sz_s = xv[st_i], yv[st_i], zv[st_i]
        nb_cells = np.zeros(len(st_i), dtype=np.int16)
        for dx_s in range(-2, 3):
            for dz_s in range(-2, 3):
                cell_hit = np.zeros(len(st_i), dtype=bool)
                for dy_s in range(-2, 3):
                    tk = pack_keys(sx_s + dx_s, sz_s + dz_s, sy_s + dy_s)
                    si = np.searchsorted(all_keys, tk)
                    v_si = si < len(all_keys)
                    cell_hit |= v_si & (all_keys[np.where(v_si, si, 0)] == tk)
                nb_cells += cell_hit.astype(np.int16)
        vkind[st_i[nb_cells < 12]] |= np.uint8(4)  # NARROW_STAIR (<3m width -> pedestrian_only)
    np.savez(OUT_VERIFIED_NPZ, x=xv, y=yv, z=zv, flags=fv, vkind=vkind)
    print(
        f"[p0.1-vox] Saved {len(xv):,d} P0.1 corridor voxels (road={int(np.sum(land_mask)):,d}, "
        f"margin+slits={int(np.sum(margin_mask))+len(hx_h):,d}, narrow_stairs={int(np.sum((vkind & 4) != 0)):,d}) "
        f"-> {OUT_VERIFIED_NPZ} in {time.time()-t_npz:.2f}s",
        flush=True,
    )

    segments, junctions_list = build_skeleton_graph_and_segments(skel_nodes, pal)

    canal_segs = extract_canals_and_iceways(x, y, z, mat)
    print(f"[canals] Extracted {len(canal_segs)} artificial canal / iceway segments", flush=True)

    jmap = {j["id"]: j for j in junctions_list}
    next_j_idx = len(junctions_list) + 1
    for cseg in canal_segs:
        p0, p1 = cseg["polyline"][0], cseg["polyline"][-1]
        j0_id = f"J{next_j_idx:05d}"; next_j_idx += 1
        j1_id = f"J{next_j_idx:05d}"; next_j_idx += 1
        jmap[j0_id] = {"id": j0_id, "x": p0[0], "y": p0[1], "z": p0[2], "degree": 0, "kind": "dead_end", "layer": "surface", "cluster_id": "", "connected_segments": []}
        jmap[j1_id] = {"id": j1_id, "x": p1[0], "y": p1[1], "z": p1[2], "degree": 0, "kind": "dead_end", "layer": "surface", "cluster_id": "", "connected_segments": []}
        cseg["start_junction"] = j0_id
        cseg["end_junction"] = j1_id
        cseg["id"] = ""
        cseg["cluster_id"] = ""
        cseg["cluster_name"] = ""
        cseg["nearest_station"] = ""
        cseg["nearest_station_dist_m"] = 0.0
        segments.append(cseg)

    for seg in segments:
        mid_pt = seg["polyline"][len(seg["polyline"]) // 2]
        cid, cname, bst, bd = assign_cluster(mid_pt[0], mid_pt[2], stations)
        seg["cluster_id"] = cid
        seg["cluster_name"] = cname
        seg["nearest_station"] = bst
        seg["nearest_station_dist_m"] = bd

    segments.sort(key=lambda s: (s["cluster_id"], -s["length_m"], s["bbox"][0], s["bbox"][2]))
    for idx_s, seg in enumerate(segments, start=1):
        sid = f"R{idx_s:05d}"
        seg["id"] = sid
        for jid in (seg["start_junction"], seg["end_junction"]):
            if jid in jmap and sid not in jmap[jid]["connected_segments"]:
                jmap[jid]["connected_segments"].append(sid)

    surv_j_old = [jid for jid, jobj in sorted(jmap.items()) if len(jobj["connected_segments"]) > 0]
    old_to_new_j = {old_id: f"J{idx_j:05d}" for idx_j, old_id in enumerate(surv_j_old, start=1)}
    for seg in segments:
        seg["start_junction"] = old_to_new_j[seg["start_junction"]]
        seg["end_junction"] = old_to_new_j[seg["end_junction"]]

    active_junctions: List[Dict[str, Any]] = []
    for old_id in surv_j_old:
        jobj = jmap[old_id]
        jobj["id"] = old_to_new_j[old_id]
        deg = len(jobj["connected_segments"])
        jobj["degree"] = deg
        if deg == 1: jobj["kind"] = "dead_end"
        elif deg == 2: jobj["kind"] = "transition_node"
        elif deg == 3: jobj["kind"] = "t_junction"
        elif deg == 4: jobj["kind"] = "crossroads"
        else: jobj["kind"] = "multi_way_hub"
        cid, _, _, _ = assign_cluster(jobj["x"], jobj["z"], stations)
        jobj["cluster_id"] = cid
        active_junctions.append(jobj)

    clusters_by_id: Dict[str, Dict[str, Any]] = {}
    for seg in segments:
        cid = seg["cluster_id"]
        if cid not in clusters_by_id:
            clusters_by_id[cid] = {
                "cluster_id": cid, "name": seg["cluster_name"],
                "bbox_xz": [seg["bbox"][0], seg["bbox"][2], seg["bbox"][3], seg["bbox"][5]],
                "elevation_range_y": [seg["y_min"], seg["y_max"]],
                "segment_count": 0, "junction_count": 0,
                "total_length_m": 0.0, "drivable_length_m": 0.0, "pedestrian_only_length_m": 0.0,
                "nearby_stations": set(),
                "archetype_breakdown_m": collections.Counter(),
                "geometry_breakdown_m": collections.Counter(),
            }
        c = clusters_by_id[cid]
        c["bbox_xz"] = [
            min(c["bbox_xz"][0], seg["bbox"][0]), min(c["bbox_xz"][1], seg["bbox"][2]),
            max(c["bbox_xz"][2], seg["bbox"][3]), max(c["bbox_xz"][3], seg["bbox"][5]),
        ]
        c["elevation_range_y"] = [min(c["elevation_range_y"][0], seg["y_min"]), max(c["elevation_range_y"][1], seg["y_max"])]
        c["segment_count"] += 1
        c["total_length_m"] += seg["length_m"]
        if seg["drivable"]:
            c["drivable_length_m"] += seg["length_m"]
        elif seg["passability"] == "pedestrian_only":
            c["pedestrian_only_length_m"] += seg["length_m"]
        if seg["nearest_station"] and seg["nearest_station_dist_m"] <= 350.0:
            c["nearby_stations"].add(seg["nearest_station"])
        c["archetype_breakdown_m"][seg["archetype"]] += seg["length_m"]
        c["geometry_breakdown_m"][seg["geometry_type"]] += seg["length_m"]

    for j in active_junctions:
        if j["cluster_id"] in clusters_by_id:
            clusters_by_id[j["cluster_id"]]["junction_count"] += 1

    clusters_list = []
    for cid in sorted(clusters_by_id.keys()):
        c = clusters_by_id[cid]
        c["total_length_m"] = round(c["total_length_m"], 1)
        c["drivable_length_m"] = round(c["drivable_length_m"], 1)
        c["pedestrian_only_length_m"] = round(c["pedestrian_only_length_m"], 1)
        c["nearby_stations"] = sorted(c["nearby_stations"])[:25]
        c["archetype_breakdown_m"] = {k: round(v, 1) for k, v in sorted(c["archetype_breakdown_m"].items(), key=lambda kv: -kv[1])}
        c["geometry_breakdown_m"] = {k: round(v, 1) for k, v in sorted(c["geometry_breakdown_m"].items(), key=lambda kv: -kv[1])}
        clusters_list.append(c)

    ARCH_META = {
        "automobility_highway": ("Automobility 现代沥青高速公路 / 快速路", "Automobility Modern Asphalt Highway & Expressway"),
        "urban_marked_avenue": ("城市标线主干大道 / 商业街", "Urban Marked Boulevard & Avenue"),
        "historic_masonry_street": ("传统石砌 / 圆石 / 砖石城市街巷", "Historic Cobblestone & Masonry City Street"),
        "bridge_viaduct": ("跨海大桥 / 跨河桥 / 城市高架路", "Cross-Sea Bridge, River Bridge & Elevated Viaduct"),
        "road_tunnel_underpass": ("地下公路隧道 / 海底玻璃隧道 / 下穿涵洞", "Underground Road Tunnel, Underwater Glass Tunnel & Underpass"),
        "ramp_sloped_hill": ("互通立交匝道 / 坡道山地公路", "Interchange Ramp & Sloped Hill Road"),
        "froglight_promenade": ("蛙明灯「松铁步」与发光景观步道", "Froglight 'Songtiebu' & Illuminated Promenade"),
        "pedestrian_footpath_plaza": ("步行街 / 园林步道 / 木栈道 / 阶梯广场", "Pedestrian Footpath, Boardwalk, Stairway & Civic Plaza"),
        "boat_canal_iceway": ("城市人工运河航道 / 冰船滑道", "Engineered Urban Boat Canal & Ice-Boat Track"),
    }

    arch_groups: Dict[str, List[Dict[str, Any]]] = collections.defaultdict(list)
    geom_counts: Dict[str, Tuple[int, float]] = {}
    for seg in segments:
        arch_groups[seg["archetype"]].append(seg)
        g = seg["geometry_type"]
        cnt, ln = geom_counts.get(g, (0, 0.0))
        geom_counts[g] = (cnt + 1, ln + seg["length_m"])

    archetype_catalog = []
    for aid, (zh, en) in ARCH_META.items():
        grp = arch_groups.get(aid, [])
        if not grp:
            continue
        blk_c = collections.Counter()
        pal_c = collections.Counter()
        pass_c = collections.Counter()
        for s in grp:
            for b in s["dominant_blocks"]:
                blk_c[b] += 1
            pal_c[s["surface_palette"]] += 1
            pass_c[s["passability"]] += 1
        archetype_catalog.append({
            "archetype_id": aid, "label_zh": zh, "label_en": en,
            "segment_count": len(grp),
            "total_length_m": round(sum(s["length_m"] for s in grp), 1),
            "width_median_m": round(float(np.median([s["width_mean_m"] for s in grp])), 1),
            "width_range_m": [round(min(s["width_mean_m"] for s in grp), 1), round(max(s["width_max_m"] for s in grp), 1)],
            "elevation_range_y": [min(s["y_min"] for s in grp), max(s["y_max"] for s in grp)],
            "top_dominant_blocks": [b for b, _ in blk_c.most_common(6)],
            "surface_palettes": dict(pal_c.most_common(6)),
            "passability_counts": dict(pass_c),
        })

    tot_len = round(sum(s["length_m"] for s in segments), 1)
    driv_std_len = round(sum(s["length_m"] for s in segments if s["passability"] == "drivable_standard"), 1)
    driv_off_len = round(sum(s["length_m"] for s in segments if s["passability"] == "drivable_offroad_only"), 1)
    ped_len = round(sum(s["length_m"] for s in segments if s["passability"] == "pedestrian_only"), 1)
    wat_len = round(sum(s["length_m"] for s in segments if s["passability"] == "watercraft_or_iceboat"), 1)

    dataset = {
        "metadata": {
            "server": "<configured-prod-server>",
            "world": "world2",
            "minecraft_version": "1.20.1",
            "scan_mode": "100%_read_only_hybrid_seeded_palette_urban_canyon_v4",
            "generated_at": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            "sop_compliance_note": (
                "Phase 1 reconnaissance was executed 100% READ-ONLY against world2/region/*.mca with zero block, "
                "file, or server mutations. Per FrankRail repo SOP, any future phase that places in-game blocks "
                "or signs MUST use frankrailai/cli/mtr_kit.py and pass `python frankrailai/cli/frai.py --prod qa` with exit 0."
            ),
            "installed_road_vehicle_mods": [
                {
                    "mod_jar": "automobility-0.4.2+1.20.1-fabric.jar",
                    "role": "Primary road driving mod (standard wheel stepHeight=0.6, street=0.5, off-road=1.1).",
                    "registered_blocks": [
                        "automobility:slope", "automobility:steep_slope", "automobility:dash_panel",
                        "automobility:slope_with_dash_panel", "automobility:steep_slope_with_dash_panel",
                        "automobility:launch_gel", "automobility:grass_off_road", "automobility:dirt_off_road",
                        "automobility:sand_off_road", "automobility:snow_off_road", "automobility:allow",
                    ],
                },
                {
                    "mod_jar": "ClickSigns-1.0.2+1.20.1.jar",
                    "role": "Highway overhead gantry & street name signage mod (clicksigns:road_sign).",
                    "registered_blocks": ["clicksigns:road_sign"],
                },
                {
                    "mod_jar": "MTR-fabric-4.0.5+1.20.1-destination-sign.jar",
                    "role": "Transit network.",
                    "registered_blocks": ["mtr:*"],
                },
            ],
            "world_scan_summary": {
                "total_mca_regions": meta["total_mca_files"],
                "active_mca_regions": meta["active_mca_files"],
                "total_chunks_scanned": meta["total_chunks_scanned"],
                "built_chunks_scanned": meta["built_chunks_scanned"],
                "raw_candidate_voxels": meta["total_candidate_voxels"],
                "live_mtr_rails_subtracted": 14704,
                "filtered_land_road_voxels": int(np.sum(land_mask)),
                "skeleton_centerline_voxels": len(skel_nodes),
                "total_segments": len(segments),
                "total_junctions": len(active_junctions),
                "total_clusters": len(clusters_list),
                "total_centerline_length_m": tot_len,
                "drivable_standard_length_m": driv_std_len,
                "drivable_offroad_only_length_m": driv_off_len,
                "pedestrian_only_length_m": ped_len,
                "watercraft_or_iceboat_length_m": wat_len,
                "geometry_breakdown": {
                    g: {"segments": cnt, "length_m": round(ln, 1)}
                    for g, (cnt, ln) in sorted(geom_counts.items(), key=lambda kv: -kv[1][1])
                },
                "exact_mod_block_counts": meta["exact_mod_block_counts"],
            },
        },
        "archetype_catalog": archetype_catalog,
        "clusters": clusters_list,
        "junctions": active_junctions,
        "segments": segments,
    }

    write_compact_roads_json(OUT_JSON, dataset)
    print(
        f"\n=== HYBRID v4 ROAD NETWORK EXTRACTION COMPLETE ({time.time()-t_all:.1f}s) ===\n"
        f"  Wrote {OUT_JSON} ({os.path.getsize(OUT_JSON)/1048576:.2f} MB)\n"
        f"  Segments : {len(segments):,d} | Junctions: {len(active_junctions):,d} | Clusters: {len(clusters_list)}\n"
        f"  Total len: {tot_len:,.1f} m ({tot_len/1000:.2f} km)\n"
        f"    - Drivable (standard <=0.5 lip, 0 full steps): {driv_std_len:,.1f} m\n"
        f"    - Drivable (off-road 1.0 step)               : {driv_off_len:,.1f} m\n"
        f"    - Pedestrian-only                            : {ped_len:,.1f} m\n"
        f"    - Canal / Iceway                             : {wat_len:,.1f} m",
        flush=True,
    )


if __name__ == "__main__":
    main()
