package com.aglet.aggregation;

import com.aglet.domain.Task;
import com.aglet.domain.TaskState;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class ResultAggregator {

    public Map<UUID, Object> aggregate(List<Task> tasks) {
        Map<UUID, Object> results = new LinkedHashMap<>();

        for (Task task : tasks) {
            if (task.getState() != TaskState.COMPLETED) {
                throw new IllegalStateException(
                        "Cannot aggregate incomplete task: " + task.getTaskId());
            }
            results.put(task.getTaskId(), task.getResult());
        }

        return Collections.unmodifiableMap(results);
    }
}
