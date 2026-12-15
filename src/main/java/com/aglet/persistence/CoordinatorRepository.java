package com.aglet.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

public final class CoordinatorRepository {
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final long MAX_RETRY_DELAY_SECONDS = 60;

    private final String jdbcUrl;
    private final String username;
    private final String password;
    private final SchedulerPolicy schedulerPolicy;

    public CoordinatorRepository(String jdbcUrl, String username, String password) {
        this(jdbcUrl, username, password, SchedulerPolicy.PRIORITY);
    }

    public CoordinatorRepository(
        String jdbcUrl,
        String username,
        String password,
        SchedulerPolicy schedulerPolicy
    ) {
        this.jdbcUrl = jdbcUrl;
        this.username = username;
        this.password = password;
        this.schedulerPolicy = Objects.requireNonNull(
            schedulerPolicy,
            "schedulerPolicy"
        );
    }

    public static CoordinatorRepository fromEnvironment() {
        return new CoordinatorRepository(
            requiredEnvironmentVariable("AGLET_DB_URL"),
            requiredEnvironmentVariable("AGLET_DB_USER"),
            requiredEnvironmentVariable("AGLET_DB_PASSWORD"),
            SchedulerPolicy.parse(
                System.getenv("AGLET_SCHEDULER_POLICY")
            )
        );
    }

