package ai.frankrail.nav.net;

import ai.frankrail.nav.core.FareControl;
import ai.frankrail.nav.core.HudStyle;
import ai.frankrail.nav.core.NavGuidanceSnapshot;
import ai.frankrail.nav.core.NavLeg;
import ai.frankrail.nav.core.NavPreferences;
import ai.frankrail.nav.core.NavRoute;
import ai.frankrail.nav.core.NavStage;
import ai.frankrail.nav.core.StationExit;
import ai.frankrail.nav.core.TransitMode;
import ai.frankrail.nav.core.TravelProfile;
import ai.frankrail.nav.core.TurnAction;
import ai.frankrail.nav.core.TurnInstruction;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Lossless JSON codec bridging {@code ai.frankrail.nav.core} records and {@code S2C_NAV_STATE} /
 * {@code C2S_NAV_COMMAND} packet payloads. Shared cleanly by both server and client source sets.
 */
public final class NavStateCodec {

	private NavStateCodec() {
	}

	public record WaypointInfo(double x, double y, double z, int kindOrd, String labelZh) {
		public static final int KIND_START = 0;
		public static final int KIND_VIA = 1;
		public static final int KIND_DEST = 2;
	}

	public record DecodedNavState(
			boolean active,
			boolean paused,
			boolean previewOnly,
			int activeRouteIndex,
			int totalCandidates,
			String destNameZh,
			double destX,
			double destY,
			double destZ,
			HudStyle hudStyle,
			NavGuidanceSnapshot snapshot,
			NavPreferences prefs,
			List<NavRoute> routes,
			List<WaypointInfo> waypoints
	) {
	}

	// ---- Full S2C_NAV_STATE Encoding ----

	public static JsonObject encodeState(
			boolean active,
			boolean paused,
			boolean previewOnly,
			int activeRouteIndex,
			String destNameZh,
			double destX,
			double destY,
			double destZ,
			HudStyle hudStyle,
			NavGuidanceSnapshot snap,
			NavPreferences prefs,
			List<NavRoute> routes,
			List<WaypointInfo> waypoints,
			boolean httpSyncAvailable
	) {
		JsonObject root = new JsonObject();
		NavGuidanceSnapshot s = snap == null ? NavGuidanceSnapshot.inactive() : snap;
		List<NavRoute> routeList = routes == null ? List.of() : routes;
		NavPreferences pref = prefs == null ? NavPreferences.defaults() : prefs;
		HudStyle style = hudStyle == null ? HudStyle.STANDARD : hudStyle;

		root.addProperty("active", active);
		root.addProperty("paused", paused);
		root.addProperty("previewOnly", previewOnly);
		root.addProperty("activeRouteIndex", activeRouteIndex);
		root.addProperty("totalCandidates", routeList.size());
		root.addProperty("destNameZh", destNameZh == null ? s.destNameZh() : destNameZh);
		root.addProperty("destX", destX);
		root.addProperty("destY", destY);
		root.addProperty("destZ", destZ);
		root.addProperty("hudStyle", style.name());

		root.addProperty("stage", s.stage().name());
		root.addProperty("action", s.action().name());
		root.addProperty("primaryTextZh", s.primaryTextZh());
		root.addProperty("secondaryTextZh", s.secondaryTextZh());
		root.addProperty("distToNextTurnM", round1(s.distToNextTurnM()));
		root.addProperty("remainingDistanceM", round1(s.remainingDistanceM()));
		root.addProperty("remainingSec", round1(s.remainingSec()));
		root.addProperty("lineColorRgb", s.lineColorRgb());
		root.addProperty("passedPointIndex", s.passedPointIndex());
		root.addProperty("arrivedNow", s.arrivedNow());
		root.addProperty("playTurnCue", s.playTurnCue());

		if (s.portalBeaconXyz() != null && s.portalBeaconXyz().length >= 3) {
			JsonArray beacon = new JsonArray();
			beacon.add(round2(s.portalBeaconXyz()[0]));
			beacon.add(round2(s.portalBeaconXyz()[1]));
			beacon.add(round2(s.portalBeaconXyz()[2]));
			root.add("portalBeaconXyz", beacon);
		}
		root.addProperty("portalBeaconLabelZh", s.portalBeaconLabelZh());

		root.add("prefs", encodePreferences(pref));

		JsonArray wpArr = new JsonArray();
		if (waypoints != null) {
			for (WaypointInfo wp : waypoints) {
				JsonObject o = new JsonObject();
				o.addProperty("x", round2(wp.x()));
				o.addProperty("y", round2(wp.y()));
				o.addProperty("z", round2(wp.z()));
				o.addProperty("kind", wp.kindOrd());
				o.addProperty("label", wp.labelZh() == null ? "" : wp.labelZh());
				wpArr.add(o);
			}
		}
		root.add("waypoints", wpArr);

		JsonArray routesArr = new JsonArray();
		for (NavRoute r : routeList) {
			routesArr.add(encodeRoute(r));
		}
		root.add("routes", routesArr);

		JsonObject caps = new JsonObject();
		caps.addProperty("httpSync", httpSyncAvailable);
		caps.addProperty("chunkSync", true);
		caps.addProperty("packet3dGuide", true);
		root.add("serverCaps", caps);
		return root;
	}

