package com.aglet.api;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

public record JobSubmissionRequest(
    String workloadType,
    JsonNode parameters,
    List<String> artifactRefs
) {
    private static final Set<String> ALLOWED_FIELDS =
        Set.of("workloadType", "parameters", "artifactRefs");

    public static JobSubmissionRequest parse(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw new IllegalArgumentException("Request body must be a JSON object.");
        }

        Iterator<String> fields = body.fieldNames();
        while (fields.hasNext()) {
            String field = fields.next();
            if (!ALLOWED_FIELDS.contains(field)) {
                throw new IllegalArgumentException("Unknown request field: " + field);
            }
        }

        JsonNode workloadTypeNode = body.get("workloadType");
        if (workloadTypeNode == null || !workloadTypeNode.isTextual()
                || workloadTypeNode.asText().isBlank()) {
            throw new IllegalArgumentException("workloadType must be a non-empty string.");
        }

        JsonNode parameters = body.get("parameters");
        if (parameters == null || !parameters.isObject()) {
            throw new IllegalArgumentException("parameters must be a JSON object.");
        }

        JsonNode artifactRefsNode = body.get("artifactRefs");
        if (artifactRefsNode == null || !artifactRefsNode.isArray()
                || artifactRefsNode.isEmpty()) {
            throw new IllegalArgumentException("artifactRefs must be a non-empty array.");
        }

        List<String> artifactRefs = new ArrayList<>();
        for (JsonNode artifactRef : artifactRefsNode) {
            if (!artifactRef.isTextual() || artifactRef.asText().isBlank()) {
                throw new IllegalArgumentException(
                    "Each artifact reference must be a non-empty string."
                );
            }
            artifactRefs.add(artifactRef.asText());
        }

        return new JobSubmissionRequest(
            workloadTypeNode.asText().trim(),
            parameters.deepCopy(),
            List.copyOf(artifactRefs)
        );
    }
}
