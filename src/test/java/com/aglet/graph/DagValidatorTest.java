package com.aglet.graph;

import com.aglet.domain.Task;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DagValidatorTest {

    private final DagValidator validator = new DagValidator();

    @Test
    void acceptsTasksWithValidDependencies() {
        UUID jobId = UUID.randomUUID();
        Task first = new Task(jobId, List.of(), "first", 0);
        Task second = new Task(jobId, List.of(first.getTaskId()), "second", 0);

        assertDoesNotThrow(() -> validator.validate(List.of(first, second)));
    }

    @Test
    void rejectsMissingDependencies() {
        Task task = new Task(
                UUID.randomUUID(),
                List.of(UUID.randomUUID()),
                "orphan",
                0);

        assertThrows(
                IllegalArgumentException.class,
                () -> validator.validate(List.of(task)));
    }
}
