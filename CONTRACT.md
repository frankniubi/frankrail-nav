# FrankRail Navigation (`frankrail-nav`) & `voxelmap-1.20.1` Build Contract

All Phase 2 builders MUST adhere strictly to these package boundaries, exact types, network channel IDs, and `FabricLoader.getInstance().getObjectShare()` keys so parallel work links and compiles cleanly with zero collisions.

---

## 1. Directory & File Ownership (STRICT — ZERO OVERLAP)

1. **`nav-engine`** owns:
   - `frankrail-nav/core/src/main/java/ai/frankrail/nav/core/**`
   - `frankrail-nav/core/src/test/java/ai/frankrail/nav/core/**`
   - `frankrail-nav/tools/compile_nav_graph.py`
   - `frankrail-nav/src/main/resources/assets/frankrail_nav/data/nav_graph.bin.gz`
2. **`nav-server`** owns:
   - `frankrail-nav/build.gradle`, `frankrail-nav/settings.gradle`, `frankrail-nav/gradle.properties`, `frankrail-nav/gradlew*`, `frankrail-nav/gradle/**` (copy wrapper & Loom `1.10-SNAPSHOT` + `yarn:1.20.1+build.10:v2` setup from `../mtrsignage/`)
   - `frankrail-nav/src/main/resources/fabric.mod.json` (mod id: `frankrail_nav`, main entrypoint `ai.frankrail.nav.server.FrankRailNavMod`, client entrypoint `ai.frankrail.nav.client.FrankRailNavClientMod`)
   - `frankrail-nav/src/main/java/ai/frankrail/nav/net/**`
   - `frankrail-nav/src/main/java/ai/frankrail/nav/sign/**`
   - `frankrail-nav/src/main/java/ai/frankrail/nav/server/**`
   - `frankrail-nav/src/test/java/ai/frankrail/nav/server/**`
   - `frankrail-nav/tools/bake_voxelmap_tiles.py`
   *(Note: `build.gradle` MUST include `frankrail-nav/core/src/main/java` in `sourceSets.main.java.srcDirs` and `frankrail-nav/core/src/test/java` in `sourceSets.test.java.srcDirs`, plus `loom { splitEnvironmentSourceSets() }` so `src/client/java` compiles cleanly against client MC classes while `src/main/java` runs on dedicated servers!)*
3. **`nav-client`** owns:
   - `frankrail-nav/src/client/java/ai/frankrail/nav/client/**`
   - `frankrail-nav/src/main/resources/assets/frankrail_nav/lang/zh_cn.json`
   - `frankrail-nav/src/main/resources/assets/frankrail_nav/lang/en_us.json`
4. **`voxel-builder`** owns:
   - `voxelmap-1.20.1/**` -> builds `dist/voxelmap-fabric-1.20.1-1.17.1-frankrail.jar`

---

## 2. Exact `ai.frankrail.nav.core` Public API (`nav-engine`)

Pure JDK 17 (`java.*` and optional `com.ibm.icu.text.Transliterator` via reflection fallback so headless tests need zero extra jars; NO `net.minecraft.*` imports in `ai.frankrail.nav.core`!).

```java
package ai.frankrail.nav.core;

public enum Passability { DRIVABLE_STANDARD, DRIVABLE_OFFROAD, PEDESTRIAN, WATER }
public enum LayerKind { TUNNEL, SURFACE, ELEVATED }
public enum TransitMode { METRO, LIGHT_RAIL, BUS, HSR, AIRPLANE, BOAT, CABLE_CAR }
public enum FareControl { GATED, VALIDATOR_ONLY, GATELESS }
public enum TravelProfile { DRIVE_ONLY, WALK_ONLY, DRIVE_PLUS_TRANSIT }
public enum HudStyle { STANDARD, MINIMAL, FULL }
public enum NavStage { DRIVING_DIRECT, WALKING_DIRECT, DRIVING_TO_EXIT, ENTERING_STATION, WAITING_PLATFORM, ON_BOARD, WALKING_FROM_EXIT, ARRIVED }
public enum TurnAction { STRAIGHT, SLIGHT_LEFT, LEFT, SHARP_LEFT, SLIGHT_RIGHT, RIGHT, SHARP_RIGHT, U_TURN, RAMP_UP, TUNNEL_DOWN, ENTER_STATION, BOARD_TRANSIT, TRANSFER_TRANSIT, EXIT_STATION, ARRIVE }
```

