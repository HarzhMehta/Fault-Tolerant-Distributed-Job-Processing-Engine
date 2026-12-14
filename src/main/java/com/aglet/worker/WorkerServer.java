package com.aglet.worker;

import com.aglet.artifact.GridFsArtifactStore;
import com.aglet.messaging.RabbitMqPublisher;
import com.aglet.persistence.TaskClaim;
import com.aglet.workload.csv.CsvReconciliationTask;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mongodb.MongoException;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.Delivery;
import com.rabbitmq.client.Return;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class WorkerServer implements AutoCloseable {
    private static final Logger LOGGER =
        Logger.getLogger(WorkerServer.class.getName());
    private static final long REGISTRATION_INTERVAL_SECONDS = 20;
    private static final long RETRY_DELAY_MILLIS = 1_000;
    private static final long CONFIRM_TIMEOUT_MILLIS = 5_000;
    private static final int MAX_ASSIGNMENT_BYTES = 1_048_576;

    private final UUID workerId;
    private final String workerName;
    private final int concurrency;
    private final long leaseSeconds;
    private final CoordinatorHttpClient coordinator;
    private final GridFsArtifactStore artifactStore;
    private final TaskResultPublisher resultPublisher;
    private final TaskAssignmentParser assignmentParser =
        new TaskAssignmentParser();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ExecutorService taskExecutor;
    private final ScheduledExecutorService scheduler;
    private final Semaphore availableSlots;
    private final Set<UUID> runningAttempts = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean running = new AtomicBoolean();
    private final Connection rabbitConnection;
    private final Channel consumerChannel;
    private final AtomicReference<Return> returnedMessage =
        new AtomicReference<>();

    private WorkerServer(
        UUID workerId,
        String workerName,
        int concurrency,
        long leaseSeconds,
        CoordinatorHttpClient coordinator,
        GridFsArtifactStore artifactStore,
        TaskResultPublisher resultPublisher,
        Connection rabbitConnection,
        Channel consumerChannel
    ) {
        this.workerId = workerId;
        this.workerName = workerName;
        this.concurrency = concurrency;
        this.leaseSeconds = leaseSeconds;
        this.coordinator = coordinator;
        this.artifactStore = artifactStore;
        this.resultPublisher = resultPublisher;
        this.rabbitConnection = rabbitConnection;
        this.consumerChannel = consumerChannel;
        taskExecutor = Executors.newFixedThreadPool(concurrency, runnable -> {
            Thread thread = new Thread(runnable, "aglet-worker-task");
            thread.setDaemon(false);
            return thread;
        });
        scheduler = Executors.newScheduledThreadPool(
            Math.min(concurrency + 1, 8),
            runnable -> {
                Thread thread = new Thread(runnable, "aglet-worker-control");
                thread.setDaemon(false);
                return thread;
            }
        );
        availableSlots = new Semaphore(concurrency);
    }

    public static void main(String[] args) throws Exception {
        WorkerServer worker = createFromEnvironment();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                worker.close();
            } catch (Exception e) {
                LOGGER.log(Level.WARNING, "Could not cleanly stop worker.", e);
            }
        }));
        worker.start();
        LOGGER.log(Level.INFO, "Worker {0} started.", worker.workerId);
        new CountDownLatch(1).await();
    }

    private static WorkerServer createFromEnvironment()
        throws IOException, TimeoutException {
        UUID workerId;
        try {
            workerId = UUID.fromString(requiredEnvironmentVariable("AGLET_WORKER_ID"));
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(
                "AGLET_WORKER_ID must be a UUID.",
                e
            );
        }
        String workerName = environmentOrDefault(
            "AGLET_WORKER_NAME",
            "worker-" + workerId
        );
        int concurrency = integerEnvironmentOrDefault(
            "AGLET_WORKER_CONCURRENCY",
            2,
            1,
            128
        );
        long leaseSeconds = integerEnvironmentOrDefault(
            "AGLET_TASK_LEASE_SECONDS",
            30,
            10,
            600
        );
        CoordinatorHttpClient coordinator = new CoordinatorHttpClient(
            environmentOrDefault(
                "COORDINATOR_ENDPOINTS",
                "http://" + environmentOrDefault(
                    "COORDINATOR_HOST",
                    "127.0.0.1"
                ) + ":" + integerEnvironmentOrDefault(
                    "COORDINATOR_PORT",
                    8081,
                    1,
                    65_535
                )
            ),
            requiredEnvironmentVariable("AGLET_CONTROL_TOKEN")
        );
        GridFsArtifactStore artifactStore = null;
        TaskResultPublisher resultPublisher = null;
        Connection connection = null;
        try {
            artifactStore = new GridFsArtifactStore();
            resultPublisher = new TaskResultPublisher();
            ConnectionFactory factory = new ConnectionFactory();
            factory.setHost(environmentOrDefault("RABBITMQ_HOST", "127.0.0.1"));
            factory.setPort(integerEnvironmentOrDefault(
                "RABBITMQ_PORT",
                5672,
                1,
                65_535
            ));
            factory.setUsername(requiredEnvironmentVariable("RABBITMQ_USER"));
            factory.setPassword(requiredEnvironmentVariable("RABBITMQ_PASSWORD"));
            connection = factory.newConnection("aglet-worker-" + workerId);
            Channel channel = connection.createChannel();
            declareQueues(channel);
            return new WorkerServer(
                workerId,
                workerName,
                concurrency,
                leaseSeconds,
                coordinator,
                artifactStore,
                resultPublisher,
                connection,
                channel
            );
        } catch (IOException | TimeoutException | RuntimeException e) {
            if (resultPublisher != null) {
                try {
                    resultPublisher.close();
                } catch (IOException | TimeoutException closeError) {
                    e.addSuppressed(closeError);
                }
            }
            if (artifactStore != null) {
                artifactStore.close();
            }
            if (connection != null && connection.isOpen()) {
                try {
                    connection.close();
                } catch (IOException closeError) {
                    e.addSuppressed(closeError);
                }
            }
            throw e;
        }
    }

    public void start() throws IOException, InterruptedException {
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("Worker is already running.");
        }
        coordinator.registerWorker(
            workerId,
            workerName,
            workerCapabilities()
        );
        consumerChannel.basicQos(concurrency);
        consumerChannel.confirmSelect();
        consumerChannel.addReturnListener(returnedMessage::set);
        consumerChannel.basicConsume(
            RabbitMqPublisher.TASK_ASSIGNMENT_QUEUE,
            false,
            (consumerTag, delivery) -> handleAssignment(delivery),
            consumerTag -> LOGGER.log(
                Level.WARNING,
                "Worker assignment consumer was cancelled: {0}",
                consumerTag
            )
        );
        scheduler.scheduleWithFixedDelay(
            this::refreshRegistration,
            REGISTRATION_INTERVAL_SECONDS,
            REGISTRATION_INTERVAL_SECONDS,
            TimeUnit.SECONDS
        );
        LOGGER.info("Worker is consuming task assignments.");
    }

    @Override
    public void close() throws IOException, TimeoutException {
        running.set(false);
        Exception closeFailure = null;
        try {
            if (consumerChannel.isOpen()) {
                consumerChannel.close();
            }
        } catch (IOException | TimeoutException e) {
            closeFailure = e;
        }
        taskExecutor.shutdown();
        try {
            if (!taskExecutor.awaitTermination(leaseSeconds, TimeUnit.SECONDS)) {
                taskExecutor.shutdownNow();
                if (!taskExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                    LOGGER.warning("Worker tasks did not stop within five seconds.");
                }
            }
        } catch (InterruptedException e) {
            taskExecutor.shutdownNow();
            Thread.currentThread().interrupt();
            closeFailure = appendFailure(closeFailure, e);
        } finally {
            scheduler.shutdownNow();
            try {
                resultPublisher.close();
            } catch (IOException | TimeoutException e) {
                closeFailure = appendFailure(closeFailure, e);
            } finally {
                try {
                    if (rabbitConnection.isOpen()) {
                        rabbitConnection.close();
                    }
                } catch (IOException e) {
                    closeFailure = appendFailure(closeFailure, e);
                } finally {
                    artifactStore.close();
                }
            }
        }
        if (closeFailure instanceof IOException e) {
            throw e;
        }
        if (closeFailure instanceof TimeoutException e) {
            throw e;
        }
        if (closeFailure != null) {
            throw new IOException("Could not cleanly stop worker.", closeFailure);
        }
    }

    private void handleAssignment(Delivery delivery) {
        long deliveryTag = delivery.getEnvelope().getDeliveryTag();
        if (!availableSlots.tryAcquire()) {
            nackWithDelay(deliveryTag);
            return;
        }

        TaskAssignment assignment;
        try {
            if (delivery.getBody().length > MAX_ASSIGNMENT_BYTES) {
                throw new TaskAssignmentParser.InvalidTaskAssignmentException(
                    "Assignment message is too large."
                );
            }
            assignment = assignmentParser.parse(delivery.getBody());
        } catch (TaskAssignmentParser.InvalidTaskAssignmentException e) {
            availableSlots.release();
            LOGGER.log(Level.SEVERE, "Moving invalid task assignment to dead letter.", e);
            try {
                publishDeadLetter(delivery);
                consumerChannel.basicAck(deliveryTag, false);
            } catch (IOException e1) {
                LOGGER.log(Level.SEVERE, "Could not dead-letter invalid assignment.", e1);
                nackWithDelay(deliveryTag);
            }
            return;
        }

        TaskClaim claim;
        try {
            claim = coordinator.claimTask(assignment, workerId);
        } catch (IOException | InterruptedException e) {
            availableSlots.release();
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            LOGGER.log(
                Level.WARNING,
                "Could not claim task; assignment will be retried.",
                e
            );
            nackWithDelay(deliveryTag);
            return;
        }
        if (claim == null) {
            availableSlots.release();
            try {
                consumerChannel.basicAck(deliveryTag, false);
            } catch (IOException e) {
                LOGGER.log(Level.WARNING, "Could not acknowledge stale assignment.", e);
            }
            return;
        }
        if (!assignment.taskType().equals(claim.taskType())) {
            availableSlots.release();
            LOGGER.severe("Claimed task type did not match its assignment.");
            try {
                consumerChannel.basicAck(deliveryTag, false);
            } catch (IOException e) {
                LOGGER.log(
                    Level.WARNING,
                    "Could not acknowledge an assignment with a mismatched task type.",
                    e
                );
            }
            return;
        }
        if (!runningAttempts.add(claim.attemptId())) {
            availableSlots.release();
            try {
                consumerChannel.basicAck(deliveryTag, false);
            } catch (IOException e) {
                LOGGER.log(Level.WARNING, "Could not acknowledge duplicate assignment.", e);
            }
            return;
        }

        try {
            consumerChannel.basicAck(deliveryTag, false);
            taskExecutor.execute(() -> executeClaim(claim));
        } catch (IOException | RuntimeException e) {
            cleanupAttempt(claim.attemptId());
            LOGGER.log(
                Level.SEVERE,
                "Could not start claimed task; lease recovery will make it runnable again.",
                e
            );
        }
    }

    private void executeClaim(TaskClaim claim) {
        AtomicBoolean leaseValid = new AtomicBoolean(true);
        long heartbeatSeconds = Math.max(1, leaseSeconds / 3);
        ScheduledFuture<?> heartbeat = scheduler.scheduleAtFixedRate(
            () -> renewLease(claim, leaseValid),
            heartbeatSeconds,
            heartbeatSeconds,
            TimeUnit.SECONDS
        );
        Path workDirectory = null;
        try {
            workDirectory = Files.createTempDirectory(
                "aglet-task-" + claim.taskId() + "-"
            );
            TaskOutcome outcome = executeCsvTask(claim, workDirectory);
            if (leaseValid.get()) {
                resultPublisher.publishSuccess(
                    claim,
                    outcome.counts(),
                    List.of(outcome.outputArtifactRef())
                );
            } else {
                LOGGER.log(
                    Level.WARNING,
                    "Not publishing result for task {0}; its lease is no longer valid.",
                    claim.taskId()
                );
            }
        } catch (Exception e) {
            if (leaseValid.get()) {
                try {
                    boolean retryable = e instanceof IOException
                        || e instanceof MongoException;
                    resultPublisher.publishFailure(
                        claim,
                        errorCode(e),
                        boundedMessage(e),
                        retryable
                    );
                } catch (Exception publishError) {
                    LOGGER.log(
                        Level.SEVERE,
                        "Could not publish task failure; its lease will expire for recovery.",
                        publishError
                    );
                }
            } else {
                LOGGER.log(
                    Level.WARNING,
                    "Task failed after its lease was lost; waiting for coordinator recovery.",
                    e
                );
            }
        } finally {
            heartbeat.cancel(true);
            if (workDirectory != null) {
                deleteTemporaryFiles(workDirectory);
            }
            cleanupAttempt(claim.attemptId());
        }
    }

    private TaskOutcome executeCsvTask(TaskClaim claim, Path workDirectory)
        throws IOException {
        if (!"CSV_RECONCILE_PARTITION".equals(claim.taskType())) {
            throw new UnsupportedOperationException(
                "Unsupported task type: " + claim.taskType()
            );
        }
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
        String artifactRef = artifactStore.upload(
            resultFile,
            filename,
            "text/csv"
        ).toHexString();
        return new TaskOutcome(summary.counts(), artifactRef);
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
                if (!Set.of("bankStatement", "ledger").contains(role)
                        || parsed.putIfAbsent(role, artifactRef) != null) {
                    throw new IllegalArgumentException(
                        "Claim contains an unknown or duplicate artifact role."
                    );
                }
            }
            if (!parsed.keySet().equals(Set.of("bankStatement", "ledger"))) {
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

    private void renewLease(TaskClaim claim, AtomicBoolean leaseValid) {
        if (!leaseValid.get()) {
            return;
        }
        try {
            if (!coordinator.renewLease(claim)) {
                leaseValid.set(false);
                LOGGER.log(
                    Level.WARNING,
                    "Coordinator rejected lease renewal for task {0}.",
                    claim.taskId()
                );
            }
        } catch (IOException e) {
            leaseValid.set(false);
            LOGGER.log(
                Level.WARNING,
                "Could not renew task lease; task result will be fenced.",
                e
            );
        } catch (InterruptedException e) {
            leaseValid.set(false);
            Thread.currentThread().interrupt();
        }
    }

    private void refreshRegistration() {
        if (!running.get()) {
            return;
        }
        try {
            coordinator.registerWorker(
                workerId,
                workerName,
                workerCapabilities()
            );
        } catch (IOException e) {
            LOGGER.log(
                Level.WARNING,
                "Could not refresh worker registration; will retry.",
                e
            );
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private ObjectNode workerCapabilities() {
        ObjectNode capabilities = objectMapper.createObjectNode();
        capabilities.putArray("taskTypes").add("CSV_RECONCILE_PARTITION");
        capabilities.put("concurrency", concurrency);
        return capabilities;
    }

    private void publishDeadLetter(Delivery delivery) throws IOException {
        returnedMessage.set(null);
        try {
            consumerChannel.basicPublish(
                RabbitMqPublisher.DEAD_LETTER_EXCHANGE,
                RabbitMqPublisher.TASK_ASSIGNMENT_DEAD_LETTER_ROUTING_KEY,
                true,
                delivery.getProperties(),
                delivery.getBody()
            );
            if (!consumerChannel.waitForConfirms(CONFIRM_TIMEOUT_MILLIS)) {
                throw new IOException(
                    "RabbitMQ rejected a dead-letter task assignment."
                );
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(
                "Interrupted while confirming a dead-letter task assignment.",
                e
            );
        } catch (TimeoutException e) {
            throw new IOException(
                "Timed out confirming a dead-letter task assignment.",
                e
            );
        }
        if (returnedMessage.getAndSet(null) != null) {
            throw new IOException(
                "RabbitMQ could not route invalid assignment to its dead-letter queue."
            );
        }
    }

    private void nackWithDelay(long deliveryTag) {
        try {
            Thread.sleep(RETRY_DELAY_MILLIS);
            consumerChannel.basicNack(deliveryTag, false, true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            try {
                consumerChannel.basicNack(deliveryTag, false, true);
            } catch (IOException nackError) {
                e.addSuppressed(nackError);
                LOGGER.log(Level.WARNING, "Could not requeue task assignment.", e);
            }
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "Could not requeue task assignment.", e);
        }
    }

    private void cleanupAttempt(UUID attemptId) {
        if (runningAttempts.remove(attemptId)) {
            availableSlots.release();
        }
    }

    private Exception appendFailure(Exception current, Exception next) {
        if (current == null) {
            return next;
        }
        current.addSuppressed(next);
        return current;
    }

    private void deleteTemporaryFiles(Path directory) {
        try (var files = Files.walk(directory)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(file);
            }
        } catch (IOException e) {
            LOGGER.log(
                Level.WARNING,
                "Could not remove temporary worker files in " + directory,
                e
            );
        }
    }

    private String errorCode(Exception error) {
        if (error instanceof UnsupportedOperationException) {
            return "UNSUPPORTED_TASK_TYPE";
        }
        if (error instanceof IllegalArgumentException) {
            return "INVALID_TASK_INPUT";
        }
        if (error instanceof IOException || error instanceof MongoException) {
            return "ARTIFACT_STORE_UNAVAILABLE";
        }
        return "WORKER_EXECUTION_FAILED";
    }

    private String boundedMessage(Exception error) {
        String message = error.getMessage();
        if (message == null || message.isBlank()) {
            message = error.getClass().getSimpleName();
        }
        return message.length() <= 2_000
            ? message
            : message.substring(0, 2_000);
    }

    private static void declareQueues(Channel channel) throws IOException {
        channel.exchangeDeclare(RabbitMqPublisher.EXCHANGE, "direct", true);
        channel.exchangeDeclare(
            RabbitMqPublisher.DEAD_LETTER_EXCHANGE,
            "direct",
            true
        );
        channel.queueDeclare(
            RabbitMqPublisher.TASK_ASSIGNMENT_QUEUE,
            true,
            false,
            false,
            null
        );
        channel.queueBind(
            RabbitMqPublisher.TASK_ASSIGNMENT_QUEUE,
            RabbitMqPublisher.EXCHANGE,
            RabbitMqPublisher.TASK_ASSIGNMENT_ROUTING_KEY
        );
        channel.queueDeclare(
            RabbitMqPublisher.TASK_ASSIGNMENT_DEAD_LETTER_QUEUE,
            true,
            false,
            false,
            null
        );
        channel.queueBind(
            RabbitMqPublisher.TASK_ASSIGNMENT_DEAD_LETTER_QUEUE,
            RabbitMqPublisher.DEAD_LETTER_EXCHANGE,
            RabbitMqPublisher.TASK_ASSIGNMENT_DEAD_LETTER_ROUTING_KEY
        );
    }

    private static String environmentOrDefault(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value;
    }

    private static int integerEnvironmentOrDefault(
        String name,
        int defaultValue,
        int minimum,
        int maximum
    ) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        try {
            int parsed = Integer.parseInt(value);
            if (parsed < minimum || parsed > maximum) {
                throw new IllegalStateException(
                    "Environment variable must be between "
                        + minimum + " and " + maximum + ": " + name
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

    private record TaskOutcome(
        Map<String, Integer> counts,
        String outputArtifactRef
    ) { }
}
