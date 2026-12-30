"""2-Tier Semantic Embedding Cache + Cheap Small AI Route & Exit Judge (Layer 2).

Tier 1a: Exact structural fingerprint lookup in SQLite (< 1 ms).
Tier 1b: Normalized semantic embedding nearest-neighbor lookup (cosine >= 0.93, < 3 ms)
         with structural safety-invariant matching so distinct verdicts never collide.
Tier 2:  Live OpenAI-compatible fast small AI judge with model fallback, bounded
         concurrency, strict JSON parsing, and graceful fail-open degradation.

Every AI-verified route verdict & flagged exit is persisted into SQLite and fed
back into Layer 3 (`MlRoadOptimizer`) automatically.
"""

from __future__ import annotations

import array
import json
import operator
import sqlite3
import threading
import time
from pathlib import Path
from typing import Any, Optional

from config import JudgeConfig
from embeddings import (
    LOCAL_DIM,
    LOCAL_STRUCT_DIM,
    LOCAL_TEXT_DIM,
    canonicalize_route_request,
    compute_pca_2d,
    cosine_similarity,
    describe_embedding_cues,
    embed_exit,
    pack_embedding,
    project_vector_2d,
    unpack_embedding,
)
from llm_client import OpenAICompatClient
from ml_road_optimizer import MlRoadOptimizer

VALID_CATEGORIES: tuple[str, ...] = (
    "STREET_EXIT",
    "PLATFORM_HALL",
    "TRANSFER_CORRIDOR",
    "CONCOURSE",
    "WALKWAY_TUNNEL",
    "NON_EXIT_SIGN",
)
VALID_CATEGORY_SET = set(VALID_CATEGORIES)
NON_STREET_CATEGORIES = {
    "PLATFORM_HALL",
    "TRANSFER_CORRIDOR",
    "CONCOURSE",
    "WALKWAY_TUNNEL",
    "NON_EXIT_SIGN",
}

ROUTE_JUDGE_SYSTEM_PROMPT = """You are a transit navigation quality verifier for an urban rail, high-speed rail, and road network.
Inspect the candidate itineraries carefully and decide which candidates are valid and sensible for a passenger.

Reject a candidate ONLY when it has a genuine navigation flaw:
1. Unnecessary exit-and-reenter at the same station (e.g., already inside a station or arriving by rail, yet exiting to the street/hall and re-entering the same station to board another line when in-station transfer or direct boarding applies).
2. Using an indoor non-exit as a street entrance or exit, such as a platform hall (月台厅/站台厅/Platform Hall), indoor transfer corridor (转乘/换乘厅/联络处), internal concourse hall, or notice/non-exit sign (暂停运行/终到/无车辆/Slots[...]). Report every such non-street exit in `flagged_non_exits`.
3. Obvious absurd backtrack, disconnected mismatch with origin/destination, or violating the requested `avoid` transport modes.

Approve clean routes that use valid street exits (including dual-purpose street exits naming a road/plaza alongside a transfer hint), direct in-station boarding (`inside_start: true`), or clean in-station transfers (`in_station_transfer`).

Write `reason_zh` and `reason_en` as short, natural passenger-facing explanations (never mention system internals or technical terms).
Return ONLY compact valid JSON with no markdown fences and exact keys:
{
  "approved_indices": [0],
  "rejected": [{"index": 1, "reason_zh": "...", "reason_en": "..."}],
  "flagged_non_exits": [{"station_id": 0, "exit_code": "A1", "category": "PLATFORM_HALL"}]
}
Allowed `category` values: STREET_EXIT, PLATFORM_HALL, TRANSFER_CORRIDOR, CONCOURSE, WALKWAY_TUNNEL, NON_EXIT_SIGN."""

EXIT_CLASSIFY_SYSTEM_PROMPT = """You classify transit station exit labels into exactly ONE of 6 categories:
- STREET_EXIT: Usable outdoor street entrance/exit (roads, avenues, plazas, parks, buildings, piers, bus interchanges, OR dual-purpose street exits naming a road/plaza plus a transfer hint such as "大东方道 | 换乘黄线", "穿林路 | 换乘10号线", "沙海绿洲东亭 · T1换乘").
- PLATFORM_HALL: Indoor platform hall or boarding platform (e.g. 上行月台厅A, 一号月台厅, B月台厅, 候车月台). NEVER usable as a street exit.
- TRANSFER_CORRIDOR: Indoor-only rail/transit transfer passage (e.g. 转乘高速铁路, 换乘厅, 联络处, 换乘1/5号线 without a street/road/plaza name).
- CONCOURSE: Indoor station concourse or terminal hall (e.g. 南站厅, 乘车大堂, 候机大厅, 机场大厅) without a street/road name.
- WALKWAY_TUNNEL: Pedestrian tunnel, underpass, skybridge, or plaza walkway (e.g. 东西通行隧道, 地下通道, 空中连廊, Plaza Walkway).
- NON_EXIT_SIGN: Notice, out-of-service warning, terminus/no-train sign, internal lift sign, boarding gate, or raw template string (e.g. 注意：快捷电梯暂停运行, 终到 无车辆, Slots[...], 升降机, 埠口).

Return ONLY compact valid JSON with no markdown fences:
{"category": "STREET_EXIT", "confidence": 0.96, "reason_zh": "...", "reason_en": "..."}"""


def _normalize_category(raw: Any) -> str:
    s = str(raw or "").strip().upper().replace("-", "_").replace(" ", "_")
    if s in VALID_CATEGORY_SET:
        return s
    if "PLATFORM" in s or "月台" in s or "站台" in s:
        return "PLATFORM_HALL"
    if "TRANSFER" in s or "转乘" in s or "换乘" in s or "联络" in s:
        return "TRANSFER_CORRIDOR"
    if "CONCOURSE" in s or "站厅" in s or "大堂" in s or "大厅" in s:
        return "CONCOURSE"
    if "WALK" in s or "TUNNEL" in s or "通道" in s or "连廊" in s or "隧道" in s:
        return "WALKWAY_TUNNEL"
    if "NON" in s or "NOTICE" in s or "SIGN" in s or "LIFT" in s:
        return "NON_EXIT_SIGN"
    return "STREET_EXIT"


def _compute_struct_sig(payload: dict[str, Any], exit_lookup) -> str:
    """Computes a structural safety-invariant signature so Tier 1b cosine matches
    never reuse a verdict across routes with different exit-role or re-entry invariants."""
    cands = payload.get("candidates")
    if not isinstance(cands, list):
        return "n=0"
    avoid = sorted(str(x).upper() for x in (payload.get("avoid") or []))
    parts = [f"n={len(cands)}", "av=" + ",".join(avoid)]
    for idx, c in enumerate(cands):
        if not isinstance(c, dict):
            continue
        legs = c.get("legs") or []
        bad_exit = 0
        reenter = 0
        in_st = 0
        exited: set[str] = set()
        for leg in legs:
            if not isinstance(leg, dict):
                continue
            lt = str(leg.get("type") or leg.get("kind") or "").strip().lower()
            st = str(leg.get("station_id") if leg.get("station_id") is not None else (leg.get("station") or "")).strip()
            ec = str(leg.get("exit_code") or leg.get("code") or "").strip().upper()
            en = str(leg.get("exit_name") or leg.get("destination") or "").lower()
            if "in_station" in lt or leg.get("inside_start"):
                in_st = 1
            if lt in ("exit", "exit_station", "alight_exit") and st:
                exited.add(st)
            if lt in ("enter", "enter_station", "board_exit") and st and st in exited:
                reenter = 1
            cat = exit_lookup(leg.get("station_id"), ec) if ec else None
            if cat in NON_STREET_CATEGORIES or any(k in en for k in ("月台厅", "站台厅", "转乘高速铁路", "暂停运行", "slots[", "无车辆")):
                bad_exit = 1
        parts.append(f"{idx}:{bad_exit}{reenter}{in_st}")
    return "|".join(parts)


