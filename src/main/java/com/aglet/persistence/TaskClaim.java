package com.aglet.persistence;

import java.time.Instant;
import java.util.UUID;

public record TaskClaim(
    UUID jobId,
    UUID taskId,
    UUID workerId,
    UUID attemptId,
    int attemptNumber,
    int dispatchGeneration,
    long fencingToken,
    long coordinatorEpoch,
    Instant leaseExpiresAt,
    String taskType,
    String parametersJson,
    String inputArtifactRefsJson
) { }
