package ai.frankrail.nav.client;

import ai.frankrail.nav.client.MtrStripMapModel.DoorSide;
import ai.frankrail.nav.client.MtrStripMapModel.InterchangeBadge;
import ai.frankrail.nav.client.MtrStripMapModel.LiveTransitRideState;
import ai.frankrail.nav.client.MtrStripMapModel.MotionState;
import ai.frankrail.nav.client.MtrStripMapModel.StripStop;
import ai.frankrail.nav.client.MtrStripMapModel.StripTransportMode;
import ai.frankrail.nav.core.NavGraph;
import ai.frankrail.nav.core.TransitRoute;
import ai.frankrail.nav.core.TransitStop;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.registry.Registries;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import org.mtr.core.data.PathData;
import org.mtr.core.data.Platform;
import org.mtr.core.data.Position;
import org.mtr.core.data.Route;
import org.mtr.core.data.RoutePlatformData;
import org.mtr.core.data.SimplifiedRoute;
import org.mtr.core.data.SimplifiedRoutePlatform;
import org.mtr.core.data.Station;
import org.mtr.core.data.TransportMode;
import org.mtr.core.data.VehicleCar;
import org.mtr.core.data.VehicleExtraData;
import org.mtr.core.tool.Vector;
import org.mtr.libraries.it.unimi.dsi.fastutil.ints.IntAVLTreeSet;
import org.mtr.mod.client.MinecraftClientData;
import org.mtr.mod.client.VehicleRidingMovement;
import org.mtr.mod.data.InterchangeRouteDisplay;
import org.mtr.mod.data.VehicleExtension;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Zero-patch real-time MTR 4.0.5 client telemetry bridge.
 *
 * <p>All {@code org.mtr.*} references are isolated strictly inside {@link DirectAccessor}, which is
 * loaded ONLY when {@code FabricLoader.getInstance().isModLoaded("mtr")} is true — guaranteeing zero
 * {@link NoClassDefFoundError} if MTR is absent, zero per-frame reflection, and graceful fallback
 * on stock MTR 4.0.5 builds lacking FrankRail-custom helper methods.
 */
