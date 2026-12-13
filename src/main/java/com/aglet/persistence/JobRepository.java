package com.aglet.persistence;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.Optional;
import java.util.UUID;

public final class JobRepository {
    private final String jdbcUrl;
    private final String username;
    private final String password;

    public JobRepository(String jdbcUrl, String username, String password) {
        this.jdbcUrl = jdbcUrl;
        this.username = username;
        this.password = password;
    }

    public static JobRepository fromEnvironment() {
        return new JobRepository(
            requiredEnvironmentVariable("AGLET_DB_URL"),
            requiredEnvironmentVariable("AGLET_DB_USER"),
            requiredEnvironmentVariable("AGLET_DB_PASSWORD")
        );
    }

    public void createJob(
        UUID jobId,
        String workloadType,
        String requestPayload,
        UUID eventId,
        String eventPayload
    ) throws SQLException {
        try (Connection connection =
                 DriverManager.getConnection(jdbcUrl, username, password)) {
            connection.setAutoCommit(false);

            try {
                insertJob(connection, jobId, workloadType, requestPayload);
                insertPlanningEvent(connection, eventId, jobId, eventPayload);
                connection.commit();
            } catch (SQLException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    public Optional<JobSummary> findById(UUID jobId) throws SQLException {
        String sql = """
            SELECT id, workload_type, status, created_at
            FROM jobs
            WHERE id = ?
            """;

        try (Connection connection =
                 DriverManager.getConnection(jdbcUrl, username, password);
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, jobId);

            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return Optional.empty();
                }

                Timestamp createdAt = resultSet.getTimestamp("created_at");
                return Optional.of(new JobSummary(
                    resultSet.getObject("id", UUID.class),
                    resultSet.getString("workload_type"),
                    resultSet.getString("status"),
                    createdAt.toInstant()
                ));
            }
        }
    }

    private static void insertJob(
        Connection connection,
        UUID jobId,
        String workloadType,
        String requestPayload
    ) throws SQLException {
        String sql = """
            INSERT INTO jobs (id, workload_type, request_payload)
            VALUES (?, ?, ?::jsonb)
            """;

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, jobId);
            statement.setString(2, workloadType);
            statement.setString(3, requestPayload);
            statement.executeUpdate();
        }
    }

    private static void insertPlanningEvent(
        Connection connection,
        UUID eventId,
        UUID jobId,
        String eventPayload
    ) throws SQLException {
        String sql = """
            INSERT INTO outbox_events (id, job_id, event_type, payload)
            VALUES (?, ?, 'JOB_PLANNING_REQUESTED', ?::jsonb)
            """;

        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, eventId);
            statement.setObject(2, jobId);
            statement.setString(3, eventPayload);
            statement.executeUpdate();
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
