package com.aglet.persistence;

import java.util.UUID;

public record TaskResult(
    UUID eventId,
    UUID jobId,
    UUID taskId,
    UUID workerId,
    UUID attemptId,
    long fencingToken,
    boolean success,
    boolean retryable,
    String resultPayloadJson,
    String outputArtifactRefsJson,
    String errorCode,
    String errorMessage
) { }
