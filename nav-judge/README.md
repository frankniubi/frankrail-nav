# FrankRail Navigation AI Judge & Silent ML Road Optimizer (`nav-judge`)

Pure Python 3 stdlib HTTP sidecar (`ThreadingHTTPServer` + `sqlite3` + `urllib.request`, zero pip dependencies, `< 1s` startup on `127.0.0.1:18421`, reverse-proxy ready under `https://mtrmap.mcbar.cc/nav-judge/`).

## Architecture

1. **2-Tier Semantic Cache + Small AI Route Judge (`judge_engine.py`, `embeddings.py`, `llm_client.py`)**
   - **Tier 1a**: Exact structural fingerprint lookup in SQLite (`< 1 ms`).
   - **Tier 1b**: Normalized 192-dim bilingual CJK char/bigram + word-bigram + transit structural-feature dense embedding nearest-neighbor lookup (`cosine >= 0.93`, `< 3 ms`) with structural safety-invariant matching (plus optional `/v1/embeddings` hybrid blending when `NAV_JUDGE_EMBED_MODEL` is configured).
   - **Tier 2**: Live OpenAI-compatible fast AI judge with automatic model fallback (`claude-haiku-4-5` -> `gpt-6.3-astra` -> `claude-haiku-5-5` -> `gemini-4-neon-low` -> `deepseek-flash`), bounded concurrency, strict JSON extraction, and safe HTTP 200 fail-open degradation when upstream is offline or times out.
   - Persists every verified verdict & embedding into SQLite (`judged_routes`, `learned_exits`) and feeds flagged non-exits straight into Layer 3 `exit_posteriors`.

2. **Silent Continuous ML Road-Network Optimizer (`ml_road_optimizer.py`)**
   - SQLite tables: `telemetry_events`, `edge_posteriors` (`Beta(alpha, beta)` + EWMA speed), `exit_posteriors` (seeded from `exit_semantics.json` + live usage/judge updates), `transfer_posteriors` (EWMA transfer duration), `trajectory_gap_clusters` (safety-gated verified `learned_bridges`), and online L2-regularized SGD logistic edge-passability classifier (`ml_model_state`).
   - Periodic background silent consolidation writes atomic `ml_learned_weights.json` snapshots without server restarts.

## HTTP API Contract

All endpoints accept both `/api/...` and `/nav-judge/api/...`:

| Method & Path | Purpose |
|---|---|
| `GET /` (`GET /index.html`) | Self-contained real-time Embedding + AI Route Judge + ML Road Optimizer observability dashboard (`static/dashboard.html`). |
| `GET /api/dashboard` | Read-only live snapshot (embedding profile, per-tier latencies, 2D PCA coordinates for all 1,213 exits + cached routes, recent judged routes, ML weights/edges/bridges/transfers; never exposes secrets). |
| `GET /api/dashboard/exits` | Searchable/filterable table of all 1,213 exits (`category`, `q`, `limit`, `offset`) with live ML posterior scores. |
| `POST /api/dashboard/similarity` | Interactive 192-dim cosine similarity lab (`text_a`/`text_b`/`query`) returning exact cosine, active structural cues, and Top-8 nearest-neighbor exits + cached routes (`< 5 ms`). |
| `GET /api/health` | Status, cache size, hit rate, `enabled` bool, model info, ML stats (never exposes API keys). |
| `POST /api/judge` | Evaluates Top-K candidate itineraries; returns `approved_indices`, `rejected`, `flagged_non_exits`, `cached`, `cache_tier`, `model`, `latency_ms`. |
| `POST /api/classify-exit` | On-the-fly semantic classification + cache of newly built station exits. |
| `POST /api/telemetry` | Ingests anonymized navigation telemetry batches (`edge_traversal`, `stuck_or_backtrack`, `route_selected_vs_abandoned`, `offroad_gap_crossed`, `station_exit_used`, `transfer_duration`) in `< 5 ms`. |
| `GET /api/ml-weights` | Versioned compact ML weight delta (`edge_penalties`, `quarantined_edges`, `exit_scores`, `transfer_sec`, `learned_bridges`, `model_stats`) with `ETag` (`304 Not Modified`) & gzip. |

## Server-Only Configuration (`/etc/frankrail-nav-judge.env`, `chmod 600`)

Never place API keys in git, mod JARs, JSON assets, or source files. Configure strictly via server environment variables:

```bash
NAV_JUDGE_HOST=127.0.0.1
NAV_JUDGE_PORT=18421
NAV_JUDGE_BASE_URL=https://api4.baobaodns.com
NAV_JUDGE_API_KEY=<SET_ON_SERVER_ONLY>
NAV_JUDGE_CHAT_MODEL=claude-haiku-4-5
NAV_JUDGE_FALLBACK_MODELS=gpt-6.3-astra,claude-haiku-5-5,gemini-4-neon-low,deepseek-flash
NAV_JUDGE_EMBED_MODEL=
NAV_JUDGE_DB_PATH=/var/lib/frankrail-nav-judge/nav_judge.db
NAV_JUDGE_ML_SNAPSHOT_PATH=/var/lib/frankrail-nav-judge/ml_learned_weights.json
NAV_JUDGE_TIMEOUT_SEC=4.5
```

### Nginx Reverse Proxy Snippet (`https://mtrmap.mcbar.cc/nav-judge/`)

```nginx
location /nav-judge/ {
    proxy_pass http://127.0.0.1:18421/;
    proxy_set_header Host $host;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    proxy_read_timeout 10s;
}
```

## Running Locally & Tests

```bash
python frankrail-nav/nav-judge/server.py
python frankrail-nav/nav-judge/test_judge.py
```
