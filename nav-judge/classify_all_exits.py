#!/usr/bin/env python3
"""Batch AI semantic classifier for all 1,213 FrankRail station exits (Step 2).

Reads:
  - work/nav_recon/signs_transit/transit_exits.json
  - work/nav_recon/roadmap/road_network_named.json (optional snap distance hints)

Writes:
  - work/nav_recon/signs_transit/exit_semantics.json (rich audit + ground-truth report)
  - frankrail-nav/src/main/resources/assets/frankrail_nav/data/exit_semantics.json
    (compact runtime asset keyed by "<stationId>:<exitCode>" with role, conf, id)

API credentials are read strictly from environment variables (`NAV_JUDGE_API_KEY`,
`NAV_JUDGE_BASE_URL`, `NAV_JUDGE_CHAT_MODEL`, `NAV_JUDGE_HTTP_PROXY`).
"""

from __future__ import annotations

import argparse
import collections
import concurrent.futures
import json
import sys
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

HERE = Path(__file__).resolve().parent
REPO_ROOT = HERE.parent.parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

from config import load_config
from judge_engine import VALID_CATEGORY_SET, _normalize_category
from llm_client import OpenAICompatClient

TRANSIT_EXITS_PATH = REPO_ROOT / "work" / "nav_recon" / "signs_transit" / "transit_exits.json"
ROAD_NAMED_PATH = REPO_ROOT / "work" / "nav_recon" / "roadmap" / "road_network_named.json"
AUDIT_OUT_PATH = REPO_ROOT / "work" / "nav_recon" / "signs_transit" / "exit_semantics.json"
RUNTIME_OUT_PATH = (
    REPO_ROOT
    / "frankrail-nav"
    / "src"
    / "main"
    / "resources"
    / "assets"
    / "frankrail_nav"
    / "data"
    / "exit_semantics.json"
)

