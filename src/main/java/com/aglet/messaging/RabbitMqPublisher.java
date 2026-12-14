package com.aglet.messaging;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.Return;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

public final class RabbitMqPublisher implements OutboxEventPublisher, AutoCloseable {
    public static final String EXCHANGE = "aglet.events";
    public static final String PLANNING_QUEUE = "aglet.planning.requests";
    public static final String PLANNING_ROUTING_KEY = "planning.requested";
    public static final String TASK_ASSIGNMENT_QUEUE = "aglet.worker.tasks";
    public static final String TASK_ASSIGNMENT_ROUTING_KEY = "task.assignment.requested";
    public static final String TASK_ASSIGNMENT_DEAD_LETTER_QUEUE =
        "aglet.tasks.dead";
    public static final String TASK_ASSIGNMENT_DEAD_LETTER_ROUTING_KEY =
        "task.assignment.dead";
    public static final String TASK_RESULT_QUEUE = "aglet.task.results";
    public static final String TASK_RESULT_ROUTING_KEY = "task.result.reported";
    public static final String DEAD_LETTER_EXCHANGE = "aglet.dead";
    public static final String PLANNING_DEAD_LETTER_QUEUE = "aglet.planning.dead";
    public static final String PLANNING_DEAD_LETTER_ROUTING_KEY = "planning.dead";
    public static final String RESULT_DEAD_LETTER_QUEUE = "aglet.results.dead";
    public static final String RESULT_DEAD_LETTER_ROUTING_KEY = "result.dead";
    private static final long CONFIRM_TIMEOUT_MILLIS = 5_000;

    private final ConnectionFactory factory;
    private final AtomicReference<Return> returnedMessage =
        new AtomicReference<>();
    private Connection connection;
    private Channel channel;

    public RabbitMqPublisher() {
        factory = new ConnectionFactory();
        factory.setHost(environmentOrDefault("RABBITMQ_HOST", "127.0.0.1"));
        factory.setPort(integerEnvironmentOrDefault("RABBITMQ_PORT", 5672));
        factory.setUsername(requiredEnvironmentVariable("RABBITMQ_USER"));
        factory.setPassword(requiredEnvironmentVariable("RABBITMQ_PASSWORD"));
    }

    @Override
    public synchronized void publish(OutboxEvent event)
        throws IOException, InterruptedException, TimeoutException {
        ensureConnected();
        String routingKey = routingKeyFor(event.eventType());
        returnedMessage.set(null);

        AMQP.BasicProperties properties = new AMQP.BasicProperties.Builder()
            .contentType("application/json")
            .deliveryMode(2)
            .messageId(event.eventId().toString())
            .type(event.eventType())
            .correlationId(event.jobId().toString())
            .build();

        try {
            channel.basicPublish(
                EXCHANGE,
                routingKey,
                true,
                properties,
                event.payload().getBytes(StandardCharsets.UTF_8)
            );
            if (!channel.waitForConfirms(CONFIRM_TIMEOUT_MILLIS)) {
                throw new IOException(
                    "RabbitMQ negatively acknowledged outbox event "
                        + event.eventId()
                );
            }

            Return returned = returnedMessage.getAndSet(null);
            if (returned != null) {
                throw new IOException(
                    "RabbitMQ could not route outbox event " + event.eventId()
                        + " using routing key " + returned.getRoutingKey()
                );
            }
        } catch (IOException | TimeoutException e) {
            disconnect(e);
            throw e;
        }
    }

    @Override
    public synchronized void close() throws IOException, TimeoutException {
        closeChannelAndConnection();
    }

    private void ensureConnected() throws IOException, TimeoutException {
        if (connection != null && connection.isOpen()
                && channel != null && channel.isOpen()) {
            return;
        }

        closeChannelAndConnection();
        connection = factory.newConnection("aglet-outbox-relay");
        try {
            channel = connection.createChannel();
            channel.exchangeDeclare(EXCHANGE, "direct", true);
            channel.exchangeDeclare(DEAD_LETTER_EXCHANGE, "direct", true);
            channel.queueDeclare(
                PLANNING_DEAD_LETTER_QUEUE,
                true,
                false,
                false,
                null
            );
            channel.queueBind(
                PLANNING_DEAD_LETTER_QUEUE,
                DEAD_LETTER_EXCHANGE,
                PLANNING_DEAD_LETTER_ROUTING_KEY
            );
            channel.queueDeclare(
                PLANNING_QUEUE,
                true,
                false,
                false,
                null
            );
            channel.queueBind(PLANNING_QUEUE, EXCHANGE, PLANNING_ROUTING_KEY);
            channel.queueDeclare(
                TASK_ASSIGNMENT_DEAD_LETTER_QUEUE,
                true,
                false,
                false,
                null
            );
            channel.queueBind(
                TASK_ASSIGNMENT_DEAD_LETTER_QUEUE,
                DEAD_LETTER_EXCHANGE,
                TASK_ASSIGNMENT_DEAD_LETTER_ROUTING_KEY
            );
            channel.queueDeclare(TASK_ASSIGNMENT_QUEUE, true, false, false, null);
            channel.queueBind(
                TASK_ASSIGNMENT_QUEUE,
                EXCHANGE,
                TASK_ASSIGNMENT_ROUTING_KEY
            );
            channel.queueDeclare(TASK_RESULT_QUEUE, true, false, false, null);
            channel.queueBind(
                TASK_RESULT_QUEUE,
                EXCHANGE,
                TASK_RESULT_ROUTING_KEY
            );
            channel.queueDeclare(
                RESULT_DEAD_LETTER_QUEUE,
                true,
                false,
                false,
                null
            );
            channel.queueBind(
                RESULT_DEAD_LETTER_QUEUE,
                DEAD_LETTER_EXCHANGE,
                RESULT_DEAD_LETTER_ROUTING_KEY
            );
            channel.confirmSelect();
            channel.addReturnListener(returnedMessage::set);
        } catch (IOException | RuntimeException e) {
            try {
                closeChannelAndConnection();
            } catch (IOException | TimeoutException closeError) {
                e.addSuppressed(closeError);
            }
            throw e;
        }
    }

    private void disconnect(Exception originalError) {
        try {
            closeChannelAndConnection();
        } catch (IOException | TimeoutException closeError) {
            originalError.addSuppressed(closeError);
        }
    }

    private void closeChannelAndConnection()
        throws IOException, TimeoutException {
        Channel previousChannel = channel;
        Connection previousConnection = connection;
        channel = null;
        connection = null;

        try {
            if (previousChannel != null && previousChannel.isOpen()) {
                previousChannel.close();
            }
        } finally {
            if (previousConnection != null && previousConnection.isOpen()) {
                previousConnection.close();
            }
        }
    }

    private static String routingKeyFor(String eventType) {
        if ("JOB_PLANNING_REQUESTED".equals(eventType)) {
            return PLANNING_ROUTING_KEY;
        }
        if ("TASK_ASSIGNMENT_REQUESTED".equals(eventType)) {
            return TASK_ASSIGNMENT_ROUTING_KEY;
        }
        if ("TASK_RESULT_REPORTED".equals(eventType)) {
            return TASK_RESULT_ROUTING_KEY;
        }
        throw new IllegalArgumentException(
            "No RabbitMQ routing key configured for event type: " + eventType
        );
    }

    private static String environmentOrDefault(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value;
    }

    private static int integerEnvironmentOrDefault(
        String name,
        int defaultValue
    ) {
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
