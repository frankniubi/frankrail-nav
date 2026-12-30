#!/usr/bin/env python3
"""
P1.1 Real Curved MTR 4.0.5 Rail-Track Geometry Tracer for `TGE0`.

Traces directed platform-to-platform rail polylines across all 303 transit routes in
`transit_exits.json` using live directed MTR rail splines (`_mtr_directed_rails_platforms.json`)
and exact 3D `RailMath`, validates against depot/ring-loop outliers (e.g. >4.2x straight-line
HSR detours), clips endpoints cleanly to platform midpoints, and simplifies with 0.75 m 3D RDP.

Writes:
  - `work/nav_recon/roads/_tge0_rail_hops.json` (consumed directly by `compile_nav_graph.py`)
"""
from __future__ import annotations

import collections
import heapq
import json
import math
import sys
import time
from pathlib import Path
from typing import Any, Dict, List, Optional, Set, Tuple

import numpy as np

HERE = Path(__file__).resolve().parent
RECON = HERE.parent
ROOT = RECON.parents[1]
HSR_DIR = ROOT / "frankrailai/work/hsr"
if str(HSR_DIR) not in sys.path:
    sys.path.insert(0, str(HSR_DIR))
from railmath import DEG, RailMath  # type: ignore  # noqa: E402

DIRECTED_RAILS_PATH = HERE / "_mtr_directed_rails_platforms.json"
TRANSIT_PATH = RECON / "signs_transit/transit_exits.json"
OUT_TGE0_JSON = HERE / "_tge0_rail_hops.json"

Node3D = Tuple[int, int, int]


def rdp_3d_float(pts: List[Tuple[float, float, float]], eps: float = 0.75) -> List[Tuple[float, float, float]]:
    if len(pts) <= 2:
        return [(round(p[0], 2), round(p[1], 2), round(p[2], 2)) for p in pts]

    # Deduplicate consecutive near-identical points (< 0.05m)
    clean = [pts[0]]
    for p in pts[1:]:
        if math.dist(p, clean[-1]) >= 0.05:
            clean.append(p)
    if len(clean) < 2:
        clean.append(pts[-1])
    pts = clean
    if len(pts) <= 2:
        return [(round(p[0], 2), round(p[1], 2), round(p[2], 2)) for p in pts]

    eps2 = eps * eps
    keep = [False] * len(pts)
    keep[0] = True
    keep[-1] = True
    stack = [(0, len(pts) - 1)]

    while stack:
        i0, i1 = stack.pop()
        if i1 - i0 <= 1:
            continue
        x0, y0, z0 = pts[i0]
        x1, y1, z1 = pts[i1]
        dx, dy, dz = x1 - x0, y1 - y0, z1 - z0
        l2 = dx * dx + dy * dy + dz * dz
        best_d2 = -1.0
        best_k = -1
        for k in range(i0 + 1, i1):
            xk, yk, zk = pts[k]
            if l2 < 1e-9:
                d2 = (xk - x0) ** 2 + (yk - y0) ** 2 + (zk - z0) ** 2
            else:
                t = max(0.0, min(1.0, ((xk - x0) * dx + (yk - y0) * dy + (zk - z0) * dz) / l2))
                px, py, pz = x0 + t * dx, y0 + t * dy, z0 + t * dz
                d2 = (xk - px) ** 2 + (yk - py) ** 2 + (zk - pz) ** 2
            if d2 > best_d2:
                best_d2 = d2
                best_k = k
        if best_d2 > eps2 and best_k != -1:
            keep[best_k] = True
            stack.append((i0, best_k))
            stack.append((best_k, i1))

    return [(round(pts[i][0], 2), round(pts[i][1], 2), round(pts[i][2], 2)) for i, k in enumerate(keep) if k]


def sample_rail_curve(
    p1: Node3D, a1: str, p2: Node3D, a2: str, shape: str, vr: float, step: float = 2.0
) -> Tuple[List[Tuple[float, float, float]], float]:
    x1, y1, z1 = p1
    x2, y2, z2 = p2
    pts: List[Tuple[float, float, float]] = []
    if a1 in DEG and a2 in DEG and (x1 != x2 or z1 != z2):
        try:
            rm = RailMath(p1, a1, p2, a2, shape=shape, vr=float(vr or 0.0))
            if rm.valid and rm.length() < 12000:
                pts = rm.samples(step=step)
        except Exception:
            pts = []
    if not pts:
        dist = max(0.5, math.dist(p1, p2))
        ns = max(1, int(math.ceil(dist / step)))
        pts = [(x1 + (x2 - x1) * i / ns, y1 + (y2 - y1) * i / ns, z1 + (z2 - z1) * i / ns) for i in range(ns + 1)]
    else:
        # Ensure exact node endpoints
        if math.dist(pts[0], p1) > 0.05:
            pts = [(float(x1), float(y1), float(z1))] + pts
        else:
            pts[0] = (float(x1), float(y1), float(z1))
        if math.dist(pts[-1], p2) > 0.05:
            pts = pts + [(float(x2), float(y2), float(z2))]
        else:
            pts[-1] = (float(x2), float(y2), float(z2))

    arc = sum(math.dist(pts[i], pts[i + 1]) for i in range(len(pts) - 1))
    return pts, max(0.5, arc)


