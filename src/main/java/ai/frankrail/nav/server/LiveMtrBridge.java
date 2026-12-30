package ai.frankrail.nav.server;

import ai.frankrail.nav.core.TransitMode;
import ai.frankrail.nav.core.TransitRoute;
import ai.frankrail.nav.core.TransitStop;
import ai.frankrail.nav.sign.StationContextLookup;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.world.ServerWorld;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Defensive, reflection-guarded bridge to live MTR 4.0.5 {@code Simulator} data on the server.
 *
 * <p>Never hard-fails when MTR is absent or internals change. Provides:
 * <ul>
 *   <li>Live riding-vehicle detection &amp; next platform / departure countdown</li>
 *   <li>Live {@link TransitRoute} extraction with FrankRail {@code yutong_zk6108} bus classification</li>
 *   <li>Live station &amp; platform lookup implementing {@link StationContextLookup} for {@code WorldSignReader}</li>
 * </ul>
 */
public final class LiveMtrBridge {

	private static final Logger LOGGER = LoggerFactory.getLogger("frankrail_nav");

	private final boolean mtrPresent;
	private volatile boolean reflectionReady;
	private Method runWithSimulatorMethod;
	private java.lang.reflect.Constructor<?> worldHolderCtor;

	public record RidingStatus(
			boolean ridingMtrVehicle,
			Long ridingRouteId,
			Long nextPlatformId,
			String nextStationNameZh,
			Integer nextDepartureSec
	) {
		public static final RidingStatus NONE = new RidingStatus(false, null, null, "", null);
	}

	public LiveMtrBridge() {
		boolean present = false;
		try {
			present = FabricLoader.getInstance().isModLoaded("mtr");
		} catch (Throwable ignored) {
		}
		this.mtrPresent = present;
		if (present) {
			initReflection();
		}
	}

	private void initReflection() {
		try {
			Class<?> initCls = Class.forName("org.mtr.mod.Init");
			Class<?> holderWorldCls = Class.forName("org.mtr.mapping.holder.World");
			this.runWithSimulatorMethod = initCls.getMethod("runWithSimulator", holderWorldCls, Consumer.class);
			this.worldHolderCtor = holderWorldCls.getConstructor(net.minecraft.world.World.class);
			this.reflectionReady = true;
		} catch (Throwable t) {
			LOGGER.warn("MTR 4.0.5 simulator reflection unavailable; continuing with bundled transit data ({})", t.getMessage());
			this.reflectionReady = false;
		}
	}

	public boolean isAvailable() {
		return mtrPresent && reflectionReady;
	}

	/**
	 * Classifies an MTR route into FrankRail's exact {@link TransitMode}, enforcing the FrankRail
	 * bus detection rule ({@code yutong_zk6108} / {@code kia_granbird} vehicles running on invisible
	 * {@code TRAIN / LIGHT_RAIL} tracks MUST be classified as {@link TransitMode#BUS}, never metro/light rail!).
	 */
	public static TransitMode classifyTransitMode(
			String transportModeName,
			String routeTypeName,
			Collection<String> depotVehicleIds,
			String routeName
	) {
		String tm = transportModeName == null ? "" : transportModeName.trim().toUpperCase(Locale.ROOT);
		String rt = routeTypeName == null ? "" : routeTypeName.trim().toUpperCase(Locale.ROOT);

		if ("BUS".equals(tm)) {
			return TransitMode.BUS;
		}
		if (depotVehicleIds != null) {
			for (String vid : depotVehicleIds) {
				if (vid == null) continue;
				String lower = vid.toLowerCase(Locale.ROOT);
				if (lower.contains("yutong_zk6108")
						|| lower.contains("kia_granbird")
						|| lower.contains("yutong_")
						|| lower.contains("_bus")
						|| lower.startsWith("bus_")) {
					return TransitMode.BUS;
				}
			}
		}
		if ("AIRPLANE".equals(tm)) {
			return TransitMode.AIRPLANE;
		}
		if ("BOAT".equals(tm)) {
			return TransitMode.BOAT;
		}
		if ("CABLE_CAR".equals(tm)) {
			return TransitMode.CABLE_CAR;
		}
		if ("HIGH_SPEED".equals(rt)) {
			return TransitMode.HSR;
		}
		if ("LIGHT_RAIL".equals(rt)) {
			// Guard against Y1路 / Y2路 bus routes if depot vehicle list was temporarily unavailable
			String rn = routeName == null ? "" : routeName;
			if (rn.contains("公交") || rn.startsWith("Y1路") || rn.startsWith("Y2路")) {
				return TransitMode.BUS;
			}
			return TransitMode.LIGHT_RAIL;
		}
		return TransitMode.METRO;
	}