class JudgeEngine:
    """Thread-safe 2-Tier semantic cache + small AI route & exit judge."""

    def __init__(
        self,
        cfg: JudgeConfig,
        ml_optimizer: Optional[MlRoadOptimizer] = None,
        client: Optional[OpenAICompatClient] = None,
    ) -> None:
        self.cfg = cfg
        self.client = client if client is not None else OpenAICompatClient(cfg)
        self.ml = ml_optimizer
        self.db_path = Path(cfg.db_path)
        self.db_path.parent.mkdir(parents=True, exist_ok=True)

        self._lock = threading.RLock()
        self._conn = sqlite3.connect(str(self.db_path), check_same_thread=False)
        self._conn.row_factory = sqlite3.Row
        self._conn.execute("PRAGMA journal_mode=WAL;")
        self._conn.execute("PRAGMA synchronous=NORMAL;")
        self._init_schema()

        # In-memory hot structures for sub-3ms Tier 1a/1b lookups
        self._exit_map: dict[str, dict[str, Any]] = {}
        self._exit_meta_extra: dict[str, dict[str, str]] = {}
        self._exit_embed_map: dict[str, array.array] = {}
        self._exit_vecs: list[tuple[str, array.array, dict[str, Any]]] = []
        self._route_exact: dict[str, dict[str, Any]] = {}
        self._route_vecs: list[tuple[str, int, str, array.array, dict[str, Any]]] = []

        self._stats_total = 0
        self._stats_exact_hits = 0
        self._stats_semantic_hits = 0
        self._stats_llm_calls = 0
        self._stats_degraded = 0
        self._tier_lat_sum: dict[str, float] = {
            "exact": 0.0,
            "embedding": 0.0,
            "llm": 0.0,
            "fallback_offline": 0.0,
        }
        self._tier_lat_cnt: dict[str, int] = {
            "exact": 0,
            "embedding": 0,
            "llm": 0,
            "fallback_offline": 0,
        }

        self._pca_rev: int = 0
        self._pca_cache_key: Optional[tuple[int, int, int]] = None
        self._pca_cache_data: Optional[dict[str, Any]] = None

        self._load_existing_cache()
        self._load_bundled_semantics()

    def _init_schema(self) -> None:
        with self._lock:
            self._conn.executescript(
                """
                CREATE TABLE IF NOT EXISTS judged_routes (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    fingerprint TEXT UNIQUE NOT NULL,
                    candidate_count INTEGER NOT NULL,
                    struct_sig TEXT NOT NULL,
                    semantic_text TEXT NOT NULL,
                    embedding BLOB NOT NULL,
                    verdict_json TEXT NOT NULL,
                    model TEXT NOT NULL,
                    hit_count INTEGER NOT NULL DEFAULT 0,
                    created_at REAL NOT NULL,
                    last_hit_at REAL NOT NULL
                );
                CREATE INDEX IF NOT EXISTS idx_judged_routes_fp ON judged_routes(fingerprint);

                CREATE TABLE IF NOT EXISTS learned_exits (
                    exit_key TEXT PRIMARY KEY,
                    station_id INTEGER NOT NULL DEFAULT 0,
                    exit_code TEXT NOT NULL DEFAULT '',
                    station_name TEXT NOT NULL DEFAULT '',
                    destination_text TEXT NOT NULL DEFAULT '',
                    category TEXT NOT NULL,
                    usable_as_street_exit INTEGER NOT NULL,
                    confidence REAL NOT NULL DEFAULT 0.9,
                    reason_zh TEXT NOT NULL DEFAULT '',
                    reason_en TEXT NOT NULL DEFAULT '',
                    embedding BLOB,
                    source TEXT NOT NULL DEFAULT 'seed',
                    updated_at REAL NOT NULL
                );
                """
            )
            self._conn.commit()

    def _load_existing_cache(self) -> None:
        with self._lock:
            rows = self._conn.execute(
                "SELECT fingerprint, candidate_count, struct_sig, embedding, verdict_json, model "
                "FROM judged_routes ORDER BY last_hit_at DESC LIMIT 8000"
            ).fetchall()
            for r in rows:
                try:
                    verdict = json.loads(r["verdict_json"])
                    verdict["_model"] = str(r["model"])
                    vec = unpack_embedding(r["embedding"])
                    fp = str(r["fingerprint"])
                    self._route_exact[fp] = verdict
                    self._route_vecs.append((fp, int(r["candidate_count"]), str(r["struct_sig"]), vec, verdict))
                except Exception:
                    continue

            ex_rows = self._conn.execute("SELECT * FROM learned_exits").fetchall()
            for r in ex_rows:
                rec = {
                    "exit_key": str(r["exit_key"]),
                    "station_id": int(r["station_id"]),
                    "exit_code": str(r["exit_code"]),
                    "station_name": str(r["station_name"]),
                    "destination_text": str(r["destination_text"]),
                    "category": str(r["category"]),
                    "usable_as_street_exit": bool(r["usable_as_street_exit"]),
                    "confidence": float(r["confidence"]),
                    "reason_zh": str(r["reason_zh"]),
                    "reason_en": str(r["reason_en"]),
                    "source": str(r["source"]),
                }
                self._exit_map[rec["exit_key"]] = rec
                if r["embedding"]:
                    try:
                        vec_arr = unpack_embedding(r["embedding"])
                        self._exit_embed_map[rec["exit_key"]] = vec_arr
                        self._exit_vecs.append((rec["exit_key"], vec_arr, rec))
                    except Exception:
                        pass

    def _load_rich_catalog(self) -> dict[str, dict[str, Any]]:
        cat_path = Path(self.cfg.catalog_path)
        if not cat_path.is_file():
            return {}
        try:
            raw = json.loads(cat_path.read_text(encoding="utf-8"))
        except Exception:
            return {}
        if isinstance(raw, dict) and isinstance(raw.get("exits"), dict):
            return raw["exits"]
        return raw if isinstance(raw, dict) else {}

    def _load_bundled_semantics(self) -> None:
        sem_path = Path(self.cfg.semantics_path)
        entries: dict[str, Any] = {}
        if sem_path.is_file():
            try:
                raw = json.loads(sem_path.read_text(encoding="utf-8"))
                e = raw.get("exits") if isinstance(raw, dict) and isinstance(raw.get("exits"), dict) else raw
                if isinstance(e, dict):
                    entries = e
            except Exception:
                entries = {}

        rich_catalog = self._load_rich_catalog()
        if not entries and rich_catalog:
            entries = rich_catalog
        if not entries:
            return

        now = time.time()
        seed_for_ml: dict[str, dict[str, Any]] = {}
        with self._lock:
            cur = self._conn.cursor()
            for key, info in entries.items():
                if ":" not in key or not isinstance(info, dict):
                    continue
                rich = rich_catalog.get(key) if isinstance(rich_catalog.get(key), dict) else {}
                role = _normalize_category(info.get("role") or info.get("category") or rich.get("category") or rich.get("role"))
                conf = float(info.get("conf", info.get("confidence", rich.get("confidence", 0.95))))
                usable = role == "STREET_EXIT"
                sid_s, code = key.split(":", 1)
                try:
                    sid = int(sid_s)
                except ValueError:
                    sid = 0
                st_zh = str(info.get("station_name") or info.get("station_zh") or rich.get("station_zh") or rich.get("station_name") or "").strip()
                st_en = str(info.get("station_en") or rich.get("station_en") or "").strip()
                st_name = st_zh or st_en
                dest = str(info.get("destination") or rich.get("destination") or "").strip()
                reason_zh = str(info.get("reason_zh") or rich.get("reason_zh") or "").strip()
                reason_en = str(info.get("reason_en") or rich.get("reason_en") or "").strip()
                exit_kind = str(info.get("exit_kind") or info.get("exit_kind_raw") or rich.get("exit_kind") or rich.get("exit_kind_raw") or "").strip()
                coord_src = str(info.get("coord_source") or rich.get("coord_source") or "").strip()
                src_model = str(rich.get("model") or info.get("model") or "bundled_semantics").strip() or "bundled_semantics"

                self._exit_meta_extra[key] = {
                    "station_en": st_en,
                    "exit_kind": exit_kind,
                    "coord_source": coord_src,
                }
                seed_for_ml[key] = {"role": role, "conf": conf}

                if key not in self._exit_map:
                    rec = {
                        "exit_key": key,
                        "station_id": sid,
                        "exit_code": code,
                        "station_name": st_name,
                        "destination_text": dest,
                        "category": role,
                        "usable_as_street_exit": usable,
                        "confidence": conf,
                        "reason_zh": reason_zh,
                        "reason_en": reason_en,
                        "source": src_model,
                    }
                    self._exit_map[key] = rec
                    cur.execute(
                        """
                        INSERT OR IGNORE INTO learned_exits (
                            exit_key, station_id, exit_code, station_name, destination_text,
                            category, usable_as_street_exit, confidence, reason_zh, reason_en,
                            embedding, source, updated_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?)
                        """,
                        (
                            key, sid, code, rec["station_name"], rec["destination_text"],
                            role, 1 if usable else 0, conf, rec["reason_zh"], rec["reason_en"],
                            src_model, now,
                        ),
                    )
                else:
                    rec = self._exit_map[key]
                    changed = False
                    if not rec.get("station_name") and st_name:
                        rec["station_name"] = st_name
                        changed = True
                    if not rec.get("destination_text") and dest:
                        rec["destination_text"] = dest
                        changed = True
                    if not rec.get("reason_zh") and reason_zh:
                        rec["reason_zh"] = reason_zh
                        changed = True
                    if not rec.get("reason_en") and reason_en:
                        rec["reason_en"] = reason_en
                        changed = True
                    if rec.get("source") == "bundled_semantics" and src_model != "bundled_semantics":
                        rec["source"] = src_model
                        changed = True
                    if changed:
                        cur.execute(
                            """
                            UPDATE learned_exits
                            SET station_name=?, destination_text=?, reason_zh=?, reason_en=?, source=?
                            WHERE exit_key=?
                            """,
                            (
                                rec["station_name"],
                                rec["destination_text"],
                                rec["reason_zh"],
                                rec["reason_en"],
                                rec["source"],
                                key,
                            ),
                        )

            # Materialize in-memory 192-dim dense vectors for all exits lacking one
            for key, rec in self._exit_map.items():
                if key not in self._exit_embed_map:
                    extra = self._exit_meta_extra.get(key) or {}
                    vec = embed_exit(
                        rec.get("station_name", ""),
                        rec.get("exit_code", ""),
                        rec.get("destination_text", ""),
                        exit_kind=extra.get("exit_kind", ""),
                        coord_source=extra.get("coord_source", ""),
                    )
                    arr = array.array("f", vec)
                    self._exit_embed_map[key] = arr
                    self._exit_vecs.append((key, arr, rec))

            self._pca_rev += 1
            self._conn.commit()
        if self.ml is not None and seed_for_ml:
            self.ml.seed_exit_priors(seed_for_ml)

    def close(self) -> None:
        with self._lock:
            try:
                self._conn.close()
            except Exception:
                pass

    def lookup_exit_category(self, station_id: Any, exit_code: str) -> Optional[str]:
        code = str(exit_code or "").strip()
        if not code or station_id is None:
            return None
        key = f"{station_id}:{code}"
        rec = self._exit_map.get(key)
        return rec["category"] if rec else None

    def _compute_embedding(self, text: str, local_vec: list[float]) -> list[float]:
        # Optional hybrid API embedding if upstream supports /v1/embeddings
        if self.cfg.embed_api_enabled:
            vecs = self.client.embed_texts([text], timeout_sec=1.5)
            if vecs and vecs[0]:
                api_v = vecs[0]
                # Blend normalized API vector (first 128 dims or full) + local structural cues
                norm_api = sum(x * x for x in api_v) ** 0.5
                if norm_api > 1e-12:
                    api_normed = [x / norm_api for x in api_v[:128]]
                    # Pad/trim to 128 then append 64 local structural dims
                    if len(api_normed) < 128:
                        api_normed.extend([0.0] * (128 - len(api_normed)))
                    combined = [x * 0.60 for x in api_normed] + [x * 0.40 for x in local_vec[128:]]
                    n2 = sum(x * x for x in combined) ** 0.5
                    if n2 > 1e-12:
                        return [x / n2 for x in combined]
        return local_vec

    def _build_compact_llm_prompt(self, payload: dict[str, Any]) -> str:
        cands = payload.get("candidates") or []
        enriched_cands = []
        for idx, c in enumerate(cands):
            if not isinstance(c, dict):
                continue
            c_idx = int(c.get("index", idx))
            legs_out = []
            for leg in c.get("legs") or []:
                if not isinstance(leg, dict):
                    continue
                lcopy = dict(leg)
                sid = leg.get("station_id")
                ec = str(leg.get("exit_code") or leg.get("code") or "").strip()
                if ec and sid is not None:
                    known = self.lookup_exit_category(sid, ec)
                    if known:
                        lcopy["known_exit_category"] = known
                legs_out.append(lcopy)
            enriched_cands.append(
                {
                    "index": c_idx,
                    "total_dist_m": c.get("total_dist_m"),
                    "total_sec": c.get("total_sec"),
                    "transfers": c.get("transfers"),
                    "legs": legs_out,
                }
            )
        compact = {
            "origin": payload.get("origin") or payload.get("origin_name") or "",
            "destination": payload.get("destination") or payload.get("dest") or payload.get("dest_name") or "",
            "profile": payload.get("profile") or "",
            "avoid": payload.get("avoid") or [],
            "candidates": enriched_cands,
        }
        return json.dumps(compact, ensure_ascii=False, separators=(",", ":"))

    def _normalize_verdict(self, raw: Any, valid_indices: list[int]) -> dict[str, Any]:
        valid_set = set(valid_indices)
        if not isinstance(raw, dict):
            raise ValueError("LLM verdict is not a JSON object")

        raw_rej = raw.get("rejected") or []
        rejected: list[dict[str, Any]] = []
        rej_set: set[int] = set()
        if isinstance(raw_rej, list):
            for item in raw_rej:
                if not isinstance(item, dict):
                    continue
                try:
                    idx = int(item.get("index"))
                except (TypeError, ValueError):
                    continue
                if idx not in valid_set or idx in rej_set:
                    continue
                rej_set.add(idx)
                rejected.append(
                    {
                        "index": idx,
                        "reason_zh": str(item.get("reason_zh") or "该方案存在不合理的换乘或出入口绕行。").strip(),
                        "reason_en": str(item.get("reason_en") or "This option has an impractical transfer or exit detour.").strip(),
                    }
                )

        raw_app = raw.get("approved_indices")
        approved: list[int] = []
        if isinstance(raw_app, list):
            for x in raw_app:
                try:
                    idx = int(x)
                except (TypeError, ValueError):
                    continue
                if idx in valid_set and idx not in rej_set and idx not in approved:
                    approved.append(idx)
        else:
            approved = [i for i in valid_indices if i not in rej_set]

        # Ensure every candidate is either approved or rejected
        for i in valid_indices:
            if i not in approved and i not in rej_set:
                approved.append(i)

        flagged: list[dict[str, Any]] = []
        raw_flags = raw.get("flagged_non_exits") or []
        if isinstance(raw_flags, list):
            for item in raw_flags:
                if not isinstance(item, dict):
                    continue
                ec = str(item.get("exit_code") or "").strip()
                if not ec:
                    continue
                cat = _normalize_category(item.get("category"))
                if cat == "STREET_EXIT":
                    continue
                sid_raw = item.get("station_id", 0)
                try:
                    sid = int(sid_raw) if sid_raw is not None else 0
                except (TypeError, ValueError):
                    sid = 0
                flagged.append({"station_id": sid, "exit_code": ec, "category": cat})

        return {
            "approved_indices": approved,
            "rejected": rejected,
            "flagged_non_exits": flagged,
        }

    def _persist_route_verdict(
        self,
        fingerprint: str,
        cand_count: int,
        struct_sig: str,
        semantic_text: str,
        vec: list[float],
        verdict: dict[str, Any],
        model: str,
    ) -> None:
        now = time.time()
        blob = pack_embedding(vec)
        v_copy = {
            "approved_indices": verdict["approved_indices"],
            "rejected": verdict["rejected"],
            "flagged_non_exits": verdict["flagged_non_exits"],
        }
        v_json = json.dumps(v_copy, ensure_ascii=False, separators=(",", ":"))
        v_mem = dict(v_copy)
        v_mem["_model"] = model
        arr = array.array("f", vec)

        with self._lock:
            self._conn.execute(
                """
                INSERT INTO judged_routes (
                    fingerprint, candidate_count, struct_sig, semantic_text,
                    embedding, verdict_json, model, hit_count, created_at, last_hit_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, ?)
                ON CONFLICT(fingerprint) DO UPDATE SET
                    embedding=excluded.embedding,
                    verdict_json=excluded.verdict_json,
                    model=excluded.model,
                    last_hit_at=excluded.last_hit_at
                """,
                (fingerprint, cand_count, struct_sig, semantic_text[:4000], blob, v_json, model, now, now),
            )
            self._conn.commit()
            self._route_exact[fingerprint] = v_mem
            # Keep bounded in-memory vector table
            self._route_vecs = [row for row in self._route_vecs if row[0] != fingerprint]
            self._route_vecs.append((fingerprint, cand_count, struct_sig, arr, v_mem))
            if len(self._route_vecs) > 8000:
                self._route_vecs = self._route_vecs[-8000:]
            self._pca_rev += 1

        # Promote flagged non-exits into learned_exits & Layer 3 ML exit_posteriors
        for fl in verdict.get("flagged_non_exits") or []:
            sid = int(fl.get("station_id") or 0)
            ec = str(fl.get("exit_code") or "").strip()
            cat = _normalize_category(fl.get("category"))
            if ec and cat != "STREET_EXIT":
                self._record_learned_exit_from_judge(sid, ec, cat)
                if self.ml is not None:
                    self.ml.record_judge_flagged_exit(sid, ec, cat)

    def _record_learned_exit_from_judge(self, station_id: int, exit_code: str, category: str) -> None:
        if station_id == 0:
            return
        key = f"{station_id}:{exit_code}"
        now = time.time()
        with self._lock:
            existing = self._exit_map.get(key)
            if existing and existing.get("source") == "bundled_semantics" and existing.get("category") == category:
                return
            rec = {
                "exit_key": key,
                "station_id": station_id,
                "exit_code": exit_code,
                "station_name": existing.get("station_name", "") if existing else "",
                "destination_text": existing.get("destination_text", "") if existing else "",
                "category": category,
                "usable_as_street_exit": category == "STREET_EXIT",
                "confidence": 0.90,
                "reason_zh": existing.get("reason_zh", "") if existing else "",
                "reason_en": existing.get("reason_en", "") if existing else "",
                "source": "route_judge_flagged",
            }
            self._exit_map[key] = rec
            self._conn.execute(
                """
                INSERT INTO learned_exits (
                    exit_key, station_id, exit_code, station_name, destination_text,
                    category, usable_as_street_exit, confidence, reason_zh, reason_en,
                    embedding, source, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, 'route_judge_flagged', ?)
                ON CONFLICT(exit_key) DO UPDATE SET
                    category=excluded.category,
                    usable_as_street_exit=excluded.usable_as_street_exit,
                    confidence=excluded.confidence,
                    source=excluded.source,
                    updated_at=excluded.updated_at
                """,
                (
                    key, station_id, exit_code, rec["station_name"], rec["destination_text"],
                    category, 0, 0.90, rec["reason_zh"], rec["reason_en"], now,
                ),
            )
            self._conn.commit()

    def _bump_hit(self, fingerprint: str) -> None:
        now = time.time()
        with self._lock:
            self._conn.execute(
                "UPDATE judged_routes SET hit_count = hit_count + 1, last_hit_at = ? WHERE fingerprint = ?",
                (now, fingerprint),
            )
            self._conn.commit()

    def judge_routes(self, payload: dict[str, Any]) -> dict[str, Any]:
        """Evaluates candidate routes through Tier 1a -> Tier 1b -> Tier 2 (or fail-open)."""
        t0 = time.perf_counter()
        cands = payload.get("candidates")
        if not isinstance(cands, list) or not cands:
            return {
                "approved_indices": [],
                "rejected": [],
                "flagged_non_exits": [],
                "cached": False,
                "cache_tier": "empty",
                "model": "",
                "latency_ms": round((time.perf_counter() - t0) * 1000.0, 2),
            }

        valid_indices = [int(c.get("index", i)) for i, c in enumerate(cands) if isinstance(c, dict)]
        cand_count = len(valid_indices)
        bypass_cache = bool(payload.get("bypass_cache"))

        fingerprint, semantic_text, local_vec = canonicalize_route_request(payload, self.lookup_exit_category)
        struct_sig = _compute_struct_sig(payload, self.lookup_exit_category)

        with self._lock:
            self._stats_total += 1

        # Tier 1a: Exact structural fingerprint lookup (< 1 ms)
        if not bypass_cache:
            with self._lock:
                exact_hit = self._route_exact.get(fingerprint)
            if exact_hit is not None:
                lat_ms = round((time.perf_counter() - t0) * 1000.0, 2)
                with self._lock:
                    self._stats_exact_hits += 1
                    self._tier_lat_sum["exact"] += lat_ms
                    self._tier_lat_cnt["exact"] += 1
                self._bump_hit(fingerprint)
                return {
                    "approved_indices": list(exact_hit["approved_indices"]),
                    "rejected": list(exact_hit["rejected"]),
                    "flagged_non_exits": list(exact_hit["flagged_non_exits"]),
                    "cached": True,
                    "cache_tier": "exact",
                    "model": exact_hit.get("_model", ""),
                    "latency_ms": lat_ms,
                }

        # Tier 1b: Semantic embedding nearest-neighbor lookup (cosine >= threshold, < 3 ms)
        vec = self._compute_embedding(semantic_text, local_vec)
        if not bypass_cache:
            best_sim = -1.0
            best_row = None
            with self._lock:
                snapshot = list(self._route_vecs)
            for fp_i, cnt_i, sig_i, vec_i, verdict_i in snapshot:
                if cnt_i != cand_count or sig_i != struct_sig:
                    continue
                sim = cosine_similarity(vec, vec_i)
                if sim > best_sim:
                    best_sim = sim
                    best_row = (fp_i, verdict_i)
            if best_row is not None and best_sim >= self.cfg.semantic_threshold:
                hit_fp, hit_verdict = best_row
                lat_ms = round((time.perf_counter() - t0) * 1000.0, 2)
                with self._lock:
                    self._stats_semantic_hits += 1
                    self._tier_lat_sum["embedding"] += lat_ms
                    self._tier_lat_cnt["embedding"] += 1
                self._bump_hit(hit_fp)
                return {
                    "approved_indices": list(hit_verdict["approved_indices"]),
                    "rejected": list(hit_verdict["rejected"]),
                    "flagged_non_exits": list(hit_verdict["flagged_non_exits"]),
                    "cached": True,
                    "cache_tier": "embedding",
                    "similarity": round(best_sim, 4),
                    "model": hit_verdict.get("_model", ""),
                    "latency_ms": lat_ms,
                }

        # Tier 2: Live fast small AI judge
        user_prompt = self._build_compact_llm_prompt(payload)
        res = self.client.chat_json(
            ROUTE_JUDGE_SYSTEM_PROMPT,
            user_prompt,
            timeout_sec=self.cfg.timeout_sec,
            max_tokens=2048,
        )
        if res.ok:
            try:
                verdict = self._normalize_verdict(res.parsed, valid_indices)
                self._persist_route_verdict(
                    fingerprint, cand_count, struct_sig, semantic_text, vec, verdict, res.model
                )
                lat_ms = round((time.perf_counter() - t0) * 1000.0, 2)
                with self._lock:
                    self._stats_llm_calls += 1
                    self._tier_lat_sum["llm"] += lat_ms
                    self._tier_lat_cnt["llm"] += 1
                return {
                    "approved_indices": verdict["approved_indices"],
                    "rejected": verdict["rejected"],
                    "flagged_non_exits": verdict["flagged_non_exits"],
                    "cached": False,
                    "cache_tier": "llm",
                    "model": res.model,
                    "latency_ms": lat_ms,
                }
            except Exception:
                pass

        # Safe fail-open degradation when upstream AI is offline, disabled, or times out
        lat_ms = round((time.perf_counter() - t0) * 1000.0, 2)
        with self._lock:
            self._stats_degraded += 1
            self._tier_lat_sum["fallback_offline"] += lat_ms
            self._tier_lat_cnt["fallback_offline"] += 1
        return {
            "approved_indices": list(valid_indices),
            "rejected": [],
            "flagged_non_exits": [],
            "cached": False,
            "cache_tier": "fallback_offline",
            "degraded": True,
            "model": "",
            "latency_ms": lat_ms,
        }

    def classify_exit(self, payload: dict[str, Any]) -> dict[str, Any]:
        """On-the-fly semantic classification + cache for any newly built station exit."""
        t0 = time.perf_counter()
        sid_raw = payload.get("station_id", 0)
        try:
            sid = int(sid_raw) if sid_raw is not None else 0
        except (TypeError, ValueError):
            sid = 0
        code = str(payload.get("exit_code") or payload.get("code") or "MAIN").strip()
        st_name = str(payload.get("station_name") or payload.get("station") or "").strip()
        dest = str(
            payload.get("destination")
            or payload.get("destination_zh")
            or payload.get("exit_name")
            or ""
        ).strip()
        exit_kind = str(payload.get("exit_kind") or "").strip()
        coord_source = str(payload.get("coord_source") or "").strip()
        force = bool(payload.get("force"))
        key = f"{sid}:{code}"

        # Tier 1a exact exit cache
        if not force and sid != 0 and key in self._exit_map:
            rec = self._exit_map[key]
            return {
                "exit_key": key,
                "station_id": sid,
                "exit_code": code,
                "category": rec["category"],
                "usable_as_street_exit": bool(rec["usable_as_street_exit"]),
                "confidence": float(rec["confidence"]),
                "reason_zh": rec.get("reason_zh", ""),
                "reason_en": rec.get("reason_en", ""),
                "cached": True,
                "cache_tier": "exact",
                "model": rec.get("source", ""),
                "latency_ms": round((time.perf_counter() - t0) * 1000.0, 2),
            }

        vec = embed_exit(st_name, code, dest, exit_kind=exit_kind, coord_source=coord_source)

        # Tier 1b semantic exit match (high bar >= 0.96 for newly-built exits)
        if not force:
            best_sim = -1.0
            best_rec = None
            with self._lock:
                ex_snap = list(self._exit_vecs)
            for _, v_i, rec_i in ex_snap:
                sim = cosine_similarity(vec, v_i)
                if sim > best_sim:
                    best_sim = sim
                    best_rec = rec_i
            if best_rec is not None and best_sim >= 0.96:
                return {
                    "exit_key": key,
                    "station_id": sid,
                    "exit_code": code,
                    "category": best_rec["category"],
                    "usable_as_street_exit": bool(best_rec["usable_as_street_exit"]),
                    "confidence": round(float(best_rec["confidence"]) * best_sim, 3),
                    "reason_zh": best_rec.get("reason_zh", ""),
                    "reason_en": best_rec.get("reason_en", ""),
                    "cached": True,
                    "cache_tier": "embedding",
                    "similarity": round(best_sim, 4),
                    "model": best_rec.get("source", ""),
                    "latency_ms": round((time.perf_counter() - t0) * 1000.0, 2),
                }

        # Tier 2 live LLM classification
        user_msg = json.dumps(
            {
                "station": st_name,
                "exit_code": code,
                "destination": dest,
                "exit_kind": exit_kind,
                "coord_source": coord_source,
            },
            ensure_ascii=False,
        )
        res = self.client.chat_json(
            EXIT_CLASSIFY_SYSTEM_PROMPT,
            user_msg,
            timeout_sec=self.cfg.timeout_sec,
            max_tokens=1024,
        )
        if res.ok and isinstance(res.parsed, dict):
            cat = _normalize_category(res.parsed.get("category"))
            conf = float(res.parsed.get("confidence", 0.92))
            conf = max(0.0, min(1.0, conf))
            rz = str(res.parsed.get("reason_zh") or "").strip()
            re_en = str(res.parsed.get("reason_en") or "").strip()
            usable = cat == "STREET_EXIT"
            now = time.time()
            rec = {
                "exit_key": key,
                "station_id": sid,
                "exit_code": code,
                "station_name": st_name,
                "destination_text": dest,
                "category": cat,
                "usable_as_street_exit": usable,
                "confidence": round(conf, 3),
                "reason_zh": rz,
                "reason_en": re_en,
                "source": res.model,
            }
            blob = pack_embedding(vec)
            with self._lock:
                self._exit_map[key] = rec
                arr_vec = array.array("f", vec)
                self._exit_embed_map[key] = arr_vec
                self._exit_vecs = [x for x in self._exit_vecs if x[0] != key]
                self._exit_vecs.append((key, arr_vec, rec))
                self._pca_rev += 1
                self._conn.execute(
                    """
                    INSERT INTO learned_exits (
                        exit_key, station_id, exit_code, station_name, destination_text,
                        category, usable_as_street_exit, confidence, reason_zh, reason_en,
                        embedding, source, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(exit_key) DO UPDATE SET
                        station_name=excluded.station_name,
                        destination_text=excluded.destination_text,
                        category=excluded.category,
                        usable_as_street_exit=excluded.usable_as_street_exit,
                        confidence=excluded.confidence,
                        reason_zh=excluded.reason_zh,
                        reason_en=excluded.reason_en,
                        embedding=excluded.embedding,
                        source=excluded.source,
                        updated_at=excluded.updated_at
                    """,
                    (
                        key, sid, code, st_name, dest, cat, 1 if usable else 0,
                        rec["confidence"], rz, re_en, blob, res.model, now,
                    ),
                )
                self._conn.commit()
            if self.ml is not None and sid != 0:
                self.ml.record_judge_exit_classification(sid, code, cat)
            return {
                "exit_key": key,
                "station_id": sid,
                "exit_code": code,
                "category": cat,
                "usable_as_street_exit": usable,
                "confidence": rec["confidence"],
                "reason_zh": rz,
                "reason_en": re_en,
                "cached": False,
                "cache_tier": "llm",
                "model": res.model,
                "latency_ms": round((time.perf_counter() - t0) * 1000.0, 2),
            }

        # Deterministic offline fallback classifier (fail-open, never crashes)
        cat = self._offline_heuristic_exit_category(dest, exit_kind)
        return {
            "exit_key": key,
            "station_id": sid,
            "exit_code": code,
            "category": cat,
            "usable_as_street_exit": cat == "STREET_EXIT",
            "confidence": 0.65,
            "reason_zh": "离线规则预判",
            "reason_en": "Offline fallback classification",
            "cached": False,
            "cache_tier": "fallback_offline",
            "degraded": True,
            "model": "",
            "latency_ms": round((time.perf_counter() - t0) * 1000.0, 2),
        }

    @staticmethod
    def _offline_heuristic_exit_category(dest: str, exit_kind: str) -> str:
        low = (dest or "").lower()
        ek = (exit_kind or "").lower()
        if any(k in low for k in ("暂停运行", "注意：", "终到", "无车辆", "slots[", "升降机", "埠口")) or "notice" in ek:
            return "NON_EXIT_SIGN"
        if any(k in low for k in ("月台厅", "站台厅", "platform hall", "候车月台", "月台, 候车")):
            return "PLATFORM_HALL"
        has_road = any(k in low for k in ("大道", "路", "街", "道", "广场", "公园", "出口", "步道", "东亭", "村", "rd", "road", "ave"))
        if any(k in low for k in ("通行隧道", "地下通道", "空中连廊", "进站通道", "walkby", "walkway")):
            return "WALKWAY_TUNNEL"
        if any(k in low for k in ("转乘", "换乘", "联络处", "transfer")) and not has_road:
            return "TRANSFER_CORRIDOR"
        if any(k in low for k in ("站厅", "乘车大堂", "候机大厅", "接待大厅", "机场大厅")) and not has_road:
            return "CONCOURSE"
        return "STREET_EXIT"

    def health_stats(self) -> dict[str, Any]:
        with self._lock:
            total = self._stats_total
            hits = self._stats_exact_hits + self._stats_semantic_hits
            hit_rate = round(hits / total, 4) if total > 0 else 0.0
            route_cache_size = len(self._route_exact)
            exit_cache_size = len(self._exit_map)
            exact_hits = self._stats_exact_hits
            sem_hits = self._stats_semantic_hits
            llm_calls = self._stats_llm_calls
            degraded = self._stats_degraded
        out: dict[str, Any] = {
            "ok": True,
            "status": "ok",
            "cache_size": route_cache_size,
            "learned_exits_count": exit_cache_size,
            "requests_total": total,
            "exact_hits": exact_hits,
            "semantic_hits": sem_hits,
            "llm_calls": llm_calls,
            "degraded_fallbacks": degraded,
            "hit_rate": hit_rate,
        }
        out.update(self.cfg.public_summary())
        if self.ml is not None:
            out["ml"] = self.ml.stats()
        return out

    @staticmethod
    def _format_route_summary(semantic_text: str) -> str:
        tokens = [t.strip() for t in (semantic_text or "").split() if t.strip()]
        if not tokens:
            return "未命名路线"
        skip = {
            "ride", "walk", "drive", "transit", "metro", "hsr", "rail", "bus",
            "exit_station", "enter_station", "in_station_transfer", "transfer",
            "platform_hall", "transfer_corridor", "street_exit", "concourse",
            "walkway_tunnel", "non_exit_sign",
        }
        seen: list[str] = []
        for tok in tokens:
            if tok.lower() in skip or tok.isdigit():
                continue
            if tok not in seen:
                seen.append(tok)
            if len(seen) >= 7:
                break
        if len(seen) >= 2:
            head = f"{seen[0]} → {seen[1]}"
            rest = seen[2:6]
            return f"{head} · {' / '.join(rest)}" if rest else head
        return " ".join(tokens[:8])[:96]

    def _avg_latencies_locked(self) -> dict[str, Optional[float]]:
        out: dict[str, Optional[float]] = {}
        for k in ("exact", "embedding", "llm", "fallback_offline"):
            cnt = self._tier_lat_cnt.get(k, 0)
            out[k] = round(self._tier_lat_sum[k] / cnt, 2) if cnt > 0 else None
        return out

    def _ensure_pca_cache(self) -> dict[str, Any]:
        with self._lock:
            cache_key = (len(self._exit_map), len(self._route_vecs), self._pca_rev)
            if self._pca_cache_data is not None and self._pca_cache_key == cache_key:
                return self._pca_cache_data
            exit_items = [
                (k, self._exit_embed_map[k], self._exit_map[k])
                for k in self._exit_map
                if k in self._exit_embed_map
            ]
            route_rows = self._conn.execute(
                "SELECT fingerprint, semantic_text, embedding, verdict_json, model, hit_count "
                "FROM judged_routes ORDER BY last_hit_at DESC LIMIT 200"
            ).fetchall()

        vectors = [it[1] for it in exit_items]
        pca = compute_pca_2d(vectors, n_iters=16)
        mean = pca["mean"]
        pc1 = pca["pc1"]
        pc2 = pca["pc2"]
        coords = pca["coords"]

        # Per-category 192-dim centroids & separation quality diagnostics
        cat_sums: dict[str, list[float]] = {}
        cat_counts: dict[str, int] = {}
        cat_xy_sums: dict[str, list[float]] = {}
        d = len(mean)
        for (_, vec, rec), (x, y) in zip(exit_items, coords):
            c = str(rec.get("category") or "STREET_EXIT")
            if c not in cat_sums:
                cat_sums[c] = [0.0] * d
                cat_counts[c] = 0
                cat_xy_sums[c] = [0.0, 0.0]
            cs = cat_sums[c]
            for j in range(d):
                cs[j] += float(vec[j])
            cat_counts[c] += 1
            cat_xy_sums[c][0] += x
            cat_xy_sums[c][1] += y

        cat_centroids_vec: dict[str, list[float]] = {}
        cat_centroids_2d: dict[str, dict[str, Any]] = {}
        for c, svec in cat_sums.items():
            cnt = max(1, cat_counts[c])
            norm = sum(v * v for v in svec) ** 0.5
            cat_centroids_vec[c] = [v / norm for v in svec] if norm > 1e-12 else svec
            cat_centroids_2d[c] = {
                "count": cnt,
                "x": round(cat_xy_sums[c][0] / cnt, 4),
                "y": round(cat_xy_sums[c][1] / cnt, 4),
            }

        intra_acc: dict[str, float] = {c: 0.0 for c in cat_counts}
        other_acc: dict[str, float] = {c: 0.0 for c in cat_counts}
        hit_acc: dict[str, int] = {c: 0 for c in cat_counts}
        mul = operator.mul
        centroid_keys = list(cat_centroids_vec.keys())
        for _, vec, rec in exit_items:
            c = str(rec.get("category") or "STREET_EXIT")
            s_own = sum(map(mul, vec, cat_centroids_vec[c]))
            intra_acc[c] += s_own
            best_other = -1.0
            for oc in centroid_keys:
                if oc == c:
                    continue
                so = sum(map(mul, vec, cat_centroids_vec[oc]))
                if so > best_other:
                    best_other = so
            if best_other > -1.0:
                other_acc[c] += best_other
                if s_own > best_other:
                    hit_acc[c] += 1

        quality_by_cat: dict[str, dict[str, Any]] = {}
        for c in VALID_CATEGORIES:
            if c not in cat_counts:
                continue
            cnt = max(1, cat_counts[c])
            intra = intra_acc[c] / cnt
            other_mean = other_acc[c] / cnt if len(centroid_keys) > 1 else 0.0
            acc = hit_acc[c] / cnt if len(centroid_keys) > 1 else 1.0
            quality_by_cat[c] = {
                "count": cat_counts[c],
                "intra_centroid_sim": round(intra, 4),
                "nearest_other_sim": round(other_mean, 4),
                "separation_margin": round(intra - other_mean, 4),
                "nearest_centroid_acc": round(acc, 4),
            }

        pca_exits = [
            {
                "k": key,
                "st": rec.get("station_name") or "",
                "code": rec.get("exit_code") or "",
                "dest": (rec.get("destination_text") or "")[:90],
                "cat": rec.get("category") or "STREET_EXIT",
                "conf": round(float(rec.get("confidence", 0.95)), 3),
                "x": xy[0],
                "y": xy[1],
            }
            for (key, _, rec), xy in zip(exit_items, coords)
        ]

        pca_routes: list[dict[str, Any]] = []
        for r in route_rows:
            try:
                rvec = unpack_embedding(r["embedding"])
                rx, ry = project_vector_2d(rvec, mean, pc1, pc2)
                verdict = json.loads(r["verdict_json"])
                pca_routes.append(
                    {
                        "fp": str(r["fingerprint"])[:12],
                        "summary": self._format_route_summary(str(r["semantic_text"])),
                        "approved": len(verdict.get("approved_indices") or []),
                        "rejected": len(verdict.get("rejected") or []),
                        "hits": int(r["hit_count"]),
                        "model": str(r["model"]),
                        "x": rx,
                        "y": ry,
                    }
                )
            except Exception:
                continue

        result = {
            "mean": mean,
            "pc1": pc1,
            "pc2": pc2,
            "explained_variance_ratio": pca["explained_variance_ratio"],
            "centroids": cat_centroids_2d,
            "quality_by_category": quality_by_cat,
            "exits": pca_exits,
            "routes": pca_routes,
        }
        with self._lock:
            self._pca_cache_key = cache_key
            self._pca_cache_data = result
        return result

    def warm_dashboard_cache(self) -> float:
        """Pre-computes the 2D PCA projection so the first `/api/dashboard` stays < 20 ms."""
        t0 = time.perf_counter()
        self._ensure_pca_cache()
        return round((time.perf_counter() - t0) * 1000.0, 1)

    def dashboard_snapshot(self, uptime_sec: float = 0.0) -> dict[str, Any]:
        """Comprehensive read-only observability snapshot (ZERO secrets, ZERO internal IPs)."""
        pca = self._ensure_pca_cache()
        with self._lock:
            total = self._stats_total
            exact_hits = self._stats_exact_hits
            sem_hits = self._stats_semantic_hits
            llm_calls = self._stats_llm_calls
            degraded = self._stats_degraded
            hits = exact_hits + sem_hits
            hit_rate = round(hits / total, 4) if total > 0 else 0.0
            route_cache_size = len(self._route_exact)
            exit_cache_size = len(self._exit_map)
            embedded_exits_count = len(self._exit_embed_map)
            avg_lat = self._avg_latencies_locked()

            cat_counts = {c: 0 for c in VALID_CATEGORIES}
            for rec in self._exit_map.values():
                c = str(rec.get("category") or "STREET_EXIT")
                cat_counts[c] = cat_counts.get(c, 0) + 1

            recent_rows = self._conn.execute(
                "SELECT id, fingerprint, candidate_count, semantic_text, verdict_json, model, hit_count, created_at, last_hit_at "
                "FROM judged_routes ORDER BY last_hit_at DESC LIMIT 50"
            ).fetchall()
            hit_sum_row = self._conn.execute(
                "SELECT COALESCE(SUM(hit_count), 0) AS s FROM judged_routes"
            ).fetchone()
            persisted_hit_count = int(hit_sum_row["s"]) if hit_sum_row else 0

        recent_routes: list[dict[str, Any]] = []
        for r in recent_rows:
            try:
                verdict = json.loads(r["verdict_json"])
            except Exception:
                verdict = {"approved_indices": [], "rejected": [], "flagged_non_exits": []}
            rej_list = verdict.get("rejected") or []
            app_list = verdict.get("approved_indices") or []
            flags = verdict.get("flagged_non_exits") or []
            recent_routes.append(
                {
                    "id": int(r["id"]),
                    "fingerprint_prefix": str(r["fingerprint"])[:12],
                    "candidate_count": int(r["candidate_count"]),
                    "route_summary": self._format_route_summary(str(r["semantic_text"])),
                    "approved_indices": app_list,
                    "approved_count": len(app_list),
                    "rejected_count": len(rej_list),
                    "rejected": rej_list,
                    "flagged_non_exits": flags,
                    "model": str(r["model"]),
                    "hit_count": int(r["hit_count"]),
                    "created_at": round(float(r["created_at"]), 1),
                    "last_hit_at": round(float(r["last_hit_at"]), 1),
                }
            )

        street_count = cat_counts.get("STREET_EXIT", 0)
        non_street_count = exit_cache_size - street_count
        pub = self.cfg.public_summary()

        return {
            "ok": True,
            "generated_at": round(time.time(), 1),
            "uptime_sec": round(float(uptime_sec), 1),
            "service": {
                "enabled": pub["enabled"],
                "chat_model": pub["chat_model"],
                "fallback_models": pub["fallback_models"],
                "timeout_sec": pub["timeout_sec"],
            },
            "embedding": {
                "embed_mode": pub["embed_mode"],
                "embed_model": pub["embed_model"],
                "dim": LOCAL_DIM,
                "text_dim": LOCAL_TEXT_DIM,
                "struct_dim": LOCAL_STRUCT_DIM,
                "semantic_threshold": self.cfg.semantic_threshold,
                "exit_semantic_threshold": 0.96,
                "cache_size": route_cache_size,
                "learned_exits_count": exit_cache_size,
                "embedded_exits_count": embedded_exits_count,
                "requests_total": total,
                "exact_hits": exact_hits,
                "semantic_hits": sem_hits,
                "llm_calls": llm_calls,
                "degraded_fallbacks": degraded,
                "hit_rate": hit_rate,
                "persisted_hit_count": persisted_hit_count,
                "avg_latency_ms": avg_lat,
                "pca_explained_variance_ratio": pca["explained_variance_ratio"],
                "quality_by_category": pca["quality_by_category"],
            },
            "exit_categories": {
                "counts": cat_counts,
                "total": exit_cache_size,
                "street_count": street_count,
                "non_street_count": non_street_count,
            },
            "recent_routes": recent_routes,
            "pca": {
                "explained_variance_ratio": pca["explained_variance_ratio"],
                "centroids": pca["centroids"],
                "exits": pca["exits"],
                "routes": pca["routes"],
            },
            "ml": self.ml.dashboard_summary() if self.ml is not None else {},
        }

    def query_exits(
        self,
        *,
        category: str = "",
        q: str = "",
        limit: int = 100,
        offset: int = 0,
    ) -> dict[str, Any]:
        """Searchable/filterable view of all learned station exits with live ML posteriors."""
        cat_filter = (category or "").strip().upper()
        q_norm = (q or "").strip().lower()
        lim = max(1, min(500, int(limit)))
        off = max(0, int(offset))

        posteriors = self.ml.get_exit_posterior_map() if self.ml is not None else {}
        with self._lock:
            all_recs = list(self._exit_map.values())
            extra_map = dict(self._exit_meta_extra)

        matched: list[dict[str, Any]] = []
        for rec in all_recs:
            cat = str(rec.get("category") or "STREET_EXIT")
            if cat_filter == "NON_STREET":
                if cat == "STREET_EXIT":
                    continue
            elif cat_filter and cat_filter != "ALL":
                if cat != cat_filter:
                    continue

            key = str(rec["exit_key"])
            extra = extra_map.get(key) or {}
            st_zh = str(rec.get("station_name") or "")
            st_en = str(extra.get("station_en") or "")
            code = str(rec.get("exit_code") or "")
            dest = str(rec.get("destination_text") or "")
            reason = str(rec.get("reason_zh") or rec.get("reason_en") or "")

            if q_norm:
                hay = f"{st_zh} {st_en} {code} {dest} {reason} {key} {cat}".lower()
                if q_norm not in hay:
                    continue

            post = posteriors.get(key)
            matched.append(
                {
                    "exit_key": key,
                    "station_id": int(rec.get("station_id", 0)),
                    "station_name": st_zh,
                    "station_en": st_en,
                    "exit_code": code,
                    "destination": dest,
                    "category": cat,
                    "usable_as_street_exit": bool(rec.get("usable_as_street_exit", cat == "STREET_EXIT")),
                    "confidence": round(float(rec.get("confidence", 0.95)), 3),
                    "posterior_score": post["score"] if post else (0.94 if cat == "STREET_EXIT" else 0.05),
                    "use_success_count": post["use_success_count"] if post else 0,
                    "use_fail_count": post["use_fail_count"] if post else 0,
                    "judge_reject_count": post["judge_reject_count"] if post else 0,
                    "reason_zh": reason,
                    "source": str(rec.get("source") or ""),
                }
            )

        # Put non-street or high-signal items in predictable station/code order
        cat_rank = {
            "PLATFORM_HALL": 0,
            "TRANSFER_CORRIDOR": 1,
            "CONCOURSE": 2,
            "WALKWAY_TUNNEL": 3,
            "NON_EXIT_SIGN": 4,
            "STREET_EXIT": 5,
        }
        matched.sort(key=lambda x: (cat_rank.get(x["category"], 9), x["station_name"], x["exit_code"]))

        return {
            "ok": True,
            "total_all": len(all_recs),
            "total_matched": len(matched),
            "limit": lim,
            "offset": off,
            "category": cat_filter or "ALL",
            "q": q or "",
            "items": matched[off : off + lim],
        }

    def analyze_similarity(self, payload: dict[str, Any]) -> dict[str, Any]:
        """Interactive Embedding Similarity Lab (< 5 ms): pairwise cosine + cues + Top-8 neighbors."""
        t0 = time.perf_counter()
        query = str(payload.get("query") or "").strip()
        text_a = str(payload.get("text_a") or query or "").strip()
        text_b = str(payload.get("text_b") or "").strip()
        station_a = str(payload.get("station_a") or "").strip()
        code_a = str(payload.get("code_a") or "").strip()
        station_b = str(payload.get("station_b") or "").strip()
        code_b = str(payload.get("code_b") or "").strip()
        top_k = max(1, min(20, int(payload.get("top_k") or 8)))

        if not text_a and not text_b:
            return {
                "ok": False,
                "error": "text_a or query is required",
                "latency_ms": round((time.perf_counter() - t0) * 1000.0, 2),
            }
        if not text_a:
            text_a, text_b = text_b, ""

        vec_a = embed_exit(station_a, code_a, text_a)
        cues_a = describe_embedding_cues(text_a, exit_code=code_a)

        sim_total: Optional[float] = None
        sim_text: Optional[float] = None
        sim_struct: Optional[float] = None
        cues_b: list[str] = []
        vec_b: Optional[list[float]] = None

        if text_b:
            vec_b = embed_exit(station_b, code_b, text_b)
            cues_b = describe_embedding_cues(text_b, exit_code=code_b)
            sim_total = round(cosine_similarity(vec_a, vec_b), 4)
            sim_text = round(cosine_similarity(vec_a[:LOCAL_TEXT_DIM], vec_b[:LOCAL_TEXT_DIM]), 4)
            sim_struct = round(cosine_similarity(vec_a[LOCAL_TEXT_DIM:], vec_b[LOCAL_TEXT_DIM:]), 4)

        with self._lock:
            exit_snap = [(k, self._exit_embed_map[k], self._exit_map[k]) for k in self._exit_map if k in self._exit_embed_map]
            route_snap = list(self._route_vecs)
            route_meta_rows = self._conn.execute(
                "SELECT fingerprint, semantic_text, model, hit_count FROM judged_routes"
            ).fetchall()
            pca_cache = self._pca_cache_data

        route_meta = {
            str(r["fingerprint"]): (str(r["semantic_text"]), str(r["model"]), int(r["hit_count"]))
            for r in route_meta_rows
        }

        mul = operator.mul
        scored_exits: list[tuple[float, str, dict[str, Any]]] = []
        for k, v_i, rec_i in exit_snap:
            s = sum(map(mul, vec_a, v_i)) if len(v_i) == len(vec_a) else cosine_similarity(vec_a, v_i)
            scored_exits.append((s, k, rec_i))
        scored_exits.sort(key=lambda x: x[0], reverse=True)

        nearest_exits = [
            {
                "exit_key": k,
                "station_name": rec.get("station_name") or "",
                "exit_code": rec.get("exit_code") or "",
                "destination": rec.get("destination_text") or "",
                "category": rec.get("category") or "STREET_EXIT",
                "confidence": round(float(rec.get("confidence", 0.95)), 3),
                "reason_zh": rec.get("reason_zh") or "",
                "similarity": round(sim, 4),
            }
            for sim, k, rec in scored_exits[:top_k]
        ]

        scored_routes: list[tuple[float, str, dict[str, Any]]] = []
        for fp_i, _, _, v_i, verdict_i in route_snap:
            s = sum(map(mul, vec_a, v_i)) if len(v_i) == len(vec_a) else cosine_similarity(vec_a, v_i)
            scored_routes.append((s, fp_i, verdict_i))
        scored_routes.sort(key=lambda x: x[0], reverse=True)

        nearest_routes = []
        for sim, fp_i, verdict_i in scored_routes[:top_k]:
            stxt, rmodel, rhits = route_meta.get(fp_i, ("", verdict_i.get("_model", ""), 0))
            nearest_routes.append(
                {
                    "fingerprint_prefix": fp_i[:12],
                    "route_summary": self._format_route_summary(stxt),
                    "approved_count": len(verdict_i.get("approved_indices") or []),
                    "rejected_count": len(verdict_i.get("rejected") or []),
                    "model": rmodel,
                    "hit_count": rhits,
                    "similarity": round(sim, 4),
                }
            )

        pca_pt_a = None
        pca_pt_b = None
        if pca_cache and pca_cache.get("mean"):
            ax, ay = project_vector_2d(vec_a, pca_cache["mean"], pca_cache["pc1"], pca_cache["pc2"])
            pca_pt_a = {"x": ax, "y": ay}
            if vec_b is not None:
                bx, by = project_vector_2d(vec_b, pca_cache["mean"], pca_cache["pc1"], pca_cache["pc2"])
                pca_pt_b = {"x": bx, "y": by}

        return {
            "ok": True,
            "latency_ms": round((time.perf_counter() - t0) * 1000.0, 2),
            "dim": LOCAL_DIM,
            "text_dim": LOCAL_TEXT_DIM,
            "struct_dim": LOCAL_STRUCT_DIM,
            "semantic_threshold": self.cfg.semantic_threshold,
            "text_a": text_a,
            "text_b": text_b,
            "cosine_similarity": sim_total,
            "text_cosine": sim_text,
            "struct_cosine": sim_struct,
            "cues_a": cues_a,
            "cues_b": cues_b,
            "pca_point_a": pca_pt_a,
            "pca_point_b": pca_pt_b,
            "nearest_exits": nearest_exits,
            "nearest_routes": nearest_routes,
        }