def angle_diff_deg(h1: float, h2: float) -> float:
    d = abs(h1 - h2) % 360.0
    return 360.0 - d if d > 180.0 else d


def heading_xz(p_from: Tuple[float, float, float], p_to: Tuple[float, float, float]) -> Optional[float]:
    dx = p_to[0] - p_from[0]
    dz = p_to[2] - p_from[2]
    if dx * dx + dz * dz < 1e-4:
        return None
    return math.degrees(math.atan2(dz, dx)) % 360.0


def main() -> None:
    t0 = time.time()
    mp_data = json.loads(DIRECTED_RAILS_PATH.read_text(encoding="utf-8"))
    tr_data = json.loads(TRANSIT_PATH.read_text(encoding="utf-8"))

    # Map platformId -> {p1, p2, mid, mode}
    plat_nodes: Dict[int, Dict[str, Any]] = {}
    for pl in mp_data["platforms"]:
        pid = int(pl["id"])
        p1: Node3D = (int(pl["p1"][0]), int(pl["p1"][1]), int(pl["p1"][2]))
        p2: Node3D = (int(pl["p2"][0]), int(pl["p2"][1]), int(pl["p2"][2]))
        mid = ((p1[0] + p2[0]) * 0.5, (p1[1] + p2[1]) * 0.5, (p1[2] + p2[2]) * 0.5)
        plat_nodes[pid] = {"p1": p1, "p2": p2, "mid": mid, "mode": pl["mode"]}

    # Also build fallback stop-coord map from transit_exits.json stations
    for st in tr_data.get("stations", []):
        for p in st.get("platforms", []):
            pid = int(p["platform_id"])
            if pid not in plat_nodes:
                c: Node3D = (int(round(p["x"])), int(round(p["y"])), int(round(p["z"])))
                plat_nodes[pid] = {"p1": c, "p2": c, "mid": (float(p["x"]), float(p["y"]), float(p["z"])), "mode": "TRAIN"}

    # Pre-sample all non-airplane rails and build directed + undirected adjacency lists
    # Edge entry: (to_node, arc_len, penalty_cost, pts_tuple, in_heading, out_heading, is_inv, is_plat)
    adj_dir: Dict[Node3D, List[Tuple]] = collections.defaultdict(list)
    adj_undir: Dict[Node3D, List[Tuple]] = collections.defaultdict(list)
    plat_edge_pts: Dict[Tuple[Node3D, Node3D], List[Tuple[float, float, float]]] = {}

    for r in mp_data["rails"]:
        x1, y1, z1, a1, x2, y2, z2, a2, shape, vr, mode, is_inv, sp1, sp2, is_plat, is_sid = r
        if mode == "AIRPLANE":
            continue
        p1 = (int(x1), int(y1), int(z1))
        p2 = (int(x2), int(y2), int(z2))
        if p1 == p2:
            continue
        pts_fwd, arc = sample_rail_curve(p1, a1, p2, a2, shape, vr, step=2.0)
        pts_rev = list(reversed(pts_fwd))

        if is_plat:
            plat_edge_pts[(p1, p2)] = pts_fwd
            plat_edge_pts[(p2, p1)] = pts_rev

        sid_pen = 6500.0 if is_sid else 0.0
        h_fwd_start = heading_xz(pts_fwd[0], pts_fwd[min(2, len(pts_fwd) - 1)])
        h_fwd_end = heading_xz(pts_fwd[max(0, len(pts_fwd) - 3)], pts_fwd[-1])
        h_rev_start = heading_xz(pts_rev[0], pts_rev[min(2, len(pts_rev) - 1)])
        h_rev_end = heading_xz(pts_rev[max(0, len(pts_rev) - 3)], pts_rev[-1])

        e_fwd = (p2, arc, arc + sid_pen, pts_fwd, h_fwd_start, h_fwd_end, bool(is_inv), bool(is_plat))
        e_rev = (p1, arc, arc + sid_pen, pts_rev, h_rev_start, h_rev_end, bool(is_inv), bool(is_plat))

        adj_undir[p1].append(e_fwd)
        adj_undir[p2].append(e_rev)
        if sp1 > 0 or (sp1 == 0 and sp2 == 0):
            adj_dir[p1].append(e_fwd)
        if sp2 > 0 or (sp1 == 0 and sp2 == 0):
            adj_dir[p2].append(e_rev)

    # Collect all unique (fromPid, toPid) hops across all 303 transit routes
    hop_modes: Dict[Tuple[int, int], Set[str]] = collections.defaultdict(set)
    for rt in tr_data.get("routes", []):
        nmode = str(rt.get("nav_mode", "metro"))
        stops = rt.get("stops", [])
        for i in range(len(stops) - 1):
            p_a = int(stops[i]["platform_id"])
            p_b = int(stops[i + 1]["platform_id"])
            if p_a != p_b:
                hop_modes[(p_a, p_b)].add(nmode)

    print(f"[tge0] Tracing {len(hop_modes)} unique directed platform-to-platform hops across {len(mp_data['rails'])} rails...", flush=True)

    def trace_hop(from_pid: int, to_pid: int, graph_adj: Dict[Node3D, List[Tuple]], max_cost: float) -> Optional[Tuple[List[Tuple[float, float, float]], float, bool]]:
        pf = plat_nodes.get(from_pid)
        pt = plat_nodes.get(to_pid)
        if not pf or not pt:
            return None
        starts = {pf["p1"], pf["p2"]}
        goals = {pt["p1"], pt["p2"]}
        goal_mid = pt["mid"]

        # State: (node, quantized_arrival_dir_or_None)
        # Keep light heading-aware state so trains don't bounce/hairpin at mid-line switches!
        pq: List[Tuple[float, float, int, Node3D, Optional[int]]] = []
        best_g: Dict[Tuple[Node3D, Optional[int]], float] = {}
        parent: Dict[Tuple[Node3D, Optional[int]], Tuple[Optional[Tuple[Node3D, Optional[int]]], List[Tuple[float, float, float]], bool]] = {}
        tie = 0

        for sn in starts:
            if sn not in graph_adj:
                continue
            h0 = math.dist(sn, goal_mid)
            st0 = (sn, None)
            best_g[st0] = 0.0
            parent[st0] = (None, [], False)
            tie += 1
            heapq.heappush(pq, (h0, 0.0, tie, sn, None))

        goal_state = None
        while pq:
            f_est, g_cost, _, cur, arr_sector = heapq.heappop(pq)
            st_cur = (cur, arr_sector)
            if g_cost > best_g.get(st_cur, 1e18):
                continue
            if cur in goals and g_cost > 0.0:
                goal_state = st_cur
                break
            if f_est > max_cost:
                break

            arr_deg = (arr_sector * 45.0) if arr_sector is not None else None
            for (nxt, arc, step_cost, e_pts, h_start, h_end, is_inv, is_plat) in graph_adj.get(cur, ()):
                # Avoid traversing across fromPlatform itself if starting from one end, except turnbacks; fine either way, we clip!
                turn_pen = 0.0
                if arr_deg is not None and h_start is not None:
                    ad = angle_diff_deg(arr_deg, h_start)
                    if ad > 115.0:
                        # Hairpin mid-line reversal penalty (allowed only at platform turnbacks if strictly needed)
                        turn_pen = 650.0 if cur not in starts else 80.0
                ng = g_cost + step_cost + turn_pen
                if ng > max_cost:
                    continue
                nxt_sector = (int(round(h_end / 45.0)) % 8) if h_end is not None else arr_sector
                st_nxt = (nxt, nxt_sector)
                if ng < best_g.get(st_nxt, 1e18):
                    best_g[st_nxt] = ng
                    parent[st_nxt] = (st_cur, e_pts, is_inv)
                    tie += 1
                    h_rem = 0.0 if nxt in goals else math.dist(nxt, goal_mid) * 0.98
                    heapq.heappush(pq, (ng + h_rem, ng, tie, nxt, nxt_sector))

        if goal_state is None:
            return None

        # Reconstruct path
        segs_rev: List[List[Tuple[float, float, float]]] = []
        any_inv = False
        cur_s: Optional[Tuple[Node3D, Optional[int]]] = goal_state
        while cur_s is not None:
            prev_s, e_pts, is_inv = parent[cur_s]
            if e_pts:
                segs_rev.append(e_pts)
                if is_inv:
                    any_inv = True
            cur_s = prev_s
        segs = list(reversed(segs_rev))

        # Drop redundant leading traversal of fromPlatform's own edge or trailing traversal of toPlatform's own edge
        if len(segs) >= 2:
            s0_start = (int(round(segs[0][0][0])), int(round(segs[0][0][1])), int(round(segs[0][0][2])))
            s0_end = (int(round(segs[0][-1][0])), int(round(segs[0][-1][1])), int(round(segs[0][-1][2])))
            if s0_start in starts and s0_end in starts:
                segs = segs[1:]
        if len(segs) >= 2:
            sl_start = (int(round(segs[-1][0][0])), int(round(segs[-1][0][1])), int(round(segs[-1][0][2])))
            sl_end = (int(round(segs[-1][-1][0])), int(round(segs[-1][-1][1])), int(round(segs[-1][-1][2])))
            if sl_start in goals and sl_end in goals:
                segs = segs[:-1]

        full_pts: List[Tuple[float, float, float]] = [pf["mid"]]
        for s_pts in segs:
            full_pts.extend(s_pts)
        full_pts.append(pt["mid"])

        true_arc = sum(math.dist(full_pts[i], full_pts[i + 1]) for i in range(len(full_pts) - 1))
        return full_pts, true_arc, any_inv

    records = []
    traced_cnt = 0
    traced_undir_cnt = 0
    airplane_fallback_cnt = 0
    outlier_rejected_cnt = 0
    untraced_non_air_cnt = 0
    total_pts = 0

    for (from_pid, to_pid), modes in sorted(hop_modes.items()):
        pf = plat_nodes.get(from_pid)
        pt = plat_nodes.get(to_pid)
        m1 = pf["mid"] if pf else (0.0, 64.0, 0.0)
        m2 = pt["mid"] if pt else (0.0, 64.0, 0.0)
        d_straight = math.dist(m1, m2)

        if modes == {"airplane"}:
            airplane_fallback_cnt += 1
            records.append({
                "from_pid": from_pid,
                "to_pid": to_pid,
                "flags": 0x02,  # bit1 = dashed/airplane/fallback, bit0 = 0 (untraced)
                "arc_m": round(d_straight, 1),
                "pts": [[round(m1[0], 2), round(m1[1], 2), round(m1[2], 2)],
                        [round(m2[0], 2), round(m2[1], 2), round(m2[2], 2)]],
            })
            total_pts += 2
            continue

        # Reasonable max track detour ceiling (blocks 10.8 km ring-loop HSR outliers on 400m station pairs!)
        max_arc_allowed = min(26000.0, max(4.2 * d_straight + 650.0, d_straight + 3200.0))
        max_search_cost = max_arc_allowed + 1400.0

        res = trace_hop(from_pid, to_pid, adj_dir, max_search_cost)
        used_undir = False
        if res is None or res[1] > max_arc_allowed:
            res_u = trace_hop(from_pid, to_pid, adj_undir, max_search_cost)
            if res_u is not None and res_u[1] <= max_arc_allowed:
                res = res_u
                used_undir = True

        if res is not None and res[1] <= max_arc_allowed:
            raw_pts, arc_m, is_inv = res
            simp = rdp_3d_float(raw_pts, eps=0.75)
            fl = 0x01 | (0x04 if (is_inv or "bus" in modes) else 0x00)
            records.append({
                "from_pid": from_pid,
                "to_pid": to_pid,
                "flags": fl,
                "arc_m": round(arc_m, 1),
                "pts": [[p[0], p[1], p[2]] for p in simp],
            })
            traced_cnt += 1
            if used_undir:
                traced_undir_cnt += 1
            total_pts += len(simp)
        else:
            if res is not None and res[1] > max_arc_allowed:
                outlier_rejected_cnt += 1
            else:
                untraced_non_air_cnt += 1
            records.append({
                "from_pid": from_pid,
                "to_pid": to_pid,
                "flags": 0x02,  # untraced fallback (dashed)
                "arc_m": round(d_straight, 1),
                "pts": [[round(m1[0], 2), round(m1[1], 2), round(m1[2], 2)],
                        [round(m2[0], 2), round(m2[1], 2), round(m2[2], 2)]],
            })
            total_pts += 2

    raw_est_bytes = 12 + len(records) * 19 + total_pts * 12
    summary = {
        "total_hops": len(records),
        "traced_rail_hops": traced_cnt,
        "traced_via_undirected_fallback": traced_undir_cnt,
        "airplane_fallback_hops": airplane_fallback_cnt,
        "outlier_rejected_hops": outlier_rejected_cnt,
        "untraced_non_air_hops": untraced_non_air_cnt,
        "total_simplified_points_075m": total_pts,
        "estimated_uncompressed_tge0_bytes": raw_est_bytes,
        "elapsed_sec": round(time.time() - t0, 2),
    }
    OUT_TGE0_JSON.write_text(json.dumps({"summary": summary, "hops": records}), encoding="utf-8")
    print("[tge0] DONE:", json.dumps(summary, indent=2), flush=True)


if __name__ == "__main__":
    main()
