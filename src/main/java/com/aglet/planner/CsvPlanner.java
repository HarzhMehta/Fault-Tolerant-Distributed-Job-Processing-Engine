package com.aglet.planner;

import com.aglet.artifact.GridFsArtifactStore;
import com.aglet.persistence.JobRepository;
import com.aglet.persistence.PlannedTask;
import com.aglet.workload.WorkloadTypes;
import com.aglet.workload.csv.CsvPartitioner;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.bson.types.ObjectId;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class CsvPlanner implements WorkloadPlanner {
    private static final Logger LOGGER =
        Logger.getLogger(CsvPlanner.class.getName());
    private static final String WORKLOAD_TYPE =
        WorkloadTypes.CSV_TRANSACTIONS;
    private static final String TASK_TYPE =
        WorkloadTypes.CSV_RECONCILE_PARTITION;
    private static final int MAX_ATTEMPTS = 3;

    private final JobRepository jobRepository;
    private final GridFsArtifactStore artifactStore;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final int partitionCount;

    public CsvPlanner(
        JobRepository jobRepository,
        GridFsArtifactStore artifactStore,
        int partitionCount
    ) {
        if (partitionCount < 1 || partitionCount > 64) {
            throw new IllegalArgumentException(
                "partitionCount must be between 1 and 64."
            );
        }
        this.jobRepository = jobRepository;
        this.artifactStore = artifactStore;
        this.partitionCount = partitionCount;
    }

    @Override
    public String workloadType() {
        return WORKLOAD_TYPE;
    }

    @Override
    public void handle(String payload) throws SQLException {
        JsonNode event;
        try {
            event = objectMapper.readTree(payload);
        } catch (JsonProcessingException e) {
            throw new InvalidPlanningMessageException(
                "Planning event is not valid JSON.",
                e
            );
        }

        UUID jobId = requiredUuid(event, "jobId");
        requiredUuid(event, "eventId");
        if (!jobRepository.isPlanning(jobId)) {
            LOGGER.log(
                Level.INFO,
                "Skipping planning event for job {0}; it is no longer planning.",
                jobId
            );
            return;
        }
        try {
            List<PlannedTask> tasks = plan(jobId, event);
            if (tasks.isEmpty()) {
                throw new IllegalArgumentException(
                    "Both CSV files contain no data rows."
                );
            }
            boolean committed = jobRepository.persistTaskPlan(jobId, tasks);
            if (!committed) {
                LOGGER.log(
                    Level.INFO,
                    "Skipping planning event for job {0}; it is no longer planning.",
                    jobId
                );
            }
        } catch (IllegalArgumentException | IOException e) {
            boolean markedFailed = jobRepository.markPlanningFailed(
                jobId,
                boundedFailureReason(e.getMessage())
            );
            LOGGER.log(
                Level.WARNING,
                "CSV planning failed for job " + jobId
                    + (markedFailed ? "; job marked PLANNING_FAILED." : "; job state already changed."),
                e
            );
        }
    }

    private List<PlannedTask> plan(UUID jobId, JsonNode event)
        throws IOException {
        if (!WORKLOAD_TYPE.equals(requiredText(event, "workloadType"))) {
            throw new IllegalArgumentException("Unsupported workload type.");
        }
        JsonNode parameters = event.get("parameters");
        if (parameters == null || !parameters.isObject()) {
            throw new IllegalArgumentException("parameters must be an object.");
        }
        Map<String, String> refs = parseArtifactRefs(event.get("artifactRefs"));
        Path tempDirectory = Files.createTempDirectory("aglet-plan-" + jobId + "-");
        try {
            Path bankFile = tempDirectory.resolve("bank-input.csv");
            Path ledgerFile = tempDirectory.resolve("ledger-input.csv");
            artifactStore.downloadTo(refs.get("bankStatement"), bankFile);
            artifactStore.downloadTo(refs.get("ledger"), ledgerFile);

            Path partitionDirectory = Files.createDirectory(
                tempDirectory.resolve("partitions")
            );
            List<CsvPartitioner.Partition> partitions;
            try (var bankReader = Files.newBufferedReader(bankFile);
                 var ledgerReader = Files.newBufferedReader(ledgerFile)) {
                partitions = new CsvPartitioner(partitionCount).partition(
                    bankReader,
                    ledgerReader,
                    partitionDirectory
                );
            }

            List<PlannedTask> tasks = new ArrayList<>();
            for (CsvPartitioner.Partition partition : partitions) {
                if (partition.bankStatementRows() + partition.ledgerRows() == 0) {
                    continue;
                }
                tasks.add(createTask(jobId, partition));
            }
            return List.copyOf(tasks);
        } finally {
            deleteTemporaryFiles(tempDirectory);
        }
    }

    private PlannedTask createTask(
        UUID jobId,
        CsvPartitioner.Partition partition
    ) throws IOException {
        String suffix = String.format(java.util.Locale.ROOT, "%03d", partition.index());
        ObjectId bankArtifact = artifactStore.upload(
            partition.bankStatementFile(),
            jobId + "-bank-" + suffix + ".csv",
            "text/csv"
        );
        ObjectId ledgerArtifact = artifactStore.upload(
            partition.ledgerFile(),
            jobId + "-ledger-" + suffix + ".csv",
            "text/csv"
        );

        UUID taskId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        String taskKey = "csv-partition-" + suffix;
        ObjectNode parameters = objectMapper.createObjectNode();
        parameters.put("partitionIndex", partition.index());
        parameters.put("partitionCount", partitionCount);

        ArrayNode inputRefs = objectMapper.createArrayNode();
        inputRefs.add(inputArtifactRef("bankStatement", bankArtifact.toHexString()));
        inputRefs.add(inputArtifactRef("ledger", ledgerArtifact.toHexString()));

        ObjectNode assignment = objectMapper.createObjectNode();
        assignment.put("eventId", eventId.toString());
        assignment.put("eventType", "TASK_ASSIGNMENT_REQUESTED");
        assignment.put("jobId", jobId.toString());
        assignment.put("taskId", taskId.toString());
        assignment.put("taskType", TASK_TYPE);
        assignment.put("dispatchGeneration", 1);
        assignment.set("parameters", parameters);
        assignment.set("inputArtifactRefs", inputRefs);

        return new PlannedTask(
            taskId,
            eventId,
            taskKey,
            TASK_TYPE,
            objectMapper.writeValueAsString(parameters),
            objectMapper.writeValueAsString(inputRefs),
            objectMapper.writeValueAsString(assignment),
            MAX_ATTEMPTS
        );
    }

    private ObjectNode inputArtifactRef(String role, String artifactRef) {
        ObjectNode reference = objectMapper.createObjectNode();
        reference.put("role", role);
        reference.put("artifactRef", artifactRef);
        return reference;
    }

    private Map<String, String> parseArtifactRefs(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("artifactRefs must be an object.");
        }
        Set<String> requiredRoles = Set.of("bankStatement", "ledger");
        if (node.size() != requiredRoles.size()) {
            throw new IllegalArgumentException(
                "artifactRefs must contain bankStatement and ledger only."
            );
        }

        java.util.HashMap<String, String> refs = new java.util.HashMap<>();
        Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            if (!requiredRoles.contains(entry.getKey())
                    || !entry.getValue().isTextual()
                    || entry.getValue().asText().isBlank()) {
                throw new IllegalArgumentException(
                    "artifactRefs must contain non-empty references for bankStatement and ledger."
                );
            }
            refs.put(entry.getKey(), entry.getValue().asText().trim());
        }
        return Map.copyOf(refs);
    }

    private UUID requiredUuid(JsonNode event, String field) {
        try {
            return UUID.fromString(requiredText(event, field));
        } catch (IllegalArgumentException e) {
            throw new InvalidPlanningMessageException(
                "Planning event contains an invalid " + field + ".",
                e
            );
        }
    }

    private String requiredText(JsonNode event, String field) {
        JsonNode value = event == null ? null : event.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new InvalidPlanningMessageException(
                "Planning event is missing " + field + "."
            );
        }
        return value.asText().trim();
    }

    private String boundedFailureReason(String reason) {
        String value = reason == null || reason.isBlank()
            ? "Invalid CSV planning input."
            : reason;
        return value.length() <= 2_000 ? value : value.substring(0, 2_000);
    }

    private void deleteTemporaryFiles(Path directory) {
        try (var files = Files.walk(directory)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(file);
            }
        } catch (IOException e) {
            LOGGER.log(
                Level.WARNING,
                "Could not remove temporary planner files in " + directory,
                e
            );
        }
    }

    public static final class InvalidPlanningMessageException
        extends RuntimeException {
        public InvalidPlanningMessageException(String message) {
            super(message);
        }

        public InvalidPlanningMessageException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
