"""Silent Continuous Machine-Learning Road-Network Optimizer (Layer 3).

Pure Python 3 stdlib + SQLite (WAL mode). Ingests anonymized navigation
telemetry batches in < 5 ms, updates online Bayesian posteriors, EWMA speeds,
an online L2-regularized SGD logistic edge-passability classifier, empirical
transfer durations, and a safety-gated trajectory micro-gap bridge miner.

Serves compact, ETag-cached `GET /api/ml-weights` deltas and performs periodic
atomic JSON consolidation snapshots (`ml_learned_weights.json`) with zero
server restarts and zero player-facing spam.
"""

from __future__ import annotations

import hashlib
import json
import math
import os
import sqlite3
import threading
import time
from pathlib import Path
from typing import Any, Optional

EXIT_ROLE_PRIORS: dict[str, tuple[float, float]] = {
    "STREET_EXIT": (8.0, 0.5),
    "WALKWAY_TUNNEL": (6.0, 1.0),
    "CONCOURSE": (2.0, 4.0),
    "TRANSFER_CORRIDOR": (0.5, 10.0),
    "PLATFORM_HALL": (0.1, 20.0),
    "NON_EXIT_SIGN": (0.1, 20.0),
}

# 8-feature + bias online SGD logistic model predicting edge passability P(pass=1|x)
# Features: [bias, norm_width, is_offroad, is_stairway, is_tunnel, is_elevated, norm_grade, log_comp, is_stitched]
DEFAULT_SGD_WEIGHTS: list[float] = [1.4, 0.35, -0.55, -0.45, -0.05, 0.05, -1.2, 0.25, -0.20]
SGD_FEATURE_SPECS: tuple[dict[str, str], ...] = (
    {"key": "bias", "label_zh": "基础通行偏置", "label_en": "Base Passability Bias"},
    {"key": "norm_width", "label_zh": "道路宽度权重", "label_en": "Road Width"},
    {"key": "is_offroad", "label_zh": "非铺装/土路惩罚", "label_en": "Off-road Surface"},
    {"key": "is_stairway", "label_zh": "阶梯/楼梯坡段", "label_en": "Stairway Segment"},
    {"key": "is_tunnel", "label_zh": "地下隧道层级", "label_en": "Tunnel Layer"},
    {"key": "is_elevated", "label_zh": "高架/桥梁层级", "label_en": "Elevated Layer"},
    {"key": "norm_grade", "label_zh": "纵坡陡峭度惩罚", "label_en": "Max Grade Slope"},
    {"key": "log_comp", "label_zh": "主路网连通规模", "label_en": "Connected Component"},
    {"key": "is_stitched", "label_zh": "自动缝合微断口", "label_en": "Stitched Micro-Gap"},
)
SGD_LR = 0.05
SGD_L2 = 1e-3

ANTI_GRIEF_WINDOW_SEC = 600.0


def _clamp(v: float, lo: float, hi: float) -> float:
    return lo if v < lo else (hi if v > hi else v)


def _sigmoid(z: float) -> float:
    if z >= 35.0:
        return 1.0
    if z <= -35.0:
        return 0.0
    return 1.0 / (1.0 + math.exp(-z))


def _pick(d: dict[str, Any], *keys: str, default: Any = None) -> Any:
    for k in keys:
        if k in d and d[k] is not None:
            return d[k]
    return default


def _as_float(val: Any, default: float = 0.0) -> float:
    try:
        return float(val)
    except (TypeError, ValueError):
        return default


def _as_int(val: Any, default: int = 0) -> int:
    try:
        return int(val)
    except (TypeError, ValueError):
        return default


def _as_bool(val: Any, default: bool = False) -> bool:
    if isinstance(val, bool):
        return val
    if isinstance(val, (int, float)):
        return val != 0
    if isinstance(val, str):
        s = val.strip().lower()
        if s in ("1", "true", "yes", "y", "ok"):
            return True
        if s in ("0", "false", "no", "n"):
            return False
    return default


def _edge_features(row: dict[str, Any]) -> list[float]:
    width_m = _clamp(_as_float(row.get("width_m"), 4.0) / 10.0, 0.0, 2.0)
    is_offroad = 1.0 if _as_int(row.get("passability_ord"), 0) == 1 else 0.0
    is_stair = 1.0 if _as_bool(row.get("is_stairway"), False) else 0.0
    layer = _as_int(row.get("layer_ord"), 1)
    is_tunnel = 1.0 if layer == 0 else 0.0
    is_elevated = 1.0 if layer == 2 else 0.0
    max_grade = _clamp(_as_float(row.get("max_grade"), 0.05), 0.0, 1.5)
    log_comp = _clamp(math.log1p(max(1.0, _as_float(row.get("comp_size"), 100.0))) / 10.0, 0.0, 1.5)
    is_stitched = 1.0 if _as_bool(row.get("is_stitched"), False) else 0.0
    return [1.0, width_m, is_offroad, is_stair, is_tunnel, is_elevated, max_grade, log_comp, is_stitched]


