package com.aglet.scheduling;

import com.aglet.domain.Task;
import com.aglet.domain.TaskState;
import com.aglet.exception.TaskExecutionException;
import com.aglet.execution.WorkerThreadPool;
import com.aglet.execution.WorkloadHandler;
import com.aglet.graph.TaskGraph;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

public class TaskScheduler {

    private final TaskGraph graph;
    private final ReadyQueue readyQueue;
    private final WorkerThreadPool workerPool;
    private final WorkloadHandler handler;
    private final int maxAttempts;
    private final Map<Future<Object>, Task> inFlightTasks = new HashMap<>();
    private boolean started;

    public TaskScheduler(
            TaskGraph graph,
            ReadyQueue readyQueue,
            WorkerThreadPool workerPool,
            WorkloadHandler handler,
            int maxAttempts
    ) {
        if (maxAttempts <= 0) {
            throw new IllegalArgumentException("maxAttempts must be positive");
        }

        this.graph = Objects.requireNonNull(graph);
        this.readyQueue = Objects.requireNonNull(readyQueue);
        this.workerPool = Objects.requireNonNull(workerPool);
        this.handler = Objects.requireNonNull(handler);
        this.maxAttempts = maxAttempts;
    }

    public void run() throws InterruptedException {
        if (started) {
            throw new IllegalStateException("A scheduler can only be run once");
        }
        started = true;
        enqueueInitialTasks();

        int completedTaskCount = 0;
        int totalTaskCount = graph.getTaskCount();
        boolean stopScheduling = false;
        Map<UUID, String> failedTasks = new LinkedHashMap<>();

        while (true) {
            while (!stopScheduling && dispatchNextTask()) {
                // Fill available workers with currently runnable tasks.
            }

            if (inFlightTasks.isEmpty()) {
                break;
            }

            Future<Object> completedFuture = workerPool.takeCompleted();
            Task task = inFlightTasks.remove(completedFuture);
            if (task == null) {
                throw new IllegalStateException(
                        "Completed future was not tracked by the scheduler");
            }

            try {
                task.complete(completedFuture.get());
                completedTaskCount++;

                if (!stopScheduling) {
                    enqueueRunnableDependents(task);
                }
            } catch (ExecutionException e) {
                String reason = failureReason(e);
                stopScheduling = retryOrStop(task, reason, stopScheduling, failedTasks);
            } catch (CancellationException e) {
                stopScheduling = retryOrStop(
                        task, "Task execution was cancelled", stopScheduling, failedTasks);
            }
        }

        if (!failedTasks.isEmpty()) {
            throw new TaskExecutionException("Task execution failed: " + failedTasks);
        }
        if (completedTaskCount != totalTaskCount) {
            throw new TaskExecutionException(
                    "Scheduler stopped with " + completedTaskCount + " of "
                            + totalTaskCount + " tasks completed");
        }
    }

    private boolean dispatchNextTask() {
        Task task = readyQueue.poll();
        if (task == null) {
            return false;
        }

        if (task.getState() != TaskState.PENDING
                || !graph.arePrerequisitesCompleted(task.getTaskId())) {
            throw new IllegalStateException(
                    "Queue contained a task that was not runnable");
        }

        task.start();
        Future<Object> future = workerPool.submit(handler, task.getInput());
        inFlightTasks.put(future, task);
        return true;
    }

    private boolean retryOrStop(
            Task task,
            String reason,
            boolean stopScheduling,
            Map<UUID, String> failedTasks
    ) {
        task.fail(reason);

        if (!stopScheduling && task.getAttemptCount() < maxAttempts) {
            task.retry();
            readyQueue.add(task);
            return false;
        }

        failedTasks.put(task.getTaskId(), reason);
        return true;
    }

    private void enqueueInitialTasks() {
        for (UUID taskId : graph.getInitialTasks()) {
            readyQueue.add(graph.getTask(taskId));
        }
    }

    private void enqueueRunnableDependents(Task completedTask) {
        for (UUID dependentId : graph.getDependents(completedTask.getTaskId())) {
            Task dependent = graph.getTask(dependentId);

            if (dependent.getState() == TaskState.PENDING
                    && graph.arePrerequisitesCompleted(dependentId)) {
                readyQueue.add(dependent);
            }
        }
    }

    private String failureReason(ExecutionException exception) {
        Throwable cause = exception.getCause();
        return cause == null ? exception.toString() : cause.toString();
    }
}
