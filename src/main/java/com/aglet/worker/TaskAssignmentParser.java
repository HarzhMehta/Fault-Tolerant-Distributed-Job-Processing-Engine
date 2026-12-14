package com.aglet.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.Iterator;
import java.util.Set;
import java.util.UUID;

public final class TaskAssignmentParser {
    private static final Set<String> ALLOWED_FIELDS = Set.of(
        "eventId",
        "eventType",
        "jobId",
        "taskId",
        "taskType",
        "dispatchGeneration",
        "parameters",
        "inputArtifactRefs"
    );
    private static final Set<String> ARTIFACT_FIELDS = Set.of(
        "role",
        "artifactRef"
    );

    private final ObjectMapper objectMapper = new ObjectMapper();

    public TaskAssignment parse(byte[] body) {
        JsonNode event;
        try {
            event = objectMapper.readTree(body);
        } catch (IOException e) {
            throw new InvalidTaskAssignmentException(
                "Assignment message is not valid JSON.",
                e
            );
        }
        if (event == null || !event.isObject()) {
            throw new InvalidTaskAssignmentException(
                "Assignment message must be a JSON object."
            );
        }
        requireOnlyFields(event, ALLOWED_FIELDS);
        if (!"TASK_ASSIGNMENT_REQUESTED".equals(requiredText(event, "eventType"))) {
            throw new InvalidTaskAssignmentException(
                "Unsupported assignment event type."
            );
        }
        JsonNode parameters = event.get("parameters");
        if (parameters == null || !parameters.isObject()) {
            throw new InvalidTaskAssignmentException(
                "Assignment parameters must be an object."
            );
        }
        JsonNode artifactRefs = event.get("inputArtifactRefs");
        if (artifactRefs == null || !artifactRefs.isArray()) {
            throw new InvalidTaskAssignmentException(
                "inputArtifactRefs must be an array."
            );
        }
        for (JsonNode artifactRef : artifactRefs) {
            requireOnlyFields(artifactRef, ARTIFACT_FIELDS);
            requiredText(artifactRef, "role");
            requiredText(artifactRef, "artifactRef");
        }

        JsonNode generation = event.get("dispatchGeneration");
        if (generation == null || !generation.isIntegralNumber()
                || !generation.canConvertToInt() || generation.intValue() < 1) {
            throw new InvalidTaskAssignmentException(
                "dispatchGeneration must be a positive integer."
            );
        }
        return new TaskAssignment(
            requiredUuid(event, "eventId"),
            requiredUuid(event, "jobId"),
            requiredUuid(event, "taskId"),
            requiredText(event, "taskType"),
            generation.intValue()
        );
    }

    private void requireOnlyFields(JsonNode node, Set<String> allowedFields) {
        if (node == null || !node.isObject()) {
            throw new InvalidTaskAssignmentException(
                "Assignment fields must be JSON objects."
            );
        }
        Iterator<String> fields = node.fieldNames();
        while (fields.hasNext()) {
            String field = fields.next();
            if (!allowedFields.contains(field)) {
                throw new InvalidTaskAssignmentException(
                    "Unknown assignment field: " + field
                );
            }
        }
    }

    private String requiredText(JsonNode event, String field) {
        JsonNode value = event.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new InvalidTaskAssignmentException(
                field + " must be a non-empty string."
            );
        }
        return value.asText().trim();
    }

    private UUID requiredUuid(JsonNode event, String field) {
        try {
            return UUID.fromString(requiredText(event, field));
        } catch (IllegalArgumentException e) {
            throw new InvalidTaskAssignmentException(
                field + " must be a valid UUID.",
                e
            );
        }
    }

    public static final class InvalidTaskAssignmentException
        extends RuntimeException {
        public InvalidTaskAssignmentException(String message) {
            super(message);
        }

        public InvalidTaskAssignmentException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