	public static DecodedNavState decodeState(JsonObject root) {
		if (root == null) {
			return new DecodedNavState(false, false, false, 0, 0, "", 0, 0, 0,
					HudStyle.STANDARD, NavGuidanceSnapshot.inactive(), NavPreferences.defaults(), List.of(), List.of());
		}
		boolean active = bool(root, "active", false);
		boolean paused = bool(root, "paused", false);
		boolean previewOnly = bool(root, "previewOnly", false);
		int activeRouteIndex = integer(root, "activeRouteIndex", 0);
		String destNameZh = str(root, "destNameZh", "");
		double destX = dbl(root, "destX", 0.0);
		double destY = dbl(root, "destY", 0.0);
		double destZ = dbl(root, "destZ", 0.0);
		HudStyle hudStyle = parseEnum(HudStyle.class, str(root, "hudStyle", "STANDARD"), HudStyle.STANDARD);

		NavPreferences prefs = root.has("prefs") && root.get("prefs").isJsonObject()
				? decodePreferences(root.getAsJsonObject("prefs"))
				: NavPreferences.defaults();

		List<NavRoute> routes = new ArrayList<>();
		if (root.has("routes") && root.get("routes").isJsonArray()) {
			for (JsonElement el : root.getAsJsonArray("routes")) {
				if (el.isJsonObject()) {
					routes.add(decodeRoute(el.getAsJsonObject()));
				}
			}
		}
		int totalCandidates = integer(root, "totalCandidates", routes.size());

		List<WaypointInfo> waypoints = new ArrayList<>();
		if (root.has("waypoints") && root.get("waypoints").isJsonArray()) {
			for (JsonElement el : root.getAsJsonArray("waypoints")) {
				if (el.isJsonObject()) {
					JsonObject wo = el.getAsJsonObject();
					waypoints.add(new WaypointInfo(
							dbl(wo, "x", 0.0),
							dbl(wo, "y", 0.0),
							dbl(wo, "z", 0.0),
							integer(wo, "kind", 2),
							str(wo, "label", "")
					));
				}
			}
		}

		double[] portalBeaconXyz = null;
		if (root.has("portalBeaconXyz") && root.get("portalBeaconXyz").isJsonArray()) {
			JsonArray ba = root.getAsJsonArray("portalBeaconXyz");
			if (ba.size() >= 3) {
				portalBeaconXyz = new double[]{
						ba.get(0).getAsDouble(),
						ba.get(1).getAsDouble(),
						ba.get(2).getAsDouble()
				};
			}
		}

		NavGuidanceSnapshot snap = new NavGuidanceSnapshot(
				active,
				paused,
				parseEnum(NavStage.class, str(root, "stage", "DRIVING_DIRECT"), NavStage.DRIVING_DIRECT),
				parseEnum(TurnAction.class, str(root, "action", "STRAIGHT"), TurnAction.STRAIGHT),
				str(root, "primaryTextZh", ""),
				str(root, "secondaryTextZh", ""),
				dbl(root, "distToNextTurnM", 0.0),
				dbl(root, "remainingDistanceM", 0.0),
				dbl(root, "remainingSec", 0.0),
				activeRouteIndex,
				totalCandidates,
				integer(root, "lineColorRgb", 0x06B6D4),
				destNameZh,
				false,
				bool(root, "playTurnCue", false),
				bool(root, "arrivedNow", false),
				integer(root, "passedPointIndex", 0),
				List.of(),
				portalBeaconXyz,
				str(root, "portalBeaconLabelZh", "")
		);

		return new DecodedNavState(
				active, paused, previewOnly, activeRouteIndex, totalCandidates,
				destNameZh, destX, destY, destZ, hudStyle, snap, prefs, routes, waypoints
		);
	}

