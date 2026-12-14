package com.aglet.messaging;

import com.aglet.persistence.TaskResult;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TaskResultParserTest {
    private final TaskResultParser parser = new TaskResultParser();

    @Test
    void parsesAValidSuccessfulResult() {
        UUID eventId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        UUID taskId = UUID.randomUUID();
        UUID workerId = UUID.randomUUID();
        UUID attemptId = UUID.randomUUID();
        String payload = """
            {
              "eventId": "%s",
              "eventType": "TASK_RESULT_REPORTED",
              "jobId": "%s",
              "taskId": "%s",
              "workerId": "%s",
              "attemptId": "%s",
              "fencingToken": 12,
              "success": true,
              "retryable": false,
              "resultPayload": {"matched": 4},
              "outputArtifactRefs": ["artifact-1"]
            }
            """.formatted(eventId, jobId, taskId, workerId, attemptId);

        TaskResult result = parser.parse(payload.getBytes(StandardCharsets.UTF_8));

        assertEquals(eventId, result.eventId());
        assertEquals(jobId, result.jobId());
        assertEquals(taskId, result.taskId());
        assertEquals(workerId, result.workerId());
        assertEquals(attemptId, result.attemptId());
        assertEquals(12, result.fencingToken());
        assertTrue(result.success());
        assertFalse(result.retryable());
        assertTrue(result.resultPayloadJson().contains("\"matched\":4"));
        assertEquals("[\"artifact-1\"]", result.outputArtifactRefsJson());
    }

    @Test
    void rejectsFailedResultsWithoutRetryClassificationDetails() {
        String payload = """
            {
              "eventId": "%s",
              "eventType": "TASK_RESULT_REPORTED",
              "jobId": "%s",
              "taskId": "%s",
              "workerId": "%s",
              "attemptId": "%s",
              "fencingToken": 1,
              "success": false,
              "retryable": true,
              "resultPayload": {},
              "outputArtifactRefs": []
            }
            """.formatted(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID()
            );

        assertThrows(
            TaskResultParser.InvalidTaskResultException.class,
            () -> parser.parse(payload.getBytes(StandardCharsets.UTF_8))
        );
    }

    @Test
    void rejectsSuccessMarkedRetryable() {
        String payload = """
            {
              "eventId": "%s",
              "eventType": "TASK_RESULT_REPORTED",
              "jobId": "%s",
              "taskId": "%s",
              "workerId": "%s",
              "attemptId": "%s",
              "fencingToken": 1,
              "success": true,
              "retryable": true,
              "resultPayload": {},
              "outputArtifactRefs": []
            }
            """.formatted(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID()
            );

        assertThrows(
            TaskResultParser.InvalidTaskResultException.class,
            () -> parser.parse(payload.getBytes(StandardCharsets.UTF_8))
        );
    }
}
