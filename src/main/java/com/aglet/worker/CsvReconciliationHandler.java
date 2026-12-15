package com.aglet.worker;

import com.aglet.artifact.GridFsArtifactStore;
import com.aglet.persistence.TaskClaim;
import com.aglet.workload.WorkloadTypes;
import com.aglet.workload.csv.CsvReconciliationTask;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.bson.types.ObjectId;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class CsvReconciliationHandler implements WorkerTaskHandler {
    public static final String TASK_TYPE =
        WorkloadTypes.CSV_RECONCILE_PARTITION;
    private static final Set<String> INPUT_ROLES =
        Set.of("bankStatement", "ledger");

    private final ObjectMapper objectMapper = new ObjectMapper();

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
        Map<String, String> refs = parseInputArtifactRefs(
            claim.inputArtifactRefsJson()
        );
        Path bankFile = workDirectory.resolve("bank.csv");
        Path ledgerFile = workDirectory.resolve("ledger.csv");
        Path resultFile = workDirectory.resolve("result.csv");
        artifactStore.downloadTo(refs.get("bankStatement"), bankFile);
        artifactStore.downloadTo(refs.get("ledger"), ledgerFile);
        CsvReconciliationTask.Summary summary =
            new CsvReconciliationTask().execute(bankFile, ledgerFile, resultFile);
        String filename = "task-" + claim.taskId()
            + "-attempt-" + claim.attemptNumber() + ".csv";
        ObjectId artifactId = artifactStore.upload(
            resultFile,
            filename,
            "text/csv"
        );
        return new TaskOutcome(
            summary.counts(),
            List.of(artifactId.toHexString())
        );
    }

    private Map<String, String> parseInputArtifactRefs(String json) {
        try {
            JsonNode refs = objectMapper.readTree(json);
            if (refs == null || !refs.isArray()) {
                throw new IllegalArgumentException(
                    "Claim inputArtifactRefs must be an array."
                );
            }
            Map<String, String> parsed = new HashMap<>();
            for (JsonNode ref : refs) {
                String role = requiredText(ref, "role");
                String artifactRef = requiredText(ref, "artifactRef");
                if (!INPUT_ROLES.contains(role)
                        || parsed.putIfAbsent(role, artifactRef) != null) {
                    throw new IllegalArgumentException(
                        "Claim contains an unknown or duplicate artifact role."
                    );
                }
            }
            if (!parsed.keySet().equals(INPUT_ROLES)) {
                throw new IllegalArgumentException(
                    "CSV task requires bankStatement and ledger artifacts."
                );
            }
            return Map.copyOf(parsed);
        } catch (IOException e) {
            throw new IllegalArgumentException(
                "Claim artifact references are not valid JSON.",
                e
            );
        }
    }

    private String requiredText(JsonNode json, String field) {
        JsonNode value = json == null ? null : json.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException(
                field + " must be a non-empty string."
            );
        }
        return value.asText().trim();
    }
}
