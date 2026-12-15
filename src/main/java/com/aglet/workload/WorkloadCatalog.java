package com.aglet.workload;

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

public final class WorkloadCatalog {
    private final Map<String, WorkloadDescriptor> workloads;

    public WorkloadCatalog(Collection<WorkloadDescriptor> descriptors) {
        Map<String, WorkloadDescriptor> indexed = new LinkedHashMap<>();
        for (WorkloadDescriptor descriptor : descriptors) {
            if (indexed.putIfAbsent(
                    descriptor.workloadType(),
                    descriptor
                ) != null) {
                throw new IllegalArgumentException(
                    "Duplicate workload type: " + descriptor.workloadType()
                );
            }
        }
        workloads = Map.copyOf(indexed);
    }

    public static WorkloadCatalog builtIns() {
        return new WorkloadCatalog(java.util.List.of(
            new WorkloadDescriptor(
                WorkloadTypes.CSV_TRANSACTIONS,
                Set.of("bankStatement", "ledger"),
                Set.of(WorkloadTypes.CSV_RECONCILE_PARTITION)
            ),
            new WorkloadDescriptor(
                WorkloadTypes.DOCUMENT_OCR,
                Set.of("document"),
                Set.of(WorkloadTypes.OCR_DOCUMENT)
            ),
            new WorkloadDescriptor(
                WorkloadTypes.LLM_EXTRACTION,
                Set.of("text"),
                Set.of(WorkloadTypes.LLM_EXTRACT_JSON)
            )
        ));
    }

    public Optional<WorkloadDescriptor> find(String workloadType) {
        return Optional.ofNullable(workloads.get(workloadType));
    }

    public void requirePlannerTypes(Set<String> registeredPlannerTypes) {
        requireExactMatch(
            "planner",
            workloads.keySet(),
            registeredPlannerTypes
        );
    }

    public void requireTaskTypes(Set<String> registeredTaskTypes) {
        Set<String> expectedTaskTypes = new HashSet<>();
        for (WorkloadDescriptor descriptor : workloads.values()) {
            expectedTaskTypes.addAll(descriptor.taskTypes());
        }
        requireExactMatch(
            "worker task handler",
            expectedTaskTypes,
            registeredTaskTypes
        );
    }

    private void requireExactMatch(
        String registrationType,
        Set<String> expected,
        Set<String> actual
    ) {
        if (actual == null) {
            throw new IllegalStateException(
                "Registered " + registrationType + " types must not be null."
            );
        }
        Set<String> missing = new TreeSet<>(expected);
        missing.removeAll(actual);
        Set<String> unexpected = new TreeSet<>(actual);
        unexpected.removeAll(expected);
        if (!missing.isEmpty() || !unexpected.isEmpty()) {
            throw new IllegalStateException(
                "Workload catalog and " + registrationType
                    + " registrations differ; missing=" + missing
                    + ", unexpected=" + unexpected + "."
            );
        }
    }
}
