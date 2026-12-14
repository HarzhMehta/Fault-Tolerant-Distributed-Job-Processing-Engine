package com.aglet.messaging;

import java.util.UUID;

public record OutboxEvent(
    UUID eventId,
    UUID jobId,
    String eventType,
    String payload
) {
}
