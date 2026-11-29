package com.aglet.execution;

public final class ExecutionConfig {

    private final int workerCount;
    private final int maxAttempts;

    public ExecutionConfig(int workerCount, int maxAttempts) {
        if (workerCount <= 0) {
            throw new IllegalArgumentException("workerCount must be positive");
        }
        if (maxAttempts <= 0) {
            throw new IllegalArgumentException("maxAttempts must be positive");
        }

        this.workerCount = workerCount;
        this.maxAttempts = maxAttempts;
    }

    public int getWorkerCount() {
        return workerCount;
    }

    public int getMaxAttempts() {
        return maxAttempts;
    }
}