	// ---- Preferences Codec ----

	/**
	 * P1.3 backward-compatible preference encoding:
	 * for {@link TravelProfile#WALK_PLUS_TRANSIT}, emits legacy {@code profile="WALK_ONLY"} alongside
	 * {@code profile_ex="WALK_PLUS_TRANSIT"} so already-running servers without the new enum value
	 * keep a safe walking profile instead of falling back to {@code DRIVE_PLUS_TRANSIT}.
	 */
	public static JsonObject encodePreferences(NavPreferences p) {
		NavPreferences prefs = p == null ? NavPreferences.defaults() : p;
		JsonObject o = new JsonObject();
		TravelProfile prof = prefs.profile();
		if (prof == TravelProfile.WALK_PLUS_TRANSIT) {
			o.addProperty("profile", TravelProfile.WALK_ONLY.name());
			o.addProperty("profile_ex", TravelProfile.WALK_PLUS_TRANSIT.name());
		} else {
			o.addProperty("profile", prof.name());
			o.addProperty("profile_ex", prof.name());
		}
		o.addProperty("avoidHsr", prefs.avoidHsr());
		o.addProperty("avoidAirplane", prefs.avoidAirplane());
		o.addProperty("avoidMetro", prefs.avoidMetro());
		o.addProperty("avoidLightRail", prefs.avoidLightRail());
		o.addProperty("avoidBus", prefs.avoidBus());
		o.addProperty("avoidBoat", prefs.avoidBoat());
		o.addProperty("avoidCableCar", prefs.avoidCableCar());
		o.addProperty("fewerTransfers", prefs.fewerTransfers());
		o.addProperty("allowOffroadWheels", prefs.allowOffroadWheels());
		return o;
	}

	/**
	 * Returns {@code true} when {@code o} was encoded by a peer aware of {@code profile_ex} (P1.3).
	 */
	public static boolean hasExtendedProfile(JsonObject o) {
		return o != null && ((o.has("profile_ex") && o.get("profile_ex").isJsonPrimitive())
				|| (o.has("profileEx") && o.get("profileEx").isJsonPrimitive()));
	}

