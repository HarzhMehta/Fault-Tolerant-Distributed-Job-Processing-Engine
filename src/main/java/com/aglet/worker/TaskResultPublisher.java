package com.aglet.worker;

import com.aglet.messaging.OutboxEvent;
import com.aglet.messaging.RabbitMqPublisher;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.aglet.persistence.TaskClaim;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeoutException;

public final class TaskResultPublisher implements AutoCloseable {
    private static final String EVENT_TYPE = "TASK_RESULT_REPORTED";

    private final RabbitMqPublisher publisher = new RabbitMqPublisher();
    private final ObjectMapper objectMapper = new ObjectMapper();

    public synchronized void publishSuccess(
        TaskClaim claim,
        Map<String, Integer> counts,
        List<String> outputArtifactRefs
    ) throws IOException, InterruptedException, TimeoutException {
        ObjectNode resultPayload = objectMapper.createObjectNode();
        counts.forEach(resultPayload::put);
        publish(
            claim,
            true,
            false,
            resultPayload,
            outputArtifactRefs,
            null,
            null
        );
    }

    public synchronized void publishFailure(
        TaskClaim claim,
        String errorCode,
        String errorMessage,
        boolean retryable
    ) throws IOException, InterruptedException, TimeoutException {
        publish(
            claim,
            false,
            retryable,
            objectMapper.createObjectNode(),
            List.of(),
            errorCode,
            errorMessage
        );
    }

    @Override
    public void close() throws IOException, TimeoutException {
        publisher.close();
    }

    private void publish(
        TaskClaim claim,
        boolean success,
        boolean retryable,
        ObjectNode resultPayload,
        List<String> outputArtifactRefs,
        String errorCode,
        String errorMessage
    ) throws IOException, InterruptedException, TimeoutException {
        UUID eventId = UUID.randomUUID();
        ObjectNode event = objectMapper.createObjectNode();
        event.put("eventId", eventId.toString());
        event.put("eventType", EVENT_TYPE);
        event.put("jobId", claim.jobId().toString());
        event.put("taskId", claim.taskId().toString());
        event.put("workerId", claim.workerId().toString());
        event.put("attemptId", claim.attemptId().toString());
        event.put("fencingToken", claim.fencingToken());
        event.put("success", success);
        event.put("retryable", retryable);
        event.set("resultPayload", resultPayload);
        ArrayNode refs = event.putArray("outputArtifactRefs");
        outputArtifactRefs.forEach(refs::add);
        if (!success) {
            event.put("errorCode", errorCode);
            event.put("errorMessage", errorMessage);
        }
        publisher.publish(new OutboxEvent(
            eventId,
            claim.jobId(),
            EVENT_TYPE,
            objectMapper.writeValueAsString(event)
        ));
    }
}
