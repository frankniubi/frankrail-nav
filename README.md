# FrankRail Navigation (`frankrail-nav`)

Minecraft `1.20.1` Fabric dual-environment navigation mod (Server + Optional Client Companion) for FrankRail (`world2`).

## Architecture Overview

- **`ai.frankrail.nav.core`** (`core/src/main/java`): Pure JDK 17 3D multi-modal navigation engine (`NavGraph`, `NavGraphCodec`, `NavRouter`, `NavSearch`, `RoadCurve`, `NavSession`). Zero `net.minecraft.*` dependencies.
- **`ai.frankrail.nav.net`** (`src/main/java`): Shared Fabric networking channels (`frankrail_nav:c2s_cmd`, `s2c_state`, `s2c_sync_hello`, `s2c_blob_chunk`, `s2c_nav_delta`), GZIP state codec (`NavStateCodec`), and per-player rate-limited chunk streamer (`BlobStreamQueue`, `<= 24 KiB/tick/player`).
- **`ai.frankrail.nav.sign`** (`src/main/java`): Live 9-family sign & display reader (`minecraft:sign`, `minecraft:hanging_sign`, `clicksigns:road_sign`, `mtrsignage:exit_board`, `mtr:railway_sign_*`, `mtr:route_sign_*`, `mtr:destination_station_sign`, `mtr:station_name_*`, `jsblock:*`) triggered cleanly via `Shift + Right-Click` (`ActionResult.PASS` when not sneaking or on non-sign blocks).
- **`ai.frankrail.nav.server`** (`src/main/java`):
  - `FrankRailNavMod`: Fabric `ModInitializer` registering commands, networking, sign interaction, Adventure-safe `出行导航仪` compass item, tick loops, and join/disconnect lifecycle.
  - `PlayerNavManager`: Loads `config/frankrail_nav/nav_graph.bin.gz` (or bundled classpath default), merges live MTR 4.0.5 routes, runs off-thread async A* routing on a daemon worker pool, and updates navigating players at 4 Hz (every 5 ticks).
  - `LiveMtrBridge`: Reflection-guarded MTR 4.0.5 `Simulator` bridge for live riding-vehicle detection, next-platform ETA, station lookup, and FrankRail `yutong_zk6108` depot bus classification.
  - `Packet3dGuideSender`: Strictly per-player isolated 3D `TEXT_DISPLAY` chevrons, junction turn floaters, and station portal beacons sent via negative virtual entity IDs exclusively to `player.networkHandler.sendPacket(...)` (zero server world entities).
  - `FallbackServerUi`: Pure server-side Top `ServerBossBar`, ActionBar turn hints, clickable chat control pills, and read-only 6x9 Chest Navigation Menu for players without the client companion (BossBar automatically suppressed when client reports `client_hud=true`).
  - `UnifiedSyncServer`: Serves `nav_graph.bin.gz`, `region_manifest.json`, `lod/L2..L4/*.png`, and `regions/X,Z.zip` via zero-config rate-limited `S2C_BLOB_CHUNK` streaming plus an optional embedded async JDK `HttpServer` authenticated by 15-minute stateless HMAC-SHA256 Bearer tokens.
- **`ai.frankrail.nav.client`** (`src/client/java`): Optional Fabric client companion (`NavMainScreen`, `NavHudOverlay`, `NavKeybinds`, `ClientUnifiedSyncManager`, and VoxelMap `ObjectShare` integration).

## Commands

- `/nav` — Open navigation menu (client GUI when installed, server Chest Menu otherwise)
- `/nav <目的地>` — Search station, exit, or road (Chinese / English / Pinyin) and start navigation
- `/nav <x> <z>` / `/nav <x> <y> <z>` — Navigate to world coordinates
- `/nav pause` / `/nav resume` / `/nav switch [1|2|3]` / `/nav stop`
- `/nav item` — Receive Adventure-safe 「出行导航仪」 compass item
- `/nav avoid <hsr|air|metro|tram|bus|boat|cable_car|transfers>` — Toggle route avoidance preference
- `/nav mode <drive|walk|transit>` — Switch travel profile
- `/nav style <standard|minimal|full>` — Switch HUD & 3D guide density
- `/nav reload` *(OP level 2)* — Hot-reload `config/frankrail_nav/nav_graph.bin.gz`, sync manifest, and live MTR routes

## Configuration (`config/frankrail_nav/server.json`)

```json
{
  "httpEnabled": false,
  "httpBindHost": "127.0.0.1",
  "httpPort": 25580,
  "httpPublicBaseUrl": "",
  "worldFolder": "world2",
  "enableChunkFallback": true
}
```

- By default (`httpEnabled: false`), all graph and tile sync streams seamlessly over Minecraft `S2C_BLOB_CHUNK` (`<= 24 KiB/tick/player`) with zero additional firewall ports.
- Optional override graph: place an updated `nav_graph.bin.gz` at `config/frankrail_nav/nav_graph.bin.gz` and run `/nav reload`.
- Pre-baked VoxelMap surface tiles: place output from `tools/bake_voxelmap_tiles.py` into `config/frankrail_nav/sync/` (`region_manifest.json`, `lod/L2..L4/*.png`, `regions/X,Z.zip`).

## Tools

### Read-Only VoxelMap v4 Surface Tile & LOD Baker

```bash
# Run built-in format + Rule R3 anti-X-ray self-test
python tools/bake_voxelmap_tiles.py --self-test

# Bake Overworld surface tiles & L2..L4 overview LODs from Anvil .mca files (strictly read-only)
python tools/bake_voxelmap_tiles.py --region-dir /path/to/world2/region --out-dir config/frankrail_nav/sync --world-name world2
```

## Build & Test

```powershell
.\gradlew.bat test build --no-daemon
```

Output JAR: `build/libs/frankrail-nav-0.1.0.jar` (staged to `../dist/frankrail-nav-0.1.0.jar`).