	public record ArrivalSample(long routeId, long arrivalEpochMs) {}

	/**
	 * Queries whether {@code playerId} is currently riding an MTR vehicle, plus optional next departure
	 * countdown for {@code waitingPlatformId}.
	 */
	public RidingStatus queryRidingStatus(ServerWorld world, UUID playerId, Long waitingPlatformId) {
		return queryRidingStatus(world, playerId, waitingPlatformId, null);
	}

	/**
	 * P1.2 route-filtered riding &amp; next-departure query: filters arrivals at {@code waitingPlatformId}
	 * by {@code expectedRouteId} so missed-train roll-forward always advances to the next train of the
	 * SAME locked route instead of an unrelated route sharing the platform.
	 */
	public RidingStatus queryRidingStatus(
			ServerWorld world, UUID playerId, Long waitingPlatformId, Long expectedRouteId
	) {
		if (!isAvailable() || world == null || playerId == null) {
			return RidingStatus.NONE;
		}
		AtomicReference<RidingStatus> out = new AtomicReference<>(RidingStatus.NONE);
		runWithSimulator(world, simulator -> {
			try {
				Long ridingRouteId = null;
				Long nextPlatformId = null;
				String nextStationName = "";
				boolean riding = false;

				Object nextPlat = invokeNoArg(simulator, "getNextPlatformOfRidingVehicle", UUID.class, playerId);
				if (nextPlat != null) {
					riding = true;
					nextPlatformId = asLong(invokeNoArg(nextPlat, "getId"));
					Object stNameObj = invokeNoArg(nextPlat, "getStationName");
					if (stNameObj != null) {
						nextStationName = extractZhPart(stNameObj.toString());
					}
					Object routesSet = getField(nextPlat, "routes");
					if (routesSet instanceof Iterable<?> iterable) {
						for (Object r : iterable) {
							Long rid = asLong(invokeNoArg(r, "getId"));
							if (rid != null && rid != 0L) {
								if (expectedRouteId != null && expectedRouteId.equals(rid)) {
									ridingRouteId = rid;
									break;
								}
								if (ridingRouteId == null) {
									ridingRouteId = rid;
								}
							}
						}
					}
				}

				Integer nextDepSec = null;
				if (!riding && waitingPlatformId != null && waitingPlatformId != 0L) {
					nextDepSec = queryNextArrivalSeconds(simulator, waitingPlatformId, expectedRouteId);
				}

				out.set(new RidingStatus(riding, ridingRouteId, nextPlatformId, nextStationName, nextDepSec));
			} catch (Throwable ignored) {
			}
		});
		return out.get();
	}

	/**
	 * Pure-Java route-filtered arrival selector (P1.2): selects the soonest upcoming arrival matching
	 * {@code expectedRouteId} (or soonest overall when {@code expectedRouteId == null}), returning
	 * {@code null} when no later service exists within 1 hour.
	 */
	public static Integer selectNextArrivalForRoute(
			List<ArrivalSample> samples, long nowMs, Long expectedRouteId
	) {
		if (samples == null || samples.isEmpty()) {
			return null;
		}
		long bestDeltaMs = Long.MAX_VALUE;
		for (ArrivalSample s : samples) {
			if (s == null) continue;
			if (expectedRouteId != null && expectedRouteId != 0L && s.routeId() != 0L && s.routeId() != expectedRouteId) {
				continue;
			}
			long delta = s.arrivalEpochMs() - nowMs;
			if (delta >= 0L && delta < bestDeltaMs) {
				bestDeltaMs = delta;
			}
		}
		return bestDeltaMs < 3_600_000L ? (int) Math.max(1L, bestDeltaMs / 1000L) : null;
	}

