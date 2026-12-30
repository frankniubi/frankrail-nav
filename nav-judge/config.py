"""Configuration loader for FrankRail Navigation AI Judge & ML Road Optimizer.

Reads ALL secrets and runtime parameters strictly from environment variables.
Never hardcodes API keys or logs credential material.
"""

from __future__ import annotations

import os
from dataclasses import dataclass
from pathlib import Path
from typing import Optional

PACKAGE_DIR = Path(__file__).resolve().parent
REPO_ROOT = PACKAGE_DIR.parent.parent
DEFAULT_SEMANTICS_PATH = (
    PACKAGE_DIR.parent
    / "src"
    / "main"
    / "resources"
    / "assets"
    / "frankrail_nav"
    / "data"
    / "exit_semantics.json"
)
DEFAULT_CATALOG_PATH = PACKAGE_DIR / "exit_catalog.json"
DEFAULT_DATA_DIR = PACKAGE_DIR / "data"


def _env_str(name: str, default: str = "") -> str:
    val = os.environ.get(name)
    return default if val is None else val.strip()


def _env_int(name: str, default: int) -> int:
    raw = _env_str(name, "")
    if not raw:
        return default
    try:
        return int(raw)
    except ValueError:
        return default


def _env_float(name: str, default: float) -> float:
    raw = _env_str(name, "")
    if not raw:
        return default
    try:
        return float(raw)
    except ValueError:
        return default


@dataclass(frozen=True)
class JudgeConfig:
    host: str = "127.0.0.1"
    port: int = 18421
    base_url: str = "https://api4.baobaodns.com"
    api_key: str = ""
    chat_model: str = "claude-haiku-4-5"
    fallback_models: tuple[str, ...] = ("gpt-6-luna", "gpt-6.3-astra", "claude-haiku-5-5", "gemini-4-neon-low", "deepseek-flash")
    embed_model: str = ""
    http_proxy: str = ""
    db_path: Path = DEFAULT_DATA_DIR / "nav_judge.db"
    semantics_path: Path = DEFAULT_SEMANTICS_PATH
    catalog_path: Path = DEFAULT_CATALOG_PATH
    ml_snapshot_path: Path = DEFAULT_DATA_DIR / "ml_learned_weights.json"
    timeout_sec: float = 4.5
    max_concurrency: int = 4
    semantic_threshold: float = 0.93
    rate_limit_per_min: int = 60
    telemetry_rate_limit_per_min: int = 240
    consolidation_interval_sec: float = 600.0
    consolidation_event_threshold: int = 50
    max_body_bytes: int = 2 * 1024 * 1024

    @property
    def llm_enabled(self) -> bool:
        return bool(self.base_url and self.api_key and self.chat_model)

    @property
    def embed_api_enabled(self) -> bool:
        return bool(self.base_url and self.api_key and self.embed_model)

    def model_chain(self) -> list[str]:
        out: list[str] = []
        for m in (self.chat_model, *self.fallback_models):
            m_clean = m.strip()
            if m_clean and m_clean not in out:
                out.append(m_clean)
        return out

    def public_summary(self) -> dict[str, object]:
        """Safe health-check metadata; NEVER exposes api_key or proxy credentials."""
        return {
            "enabled": self.llm_enabled,
            "chat_model": self.chat_model,
            "fallback_models": list(self.fallback_models),
            "embed_mode": "hybrid_api_local" if self.embed_api_enabled else "local_dense_bilingual",
            "embed_model": self.embed_model or None,
            "embed_dim": 192,
            "embed_text_dim": 128,
            "embed_struct_dim": 64,
            "semantic_threshold": self.semantic_threshold,
            "timeout_sec": self.timeout_sec,
        }