class MlRoadOptimizer:
    """Thread-safe SQLite-backed online ML optimizer for road & transit weights."""

    def __init__(
        self,
        db_path: Path,
        snapshot_path: Path,
        *,
        consolidation_interval_sec: float = 600.0,
        consolidation_event_threshold: int = 50,
        min_distinct_sessions_for_bridge: int = 1,
        graph_hash: str = "",
    ) -> None:
        self.db_path = Path(db_path)
        self.snapshot_path = Path(snapshot_path)
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        self.snapshot_path.parent.mkdir(parents=True, exist_ok=True)
        self.consolidation_interval_sec = consolidation_interval_sec
        self.consolidation_event_threshold = consolidation_event_threshold
        self.min_distinct_sessions_for_bridge = max(1, int(min_distinct_sessions_for_bridge))
        self.graph_hash = graph_hash

        self._lock = threading.RLock()
        self._conn = sqlite3.connect(str(self.db_path), check_same_thread=False)
        self._conn.row_factory = sqlite3.Row
        self._conn.execute("PRAGMA journal_mode=WAL;")
        self._conn.execute("PRAGMA synchronous=NORMAL;")
        self._init_schema()

        self._sgd_weights: list[float] = self._load_sgd_weights()
        self._version: int = self._load_int_state("weights_version", 1)
        self._total_events: int = self._load_int_state("total_events", 0)
        self._sgd_updates: int = self._load_int_state("sgd_updates", 0)
        self._pending_since_consolidate: int = 0
        self._last_consolidate_ts: float = time.time()
        self._anti_grief_cache: dict[tuple[str, str, str], float] = {}

        self._weights_cache_version: int = -1
        self._weights_cache_payload: Optional[dict[str, Any]] = None
        self._weights_cache_etag: str = ""

        self._stop_evt = threading.Event()
        self._bg_thread: Optional[threading.Thread] = None

    def _init_schema(self) -> None:
        with self._lock:
            self._conn.executescript(
                """
                CREATE TABLE IF NOT EXISTS telemetry_events (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    event_type TEXT NOT NULL,
                    player_hash TEXT NOT NULL DEFAULT '',
                    ts REAL NOT NULL,
                    payload_json TEXT NOT NULL
                );
                CREATE INDEX IF NOT EXISTS idx_telemetry_type_ts ON telemetry_events(event_type, ts);

                CREATE TABLE IF NOT EXISTS edge_posteriors (
                    edge_id INTEGER PRIMARY KEY,
                    alpha REAL NOT NULL DEFAULT 4.0,
                    beta REAL NOT NULL DEFAULT 0.5,
                    ewma_speed_mps REAL NOT NULL DEFAULT 0.0,
                    expected_speed_mps REAL NOT NULL DEFAULT 0.0,
                    obs_count INTEGER NOT NULL DEFAULT 0,
                    stuck_count INTEGER NOT NULL DEFAULT 0,
                    abandoned_count INTEGER NOT NULL DEFAULT 0,
                    selected_count INTEGER NOT NULL DEFAULT 0,
                    width_m REAL NOT NULL DEFAULT 4.0,
                    max_grade REAL NOT NULL DEFAULT 0.05,
                    passability_ord INTEGER NOT NULL DEFAULT 0,
                    layer_ord INTEGER NOT NULL DEFAULT 1,
                    is_stairway INTEGER NOT NULL DEFAULT 0,
                    is_stitched INTEGER NOT NULL DEFAULT 0,
                    comp_size INTEGER NOT NULL DEFAULT 100,
                    distinct_stuck_sessions INTEGER NOT NULL DEFAULT 0,
                    stuck_sessions_json TEXT NOT NULL DEFAULT '[]',
                    updated_at REAL NOT NULL
                );

                CREATE TABLE IF NOT EXISTS exit_posteriors (
                    exit_key TEXT PRIMARY KEY,
                    station_id INTEGER NOT NULL DEFAULT 0,
                    exit_code TEXT NOT NULL DEFAULT '',
                    prior_category TEXT NOT NULL DEFAULT 'STREET_EXIT',
                    alpha REAL NOT NULL DEFAULT 8.0,
                    beta REAL NOT NULL DEFAULT 0.5,
                    use_success_count INTEGER NOT NULL DEFAULT 0,
                    use_fail_count INTEGER NOT NULL DEFAULT 0,
                    judge_reject_count INTEGER NOT NULL DEFAULT 0,
                    updated_at REAL NOT NULL
                );

                CREATE TABLE IF NOT EXISTS transfer_posteriors (
                    pair_key TEXT PRIMARY KEY,
                    station_a INTEGER NOT NULL,
                    station_b INTEGER NOT NULL,
                    ewma_sec REAL NOT NULL,
                    min_sec REAL NOT NULL,
                    max_sec REAL NOT NULL,
                    sample_count INTEGER NOT NULL DEFAULT 0,
                    updated_at REAL NOT NULL
                );

                CREATE TABLE IF NOT EXISTS trajectory_gap_clusters (
                    cluster_key TEXT PRIMARY KEY,
                    from_node INTEGER NOT NULL,
                    to_node INTEGER NOT NULL,
                    mode TEXT NOT NULL,
                    ax REAL NOT NULL,
                    ay REAL NOT NULL,
                    az REAL NOT NULL,
                    bx REAL NOT NULL,
                    by REAL NOT NULL,
                    bz REAL NOT NULL,
                    pass_count INTEGER NOT NULL DEFAULT 0,
                    smooth_passes INTEGER NOT NULL DEFAULT 0,
                    max_grade_observed REAL NOT NULL DEFAULT 0.0,
                    avg_grade REAL NOT NULL DEFAULT 0.0,
                    max_abs_dy REAL NOT NULL DEFAULT 0.0,
                    avg_horiz_dist REAL NOT NULL DEFAULT 0.0,
                    sessions_json TEXT NOT NULL DEFAULT '[]',
                    verified INTEGER NOT NULL DEFAULT 0,
                    updated_at REAL NOT NULL
                );

                CREATE TABLE IF NOT EXISTS ml_model_state (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL,
                    updated_at REAL NOT NULL
                );
                """
            )
            self._conn.commit()

    def _load_int_state(self, key: str, default: int) -> int:
        row = self._conn.execute("SELECT value FROM ml_model_state WHERE key = ?", (key,)).fetchone()
        if row is None:
            return default
        try:
            return int(row["value"])
        except (TypeError, ValueError):
            return default

    def _save_state(self, key: str, value: str, now: float) -> None:
        self._conn.execute(
            """
            INSERT INTO ml_model_state(key, value, updated_at) VALUES (?, ?, ?)
            ON CONFLICT(key) DO UPDATE SET value=excluded.value, updated_at=excluded.updated_at
            """,
            (key, value, now),
        )

    def _load_sgd_weights(self) -> list[float]:
        row = self._conn.execute("SELECT value FROM ml_model_state WHERE key = 'sgd_weights'").fetchone()
        if row is not None:
            try:
                arr = json.loads(row["value"])
                if isinstance(arr, list) and len(arr) == len(DEFAULT_SGD_WEIGHTS):
                    return [float(x) for x in arr]
            except Exception:
                pass
        return list(DEFAULT_SGD_WEIGHTS)

    def start_background_consolidation(self) -> None:
        with self._lock:
            if self._bg_thread is not None and self._bg_thread.is_alive():
                return
            self._stop_evt.clear()
            self._bg_thread = threading.Thread(
                target=self._consolidation_loop,
                name="nav-judge-ml-consolidator",
                daemon=True,
            )
            self._bg_thread.start()

    def stop(self) -> None:
        self._stop_evt.set()
        if self._bg_thread is not None:
            self._bg_thread.join(timeout=1.5)
        try:
            self.consolidate_now()
        except Exception:
            pass
        with self._lock:
            try:
                self._conn.close()
            except Exception:
                pass

    def _consolidation_loop(self) -> None:
        while not self._stop_evt.wait(timeout=min(30.0, self.consolidation_interval_sec)):
            now = time.time()
            should_run = False
            with self._lock:
                if (
                    self._pending_since_consolidate >= self.consolidation_event_threshold
                    or (
                        self._pending_since_consolidate > 0
                        and (now - self._last_consolidate_ts) >= self.consolidation_interval_sec
                    )
                ):
                    should_run = True
            if should_run:
                try:
                    self.consolidate_now()
                except Exception:
                    pass

    def seed_exit_priors(self, exit_semantics: dict[str, dict[str, Any]]) -> int:
        """Initializes exit_posteriors from exit_semantics.json without erasing live observations."""
        now = time.time()
        inserted = 0
        with self._lock:
            cur = self._conn.cursor()
            for key, info in exit_semantics.items():
                if ":" not in key or not isinstance(info, dict):
                    continue
                role = str(info.get("role") or info.get("category") or "STREET_EXIT").upper()
                alpha0, beta0 = EXIT_ROLE_PRIORS.get(role, (8.0, 0.5))
                sid_str, code = key.split(":", 1)
                sid = _as_int(sid_str, 0)
                existing = cur.execute(
                    "SELECT exit_key, prior_category, use_success_count, use_fail_count, judge_reject_count "
                    "FROM exit_posteriors WHERE exit_key = ?",
                    (key,),
                ).fetchone()
                if existing is None:
                    cur.execute(
                        """
                        INSERT INTO exit_posteriors
                            (exit_key, station_id, exit_code, prior_category, alpha, beta, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        """,
                        (key, sid, code, role, alpha0, beta0, now),
                    )
                    inserted += 1
                elif (
                    existing["prior_category"] != role
                    and existing["use_success_count"] == 0
                    and existing["use_fail_count"] == 0
                    and existing["judge_reject_count"] == 0
                ):
                    cur.execute(
                        """
                        UPDATE exit_posteriors
                        SET prior_category = ?, alpha = ?, beta = ?, updated_at = ?
                        WHERE exit_key = ?
                        """,
                        (role, alpha0, beta0, now, key),
                    )
            if inserted > 0:
                self._bump_version_locked(now)
            self._conn.commit()
        return inserted

    def _bump_version_locked(self, now: float) -> None:
        self._version += 1
        self._save_state("weights_version", str(self._version), now)
        self._weights_cache_version = -1

    def _is_anti_grief_duplicate(self, player_hash: str, target_key: str, event_type: str, now: float) -> bool:
        if not player_hash:
            return False
        k = (player_hash, target_key, event_type)
        prev = self._anti_grief_cache.get(k)
        if prev is not None and (now - prev) < ANTI_GRIEF_WINDOW_SEC:
            return True
        self._anti_grief_cache[k] = now
        if len(self._anti_grief_cache) > 8192:
            cutoff = now - ANTI_GRIEF_WINDOW_SEC
            self._anti_grief_cache = {kk: ts for kk, ts in self._anti_grief_cache.items() if ts >= cutoff}
        return False

    def _sgd_step_locked(self, features: list[float], label: float, weight: float = 1.0) -> float:
        z = sum(w * x for w, x in zip(self._sgd_weights, features))
        pred = _sigmoid(z)
        err = (label - pred) * weight
        for i, x in enumerate(features):
            reg = 0.0 if i == 0 else (SGD_L2 * self._sgd_weights[i])
            self._sgd_weights[i] = _clamp(self._sgd_weights[i] + SGD_LR * (err * x - reg), -6.0, 6.0)
        self._sgd_updates += 1
        return pred

    def record_judge_flagged_exit(
        self,
        station_id: Any,
        exit_code: str,
        category: str,
        *,
        penalty_beta: float = 4.0,
    ) -> None:
        """Called by Tier 2 AI Judge whenever a route's exit is flagged as non-street."""
        code = str(exit_code or "").strip()
        if not code:
            return
        sid = _as_int(station_id, 0)
        key = f"{sid}:{code}"
        cat = str(category or "NON_EXIT_SIGN").upper()
        if cat not in EXIT_ROLE_PRIORS:
            cat = "NON_EXIT_SIGN"
        now = time.time()
        with self._lock:
            row = self._conn.execute("SELECT * FROM exit_posteriors WHERE exit_key = ?", (key,)).fetchone()
            if row is None:
                a0, b0 = EXIT_ROLE_PRIORS[cat]
                self._conn.execute(
                    """
                    INSERT INTO exit_posteriors
                        (exit_key, station_id, exit_code, prior_category, alpha, beta, judge_reject_count, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, 1, ?)
                    """,
                    (key, sid, code, cat, a0, b0 + penalty_beta, now),
                )
            else:
                new_beta = float(row["beta"]) + penalty_beta
                new_cat = cat if cat != "STREET_EXIT" else row["prior_category"]
                self._conn.execute(
                    """
                    UPDATE exit_posteriors
                    SET prior_category = ?, beta = ?, judge_reject_count = judge_reject_count + 1, updated_at = ?
                    WHERE exit_key = ?
                    """,
                    (new_cat, new_beta, now, key),
                )
            self._pending_since_consolidate += 1
            self._bump_version_locked(now)
            self._conn.commit()

    def record_judge_exit_classification(
        self,
        station_id: Any,
        exit_code: str,
        category: str,
    ) -> None:
        """Updates/inserts an exit prior from `/api/classify-exit`."""
        code = str(exit_code or "").strip()
        if not code:
            return
        sid = _as_int(station_id, 0)
        key = f"{sid}:{code}"
        cat = str(category or "STREET_EXIT").upper()
        a0, b0 = EXIT_ROLE_PRIORS.get(cat, (8.0, 0.5))
        now = time.time()
        with self._lock:
            row = self._conn.execute("SELECT * FROM exit_posteriors WHERE exit_key = ?", (key,)).fetchone()
            if row is None:
                self._conn.execute(
                    """
                    INSERT INTO exit_posteriors
                        (exit_key, station_id, exit_code, prior_category, alpha, beta, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """,
                    (key, sid, code, cat, a0, b0, now),
                )
            else:
                # Blend prior with existing live observations
                alpha = max(a0, float(row["use_success_count"]) + a0)
                beta = max(b0, float(row["use_fail_count"]) * 2.0 + float(row["judge_reject_count"]) * 3.0 + b0)
                self._conn.execute(
                    """
                    UPDATE exit_posteriors
                    SET prior_category = ?, alpha = ?, beta = ?, updated_at = ?
                    WHERE exit_key = ?
                    """,
                    (cat, alpha, beta, now, key),
                )
            self._bump_version_locked(now)
            self._conn.commit()

    def ingest_telemetry(self, payload: dict[str, Any]) -> dict[str, Any]:
        """Ingests a batch of telemetry events in < 5 ms and updates all online models."""
        t0 = time.perf_counter()
        events = payload.get("events")
        if events is None and isinstance(payload.get("type") or payload.get("event_type"), str):
            events = [payload]
        if not isinstance(events, list):
            return {"ok": False, "error": "events must be a list", "accepted": 0}
        events = events[:128]

        batch_player = str(_pick(payload, "playerHash", "player_hash", "session_id", default="") or "").strip()
        now = time.time()
        accepted = 0
        deduped = 0
        mutated = False

        with self._lock:
            cur = self._conn.cursor()
            for ev in events:
                if not isinstance(ev, dict):
                    continue
                ev_type = str(_pick(ev, "type", "event_type", "eventType", default="") or "").strip().lower()
                if not ev_type:
                    continue
                p_hash = str(_pick(ev, "playerHash", "player_hash", "session_id", default=batch_player) or "").strip()
                ev_ts = _as_float(_pick(ev, "ts", "timestamp", default=now), now)

                cur.execute(
                    "INSERT INTO telemetry_events(event_type, player_hash, ts, payload_json) VALUES (?, ?, ?, ?)",
                    (ev_type, p_hash, ev_ts, json.dumps(ev, ensure_ascii=False, separators=(",", ":"))),
                )
                accepted += 1
                self._total_events += 1
                self._pending_since_consolidate += 1

                if ev_type == "edge_traversal":
                    if self._apply_edge_traversal_locked(cur, ev, p_hash, now):
                        mutated = True
                    else:
                        deduped += 1
                elif ev_type == "stuck_or_backtrack":
                    if self._apply_stuck_locked(cur, ev, p_hash, now):
                        mutated = True
                    else:
                        deduped += 1
                elif ev_type == "route_selected_vs_abandoned":
                    if self._apply_route_feedback_locked(cur, ev, now):
                        mutated = True
                elif ev_type == "offroad_gap_crossed":
                    if self._apply_gap_crossed_locked(cur, ev, p_hash, now):
                        mutated = True
                elif ev_type == "station_exit_used":
                    if self._apply_exit_used_locked(cur, ev, p_hash, now):
                        mutated = True
                    else:
                        deduped += 1
                elif ev_type == "transfer_duration":
                    if self._apply_transfer_duration_locked(cur, ev, now):
                        mutated = True

            self._save_state("total_events", str(self._total_events), now)
            self._save_state("sgd_updates", str(self._sgd_updates), now)
            self._save_state("sgd_weights", json.dumps(self._sgd_weights, separators=(",", ":")), now)
            if mutated:
                self._bump_version_locked(now)
            self._conn.commit()

            should_consolidate = self._pending_since_consolidate >= self.consolidation_event_threshold

        if should_consolidate:
            self.consolidate_now()

        latency_ms = round((time.perf_counter() - t0) * 1000.0, 2)
        return {
            "ok": True,
            "accepted": accepted,
            "deduped": deduped,
            "version": self._version,
            "latency_ms": latency_ms,
        }

    def _get_or_init_edge_locked(self, cur: sqlite3.Cursor, edge_id: int, ev: dict[str, Any], now: float) -> dict[str, Any]:
        row = cur.execute("SELECT * FROM edge_posteriors WHERE edge_id = ?", (edge_id,)).fetchone()
        if row is not None:
            return dict(row)
        pass_ord = _as_int(_pick(ev, "passabilityOrd", "passability_ord", default=0), 0)
        is_stitched = 1 if _as_bool(_pick(ev, "isStitched", "is_stitched", default=False), False) else 0
        # Prior per ARCHITECTURE.md Section 4.2: Beta(4, 0.5) for verified edges; Beta(2, 1) for offroad/synthetic
        alpha0 = 2.0 if (pass_ord == 1 or is_stitched) else 4.0
        beta0 = 1.0 if (pass_ord == 1 or is_stitched) else 0.5
        rec = {
            "edge_id": edge_id,
            "alpha": alpha0,
            "beta": beta0,
            "ewma_speed_mps": 0.0,
            "expected_speed_mps": _as_float(_pick(ev, "expectedSpeedMps", "expected_speed_mps", default=0.0), 0.0),
            "obs_count": 0,
            "stuck_count": 0,
            "abandoned_count": 0,
            "selected_count": 0,
            "width_m": _as_float(_pick(ev, "widthM", "width_m", default=4.0), 4.0),
            "max_grade": _as_float(_pick(ev, "maxGrade", "max_grade", "maxSegDy", default=0.05), 0.05),
            "passability_ord": pass_ord,
            "layer_ord": _as_int(_pick(ev, "layerOrd", "layer_ord", default=1), 1),
            "is_stairway": 1 if _as_bool(_pick(ev, "isStairway", "is_stairway", default=False), False) else 0,
            "is_stitched": is_stitched,
            "comp_size": _as_int(_pick(ev, "compSize", "comp_size", default=100), 100),
            "distinct_stuck_sessions": 0,
            "stuck_sessions_json": "[]",
            "updated_at": now,
        }
        cur.execute(
            """
            INSERT INTO edge_posteriors (
                edge_id, alpha, beta, ewma_speed_mps, expected_speed_mps,
                obs_count, stuck_count, abandoned_count, selected_count,
                width_m, max_grade, passability_ord, layer_ord,
                is_stairway, is_stitched, comp_size,
                distinct_stuck_sessions, stuck_sessions_json, updated_at
            ) VALUES (
                :edge_id, :alpha, :beta, :ewma_speed_mps, :expected_speed_mps,
                :obs_count, :stuck_count, :abandoned_count, :selected_count,
                :width_m, :max_grade, :passability_ord, :layer_ord,
                :is_stairway, :is_stitched, :comp_size,
                :distinct_stuck_sessions, :stuck_sessions_json, :updated_at
            )
            """,
            rec,
        )
        return rec

    def _apply_edge_traversal_locked(self, cur: sqlite3.Cursor, ev: dict[str, Any], p_hash: str, now: float) -> bool:
        edge_id = _as_int(_pick(ev, "edgeId", "edge_id", default=-1), -1)
        if edge_id < 0:
            return False
        if self._is_anti_grief_duplicate(p_hash, str(edge_id), "edge_traversal", now):
            return False
        rec = self._get_or_init_edge_locked(cur, edge_id, ev, now)
        completed = _as_bool(_pick(ev, "completed", default=True), True)
        actual_spd = _as_float(_pick(ev, "actualSpeedMps", "actual_speed_mps", default=0.0), 0.0)
        exp_spd = _as_float(_pick(ev, "expectedSpeedMps", "expected_speed_mps", default=rec["expected_speed_mps"]), 0.0)

        if completed:
            rec["alpha"] = float(rec["alpha"]) + 1.0
        else:
            rec["beta"] = float(rec["beta"]) + 0.75
        rec["obs_count"] = int(rec["obs_count"]) + 1

        if actual_spd > 0.1:
            prev_ewma = float(rec["ewma_speed_mps"])
            rec["ewma_speed_mps"] = actual_spd if prev_ewma <= 0.05 else (0.75 * prev_ewma + 0.25 * actual_spd)
        if exp_spd > 0.1:
            rec["expected_speed_mps"] = exp_spd

        # Update optional geometric descriptors when supplied
        for src_keys, dst in (
            (("widthM", "width_m"), "width_m"),
            (("maxGrade", "max_grade", "maxSegDy"), "max_grade"),
        ):
            val = _pick(ev, *src_keys, default=None)
            if val is not None:
                rec[dst] = _as_float(val, float(rec[dst]))

        feats = _edge_features(rec)
        self._sgd_step_locked(feats, 1.0 if completed else 0.0)

        cur.execute(
            """
            UPDATE edge_posteriors
            SET alpha=?, beta=?, ewma_speed_mps=?, expected_speed_mps=?,
                obs_count=?, width_m=?, max_grade=?, updated_at=?
            WHERE edge_id=?
            """,
            (
                rec["alpha"],
                rec["beta"],
                rec["ewma_speed_mps"],
                rec["expected_speed_mps"],
                rec["obs_count"],
                rec["width_m"],
                rec["max_grade"],
                now,
                edge_id,
            ),
        )
        return True

    def _apply_stuck_locked(self, cur: sqlite3.Cursor, ev: dict[str, Any], p_hash: str, now: float) -> bool:
        edge_id = _as_int(_pick(ev, "edgeId", "edge_id", default=-1), -1)
        if edge_id < 0:
            return False
        if self._is_anti_grief_duplicate(p_hash, str(edge_id), "stuck_or_backtrack", now):
            return False
        rec = self._get_or_init_edge_locked(cur, edge_id, ev, now)
        rerouted = _as_bool(_pick(ev, "rerouteTriggered", "reroute_triggered", default=False), False)
        dwell_sec = _as_float(_pick(ev, "dwellSec", "dwell_sec", default=0.0), 0.0)
        beta_inc = 2.0 if rerouted else (1.5 if dwell_sec >= 8.0 else 1.0)
        rec["beta"] = float(rec["beta"]) + beta_inc
        rec["stuck_count"] = int(rec["stuck_count"]) + 1
        rec["obs_count"] = int(rec["obs_count"]) + 1

        try:
            sessions = json.loads(rec.get("stuck_sessions_json") or "[]")
            if not isinstance(sessions, list):
                sessions = []
        except Exception:
            sessions = []
        sess_tag = p_hash or f"anon_{rec['stuck_count']}"
        if sess_tag not in sessions:
            sessions.append(sess_tag)
            sessions = sessions[-32:]
        distinct_sess = len(sessions)

        feats = _edge_features(rec)
        self._sgd_step_locked(feats, 0.0, weight=1.2 if rerouted else 1.0)

        cur.execute(
            """
            UPDATE edge_posteriors
            SET beta=?, stuck_count=?, obs_count=?, distinct_stuck_sessions=?,
                stuck_sessions_json=?, updated_at=?
            WHERE edge_id=?
            """,
            (rec["beta"], rec["stuck_count"], rec["obs_count"], distinct_sess, json.dumps(sessions), now, edge_id),
        )
        return True

    def _apply_route_feedback_locked(self, cur: sqlite3.Cursor, ev: dict[str, Any], now: float) -> bool:
        completed = _as_bool(_pick(ev, "completed", default=False), False)
        edge_id = _as_int(_pick(ev, "abandonEdgeId", "abandon_edge_id", "edgeId", "edge_id", default=-1), -1)
        exit_key = str(_pick(ev, "abandonExitKey", "abandon_exit_key", default="") or "").strip()
        mutated = False
        if edge_id >= 0:
            rec = self._get_or_init_edge_locked(cur, edge_id, ev, now)
            if completed:
                rec["selected_count"] = int(rec["selected_count"]) + 1
                rec["alpha"] = float(rec["alpha"]) + 0.5
            else:
                rec["abandoned_count"] = int(rec["abandoned_count"]) + 1
                rec["beta"] = float(rec["beta"]) + 0.75
            cur.execute(
                "UPDATE edge_posteriors SET alpha=?, beta=?, selected_count=?, abandoned_count=?, updated_at=? WHERE edge_id=?",
                (rec["alpha"], rec["beta"], rec["selected_count"], rec["abandoned_count"], now, edge_id),
            )
            mutated = True
        if exit_key and ":" in exit_key and not completed:
            sid_s, code = exit_key.split(":", 1)
            self._update_exit_locked(cur, _as_int(sid_s, 0), code, succeeded=False, rerouted_away=True, now=now)
            mutated = True
        return mutated

    def _apply_gap_crossed_locked(self, cur: sqlite3.Cursor, ev: dict[str, Any], p_hash: str, now: float) -> bool:
        from_node = _as_int(_pick(ev, "fromNodeId", "from_node_id", "from_node", default=-1), -1)
        to_node = _as_int(_pick(ev, "toNodeId", "to_node_id", "to_node", default=-1), -1)
        mode = str(_pick(ev, "mode", default="WALK") or "WALK").strip().upper()
        if mode not in ("WALK", "DRIVE"):
            mode = "WALK"
        start_xyz = _pick(ev, "startXyz", "start_xyz", default=None)
        end_xyz = _pick(ev, "endXyz", "end_xyz", default=None)
        if not (isinstance(start_xyz, (list, tuple)) and len(start_xyz) >= 3 and isinstance(end_xyz, (list, tuple)) and len(end_xyz) >= 3):
            return False

        ax, ay, az = float(start_xyz[0]), float(start_xyz[1]), float(start_xyz[2])
        bx, by, bz = float(end_xyz[0]), float(end_xyz[1]), float(end_xyz[2])
        horiz_dist = math.hypot(bx - ax, bz - az)
        dy = abs(_as_float(_pick(ev, "dy", default=by - ay), by - ay))
        max_grade = _as_float(_pick(ev, "maxGrade", "max_grade", default=(dy / max(1.0, horiz_dist))), 0.0)
        smooth = _as_bool(_pick(ev, "smooth", default=True), True)

        # Canonical cluster key: node-pair if valid, else grid-quantized endpoints (4m XZ, 2m Y)
        if from_node >= 0 and to_node >= 0 and from_node != to_node:
            u, v = (from_node, to_node) if from_node < to_node else (to_node, from_node)
            if from_node > to_node:
                ax, ay, az, bx, by, bz = bx, by, bz, ax, ay, az
            ckey = f"nodes:{u}:{v}:{mode}"
        else:
            ga = (int(math.floor(ax / 4.0)), int(math.floor(ay / 2.0)), int(math.floor(az / 4.0)))
            gb = (int(math.floor(bx / 4.0)), int(math.floor(by / 2.0)), int(math.floor(bz / 4.0)))
            if ga > gb:
                ga, gb = gb, ga
                ax, ay, az, bx, by, bz = bx, by, bz, ax, ay, az
            u, v = from_node, to_node
            ckey = f"grid:{ga[0]},{ga[1]},{ga[2]}:{gb[0]},{gb[1]},{gb[2]}:{mode}"

        row = cur.execute("SELECT * FROM trajectory_gap_clusters WHERE cluster_key = ?", (ckey,)).fetchone()
        if row is None:
            pass_count = 1
            smooth_passes = 1 if smooth else 0
            max_g = max_grade
            avg_g = max_grade
            max_dy = dy
            avg_hd = horiz_dist
            sessions = [p_hash or "anon_1"]
        else:
            n_prev = int(row["pass_count"])
            pass_count = n_prev + 1
            smooth_passes = int(row["smooth_passes"]) + (1 if smooth else 0)
            max_g = max(float(row["max_grade_observed"]), max_grade)
            avg_g = (float(row["avg_grade"]) * n_prev + max_grade) / pass_count
            max_dy = max(float(row["max_abs_dy"]), dy)
            avg_hd = (float(row["avg_horiz_dist"]) * n_prev + horiz_dist) / pass_count
            ax = (float(row["ax"]) * n_prev + ax) / pass_count
            ay = (float(row["ay"]) * n_prev + ay) / pass_count
            az = (float(row["az"]) * n_prev + az) / pass_count
            bx = (float(row["bx"]) * n_prev + bx) / pass_count
            by = (float(row["by"]) * n_prev + by) / pass_count
            bz = (float(row["bz"]) * n_prev + bz) / pass_count
            try:
                sessions = json.loads(row["sessions_json"] or "[]")
            except Exception:
                sessions = []
            stag = p_hash or f"anon_{pass_count}"
            if stag not in sessions:
                sessions.append(stag)
                sessions = sessions[-32:]

        # Hard physical safety gates per ARCHITECTURE.md Section 4.2 & #302
        grade_limit = 0.22 if mode == "DRIVE" else 0.35
        dy_limit = 2.5 if mode == "DRIVE" else 4.0
        verified = (
            1
            if (
                pass_count >= 3
                and smooth_passes >= 3
                and len(sessions) >= self.min_distinct_sessions_for_bridge
                and 1.0 <= avg_hd <= 28.0
                and max_dy <= dy_limit
                and max_g <= grade_limit
            )
            else 0
        )

        cur.execute(
            """
            INSERT INTO trajectory_gap_clusters (
                cluster_key, from_node, to_node, mode, ax, ay, az, bx, by, bz,
                pass_count, smooth_passes, max_grade_observed, avg_grade,
                max_abs_dy, avg_horiz_dist, sessions_json, verified, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(cluster_key) DO UPDATE SET
                ax=excluded.ax, ay=excluded.ay, az=excluded.az,
                bx=excluded.bx, by=excluded.by, bz=excluded.bz,
                pass_count=excluded.pass_count, smooth_passes=excluded.smooth_passes,
                max_grade_observed=excluded.max_grade_observed, avg_grade=excluded.avg_grade,
                max_abs_dy=excluded.max_abs_dy, avg_horiz_dist=excluded.avg_horiz_dist,
                sessions_json=excluded.sessions_json, verified=excluded.verified,
                updated_at=excluded.updated_at
            """,
            (
                ckey, u, v, mode, ax, ay, az, bx, by, bz,
                pass_count, smooth_passes, max_g, avg_g, max_dy, avg_hd,
                json.dumps(sessions), verified, now,
            ),
        )
        return True

    def _update_exit_locked(
        self,
        cur: sqlite3.Cursor,
        station_id: int,
        exit_code: str,
        *,
        succeeded: bool,
        rerouted_away: bool,
        now: float,
    ) -> None:
        key = f"{station_id}:{exit_code}"
        row = cur.execute("SELECT * FROM exit_posteriors WHERE exit_key = ?", (key,)).fetchone()
        if row is None:
            alpha0, beta0 = EXIT_ROLE_PRIORS["STREET_EXIT"]
            alpha = alpha0 + (1.0 if succeeded else 0.0)
            beta = beta0 + (0.0 if succeeded else (3.0 if rerouted_away else 1.5))
            cur.execute(
                """
                INSERT INTO exit_posteriors
                    (exit_key, station_id, exit_code, prior_category, alpha, beta,
                     use_success_count, use_fail_count, judge_reject_count, updated_at)
                VALUES (?, ?, ?, 'STREET_EXIT', ?, ?, ?, ?, 0, ?)
                """,
                (key, station_id, exit_code, alpha, beta, 1 if succeeded else 0, 0 if succeeded else 1, now),
            )
        else:
            alpha = float(row["alpha"]) + (1.0 if succeeded else 0.0)
            beta = float(row["beta"]) + (0.0 if succeeded else (3.0 if rerouted_away else 1.5))
            succ_c = int(row["use_success_count"]) + (1 if succeeded else 0)
            fail_c = int(row["use_fail_count"]) + (0 if succeeded else 1)
            cur.execute(
                """
                UPDATE exit_posteriors
                SET alpha=?, beta=?, use_success_count=?, use_fail_count=?, updated_at=?
                WHERE exit_key=?
                """,
                (alpha, beta, succ_c, fail_c, now, key),
            )

    def _apply_exit_used_locked(self, cur: sqlite3.Cursor, ev: dict[str, Any], p_hash: str, now: float) -> bool:
        sid = _as_int(_pick(ev, "stationId", "station_id", default=0), 0)
        code = str(_pick(ev, "exitCode", "exit_code", default="") or "").strip()
        if not code:
            return False
        key = f"{sid}:{code}"
        if self._is_anti_grief_duplicate(p_hash, key, "station_exit_used", now):
            return False
        succeeded = _as_bool(_pick(ev, "succeeded", "success", default=True), True)
        rerouted_away = _as_bool(_pick(ev, "reroutedAway", "rerouted_away", default=False), False)
        self._update_exit_locked(cur, sid, code, succeeded=succeeded, rerouted_away=rerouted_away, now=now)
        return True

    def _apply_transfer_duration_locked(self, cur: sqlite3.Cursor, ev: dict[str, Any], now: float) -> bool:
        st_a = _as_int(_pick(ev, "fromStationId", "from_station_id", "stationA", "station_a", default=0), 0)
        st_b = _as_int(_pick(ev, "toStationId", "to_station_id", "stationB", "station_b", default=st_a), st_a)
        obs_sec = _as_float(_pick(ev, "observedSec", "observed_sec", "duration_sec", default=-1.0), -1.0)
        if obs_sec <= 0.0:
            return False
        obs_clamped = _clamp(obs_sec, 15.0, 420.0)
        pkey = f"{st_a}->{st_b}"
        row = cur.execute("SELECT * FROM transfer_posteriors WHERE pair_key = ?", (pkey,)).fetchone()
        if row is None:
            cur.execute(
                """
                INSERT INTO transfer_posteriors
                    (pair_key, station_a, station_b, ewma_sec, min_sec, max_sec, sample_count, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, 1, ?)
                """,
                (pkey, st_a, st_b, obs_clamped, obs_clamped, obs_clamped, now),
            )
        else:
            ewma = 0.75 * float(row["ewma_sec"]) + 0.25 * obs_clamped
            cur.execute(
                """
                UPDATE transfer_posteriors
                SET ewma_sec=?, min_sec=?, max_sec=?, sample_count=sample_count+1, updated_at=?
                WHERE pair_key=?
                """,
                (ewma, min(float(row["min_sec"]), obs_clamped), max(float(row["max_sec"]), obs_clamped), now, pkey),
            )
        return True

    def _compute_edge_penalty(self, row: sqlite3.Row) -> tuple[float, bool]:
        alpha = float(row["alpha"])
        beta = float(row["beta"])
        total = alpha + beta
        fail_prob = beta / max(1e-6, total)

        # Blend Bayesian failure probability with online SGD logistic passability
        feats = _edge_features(dict(row))
        sgd_pass = _sigmoid(sum(w * x for w, x in zip(self._sgd_weights, feats)))
        blended_fail = 0.80 * fail_prob + 0.20 * (1.0 - sgd_pass)

        ewma_spd = float(row["ewma_speed_mps"])
        exp_spd = float(row["expected_speed_mps"])
        if ewma_spd > 0.2 and exp_spd > 0.2:
            speed_ratio = _clamp(exp_spd / ewma_spd, 0.85, 2.5)
        else:
            speed_ratio = 1.0

        penalty = _clamp(speed_ratio * (1.0 + 4.5 * max(0.0, blended_fail - 0.15)), 0.85, 6.0)

        # Soft quarantine rule per ARCHITECTURE.md Section 4.2
        stuck_c = int(row["stuck_count"])
        quarantined = (total >= 8.0 and fail_prob >= 0.75 and stuck_c >= 4) or (stuck_c >= 5 and fail_prob >= 0.65)
        return round(penalty, 3), quarantined

    def get_ml_weights(self) -> tuple[dict[str, Any], str]:
        """Builds compact versioned ML weights delta payload + ETag."""
        with self._lock:
            if self._weights_cache_payload is not None and self._weights_cache_version == self._version:
                return self._weights_cache_payload, self._weights_cache_etag

            edge_penalties: dict[str, float] = {}
            quarantined_edges: list[int] = []
            edge_rows = self._conn.execute("SELECT * FROM edge_posteriors").fetchall()
            for r in edge_rows:
                pen, quar = self._compute_edge_penalty(r)
                eid = int(r["edge_id"])
                if quar:
                    quarantined_edges.append(eid)
                    edge_penalties[str(eid)] = 12.0
                elif abs(pen - 1.0) >= 0.04:
                    edge_penalties[str(eid)] = pen
            quarantined_edges.sort()

            exit_scores: dict[str, float] = {}
            exit_rows = self._conn.execute("SELECT * FROM exit_posteriors").fetchall()
            for r in exit_rows:
                alpha = float(r["alpha"])
                beta = float(r["beta"])
                score = round(alpha / max(1e-6, alpha + beta), 4)
                # Emit all non-street priors and any exit that received live usage or judge rejections
                has_obs = (
                    int(r["use_success_count"]) > 0
                    or int(r["use_fail_count"]) > 0
                    or int(r["judge_reject_count"]) > 0
                )
                if r["prior_category"] != "STREET_EXIT" or has_obs or score < 0.85:
                    exit_scores[str(r["exit_key"])] = score

            transfer_sec: dict[str, float] = {}
            tr_rows = self._conn.execute("SELECT * FROM transfer_posteriors").fetchall()
            for r in tr_rows:
                transfer_sec[str(r["pair_key"])] = round(float(r["ewma_sec"]), 1)

            learned_bridges: list[dict[str, Any]] = []
            br_rows = self._conn.execute(
                "SELECT * FROM trajectory_gap_clusters WHERE verified = 1 ORDER BY pass_count DESC"
            ).fetchall()
            for r in br_rows:
                mode = str(r["mode"])
                learned_bridges.append(
                    {
                        "from_node": int(r["from_node"]),
                        "to_node": int(r["to_node"]),
                        "mode": mode,
                        "length_m": round(float(r["avg_horiz_dist"]), 2),
                        "passability": 0 if mode == "DRIVE" else 2,
                        "max_grade": round(float(r["max_grade_observed"]), 3),
                        "passes": int(r["pass_count"]),
                        "start_xyz": [round(float(r["ax"]), 2), round(float(r["ay"]), 2), round(float(r["az"]), 2)],
                        "end_xyz": [round(float(r["bx"]), 2), round(float(r["by"]), 2), round(float(r["bz"]), 2)],
                    }
                )

            payload: dict[str, Any] = {
                "version": self._version,
                "graph_hash": self.graph_hash,
                "updated_at": int(time.time()),
                "edge_penalties": edge_penalties,
                "quarantined_edges": quarantined_edges,
                "exit_scores": exit_scores,
                "transfer_sec": transfer_sec,
                "learned_bridges": learned_bridges,
                "model_stats": {
                    "total_events": self._total_events,
                    "tracked_edges": len(edge_rows),
                    "quarantined_count": len(quarantined_edges),
                    "tracked_exits": len(exit_rows),
                    "learned_transfers": len(tr_rows),
                    "verified_bridges": len(learned_bridges),
                    "sgd_updates": self._sgd_updates,
                    "sgd_weights": [round(w, 4) for w in self._sgd_weights],
                },
            }
            etag_src = json.dumps(
                {k: v for k, v in payload.items() if k != "updated_at"},
                sort_keys=True,
                separators=(",", ":"),
            ).encode("utf-8")
            etag = f'"ml-v{self._version}-{hashlib.sha256(etag_src).hexdigest()[:16]}"'

            self._weights_cache_version = self._version
            self._weights_cache_payload = payload
            self._weights_cache_etag = etag
            return payload, etag

    def consolidate_now(self) -> Path:
        """Atomically writes `ml_learned_weights.json` snapshot to disk."""
        payload, _ = self.get_ml_weights()
        tmp = self.snapshot_path.with_suffix(".json.tmp")
        raw = json.dumps(payload, ensure_ascii=False, indent=2)
        tmp.write_text(raw, encoding="utf-8")
        os.replace(tmp, self.snapshot_path)
        with self._lock:
            self._pending_since_consolidate = 0
            self._last_consolidate_ts = time.time()
        return self.snapshot_path

    def stats(self) -> dict[str, Any]:
        payload, _ = self.get_ml_weights()
        out = dict(payload["model_stats"])
        out["version"] = self._version
        out["snapshot_exists"] = self.snapshot_path.is_file()
        return out

    def get_exit_posterior_map(self) -> dict[str, dict[str, Any]]:
        """Returns read-only per-exit Bayesian posterior stats keyed by '<stationId>:<exitCode>'."""
        with self._lock:
            rows = self._conn.execute(
                "SELECT exit_key, prior_category, alpha, beta, use_success_count, use_fail_count, judge_reject_count "
                "FROM exit_posteriors"
            ).fetchall()
        out: dict[str, dict[str, Any]] = {}
        for r in rows:
            a = float(r["alpha"])
            b = float(r["beta"])
            out[str(r["exit_key"])] = {
                "score": round(a / max(1e-6, a + b), 4),
                "alpha": round(a, 2),
                "beta": round(b, 2),
                "use_success_count": int(r["use_success_count"]),
                "use_fail_count": int(r["use_fail_count"]),
                "judge_reject_count": int(r["judge_reject_count"]),
            }
        return out

    def dashboard_summary(self, top_n: int = 25) -> dict[str, Any]:
        """Builds a comprehensive, read-only ML optimizer snapshot for the monitoring dashboard."""
        payload, _ = self.get_ml_weights()
        with self._lock:
            edge_rows = self._conn.execute("SELECT * FROM edge_posteriors").fetchall()
            tr_rows = self._conn.execute(
                "SELECT pair_key, station_a, station_b, ewma_sec, min_sec, max_sec, sample_count, updated_at "
                "FROM transfer_posteriors ORDER BY sample_count DESC, updated_at DESC LIMIT 40"
            ).fetchall()
            cand_gaps_row = self._conn.execute(
                "SELECT COUNT(*) AS c FROM trajectory_gap_clusters WHERE verified = 0"
            ).fetchone()
            ev_type_rows = self._conn.execute(
                "SELECT event_type, COUNT(*) AS c FROM telemetry_events GROUP BY event_type"
            ).fetchall()
            sgd_w = list(self._sgd_weights)
            version = self._version
            total_events = self._total_events
            sgd_updates = self._sgd_updates

        penalized: list[dict[str, Any]] = []
        for r in edge_rows:
            pen, quar = self._compute_edge_penalty(r)
            a = float(r["alpha"])
            b = float(r["beta"])
            fail_prob = b / max(1e-6, a + b)
            penalized.append(
                {
                    "edge_id": int(r["edge_id"]),
                    "penalty": 12.0 if quar else pen,
                    "quarantined": quar,
                    "fail_prob": round(fail_prob, 4),
                    "alpha": round(a, 2),
                    "beta": round(b, 2),
                    "obs_count": int(r["obs_count"]),
                    "stuck_count": int(r["stuck_count"]),
                    "abandoned_count": int(r["abandoned_count"]),
                    "selected_count": int(r["selected_count"]),
                    "ewma_speed_mps": round(float(r["ewma_speed_mps"]), 2),
                    "expected_speed_mps": round(float(r["expected_speed_mps"]), 2),
                    "width_m": round(float(r["width_m"]), 1),
                    "max_grade": round(float(r["max_grade"]), 3),
                    "updated_at": round(float(r["updated_at"]), 1),
                }
            )
        penalized.sort(
            key=lambda x: (1 if x["quarantined"] else 0, x["penalty"], x["stuck_count"], x["obs_count"]),
            reverse=True,
        )

        named_weights: list[dict[str, Any]] = []
        for spec, cur_w, def_w in zip(SGD_FEATURE_SPECS, sgd_w, DEFAULT_SGD_WEIGHTS):
            named_weights.append(
                {
                    "key": spec["key"],
                    "label_zh": spec["label_zh"],
                    "label_en": spec["label_en"],
                    "weight": round(float(cur_w), 4),
                    "default_weight": round(float(def_w), 4),
                    "delta": round(float(cur_w) - float(def_w), 4),
                }
            )

        learned_transfers = [
            {
                "pair_key": str(r["pair_key"]),
                "station_a": int(r["station_a"]),
                "station_b": int(r["station_b"]),
                "ewma_sec": round(float(r["ewma_sec"]), 1),
                "min_sec": round(float(r["min_sec"]), 1),
                "max_sec": round(float(r["max_sec"]), 1),
                "sample_count": int(r["sample_count"]),
                "updated_at": round(float(r["updated_at"]), 1),
            }
            for r in tr_rows
        ]

        return {
            "version": version,
            "total_events": total_events,
            "tracked_edges": len(edge_rows),
            "quarantined_count": len(payload["quarantined_edges"]),
            "quarantined_edges": list(payload["quarantined_edges"]),
            "top_penalized_edges": penalized[: max(1, int(top_n))],
            "verified_bridges": list(payload["learned_bridges"]),
            "verified_bridges_count": len(payload["learned_bridges"]),
            "candidate_gap_clusters": int(cand_gaps_row["c"]) if cand_gaps_row else 0,
            "learned_transfers": learned_transfers,
            "learned_transfers_count": len(learned_transfers),
            "tracked_exits": int(payload["model_stats"]["tracked_exits"]),
            "sgd_updates": sgd_updates,
            "sgd_weights": named_weights,
            "telemetry_by_type": {str(r["event_type"]): int(r["c"]) for r in ev_type_rows},
            "snapshot_exists": self.snapshot_path.is_file(),
        }
