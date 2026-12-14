package com.aglet.api;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

public record JobSubmissionRequest(
    String workloadType,
    JsonNode parameters,
    Map<String, String> artifactRefs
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
        if (artifactRefsNode == null || !artifactRefsNode.isObject()
                || artifactRefsNode.isEmpty()) {
            throw new IllegalArgumentException(
                "artifactRefs must be a non-empty object keyed by input role."
            );
        }

        Map<String, String> artifactRefs = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> artifactFields =
            artifactRefsNode.fields();
        while (artifactFields.hasNext()) {
            Map.Entry<String, JsonNode> entry = artifactFields.next();
            if (entry.getKey().isBlank() || !entry.getValue().isTextual()
                    || entry.getValue().asText().isBlank()) {
                throw new IllegalArgumentException(
                    "Each artifact role and reference must be non-empty strings."
                );
            }
            artifactRefs.put(entry.getKey(), entry.getValue().asText().trim());
        }

        return new JobSubmissionRequest(
            workloadTypeNode.asText().trim(),
            parameters.deepCopy(),
            Map.copyOf(artifactRefs)
        );
    }
}
