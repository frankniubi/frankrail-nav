#!/usr/bin/env python3
"""FrankRail Navigation AI Judge & Silent ML Road Optimizer HTTP Service.

Pure Python 3 stdlib ThreadingHTTPServer (< 1s startup, zero pip deps).
Binds to 127.0.0.1:18421 by default and is reverse-proxy friendly under
`https://mtrmap.mcbar.cc/nav-judge/`.

Endpoints (accepted both at `/...` and `/nav-judge/...`):
  - GET  /  (or /index.html)      Live observability dashboard
  - GET  /api/health
  - GET  /api/dashboard           Live Embedding + Judge + ML snapshot (gzip)
  - GET  /api/dashboard/exits     Searchable/filterable 1,213 exits table
  - POST /api/dashboard/similarity Interactive 192-dim cosine + Top-8 lab
  - POST /api/judge
  - POST /api/classify-exit
  - POST /api/telemetry
  - GET  /api/ml-weights (ETag + 304 + gzip)

Configuration is read strictly from environment variables (`NAV_JUDGE_*`).
"""

from __future__ import annotations

import argparse
import collections
import gzip
import json
import signal
import sys
import threading
import time
import urllib.parse
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Optional

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

from config import JudgeConfig, load_config
from judge_engine import JudgeEngine
from ml_road_optimizer import MlRoadOptimizer


class SlidingWindowRateLimiter:
    """Thread-safe per-IP 60-second sliding-window rate limiter."""

    def __init__(self, max_per_min: int) -> None:
        self.max_per_min = max(1, int(max_per_min))
        self._lock = threading.Lock()
        self._hits: dict[str, collections.deque[float]] = collections.defaultdict(collections.deque)

    def allow(self, ip: str) -> bool:
        now = time.monotonic()
        cutoff = now - 60.0
        with self._lock:
            dq = self._hits[ip]
            while dq and dq[0] < cutoff:
                dq.popleft()
            if len(dq) >= self.max_per_min:
                return False
            dq.append(now)
            if len(self._hits) > 4096:
                stale = [k for k, v in self._hits.items() if not v or v[-1] < cutoff]
                for k in stale:
                    self._hits.pop(k, None)
            return True


def _normalize_route_path(raw_path: str) -> str:
    p = urllib.parse.urlsplit(raw_path).path
    if p.startswith("/nav-judge/"):
        p = p[len("/nav-judge") :]
    elif p == "/nav-judge":
        p = "/"
    return p