Core model & service classes in `ai.frankrail.nav.core`:
- `NavNode(int id, double x, double y, double z, LayerKind layer)`
- `RoadEdge(int id, int fromNode, int toNode, float[] xyz, float lengthM, float widthM, Passability passability, LayerKind layer, String archetype, String nameZh, String nameEn, boolean proposed)` (`xyz` is packed `[x0,y0,z0, x1,y1,z1, ...]`)
- `StationExit(int id, long stationId, String stationNameZh, String stationNameEn, String exitCode, double x, double y, double z, int snappedNodeId, float snapDistM, FareControl fareControl, String roadHint)`
- `TransitStop(long platformId, String platformName, long stationId, String stationNameZh, double x, double y, double z, float dwellSec)`
- `TransitRoute(long routeId, String routeNameZh, String routeNameEn, TransitMode mode, int colorRgb, float cruiseSpeedMps, float headwaySec, List<TransitStop> stops)`
- `NavGraph`:
  - `List<NavNode> nodes()`, `List<RoadEdge> edges()`, `List<StationExit> exits()`, `List<TransitRoute> transitRoutes()`, `String versionHash()`
  - `NearestEdgeHit findNearestEdge(double x, double y, double z, TravelProfile profile, double maxRadius)` (uses 3D spatial grid with `|dy| <= 4.5` priority!)
  - `List<StationExit> findExitsNear(double x, double y, double z, double radius)`
  - `NavGraph withDynamicRoadName(double x, double y, double z, String roadName)` / `withLiveTransitRoutes(List<TransitRoute> liveRoutes)`
- `NavGraphCodec`:
  - `static NavGraph loadFromGzip(InputStream in) throws IOException`
  - `static NavGraph loadBundledDefault() throws IOException` (loads `/assets/frankrail_nav/data/nav_graph.bin.gz` from classpath)
  - `static void writeToGzip(NavGraph graph, OutputStream out) throws IOException`
- `NavPreferences`:
  - Fields/accessors: `TravelProfile profile`, `boolean avoidHsr`, `boolean avoidAirplane`, `boolean avoidMetro`, `boolean avoidLightRail`, `boolean avoidBus`, `boolean avoidBoat`, `boolean avoidCableCar`, `boolean fewerTransfers`, `boolean allowOffroadWheels`
  - `boolean allowsMode(TransitMode mode)`
- `NavLeg`:
  - `enum LegKind { DRIVE, WALK, TRANSIT }`
  - `LegKind kind()`, `TransitMode transitMode()`, `long routeId()`, `long boardPlatformId()`, `long alightPlatformId()`, `String titleZh()`, `String detailZh()`, `int colorRgb()`, `double distanceM()`, `double durationSec()`, `int stopCount()`, `StationExit entryExit()`, `StationExit alightExit()`, `List<String> intermediateStops()`, `List<double[]> polylineXyz()`, `List<TurnInstruction> instructions()`
- `TurnInstruction(int pointIndex, double x, double y, double z, TurnAction action, String roadOrTargetZh, String subHintZh, double distFromLegStartM, float headingDeg)`
- `NavRoute(String labelZh, String summaryZh, double totalDistanceM, double totalDurationSec, int transferCount, List<NavLeg> legs, List<double[]> smoothedMapPoints)` (`smoothedMapPoints` entries: `{x, y, z, modeOrd, colorRgb}`)
- `NavPlanResult(boolean ok, String failureReasonZh, List<NavRoute> routes)`
- `NavRouter`:
  - `static NavPlanResult plan(NavGraph graph, double sx, double sy, double sz, double gx, double gy, double gz, String destLabelZh, NavPreferences prefs)` (returns up to Top-3 distinct `NavRoute`s: Fastest, Alternative/Fewer-Transfers, Pure-Surface-Drive reference; includes Arm-state A* turn cost & U-turn prevention + 12-point corridor dedup)