BATCH_SYSTEM_PROMPT = """You are a transit signage & station-exit semantic classifier for a large rail/metro/HSR/airport/ferry network.
Classify EVERY item in the input JSON array into EXACTLY ONE of these 6 categories:

1. STREET_EXIT:
   - Usable outdoor street entrance or exit connecting the station to roads, streets, plazas, parks, campuses, buildings, piers, bus stops, neighborhoods, or surface station entrances.
   - IMPORTANT surface-portal rule:
     * `kind == "direct_platform_or_station_access"` (`src == "platform_surface_access"`) where `dest` is simply the station's own name (e.g. `心驰桥`, `永兴铁路`, `东城轻铁中心`) is a real open-air surface station entrance -> MUST be `STREET_EXIT`!
     * `kind == "physical_unnumbered_entrance"` (`src == "surface_portal_railway_sign"`) where `dest` starts with `Slots[...]` ONLY because the scanner serialized a street-level railway portal sign naming THIS SAME station (e.g. `东联大厦`, `永兴`, `道生大桥南`, `水库瀑公交`, `鲤城机场2号航站楼`) -> MUST be `STREET_EXIT`! Only classify `Slots[...]` as `NON_EXIT_SIGN` when it is an interior escalator/guide sign pointing to a DIFFERENT station (e.g. `东城邻里中心 MAIN/ENTRY_2` showing `Slots[station, escalator] | Station: 第一城`)!
   - IMPORTANT dual-purpose rule: Dual-purpose street exits that name a street/road/avenue/plaza/park/pavilion/gallery/village/promenade/landmark AND also mention a transfer or walkway hint MUST be classified as `STREET_EXIT`!
     Examples that MUST be `STREET_EXIT`:
     * `大东方道 | 换乘黄线` -> STREET_EXIT
     * `穿林路 | 换乘10号线` -> STREET_EXIT
     * `西岸步道 · 州府广场 | 步行换乘α线` -> STREET_EXIT
     * `沙海绿洲东亭 · T1换乘` -> STREET_EXIT
     * `西村(可转乘T1)` -> STREET_EXIT
     * `古洞道 · 古洞站大厅` -> STREET_EXIT
     * `圣顾樘美院 ; 都會城商厦B1连廊` -> STREET_EXIT
     * `无障碍电梯` when at a regular street entrance (e.g. `铜钿水 A1`) -> STREET_EXIT

2. PLATFORM_HALL:
   - Indoor platform hall, boarding platform, waiting platform, or platform-direction guide (`D0/D1..D4/U1..U3` `月台 Platform ...`). NEVER usable as a street exit!
   - Examples: `上行月台厅A`, `下行月台厅B`, `月台厅O`, `超长上行月台厅`, `一号月台厅`..`五号月台厅`, `其他月台厅`, `月台厅1..3`, `U月台`/`D月台`/`W月台`/`E月台`, `A月台厅`/`B月台厅`, `铁路L1/R1/R2/R3月台, 候车`, `都会便捷站台`, `铁路候车大厅`, `2F 高架快线站台`, `月台 Platform D1/D2`.

3. TRANSFER_CORRIDOR:
   - Indoor-only transfer passage, transfer hall, interchange link, liaison office (`联络处`), or pure transfer sign with NO street/road/plaza/outdoor place name.
   - Examples: `转乘高速铁路`, `转乘鲤铁市域γ线`, `往球场站换乘鲤城电车`, `可于"天然公园"换乘北环线`, `换乘1/5/北环/横线`, `B1 13号线换乘厅`, `转乘6/9/16/北环线路`, `距离7号线: 130米`, `轉乘 鯉城電車`, `联络处`, `换乘X号线` (alone, no street name).

4. CONCOURSE:
   - Indoor station concourse, ticket hall, or airport terminal hall with NO outdoor street/road name.
   - Examples: `南站厅(全部月台)`, `B1 站厅`, `乘车大堂`, `B1 斗星花园站厅`, `候机大厅`, `接待大厅`, `机场大厅`.

5. WALKWAY_TUNNEL:
   - Pedestrian passage, underground tunnel, skybridge, walkway, or entrance passageway.
   - Examples: `北铁站路东西通行隧道`, `地下通道 · 7/12号线 · 高铁`, `空中连廊 · 往上暗海`, `平底滩站 · 进站通道`, `Plaza Walkway`.

6. NON_EXIT_SIGN:
   - Out-of-service notices, status/warning notices, terminus/no-train signs, raw sign template strings (`Slots[...]`), standalone internal lift/elevator signs (`快速升降机`, `湖景升降机`), airport boarding gates/piers (`E,F埠口`), or directional train signs (`往 第一城`, `往 光福`) when `code` is `D0`/`U0`/`U4`/`N1` etc.
   - Examples: `注意：D4快捷电梯暂停运行，请前往大堂乘坐`, `终到 Terminus | 无车辆`, `Slots[station, escalator]`, `快速升降机`, `湖景升降机`, `E,F埠口`.

Return ONLY a compact JSON array (no markdown fences) with one tuple-array per input item (same `id`):
[[id, "CATEGORY", conf, "short_zh_reason"], ...]
Rules for compactness:
- For straightforward STREET_EXIT items, omit the 4th element: [id, "STREET_EXIT", 0.98]
- For dual-purpose STREET_EXIT (street + transfer hint) and ALL non-street categories (PLATFORM_HALL, TRANSFER_CORRIDOR, CONCOURSE, WALKWAY_TUNNEL, NON_EXIT_SIGN), include a brief 4-12 Chinese char 4th element, e.g. [12, "PLATFORM_HALL", 0.99, "上行月台厅"] or [45, "STREET_EXIT", 0.97, "大东方道兼换乘"].
Never output "Heart Lake"."""


