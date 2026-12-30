package ai.frankrail.nav.core;

import java.util.List;

public record NavPlanResult(
        boolean ok,
        String failureReasonZh,
        List<NavRoute> routes
) {
    public NavPlanResult {
        failureReasonZh = failureReasonZh == null ? "" : failureReasonZh;
        routes = routes == null ? List.of() : List.copyOf(routes);
    }

    public static NavPlanResult success(List<NavRoute> routes) {
        return new NavPlanResult(true, "", routes);
    }

    public static NavPlanResult failure(String reasonZh) {
        return new NavPlanResult(false, reasonZh == null ? "暂时无法规划前往目的地的路线" : reasonZh, List.of());
    }
}
