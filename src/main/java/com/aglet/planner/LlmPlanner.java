package com.aglet.planner;

import com.aglet.persistence.JobRepository;
import com.aglet.persistence.PlannedTask;
import com.aglet.workload.WorkloadTypes;
import com.aglet.workload.llm.LlmInstruction;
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

public final class LlmPlanner implements WorkloadPlanner {
    private static final Logger LOGGER =
        Logger.getLogger(LlmPlanner.class.getName());
    private static final int MAX_ATTEMPTS = 3;
    private static final Set<String> ALLOWED_PARAMETERS = Set.of("instruction");

    private final JobRepository jobRepository;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public LlmPlanner(JobRepository jobRepository) {
        this.jobRepository = jobRepository;
    }

    @Override
    public String workloadType() {
        return WorkloadTypes.LLM_EXTRACTION;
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
            boolean committed = jobRepository.persistTaskPlan(
                jobId,
                plan(jobId, event)
            );
            if (!committed) {
                LOGGER.log(
                    Level.INFO,
                    "Skipping LLM planning for job {0}; job state already changed.",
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
                "LLM planning failed for job " + jobId
                    + (markedFailed ? "; job marked PLANNING_FAILED." : "; job state already changed."),
                e
            );
        }
    }

    List<PlannedTask> plan(UUID jobId, JsonNode event) {
        if (!WorkloadTypes.LLM_EXTRACTION.equals(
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
                    "Unsupported LLM parameter: " + name
                );
            }
        }
        JsonNode instructionNode = parameters.get("instruction");
        if (instructionNode == null || !instructionNode.isTextual()) {
            throw new IllegalArgumentException(
                "instruction must be a non-empty string."
            );
        }
        String instruction = LlmInstruction.validate(
            instructionNode.asText()
        );
        Map<String, String> refs = parseArtifactRefs(
            event.get("artifactRefs")
        );

        UUID taskId = UUID.randomUUID();
        UUID taskEventId = UUID.randomUUID();
        ObjectNode taskParameters = objectMapper.createObjectNode();
        taskParameters.put("instruction", instruction);

        ArrayNode inputRefs = objectMapper.createArrayNode();
        ObjectNode inputRef = objectMapper.createObjectNode();
        inputRef.put("role", "text");
        inputRef.put("artifactRef", refs.get("text"));
        inputRefs.add(inputRef);

        ObjectNode assignment = objectMapper.createObjectNode();
        assignment.put("eventId", taskEventId.toString());
        assignment.put("eventType", "TASK_ASSIGNMENT_REQUESTED");
        assignment.put("jobId", jobId.toString());
        assignment.put("taskId", taskId.toString());
        assignment.put("taskType", WorkloadTypes.LLM_EXTRACT_JSON);
        assignment.put("dispatchGeneration", 1);
        assignment.set("parameters", taskParameters);
        assignment.set("inputArtifactRefs", inputRefs);

        try {
            return List.of(new PlannedTask(
                taskId,
                taskEventId,
                "llm-extraction",
                WorkloadTypes.LLM_EXTRACT_JSON,
                objectMapper.writeValueAsString(taskParameters),
                objectMapper.writeValueAsString(inputRefs),
                objectMapper.writeValueAsString(assignment),
                MAX_ATTEMPTS
            ));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not serialize LLM task.", e);
        }
    }

    private Map<String, String> parseArtifactRefs(JsonNode node) {
        if (node == null || !node.isObject() || node.size() != 1) {
            throw new IllegalArgumentException(
                "artifactRefs must contain a text reference only."
            );
        }
        JsonNode text = node.get("text");
        if (text == null || !text.isTextual() || text.asText().isBlank()) {
            throw new IllegalArgumentException(
                "artifactRefs must contain a non-empty text reference."
            );
        }
        String artifactRef = text.asText().trim();
        try {
            new ObjectId(artifactRef);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                "text must be a valid GridFS artifact reference.",
                e
            );
        }
        return Map.of("text", artifactRef);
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
            return "Invalid LLM planning request.";
        }
        return reason.length() <= 500 ? reason : reason.substring(0, 500);
    }
}
