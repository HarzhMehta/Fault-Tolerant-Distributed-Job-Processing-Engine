package com.aglet.persistence;

import java.util.Locale;

public enum SchedulerPolicy {
    FIFO("task.created_at, task.id"),
    PRIORITY("task.priority DESC, task.created_at, task.id"),
    FAIR_SHARE(null);

    private final String orderByClause;

    SchedulerPolicy(String orderByClause) {
        this.orderByClause = orderByClause;
    }

    public String orderByClause() {
        if (orderByClause == null) {
            throw new IllegalStateException(
                "FAIR_SHARE uses a per-job ranked query."
            );
        }
        return orderByClause;
    }

    public static SchedulerPolicy parse(String value) {
        if (value == null || value.isBlank()) {
            return PRIORITY;
        }

        try {
            return valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException(
                "Unsupported AGLET_SCHEDULER_POLICY '" + value
                    + "'. Supported values: FIFO, PRIORITY, FAIR_SHARE.",
                exception
            );
        }
    }
}
