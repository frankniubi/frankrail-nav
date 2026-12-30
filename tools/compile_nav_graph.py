#!/usr/bin/env python3
"""
FrankRail Navigation Graph Compiler (FRNV v1 binary + optional trailing TGE0 rail geometry, GZIP).

Upgrades in v4 (Hybrid Road Discovery + Claude Opus 5.6 P0.1 & P1.1):
  - P0.1 Physically Block-Verified Connectors & Step Safety:
      * Loads 3D verified walkable road/crossing voxels (`work/nav_recon/roads/_verified_road_voxels.npz`).
      * Runs a 3D voxel-corridor A* passability test (with exact slab/slope/stair step-lip physics and
        anti-corner-clipping) on EVERY proposed synthetic connector (Tiers 0, 1a, 1b, 1c, 2, 3, 4) and
        verifies scanned drivable base polylines.
      * Eliminates Tier 4's `dist2d < 4.0` vertical-cliff grade bypass, hard-rejects unverified `|dy| > 4`
        cliffs and unpassable gaps, computes conservative `max(upass, vpass, interior_pass_ord)` capability
        (never promoting pedestrian or `1.0`-step climbs to `DRIVABLE_STANDARD`), and emits verified 3D
        connector polylines split to `<= 12m` vertical spans.
  - P1.1 Optional Trailing `TGE0` Real Curved MTR Rail-Track Geometry Section:
      * Appends `TGE0 v1` (`0x54474530`, Big-Endian `>III` header + `>qqBH` + `float32[ptCount*3]` directed
        `(fromPlatformId, toPlatformId)` 3D polylines from `work/nav_recon/roads/_tge0_rail_hops.json`)
        immediately after Section 5 (`routes`), preserving 100% backward compatibility with older readers.

Reads:
  - work/nav_recon/roads/roads_raw.json
  - work/nav_recon/roads/_verified_road_voxels.npz
  - work/nav_recon/roads/_tge0_rail_hops.json
  - work/nav_recon/roadmap/road_network_named.json
  - work/nav_recon/signs_transit/transit_exits.json
"""

from __future__ import annotations

import collections
import functools
import gzip
import hashlib
import heapq
import io
import json
import math
import re
import struct
import sys
import time
import zlib
from pathlib import Path
from typing import Optional

import numpy as np

RAW_CAVE_ROCK_BLOCKS = {
    "minecraft:stone", "minecraft:deepslate", "minecraft:tuff",
    "minecraft:granite", "minecraft:diorite", "minecraft:andesite",
    "minecraft:gravel", "minecraft:dirt", "minecraft:coarse_dirt",
    "minecraft:calcite", "minecraft:smooth_basalt", "minecraft:obsidian",
    "minecraft:magma_block", "minecraft:rooted_dirt", "minecraft:podzol",
}
LAWN_TURF_MIMICS = {
    "minecraft:green_wool", "minecraft:lime_wool",
    "minecraft:green_terracotta", "minecraft:lime_terracotta",
    "minecraft:green_concrete_powder", "minecraft:lime_concrete_powder",
}
NON_LAND_BLOCKS = {
    "minecraft:air", "minecraft:water",
    "minecraft:ice", "minecraft:packed_ice", "minecraft:blue_ice",
}

MAGIC = 0x46524E56  # "FRNV"
VERSION = 1

TGE0_MAGIC = 0x54474530  # "TGE0"
TGE0_VERSION = 1

PASSABILITY_ORD = {
    "drivable_standard": 0,
    "drivable_offroad_only": 1,
    "pedestrian_only": 2,
    "watercraft_or_iceboat": 3,
}

LAYER_ORD = {
    "tunnel": 0,
    "surface": 1,
    "elevated": 2,
}

FARE_ORD = {
    "gated": 0,
    "validator_only": 1,
    "gateless": 2,
}

MODE_ORD = {
    "metro": 0,
    "light_rail": 1,
    "bus": 2,
    "hsr": 3,
    "airplane": 4,
    "boat": 5,
    "cable_car": 6,
}

MODE_CRUISE_MPS = {
    0: 22.0,  # METRO
    1: 14.0,  # LIGHT_RAIL
    2: 12.5,  # BUS
    3: 55.0,  # HSR
    4: 65.0,  # AIRPLANE
    5: 15.0,  # BOAT
    6: 10.0,  # CABLE_CAR
}

HIGHWAY_GEOMS = {
    "multi_lane_highway",
    "bridge",
    "elevated_viaduct",
    "road_tunnel",
    "underwater_glass_tunnel",
    "ramp_sloped_hill",
}


class UnionFind:
    def __init__(self, n: int) -> None:
        self.parent = list(range(n))

    def find(self, a: int) -> int:
        p = self.parent
        while p[a] != a:
            p[a] = p[p[a]]
            a = p[a]
        return a

    def union(self, a: int, b: int) -> bool:
        ra, rb = self.find(a), self.find(b)
        if ra != rb:
            self.parent[ra] = rb
            return True
        return False


class StringPool:
    def __init__(self) -> None:
        self.items: list[str] = [""]
        self.index: dict[str, int] = {"": 0}

    def intern(self, s: str | None) -> int:
        v = "" if s is None else str(s)
        idx = self.index.get(v)
        if idx is not None:
            return idx
        idx = len(self.items)
        self.items.append(v)
        self.index[v] = idx
        return idx


def write_java_utf(buf: io.BytesIO, s: str) -> None:
    raw = s.encode("utf-8")
    if len(raw) > 65535:
        raw = raw[:65535]
    buf.write(struct.pack(">H", len(raw)))
    buf.write(raw)


def segment_layer_ord(seg: dict) -> int:
    geom = seg.get("geometry_type", "")
    arch = seg.get("archetype", "")
    if geom in ("road_tunnel", "underwater_glass_tunnel", "underpass") or arch == "road_tunnel_underpass":
        return 0  # TUNNEL
    if geom in ("elevated_viaduct", "bridge") or arch == "bridge_viaduct":
        return 2  # ELEVATED
    return 1  # SURFACE


def segment_passability_ord(seg: dict) -> int:
    """P0.1 strict passability mapping: never blindly promote pedestrian segments to drivable,
    and never leave unsloped >0.55 step-lip segments in DRIVABLE_STANDARD (0)."""
    p = seg.get("passability", "pedestrian_only")
    ord_val = PASSABILITY_ORD.get(p, 2)
    if ord_val == 0:
        lip = float(seg.get("max_step_lip_blocks", 0.0))
        if lip > 0.55 and not seg.get("has_automobility_slope"):
            return 1  # DRIVABLE_OFFROAD
    return ord_val


def segment_archetype_str(seg: dict) -> str:
    geom = seg.get("geometry_type", "")
    if geom == "stairway":
        return "stairway"
    return seg.get("archetype", geom or "")


def outward_tangent(pts: list[list[float]], is_start: bool, lookback_m: float = 12.0) -> tuple[float, float]:
    n = len(pts)
    if n < 2:
        return (0.0, 0.0)
    lb = max(12.0, lookback_m)
    if is_start:
        p0 = pts[0]
        p1 = pts[-1]
        for k in range(1, n):
            if math.hypot(pts[k][0] - p0[0], pts[k][2] - p0[2]) >= lb:
                p1 = pts[k]
                break
        dx, dz = p0[0] - p1[0], p0[2] - p1[2]
    else:
        p0 = pts[-1]
        p1 = pts[0]
        for k in range(n - 2, -1, -1):
            if math.hypot(pts[k][0] - p0[0], pts[k][2] - p0[2]) >= lb:
                p1 = pts[k]
                break
        dx, dz = p0[0] - p1[0], p0[2] - p1[2]
    L = math.hypot(dx, dz)
    return (dx / L, dz / L) if L > 1e-6 else (0.0, 0.0)


def rdp_3d_float(
    pts: list[tuple[float, float, float]],
    eps_xz: float = 1.25,
    eps_y: float = 0.45,
) -> list[list[float]]:
    if len(pts) <= 2:
        return [[round(float(p[0]), 2), round(float(p[1]), 2), round(float(p[2]), 2)] for p in pts]
    stack = [(0, len(pts) - 1)]
    keep = [False] * len(pts)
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
        best_s = -1.0
        best_i = -1
        for k in range(i0 + 1, i1):
            xk, yk, zk = pts[k]
            if l2 < 1e-9:
                d_xz = math.hypot(xk - x0, zk - z0)
                t = 0.0
            else:
                t = max(0.0, min(1.0, ((xk - x0) * dx + (zk - z0) * dz) / l2))
                d_xz = math.hypot(xk - (x0 + t * dx), zk - (z0 + t * dz))
            d_y = abs(yk - (y0 + t * dy))
            sc = max(d_xz / eps_xz, d_y / eps_y)
            if sc > best_s:
                best_s = sc
                best_i = k
        if best_s > 1.0 and best_i != -1:
            keep[best_i] = True
            stack.append((i0, best_i))
            stack.append((best_i, i1))
    return [
        [round(float(pts[i][0]), 2), round(float(pts[i][1]), 2), round(float(pts[i][2]), 2)]
        for i, k_flag in enumerate(keep)
        if k_flag
    ]


def step_pass_ord(y1: int, f1: int, k1: int, y2: int, f2: int, k2: int) -> Optional[int]:
    """Exact physical block-to-block transition capability between 8-connected walkable voxels.

    Returns:
      0 -> DRIVABLE_STANDARD (<= 0.5 slab/flat step, automobility:slope, or wide >=3m vehicular stair ramp)
      1 -> DRIVABLE_OFFROAD  (1.0 raw block climb or steep slope; unclimbable by standard/street/steel wheels)
      2 -> PEDESTRIAN_ONLY   (narrow <3m pedestrian staircase or 1.5/2.0 stair climb)
      None -> IMPASSABLE     (cliff, wall, or >1.0 unsloped vertical jump)
    """
    h1 = y1 + (0.5 if (f1 & 4) else 1.0)
    h2 = y2 + (0.5 if (f2 & 4) else 1.0)
    if h1 <= h2:
        h_lo, f_lo, k_lo = h1, f1, k1
        h_hi, f_hi, k_hi = h2, f2, k2
    else:
        h_lo, f_lo, k_lo = h2, f2, k2
        h_hi, f_hi, k_hi = h1, f1, k1
    dh = h_hi - h_lo
    if dh <= 0.5:
        return 0
    if dh == 1.0:
        if (f_lo & 3) != 0:
            return 0  # Automobility slope / steep_slope sitting at y_lo + 1
        if (f_hi & 256) != 0:
            return 2 if (k_hi & 4) != 0 else 0  # Narrow stair (<3m) -> PEDESTRIAN_ONLY
        if (f_lo & 256) != 0:
            return 2 if (k_lo & 4) != 0 else 0  # Wide stair top stepping onto landing
        return 1  # Raw 1.0-block step -> DRIVABLE_OFFROAD ONLY
    if dh == 1.5:
        if (f_lo & 2) != 0:
            return 1
        if (f_hi & 256) != 0:
            return 2
        return None
    if dh == 2.0:
        if (f_lo & 2) != 0:
            return 1
        if (f_lo & 256) != 0 and (f_hi & 256) != 0:
            return 2
        return None
    return None


