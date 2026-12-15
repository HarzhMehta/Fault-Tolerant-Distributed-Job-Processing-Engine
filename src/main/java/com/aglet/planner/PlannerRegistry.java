package com.aglet.planner;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public final class PlannerRegistry {
    private final Map<String, WorkloadPlanner> planners;

    public PlannerRegistry(Collection<? extends WorkloadPlanner> planners) {
        Map<String, WorkloadPlanner> indexed = new LinkedHashMap<>();
        for (WorkloadPlanner planner : planners) {
            String workloadType = planner.workloadType();
            if (workloadType == null || workloadType.isBlank()) {
                throw new IllegalArgumentException(
                    "Planner workloadType must not be blank."
                );
            }
            if (indexed.putIfAbsent(workloadType, planner) != null) {
                throw new IllegalArgumentException(
                    "Duplicate planner for workload type: " + workloadType
                );
            }
        }
        this.planners = Map.copyOf(indexed);
    }

    public Optional<WorkloadPlanner> find(String workloadType) {
        return Optional.ofNullable(planners.get(workloadType));
    }

    public Set<String> workloadTypes() {
        return planners.keySet();
    }
}
