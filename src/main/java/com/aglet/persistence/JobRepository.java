package com.aglet.persistence;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.List;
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
            SELECT id, workload_type, status, created_at, failure_reason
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
                    createdAt.toInstant(),
                    resultSet.getString("failure_reason")
                ));
            }
        }
    }

    public JobCancelStatus cancelJob(UUID jobId) throws SQLException {
        String sql = """
            UPDATE jobs
            SET status = 'CANCELLED',
                cancellation_requested_at = now(),
                updated_at = now()
            WHERE id = ?
              AND status IN ('PLANNING', 'QUEUED', 'RUNNING')
            """;
        try (Connection connection =
                 DriverManager.getConnection(jdbcUrl, username, password);
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, jobId);
            if (statement.executeUpdate() == 1) {
                return JobCancelStatus.CANCELLED;
            }
        }

        try (Connection connection =
                 DriverManager.getConnection(jdbcUrl, username, password);
             PreparedStatement statement = connection.prepareStatement(
                 "SELECT status FROM jobs WHERE id = ?"
             )) {
            statement.setObject(1, jobId);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return JobCancelStatus.NOT_FOUND;
                }
                return "CANCELLED".equals(resultSet.getString("status"))
                    ? JobCancelStatus.ALREADY_CANCELLED
                    : JobCancelStatus.TERMINAL;
            }
        }
    }

    public List<TaskSummary> findTasks(UUID jobId) throws SQLException {
        String sql = """
            SELECT id, task_type, status, attempt_count, max_attempts,
                   result_payload::text AS result_payload_json,
                   output_artifact_refs::text AS output_artifact_refs_json,
                   failure_reason
            FROM tasks
            WHERE job_id = ?
            ORDER BY task_key, id
            """;
        try (Connection connection =
                 DriverManager.getConnection(jdbcUrl, username, password);
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, jobId);
            try (ResultSet resultSet = statement.executeQuery()) {
                List<TaskSummary> tasks = new java.util.ArrayList<>();
                while (resultSet.next()) {
                    tasks.add(new TaskSummary(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getString("task_type"),
                        resultSet.getString("status"),
                        resultSet.getInt("attempt_count"),
                        resultSet.getInt("max_attempts"),
                        resultSet.getString("result_payload_json"),
                        resultSet.getString("output_artifact_refs_json"),
                        resultSet.getString("failure_reason")
                    ));
                }
                return List.copyOf(tasks);
            }
        }
    }

    public boolean persistTaskPlan(UUID jobId, List<PlannedTask> tasks)
        throws SQLException {
        if (tasks.isEmpty()) {
            throw new IllegalArgumentException("A task plan must contain at least one task.");
        }

        try (Connection connection =
                 DriverManager.getConnection(jdbcUrl, username, password)) {
            connection.setAutoCommit(false);
            try {
                if (!lockPlanningJob(connection, jobId)) {
                    connection.rollback();
                    return false;
                }

                for (PlannedTask task : tasks) {
                    insertTask(connection, jobId, task);
                    insertAssignmentEvent(connection, jobId, task);
                }
                markJobQueued(connection, jobId);
                connection.commit();
                return true;
            } catch (SQLException | RuntimeException e) {
                rollback(connection, e);
                throw e;
            }
        }
    }

    public boolean isPlanning(UUID jobId) throws SQLException {
        String sql = "SELECT 1 FROM jobs WHERE id = ? AND status = 'PLANNING'";
        try (Connection connection =
                 DriverManager.getConnection(jdbcUrl, username, password);
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, jobId);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    public boolean markPlanningFailed(UUID jobId, String reason)
        throws SQLException {
        String sql = """
            UPDATE jobs
            SET status = 'PLANNING_FAILED',
                failure_reason = ?,
                updated_at = now()
            WHERE id = ? AND status = 'PLANNING'
            """;

        try (Connection connection =
                 DriverManager.getConnection(jdbcUrl, username, password);
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, reason);
            statement.setObject(2, jobId);
            return statement.executeUpdate() == 1;
        }
    }

    private static boolean lockPlanningJob(Connection connection, UUID jobId)
        throws SQLException {
        String sql = "SELECT status FROM jobs WHERE id = ? FOR UPDATE";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, jobId);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next()
                    && "PLANNING".equals(resultSet.getString("status"));
            }
        }
    }

    private static void insertTask(
        Connection connection,
        UUID jobId,
        PlannedTask task
    ) throws SQLException {
        String sql = """
            INSERT INTO tasks (
                id, job_id, task_key, task_type, parameters,
                input_artifact_refs, max_attempts, assignment_generation
            )
            VALUES (?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, 1)
            """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, task.taskId());
            statement.setObject(2, jobId);
            statement.setString(3, task.taskKey());
            statement.setString(4, task.taskType());
            statement.setString(5, task.parametersJson());
            statement.setString(6, task.inputArtifactRefsJson());
            statement.setInt(7, task.maxAttempts());
            statement.executeUpdate();
        }
    }

    private static void insertAssignmentEvent(
        Connection connection,
        UUID jobId,
        PlannedTask task
    ) throws SQLException {
        String sql = """
            INSERT INTO outbox_events (id, job_id, event_type, payload)
            VALUES (?, ?, 'TASK_ASSIGNMENT_REQUESTED', ?::jsonb)
            """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, task.assignmentEventId());
            statement.setObject(2, jobId);
            statement.setString(3, task.assignmentPayloadJson());
            statement.executeUpdate();
        }
    }

    private static void markJobQueued(Connection connection, UUID jobId)
        throws SQLException {
        String sql = """
            UPDATE jobs
            SET status = 'QUEUED', updated_at = now()
            WHERE id = ? AND status = 'PLANNING'
            """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, jobId);
            if (statement.executeUpdate() != 1) {
                throw new SQLException(
                    "Job stopped being eligible for planning: " + jobId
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