class VoxelCorridorVerifier:
    """P0.1 3D Block-Verified Corridor Engine backed by `_verified_road_voxels.npz`
    + lazy per-MCA region fallback to `_world2_hybrid_voxels.bin` (v5 upgrade)."""

    def __init__(
        self,
        npz_path: Path,
        hybrid_bin_path: Optional[Path] = None,
        hybrid_meta_path: Optional[Path] = None,
    ) -> None:
        t0 = time.perf_counter()
        if not npz_path.is_file():
            raise FileNotFoundError(
                f"P0.1 required voxel index missing: {npz_path} (run work/nav_recon/roads/_build_roads.py first)"
            )
        zdata = np.load(npz_path)
        rx = zdata["x"].astype(np.int32)
        ry = zdata["y"].astype(np.int16)
        rz = zdata["z"].astype(np.int32)
        rf = zdata["flags"].astype(np.uint16)
        rk = zdata["vkind"].astype(np.uint8) if "vkind" in zdata.files else np.ones(len(rx), dtype=np.uint8)

        ck = (((rx >> 4).astype(np.int64) + 32768) << 16) | ((rz >> 4).astype(np.int64) + 32768)
        order = np.argsort(ck, kind="mergesort")
        self.x = rx[order]
        self.y = ry[order]
        self.z = rz[order]
        self.flags = rf[order]
        self.vkind = rk[order]

        ck_sorted = ck[order]
        uk, starts = np.unique(ck_sorted, return_index=True)
        ends = np.append(starts[1:], len(order))
        self.chunk_slices: dict[int, tuple[int, int]] = {
            int(k): (int(s), int(e)) for k, s, e in zip(uk.tolist(), starts.tolist(), ends.tolist())
        }

        self.hybrid_bin_path = hybrid_bin_path if (hybrid_bin_path and hybrid_bin_path.is_file()) else None
        self.hybrid_regions: dict[tuple[int, int], tuple[int, int, list[str]]] = {}
        self.hybrid_fallback_hits = 0
        self.canopy_bridge_hits = 0
        if self.hybrid_bin_path and hybrid_meta_path and hybrid_meta_path.is_file():
            with hybrid_meta_path.open("r", encoding="utf-8") as mf:
                hmeta = json.load(mf)
            for reg in hmeta.get("regions", []):
                if int(reg.get("length", 0)) <= 0 or int(reg.get("voxels", 0)) <= 0:
                    continue
                rrx = int(reg.get("rx", int(reg["mca"].split(".")[1])))
                rrz = int(reg.get("rz", int(reg["mca"].split(".")[2])))
                self.hybrid_regions[(rrx, rrz)] = (
                    int(reg["offset"]),
                    int(reg["length"]),
                    list(reg.get("pal") or ["minecraft:air"]),
                )

        print(
            f"[p0.1-init] Loaded {len(self.x):,d} verified 3D corridor voxels across "
            f"{len(self.chunk_slices):,d} chunks (+{len(self.hybrid_regions):,d} lazy hybrid MCA regions) "
            f"in {time.perf_counter() - t0:.2f}s",
            flush=True,
        )

    @functools.lru_cache(maxsize=6144)
    def _chunk_cols(self, ck: int) -> dict[tuple[int, int], list[tuple[int, int, int]]]:
        sl = self.chunk_slices.get(ck)
        if sl is None:
            return {}
        s, e = sl
        cols: dict[tuple[int, int], list[tuple[int, int, int]]] = {}
        xs = self.x[s:e].tolist()
        ys = self.y[s:e].tolist()
        zs = self.z[s:e].tolist()
        fs = self.flags[s:e].tolist()
        ks = self.vkind[s:e].tolist()
        for vx, vy, vz, vf, vk in zip(xs, ys, zs, fs, ks):
            key = (vx, vz)
            lst = cols.get(key)
            if lst is None:
                cols[key] = [(vy, vf, vk)]
            else:
                lst.append((vy, vf, vk))
        return cols

    @functools.lru_cache(maxsize=256)
    def _hybrid_region_index(
        self, rx: int, rz: int
    ) -> Optional[tuple[bytes, dict[int, tuple[int, int]], np.ndarray, np.ndarray, np.ndarray, int]]:
        reg = self.hybrid_regions.get((rx, rz))
        if reg is None or self.hybrid_bin_path is None:
            return None
        off, length, pal = reg
        hdr_unpack = struct.Struct("<iiI").unpack_from
        is_bad_blk = np.array([nm in NON_LAND_BLOCKS for nm in pal], dtype=bool)
        is_cave_blk = np.array([nm in RAW_CAVE_ROCK_BLOCKS for nm in pal], dtype=bool)
        is_turf_blk = np.array([nm in LAWN_TURF_MIMICS for nm in pal], dtype=bool)
        n_pal = len(pal)

        with self.hybrid_bin_path.open("rb") as bf:
            bf.seek(off)
            rbuf = zlib.decompress(bf.read(length))

        idx: dict[int, tuple[int, int]] = {}
        pos = 0
        n_buf = len(rbuf)
        while pos < n_buf:
            cx, cz, nv = hdr_unpack(rbuf, pos)
            pos += 12
            if nv > 0:
                idx[((cx + 32768) << 16) | (cz + 32768)] = (pos, nv)
            pos += nv * 7
        return (rbuf, idx, is_bad_blk, is_cave_blk, is_turf_blk, n_pal)

    @functools.lru_cache(maxsize=8192)
    def _hybrid_chunk_cols(self, cx: int, cz: int) -> dict[tuple[int, int], list[tuple[int, int, int]]]:
        rinfo = self._hybrid_region_index(cx >> 5, cz >> 5)
        if rinfo is None:
            return {}
        rbuf, idx, is_bad_blk, is_cave_blk, is_turf_blk, n_pal = rinfo
        ck = ((cx + 32768) << 16) | (cz + 32768)
        span = idx.get(ck)
        if span is None:
            return {}
        pos, nv = span
        vox_dtype = np.dtype([("lxz", "<u1"), ("y", "<i2"), ("pid", "<u2"), ("flags", "<u2")])
        arr = np.frombuffer(rbuf, dtype=vox_dtype, count=nv, offset=pos)
        pids = np.minimum(arr["pid"].astype(np.int32), n_pal - 1)
        ys_a = arr["y"].astype(np.int32)
        fl_a = arr["flags"].astype(np.uint16)
        keep = (~is_bad_blk[pids]) & (pids > 0)
        is_raw_cave = (((fl_a & 8) != 0) | (((fl_a & 8192) == 0) & (ys_a < 48))) & is_cave_blk[pids] & ((fl_a & 3) == 0)
        is_turf_grass = is_turf_blk[pids] & ((fl_a & 32768) != 0) & ((fl_a & 8) == 0)
        keep &= (~is_raw_cave) & (~is_turf_grass)
        if not np.any(keep):
            return {}
        lxz = arr["lxz"][keep].astype(np.int32)
        xs_k = ((cx << 4) + (lxz >> 4)).tolist()
        zs_k = ((cz << 4) + (lxz & 15)).tolist()
        ys_k = ys_a[keep].tolist()
        fs_k = fl_a[keep].tolist()
        cols: dict[tuple[int, int], list[tuple[int, int, int]]] = {}
        for vx, vy, vz, vf in zip(xs_k, ys_k, zs_k, fs_k):
            key = (vx, vz)
            lst = cols.get(key)
            if lst is None:
                cols[key] = [(vy, vf, 2)]
            else:
                lst.append((vy, vf, 2))
        return cols

    def has_support_near(
        self, px: float, py: float, pz: float, r_xz: float = 3.5, r_y: float = 2.5, use_hybrid: bool = False
    ) -> bool:
        ix0 = int(math.floor(px - r_xz))
        ix1 = int(math.ceil(px + r_xz))
        iz0 = int(math.floor(pz - r_xz))
        iz1 = int(math.ceil(pz + r_xz))
        r2 = r_xz * r_xz
        for cx in range(ix0 >> 4, (ix1 >> 4) + 1):
            for cz in range(iz0 >> 4, (iz1 >> 4) + 1):
                ck = ((cx + 32768) << 16) | (cz + 32768)
                cols = self._chunk_cols(ck)
                hcols = self._hybrid_chunk_cols(cx, cz) if use_hybrid else {}
                if not cols and not hcols:
                    continue
                x_lo = max(ix0, cx << 4)
                x_hi = min(ix1, (cx << 4) + 15)
                z_lo = max(iz0, cz << 4)
                z_hi = min(iz1, (cz << 4) + 15)
                for vx in range(x_lo, x_hi + 1):
                    dx2 = (vx - px) * (vx - px)
                    if dx2 > r2:
                        continue
                    for vz in range(z_lo, z_hi + 1):
                        if dx2 + (vz - pz) * (vz - pz) > r2:
                            continue
                        col = cols.get((vx, vz))
                        if col:
                            for vy, _, _ in col:
                                if abs(vy - py) <= r_y:
                                    return True
                        if hcols:
                            hcol = hcols.get((vx, vz))
                            if hcol:
                                for vy, _, _ in hcol:
                                    if abs(vy - py) <= r_y:
                                        return True
        return False

    def verify_corridor_voxel_path(
        self,
        ux: float,
        uy: float,
        uz: float,
        vx: float,
        vy: float,
        vz: float,
        req_max_ord: int = 1,
        allow_k2_max: int = 16,
        allow_hybrid_fallback: bool = True,
    ) -> Optional[tuple[int, list[list[float]], float]]:
        """Run bounded 8-connected 3D A* inside the `U -> V` voxel tube.
        Fast path uses `_verified_road_voxels.npz` (+ <=2-block co-planar canopy/rail-crossing bridge).
        If that fails and `allow_hybrid_fallback=True`, retries with non-cave walkable voxels from
        `_world2_hybrid_voxels.bin` as `vkind=2` support (preserving exact `step_pass_ord` cliff physics!)."""
        res = self._run_corridor_astar(ux, uy, uz, vx, vy, vz, req_max_ord, allow_k2_max, use_hybrid=False)
        if res is not None:
            return res
        if allow_hybrid_fallback and self.hybrid_regions:
            res_h = self._run_corridor_astar(
                ux, uy, uz, vx, vy, vz, req_max_ord, max(allow_k2_max, 28), use_hybrid=True
            )
            if res_h is not None:
                self.hybrid_fallback_hits += 1
                return res_h
        return None

    def _run_corridor_astar(
        self,
        ux: float,
        uy: float,
        uz: float,
        vx: float,
        vy: float,
        vz: float,
        req_max_ord: int,
        allow_k2_max: int,
        use_hybrid: bool,
    ) -> Optional[tuple[int, list[list[float]], float]]:
        dx_uv = vx - ux
        dz_uv = vz - uz
        dist2d = math.hypot(dx_uv, dz_uv)
        dist3d = math.dist((ux, uy, uz), (vx, vy, vz))
        l2_uv = dx_uv * dx_uv + dz_uv * dz_uv

        tube_r = min(16.0, max(5.5, 0.28 * dist2d + 4.5))
        tube_r2 = tube_r * tube_r
        ymin_w = int(math.floor(min(uy, vy))) - 6
        ymax_w = int(math.ceil(max(uy, vy))) + 6

        ix0 = int(math.floor(min(ux, vx) - tube_r))
        ix1 = int(math.ceil(max(ux, vx) + tube_r))
        iz0 = int(math.floor(min(uz, vz) - tube_r))
        iz1 = int(math.ceil(max(uz, vz) + tube_r))

        voxels: list[tuple[int, int, int, int, int]] = []
        col_vids: dict[tuple[int, int], list[int]] = {}
        col_max_y: dict[tuple[int, int], int] = {}

        for cx in range(ix0 >> 4, (ix1 >> 4) + 1):
            for cz in range(iz0 >> 4, (iz1 >> 4) + 1):
                ck = ((cx + 32768) << 16) | (cz + 32768)
                cols = self._chunk_cols(ck)
                hcols = self._hybrid_chunk_cols(cx, cz) if use_hybrid else {}
                if not cols and not hcols:
                    continue
                keys_iter = cols.keys() if not hcols else (cols.keys() | hcols.keys())
                for px, pz in keys_iter:
                    if px < ix0 or px > ix1 or pz < iz0 or pz > iz1:
                        continue
                    if l2_uv < 1e-9:
                        d2_seg = (px - ux) ** 2 + (pz - uz) ** 2
                    else:
                        t_p = max(0.0, min(1.0, ((px - ux) * dx_uv + (pz - uz) * dz_uv) / l2_uv))
                        proj_x = ux + t_p * dx_uv
                        proj_z = uz + t_p * dz_uv
                        d2_seg = (px - proj_x) ** 2 + (pz - proj_z) ** 2
                    if d2_seg > tube_r2:
                        continue
                    max_py = -32768
                    vlist: list[int] = []
                    seen_ys: set[int] = set()
                    v_entries = cols.get((px, pz))
                    if v_entries:
                        for py, pf, pk in v_entries:
                            if py > max_py:
                                max_py = py
                            if ymin_w <= py <= ymax_w:
                                seen_ys.add(py)
                                vid = len(voxels)
                                voxels.append((px, py, pz, pf, pk))
                                vlist.append(vid)
                    if hcols:
                        h_entries = hcols.get((px, pz))
                        if h_entries:
                            for py, pf, pk in h_entries:
                                if py > max_py:
                                    max_py = py
                                if ymin_w <= py <= ymax_w and py not in seen_ys:
                                    seen_ys.add(py)
                                    vid = len(voxels)
                                    voxels.append((px, py, pz, pf, pk))
                                    vlist.append(vid)
                    if max_py > -32768:
                        col_max_y[(px, pz)] = max_py
                    if vlist:
                        col_vids[(px, pz)] = vlist

        if not voxels:
            return None

        # Anchor start & goal on verified voxels near U and V (`|dy| <= 2.0`, `r_xz <= 3.5`)
        starts_near: list[tuple[float, int, int]] = []
        starts_fb: list[tuple[float, int, int]] = []
        goals_near: set[int] = set()
        best_goal_fb: tuple[float, int] | None = None

        for vid, (px, py, pz, pf, pk) in enumerate(voxels):
            du_xz = math.hypot(px - ux, pz - uz)
            du_y = abs(py - uy)
            if du_xz <= 3.5 and du_y <= 2.0:
                init_ord = 0
                if du_y > 1.05 and (pf & 263) == 0:
                    init_ord = 1
                if init_ord <= req_max_ord:
                    sc_u = du_xz * 0.35 + du_y * 0.9 + (0.0 if (pk & 1) else 1.5)
                    if (pk & 1) and du_xz <= 2.6 and du_y <= 1.6:
                        starts_near.append((sc_u, init_ord, vid))
                    else:
                        starts_fb.append((sc_u, init_ord, vid))

            dv_xz = math.hypot(px - vx, pz - vz)
            dv_y = abs(py - vy)
            if dv_xz <= 3.5 and dv_y <= 2.0:
                end_ord = 0
                if dv_y > 1.05 and (pf & 263) == 0:
                    end_ord = 1
                if end_ord <= req_max_ord:
                    sc_v = dv_xz * 0.35 + dv_y * 0.9 + (0.0 if (pk & 1) else 1.5)
                    if (pk & 1) and dv_xz <= 2.6 and dv_y <= 1.6:
                        goals_near.add(vid)
                    elif best_goal_fb is None or sc_v < best_goal_fb[0]:
                        best_goal_fb = (sc_v, vid)

        seed_starts = starts_near if starts_near else (sorted(starts_fb)[:2] if starts_fb else [])
        if not seed_starts:
            return None
        if not goals_near:
            if best_goal_fb is None:
                return None
            goals_near.add(best_goal_fb[1])

        max_geo_len = max(dist3d + 10.0, dist3d * 1.60)
        best_state: dict[tuple[int, int], float] = {}
        parent: dict[tuple[int, int], tuple[int, int]] = {}
        pq: list[tuple[float, float, int, int, float, int]] = []

        for sc_u, init_ord, svid in seed_starts:
            sx, sy, sz, _, sk = voxels[svid]
            k2_0 = 0 if (sk & 1) else 1
            if k2_0 > allow_k2_max:
                continue
            g0 = sc_u + (6.0 if init_ord == 1 else (18.0 if init_ord == 2 else 0.0))
            st_k = (svid, init_ord)
            if g0 >= best_state.get(st_k, 1e18) - 1e-6:
                continue
            h0 = math.dist((sx, sy, sz), (vx, vy, vz)) * 0.92
            best_state[st_k] = g0
            heapq.heappush(pq, (g0 + h0, g0, init_ord, k2_0, 0.0, svid))

        DIRS8 = (
            (1, 0, 1.0), (-1, 0, 1.0), (0, 1, 1.0), (0, -1, 1.0),
            (1, 1, 1.41421356), (1, -1, 1.41421356), (-1, 1, 1.41421356), (-1, -1, 1.41421356),
        )

        pops = 0
        hit_goal: tuple[tuple[int, int], int] | None = None  # ((goal_vid, w_ord), final_worst_ord)

        while pq and pops < 5500:
            _, g_cur, w_ord, k2_cnt, geo_d, cur = heapq.heappop(pq)
            cur_key = (cur, w_ord)
            if g_cur > best_state.get(cur_key, 1e18) + 1e-6:
                continue
            if cur in goals_near:
                gx_g, gy_g, gz_g, gf_g, _ = voxels[cur]
                f_ord = max(w_ord, 1) if (abs(gy_g - vy) > 1.05 and (gf_g & 263) == 0) else w_ord
                if f_ord <= req_max_ord:
                    hit_goal = (cur_key, f_ord)
                    break
            pops += 1
            x1, y1, z1, f1, k1 = voxels[cur]

            for dx, dz, step_d in DIRS8:
                nx, nz = x1 + dx, z1 + dz
                nb_vids = col_vids.get((nx, nz))
                # Under-overpass / suspension-gantry shadow traversal: if an orthogonal lower-deck voxel
                # hits a shadow column where a verified upper road/gantry deck sits >= 5 blocks overhead
                # at EVERY intermediate block, bridge straight under the overpass to the co-planar exit voxel!
                if not nb_vids:
                    if (dx == 0 or dz == 0) and (k1 & 1) != 0 and col_max_y.get((nx, nz), -32768) >= y1 + 5:
                        for k_span in range(2, 19):
                            tx_s = x1 + dx * k_span
                            tz_s = z1 + dz * k_span
                            cand_vids = col_vids.get((tx_s, tz_s))
                            if cand_vids:
                                n_geo_s = geo_d + float(k_span)
                                if n_geo_s <= max_geo_len:
                                    for nvid in cand_vids:
                                        _, y2, _, f2, k2 = voxels[nvid]
                                        if (k2 & 1) == 0 or abs(y2 - y1) > 1:
                                            continue
                                        s_ord = step_pass_ord(y1, f1, k1, y2, f2, k2)
                                        if s_ord is None or s_ord > req_max_ord:
                                            continue
                                        nk2 = k2_cnt + min(4, k_span - 1)
                                        if nk2 > allow_k2_max:
                                            continue
                                        nw_ord = w_ord if w_ord >= s_ord else s_ord
                                        pen = (6.5 if s_ord == 1 else (18.0 if s_ord == 2 else 0.0)) + 0.5
                                        ng = g_cur + math.hypot(float(k_span), abs(y2 - y1)) + pen
                                        nk = (nvid, nw_ord)
                                        if ng >= best_state.get(nk, 1e18) - 1e-6:
                                            continue
                                        best_state[nk] = ng
                                        parent[nk] = cur_key
                                        nh = math.dist((tx_s, y2, tz_s), (vx, vy, vz)) * 0.92
                                        heapq.heappush(pq, (ng + nh, ng, nw_ord, nk2, n_geo_s, nvid))
                                break
                            if col_max_y.get((tx_s, tz_s), -32768) < y1 + 5:
                                break
                    elif (dx == 0 or dz == 0) and (k1 & 1) != 0:
                        # v5 Co-planar 1-2 block canopy/sign/rail-crossing occlusion bridge (e.g. 眷山湖路 Z=-1688):
                        # strictly requires verified road voxels (vkind&1) on BOTH sides and |dy| <= 1!
                        for k_span in (2, 3):
                            tx_s = x1 + dx * k_span
                            tz_s = z1 + dz * k_span
                            cand_vids = col_vids.get((tx_s, tz_s))
                            if cand_vids:
                                n_geo_s = geo_d + float(k_span)
                                if n_geo_s <= max_geo_len:
                                    for nvid in cand_vids:
                                        _, y2, _, f2, k2 = voxels[nvid]
                                        if (k2 & 1) == 0 or abs(y2 - y1) > 1:
                                            continue
                                        s_ord = step_pass_ord(y1, f1, k1, y2, f2, k2)
                                        if s_ord is None or s_ord > req_max_ord:
                                            continue
                                        nk2 = k2_cnt + (k_span - 1) * 2
                                        if nk2 > allow_k2_max:
                                            continue
                                        nw_ord = w_ord if w_ord >= s_ord else s_ord
                                        pen = (6.5 if s_ord == 1 else (18.0 if s_ord == 2 else 0.0)) + 2.5
                                        ng = g_cur + math.hypot(float(k_span), abs(y2 - y1)) + pen
                                        nk = (nvid, nw_ord)
                                        if ng >= best_state.get(nk, 1e18) - 1e-6:
                                            continue
                                        best_state[nk] = ng
                                        parent[nk] = cur_key
                                        nh = math.dist((tx_s, y2, tz_s), (vx, vy, vz)) * 0.92
                                        heapq.heappush(pq, (ng + nh, ng, nw_ord, nk2, n_geo_s, nvid))
                                break
                    continue
                n_geo = geo_d + step_d
                if n_geo > max_geo_len:
                    continue
                # Anti-corner-clipping on diagonal moves: at least one shared orthogonal cell must exist
                if dx != 0 and dz != 0:
                    orth1 = col_vids.get((x1 + dx, z1))
                    orth2 = col_vids.get((x1, z1 + dz))
                    if not orth1 and not orth2:
                        continue
                    orth_ok = False
                    for ov in (orth1 or ()):
                        if abs(voxels[ov][1] - y1) <= 1:
                            orth_ok = True
                            break
                    if not orth_ok:
                        for ov in (orth2 or ()):
                            if abs(voxels[ov][1] - y1) <= 1:
                                orth_ok = True
                                break
                    if not orth_ok:
                        continue

                for nvid in nb_vids:
                    _, y2, _, f2, k2 = voxels[nvid]
                    s_ord = step_pass_ord(y1, f1, k1, y2, f2, k2)
                    if s_ord is None or s_ord > req_max_ord:
                        continue
                    nk2 = k2_cnt + (0 if (k2 & 1) else 1)
                    if nk2 > allow_k2_max:
                        continue
                    nw_ord = w_ord if w_ord >= s_ord else s_ord
                    pen = 0.0
                    if s_ord == 1:
                        pen += 6.5
                    elif s_ord == 2:
                        pen += 18.0
                    if not (k2 & 1):
                        pen += 0.65
                    ng = g_cur + math.hypot(step_d, abs(y2 - y1)) + pen
                    nk = (nvid, nw_ord)
                    if ng >= best_state.get(nk, 1e18) - 1e-6:
                        continue
                    best_state[nk] = ng
                    parent[nk] = cur_key
                    nh = math.dist((nx, y2, nz), (vx, vy, vz)) * 0.92
                    heapq.heappush(pq, (ng + nh, ng, nw_ord, nk2, n_geo, nvid))

        if hit_goal is None:
            return None

        g_key, final_w_ord = hit_goal
        chain_vids = [g_key[0]]
        seen_keys = {g_key}
        c_k = g_key
        used_canopy = False
        while c_k in parent:
            nxt_k = parent[c_k]
            if nxt_k in seen_keys:
                break
            vx_a, _, vz_a, _, _ = voxels[c_k[0]]
            vx_b, _, vz_b, _, _ = voxels[nxt_k[0]]
            if abs(vx_a - vx_b) in (2, 3) or abs(vz_a - vz_b) in (2, 3):
                used_canopy = True
            seen_keys.add(nxt_k)
            c_k = nxt_k
            chain_vids.append(c_k[0])
        if used_canopy:
            self.canopy_bridge_hits += 1
        chain_vids.reverse()

        raw_pts: list[tuple[float, float, float]] = [(float(ux), float(uy), float(uz))]
        for vi in chain_vids:
            px, py, pz, _, _ = voxels[vi]
            pt = (float(px), float(py), float(pz))
            if math.dist(raw_pts[-1], pt) >= 0.45:
                raw_pts.append(pt)
        end_pt = (float(vx), float(vy), float(vz))
        if math.dist(raw_pts[-1], end_pt) >= 0.45:
            raw_pts.append(end_pt)
        else:
            raw_pts[-1] = end_pt
        if len(raw_pts) < 2:
            raw_pts = [(float(ux), float(uy), float(uz)), end_pt]

        simp = rdp_3d_float(raw_pts, eps_xz=1.25, eps_y=0.45)
        simp[0] = [float(ux), float(uy), float(uz)]
        simp[-1] = [float(vx), float(vy), float(vz)]
        arc = sum(
            math.dist((simp[i][0], simp[i][1], simp[i][2]), (simp[i + 1][0], simp[i + 1][1], simp[i + 1][2]))
            for i in range(len(simp) - 1)
        )
        return final_w_ord, simp, max(0.5, arc)

    def verify_scanned_polyline(
        self,
        pts: list[list[float]],
        width_m: float,
        init_pass_ord: int,
    ) -> int:
        """Verify continuous physical block support & step capability along a scanned drivable polyline.

        Returns verified `pass_ord` (`0`, `1`, or downgraded to `2` `PEDESTRIAN_ONLY` if any drivable
        span is physically broken in the 3D voxel world).
        """
        if init_pass_ord not in (0, 1) or len(pts) < 2:
            return init_pass_ord
        cur_ord = init_pass_ord
        r_sup = max(3.5, min(7.5, width_m * 0.5 + 2.2))

        for i in range(len(pts) - 1):
            x0, y0, z0 = float(pts[i][0]), float(pts[i][1]), float(pts[i][2])
            x1, y1, z1 = float(pts[i + 1][0]), float(pts[i + 1][1]), float(pts[i + 1][2])
            seg_d = math.hypot(x1 - x0, z1 - z0)
            dy = abs(y1 - y0)
            steps = max(1, int(math.ceil(seg_d / 2.5)))
            support_ok = True
            for s_i in range(steps + 1):
                t = s_i / steps
                sx = x0 + (x1 - x0) * t
                sy = y0 + (y1 - y0) * t
                sz = z0 + (z1 - z0) * t
                if not self.has_support_near(sx, sy, sz, r_xz=r_sup, r_y=2.5, use_hybrid=False):
                    if not (self.hybrid_regions and self.has_support_near(sx, sy, sz, r_xz=r_sup, r_y=2.5, use_hybrid=True)):
                        support_ok = False
                        break
            # Run exact 3D A* step test if tube support had a gap or if a short chord drops/climbs steeply
            need_astar = (not support_ok) or (dy >= 2.0 and seg_d <= 6.0) or (dy / max(seg_d, 1.0) > 0.55)
            if need_astar:
                if seg_d <= 95.0:
                    res = self.verify_corridor_voxel_path(
                        x0, y0, z0, x1, y1, z1, req_max_ord=1, allow_k2_max=22, allow_hybrid_fallback=True
                    )
                    if res is None:
                        return 2  # Downgrade broken drivable segment to PEDESTRIAN_ONLY
                    cur_ord = max(cur_ord, res[0])
                elif not support_ok:
                    return 2
        return cur_ord


