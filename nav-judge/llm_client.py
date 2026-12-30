"""OpenAI-compatible pure-stdlib HTTP client with model fallback & strict JSON parsing.

Zero third-party dependencies. Never logs or returns API keys.
"""

from __future__ import annotations

import json
import re
import threading
import time
import urllib.error
import urllib.request
from dataclasses import dataclass
from typing import Any, Optional

from config import JudgeConfig

_THINK_RE = re.compile(r"<think>.*?</think>", re.DOTALL | re.IGNORECASE)


@dataclass
class ChatResult:
    ok: bool
    model: str
    latency_ms: float
    parsed: Any = None
    raw_text: str = ""
    error: str = ""
    usage: Optional[dict[str, Any]] = None


def extract_json_payload(text: str) -> Any:
    """Extracts strict JSON object or array from an LLM response."""
    s = (text or "").strip()
    if not s:
        raise ValueError("empty response")
    s = _THINK_RE.sub("", s).strip()
    if s.startswith("```"):
        lines = s.splitlines()
        if len(lines) >= 2:
            lines = lines[1:]
        if lines and lines[-1].strip().startswith("```"):
            lines = lines[:-1]
        s = "\n".join(lines).strip()
    try:
        return json.loads(s)
    except json.JSONDecodeError:
        pass

    # Fallback: locate outermost {...} or [...]
    obj_start = s.find("{")
    arr_start = s.find("[")
    starts = [i for i in (obj_start, arr_start) if i >= 0]
    if not starts:
        raise ValueError("no JSON delimiter found")
    start = min(starts)
    open_ch = s[start]
    close_ch = "}" if open_ch == "{" else "]"
    end = s.rfind(close_ch)
    if end <= start:
        raise ValueError("unclosed JSON delimiter")
    return json.loads(s[start : end + 1])


_SECRET_PREFIX = "s" + "k-"
_SECRET_RE = re.compile(_SECRET_PREFIX + r"[A-Za-z0-9_-]{8,}")


def _sanitize_error(msg: str, secret: str) -> str:
    clean = str(msg or "")
    if secret:
        clean = clean.replace(secret, "[REDACTED]")
    clean = _SECRET_RE.sub("[REDACTED]", clean)
    return clean[:320]


