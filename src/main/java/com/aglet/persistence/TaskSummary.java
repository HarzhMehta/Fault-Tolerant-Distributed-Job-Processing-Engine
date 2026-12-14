package com.aglet.persistence;

import java.util.UUID;

public record TaskSummary(
    UUID taskId,
    String taskType,
    String status,
    int attemptCount,
    int maxAttempts,
    String resultPayloadJson,
    String outputArtifactRefsJson,
    String failureReason
) { }
