package com.aglet.service;

import com.aglet.aggregation.ResultAggregator;
import com.aglet.domain.Job;
import com.aglet.domain.Task;
import com.aglet.domain.TaskState;
import com.aglet.exception.TaskExecutionException;
import com.aglet.execution.ExecutionConfig;
import com.aglet.execution.WorkerThreadPool;
import com.aglet.execution.WorkloadHandler;
import com.aglet.graph.DagValidator;
import com.aglet.graph.TaskGraph;
import com.aglet.scheduling.ReadyQueue;
import com.aglet.scheduling.TaskScheduler;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

public class JobManager {

    private final ExecutionConfig config;
    private final WorkloadHandler handler;
    private final DagValidator dagValidator;
    private final ResultAggregator resultAggregator;

    public JobManager(ExecutionConfig config, WorkloadHandler handler) {
        this.config = Objects.requireNonNull(config);
        this.handler = Objects.requireNonNull(handler);
        this.dagValidator = new DagValidator();
        this.resultAggregator = new ResultAggregator();
    }

    public Map<UUID, Object> execute(Job job) throws InterruptedException {
        Objects.requireNonNull(job);

        List<Task> tasks = job.getTasks();
        dagValidator.validate(tasks);
        TaskGraph graph = new TaskGraph(tasks);
        job.start();

        try (WorkerThreadPool workerPool =
                     new WorkerThreadPool(config.getWorkerCount())) {
            TaskScheduler scheduler = new TaskScheduler(
                    graph,
                    new ReadyQueue(),
                    workerPool,
                    handler,
                    config.getMaxAttempts());

            try {
                scheduler.run();
            } catch (TaskExecutionException e) {
                job.fail(e.getMessage());
                throw e;
            } catch (InterruptedException e) {
                job.cancel();
                cancelUnfinishedTasks(tasks);
                Thread.currentThread().interrupt();
                throw e;
            }

            Map<UUID, Object> results = resultAggregator.aggregate(tasks);
            job.complete();
            return results;
        }
    }

    private void cancelUnfinishedTasks(List<Task> tasks) {
        for (Task task : tasks) {
            if (task.getState() == TaskState.PENDING
                    || task.getState() == TaskState.RUNNING) {
                task.cancel();
            }
        }
    }
}
