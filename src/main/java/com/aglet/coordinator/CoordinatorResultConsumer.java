package com.aglet.coordinator;

import com.aglet.messaging.RabbitMqPublisher;
import com.aglet.messaging.TaskResultParser;
import com.aglet.persistence.CoordinatorRepository;
import com.aglet.persistence.ResultApplyStatus;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.Delivery;
import com.rabbitmq.client.Return;

import java.io.IOException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class CoordinatorResultConsumer implements AutoCloseable {
    private static final Logger LOGGER =
        Logger.getLogger(CoordinatorResultConsumer.class.getName());
    private static final long IDLE_POLL_MILLIS = 500;
    private static final long FAILURE_RETRY_MILLIS = 1_000;
    private static final long CONFIRM_TIMEOUT_MILLIS = 5_000;

    private final CoordinatorRepository repository;
    private final CoordinatorLeadership leadership;
    private final ConnectionFactory connectionFactory;
    private final TaskResultParser parser = new TaskResultParser();
    private volatile boolean running;
    private Thread managerThread;
    private Connection connection;
    private Channel channel;

    public CoordinatorResultConsumer(
        CoordinatorRepository repository,
        CoordinatorLeadership leadership
    ) {
        this.repository = repository;
        this.leadership = leadership;
        connectionFactory = new ConnectionFactory();
        connectionFactory.setHost(environmentOrDefault("RABBITMQ_HOST", "127.0.0.1"));
        connectionFactory.setPort(integerEnvironmentOrDefault("RABBITMQ_PORT", 5672));
        connectionFactory.setUsername(requiredEnvironmentVariable("RABBITMQ_USER"));
        connectionFactory.setPassword(requiredEnvironmentVariable("RABBITMQ_PASSWORD"));
    }

    public void start() {
        if (running) {
            throw new IllegalStateException("Result consumer is already running.");
        }
        running = true;
        managerThread = new Thread(this::manageConsumer, "aglet-result-consumer");
        managerThread.setDaemon(false);
        managerThread.start();
    }

    @Override
    public void close() {
        running = false;
        if (managerThread != null) {
            managerThread.interrupt();
            try {
                managerThread.join(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        closeConsumer();
    }

    private void manageConsumer() {
        while (running) {
            if (!leadership.isLeader()) {
                closeConsumer();
                sleep(IDLE_POLL_MILLIS);
                continue;
            }
            if (channel == null || !channel.isOpen()
                    || connection == null || !connection.isOpen()) {
                closeConsumer();
                try {
                    openConsumer();
                } catch (IOException | TimeoutException | RuntimeException e) {
                    LOGGER.log(Level.SEVERE, "Could not start coordinator result consumer.", e);
                    closeConsumer();
                    sleep(FAILURE_RETRY_MILLIS);
                    continue;
                }
            }
            sleep(IDLE_POLL_MILLIS);
        }
        closeConsumer();
    }

    private void openConsumer() throws IOException, TimeoutException {
        Connection openedConnection = connectionFactory.newConnection(
            "aglet-coordinator-results"
        );
        Channel openedChannel = null;
        try {
            openedChannel = openedConnection.createChannel();
            openedChannel.exchangeDeclare(RabbitMqPublisher.EXCHANGE, "direct", true);
            openedChannel.exchangeDeclare(
                RabbitMqPublisher.DEAD_LETTER_EXCHANGE,
                "direct",
                true
            );
            openedChannel.queueDeclare(
                RabbitMqPublisher.RESULT_DEAD_LETTER_QUEUE,
                true,
                false,
                false,
                null
            );
            openedChannel.queueBind(
                RabbitMqPublisher.RESULT_DEAD_LETTER_QUEUE,
                RabbitMqPublisher.DEAD_LETTER_EXCHANGE,
                RabbitMqPublisher.RESULT_DEAD_LETTER_ROUTING_KEY
            );
            openedChannel.queueDeclare(
                RabbitMqPublisher.TASK_RESULT_QUEUE,
                true,
                false,
                false,
                null
            );
            openedChannel.queueBind(
                RabbitMqPublisher.TASK_RESULT_QUEUE,
                RabbitMqPublisher.EXCHANGE,
                RabbitMqPublisher.TASK_RESULT_ROUTING_KEY
            );
            openedChannel.basicQos(1);
            openedChannel.confirmSelect();
            AtomicReference<Return> returnedMessage = new AtomicReference<>();
            openedChannel.addReturnListener(returnedMessage::set);
            Channel callbackChannel = openedChannel;
            openedChannel.basicConsume(
                RabbitMqPublisher.TASK_RESULT_QUEUE,
                false,
                (consumerTag, delivery) -> handleDelivery(
                    callbackChannel,
                    returnedMessage,
                    delivery
                ),
                consumerTag -> LOGGER.log(
                    Level.WARNING,
                    "Coordinator result consumer was cancelled: {0}",
                    consumerTag
                )
            );
            connection = openedConnection;
            channel = openedChannel;
            LOGGER.info("Coordinator is consuming worker results.");
        } catch (IOException | RuntimeException e) {
            if (openedChannel != null && openedChannel.isOpen()) {
                try {
                    openedChannel.close();
                } catch (IOException | TimeoutException closeError) {
                    e.addSuppressed(closeError);
                }
            }
            if (openedConnection.isOpen()) {
                try {
                    openedConnection.close();
                } catch (IOException closeError) {
                    e.addSuppressed(closeError);
                }
            }
            throw e;
        }
    }

    private void handleDelivery(
        Channel callbackChannel,
        AtomicReference<Return> returnedMessage,
        Delivery delivery
    ) throws IOException {
        long deliveryTag = delivery.getEnvelope().getDeliveryTag();
        try {
            TaskResultParser parser = this.parser;
            var result = parser.parse(delivery.getBody());
            if (!leadership.isLeader()) {
                callbackChannel.basicNack(deliveryTag, false, true);
                return;
            }
            ResultApplyStatus status = repository.applyTaskResult(result);
            if (status == ResultApplyStatus.STALE) {
                LOGGER.log(
                    Level.WARNING,
                    "Discarding stale task result {0} for task {1}.",
                    new Object[] {result.eventId(), result.taskId()}
                );
            }
            callbackChannel.basicAck(deliveryTag, false);
        } catch (TaskResultParser.InvalidTaskResultException e) {
            LOGGER.log(Level.SEVERE, "Moving invalid result message to the dead-letter queue.", e);
            publishDeadLetter(callbackChannel, returnedMessage, delivery);
            callbackChannel.basicAck(deliveryTag, false);
        } catch (Exception e) {
            LOGGER.log(
                Level.SEVERE,
                "Could not apply worker result; RabbitMQ will redeliver it.",
                e
            );
            try {
                Thread.sleep(FAILURE_RETRY_MILLIS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            callbackChannel.basicNack(deliveryTag, false, true);
        }
    }

    private void publishDeadLetter(
        Channel callbackChannel,
        AtomicReference<Return> returnedMessage,
        Delivery delivery
    ) throws IOException {
        returnedMessage.set(null);
        try {
            callbackChannel.basicPublish(
                RabbitMqPublisher.DEAD_LETTER_EXCHANGE,
                RabbitMqPublisher.RESULT_DEAD_LETTER_ROUTING_KEY,
                true,
                delivery.getProperties(),
                delivery.getBody()
            );
            if (!callbackChannel.waitForConfirms(CONFIRM_TIMEOUT_MILLIS)) {
                throw new IOException("RabbitMQ rejected a dead-letter result.");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while confirming a dead-letter result.", e);
        } catch (TimeoutException e) {
            throw new IOException("Timed out confirming a dead-letter result.", e);
        }
        if (returnedMessage.getAndSet(null) != null) {
            throw new IOException(
                "RabbitMQ could not route invalid result to its dead-letter queue."
            );
        }
    }

    private void closeConsumer() {
        Channel previousChannel = channel;
        Connection previousConnection = connection;
        channel = null;
        connection = null;
        try {
            if (previousChannel != null && previousChannel.isOpen()) {
                previousChannel.close();
            }
        } catch (IOException | TimeoutException e) {
            LOGGER.log(Level.WARNING, "Could not close result consumer channel.", e);
        } finally {
            try {
                if (previousConnection != null && previousConnection.isOpen()) {
                    previousConnection.close();
                }
            } catch (IOException e) {
                LOGGER.log(Level.WARNING, "Could not close result consumer connection.", e);
            }
        }
    }

    private void sleep(long durationMillis) {
        try {
            Thread.sleep(durationMillis);
        } catch (InterruptedException e) {
            if (running) {
                LOGGER.log(Level.WARNING, "Result consumer manager was interrupted.", e);
            }
            running = false;
            Thread.currentThread().interrupt();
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
            return Integer.parseInt(value);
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