public final class MtrClientTelemetryBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger("frankrail_nav/mtr_telemetry");

    public record LivePlatformInfo(
            long platformId,
            String platformName,
            long stationId,
            String stationNameZh,
            String stationNameEn,
            double x,
            double y,
            double z
    ) {}

    private static final boolean MTR_LOADED = detectMtrLoaded();
    private static volatile boolean accessorFailed = false;
    private static volatile LiveTransitRideState currentState = LiveTransitRideState.INACTIVE;

    private MtrClientTelemetryBridge() {}

    private static boolean detectMtrLoaded() {
        try {
            return FabricLoader.getInstance().isModLoaded("mtr");
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isMtrLoaded() {
        return MTR_LOADED && !accessorFailed;
    }

    public static boolean isRidingAnyVehicle() {
        LiveTransitRideState s = currentState;
        return s != null && s.active();
    }

    public static LiveTransitRideState currentRide() {
        LiveTransitRideState s = currentState;
        return s == null ? LiveTransitRideState.INACTIVE : s;
    }

    public static void reset() {
        currentState = LiveTransitRideState.INACTIVE;
        if (MTR_LOADED && !accessorFailed) {
            try {
                DirectAccessor.clearCaches();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * Polls live MTR client vehicle state once per client tick (works standalone even without navigation).
     */
    public static void tick(MinecraftClient mc, @Nullable NavGraph navGraph) {
        if (!MTR_LOADED || accessorFailed || mc == null || mc.player == null || mc.world == null) {
            currentState = LiveTransitRideState.INACTIVE;
            return;
        }
        try {
            LiveTransitRideState sampled = DirectAccessor.sampleRidingState(mc, navGraph);
            currentState = sampled == null ? LiveTransitRideState.INACTIVE : sampled;
        } catch (LinkageError err) {
            accessorFailed = true;
            currentState = LiveTransitRideState.INACTIVE;
            LOGGER.warn("MTR client telemetry linkage mismatch; disabling live strip map ({})", err.getMessage());
        } catch (Throwable t) {
            currentState = LiveTransitRideState.INACTIVE;
            LOGGER.debug("MTR client telemetry tick error: {}", t.getMessage());
        }
    }

    /**
     * Looks up live MTR platform metadata on the client (for Platform Guidance enrichment).
     */
    public static @Nullable LivePlatformInfo lookupPlatform(long platformId) {
        if (!MTR_LOADED || accessorFailed || platformId == 0L) {
            return null;
        }
        try {
            return DirectAccessor.lookupPlatform(platformId);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Returns the live MTR station ID containing {@code (px, py, pz)} (checking both {@code Station.inArea}
     * and platform vertical envelope), or {@code 0L} if not inside any MTR station.
     */
    public static long findContainingStationId(double px, double py, double pz) {
        if (!MTR_LOADED || accessorFailed) {
            return 0L;
        }
        try {
            return DirectAccessor.findContainingStationId(px, py, pz);
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    /**
     * Isolated static accessor holding all direct {@code org.mtr.*} references so outer class
     * safely loads even when MTR is not installed.
     */
    private static final class DirectAccessor {

        // Cached once (zero per-frame reflection)
        private static final Field RAIL_PROGRESS_FIELD = resolveField("org.mtr.core.generated.data.VehicleSchema", "railProgress");
        private static final Method ESTIMATE_MILLIS_METHOD = resolveNoArgMethod(VehicleExtension.class, "estimateMillisToNextStop");
        private static final Method INTERCHANGE_ROUTE_METHOD = resolveStaticLongMethod(MinecraftClientData.class, "getInterchangeRoute");
        private static final Method INTERCHANGE_STATION_METHOD = resolveStaticLongMethod(MinecraftClientData.class, "getInterchangeStation");
        private static final Method INTERCHANGE_PLATFORM_METHOD = resolveStaticLongMethod(MinecraftClientData.class, "getInterchangePlatform");
        private static final Method INTERCHANGE_GROUPS_METHOD = resolveInterchangeGroupsMethod();

        // Lightweight stop-list cache per routeId (refreshed every 4s or on route switch)
        private static long cachedStopsRouteId = 0L;
        private static long cachedStopsEpochMs = 0L;
        private static List<StripStop> cachedStops = List.of();
        private static double cachedRouteTotalDistM = 0.0;

        // Cached door side per (platformId, quantized heading) so reversing at a terminus immediately refreshes
        private static long cachedDoorPlatId = 0L;
        private static int cachedDoorHeadingKey = Integer.MIN_VALUE;
        private static long cachedDoorProbeMs = 0L;
        private static DoorSide cachedDoorSide = DoorSide.UNKNOWN;

        private static Field resolveField(String className, String fieldName) {
            try {
                Class<?> c = Class.forName(className);
                Field f = c.getDeclaredField(fieldName);
                f.setAccessible(true);
                return f;
            } catch (Throwable ignored) {
                return null;
            }
        }

        private static Method resolveNoArgMethod(Class<?> cls, String name) {
            try {
                Method m = cls.getMethod(name);
                m.setAccessible(true);
                return m;
            } catch (Throwable ignored) {
                return null;
            }
        }

        private static Method resolveStaticLongMethod(Class<?> cls, String name) {
            try {
                Method m = cls.getMethod(name, long.class);
                m.setAccessible(true);
                return m;
            } catch (Throwable ignored) {
                return null;
            }
        }

        private static Method resolveInterchangeGroupsMethod() {
            try {
                Method m = InterchangeRouteDisplay.class.getMethod("getStationGroups", Station.class, IntAVLTreeSet.class);
                m.setAccessible(true);
                return m;
            } catch (Throwable ignored) {
                return null;
            }
        }

        static void clearCaches() {
            cachedStopsRouteId = 0L;
            cachedStopsEpochMs = 0L;
            cachedStops = List.of();
            cachedRouteTotalDistM = 0.0;
            cachedDoorPlatId = 0L;
            cachedDoorHeadingKey = Integer.MIN_VALUE;
            cachedDoorProbeMs = 0L;
            cachedDoorSide = DoorSide.UNKNOWN;
        }

        static long findContainingStationId(double px, double py, double pz) {
            MinecraftClientData data = MinecraftClientData.getInstance();
            if (data == null || data.stations == null || data.stations.isEmpty()) {
                return 0L;
            }
            Position pos = new Position((long) Math.floor(px), (long) Math.floor(py), (long) Math.floor(pz));
            long bestId = 0L;
            double bestDist = Double.POSITIVE_INFINITY;
            for (Station st : data.stations) {
                if (st == null || !st.inArea(pos)) {
                    continue;
                }
                double minY = Double.POSITIVE_INFINITY;
                double maxY = Double.NEGATIVE_INFINITY;
                double minPlatDist = Double.POSITIVE_INFINITY;
                if (st.savedRails != null) {
                    for (Platform p : st.savedRails) {
                        if (p == null) continue;
                        Position mid = p.getMidPosition();
                        if (mid == null) continue;
                        double my = mid.getY();
                        if (my < minY) minY = my;
                        if (my > maxY) maxY = my;
                        double d = Math.hypot(mid.getX() - px, mid.getZ() - pz) + Math.abs(my - py) * 2.0;
                        if (d < minPlatDist) minPlatDist = d;
                    }
                }
                boolean yOk = (minY > maxY) || (py >= minY - 12.0 && py <= maxY + 22.0);
                if (!yOk) {
                    continue;
                }
                double score = Double.isFinite(minPlatDist) ? minPlatDist : 0.0;
                if (score < bestDist) {
                    bestDist = score;
                    bestId = st.getId();
                }
            }
            return bestId;
        }

        static @Nullable LivePlatformInfo lookupPlatform(long platformId) {
            Platform p = getPlatformGlobal(platformId);
            if (p == null) {
                return null;
            }
            Position mid = p.getMidPosition();
            double x = mid != null ? mid.getX() : 0.0;
            double y = mid != null ? mid.getY() : 64.0;
            double z = mid != null ? mid.getZ() : 0.0;
            long stId = p.area != null ? p.area.getId() : 0L;
            String[] stNames = MtrStripMapModel.splitMtrBilingual(p.getStationName());
            return new LivePlatformInfo(platformId, safeStr(p.getName()), stId, stNames[0], stNames[1], x, y, z);
        }

        static LiveTransitRideState sampleRidingState(MinecraftClient mc, @Nullable NavGraph navGraph) {
            MinecraftClientData clientData = MinecraftClientData.getInstance();
            if (clientData == null || clientData.vehicles == null || clientData.vehicles.isEmpty()) {
                return LiveTransitRideState.INACTIVE;
            }

            VehicleExtension ridden = null;
            for (VehicleExtension v : clientData.vehicles) {
                if (v != null && VehicleRidingMovement.isRiding(v.getId())) {
                    ridden = v;
                    break;
                }
            }
            if (ridden == null) {
                return LiveTransitRideState.INACTIVE;
            }

            VehicleExtraData extra = ridden.vehicleExtraData;
            if (extra == null) {
                return LiveTransitRideState.INACTIVE;
            }

            long nowMs = System.currentTimeMillis();
            long vehicleId = ridden.getId();
            long depotId = extra.getDepotId();

            // Select active route ID (prefer thisRouteId; fallback nextRouteId -> previousRouteId)
            long routeId = extra.getThisRouteId();
            String rawRouteName = safeStr(extra.getThisRouteName());
            String routeNumber = safeStr(extra.getThisRouteNumber());
            int routeColor = extra.getThisRouteColor() & 0xFFFFFF;
            String rawDest = safeStr(extra.getThisRouteDestination());
            var routeTypeObj = extra.getThisRouteType();
            var circStateObj = extra.getThisRouteCircularState();

            if (routeId == 0L && extra.getNextRouteId() != 0L) {
                routeId = extra.getNextRouteId();
                rawRouteName = safeStr(extra.getNextRouteName());
                routeNumber = safeStr(extra.getNextRouteNumber());
                routeColor = extra.getNextRouteColor() & 0xFFFFFF;
                rawDest = safeStr(extra.getNextRouteDestination());
                routeTypeObj = extra.getNextRouteType();
                circStateObj = extra.getNextRouteCircularState();
            } else if (routeId == 0L && extra.getPreviousRouteId() != 0L) {
                routeId = extra.getPreviousRouteId();
                rawRouteName = safeStr(extra.getPreviousRouteName());
                routeNumber = safeStr(extra.getPreviousRouteNumber());
                routeColor = extra.getPreviousRouteColor() & 0xFFFFFF;
                rawDest = safeStr(extra.getPreviousRouteDestination());
                routeTypeObj = extra.getPreviousRouteType();
                circStateObj = extra.getPreviousRouteCircularState();
            }

            // Enrich route metadata from full-world Route object if available
            Route liveRoute = routeId != 0L ? getRouteGlobal(routeId) : null;
            if (liveRoute != null) {
                if (rawRouteName.isEmpty()) rawRouteName = safeStr(liveRoute.getName());
                if (routeNumber.isEmpty()) routeNumber = safeStr(liveRoute.getRouteNumber());
                if (routeColor == 0) routeColor = liveRoute.getColor() & 0xFFFFFF;
                if (routeTypeObj == null) routeTypeObj = liveRoute.getRouteType();
                if (circStateObj == null) circStateObj = liveRoute.getCircularState();
            }
            if (routeColor == 0) {
                routeColor = 0x00A878;
            }

            // Vehicle car IDs for FrankRail bus classification (yutong_zk6108 / kia_granbird_*)
            List<String> carIds = new ArrayList<>();
            int totalCars = 1;
            if (extra.immutableVehicleCars != null && !extra.immutableVehicleCars.isEmpty()) {
                totalCars = extra.immutableVehicleCars.size();
                for (VehicleCar car : extra.immutableVehicleCars) {
                    if (car != null && car.getVehicleId() != null) {
                        carIds.add(car.getVehicleId());
                    }
                }
            }

            TransportMode tm = ridden.getTransportMode();
            String tmName = tm != null ? tm.name() : "TRAIN";
            String rtName = routeTypeObj != null ? routeTypeObj.name() : "NORMAL";
            StripTransportMode stripMode = MtrStripMapModel.classifyMode(tmName, rtName, carIds, rawRouteName, routeNumber);

            // Build or reuse ordered stop list
            List<StripStop> stops;
            double totalRouteDistM;
            if (routeId != 0L && routeId == cachedStopsRouteId && (nowMs - cachedStopsEpochMs) < 4000L && !cachedStops.isEmpty()) {
                stops = cachedStops;
                totalRouteDistM = cachedRouteTotalDistM;
            } else {
                stops = buildOrderedStops(routeId, routeColor, liveRoute, clientData, extra, navGraph);
                totalRouteDistM = computePolylineLength(stops);
                if (routeId != 0L && !stops.isEmpty()) {
                    cachedStopsRouteId = routeId;
                    cachedStopsEpochMs = nowMs;
                    cachedStops = stops;
                    cachedRouteTotalDistM = totalRouteDistM;
                }
            }

            // Parse route bilingual names & terminus
            String[] routeNames = MtrStripMapModel.splitMtrBilingual(rawRouteName);
            String routeNameZh = routeNames[0];
            String routeNameEn = routeNames[1];
            if (routeNumber.isEmpty() && liveRoute != null) {
                routeNumber = safeStr(liveRoute.getRouteNumber());
            }

            String[] destParts = MtrStripMapModel.splitMtrBilingual(rawDest);
            String terminusZh = destParts[0];
            String terminusEn = destParts[1];
            if (terminusZh.isEmpty() && !stops.isEmpty()) {
                StripStop last = stops.get(stops.size() - 1);
                terminusZh = last.nameZh();
                terminusEn = last.nameEn();
            }
            if (terminusZh.isEmpty()) {
                terminusZh = MtrStripMapModel.extractPipeDestinationHint(rawRouteName);
            }

            boolean circular = MtrStripMapModel.isCircularRoute(
                    circStateObj != null ? circStateObj.name() : "NONE",
                    stops,
                    rawRouteName
            );

            // Kinematics, door state, ETA, and distance to next stop
            double speedBlocksPerMs = Math.max(0.0, ridden.getSpeed());
            double speedKmh = speedBlocksPerMs * 3600.0;
            boolean moving = ridden.isMoving() && speedBlocksPerMs > 0.00005;
            double doorValue = ridden.persistentVehicleData != null ? ridden.persistentVehicleData.getDoorValue() : 0.0;
            int doorMult = extra.getDoorMultiplier();
            var stopDetails = ridden.getPlatformStoppingDetails();
            boolean hasStoppingDetails = (stopDetails != null);
            boolean continuousMovement = (tm != null && tm.continuousMovement);

            long etaMs = readEstimateMillisToNextStop(ridden);
            double railProgress = readRailProgress(ridden);
            double stoppingPoint = extra.getStoppingPoint();
            double distToNextM = -1.0;

            if (stopDetails != null) {
                distToNextM = Math.max(0.0, stopDetails.leftDouble());
            } else if (!Double.isNaN(railProgress) && stoppingPoint > 0.0 && stoppingPoint < 1e9 && stoppingPoint >= railProgress) {
                distToNextM = stoppingPoint - railProgress;
            }

            Vector headPos = ridden.getHeadPosition();
            double headX = headPos != null ? headPos.x() : mc.player.getX();
            double headY = headPos != null ? headPos.y() : mc.player.getY();
            double headZ = headPos != null ? headPos.z() : mc.player.getZ();

            // Resolve stop indices honoring MTR off-by-one semantics
            boolean doorsOpen = doorValue > 0.05 || (!moving && doorMult > 0);
            int[] idxs = MtrStripMapModel.resolveStopIndices(
                    stops,
                    extra.getThisPlatformId(),
                    extra.getNextPlatformId(),
                    extra.getThisStationId(),
                    extra.getNextStationId(),
                    hasStoppingDetails,
                    doorsOpen,
                    moving,
                    circular
            );
            int curIdx = idxs[0];
            int nxtIdx = idxs[1];

            // Fallback distance & ETA from next stop coordinates when railProgress/stoppingPoint unavailable (e.g. cable car / stock MTR)
            int focusIdx = (doorsOpen || (hasStoppingDetails && !moving))
                    ? (curIdx >= 0 ? curIdx : nxtIdx)
                    : (nxtIdx >= 0 ? nxtIdx : curIdx);
            if (distToNextM < 0.0 && focusIdx >= 0 && focusIdx < stops.size()) {
                StripStop targetStop = stops.get(focusIdx);
                if (targetStop.x() != 0.0 || targetStop.z() != 0.0) {
                    distToNextM = Math.hypot(targetStop.x() - headX, targetStop.z() - headZ);
                }
            }
            if (etaMs < 0L && distToNextM >= 0.0) {
                double speedMps = Math.max(speedBlocksPerMs * 1000.0, defaultCruiseMps(stripMode));
                if (speedMps > 0.5) {
                    etaMs = Math.round((distToNextM / speedMps) * 1000.0);
                }
            }

            MotionState motionState = MtrStripMapModel.resolveMotionState(
                    moving, doorValue, doorMult, hasStoppingDetails, etaMs, continuousMovement
            );
            int etaSec = (motionState == MotionState.DOORS_OPEN || motionState == MotionState.STOPPED)
                    ? 0
                    : (etaMs >= 0L ? (int) Math.max(1L, Math.round(etaMs / 1000.0)) : -1);

            // Compute overall route progress 0..1 (for HSR progress bar, Cable Car elevation, Airplane great-circle arc!)
            double routeProgress01 = computeRouteProgress01(stops, curIdx, nxtIdx, motionState, headX, headZ, distToNextM);

            // Car number the player is currently riding (1-based)
            int carNumber = 1;
            try {
                var carPair = VehicleRidingMovement.getRidingVehicleCarNumberAndOffset(vehicleId);
                if (carPair != null) {
                    carNumber = Math.max(1, Math.min(totalCars, carPair.leftInt() + 1));
                }
            } catch (Throwable ignored) {
            }

            // Driver key check (for zero-collision against MTR DrivingGuiRenderer)
            boolean driverHoldingKey = false;
            try {
                driverHoldingKey = VehicleRidingMovement.getValidHoldingKey(depotId) != null;
            } catch (Throwable ignored) {
            }

            // Client-side door side probe (Bus defaults RIGHT; trains probe perpendicular world blocks around arriving platform)
            DoorSide doorSide = resolveDoorSide(mc, stripMode, stops, focusIdx, extra, railProgress, nowMs);

            return new LiveTransitRideState(
                    true,
                    vehicleId,
                    depotId,
                    routeId,
                    routeNameZh,
                    routeNameEn,
                    routeNumber,
                    routeColor,
                    terminusZh,
                    terminusEn,
                    stripMode,
                    stops,
                    circular,
                    curIdx,
                    nxtIdx,
                    motionState,
                    doorSide,
                    speedKmh,
                    etaSec,
                    distToNextM,
                    totalRouteDistM,
                    routeProgress01,
                    headY,
                    carNumber,
                    totalCars,
                    driverHoldingKey,
                    nowMs
            );
        }

        private static List<StripStop> buildOrderedStops(
                long routeId,
                int routeColor,
                @Nullable Route liveRoute,
                MinecraftClientData clientData,
                VehicleExtraData extra,
                @Nullable NavGraph navGraph
        ) {
            List<StripStop> result = new ArrayList<>();
            Map<Long, TransitStop> navPlatLookup = buildNavStopMap(navGraph, routeId);

            // Priority 1: FrankRail full-world Route via getInterchangeRoute(routeId)
            if (liveRoute != null && liveRoute.getRoutePlatforms() != null && !liveRoute.getRoutePlatforms().isEmpty()) {
                for (RoutePlatformData rpd : liveRoute.getRoutePlatforms()) {
                    if (rpd == null) continue;
                    Platform p = rpd.getPlatform();
                    if (p == null) continue;
                    long pid = p.getId();
                    Station st = p.area;
                    long stId = st != null ? st.getId() : 0L;
                    if (st == null && stId != 0L) {
                        st = getStationGlobal(stId);
                    }
                    String rawStName = st != null ? safeStr(st.getName()) : safeStr(p.getStationName());
                    String[] names = MtrStripMapModel.splitMtrBilingual(rawStName);
                    Position mid = p.getMidPosition();
                    double px = mid != null ? mid.getX() : 0.0;
                    double py = mid != null ? mid.getY() : 64.0;
                    double pz = mid != null ? mid.getZ() : 0.0;
                    if (px == 0.0 && pz == 0.0) {
                        TransitStop ns = navPlatLookup.get(pid);
                        if (ns != null) {
                            px = ns.x();
                            py = ns.y();
                            pz = ns.z();
                        }
                    }
                    List<InterchangeBadge> badges = collectStationInterchanges(st, routeColor, routeId);
                    result.add(new StripStop(stId, pid, safeStr(p.getName()), names[0], names[1], px, py, pz, badges));
                }
                if (!result.isEmpty()) {
                    return result;
                }
            }

            // Priority 2: Stock MTR SimplifiedRoute from MinecraftClientData.simplifiedRouteIdMap
            SimplifiedRoute sr = (routeId != 0L && clientData.simplifiedRouteIdMap != null)
                    ? clientData.simplifiedRouteIdMap.get(routeId)
                    : null;
            if (sr != null && sr.getPlatforms() != null && !sr.getPlatforms().isEmpty()) {
                for (SimplifiedRoutePlatform sp : sr.getPlatforms()) {
                    if (sp == null) continue;
                    long pid = sp.getPlatformId();
                    long stId = sp.getStationId();
                    String[] names = MtrStripMapModel.splitMtrBilingual(safeStr(sp.getStationName()));
                    String pName = "";
                    double px = 0.0, py = 64.0, pz = 0.0;
                    Platform p = getPlatformGlobal(pid);
                    if (p != null) {
                        pName = safeStr(p.getName());
                        Position mid = p.getMidPosition();
                        if (mid != null) {
                            px = mid.getX();
                            py = mid.getY();
                            pz = mid.getZ();
                        }
                    }
                    TransitStop ns = navPlatLookup.get(pid);
                    if (ns != null) {
                        if (pName.isEmpty()) pName = ns.platformName();
                        if (px == 0.0 && pz == 0.0) {
                            px = ns.x();
                            py = ns.y();
                            pz = ns.z();
                        }
                    }
                    Station st = stId != 0L ? getStationGlobal(stId) : null;
                    List<InterchangeBadge> badges = collectStationInterchanges(st, routeColor, routeId);
                    result.add(new StripStop(stId, pid, pName, names[0], names[1], px, py, pz, badges));
                }
                if (!result.isEmpty()) {
                    return result;
                }
            }

            // Priority 3: Bundled NavGraph TransitRoute fallback
            if (navGraph != null && routeId != 0L) {
                TransitRoute tr = navGraph.transitRouteById(routeId);
                if (tr != null && tr.stops() != null && !tr.stops().isEmpty()) {
                    for (TransitStop s : tr.stops()) {
                        String[] names = MtrStripMapModel.splitMtrBilingual(s.stationNameZh());
                        Station st = s.stationId() != 0L ? getStationGlobal(s.stationId()) : null;
                        List<InterchangeBadge> badges = collectStationInterchanges(st, routeColor, routeId);
                        result.add(new StripStop(
                                s.stationId(), s.platformId(), s.platformName(),
                                names[0], names[1], s.x(), s.y(), s.z(), badges
                        ));
                    }
                    if (!result.isEmpty()) {
                        return result;
                    }
                }
            }

            // Priority 4: Minimal 2-stop synthetic list from VehicleExtraData (this -> next) so strip map never blanks out
            if (extra.getThisPlatformId() != 0L || !safeStr(extra.getThisStationName()).isEmpty()) {
                String[] tn = MtrStripMapModel.splitMtrBilingual(safeStr(extra.getThisStationName()));
                result.add(new StripStop(extra.getThisStationId(), extra.getThisPlatformId(), "", tn[0], tn[1], 0, 64, 0, List.of()));
            }
            if ((extra.getNextPlatformId() != 0L && extra.getNextPlatformId() != extra.getThisPlatformId())
                    || (!safeStr(extra.getNextStationName()).isEmpty() && !safeStr(extra.getNextStationName()).equals(safeStr(extra.getThisStationName())))) {
                String[] nn = MtrStripMapModel.splitMtrBilingual(safeStr(extra.getNextStationName()));
                result.add(new StripStop(extra.getNextStationId(), extra.getNextPlatformId(), "", nn[0], nn[1], 0, 64, 0, List.of()));
            }
            return result;
        }

        private static List<InterchangeBadge> collectStationInterchanges(@Nullable Station station, int excludeColorRgb, long excludeRouteId) {
            if (station == null) {
                return List.of();
            }
            long stationId = station.getId();
            String stationName = safeStr(station.getName());
            List<MtrStripMapModel.InterchangeCandidate> candidates = new ArrayList<>();

            // Try FrankRail InterchangeRouteDisplay.getStationGroups first (handles nearby stations, airport/HSR grouping)
            if (INTERCHANGE_GROUPS_METHOD != null) {
                try {
                    IntAVLTreeSet excluded = new IntAVLTreeSet();
                    excluded.add(excludeColorRgb & 0xFFFFFF);
                    @SuppressWarnings("unchecked")
                    Iterable<InterchangeRouteDisplay.StationGroup> groups =
                            (Iterable<InterchangeRouteDisplay.StationGroup>) INTERCHANGE_GROUPS_METHOD.invoke(null, station, excluded);
                    if (groups != null) {
                        for (InterchangeRouteDisplay.StationGroup group : groups) {
                            if (group == null || group.getEntries() == null) continue;
                            long groupStationId = group.getStationId();
                            for (InterchangeRouteDisplay.Entry entry : group.getEntries()) {
                                if (entry == null) continue;
                                long srcRouteId = entry.getSourceRouteId();
                                if (srcRouteId != 0L && srcRouteId == excludeRouteId) continue;
                                String rawText = safeStr(entry.getText());
                                if (rawText.isEmpty()) continue;
                                String[] split = MtrStripMapModel.splitMtrBilingual(rawText);
                                String cat = entry.getCategory() != null ? entry.getCategory().name() : "";
                                boolean isRail = "RAILWAY".equals(cat) || (cat.isEmpty() && (rawText.contains("铁路") || rawText.contains("火车") || rawText.contains("高铁")));
                                boolean isAir = "AIRPORT".equals(cat) || (cat.isEmpty() && (rawText.contains("航班") || rawText.contains("Flights")));
                                boolean isBus = "BUS".equals(cat) || (cat.isEmpty() && rawText.contains("公交"));
                                boolean isFerry = false;
                                if (!isRail && !isAir && !isBus && srcRouteId != 0L) {
                                    Route srcRoute = getRouteGlobal(srcRouteId);
                                    if (srcRoute != null && srcRoute.getTransportMode() == TransportMode.BOAT) {
                                        isFerry = true;
                                    }
                                }
                                long entryStationId = entry.getStationId();
                                boolean adjoining = (entryStationId != 0L && stationId != 0L && entryStationId != stationId)
                                        || (groupStationId != 0L && stationId != 0L && groupStationId != stationId);
                                InterchangeBadge badge = new InterchangeBadge(
                                        split[0], split[1], entry.getColor() & 0xFFFFFF, isRail, isAir, isBus);
                                candidates.add(new MtrStripMapModel.InterchangeCandidate(badge, adjoining, isFerry));
                            }
                        }
                    }
                    if (!candidates.isEmpty()) {
                        return MtrStripMapModel.sortAndDeduplicateInterchanges(candidates);
                    }
                } catch (Throwable ignored) {
                }
            }

            // Fallback: stock MTR Station.getInterchangeStationNameToColorToRouteNamesMap(false)
            try {
                var map = station.getInterchangeStationNameToColorToRouteNamesMap(false);
                if (map != null) {
                    for (var stEntry : map.entrySet()) {
                        String stKey = safeStr(stEntry.getKey());
                        boolean adjoining = !stKey.isEmpty() && !stKey.equals(stationName);
                        var colorMap = stEntry.getValue();
                        if (colorMap == null) continue;
                        for (var e : colorMap.int2ObjectEntrySet()) {
                            int col = e.getIntKey() & 0xFFFFFF;
                            if (col == (excludeColorRgb & 0xFFFFFF)) continue;
                            var names = e.getValue();
                            if (names == null || names.isEmpty()) continue;
                            for (String raw : names) {
                                String rawName = safeStr(raw);
                                if (rawName.isEmpty()) continue;
                                String[] split = MtrStripMapModel.splitMtrBilingual(rawName);
                                boolean isRail = rawName.contains("铁路") || rawName.contains("火车") || rawName.contains("高铁");
                                boolean isAir = rawName.contains("航班") || rawName.contains("Flights");
                                boolean isBus = rawName.contains("公交");
                                InterchangeBadge badge = new InterchangeBadge(split[0], split[1], col, isRail, isAir, isBus);
                                candidates.add(new MtrStripMapModel.InterchangeCandidate(badge, adjoining, false));
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            return MtrStripMapModel.sortAndDeduplicateInterchanges(candidates);
        }

        private static DoorSide resolveDoorSide(
                MinecraftClient mc,
                StripTransportMode mode,
                List<StripStop> stops,
                int focusIdx,
                VehicleExtraData extra,
                double railProgress,
                long nowMs
        ) {
            if (mode == StripTransportMode.BUS) {
                return DoorSide.RIGHT;
            }
            if (mode == StripTransportMode.AIRPLANE || mode == StripTransportMode.CABLE_CAR || mode == StripTransportMode.BOAT) {
                return DoorSide.UNKNOWN;
            }
            long targetPlatId = (focusIdx >= 0 && focusIdx < stops.size()) ? stops.get(focusIdx).platformId() : extra.getNextPlatformId();
            if (targetPlatId == 0L) {
                return DoorSide.UNKNOWN;
            }

            // Pick the active/upcoming PathData for targetPlatId (critical on turnback / shuttle routes that revisit a platform)
            PathData bestPd = null;
            double bestScore = Double.POSITIVE_INFINITY;
            if (extra.immutablePath != null) {
                for (PathData pd : extra.immutablePath) {
                    if (pd == null || pd.getSavedRailBaseId() != targetPlatId) {
                        continue;
                    }
                    if (!Double.isNaN(railProgress)) {
                        double endDist = pd.getEndDistance();
                        // Prefer upcoming/current segment (endDist >= railProgress - 4.0) with smallest endDist
                        double score = endDist >= railProgress - 4.0
                                ? (endDist - railProgress + 4.0)
                                : (1e9 + (railProgress - endDist));
                        if (score < bestScore) {
                            bestScore = score;
                            bestPd = pd;
                        }
                    } else if (bestPd == null) {
                        bestPd = pd;
                    }
                }
            }
            if (bestPd == null || mc.world == null) {
                return DoorSide.UNKNOWN;
            }

            // Resolve true travel vector (startPosition -> endPosition), NEVER canonical getOrderedPosition1 -> 2!
            // In MTR 4.0.5, PathData.getOrderedPosition1/2 are canonically sorted (min -> max), which flips 180 deg
            // whenever pd.reversePositions == true (e.g. return leg after reversing at a terminus).
            double cx = 0.0, cy = 0.0, cz = 0.0;
            double fwdX = 0.0, fwdZ = 0.0;
            boolean found = false;
            double railLen = bestPd.getRailLength();
            if (railLen > 0.5) {
                try {
                    Vector vStart = bestPd.getPosition(0.0);
                    Vector vMid = bestPd.getPosition(railLen * 0.5);
                    Vector vEnd = bestPd.getPosition(railLen);
                    if (vStart != null && vMid != null && vEnd != null) {
                        double dx = vEnd.x() - vStart.x();
                        double dz = vEnd.z() - vStart.z();
                        double len = Math.hypot(dx, dz);
                        if (len > 0.5) {
                            cx = vMid.x();
                            cy = vMid.y();
                            cz = vMid.z();
                            fwdX = dx / len;
                            fwdZ = dz / len;
                            found = true;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            if (!found) {
                Position p1 = bestPd.getOrderedPosition1();
                Position p2 = bestPd.getOrderedPosition2();
                if (p1 != null && p2 != null) {
                    cx = (p1.getX() + p2.getX()) * 0.5;
                    cy = (p1.getY() + p2.getY()) * 0.5;
                    cz = (p1.getZ() + p2.getZ()) * 0.5;
                    double[] fwd = MtrStripMapModel.travelDirectionFromOrderedEndpoints(
                            p1.getX(), p1.getZ(), p2.getX(), p2.getZ(), bestPd.reversePositions
                    );
                    if (Math.hypot(fwd[0], fwd[1]) > 0.5) {
                        fwdX = fwd[0];
                        fwdZ = fwd[1];
                        found = true;
                    }
                }
            }
            if (!found) {
                return DoorSide.UNKNOWN;
            }

            int headingKey = (int) Math.round(fwdX * 10.0) * 31 + (int) Math.round(fwdZ * 10.0);
            if (targetPlatId == cachedDoorPlatId
                    && headingKey == cachedDoorHeadingKey
                    && (nowMs - cachedDoorProbeMs) < 1500L
                    && cachedDoorSide != DoorSide.UNKNOWN) {
                return cachedDoorSide;
            }

            // Check chunk is loaded before probing blocks
            BlockPos centerPos = BlockPos.ofFloored(cx, cy, cz);
            if (!mc.world.isChunkLoaded(centerPos.getX() >> 4, centerPos.getZ() >> 4)) {
                return DoorSide.UNKNOWN;
            }

            // Right vector perpendicular to true travel forward (fwdX, 0, fwdZ) in Minecraft XZ plane: (-fwdZ, 0, fwdX)
            double[] right = MtrStripMapModel.rightVectorXZ(fwdX, fwdZ);
            double rightX = right[0];
            double rightZ = right[1];

            int leftHits = 0;
            int rightHits = 0;
            for (int along = -4; along <= 4; along += 4) {
                double bx = cx + fwdX * along;
                double bz = cz + fwdZ * along;
                for (int sideDist = 2; sideDist <= 3; sideDist++) {
                    for (int dy = 0; dy <= 1; dy++) {
                        if (isPlatformOrDoorBlock(mc, bx + rightX * sideDist, cy + dy, bz + rightZ * sideDist)) {
                            rightHits++;
                        }
                        if (isPlatformOrDoorBlock(mc, bx - rightX * sideDist, cy + dy, bz - rightZ * sideDist)) {
                            leftHits++;
                        }
                    }
                }
            }

            DoorSide resolved;
            if (leftHits > 0 && rightHits > 0) {
                resolved = DoorSide.BOTH;
            } else if (rightHits > 0) {
                resolved = DoorSide.RIGHT;
            } else if (leftHits > 0) {
                resolved = DoorSide.LEFT;
            } else {
                resolved = DoorSide.UNKNOWN;
            }
            cachedDoorPlatId = targetPlatId;
            cachedDoorHeadingKey = headingKey;
            cachedDoorProbeMs = nowMs;
            cachedDoorSide = resolved;
            return resolved;
        }

        private static boolean isPlatformOrDoorBlock(MinecraftClient mc, double x, double y, double z) {
            BlockPos pos = BlockPos.ofFloored(x, y, z);
            BlockState bs = mc.world.getBlockState(pos);
            if (bs == null || bs.isAir()) return false;
            Identifier id = Registries.BLOCK.getId(bs.getBlock());
            if (id == null || !"mtr".equals(id.getNamespace())) return false;
            String path = id.getPath();
            return path.contains("platform") || path.contains("psd") || path.contains("apg");
        }

        private static @Nullable Route getRouteGlobal(long routeId) {
            if (INTERCHANGE_ROUTE_METHOD != null) {
                try {
                    Object obj = INTERCHANGE_ROUTE_METHOD.invoke(null, routeId);
                    if (obj instanceof Route r) return r;
                } catch (Throwable ignored) {
                }
            }
            MinecraftClientData data = MinecraftClientData.getInstance();
            return data != null && data.routeIdMap != null ? data.routeIdMap.get(routeId) : null;
        }

        private static @Nullable Station getStationGlobal(long stationId) {
            if (INTERCHANGE_STATION_METHOD != null) {
                try {
                    Object obj = INTERCHANGE_STATION_METHOD.invoke(null, stationId);
                    if (obj instanceof Station s) return s;
                } catch (Throwable ignored) {
                }
            }
            MinecraftClientData data = MinecraftClientData.getInstance();
            return data != null && data.stationIdMap != null ? data.stationIdMap.get(stationId) : null;
        }

        private static @Nullable Platform getPlatformGlobal(long platformId) {
            if (INTERCHANGE_PLATFORM_METHOD != null) {
                try {
                    Object obj = INTERCHANGE_PLATFORM_METHOD.invoke(null, platformId);
                    if (obj instanceof Platform p) return p;
                } catch (Throwable ignored) {
                }
            }
            MinecraftClientData data = MinecraftClientData.getInstance();
            return data != null && data.platformIdMap != null ? data.platformIdMap.get(platformId) : null;
        }

        private static long readEstimateMillisToNextStop(VehicleExtension v) {
            if (ESTIMATE_MILLIS_METHOD == null) return -1L;
            try {
                Object res = ESTIMATE_MILLIS_METHOD.invoke(v);
                if (res instanceof Number n) {
                    long val = n.longValue();
                    return val >= 0L ? val : -1L;
                }
            } catch (Throwable ignored) {
            }
            return -1L;
        }

        private static double readRailProgress(VehicleExtension v) {
            if (RAIL_PROGRESS_FIELD == null) return Double.NaN;
            try {
                return RAIL_PROGRESS_FIELD.getDouble(v);
            } catch (Throwable ignored) {
                return Double.NaN;
            }
        }

        private static Map<Long, TransitStop> buildNavStopMap(@Nullable NavGraph navGraph, long routeId) {
            Map<Long, TransitStop> out = new HashMap<>();
            if (navGraph == null || routeId == 0L) return out;
            TransitRoute tr = navGraph.transitRouteById(routeId);
            if (tr != null && tr.stops() != null) {
                for (TransitStop s : tr.stops()) {
                    out.put(s.platformId(), s);
                }
            }
            return out;
        }

        private static double computePolylineLength(List<StripStop> stops) {
            if (stops == null || stops.size() < 2) return 0.0;
            double total = 0.0;
            for (int i = 1; i < stops.size(); i++) {
                StripStop a = stops.get(i - 1);
                StripStop b = stops.get(i);
                if ((a.x() != 0.0 || a.z() != 0.0) && (b.x() != 0.0 || b.z() != 0.0)) {
                    total += Math.hypot(b.x() - a.x(), b.z() - a.z());
                }
            }
            return total;
        }

        private static double computeRouteProgress01(
                List<StripStop> stops, int curIdx, int nxtIdx, MotionState motionState,
                double headX, double headZ, double distToNextM
        ) {
            if (stops == null || stops.size() < 2) return 0.0;
            int maxSeg = stops.size() - 1;
            if (motionState == MotionState.DOORS_OPEN || motionState == MotionState.STOPPED) {
                int idx = Math.max(0, Math.min(maxSeg, curIdx >= 0 ? curIdx : 0));
                return (double) idx / maxSeg;
            }
            int from = Math.max(0, Math.min(maxSeg, curIdx >= 0 ? curIdx : 0));
            int to = Math.max(0, Math.min(maxSeg, nxtIdx >= 0 ? nxtIdx : Math.min(maxSeg, from + 1)));
            double frac = 0.5;
            if (from != to) {
                StripStop a = stops.get(from);
                StripStop b = stops.get(to);
                double segLen = Math.hypot(b.x() - a.x(), b.z() - a.z());
                if (segLen > 5.0) {
                    if (distToNextM >= 0.0 && distToNextM <= segLen * 1.5) {
                        frac = 1.0 - Math.min(1.0, distToNextM / segLen);
                    } else if (a.x() != 0.0 || a.z() != 0.0) {
                        double rem = Math.hypot(b.x() - headX, b.z() - headZ);
                        frac = 1.0 - Math.min(1.0, rem / segLen);
                    }
                }
            }
            return Math.max(0.0, Math.min(1.0, (from + frac) / maxSeg));
        }

        private static double defaultCruiseMps(StripTransportMode mode) {
            return switch (mode) {
                case HSR -> 55.0;
                case AIRPLANE -> 65.0;
                case METRO -> 22.0;
                case LIGHT_RAIL -> 14.0;
                case BUS -> 12.5;
                case BOAT -> 15.0;
                case CABLE_CAR -> 8.0;
            };
        }

        private static String safeStr(@Nullable String s) {
            return s == null ? "" : s.trim();
        }
    }
}
