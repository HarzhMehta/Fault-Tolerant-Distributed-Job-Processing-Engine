package com.aglet.planner;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlannerRegistryTest {
    @Test
    void findsPlannerByWorkloadType() {
        WorkloadPlanner planner = planner("example");
        PlannerRegistry registry = new PlannerRegistry(List.of(planner));

        assertEquals(planner, registry.find("example").orElseThrow());
        assertTrue(registry.find("unknown").isEmpty());
        assertEquals(Set.of("example"), registry.workloadTypes());
    }

    @Test
    void rejectsDuplicatePlannerWorkloadTypes() {
        assertThrows(
            IllegalArgumentException.class,
            () -> new PlannerRegistry(List.of(
                planner("example"),
                planner("example")
            ))
        );
    }

    private WorkloadPlanner planner(String type) {
        return new WorkloadPlanner() {
            @Override
            public String workloadType() {
                return type;
            }

            @Override
            public void handle(String payload) throws SQLException { }
        };
    }
}
