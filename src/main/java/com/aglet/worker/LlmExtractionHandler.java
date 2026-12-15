package com.aglet.worker;

import com.aglet.artifact.GridFsArtifactStore;
import com.aglet.persistence.TaskClaim;
import com.aglet.workload.WorkloadTypes;
import com.aglet.workload.llm.LlmInstruction;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.bson.types.ObjectId;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class LlmExtractionHandler implements WorkerTaskHandler {
    public static final String TASK_TYPE = WorkloadTypes.LLM_EXTRACT_JSON;
    private static final Set<String> INPUT_ROLES = Set.of("text");
    private static final long MAX_INPUT_BYTES = 100_000;
    private static final int MAX_RESULT_BYTES = 1_000_000;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final LlmClient llmClient;

    public LlmExtractionHandler() {
        this(new OllamaClient());
    }

    LlmExtractionHandler(LlmClient llmClient) {
        this.llmClient = llmClient;
    }

    @Override
    public String taskType() {
        return TASK_TYPE;
    }

    @Override
    public TaskOutcome execute(
        TaskClaim claim,
        Path workDirectory,
        GridFsArtifactStore artifactStore
    ) throws IOException {
        String artifactRef = parseInputArtifactRef(
            claim.inputArtifactRefsJson()
        );
        String instruction = parseInstruction(claim.parametersJson());
        Path inputFile = workDirectory.resolve("document.txt");
        artifactStore.downloadTo(artifactRef, inputFile);
        JsonNode result = extract(inputFile, instruction);

        Path resultFile = workDirectory.resolve("llm-result.json");
        objectMapper.writerWithDefaultPrettyPrinter()
            .writeValue(resultFile.toFile(), result);
        ObjectId artifactId = artifactStore.upload(
            resultFile,
            "task-" + claim.taskId() + "-attempt-"
                + claim.attemptNumber() + ".json",
            "application/json"
        );
        return new TaskOutcome(
            Map.of(
                "documentsProcessed", 1,
                "outputCharacters", result.toString().length()
            ),
            List.of(artifactId.toHexString())
        );
    }

    JsonNode extract(Path inputFile, String instruction) throws IOException {
        if (!Files.isRegularFile(inputFile)) {
            throw new IOException("LLM input artifact is not a regular file.");
        }
        long inputBytes = Files.size(inputFile);
        if (inputBytes < 1 || inputBytes > MAX_INPUT_BYTES) {
            throw new IOException(
                "LLM input text must be between 1 byte and 100 KB."
            );
        }
        String documentText = Files.readString(inputFile, StandardCharsets.UTF_8);
        if (documentText.isBlank()) {
            throw new IOException("LLM input text must not be blank.");
        }

        String response = llmClient.extractJson(
            LlmInstruction.validate(instruction),
            documentText
        );
        if (response == null) {
            throw new IOException("LLM client returned no result.");
        }
        if (response.getBytes(StandardCharsets.UTF_8).length > MAX_RESULT_BYTES) {
            throw new IOException("LLM JSON output exceeds the 1 MB limit.");
        }
        JsonNode result;
        try {
            result = objectMapper.readTree(response);
        } catch (JsonProcessingException e) {
            throw new IOException("LLM response is not valid JSON.", e);
        }
        if (result == null || !result.isObject()) {
            throw new IOException("LLM response must be a JSON object.");
        }
        return result;
    }

    private String parseInputArtifactRef(String json) {
        try {
            JsonNode refs = objectMapper.readTree(json);
            if (refs == null || !refs.isArray() || refs.size() != 1) {
                throw new IllegalArgumentException(
                    "LLM task requires exactly one input artifact."
                );
            }
            JsonNode ref = refs.get(0);
            if (!"text".equals(requiredText(ref, "role"))) {
                throw new IllegalArgumentException(
                    "LLM task input artifact must have role text."
                );
            }
            String artifactRef = requiredText(ref, "artifactRef");
            try {
                new ObjectId(artifactRef);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(
                    "text must be a valid GridFS artifact reference.",
                    e
                );
            }
            return artifactRef;
        } catch (IOException e) {
            throw new IllegalArgumentException(
                "LLM task artifact references are not valid JSON.",
                e
            );
        }
    }

    private String parseInstruction(String json) {
        try {
            JsonNode parameters = objectMapper.readTree(json);
            if (parameters == null || !parameters.isObject()
                    || parameters.size() != 1
                    || !parameters.has("instruction")
                    || !parameters.get("instruction").isTextual()) {
                throw new IllegalArgumentException(
                    "LLM task requires a string instruction parameter."
                );
            }
            return LlmInstruction.validate(
                parameters.get("instruction").asText()
            );
        } catch (IOException e) {
            throw new IllegalArgumentException(
                "LLM task parameters are not valid JSON.",
                e
            );
        }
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
}