class NavJudgeHTTPServer(ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(
        self,
        server_address: tuple[str, int],
        cfg: JudgeConfig,
        engine: JudgeEngine,
        ml: MlRoadOptimizer,
    ) -> None:
        self.cfg = cfg
        self.engine = engine
        self.ml = ml
        self.started_at = time.time()
        self.judge_limiter = SlidingWindowRateLimiter(cfg.rate_limit_per_min)
        self.telemetry_limiter = SlidingWindowRateLimiter(cfg.telemetry_rate_limit_per_min)
        super().__init__(server_address, NavJudgeHandler)


class NavJudgeHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
        msg = format % args
        if "/api/health" in msg:
            return
        sys.stderr.write(f"[nav-judge] {self.address_string()} {msg}\n")

    @property
    def cfg(self) -> JudgeConfig:
        return self.server.cfg  # type: ignore[attr-defined]

    @property
    def engine(self) -> JudgeEngine:
        return self.server.engine  # type: ignore[attr-defined]

    @property
    def ml(self) -> MlRoadOptimizer:
        return self.server.ml  # type: ignore[attr-defined]

    def _client_ip(self) -> str:
        xff = (self.headers.get("CF-Connecting-IP") or self.headers.get("X-Forwarded-For") or "").split(",")[0].strip()
        return xff or (self.client_address[0] if self.client_address else "unknown")

    def _accepts_gzip(self) -> bool:
        return "gzip" in (self.headers.get("Accept-Encoding") or "").lower()

    def _send_bytes(
        self,
        status: int,
        content_type: str,
        body: bytes,
        *,
        gzipped: bool = False,
        cache_control: str = "no-store",
        extra_headers: Optional[list[tuple[str, str]]] = None,
    ) -> None:
        self.send_response(status)
        if content_type:
            self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", cache_control)
        self.send_header("X-Content-Type-Options", "nosniff")
        if gzipped:
            self.send_header("Content-Encoding", "gzip")
            self.send_header("Vary", "Accept-Encoding")
        if extra_headers:
            for k, v in extra_headers:
                self.send_header(k, v)
        self.end_headers()
        if self.command != "HEAD" and body:
            self.wfile.write(body)

    def _send_json(
        self,
        status: int,
        obj: Any,
        *,
        allow_gzip: bool = False,
        cache_control: str = "no-store",
        extra_headers: Optional[list[tuple[str, str]]] = None,
    ) -> None:
        raw = json.dumps(obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        if allow_gzip and len(raw) > 1024 and self._accepts_gzip():
            self._send_bytes(
                status,
                "application/json; charset=utf-8",
                gzip.compress(raw, 5),
                gzipped=True,
                cache_control=cache_control,
                extra_headers=extra_headers,
            )
        else:
            self._send_bytes(
                status,
                "application/json; charset=utf-8",
                raw,
                cache_control=cache_control,
                extra_headers=extra_headers,
            )

    def _read_json_body(self) -> dict[str, Any]:
        cl = int(self.headers.get("Content-Length") or "0")
        if cl <= 0:
            return {}
        if cl > self.cfg.max_body_bytes:
            raise ValueError("payload too large")
        raw = self.rfile.read(cl)
        obj = json.loads(raw.decode("utf-8"))
        if not isinstance(obj, dict):
            raise ValueError("JSON body must be an object")
        return obj

    def do_HEAD(self) -> None:
        self.do_GET()

    def do_GET(self) -> None:
        parsed = urllib.parse.urlsplit(self.path)
        path = _normalize_route_path(self.path)

        if path in ("/", "", "/index.html"):
            dash_file = HERE / "static" / "dashboard.html"
            if not dash_file.is_file():
                self._send_json(HTTPStatus.NOT_FOUND, {"error": "dashboard_not_found"})
                return
            raw = dash_file.read_bytes()
            if len(raw) > 1024 and self._accepts_gzip():
                self._send_bytes(
                    HTTPStatus.OK,
                    "text/html; charset=utf-8",
                    gzip.compress(raw, 5),
                    gzipped=True,
                    cache_control="no-cache",
                )
            else:
                self._send_bytes(
                    HTTPStatus.OK,
                    "text/html; charset=utf-8",
                    raw,
                    cache_control="no-cache",
                )
            return

        if path == "/api/health" or path == "/health":
            info = self.engine.health_stats()
            info["uptime_sec"] = round(time.time() - self.server.started_at, 1)  # type: ignore[attr-defined]
            self._send_json(HTTPStatus.OK, info)
            return

        if path == "/api/dashboard":
            uptime = round(time.time() - self.server.started_at, 1)  # type: ignore[attr-defined]
            snap = self.engine.dashboard_snapshot(uptime_sec=uptime)
            self._send_json(HTTPStatus.OK, snap, allow_gzip=True, cache_control="no-store")
            return

        if path == "/api/dashboard/exits":
            qs = urllib.parse.parse_qs(parsed.query, keep_blank_values=True)
            category = (qs.get("category") or [""])[0]
            q = (qs.get("q") or [""])[0]
            try:
                limit = int((qs.get("limit") or ["100"])[0])
            except ValueError:
                limit = 100
            try:
                offset = int((qs.get("offset") or ["0"])[0])
            except ValueError:
                offset = 0
            data = self.engine.query_exits(category=category, q=q, limit=limit, offset=offset)
            self._send_json(HTTPStatus.OK, data, allow_gzip=True, cache_control="no-store")
            return

        if path == "/api/ml-weights":
            payload, etag = self.ml.get_ml_weights()
            inm = (self.headers.get("If-None-Match") or "").strip()
            if inm and (inm == etag or inm == f"W/{etag}"):
                self._send_bytes(
                    HTTPStatus.NOT_MODIFIED,
                    "",
                    b"",
                    cache_control="public, max-age=30",
                    extra_headers=[("ETag", etag)],
                )
                return
            self._send_json(
                HTTPStatus.OK,
                payload,
                allow_gzip=True,
                cache_control="public, max-age=30",
                extra_headers=[("ETag", etag)],
            )
            return

        self._send_json(HTTPStatus.NOT_FOUND, {"error": "not_found"})

    def do_POST(self) -> None:
        path = _normalize_route_path(self.path)
        ip = self._client_ip()

        if path == "/api/judge":
            if not self.server.judge_limiter.allow(ip):  # type: ignore[attr-defined]
                self._send_json(
                    HTTPStatus.TOO_MANY_REQUESTS,
                    {"error": "rate_limited"},
                    extra_headers=[("Retry-After", "60")],
                )
                return
            try:
                body = self._read_json_body()
            except Exception as e:
                self._send_json(HTTPStatus.BAD_REQUEST, {"error": f"invalid_json: {e}"})
                return
            result = self.engine.judge_routes(body)
            self._send_json(HTTPStatus.OK, result)
            return

        if path == "/api/classify-exit":
            if not self.server.judge_limiter.allow(ip):  # type: ignore[attr-defined]
                self._send_json(
                    HTTPStatus.TOO_MANY_REQUESTS,
                    {"error": "rate_limited"},
                    extra_headers=[("Retry-After", "60")],
                )
                return
            try:
                body = self._read_json_body()
            except Exception as e:
                self._send_json(HTTPStatus.BAD_REQUEST, {"error": f"invalid_json: {e}"})
                return
            result = self.engine.classify_exit(body)
            self._send_json(HTTPStatus.OK, result)
            return

        if path == "/api/telemetry":
            if not self.server.telemetry_limiter.allow(ip):  # type: ignore[attr-defined]
                self._send_json(
                    HTTPStatus.TOO_MANY_REQUESTS,
                    {"error": "rate_limited"},
                    extra_headers=[("Retry-After", "60")],
                )
                return
            try:
                body = self._read_json_body()
            except Exception as e:
                self._send_json(HTTPStatus.BAD_REQUEST, {"error": f"invalid_json: {e}"})
                return
            result = self.ml.ingest_telemetry(body)
            status = HTTPStatus.OK if result.get("ok") else HTTPStatus.BAD_REQUEST
            self._send_json(status, result)
            return

        if path == "/api/dashboard/similarity":
            if not self.server.telemetry_limiter.allow(ip):  # type: ignore[attr-defined]
                self._send_json(
                    HTTPStatus.TOO_MANY_REQUESTS,
                    {"error": "rate_limited"},
                    extra_headers=[("Retry-After", "60")],
                )
                return
            try:
                body = self._read_json_body()
            except Exception as e:
                self._send_json(HTTPStatus.BAD_REQUEST, {"error": f"invalid_json: {e}"})
                return
            result = self.engine.analyze_similarity(body)
            status = HTTPStatus.OK if result.get("ok") else HTTPStatus.BAD_REQUEST
            self._send_json(status, result)
            return

        self._send_json(HTTPStatus.NOT_FOUND, {"error": "not_found"})


def create_server(cfg: Optional[JudgeConfig] = None) -> NavJudgeHTTPServer:
    resolved = cfg if cfg is not None else load_config()
    ml = MlRoadOptimizer(
        resolved.db_path,
        resolved.ml_snapshot_path,
        consolidation_interval_sec=resolved.consolidation_interval_sec,
        consolidation_event_threshold=resolved.consolidation_event_threshold,
    )
    engine = JudgeEngine(resolved, ml_optimizer=ml)
    ml.start_background_consolidation()
    return NavJudgeHTTPServer((resolved.host, resolved.port), resolved, engine, ml)


def main(argv: Optional[list[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="FrankRail Nav AI Judge & ML Road Optimizer Service")
    parser.add_argument("--host", default=None, help="Bind host (default env NAV_JUDGE_HOST or 127.0.0.1)")
    parser.add_argument("--port", type=int, default=None, help="Bind port (default env NAV_JUDGE_PORT or 18421)")
    parser.add_argument("--db-path", default=None, help="SQLite DB path")
    parser.add_argument("--semantics-path", default=None, help="Bundled exit_semantics.json path")
    args = parser.parse_args(argv)

    t0 = time.perf_counter()
    cfg = load_config(
        host=args.host,
        port=args.port,
        db_path=Path(args.db_path) if args.db_path else None,
        semantics_path=Path(args.semantics_path) if args.semantics_path else None,
    )
    srv = create_server(cfg)
    pca_ms = srv.engine.warm_dashboard_cache()
    boot_ms = (time.perf_counter() - t0) * 1000.0
    sys.stderr.write(
        f"[nav-judge] listening on http://{cfg.host}:{cfg.port} "
        f"(boot={boot_ms:.1f}ms, pca_warm={pca_ms:.1f}ms, llm_enabled={cfg.llm_enabled}, model={cfg.chat_model})\n"
    )

    def _shutdown(_signum: int, _frame: Any) -> None:
        threading.Thread(target=srv.shutdown, daemon=True).start()

    signal.signal(signal.SIGINT, _shutdown)
    if hasattr(signal, "SIGTERM"):
        signal.signal(signal.SIGTERM, _shutdown)

    try:
        srv.serve_forever()
    finally:
        srv.server_close()
        srv.engine.close()
        srv.ml.stop()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