def subdivide_steep_chords(pts: list[list[float]], max_vert_step: float = 4.0) -> list[list[float]]:
    """Subdivide already-verified ramp chords so every consecutive vertex pair satisfies |dy| <= 4.0
    (matching RoadEdge.hasBrokenGeometry maxSegDy=4.5 and improving 3D minimap elevation interpolation)."""
    if len(pts) < 2:
        return pts
    out: list[list[float]] = [[float(pts[0][0]), float(pts[0][1]), float(pts[0][2])]]
    for i in range(len(pts) - 1):
        x0, y0, z0 = float(pts[i][0]), float(pts[i][1]), float(pts[i][2])
        x1, y1, z1 = float(pts[i + 1][0]), float(pts[i + 1][1]), float(pts[i + 1][2])
        dy = abs(y1 - y0)
        if dy > max_vert_step:
            n_sub = max(2, int(math.ceil(dy / max_vert_step)))
            for k in range(1, n_sub):
                t = k / n_sub
                out.append([
                    round(x0 + (x1 - x0) * t, 2),
                    round(y0 + (y1 - y0) * t, 2),
                    round(z0 + (z1 - z0) * t, 2),
                ])
        out.append([x1, y1, z1])
    return out


def split_polyline_vertical(
    pts: list[list[float]],
    total_len_m: float,
    max_span_y: float = 14.0,
    chunk_y: float = 12.0,
) -> list[tuple[list[list[float]], float]]:
    """Split polylines with vertical span > 14m into <= 12m vertical sub-polylines,
    with every consecutive vertex pair guaranteed |dy| <= 4.0."""
    pts = subdivide_steep_chords(pts, max_vert_step=4.0)
    y_vals = [float(p[1]) for p in pts]
    if max(y_vals) - min(y_vals) <= max_span_y:
        return [(pts, max(0.5, total_len_m))]

    sub_polylines: list[list[list[float]]] = []
    if len(pts) == 2:
        n_chunks = max(2, int(math.ceil(abs(y_vals[1] - y_vals[0]) / chunk_y)))
        prev_pt = [float(pts[0][0]), float(pts[0][1]), float(pts[0][2])]
        for ci in range(1, n_chunks + 1):
            t = ci / n_chunks
            cur_pt = [
                pts[0][0] + (pts[1][0] - pts[0][0]) * t,
                pts[0][1] + (pts[1][1] - pts[0][1]) * t,
                pts[0][2] + (pts[1][2] - pts[0][2]) * t,
            ]
            sub_polylines.append([prev_pt, cur_pt])
            prev_pt = cur_pt
    else:
        chunk_start = 0
        cur_ymin = y_vals[0]
        cur_ymax = y_vals[0]
        for pi in range(1, len(pts) - 1):
            py = y_vals[pi]
            if max(cur_ymax, py) - min(cur_ymin, py) >= chunk_y and pi > chunk_start:
                sub_polylines.append(pts[chunk_start : pi + 1])
                chunk_start = pi
                cur_ymin = py
                cur_ymax = py
            else:
                cur_ymin = min(cur_ymin, py)
                cur_ymax = max(cur_ymax, py)
        sub_polylines.append(pts[chunk_start:])

    raw_arcs = []
    for sp in sub_polylines:
        a_sum = sum(
            math.dist((sp[k][0], sp[k][1], sp[k][2]), (sp[k + 1][0], sp[k + 1][1], sp[k + 1][2]))
            for k in range(len(sp) - 1)
        )
        raw_arcs.append(max(0.5, a_sum))
    tot_arc = max(0.5, sum(raw_arcs))
    return [(sp, max(0.5, total_len_m * (a / tot_arc))) for sp, a in zip(sub_polylines, raw_arcs)]


def purge_mtr_false_roads(
    repo_root: Path,
    nodes: list[tuple[int, float, float, float, int]],
    edges: list[tuple],
    edge_meta: list[tuple[bool, str, bool, bool, bool]],
    tr_data: dict,
) -> tuple[list[tuple[int, float, float, float, int]], list[tuple], list[tuple[bool, str, bool, bool, bool]], dict]:
    """Layer 3 (#239): Deterministic F1..F7 MTR station/platform/canopy/rail false-road purge,
    Guard N1 isolated *高架 name strip, offensive stem filter, and orphan 0-degree node compaction."""
    t0 = time.perf_counter()
    raw_pull_path = repo_root / "work/nav_recon/signs_transit/_raw_pull.json.gz"
    rails_path = repo_root / "work/nav_recon/roads/_rails_ref.json"
    if not raw_pull_path.is_file():
        return nodes, edges, edge_meta, {"skipped": "missing _raw_pull.json.gz"}

    # 1. Build street-mode (light_rail / bus) platform ID set from transit_exits.json
    street_mode_pids: set[int] = set()
    for rt in tr_data.get("routes", []):
        if rt.get("nav_mode") in ("light_rail", "bus"):
            for stp in rt.get("stops", []):
                street_mode_pids.add(int(stp["platform_id"]))

    # 2. Load stations & platforms from _raw_pull.json.gz
    with gzip.open(raw_pull_path, "rt", encoding="utf-8") as rpf:
        md = json.load(rpf).get("mtr_data") or {}

    # Stations sorted smallest-area first (dx, dz <= 300m)
    stations_info: list[tuple[int, int, int, int, int, int]] = []  # (area, sid, x1, x2, z1, z2)
    st_by_id: dict[int, tuple[int, int, int, int]] = {}
    for st in md.get("stations", []):
        p1, p2 = st.get("position1") or {}, st.get("position2") or {}
        sx1, sx2 = min(int(p1.get("x", 0)), int(p2.get("x", 0))), max(int(p1.get("x", 0)), int(p2.get("x", 0)))
        sz1, sz2 = min(int(p1.get("z", 0)), int(p2.get("z", 0))), max(int(p1.get("z", 0)), int(p2.get("z", 0)))
        dx_s, dz_s = sx2 - sx1, sz2 - sz1
        if dx_s <= 300 and dz_s <= 300:
            sid = int(st["id"])
            stations_info.append(((dx_s + 1) * (dz_s + 1), sid, sx1, sx2, sz1, sz2))
            st_by_id[sid] = (sx1, sx2, sz1, sz2)
    stations_info.sort(key=lambda t: t[0])

    # Match each platform to smallest-area enclosing station
    st_plats: dict[int, list[tuple[int, int, int, int, int, bool]]] = collections.defaultdict(list)
    st_plat_ys: dict[int, list[int]] = collections.defaultdict(list)
    for pl in md.get("platforms", []):
        pid = int(pl["id"])
        p1, p2 = pl.get("position1") or {}, pl.get("position2") or {}
        px1, px2 = min(int(p1.get("x", 0)), int(p2.get("x", 0))), max(int(p1.get("x", 0)), int(p2.get("x", 0)))
        pz1, pz2 = min(int(p1.get("z", 0)), int(p2.get("z", 0))), max(int(p1.get("z", 0)), int(p2.get("z", 0)))
        py = int(round(0.5 * (int(p1.get("y", 0)) + int(p2.get("y", 0)))))
        pmx, pmz = 0.5 * (px1 + px2), 0.5 * (pz1 + pz2)
        owner_sid = -pid
        for _, sid, sx1, sx2, sz1, sz2 in stations_info:
            if sx1 - 6 <= pmx <= sx2 + 6 and sz1 - 6 <= pmz <= sz2 + 6:
                owner_sid = sid
                break
        is_street = (pid in street_mode_pids) or (pl.get("transportMode") == "BUS")
        st_plats[owner_sid].append((px1, px2, pz1, pz2, py, is_street))
        if owner_sid in st_by_id:
            st_plat_ys[owner_sid].append(py)

    # Group platforms per station by |dy| <= 4 -> platform clusters (x1, x2, z1, z2, by1, by2, all_street)
    plat_clusters: list[tuple[int, int, int, int, int, int, bool]] = []
    for sid, plist in st_plats.items():
        plist.sort(key=lambda t: t[4])
        groups: list[list[tuple[int, int, int, int, int, bool]]] = []
        for item in plist:
            if not groups or abs(item[4] - groups[-1][-1][4]) > 4:
                groups.append([item])
            else:
                groups[-1].append(item)
        for grp in groups:
            bx1 = min(g[0] for g in grp) - 6
            bx2 = max(g[1] for g in grp) + 6
            bz1 = min(g[2] for g in grp) - 6
            bz2 = max(g[3] for g in grp) + 6
            by1 = min(g[4] for g in grp)
            by2 = max(g[4] for g in grp)
            if bx2 - bx1 > 260 or bz2 - bz1 > 260:
                for g in grp:
                    plat_clusters.append((g[0] - 6, g[1] + 6, g[2] - 6, g[3] + 6, g[4], g[4], g[5]))
            else:
                plat_clusters.append((bx1, bx2, bz1, bz2, by1, by2, all(g[5] for g in grp)))

    # Spatial grids (64m) for station bboxes & platform clusters
    st_grid: dict[tuple[int, int], list[tuple[int, int, int, int, int, int, int]]] = collections.defaultdict(list)
    for _, sid, sx1, sx2, sz1, sz2 in stations_info:
        pys = st_plat_ys.get(sid)
        min_py = min(pys) if pys else 64
        max_py = max(pys) if pys else 64
        has_p = 1 if pys else 0
        rec = (sx1, sx2, sz1, sz2, min_py, max_py, has_p)
        for gx in range(int(math.floor(sx1 / 64.0)), int(math.floor(sx2 / 64.0)) + 1):
            for gz in range(int(math.floor(sz1 / 64.0)), int(math.floor(sz2 / 64.0)) + 1):
                st_grid[(gx, gz)].append(rec)

    pc_grid: dict[tuple[int, int], list[tuple[int, int, int, int, int, int, bool]]] = collections.defaultdict(list)
    for pc in plat_clusters:
        bx1, bx2, bz1, bz2 = pc[0], pc[1], pc[2], pc[3]
        for gx in range(int(math.floor(bx1 / 64.0)), int(math.floor(bx2 / 64.0)) + 1):
            for gz in range(int(math.floor(bz1 / 64.0)), int(math.floor(bz2 / 64.0)) + 1):
                pc_grid[(gx, gz)].append(pc)

    # 3. Sample MTR rails into 16m XZ spatial buckets (non-inv non-air + airplane)
    rail_grid: dict[tuple[int, int], list[tuple[float, float, float]]] = collections.defaultdict(list)
    air_grid: dict[tuple[int, int], list[tuple[float, float, float]]] = collections.defaultdict(list)
    if rails_path.is_file():
        hsr_dir = str(repo_root / "frankrailai/work/hsr")
        if hsr_dir not in sys.path:
            sys.path.insert(0, hsr_dir)
        try:
            from railmath import DEG as RM_DEG, RailMath as RM_Class  # type: ignore
        except Exception:
            RM_DEG, RM_Class = set(), None
        with rails_path.open("r", encoding="utf-8") as rf:
            rails_list = json.load(rf)
        for r in rails_list:
            x1, y1, z1, a1, x2, y2, z2, a2, shape, vr, mode, is_inv = r[:12]
            if mode != "AIRPLANE" and is_inv:
                continue
            pts_r: list[tuple[float, float, float]] = []
            if RM_Class is not None and a1 in RM_DEG and a2 in RM_DEG and (x1 != x2 or z1 != z2):
                try:
                    rm = RM_Class((x1, y1, z1), a1, (x2, y2, z2), a2, shape=shape, vr=float(vr or 0.0))
                    if rm.valid and rm.length() < 8000:
                        pts_r = rm.samples(step=(10.0 if mode == "AIRPLANE" else 3.0))
                except Exception:
                    pts_r = []
            if not pts_r:
                dist_r = max(1.0, math.hypot(x2 - x1, z2 - z1))
                step_r = 10.0 if mode == "AIRPLANE" else 3.0
                n_sr = max(1, int(math.ceil(dist_r / step_r)))
                pts_r = [
                    (x1 + (x2 - x1) * i / n_sr, y1 + (y2 - y1) * i / n_sr, z1 + (z2 - z1) * i / n_sr)
                    for i in range(n_sr + 1)
                ]
            if mode == "AIRPLANE":
                if min(y1, y2) <= 165 and abs(y2 - y1) <= 12:
                    for px, py, pz in pts_r:
                        air_grid[(int(math.floor(px / 16.0)), int(math.floor(pz / 16.0)))].append((px, py, pz))
            else:
                for px, py, pz in pts_r:
                    rail_grid[(int(math.floor(px / 16.0)), int(math.floor(pz / 16.0)))].append((px, py, pz))

    # 4. Compute post-stitching non-water connected components & node degrees
    uf_nw = UnionFind(len(nodes))
    deg_nw = [0] * len(nodes)
    for e in edges:
        if e[5] == 3:
            continue
        uf_nw.union(e[1], e[2])
        deg_nw[e[1]] += 1
        deg_nw[e[2]] += 1

    comp_edges_cnt: dict[int, int] = collections.defaultdict(int)
    comp_len_sum: dict[int, float] = collections.defaultdict(float)
    for e in edges:
        if e[5] == 3:
            continue
        rt_c = uf_nw.find(e[1])
        comp_edges_cnt[rt_c] += 1
        comp_len_sum[rt_c] += float(e[3])

    # 5. Evaluate F1..F7 + Protected predicate + Guard N1 on every edge
    purge_counts: dict[str, int] = collections.Counter()
    viaduct_name_stripped = 0
    offensive_stripped = 0
    kept_edges: list[tuple] = []
    kept_edge_meta: list[tuple[bool, str, bool, bool, bool]] = []

    VIADUCT_SUFFIXES = ("高架", "跨线桥", "立交桥", "联络桥")

    for ei, e in enumerate(edges):
        eid, u, v, length_m, width_m, pass_ord, layer_ord, proposed, arch, name_zh, name_en, flat_xyz = e
        em_tuple = edge_meta[ei] if ei < len(edge_meta) else (False, "", False, False, False)
        is_existing, name_origin, has_mark, has_auto, has_tram = em_tuple
        if pass_ord == 3:
            kept_edges.append(e)
            kept_edge_meta.append(em_tuple)
            continue

        rt_c = uf_nw.find(u)
        c_edges = comp_edges_cnt[rt_c]
        c_len = comp_len_sum[rt_c]
        is_connected = (c_edges > 15 and c_len > 600.0)
        is_isolated = not is_connected
        is_dead_end = (deg_nw[u] <= 1 or deg_nw[v] <= 1)
        is_elev = (layer_ord == 2)
        is_surface = (layer_ord == 1)
        is_tunnel = (layer_ord == 0)

        # Sample points along edge polyline every ~4m
        npts = len(flat_xyz) // 3
        samples: list[tuple[float, float, float]] = []
        if npts >= 1:
            samples.append((flat_xyz[0], flat_xyz[1], flat_xyz[2]))
            for pi in range(npts - 1):
                x0, y0, z0 = flat_xyz[pi * 3], flat_xyz[pi * 3 + 1], flat_xyz[pi * 3 + 2]
                x1, y1, z1 = flat_xyz[(pi + 1) * 3], flat_xyz[(pi + 1) * 3 + 1], flat_xyz[(pi + 1) * 3 + 2]
                sd = math.hypot(x1 - x0, z1 - z0)
                nst = max(1, int(math.ceil(sd / 4.0)))
                for si in range(1, nst + 1):
                    t = si / nst
                    samples.append((x0 + (x1 - x0) * t, y0 + (y1 - y0) * t, z0 + (z1 - z0) * t))
        if not samples:
            kept_edges.append(e)
            continue

        y_max_e = max(p[1] for p in samples)
        n_s = float(len(samples))
        c_pd = c_pc = c_hh = c_st = c_un = c_ov = c_rd = c_rc = c_air = 0

        for px, py, pz in samples:
            gx64, gz64 = int(math.floor(px / 64.0)), int(math.floor(pz / 64.0))
            in_st = in_un = in_ov = in_hh = False
            for sx1, sx2, sz1, sz2, min_py, max_py, has_p in st_grid.get((gx64, gz64), ()):
                if sx1 <= px <= sx2 and sz1 <= pz <= sz2:
                    in_st = True
                    if has_p:
                        if py <= min_py - 4.0:
                            in_un = True
                        if is_surface and py >= max_py + 5.0:
                            in_ov = True
                        if is_elev and (sx2 - sx1 <= 160 and sz2 - sz1 <= 160) and max_py <= 56 and py >= 62.0:
                            in_hh = True
            if in_st:
                c_st += 1
            if in_un:
                c_un += 1
            if in_ov:
                c_ov += 1
            if in_hh:
                c_hh += 1

            in_pd = in_pc = False
            for bx1, bx2, bz1, bz2, by1, by2, all_street in pc_grid.get((gx64, gz64), ()):
                if bx1 <= px <= bx2 and bz1 <= pz <= bz2:
                    if (by1 - 2.0) <= py <= (by2 + 3.5):
                        if not (all_street and is_surface):
                            in_pd = True
                    if (by2 + 3.5) < py <= (by2 + 18.0) and (by2 >= 62 or (is_elev and py >= 60.0)):
                        in_pc = True
            if in_pd:
                c_pd += 1
            if in_pc:
                c_pc += 1

            gx16, gz16 = int(math.floor(px / 16.0)), int(math.floor(pz / 16.0))
            in_rd = in_rc = in_air = False
            for dgx in (-1, 0, 1):
                for dgz in (-1, 0, 1):
                    for rx_p, ry_p, rz_p in rail_grid.get((gx16 + dgx, gz16 + dgz), ()):
                        if (px - rx_p) ** 2 + (pz - rz_p) ** 2 <= 6.5 * 6.5:
                            dy_r = py - ry_p
                            if (-2.5 <= dy_r <= 4.0) or (py <= 45.0 and 4.0 < dy_r <= 6.5):
                                in_rd = True
                            if ry_p >= 62.0 and 4.0 < dy_r <= 16.0:
                                in_rc = True
                            if in_rd and in_rc:
                                break
                    if air_grid:
                        for ax_p, ay_p, az_p in air_grid.get((gx16 + dgx, gz16 + dgz), ()):
                            if (px - ax_p) ** 2 + (pz - az_p) ** 2 <= 16.0 * 16.0 and abs(py - ay_p) <= 4.0:
                                in_air = True
                                break
            if in_rd:
                c_rd += 1
            if in_rc:
                c_rc += 1
            if in_air:
                c_air += 1

        f_pd, f_pc, f_hh = c_pd / n_s, c_pc / n_s, c_hh / n_s
        f_st, f_un, f_ov = c_st / n_s, c_un / n_s, c_ov / n_s
        f_rd, f_rc, f_air = c_rd / n_s, c_rc / n_s, c_air / n_s

        # Offensive stem immediate purge on isolated stubs / strip on any edge (#239)
        is_offensive = ("nigga" in (name_zh + " " + name_en).lower()) or ("尼格" in name_zh)
        if is_offensive and is_isolated:
            purge_counts["OFFENSIVE_STUB"] += 1
            continue

        # Protected predicate (#239 exact spec)
        protected = (
            (is_existing and (is_connected or is_surface or (name_origin != "TUNNEL_INHERITED" and f_pd < 0.70 and not (is_tunnel and f_rd >= 0.85))))
            or has_mark
            or has_auto
            or (name_origin == "MANUAL_OVERRIDE")
        )

        hit_rule = None
        if not protected:
            if f_pd >= 0.50 and (is_isolated or is_dead_end or is_elev):
                hit_rule = "F1_PLAT_DECK"
            elif (f_pc >= 0.50 or f_hh >= 0.45) and f_ov < 0.50 and (is_isolated or (is_elev and is_dead_end)):
                hit_rule = "F2_STATION_CANOPY_ROOF"
            elif f_rd >= 0.55 and (not has_tram) and (
                (is_isolated and ((not is_surface) or f_st >= 0.30 or proposed or (not is_existing)))
                or (is_elev and (is_dead_end or (f_rd >= 0.90 and f_st >= 0.25)))
            ):
                hit_rule = "F3_RAIL_VIADUCT_OR_TUNNEL"
            elif f_rc >= 0.55 and (is_isolated or (is_elev and is_dead_end)):
                hit_rule = "F4_RAIL_CANOPY"
            elif f_air >= 0.50 and is_isolated:
                hit_rule = "F5_AIRPORT_RUNWAY"
            elif f_st >= 0.50 and c_edges <= 6 and c_len <= 250.0 and f_un < 0.50 and f_ov < 0.50:
                hit_rule = "F6_STATION_MICRO_STUB"
            elif is_elev and is_isolated and y_max_e <= 45.0:
                hit_rule = "F7_ISOLATED_UG_FAKE_VIADUCT"

        if hit_rule is not None:
            purge_counts[hit_rule] += 1
            continue

        # Surviving edge: Guard N1 strip of PROPOSED *高架/*跨线桥/*立交桥/*联络桥 on isolated or y<=45 edges
        new_zh, new_en, new_prop = name_zh, name_en, proposed
        if is_offensive:
            new_zh, new_en, new_prop = "", "", False
            offensive_stripped += 1
        elif new_prop and any(new_zh.endswith(sf) for sf in VIADUCT_SUFFIXES) and (is_isolated or y_max_e <= 45.0):
            new_zh, new_en, new_prop = "", "", False
            viaduct_name_stripped += 1

        kept_edges.append((
            eid, u, v, length_m, width_m, pass_ord, layer_ord, new_prop,
            arch, new_zh, new_en, flat_xyz
        ))
        kept_edge_meta.append(em_tuple)

    # 6. Drop orphan 0-degree nodes & compact dense IDs 0..N'-1
    used_nodes: set[int] = set()
    for e in kept_edges:
        used_nodes.add(e[1])
        used_nodes.add(e[2])

    old_to_new: dict[int, int] = {}
    new_nodes: list[tuple[int, float, float, float, int]] = []
    for nid, nx, ny, nz, nlyr in nodes:
        if nid in used_nodes:
            new_id = len(new_nodes)
            old_to_new[nid] = new_id
            new_nodes.append((new_id, nx, ny, nz, nlyr))

    new_edges: list[tuple] = []
    for idx_e, e in enumerate(kept_edges):
        new_edges.append((
            idx_e, old_to_new[e[1]], old_to_new[e[2]],
            e[3], e[4], e[5], e[6], e[7], e[8], e[9], e[10], e[11]
        ))

    tot_purged = sum(purge_counts.values())
    orphan_dropped = len(nodes) - len(new_nodes)
    stats_purge = {
        "total_purged_edges": tot_purged,
        "by_rule": dict(purge_counts),
        "guard_n1_viaduct_names_stripped": viaduct_name_stripped,
        "offensive_names_stripped": offensive_stripped,
        "orphan_nodes_dropped": orphan_dropped,
        "elapsed_sec": round(time.perf_counter() - t0, 2),
    }
    print(
        f"[f1-f7-purge] Purged {tot_purged:,d} false MTR/station/rail edges ({dict(purge_counts)}), "
        f"stripped {viaduct_name_stripped} isolated *高架 names, dropped {orphan_dropped:,d} orphan nodes "
        f"in {stats_purge['elapsed_sec']:.2f}s",
        flush=True,
    )
    return new_nodes, new_edges, kept_edge_meta, stats_purge