- `SearchCandidate(String id, Category category, String titleZh, String subtitleZh, double x, double y, double z, long stationId, String exitCode)` (`enum Category { STATION_EXIT, ROAD, LANDMARK, COORDINATE }`)
- `NavSearch`:
  - `static List<SearchCandidate> search(NavGraph graph, String query, double playerX, double playerZ, int limit)` (supports Chinese, English, full Pinyin & initials, `"X Z"` / `"X Y Z"` coordinates)
- `RoadCurve`:
  - `static List<double[]> smooth3d(List<double[]> rawXyz, double dpEpsilon, double cornerRadius, int arcSteps)`
- `NavGuidanceSnapshot`:
  - `boolean active()`, `boolean paused()`, `NavStage stage()`, `TurnAction action()`, `String primaryTextZh()`, `String secondaryTextZh()`, `double distToNextTurnM()`, `double remainingDistanceM()`, `double remainingSec()`, `int activeRouteIndex()`, `int totalCandidates()`, `int lineColorRgb()`, `String destNameZh()`, `boolean shouldReroute()`, `boolean playTurnCue()`, `boolean arrivedNow()`, `int passedPointIndex()`, `List<double[]> upcomingWorldChevrons()` (`{x, y, z, yawDeg, isTurnHighlight, colorRgb}`), `double[] portalBeaconXyz()` (`{x, y, z}` or `null`), `String portalBeaconLabelZh()`
- `NavSession`:
  - Holds `List<NavRoute> candidates`, `int activeIndex`, `NavPreferences prefs`, `boolean paused`, `HudStyle hudStyle`, `TurnCursor` state.
  - `NavGuidanceSnapshot update(double px, double py, double pz, float playerYawDeg, double speedMps, boolean inVehicle, Long ridingMtrRouteId, Long nextMtrPlatformId, Integer nextDepartureSec, long nowMillis)`
  - `void togglePause()`, `void setPaused(boolean p)`, `int cycleRoute()`, `void selectRoute(int idx)`, `void replaceRoutes(List<NavRoute> newRoutes)`

---

## 3. Exact Network Channel IDs (`ai.frankrail.nav.net.NavNetworking`)

All `Identifier`s under namespace `"frankrail_nav"`:
1. `C2S_NAV_COMMAND` (`frankrail_nav:c2s_cmd`): UTF-8 JSON command from client GUI/hotkeys/VoxelMap popup (`op`: `"start"`, `"pause"`, `"resume"`, `"toggle_pause"`, `"switch_route"`, `"stop"`, `"update_prefs"`, `"request_sync"`, `"request_tile"`).
2. `S2C_NAV_STATE` (`frankrail_nav:s2c_state`): Compressed UTF-8 JSON / binary payload pushing active `NavSession` routes (`Top-3` routes + active index + paused + live stage/HUD fields + server capabilities) to client HUD & VoxelMap overlay!
3. `S2C_SYNC_HELLO` (`frankrail_nav:s2c_sync_hello`): `{ String graphVersionHash, int graphByteLen, String httpBaseUrl, String bearerToken, String worldFolder, String manifestHash }` (empty `httpBaseUrl` means use built-in rate-limited `S2C_BLOB_CHUNK` packet stream).
4. `S2C_BLOB_CHUNK` (`frankrail_nav:s2c_blob_chunk`): `{ String blobKey, int totalBytes, int offset, byte[] data, String sha256 }` (rate-limited `<= 24 KB/tick` server->client chunked transfer for `nav_graph.bin.gz`, `region_manifest.json`, `lod/*.png`, and `region/X,Z.zip` when HTTP sidecar URL is not externally reachable).
5. `S2C_NAV_DELTA` (`frankrail_nav:s2c_nav_delta`): Live incremental updates (`sign_updated`, `dirty_regions`, `mtr_eta`).

