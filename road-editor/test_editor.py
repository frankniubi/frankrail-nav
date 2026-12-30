#!/usr/bin/env python3
"""
Comprehensive automated tests for the FrankRail Road Atlas Editor & compile_nav_graph override hook.

Strictly isolated: uses temporary directories for ALL writes & compile tests.
NEVER modifies live `road_name_overrides.json`, live `nav_graph_v5.bin.gz`, or production `server1`.
"""

from __future__ import annotations

import gzip
import io
import json
import os
import re
import struct
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

import numpy as np

EDITOR_DIR = Path(__file__).resolve().parent
REPO_ROOT = EDITOR_DIR.parents[1]
TOOLS_DIR = REPO_ROOT / "frankrail-nav/tools"

sys.path.insert(0, str(EDITOR_DIR))
sys.path.insert(0, str(TOOLS_DIR))

import compile_nav_graph as cng
import fast_patch_nav_graph as fpng
from server import create_server
from store import GEOM_MAGIC, RoadAtlasStore


def _http_req(
    base_url: str,
    path: str,
    method: str = "GET",
    body: dict | None = None,
    accept_gzip: bool = False,
    extra_headers: dict[str, str] | None = None,
) -> tuple[int, dict[str, str], bytes]:
    url = urllib.parse.urljoin(base_url.rstrip("/") + "/", path.lstrip("/")) if not path.startswith("http") else path
    headers = dict(extra_headers or {})
    if accept_gzip:
        headers["Accept-Encoding"] = "gzip"
    data = None
    if body is not None:
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=20) as resp:
            raw = resp.read()
            hdrs = {k.lower(): v for k, v in resp.headers.items()}
            if hdrs.get("content-encoding") == "gzip":
                raw = gzip.decompress(raw)
            return resp.status, hdrs, raw
    except urllib.error.HTTPError as e:
        raw = e.read()
        hdrs = {k.lower(): v for k, v in e.headers.items()}
        if hdrs.get("content-encoding") == "gzip":
            raw = gzip.decompress(raw)
        return e.code, hdrs, raw


def _decode_frnv_strings_and_edges(bin_gz_path: Path) -> tuple[list[str], list[dict]]:
    """Minimal FRNV v1 binary parser to verify compiled edges & string pool in tests."""
    raw = gzip.decompress(bin_gz_path.read_bytes())
    buf = io.BytesIO(raw)
    magic, version = struct.unpack(">II", buf.read(8))
    assert magic == cng.MAGIC and version == cng.VERSION
    vlen = struct.unpack(">H", buf.read(2))[0]
    buf.read(vlen)  # version_hash

    str_cnt = struct.unpack(">I", buf.read(4))[0]
    strings: list[str] = []
    for _ in range(str_cnt):
        slen = struct.unpack(">H", buf.read(2))[0]
        strings.append(buf.read(slen).decode("utf-8"))

    node_cnt = struct.unpack(">I", buf.read(4))[0]
    buf.read(node_cnt * 17)  # >ifffB = 4+4+4+4+1 = 17 bytes

    edge_cnt = struct.unpack(">I", buf.read(4))[0]
    edges: list[dict] = []
    for _ in range(edge_cnt):
        eid, u, v, length_m, width_m, flags, arch_i, zh_i, en_i, pt_cnt = struct.unpack(
            ">iiiffBiiiH", buf.read(35)
        )
        buf.read(pt_cnt * 12)  # 3 floats per point
        edges.append({
            "eid": eid,
            "u": u,
            "v": v,
            "length_m": length_m,
            "proposed": bool(flags & (1 << 4)),
            "arch": strings[arch_i],
            "name_zh": strings[zh_i],
            "name_en": strings[en_i],
        })
    return strings, edges


