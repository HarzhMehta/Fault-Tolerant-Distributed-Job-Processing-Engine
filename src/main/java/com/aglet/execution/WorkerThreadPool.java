package com.aglet.execution;

import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutorCompletionService;

public class WorkerThreadPool implements AutoCloseable {
    private final ExecutorService executor;
    private final CompletionService<Object> completionService;

    public WorkerThreadPool(int workerCount) {
        if (workerCount <= 0) {
            throw new IllegalArgumentException("worker count < 1");
        }
        executor = Executors.newFixedThreadPool(workerCount);
        completionService = new ExecutorCompletionService<>(executor);
    }

    public Future<Object> submit(WorkloadHandler handler, Object input) {
        return completionService.submit(() -> handler.process(input));
    }

    public Future<Object> takeCompleted() throws InterruptedException {
        return completionService.take();
    }

    @Override
    public void close() {
        executor.shutdown();

        try {
            if (!executor.awaitTermination(300, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}