	/**
	 * Extracts live operational {@link TransitRoute} snapshots from MTR's {@code Simulator}.
	 * Returns empty list if MTR is unavailable or has no active routes.
	 */
	public List<TransitRoute> extractLiveTransitRoutes(ServerWorld world) {
		if (!isAvailable() || world == null) {
			return List.of();
		}
		List<TransitRoute> result = new ArrayList<>();
		runWithSimulator(world, simulator -> {
			try {
				// Index depot vehicle IDs by depot ID so we accurately classify yutong_zk6108 buses
				Map<Long, Set<String>> depotVehicles = new HashMap<>();
				Object sidingsObj = getField(simulator, "sidings");
				if (sidingsObj instanceof Iterable<?> sidings) {
					for (Object siding : sidings) {
						Object depotArea = getField(siding, "area");
						Long depotId = depotArea != null ? asLong(invokeNoArg(depotArea, "getId")) : null;
						if (depotId == null) continue;
						Object carsObj = invokeNoArg(siding, "getVehicleCars");
						if (carsObj instanceof Iterable<?> cars) {
							Set<String> vids = depotVehicles.computeIfAbsent(depotId, ignored -> new HashSet<>());
							for (Object car : cars) {
								Object vid = invokeNoArg(car, "getVehicleId");
								if (vid != null) {
									vids.add(vid.toString());
								}
							}
						}
					}
				}

				Object routesObj = getField(simulator, "routes");
				if (!(routesObj instanceof Iterable<?> routes)) {
					return;
				}
				for (Object route : routes) {
					Boolean hidden = asBoolean(invokeNoArg(route, "getHidden"));
					if (Boolean.TRUE.equals(hidden)) {
						continue;
					}
					long routeId = unboxLong(invokeNoArg(route, "getId"));
					String rawName = asString(invokeNoArg(route, "getName"));
					String nameZh = extractZhPart(rawName);
					String nameEn = extractEnPart(rawName);
					int colorRgb = unboxInt(invokeNoArg(route, "getColor")) & 0xFFFFFF;
					String tmName = String.valueOf(invokeNoArg(route, "getTransportMode"));
					String rtName = String.valueOf(invokeNoArg(route, "getRouteType"));

					// Collect vehicle IDs and estimate headway from serving depots
					Set<String> routeVehicleIds = new HashSet<>();
					float headwaySec = estimateRouteHeadwaySec(route, depotVehicles, routeVehicleIds);
					if (headwaySec <= 0.0f) {
						continue; // Inactive/suspended route
					}

					TransitMode mode = classifyTransitMode(tmName, rtName, routeVehicleIds, rawName);
					List<TransitStop> stops = new ArrayList<>();
					Object rpdObj = invokeNoArg(route, "getRoutePlatforms");
					if (rpdObj instanceof Iterable<?> rpds) {
						for (Object rpd : rpds) {
							Object plat = invokeNoArg(rpd, "getPlatform");
							if (plat == null) continue;
							long pid = unboxLong(invokeNoArg(plat, "getId"));
							String pname = asString(invokeNoArg(plat, "getName"));
							Object area = getField(plat, "area");
							long stId = area != null ? unboxLong(invokeNoArg(area, "getId")) : 0L;
							String stName = extractZhPart(asString(invokeNoArg(plat, "getStationName")));
							Object midPos = invokeNoArg(plat, "getMidPosition");
							double px = midPos != null ? unboxLong(invokeNoArg(midPos, "getX")) : 0.0;
							double py = midPos != null ? unboxLong(invokeNoArg(midPos, "getY")) : 64.0;
							double pz = midPos != null ? unboxLong(invokeNoArg(midPos, "getZ")) : 0.0;
							long dwellMs = unboxLong(invokeNoArg(plat, "getDwellTime"));
							float dwellSec = Math.max(5.0f, dwellMs / 1000.0f);
							stops.add(new TransitStop(pid, pname, stId, stName, px, py, pz, dwellSec));
						}
					}
					if (stops.size() < 2) {
						continue;
					}
					TransitRoute tr = new TransitRoute(
							routeId, nameZh, nameEn, mode, colorRgb,
							mode.defaultCruiseMps(), headwaySec, stops
					);
					if (tr.isOperational()) {
						result.add(tr);
					}
				}
			} catch (Throwable t) {
				LOGGER.debug("Live MTR route snapshot skipped: {}", t.getMessage());
			}
		});
		return result;
	}