class TestRoadEditorServer(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls._tmpdir = tempfile.TemporaryDirectory(prefix="frankrail_editor_test_")
        cls.tmp_path = Path(cls._tmpdir.name)
        cls.ov_path = cls.tmp_path / "road_name_overrides.json"

        t0 = time.perf_counter()
        cls.srv = create_server(
            host="127.0.0.1",
            port=0,
            repo_root=REPO_ROOT,
            overrides_path=cls.ov_path,
            readonly=False,
        )
        cls.startup_sec = time.perf_counter() - t0
        cls.base_url = f"http://127.0.0.1:{cls.srv.server_port}"
        cls.th = threading.Thread(target=cls.srv.serve_forever, daemon=True)
        cls.th.start()

    @classmethod
    def tearDownClass(cls) -> None:
        cls.srv.shutdown()
        cls.srv.server_close()
        cls._tmpdir.cleanup()

    def test_01_startup_and_health(self) -> None:
        self.assertLess(self.startup_sec, 4.0, f"Startup too slow: {self.startup_sec:.2f}s")
        st, _, raw = _http_req(self.base_url, "/api/health")
        self.assertEqual(st, 200)
        d = json.loads(raw)
        self.assertTrue(d["ok"])
        self.assertGreaterEqual(d["roads"], 35000)
        self.assertFalse(d["readonly"])

    def test_02_static_and_payloads(self) -> None:
        st, hdrs, html = _http_req(self.base_url, "/", accept_gzip=True)
        self.assertEqual(st, 200)
        self.assertIn("text/html", hdrs.get("content-type", ""))
        self.assertIn("傅铁路网编辑台".encode("utf-8"), html)

        # Bootstrap
        st, _, raw = _http_req(self.base_url, "/api/bootstrap", accept_gzip=True)
        self.assertEqual(st, 200)
        boot = json.loads(raw)
        self.assertEqual(len(boot["regions"]), 8)
        region_names = [r["name_zh"] for r in boot["regions"]]
        for expected in ("树园都会", "鲤城", "第三城", "铜钿城", "桃源山", "心湖", "鲤湖湾", "十六机场"):
            self.assertIn(expected, region_names)

        # Binary geometry
        st, hdrs, graw = _http_req(self.base_url, "/api/geometry.bin", accept_gzip=True)
        self.assertEqual(st, 200)
        self.assertEqual(hdrs.get("content-encoding"), "gzip")
        magic, ver, n_roads, n_pts = struct.unpack_from("<IIII", graw, 0)
        self.assertEqual(magic, GEOM_MAGIC)
        self.assertEqual(ver, 1)
        self.assertEqual(n_roads, boot["total_roads"])
        self.assertEqual(len(graw), 16 + n_roads * 36 + n_pts * 8)

        # Compact meta & transit
        st, _, mraw = _http_req(self.base_url, "/api/meta.json", accept_gzip=True)
        self.assertEqual(st, 200)
        meta = json.loads(mraw)
        self.assertEqual(len(meta["ids"]), n_roads)

        st, _, traw = _http_req(self.base_url, "/api/transit.json", accept_gzip=True)
        self.assertEqual(st, 200)
        tr = json.loads(traw)
        self.assertGreater(len(tr["stations"]), 400)
        self.assertGreater(len(tr["lines"]), 500)

        # Local basemap PNG rendering (must use relative ./api/... URL for sub-path hosting)
        if boot["basemaps"]:
            bm = boot["basemaps"][0]
            self.assertTrue(bm["url"].startswith("./api/basemap/"), f"Basemap URL must be relative: {bm['url']}")
            st, hdrs, png = _http_req(self.base_url, bm["url"])
            self.assertEqual(st, 200)
            self.assertEqual(hdrs.get("content-type"), "image/png")
            self.assertTrue(png.startswith(b"\x89PNG\r\n\x1a\n"))

        # Alias /api/geom.bin matches /api/geometry.bin
        st2, _, graw2 = _http_req(self.base_url, "/api/geom.bin", accept_gzip=True)
        self.assertEqual(st2, 200)
        self.assertEqual(graw2, graw)

        # Ensure index.html & app.js have ZERO root-anchored /static/ or /api/ URLs
        html_txt = (EDITOR_DIR / "static/index.html").read_text(encoding="utf-8")
        app_txt = (EDITOR_DIR / "static/app.js").read_text(encoding="utf-8")
        self.assertNotIn('"/static/', html_txt)
        self.assertNotIn('"/api/', app_txt)
        self.assertNotIn("`/api/", app_txt)

    def test_03_search_and_corridor_fetch(self) -> None:
        # Chinese search
        st, _, raw = _http_req(self.base_url, "/api/search?q=" + urllib.parse.quote("龙门大道"))
        self.assertEqual(st, 200)
        res = json.loads(raw)
        self.assertTrue(any(r["name_zh"] == "龙门大道" for r in res["results"]))

        # Pinyin initials search ("lmd" -> 龙门大道)
        st, _, raw = _http_req(self.base_url, "/api/search?q=lmd")
        self.assertEqual(st, 200)
        res_py = json.loads(raw)
        self.assertTrue(any(r["name_zh"] == "龙门大道" for r in res_py["results"]))

        # Coordinate jump query
        st, _, raw = _http_req(self.base_url, "/api/search?q=" + urllib.parse.quote("677 -1686"))
        self.assertEqual(st, 200)
        res_c = json.loads(raw)
        self.assertEqual(res_c["coord"], {"x": 677.0, "z": -1686.0})

        # Corridor ID search & detail
        st, _, raw = _http_req(self.base_url, "/api/corridor/RD00001")
        self.assertEqual(st, 200)
        det = json.loads(raw)
        self.assertEqual(det["id"], "RD00001")
        self.assertIn("centroid", det)
        self.assertEqual(len(det["centroid"]), 3)

        # Connected lookup (same_name & adjacent)
        st, _, raw = _http_req(self.base_url, "/api/corridor/RD00002/connected?mode=adjacent")
        self.assertEqual(st, 200)
        conn = json.loads(raw)
        self.assertIn("RD00002", conn["ids"])

    def test_04_edit_batch_hide_undo_reset_persistence(self) -> None:
        # 1. Single rename
        st, _, raw = _http_req(
            self.base_url,
            "/api/overrides",
            method="POST",
            body={"items": [{"id": "RD00001", "name_zh": "测试新大道", "name_en": "Test New Ave"}]},
        )
        self.assertEqual(st, 200)
        d = json.loads(raw)
        self.assertEqual(d["summary"]["renamed"], 1)
        self.assertTrue(self.ov_path.is_file())

        # Verify anchor centroid stored on disk
        disk_doc = json.loads(self.ov_path.read_text(encoding="utf-8"))
        self.assertIn("RD00001", disk_doc["overrides"])
        self.assertEqual(len(disk_doc["overrides"]["RD00001"]["centroid"]), 3)
        self.assertEqual(disk_doc["overrides"]["RD00001"]["name_zh"], "测试新大道")

        # 2. Guard against forbidden "Heart Lake" translation
        st, _, raw = _http_req(
            self.base_url,
            "/api/overrides",
            method="POST",
            body={"items": [{"id": "RD00001", "name_zh": "心湖路", "name_en": "Heart Lake Road"}]},
        )
        self.assertEqual(st, 400)
        self.assertIn("Sinwoo", json.loads(raw)["error"])

        # 3. Batch rename + hide
        st, _, raw = _http_req(
            self.base_url,
            "/api/overrides",
            method="POST",
            body={
                "items": [
                    {"id": "RD00003", "name_zh": "批量示范路", "name_en": "Batch Demo Rd"},
                    {"id": "RD00004", "name_zh": "批量示范路", "name_en": "Batch Demo Rd"},
                    {"id": "RD00005", "hidden": True},
                ]
            },
        )
        self.assertEqual(st, 200)
        d2 = json.loads(raw)
        self.assertEqual(d2["summary"]["renamed"], 3)
        self.assertEqual(d2["summary"]["hidden"], 1)

        # 4. Persistence across fresh RoadAtlasStore reload
        reloaded = RoadAtlasStore(REPO_ROOT, overrides_path=self.ov_path)
        self.assertEqual(reloaded.overrides["RD00001"]["name_zh"], "测试新大道")
        self.assertEqual(reloaded.overrides["RD00003"]["name_zh"], "批量示范路")
        self.assertTrue(reloaded.overrides["RD00005"]["hidden"])

        # 5. Unhide RD00005 via POST /api/overrides
        st, _, raw = _http_req(
            self.base_url,
            "/api/overrides",
            method="POST",
            body={"items": [{"id": "RD00005", "hidden": False}]},
        )
        self.assertEqual(st, 200)
        self.assertEqual(json.loads(raw)["summary"]["hidden"], 0)

        # 6. Snapshot Undo/Redo restoration
        st, _, raw = _http_req(
            self.base_url,
            "/api/overrides/snapshot",
            method="POST",
            body={"items": [{"id": "RD00001", "override": None}]},
        )
        self.assertEqual(st, 200)
        self.assertNotIn("RD00001", json.loads(raw)["changed"] and self.srv.store.overrides)

        # 7. Reset remaining to original
        st, _, raw = _http_req(
            self.base_url,
            "/api/overrides/reset",
            method="POST",
            body={"ids": ["RD00003", "RD00004", "RD00005"]},
        )
        self.assertEqual(st, 200)
        self.assertEqual(json.loads(raw)["summary"]["total"], 0)

    def test_05_publish_and_readonly_safety_guards(self) -> None:
        # Publish MUST reject without explicit boolean confirm: true
        for bad_body in ({}, {"confirm": False}, {"confirm": "true"}):
            st, _, raw = _http_req(self.base_url, "/api/publish", method="POST", body=bad_body)
            self.assertEqual(st, 400, f"Expected 400 for publish body={bad_body}")
            self.assertIn("error", json.loads(raw))

        # Test readonly server mode rejects all mutating endpoints with 403
        ro_srv = create_server(
            host="127.0.0.1",
            port=0,
            repo_root=REPO_ROOT,
            overrides_path=self.tmp_path / "ro_ov.json",
            readonly=True,
        )
        ro_url = f"http://127.0.0.1:{ro_srv.server_port}"
        ro_th = threading.Thread(target=ro_srv.serve_forever, daemon=True)
        ro_th.start()
        try:
            for ep, payload in (
                ("/api/overrides", {"items": [{"id": "RD00001", "name_zh": "禁止修改"}]}),
                ("/api/overrides/reset", {"ids": ["RD00001"]}),
                ("/api/compile", {}),
                ("/api/publish", {"confirm": True}),
            ):
                st, _, _ = _http_req(ro_url, ep, method="POST", body=payload)
                self.assertEqual(st, 403, f"Readonly server must return 403 on {ep}")
        finally:
            ro_srv.shutdown()
            ro_srv.server_close()

    def test_05b_auth_token_write_gate(self) -> None:
        secret = "test-passcode-2026"
        auth_srv = create_server(
            host="127.0.0.1",
            port=0,
            repo_root=REPO_ROOT,
            overrides_path=self.tmp_path / "auth_ov.json",
            readonly=False,
            auth_token=secret,
        )
        auth_url = f"http://127.0.0.1:{auth_srv.server_port}"
        auth_th = threading.Thread(target=auth_srv.serve_forever, daemon=True)
        auth_th.start()
        try:
            # 1. Public read endpoints succeed and report auth_required=True, authenticated=False
            st, _, raw = _http_req(auth_url, "/api/health")
            self.assertEqual(st, 200)
            h = json.loads(raw)
            self.assertTrue(h["auth_required"])
            self.assertFalse(h["authenticated"])

            # 2. All mutating endpoints reject unauthenticated calls with HTTP 401
            for ep, payload in (
                ("/api/override", {"id": "RD00001", "name_zh": "未授权路"}),
                ("/api/overrides", {"items": [{"id": "RD00001", "name_zh": "未授权路"}]}),
                ("/api/overrides/batch", {"items": [{"id": "RD00001", "name_zh": "未授权路"}]}),
                ("/api/overrides/reset", {"ids": ["RD00001"]}),
                ("/api/reset", {"ids": ["RD00001"]}),
                ("/api/overrides/snapshot", {"items": []}),
                ("/api/undo", {"items": []}),
                ("/api/redo", {"items": []}),
                ("/api/compile", {}),
                ("/api/publish", {"confirm": True}),
            ):
                st, _, _ = _http_req(auth_url, ep, method="POST", body=payload)
                self.assertEqual(st, 401, f"Expected 401 without token on {ep}")

            # 3. Wrong passcode rejected with 401
            st, _, _ = _http_req(auth_url, "/api/auth/verify", method="POST", body={"passcode": "wrong"})
            self.assertEqual(st, 401)

            # 4. Correct passcode returns 200 + Set-Cookie session
            st, hdrs, raw = _http_req(auth_url, "/api/auth/verify", method="POST", body={"passcode": secret})
            self.assertEqual(st, 200)
            self.assertTrue(json.loads(raw)["authenticated"])
            set_cookie = hdrs.get("set-cookie", "")
            self.assertIn("frankrail_editor_session=", set_cookie)
            cookie_pair = set_cookie.split(";", 1)[0]

            # 5. Authenticated via X-Editor-Token header succeeds & reverts cleanly
            st, _, raw = _http_req(
                auth_url,
                "/api/override",
                method="POST",
                body={"id": "RD00001", "name_zh": "授权测试路", "name_en": "Auth Test Rd"},
                extra_headers={"X-Editor-Token": secret},
            )
            self.assertEqual(st, 200)
            self.assertEqual(json.loads(raw)["summary"]["renamed"], 1)

            # 6. Authenticated via session cookie resets cleanly
            st, _, raw = _http_req(
                auth_url,
                "/api/overrides/reset",
                method="POST",
                body={"ids": ["RD00001"]},
                extra_headers={"Cookie": cookie_pair},
            )
            self.assertEqual(st, 200)
            self.assertEqual(json.loads(raw)["summary"]["total"], 0)

            # 7. Health with token reports authenticated=True
            st, _, raw = _http_req(auth_url, "/api/health", extra_headers={"X-Editor-Token": secret})
            self.assertEqual(st, 200)
            self.assertTrue(json.loads(raw)["authenticated"])
        finally:
            auth_srv.shutdown()
            auth_srv.server_close()

    def test_06_global_copy_rule_audit(self) -> None:
        """Audit visible UI copy in index.html & user-facing messages against forbidden internal jargon."""
        forbidden = [
            "FRNV",
            "TGE0",
            "compile_nav_graph",
            "F1-F7",
            "PROPOSED",
            "EXISTING",
            "JSON",
            "override",
            "payload",
            "fallback",
            "voxel",
            "MCA",
        ]
        html = (EDITOR_DIR / "static/index.html").read_text(encoding="utf-8")
        # Strip script/link tags and HTML attributes to audit visible text + title/placeholder/aria-label
        visible_attrs = re.findall(r'(?:title|placeholder|aria-label)="([^"]*)"', html)
        stripped = re.sub(r"<script[^>]*>.*?</script>", "", html, flags=re.S)
        stripped = re.sub(r"<[^>]+>", " ", stripped)
        audit_blob = stripped + "\n" + "\n".join(visible_attrs)

        for term in forbidden:
            self.assertNotRegex(
                audit_blob,
                re.compile(r"\b" + re.escape(term) + r"\b", re.IGNORECASE),
                f"Forbidden internal jargon {term!r} found in visible index.html copy!",
            )
        # Also verify standalone "API" or "v5" does not appear in visible UI
        self.assertNotRegex(audit_blob, re.compile(r"\b(?:API|v5)\b", re.IGNORECASE))

        # Audit ALL 35,664 corridors' cleaned naming_basis for ZERO raw block IDs / colon / snake_case leaks (P1-1)
        from store import _clean_naming_basis
        bad_basis = []
        for rd in self.srv.store.roads:
            raw_b = str(rd.get("naming_basis") or "")
            if not raw_b:
                continue
            cleaned = _clean_naming_basis(raw_b)
            if re.search(r"[a-z]+:[a-z0-9_]+|[a-z0-9]+_[a-z0-9_]+|@\s*\(", cleaned, re.IGNORECASE):
                bad_basis.append((rd.get("road_id"), cleaned))
        self.assertEqual(bad_basis, [], f"Technical tokens leaked in naming_basis: {bad_basis[:5]}")


class TestCompileNavGraphOverrideHook(unittest.TestCase):
    """End-to-end isolated fixture test for compile_nav_graph.py's override hook."""

    def _build_fixture_repo(self, root: Path) -> None:
        (root / "work/nav_recon/roads").mkdir(parents=True, exist_ok=True)
        (root / "work/nav_recon/roadmap").mkdir(parents=True, exist_ok=True)
        (root / "work/nav_recon/signs_transit").mkdir(parents=True, exist_ok=True)

        # Create 3 flat verified road segments along X axis:
        # S1: (0,64,0)->(40,64,0)   RD_KEEP   (will be renamed by exact ID)
        # S2: (40,64,0)->(80,64,0)  RD_HIDE   (will be hidden/purged)
        # S3: (0,64,50)->(40,64,50) RD_SHIFT  (will be renamed via centroid match from old ID RD_OLD_999)
        xs, ys, zs, fls, vks = [], [], [], [], []
        for x in range(-2, 83):
            for z in (-1, 0, 1):
                xs.append(x); ys.append(64); zs.append(z); fls.append(0); vks.append(1)
        for x in range(-2, 43):
            for z in (49, 50, 51):
                xs.append(x); ys.append(64); zs.append(z); fls.append(0); vks.append(1)

        np.savez_compressed(
            root / "work/nav_recon/roads/_verified_road_voxels.npz",
            x=np.array(xs, dtype=np.int32),
            y=np.array(ys, dtype=np.int16),
            z=np.array(zs, dtype=np.int32),
            flags=np.array(fls, dtype=np.uint16),
            vkind=np.array(vks, dtype=np.uint8),
        )

        roads_raw = {
            "junctions": [
                {"id": "J0", "x": 0, "y": 64, "z": 0, "layer": "surface"},
                {"id": "J1", "x": 40, "y": 64, "z": 0, "layer": "surface"},
                {"id": "J2", "x": 80, "y": 64, "z": 0, "layer": "surface"},
                {"id": "J3", "x": 0, "y": 64, "z": 50, "layer": "surface"},
                {"id": "J4", "x": 40, "y": 64, "z": 50, "layer": "surface"},
            ],
            "segments": [
                {
                    "id": "S1",
                    "start_junction": "J0",
                    "end_junction": "J1",
                    "polyline": [[0, 64, 0], [20, 64, 0], [40, 64, 0]],
                    "length_m": 40.0,
                    "width_mean_m": 6.0,
                    "passability": "drivable_standard",
                    "geometry_type": "flat_avenue",
                    "archetype": "urban_marked_avenue",
                },
                {
                    "id": "S2",
                    "start_junction": "J1",
                    "end_junction": "J2",
                    "polyline": [[40, 64, 0], [60, 64, 0], [80, 64, 0]],
                    "length_m": 40.0,
                    "width_mean_m": 6.0,
                    "passability": "drivable_standard",
                    "geometry_type": "elevated_viaduct",
                    "archetype": "bridge_viaduct",
                },
                {
                    "id": "S3",
                    "start_junction": "J3",
                    "end_junction": "J4",
                    "polyline": [[0, 64, 50], [20, 64, 50], [40, 64, 50]],
                    "length_m": 40.0,
                    "width_mean_m": 6.0,
                    "passability": "drivable_standard",
                    "geometry_type": "flat_avenue",
                    "archetype": "urban_marked_avenue",
                },
            ],
        }
        (root / "work/nav_recon/roads/roads_raw.json").write_text(
            json.dumps(roads_raw), encoding="utf-8"
        )

        named = {
            "roads": [
                {
                    "road_id": "RD_KEEP",
                    "segment_ids": ["S1"],
                    "polyline": [[0, 64, 0], [20, 64, 0], [40, 64, 0]],
                    "bbox": [0, 64, 0, 40, 64, 0],
                    "name_status": "PROPOSED",
                    "name_origin": "PROPOSED_LOCAL",
                    "name_zh": "旧测试路",
                    "name_en": "Old Test Rd",
                },
                {
                    "road_id": "RD_HIDE",
                    "segment_ids": ["S2"],
                    "polyline": [[40, 64, 0], [60, 64, 0], [80, 64, 0]],
                    "bbox": [40, 64, 0, 80, 64, 0],
                    "name_status": "PROPOSED",
                    "name_origin": "PROPOSED_LOCAL",
                    "name_zh": "假高架路",
                    "name_en": "Fake Viaduct",
                },
                {
                    "road_id": "RD_SHIFT",
                    "segment_ids": ["S3"],
                    "polyline": [[0, 64, 50], [20, 64, 50], [40, 64, 50]],
                    "bbox": [0, 64, 50, 40, 64, 50],
                    "name_status": "PROPOSED",
                    "name_origin": "PROPOSED_LOCAL",
                    "name_zh": "漂移原路",
                    "name_en": "Shifted Orig Rd",
                },
            ],
            "station_exits_snapped": [],
        }
        (root / "work/nav_recon/roadmap/road_network_named.json").write_text(
            json.dumps(named, ensure_ascii=False), encoding="utf-8"
        )
        (root / "work/nav_recon/signs_transit/transit_exits.json").write_text(
            json.dumps({"stations": [], "routes": []}), encoding="utf-8"
        )

    def test_noop_and_overrides_in_compile_graph(self) -> None:
        with tempfile.TemporaryDirectory(prefix="frankrail_cng_test_") as td:
            root = Path(td)
            self._build_fixture_repo(root)

            # 1. Baseline compile (no override file)
            out_base = root / "out_base.bin.gz"
            st_base = cng.compile_graph(root, out_base)
            self.assertEqual(st_base["total_edges"], 3)
            self.assertFalse(st_base["overrides_applied"]["loaded"])

            # 2. Empty override file -> 100% no-op (exact same version_hash!)
            empty_ov = root / "empty_ov.json"
            empty_ov.write_text(json.dumps({"version": 1, "overrides": {}}), encoding="utf-8")
            out_empty = root / "out_empty.bin.gz"
            st_empty = cng.compile_graph(root, out_empty, overrides_path=empty_ov)
            self.assertEqual(st_base["version_hash"], st_empty["version_hash"])

            # 3. Real overrides: rename RD_KEEP, hide RD_HIDE, centroid-match shifted RD_OLD_999 -> RD_SHIFT
            ov_file = root / "work/nav_recon/roadmap/road_name_overrides.json"
            ov_file.write_text(
                json.dumps(
                    {
                        "version": 1,
                        "overrides": {
                            "RD_KEEP": {
                                "name_zh": "审定龙门大道",
                                "name_en": "Verified Longmen Ave",
                                "hidden": False,
                                "centroid": [20.0, 64.0, 0.0],
                            },
                            "RD_HIDE": {
                                "name_zh": "假高架路",
                                "name_en": "Fake Viaduct",
                                "hidden": True,
                                "centroid": [60.0, 64.0, 0.0],
                            },
                            "RD_OLD_999": {
                                "name_zh": "质心匹配新街",
                                "name_en": "Centroid Matched St",
                                "hidden": False,
                                "centroid": [21.5, 64.0, 51.0],
                            },
                        },
                    },
                    ensure_ascii=False,
                ),
                encoding="utf-8",
            )
            out_ov = root / "out_ov.bin.gz"
            st_ov = cng.compile_graph(root, out_ov)

            self.assertTrue(st_ov["overrides_applied"]["loaded"])
            self.assertEqual(st_ov["overrides_applied"]["renamed"], 2)
            self.assertEqual(st_ov["overrides_applied"]["hidden_corridors"], 1)
            self.assertEqual(st_ov["overrides_applied"]["centroid_matched"], 1)
            self.assertEqual(st_ov["total_edges"], 2)
            self.assertEqual(st_ov["nodes"], 4)  # J2 orphan compacted cleanly!

            strings, edges = _decode_frnv_strings_and_edges(out_ov)
            names_zh = {e["name_zh"] for e in edges}
            names_en = {e["name_en"] for e in edges}
            self.assertIn("审定龙门大道", names_zh)
            self.assertIn("Verified Longmen Ave", names_en)
            self.assertIn("质心匹配新街", names_zh)
            self.assertIn("Centroid Matched St", names_en)
            self.assertNotIn("假高架路", strings)
            self.assertTrue(all(not e["proposed"] for e in edges))

    def test_fast_patch_nav_graph_matches_compile(self) -> None:
        with tempfile.TemporaryDirectory(prefix="frankrail_fpng_test_") as td:
            root = Path(td)
            self._build_fixture_repo(root)

            base_bin = root / "base.bin.gz"
            st_base = cng.compile_graph(root, base_bin)

            edge_map = root / "edge_map.json.gz"
            em_st = fpng.build_edge_map(
                base_bin,
                root / "work/nav_recon/roadmap/road_network_named.json",
                root / "work/nav_recon/roads/roads_raw.json",
                edge_map,
            )
            self.assertEqual(em_st["unmatched_edges"], 0)

            # 1. Empty overrides -> exact identical version_hash
            empty_ov = root / "empty.json"
            empty_ov.write_text(json.dumps({"version": 1, "overrides": {}}), encoding="utf-8")
            out_noop = root / "noop.bin.gz"
            st_noop = fpng.patch_nav_graph(
                base_bin, edge_map, root / "work/nav_recon/roadmap/road_network_named.json", empty_ov, out_noop
            )
            self.assertEqual(st_noop["version_hash"], st_base["version_hash"])

            # 2. Rename + Hide + Centroid match
            ov_file = root / "ov.json"
            ov_file.write_text(
                json.dumps(
                    {
                        "version": 1,
                        "overrides": {
                            "RD_KEEP": {"name_zh": "快速审定大道", "name_en": "Fast Verified Ave", "hidden": False},
                            "RD_HIDE": {"name_zh": "假高架路", "name_en": "Fake Viaduct", "hidden": True},
                            "RD_OLD_999": {
                                "name_zh": "快速质心路",
                                "name_en": "Fast Centroid Rd",
                                "hidden": False,
                                "centroid": [21.0, 64.0, 50.5],
                            },
                        },
                    },
                    ensure_ascii=False,
                ),
                encoding="utf-8",
            )
            out_pat = root / "patched.bin.gz"
            st_pat = fpng.patch_nav_graph(
                base_bin, edge_map, root / "work/nav_recon/roadmap/road_network_named.json", ov_file, out_pat
            )
            self.assertEqual(st_pat["total_edges"], 2)
            self.assertEqual(st_pat["nodes"], 4)
            self.assertEqual(st_pat["overrides_applied"]["renamed"], 2)
            self.assertEqual(st_pat["overrides_applied"]["hidden_corridors"], 1)
            self.assertEqual(st_pat["overrides_applied"]["centroid_matched"], 1)

            strings, edges = _decode_frnv_strings_and_edges(out_pat)
            self.assertIn("快速审定大道", strings)
            self.assertIn("快速质心路", strings)
            self.assertNotIn("假高架路", strings)
            self.assertTrue(all(not e["proposed"] for e in edges))

            # 3. Heart Lake forbidden check
            bad_ov = root / "bad.json"
            bad_ov.write_text(
                json.dumps({"version": 1, "overrides": {"RD_KEEP": {"name_zh": "心湖路", "name_en": "Heart Lake Rd"}}}),
                encoding="utf-8",
            )
            with self.assertRaises(ValueError):
                fpng.patch_nav_graph(
                    base_bin, edge_map, root / "work/nav_recon/roadmap/road_network_named.json", bad_ov, root / "bad.bin.gz"
                )


if __name__ == "__main__":
    unittest.main(verbosity=2)
