package ai.frankrail.nav.core;

import javax.annotation.Nullable;

/**
 * Immutable locked boarding-station &amp; transit-leg state (P1.2).
 *
 * <p>Persisted on {@link NavSession} for the active transit stretch so:
 * <ul>
 *   <li>Off-route replanning before boarding replaces ONLY the road/walk access leg to the
 *       same locked boarding station (never switching stations).</li>
 *   <li>Missing a train at the locked station advances strictly to the next departure for the
 *       same route &amp; platform (or reports no remaining service without silently switching).</li>
 * </ul>
 */
public record LockedTransitLeg(
        long boardStationId,
        String boardStationName,
        long boardPlatformId,
        long routeId,
        String routeName,
        long alightStationId,
        String alightStationName,
        StationExit entryExit,
        int legIndex,
        int missedCount,
        boolean noRemainingService,
        String boardPlatformName,
        double boardPlatformX,
        double boardPlatformY,
        double boardPlatformZ,
        String terminusNameZh,
        long alightPlatformId,
        String alightPlatformName
) {
    public LockedTransitLeg {
        boardStationName = boardStationName == null ? "" : boardStationName;
        routeName = routeName == null ? "" : routeName;
        alightStationName = alightStationName == null ? "" : alightStationName;
        missedCount = Math.max(0, missedCount);
        boardPlatformName = boardPlatformName == null ? "" : boardPlatformName.trim();
        terminusNameZh = terminusNameZh == null ? "" : terminusNameZh.trim();
        alightPlatformName = alightPlatformName == null ? "" : alightPlatformName.trim();
    }

    /** Backward-compatible 11-argument constructor. */
    public LockedTransitLeg(
            long boardStationId,
            String boardStationName,
            long boardPlatformId,
            long routeId,
            String routeName,
            long alightStationId,
            String alightStationName,
            StationExit entryExit,
            int legIndex,
            int missedCount,
            boolean noRemainingService
    ) {
        this(
                boardStationId, boardStationName, boardPlatformId,
                routeId, routeName, alightStationId, alightStationName,
                entryExit, legIndex, missedCount, noRemainingService,
                "", Double.NaN, Double.NaN, Double.NaN, "", 0L, ""
        );
    }

    public static LockedTransitLeg fromLeg(NavLeg leg, int legIndex) {
        return fromLeg(leg, legIndex, null);
    }

    public static LockedTransitLeg fromLeg(NavLeg leg, int legIndex, @Nullable NavGraph graph) {
        if (leg == null || leg.kind() != NavLeg.LegKind.TRANSIT) {
            return null;
        }
        StationExit entry = leg.entryExit();
        StationExit alight = leg.alightExit();
        long boardStId = entry != null ? entry.stationId() : 0L;
        String boardStName = entry != null ? entry.stationNameZh() : "";
        long alightStId = alight != null ? alight.stationId() : 0L;
        String alightStName = alight != null ? alight.stationNameZh() : "";
        String rName = NavTextFormatter.stripTransitTitlePrefix(leg.titleZh());

        String bPlatName = leg.boardPlatformName();
        double bx = leg.boardPlatformX();
        double by = leg.boardPlatformY();
        double bz = leg.boardPlatformZ();
        String terminus = leg.terminusNameZh();
        String aPlatName = leg.alightPlatformName();

        if (graph != null) {
            if (leg.boardPlatformId() != 0L) {
                TransitStop bStop = graph.transitPlatformById(leg.boardPlatformId());
                if (bStop != null) {
                    if (bPlatName.isEmpty()) bPlatName = bStop.platformName();
                    if (!Double.isFinite(bx) || !Double.isFinite(by) || !Double.isFinite(bz)) {
                        bx = bStop.x();
                        by = bStop.y();
                        bz = bStop.z();
                    }
                    if (boardStId == 0L) boardStId = bStop.stationId();
                    if (boardStName.isEmpty()) boardStName = bStop.stationNameZh();
                }
            }
            if (leg.alightPlatformId() != 0L) {
                TransitStop aStop = graph.transitPlatformById(leg.alightPlatformId());
                if (aStop != null) {
                    if (aPlatName.isEmpty()) aPlatName = aStop.platformName();
                    if (alightStId == 0L) alightStId = aStop.stationId();
                    if (alightStName.isEmpty()) alightStName = aStop.stationNameZh();
                }
            }
            if (terminus.isEmpty() && leg.routeId() != 0L) {
                TransitRoute rt = graph.transitRouteById(leg.routeId());
                if (rt != null) {
                    int bIdx = 0;
                    for (int i = 0; i < rt.stops().size(); i++) {
                        if (rt.stops().get(i).platformId() == leg.boardPlatformId()) {
                            bIdx = i;
                            break;
                        }
                    }
                    terminus = rt.terminusNameZh(bIdx);
                }
            }
        }
        if ((!Double.isFinite(bx) || !Double.isFinite(by) || !Double.isFinite(bz))
                && !leg.polylineXyz().isEmpty() && leg.polylineXyz().get(0).length >= 3) {
            double[] p0 = leg.polylineXyz().get(0);
            bx = p0[0];
            by = p0[1];
            bz = p0[2];
        }

        return new LockedTransitLeg(
                boardStId,
                boardStName,
                leg.boardPlatformId(),
                leg.routeId(),
                rName,
                alightStId,
                alightStName,
                entry,
                legIndex,
                0,
                false,
                bPlatName,
                bx, by, bz,
                terminus,
                leg.alightPlatformId(),
                aPlatName
        );
    }

    public LockedTransitLeg withMissedCount(int newMissedCount) {
        return new LockedTransitLeg(
                boardStationId, boardStationName, boardPlatformId,
                routeId, routeName, alightStationId, alightStationName,
                entryExit, legIndex, Math.max(0, newMissedCount), false,
                boardPlatformName, boardPlatformX, boardPlatformY, boardPlatformZ,
                terminusNameZh, alightPlatformId, alightPlatformName
        );
    }

    public LockedTransitLeg withNoRemainingService(boolean noService) {
        return new LockedTransitLeg(
                boardStationId, boardStationName, boardPlatformId,
                routeId, routeName, alightStationId, alightStationName,
                entryExit, legIndex, missedCount, noService,
                boardPlatformName, boardPlatformX, boardPlatformY, boardPlatformZ,
                terminusNameZh, alightPlatformId, alightPlatformName
        );
    }
}
