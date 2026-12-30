#!/usr/bin/env python3
"""
Fast, low-memory (< 60 MB RAM, < 1.5s) in-place FRNV v1 + TGE0 nav_graph.bin.gz patcher.

Applies manual road-name edits and hidden-corridor removals directly onto an immutable
baseline `nav_graph_base.bin.gz` using a pre-computed `nav_graph_edge_map.json.gz`,
without needing the 470 MB 3D voxel archive or numpy/scipy on the production game server.

Guarantees:
  - 100% Python 3 stdlib (zero external packages).
  - Exact ID + 25m 3D centroid-fallback override resolution (matching compile_nav_graph.py).
  - Renames update edge `name_zh`, `name_en` and clear the `proposed` bit (flag bit 4).
  - Hidden corridors drop their edges + exclusively-attached connectors, compact orphan nodes,
    and re-snap any affected StationExits to the nearest remaining connected road node (>= 20 nodes).
  - Rejects forbidden "Heart Lake" mistranslation (心湖 is strictly Sinwoo).
  - Preserves trailing `TGE0` curved rail-track geometry bytes verbatim.
  - Recomputes exact FRNV v1 `version_hash = sha256(body_bytes + tge0_bytes)[:16]`.
  - Atomic write (`*.tmp` -> `os.replace`).
"""

from __future__ import annotations

import collections
import gzip
import hashlib
import io
import json
import math
import os
import struct
import sys
import time
from pathlib import Path
from typing import Any, Optional

MAGIC = 0x46524E56  # "FRNV"
VERSION = 1
TGE0_MAGIC = 0x54474530  # "TGE0"


class _UnionFind:
    def __init__(self, n: int) -> None:
        self.parent = list(range(n))

    def find(self, a: int) -> int:
        p = self.parent
        while p[a] != a:
            p[a] = p[p[a]]
            a = p[a]
        return a

    def union(self, a: int, b: int) -> None:
        ra, rb = self.find(a), self.find(b)
        if ra != rb:
            self.parent[ra] = rb


class _StringPool:
    def __init__(self) -> None:
        self.items: list[str] = [""]
        self.index: dict[str, int] = {"": 0}

    def intern(self, s: Optional[str]) -> int:
        v = "" if s is None else str(s)
        idx = self.index.get(v)
        if idx is not None:
            return idx
        idx = len(self.items)
        self.items.append(v)
        self.index[v] = idx
        return idx


def _read_java_utf(buf: io.BytesIO) -> str:
    slen = struct.unpack(">H", buf.read(2))[0]
    return buf.read(slen).decode("utf-8")


def _write_java_utf(buf: io.BytesIO, s: str) -> None:
    raw = s.encode("utf-8")
    if len(raw) > 65535:
        raw = raw[:65535]
    buf.write(struct.pack(">H", len(raw)))
    buf.write(raw)


