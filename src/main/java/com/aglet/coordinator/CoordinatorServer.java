package com.aglet.coordinator;

import com.aglet.persistence.CoordinatorRepository;
import com.aglet.persistence.TaskClaim;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class CoordinatorServer implements AutoCloseable {
    private static final Logger LOGGER =
        Logger.getLogger(CoordinatorServer.class.getName());
    private static final int MAX_REQUEST_BYTES = 1_048_576;
    private static final long DEFAULT_LEASE_SECONDS = 30;

    private final HttpServer server;
    private final CoordinatorRepository repository;
    private final CoordinatorLeadership leadership;
    private final CoordinatorRuntime runtime;
    private final CoordinatorResultConsumer resultConsumer;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final byte[] controlToken;
    private final Duration leaseDuration;

    private CoordinatorServer(
        HttpServer server,
        CoordinatorRepository repository,
        CoordinatorLeadership leadership,
        String controlToken,
        Duration leaseDuration
    ) {
        this.server = server;
        this.repository = repository;
        this.leadership = leadership;
        runtime = new CoordinatorRuntime(repository, leadership);
        resultConsumer = new CoordinatorResultConsumer(repository, leadership);
        this.controlToken = controlToken.getBytes(StandardCharsets.UTF_8);
        this.leaseDuration = leaseDuration;
        server.createContext("/health", this::handleHealth);
        server.createContext("/internal/workers/register", this::handleWorkerRegistration);
        server.createContext("/internal/tasks", this::handleTaskControl);
    }

    public static void main(String[] args) throws IOException {
        String[] etcdEndpoints = System.getenv()
            .getOrDefault("ETCD_ENDPOINTS", "http://127.0.0.1:2379")
            .split(",");
        for (int index = 0; index < etcdEndpoints.length; index++) {
            etcdEndpoints[index] = etcdEndpoints[index].trim();
        }

        CoordinatorLeadership leadership =
            new CoordinatorLeadership(etcdEndpoints, UUID.randomUUID().toString());
        HttpServer httpServer = HttpServer.create(
            new InetSocketAddress(
                environmentOrDefault("COORDINATOR_BIND_HOST", "127.0.0.1"),
                integerEnvironmentOrDefault("COORDINATOR_PORT", 8081)
            ),
            0
        );
        CoordinatorServer coordinator = new CoordinatorServer(
            httpServer,
            CoordinatorRepository.fromEnvironment(),
            leadership,
            requiredEnvironmentVariable("AGLET_CONTROL_TOKEN"),
            Duration.ofSeconds(
                integerEnvironmentOrDefault(
                    "AGLET_TASK_LEASE_SECONDS",
                    (int) DEFAULT_LEASE_SECONDS
                )
            )
        );
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                coordinator.close();
            } catch (IOException e) {
                LOGGER.log(Level.WARNING, "Could not cleanly stop coordinator.", e);
            }
        }));

        leadership.start();
        coordinator.runtime.start();
        coordinator.resultConsumer.start();
        httpServer.start();
        LOGGER.info("Coordinator control API is listening.");
        try {
            new CountDownLatch(1).await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void handleHealth(HttpExchange exchange) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) {
            sendJson(exchange, 405, errorJson("Method not allowed"));
            return;
        }
        ObjectNode response = objectMapper.createObjectNode();
        response.put("status", "UP");
        response.put("leader", leadership.isLeader());
        response.put("leadershipEpoch", leadership.leadershipEpoch());
        sendJson(exchange, 200, response);
    }

    private void handleWorkerRegistration(HttpExchange exchange)
        throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            sendJson(exchange, 405, errorJson("Method not allowed"));
            return;
        }
        if (!authorized(exchange)) {
            sendJson(exchange, 401, errorJson("Unauthorized"));
            return;
        }
        if (!requireLeadership(exchange)) {
            return;
        }

        JsonNode body = readJsonBody(exchange);
        if (body == null) {
            return;
        }
        try {
            requireOnlyFields(body, Set.of("workerId", "workerName", "capabilities"));
            UUID workerId = parseUuid(body, "workerId");
            String workerName = requiredText(body, "workerName");
            JsonNode capabilities = body.get("capabilities");
            if (capabilities == null || !capabilities.isObject()) {
                throw new IllegalArgumentException("capabilities must be an object.");
            }
            repository.registerWorker(
                workerId,
                workerName,
                objectMapper.writeValueAsString(capabilities)
            );
            ObjectNode response = objectMapper.createObjectNode();
            response.put("workerId", workerId.toString());
            sendJson(exchange, 201, response);
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, errorJson(e.getMessage()));
        } catch (SQLException e) {
            LOGGER.log(Level.SEVERE, "Could not register worker.", e);
            sendJson(exchange, 503, errorJson("Worker registration is temporarily unavailable"));
        }
    }

    private void handleTaskControl(HttpExchange exchange) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            sendJson(exchange, 405, errorJson("Method not allowed"));
            return;
        }
        if (!authorized(exchange)) {
            sendJson(exchange, 401, errorJson("Unauthorized"));
            return;
        }
        if (!requireLeadership(exchange)) {
            return;
        }

        String[] path = exchange.getRequestURI().getPath().split("/");
        if (path.length != 5 || !"internal".equals(path[1])
                || !"tasks".equals(path[2])) {
            sendJson(exchange, 404, errorJson("Not found"));
            return;
        }

        UUID taskId;
        try {
            taskId = UUID.fromString(path[3]);
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, errorJson("Invalid taskId"));
            return;
        }
        JsonNode body = readJsonBody(exchange);
        if (body == null) {
            return;
        }

        try {
            if ("claim".equals(path[4])) {
                handleClaim(exchange, taskId, body);
            } else if ("heartbeat".equals(path[4])) {
                handleHeartbeat(exchange, taskId, body);
            } else {
                sendJson(exchange, 404, errorJson("Not found"));
            }
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, errorJson(e.getMessage()));
        } catch (SQLException e) {
            LOGGER.log(Level.SEVERE, "Could not update task execution state.", e);
            sendJson(exchange, 503, errorJson("Task control is temporarily unavailable"));
        }
    }

    private void handleClaim(
        HttpExchange exchange,
        UUID taskId,
        JsonNode body
    ) throws SQLException, IOException {
        requireOnlyFields(body, Set.of("workerId", "dispatchGeneration"));
        UUID workerId = parseUuid(body, "workerId");
        JsonNode generationNode = body.get("dispatchGeneration");
        if (generationNode == null || !generationNode.isIntegralNumber()
                || !generationNode.canConvertToInt()
                || generationNode.intValue() < 1) {
            throw new IllegalArgumentException(
                "dispatchGeneration must be a positive integer."
            );
        }

        long epoch = leadership.leadershipEpoch();
        if (epoch == 0) {
            exchange.getResponseHeaders().set("Retry-After", "1");
            sendJson(exchange, 503, errorJson("Coordinator leadership changed"));
            return;
        }
        var claim = repository.claimTask(
            taskId,
            workerId,
            generationNode.intValue(),
            epoch,
            leaseDuration
        );
        if (claim.isEmpty()) {
            sendJson(exchange, 409, errorJson("Task assignment is no longer claimable"));
            return;
        }
        sendJson(exchange, 200, claimJson(claim.get()));
    }

    private void handleHeartbeat(
        HttpExchange exchange,
        UUID taskId,
        JsonNode body
    ) throws SQLException, IOException {
        requireOnlyFields(body, Set.of("workerId", "attemptId", "fencingToken"));
        UUID workerId = parseUuid(body, "workerId");
        UUID attemptId = parseUuid(body, "attemptId");
        JsonNode tokenNode = body.get("fencingToken");
        if (tokenNode == null || !tokenNode.isIntegralNumber()
                || !tokenNode.canConvertToLong()
                || tokenNode.longValue() < 1) {
            throw new IllegalArgumentException("fencingToken must be a positive integer.");
        }

        var renewedLease = repository.renewLease(
            taskId,
            workerId,
            attemptId,
            tokenNode.longValue(),
            leaseDuration
        );
        if (renewedLease.isEmpty()) {
            sendJson(exchange, 409, errorJson("Task lease is no longer current"));
            return;
        }
        ObjectNode response = objectMapper.createObjectNode();
        response.put("leaseExpiresAt", renewedLease.get().toString());
        sendJson(exchange, 200, response);
    }

    private ObjectNode claimJson(TaskClaim claim) throws IOException {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("jobId", claim.jobId().toString());
        response.put("taskId", claim.taskId().toString());
        response.put("workerId", claim.workerId().toString());
        response.put("attemptId", claim.attemptId().toString());
        response.put("attemptNumber", claim.attemptNumber());
        response.put("dispatchGeneration", claim.dispatchGeneration());
        response.put("fencingToken", claim.fencingToken());
        response.put("coordinatorEpoch", claim.coordinatorEpoch());
        response.put("leaseExpiresAt", claim.leaseExpiresAt().toString());
        response.put("taskType", claim.taskType());
        response.set("parameters", objectMapper.readTree(claim.parametersJson()));
        response.set(
            "inputArtifactRefs",
            objectMapper.readTree(claim.inputArtifactRefsJson())
        );
        return response;
    }

    private boolean requireLeadership(HttpExchange exchange) throws IOException {
        if (leadership.isLeader()) {
            return true;
        }
        exchange.getResponseHeaders().set("Retry-After", "1");
        sendJson(exchange, 503, errorJson("Coordinator is not currently leader"));
        return false;
    }

    private boolean authorized(HttpExchange exchange) {
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            return false;
        }
        byte[] supplied = authorization.substring("Bearer ".length())
            .getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(controlToken, supplied);
    }

    private JsonNode readJsonBody(HttpExchange exchange) throws IOException {
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        String mediaType = contentType == null
            ? ""
            : contentType.split(";", 2)[0].trim();
        if (!"application/json".equalsIgnoreCase(mediaType)) {
            sendJson(exchange, 415, errorJson("Content-Type must be application/json"));
            return null;
        }
        byte[] body = exchange.getRequestBody().readNBytes(MAX_REQUEST_BYTES + 1);
        if (body.length > MAX_REQUEST_BYTES) {
            sendJson(exchange, 413, errorJson("Request body is too large"));
            return null;
        }
        try {
            JsonNode parsed = objectMapper.readTree(body);
            if (parsed == null || !parsed.isObject()) {
                sendJson(exchange, 400, errorJson("Request body must be a JSON object"));
                return null;
            }
            return parsed;
        } catch (IOException e) {
            sendJson(exchange, 400, errorJson("Malformed JSON request body"));
            return null;
        }
    }

    private UUID parseUuid(JsonNode body, String field) {
        try {
            return UUID.fromString(requiredText(body, field));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(field + " must be a valid UUID.", e);
        }
    }

    private String requiredText(JsonNode body, String field) {
        JsonNode value = body.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException(field + " must be a non-empty string.");
        }
        return value.asText().trim();
    }

    private void requireOnlyFields(JsonNode body, Set<String> allowedFields) {
        var fields = body.fieldNames();
        while (fields.hasNext()) {
            String field = fields.next();
            if (!allowedFields.contains(field)) {
                throw new IllegalArgumentException("Unknown request field: " + field);
            }
        }
    }

    private ObjectNode errorJson(String message) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("error", message);
        return response;
    }

    private void sendJson(HttpExchange exchange, int status, JsonNode body)
        throws IOException {
        byte[] response = objectMapper.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, response.length);
        try (var output = exchange.getResponseBody()) {
            output.write(response);
        }
    }

    @Override
    public void close() throws IOException {
        server.stop(1);
        resultConsumer.close();
        runtime.close();
        leadership.close();
    }

    private static String environmentOrDefault(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value;
    }

    private static int integerEnvironmentOrDefault(String name, int defaultValue) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        try {
            int parsed = Integer.parseInt(value);
            if (parsed < 1 || parsed > 65_535) {
                throw new IllegalStateException(
                    "Environment variable must be between 1 and 65535: " + name
                );
            }
            return parsed;
        } catch (NumberFormatException e) {
            throw new IllegalStateException(
                "Environment variable must be an integer: " + name,
                e
            );
        }
    }

    private static String requiredEnvironmentVariable(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(
                "Required environment variable is not set: " + name
            );
        }
        return value;
    }
}