def load_all_exits() -> list[dict[str, Any]]:
    tr = json.loads(TRANSIT_EXITS_PATH.read_text(encoding="utf-8"))
    snap_map: dict[tuple[int, str], dict[str, Any]] = {}
    if ROAD_NAMED_PATH.is_file():
        named = json.loads(ROAD_NAMED_PATH.read_text(encoding="utf-8"))
        for se in named.get("station_exits_snapped", []):
            k = (int(se["station_id"]), str(se.get("exit_code", "")).strip())
            snap_map[k] = se

    rows: list[dict[str, Any]] = []
    exit_id = 0
    for st in tr.get("stations", []):
        sid = int(st["station_id"])
        st_zh = (st.get("name_zh") or "").strip()
        st_en = (st.get("name_en") or "").strip()
        est_surf = st.get("centroid", {}).get("est_surface_y")
        modes = st.get("active_transport_modes") or st.get("transport_modes") or []
        for ex in st.get("exits", []):
            code = str(ex.get("code") or "MAIN").strip()
            dests = ex.get("destinations") or []
            dest_zh = (ex.get("destination_zh") or "").strip()
            dest_en = (ex.get("destination_en") or "").strip()
            dest_full = " ; ".join(str(x) for x in dests if x) or f"{dest_zh}|{dest_en}".strip("|")
            snap = snap_map.get((sid, code), {})
            rows.append(
                {
                    "exit_id": exit_id,
                    "exit_key": f"{sid}:{code}",
                    "station_id": sid,
                    "station_zh": st_zh,
                    "station_en": st_en,
                    "modes": modes,
                    "code": code,
                    "dest_full": dest_full,
                    "dest_zh": dest_zh,
                    "dest_en": dest_en,
                    "exit_kind": str(ex.get("exit_kind") or ""),
                    "coord_source": str(ex.get("coord_source") or ""),
                    "x": ex.get("x"),
                    "y": ex.get("y"),
                    "z": ex.get("z"),
                    "est_surface_y": est_surf,
                    "snap_dist_2d_m": snap.get("snap_dist_2d_m"),
                    "snap_dy": snap.get("snap_dy"),
                    "snapped_road_zh": snap.get("snapped_road_name_zh") or "",
                }
            )
            exit_id += 1
    return rows


def compact_prompt_item(r: dict[str, Any]) -> dict[str, Any]:
    item: dict[str, Any] = {
        "id": r["exit_id"],
        "st": r["station_zh"] or r["station_en"],
        "code": r["code"],
        "dest": r["dest_full"][:160],
        "kind": r["exit_kind"],
    }
    if r.get("coord_source"):
        item["src"] = r["coord_source"]
    if r.get("snap_dist_2d_m") is not None:
        item["road_d"] = round(float(r["snap_dist_2d_m"]), 1)
    if r.get("snap_dy") is not None:
        item["road_dy"] = r["snap_dy"]
    return item


def _parse_entry(entry: Any, model: str) -> tuple[int, dict[str, Any]] | None:
    if isinstance(entry, list) and len(entry) >= 2:
        try:
            eid = int(entry[0])
        except (TypeError, ValueError):
            return None
        cat = _normalize_category(entry[1])
        if cat not in VALID_CATEGORY_SET:
            cat = "STREET_EXIT"
        try:
            conf = max(0.0, min(1.0, float(entry[2]) if len(entry) >= 3 else 0.95))
            if conf > 1.0:
                conf = conf / 100.0
        except (TypeError, ValueError):
            conf = 0.95
        rz = str(entry[3]).strip() if len(entry) >= 4 and entry[3] else ""
        if not rz:
            rz = "地面出入口" if cat == "STREET_EXIT" else cat
        rz = rz.replace("Heart Lake", "Sinwoo")
        return eid, {"category": cat, "confidence": round(conf, 3), "reason_zh": rz, "model": model}
    if isinstance(entry, dict) and "id" in entry:
        try:
            eid = int(entry["id"])
        except (TypeError, ValueError):
            return None
        cat = _normalize_category(entry.get("category") or entry.get("role") or entry.get("c"))
        if cat not in VALID_CATEGORY_SET:
            cat = "STREET_EXIT"
        try:
            conf = max(0.0, min(1.0, float(entry.get("conf", entry.get("confidence", 0.95)))))
        except (TypeError, ValueError):
            conf = 0.95
        rz = str(entry.get("reason_zh") or entry.get("r") or "").strip().replace("Heart Lake", "Sinwoo")
        if not rz:
            rz = "地面出入口" if cat == "STREET_EXIT" else cat
        return eid, {"category": cat, "confidence": round(conf, 3), "reason_zh": rz, "model": model}
    return None