def decode_frnv(bin_gz_path: Path) -> dict[str, Any]:
    """Decode a full FRNV v1 (+ optional trailing TGE0) `.bin.gz` file."""
    raw = gzip.decompress(bin_gz_path.read_bytes())
    buf = io.BytesIO(raw)
    magic, version = struct.unpack(">II", buf.read(8))
    if magic != MAGIC or version != VERSION:
        raise ValueError(f"Invalid FRNV header: magic=0x{magic:08x}, version={version}")
    version_hash = _read_java_utf(buf)

    # Section 1: StringPool
    str_cnt = struct.unpack(">I", buf.read(4))[0]
    strings = [_read_java_utf(buf) for _ in range(str_cnt)]

    # Section 2: Nodes (>ifffB = 17 bytes)
    node_cnt = struct.unpack(">I", buf.read(4))[0]
    node_unpack = struct.Struct(">ifffB").unpack_from
    node_blob = buf.read(node_cnt * 17)
    nodes = [node_unpack(node_blob, i * 17) for i in range(node_cnt)]

    # Section 3: Edges (>iiiffBiiiH = 35 bytes + pt_cnt * 12 bytes)
    edge_cnt = struct.unpack(">I", buf.read(4))[0]
    edge_unpack = struct.Struct(">iiiffBiiiH").unpack
    edges: list[tuple] = []
    for _ in range(edge_cnt):
        eid, u, v, length_m, width_m, flags, arch_i, zh_i, en_i, pt_cnt = edge_unpack(buf.read(35))
        pts_bytes = buf.read(pt_cnt * 12)
        edges.append((
            eid, u, v, length_m, width_m, flags,
            strings[arch_i], strings[zh_i], strings[en_i],
            pt_cnt, pts_bytes,
        ))

    # Section 4: StationExits (>iqiiifffifBi = 49 bytes)
    exit_cnt = struct.unpack(">I", buf.read(4))[0]
    exit_unpack = struct.Struct(">iqiiifffifBi").unpack_from
    exit_blob = buf.read(exit_cnt * 49)
    exits: list[tuple] = []
    for i in range(exit_cnt):
        ex_id, sid, st_zh_i, st_en_i, code_i, ex_x, ex_y, ex_z, snid, sdist, fc_ord, hint_i = exit_unpack(
            exit_blob, i * 49
        )
        exits.append((
            ex_id, sid, strings[st_zh_i], strings[st_en_i], strings[code_i],
            ex_x, ex_y, ex_z, snid, sdist, fc_ord, strings[hint_i],
        ))

    # Section 5: TransitRoutes
    route_cnt = struct.unpack(">I", buf.read(4))[0]
    rt_unpack = struct.Struct(">qiiBiffH").unpack
    stp_unpack = struct.Struct(">qiqiffff").unpack
    routes: list[tuple] = []
    for _ in range(route_cnt):
        rid, r_zh_i, r_en_i, mode_ord, color_rgb, cruise_mps, headway_sec, sc = rt_unpack(buf.read(31))
        stops: list[tuple] = []
        for _ in range(sc):
            pid, pname_i, st_id, st_zh_i, px, py, pz, dwell = stp_unpack(buf.read(40))
            stops.append((pid, strings[pname_i], st_id, strings[st_zh_i], px, py, pz, dwell))
        routes.append((
            rid, strings[r_zh_i], strings[r_en_i], mode_ord, color_rgb, cruise_mps, headway_sec, stops
        ))

    # Section 6: Optional trailing TGE0 raw bytes (preserved byte-for-byte!)
    tge_bytes = buf.read()
    tge_hops = 0
    if len(tge_bytes) >= 12:
        t_magic, _t_ver, t_cnt = struct.unpack_from(">III", tge_bytes, 0)
        if t_magic == TGE0_MAGIC:
            tge_hops = t_cnt

    return {
        "version_hash": version_hash,
        "strings": strings,
        "nodes": nodes,
        "edges": edges,
        "exits": exits,
        "routes": routes,
        "tge_bytes": tge_bytes,
        "tge_hops": tge_hops,
    }