	public static NavPreferences decodePreferences(JsonObject o) {
		if (o == null) {
			return NavPreferences.defaults();
		}
		// P1.3: Read profile_ex first before legacy profile field!
		String rawProfile = str(o, "profile_ex", "");
		if (rawProfile.isBlank()) {
			rawProfile = str(o, "profileEx", "");
		}
		if (rawProfile.isBlank()) {
			rawProfile = str(o, "profile", "");
		}
		if (rawProfile.isBlank()) {
			rawProfile = str(o, "travelProfile", "");
		}
		if (rawProfile.isBlank()) {
			rawProfile = str(o, "travel_profile", "DRIVE_PLUS_TRANSIT");
		}
		TravelProfile profile = parseEnum(TravelProfile.class, rawProfile, TravelProfile.DRIVE_PLUS_TRANSIT);
		return new NavPreferences(
				profile,
				boolAny(o, false, "avoidHsr", "avoid_hsr"),
				boolAny(o, false, "avoidAirplane", "avoid_airplane", "avoid_air"),
				boolAny(o, false, "avoidMetro", "avoid_metro"),
				boolAny(o, false, "avoidLightRail", "avoid_light_rail", "avoid_tram"),
				boolAny(o, false, "avoidBus", "avoid_bus"),
				boolAny(o, false, "avoidBoat", "avoid_boat", "avoid_ferry"),
				boolAny(o, false, "avoidCableCar", "avoid_cable_car"),
				boolAny(o, false, "fewerTransfers", "fewer_transfers"),
				boolAny(o, false, "allowOffroadWheels", "allow_offroad_wheels")
		);
	}

	private static boolean boolAny(JsonObject o, boolean def, String... keys) {
		for (String k : keys) {
			if (o.has(k) && o.get(k).isJsonPrimitive()) {
				return o.get(k).getAsBoolean();
			}
		}
		return def;
	}

	// ---- Route & Leg Codecs ----

	public static JsonObject encodeRoute(NavRoute route) {
		JsonObject o = new JsonObject();
		o.addProperty("labelZh", route.labelZh());
		o.addProperty("summaryZh", route.summaryZh());
		o.addProperty("totalDistanceM", round1(route.totalDistanceM()));
		o.addProperty("totalDurationSec", round1(route.totalDurationSec()));
		o.addProperty("transferCount", route.transferCount());

		JsonArray legsArr = new JsonArray();
		for (NavLeg leg : route.legs()) {
			legsArr.add(encodeLeg(leg));
		}
		o.add("legs", legsArr);

		JsonArray ptsArr = new JsonArray();
		for (double[] p : route.smoothedMapPoints()) {
			if (p != null && p.length >= 5) {
				JsonArray tuple = new JsonArray();
				tuple.add(round2(p[0]));
				tuple.add(round2(p[1]));
				tuple.add(round2(p[2]));
				tuple.add((int) Math.round(p[3]));
				tuple.add((int) Math.round(p[4]));
				ptsArr.add(tuple);
			}
		}
		o.add("smoothedMapPoints", ptsArr);
		return o;
	}

	public static NavRoute decodeRoute(JsonObject o) {
		List<NavLeg> legs = new ArrayList<>();
		if (o.has("legs") && o.get("legs").isJsonArray()) {
			for (JsonElement el : o.getAsJsonArray("legs")) {
				if (el.isJsonObject()) {
					legs.add(decodeLeg(el.getAsJsonObject()));
				}
			}
		}
		List<double[]> smoothed = new ArrayList<>();
		if (o.has("smoothedMapPoints") && o.get("smoothedMapPoints").isJsonArray()) {
			for (JsonElement el : o.getAsJsonArray("smoothedMapPoints")) {
				if (el.isJsonArray() && el.getAsJsonArray().size() >= 5) {
					JsonArray a = el.getAsJsonArray();
					smoothed.add(new double[]{
							a.get(0).getAsDouble(),
							a.get(1).getAsDouble(),
							a.get(2).getAsDouble(),
							a.get(3).getAsDouble(),
							a.get(4).getAsDouble()
					});
				}
			}
		}
		return new NavRoute(
				str(o, "labelZh", ""),
				str(o, "summaryZh", ""),
				dbl(o, "totalDistanceM", 0.0),
				dbl(o, "totalDurationSec", 0.0),
				integer(o, "transferCount", 0),
				legs,
				smoothed
		);
	}

