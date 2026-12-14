package com.aglet.worker;

import java.util.UUID;

public record TaskAssignment(
    UUID eventId,
    UUID jobId,
    UUID taskId,
    String taskType,
    int dispatchGeneration
) { }
