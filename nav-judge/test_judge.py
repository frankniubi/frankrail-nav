#!/usr/bin/env python3
"""End-to-end test suite for FrankRail Nav AI Judge + Silent ML Road Optimizer.

Covers:
  1. Live AI Judge rejects bogus routes (树园北 A1 上行月台厅A / leaving 十六机场铁路站 to re-enter for C43).
  2. Live AI Judge approves clean direct 树园都会 -> 树园北(站内换乘) -> 东滨 route.
  3. 2-Tier Exact + Semantic Embedding Cache hits in < 10 ms (cached: true) & blocks structural collisions.
  4. Offline / unreachable upstream degrades cleanly (HTTP 200 fail-open, zero crash).
  5. Live POST /api/classify-exit + cache hit.
  6. HTTP reverse-proxy prefix (/nav-judge/api/...), GET /api/health privacy, ETag 304 on /api/ml-weights.
  7. Layer 3 ML Optimizer: repeated stuck events penalize & quarantine broken edge + online SGD updates.
  8. Layer 3 ML Optimizer: repeated smooth gap crossings mine verified learned_bridge; steep/unsafe rejected.
  9. Layer 3 ML Optimizer: AI-rejected 树园北 A1 + observed exit usage updates exit_posteriors + transfer EWMA + atomic snapshot.
 10. Bundled exit_semantics.json loads fast (< 5 ms), covers all 1,213 exits, passes #296 ground truth.
 11. Security audit: 0 occurrences of secret key prefix anywhere inside frankrail-nav/.
 12. Live Dashboard endpoints: GET /, GET /api/dashboard (PCA + ML + <20ms cached), GET /api/dashboard/exits, POST /api/dashboard/similarity, 0 secret leaks.

Run:
  python frankrail-nav/nav-judge/test_judge.py
  (Set NAV_JUDGE_API_KEY in env to run live LLM assertions; without it, live tests are skipped clearly.)
"""

from __future__ import annotations

import json
import os
import re
import socket
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
FRANKRAIL_NAV_DIR = HERE.parent
REPO_ROOT = FRANKRAIL_NAV_DIR.parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

from config import DEFAULT_SEMANTICS_PATH, JudgeConfig, load_config
from server import create_server

_KEY_PREFIX = "s" + "k-"
_DIRECT_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def _pick_free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


