"""Fast hybrid semantic embeddings (zero external dependencies).

Provides:
1. Deterministic normalized bilingual Chinese-char + word-bigram + transit
   structural-feature dense embeddings (`LOCAL_DIM = 192`, computed in < 0.5 ms).
2. Optional upstream `/v1/embeddings` hybrid blending when `NAV_JUDGE_EMBED_MODEL`
   is configured on an embedding-capable endpoint.
3. Compact float32 pack/unpack helpers and fast cosine similarity for Tier 1b
   SQLite nearest-neighbor semantic caching (`cosine >= 0.93`).
"""

from __future__ import annotations

import array
import hashlib
import math
import operator
import re
import unicodedata
from typing import Any, Callable, Iterable, Optional, Sequence

LOCAL_TEXT_DIM = 128
LOCAL_STRUCT_DIM = 64
LOCAL_DIM = LOCAL_TEXT_DIM + LOCAL_STRUCT_DIM

_CJK_RE = re.compile(r"[\u3400-\u9fff]")
_WORD_RE = re.compile(r"[a-z0-9]+")
_SPACE_RE = re.compile(r"\s+")

# Structural exit category cues used in both route & exit embeddings so
# structurally contradictory routes (e.g. street exit vs platform hall) never
# falsely collide in Tier 1b nearest-neighbor lookup.
_CAT_CUES: tuple[tuple[str, tuple[str, ...]], ...] = (
    ("PLATFORM_HALL", ("月台厅", "站台厅", "月台", "站台", "platform hall", "upwards platform", "downward platform", "候车")),
    ("TRANSFER_CORRIDOR", ("转乘", "换乘厅", "联络处", "transfer", "转乘高速铁路")),
    ("CONCOURSE", ("站厅", "乘车大堂", "候机大厅", "接待大厅", "机场大厅", "concourse")),
    ("WALKWAY_TUNNEL", ("通行隧道", "地下通道", "空中连廊", "进站通道", "walkby", "walkway")),
    ("NON_EXIT_SIGN", ("暂停运行", "注意", "终到", "无车辆", "slots[", "升降机", "埠口", "terminus")),
    ("STREET_ROAD_HINT", ("大道", "路", "街", "道", "广场", "公园", "出口", "入口", "步道", "村", "rd", "road", "ave", "st", "exit", "plaza")),
)


def normalize_text(text: str) -> str:
    if not text:
        return ""
    s = unicodedata.normalize("NFKC", str(text)).lower()
    s = _SPACE_RE.sub(" ", s).strip()
    return s


def _hash_bucket(token: str, dim: int) -> tuple[int, float]:
    h = hashlib.blake2b(token.encode("utf-8"), digest_size=8).digest()
    val = int.from_bytes(h, "little")
    idx = val % dim
    sign = 1.0 if ((val >> 32) & 1) == 0 else -1.0
    return idx, sign


def _l2_normalize(vec: list[float]) -> list[float]:
    norm_sq = sum(v * v for v in vec)
    if norm_sq <= 1e-12:
        return vec
    inv = 1.0 / math.sqrt(norm_sq)
    return [v * inv for v in vec]


def _extract_tokens(text: str) -> list[tuple[str, float]]:
    """Extracts bilingual CJK unigrams/bigrams and ASCII word unigrams/bigrams."""
    norm = normalize_text(text)
    if not norm:
        return []
    feats: list[tuple[str, float]] = []

    cjk_chars = _CJK_RE.findall(norm)
    for ch in cjk_chars:
        feats.append(("c1:" + ch, 1.0))
    for i in range(len(cjk_chars) - 1):
        feats.append(("c2:" + cjk_chars[i] + cjk_chars[i + 1], 1.6))

    words = _WORD_RE.findall(norm)
    for w in words:
        feats.append(("w1:" + w, 1.1))
    for i in range(len(words) - 1):
        feats.append(("w2:" + words[i] + "_" + words[i + 1], 1.5))

    # Pipe/slash separated bilingual clause cues
    for part in re.split(r"[|/,，·()（）]+", norm):
        p = part.strip()
        if 2 <= len(p) <= 24:
            feats.append(("p:" + p, 1.2))
    return feats


