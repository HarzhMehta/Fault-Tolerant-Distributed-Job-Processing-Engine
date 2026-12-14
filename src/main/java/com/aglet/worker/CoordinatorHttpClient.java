package com.aglet.worker;

import com.aglet.persistence.TaskClaim;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class CoordinatorHttpClient {
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);

    private final HttpClient httpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(3))
        .build();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final List<URI> baseUris;
    private final String controlToken;
    private volatile URI lastLeaderUri;

    public CoordinatorHttpClient(String host, int port, String controlToken) {
        if (host == null || host.isBlank() || port < 1 || port > 65_535) {
            throw new IllegalArgumentException(
                "Coordinator host and port are invalid."
            );
        }
        this.baseUris = List.of(URI.create("http://" + host + ":" + port));
        if (controlToken == null || controlToken.isBlank()) {
            throw new IllegalArgumentException(
                "Coordinator control token must not be blank."
            );
        }
        this.controlToken = controlToken;
    }

    public CoordinatorHttpClient(String endpointList, String controlToken) {
        this(parseEndpointList(endpointList), controlToken);
    }

    private CoordinatorHttpClient(List<URI> baseUris, String controlToken) {
        if (baseUris.isEmpty()) {
            throw new IllegalArgumentException(
                "At least one coordinator endpoint is required."
            );
        }
        if (controlToken == null || controlToken.isBlank()) {
            throw new IllegalArgumentException(
                "Coordinator control token must not be blank."
            );
        }
        this.baseUris = List.copyOf(baseUris);
        this.controlToken = controlToken;
    }

    public void registerWorker(
        UUID workerId,
        String workerName,
        JsonNode capabilities
    ) throws IOException, InterruptedException {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("workerId", workerId.toString());
        body.put("workerName", workerName);
        body.set("capabilities", capabilities);
        HttpResponse<byte[]> response = post(
            "/internal/workers/register",
            objectMapper.writeValueAsBytes(body)
        );
        if (response.statusCode() != 201) {
            throw responseException("Worker registration", response);
        }
    }

    public TaskClaim claimTask(
        TaskAssignment assignment,
        UUID workerId
    ) throws IOException, InterruptedException {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("workerId", workerId.toString());
        body.put("dispatchGeneration", assignment.dispatchGeneration());
        HttpResponse<byte[]> response = post(
            "/internal/tasks/" + assignment.taskId() + "/claim",
            objectMapper.writeValueAsBytes(body)
        );
        if (response.statusCode() == 409) {
            return null;
        }
        if (response.statusCode() != 200) {
            throw responseException("Task claim", response);
        }
        TaskClaim claim = parseClaim(response.body());
        if (!claim.jobId().equals(assignment.jobId())
                || !claim.taskId().equals(assignment.taskId())
                || !claim.workerId().equals(workerId)
                || claim.dispatchGeneration() != assignment.dispatchGeneration()) {
            throw new IOException(
                "Coordinator returned a claim that does not match the assignment."
            );
        }
        return claim;
    }

    public boolean renewLease(TaskClaim claim)
        throws IOException, InterruptedException {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("workerId", claim.workerId().toString());
        body.put("attemptId", claim.attemptId().toString());
        body.put("fencingToken", claim.fencingToken());
        HttpResponse<byte[]> response = post(
            "/internal/tasks/" + claim.taskId() + "/heartbeat",
            objectMapper.writeValueAsBytes(body)
        );
        if (response.statusCode() == 409) {
            return false;
        }
        if (response.statusCode() != 200) {
            throw responseException("Task lease renewal", response);
        }
        return true;
    }

    private HttpResponse<byte[]> post(String path, byte[] body)
        throws IOException, InterruptedException {
        IOException connectionFailure = null;
        HttpResponse<byte[]> lastNotLeaderResponse = null;
        for (URI baseUri : coordinatorOrder()) {
            HttpRequest request = HttpRequest.newBuilder(baseUri.resolve(path))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + controlToken)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
            try {
                HttpResponse<byte[]> response = httpClient.send(
                    request,
                    HttpResponse.BodyHandlers.ofByteArray()
                );
                if (response.statusCode() == 503 && baseUris.size() > 1) {
                    lastNotLeaderResponse = response;
                    if (baseUri.equals(lastLeaderUri)) {
                        lastLeaderUri = null;
                    }
                    continue;
                }
                lastLeaderUri = baseUri;
                return response;
            } catch (IOException e) {
                if (connectionFailure == null) {
                    connectionFailure = e;
                } else {
                    connectionFailure.addSuppressed(e);
                }
                if (baseUri.equals(lastLeaderUri)) {
                    lastLeaderUri = null;
                }
            }
        }
        if (lastNotLeaderResponse != null) {
            return lastNotLeaderResponse;
        }
        if (connectionFailure != null) {
            throw connectionFailure;
        }
        throw new IOException("No coordinator endpoint could be contacted.");
    }

    private List<URI> coordinatorOrder() {
        URI rememberedLeader = lastLeaderUri;
        if (rememberedLeader == null) {
            return baseUris;
        }
        List<URI> ordered = new ArrayList<>(baseUris.size());
        ordered.add(rememberedLeader);
        for (URI baseUri : baseUris) {
            if (!baseUri.equals(rememberedLeader)) {
                ordered.add(baseUri);
            }
        }
        return ordered;
    }

    private static List<URI> parseEndpointList(String endpointList) {
        if (endpointList == null || endpointList.isBlank()) {
            throw new IllegalArgumentException(
                "Coordinator endpoint list must not be blank."
            );
        }
        List<URI> endpoints = new ArrayList<>();
        for (String endpoint : endpointList.split(",", -1)) {
            URI uri;
            try {
                uri = URI.create(endpoint.trim());
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(
                    "Coordinator endpoint is not a valid URI.",
                    e
                );
            }
            if (!("http".equalsIgnoreCase(uri.getScheme())
                    || "https".equalsIgnoreCase(uri.getScheme()))
                    || uri.getHost() == null
                    || uri.getUserInfo() != null
                    || uri.getQuery() != null
                    || uri.getFragment() != null) {
                throw new IllegalArgumentException(
                    "Coordinator endpoints must be absolute HTTP(S) URIs without credentials."
                );
            }
            endpoints.add(uri);
        }
        return List.copyOf(endpoints);
    }

    private TaskClaim parseClaim(byte[] body) throws IOException {
        JsonNode json = objectMapper.readTree(body);
        try {
            return new TaskClaim(
                requiredUuid(json, "jobId"),
                requiredUuid(json, "taskId"),
                requiredUuid(json, "workerId"),
                requiredUuid(json, "attemptId"),
                requiredPositiveInt(json, "attemptNumber"),
                requiredPositiveInt(json, "dispatchGeneration"),
                requiredPositiveLong(json, "fencingToken"),
                requiredPositiveLong(json, "coordinatorEpoch"),
                Instant.parse(requiredText(json, "leaseExpiresAt")),
                requiredText(json, "taskType"),
                objectMapper.writeValueAsString(requiredObject(json, "parameters")),
                objectMapper.writeValueAsString(
                    requiredArray(json, "inputArtifactRefs")
                )
            );
        } catch (RuntimeException e) {
            throw new IOException("Coordinator returned an invalid task claim.", e);
        }
    }

    private JsonNode requiredObject(JsonNode json, String field) {
        JsonNode value = json.get(field);
        if (value == null || !value.isObject()) {
            throw new IllegalArgumentException(field + " must be an object.");
        }
        return value;
    }

    private JsonNode requiredArray(JsonNode json, String field) {
        JsonNode value = json.get(field);
        if (value == null || !value.isArray()) {
            throw new IllegalArgumentException(field + " must be an array.");
        }
        return value;
    }

    private UUID requiredUuid(JsonNode json, String field) {
        try {
            return UUID.fromString(requiredText(json, field));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(field + " must be a UUID.", e);
        }
    }

    private String requiredText(JsonNode json, String field) {
        JsonNode value = json.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException(
                field + " must be a non-empty string."
            );
        }
        return value.asText();
    }

    private int requiredPositiveInt(JsonNode json, String field) {
        JsonNode value = json.get(field);
        if (value == null || !value.isIntegralNumber()
                || !value.canConvertToInt() || value.intValue() < 1) {
            throw new IllegalArgumentException(field + " must be a positive integer.");
        }
        return value.intValue();
    }

    private long requiredPositiveLong(JsonNode json, String field) {
        JsonNode value = json.get(field);
        if (value == null || !value.isIntegralNumber()
                || !value.canConvertToLong() || value.longValue() < 1) {
            throw new IllegalArgumentException(field + " must be a positive integer.");
        }
        return value.longValue();
    }

    private IOException responseException(
        String operation,
        HttpResponse<byte[]> response
    ) {
        String message = new String(
            response.body(),
            java.nio.charset.StandardCharsets.UTF_8
        );
        if (message.length() > 500) {
            message = message.substring(0, 500);
        }
        return new IOException(
            operation + " failed with HTTP " + response.statusCode() + ": " + message
        );
    }
}