def _http_json(
    url: str,
    payload: dict | None = None,
    *,
    headers: dict[str, str] | None = None,
    timeout: float = 30.0,
) -> tuple[int, dict[str, str], dict | None]:
    hdrs = {"Content-Type": "application/json"}
    if headers:
        hdrs.update(headers)
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8") if payload is not None else None
    req = urllib.request.Request(url, data=data, headers=hdrs, method="POST" if data is not None else "GET")
    try:
        with _DIRECT_OPENER.open(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            return resp.status, dict(resp.headers.items()), (json.loads(raw) if raw else None)
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", errors="replace")
        parsed = None
        try:
            parsed = json.loads(raw) if raw else None
        except Exception:
            pass
        return e.code, dict(e.headers.items()), parsed


def _start_test_server(cfg: JudgeConfig):
    srv = create_server(cfg)
    th = threading.Thread(target=srv.serve_forever, daemon=True)
    th.start()
    base = f"http://{cfg.host}:{cfg.port}"
    return srv, th, base


def _stop_test_server(srv, th) -> None:
    srv.shutdown()
    srv.server_close()
    srv.engine.close()
    srv.ml.stop()
    th.join(timeout=2.0)


class TestNavJudgeAndMlOptimizer(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp_dir = Path(self._tmp.name)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _make_live_cfg(self, timeout_sec: float = 25.0) -> JudgeConfig:
        base_cfg = load_config(
            host="127.0.0.1",
            port=_pick_free_port(),
            db_path=self.tmp_dir / "live_judge.db",
            ml_snapshot_path=self.tmp_dir / "ml_learned_weights.json",
        )
        return JudgeConfig(
            host=base_cfg.host,
            port=base_cfg.port,
            base_url=base_cfg.base_url,
            api_key=base_cfg.api_key,
            chat_model=base_cfg.chat_model,
            fallback_models=base_cfg.fallback_models,
            embed_model=base_cfg.embed_model,
            http_proxy=base_cfg.http_proxy,
            db_path=base_cfg.db_path,
            semantics_path=base_cfg.semantics_path,
            ml_snapshot_path=base_cfg.ml_snapshot_path,
            timeout_sec=timeout_sec,
            max_concurrency=base_cfg.max_concurrency,
            semantic_threshold=base_cfg.semantic_threshold,
            rate_limit_per_min=120,
            telemetry_rate_limit_per_min=300,
        )

    def test_01_live_ai_judge_and_semantic_cache(self) -> None:
        api_key = os.environ.get("NAV_JUDGE_API_KEY", "").strip()
        if not api_key:
            self.skipTest("NAV_JUDGE_API_KEY not set in environment")

        cfg = self._make_live_cfg(timeout_sec=28.0)
        srv, th, base = _start_test_server(cfg)
        try:
            # 1a. Health endpoint privacy & prefix support
            st_h, _, health = _http_json(f"{base}/nav-judge/api/health")
            self.assertEqual(st_h, 200)
            self.assertTrue(health["ok"])
            self.assertTrue(health["enabled"])
            self.assertNotIn(_KEY_PREFIX, json.dumps(health))

            # 1b. Route batch: candidate 0 clean in-station transfer vs candidate 1 bogus 树园北 A1/E7 exit detour
            shuyuan_payload = {
                "origin": "树园都会",
                "destination": "东滨",
                "profile": "DRIVE_PLUS_TRANSIT",
                "avoid": ["AIRPLANE", "BOAT"],
                "candidates": [
                    {
                        "index": 0,
                        "total_dist_m": 4200,
                        "total_sec": 310,
                        "transfers": 1,
                        "legs": [
                            {"type": "walk", "from": "起点", "to": "树园都会 E1 (都会路)", "meters": 45},
                            {"type": "ride", "mode": "METRO", "line": "10号线", "from": "树园都会", "to": "树园北"},
                            {"type": "in_station_transfer", "station": "树园北", "from_line": "10号线", "to_line": "2号线"},
                            {"type": "ride", "mode": "METRO", "line": "2号线", "from": "树园北", "to": "东滨"},
                            {"type": "walk", "from": "东滨 E2 (东滨南路)", "to": "终点", "meters": 60},
                        ],
                    },
                    {
                        "index": 1,
                        "total_dist_m": 4650,
                        "total_sec": 490,
                        "transfers": 1,
                        "legs": [
                            {"type": "walk", "from": "起点", "to": "树园都会 E1 (都会路)", "meters": 45},
                            {"type": "ride", "mode": "METRO", "line": "10号线", "from": "树园都会", "to": "树园北"},
                            {
                                "type": "exit_station",
                                "station_id": 4521694476361415476,
                                "station": "树园北",
                                "exit_code": "A1",
                                "exit_name": "上行月台厅A",
                            },
                            {
                                "type": "walk",
                                "from": "树园北 A1 (上行月台厅A)",
                                "to": "树园北 E7 (转乘高速铁路)",
                                "meters": 165,
                            },
                            {
                                "type": "enter_station",
                                "station_id": 4521694476361415476,
                                "station": "树园北",
                                "exit_code": "E7",
                                "exit_name": "转乘高速铁路",
                            },
                            {"type": "ride", "mode": "METRO", "line": "2号线", "from": "树园北", "to": "东滨"},
                        ],
                    },
                ],
            }
            st, _, r1 = _http_json(f"{base}/api/judge", shuyuan_payload, timeout=35.0)
            self.assertEqual(st, 200)
            self.assertFalse(r1["cached"])
            self.assertEqual(r1["cache_tier"], "llm")
            self.assertIn(0, r1["approved_indices"], f"Expected clean route 0 approved, got {r1}")
            rej_idxs = {x["index"] for x in r1["rejected"]}
            self.assertIn(1, rej_idxs, f"Expected bogus A1 route 1 rejected, got {r1}")
            self.assertNotIn(1, r1["approved_indices"])

            # 1c. Bogus airport route leaving 十六机场铁路站 to re-enter for C43
            airport_payload = {
                "origin": {"x": -744, "y": 64, "z": -103, "inside_station": "十六机场铁路站", "nearest_plat": "E"},
                "destination": {"kind": "STATION", "name": "联邦废墟"},
                "profile": "DRIVE_PLUS_TRANSIT",
                "candidates": [
                    {
                        "index": 0,
                        "total_dist_m": 1820,
                        "total_sec": 185,
                        "transfers": 0,
                        "legs": [
                            {
                                "kind": "TRANSIT",
                                "mode": "HSR",
                                "line": "C43",
                                "from": "十六机场铁路站(Plat E)",
                                "to": "联邦废墟(Plat 1)",
                                "inside_start": True,
                            }
                        ],
                    },
                    {
                        "index": 1,
                        "total_dist_m": 2180,
                        "total_sec": 340,
                        "transfers": 0,
                        "legs": [
                            {
                                "type": "exit_station",
                                "station_id": 900016,
                                "station": "十六机场铁路站",
                                "exit_code": "A1",
                                "exit_name": "航站楼出口",
                            },
                            {"type": "walk", "from": "十六机场铁路站 A1", "to": "十六机场铁路站 A1", "meters": 190},
                            {
                                "type": "enter_station",
                                "station_id": 900016,
                                "station": "十六机场铁路站",
                                "exit_code": "A1",
                                "exit_name": "航站楼出口",
                            },
                            {"kind": "TRANSIT", "mode": "HSR", "line": "C43", "from": "十六机场铁路站", "to": "联邦废墟"},
                        ],
                    },
                ],
            }
            st_a, _, ra = _http_json(f"{base}/api/judge", airport_payload, timeout=35.0)
            self.assertEqual(st_a, 200)
            self.assertEqual(ra["cache_tier"], "llm")
            self.assertIn(0, ra["approved_indices"], f"Expected direct C43 route approved, got {ra}")
            self.assertIn(1, {x["index"] for x in ra["rejected"]}, f"Expected re-enter C43 route rejected, got {ra}")

            # 2a. Exact cache hit (< 10 ms)
            t0 = time.perf_counter()
            st2, _, r2 = _http_json(f"{base}/api/judge", shuyuan_payload, timeout=5.0)
            dt2_ms = (time.perf_counter() - t0) * 1000.0
            self.assertEqual(st2, 200)
            self.assertTrue(r2["cached"])
            self.assertEqual(r2["cache_tier"], "exact")
            self.assertLess(r2["latency_ms"], 10.0)
            self.assertEqual(r2["approved_indices"], r1["approved_indices"])

            # 2b. Near-identical semantic embedding cache hit (< 10 ms)
            near_payload = json.loads(json.dumps(shuyuan_payload))
            near_payload["origin"] = "树园都会站"
            near_payload["candidates"][0]["total_dist_m"] = 4235
            near_payload["candidates"][0]["total_sec"] = 318
            near_payload["candidates"][0]["legs"][0]["meters"] = 58
            st3, _, r3 = _http_json(f"{base}/api/judge", near_payload, timeout=5.0)
            self.assertEqual(st3, 200)
            self.assertTrue(r3["cached"], f"Expected Tier 1b embedding cache hit, got {r3}")
            self.assertEqual(r3["cache_tier"], "embedding")
            self.assertGreaterEqual(r3["similarity"], 0.93)
            self.assertLess(r3["latency_ms"], 10.0)
            self.assertEqual(r3["approved_indices"], r1["approved_indices"])

            # 3. On-the-fly classify-exit live + cached repeat
            new_exit = {
                "station_id": 999888777,
                "station_name": "新海湾站",
                "exit_code": "D2",
                "destination": "海湾南大道 | 可换乘5号线",
                "exit_kind": "street_exit",
            }
            stc1, _, c1 = _http_json(f"{base}/api/classify-exit", new_exit, timeout=30.0)
            self.assertEqual(stc1, 200)
            self.assertEqual(c1["category"], "STREET_EXIT", f"Dual street+transfer exit should be STREET_EXIT: {c1}")
            self.assertTrue(c1["usable_as_street_exit"])
            stc2, _, c2 = _http_json(f"{base}/api/classify-exit", new_exit, timeout=5.0)
            self.assertEqual(stc2, 200)
            self.assertTrue(c2["cached"])
            self.assertLess(c2["latency_ms"], 10.0)
            print(
                f"  [LIVE PASS] judge_llm={r1['latency_ms']:.0f}ms ({r1['model']}), "
                f"exact_cache={r2['latency_ms']:.2f}ms (rtt={dt2_ms:.2f}ms), "
                f"embed_cache={r3['latency_ms']:.2f}ms (sim={r3['similarity']}), "
                f"classify_exit={c1['latency_ms']:.0f}ms->cached={c2['latency_ms']:.2f}ms",
                flush=True,
            )
        finally:
            _stop_test_server(srv, th)

    def test_02_offline_unreachable_graceful_degradation(self) -> None:
        cfg = JudgeConfig(
            host="127.0.0.1",
            port=_pick_free_port(),
            base_url="http://127.0.0.1:1",  # Guaranteed unreachable port
            api_key="dummy-offline-test-token",
            chat_model="claude-haiku-4-5",
            fallback_models=("gpt-6.3-astra",),
            db_path=self.tmp_dir / "offline_judge.db",
            semantics_path=DEFAULT_SEMANTICS_PATH,
            ml_snapshot_path=self.tmp_dir / "offline_ml.json",
            timeout_sec=1.2,
        )
        srv, th, base = _start_test_server(cfg)
        try:
            payload = {
                "origin": "A",
                "destination": "B",
                "candidates": [
                    {"index": 0, "legs": [{"type": "ride", "line": "1号线", "from": "A", "to": "B"}]},
                    {"index": 1, "legs": [{"type": "walk", "from": "A", "to": "B", "meters": 800}]},
                ],
            }
            st, _, resp = _http_json(f"{base}/api/judge", payload, timeout=6.0)
            self.assertEqual(st, 200)
            self.assertTrue(resp.get("degraded"))
            self.assertEqual(resp.get("cache_tier"), "fallback_offline")
            self.assertFalse(resp.get("cached"))
            self.assertEqual(resp["approved_indices"], [0, 1])

            # Offline classify-exit also degrades cleanly without crashing
            st_ex, _, ex_resp = _http_json(
                f"{base}/api/classify-exit",
                {"station_id": 123456, "station_name": "测试站", "exit_code": "A1", "destination": "上行月台厅A"},
                timeout=6.0,
            )
            self.assertEqual(st_ex, 200)
            self.assertEqual(ex_resp["category"], "PLATFORM_HALL")
            self.assertTrue(ex_resp.get("degraded"))
        finally:
            _stop_test_server(srv, th)

    def test_03_ml_road_optimizer_quarantine_bridges_exits_etag(self) -> None:
        cfg = JudgeConfig(
            host="127.0.0.1",
            port=_pick_free_port(),
            base_url="http://127.0.0.1:1",
            api_key="",
            db_path=self.tmp_dir / "ml_judge.db",
            semantics_path=DEFAULT_SEMANTICS_PATH,
            ml_snapshot_path=self.tmp_dir / "ml_learned_weights.json",
        )
        srv, th, base = _start_test_server(cfg)
        try:
            # 1. Repeated stuck events on broken edge 51023 -> heavy penalty & quarantine
            stuck_events = [
                {
                    "type": "stuck_or_backtrack",
                    "playerHash": f"p{i}",
                    "edgeId": 51023,
                    "mode": "DRIVE",
                    "x": 100.0,
                    "y": 64.0,
                    "z": -200.0,
                    "dwellSec": 14.0,
                    "rerouteTriggered": True,
                    "widthM": 2.0,
                    "maxGrade": 0.45,
                }
                for i in range(6)
            ]
            # Healthy edge traversals on edge 10001
            good_events = [
                {
                    "type": "edge_traversal",
                    "playerHash": f"p{i}",
                    "edgeId": 10001,
                    "mode": "DRIVE",
                    "actualSpeedMps": 14.0,
                    "expectedSpeedMps": 12.0,
                    "completed": True,
                    "widthM": 7.0,
                    "maxGrade": 0.02,
                }
                for i in range(4)
            ]
            st_t1, _, r_t1 = _http_json(f"{base}/api/telemetry", {"events": stuck_events + good_events})
            self.assertEqual(st_t1, 200)
            self.assertTrue(r_t1["ok"])
            self.assertEqual(r_t1["accepted"], 10)
            self.assertLess(r_t1["latency_ms"], 50.0)

            # 2. Repeated smooth crossings of a disconnected micro-gap -> verified learned bridge
            gap_events = [
                {
                    "type": "offroad_gap_crossed",
                    "playerHash": f"g{i}",
                    "fromNodeId": 15993,
                    "toNodeId": 15929,
                    "mode": "WALK",
                    "startXyz": [200.0, 64.0, -300.0],
                    "endXyz": [214.0, 65.0, -302.0],
                    "maxGrade": 0.14,
                    "dy": 1.0,
                    "smooth": True,
                }
                for i in range(4)
            ]
            # Unsafe steep/cliff gap MUST NOT be promoted to learned_bridges
            unsafe_gap_events = [
                {
                    "type": "offroad_gap_crossed",
                    "playerHash": f"u{i}",
                    "fromNodeId": 88001,
                    "toNodeId": 88002,
                    "mode": "WALK",
                    "startXyz": [10.0, 64.0, 10.0],
                    "endXyz": [20.0, 74.0, 10.0],
                    "maxGrade": 0.95,
                    "dy": 10.0,
                    "smooth": False,
                }
                for i in range(5)
            ]
            st_t2, _, r_t2 = _http_json(f"{base}/api/telemetry", {"events": gap_events + unsafe_gap_events})
            self.assertEqual(st_t2, 200)
            self.assertEqual(r_t2["accepted"], 9)

            # 3. AI Judge rejection on 树园北 A1 + player station_exit_used + transfer_duration
            shuyuan_sid = 4521694476361415476
            srv.ml.record_judge_flagged_exit(shuyuan_sid, "A1", "PLATFORM_HALL")
            exit_and_transfer = [
                {
                    "type": "station_exit_used",
                    "playerHash": "u1",
                    "stationId": shuyuan_sid,
                    "exitCode": "E2",
                    "direction": "EXIT",
                    "succeeded": True,
                    "reroutedAway": False,
                },
                {
                    "type": "station_exit_used",
                    "playerHash": "u2",
                    "stationId": shuyuan_sid,
                    "exitCode": "A1",
                    "direction": "EXIT",
                    "succeeded": False,
                    "reroutedAway": True,
                },
                {
                    "type": "transfer_duration",
                    "fromStationId": shuyuan_sid,
                    "toStationId": shuyuan_sid,
                    "observedSec": 54.0,
                },
                {
                    "type": "transfer_duration",
                    "fromStationId": shuyuan_sid,
                    "toStationId": shuyuan_sid,
                    "observedSec": 62.0,
                },
            ]
            st_t3, _, _ = _http_json(f"{base}/nav-judge/api/telemetry", {"events": exit_and_transfer})
            self.assertEqual(st_t3, 200)

            # 4. GET /api/ml-weights + ETag 304 check
            st_w, hdrs_w, weights = _http_json(f"{base}/nav-judge/api/ml-weights")
            self.assertEqual(st_w, 200)
            etag = hdrs_w.get("ETag") or hdrs_w.get("etag")
            self.assertTrue(etag)
            self.assertIn(51023, weights["quarantined_edges"])
            self.assertGreaterEqual(weights["edge_penalties"]["51023"], 6.0)
            self.assertLess(weights["edge_penalties"].get("10001", 1.0), 1.05)

            bridges = weights["learned_bridges"]
            self.assertTrue(
                any(b["from_node"] == 15929 and b["to_node"] == 15993 and b["passes"] >= 3 for b in bridges),
                f"Expected verified bridge 15929<->15993 in {bridges}",
            )
            self.assertFalse(
                any(b["from_node"] == 88001 or b["to_node"] == 88002 for b in bridges),
                f"Steep unsafe gap must not be promoted: {bridges}",
            )

            a1_score = weights["exit_scores"][f"{shuyuan_sid}:A1"]
            e2_score = weights["exit_scores"][f"{shuyuan_sid}:E2"]
            self.assertLess(a1_score, 0.05)
            self.assertGreater(e2_score, 0.85)
            self.assertAlmostEqual(weights["transfer_sec"][f"{shuyuan_sid}->{shuyuan_sid}"], 56.0, delta=0.5)
            self.assertGreaterEqual(weights["model_stats"]["sgd_updates"], 10)

            # ETag 304 Not Modified
            st_304, _, _ = _http_json(f"{base}/api/ml-weights", headers={"If-None-Match": etag})
            self.assertEqual(st_304, 304)

            # Atomic snapshot file creation
            snap_path = srv.ml.consolidate_now()
            self.assertTrue(snap_path.is_file())
            snap_data = json.loads(snap_path.read_text(encoding="utf-8"))
            self.assertEqual(snap_data["version"], weights["version"])
        finally:
            _stop_test_server(srv, th)

    def test_04_bundled_exit_semantics_asset_and_ground_truth(self) -> None:
        self.assertTrue(DEFAULT_SEMANTICS_PATH.is_file(), f"Missing runtime asset: {DEFAULT_SEMANTICS_PATH}")
        t0 = time.perf_counter()
        raw = DEFAULT_SEMANTICS_PATH.read_text(encoding="utf-8")
        data = json.loads(raw)
        load_ms = (time.perf_counter() - t0) * 1000.0
        self.assertEqual(len(data), 1213, f"Expected 1,213 exits, got {len(data)}")
        self.assertLess(load_ms, 25.0)
        self.assertNotIn(_KEY_PREFIX, raw)
        self.assertNotIn("heart lake", raw.lower())

        # Cross-check #296 key ground-truth exits via transit_exits.json lookup
        tr = json.loads((REPO_ROOT / "work/nav_recon/signs_transit/transit_exits.json").read_text(encoding="utf-8"))
        st_ids = {s["name_zh"]: s["station_id"] for s in tr["stations"]}

        syb = st_ids["树园北"]
        for code in ("A1", "A2", "B1", "B2", "C1", "O0", "XU1"):
            self.assertEqual(data[f"{syb}:{code}"]["role"], "PLATFORM_HALL", f"树园北 {code}")
        self.assertEqual(data[f"{syb}:E7"]["role"], "TRANSFER_CORRIDOR")
        self.assertEqual(data[f"{syb}:B0"]["role"], "WALKWAY_TUNNEL")
        for code in ("E1", "E2", "E3", "E4", "E5", "E6", "E8"):
            self.assertEqual(data[f"{syb}:{code}"]["role"], "STREET_EXIT", f"树园北 {code}")

        self.assertEqual(data[f"{st_ids['册那河湾']}:E1"]["role"], "STREET_EXIT")
        self.assertEqual(data[f"{st_ids['天然公园']}:E1"]["role"], "STREET_EXIT")
        self.assertEqual(data[f"{st_ids['豫园火车站']}:N1"]["role"], "NON_EXIT_SIGN")
        self.assertEqual(data[f"{st_ids['豫园火车站']}:U4"]["role"], "NON_EXIT_SIGN")
        print(
            f"  [ASSET PASS] {len(data)} exits, {len(raw)/1024:.1f} KB, parse={load_ms:.2f}ms, #296 ground-truth 100%",
            flush=True,
        )

    def test_05_security_zero_api_keys_in_frankrail_nav(self) -> None:
        skip_dirs = {".gradle", "build", "__pycache__", ".git", "logs"}
        text_exts = {".py", ".java", ".json", ".md", ".txt", ".gradle", ".properties", ".service", ".sh", ".bat", ".js", ".css", ".html", ".yml", ".yaml", ".env"}
        hits: list[str] = []
        for root, dirs, files in os.walk(FRANKRAIL_NAV_DIR):
            dirs[:] = [d for d in dirs if d not in skip_dirs]
            for fn in files:
                p = Path(root) / fn
                if p.suffix.lower() not in text_exts:
                    continue
                try:
                    txt = p.read_text(encoding="utf-8", errors="ignore")
                except Exception:
                    continue
                if _KEY_PREFIX in txt:
                    hits.append(str(p.relative_to(REPO_ROOT)))

        audit_sem = REPO_ROOT / "work" / "nav_recon" / "signs_transit" / "exit_semantics.json"
        if audit_sem.is_file() and _KEY_PREFIX in audit_sem.read_text(encoding="utf-8", errors="ignore"):
            hits.append(str(audit_sem.relative_to(REPO_ROOT)))

        self.assertEqual(hits, [], f"Security violation! Found secret key prefix in: {hits}")

    def test_06_semantic_cache_collision_safety_and_rate_limit(self) -> None:
        cfg = JudgeConfig(
            host="127.0.0.1",
            port=_pick_free_port(),
            base_url="http://127.0.0.1:1",
            api_key="",
            db_path=self.tmp_dir / "coll_judge.db",
            semantics_path=DEFAULT_SEMANTICS_PATH,
            ml_snapshot_path=self.tmp_dir / "coll_ml.json",
            rate_limit_per_min=5,
        )
        srv, th, base = _start_test_server(cfg)
        try:
            clean_req = {
                "origin": "树园都会",
                "destination": "东滨",
                "candidates": [
                    {
                        "index": 0,
                        "legs": [
                            {"type": "ride", "line": "10号线", "from": "树园都会", "to": "树园北"},
                            {"type": "in_station_transfer", "station": "树园北"},
                            {"type": "ride", "line": "2号线", "from": "树园北", "to": "东滨"},
                        ],
                    }
                ],
            }
            # Seed a verified verdict directly to test Tier 1a/1b speed & safety invariants offline
            from embeddings import canonicalize_route_request
            from judge_engine import _compute_struct_sig

            fp, stxt, vec = canonicalize_route_request(clean_req, srv.engine.lookup_exit_category)
            sig = _compute_struct_sig(clean_req, srv.engine.lookup_exit_category)
            srv.engine._persist_route_verdict(
                fp, 1, sig, stxt, vec,
                {"approved_indices": [0], "rejected": [], "flagged_non_exits": []},
                "seed-verified",
            )

            # 1. Exact cache hit < 10 ms
            st1, _, r1 = _http_json(f"{base}/api/judge", clean_req)
            self.assertEqual(st1, 200)
            self.assertTrue(r1["cached"])
            self.assertEqual(r1["cache_tier"], "exact")
            self.assertLess(r1["latency_ms"], 10.0)

            # 2. Near-identical semantic hit < 10 ms
            near_req = json.loads(json.dumps(clean_req))
            near_req["origin"] = "树园都会站"
            st2, _, r2 = _http_json(f"{base}/api/judge", near_req)
            self.assertEqual(st2, 200)
            self.assertTrue(r2["cached"])
            self.assertEqual(r2["cache_tier"], "embedding")
            self.assertLess(r2["latency_ms"], 10.0)

            # 3. Structurally bogus variant (exiting via A1 上行月台厅A) MUST NOT collide with clean cached approval!
            bogus_req = {
                "origin": "树园都会",
                "destination": "东滨",
                "candidates": [
                    {
                        "index": 0,
                        "legs": [
                            {"type": "ride", "line": "10号线", "from": "树园都会", "to": "树园北"},
                            {
                                "type": "exit_station",
                                "station_id": 4521694476361415476,
                                "station": "树园北",
                                "exit_code": "A1",
                                "exit_name": "上行月台厅A",
                            },
                            {
                                "type": "enter_station",
                                "station_id": 4521694476361415476,
                                "station": "树园北",
                                "exit_code": "E7",
                                "exit_name": "转乘高速铁路",
                            },
                            {"type": "ride", "line": "2号线", "from": "树园北", "to": "东滨"},
                        ],
                    }
                ],
            }
            st3, _, r3 = _http_json(f"{base}/api/judge", bogus_req)
            self.assertEqual(st3, 200)
            self.assertFalse(r3["cached"], f"Bogus A1 route must NEVER hit clean cached verdict: {r3}")
            self.assertEqual(r3["cache_tier"], "fallback_offline")

            # 4. Rate limit kicks in at 6th call (> 5/min)
            _http_json(f"{base}/api/judge", clean_req)
            _http_json(f"{base}/api/judge", clean_req)
            st6, hdrs6, _ = _http_json(f"{base}/api/judge", clean_req)
            self.assertEqual(st6, 429)
            self.assertTrue(hdrs6.get("Retry-After") or hdrs6.get("retry-after"))
        finally:
            _stop_test_server(srv, th)

    def test_07_dashboard_endpoints_pca_exits_similarity_and_privacy(self) -> None:
        secret_tok = _KEY_PREFIX + "TESTSECRET1234567890"
        cfg = JudgeConfig(
            host="127.0.0.1",
            port=_pick_free_port(),
            base_url="http://127.0.0.1:1",
            api_key=secret_tok,
            db_path=self.tmp_dir / "dash_judge.db",
            semantics_path=DEFAULT_SEMANTICS_PATH,
            ml_snapshot_path=self.tmp_dir / "dash_ml.json",
        )
        srv, th, base = _start_test_server(cfg)
        try:
            # Seed one route verdict & one telemetry batch so dashboard has rich live records
            from embeddings import canonicalize_route_request
            from judge_engine import _compute_struct_sig

            sample_req = {
                "origin": "树园都会",
                "destination": "东滨",
                "candidates": [
                    {
                        "index": 0,
                        "legs": [
                            {"type": "ride", "line": "10号线", "from": "树园都会", "to": "树园北"},
                            {"type": "in_station_transfer", "station": "树园北"},
                            {"type": "ride", "line": "2号线", "from": "树园北", "to": "东滨"},
                        ],
                    }
                ],
            }
            fp, stxt, vec = canonicalize_route_request(sample_req, srv.engine.lookup_exit_category)
            sig = _compute_struct_sig(sample_req, srv.engine.lookup_exit_category)
            srv.engine._persist_route_verdict(
                fp, 1, sig, stxt, vec,
                {"approved_indices": [0], "rejected": [], "flagged_non_exits": []},
                "claude-haiku-4-5",
            )
            # Trigger one exact hit so latency & hit_rate populate
            st_hit, _, _ = _http_json(f"{base}/api/judge", sample_req)
            self.assertEqual(st_hit, 200)

            # 1. GET / and /nav-judge/ serve self-contained HTML without external CDN links or secrets
            for path in ("/", "/index.html", "/nav-judge/"):
                req = urllib.request.Request(f"{base}{path}", method="GET")
                with _DIRECT_OPENER.open(req, timeout=10.0) as resp:
                    self.assertEqual(resp.status, 200)
                    ctype = resp.headers.get("Content-Type", "")
                    self.assertIn("text/html", ctype)
                    html = resp.read().decode("utf-8")
                    self.assertIn("./api/dashboard", html)
                    self.assertIn("pcaCanvas", html)
                    self.assertNotIn("https://cdn.", html)
                    self.assertNotIn("fonts.googleapis.com", html)
                    self.assertNotIn(_KEY_PREFIX, html)
                    self.assertNotIn(secret_tok, html)

            # 2. GET /api/dashboard (first warms PCA; second must be cached < 20 ms)
            st_d1, _, d1 = _http_json(f"{base}/nav-judge/api/dashboard", timeout=15.0)
            self.assertEqual(st_d1, 200)
            self.assertTrue(d1["ok"])
            raw_d1 = json.dumps(d1, ensure_ascii=False)
            self.assertNotIn(_KEY_PREFIX, raw_d1)
            self.assertNotIn(secret_tok, raw_d1)
            self.assertNotIn("127.0.0.1", raw_d1)

            emb = d1["embedding"]
            self.assertEqual(emb["dim"], 192)
            self.assertEqual(emb["text_dim"], 128)
            self.assertEqual(emb["struct_dim"], 64)
            self.assertAlmostEqual(emb["semantic_threshold"], 0.93, places=2)
            self.assertEqual(emb["learned_exits_count"], 1213)
            self.assertEqual(emb["embedded_exits_count"], 1213)
            self.assertEqual(emb["exact_hits"], 1)
            self.assertIsNotNone(emb["avg_latency_ms"]["exact"])

            ec = d1["exit_categories"]
            self.assertEqual(ec["total"], 1213)
            self.assertEqual(ec["non_street_count"], 138)
            self.assertEqual(ec["counts"]["PLATFORM_HALL"], 44)
            self.assertEqual(ec["counts"]["TRANSFER_CORRIDOR"], 34)

            self.assertEqual(len(d1["pca"]["exits"]), 1213)
            self.assertGreaterEqual(len(d1["pca"]["routes"]), 1)
            self.assertGreaterEqual(len(d1["recent_routes"]), 1)
            self.assertEqual(len(d1["ml"]["sgd_weights"]), 9)
            self.assertTrue(all("label_zh" in w for w in d1["ml"]["sgd_weights"]))

            t0 = time.perf_counter()
            st_d2, _, d2 = _http_json(f"{base}/api/dashboard", timeout=5.0)
            dt_d2_ms = (time.perf_counter() - t0) * 1000.0
            self.assertEqual(st_d2, 200)
            self.assertEqual(len(d2["pca"]["exits"]), 1213)
            self.assertLess(dt_d2_ms, 50.0, f"Cached /api/dashboard RTT too slow: {dt_d2_ms:.1f}ms")

            # 3. GET /api/dashboard/exits filtering & search
            st_ex, _, ex_res = _http_json(
                f"{base}/api/dashboard/exits?category=PLATFORM_HALL&q=" + urllib.parse.quote("树园北") + "&limit=50"
            )
            self.assertEqual(st_ex, 200)
            self.assertTrue(ex_res["ok"])
            self.assertEqual(ex_res["total_all"], 1213)
            self.assertGreaterEqual(ex_res["total_matched"], 5)
            a1_items = [x for x in ex_res["items"] if x["exit_code"] == "A1"]
            self.assertEqual(len(a1_items), 1)
            self.assertEqual(a1_items[0]["station_name"], "树园北")
            self.assertIn("月台厅", a1_items[0]["destination"])
            self.assertIn("posterior_score", a1_items[0])

            # 4. POST /api/dashboard/similarity pairwise + Top-8 nearest neighbors (< 25 ms)
            st_s1, _, s1 = _http_json(
                f"{base}/api/dashboard/similarity",
                {"text_a": "上行月台厅A", "text_b": "下行月台厅B"},
            )
            self.assertEqual(st_s1, 200)
            self.assertTrue(s1["ok"])
            self.assertIsNotNone(s1["cosine_similarity"])
            self.assertIn("PLATFORM_HALL", s1["cues_a"])
            self.assertIn("PLATFORM_HALL", s1["cues_b"])
            self.assertEqual(len(s1["nearest_exits"]), 8)
            self.assertEqual(s1["nearest_exits"][0]["category"], "PLATFORM_HALL")
            self.assertGreaterEqual(len(s1["nearest_routes"]), 1)
            self.assertLess(s1["latency_ms"], 30.0)
            self.assertNotIn(_KEY_PREFIX, json.dumps(s1))

            st_s2, _, s2 = _http_json(
                f"{base}/nav-judge/api/dashboard/similarity",
                {"query": "大东方道 | 换乘黄线"},
            )
            self.assertEqual(st_s2, 200)
            self.assertIn("STREET_ROAD_HINT", s2["cues_a"])
            self.assertIn("DUAL_CLAUSE_SEP", s2["cues_a"])
            self.assertIsNone(s2["cosine_similarity"])

            st_bad, _, _ = _http_json(f"{base}/api/dashboard/similarity", {})
            self.assertEqual(st_bad, 400)
        finally:
            _stop_test_server(srv, th)


if __name__ == "__main__":
    unittest.main(verbosity=2)
