package com.aglet.worker;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public final class WorkerTaskRegistry {
    private final Map<String, WorkerTaskHandler> handlers;

    public WorkerTaskRegistry(
        Collection<? extends WorkerTaskHandler> taskHandlers
    ) {
        Map<String, WorkerTaskHandler> indexed = new LinkedHashMap<>();
        for (WorkerTaskHandler handler : taskHandlers) {
            String taskType = handler.taskType();
            if (taskType == null || taskType.isBlank()) {
                throw new IllegalArgumentException(
                    "Worker task type must not be blank."
                );
            }
            if (indexed.putIfAbsent(taskType, handler) != null) {
                throw new IllegalArgumentException(
                    "Duplicate worker handler for task type: " + taskType
                );
            }
        }
        handlers = Map.copyOf(indexed);
    }

    public static WorkerTaskRegistry builtIns() {
        return new WorkerTaskRegistry(
            List.of(
                new CsvReconciliationHandler(),
                new OcrDocumentHandler(),
                new LlmExtractionHandler()
            )
        );
    }

    public Optional<WorkerTaskHandler> find(String taskType) {
        return Optional.ofNullable(handlers.get(taskType));
    }

    public Set<String> taskTypes() {
        return handlers.keySet();
    }
}
