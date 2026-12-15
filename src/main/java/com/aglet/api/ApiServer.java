package com.aglet.api;

import com.aglet.artifact.GridFsArtifactStore;
import com.aglet.messaging.OutboxRelay;
import com.aglet.messaging.RabbitMqPublisher;
import com.aglet.persistence.JobRepository;
import com.aglet.persistence.OutboxRepository;
import com.aglet.persistence.JobSummary;
import com.aglet.persistence.JobCancelStatus;
import com.aglet.persistence.TaskSummary;
import com.aglet.workload.WorkloadCatalog;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mongodb.MongoException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class ApiServer {
    private static final Logger LOGGER =
        Logger.getLogger(ApiServer.class.getName());
    private static final int MAX_JSON_REQUEST_BYTES = 1_048_576;

    private final HttpServer server;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final JobRepository jobRepository;
    private final GridFsArtifactStore artifactStore;
    private final WorkloadCatalog workloadCatalog;

    ApiServer(
        HttpServer server,
        JobRepository jobRepository,
        GridFsArtifactStore artifactStore
    ) {
        this(
            server,
            jobRepository,
            artifactStore,
            WorkloadCatalog.builtIns()
        );
    }

    ApiServer(
        HttpServer server,
        JobRepository jobRepository,
        GridFsArtifactStore artifactStore,
        WorkloadCatalog workloadCatalog
    ) {
        this.server = server;
        this.jobRepository = jobRepository;
        this.artifactStore = artifactStore;
        this.workloadCatalog = Objects.requireNonNull(workloadCatalog);
        server.createContext("/health", this::handleHealth);
        server.createContext("/jobs", this::handleJobs);
        server.createContext("/artifacts", this::handleArtifacts);
    }

    public static void main(String[] args)
        throws IOException, TimeoutException {
        JobRepository jobRepository = JobRepository.fromEnvironment();
        OutboxRepository outboxRepository = OutboxRepository.fromEnvironment();
        RabbitMqPublisher rabbitPublisher = new RabbitMqPublisher();
        OutboxRelay outboxRelay =
            new OutboxRelay(outboxRepository, rabbitPublisher);
        GridFsArtifactStore artifactStore = new GridFsArtifactStore();
        HttpServer httpServer = HttpServer.create(
            new InetSocketAddress("127.0.0.1", 8080),
            0
        );
        ApiServer apiServer = new ApiServer(
            httpServer,
            jobRepository,
            artifactStore
        );

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            httpServer.stop(0);
            try {
                outboxRelay.close();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                LOGGER.log(Level.WARNING, "Interrupted while stopping outbox relay.", e);
            } catch (IOException | TimeoutException e) {
                LOGGER.log(Level.SEVERE, "Could not close RabbitMQ publisher.", e);
            } finally {
                artifactStore.close();
            }
        }));

        outboxRelay.start();
        httpServer.start();
        System.out.println("Server started at http://127.0.0.1:8080");
    }

    private void handleHealth(HttpExchange exchange) throws IOException {
        sendJson(exchange, 200, "{\"status\":\"ok\"}");
    }

    private void handleJobs(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        if ("/jobs".equals(path)) {
            if (!"POST".equals(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", "POST");
                sendJson(exchange, 405, errorJson("Method Not Allowed"));
                return;
            }

            handleCreateJob(exchange);
            return;
        }

        if (path.startsWith("/jobs/")) {
            String[] pathParts = path.substring("/jobs/".length()).split("/", -1);
            if (pathParts.length >= 1 && !pathParts[0].isEmpty()) {
                if (pathParts.length == 2 && "cancel".equals(pathParts[1])) {
                    if (!"POST".equals(exchange.getRequestMethod())) {
                        exchange.getResponseHeaders().set("Allow", "POST");
                        sendJson(exchange, 405, errorJson("Method Not Allowed"));
                        return;
                    }
                    handleCancelJob(exchange, pathParts[0]);
                    return;
                }
                if (!"GET".equals(exchange.getRequestMethod())) {
                    exchange.getResponseHeaders().set("Allow", "GET");
                    sendJson(exchange, 405, errorJson("Method Not Allowed"));
                    return;
                }
                if (pathParts.length == 1) {
                    handleGetJob(exchange, pathParts[0]);
                    return;
                }
                if (pathParts.length == 2 && "result".equals(pathParts[1])) {
                    handleGetJobResult(exchange, pathParts[0]);
                    return;
                }
            }
        }

        sendJson(exchange, 404, errorJson("Not Found"));
    }

    private void handleGetJob(HttpExchange exchange, String rawJobId)
        throws IOException {
        UUID jobId;
        try {
            jobId = UUID.fromString(rawJobId);
            if (!jobId.toString().equalsIgnoreCase(rawJobId)) {
                sendJson(exchange, 400, errorJson("Invalid jobId"));
                return;
            }
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, errorJson("Invalid jobId"));
            return;
        }

        JobSummary job;
        java.util.List<TaskSummary> tasks;
        try {
            var result = jobRepository.findById(jobId);
            if (result.isEmpty()) {
                sendJson(exchange, 404, errorJson("Job Not Found"));
                return;
            }
            job = result.get();
            tasks = jobRepository.findTasks(jobId);
        } catch (SQLException e) {
            LOGGER.log(Level.SEVERE, "Could not read job status.", e);
            sendJson(exchange, 503, errorJson("Job status is temporarily unavailable"));
            return;
        }

        ObjectNode response = objectMapper.createObjectNode();
        response.put("jobId", job.jobId().toString());
        response.put("workloadType", job.workloadType());
        response.put("status", job.status());
        response.put("createdAt", job.createdAt().toString());
        response.set("taskCounts", taskCounts(tasks));
        response.set("tasks", taskStatusArray(tasks));
        if (job.failureReason() != null) {
            response.put("failureReason", job.failureReason());
        }
        sendJson(exchange, 200, objectMapper.writeValueAsString(response));
    }

    private void handleGetJobResult(HttpExchange exchange, String rawJobId)
        throws IOException {
        UUID jobId;
        try {
            jobId = parseJobId(rawJobId);
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, errorJson("Invalid jobId"));
            return;
        }

        JobSummary job;
        java.util.List<TaskSummary> tasks;
        try {
            var result = jobRepository.findById(jobId);
            if (result.isEmpty()) {
                sendJson(exchange, 404, errorJson("Job Not Found"));
                return;
            }
            job = result.get();
            tasks = jobRepository.findTasks(jobId);
        } catch (SQLException e) {
            LOGGER.log(Level.SEVERE, "Could not read job results.", e);
            sendJson(exchange, 503, errorJson("Job results are temporarily unavailable"));
            return;
        }

        if (!"SUCCEEDED".equals(job.status())) {
            ObjectNode response = objectMapper.createObjectNode();
            response.put(
                "error",
                "Job results are available only after successful completion"
            );
            response.put("status", job.status());
            sendJson(exchange, 409, objectMapper.writeValueAsString(response));
            return;
        }

        ObjectNode response = objectMapper.createObjectNode();
        response.put("jobId", job.jobId().toString());
        response.put("status", job.status());
        var taskResults = response.putArray("tasks");
        try {
            for (TaskSummary task : tasks) {
                ObjectNode taskResult = objectMapper.createObjectNode();
                taskResult.put("taskId", task.taskId().toString());
                taskResult.put("taskType", task.taskType());
                taskResult.set(
                    "resultPayload",
                    objectMapper.readTree(task.resultPayloadJson())
                );
                taskResult.set(
                    "outputArtifactRefs",
                    objectMapper.readTree(task.outputArtifactRefsJson())
                );
                taskResults.add(taskResult);
            }
        } catch (IOException e) {
            LOGGER.log(Level.SEVERE, "Could not serialize persisted job results.", e);
            sendJson(exchange, 500, errorJson("Could not serialize job results"));
            return;
        }
        sendJson(exchange, 200, objectMapper.writeValueAsString(response));
    }

    private void handleCancelJob(HttpExchange exchange, String rawJobId)
        throws IOException {
        UUID jobId;
        try {
            jobId = parseJobId(rawJobId);
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, errorJson("Invalid jobId"));
            return;
        }

        JobCancelStatus status;
        try {
            status = jobRepository.cancelJob(jobId);
        } catch (SQLException e) {
            LOGGER.log(Level.SEVERE, "Could not cancel job.", e);
            sendJson(exchange, 503, errorJson("Job cancellation is temporarily unavailable"));
            return;
        }
        if (status == JobCancelStatus.NOT_FOUND) {
            sendJson(exchange, 404, errorJson("Job Not Found"));
            return;
        }
        if (status == JobCancelStatus.TERMINAL) {
            sendJson(exchange, 409, errorJson("Job is already in a terminal state"));
            return;
        }

        ObjectNode response = objectMapper.createObjectNode();
        response.put("jobId", jobId.toString());
        response.put("status", "CANCELLED");
        int responseStatus = status == JobCancelStatus.CANCELLED ? 202 : 200;
        sendJson(exchange, responseStatus, objectMapper.writeValueAsString(response));
    }

    private ObjectNode taskCounts(java.util.List<TaskSummary> tasks) {
        ObjectNode counts = objectMapper.createObjectNode();
        for (TaskSummary task : tasks) {
            counts.put(task.status(), counts.path(task.status()).asInt() + 1);
        }
        return counts;
    }

    private com.fasterxml.jackson.databind.node.ArrayNode taskStatusArray(
        java.util.List<TaskSummary> tasks
    ) {
        var taskArray = objectMapper.createArrayNode();
        for (TaskSummary task : tasks) {
            ObjectNode taskStatus = objectMapper.createObjectNode();
            taskStatus.put("taskId", task.taskId().toString());
            taskStatus.put("taskType", task.taskType());
            taskStatus.put("status", task.status());
            taskStatus.put("attemptCount", task.attemptCount());
            taskStatus.put("maxAttempts", task.maxAttempts());
            if (task.failureReason() != null) {
                taskStatus.put("failureReason", task.failureReason());
            }
            taskArray.add(taskStatus);
        }
        return taskArray;
    }

    private UUID parseJobId(String rawJobId) {
        UUID jobId = UUID.fromString(rawJobId);
        if (!jobId.toString().equalsIgnoreCase(rawJobId)) {
            throw new IllegalArgumentException("Invalid jobId");
        }
        return jobId;
    }

    private void handleCreateJob(HttpExchange exchange) throws IOException {
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        String mediaType = contentType == null
            ? ""
            : contentType.split(";", 2)[0].trim();
        if (!"application/json".equalsIgnoreCase(mediaType)) {
            sendJson(exchange, 415, errorJson("Content-Type must be application/json"));
            return;
        }

        byte[] requestBytes =
            exchange.getRequestBody().readNBytes(MAX_JSON_REQUEST_BYTES + 1);
        if (requestBytes.length > MAX_JSON_REQUEST_BYTES) {
            sendJson(exchange, 413, errorJson("Request body is too large"));
            return;
        }

        JsonNode requestBody;
        try {
            requestBody = objectMapper.readTree(requestBytes);
        } catch (IOException e) {
            sendJson(exchange, 400, errorJson("Malformed JSON request body"));
            return;
        }

        JobSubmissionRequest request;
        try {
            request = JobSubmissionRequest.parse(requestBody);
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, errorJson(e.getMessage()));
            return;
        }

        var workload = workloadCatalog.find(request.workloadType());
        if (workload.isEmpty()) {
            sendJson(exchange, 422, errorJson("Unsupported workloadType"));
            return;
        }
        if (!request.artifactRefs().keySet().equals(
                workload.get().requiredArtifactRoles()
            )) {
            sendJson(
                exchange,
                422,
                errorJson(
                    "artifactRefs do not match the roles required by workloadType"
                )
            );
            return;
        }

        UUID jobId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        ObjectNode requestPayload = objectMapper.createObjectNode();
        requestPayload.set("parameters", request.parameters());
        requestPayload.set(
            "artifactRefs",
            objectMapper.valueToTree(request.artifactRefs())
        );

        ObjectNode eventPayload = objectMapper.createObjectNode();
        eventPayload.put("eventId", eventId.toString());
        eventPayload.put("jobId", jobId.toString());
        eventPayload.put("workloadType", request.workloadType());
        eventPayload.set("parameters", request.parameters());
        eventPayload.set(
            "artifactRefs",
            objectMapper.valueToTree(request.artifactRefs())
        );

        try {
            jobRepository.createJob(
                jobId,
                request.workloadType(),
                objectMapper.writeValueAsString(requestPayload),
                eventId,
                objectMapper.writeValueAsString(eventPayload)
            );
        } catch (SQLException e) {
            LOGGER.log(Level.SEVERE, "Could not persist job and planning event.", e);
            sendJson(exchange, 503, errorJson("Job submission is temporarily unavailable"));
            return;
        } catch (IOException e) {
            LOGGER.log(Level.SEVERE, "Could not serialize job submission payload.", e);
            sendJson(exchange, 500, errorJson("Could not process job submission"));
            return;
        }

        sendJson(
            exchange,
            202,
            "{\"jobId\":\"" + jobId + "\",\"status\":\"PLANNING\"}"
        );
    }

    private void handleArtifacts(HttpExchange exchange) throws IOException {
        if (!"/artifacts".equals(exchange.getRequestURI().getPath())) {
            sendJson(exchange, 404, errorJson("Not Found"));
            return;
        }

        if (!"POST".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", "POST");
            sendJson(exchange, 405, errorJson("Method Not Allowed"));
            return;
        }

        String filename = exchange.getRequestHeaders().getFirst("X-Filename");
        if (filename == null || filename.isBlank()) {
            filename = "upload.bin";
        } else {
            filename = filename.trim();
        }

        if (filename.length() > 255
                || filename.indexOf('\r') >= 0
                || filename.indexOf('\n') >= 0
                || filename.indexOf('\0') >= 0) {
            sendJson(exchange, 400, errorJson("Invalid X-Filename header"));
            return;
        }

        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        if (contentType == null || contentType.isBlank()) {
            contentType = "application/octet-stream";
        }

        try {
            String artifactId = artifactStore.upload(
                filename,
                contentType,
                exchange.getRequestBody()
            ).toHexString();

            ObjectNode response = objectMapper.createObjectNode();
            response.put("artifactId", artifactId);
            response.put("filename", filename);
            sendJson(exchange, 201, objectMapper.writeValueAsString(response));
        } catch (MongoException e) {
            LOGGER.log(Level.SEVERE, "Could not upload artifact to GridFS.", e);
            sendJson(exchange, 503, errorJson("Artifact storage is temporarily unavailable"));
        }
    }

    private String errorJson(String message) {
        ObjectNode error = objectMapper.createObjectNode();
        error.put("error", message);
        try {
            return objectMapper.writeValueAsString(error);
        } catch (IOException e) {
            throw new IllegalStateException("Could not serialize API error response.", e);
        }
    }

    private static void sendJson(
        HttpExchange exchange,
        int statusCode,
        String json
    ) throws IOException {
        byte[] response = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set(
            "Content-Type",
            "application/json; charset=utf-8"
        );
        exchange.sendResponseHeaders(statusCode, response.length);
        try (var body = exchange.getResponseBody()) {
            body.write(response);
        } finally {
            exchange.close();
        }
    }
}