def prune_micro_stubs(
    nodes: list[tuple[int, float, float, float, int]],
    edges: list[tuple],
    edge_meta: list[tuple[bool, str, bool, bool, bool]],
    tr_data: dict,
    max_comp_nodes: int = 3,
    max_comp_len_m: float = 25.0,
    exit_guard_radius_m: float = 80.0,
) -> tuple[list[tuple[int, float, float, float, int]], list[tuple], dict]:
    """GraphHopper PrepareRoutingSubnetworks micro-stub pruning (v6 Section 1D).

    Prunes ONLY unroutable tiny disconnected noise stubs matching ALL of:
      - non-water walk component has <= `max_comp_nodes` nodes (default 3)
      - total component road length < `max_comp_len_m` (default 25m)
      - NO edge in component is EXISTING / DIRECT_SIGN / MANUAL_OVERRIDE / has_mark / has_auto
      - NO StationExit lies within `exit_guard_radius_m` (default 80m) XZ of any node in component
    """
    t0 = time.perf_counter()
    n_nodes = len(nodes)
    uf_nw = UnionFind(n_nodes)
    deg_nw = [0] * n_nodes
    for e in edges:
        if e[5] == 3:
            continue
        uf_nw.union(e[1], e[2])
        deg_nw[e[1]] += 1
        deg_nw[e[2]] += 1

    comp_nodes: dict[int, list[int]] = collections.defaultdict(list)
    for nid in range(n_nodes):
        if deg_nw[nid] > 0:
            comp_nodes[uf_nw.find(nid)].append(nid)

    comp_len: dict[int, float] = collections.defaultdict(float)
    comp_protected: set[int] = set()
    for ei, e in enumerate(edges):
        if e[5] == 3:
            continue
        rc = uf_nw.find(e[1])
        comp_len[rc] += float(e[3])
        is_existing, name_origin, has_mark, has_auto, _ = (
            edge_meta[ei] if ei < len(edge_meta) else (False, "", False, False, False)
        )
        if is_existing or has_mark or has_auto or name_origin in ("DIRECT_SIGN", "MANUAL_OVERRIDE"):
            comp_protected.add(rc)

    # Spatial grid (80m) over all StationExits to preserve every station-adjacent path
    exit_grid: dict[tuple[int, int], list[tuple[float, float]]] = collections.defaultdict(list)
    for st in tr_data.get("stations", []):
        for ex in st.get("exits", []):
            ex_x, ex_z = float(ex["x"]), float(ex["z"])
            exit_grid[(int(math.floor(ex_x / 80.0)), int(math.floor(ex_z / 80.0)))].append((ex_x, ex_z))

    r_guard_sq = exit_guard_radius_m * exit_guard_radius_m
    pruned_comps: set[int] = set()
    for rc, nlist in comp_nodes.items():
        if len(nlist) > max_comp_nodes:
            continue
        if comp_len[rc] >= max_comp_len_m:
            continue
        if rc in comp_protected:
            continue
        near_exit = False
        for nid in nlist:
            _, nx, _, nz, _ = nodes[nid]
            gx, gz = int(math.floor(nx / 80.0)), int(math.floor(nz / 80.0))
            for dgx in (-1, 0, 1):
                for dgz in (-1, 0, 1):
                    for ex_x, ex_z in exit_grid.get((gx + dgx, gz + dgz), ()):
                        if (nx - ex_x) ** 2 + (nz - ex_z) ** 2 <= r_guard_sq:
                            near_exit = True
                            break
                    if near_exit:
                        break
                if near_exit:
                    break
            if near_exit:
                break
        if not near_exit:
            pruned_comps.add(rc)

    if not pruned_comps:
        return nodes, edges, {
            "pruned_components": 0,
            "pruned_edges": 0,
            "pruned_nodes": 0,
            "elapsed_sec": round(time.perf_counter() - t0, 2),
        }

    kept_edges: list[tuple] = []
    pruned_edges = 0
    for e in edges:
        if e[5] != 3 and uf_nw.find(e[1]) in pruned_comps:
            pruned_edges += 1
            continue
        kept_edges.append(e)

    used_nodes: set[int] = set()
    for e in kept_edges:
        used_nodes.add(e[1])
        used_nodes.add(e[2])

    old_to_new: dict[int, int] = {}
    new_nodes: list[tuple[int, float, float, float, int]] = []
    for nid, nx, ny, nz, nlyr in nodes:
        if nid in used_nodes:
            new_id = len(new_nodes)
            old_to_new[nid] = new_id
            new_nodes.append((new_id, nx, ny, nz, nlyr))

    new_edges: list[tuple] = [
        (idx_e, old_to_new[e[1]], old_to_new[e[2]], *e[3:])
        for idx_e, e in enumerate(kept_edges)
    ]
    pruned_nodes = len(nodes) - len(new_nodes)
    stats = {
        "pruned_components": len(pruned_comps),
        "pruned_edges": pruned_edges,
        "pruned_nodes": pruned_nodes,
        "elapsed_sec": round(time.perf_counter() - t0, 2),
    }
    print(
        f"[micro-stub-prune] Pruned {len(pruned_comps):,d} tiny unroutable noise stubs "
        f"({pruned_edges:,d} edges, {pruned_nodes:,d} nodes; kept all EXISTING/signed/exit-near roads) "
        f"in {stats['elapsed_sec']:.2f}s",
        flush=True,
    )
    return new_nodes, new_edges, stats