    public void registerWorker(
        UUID workerId,
        String workerName,
        String capabilitiesJson
    ) throws SQLException {
        String sql = """
            INSERT INTO workers (id, worker_name, capabilities, status)
            VALUES (?, ?, ?::jsonb, 'ACTIVE')
            ON CONFLICT (id) DO UPDATE
            SET worker_name = EXCLUDED.worker_name,
                capabilities = EXCLUDED.capabilities,
                status = 'ACTIVE',
                last_heartbeat_at = now()
            """;
        try (Connection connection =
                 DriverManager.getConnection(jdbcUrl, username, password);
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, workerId);
            statement.setString(2, workerName);
            statement.setString(3, capabilitiesJson);
            statement.executeUpdate();
        }
    }

    public Optional<TaskClaim> claimTask(
        UUID taskId,
        UUID workerId,
        int dispatchGeneration,
        long coordinatorEpoch,
        Duration leaseDuration
    ) throws SQLException {
        requirePositiveLease(leaseDuration);
        if (dispatchGeneration < 1 || coordinatorEpoch < 1) {
            throw new IllegalArgumentException(
                "dispatchGeneration and coordinatorEpoch must be positive."
            );
        }

        try (Connection connection =
                 DriverManager.getConnection(jdbcUrl, username, password)) {
            connection.setAutoCommit(false);
            try {
                if (!isActiveWorker(connection, workerId)) {
                    connection.rollback();
                    return Optional.empty();
                }

                TaskRow task = lockTask(connection, taskId);
                if (task == null
                        || task.dispatchGeneration() != dispatchGeneration
                        || !isRunnableJobState(task.jobStatus())) {
                    connection.rollback();
                    return Optional.empty();
                }

                if ("RUNNING".equals(task.status())) {
                    Optional<TaskClaim> existing = findExistingClaim(
                        connection,
                        task,
                        taskId,
                        workerId,
                        dispatchGeneration
                    );
                    connection.commit();
                    return existing;
                }

                if (!("PENDING".equals(task.status())
                        || "RETRY_WAIT".equals(task.status()))
                        || task.attemptCount() >= task.maxAttempts()
                        || !isDue(connection, taskId)
                        || hasIncompleteDependencies(connection, taskId)
                        || !isRunnableJob(connection, task.jobId())) {
                    connection.rollback();
                    return Optional.empty();
                }

                TaskClaim claim = createClaim(
                    connection,
                    task,
                    taskId,
                    workerId,
                    dispatchGeneration,
                    coordinatorEpoch,
                    leaseDuration
                );
                connection.commit();
                return Optional.of(claim);
            } catch (SQLException | RuntimeException e) {
                rollback(connection, e);
                throw e;
            }
        }
    }

    public Optional<Instant> renewLease(
        UUID taskId,
        UUID workerId,
        UUID attemptId,
        long fencingToken,
        Duration leaseDuration
    ) throws SQLException {
        requirePositiveLease(leaseDuration);
        if (fencingToken < 1) {
            throw new IllegalArgumentException("fencingToken must be positive.");
        }

        try (Connection connection =
                 DriverManager.getConnection(jdbcUrl, username, password)) {
            connection.setAutoCommit(false);
            try {
                String sql = """
                    UPDATE task_attempts AS attempt
                    SET lease_expires_at =
                        now() + (? * interval '1 second')
                    FROM tasks AS task
                    JOIN jobs AS job ON job.id = task.job_id
                    WHERE attempt.id = ?
                      AND attempt.task_id = task.id
                      AND attempt.worker_id = ?
                      AND attempt.fencing_token = ?
                      AND attempt.status = 'RUNNING'
                      AND attempt.lease_expires_at > now()
                      AND task.id = ?
                      AND task.status = 'RUNNING'
                      AND task.current_fencing_token = attempt.fencing_token
                      AND job.status IN ('QUEUED', 'RUNNING')
                    RETURNING attempt.lease_expires_at
                    """;
                Timestamp expiry;
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    statement.setLong(1, leaseDuration.toSeconds());
                    statement.setObject(2, attemptId);
                    statement.setObject(3, workerId);
                    statement.setLong(4, fencingToken);
                    statement.setObject(5, taskId);
                    try (ResultSet resultSet = statement.executeQuery()) {
                        if (!resultSet.next()) {
                            connection.rollback();
                            return Optional.empty();
                        }
                        expiry = resultSet.getTimestamp("lease_expires_at");
                    }
                }
                updateWorkerHeartbeat(connection, workerId);
                connection.commit();
                return Optional.of(expiry.toInstant());
            } catch (SQLException | RuntimeException e) {
                rollback(connection, e);
                throw e;
            }
        }
    }

    public int dispatchReadyTasks(int batchSize) throws SQLException {
        requirePositiveBatchSize(batchSize);
        try (Connection connection =
                 DriverManager.getConnection(jdbcUrl, username, password)) {
            connection.setAutoCommit(false);
            try {
                int dispatched = dispatchReadyTasks(connection, batchSize);
                connection.commit();
                return dispatched;
            } catch (SQLException | RuntimeException e) {
                rollback(connection, e);
                throw e;
            }
        }
    }

    public ResultApplyStatus applyTaskResult(TaskResult result)
        throws SQLException {
        try (Connection connection =
                 DriverManager.getConnection(jdbcUrl, username, password)) {
            connection.setAutoCommit(false);
            try {
                TaskRow task = lockTask(connection, result.taskId());
                if (task == null || !task.jobId().equals(result.jobId())) {
                    connection.rollback();
                    return ResultApplyStatus.STALE;
                }

                AttemptRow attempt = lockAttempt(connection, result);
                if (attempt == null) {
                    connection.rollback();
                    return ResultApplyStatus.STALE;
                }
                if (!"RUNNING".equals(attempt.status())) {
                    connection.rollback();
                    return "SUCCEEDED".equals(attempt.status())
                            || "FAILED".equals(attempt.status())
                        ? ResultApplyStatus.DUPLICATE
                        : ResultApplyStatus.STALE;
                }
                if (!"RUNNING".equals(task.status())
                        || task.currentFencingToken() != result.fencingToken()
                        || !attempt.workerId().equals(result.workerId())
                        || attempt.fencingToken() != result.fencingToken()
                        || !attempt.leaseValid()
                        || !isRunnableJob(connection, result.jobId())) {
                    connection.rollback();
                    return ResultApplyStatus.STALE;
                }

                updateAttemptResult(connection, result);
                if (result.success()) {
                    markTaskSucceeded(connection, result);
                    dispatchReadyTasks(connection, 100);
                    markJobSucceededIfComplete(connection, result.jobId());
                } else if (result.retryable()
                        && task.attemptCount() < task.maxAttempts()) {
                    moveTaskToRetryWait(
                        connection,
                        result.taskId(),
                        result.fencingToken(),
                        task.attemptCount(),
                        result.errorMessage()
                    );
                } else {
                    markTaskFailed(
                        connection,
                        result.taskId(),
                        result.fencingToken(),
                        result.errorMessage()
                    );
                    failJob(connection, result.jobId(), result.errorMessage());
                }
                connection.commit();
                return ResultApplyStatus.APPLIED;
            } catch (SQLException | RuntimeException e) {
                rollback(connection, e);
                throw e;
            }
        }
    }

    public int expireLeases(int batchSize) throws SQLException {
        requirePositiveBatchSize(batchSize);
        try (Connection connection =
                 DriverManager.getConnection(jdbcUrl, username, password)) {
            connection.setAutoCommit(false);
            try {
                List<ExpiredAttempt> expired = lockExpiredAttempts(connection, batchSize);
                for (ExpiredAttempt attempt : expired) {
                    if (!isRunnableJobState(attempt.jobStatus())) {
                        cancelAttempt(
                            connection,
                            attempt.attemptId(),
                            attempt.jobStatus()
                        );
                        cancelTask(
                            connection,
                            attempt.taskId(),
                            attempt.jobStatus()
                        );
                        continue;
                    }
                    markAttemptLeaseExpired(connection, attempt.attemptId());
                    if (attempt.attemptCount() < attempt.maxAttempts()) {
                        moveTaskToRetryWait(connection, attempt);
                    } else {
                        failTask(connection, attempt);
                        failJob(connection, attempt.jobId());
                    }
                }
                connection.commit();
                return expired.size();
            } catch (SQLException | RuntimeException e) {
                rollback(connection, e);
                throw e;
            }
        }
    }

    public int closeTasksForTerminalJobs(int batchSize) throws SQLException {
        requirePositiveBatchSize(batchSize);
        try (Connection connection =
                 DriverManager.getConnection(jdbcUrl, username, password)) {
            connection.setAutoCommit(false);
            try {
                List<TerminalTask> tasks = lockTerminalTasks(connection, batchSize);
                for (TerminalTask task : tasks) {
                    cancelTask(connection, task.taskId(), task.jobStatus());
                    cancelRunningAttempts(
                        connection,
                        task.taskId(),
                        task.jobStatus()
                    );
                }
                connection.commit();
                return tasks.size();
            } catch (SQLException | RuntimeException e) {
                rollback(connection, e);
                throw e;
            }
        }
    }

    public int completeReadyJobs(int batchSize) throws SQLException {
        requirePositiveBatchSize(batchSize);
        String sql = """
            WITH ready_jobs AS (
                SELECT job.id
                FROM jobs AS job
                WHERE job.status IN ('QUEUED', 'RUNNING')
                  AND EXISTS (
                      SELECT 1 FROM tasks WHERE job_id = job.id
                  )
                  AND NOT EXISTS (
                      SELECT 1 FROM tasks
                      WHERE job_id = job.id AND status <> 'SUCCEEDED'
                  )
                ORDER BY job.updated_at, job.id
                LIMIT ?
                FOR UPDATE OF job SKIP LOCKED
            )
            UPDATE jobs AS job
            SET status = 'SUCCEEDED', updated_at = now()
            FROM ready_jobs
            WHERE job.id = ready_jobs.id
              AND job.status IN ('QUEUED', 'RUNNING')
            """;
        try (Connection connection =
                 DriverManager.getConnection(jdbcUrl, username, password);
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, batchSize);
            return statement.executeUpdate();
        }
    }

    public int markStaleWorkersLost(Duration heartbeatTimeout) throws SQLException {
        requirePositiveLease(heartbeatTimeout);
        String sql = """
            UPDATE workers
            SET status = 'LOST'
            WHERE status = 'ACTIVE'
              AND last_heartbeat_at < now() - (? * interval '1 second')
            """;
        try (Connection connection =
                 DriverManager.getConnection(jdbcUrl, username, password);
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, heartbeatTimeout.toSeconds());
            return statement.executeUpdate();
        }
    }

    private List<DispatchCandidate> lockDispatchCandidates(
        Connection connection,
        int batchSize
    ) throws SQLException {
        String sql = dispatchCandidatesSql();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, batchSize);
            try (ResultSet resultSet = statement.executeQuery()) {
                List<DispatchCandidate> candidates = new ArrayList<>();
                while (resultSet.next()) {
                    candidates.add(new DispatchCandidate(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("job_id", UUID.class),
                        resultSet.getString("task_type"),
                        resultSet.getString("parameters"),
                        resultSet.getString("input_artifact_refs"),
                        resultSet.getInt("assignment_generation")
                    ));
                }
                return candidates;
            }
        }
    }

    private String dispatchCandidatesSql() {
        if (schedulerPolicy == SchedulerPolicy.FAIR_SHARE) {
            return """
                WITH eligible_tasks AS (
                    SELECT task.id, task.job_id, task.priority, task.created_at,
                           ROW_NUMBER() OVER (
                               PARTITION BY task.job_id
                               ORDER BY task.priority DESC, task.created_at, task.id
                           ) AS job_rank,
                           (
                               SELECT COUNT(*)
                               FROM tasks AS in_flight
                               WHERE in_flight.job_id = task.job_id
                                 AND (
                                     in_flight.status = 'RUNNING'
                                     OR (
                                         in_flight.status IN ('PENDING', 'RETRY_WAIT')
                                         AND in_flight.assignment_generation
                                             > in_flight.attempt_count
                                     )
                                 )
                           ) AS outstanding_tasks
                    FROM tasks AS task
                    JOIN jobs AS job ON job.id = task.job_id
                    WHERE task.status IN ('PENDING', 'RETRY_WAIT')
                      AND task.next_attempt_at <= now()
                      AND task.assignment_generation <= task.attempt_count
                      AND job.status IN ('QUEUED', 'RUNNING')
                      AND NOT EXISTS (
                          SELECT 1
                          FROM task_dependencies AS dependency
                          JOIN tasks AS predecessor
                            ON predecessor.id = dependency.depends_on_task_id
                           AND predecessor.job_id = dependency.job_id
                          WHERE dependency.task_id = task.id
                            AND predecessor.status <> 'SUCCEEDED'
                      )
                )
                SELECT task.id, task.job_id, task.task_type, task.parameters::text,
                       task.input_artifact_refs::text, task.assignment_generation
                FROM eligible_tasks AS eligible
                JOIN tasks AS task ON task.id = eligible.id
                ORDER BY eligible.job_rank, eligible.outstanding_tasks,
                         task.priority DESC, task.created_at, task.id
                LIMIT ?
                FOR UPDATE OF task SKIP LOCKED
                """;
        }

        return """
            SELECT task.id, task.job_id, task.task_type, task.parameters::text,
                   task.input_artifact_refs::text, task.assignment_generation
            FROM tasks AS task
            JOIN jobs AS job ON job.id = task.job_id
            WHERE task.status IN ('PENDING', 'RETRY_WAIT')
              AND task.next_attempt_at <= now()
              AND task.assignment_generation <= task.attempt_count
              AND job.status IN ('QUEUED', 'RUNNING')
              AND NOT EXISTS (
                  SELECT 1
                  FROM task_dependencies AS dependency
                  JOIN tasks AS predecessor
                    ON predecessor.id = dependency.depends_on_task_id
                   AND predecessor.job_id = dependency.job_id
                  WHERE dependency.task_id = task.id
                    AND predecessor.status <> 'SUCCEEDED'
              )
            ORDER BY %s
            LIMIT ?
            FOR UPDATE OF task SKIP LOCKED
            """.formatted(schedulerPolicy.orderByClause());
    }

    private static void updateAssignmentGeneration(
        Connection connection,
        DispatchCandidate candidate,
        int generation
    ) throws SQLException {
        String sql = """
            UPDATE tasks
            SET assignment_generation = ?, updated_at = now()
            WHERE id = ? AND assignment_generation = ?
            """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, generation);
            statement.setObject(2, candidate.taskId());
            statement.setInt(3, candidate.assignmentGeneration());
            if (statement.executeUpdate() != 1) {
                throw new SQLException(
                    "Task dispatch generation changed while locked: "
                        + candidate.taskId()
                );
            }
        }
    }

    private static void insertDispatchEvent(
        Connection connection,
        DispatchCandidate candidate,
        int generation
    ) throws SQLException {
        UUID eventId = UUID.randomUUID();
        ObjectNode payload = OBJECT_MAPPER.createObjectNode();
        payload.put("eventId", eventId.toString());
        payload.put("eventType", "TASK_ASSIGNMENT_REQUESTED");
        payload.put("jobId", candidate.jobId().toString());
        payload.put("taskId", candidate.taskId().toString());
        payload.put("taskType", candidate.taskType());
        payload.put("dispatchGeneration", generation);
        try {
            payload.set("parameters", OBJECT_MAPPER.readTree(candidate.parametersJson()));
            payload.set(
                "inputArtifactRefs",
                OBJECT_MAPPER.readTree(candidate.inputArtifactRefsJson())
            );
            String sql = """
                INSERT INTO outbox_events (id, job_id, event_type, payload)
                VALUES (?, ?, 'TASK_ASSIGNMENT_REQUESTED', ?::jsonb)
                """;
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setObject(1, eventId);
                statement.setObject(2, candidate.jobId());
                statement.setString(3, OBJECT_MAPPER.writeValueAsString(payload));
                statement.executeUpdate();
            }
        } catch (JsonProcessingException e) {
            throw new SQLException(
                "Could not serialize dispatch event for task " + candidate.taskId(),
                e
            );
        }
    }

    private static List<ExpiredAttempt> lockExpiredAttempts(
        Connection connection,
        int batchSize
    ) throws SQLException {
        String sql = """
            SELECT attempt.id AS attempt_id, task.id AS task_id,
                   task.job_id, job.status AS job_status,
                   task.attempt_count, task.max_attempts,
                   task.current_fencing_token
            FROM task_attempts AS attempt
            JOIN tasks AS task
              ON task.id = attempt.task_id AND task.job_id = attempt.job_id
            JOIN jobs AS job ON job.id = task.job_id
            WHERE attempt.status = 'RUNNING'
              AND attempt.lease_expires_at <= now()
              AND task.status = 'RUNNING'
              AND task.current_fencing_token = attempt.fencing_token
            ORDER BY attempt.lease_expires_at, attempt.id
            LIMIT ?
            FOR UPDATE OF task, attempt SKIP LOCKED
            """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, batchSize);
            try (ResultSet resultSet = statement.executeQuery()) {
                List<ExpiredAttempt> expired = new ArrayList<>();
                while (resultSet.next()) {
                    expired.add(new ExpiredAttempt(
                        resultSet.getObject("attempt_id", UUID.class),
                        resultSet.getObject("task_id", UUID.class),
                        resultSet.getObject("job_id", UUID.class),
                        resultSet.getString("job_status"),
                        resultSet.getInt("attempt_count"),
                        resultSet.getInt("max_attempts"),
                        resultSet.getLong("current_fencing_token")
                    ));
                }
                return expired;
            }
        }
    }

    private static void markAttemptLeaseExpired(
        Connection connection,
        UUID attemptId
    ) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
            UPDATE task_attempts
            SET status = 'LEASE_EXPIRED',
                finished_at = now(),
                error_code = 'LEASE_EXPIRED',
                error_message = 'Worker lease expired.'
            WHERE id = ? AND status = 'RUNNING'
            """)) {
            statement.setObject(1, attemptId);
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Attempt stopped running: " + attemptId);
            }
        }
    }

    private static void cancelAttempt(
        Connection connection,
        UUID attemptId,
        String jobStatus
    ) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
            UPDATE task_attempts
            SET status = 'CANCELLED',
                finished_at = now(),
                error_code = ?,
                error_message = ?
            WHERE id = ? AND status = 'RUNNING'
            """)) {
            statement.setString(1, terminalTaskErrorCode(jobStatus));
            statement.setString(2, terminalTaskErrorMessage(jobStatus));
            statement.setObject(3, attemptId);
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Attempt stopped running: " + attemptId);
            }
        }
    }

    private static void cancelTask(
        Connection connection,
        UUID taskId,
        String jobStatus
    ) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
            UPDATE tasks
            SET status = 'CANCELLED',
                current_fencing_token = current_fencing_token + 1,
                failure_reason = ?,
                updated_at = now()
            WHERE id = ?
              AND status IN ('PENDING', 'RETRY_WAIT', 'RUNNING')
            """)) {
            statement.setString(1, terminalTaskErrorMessage(jobStatus));
            statement.setObject(2, taskId);
            statement.executeUpdate();
        }
    }

    private static List<TerminalTask> lockTerminalTasks(
        Connection connection,
        int batchSize
    ) throws SQLException {
        String sql = """
            SELECT task.id, job.status AS job_status
            FROM tasks AS task
            JOIN jobs AS job ON job.id = task.job_id
            WHERE job.status IN ('CANCELLED', 'FAILED')
              AND task.status IN ('PENDING', 'RETRY_WAIT', 'RUNNING')
            ORDER BY task.id
            LIMIT ?
            FOR UPDATE OF task SKIP LOCKED
            """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, batchSize);
            try (ResultSet resultSet = statement.executeQuery()) {
                List<TerminalTask> tasks = new ArrayList<>();
                while (resultSet.next()) {
                    tasks.add(new TerminalTask(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getString("job_status")
                    ));
                }
                return tasks;
            }
        }
    }

    private static void cancelRunningAttempts(
        Connection connection,
        UUID taskId,
        String jobStatus
    ) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
            UPDATE task_attempts
            SET status = 'CANCELLED',
                finished_at = now(),
                error_code = ?,
                error_message = ?
            WHERE task_id = ? AND status = 'RUNNING'
            """)) {
            statement.setString(1, terminalTaskErrorCode(jobStatus));
            statement.setString(2, terminalTaskErrorMessage(jobStatus));
            statement.setObject(3, taskId);
            statement.executeUpdate();
        }
    }

    private static String terminalTaskErrorCode(String jobStatus) {
        return "CANCELLED".equals(jobStatus) ? "JOB_CANCELLED" : "JOB_FAILED";
    }

    private static String terminalTaskErrorMessage(String jobStatus) {
        return "CANCELLED".equals(jobStatus)
            ? "Job was cancelled."
            : "Job failed before task completion.";
    }

    private static void moveTaskToRetryWait(
        Connection connection,
        ExpiredAttempt attempt
    ) throws SQLException {
        long retryDelay = retryDelaySeconds(attempt.attemptCount());
        String sql = """
            UPDATE tasks
            SET status = 'RETRY_WAIT',
                next_attempt_at = now() + (? * interval '1 second'),
                failure_reason = 'Worker lease expired.',
                updated_at = now()
            WHERE id = ? AND status = 'RUNNING'
              AND current_fencing_token = ?
            """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, retryDelay);
            statement.setObject(2, attempt.taskId());
            statement.setLong(3, attempt.fencingToken());
            if (statement.executeUpdate() != 1) {
                throw new SQLException(
                    "Task stopped running before lease recovery: " + attempt.taskId()
                );
            }
        }
    }

    private static void failTask(
        Connection connection,
        ExpiredAttempt attempt
    ) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
            UPDATE tasks
            SET status = 'FAILED',
                failure_reason = 'Worker lease expired and retry limit was reached.',
                updated_at = now()
            WHERE id = ? AND status = 'RUNNING'
              AND current_fencing_token = ?
            """)) {
            statement.setObject(1, attempt.taskId());
            statement.setLong(2, attempt.fencingToken());
            if (statement.executeUpdate() != 1) {
                throw new SQLException(
                    "Task stopped running before terminal failure: " + attempt.taskId()
                );
            }
        }
    }

    private static void failJob(Connection connection, UUID jobId)
        throws SQLException {
        failJob(connection, jobId, "A task exhausted its execution attempts.");
    }

    private static void failJob(Connection connection, UUID jobId, String reason)
        throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
            UPDATE jobs
            SET status = 'FAILED',
                failure_reason = ?,
                updated_at = now()
            WHERE id = ? AND status IN ('QUEUED', 'RUNNING')
            """)) {
            statement.setString(1, boundedFailureReason(reason));
            statement.setObject(2, jobId);
            statement.executeUpdate();
        }
    }

    private int dispatchReadyTasks(
        Connection connection,
        int batchSize
    ) throws SQLException {
        List<DispatchCandidate> candidates =
            lockDispatchCandidates(connection, batchSize);
        for (DispatchCandidate candidate : candidates) {
            int generation = candidate.assignmentGeneration() + 1;
            updateAssignmentGeneration(connection, candidate, generation);
            insertDispatchEvent(connection, candidate, generation);
        }
        return candidates.size();
    }

    private static AttemptRow lockAttempt(
        Connection connection,
        TaskResult result
    ) throws SQLException {
        String sql = """
            SELECT worker_id, status, fencing_token, lease_expires_at,
                   lease_expires_at > now() AS lease_valid
            FROM task_attempts
            WHERE id = ? AND task_id = ? AND job_id = ?
            FOR UPDATE
            """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, result.attemptId());
            statement.setObject(2, result.taskId());
            statement.setObject(3, result.jobId());
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return null;
                }
                return new AttemptRow(
                    resultSet.getObject("worker_id", UUID.class),
                    resultSet.getString("status"),
                    resultSet.getLong("fencing_token"),
                    resultSet.getTimestamp("lease_expires_at").toInstant(),
                    resultSet.getBoolean("lease_valid")
                );
            }
        }
    }

    private static void updateAttemptResult(
        Connection connection,
        TaskResult result
    ) throws SQLException {
        String sql = """
            UPDATE task_attempts
            SET status = ?,
                finished_at = now(),
                result_payload = ?::jsonb,
                output_artifact_refs = ?::jsonb,
                error_code = ?,
                error_message = ?
            WHERE id = ? AND status = 'RUNNING'
            """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, result.success() ? "SUCCEEDED" : "FAILED");
            statement.setString(2, result.resultPayloadJson());
            statement.setString(3, result.outputArtifactRefsJson());
            statement.setString(4, result.errorCode());
            statement.setString(
                5,
                result.success() ? null : boundedFailureReason(result.errorMessage())
            );
            statement.setObject(6, result.attemptId());
            if (statement.executeUpdate() != 1) {
                throw new SQLException(
                    "Task attempt stopped running before its result was applied."
                );
            }
        }
    }

    private static void markTaskSucceeded(
        Connection connection,
        TaskResult result
    ) throws SQLException {
        String sql = """
            UPDATE tasks
            SET status = 'SUCCEEDED',
                result_payload = ?::jsonb,
                output_artifact_refs = ?::jsonb,
                failure_reason = NULL,
                updated_at = now()
            WHERE id = ? AND status = 'RUNNING'
              AND current_fencing_token = ?
            """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, result.resultPayloadJson());
            statement.setString(2, result.outputArtifactRefsJson());
            statement.setObject(3, result.taskId());
            statement.setLong(4, result.fencingToken());
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Task stopped running before success was applied.");
            }
        }
    }

    private static void moveTaskToRetryWait(
        Connection connection,
        UUID taskId,
        long fencingToken,
        int attemptCount,
        String reason
    ) throws SQLException {
        String sql = """
            UPDATE tasks
            SET status = 'RETRY_WAIT',
                next_attempt_at = now() + (? * interval '1 second'),
                failure_reason = ?,
                updated_at = now()
            WHERE id = ? AND status = 'RUNNING'
              AND current_fencing_token = ?
            """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, retryDelaySeconds(attemptCount));
            statement.setString(2, boundedFailureReason(reason));
            statement.setObject(3, taskId);
            statement.setLong(4, fencingToken);
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Task stopped running before retry was scheduled.");
            }
        }
    }

    private static void markTaskFailed(
        Connection connection,
        UUID taskId,
        long fencingToken,
        String reason
    ) throws SQLException {
        String sql = """
            UPDATE tasks
            SET status = 'FAILED',
                failure_reason = ?,
                updated_at = now()
            WHERE id = ? AND status = 'RUNNING'
              AND current_fencing_token = ?
            """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, boundedFailureReason(reason));
            statement.setObject(2, taskId);
            statement.setLong(3, fencingToken);
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Task stopped running before failure was applied.");
            }
        }
    }

    private static void markJobSucceededIfComplete(
        Connection connection,
        UUID jobId
    ) throws SQLException {
        String sql = """
            UPDATE jobs
            SET status = 'SUCCEEDED', updated_at = now()
            WHERE id = ?
              AND status IN ('QUEUED', 'RUNNING')
              AND EXISTS (SELECT 1 FROM tasks WHERE job_id = ?)
              AND NOT EXISTS (
                  SELECT 1 FROM tasks
                  WHERE job_id = ? AND status <> 'SUCCEEDED'
              )
            """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, jobId);
            statement.setObject(2, jobId);
            statement.setObject(3, jobId);
            statement.executeUpdate();
        }
    }

    private static String boundedFailureReason(String reason) {
        if (reason == null || reason.isBlank()) {
            return "Task execution failed.";
        }
        return reason.length() <= 2_000 ? reason : reason.substring(0, 2_000);
    }

    private static long retryDelaySeconds(int attemptCount) {
        int exponent = Math.max(0, Math.min(attemptCount - 1, 5));
        long ceiling = Math.min(MAX_RETRY_DELAY_SECONDS, 2L << exponent);
        return ThreadLocalRandom.current().nextLong(
            Math.max(1, ceiling / 2),
            ceiling + 1
        );
    }

    private static void requirePositiveBatchSize(int batchSize) {
        if (batchSize < 1 || batchSize > 1_000) {
            throw new IllegalArgumentException(
                "batchSize must be between 1 and 1000."
            );
        }
    }

    private static TaskClaim createClaim(
        Connection connection,
        TaskRow task,
        UUID taskId,
        UUID workerId,
        int dispatchGeneration,
        long coordinatorEpoch,
        Duration leaseDuration
    ) throws SQLException {
        String updateTask = """
            UPDATE tasks
            SET status = 'RUNNING',
                attempt_count = attempt_count + 1,
                current_fencing_token = current_fencing_token + 1,
                updated_at = now()
            WHERE id = ?
              AND assignment_generation = ?
              AND status IN ('PENDING', 'RETRY_WAIT')
              AND next_attempt_at <= now()
            RETURNING attempt_count, current_fencing_token
            """;
        int attemptNumber;
        long fencingToken;
        try (PreparedStatement statement = connection.prepareStatement(updateTask)) {
            statement.setObject(1, taskId);
            statement.setInt(2, dispatchGeneration);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    throw new SQLException(
                        "Task stopped being claimable while locked: " + taskId
                    );
                }
                attemptNumber = resultSet.getInt("attempt_count");
                fencingToken = resultSet.getLong("current_fencing_token");
            }
        }

        UUID attemptId = UUID.randomUUID();
        Timestamp leaseExpiry;
        String insertAttempt = """
            INSERT INTO task_attempts (
                id, job_id, task_id, worker_id, attempt_number,
                fencing_token, lease_expires_at, coordinator_epoch
            )
            VALUES (
                ?, ?, ?, ?, ?, ?, now() + (? * interval '1 second'), ?
            )
            RETURNING lease_expires_at
            """;
        try (PreparedStatement statement = connection.prepareStatement(insertAttempt)) {
            statement.setObject(1, attemptId);
            statement.setObject(2, task.jobId());
            statement.setObject(3, taskId);
            statement.setObject(4, workerId);
            statement.setInt(5, attemptNumber);
            statement.setLong(6, fencingToken);
            statement.setLong(7, leaseDuration.toSeconds());
            statement.setLong(8, coordinatorEpoch);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    throw new SQLException(
                        "Could not read lease expiry for task attempt " + attemptId
                    );
                }
                leaseExpiry = resultSet.getTimestamp("lease_expires_at");
            }
        }

        updateWorkerHeartbeat(connection, workerId);
        try (PreparedStatement statement = connection.prepareStatement("""
            UPDATE jobs
            SET status = 'RUNNING', updated_at = now()
            WHERE id = ? AND status = 'QUEUED'
            """)) {
            statement.setObject(1, task.jobId());
            statement.executeUpdate();
        }

        return new TaskClaim(
            task.jobId(),
            taskId,
            workerId,
            attemptId,
            attemptNumber,
            dispatchGeneration,
            fencingToken,
            coordinatorEpoch,
            leaseExpiry.toInstant(),
            task.taskType(),
            task.parametersJson(),
            task.inputArtifactRefsJson()
        );
    }

    private static Optional<TaskClaim> findExistingClaim(
        Connection connection,
        TaskRow task,
        UUID taskId,
        UUID workerId,
        int dispatchGeneration
    ) throws SQLException {
        String sql = """
            SELECT id, attempt_number, fencing_token, coordinator_epoch,
                   lease_expires_at
            FROM task_attempts
            WHERE task_id = ?
              AND worker_id = ?
              AND fencing_token = ?
              AND status = 'RUNNING'
              AND lease_expires_at > now()
            """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, taskId);
            statement.setObject(2, workerId);
            statement.setLong(3, task.currentFencingToken());
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return Optional.empty();
                }
                return Optional.of(new TaskClaim(
                    task.jobId(),
                    taskId,
                    workerId,
                    resultSet.getObject("id", UUID.class),
                    resultSet.getInt("attempt_number"),
                    dispatchGeneration,
                    resultSet.getLong("fencing_token"),
                    resultSet.getLong("coordinator_epoch"),
                    resultSet.getTimestamp("lease_expires_at").toInstant(),
                    task.taskType(),
                    task.parametersJson(),
                    task.inputArtifactRefsJson()
                ));
            }
        }
    }

    private static TaskRow lockTask(Connection connection, UUID taskId)
        throws SQLException {
        String sql = """
            SELECT task.job_id, task.status, task.task_type,
                   task.parameters::text AS parameters_json,
                   task.input_artifact_refs::text AS input_artifact_refs_json,
                   task.attempt_count, task.max_attempts,
                   task.current_fencing_token, task.assignment_generation,
                   job.status AS job_status
            FROM tasks AS task
            JOIN jobs AS job ON job.id = task.job_id
            WHERE task.id = ?
            FOR UPDATE OF task
            """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, taskId);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return null;
                }
                return new TaskRow(
                    resultSet.getObject("job_id", UUID.class),
                    resultSet.getString("status"),
                    resultSet.getString("job_status"),
                    resultSet.getString("task_type"),
                    resultSet.getString("parameters_json"),
                    resultSet.getString("input_artifact_refs_json"),
                    resultSet.getInt("attempt_count"),
                    resultSet.getInt("max_attempts"),
                    resultSet.getLong("current_fencing_token"),
                    resultSet.getInt("assignment_generation")
                );
            }
        }
    }

    private static boolean isActiveWorker(Connection connection, UUID workerId)
        throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
            SELECT 1 FROM workers WHERE id = ? AND status = 'ACTIVE'
            """)) {
            statement.setObject(1, workerId);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    private static boolean isRunnableJobState(String state) {
        return "QUEUED".equals(state) || "RUNNING".equals(state);
    }

    private static boolean isRunnableJob(Connection connection, UUID jobId)
        throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
            SELECT status
            FROM jobs
            WHERE id = ?
            FOR SHARE
            """)) {
            statement.setObject(1, jobId);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next()
                    && isRunnableJobState(resultSet.getString("status"));
            }
        }
    }

    private static boolean isDue(Connection connection, UUID taskId)
        throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
            SELECT next_attempt_at <= now() FROM tasks WHERE id = ?
            """)) {
            statement.setObject(1, taskId);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() && resultSet.getBoolean(1);
            }
        }
    }

    private static boolean hasIncompleteDependencies(
        Connection connection,
        UUID taskId
    ) throws SQLException {
        String sql = """
            SELECT EXISTS (
                SELECT 1
                FROM task_dependencies AS dependency
                JOIN tasks AS predecessor
                  ON predecessor.id = dependency.depends_on_task_id
                 AND predecessor.job_id = dependency.job_id
                WHERE dependency.task_id = ?
                  AND predecessor.status <> 'SUCCEEDED'
            )
            """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, taskId);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() && resultSet.getBoolean(1);
            }
        }
    }

    private static void updateWorkerHeartbeat(
        Connection connection,
        UUID workerId
    ) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
            UPDATE workers SET last_heartbeat_at = now()
            WHERE id = ? AND status = 'ACTIVE'
            """)) {
            statement.setObject(1, workerId);
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Worker is no longer active: " + workerId);
            }
        }
    }

    private static void requirePositiveLease(Duration leaseDuration) {
        if (leaseDuration == null || leaseDuration.isNegative()
                || leaseDuration.isZero() || leaseDuration.getNano() != 0) {
            throw new IllegalArgumentException(
                "Lease duration must be a positive whole number of seconds."
            );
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

    private record TaskRow(
        UUID jobId,
        String status,
        String jobStatus,
        String taskType,
        String parametersJson,
        String inputArtifactRefsJson,
        int attemptCount,
        int maxAttempts,
        long currentFencingToken,
        int dispatchGeneration
    ) { }

    private record DispatchCandidate(
        UUID taskId,
        UUID jobId,
        String taskType,
        String parametersJson,
        String inputArtifactRefsJson,
        int assignmentGeneration
    ) { }

    private record ExpiredAttempt(
        UUID attemptId,
        UUID taskId,
        UUID jobId,
        String jobStatus,
        int attemptCount,
        int maxAttempts,
        long fencingToken
    ) { }

    private record TerminalTask(UUID taskId, String jobStatus) { }

    private record AttemptRow(
        UUID workerId,
        String status,
        long fencingToken,
        Instant leaseExpiresAt,
        boolean leaseValid
    ) { }
}
