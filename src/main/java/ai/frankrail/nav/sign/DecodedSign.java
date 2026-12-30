package ai.frankrail.nav.sign;

import java.util.Collections;
import java.util.List;

/**
 * Decoded navigation metadata extracted from an in-world sign or transit display block.
 */
public record DecodedSign(
		SignFamily family,
		String blockId,
		int x,
		int y,
		int z,
		List<String> lines,
		String primaryLabel,
		String roadName,
		String stationName,
		List<String> exitCodes,
		List<Long> stationIds,
		List<Long> platformIds,
		List<Integer> lineColors,
		boolean meaningful
) {
	public enum SignFamily {
		VANILLA_SIGN,
		VANILLA_HANGING_SIGN,
		CLICKSIGNS_ROAD,
		MTRSIGNAGE_EXIT_BOARD,
		MTR_RAILWAY_SIGN,
		MTR_ROUTE_SIGN,
		MTR_DESTINATION_SIGN,
		MTR_STATION_NAME,
		JSBLOCK_DISPLAY
	}

	public DecodedSign {
		blockId = blockId == null ? "" : blockId;
		lines = lines == null ? List.of() : List.copyOf(lines);
		primaryLabel = primaryLabel == null ? "" : primaryLabel;
		roadName = roadName == null ? "" : roadName;
		stationName = stationName == null ? "" : stationName;
		exitCodes = exitCodes == null ? List.of() : Collections.unmodifiableList(List.copyOf(exitCodes));
		stationIds = stationIds == null ? List.of() : List.copyOf(stationIds);
		platformIds = platformIds == null ? List.of() : List.copyOf(platformIds);
		lineColors = lineColors == null ? List.of() : List.copyOf(lineColors);
	}

	/**
	 * Best human-readable query string for resolving this sign in the navigation search index.
	 */
	public String bestSearchQuery() {
		if (!stationName.isEmpty() && !exitCodes.isEmpty()) {
			return stationName + " " + exitCodes.get(0);
		}
		if (!stationName.isEmpty()) {
			return stationName;
		}
		if (!roadName.isEmpty()) {
			return roadName;
		}
		return primaryLabel;
	}

	/**
	 * Natural player-facing display label for chat and navigation cards.
	 */
	public String displayTitle() {
		if (!stationName.isEmpty() && !exitCodes.isEmpty()) {
			String code = exitCodes.get(0);
			String suffix = code.endsWith("口") || "MAIN".equalsIgnoreCase(code) ? "" : "口";
			if (!roadName.isEmpty()) {
				return stationName + " " + code + suffix + "（" + roadName + "）";
			}
			return stationName + " " + code + suffix;
		}
		if (!roadName.isEmpty()) {
			return roadName;
		}
		if (!stationName.isEmpty()) {
			return stationName;
		}
		return primaryLabel;
	}
}