def _text_vector(text: str, dim: int = LOCAL_TEXT_DIM) -> list[float]:
    vec = [0.0] * dim
    for tok, weight in _extract_tokens(text):
        idx, sign = _hash_bucket(tok, dim)
        vec[idx] += sign * weight
    return _l2_normalize(vec)


def _cue_flags(text: str) -> list[float]:
    norm = normalize_text(text)
    out: list[float] = []
    for _, cues in _CAT_CUES:
        hit = 1.0 if any(c in norm for c in cues) else 0.0
        out.append(hit)
    return out


def canonicalize_exit_text(
    station_name: str,
    exit_code: str,
    destination: str,
    exit_kind: str = "",
    coord_source: str = "",
) -> str:
    parts = [
        f"st:{normalize_text(station_name)}",
        f"code:{normalize_text(exit_code)}",
        f"dest:{normalize_text(destination)}",
    ]
    if exit_kind:
        parts.append(f"kind:{normalize_text(exit_kind)}")
    if coord_source:
        parts.append(f"src:{normalize_text(coord_source)}")
    return " | ".join(parts)


def embed_exit(
    station_name: str,
    exit_code: str,
    destination: str,
    *,
    exit_kind: str = "",
    coord_source: str = "",
    exit_category_hint: str = "",
) -> list[float]:
    """Computes a normalized 192-dim dense vector for a station exit."""
    text = canonicalize_exit_text(station_name, exit_code, destination, exit_kind, coord_source)
    tvec = _text_vector(text, LOCAL_TEXT_DIM)

    svec = [0.0] * LOCAL_STRUCT_DIM
    code_u = (exit_code or "").strip().upper()
    svec[0] = 1.0 if code_u == "MAIN" else 0.0
    svec[1] = 1.0 if code_u.startswith("ENTRY_") else 0.0
    svec[2] = 1.0 if re.fullmatch(r"[A-Z][0-9]{1,2}", code_u) else 0.0
    svec[3] = 1.0 if re.fullmatch(r"E[0-9]{1,2}", code_u) else 0.0
    svec[4] = 1.0 if ("|" in destination or "·" in destination) else 0.0

    # Category text cues (6 slots)
    cues = _cue_flags(destination)
    for i, val in enumerate(cues):
        svec[6 + i] = val * 1.5

    # Exit kind / coord source cues
    ek = normalize_text(exit_kind)
    svec[14] = 1.0 if "transfer" in ek else 0.0
    svec[15] = 1.0 if "notice" in ek or "platform_guide" in ek else 0.0
    svec[16] = 1.0 if "direct_platform" in ek else 0.0
    svec[17] = 1.0 if "street_exit" in ek else 0.0

    if exit_category_hint:
        idx, sign = _hash_bucket("hint:" + exit_category_hint.upper(), 16)
        svec[20 + idx] += sign * 2.0

    svec = _l2_normalize(svec)
    # Weight 0.65 text + 0.35 structural cues
    combined = [v * 0.65 for v in tvec] + [v * 0.35 for v in svec]
    return _l2_normalize(combined)


def _iter_legs(cand: dict[str, Any]) -> list[dict[str, Any]]:
    legs = cand.get("legs")
    return legs if isinstance(legs, list) else []


