package com.aglet.planner;

import com.aglet.persistence.JobRepository;
import com.aglet.persistence.PlannedTask;
import com.aglet.workload.WorkloadTypes;
import com.aglet.workload.ocr.OcrLanguage;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.bson.types.ObjectId;

import java.sql.SQLException;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class OcrPlanner implements WorkloadPlanner {
    private static final Logger LOGGER =
        Logger.getLogger(OcrPlanner.class.getName());
    private static final int MAX_ATTEMPTS = 3;
    private static final Set<String> ALLOWED_PARAMETERS = Set.of("language");

    private final JobRepository jobRepository;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public OcrPlanner(JobRepository jobRepository) {
        this.jobRepository = jobRepository;
    }

    @Override
    public String workloadType() {
        return WorkloadTypes.DOCUMENT_OCR;
    }

    @Override
    public void handle(String payload) throws SQLException {
        JsonNode event;
        try {
            event = objectMapper.readTree(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(
                "Planning event is not valid JSON.",
                e
            );
        }

        UUID jobId = requiredUuid(event, "jobId");
        requiredUuid(event, "eventId");
        if (!jobRepository.isPlanning(jobId)) {
            return;
        }

        try {
            List<PlannedTask> tasks = plan(jobId, event);
            boolean committed = jobRepository.persistTaskPlan(jobId, tasks);
            if (!committed) {
                LOGGER.log(
                    Level.INFO,
                    "Skipping OCR planning for job {0}; job state already changed.",
                    jobId
                );
            }
        } catch (IllegalArgumentException e) {
            boolean markedFailed = jobRepository.markPlanningFailed(
                jobId,
                boundedFailureReason(e.getMessage())
            );
            LOGGER.log(
                Level.WARNING,
                "OCR planning failed for job " + jobId
                    + (markedFailed ? "; job marked PLANNING_FAILED." : "; job state already changed."),
                e
            );
        }
    }

    List<PlannedTask> plan(UUID jobId, JsonNode event) {
        if (!WorkloadTypes.DOCUMENT_OCR.equals(
                requiredText(event, "workloadType")
            )) {
            throw new IllegalArgumentException("Unsupported workload type.");
        }

        JsonNode parameters = event.get("parameters");
        if (parameters == null || !parameters.isObject()) {
            throw new IllegalArgumentException("parameters must be an object.");
        }
        Iterator<String> parameterNames = parameters.fieldNames();
        while (parameterNames.hasNext()) {
            String name = parameterNames.next();
            if (!ALLOWED_PARAMETERS.contains(name)) {
                throw new IllegalArgumentException(
                    "Unsupported OCR parameter: " + name
                );
            }
        }
        JsonNode languageNode = parameters.get("language");
        String language = OcrLanguage.DEFAULT;
        if (languageNode != null) {
            if (!languageNode.isTextual()) {
                throw new IllegalArgumentException("language must be a string.");
            }
            language = OcrLanguage.validate(languageNode.asText().trim());
        }
        Map<String, String> refs = parseArtifactRefs(event.get("artifactRefs"));

        UUID taskId = UUID.randomUUID();
        UUID taskEventId = UUID.randomUUID();
        ObjectNode taskParameters = objectMapper.createObjectNode();
        taskParameters.put("language", language);

        ArrayNode inputRefs = objectMapper.createArrayNode();
        ObjectNode inputRef = objectMapper.createObjectNode();
        inputRef.put("role", "document");
        inputRef.put("artifactRef", refs.get("document"));
        inputRefs.add(inputRef);

        ObjectNode assignment = objectMapper.createObjectNode();
        assignment.put("eventId", taskEventId.toString());
        assignment.put("eventType", "TASK_ASSIGNMENT_REQUESTED");
        assignment.put("jobId", jobId.toString());
        assignment.put("taskId", taskId.toString());
        assignment.put("taskType", WorkloadTypes.OCR_DOCUMENT);
        assignment.put("dispatchGeneration", 1);
        assignment.set("parameters", taskParameters);
        assignment.set("inputArtifactRefs", inputRefs);

        try {
            return List.of(new PlannedTask(
                taskId,
                taskEventId,
                "ocr-document",
                WorkloadTypes.OCR_DOCUMENT,
                objectMapper.writeValueAsString(taskParameters),
                objectMapper.writeValueAsString(inputRefs),
                objectMapper.writeValueAsString(assignment),
                MAX_ATTEMPTS
            ));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not serialize OCR task.", e);
        }
    }

    private Map<String, String> parseArtifactRefs(JsonNode node) {
        if (node == null || !node.isObject() || node.size() != 1) {
            throw new IllegalArgumentException(
                "artifactRefs must contain a document reference only."
            );
        }
        JsonNode document = node.get("document");
        if (document == null || !document.isTextual()
                || document.asText().isBlank()) {
            throw new IllegalArgumentException(
                "artifactRefs must contain a non-empty document reference."
            );
        }
        String artifactRef = document.asText().trim();
        try {
            new ObjectId(artifactRef);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                "document must be a valid GridFS artifact reference.",
                e
            );
        }
        return Map.of("document", artifactRef);
    }

    private String requiredText(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException(
                field + " must be a non-empty string."
            );
        }
        return value.asText().trim();
    }

    private UUID requiredUuid(JsonNode node, String field) {
        try {
            return UUID.fromString(requiredText(node, field));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(field + " must be a valid UUID.", e);
        }
    }

    private String boundedFailureReason(String reason) {
        if (reason == null || reason.isBlank()) {
            return "Invalid OCR planning request.";
        }
        return reason.length() <= 500 ? reason : reason.substring(0, 500);
    }
}
