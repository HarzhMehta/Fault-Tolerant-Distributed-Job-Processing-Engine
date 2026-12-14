package com.aglet.persistence;

import java.time.Instant;
import java.util.UUID;

public record JobSummary(
    UUID jobId,
    String workloadType,
    String status,
    Instant createdAt,
    String failureReason
) {
}