def build_edge_map(
    base_graph_path: Path,
    named_path: Path,
    raw_path: Path,
    out_map_path: Path,
) -> dict[str, Any]:
    """Pre-compute exact `eid -> corridor road_id(s)` mapping for fast server-side patching."""
    t0 = time.perf_counter()
    graph = decode_frnv(base_graph_path)
    named_doc = json.loads(named_path.read_text(encoding="utf-8"))
    raw_doc = json.loads(raw_path.read_text(encoding="utf-8"))

    roads = named_doc.get("roads") or []
    seg_to_rid: dict[str, str] = {}
    rid_name: dict[str, str] = {}
    rid_list: list[str] = [""]
    rid_to_ord: dict[str, int] = {"": 0}

    for rd in roads:
        rid = str(rd.get("road_id") or "")
        if not rid:
            continue
        if rid not in rid_to_ord:
            rid_to_ord[rid] = len(rid_list)
            rid_list.append(rid)
        rid_name[rid] = (rd.get("name_zh") or "").strip()
        for sid in rd.get("segment_ids") or ():
            seg_to_rid[str(sid)] = rid

    # Spatial index over all raw segment polylines sampled every 4m
    pt_grid: dict[tuple[int, int], list[tuple[str, float, float, float]]] = collections.defaultdict(list)
    for seg in raw_doc.get("segments") or ():
        rid = seg_to_rid.get(str(seg.get("id") or ""))
        if not rid:
            continue
        pts = seg.get("polyline") or []
        if len(pts) == 1:
            p = pts[0]
            pt_grid[(int(math.floor(p[0] / 8.0)), int(math.floor(p[2] / 8.0)))].append(
                (rid, float(p[0]), float(p[1]), float(p[2]))
            )
            continue
        for i in range(len(pts) - 1):
            x0, y0, z0 = float(pts[i][0]), float(pts[i][1]), float(pts[i][2])
            x1, y1, z1 = float(pts[i + 1][0]), float(pts[i + 1][1]), float(pts[i + 1][2])
            d = math.hypot(x1 - x0, z1 - z0)
            steps = max(1, int(math.ceil(d / 4.0)))
            for s in range(steps + 1):
                t = s / steps
                px, py, pz = x0 + (x1 - x0) * t, y0 + (y1 - y0) * t, z0 + (z1 - z0) * t
                pt_grid[(int(math.floor(px / 8.0)), int(math.floor(pz / 8.0)))].append((rid, px, py, pz))

    def nearest_rid(x: float, y: float, z: float, edge_zh: str, max_d2: float) -> Optional[tuple[str, float]]:
        gx, gz = int(math.floor(x / 8.0)), int(math.floor(z / 8.0))
        best: Optional[tuple[str, float]] = None
        best_sc = 1e18
        for dx in (-1, 0, 1):
            for dz in (-1, 0, 1):
                for rid, px, py, pz in pt_grid.get((gx + dx, gz + dz), ()):
                    d2 = (px - x) ** 2 + (pz - z) ** 2 + ((py - y) * 2.0) ** 2
                    if d2 > max_d2:
                        continue
                    sc = d2 - (2.0 if edge_zh and rid_name.get(rid) == edge_zh else 0.0)
                    if sc < best_sc:
                        best_sc = sc
                        best = (rid, d2)
        return best

    # Compact arrays indexed by base edge index `i` (0..edge_cnt-1):
    #   kind[i]: 0 = base road edge (primary = p_ord[i]), 1 = stitched connector (ends = p_ord[i], s_ord[i])
    kind_arr: list[int] = []
    primary_arr: list[int] = []
    secondary_arr: list[int] = []

    base_cnt = 0
    stitched_cnt = 0
    unmatched_cnt = 0

    for edge in graph["edges"]:
        _eid, _u, _v, _len, _w, _fl, _arch, zh, _en, pt_cnt, pts_bytes = edge
        pts = struct.unpack(f">{pt_cnt * 3}f", pts_bytes)
        mid = pt_cnt // 2
        r_mid = nearest_rid(pts[mid * 3], pts[mid * 3 + 1], pts[mid * 3 + 2], zh, 9.0)
        r_u = nearest_rid(pts[0], pts[1], pts[2], zh, 16.0)
        r_v = nearest_rid(pts[-3], pts[-2], pts[-1], zh, 16.0)

        if r_mid and r_mid[1] <= 4.0:
            kind_arr.append(0)
            primary_arr.append(rid_to_ord[r_mid[0]])
            secondary_arr.append(0)
            base_cnt += 1
        elif r_u and r_v:
            kind_arr.append(1)
            primary_arr.append(rid_to_ord[r_u[0]])
            secondary_arr.append(rid_to_ord[r_v[0]])
            stitched_cnt += 1
        elif r_mid or r_u or r_v:
            pick = (r_mid or r_u or r_v)[0]  # type: ignore[index]
            kind_arr.append(1)
            primary_arr.append(rid_to_ord[pick])
            secondary_arr.append(0)
            stitched_cnt += 1
        else:
            kind_arr.append(1)
            primary_arr.append(0)
            secondary_arr.append(0)
            unmatched_cnt += 1

    payload = {
        "version": 1,
        "base_version_hash": graph["version_hash"],
        "edge_count": len(graph["edges"]),
        "rids": rid_list,
        "kind": kind_arr,
        "primary": primary_arr,
        "secondary": secondary_arr,
    }
    out_map_path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = out_map_path.with_suffix(out_map_path.suffix + ".tmp")
    raw_json = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    with gzip.open(tmp_path, "wb", compresslevel=6) as gz:
        gz.write(raw_json)
    os.replace(tmp_path, out_map_path)

    return {
        "base_version_hash": graph["version_hash"],
        "edge_count": len(graph["edges"]),
        "base_edges": base_cnt,
        "stitched_edges": stitched_cnt,
        "unmatched_edges": unmatched_cnt,
        "map_bytes": out_map_path.stat().st_size,
        "elapsed_sec": round(time.perf_counter() - t0, 2),
    }