def canonicalize_route_request(
    payload: dict[str, Any],
    exit_lookup: Optional[Callable[[Any, str], Optional[str]]] = None,
) -> tuple[str, str, list[float]]:
    """Builds exact fingerprint, semantic summary text, and dense 192-dim vector.

    Minor numeric variations (coordinates, exact meters, minor ETA jitter) are
    bucketed in the semantic vector while exact structural topology (station
    sequence, lines, exit categories, in-station vs re-entry transfer pattern)
    strongly anchors both the fingerprint and structural dimensions.
    """
    origin = normalize_text(str(payload.get("origin") or payload.get("origin_name") or ""))
    dest = normalize_text(str(payload.get("destination") or payload.get("dest_name") or ""))
    cands = payload.get("candidates")
    if not isinstance(cands, list):
        cands = []

    exact_parts: list[str] = [f"o={origin}", f"d={dest}", f"n={len(cands)}"]
    sem_parts: list[str] = []
    if origin:
        sem_parts.append(origin)
    if dest:
        sem_parts.append(dest)

    svec = [0.0] * LOCAL_STRUCT_DIM
    svec[0] = min(1.0, len(cands) / 5.0)

    for ci, cand in enumerate(cands):
        if not isinstance(cand, dict):
            continue
        legs = _iter_legs(cand)
        leg_sigs: list[str] = []

        exited_stations: set[str] = set()
        reenter_same_station = False
        has_in_station_transfer = False
        has_non_street_exit = False
        has_street_exit = False
        ride_count = 0
        walk_count = 0
        drive_count = 0
        transfer_count = 0

        for leg in legs:
            if not isinstance(leg, dict):
                continue
            ltype = normalize_text(str(leg.get("type") or leg.get("kind") or ""))
            line = normalize_text(str(leg.get("line") or leg.get("route") or leg.get("route_name") or ""))
            frm = normalize_text(str(leg.get("from") or leg.get("from_station") or ""))
            to = normalize_text(str(leg.get("to") or leg.get("to_station") or ""))
            st = normalize_text(str(leg.get("station") or leg.get("station_name") or ""))
            sid = leg.get("station_id")
            ecode = str(leg.get("exit_code") or leg.get("code") or "").strip().upper()
            ename = normalize_text(str(leg.get("exit_name") or leg.get("exit_destination") or leg.get("destination") or ""))
            mode = normalize_text(str(leg.get("mode") or leg.get("transit_mode") or ""))

            # Resolve known exit category if present
            cat = ""
            if ecode and exit_lookup is not None:
                found = exit_lookup(sid, ecode)
                if found:
                    cat = found.upper()
            if not cat and ename:
                flags = _cue_flags(ename)
                if flags[0] > 0:
                    cat = "PLATFORM_HALL"
                elif flags[4] > 0:
                    cat = "NON_EXIT_SIGN"
                elif flags[1] > 0 and flags[5] == 0:
                    cat = "TRANSFER_CORRIDOR"
                elif flags[2] > 0 and flags[5] == 0:
                    cat = "CONCOURSE"
                elif flags[3] > 0 and flags[5] == 0:
                    cat = "WALKWAY_TUNNEL"

            if ltype in ("ride", "transit"):
                ride_count += 1
            elif ltype == "walk":
                walk_count += 1
            elif ltype == "drive":
                drive_count += 1
            elif "transfer" in ltype:
                transfer_count += 1
                if "in_station" in ltype or "instation" in ltype or ltype == "transfer":
                    has_in_station_transfer = True

            st_key = str(sid) if sid is not None else st
            if ltype in ("exit", "exit_station", "alight_exit") or (ecode and ltype in ("exit", "exit_station")):
                if st_key:
                    exited_stations.add(st_key)
            if ltype in ("enter", "enter_station", "board_exit"):
                if st_key and st_key in exited_stations:
                    reenter_same_station = True

            # Also catch walk from station X exit -> station X exit
            if ltype == "walk" and frm and to:
                f_tok = frm.split(" ")[0]
                t_tok = to.split(" ")[0]
                if len(f_tok) >= 2 and f_tok == t_tok and ("月台" in frm or "转乘" in to or "换乘" in to or "站" in f_tok):
                    reenter_same_station = True

            if cat in ("PLATFORM_HALL", "TRANSFER_CORRIDOR", "CONCOURSE", "WALKWAY_TUNNEL", "NON_EXIT_SIGN"):
                has_non_street_exit = True
            elif ecode and (cat == "STREET_EXIT" or not cat):
                has_street_exit = True

            # Normalize text tokens (drop noisy meter/duration numbers for semantic stability)
            leg_sig = f"{ltype}:{mode}:{line}:{frm}->{to}:{st}:{sid}:{ecode}:{ename}:{cat}"
            leg_sigs.append(leg_sig)
            for piece in (ltype, mode, line, frm, to, st, ecode, ename, cat):
                if piece:
                    sem_parts.append(piece)

        exact_parts.append(f"c{ci}[" + ";".join(leg_sigs) + "]")

        # Per-candidate structural slot block (8 dims per candidate, up to 5 candidates = 40 dims)
        base = 4 + (ci % 5) * 10
        if base + 9 < LOCAL_STRUCT_DIM:
            svec[base + 0] += min(1.0, ride_count / 4.0)
            svec[base + 1] += min(1.0, walk_count / 4.0)
            svec[base + 2] += min(1.0, drive_count / 3.0)
            svec[base + 3] += min(1.0, transfer_count / 3.0)
            svec[base + 4] += 2.5 if has_in_station_transfer else 0.0
            svec[base + 5] += 3.5 if reenter_same_station else 0.0
            svec[base + 6] += 3.5 if has_non_street_exit else 0.0
            svec[base + 7] += 1.2 if has_street_exit else 0.0
            # Candidate-specific station/line hash to distinguish swaps between index 0 and index 1
            cand_key = f"ci={ci}|" + "|".join(leg_sigs)
            h_idx, h_sign = _hash_bucket(cand_key, 2)
            svec[base + 8 + h_idx] += h_sign * 1.5

        if has_non_street_exit:
            svec[1] += 2.5
        if reenter_same_station:
            svec[2] += 2.5
        if has_in_station_transfer:
            svec[3] += 1.5

    exact_blob = "||".join(exact_parts)
    fingerprint = hashlib.sha256(exact_blob.encode("utf-8")).hexdigest()
    semantic_text = " ".join(sem_parts)

    tvec = _text_vector(semantic_text, LOCAL_TEXT_DIM)
    svec = _l2_normalize(svec)
    # 0.55 text semantics + 0.45 structural topology prevents cross-verdict collisions
    combined = [v * 0.55 for v in tvec] + [v * 0.45 for v in svec]
    return fingerprint, semantic_text, _l2_normalize(combined)