	public static JsonObject encodeLeg(NavLeg leg) {
		JsonObject o = new JsonObject();
		o.addProperty("kind", leg.kind().name());
		if (leg.transitMode() != null) {
			o.addProperty("transitMode", leg.transitMode().name());
		}
		o.addProperty("routeId", leg.routeId());
		o.addProperty("boardPlatformId", leg.boardPlatformId());
		o.addProperty("alightPlatformId", leg.alightPlatformId());
		o.addProperty("titleZh", leg.titleZh());
		o.addProperty("detailZh", leg.detailZh());
		o.addProperty("colorRgb", leg.colorRgb());
		o.addProperty("distanceM", round1(leg.distanceM()));
		o.addProperty("durationSec", round1(leg.durationSec()));
		o.addProperty("stopCount", leg.stopCount());
		if (leg.entryExit() != null) {
			o.add("entryExit", encodeExit(leg.entryExit()));
		}
		if (leg.alightExit() != null) {
			o.add("alightExit", encodeExit(leg.alightExit()));
		}
		JsonArray stops = new JsonArray();
		for (String st : leg.intermediateStops()) {
			stops.add(st);
		}
		o.add("intermediateStops", stops);

		JsonArray poly = new JsonArray();
		for (double[] pt : leg.polylineXyz()) {
			if (pt != null && pt.length >= 3) {
				JsonArray p = new JsonArray();
				p.add(round2(pt[0]));
				p.add(round2(pt[1]));
				p.add(round2(pt[2]));
				poly.add(p);
			}
		}
		o.add("polylineXyz", poly);

		JsonArray instrs = new JsonArray();
		for (TurnInstruction ti : leg.instructions()) {
			JsonObject io = new JsonObject();
			io.addProperty("pointIndex", ti.pointIndex());
			io.addProperty("x", round2(ti.x()));
			io.addProperty("y", round2(ti.y()));
			io.addProperty("z", round2(ti.z()));
			io.addProperty("action", ti.action().name());
			io.addProperty("roadOrTargetZh", ti.roadOrTargetZh());
			io.addProperty("subHintZh", ti.subHintZh());
			io.addProperty("distFromLegStartM", round1(ti.distFromLegStartM()));
			io.addProperty("headingDeg", round1(ti.headingDeg()));
			instrs.add(io);
		}
		o.add("instructions", instrs);
		return o;
	}

	public static NavLeg decodeLeg(JsonObject o) {
		NavLeg.LegKind kind = parseEnum(NavLeg.LegKind.class, str(o, "kind", "WALK"), NavLeg.LegKind.WALK);
		TransitMode mode = o.has("transitMode") && o.get("transitMode").isJsonPrimitive()
				? parseEnum(TransitMode.class, o.get("transitMode").getAsString(), null)
				: null;
		StationExit entryExit = o.has("entryExit") && o.get("entryExit").isJsonObject()
				? decodeExit(o.getAsJsonObject("entryExit")) : null;
		StationExit alightExit = o.has("alightExit") && o.get("alightExit").isJsonObject()
				? decodeExit(o.getAsJsonObject("alightExit")) : null;

		List<String> stops = new ArrayList<>();
		if (o.has("intermediateStops") && o.get("intermediateStops").isJsonArray()) {
			for (JsonElement el : o.getAsJsonArray("intermediateStops")) {
				if (el.isJsonPrimitive()) stops.add(el.getAsString());
			}
		}
		List<double[]> poly = new ArrayList<>();
		if (o.has("polylineXyz") && o.get("polylineXyz").isJsonArray()) {
			for (JsonElement el : o.getAsJsonArray("polylineXyz")) {
				if (el.isJsonArray() && el.getAsJsonArray().size() >= 3) {
					JsonArray a = el.getAsJsonArray();
					poly.add(new double[]{a.get(0).getAsDouble(), a.get(1).getAsDouble(), a.get(2).getAsDouble()});
				}
			}
		}
		List<TurnInstruction> instrs = new ArrayList<>();
		if (o.has("instructions") && o.get("instructions").isJsonArray()) {
			for (JsonElement el : o.getAsJsonArray("instructions")) {
				if (el.isJsonObject()) {
					JsonObject io = el.getAsJsonObject();
					instrs.add(new TurnInstruction(
							integer(io, "pointIndex", 0),
							dbl(io, "x", 0.0),
							dbl(io, "y", 0.0),
							dbl(io, "z", 0.0),
							parseEnum(TurnAction.class, str(io, "action", "STRAIGHT"), TurnAction.STRAIGHT),
							str(io, "roadOrTargetZh", ""),
							str(io, "subHintZh", ""),
							dbl(io, "distFromLegStartM", 0.0),
							(float) dbl(io, "headingDeg", 0.0)
					));
				}
			}
		}
		return new NavLeg(
				kind, mode,
				lng(o, "routeId", 0L),
				lng(o, "boardPlatformId", 0L),
				lng(o, "alightPlatformId", 0L),
				str(o, "titleZh", ""),
				str(o, "detailZh", ""),
				integer(o, "colorRgb", 0x06B6D4),
				dbl(o, "distanceM", 0.0),
				dbl(o, "durationSec", 0.0),
				integer(o, "stopCount", 0),
				entryExit, alightExit,
				stops, poly, instrs
		);
	}