---

## 4. Exact `FabricLoader.getInstance().getObjectShare()` Contract (`nav-client` <-> `voxel-builder`)

Zero compile-time jar coupling between `frankrail-nav` and `voxelmap-1.20.1`:
1. `"frankrail_nav:state"` -> `java.util.function.Supplier<java.util.Map<String, Object>>` published by `FrankRailNavClientMod`:
   - `"active"`: `Boolean`
   - `"paused"`: `Boolean`
   - `"destName"`: `String`
   - `"summaryText"`: `String`
   - `"polyline"`: `List<double[]>` — each `double[5]` = `{x, y, z, legKindOrd (0=DRIVE,1=WALK,2=TRANSIT), colorRgb}`
   - `"altPolylines"`: `List<List<double[]>>` — inactive candidate route polylines for fullscreen map preview
   - `"passedIndex"`: `Integer`
   - `"turnPoints"`: `List<double[]>` — each `double[5]` = `{x, y, z, headingDeg, turnActionOrd}`
   - `"exits"`: `List<Object[]>` — each `Object[6]` = `{Double x, Double y, Double z, String stationNameZh, String exitCode, Integer fareControlOrd}`
   - `"roads"`: `List<Object[]>` — each `Object[6]` = `{Double midX, Double midY, Double midZ, String roadNameZh, Integer tier (0=highway/expressway/>=400m avenue, 1=arterial/bridge/>=120m road, 2=local street/promenade), Float headingDeg}`
   - `"showExits"`: `Boolean` (`Boolean.FALSE` by default — station exit badges hidden)
   - `"mapLabelMode"`: `String` (`"ROADS"` or `"NONE"`)
   - `"waypoints"`: `List<Object[]>` — each `Object[5]` = `{Double x, Double y, Double z, Integer kindOrd (0=START,1=VIA,2=DEST), String labelZh}`
2. `"frankrail_nav:action"` -> `java.util.function.Consumer<java.util.Map<String, Object>>` published by `FrankRailNavClientMod`, invoked by VoxelMap `GuiPersistentMap` right-click Popup & toolbar:
   - `"op"`: `"navigate_to"` | `"set_start"` | `"add_via"` | `"clear"` | `"open_menu"` | `"set_map_label_mode"`
   - `"x"`: `Double`, `"y"`: `Double`, `"z"`: `Double`, `"label"`: `String`, `"mode"`: `String` (`"ROADS"` | `"NONE"` for `"set_map_label_mode"`)
3. `"frankrail_nav:tile_sync_listener"` -> `java.util.function.Consumer<int[]>` published by `voxelmap-1.20.1` (`PersistentMap`), invoked on MC client thread by `ClientUnifiedSyncManager` (throttled to `<= 2` regions/tick) whenever a server-distributed tile `new int[]{regionX, regionZ}` (or `null` for `L2..L4` LOD refresh) is atomically written to VoxelMap's cache folder!
4. `"frankrail_nav:voxelmap_cache_dir"` -> `java.util.function.Supplier<java.nio.file.Path>` published by `voxelmap-1.20.1` returning the active `PersistentMap` world/dimension cache directory (`null` when not in world) so `ClientUnifiedSyncManager` writes `X,Z.zip` and `lod/` to the exact folder VoxelMap is reading!
5. `"frankrail_nav:cache_purge_listener"` -> `java.lang.Runnable` published by `voxelmap-1.20.1`, invoked on MC client thread by `ClientUnifiedSyncManager` whenever expired/over-quota disk tiles are pruned or the player clears the local cache.
