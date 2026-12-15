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
    }

    @Test
    void builtInsDeclareDocumentOcrInputRole() {
        WorkloadDescriptor workload = WorkloadCatalog.builtIns()
            .find(WorkloadTypes.DOCUMENT_OCR)
            .orElseThrow();

        assertEquals(Set.of("document"), workload.requiredArtifactRoles());
    }

    @Test
    void rejectsDuplicateWorkloadTypes() {
        WorkloadDescriptor descriptor = new WorkloadDescriptor(
            "csv-transactions",
            Set.of("bankStatement", "ledger")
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
            new WorkloadDescriptor("example", roles);
        roles.add("unexpected");

        assertTrue(descriptor.requiredArtifactRoles().contains("input"));
        assertEquals(1, descriptor.requiredArtifactRoles().size());
    }
}