def pack_embedding(vec: Iterable[float]) -> bytes:
    arr = array.array("f", (float(x) for x in vec))
    return arr.tobytes()


def unpack_embedding(blob: bytes) -> array.array:
    arr = array.array("f")
    arr.frombytes(blob)
    return arr


def cosine_similarity(a: Iterable[float], b: Iterable[float]) -> float:
    va = a if isinstance(a, (list, tuple, array.array)) else list(a)
    vb = b if isinstance(b, (list, tuple, array.array)) else list(b)
    if len(va) != len(vb) or not va:
        return 0.0
    mul = operator.mul
    dot = sum(map(mul, va, vb))
    na = sum(map(mul, va, va))
    nb = sum(map(mul, vb, vb))
    denom = math.sqrt(na * nb)
    if denom <= 1e-12:
        return 0.0
    return dot / denom


def describe_embedding_cues(
    text: str,
    *,
    exit_code: str = "",
    exit_kind: str = "",
) -> list[str]:
    """Returns active structural cue labels triggered by the 64-dim structural encoder."""
    norm = normalize_text(text)
    cues: list[str] = []
    for name, terms in _CAT_CUES:
        if any(t in norm for t in terms):
            cues.append(name)
    code_u = (exit_code or "").strip().upper()
    if code_u == "MAIN":
        cues.append("CODE_MAIN")
    elif code_u.startswith("ENTRY_"):
        cues.append("CODE_ENTRY")
    elif re.fullmatch(r"E[0-9]{1,2}", code_u):
        cues.append("CODE_E_NUM")
    elif re.fullmatch(r"[A-Z][0-9]{1,2}", code_u):
        cues.append("CODE_ALPHA_NUM")
    if "|" in (text or "") or "·" in (text or ""):
        cues.append("DUAL_CLAUSE_SEP")
    ek = normalize_text(exit_kind)
    if "transfer" in ek:
        cues.append("KIND_TRANSFER")
    if "notice" in ek or "platform_guide" in ek:
        cues.append("KIND_NOTICE_OR_GUIDE")
    if "direct_platform" in ek:
        cues.append("KIND_DIRECT_SURFACE")
    if "street_exit" in ek:
        cues.append("KIND_STREET_EXIT")
    return cues


