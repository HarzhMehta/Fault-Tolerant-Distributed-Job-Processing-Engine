package com.aglet.persistence;

import java.util.UUID;

public record PlannedTask(
    UUID taskId,
    UUID assignmentEventId,
    String taskKey,
    String taskType,
    String parametersJson,
    String inputArtifactRefsJson,
    String assignmentPayloadJson,
    int maxAttempts
) { }
