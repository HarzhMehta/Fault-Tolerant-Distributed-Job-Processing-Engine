package com.aglet.workload;

import java.util.Set;

public record WorkloadDescriptor(
    String workloadType,
    Set<String> requiredArtifactRoles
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
    }
}
