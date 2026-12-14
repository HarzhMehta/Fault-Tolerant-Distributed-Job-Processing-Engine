package com.aglet.worker;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TaskAssignmentParserTest {
    private final TaskAssignmentParser parser = new TaskAssignmentParser();

    @Test
    void parsesAValidAssignmentEnvelope() {
        UUID eventId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        UUID taskId = UUID.randomUUID();
        String payload = """
            {
              "eventId": "%s",
              "eventType": "TASK_ASSIGNMENT_REQUESTED",
              "jobId": "%s",
              "taskId": "%s",
              "taskType": "CSV_RECONCILE_PARTITION",
              "dispatchGeneration": 3,
              "parameters": {"partitionIndex": 2},
              "inputArtifactRefs": [
                {"role": "bankStatement", "artifactRef": "abc123"},
                {"role": "ledger", "artifactRef": "def456"}
              ]
            }
            """.formatted(eventId, jobId, taskId);

        TaskAssignment assignment = parser.parse(
            payload.getBytes(StandardCharsets.UTF_8)
        );

        assertEquals(eventId, assignment.eventId());
        assertEquals(jobId, assignment.jobId());
        assertEquals(taskId, assignment.taskId());
        assertEquals("CSV_RECONCILE_PARTITION", assignment.taskType());
        assertEquals(3, assignment.dispatchGeneration());
    }

    @Test
    void rejectsFractionalDispatchGeneration() {
        String payload = """
            {
              "eventId": "%s",
              "eventType": "TASK_ASSIGNMENT_REQUESTED",
              "jobId": "%s",
              "taskId": "%s",
              "taskType": "CSV_RECONCILE_PARTITION",
              "dispatchGeneration": 1.5,
              "parameters": {},
              "inputArtifactRefs": []
            }
            """.formatted(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());

        assertThrows(
            TaskAssignmentParser.InvalidTaskAssignmentException.class,
            () -> parser.parse(payload.getBytes(StandardCharsets.UTF_8))
        );
    }
}