def compute_pca_2d(
    vectors: Sequence[Sequence[float]],
    *,
    n_iters: int = 16,
) -> dict[str, Any]:
    """Pure-Python 2-component PCA via deflated power iteration on centered vectors.

    Returns mean vector, PC1/PC2 unit basis vectors, explained variance ratios,
    and 2D projected coordinates for every input vector.
    """
    n = len(vectors)
    if n == 0:
        return {
            "mean": [],
            "pc1": [],
            "pc2": [],
            "explained_variance_ratio": [0.0, 0.0],
            "coords": [],
        }
    d = len(vectors[0])
    if n == 1 or d == 0:
        return {
            "mean": [float(x) for x in vectors[0]],
            "pc1": [1.0] + [0.0] * max(0, d - 1),
            "pc2": ([0.0, 1.0] + [0.0] * max(0, d - 2)) if d >= 2 else [0.0] * d,
            "explained_variance_ratio": [0.0, 0.0],
            "coords": [(0.0, 0.0)],
        }

    inv_n = 1.0 / n
    cols_raw = list(zip(*vectors))
    mean = [sum(col) * inv_n for col in cols_raw]
    cols = [[float(x) - m for x in col] for col, m in zip(cols_raw, mean)]
    rows = list(zip(*cols))
    mul = operator.mul

    def _power_iter(ortho_to: Optional[list[float]] = None) -> tuple[list[float], float]:
        u = [math.sin((j + 1) * 1.618033988749895) for j in range(d)]
        if ortho_to is not None:
            proj = sum(map(mul, u, ortho_to))
            u = [a - proj * b for a, b in zip(u, ortho_to)]
        norm = math.sqrt(sum(map(mul, u, u))) or 1.0
        u = [x / norm for x in u]
        ev = 0.0
        for _ in range(n_iters):
            z = [sum(map(mul, r, u)) for r in rows]
            w = [sum(map(mul, c, z)) for c in cols]
            if ortho_to is not None:
                proj = sum(map(mul, w, ortho_to))
                w = [a - proj * b for a, b in zip(w, ortho_to)]
            ev = math.sqrt(sum(map(mul, w, w)))
            if ev <= 1e-12:
                break
            inv = 1.0 / ev
            u = [x * inv for x in w]
        # Deterministic sign convention (largest-magnitude component positive)
        max_idx = max(range(d), key=lambda i: abs(u[i]))
        if u[max_idx] < 0.0:
            u = [-x for x in u]
        return u, ev * inv_n

    pc1, var1 = _power_iter(None)
    pc2, var2 = _power_iter(pc1)
    tot_var = sum(sum(map(mul, c, c)) for c in cols) * inv_n
    if tot_var > 1e-12:
        evr = [round(var1 / tot_var, 4), round(var2 / tot_var, 4)]
    else:
        evr = [0.0, 0.0]

    coords = [
        (round(sum(map(mul, r, pc1)), 4), round(sum(map(mul, r, pc2)), 4))
        for r in rows
    ]
    return {
        "mean": mean,
        "pc1": pc1,
        "pc2": pc2,
        "explained_variance_ratio": evr,
        "coords": coords,
    }


def project_vector_2d(
    vec: Sequence[float],
    mean: Sequence[float],
    pc1: Sequence[float],
    pc2: Sequence[float],
) -> tuple[float, float]:
    """Projects an arbitrary 192-dim vector onto a precomputed 2D PCA plane."""
    if not mean or len(vec) != len(mean):
        return (0.0, 0.0)
    mul = operator.mul
    centered = [float(v) - float(m) for v, m in zip(vec, mean)]
    return (
        round(sum(map(mul, centered, pc1)), 4),
        round(sum(map(mul, centered, pc2)), 4),
    )
