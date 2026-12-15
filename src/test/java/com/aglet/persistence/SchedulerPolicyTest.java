package com.aglet.persistence;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SchedulerPolicyTest {
    @Test
    void defaultsToPriorityWhenUnset() {
        assertEquals(SchedulerPolicy.PRIORITY, SchedulerPolicy.parse(null));
        assertEquals(SchedulerPolicy.PRIORITY, SchedulerPolicy.parse("  "));
    }

    @Test
    void parsesPolicyNamesWithoutCaseSensitivity() {
        assertEquals(SchedulerPolicy.FIFO, SchedulerPolicy.parse("fifo"));
        assertEquals(
            SchedulerPolicy.FAIR_SHARE,
            SchedulerPolicy.parse(" fair_share ")
        );
    }

    @Test
    void rejectsUnknownPoliciesWithSupportedValues() {
        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> SchedulerPolicy.parse("random")
        );

        assertTrue(exception.getMessage().contains("FIFO, PRIORITY, FAIR_SHARE"));
    }
}