def _resolve_overrides(
    roads: list[dict[str, Any]],
    overrides_path: Optional[Path],
) -> tuple[dict[str, dict[str, Any]], dict[str, Any]]:
    """Resolve manual road overrides by exact road_id + 25m 3D centroid fallback."""
    empty_stats = {
        "loaded": False,
        "renamed": 0,
        "hidden_corridors": 0,
        "hidden_segments": 0,
        "centroid_matched": 0,
    }
    if overrides_path is None or not overrides_path.is_file():
        return {}, empty_stats
    raw_txt = overrides_path.read_text(encoding="utf-8").strip()
    if not raw_txt:
        return {}, empty_stats
    doc = json.loads(raw_txt)
    entries = doc.get("overrides") if isinstance(doc, dict) and isinstance(doc.get("overrides"), dict) else doc
    if not isinstance(entries, dict) or not entries:
        return {}, empty_stats

    roads_by_id: dict[str, dict[str, Any]] = {}
    centroid_grid: dict[tuple[int, int], list[tuple[str, float, float, float]]] = collections.defaultdict(list)
    for rd in roads:
        rid = str(rd.get("road_id") or "")
        if not rid:
            continue
        roads_by_id[rid] = rd
        pts = rd.get("polyline") or []
        if pts:
            mid = pts[len(pts) // 2]
            cx, cy, cz = float(mid[0]), float(mid[1]), float(mid[2])
        else:
            bb = rd.get("bbox") or [0, 64, 0, 0, 64, 0]
            cx = 0.5 * (float(bb[0]) + float(bb[3]))
            cy = 0.5 * (float(bb[1]) + float(bb[4]))
            cz = 0.5 * (float(bb[2]) + float(bb[5]))
        centroid_grid[(int(math.floor(cx / 32.0)), int(math.floor(cz / 32.0)))].append((rid, cx, cy, cz))

    resolved: dict[str, dict[str, Any]] = {}
    centroid_matched = 0
    for key_id, ov in entries.items():
        if not isinstance(ov, dict):
            continue
        target_rid: Optional[str] = None
        if key_id in roads_by_id:
            target_rid = key_id
        else:
            cent = ov.get("centroid")
            if isinstance(cent, (list, tuple)) and len(cent) >= 3:
                ox, oy, oz = float(cent[0]), float(cent[1]), float(cent[2])
                gx, gz = int(math.floor(ox / 32.0)), int(math.floor(oz / 32.0))
                best_d2 = 25.0 * 25.0
                for dx in (-1, 0, 1):
                    for dz in (-1, 0, 1):
                        for cand_rid, rx, ry, rz in centroid_grid.get((gx + dx, gz + dz), ()):
                            if cand_rid in resolved:
                                continue
                            d2 = (rx - ox) ** 2 + (ry - oy) ** 2 + (rz - oz) ** 2
                            if d2 <= best_d2:
                                best_d2 = d2
                                target_rid = cand_rid
                if target_rid is not None:
                    centroid_matched += 1
        if target_rid is not None:
            resolved[target_rid] = ov

    renamed = 0
    hidden_corridors = 0
    hidden_segments = 0
    for rid, ov in resolved.items():
        if bool(ov.get("hidden")):
            hidden_corridors += 1
            hidden_segments += len(roads_by_id[rid].get("segment_ids") or ())
        else:
            renamed += 1

    stats = {
        "loaded": True,
        "renamed": renamed,
        "hidden_corridors": hidden_corridors,
        "hidden_segments": hidden_segments,
        "centroid_matched": centroid_matched,
    }
    return resolved, stats


def patch_nav_graph(
    base_graph_path: Path,
    edge_map_path: Path,
    named_path: Optional[Path],
    overrides_path: Optional[Path],
    out_path: Path,
    progress_cb: Any = None,
    roads_list: Optional[list[dict[str, Any]]] = None,
) -> dict[str, Any]:
    """Patch `base_graph_path` with `overrides_path` in < 1.5s and write `out_path` atomically."""
    t0 = time.perf_counter()

    def _prog(pct: int, stage: str) -> None:
        if callable(progress_cb):
            progress_cb(pct, stage)

    _prog(15, "正在读取基准导航图谱与路段索引…")
    graph = decode_frnv(base_graph_path)
    edge_map = json.loads(gzip.decompress(edge_map_path.read_bytes()).decode("utf-8"))
    if edge_map.get("base_version_hash") != graph["version_hash"] or edge_map.get("edge_count") != len(graph["edges"]):
        raise RuntimeError("路网索引与基准图谱版本不一致，无法快速合并")

    if roads_list is not None:
        roads = roads_list
    elif named_path is not None and named_path.is_file():
        named_doc = json.loads(named_path.read_text(encoding="utf-8"))
        roads = named_doc.get("roads") or []
    else:
        roads = []
    orig_zh_by_rid = {str(rd.get("road_id") or ""): (rd.get("name_zh") or "").strip() for rd in roads}

    _prog(32, "正在合并人工审定路名与移出记录…")
    resolved, override_stats = _resolve_overrides(roads, overrides_path)

    rids_dict: list[str] = edge_map["rids"]
    kind_arr: list[int] = edge_map["kind"]
    primary_arr: list[int] = edge_map["primary"]
    secondary_arr: list[int] = edge_map["secondary"]

    hidden_rids = {rid for rid, ov in resolved.items() if bool(ov.get("hidden"))}
    rename_rids = {rid: ov for rid, ov in resolved.items() if not bool(ov.get("hidden"))}

    # Validate rename strings upfront
    for rid, ov in rename_rids.items():
        if "heart lake" in str(ov.get("name_en") or "").lower():
            raise ValueError(f"Forbidden mistranslation for {rid}: 心湖 is strictly Sinwoo")

    nodes = graph["nodes"]
    base_edges = graph["edges"]
    exits = graph["exits"]
    routes = graph["routes"]
    tge_bytes: bytes = graph["tge_bytes"]

    # Fast exact copy when 0 overrides exist (guarantees 100% identical version_hash!)
    if not resolved:
        _prog(85, "当前无新增修改，正在校验并输出基准导航图谱…")
        out_path.parent.mkdir(parents=True, exist_ok=True)
        raw_base = base_graph_path.read_bytes()
        tmp_path = out_path.with_suffix(out_path.suffix + ".tmp")
        tmp_path.write_bytes(raw_base)
        os.replace(tmp_path, out_path)
        elapsed = time.perf_counter() - t0
        return {
            "mode": "fast_patch",
            "version_hash": graph["version_hash"],
            "file_sha256": hashlib.sha256(raw_base).hexdigest(),
            "nodes": len(nodes),
            "total_edges": len(base_edges),
            "exits": len(exits),
            "routes_total": len(routes),
            "tge0_hops": graph["tge_hops"],
            "overrides_applied": override_stats,
            "gzip_bytes": len(raw_base),
            "compile_sec": round(elapsed, 2),
            "output": str(out_path),
        }

    # Pass 1: filter hidden base edges & track nodes that still have surviving base edges
    _prog(50, "正在更新路段名称并移除已隐藏路段…")
    surviving_base_nodes: set[int] = set()
    keep_mask = [True] * len(base_edges)

    if hidden_rids:
        for i, e in enumerate(base_edges):
            if kind_arr[i] == 0:
                prid = rids_dict[primary_arr[i]]
                if prid in hidden_rids:
                    keep_mask[i] = False
                else:
                    surviving_base_nodes.add(e[1])
                    surviving_base_nodes.add(e[2])
        # Drop stitched connectors attached to removed corridors whose endpoint lost its base support
        for i, e in enumerate(base_edges):
            if kind_arr[i] == 1:
                p_rid = rids_dict[primary_arr[i]]
                s_rid = rids_dict[secondary_arr[i]]
                u_n, v_n = e[1], e[2]
                p_hid = bool(p_rid and p_rid in hidden_rids)
                s_hid = bool(s_rid and s_rid in hidden_rids)
                if (p_hid and s_hid) or (p_hid and not s_rid):
                    keep_mask[i] = False
                elif (p_hid or s_hid) and (u_n not in surviving_base_nodes or v_n not in surviving_base_nodes):
                    keep_mask[i] = False

    # Pass 2: build patched edge list with renames applied
    patched_edges: list[tuple] = []
    hidden_edge_count = 0
    for i, e in enumerate(base_edges):
        if not keep_mask[i]:
            hidden_edge_count += 1
            continue
        eid, u, v, length_m, width_m, flags, arch, name_zh, name_en, pt_cnt, pts_bytes = e
        p_rid = rids_dict[primary_arr[i]]
        s_rid = rids_dict[secondary_arr[i]]

        chosen_ov: Optional[dict[str, Any]] = None
        if kind_arr[i] == 0:
            chosen_ov = rename_rids.get(p_rid)
        else:
            # Stitched connector: match renamed corridor if edge carried that corridor's original name or primary endpoint
            ov_p = rename_rids.get(p_rid)
            ov_s = rename_rids.get(s_rid)
            if ov_p is not None and (not name_zh or orig_zh_by_rid.get(p_rid) == name_zh or ov_s is None):
                chosen_ov = ov_p
            elif ov_s is not None and (not name_zh or orig_zh_by_rid.get(s_rid) == name_zh):
                chosen_ov = ov_s

        if chosen_ov is not None:
            if "name_zh" in chosen_ov and chosen_ov["name_zh"] is not None:
                name_zh = str(chosen_ov["name_zh"]).strip()
            if "name_en" in chosen_ov and chosen_ov["name_en"] is not None:
                name_en = str(chosen_ov["name_en"]).strip()
            flags = flags & ~(1 << 4)  # Clear PROPOSED bit once manually verified

        patched_edges.append((
            len(patched_edges), u, v, length_m, width_m, flags, arch, name_zh, name_en, pt_cnt, pts_bytes
        ))

    # Pass 3: If any edges were hidden, compact orphan nodes and re-snap affected StationExits
    _prog(68, "正在清理孤立节点并校验车站出入口衔接…")
    patched_nodes = nodes
    patched_exits = exits
    if hidden_edge_count > 0:
        used_nodes: set[int] = set()
        for e in patched_edges:
            used_nodes.add(e[1])
            used_nodes.add(e[2])

        old_to_new: dict[int, int] = {}
        compact_nodes: list[tuple] = []
        for nid, nx, ny, nz, nlyr in nodes:
            if nid in used_nodes:
                new_id = len(compact_nodes)
                old_to_new[nid] = new_id
                compact_nodes.append((new_id, nx, ny, nz, nlyr))

        patched_nodes = compact_nodes
        patched_edges = [
            (idx_e, old_to_new[e[1]], old_to_new[e[2]], *e[3:])
            for idx_e, e in enumerate(patched_edges)
        ]

        # Re-snap exits whose old node disappeared or whose component fell below 20 nodes
        uf = _UnionFind(len(patched_nodes))
        for e in patched_edges:
            pass_ord = e[5] & 0x03
            if pass_ord != 3:
                uf.union(e[1], e[2])
        comp_sz = collections.Counter(uf.find(i) for i in range(len(patched_nodes)))

        node_grid64: dict[tuple[int, int], list[int]] = collections.defaultdict(list)
        for nid, nx, ny, nz, _ in patched_nodes:
            node_grid64[(int(math.floor(nx / 64.0)), int(math.floor(nz / 64.0)))].append(nid)

        def snap_node_3d(x: float, y: float, z: float) -> tuple[int, float]:
            cx, cz = int(math.floor(x / 64.0)), int(math.floor(z / 64.0))
            best_conn_id, best_conn_sc, best_conn_d = -1, 1e18, 9999.0
            best_any_id, best_any_sc, best_any_d = -1, 1e18, 9999.0
            for ring in range(0, 6):
                for gx in range(cx - ring, cx + ring + 1):
                    for gz in range(cz - ring, cz + ring + 1):
                        if ring > 0 and (cx - ring < gx < cx + ring) and (cz - ring < gz < cz + ring):
                            continue
                        for nid in node_grid64.get((gx, gz), ()):
                            _, nx, ny, nz, _ = patched_nodes[nid]
                            d2 = math.hypot(nx - x, nz - z)
                            dy = abs(ny - y)
                            sc = d2 + (dy * 0.45 if dy <= 8.0 else dy * 2.2)
                            d3 = math.sqrt(d2 * d2 + dy * dy)
                            if comp_sz[uf.find(nid)] >= 20 and sc < best_conn_sc:
                                best_conn_sc, best_conn_id, best_conn_d = sc, nid, d3
                            if sc < best_any_sc:
                                best_any_sc, best_any_id, best_any_d = sc, nid, d3
                if best_conn_id >= 0 and best_conn_sc < max(1.0, ring * 64.0):
                    break
            if best_conn_id >= 0 and best_conn_sc <= 120.0:
                return best_conn_id, best_conn_d
            if best_conn_id >= 0 and best_conn_sc < best_any_sc + 60.0:
                return best_conn_id, best_conn_d
            return best_any_id, best_any_d

        new_exits: list[tuple] = []
        for ex in exits:
            ex_id, sid, st_zh, st_en, code, ex_x, ex_y, ex_z, old_snid, sdist, fc_ord, hint = ex
            mapped = old_to_new.get(old_snid)
            if mapped is not None and comp_sz[uf.find(mapped)] >= 20:
                new_exits.append((ex_id, sid, st_zh, st_en, code, ex_x, ex_y, ex_z, mapped, sdist, fc_ord, hint))
            elif patched_nodes:
                nsnid, nsdist = snap_node_3d(ex_x, ex_y, ex_z)
                new_exits.append((ex_id, sid, st_zh, st_en, code, ex_x, ex_y, ex_z, nsnid, float(nsdist), fc_ord, hint))
            else:
                new_exits.append((ex_id, sid, st_zh, st_en, code, ex_x, ex_y, ex_z, -1, 9999.0, fc_ord, hint))
        patched_exits = new_exits

    # Pass 4: Serialize FRNV v1 payload + trailing TGE0
    _prog(84, "正在打包导航图谱并校验数据完整性…")
    pool = _StringPool()
    for e in patched_edges:
        pool.intern(e[6])
        pool.intern(e[7])
        pool.intern(e[8])
    for ex in patched_exits:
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

    for s_item in pool.items:
        if "heart lake" in s_item.lower():
            raise ValueError(f"Forbidden mistranslation in StringPool: {s_item!r} (心湖 is strictly Sinwoo)")

    body = io.BytesIO()
    body.write(struct.pack(">I", len(pool.items)))
    for s in pool.items:
        _write_java_utf(body, s)

    body.write(struct.pack(">I", len(patched_nodes)))
    pack_node = struct.Struct(">ifffB").pack
    for nid, nx, ny, nz, nlyr in patched_nodes:
        body.write(pack_node(nid, nx, ny, nz, nlyr))

    body.write(struct.pack(">I", len(patched_edges)))
    pack_edge = struct.Struct(">iiiffBiiiH").pack
    for eid, u, v, length_m, width_m, flags, arch, name_zh, name_en, pt_cnt, pts_bytes in patched_edges:
        body.write(pack_edge(
            eid, u, v, length_m, width_m, flags,
            pool.intern(arch), pool.intern(name_zh), pool.intern(name_en), pt_cnt,
        ))
        body.write(pts_bytes)

    body.write(struct.pack(">I", len(patched_exits)))
    pack_exit = struct.Struct(">iqiiifffifBi").pack
    for ex_id, sid, st_zh, st_en, code, ex_x, ex_y, ex_z, snid, sdist, fc_ord, hint in patched_exits:
        body.write(pack_exit(
            ex_id, sid, pool.intern(st_zh), pool.intern(st_en), pool.intern(code),
            ex_x, ex_y, ex_z, snid, sdist, fc_ord, pool.intern(hint),
        ))

    body.write(struct.pack(">I", len(routes)))
    pack_rt = struct.Struct(">qiiBiffH").pack
    pack_stp = struct.Struct(">qiqiffff").pack
    for rid, r_zh, r_en, mode_ord, color_rgb, cruise_mps, headway_sec, stops in routes:
        body.write(pack_rt(
            rid, pool.intern(r_zh), pool.intern(r_en),
            mode_ord, color_rgb, cruise_mps, headway_sec, len(stops),
        ))
        for pid, pname, st_id, st_zh, px, py, pz, dwell in stops:
            body.write(pack_stp(pid, pool.intern(pname), st_id, pool.intern(st_zh), px, py, pz, dwell))

    body_bytes = body.getvalue()
    version_hash = hashlib.sha256(body_bytes + tge_bytes).hexdigest()[:16]

    header = io.BytesIO()
    header.write(struct.pack(">II", MAGIC, VERSION))
    _write_java_utf(header, version_hash)
    full_raw = header.getvalue() + body_bytes + tge_bytes

    out_path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = out_path.with_suffix(out_path.suffix + ".tmp")
    with gzip.open(tmp_path, "wb", compresslevel=6) as gz:
        gz.write(full_raw)
    os.replace(tmp_path, out_path)

    gz_bytes = out_path.read_bytes()
    elapsed = time.perf_counter() - t0
    return {
        "mode": "fast_patch",
        "version_hash": version_hash,
        "file_sha256": hashlib.sha256(gz_bytes).hexdigest(),
        "nodes": len(patched_nodes),
        "total_edges": len(patched_edges),
        "hidden_edges": hidden_edge_count,
        "exits": len(patched_exits),
        "routes_total": len(routes),
        "tge0_hops": graph["tge_hops"],
        "strings": len(pool.items),
        "overrides_applied": override_stats,
        "raw_bytes": len(full_raw),
        "gzip_bytes": len(gz_bytes),
        "compile_sec": round(elapsed, 2),
        "output": str(out_path),
    }


def main(argv: Optional[list[str]] = None) -> int:
    args = list(sys.argv[1:] if argv is None else argv)
    if len(args) >= 5 and args[0] == "build-map":
        res = build_edge_map(Path(args[1]), Path(args[2]), Path(args[3]), Path(args[4]))
        print(json.dumps(res, ensure_ascii=False, indent=2))
        return 0
    if len(args) >= 6 and args[0] == "patch":
        ov = Path(args[4]) if args[4] and args[4] != "-" else None
        res = patch_nav_graph(Path(args[1]), Path(args[2]), Path(args[3]), ov, Path(args[5]))
        print(json.dumps(res, ensure_ascii=False, indent=2))
        return 0
    sys.stderr.write(
        "Usage:\n"
        "  fast_patch_nav_graph.py build-map <base.bin.gz> <road_network_named.json> <roads_raw.json> <out_edge_map.json.gz>\n"
        "  fast_patch_nav_graph.py patch <base.bin.gz> <edge_map.json.gz> <road_network_named.json> <overrides.json|-> <out.bin.gz>\n"
    )
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
