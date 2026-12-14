package com.aglet.messaging;

import com.aglet.persistence.TaskResult;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.Iterator;
import java.util.Set;
import java.util.UUID;

public final class TaskResultParser {
    private static final Set<String> ALLOWED_FIELDS = Set.of(
        "eventId",
        "eventType",
        "jobId",
        "taskId",
        "workerId",
        "attemptId",
        "fencingToken",
        "success",
        "retryable",
        "resultPayload",
        "outputArtifactRefs",
        "errorCode",
        "errorMessage"
    );

    private final ObjectMapper objectMapper = new ObjectMapper();

    public TaskResult parse(byte[] body) {
        JsonNode event;
        try {
            event = objectMapper.readTree(body);
        } catch (IOException e) {
            throw new InvalidTaskResultException("Result message is not valid JSON.", e);
        }
        if (event == null || !event.isObject()) {
            throw new InvalidTaskResultException("Result message must be a JSON object.");
        }

        Iterator<String> fields = event.fieldNames();
        while (fields.hasNext()) {
            String field = fields.next();
            if (!ALLOWED_FIELDS.contains(field)) {
                throw new InvalidTaskResultException(
                    "Unknown result message field: " + field
                );
            }
        }
        if (!"TASK_RESULT_REPORTED".equals(requiredText(event, "eventType"))) {
            throw new InvalidTaskResultException("Unsupported result event type.");
        }

        boolean success = requiredBoolean(event, "success");
        boolean retryable = requiredBoolean(event, "retryable");
        if (success && retryable) {
            throw new InvalidTaskResultException(
                "A successful result cannot be retryable."
            );
        }
        JsonNode resultPayload = event.get("resultPayload");
        if (resultPayload == null || !resultPayload.isObject()) {
            throw new InvalidTaskResultException(
                "resultPayload must be a JSON object."
            );
        }
        JsonNode outputArtifactRefs = event.get("outputArtifactRefs");
        if (outputArtifactRefs == null || !outputArtifactRefs.isArray()) {
            throw new InvalidTaskResultException(
                "outputArtifactRefs must be an array."
            );
        }
        for (JsonNode artifactRef : outputArtifactRefs) {
            if (!artifactRef.isTextual() || artifactRef.asText().isBlank()) {
                throw new InvalidTaskResultException(
                    "Each output artifact reference must be a non-empty string."
                );
            }
        }

        String errorCode = optionalText(event, "errorCode");
        String errorMessage = optionalText(event, "errorMessage");
        if (!success && (errorCode == null || errorMessage == null)) {
            throw new InvalidTaskResultException(
                "Failed results require errorCode and errorMessage."
            );
        }
        try {
            return new TaskResult(
                requiredUuid(event, "eventId"),
                requiredUuid(event, "jobId"),
                requiredUuid(event, "taskId"),
                requiredUuid(event, "workerId"),
                requiredUuid(event, "attemptId"),
                requiredPositiveLong(event, "fencingToken"),
                success,
                retryable,
                objectMapper.writeValueAsString(resultPayload),
                objectMapper.writeValueAsString(outputArtifactRefs),
                errorCode,
                errorMessage
            );
        } catch (JsonProcessingException e) {
            throw new InvalidTaskResultException(
                "Could not serialize result payload.",
                e
            );
        }
    }

    private UUID requiredUuid(JsonNode event, String field) {
        try {
            return UUID.fromString(requiredText(event, field));
        } catch (IllegalArgumentException e) {
            throw new InvalidTaskResultException(
                field + " must be a valid UUID.",
                e
            );
        }
    }

    private String requiredText(JsonNode event, String field) {
        JsonNode value = event.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new InvalidTaskResultException(
                field + " must be a non-empty string."
            );
        }
        return value.asText().trim();
    }

    private String optionalText(JsonNode event, String field) {
        JsonNode value = event.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isTextual() || value.asText().isBlank()) {
            throw new InvalidTaskResultException(
                field + " must be a non-empty string when provided."
            );
        }
        return value.asText().trim();
    }

    private boolean requiredBoolean(JsonNode event, String field) {
        JsonNode value = event.get(field);
        if (value == null || !value.isBoolean()) {
            throw new InvalidTaskResultException(field + " must be a boolean.");
        }
        return value.booleanValue();
    }

    private long requiredPositiveLong(JsonNode event, String field) {
        JsonNode value = event.get(field);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong()
                || value.longValue() < 1) {
            throw new InvalidTaskResultException(
                field + " must be a positive integer."
            );
        }
        return value.longValue();
    }

    public static final class InvalidTaskResultException extends RuntimeException {
        public InvalidTaskResultException(String message) {
            super(message);
        }

        public InvalidTaskResultException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