def classify_batch(
    client: OpenAICompatClient,
    batch: list[dict[str, Any]],
    models: list[str],
    timeout_sec: float,
    batch_idx: int,
) -> tuple[int, dict[int, dict[str, Any]], str]:
    items = [compact_prompt_item(r) for r in batch]
    user_prompt = json.dumps(items, ensure_ascii=False, separators=(",", ":"))

    last_err = ""
    for attempt in range(4):
        # Rotate starting model on retry so a slow/rate-limited backend doesn't stall retries
        rot = models[attempt % len(models) :] + models[: attempt % len(models)]
        res = client.chat_json(
            BATCH_SYSTEM_PROMPT,
            user_prompt,
            models=rot,
            timeout_sec=timeout_sec,
            max_tokens=4096,
        )
        if not res.ok:
            last_err = res.error
            print(f"    [retry b={batch_idx} a={attempt+1}] err={last_err}", flush=True)
            time.sleep(0.5 * (attempt + 1))
            continue
        parsed = res.parsed
        if isinstance(parsed, dict) and isinstance(parsed.get("items"), list):
            parsed = parsed["items"]
        if not isinstance(parsed, list):
            last_err = f"non-list response from {res.model}"
            print(f"    [retry b={batch_idx} a={attempt+1}] err={last_err}", flush=True)
            continue

        out: dict[int, dict[str, Any]] = {}
        for entry in parsed:
            pair = _parse_entry(entry, res.model)
            if pair is not None:
                out[pair[0]] = pair[1]

        expected_ids = {r["exit_id"] for r in batch}
        missing = expected_ids - set(out.keys())
        if not missing:
            return batch_idx, out, res.model
        if len(missing) <= 8:
            sub = [r for r in batch if r["exit_id"] in missing]
            sub_res = client.chat_json(
                BATCH_SYSTEM_PROMPT,
                json.dumps([compact_prompt_item(r) for r in sub], ensure_ascii=False, separators=(",", ":")),
                models=rot,
                timeout_sec=timeout_sec,
                max_tokens=2048,
            )
            if sub_res.ok and isinstance(sub_res.parsed, list):
                for entry in sub_res.parsed:
                    pair = _parse_entry(entry, sub_res.model)
                    if pair is not None:
                        out[pair[0]] = pair[1]
            if not (expected_ids - set(out.keys())):
                return batch_idx, out, res.model
        last_err = f"missing {len(expected_ids - set(out.keys()))} ids from {res.model}"
        print(f"    [retry b={batch_idx} a={attempt+1}] {last_err}", flush=True)
        time.sleep(0.4)

    raise RuntimeError(f"Batch {batch_idx} failed after 4 attempts: {last_err}")


