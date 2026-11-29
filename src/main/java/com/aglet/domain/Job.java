package com.aglet.domain;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public class Job {

    private final UUID jobId;
    private Instant startedAt;
    private final Instant createdAt;
    private Instant completedAt;
    private JobState state;
    private String failureReason;

    private final List<Task> tasks;

    public Job() {
        this.jobId = UUID.randomUUID();
        this.createdAt = Instant.now();
        this.state = JobState.CREATED;
        this.tasks = new ArrayList<>();
    }

    public void start() {
        requireState(JobState.CREATED);

        state = JobState.RUNNING;
        startedAt = Instant.now();
    }

    public void complete() {
        requireState(JobState.RUNNING);

        state = JobState.COMPLETED;
        completedAt = Instant.now();
    }

    public void fail(String reason) {
        requireState(JobState.RUNNING);

        state = JobState.FAILED;
        failureReason = reason;
        completedAt = Instant.now();
    }

    public void cancel() {
        if (state != JobState.CREATED && state != JobState.RUNNING) {
            throw new IllegalStateException(
                    "Job cannot be cancelled from state: " + state);
        }

        state = JobState.CANCELLED;
        completedAt = Instant.now();
    }

    public void addTask(Task task) {
        if (state != JobState.CREATED) {
            throw new IllegalStateException(
                    "Tasks can only be added to a job in CREATED state");
        }
        if (!jobId.equals(task.getJobId())) {
            throw new IllegalArgumentException(
                    "Task belongs to a different job: " + task.getTaskId());
        }
        tasks.add(task);
    }

    public List<Task> getTasks() {
        return List.copyOf(tasks);
    }

    public UUID getJobId() {
        return jobId;
    }

    public JobState getState() {
        return state;
    }

    public String getFailureReason() {
        return failureReason;
    }

    private void requireState(JobState expectedState) {
        if (state != expectedState) {
            throw new IllegalStateException(
                    "Expected " + expectedState + " but was " + state);
        }
    }

}