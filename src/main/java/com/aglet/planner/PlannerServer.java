package com.aglet.planner;

import com.aglet.artifact.GridFsArtifactStore;
import com.aglet.messaging.RabbitMqPublisher;
import com.aglet.persistence.JobRepository;
import com.aglet.workload.WorkloadCatalog;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.DeliverCallback;
import com.rabbitmq.client.Return;
import com.rabbitmq.client.Delivery;

import java.io.IOException;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class PlannerServer implements AutoCloseable {
    private static final Logger LOGGER =
        Logger.getLogger(PlannerServer.class.getName());
    private static final long RETRY_DELAY_MILLIS = 1_000;
    private static final long CONFIRM_TIMEOUT_MILLIS = 5_000;

    private final GridFsArtifactStore artifactStore;
    private final Connection connection;
    private final Channel channel;
    private final PlannerRegistry plannerRegistry;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AtomicReference<Return> returnedMessage =
        new AtomicReference<>();

    private PlannerServer(
        GridFsArtifactStore artifactStore,
        Connection connection,
        Channel channel,
        PlannerRegistry plannerRegistry
    ) {
        this.artifactStore = artifactStore;
        this.connection = connection;
        this.channel = channel;
        this.plannerRegistry = plannerRegistry;
    }

    public static void main(String[] args) throws IOException, TimeoutException {
        GridFsArtifactStore artifactStore = new GridFsArtifactStore();
        Connection connection = null;
        try {
            ConnectionFactory factory = new ConnectionFactory();
            factory.setHost(environmentOrDefault("RABBITMQ_HOST", "127.0.0.1"));
            factory.setPort(integerEnvironmentOrDefault("RABBITMQ_PORT", 5672));
            factory.setUsername(requiredEnvironmentVariable("RABBITMQ_USER"));
            factory.setPassword(requiredEnvironmentVariable("RABBITMQ_PASSWORD"));
            connection = factory.newConnection("aglet-planner");
            Channel channel = connection.createChannel();

            channel.exchangeDeclare(RabbitMqPublisher.EXCHANGE, "direct", true);
            channel.exchangeDeclare(
                RabbitMqPublisher.DEAD_LETTER_EXCHANGE,
                "direct",
                true
            );
            channel.queueDeclare(
                RabbitMqPublisher.PLANNING_DEAD_LETTER_QUEUE,
                true,
                false,
                false,
                null
            );
            channel.queueBind(
                RabbitMqPublisher.PLANNING_DEAD_LETTER_QUEUE,
                RabbitMqPublisher.DEAD_LETTER_EXCHANGE,
                RabbitMqPublisher.PLANNING_DEAD_LETTER_ROUTING_KEY
            );
            channel.queueDeclare(
                RabbitMqPublisher.PLANNING_QUEUE,
                true,
                false,
                false,
                null
            );
            channel.queueBind(
                RabbitMqPublisher.PLANNING_QUEUE,
                RabbitMqPublisher.EXCHANGE,
                RabbitMqPublisher.PLANNING_ROUTING_KEY
            );
            channel.basicQos(1);
            channel.confirmSelect();

            JobRepository jobRepository = JobRepository.fromEnvironment();
            CsvPlanner csvPlanner = new CsvPlanner(
                jobRepository,
                artifactStore,
                integerEnvironmentOrDefault("AGLET_CSV_PARTITIONS", 8)
            );
            OcrPlanner ocrPlanner = new OcrPlanner(jobRepository);
            LlmPlanner llmPlanner = new LlmPlanner(jobRepository);
            PlannerRegistry plannerRegistry =
                new PlannerRegistry(List.of(
                    csvPlanner,
                    ocrPlanner,
                    llmPlanner
                ));
            WorkloadCatalog.builtIns().requirePlannerTypes(
                plannerRegistry.workloadTypes()
            );
            PlannerServer server = new PlannerServer(
                artifactStore,
                connection,
                channel,
                plannerRegistry
            );
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    server.close();
                } catch (IOException | TimeoutException e) {
                    LOGGER.log(Level.WARNING, "Could not cleanly stop planner.", e);
                }
            }));
            server.start();
            new CountDownLatch(1).await();
        } catch (IOException | TimeoutException | RuntimeException e) {
            artifactStore.close();
            if (connection != null && connection.isOpen()) {
                connection.close();
            }
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void start() throws IOException {
        DeliverCallback callback = (consumerTag, delivery) -> {
            try {
                handlePlanningMessage(
                    new String(delivery.getBody(), java.nio.charset.StandardCharsets.UTF_8)
                );
                channel.basicAck(delivery.getEnvelope().getDeliveryTag(), false);
            } catch (CsvPlanner.InvalidPlanningMessageException e) {
                LOGGER.log(Level.SEVERE, "Rejecting invalid planning message.", e);
                publishDeadLetter(delivery);
            } catch (Exception e) {
                LOGGER.log(
                    Level.SEVERE,
                    "Planning failed unexpectedly; RabbitMQ will redeliver the message.",
                    e
                );
                try {
                    Thread.sleep(RETRY_DELAY_MILLIS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                channel.basicNack(delivery.getEnvelope().getDeliveryTag(), false, true);
            }
        };
        channel.addReturnListener(returnedMessage::set);
        channel.basicConsume(
            RabbitMqPublisher.PLANNING_QUEUE,
            false,
            callback,
            consumerTag -> LOGGER.log(
                Level.WARNING,
                "Planner consumer was cancelled: {0}",
                consumerTag
            )
        );
        LOGGER.info("Planner is consuming CSV planning requests.");
    }

    private void handlePlanningMessage(String payload) throws SQLException {
        JsonNode event;
        try {
            event = objectMapper.readTree(payload);
        } catch (IOException e) {
            throw new CsvPlanner.InvalidPlanningMessageException(
                "Planning event is not valid JSON.",
                e
            );
        }
        JsonNode workloadTypeNode = event == null
            ? null
            : event.get("workloadType");
        if (workloadTypeNode == null || !workloadTypeNode.isTextual()
                || workloadTypeNode.asText().isBlank()) {
            throw new CsvPlanner.InvalidPlanningMessageException(
                "Planning event must include a workloadType."
            );
        }

        WorkloadPlanner planner = plannerRegistry
            .find(workloadTypeNode.asText().trim())
            .orElseThrow(() -> new CsvPlanner.InvalidPlanningMessageException(
                "No planner is registered for workloadType "
                    + workloadTypeNode.asText().trim() + "."
            ));
        planner.handle(payload);
    }

    private void publishDeadLetter(Delivery delivery) throws IOException {
        returnedMessage.set(null);
        try {
            channel.basicPublish(
                RabbitMqPublisher.DEAD_LETTER_EXCHANGE,
                RabbitMqPublisher.PLANNING_DEAD_LETTER_ROUTING_KEY,
                true,
                delivery.getProperties(),
                delivery.getBody()
            );
            if (!channel.waitForConfirms(CONFIRM_TIMEOUT_MILLIS)) {
                throw new IOException("RabbitMQ rejected a dead-letter message.");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while confirming a dead-letter message.", e);
        } catch (TimeoutException e) {
            throw new IOException("Timed out confirming a dead-letter message.", e);
        }

        Return returned = returnedMessage.getAndSet(null);
        if (returned != null) {
            throw new IOException(
                "RabbitMQ could not route invalid planning message to the dead-letter queue."
            );
        }
        channel.basicAck(delivery.getEnvelope().getDeliveryTag(), false);
    }

    @Override
    public void close() throws IOException, TimeoutException {
        try {
            if (channel.isOpen()) {
                channel.close();
            }
        } finally {
            try {
                if (connection.isOpen()) {
                    connection.close();
                }
            } finally {
                artifactStore.close();
            }
        }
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
            if (parsed < 1 || parsed > 64) {
                throw new IllegalStateException(
                    "Environment variable must be between 1 and 64: " + name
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
