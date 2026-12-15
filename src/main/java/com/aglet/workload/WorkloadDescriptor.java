package com.aglet.workload;

import java.util.Set;

public record WorkloadDescriptor(
    String workloadType,
    Set<String> requiredArtifactRoles,
    Set<String> taskTypes
) {
    public WorkloadDescriptor {
        if (workloadType == null || workloadType.isBlank()) {
            throw new IllegalArgumentException("workloadType must not be blank.");
        }
        if (requiredArtifactRoles == null
                || requiredArtifactRoles.isEmpty()
                || requiredArtifactRoles.stream().anyMatch(
                    role -> role == null || role.isBlank()
                )) {
            throw new IllegalArgumentException(
                "A workload must declare non-empty artifact roles."
            );
        }
        requiredArtifactRoles = Set.copyOf(requiredArtifactRoles);
        if (taskTypes == null || taskTypes.isEmpty()
                || taskTypes.stream().anyMatch(
                    taskType -> taskType == null || taskType.isBlank()
                )) {
            throw new IllegalArgumentException(
                "A workload must declare non-empty task types."
            );
        }
        taskTypes = Set.copyOf(taskTypes);
    }
}