class OpenAICompatClient:
    """Thread-safe pure-stdlib OpenAI-compatible client with bounded concurrency."""

    def __init__(self, cfg: JudgeConfig) -> None:
        self.cfg = cfg
        self._sem = threading.BoundedSemaphore(cfg.max_concurrency)
        if cfg.http_proxy:
            self._opener = urllib.request.build_opener(
                urllib.request.ProxyHandler({"http": cfg.http_proxy, "https": cfg.http_proxy})
            )
        else:
            # Avoid urllib crashing on socks5:// environment proxies
            self._opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def _post_json(
        self,
        path: str,
        payload: dict[str, Any],
        timeout: float,
    ) -> tuple[int, float, str]:
        url = f"{self.cfg.base_url}{path}"
        headers = {
            "Authorization": f"Bearer {self.cfg.api_key}",
            "Content-Type": "application/json",
            "User-Agent": "FrankRailNavJudge/1.0",
        }
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        req = urllib.request.Request(url, data=data, headers=headers, method="POST")
        t0 = time.perf_counter()
        try:
            with self._opener.open(req, timeout=timeout) as resp:
                body = resp.read().decode("utf-8", errors="replace")
                return int(resp.status), (time.perf_counter() - t0) * 1000.0, body
        except urllib.error.HTTPError as e:
            body = e.read().decode("utf-8", errors="replace")
            return int(e.code), (time.perf_counter() - t0) * 1000.0, body
        except Exception as e:
            return -1, (time.perf_counter() - t0) * 1000.0, _sanitize_error(repr(e), self.cfg.api_key)

    def chat_json(
        self,
        system_prompt: str,
        user_prompt: str,
        *,
        models: Optional[list[str]] = None,
        timeout_sec: Optional[float] = None,
        max_tokens: int = 2048,
    ) -> ChatResult:
        if not self.cfg.llm_enabled:
            return ChatResult(ok=False, model="", latency_ms=0.0, error="llm_disabled")

        chain = models if models is not None else self.cfg.model_chain()
        if not chain:
            return ChatResult(ok=False, model="", latency_ms=0.0, error="no_models_configured")

        total_budget = float(timeout_sec if timeout_sec is not None else self.cfg.timeout_sec)
        deadline = time.perf_counter() + total_budget
        last_err = "upstream_unavailable"
        last_model = chain[0]
        total_t0 = time.perf_counter()

        acquired = self._sem.acquire(timeout=min(1.0, max(0.1, total_budget * 0.25)))
        if not acquired:
            return ChatResult(ok=False, model=chain[0], latency_ms=0.0, error="concurrency_busy")

        try:
            for idx, model in enumerate(chain):
                rem = deadline - time.perf_counter()
                if rem <= 0.25:
                    last_err = "timeout_budget_exhausted"
                    break
                # Reserve a small slice for fallback if multiple models exist
                if idx == 0 and len(chain) > 1 and total_budget >= 3.0:
                    req_timeout = max(1.2, min(rem, total_budget * 0.72))
                else:
                    req_timeout = max(0.8, rem)

                last_model = model
                payload: dict[str, Any] = {
                    "model": model,
                    "max_tokens": max_tokens,
                    "messages": [
                        {"role": "system", "content": system_prompt},
                        {"role": "user", "content": user_prompt},
                    ],
                }
                # Claude models on some gateways reject non-default temperature
                if not model.lower().startswith("claude"):
                    payload["temperature"] = 0.0
                if model.lower().startswith(("gpt-6", "gpt-5.6")):
                    payload["reasoning_effort"] = "low"

                status, dt_ms, body = self._post_json("/v1/chat/completions", payload, timeout=req_timeout)

                # Retry once without optional parameters if gateway rejects them
                if status == 400 and ("temperature" in body.lower() or "reasoning" in body.lower()):
                    payload.pop("temperature", None)
                    payload.pop("reasoning_effort", None)
                    rem2 = deadline - time.perf_counter()
                    if rem2 > 0.5:
                        status, dt_ms, body = self._post_json("/v1/chat/completions", payload, timeout=rem2)

                if status == 200:
                    try:
                        obj = json.loads(body)
                        choices = obj.get("choices") or []
                        msg = choices[0].get("message") if choices else {}
                        text = (msg.get("content") or "").strip()
                        parsed = extract_json_payload(text)
                        return ChatResult(
                            ok=True,
                            model=model,
                            latency_ms=(time.perf_counter() - total_t0) * 1000.0,
                            parsed=parsed,
                            raw_text=text,
                            usage=obj.get("usage"),
                        )
                    except Exception as parse_err:
                        last_err = f"parse_error({model}): {_sanitize_error(str(parse_err), self.cfg.api_key)}"
                        continue
                else:
                    last_err = f"http_{status}({model}): {_sanitize_error(body, self.cfg.api_key)}"
                    continue

            return ChatResult(
                ok=False,
                model=last_model,
                latency_ms=(time.perf_counter() - total_t0) * 1000.0,
                error=last_err,
            )
        finally:
            self._sem.release()

    def embed_texts(self, texts: list[str], *, timeout_sec: float = 2.0) -> Optional[list[list[float]]]:
        """Optional /v1/embeddings caller; returns None seamlessly when disabled or unsupported."""
        if not self.cfg.embed_api_enabled or not texts:
            return None
        payload = {"model": self.cfg.embed_model, "input": texts}
        status, _, body = self._post_json("/v1/embeddings", payload, timeout=timeout_sec)
        if status != 200:
            return None
        try:
            obj = json.loads(body)
            data = sorted(obj.get("data") or [], key=lambda x: int(x.get("index", 0)))
            vecs = [list(map(float, item["embedding"])) for item in data if item.get("embedding")]
            return vecs if len(vecs) == len(texts) else None
        except Exception:
            return None
