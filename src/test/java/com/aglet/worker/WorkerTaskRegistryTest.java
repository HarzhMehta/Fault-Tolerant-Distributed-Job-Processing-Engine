package com.aglet.worker;

import com.aglet.artifact.GridFsArtifactStore;
import com.aglet.persistence.TaskClaim;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkerTaskRegistryTest {
    @Test
    void builtInsRegisterCsvReconciliation() {
        WorkerTaskRegistry registry = WorkerTaskRegistry.builtIns();

        assertTrue(registry.find(CsvReconciliationHandler.TASK_TYPE).isPresent());
        assertTrue(registry.find(OcrDocumentHandler.TASK_TYPE).isPresent());
        assertTrue(registry.find(LlmExtractionHandler.TASK_TYPE).isPresent());
        assertTrue(registry.find("unknown-task").isEmpty());
    }

    @Test
    void rejectsDuplicateTaskTypes() {
        assertThrows(
            IllegalArgumentException.class,
            () -> new WorkerTaskRegistry(List.of(
                handler("example"),
                handler("example")
            ))
        );
    }

    @Test
    void taskTypesExposeRegisteredHandlers() {
        WorkerTaskRegistry registry =
            new WorkerTaskRegistry(List.of(handler("example")));

        assertEquals(Set.of("example"), registry.taskTypes());
    }

    private WorkerTaskHandler handler(String type) {
        return new WorkerTaskHandler() {
            @Override
            public String taskType() {
                return type;
            }

            @Override
            public TaskOutcome execute(
                TaskClaim claim,
                Path workDirectory,
                GridFsArtifactStore artifactStore
            ) throws IOException {
                return new TaskOutcome(Map.of(), List.of());
            }
        };
    }
}
