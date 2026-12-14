package com.aglet.persistence;

import com.aglet.messaging.OutboxEvent;
import com.aglet.messaging.OutboxEventPublisher;

import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeoutException;

public final class OutboxRepository {
    private final String jdbcUrl;
    private final String username;
    private final String password;

    public OutboxRepository(String jdbcUrl, String username, String password) {
        this.jdbcUrl = jdbcUrl;
        this.username = username;
        this.password = password;
    }

    public static OutboxRepository fromEnvironment() {
        return new OutboxRepository(
            requiredEnvironmentVariable("AGLET_DB_URL"),
            requiredEnvironmentVariable("AGLET_DB_USER"),
            requiredEnvironmentVariable("AGLET_DB_PASSWORD")
        );
    }

    public int publishPendingBatch(
        OutboxEventPublisher publisher,
        int batchSize
    ) throws SQLException, IOException, InterruptedException, TimeoutException {
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize must be positive.");
        }

        try (Connection connection =
                 DriverManager.getConnection(jdbcUrl, username, password)) {
            connection.setAutoCommit(false);

            try {
                List<OutboxEvent> events = lockPendingEvents(connection, batchSize);
                for (OutboxEvent event : events) {
                    publisher.publish(event);
                    markPublished(connection, event.eventId());
                }
                connection.commit();
                return events.size();
            } catch (SQLException | IOException | InterruptedException
                     | TimeoutException | RuntimeException e) {
                rollback(connection, e);
                throw e;
            }
        }
    }

    private static List<OutboxEvent> lockPendingEvents(
        Connection connection,
        int batchSize
    ) throws SQLException {
        String sql = """
            SELECT id, job_id, event_type, payload
            FROM outbox_events
            WHERE published_at IS NULL
            ORDER BY created_at, id
            LIMIT ?
            FOR UPDATE SKIP LOCKED
            """;

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, batchSize);
            try (ResultSet resultSet = statement.executeQuery()) {
                List<OutboxEvent> events = new ArrayList<>();
                while (resultSet.next()) {
                    events.add(new OutboxEvent(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("job_id", UUID.class),
                        resultSet.getString("event_type"),
                        resultSet.getString("payload")
                    ));
                }
                return events;
            }
        }
    }

    private static void markPublished(
        Connection connection,
        UUID eventId
    ) throws SQLException {
        String sql = """
            UPDATE outbox_events
            SET published_at = ?
            WHERE id = ? AND published_at IS NULL
            """;

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setTimestamp(1, Timestamp.from(java.time.Instant.now()));
            statement.setObject(2, eventId);
            if (statement.executeUpdate() != 1) {
                throw new SQLException(
                    "Expected to mark one outbox event as published: " + eventId
                );
            }
        }
    }

    private static void rollback(Connection connection, Exception originalError) {
        try {
            connection.rollback();
        } catch (SQLException rollbackError) {
            originalError.addSuppressed(rollbackError);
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