	/**
	 * Creates a {@link StationContextLookup} backed by live MTR {@code Simulator} data for {@code world}.
	 */
	public StationContextLookup createSignLookup(ServerWorld world) {
		if (!isAvailable() || world == null) {
			return StationContextLookup.EMPTY;
		}
		return new StationContextLookup() {
			@Override
			public Optional<StationInfo> findEnclosingStation(int x, int y, int z) {
				AtomicReference<StationInfo> found = new AtomicReference<>();
				runWithSimulator(world, simulator -> {
					try {
						Object stationsObj = getField(simulator, "stations");
						if (!(stationsObj instanceof Iterable<?> stations)) return;
						for (Object st : stations) {
							long minX = unboxLong(invokeNoArg(st, "getMinX"));
							long maxX = unboxLong(invokeNoArg(st, "getMaxX"));
							long minY = unboxLong(invokeNoArg(st, "getMinY"));
							long maxY = unboxLong(invokeNoArg(st, "getMaxY"));
							long minZ = unboxLong(invokeNoArg(st, "getMinZ"));
							long maxZ = unboxLong(invokeNoArg(st, "getMaxZ"));
							if (x >= minX && x <= maxX && z >= minZ && z <= maxZ
									&& (minY == maxY || (y >= minY - 6 && y <= maxY + 6))) {
								found.set(toStationInfo(st));
								return;
							}
						}
					} catch (Throwable ignored) {
					}
				});
				return Optional.ofNullable(found.get());
			}

			@Override
			public Optional<StationInfo> findStationById(long stationId) {
				AtomicReference<StationInfo> found = new AtomicReference<>();
				runWithSimulator(world, simulator -> {
					try {
						Object mapObj = getField(simulator, "stationIdMap");
						if (mapObj != null) {
							Method getM = mapObj.getClass().getMethod("get", long.class);
							Object st = getM.invoke(mapObj, stationId);
							if (st != null) {
								found.set(toStationInfo(st));
							}
						}
					} catch (Throwable ignored) {
					}
				});
				return Optional.ofNullable(found.get());
			}

			@Override
			public Optional<PlatformInfo> findPlatformById(long platformId) {
				AtomicReference<PlatformInfo> found = new AtomicReference<>();
				runWithSimulator(world, simulator -> {
					try {
						Object mapObj = getField(simulator, "platformIdMap");
						if (mapObj != null) {
							Method getM = mapObj.getClass().getMethod("get", long.class);
							Object plat = getM.invoke(mapObj, platformId);
							if (plat != null) {
								String pname = asString(invokeNoArg(plat, "getName"));
								Object area = getField(plat, "area");
								long stId = area != null ? unboxLong(invokeNoArg(area, "getId")) : 0L;
								String stName = extractZhPart(asString(invokeNoArg(plat, "getStationName")));
								Object midPos = invokeNoArg(plat, "getMidPosition");
								double px = midPos != null ? unboxLong(invokeNoArg(midPos, "getX")) : 0.0;
								double py = midPos != null ? unboxLong(invokeNoArg(midPos, "getY")) : 64.0;
								double pz = midPos != null ? unboxLong(invokeNoArg(midPos, "getZ")) : 0.0;
								List<String> rNames = new ArrayList<>();
								Object routesSet = getField(plat, "routes");
								if (routesSet instanceof Iterable<?> routes) {
									for (Object r : routes) {
										String rn = extractZhPart(asString(invokeNoArg(r, "getName")));
										if (!rn.isEmpty() && rNames.size() < 3) {
											rNames.add(rn);
										}
									}
								}
								found.set(new PlatformInfo(platformId, pname, stId, stName,
										String.join(" / ", rNames), px, py, pz));
							}
						}
					} catch (Throwable ignored) {
					}
				});
				return Optional.ofNullable(found.get());
			}
		};
	}

	// ---- Reflection Utilities ----

	private void runWithSimulator(ServerWorld world, Consumer<Object> action) {
		if (!isAvailable()) {
			return;
		}
		try {
			Object holderWorld = worldHolderCtor.newInstance(world);
			Consumer<Object> safeConsumer = sim -> {
				if (sim != null) {
					action.accept(sim);
				}
			};
			runWithSimulatorMethod.invoke(null, holderWorld, safeConsumer);
		} catch (Throwable ignored) {
		}
	}

	private static float estimateRouteHeadwaySec(
			Object route,
			Map<Long, Set<String>> depotVehicles,
			Set<String> outVehicleIds
	) {
		Object depotsObj = getField(route, "depots");
		if (!(depotsObj instanceof Iterable<?> depots)) {
			return 0.0f;
		}
		long totalFreq = 0L;
		for (Object depot : depots) {
			long depotId = unboxLong(invokeNoArg(depot, "getId"));
			Set<String> vids = depotVehicles.get(depotId);
			if (vids != null) {
				outVehicleIds.addAll(vids);
			}
			try {
				Method getFreq = depot.getClass().getMethod("getFrequency", int.class);
				for (int h = 0; h < 24; h++) {
					totalFreq += unboxLong(getFreq.invoke(depot, h));
				}
			} catch (Throwable ignored) {
			}
		}
		if (totalFreq <= 0L) {
			return 0.0f;
		}
		// Average departures per MC hour -> truthful headway in seconds (no artificial 300s HSR cap!)
		double avgPerHour = totalFreq / 24.0;
		double headway = 120.0 / Math.max(0.05, avgPerHour);
		return (float) Math.max(25.0, Math.min(3600.0, headway));
	}

