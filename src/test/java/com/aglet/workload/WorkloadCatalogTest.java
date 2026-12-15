package com.aglet.workload;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkloadCatalogTest {
    @Test
    void builtInsDeclareCsvInputRoles() {
        WorkloadDescriptor workload = WorkloadCatalog.builtIns()
            .find(WorkloadTypes.CSV_TRANSACTIONS)
            .orElseThrow();

        assertEquals(
            Set.of("bankStatement", "ledger"),
            workload.requiredArtifactRoles()
        );
        assertEquals(
            Set.of(WorkloadTypes.CSV_RECONCILE_PARTITION),
            workload.taskTypes()
        );
    }

    @Test
    void builtInsDeclareDocumentOcrInputRole() {
        WorkloadDescriptor workload = WorkloadCatalog.builtIns()
            .find(WorkloadTypes.DOCUMENT_OCR)
            .orElseThrow();

        assertEquals(Set.of("document"), workload.requiredArtifactRoles());
        assertEquals(Set.of(WorkloadTypes.OCR_DOCUMENT), workload.taskTypes());
    }

    @Test
    void builtInsDeclareLlmTextInputRole() {
        WorkloadDescriptor workload = WorkloadCatalog.builtIns()
            .find(WorkloadTypes.LLM_EXTRACTION)
            .orElseThrow();

        assertEquals(Set.of("text"), workload.requiredArtifactRoles());
        assertEquals(Set.of(WorkloadTypes.LLM_EXTRACT_JSON), workload.taskTypes());
    }

    @Test
    void rejectsPlannerAndWorkerRegistrationsThatDriftFromCatalog() {
        WorkloadCatalog catalog = WorkloadCatalog.builtIns();

        assertThrows(
            IllegalStateException.class,
            () -> catalog.requirePlannerTypes(Set.of(WorkloadTypes.CSV_TRANSACTIONS))
        );
        assertThrows(
            IllegalStateException.class,
            () -> catalog.requireTaskTypes(
                Set.of(WorkloadTypes.CSV_RECONCILE_PARTITION)
            )
        );
        catalog.requirePlannerTypes(Set.of(
            WorkloadTypes.CSV_TRANSACTIONS,
            WorkloadTypes.DOCUMENT_OCR,
            WorkloadTypes.LLM_EXTRACTION
        ));
        catalog.requireTaskTypes(Set.of(
            WorkloadTypes.CSV_RECONCILE_PARTITION,
            WorkloadTypes.OCR_DOCUMENT,
            WorkloadTypes.LLM_EXTRACT_JSON
        ));
    }

    @Test
    void rejectsDuplicateWorkloadTypes() {
        WorkloadDescriptor descriptor = new WorkloadDescriptor(
            "csv-transactions",
            Set.of("bankStatement", "ledger"),
            Set.of("csv-task")
        );

        assertThrows(
            IllegalArgumentException.class,
            () -> new WorkloadCatalog(List.of(descriptor, descriptor))
        );
    }

    @Test
    void descriptorCopiesItsArtifactRoles() {
        var roles = new java.util.HashSet<>(Set.of("input"));
        WorkloadDescriptor descriptor =
            new WorkloadDescriptor("example", roles, Set.of("example-task"));
        roles.add("unexpected");

        assertTrue(descriptor.requiredArtifactRoles().contains("input"));
        assertEquals(1, descriptor.requiredArtifactRoles().size());
    }
}
