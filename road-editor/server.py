#!/usr/bin/env python3
"""
FrankRail Road Atlas Visual Editor — Python 3 stdlib ThreadingHTTPServer.

Launch:
  python frankrail-nav/road-editor/server.py
  python frankrail-nav/road-editor/server.py --port 18420 --host 0.0.0.0 --auth-token <SECRET> --local-server1
"""

from __future__ import annotations

import argparse
import collections
import gzip
import hashlib
import hmac
import json
import mimetypes
import os
import sys
import threading
import time
import urllib.parse
from http import HTTPStatus
from http.cookies import SimpleCookie
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Optional

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

from store import RoadAtlasStore

STATIC_DIR = HERE / "static"
SESSION_COOKIE_NAME = "frankrail_editor_session"
AUTH_FAIL_WINDOW_SEC = 300.0
AUTH_FAIL_MAX = 20


def _compute_session_sig(auth_token: str) -> str:
    return hmac.new(
        auth_token.encode("utf-8"),
        b"frankrail-road-editor-session-v1",
        hashlib.sha256,
    ).hexdigest()


class RoadEditorHTTPServer(ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(
        self,
        server_address: tuple[str, int],
        store: RoadAtlasStore,
        auth_token: Optional[str] = None,
    ) -> None:
        self.store = store
        tok = (auth_token or "").strip()
        self.auth_token: Optional[str] = tok if tok else None
        self.session_sig: Optional[str] = _compute_session_sig(tok) if tok else None
        self._auth_fail_lock = threading.Lock()
        self._auth_fails: dict[str, collections.deque[float]] = collections.defaultdict(collections.deque)
        super().__init__(server_address, RoadEditorHandler)

    def check_rate_limit(self, client_ip: str) -> bool:
        now = time.monotonic()
        with self._auth_fail_lock:
            dq = self._auth_fails[client_ip]
            while dq and now - dq[0] > AUTH_FAIL_WINDOW_SEC:
                dq.popleft()
            return len(dq) < AUTH_FAIL_MAX

    def record_auth_fail(self, client_ip: str) -> None:
        now = time.monotonic()
        with self._auth_fail_lock:
            dq = self._auth_fails[client_ip]
            dq.append(now)
            while dq and now - dq[0] > AUTH_FAIL_WINDOW_SEC:
                dq.popleft()

    def clear_auth_fails(self, client_ip: str) -> None:
        with self._auth_fail_lock:
            self._auth_fails.pop(client_ip, None)


class RoadEditorHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
        msg = format % args
        if "/api/jobs/" in msg or "/static/" in msg:
            return
        sys.stderr.write(f"[road-editor] {self.address_string()} {msg}\n")

    @property
    def store(self) -> RoadAtlasStore:
        return self.server.store  # type: ignore[attr-defined]

    @property
    def auth_token(self) -> Optional[str]:
        return self.server.auth_token  # type: ignore[attr-defined]

    @property
    def session_sig(self) -> Optional[str]:
        return self.server.session_sig  # type: ignore[attr-defined]

    def _client_ip(self) -> str:
        xff = (self.headers.get("CF-Connecting-IP") or self.headers.get("X-Forwarded-For") or "").split(",")[0].strip()
        return xff or (self.client_address[0] if self.client_address else "unknown")

    def _is_authenticated(self) -> bool:
        tok = self.auth_token
        if not tok:
            return True
        hdr = (self.headers.get("X-Editor-Token") or "").strip()
        if hdr and hmac.compare_digest(hdr, tok):
            return True
        cookie_hdr = self.headers.get("Cookie") or ""
        if cookie_hdr and self.session_sig:
            ck: SimpleCookie = SimpleCookie()
            try:
                ck.load(cookie_hdr)
                morsel = ck.get(SESSION_COOKIE_NAME)
                if morsel is not None and hmac.compare_digest(morsel.value, self.session_sig):
                    return True
            except Exception:
                pass
        return False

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
        if self.command != "HEAD":
            self.wfile.write(body)

    def _send_json(
        self,
        status: int,
        obj: Any,
        *,
        allow_gzip: bool = False,
        extra_headers: Optional[list[tuple[str, str]]] = None,
    ) -> None:
        raw = json.dumps(obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        if allow_gzip and len(raw) > 2048 and self._accepts_gzip():
            self._send_bytes(
                status,
                "application/json; charset=utf-8",
                gzip.compress(raw, 5),
                gzipped=True,
                extra_headers=extra_headers,
            )
        else:
            self._send_bytes(
                status,
                "application/json; charset=utf-8",
                raw,
                extra_headers=extra_headers,
            )

    def _read_json_body(self) -> Any:
        cl = int(self.headers.get("Content-Length") or "0")
        if cl <= 0:
            return {}
        if cl > 20 * 1024 * 1024:
            raise ValueError("请求数据过大，请分批提交")
        raw = self.rfile.read(cl)
        return json.loads(raw.decode("utf-8"))

    def _serve_static(self, rel_path: str) -> None:
        safe = (STATIC_DIR / rel_path.lstrip("/")).resolve()
        try:
            safe.relative_to(STATIC_DIR.resolve())
        except ValueError:
            self._send_json(HTTPStatus.FORBIDDEN, {"error": "禁止访问此路径"})
            return
        if not safe.is_file():
            self._send_json(HTTPStatus.NOT_FOUND, {"error": "页面资源不存在"})
            return
        ctype, _ = mimetypes.guess_type(str(safe))
        if safe.suffix == ".js":
            ctype = "application/javascript; charset=utf-8"
        elif safe.suffix == ".css":
            ctype = "text/css; charset=utf-8"
        elif safe.suffix == ".html":
            ctype = "text/html; charset=utf-8"
        elif safe.suffix == ".svg":
            ctype = "image/svg+xml"
        else:
            ctype = ctype or "application/octet-stream"

        data = safe.read_bytes()
        if (
            len(data) > 1024
            and self._accepts_gzip()
            and (ctype.startswith("text/") or "javascript" in ctype or "svg" in ctype)
        ):
            self._send_bytes(HTTPStatus.OK, ctype, gzip.compress(data, 5), gzipped=True, cache_control="no-cache")
        else:
            self._send_bytes(HTTPStatus.OK, ctype, data, cache_control="no-cache")

    def do_HEAD(self) -> None:
        self.do_GET()

    def do_GET(self) -> None:
        parsed = urllib.parse.urlsplit(self.path)
        path = parsed.path
        qs = urllib.parse.parse_qs(parsed.query)

        if path == "/" or path == "/index.html":
            self._serve_static("index.html")
            return
        if path.startswith("/static/"):
            self._serve_static(path[len("/static/") :])
            return
        if path == "/favicon.ico":
            self._send_bytes(HTTPStatus.NO_CONTENT, "image/x-icon", b"")
            return

        if path == "/api/health":
            self._send_json(HTTPStatus.OK, {
                "ok": True,
                "roads": len(self.store.roads),
                "overrides": len(self.store.overrides),
                "readonly": self.store.readonly,
                "auth_required": bool(self.auth_token),
                "authenticated": self._is_authenticated(),
                "startup_ms": self.store.startup_ms,
            })
            return

        if path == "/api/bootstrap":
            boot = self.store.get_bootstrap()
            boot["auth_required"] = bool(self.auth_token)
            boot["authenticated"] = self._is_authenticated()
            boot["local_server1"] = self.store.local_server1
            self._send_json(HTTPStatus.OK, boot, allow_gzip=True)
            return

        if path in ("/api/geometry.bin", "/api/geom.bin"):
            gz = self._accepts_gzip()
            blob = self.store.get_geometry_bytes(gzipped=gz)
            self._send_bytes(
                HTTPStatus.OK,
                "application/octet-stream",
                blob,
                gzipped=gz,
                cache_control="public, max-age=3600",
            )
            return

        if path == "/api/meta.json":
            gz = self._accepts_gzip()
            blob = self.store.get_meta_bytes(gzipped=gz)
            self._send_bytes(
                HTTPStatus.OK,
                "application/json; charset=utf-8",
                blob,
                gzipped=gz,
                cache_control="public, max-age=3600",
            )
            return

        if path == "/api/transit.json":
            gz = self._accepts_gzip()
            blob = self.store.get_transit_bytes(gzipped=gz)
            self._send_bytes(
                HTTPStatus.OK,
                "application/json; charset=utf-8",
                blob,
                gzipped=gz,
                cache_control="public, max-age=3600",
            )
            return

        if path == "/api/overrides":
            self._send_json(HTTPStatus.OK, {
                "overrides": self.store.overrides,
                "summary": self.store.get_override_summary(),
            })
            return

        if path == "/api/search":
            q = (qs.get("q") or [""])[0]
            flt = (qs.get("filter") or ["all"])[0]
            try:
                limit = int((qs.get("limit") or ["80"])[0])
            except ValueError:
                limit = 80
            self._send_json(HTTPStatus.OK, self.store.search(q, flt, limit), allow_gzip=True)
            return

        if path.startswith("/api/corridor/"):
            rest = path[len("/api/corridor/") :]
            if rest.endswith("/connected"):
                rid = urllib.parse.unquote(rest[: -len("/connected")]).strip("/")
                mode = (qs.get("mode") or ["same_name"])[0]
                ids = self.store.get_connected_corridors(rid, mode=mode)
                self._send_json(HTTPStatus.OK, {"id": rid, "mode": mode, "ids": ids, "count": len(ids)})
                return
            rid = urllib.parse.unquote(rest).strip("/")
            detail = self.store.get_corridor_detail(rid)
            if detail is None:
                self._send_json(HTTPStatus.NOT_FOUND, {"error": "未找到对应路段"})
            else:
                self._send_json(HTTPStatus.OK, detail)
            return

        if path.startswith("/api/basemap/") and path.endswith(".png"):
            bm_id = urllib.parse.unquote(path[len("/api/basemap/") : -4])
            png = self.store.get_basemap_png(bm_id)
            if png is None:
                self._send_json(HTTPStatus.NOT_FOUND, {"error": "地形底图暂不可用"})
            else:
                self._send_bytes(HTTPStatus.OK, "image/png", png, cache_control="public, max-age=86400")
            return

        if path.startswith("/api/jobs/"):
            job_id = urllib.parse.unquote(path[len("/api/jobs/") :]).strip("/")
            job = self.store.get_job(job_id)
            if job is None:
                self._send_json(HTTPStatus.NOT_FOUND, {"error": "未找到对应任务记录"})
            else:
                self._send_json(HTTPStatus.OK, job)
            return

        self._send_json(HTTPStatus.NOT_FOUND, {"error": "请求地址不存在"})

    def do_POST(self) -> None:
        parsed = urllib.parse.urlsplit(self.path)
        path = parsed.path
        try:
            body = self._read_json_body()
        except Exception:
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": "提交的数据格式不正确"})
            return

        # Authentication endpoints (handled before write-gate)
        if path == "/api/auth/verify":
            tok = self.auth_token
            if not tok:
                self._send_json(HTTPStatus.OK, {"ok": True, "auth_required": False, "authenticated": True})
                return
            ip = self._client_ip()
            if not self.server.check_rate_limit(ip):  # type: ignore[attr-defined]
                self._send_json(HTTPStatus.TOO_MANY_REQUESTS, {"ok": False, "error": "口令尝试次数过多，请稍后再试"})
                return
            cand = ""
            if isinstance(body, dict):
                cand = str(body.get("passcode") or body.get("token") or "").strip()
            if not cand:
                cand = (self.headers.get("X-Editor-Token") or "").strip()
            if cand and hmac.compare_digest(cand, tok):
                self.server.clear_auth_fails(ip)  # type: ignore[attr-defined]
                cookie_val = (
                    f"{SESSION_COOKIE_NAME}={self.session_sig}; "
                    "Path=/; HttpOnly; SameSite=Lax; Max-Age=2592000"
                )
                self._send_json(
                    HTTPStatus.OK,
                    {"ok": True, "auth_required": True, "authenticated": True},
                    extra_headers=[("Set-Cookie", cookie_val)],
                )
            else:
                self.server.record_auth_fail(ip)  # type: ignore[attr-defined]
                self._send_json(HTTPStatus.UNAUTHORIZED, {"ok": False, "error": "编辑口令不正确，请重新输入"})
            return

        if path == "/api/auth/logout":
            cookie_val = f"{SESSION_COOKIE_NAME}=; Path=/; HttpOnly; SameSite=Lax; Max-Age=0"
            self._send_json(
                HTTPStatus.OK,
                {"ok": True, "auth_required": bool(self.auth_token), "authenticated": not bool(self.auth_token)},
                extra_headers=[("Set-Cookie", cookie_val)],
            )
            return

        # Enforce read-only mode & write-operation passcode auth gate on ALL mutating endpoints
        if self.store.readonly:
            self._send_json(HTTPStatus.FORBIDDEN, {"error": "当前处于只读浏览模式，无法修改数据"})
            return
        if self.auth_token and not self._is_authenticated():
            self._send_json(
                HTTPStatus.UNAUTHORIZED,
                {"error": "请先输入管理员编辑口令以解锁编辑权限", "auth_required": True},
            )
            return

        try:
            if path in ("/api/overrides", "/api/override", "/api/overrides/batch"):
                items = body.get("items") if isinstance(body, dict) else None
                if items is None and isinstance(body, dict) and "id" in body:
                    items = [body]
                res = self.store.apply_edits(items or [])
                self._send_json(HTTPStatus.OK, res)
                return

            if path in ("/api/overrides/reset", "/api/reset"):
                ids = body.get("ids") if isinstance(body, dict) else None
                if ids is None and isinstance(body, dict) and "id" in body:
                    ids = [body["id"]]
                res = self.store.reset_corridors(ids or [])
                self._send_json(HTTPStatus.OK, res)
                return

            if path in ("/api/overrides/snapshot", "/api/undo", "/api/redo"):
                items = body.get("items") if isinstance(body, dict) else None
                res = self.store.restore_snapshot(items or [])
                self._send_json(HTTPStatus.OK, res)
                return

            if path == "/api/compile":
                job = self.store.start_compile_job()
                self._send_json(HTTPStatus.ACCEPTED, job)
                return

            if path == "/api/publish":
                confirm = bool(isinstance(body, dict) and body.get("confirm") is True)
                job = self.store.start_publish_job(confirm=confirm)
                self._send_json(HTTPStatus.ACCEPTED, job)
                return

            self._send_json(HTTPStatus.NOT_FOUND, {"error": "请求地址不存在"})
        except PermissionError as exc:
            self._send_json(HTTPStatus.FORBIDDEN, {"error": str(exc)})
        except KeyError as exc:
            self._send_json(HTTPStatus.NOT_FOUND, {"error": str(exc).strip("'")})
        except ValueError as exc:
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": str(exc)})
        except Exception:
            self._send_json(HTTPStatus.INTERNAL_SERVER_ERROR, {"error": "服务处理异常，请稍后重试"})


def create_server(
    host: str = "127.0.0.1",
    port: int = 18420,
    repo_root: Optional[Path] = None,
    overrides_path: Optional[Path] = None,
    tiles_dir: Optional[Path] = None,
    readonly: bool = False,
    auth_token: Optional[str] = None,
    local_server1: bool = False,
    compile_mode: str = "auto",
) -> RoadEditorHTTPServer:
    root = repo_root.resolve() if repo_root is not None else HERE.parents[1]
    store = RoadAtlasStore(
        repo_root=root,
        overrides_path=overrides_path,
        tiles_dir=tiles_dir,
        readonly=readonly,
        local_server1=local_server1,
        compile_mode=compile_mode,
    )
    return RoadEditorHTTPServer((host, port), store, auth_token=auth_token)


def main(argv: Optional[list[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="FrankRail Road Atlas Visual Editor Server")
    parser.add_argument("--host", default="127.0.0.1", help="Bind host (default: 127.0.0.1)")
    parser.add_argument("--port", type=int, default=18420, help="Bind port (default: 18420)")
    parser.add_argument("--readonly", action="store_true", help="Run in read-only inspection mode")
    parser.add_argument("--repo-root", "--data-root", dest="repo_root", default=None, help="Repository or deployment root path")
    parser.add_argument("--overrides", default=None, help="Custom overrides file path")
    parser.add_argument("--tiles-dir", default=None, help="Optional directory containing baked L2..L4 overview tiles")
    parser.add_argument(
        "--auth-token",
        default=None,
        help="Optional write-operation passcode (defaults to FRANKRAIL_EDITOR_TOKEN env var)",
    )
    parser.add_argument(
        "--local-server1",
        action="store_true",
        help="Publish directly into local server1 config & trigger localhost nav reload",
    )
    parser.add_argument(
        "--compile-mode",
        choices=("auto", "fast", "full"),
        default="auto",
        help="Nav graph compile strategy (default: auto)",
    )
    args = parser.parse_args(argv)

    token = args.auth_token if args.auth_token is not None else os.environ.get("FRANKRAIL_EDITOR_TOKEN", "")

    srv = create_server(
        host=args.host,
        port=args.port,
        repo_root=Path(args.repo_root) if args.repo_root else None,
        overrides_path=Path(args.overrides) if args.overrides else None,
        tiles_dir=Path(args.tiles_dir) if args.tiles_dir else None,
        readonly=args.readonly,
        auth_token=token or None,
        local_server1=args.local_server1,
        compile_mode=args.compile_mode,
    )
    st = srv.store
    flags = []
    if st.readonly:
        flags.append("READ-ONLY")
    if srv.auth_token:
        flags.append("AUTH-PROTECTED")
    if st.local_server1:
        flags.append("LOCAL-SERVER1")
    mode_tag = f" [{' | '.join(flags)}]" if flags else ""
    print(
        f"FrankRail Road Atlas Editor ready{mode_tag}: http://{args.host}:{srv.server_port}/ "
        f"({len(st.roads):,d} corridors indexed in {st.startup_ms:.0f} ms, "
        f"{len(st.overrides)} active edits)",
        flush=True,
    )
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        srv.server_close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