	private static Integer queryNextArrivalSeconds(Object simulator, long platformId, Long expectedRouteId) {
		try {
			Object mapObj = getField(simulator, "platformIdMap");
			if (mapObj == null) return null;
			Object plat = mapObj.getClass().getMethod("get", long.class).invoke(mapObj, platformId);
			if (plat == null) return null;
			Object sidingsObj = getField(simulator, "sidings");
			if (!(sidingsObj instanceof Iterable<?> sidings)) return null;

			Class<?> arrivalListCls = Class.forName("org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList");
			Object responses = arrivalListCls.getConstructor().newInstance();
			long nowMs = System.currentTimeMillis();
			Method getArrivals = null;
			for (Object siding : sidings) {
				if (getArrivals == null) {
					getArrivals = siding.getClass().getMethod(
							"getArrivals", long.class, plat.getClass(), long.class, arrivalListCls);
				}
				getArrivals.invoke(siding, nowMs, plat, 8L, responses);
			}
			List<ArrivalSample> samples = new ArrayList<>();
			if (responses instanceof Iterable<?> list) {
				for (Object resp : list) {
					long arrMs = unboxLong(invokeNoArg(resp, "getArrival"));
					long rId = unboxLong(invokeNoArg(resp, "getRouteId"));
					samples.add(new ArrivalSample(rId, arrMs));
				}
			}
			return selectNextArrivalForRoute(samples, nowMs, expectedRouteId);
		} catch (Throwable ignored) {
			return null;
		}
	}

	private static StationContextLookup.StationInfo toStationInfo(Object st) {
		long id = unboxLong(invokeNoArg(st, "getId"));
		String raw = asString(invokeNoArg(st, "getName"));
		String zh = extractZhPart(raw);
		String en = extractEnPart(raw);
		Object center = invokeNoArg(st, "getCenter");
		double x = center != null ? unboxLong(invokeNoArg(center, "getX")) : 0.0;
		double y = center != null ? unboxLong(invokeNoArg(center, "getY")) : 64.0;
		double z = center != null ? unboxLong(invokeNoArg(center, "getZ")) : 0.0;
		return new StationContextLookup.StationInfo(id, zh, en, x, y, z);
	}

	private static Object getField(Object target, String name) {
		if (target == null) return null;
		Class<?> cls = target.getClass();
		while (cls != null && cls != Object.class) {
			try {
				Field f = cls.getDeclaredField(name);
				f.setAccessible(true);
				return f.get(target);
			} catch (NoSuchFieldException e) {
				cls = cls.getSuperclass();
			} catch (Throwable t) {
				return null;
			}
		}
		return null;
	}

	private static Object invokeNoArg(Object target, String method) {
		if (target == null) return null;
		try {
			Method m = target.getClass().getMethod(method);
			return m.invoke(target);
		} catch (Throwable t) {
			return null;
		}
	}

	private static Object invokeNoArg(Object target, String method, Class<?> argType, Object arg) {
		if (target == null) return null;
		try {
			Method m = target.getClass().getMethod(method, argType);
			return m.invoke(target, arg);
		} catch (Throwable t) {
			return null;
		}
	}

	private static Long asLong(Object o) {
		return o instanceof Number n ? n.longValue() : null;
	}

	private static long unboxLong(Object o) {
		return o instanceof Number n ? n.longValue() : 0L;
	}

	private static int unboxInt(Object o) {
		return o instanceof Number n ? n.intValue() : 0;
	}

	private static Boolean asBoolean(Object o) {
		return o instanceof Boolean b ? b : null;
	}

	private static String asString(Object o) {
		return o == null ? "" : o.toString().trim();
	}

	public static String extractZhPart(String bilingual) {
		if (bilingual == null || bilingual.isBlank()) return "";
		String[] parts = bilingual.split("\\|");
		for (String p : parts) {
			String s = p.trim();
			if (!s.isEmpty() && containsCjk(s)) return s;
		}
		return parts[0].trim();
	}

	public static String extractEnPart(String bilingual) {
		if (bilingual == null || bilingual.isBlank()) return "";
		String[] parts = bilingual.split("\\|");
		for (String p : parts) {
			String s = p.trim();
			if (!s.isEmpty() && !containsCjk(s)) return s;
		}
		return "";
	}

	private static boolean containsCjk(String s) {
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (c >= '\u4e00' && c <= '\u9fff') return true;
		}
		return false;
	}
}
