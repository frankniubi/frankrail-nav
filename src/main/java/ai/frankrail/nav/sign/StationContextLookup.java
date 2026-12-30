package ai.frankrail.nav.sign;

import java.util.Optional;

/**
 * Abstraction for resolving MTR station/platform IDs and enclosing stations
 * when decoding sign NBT blocks. Allows headless unit testing without a live MTR simulator.
 */
public interface StationContextLookup {

	StationContextLookup EMPTY = new StationContextLookup() {
		@Override
		public Optional<StationInfo> findEnclosingStation(int x, int y, int z) {
			return Optional.empty();
		}

		@Override
		public Optional<StationInfo> findStationById(long stationId) {
			return Optional.empty();
		}

		@Override
		public Optional<PlatformInfo> findPlatformById(long platformId) {
			return Optional.empty();
		}
	};

	record StationInfo(long stationId, String nameZh, String nameEn, double x, double y, double z) {
		public String primaryName() {
			return (nameZh != null && !nameZh.isEmpty()) ? nameZh : (nameEn == null ? "" : nameEn);
		}
	}

	record PlatformInfo(long platformId, String platformName, long stationId, String stationNameZh,
	                    String routeSummaryZh, double x, double y, double z) {
	}

	Optional<StationInfo> findEnclosingStation(int x, int y, int z);

	Optional<StationInfo> findStationById(long stationId);

	Optional<PlatformInfo> findPlatformById(long platformId);
}
