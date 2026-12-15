package com.aglet.workload;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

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
                java.util.Set.of("bankStatement", "ledger")
            ),
            new WorkloadDescriptor(
                WorkloadTypes.DOCUMENT_OCR,
                java.util.Set.of("document")
            )
        ));
    }

    public Optional<WorkloadDescriptor> find(String workloadType) {
        return Optional.ofNullable(workloads.get(workloadType));
    }
}