def load_config(
    *,
    host: Optional[str] = None,
    port: Optional[int] = None,
    db_path: Optional[Path] = None,
    semantics_path: Optional[Path] = None,
    catalog_path: Optional[Path] = None,
    ml_snapshot_path: Optional[Path] = None,
) -> JudgeConfig:
    env_db = _env_str("NAV_JUDGE_DB_PATH", "")
    resolved_db = Path(db_path) if db_path is not None else (Path(env_db) if env_db else DEFAULT_DATA_DIR / "nav_judge.db")

    env_sem = _env_str("NAV_JUDGE_SEMANTICS_PATH", "")
    resolved_sem = Path(semantics_path) if semantics_path is not None else (Path(env_sem) if env_sem else DEFAULT_SEMANTICS_PATH)

    env_cat = _env_str("NAV_JUDGE_CATALOG_PATH", "")
    if catalog_path is not None:
        resolved_cat = Path(catalog_path)
    elif env_cat:
        resolved_cat = Path(env_cat)
    elif DEFAULT_CATALOG_PATH.is_file():
        resolved_cat = DEFAULT_CATALOG_PATH
    else:
        alt_cat = REPO_ROOT / "work" / "nav_recon" / "signs_transit" / "exit_semantics.json"
        resolved_cat = alt_cat if alt_cat.is_file() else DEFAULT_CATALOG_PATH

    env_snap = _env_str("NAV_JUDGE_ML_SNAPSHOT_PATH", "")
    resolved_snap = (
        Path(ml_snapshot_path)
        if ml_snapshot_path is not None
        else (Path(env_snap) if env_snap else resolved_db.parent / "ml_learned_weights.json")
    )

    raw_fallbacks = _env_str("NAV_JUDGE_FALLBACK_MODELS", "gpt-6-luna,gpt-6.3-astra,claude-haiku-5-5,gemini-4-neon-low,deepseek-flash")
    fallbacks = tuple(x.strip() for x in raw_fallbacks.split(",") if x.strip())

    # Optional explicit HTTP proxy (never reads unsupported socks5:// env proxies automatically)
    explicit_proxy = _env_str("NAV_JUDGE_HTTP_PROXY", "")
    if not explicit_proxy:
        for k in ("HTTPS_PROXY", "HTTP_PROXY", "https_proxy", "http_proxy"):
            v = _env_str(k, "")
            if v.lower().startswith(("http://", "https://")):
                explicit_proxy = v
                break

    return JudgeConfig(
        host=host or _env_str("NAV_JUDGE_HOST", "127.0.0.1"),
        port=port if port is not None else _env_int("NAV_JUDGE_PORT", 18421),
        base_url=_env_str("NAV_JUDGE_BASE_URL", "https://api4.baobaodns.com").rstrip("/"),
        api_key=_env_str("NAV_JUDGE_API_KEY", ""),
        chat_model=_env_str("NAV_JUDGE_CHAT_MODEL", "claude-haiku-4-5"),
        fallback_models=fallbacks,
        embed_model=_env_str("NAV_JUDGE_EMBED_MODEL", ""),
        http_proxy=explicit_proxy,
        db_path=resolved_db,
        semantics_path=resolved_sem,
        catalog_path=resolved_cat,
        ml_snapshot_path=resolved_snap,
        timeout_sec=max(1.0, _env_float("NAV_JUDGE_TIMEOUT_SEC", 4.5)),
        max_concurrency=max(1, _env_int("NAV_JUDGE_MAX_CONCURRENCY", 4)),
        semantic_threshold=min(0.999, max(0.5, _env_float("NAV_JUDGE_SEMANTIC_THRESHOLD", 0.93))),
        rate_limit_per_min=max(5, _env_int("NAV_JUDGE_RATE_LIMIT_PER_MIN", 60)),
        telemetry_rate_limit_per_min=max(20, _env_int("NAV_JUDGE_TELEMETRY_RATE_LIMIT_PER_MIN", 240)),
        consolidation_interval_sec=max(10.0, _env_float("NAV_JUDGE_CONSOLIDATION_SEC", 600.0)),
        consolidation_event_threshold=max(5, _env_int("NAV_JUDGE_CONSOLIDATION_EVENTS", 50)),
    )