	private static JsonObject encodeExit(StationExit e) {
		JsonObject o = new JsonObject();
		o.addProperty("id", e.id());
		o.addProperty("stationId", e.stationId());
		o.addProperty("stationNameZh", e.stationNameZh());
		o.addProperty("stationNameEn", e.stationNameEn());
		o.addProperty("exitCode", e.exitCode());
		o.addProperty("x", round2(e.x()));
		o.addProperty("y", round2(e.y()));
		o.addProperty("z", round2(e.z()));
		o.addProperty("snappedNodeId", e.snappedNodeId());
		o.addProperty("snapDistM", round1(e.snapDistM()));
		o.addProperty("fareControl", e.fareControl().name());
		o.addProperty("roadHint", e.roadHint());
		return o;
	}

	private static StationExit decodeExit(JsonObject o) {
		return new StationExit(
				integer(o, "id", 0),
				lng(o, "stationId", 0L),
				str(o, "stationNameZh", ""),
				str(o, "stationNameEn", ""),
				str(o, "exitCode", ""),
				dbl(o, "x", 0.0),
				dbl(o, "y", 0.0),
				dbl(o, "z", 0.0),
				integer(o, "snappedNodeId", -1),
				(float) dbl(o, "snapDistM", 0.0),
				parseEnum(FareControl.class, str(o, "fareControl", "GATELESS"), FareControl.GATELESS),
				str(o, "roadHint", "")
		);
	}

	// ---- Primitive helpers ----

	private static boolean bool(JsonObject o, String k, boolean def) {
		return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsBoolean() : def;
	}

	private static int integer(JsonObject o, String k, int def) {
		return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsInt() : def;
	}

	private static long lng(JsonObject o, String k, long def) {
		return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsLong() : def;
	}

	private static double dbl(JsonObject o, String k, double def) {
		return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsDouble() : def;
	}

	private static String str(JsonObject o, String k, String def) {
		return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : def;
	}

	private static <E extends Enum<E>> E parseEnum(Class<E> cls, String val, E def) {
		if (val == null || val.isBlank()) {
			return def;
		}
		try {
			return Enum.valueOf(cls, val.trim().toUpperCase());
		} catch (IllegalArgumentException e) {
			return def;
		}
	}

	private static double round1(double v) {
		return Math.round(v * 10.0) / 10.0;
	}

	private static double round2(double v) {
		return Math.round(v * 100.0) / 100.0;
	}
}
