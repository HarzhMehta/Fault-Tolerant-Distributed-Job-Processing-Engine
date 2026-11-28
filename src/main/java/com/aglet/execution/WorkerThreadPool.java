package com.aglet.execution;

import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutorService;

public class WorkerThreadPool implements AutoCloseable {
    private final ExecutorService executor;

    public WorkerThreadPool(int workerCount) {
        if (workerCount <= 0) {
            throw new IllegalArgumentException("worker count < 1");
        }
        executor = Executors.newFixedThreadPool(workerCount);

    }

    public Future<Object> submit(WorkloadHandler handler, Object inputs) {
        return executor.submit(() -> handler.process(inputs));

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