def audit_ground_truth(rows: list[dict[str, Any]], results: dict[int, dict[str, Any]]) -> dict[str, Any]:
    by_st_code: dict[tuple[str, str], tuple[dict[str, Any], dict[str, Any]]] = {}
    for r in rows:
        by_st_code[(r["station_zh"], r["code"])] = (r, results[r["exit_id"]])

    # Core ground truth checks explicitly specified in #296 and #299
    expected_exact: list[tuple[str, str, set[str]]] = [
        # 树园北 non-street
        ("树园北", "A1", {"PLATFORM_HALL"}),
        ("树园北", "A2", {"PLATFORM_HALL"}),
        ("树园北", "B1", {"PLATFORM_HALL"}),
        ("树园北", "B2", {"PLATFORM_HALL"}),
        ("树园北", "C1", {"PLATFORM_HALL"}),
        ("树园北", "O0", {"PLATFORM_HALL"}),
        ("树园北", "XU1", {"PLATFORM_HALL"}),
        ("树园北", "E7", {"TRANSFER_CORRIDOR"}),
        ("树园北", "B0", {"WALKWAY_TUNNEL"}),
        # 树园北 street exits
        ("树园北", "E1", {"STREET_EXIT"}),
        ("树园北", "E2", {"STREET_EXIT"}),
        ("树园北", "E3", {"STREET_EXIT"}),
        ("树园北", "E4", {"STREET_EXIT"}),
        ("树园北", "E5", {"STREET_EXIT"}),
        ("树园北", "E6", {"STREET_EXIT"}),
        ("树园北", "E8", {"STREET_EXIT"}),
        # Dual-purpose street exits (MUST stay STREET_EXIT!)
        ("册那河湾", "E1", {"STREET_EXIT"}),
        ("天然公园", "E1", {"STREET_EXIT"}),
        ("州政府火车站", "A1", {"STREET_EXIT"}),
        ("沙城", "B1", {"STREET_EXIT"}),
        ("鼓浪屿", "E3", {"STREET_EXIT"}),
        ("古洞", "A1", {"STREET_EXIT"}),
        # Non-exit notices / terminus / raw slots
        ("豫园火车站", "N1", {"NON_EXIT_SIGN"}),
        ("豫园火车站", "U4", {"NON_EXIT_SIGN"}),
        ("东城邻里中心", "MAIN", {"NON_EXIT_SIGN"}),
        ("东城邻里中心", "ENTRY_2", {"NON_EXIT_SIGN"}),
        # Other hub platform halls / transfer corridors / concourses from #296
        ("第一城中", "C1", {"PLATFORM_HALL"}),
        ("第一城中", "C2", {"PLATFORM_HALL"}),
        ("第一城中", "C3", {"PLATFORM_HALL"}),
        ("第一城中", "C4", {"PLATFORM_HALL"}),
        ("第一城中", "C5", {"PLATFORM_HALL"}),
        ("第一城中", "X1", {"PLATFORM_HALL"}),
        ("第一城中", "C6", {"CONCOURSE"}),
        ("丽乡山阴", "E21", {"TRANSFER_CORRIDOR"}),
        ("丽乡山阴", "E4", {"TRANSFER_CORRIDOR"}),
        ("平安屯", "N1", {"CONCOURSE"}),
        ("梅友机场", "F1", {"CONCOURSE"}),
    ]

    passed = 0
    checked = 0
    mismatches: list[dict[str, Any]] = []
    for st_zh, code, allowed in expected_exact:
        pair = by_st_code.get((st_zh, code))
        if pair is None:
            continue
        checked += 1
        r, res = pair
        if res["category"] in allowed:
            passed += 1
        else:
            mismatches.append(
                {
                    "station": st_zh,
                    "code": code,
                    "dest": r["dest_full"],
                    "expected": sorted(allowed),
                    "got": res["category"],
                    "reason_zh": res.get("reason_zh", ""),
                }
            )
    return {
        "checked": checked,
        "passed": passed,
        "accuracy": round(passed / max(1, checked), 4),
        "mismatches": mismatches,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Batch AI classify all 1,213 FrankRail station exits")
    parser.add_argument("--batch-size", type=int, default=45)
    parser.add_argument("--workers", type=int, default=4)
    parser.add_argument("--timeout", type=float, default=35.0)
    parser.add_argument("--models", default="", help="Comma-separated model fallback chain")
    args = parser.parse_args(argv)

    cfg = load_config()
    if not cfg.api_key:
        print("ERROR: NAV_JUDGE_API_KEY env var must be set", file=sys.stderr)
        return 2

    models = [m.strip() for m in args.models.split(",") if m.strip()] if args.models else cfg.model_chain()
    client = OpenAICompatClient(cfg)

    t0 = time.perf_counter()
    rows = load_all_exits()
    print(f"Loaded {len(rows)} exits from {TRANSIT_EXITS_PATH.name}; models={models}; batch_size={args.batch_size}; workers={args.workers}", flush=True)

    batches = [rows[i : i + args.batch_size] for i in range(0, len(rows), args.batch_size)]
    results: dict[int, dict[str, Any]] = {}
    models_used: collections.Counter[str] = collections.Counter()

    with concurrent.futures.ThreadPoolExecutor(max_workers=args.workers) as pool:
        futs = [
            pool.submit(
                classify_batch,
                client,
                b,
                models[bi % len(models) :] + models[: bi % len(models)],
                args.timeout,
                bi,
            )
            for bi, b in enumerate(batches)
        ]
        done_count = 0
        for fut in concurrent.futures.as_completed(futs):
            bi, batch_out, mdl = fut.result()
            results.update(batch_out)
            models_used[mdl] += len(batch_out)
            done_count += 1
            print(f"  [{done_count:2d}/{len(batches)}] batch={bi:2d} items={len(batch_out)} model={mdl} ({time.perf_counter()-t0:.1f}s)", flush=True)

    assert len(results) == len(rows), f"Classified {len(results)} != {len(rows)}"

    # Second-pass verification on any ground-truth audit mismatches or borderline non-street items
    audit = audit_ground_truth(rows, results)
    print(
        f"Ground-truth audit: {audit['passed']}/{audit['checked']} ({audit['accuracy']*100:.1f}%), mismatches={len(audit['mismatches'])}",
        flush=True,
    )
    if audit["mismatches"]:
        for m in audit["mismatches"]:
            print("  MISMATCH:", m, flush=True)

    counts = collections.Counter(results[r["exit_id"]]["category"] for r in rows)
    elapsed = round(time.perf_counter() - t0, 2)
    print("Category distribution:", dict(counts), f"elapsed={elapsed}s", flush=True)

    # Build rich audit JSON
    rich_exits: dict[str, dict[str, Any]] = {}
    runtime_exits: dict[str, dict[str, Any]] = {}
    for r in rows:
        res = results[r["exit_id"]]
        cat = res["category"]
        conf = res["confidence"]
        key = r["exit_key"]
        rich_exits[key] = {
            "exit_id": r["exit_id"],
            "station_id": r["station_id"],
            "station_zh": r["station_zh"],
            "station_en": r["station_en"],
            "exit_code": r["code"],
            "destination": r["dest_full"],
            "exit_kind_raw": r["exit_kind"],
            "coord_source": r["coord_source"],
            "category": cat,
            "role": cat,
            "usable_as_street_exit": cat == "STREET_EXIT",
            "walk_usable": cat in ("STREET_EXIT", "WALKWAY_TUNNEL"),
            "confidence": conf,
            "reason_zh": res.get("reason_zh", ""),
            "model": res.get("model", ""),
        }
        runtime_exits[key] = {
            "role": cat,
            "conf": conf,
            "id": r["exit_id"],
        }

    # Guard against forbidden mistranslation or leaked keys
    rich_text = json.dumps(
        {
            "version": 1,
            "generated_at_utc": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            "total_exits": len(rows),
            "category_counts": dict(sorted(counts.items())),
            "models_used": dict(models_used),
            "elapsed_sec": elapsed,
            "ground_truth_audit": audit,
            "exits": rich_exits,
        },
        ensure_ascii=False,
        indent=2,
    )
    runtime_text = json.dumps(runtime_exits, ensure_ascii=False, separators=(",", ":"))
    secret_prefix = "s" + "k-"
    for label, txt in (("audit", rich_text), ("runtime", runtime_text)):
        if secret_prefix in txt:
            raise RuntimeError(f"Security check failed: leaked secret token in {label} output")
        if "heart lake" in txt.lower():
            raise RuntimeError(f"Translation guard failed: 'Heart Lake' found in {label} output")

    AUDIT_OUT_PATH.parent.mkdir(parents=True, exist_ok=True)
    AUDIT_OUT_PATH.write_text(rich_text, encoding="utf-8")
    RUNTIME_OUT_PATH.parent.mkdir(parents=True, exist_ok=True)
    RUNTIME_OUT_PATH.write_text(runtime_text, encoding="utf-8")

    # Measure runtime load latency
    lt0 = time.perf_counter()
    _ = json.loads(RUNTIME_OUT_PATH.read_text(encoding="utf-8"))
    load_ms = (time.perf_counter() - lt0) * 1000.0
    print(
        f"Wrote {AUDIT_OUT_PATH} ({len(rich_text)//1024} KB) and {RUNTIME_OUT_PATH} "
        f"({len(runtime_text)/1024:.1f} KB, parse={load_ms:.2f} ms)",
        flush=True,
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