def corridor_centroid(rd: dict) -> tuple[float, float, float]:
    """Compute a stable 3D anchor centroid for a named road corridor."""
    pts = rd.get("polyline") or []
    if pts:
        mid = pts[len(pts) // 2]
        return (float(mid[0]), float(mid[1]), float(mid[2]))
    bb = rd.get("bbox")
    if bb and len(bb) >= 6:
        return (
            0.5 * (float(bb[0]) + float(bb[3])),
            0.5 * (float(bb[1]) + float(bb[4])),
            0.5 * (float(bb[2]) + float(bb[5])),
        )
    return (0.0, float(rd.get("y_mean") or 64.0), 0.0)


def load_road_name_overrides(
    named_roads: list[dict],
    overrides_path: Optional[Path],
) -> tuple[dict[str, dict], set[str], dict]:
    """Load optional manual road-name & hidden-corridor overrides cleanly.

    100% no-op when `overrides_path` is None, does not exist, or contains no entries.
    Matches primarily by `road_id`, falling back to nearest unmatched anchor centroid
    (<= 12m XZ, <= 4m Y) so overrides survive future corridor re-scans.
    """
    empty_stats = {
        "loaded": False,
        "renamed": 0,
        "hidden_corridors": 0,
        "hidden_segments": 0,
        "centroid_matched": 0,
    }
    if overrides_path is None or not overrides_path.is_file():
        return {}, set(), empty_stats

    raw_text = overrides_path.read_text(encoding="utf-8").strip()
    if not raw_text:
        return {}, set(), empty_stats

    payload = json.loads(raw_text)
    if not isinstance(payload, dict):
        return {}, set(), empty_stats

    if "overrides" in payload and isinstance(payload["overrides"], dict):
        entries = payload["overrides"]
    else:
        entries = {k: v for k, v in payload.items() if isinstance(v, dict)}

    if not entries:
        return {}, set(), empty_stats

    road_by_id: dict[str, dict] = {}
    for rd in named_roads:
        rid = str(rd.get("road_id") or "")
        if rid:
            road_by_id[rid] = rd

    resolved: dict[str, dict] = {}
    unmatched: list[tuple[str, dict]] = []
    for key, ov in entries.items():
        if not isinstance(ov, dict):
            continue
        if key in road_by_id:
            resolved[key] = ov
        else:
            unmatched.append((key, ov))

    centroid_matched = 0
    if unmatched:
        # Spatial grid (16m) over remaining unmatched corridors for fast centroid fallback
        grid: dict[tuple[int, int], list[tuple[str, float, float, float]]] = collections.defaultdict(list)
        for rid, rd in road_by_id.items():
            if rid in resolved:
                continue
            cx, cy, cz = corridor_centroid(rd)
            grid[(int(math.floor(cx / 16.0)), int(math.floor(cz / 16.0)))].append((rid, cx, cy, cz))

        for _, ov in unmatched:
            cent = ov.get("centroid")
            if not (isinstance(cent, (list, tuple)) and len(cent) >= 3):
                continue
            ox, oy, oz = float(cent[0]), float(cent[1]), float(cent[2])
            gx, gz = int(math.floor(ox / 16.0)), int(math.floor(oz / 16.0))
            best: Optional[tuple[float, str]] = None
            for dgx in (-1, 0, 1):
                for dgz in (-1, 0, 1):
                    for rid, rx, ry, rz in grid.get((gx + dgx, gz + dgz), ()):
                        if rid in resolved:
                            continue
                        if abs(ry - oy) > 4.0:
                            continue
                        d2 = (rx - ox) ** 2 + (rz - oz) ** 2
                        if d2 <= 12.0 * 12.0 and (best is None or d2 < best[0]):
                            best = (d2, rid)
            if best is not None:
                resolved[best[1]] = ov
                centroid_matched += 1

    hidden_segment_ids: set[str] = set()
    hidden_corridors = 0
    renamed = 0
    for rid, ov in resolved.items():
        rd = road_by_id[rid]
        if bool(ov.get("hidden")):
            hidden_corridors += 1
            for sid in rd.get("segment_ids", []):
                hidden_segment_ids.add(str(sid))
        else:
            renamed += 1

    stats = {
        "loaded": True,
        "renamed": renamed,
        "hidden_corridors": hidden_corridors,
        "hidden_segments": len(hidden_segment_ids),
        "centroid_matched": centroid_matched,
    }
    print(
        f"[overrides] Loaded {len(resolved)} corridor overrides from {overrides_path.name} "
        f"(renamed={renamed}, hidden_corridors={hidden_corridors}, hidden_segments={len(hidden_segment_ids)}, "
        f"centroid_matched={centroid_matched})",
        flush=True,
    )
    return resolved, hidden_segment_ids, stats


def compile_graph(
    repo_root: Path,
    out_path: Path,
    overrides_path: Optional[Path] = None,
) -> dict:
    t0 = time.perf_counter()

    raw_path = repo_root / "work/nav_recon/roads/roads_raw.json"
    vox_npz_path = repo_root / "work/nav_recon/roads/_verified_road_voxels.npz"
    hybrid_bin_path = repo_root / "work/nav_recon/roads/_world2_hybrid_voxels.bin"
    hybrid_meta_path = repo_root / "work/nav_recon/roads/_world2_hybrid_meta.json"
    tge0_json_path = repo_root / "work/nav_recon/roads/_tge0_rail_hops.json"
    named_path = repo_root / "work/nav_recon/roadmap/road_network_named.json"
    transit_path = repo_root / "work/nav_recon/signs_transit/transit_exits.json"
    if overrides_path is None:
        overrides_path = repo_root / "work/nav_recon/roadmap/road_name_overrides.json"

    with raw_path.open("r", encoding="utf-8") as f:
        raw = json.load(f)
    with named_path.open("r", encoding="utf-8") as f:
        named = json.load(f)
    with transit_path.open("r", encoding="utf-8") as f:
        tr = json.load(f)

    verifier = VoxelCorridorVerifier(vox_npz_path, hybrid_bin_path, hybrid_meta_path)

    # 0. Optional manual road-name & hidden-corridor overrides (100% no-op when absent/empty)
    resolved_overrides, hidden_segment_ids, override_stats = load_road_name_overrides(
        named.get("roads", []), overrides_path
    )

    # 1. Build segment -> named road metadata lookup (incl. is_existing & name_origin for F1..F7 Layer 3)
    seg_name_meta: dict[str, tuple[str, str, bool, bool, str]] = {}
    for rd in named.get("roads", []):
        rid = str(rd.get("road_id") or "")
        ov = resolved_overrides.get(rid)
        if ov is not None and bool(ov.get("hidden")):
            continue
        status = rd.get("name_status", "")
        origin = str(rd.get("name_origin") or "")
        name_zh = (rd.get("name_zh") or "").strip()
        name_en = (rd.get("name_en") or "").strip()
        proposed = (status == "PROPOSED")
        is_existing = (status == "EXISTING")
        if ov is not None:
            if "name_zh" in ov and ov["name_zh"] is not None:
                name_zh = str(ov["name_zh"]).strip()
            if "name_en" in ov and ov["name_en"] is not None:
                name_en = str(ov["name_en"]).strip()
            proposed = False
            is_existing = bool(name_zh or name_en)
            origin = "MANUAL_OVERRIDE"
        for sid in rd.get("segment_ids", []):
            seg_name_meta[sid] = (name_zh, name_en, proposed, is_existing, origin)

    # 2. Index junctions -> dense integer node IDs 0..N-1
    junctions = raw["junctions"]
    jid_to_idx: dict[str, int] = {}
    nodes: list[tuple[int, float, float, float, int]] = []
    for idx, j in enumerate(junctions):
        jid_to_idx[j["id"]] = idx
        layer_ord = LAYER_ORD.get(j.get("layer", "surface"), 1)
        nodes.append((idx, float(j["x"]), float(j["y"]), float(j["z"]), layer_ord))

    # 3. Build & physically block-verify all scanned base road edges
    raw_segments = raw["segments"]
    edges: list[tuple] = []
    edge_meta: list[tuple[bool, str, bool, bool, bool]] = []
    deg_all = [0] * len(nodes)
    deg_drv = [0] * len(nodes)
    end_seg_all: dict[int, tuple[dict, bool, str, str, int, int]] = {}
    end_seg_drv: dict[int, tuple[dict, bool, str, str, int, int]] = {}

    uf_all = UnionFind(len(nodes))
    uf_drv = UnionFind(len(nodes))

    base_drv_downgraded_offroad = 0
    base_drv_downgraded_ped = 0

    for seg in raw_segments:
        if hidden_segment_ids and str(seg.get("id") or "") in hidden_segment_ids:
            continue
        u = jid_to_idx[seg["start_junction"]]
        v = jid_to_idx[seg["end_junction"]]
        pts = seg.get("polyline") or []
        if len(pts) < 2:
            nu, nv = nodes[u], nodes[v]
            pts = [[nu[1], nu[2], nu[3]], [nv[1], nv[2], nv[3]]]

        nu = nodes[u]
        d_first = (pts[0][0] - nu[1]) ** 2 + (pts[0][2] - nu[3]) ** 2
        d_last = (pts[-1][0] - nu[1]) ** 2 + (pts[-1][2] - nu[3]) ** 2
        if d_last < d_first:
            pts = list(reversed(pts))
            seg["polyline"] = pts

        length_m = float(seg.get("length_m") or 0.0)
        if length_m <= 0.0:
            length_m = max(1.0, math.dist((pts[0][0], pts[0][1], pts[0][2]), (pts[-1][0], pts[-1][1], pts[-1][2])))
        width_m = float(seg.get("width_mean_m") or 4.0)
        # Subdivide steep chords BEFORE running verify_scanned_polyline so post-subdivided vertices are 100% verified!
        pts = subdivide_steep_chords(pts, max_vert_step=4.0)
        init_pass_ord = segment_passability_ord(seg)
        pass_ord = verifier.verify_scanned_polyline(pts, width_m, init_pass_ord)
        if init_pass_ord == 0 and pass_ord == 1:
            base_drv_downgraded_offroad += 1
        elif init_pass_ord in (0, 1) and pass_ord == 2:
            base_drv_downgraded_ped += 1

        layer_ord = segment_layer_ord(seg)
        arch = segment_archetype_str(seg)
        name_zh, name_en, proposed, is_existing, name_origin = seg_name_meta.get(
            seg["id"], ("", "", False, False, "")
        )
        has_mark = bool(seg.get("has_lane_markings"))
        has_auto = bool(seg.get("has_automobility_slope"))
        has_tram = bool(seg.get("has_tram_rail"))

        sub_chunks = split_polyline_vertical(pts, length_m)
        cur_u = u
        for s_idx, (sp, slen) in enumerate(sub_chunks):
            if s_idx < len(sub_chunks) - 1:
                mid_p = sp[-1]
                cur_v = len(nodes)
                nodes.append((cur_v, float(mid_p[0]), float(mid_p[1]), float(mid_p[2]), layer_ord))
                deg_all.append(0)
                deg_drv.append(0)
                uf_all.parent.append(cur_v)
                uf_drv.parent.append(cur_v)
            else:
                cur_v = v

            flat_xyz = []
            for p in sp:
                flat_xyz.extend((float(p[0]), float(p[1]), float(p[2])))
            edges.append((
                len(edges), cur_u, cur_v, float(slen), width_m, pass_ord, layer_ord, proposed,
                arch, name_zh, name_en, flat_xyz
            ))
            edge_meta.append((is_existing, name_origin, has_mark, has_auto, has_tram))
            deg_all[cur_u] += 1
            deg_all[cur_v] += 1
            end_seg_all[cur_u] = (seg, True, name_zh, name_en, pass_ord, layer_ord)
            end_seg_all[cur_v] = (seg, False, name_zh, name_en, pass_ord, layer_ord)
            if pass_ord != 3:
                uf_all.union(cur_u, cur_v)
            if pass_ord in (0, 1) and arch != "stairway":
                deg_drv[cur_u] += 1
                deg_drv[cur_v] += 1
                end_seg_drv[cur_u] = (seg, True, name_zh, name_en, pass_ord, layer_ord)
                end_seg_drv[cur_v] = (seg, False, name_zh, name_en, pass_ord, layer_ord)
                uf_drv.union(cur_u, cur_v)
            cur_u = cur_v

    print(f"[stage 3] Verified {len(edges):,d} base edges (downgraded off={base_drv_downgraded_offroad}, ped={base_drv_downgraded_ped}) in {time.perf_counter()-t0:.1f}s", flush=True)
    # 3b. Tier 0: Physically Block-Verified Mid-Polyline T-Junction Split (<= 6.5m, |dy| <= 2.5)
    t0_grid: dict[tuple[int, int], list[tuple[int, int, float, float, float]]] = collections.defaultdict(list)
    for ei, e in enumerate(edges):
        if e[5] not in (0, 1) or e[8] == "stairway":
            continue
        fxyz = e[11]
        npts = len(fxyz) // 3
        for pi in range(npts - 1):
            x0, y0, z0 = fxyz[pi * 3], fxyz[pi * 3 + 1], fxyz[pi * 3 + 2]
            x1, y1, z1 = fxyz[(pi + 1) * 3], fxyz[(pi + 1) * 3 + 1], fxyz[(pi + 1) * 3 + 2]
            seg_d = math.hypot(x1 - x0, z1 - z0)
            steps = max(1, int(math.ceil(seg_d / 4.0)))
            for s_i in range(steps + 1):
                t = s_i / steps
                px, py, pz = x0 + (x1 - x0) * t, y0 + (y1 - y0) * t, z0 + (z1 - z0) * t
                t0_grid[(int(math.floor(px / 12.0)), int(math.floor(pz / 12.0)))].append((ei, pi, px, py, pz))

    pending_splits: dict[int, list[tuple[float, int, int, float, float, float, int, list[list[float]], float]]] = collections.defaultdict(list)
    tier0_rejected_vox = 0

    for u in range(len(nodes)):
        if deg_drv[u] != 1 or u not in end_seg_drv:
            continue
        _, ux, uy, uz, _ = nodes[u]
        upass_u = end_seg_drv[u][4]
        gx, gz = int(math.floor(ux / 12.0)), int(math.floor(uz / 12.0))
        best = None
        for dx in (-1, 0, 1):
            for dz in (-1, 0, 1):
                for (ei, pi, px, py, pz) in t0_grid.get((gx + dx, gz + dz), ()):
                    e = edges[ei]
                    if e[1] == u or e[2] == u:
                        continue
                    if abs(py - uy) > 2.5:
                        continue
                    d2 = (px - ux) ** 2 + (pz - uz) ** 2
                    if d2 <= 6.5 * 6.5 and (best is None or d2 < best[0]):
                        best = (d2, ei, pi, px, py, pz)
        if best is None:
            continue
        _, ei, pi, px, py, pz = best
        e = edges[ei]
        nu_e, nv_e = nodes[e[1]], nodes[e[2]]
        if math.hypot(px - nu_e[1], pz - nu_e[3]) <= 4.0 or math.hypot(px - nv_e[1], pz - nv_e[3]) <= 4.0:
            continue
        # P0.1 physical block test before allowing T-junction split!
        vres = verifier.verify_corridor_voxel_path(ux, uy, uz, px, py, pz, req_max_ord=1, allow_k2_max=10)
        if vres is None:
            tier0_rejected_vox += 1
            continue
        int_ord, vpoly, varc = vres
        vpoly = subdivide_steep_chords(vpoly, max_vert_step=4.0)
        if verifier.verify_scanned_polyline(vpoly, e[4], max(upass_u, e[5], int_ord)) == 2:
            tier0_rejected_vox += 1
            continue
        c_pass_t0 = max(upass_u, e[5], int_ord)
        fxyz = e[11]
        along = 0.0
        for k_i in range(pi):
            along += math.hypot(fxyz[(k_i + 1) * 3] - fxyz[k_i * 3], fxyz[(k_i + 1) * 3 + 2] - fxyz[k_i * 3 + 2])
        along += math.hypot(px - fxyz[pi * 3], pz - fxyz[pi * 3 + 2])
        pending_splits[ei].append((along, pi, u, px, py, pz, c_pass_t0, vpoly, varc))

    tier0_splits = 0
    if pending_splits:
        new_edges_list: list[tuple] = []
        new_edge_meta: list[tuple[bool, str, bool, bool, bool]] = []
        for ei, e in enumerate(edges):
            em = edge_meta[ei]
            if ei not in pending_splits:
                new_edges_list.append(e)
                new_edge_meta.append(em)
                continue
            sp_list = sorted(pending_splits[ei], key=lambda t: (t[1], t[0]))
            filtered_sp = []
            for sp in sp_list:
                if filtered_sp and abs(sp[0] - filtered_sp[-1][0]) < 3.0:
                    continue
                filtered_sp.append(sp)
            fxyz = e[11]
            npts = len(fxyz) // 3
            cum = [0.0]
            for k_i in range(npts - 1):
                cum.append(cum[-1] + math.hypot(fxyz[(k_i + 1) * 3] - fxyz[k_i * 3], fxyz[(k_i + 1) * 3 + 2] - fxyz[k_i * 3 + 2]))

            # Build exact vertex-indexed split polylines so curved tunnels never lose interior bend vertices!
            cur_u = e[1]
            cur_along = 0.0
            cur_pi = 0
            cur_pt = [fxyz[0], fxyz[1], fxyz[2]]
            split_ok = True
            staged_pieces: list[tuple] = []
            staged_nodes: list[tuple[int, float, float, float, int]] = []
            next_nid_tmp = len(nodes)

            for along, sp_pi, dead_u, px, py, pz, c_pass_t0, vpoly, varc in filtered_sp:
                sub_pts = [cur_pt]
                for k_i in range(cur_pi + 1, sp_pi + 1):
                    kp = [fxyz[k_i * 3], fxyz[k_i * 3 + 1], fxyz[k_i * 3 + 2]]
                    if math.dist(sub_pts[-1], kp) >= 0.35 and math.dist(kp, (px, py, pz)) >= 0.35:
                        sub_pts.append(kp)
                sub_pts.append([float(px), float(py), float(pz)])
                sub_pts = subdivide_steep_chords(sub_pts, max_vert_step=4.0)
                if verifier.verify_scanned_polyline(sub_pts, e[4], e[5]) != e[5]:
                    split_ok = False
                    break
                w_id = next_nid_tmp
                next_nid_tmp += 1
                staged_nodes.append((w_id, float(px), float(py), float(pz), e[6]))
                sub_len = max(1.0, along - cur_along)
                staged_pieces.append(("parent_sub", cur_u, w_id, sub_len, sub_pts))
                staged_pieces.append(("conn", dead_u, w_id, varc, vpoly, c_pass_t0))
                cur_u = w_id
                cur_along = along
                cur_pi = sp_pi
                cur_pt = [float(px), float(py), float(pz)]

            if split_ok:
                rem_pts = [cur_pt]
                for k_i in range(cur_pi + 1, npts - 1):
                    kp = [fxyz[k_i * 3], fxyz[k_i * 3 + 1], fxyz[k_i * 3 + 2]]
                    if math.dist(rem_pts[-1], kp) >= 0.35:
                        rem_pts.append(kp)
                end_kp = [fxyz[-3], fxyz[-2], fxyz[-1]]
                if math.dist(rem_pts[-1], end_kp) >= 0.15 or len(rem_pts) == 1:
                    rem_pts.append(end_kp)
                rem_pts = subdivide_steep_chords(rem_pts, max_vert_step=4.0)
                if verifier.verify_scanned_polyline(rem_pts, e[4], e[5]) != e[5]:
                    split_ok = False

            if not split_ok:
                tier0_rejected_vox += len(filtered_sp)
                new_edges_list.append(e)
                new_edge_meta.append(em)
                continue

            for wn in staged_nodes:
                nodes.append(wn)
                deg_all.append(2)
                deg_drv.append(2)
                uf_all.parent.append(wn[0])
                uf_drv.parent.append(wn[0])
                end_seg_drv[wn[0]] = (end_seg_drv[e[1]][0], False, e[9], e[10], e[5], e[6])
                end_seg_all[wn[0]] = end_seg_drv[wn[0]]

            for item in staged_pieces:
                if item[0] == "parent_sub":
                    _, pu, pv, plen, ppts = item
                    flat_p = [coord for pt in ppts for coord in pt]
                    new_edges_list.append((
                        len(new_edges_list), pu, pv, float(plen), e[4], e[5], e[6], e[7],
                        e[8], e[9], e[10], flat_p
                    ))
                    new_edge_meta.append(em)
                    uf_all.union(pu, pv)
                    uf_drv.union(pu, pv)
                else:
                    _, du_id, wid_c, carc, cpoly, cpass = item
                    flat_c = [coord for pt in cpoly for coord in pt]
                    new_edges_list.append((
                        len(new_edges_list), du_id, wid_c, float(carc), e[4], cpass, e[6], False,
                        e[8], e[9], e[10], flat_c
                    ))
                    new_edge_meta.append((em[0], "STITCHED", False, False, False))
                    uf_all.union(du_id, wid_c)
                    uf_drv.union(du_id, wid_c)
                    deg_all[du_id] += 1
                    deg_all[wid_c] += 1
                    deg_drv[du_id] += 1
                    deg_drv[wid_c] += 1
                    tier0_splits += 1

            rem_len = max(1.0, (cum[-1] if cum[-1] > 0 else e[3]) - cur_along)
            flat_rem = [coord for pt in rem_pts for coord in pt]
            new_edges_list.append((
                len(new_edges_list), cur_u, e[2], float(rem_len), e[4], e[5], e[6], e[7],
                e[8], e[9], e[10], flat_rem
            ))
            new_edge_meta.append(em)
            uf_all.union(cur_u, e[2])
            uf_drv.union(cur_u, e[2])
        edges = [(idx_e, *row[1:]) for idx_e, row in enumerate(new_edges_list)]
        edge_meta = new_edge_meta

    base_edge_count = len(edges)
    print(f"[stage 3b] Tier0 splits={tier0_splits}, rej={tier0_rejected_vox}, edges={base_edge_count:,d} in {time.perf_counter()-t0:.1f}s", flush=True)

    # 4. P0.1 Physically Block-Verified 3D Topology Stitching (Tiers 1–4)
    stitched_pairs: set[tuple[int, int]] = set()
    adj_drv: dict[int, list[tuple[int, float]]] = collections.defaultdict(list)
    for (ei, u, v, length_m, width_m, pass_ord, layer_ord, proposed,
         arch, name_zh, name_en, flat_xyz) in edges:
        if pass_ord in (0, 1) and arch != "stairway":
            adj_drv[u].append((v, length_m))
            adj_drv[v].append((u, length_m))

    def is_close_in_graph(u: int, v: int, max_dist_m: float, max_pops: int = 96) -> bool:
        if u == v:
            return True
        if uf_drv.find(u) != uf_drv.find(v):
            return False
        best = {u: 0.0}
        pq = [(0.0, u)]
        pops = 0
        while pq and pops < max_pops:
            d, cur = heapq.heappop(pq)
            if d > max_dist_m:
                return False
            if d > best.get(cur, 1e18):
                continue
            if cur == v:
                return True
            pops += 1
            for nb, w in adj_drv.get(cur, ()):
                nd = d + w
                if nd <= max_dist_m and nd < best.get(nb, 1e18):
                    best[nb] = nd
                    heapq.heappush(pq, (nd, nb))
        return False

    rejected_connectors_by_tier = {
        "tier0": tier0_rejected_vox, "tier0b": 0, "tier1": 0, "tier2": 0, "tier3": 0,
        "tier4": 0, "tier4b": 0, "tier4c": 0,
    }

    def add_verified_connector(
        u: int,
        v: int,
        upass: int,
        vpass: int,
        req_max_ord: int,
        layer_ord: int,
        arch: str,
        name_zh: str,
        name_en: str,
        tier_tag: str,
        allow_k2_max: int = 16,
    ) -> bool:
        if u == v:
            return False
        key = (u, v) if u < v else (v, u)
        if key in stitched_pairs:
            return False
        nu, nv = nodes[u], nodes[v]
        if math.dist((nu[1], nu[2], nu[3]), (nv[1], nv[2], nv[3])) < 0.1:
            return False

        vres = verifier.verify_corridor_voxel_path(
            nu[1], nu[2], nu[3], nv[1], nv[2], nv[3],
            req_max_ord=req_max_ord, allow_k2_max=allow_k2_max,
        )
        if vres is None:
            rejected_connectors_by_tier[tier_tag] += 1
            return False

        interior_ord, vpoly, varc = vres
        # P0.1 conservative capability: LEAST permissive across endpoint u, interior voxels, and endpoint v!
        c_pass = max(upass, vpass, interior_ord)
        if c_pass > req_max_ord:
            rejected_connectors_by_tier[tier_tag] += 1
            return False
        if c_pass == 2 and arch != "stairway" and interior_ord == 2:
            arch_use = "pedestrian_footpath_plaza"
        else:
            arch_use = arch

        stitched_pairs.add(key)
        sub_chunks = split_polyline_vertical(vpoly, varc)
        # Re-verify each vertical sub-chunk with verify_scanned_polyline so c_pass is 100% consistent!
        for sp_chk, _ in sub_chunks:
            chk_ord = verifier.verify_scanned_polyline(sp_chk, 6.0, c_pass)
            if chk_ord > req_max_ord:
                stitched_pairs.discard(key)
                rejected_connectors_by_tier[tier_tag] += 1
                return False
            c_pass = max(c_pass, chk_ord)
        cur_u = u
        for s_idx, (sp, slen) in enumerate(sub_chunks):
            if s_idx < len(sub_chunks) - 1:
                mid_p = sp[-1]
                cur_v = len(nodes)
                nodes.append((cur_v, float(mid_p[0]), float(mid_p[1]), float(mid_p[2]), layer_ord))
                deg_all.append(0)
                deg_drv.append(0)
                uf_all.parent.append(cur_v)
                uf_drv.parent.append(cur_v)
            else:
                cur_v = v

            flat_xyz = []
            for p_c in sp:
                flat_xyz.extend((float(p_c[0]), float(p_c[1]), float(p_c[2])))
            edges.append((
                len(edges), cur_u, cur_v, float(slen), 6.0, c_pass, layer_ord, False,
                arch_use, name_zh, name_en, flat_xyz
            ))
            edge_meta.append((False, "STITCHED", False, False, False))
            deg_all[cur_u] += 1
            deg_all[cur_v] += 1
            uf_all.union(cur_u, cur_v)
            if c_pass in (0, 1) and arch_use != "stairway":
                uf_drv.union(cur_u, cur_v)
                adj_drv[cur_u].append((cur_v, float(slen)))
                adj_drv[cur_v].append((cur_u, float(slen)))
                deg_drv[cur_u] += 1
                deg_drv[cur_v] += 1
            cur_u = cur_v
        return True

    # Tier 1: Drivable & pedestrian micro-gap stitching <= 16m, |dy| <= 3.5
    cell1 = 18
    grid1_drv: dict[tuple[int, int], list[int]] = collections.defaultdict(list)
    grid1_all: dict[tuple[int, int], list[int]] = collections.defaultdict(list)
    for idx, x, y, z, _ in nodes:
        ck = (int(math.floor(x / cell1)), int(math.floor(z / cell1)))
        if idx in end_seg_drv:
            grid1_drv[ck].append(idx)
        if idx in end_seg_all:
            grid1_all[ck].append(idx)

    tier1_added = 0
    t1a_cands: list[tuple[float, int, int, bool]] = []
    for (gx, gz), bucket in grid1_drv.items():
        cand = []
        for dx in (-1, 0, 1):
            for dz in (-1, 0, 1):
                cand.extend(grid1_drv.get((gx + dx, gz + dz), ()))
        for u in bucket:
            _, ux, uy, uz, ulyr = nodes[u]
            for v in cand:
                if u >= v:
                    continue
                _, vx, vy, vz, vlyr = nodes[v]
                dy = abs(uy - vy)
                if dy > 3.5:
                    continue
                if ulyr != vlyr and dy > 2.5:
                    continue
                d2 = (ux - vx) ** 2 + (uz - vz) ** 2
                if d2 <= 16.0 * 16.0:
                    dist2d = math.sqrt(d2)
                    diff_c = (uf_drv.find(u) != uf_drv.find(v))
                    if diff_c or deg_drv[u] == 1 or deg_drv[v] == 1:
                        t1a_cands.append((dist2d, u, v, diff_c))

    t1a_cands.sort(key=lambda t: t[0])
    for dist2d, u, v, _ in t1a_cands:
        same_c = (uf_drv.find(u) == uf_drv.find(v))
        if same_c:
            if deg_drv[u] > 1 and deg_drv[v] > 1:
                continue
            if is_close_in_graph(u, v, max(60.0, 4.0 * dist2d)):
                continue
            if dist2d > 6.0:
                _, ux, _, uz, _ = nodes[u]
                _, vx, _, vz, _ = nodes[v]
                vx_u, vz_u = (vx - ux) / dist2d, (vz - uz) / dist2d
                su, u_is_start, _, _, _, _ = end_seg_drv[u]
                sv, v_is_start, _, _, _, _ = end_seg_drv[v]
                if deg_drv[u] == 1 and deg_drv[v] == 1:
                    du = outward_tangent(su.get("polyline") or [], u_is_start, 10.0)
                    dv = outward_tangent(sv.get("polyline") or [], v_is_start, 10.0)
                    if du != (0.0, 0.0) and dv != (0.0, 0.0):
                        if (du[0] * vx_u + du[1] * vz_u) < 0.45 or (dv[0] * (-vx_u) + dv[1] * (-vz_u)) < 0.45:
                            continue
                else:
                    de, tgt_dx, tgt_dz = (u, vx_u, vz_u) if deg_drv[u] == 1 else (v, -vx_u, -vz_u)
                    sde, de_is_start, _, _, _, _ = end_seg_drv[de]
                    dde = outward_tangent(sde.get("polyline") or [], de_is_start, 10.0)
                    if dde != (0.0, 0.0) and (dde[0] * tgt_dx + dde[1] * tgt_dz) < 0.50:
                        continue
        su, _, nu_zh, nu_en, upass, u_slyr = end_seg_drv[u]
        sv, _, nv_zh, nv_en, vpass, _ = end_seg_drv[v]
        if add_verified_connector(
            u, v, upass, vpass, 1, u_slyr, segment_archetype_str(su),
            nu_zh or nv_zh, nu_en or nv_en, "tier1", allow_k2_max=14,
        ):
            tier1_added += 1

    # 1b: Pedestrian micro-gaps (<= 12m, |dy| <= 3.0) — strictly pedestrian (pass_ord >= max(upass, vpass))
    for (gx, gz), bucket in grid1_all.items():
        cand = []
        for dx in (-1, 0, 1):
            for dz in (-1, 0, 1):
                cand.extend(grid1_all.get((gx + dx, gz + dz), ()))
        for u in bucket:
            _, ux, uy, uz, ulyr = nodes[u]
            su, _, nu_zh, nu_en, upass, u_slyr = end_seg_all[u]
            if upass == 3:
                continue
            for v in cand:
                if u >= v or uf_all.find(u) == uf_all.find(v):
                    continue
                _, vx, vy, vz, vlyr = nodes[v]
                dy = abs(uy - vy)
                if dy > 3.0 or (ulyr != vlyr and dy > 2.0):
                    continue
                if (ux - vx) ** 2 + (uz - vz) ** 2 <= 12.0 * 12.0:
                    sv, _, nv_zh, nv_en, vpass, _ = end_seg_all[v]
                    if vpass == 3:
                        continue
                    # Never promote pedestrian micro-gaps to drivable unless already stitched by 1a!
                    p_u = max(2, upass)
                    p_v = max(2, vpass)
                    if add_verified_connector(
                        u, v, p_u, p_v, 2, u_slyr, segment_archetype_str(su),
                        nu_zh or nv_zh, nu_en or nv_en, "tier1", allow_k2_max=16,
                    ):
                        tier1_added += 1

    # 1c: Disconnected pedestrian stair-tunnel / footpath portal connectors (<= 22m, |dy| <= 12, grade <= 0.85)
    ped_dead = [i for i, d in enumerate(deg_all) if d == 1 and i in end_seg_all and end_seg_all[i][4] == 2]
    grid1c: dict[tuple[int, int], list[int]] = collections.defaultdict(list)
    for idx, x, y, z, _ in nodes:
        if idx in end_seg_all and end_seg_all[idx][4] != 3:
            grid1c[(int(math.floor(x / 24.0)), int(math.floor(z / 24.0)))].append(idx)
    for u in ped_dead:
        _, ux, uy, uz, _ = nodes[u]
        su, _, nu_zh, nu_en, _, u_slyr = end_seg_all[u]
        gx, gz = int(math.floor(ux / 24.0)), int(math.floor(uz / 24.0))
        cands_1c: list[tuple[float, int]] = []
        for dx in (-1, 0, 1):
            for dz in (-1, 0, 1):
                for v in grid1c.get((gx + dx, gz + dz), ()):
                    if u == v or uf_all.find(u) == uf_all.find(v):
                        continue
                    _, vx, vy, vz, _ = nodes[v]
                    d2 = (ux - vx) ** 2 + (uz - vz) ** 2
                    if d2 > 22.0 * 22.0 or d2 < 0.25:
                        continue
                    dy = abs(uy - vy)
                    dist2d = math.sqrt(d2)
                    if dy <= 12.0 and (dy / max(dist2d, 1.0)) <= 0.85:
                        cands_1c.append((d2, v))
        cands_1c.sort(key=lambda t: t[0])
        for _, cand_v in cands_1c[:3]:
            sv, _, nv_zh, nv_en, _, _ = end_seg_all[cand_v]
            if add_verified_connector(
                u, cand_v, 2, 2, 2, u_slyr, "stairway",
                nu_zh or nv_zh, nu_en or nv_en, "tier1", allow_k2_max=20,
            ):
                tier1_added += 1
                break

    print(f"[stage 4-t1] Tier1 added={tier1_added}, rej={rejected_connectors_by_tier['tier1']} in {time.perf_counter()-t0:.1f}s", flush=True)
    # Tier 2: Collinear drivable dead-end portal/bridge/gantry stitching <= 125m, |dy| <= 16, grade <= 0.28
    dead_drv = [i for i, d in enumerate(deg_drv) if d == 1 and i in end_seg_drv]
    cell2 = 130
    grid2: dict[tuple[int, int], list[int]] = collections.defaultdict(list)
    for idx in dead_drv:
        _, x, y, z, _ = nodes[idx]
        grid2[(int(math.floor(x / cell2)), int(math.floor(z / cell2)))].append(idx)

    tier2_added = 0
    for (gx, gz), bucket in grid2.items():
        cand = []
        for dx in (-1, 0, 1):
            for dz in (-1, 0, 1):
                cand.extend(grid2.get((gx + dx, gz + dz), ()))
        for u in bucket:
            if deg_drv[u] != 1:
                continue
            _, ux, uy, uz, _ = nodes[u]
            su, u_is_start, nu_zh, nu_en, upass, u_slyr = end_seg_drv[u]
            du = outward_tangent(su.get("polyline") or [], u_is_start, max(12.0, float(su.get("width_mean_m", 4.0)) * 1.5))
            if du == (0.0, 0.0):
                continue
            t2_matches: list[tuple[float, int]] = []
            for v in cand:
                if u >= v or deg_drv[v] != 1:
                    continue
                _, vx, vy, vz, _ = nodes[v]
                dx, dz = vx - ux, vz - uz
                dist2d = math.hypot(dx, dz)
                if dist2d < 1.0 or dist2d > 125.0:
                    continue
                dy = abs(uy - vy)
                if dy > 16.0 or (dy / dist2d) > 0.28:
                    continue
                if is_close_in_graph(u, v, max(100.0, 3.8 * dist2d)):
                    continue
                sv, v_is_start, nv_zh, nv_en, vpass, _ = end_seg_drv[v]
                same_name = bool(nu_zh and nu_zh == nv_zh)
                both_hwy = (su.get("geometry_type", "") in HIGHWAY_GEOMS and sv.get("geometry_type", "") in HIGHWAY_GEOMS)
                if not (same_name or both_hwy or (dist2d <= 35.0 and dy <= 3.0)):
                    continue
                vx_u, vz_u = dx / dist2d, dz / dist2d
                dv = outward_tangent(sv.get("polyline") or [], v_is_start, max(12.0, float(sv.get("width_mean_m", 4.0)) * 1.5))
                dot1 = du[0] * vx_u + du[1] * vz_u
                dot2 = dv[0] * (-vx_u) + dv[1] * (-vz_u)
                same_c2 = (uf_drv.find(u) == uf_drv.find(v))
                if same_c2:
                    thresh = 0.84 if dist2d > 18.0 else (0.72 if same_name else 0.78)
                else:
                    min_w = min(float(su.get("width_mean_m", 0.0)), float(sv.get("width_mean_m", 0.0)))
                    parallel_dot = du[0] * (-dv[0]) + du[1] * (-dv[1])
                    if both_hwy and min_w >= 12.0 and dist2d <= 55.0 and dy <= 3.0 and parallel_dot >= 0.85:
                        thresh = 0.45
                    elif both_hwy:
                        thresh = 0.52
                    else:
                        thresh = 0.65 if (same_name or (dist2d <= 50.0 and dy <= 3.0)) else 0.76
                if dot1 >= thresh and dot2 >= thresh:
                    score = dist2d / max(0.25, (dot1 * dot2) ** 2)
                    t2_matches.append((score, v))
            t2_matches.sort(key=lambda t: t[0])
            for _, cand_v in t2_matches[:2]:
                sv, _, nv_zh, nv_en, vpass, _ = end_seg_drv[cand_v]
                if add_verified_connector(
                    u, cand_v, upass, vpass, 1, u_slyr, segment_archetype_str(su),
                    nu_zh or nv_zh, nu_en or nv_en, "tier2", allow_k2_max=18,
                ):
                    tier2_added += 1
                    break

    print(f"[stage 4-t2] Tier2 added={tier2_added}, rej={rejected_connectors_by_tier['tier2']} in {time.perf_counter()-t0:.1f}s", flush=True)
    # Tier 3: Same-corridor drivable seam overlap stitching (<= 65m, |dy| <= 6.5, same road name, P0.1 voxel-verified)
    named_drv_nodes: dict[str, list[int]] = collections.defaultdict(list)
    for idx, info in end_seg_drv.items():
        if info[2]:
            named_drv_nodes[info[2]].append(idx)

    tier3_added = 0
    for nm, nlist in named_drv_nodes.items():
        if len(nlist) < 2:
            continue
        ng: dict[tuple[int, int], list[int]] = collections.defaultdict(list)
        for u in nlist:
            _, ux, uy, uz, _ = nodes[u]
            ng[(int(math.floor(ux / 68.0)), int(math.floor(uz / 68.0)))].append(u)
        t3_cands: list[tuple[float, int, int]] = []
        for (gx, gz), bkt in ng.items():
            cand = []
            for dx in (-1, 0, 1):
                for dz in (-1, 0, 1):
                    cand.extend(ng.get((gx + dx, gz + dz), ()))
            for u in bkt:
                _, ux, uy, uz, _ = nodes[u]
                for v in cand:
                    if u >= v:
                        continue
                    _, vx, vy, vz, _ = nodes[v]
                    dy = abs(uy - vy)
                    dist2d = math.hypot(ux - vx, uz - vz)
                    if dist2d <= 65.0 and dy <= 6.5 and (dy / max(dist2d, 1.0)) <= 0.45:
                        if uf_drv.find(u) != uf_drv.find(v) or deg_drv[u] == 1 or deg_drv[v] == 1:
                            t3_cands.append((dist2d, u, v))
        t3_cands.sort(key=lambda t: t[0])
        for dist2d, u, v in t3_cands:
            same_c = (uf_drv.find(u) == uf_drv.find(v))
            if same_c:
                if deg_drv[u] > 1 and deg_drv[v] > 1:
                    continue
                if is_close_in_graph(u, v, max(80.0, 4.0 * dist2d)):
                    continue
            su, _, nu_zh, nu_en, upass, u_slyr = end_seg_drv[u]
            sv, _, nv_zh, nv_en, vpass, _ = end_seg_drv[v]
            if add_verified_connector(
                u, v, upass, vpass, 1, u_slyr, segment_archetype_str(su),
                nm, nu_en or nv_en, "tier3", allow_k2_max=16,
            ):
                tier3_added += 1

    print(f"[stage 4-t3] Tier3 added={tier3_added}, rej={rejected_connectors_by_tier['tier3']} in {time.perf_counter()-t0:.1f}s", flush=True)
    # Tier 4: Remaining drivable dead-end T-junction / tunnel-portal ramp snap (<= 30m)
    # P0.1 FIX: Removed `dist2d >= 4.0` grade-exception that previously permitted vertical cliffs at dist2d < 4m!
    dead_drv4 = [i for i, d in enumerate(deg_drv) if d == 1 and i in end_seg_drv]
    cell4 = 32
    grid4: dict[tuple[int, int], list[int]] = collections.defaultdict(list)
    for idx in end_seg_drv:
        _, x, y, z, _ = nodes[idx]
        grid4[(int(math.floor(x / cell4)), int(math.floor(z / cell4)))].append(idx)

    tier4_added = 0
    for u in dead_drv4:
        if deg_drv[u] != 1:
            continue
        _, ux, uy, uz, ulyr = nodes[u]
        su, u_is_start, nu_zh, nu_en, upass, u_slyr = end_seg_drv[u]
        du = outward_tangent(su.get("polyline") or [], u_is_start, 10.0)
        gx, gz = int(math.floor(ux / cell4)), int(math.floor(uz / cell4))
        t4_cands: list[tuple[float, int]] = []
        for dx in (-1, 0, 1):
            for dz in (-1, 0, 1):
                for v in grid4.get((gx + dx, gz + dz), ()):
                    if u == v:
                        continue
                    _, vx, vy, vz, vlyr = nodes[v]
                    d2 = (ux - vx) ** 2 + (uz - vz) ** 2
                    if d2 > 30.0 * 30.0 or d2 < 0.25:
                        continue
                    dy = abs(uy - vy)
                    dist2d = math.sqrt(d2)
                    same_c = (uf_drv.find(u) == uf_drv.find(v))
                    sv_peek = end_seg_drv[v][0]
                    is_ramp_bridge = (
                        su.get("geometry_type", "") in ("elevated_viaduct", "bridge", "ramp_sloped_hill")
                        or sv_peek.get("geometry_type", "") in ("elevated_viaduct", "bridge", "ramp_sloped_hill")
                    )
                    max_dy = 7.0 if (not same_c and is_ramp_bridge) else 4.0
                    max_grade = 0.42 if (not same_c and is_ramp_bridge) else 0.28
                    if dy > max_dy:
                        continue
                    # Strict grade check across ALL horizontal distances (no dist2d < 4.0 bypass!)
                    if dist2d < 3.0 and dy > 1.5:
                        continue
                    if (dy / max(dist2d, 1.0)) > max_grade:
                        continue
                    if ulyr != vlyr and dy > (6.5 if (not same_c and is_ramp_bridge) else 4.0):
                        continue
                    if same_c:
                        if dist2d > 24.0:
                            continue
                        if is_close_in_graph(u, v, max(80.0, 4.5 * dist2d)):
                            continue
                        if du != (0.0, 0.0) and dist2d > 5.0:
                            if (du[0] * (vx - ux) / dist2d + du[1] * (vz - uz) / dist2d) < 0.55:
                                continue
                    else:
                        if du != (0.0, 0.0) and dist2d > 14.0:
                            if (du[0] * (vx - ux) / dist2d + du[1] * (vz - uz) / dist2d) < 0.25:
                                continue
                    t4_cands.append((d2, v))
        t4_cands.sort(key=lambda t: t[0])
        for _, cand_v in t4_cands[:3]:
            sv, _, nv_zh, nv_en, vpass, _ = end_seg_drv[cand_v]
            if add_verified_connector(
                u, cand_v, upass, vpass, 1, u_slyr, segment_archetype_str(su),
                nu_zh or nv_zh, nu_en or nv_en, "tier4", allow_k2_max=16,
            ):
                tier4_added += 1
                break

    print(f"[stage 4-t4] Tier4 added={tier4_added}, rej={rejected_connectors_by_tier['tier4']}, hyb={verifier.hybrid_fallback_hits}, can={verifier.canopy_bridge_hits} in {time.perf_counter()-t0:.1f}s", flush=True)

    # -------------------------------------------------------------------------
    # v6 Section 1D: Voxel-Verified Micro-Gap, Vertical-Portal & District-Island Healing
    # -------------------------------------------------------------------------

    # 4a-1. Tier 4b: Vertical Portal / Stair / Ramp Island Healing (<= 16m XZ, |dy| <= 12m WALK / <= 8m DRIVE)
    tier4b_drv_added = 0
    tier4b_wlk_added = 0
    comp_sz_drv_4b = collections.Counter(uf_drv.find(i) for i in range(len(nodes)) if deg_drv[i] > 0)
    comp_sz_all_4b = collections.Counter(uf_all.find(i) for i in range(len(nodes)) if deg_all[i] > 0)

    grid4b_drv: dict[tuple[int, int], list[int]] = collections.defaultdict(list)
    grid4b_all: dict[tuple[int, int], list[int]] = collections.defaultdict(list)
    for idx, x, y, z, _ in nodes:
        ck4b = (int(math.floor(x / 18.0)), int(math.floor(z / 18.0)))
        if deg_drv[idx] > 0:
            grid4b_drv[ck4b].append(idx)
        if deg_all[idx] > 0 and idx in end_seg_all and end_seg_all[idx][4] != 3:
            grid4b_all[ck4b].append(idx)

    # 4b-DRIVE: island drivable node -> strictly larger drivable component (<= 16m XZ, |dy| <= 8.0m, grade <= 0.42)
    island_drv_nodes = [
        i for i in range(len(nodes))
        if deg_drv[i] in (1, 2) and i in end_seg_drv and comp_sz_drv_4b[uf_drv.find(i)] < 10000
    ]
    island_drv_nodes.sort(key=lambda i: (-comp_sz_drv_4b[uf_drv.find(i)], deg_drv[i]))
    drv_4b_bridges: dict[int, list[tuple[float, float]]] = collections.defaultdict(list)
    for u in island_drv_nodes:
        ru = uf_drv.find(u)
        su_sz = comp_sz_drv_4b[ru]
        _, ux, uy, uz, _ = nodes[u]
        if any((ux - bx) ** 2 + (uz - bz) ** 2 < 24.0 * 24.0 for bx, bz in drv_4b_bridges[ru]):
            continue
        gx, gz = int(math.floor(ux / 18.0)), int(math.floor(uz / 18.0))
        cands_4bd: list[tuple[float, int]] = []
        for dx in (-1, 0, 1):
            for dz in (-1, 0, 1):
                for v in grid4b_drv.get((gx + dx, gz + dz), ()):
                    rv = uf_drv.find(v)
                    if rv == ru or comp_sz_drv_4b[rv] <= su_sz:
                        continue
                    _, vx, vy, vz, _ = nodes[v]
                    d2 = (ux - vx) ** 2 + (uz - vz) ** 2
                    if d2 > 16.0 * 16.0 or d2 < 0.25:
                        continue
                    dist2d = math.sqrt(d2)
                    dy = abs(uy - vy)
                    if dy > 8.0 or (dist2d < 3.0 and dy > 1.5) or (dy / max(dist2d, 1.0)) > 0.42:
                        continue
                    cands_4bd.append((d2 + dy * dy, v))
        cands_4bd.sort(key=lambda t: t[0])
        su_info = end_seg_drv[u]
        for _, cand_v in cands_4bd[:2]:
            if uf_drv.find(u) == uf_drv.find(cand_v):
                break
            sv_info = end_seg_drv.get(cand_v)
            if sv_info is None:
                continue
            if add_verified_connector(
                u, cand_v, su_info[4], sv_info[4], 1, su_info[5], segment_archetype_str(su_info[0]),
                su_info[2] or sv_info[2], su_info[3] or sv_info[3], "tier4b", allow_k2_max=22,
            ):
                tier4b_drv_added += 1
                drv_4b_bridges[ru].append((ux, uz))
                new_root = uf_drv.find(u)
                comp_sz_drv_4b[new_root] = comp_sz_drv_4b[ru] + comp_sz_drv_4b[uf_drv.find(cand_v)]
                break

    # 4b-WALK: walk island node -> strictly larger walk component (<= 16m XZ, |dy| <= 12.0m, grade <= 0.85, strict PEDESTRIAN)
    island_wlk_nodes = [
        i for i in range(len(nodes))
        if deg_all[i] > 0 and i in end_seg_all and end_seg_all[i][4] != 3 and comp_sz_all_4b[uf_all.find(i)] < 10000
    ]
    island_wlk_nodes.sort(key=lambda i: (-comp_sz_all_4b[uf_all.find(i)], deg_all[i]))
    wlk_4b_bridges: dict[int, list[tuple[float, float]]] = collections.defaultdict(list)
    for u in island_wlk_nodes:
        ru = uf_all.find(u)
        su_sz = comp_sz_all_4b[ru]
        _, ux, uy, uz, _ = nodes[u]
        if any((ux - bx) ** 2 + (uz - bz) ** 2 < 24.0 * 24.0 for bx, bz in wlk_4b_bridges[ru]):
            continue
        gx, gz = int(math.floor(ux / 18.0)), int(math.floor(uz / 18.0))
        cands_4bw: list[tuple[float, int]] = []
        for dx in (-1, 0, 1):
            for dz in (-1, 0, 1):
                for v in grid4b_all.get((gx + dx, gz + dz), ()):
                    rv = uf_all.find(v)
                    if rv == ru or comp_sz_all_4b[rv] <= su_sz:
                        continue
                    _, vx, vy, vz, _ = nodes[v]
                    d2 = (ux - vx) ** 2 + (uz - vz) ** 2
                    if d2 > 16.0 * 16.0 or d2 < 0.25:
                        continue
                    dist2d = math.sqrt(d2)
                    dy = abs(uy - vy)
                    if dy > 12.0 or (dist2d < 2.0 and dy > 2.5) or (dy / max(dist2d, 1.0)) > 0.85:
                        continue
                    cands_4bw.append((d2 + dy * dy * 0.5, v))
        cands_4bw.sort(key=lambda t: t[0])
        su_info = end_seg_all[u]
        for _, cand_v in cands_4bw[:2]:
            if uf_all.find(u) == uf_all.find(cand_v):
                break
            sv_info = end_seg_all.get(cand_v)
            if sv_info is None:
                continue
            arch_4bw = "stairway" if abs(uy - nodes[cand_v][2]) >= 2.5 else "pedestrian_footpath_plaza"
            if add_verified_connector(
                u, cand_v, 2, 2, 2, su_info[5], arch_4bw,
                su_info[2] or sv_info[2], su_info[3] or sv_info[3], "tier4b", allow_k2_max=24,
            ):
                tier4b_wlk_added += 1
                wlk_4b_bridges[ru].append((ux, uz))
                new_root = uf_all.find(u)
                comp_sz_all_4b[new_root] = comp_sz_all_4b[ru] + comp_sz_all_4b[uf_all.find(cand_v)]
                break

    tier4b_added = tier4b_drv_added + tier4b_wlk_added
    print(
        f"[stage 4-t4b] Tier4b vertical/stair island healing: drv={tier4b_drv_added}, wlk={tier4b_wlk_added}, "
        f"rej={rejected_connectors_by_tier['tier4b']} in {time.perf_counter()-t0:.1f}s",
        flush=True,
    )

    # 4a-2. Tier 0b: Island-to-Larger-Component Co-Planar T-Junction Healing (<= 12.0m, |dy| <= 3.5m, DRIVE & WALK)
    comp_sz_drv_0b = collections.Counter(uf_drv.find(i) for i in range(len(nodes)) if deg_drv[i] > 0)
    comp_sz_all_0b = collections.Counter(uf_all.find(i) for i in range(len(nodes)) if deg_all[i] > 0)

    t0b_grid_drv: dict[tuple[int, int], list[tuple[int, int, float, float, float]]] = collections.defaultdict(list)
    t0b_grid_all: dict[tuple[int, int], list[tuple[int, int, float, float, float]]] = collections.defaultdict(list)
    for ei, e in enumerate(edges):
        if e[5] == 3:
            continue
        is_drv_e = e[5] in (0, 1) and e[8] != "stairway"
        fxyz = e[11]
        npts = len(fxyz) // 3
        for pi in range(npts - 1):
            x0, y0, z0 = fxyz[pi * 3], fxyz[pi * 3 + 1], fxyz[pi * 3 + 2]
            x1, y1, z1 = fxyz[(pi + 1) * 3], fxyz[(pi + 1) * 3 + 1], fxyz[(pi + 1) * 3 + 2]
            seg_d = math.hypot(x1 - x0, z1 - z0)
            steps = max(1, int(math.ceil(seg_d / 4.0)))
            for s_i in range(steps + 1):
                t = s_i / steps
                px, py, pz = x0 + (x1 - x0) * t, y0 + (y1 - y0) * t, z0 + (z1 - z0) * t
                gk = (int(math.floor(px / 14.0)), int(math.floor(pz / 14.0)))
                t0b_grid_all[gk].append((ei, pi, px, py, pz))
                if is_drv_e:
                    t0b_grid_drv[gk].append((ei, pi, px, py, pz))

    pending_splits_0b: dict[int, list[tuple[float, int, int, float, float, float, int, list[list[float]], float]]] = collections.defaultdict(list)
    t0b_claimed_drv_islands: set[int] = set()
    t0b_claimed_wlk_islands: set[int] = set()
    t0b_used_u: set[int] = set()

    # Pass 0b-DRIVE first (preserves drivable capability where both sides & voxels are drivable)
    drv_0b_nodes = [
        i for i in range(len(nodes))
        if deg_drv[i] > 0 and i in end_seg_drv and comp_sz_drv_0b[uf_drv.find(i)] < 10000
    ]
    drv_0b_nodes.sort(key=lambda i: (-comp_sz_drv_0b[uf_drv.find(i)], deg_drv[i]))
    for u in drv_0b_nodes:
        ru = uf_drv.find(u)
        if ru in t0b_claimed_drv_islands:
            continue
        su_sz = comp_sz_drv_0b[ru]
        _, ux, uy, uz, _ = nodes[u]
        upass_u = end_seg_drv[u][4]
        gx, gz = int(math.floor(ux / 14.0)), int(math.floor(uz / 14.0))
        best = None
        for dx in (-1, 0, 1):
            for dz in (-1, 0, 1):
                for (ei, pi, px, py, pz) in t0b_grid_drv.get((gx + dx, gz + dz), ()):
                    e = edges[ei]
                    if e[1] == u or e[2] == u:
                        continue
                    re_d = uf_drv.find(e[1])
                    if re_d == ru or comp_sz_drv_0b[re_d] <= su_sz:
                        continue
                    if abs(py - uy) > 3.5:
                        continue
                    d2 = (px - ux) ** 2 + (pz - uz) ** 2
                    if d2 <= 12.0 * 12.0 and (best is None or d2 < best[0]):
                        best = (d2, ei, pi, px, py, pz)
        if best is None:
            continue
        _, ei, pi, px, py, pz = best
        e = edges[ei]
        nu_e, nv_e = nodes[e[1]], nodes[e[2]]
        if math.hypot(px - nu_e[1], pz - nu_e[3]) <= 3.0 or math.hypot(px - nv_e[1], pz - nv_e[3]) <= 3.0:
            continue
        vres = verifier.verify_corridor_voxel_path(ux, uy, uz, px, py, pz, req_max_ord=1, allow_k2_max=18)
        if vres is None:
            rejected_connectors_by_tier["tier0b"] += 1
            continue
        int_ord, vpoly, varc = vres
        vpoly = subdivide_steep_chords(vpoly, max_vert_step=4.0)
        c_pass_0b = max(upass_u, e[5], int_ord)
        if verifier.verify_scanned_polyline(vpoly, e[4], c_pass_0b) > 1:
            rejected_connectors_by_tier["tier0b"] += 1
            continue
        fxyz = e[11]
        along = 0.0
        for k_i in range(pi):
            along += math.hypot(fxyz[(k_i + 1) * 3] - fxyz[k_i * 3], fxyz[(k_i + 1) * 3 + 2] - fxyz[k_i * 3 + 2])
        along += math.hypot(px - fxyz[pi * 3], pz - fxyz[pi * 3 + 2])
        pending_splits_0b[ei].append((along, pi, u, px, py, pz, c_pass_0b, vpoly, varc))
        t0b_claimed_drv_islands.add(ru)
        t0b_claimed_wlk_islands.add(uf_all.find(u))
        t0b_used_u.add(u)

    # Pass 0b-WALK for remaining walk islands (<= 12.0m, |dy| <= 3.5m -> conservative PEDESTRIAN)
    wlk_0b_nodes = [
        i for i in range(len(nodes))
        if deg_all[i] > 0 and i not in t0b_used_u and i in end_seg_all
        and end_seg_all[i][4] != 3 and comp_sz_all_0b[uf_all.find(i)] < 10000
    ]
    wlk_0b_nodes.sort(key=lambda i: (-comp_sz_all_0b[uf_all.find(i)], deg_all[i]))
    for u in wlk_0b_nodes:
        ru = uf_all.find(u)
        if ru in t0b_claimed_wlk_islands:
            continue
        su_sz = comp_sz_all_0b[ru]
        _, ux, uy, uz, _ = nodes[u]
        gx, gz = int(math.floor(ux / 14.0)), int(math.floor(uz / 14.0))
        best = None
        for dx in (-1, 0, 1):
            for dz in (-1, 0, 1):
                for (ei, pi, px, py, pz) in t0b_grid_all.get((gx + dx, gz + dz), ()):
                    e = edges[ei]
                    if e[1] == u or e[2] == u:
                        continue
                    re_w = uf_all.find(e[1])
                    if re_w == ru or comp_sz_all_0b[re_w] <= su_sz:
                        continue
                    if abs(py - uy) > 3.5:
                        continue
                    d2 = (px - ux) ** 2 + (pz - uz) ** 2
                    if d2 <= 12.0 * 12.0 and (best is None or d2 < best[0]):
                        best = (d2, ei, pi, px, py, pz)
        if best is None:
            continue
        _, ei, pi, px, py, pz = best
        e = edges[ei]
        nu_e, nv_e = nodes[e[1]], nodes[e[2]]
        if math.hypot(px - nu_e[1], pz - nu_e[3]) <= 3.0 or math.hypot(px - nv_e[1], pz - nv_e[3]) <= 3.0:
            continue
        vres = verifier.verify_corridor_voxel_path(ux, uy, uz, px, py, pz, req_max_ord=2, allow_k2_max=18)
        if vres is None:
            rejected_connectors_by_tier["tier0b"] += 1
            continue
        _, vpoly, varc = vres
        vpoly = subdivide_steep_chords(vpoly, max_vert_step=4.0)
        fxyz = e[11]
        along = 0.0
        for k_i in range(pi):
            along += math.hypot(fxyz[(k_i + 1) * 3] - fxyz[k_i * 3], fxyz[(k_i + 1) * 3 + 2] - fxyz[k_i * 3 + 2])
        along += math.hypot(px - fxyz[pi * 3], pz - fxyz[pi * 3 + 2])
        pending_splits_0b[ei].append((along, pi, u, px, py, pz, 2, vpoly, varc))
        t0b_claimed_wlk_islands.add(ru)
        t0b_used_u.add(u)

    tier0b_splits = 0
    if pending_splits_0b:
        new_edges_0b: list[tuple] = []
        new_meta_0b: list[tuple[bool, str, bool, bool, bool]] = []
        for ei, e in enumerate(edges):
            em = edge_meta[ei]
            if ei not in pending_splits_0b:
                new_edges_0b.append(e)
                new_meta_0b.append(em)
                continue
            sp_list = sorted(pending_splits_0b[ei], key=lambda t: (t[1], t[0]))
            filtered_sp = []
            for sp in sp_list:
                if filtered_sp and abs(sp[0] - filtered_sp[-1][0]) < 3.0:
                    continue
                filtered_sp.append(sp)
            fxyz = e[11]
            npts = len(fxyz) // 3
            cum = [0.0]
            for k_i in range(npts - 1):
                cum.append(cum[-1] + math.hypot(fxyz[(k_i + 1) * 3] - fxyz[k_i * 3], fxyz[(k_i + 1) * 3 + 2] - fxyz[k_i * 3 + 2]))

            cur_u = e[1]
            cur_along = 0.0
            cur_pi = 0
            cur_pt = [fxyz[0], fxyz[1], fxyz[2]]
            split_ok = True
            staged_pieces: list[tuple] = []
            staged_nodes: list[tuple[int, float, float, float, int]] = []
            next_nid_tmp = len(nodes)

            for along, sp_pi, dead_u, px, py, pz, c_pass_0b, vpoly, varc in filtered_sp:
                sub_pts = [cur_pt]
                for k_i in range(cur_pi + 1, sp_pi + 1):
                    kp = [fxyz[k_i * 3], fxyz[k_i * 3 + 1], fxyz[k_i * 3 + 2]]
                    if math.dist(sub_pts[-1], kp) >= 0.35 and math.dist(kp, (px, py, pz)) >= 0.35:
                        sub_pts.append(kp)
                sub_pts.append([float(px), float(py), float(pz)])
                sub_pts = subdivide_steep_chords(sub_pts, max_vert_step=4.0)
                if e[5] in (0, 1) and verifier.verify_scanned_polyline(sub_pts, e[4], e[5]) != e[5]:
                    split_ok = False
                    break
                w_id = next_nid_tmp
                next_nid_tmp += 1
                staged_nodes.append((w_id, float(px), float(py), float(pz), e[6]))
                sub_len = max(1.0, along - cur_along)
                staged_pieces.append(("parent_sub", cur_u, w_id, sub_len, sub_pts))
                staged_pieces.append(("conn", dead_u, w_id, varc, vpoly, c_pass_0b))
                cur_u = w_id
                cur_along = along
                cur_pi = sp_pi
                cur_pt = [float(px), float(py), float(pz)]

            if split_ok:
                rem_pts = [cur_pt]
                for k_i in range(cur_pi + 1, npts - 1):
                    kp = [fxyz[k_i * 3], fxyz[k_i * 3 + 1], fxyz[k_i * 3 + 2]]
                    if math.dist(rem_pts[-1], kp) >= 0.35:
                        rem_pts.append(kp)
                end_kp = [fxyz[-3], fxyz[-2], fxyz[-1]]
                if math.dist(rem_pts[-1], end_kp) >= 0.15 or len(rem_pts) == 1:
                    rem_pts.append(end_kp)
                rem_pts = subdivide_steep_chords(rem_pts, max_vert_step=4.0)
                if e[5] in (0, 1) and verifier.verify_scanned_polyline(rem_pts, e[4], e[5]) != e[5]:
                    split_ok = False

            if not split_ok:
                rejected_connectors_by_tier["tier0b"] += len(filtered_sp)
                new_edges_0b.append(e)
                new_meta_0b.append(em)
                continue

            is_parent_drv = e[5] in (0, 1) and e[8] != "stairway"
            parent_ref_seg = end_seg_all.get(e[1]) or end_seg_all.get(e[2])
            for wn in staged_nodes:
                nodes.append(wn)
                deg_all.append(2)
                deg_drv.append(2 if is_parent_drv else 0)
                uf_all.parent.append(wn[0])
                uf_drv.parent.append(wn[0])
                if parent_ref_seg is not None:
                    end_seg_all[wn[0]] = (parent_ref_seg[0], False, e[9], e[10], e[5], e[6])
                    if is_parent_drv:
                        end_seg_drv[wn[0]] = end_seg_all[wn[0]]

            for item in staged_pieces:
                if item[0] == "parent_sub":
                    _, pu, pv, plen, ppts = item
                    flat_p = [coord for pt in ppts for coord in pt]
                    new_edges_0b.append((
                        len(new_edges_0b), pu, pv, float(plen), e[4], e[5], e[6], e[7],
                        e[8], e[9], e[10], flat_p
                    ))
                    new_meta_0b.append(em)
                    uf_all.union(pu, pv)
                    if is_parent_drv:
                        uf_drv.union(pu, pv)
                else:
                    _, du_id, wid_c, carc, cpoly, cpass = item
                    flat_c = [coord for pt in cpoly for coord in pt]
                    c_arch = e[8] if cpass in (0, 1) else "pedestrian_footpath_plaza"
                    new_edges_0b.append((
                        len(new_edges_0b), du_id, wid_c, float(carc), e[4], cpass, e[6], False,
                        c_arch, e[9], e[10], flat_c
                    ))
                    new_meta_0b.append((em[0], "STITCHED", False, False, False))
                    uf_all.union(du_id, wid_c)
                    deg_all[du_id] += 1
                    deg_all[wid_c] += 1
                    if cpass in (0, 1) and c_arch != "stairway":
                        uf_drv.union(du_id, wid_c)
                        adj_drv[du_id].append((wid_c, float(carc)))
                        adj_drv[wid_c].append((du_id, float(carc)))
                        deg_drv[du_id] += 1
                        deg_drv[wid_c] += 1
                    tier0b_splits += 1

            rem_len = max(1.0, (cum[-1] if cum[-1] > 0 else e[3]) - cur_along)
            flat_rem = [coord for pt in rem_pts for coord in pt]
            new_edges_0b.append((
                len(new_edges_0b), cur_u, e[2], float(rem_len), e[4], e[5], e[6], e[7],
                e[8], e[9], e[10], flat_rem
            ))
            new_meta_0b.append(em)
            uf_all.union(cur_u, e[2])
            if is_parent_drv:
                uf_drv.union(cur_u, e[2])
        edges = [(idx_e, *row[1:]) for idx_e, row in enumerate(new_edges_0b)]
        edge_meta = new_meta_0b

    print(
        f"[stage 4-t0b] Tier0b island T-junction splits={tier0b_splits}, "
        f"rej={rejected_connectors_by_tier['tier0b']} in {time.perf_counter()-t0:.1f}s",
        flush=True,
    )

    # 4a-3. Tier 4c: Major & Medium District Island Seam Reconnector (compSize >= 15, <= 125m DRV / <= 65m WLK)
    tier4c_drv_added = 0
    tier4c_wlk_added = 0
    for pass_4c in range(2):
        comp_nodes_4cd: dict[int, list[int]] = collections.defaultdict(list)
        grid_4cd: dict[tuple[int, int], list[int]] = collections.defaultdict(list)
        for idx, x, y, z, _ in nodes:
            if deg_drv[idx] > 0:
                comp_nodes_4cd[uf_drv.find(idx)].append(idx)
                grid_4cd[(int(math.floor(x / 64.0)), int(math.floor(z / 64.0)))].append(idx)
        islands_4cd = sorted(
            [(len(nlist), cid, nlist) for cid, nlist in comp_nodes_4cd.items() if 15 <= len(nlist) < 10000],
            key=lambda t: t[0],
            reverse=True,
        )
        merged_this_pass = 0
        for sz_c, cid, nlist in islands_4cd:
            if uf_drv.find(nlist[0]) != cid:
                continue
            seams: list[tuple[float, int, int]] = []
            for u in nlist:
                if u not in end_seg_drv:
                    continue
                _, ux, uy, uz, _ = nodes[u]
                gx, gz = int(math.floor(ux / 64.0)), int(math.floor(uz / 64.0))
                for dx in (-2, -1, 0, 1, 2):
                    for dz in (-2, -1, 0, 1, 2):
                        for v in grid_4cd.get((gx + dx, gz + dz), ()):
                            rv = uf_drv.find(v)
                            if rv == cid or len(comp_nodes_4cd.get(rv, ())) <= sz_c or v not in end_seg_drv:
                                continue
                            _, vx, vy, vz, _ = nodes[v]
                            d2 = math.hypot(ux - vx, uz - vz)
                            if d2 < 1.0 or d2 > 125.0:
                                continue
                            dy = abs(uy - vy)
                            if dy > 10.0 or (dy / max(d2, 1.0)) > 0.30:
                                continue
                            seams.append((d2, u, v))
            seams.sort(key=lambda t: t[0])
            picked_seams: list[tuple[float, int, int]] = []
            for s_item in seams:
                nu_s = nodes[s_item[1]]
                if all(math.hypot(nu_s[1] - nodes[p[1]][1], nu_s[3] - nodes[p[1]][3]) > 20.0 for p in picked_seams):
                    picked_seams.append(s_item)
                    if len(picked_seams) >= 8:
                        break
            for d2, u, v in picked_seams:
                if uf_drv.find(u) == uf_drv.find(v):
                    break
                su_info = end_seg_drv[u]
                sv_info = end_seg_drv[v]
                k2_lim = max(24, int(d2 * 1.45))
                if add_verified_connector(
                    u, v, su_info[4], sv_info[4], 1, su_info[5], segment_archetype_str(su_info[0]),
                    su_info[2] or sv_info[2], su_info[3] or sv_info[3], "tier4c", allow_k2_max=k2_lim,
                ):
                    tier4c_drv_added += 1
                    merged_this_pass += 1
                    break
        if merged_this_pass == 0:
            break

    # Companion Tier 4c-WALK for walk islands (15 <= compSize < 10000, <= 65m, |dy| <= 10m, grade <= 0.45)
    comp_nodes_4cw: dict[int, list[int]] = collections.defaultdict(list)
    grid_4cw: dict[tuple[int, int], list[int]] = collections.defaultdict(list)
    for idx, x, y, z, _ in nodes:
        if deg_all[idx] > 0 and idx in end_seg_all and end_seg_all[idx][4] != 3:
            comp_nodes_4cw[uf_all.find(idx)].append(idx)
            grid_4cw[(int(math.floor(x / 64.0)), int(math.floor(z / 64.0)))].append(idx)
    islands_4cw = sorted(
        [(len(nlist), cid, nlist) for cid, nlist in comp_nodes_4cw.items() if 15 <= len(nlist) < 10000],
        key=lambda t: t[0],
        reverse=True,
    )
    for sz_c, cid, nlist in islands_4cw:
        if uf_all.find(nlist[0]) != cid:
            continue
        seams_w: list[tuple[float, int, int]] = []
        for u in nlist:
            _, ux, uy, uz, _ = nodes[u]
            gx, gz = int(math.floor(ux / 64.0)), int(math.floor(uz / 64.0))
            for dx in (-1, 0, 1):
                for dz in (-1, 0, 1):
                    for v in grid_4cw.get((gx + dx, gz + dz), ()):
                        rv = uf_all.find(v)
                        if rv == cid or len(comp_nodes_4cw.get(rv, ())) <= sz_c:
                            continue
                        _, vx, vy, vz, _ = nodes[v]
                        d2 = math.hypot(ux - vx, uz - vz)
                        if d2 < 1.0 or d2 > 65.0:
                            continue
                        dy = abs(uy - vy)
                        if dy > 10.0 or (dy / max(d2, 1.0)) > 0.45:
                            continue
                        seams_w.append((d2, u, v))
        seams_w.sort(key=lambda t: t[0])
        picked_w: list[tuple[float, int, int]] = []
        for s_item in seams_w:
            nu_s = nodes[s_item[1]]
            if all(math.hypot(nu_s[1] - nodes[p[1]][1], nu_s[3] - nodes[p[1]][3]) > 20.0 for p in picked_w):
                picked_w.append(s_item)
                if len(picked_w) >= 6:
                    break
        for d2, u, v in picked_w:
            if uf_all.find(u) == uf_all.find(v):
                break
            su_info = end_seg_all[u]
            sv_info = end_seg_all[v]
            k2_lim = max(24, int(d2 * 1.45))
            if add_verified_connector(
                u, v, 2, 2, 2, su_info[5], "pedestrian_footpath_plaza",
                su_info[2] or sv_info[2], su_info[3] or sv_info[3], "tier4c", allow_k2_max=k2_lim,
            ):
                tier4c_wlk_added += 1
                break

    tier4c_added = tier4c_drv_added + tier4c_wlk_added
    print(
        f"[stage 4-t4c] Tier4c district island seam reconnection: drv={tier4c_drv_added}, wlk={tier4c_wlk_added}, "
        f"rej={rejected_connectors_by_tier['tier4c']} in {time.perf_counter()-t0:.1f}s",
        flush=True,
    )

    # 4b. Layer 3 (#239): Deterministic F1..F7 MTR station/platform/canopy/rail false-road purge + Guard N1 + orphan cleanup
    nodes, edges, edge_meta, f1_f7_stats = purge_mtr_false_roads(repo_root, nodes, edges, edge_meta, tr)
    if hidden_segment_ids and f1_f7_stats.get("skipped"):
        used_nodes_ov: set[int] = set()
        for e in edges:
            used_nodes_ov.add(e[1])
            used_nodes_ov.add(e[2])
        if len(used_nodes_ov) < len(nodes):
            old_to_new_ov: dict[int, int] = {}
            compact_nodes: list[tuple[int, float, float, float, int]] = []
            for nid, nx, ny, nz, nlyr in nodes:
                if nid in used_nodes_ov:
                    new_id = len(compact_nodes)
                    old_to_new_ov[nid] = new_id
                    compact_nodes.append((new_id, nx, ny, nz, nlyr))
            nodes = compact_nodes
            edges = [
                (idx_e, old_to_new_ov[e[1]], old_to_new_ov[e[2]], *e[3:])
                for idx_e, e in enumerate(edges)
            ]

    # 4c. GraphHopper PrepareRoutingSubnetworks micro-stub pruning (v6 Section 1D)
    nodes, edges, micro_stub_stats = prune_micro_stubs(nodes, edges, edge_meta, tr)

    # 5. Compile all StationExits from transit_exits.json + snap to nearest CONNECTED 3D road node (#240)
    uf_final = UnionFind(len(nodes))
    for e in edges:
        if e[5] != 3:
            uf_final.union(e[1], e[2])
    final_comp_sz: dict[int, int] = collections.Counter(uf_final.find(i) for i in range(len(nodes)))

    node_grid64: dict[tuple[int, int], list[int]] = collections.defaultdict(list)
    for idx, x, y, z, _ in nodes:
        node_grid64[(int(math.floor(x / 64.0)), int(math.floor(z / 64.0)))].append(idx)

    snap_hint_map: dict[tuple[int, str], str] = {}
    for se in named.get("station_exits_snapped", []):
        k = (int(se["station_id"]), str(se.get("exit_code", "")))
        rnm = (se.get("snapped_road_name_zh") or "").strip()
        if rnm:
            snap_hint_map[k] = rnm

    def snap_node_3d(x: float, y: float, z: float) -> tuple[int, float]:
        cx = int(math.floor(x / 64.0))
        cz = int(math.floor(z / 64.0))
        best_conn_id = -1
        best_conn_score = 1e18
        best_conn_dist = 9999.0
        best_any_id = -1
        best_any_score = 1e18
        best_any_dist = 9999.0
        for ring in range(0, 6):
            for gx in range(cx - ring, cx + ring + 1):
                for gz in range(cz - ring, cz + ring + 1):
                    if ring > 0 and (cx - ring < gx < cx + ring) and (cz - ring < gz < cz + ring):
                        continue
                    for nid in node_grid64.get((gx, gz), ()):
                        _, nx, ny, nz, _ = nodes[nid]
                        d2 = math.hypot(nx - x, nz - z)
                        dy = abs(ny - y)
                        score = d2 + (dy * 0.45 if dy <= 8.0 else dy * 2.2)
                        dist3 = math.sqrt(d2 * d2 + dy * dy)
                        if final_comp_sz[uf_final.find(nid)] >= 20:
                            if score < best_conn_score:
                                best_conn_score = score
                                best_conn_id = nid
                                best_conn_dist = dist3
                        if score < best_any_score:
                            best_any_score = score
                            best_any_id = nid
                            best_any_dist = dist3
            if best_conn_id >= 0 and best_conn_score < max(1.0, ring * 64.0):
                break
        if best_conn_id >= 0 and best_conn_score <= 120.0:
            return best_conn_id, best_conn_dist
        return (best_conn_id, best_conn_dist) if best_conn_id >= 0 and best_conn_score < best_any_score + 60.0 else (best_any_id, best_any_dist)

    exits: list[tuple] = []
    plat_lookup: dict[int, tuple[dict, dict]] = {}
    exit_id = 0
    for st in tr.get("stations", []):
        sid = int(st["station_id"])
        st_zh = (st.get("name_zh") or "").strip()
        st_en = (st.get("name_en") or "").strip()
        fc_obj = st.get("fare_control")
        fc_str = fc_obj.get("type", "gateless") if isinstance(fc_obj, dict) else str(fc_obj or "gateless")
        fc_ord = FARE_ORD.get(fc_str, 2)

        for p in st.get("platforms", []):
            plat_lookup[int(p["platform_id"])] = (st, p)

        for ex in st.get("exits", []):
            code = str(ex.get("code") or "MAIN").strip()
            ex_x = float(ex["x"])
            ex_y = float(ex["y"])
            ex_z = float(ex["z"])
            snapped_nid, snap_dist = snap_node_3d(ex_x, ex_y, ex_z)
            dest_zh = (ex.get("destination_zh") or "").strip()
            if not dest_zh:
                dest_zh = snap_hint_map.get((sid, code), "")
            exits.append((
                exit_id, sid, st_zh, st_en, code,
                ex_x, ex_y, ex_z, snapped_nid, float(snap_dist), fc_ord, dest_zh
            ))
            exit_id += 1

    # 6. Compile all TransitRoutes
    routes: list[tuple] = []
    active_route_count = 0
    for rt in tr.get("routes", []):
        rid = int(rt["id"])
        r_zh = (rt.get("name_zh") or rt.get("name") or "").strip()
        r_en = (rt.get("name_en") or "").strip()
        mode_ord = MODE_ORD.get(rt.get("nav_mode", "metro"), 0)
        color_rgb = int(rt.get("color") or 0) & 0xFFFFFF
        cruise_mps = MODE_CRUISE_MPS.get(mode_ord, 18.0)

        is_operational = (
            bool(rt.get("is_active"))
            and not bool(rt.get("hidden"))
            and not bool(rt.get("is_test_route"))
            and int(rt.get("frequency_sum_24h") or 0) > 0
            and int(rt.get("est_departures_per_real_day") or 0) > 0
        )
        if is_operational:
            deps_per_day = max(1.0, float(rt["est_departures_per_real_day"]))
            headway_sec = 86400.0 / deps_per_day
            active_route_count += 1
        else:
            headway_sec = 0.0

        stops: list[tuple] = []
        for stp in rt.get("stops", []):
            pid = int(stp["platform_id"])
            pname = str(stp.get("platform_name") or "").strip()
            if pid in plat_lookup:
                st_obj, p_obj = plat_lookup[pid]
                st_id = int(st_obj["station_id"])
                st_zh = (st_obj.get("name_zh") or "").strip()
                px = float(p_obj["x"])
                py = float(p_obj["y"])
                pz = float(p_obj["z"])
                dwell_sec = max(3.0, float(p_obj.get("dwell_time_ms") or 10000) / 1000.0)
                stops.append((pid, pname, st_id, st_zh, px, py, pz, dwell_sec))

        routes.append((rid, r_zh, r_en, mode_ord, color_rgb, cruise_mps, headway_sec, stops))

    # 7. Serialize FRNV v1 payload (Sections 1..5)
    pool = StringPool()
    for e in edges:
        pool.intern(e[8])
        pool.intern(e[9])
        pool.intern(e[10])
    for ex in exits:
        pool.intern(ex[2])
        pool.intern(ex[3])
        pool.intern(ex[4])
        pool.intern(ex[11])
    for rt in routes:
        pool.intern(rt[1])
        pool.intern(rt[2])
        for stp in rt[7]:
            pool.intern(stp[1])
            pool.intern(stp[3])

    # Guard string pool against forbidden "Heart Lake" mistranslation
    for s_item in pool.items:
        if "heart lake" in s_item.lower():
            raise ValueError(f"Forbidden mistranslation in StringPool: {s_item!r} (心湖 is strictly Sinwoo)")

    body = io.BytesIO()
    body.write(struct.pack(">I", len(pool.items)))
    for s in pool.items:
        write_java_utf(body, s)

    body.write(struct.pack(">I", len(nodes)))
    for nid, x, y, z, lyr in nodes:
        body.write(struct.pack(">ifffB", nid, x, y, z, lyr))

    body.write(struct.pack(">I", len(edges)))
    for (eid, u, v, length_m, width_m, pass_ord, layer_ord, proposed,
         arch, name_zh, name_en, flat_xyz) in edges:
        flags = (pass_ord & 0x03) | ((layer_ord & 0x03) << 2) | ((1 << 4) if proposed else 0)
        pt_count = min(65535, len(flat_xyz) // 3)
        body.write(struct.pack(
            ">iiiffBiiiH",
            eid, u, v, length_m, width_m, flags,
            pool.intern(arch), pool.intern(name_zh), pool.intern(name_en),
            pt_count
        ))
        body.write(struct.pack(f">{pt_count * 3}f", *flat_xyz[:pt_count * 3]))

    body.write(struct.pack(">I", len(exits)))
    for (ex_id, sid, st_zh, st_en, code, ex_x, ex_y, ex_z, snid, sdist, fc_ord, hint) in exits:
        body.write(struct.pack(
            ">iqiiifffifBi",
            ex_id, sid,
            pool.intern(st_zh), pool.intern(st_en), pool.intern(code),
            ex_x, ex_y, ex_z,
            snid, sdist, fc_ord, pool.intern(hint)
        ))

    body.write(struct.pack(">I", len(routes)))
    for (rid, r_zh, r_en, mode_ord, color_rgb, cruise_mps, headway_sec, stops) in routes:
        sc = min(65535, len(stops))
        body.write(struct.pack(
            ">qiiBiffH",
            rid, pool.intern(r_zh), pool.intern(r_en),
            mode_ord, color_rgb, cruise_mps, headway_sec, sc
        ))
        for (pid, pname, st_id, st_zh, px, py, pz, dwell) in stops[:sc]:
            body.write(struct.pack(
                ">qiqiffff",
                pid, pool.intern(pname), st_id, pool.intern(st_zh),
                px, py, pz, dwell
            ))

    body_bytes = body.getvalue()

    # 8. P1.1 Optional Trailing TGE0 Curved MTR Rail-Track Geometry Section (#184 / #186)
    tge_bytes = b""
    tge_hop_count = 0
    tge_traced_count = 0
    tge_pt_count = 0
    if tge0_json_path.is_file():
        with tge0_json_path.open("r", encoding="utf-8") as tf:
            tge_obj = json.load(tf)
        hops_list = tge_obj.get("hops", [])
        tge_buf = io.BytesIO()
        tge_buf.write(struct.pack(">III", TGE0_MAGIC, TGE0_VERSION, len(hops_list)))
        for h in hops_list:
            from_pid = int(h["from_pid"])
            to_pid = int(h["to_pid"])
            fl_h = int(h.get("flags", 1)) & 0xFF
            pts_h = h.get("pts") or []
            if len(pts_h) < 2:
                continue
            pt_c = min(65535, len(pts_h))
            tge_buf.write(struct.pack(">qqBH", from_pid, to_pid, fl_h, pt_c))
            flat_h = []
            for p_i in pts_h[:pt_c]:
                flat_h.extend((float(p_i[0]), float(p_i[1]), float(p_i[2])))
            tge_buf.write(struct.pack(f">{pt_c * 3}f", *flat_h))
            tge_hop_count += 1
            if fl_h & 0x01:
                tge_traced_count += 1
            tge_pt_count += pt_c
        if tge_hop_count != len(hops_list):
            # Rewrite exact hopCount if any degenerate <2-point entry was skipped
            raw_tail = bytearray(tge_buf.getvalue())
            struct.pack_into(">III", raw_tail, 0, TGE0_MAGIC, TGE0_VERSION, tge_hop_count)
            tge_bytes = bytes(raw_tail)
        else:
            tge_bytes = tge_buf.getvalue()

    version_hash = hashlib.sha256(body_bytes + tge_bytes).hexdigest()[:16]

    header = io.BytesIO()
    header.write(struct.pack(">II", MAGIC, VERSION))
    write_java_utf(header, version_hash)
    full_raw = header.getvalue() + body_bytes + tge_bytes

    out_path.parent.mkdir(parents=True, exist_ok=True)
    with gzip.open(out_path, "wb", compresslevel=6) as gz:
        gz.write(full_raw)

    gz_size = out_path.stat().st_size
    file_sha256 = hashlib.sha256(out_path.read_bytes()).hexdigest()
    elapsed = time.perf_counter() - t0
    stats = {
        "version_hash": version_hash,
        "file_sha256": file_sha256,
        "nodes": len(nodes),
        "base_edges": base_edge_count,
        "base_drv_downgraded_offroad": base_drv_downgraded_offroad,
        "base_drv_downgraded_ped": base_drv_downgraded_ped,
        "stitched_tier0_splits": tier0_splits,
        "stitched_tier0b_splits": tier0b_splits,
        "stitched_tier1": tier1_added,
        "stitched_tier2": tier2_added,
        "stitched_tier3": tier3_added,
        "stitched_tier4": tier4_added,
        "stitched_tier4b": tier4b_added,
        "stitched_tier4b_drv": tier4b_drv_added,
        "stitched_tier4b_wlk": tier4b_wlk_added,
        "stitched_tier4c": tier4c_added,
        "stitched_tier4c_drv": tier4c_drv_added,
        "stitched_tier4c_wlk": tier4c_wlk_added,
        "rejected_broken_connectors_p01": rejected_connectors_by_tier,
        "p01_hybrid_fallback_hits": verifier.hybrid_fallback_hits,
        "p01_canopy_bridge_hits": verifier.canopy_bridge_hits,
        "f1_f7_purge": f1_f7_stats,
        "micro_stub_prune": micro_stub_stats,
        "overrides_applied": override_stats,
        "total_edges": len(edges),
        "exits": len(exits),
        "routes_total": len(routes),
        "routes_operational": active_route_count,
        "tge0_hops": tge_hop_count,
        "tge0_traced_hops": tge_traced_count,
        "tge0_points": tge_pt_count,
        "tge0_raw_bytes": len(tge_bytes),
        "strings": len(pool.items),
        "raw_bytes": len(full_raw),
        "gzip_bytes": gz_size,
        "compile_sec": round(elapsed, 2),
        "output": str(out_path),
    }
    return stats


def main() -> int:
    script_path = Path(__file__).resolve()
    repo_root = script_path.parents[2]
    out_path = repo_root / "work/nav_recon/nav_graph_v5.bin.gz"
    overrides_path: Optional[Path] = None
    argv = sys.argv[1:]
    i = 0
    positional: list[str] = []
    while i < len(argv):
        a = argv[i]
        if a == "--overrides" and i + 1 < len(argv):
            overrides_path = Path(argv[i + 1]).resolve()
            i += 2
        elif a == "--repo-root" and i + 1 < len(argv):
            repo_root = Path(argv[i + 1]).resolve()
            i += 2
        else:
            positional.append(a)
            i += 1
    if positional:
        out_path = Path(positional[0]).resolve()
    stats = compile_graph(repo_root, out_path, overrides_path=overrides_path)
    print(json.dumps(stats, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
