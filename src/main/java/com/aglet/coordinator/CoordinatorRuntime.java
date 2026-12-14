package com.aglet.coordinator;

import com.aglet.persistence.CoordinatorRepository;

import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class CoordinatorRuntime implements AutoCloseable {
    private static final Logger LOGGER =
        Logger.getLogger(CoordinatorRuntime.class.getName());
    private static final int BATCH_SIZE = 100;
    private static final Duration WORKER_HEARTBEAT_TIMEOUT =
        Duration.ofSeconds(60);

    private final CoordinatorRepository repository;
    private final CoordinatorLeadership leadership;
    private final ScheduledExecutorService scheduler =
        Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "aglet-coordinator-scheduler");
            thread.setDaemon(false);
            return thread;
        });

    public CoordinatorRuntime(
        CoordinatorRepository repository,
        CoordinatorLeadership leadership
    ) {
        this.repository = repository;
        this.leadership = leadership;
    }

    public void start() {
        scheduler.scheduleWithFixedDelay(
            this::runIteration,
            0,
            1,
            TimeUnit.SECONDS
        );
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                LOGGER.warning("Coordinator scheduler did not stop within five seconds.");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void runIteration() {
        long epoch = leadership.leadershipEpoch();
        if (epoch == 0) {
            return;
        }

        try {
            int terminalTasks = repository.closeTasksForTerminalJobs(BATCH_SIZE);
            if (!stillLeader(epoch)) {
                return;
            }
            int expired = repository.expireLeases(BATCH_SIZE);
            if (!stillLeader(epoch)) {
                return;
            }
            int lostWorkers =
                repository.markStaleWorkersLost(WORKER_HEARTBEAT_TIMEOUT);
            if (!stillLeader(epoch)) {
                return;
            }
            int dispatched = repository.dispatchReadyTasks(BATCH_SIZE);
            if (!stillLeader(epoch)) {
                return;
            }
            int completedJobs = repository.completeReadyJobs(BATCH_SIZE);
            if (terminalTasks > 0 || expired > 0 || lostWorkers > 0
                    || dispatched > 0 || completedJobs > 0) {
                LOGGER.log(
                    Level.INFO,
                    "Coordinator iteration: closed terminal-job tasks={0}, expired attempts={1}, lost workers={2}, dispatched tasks={3}, completed jobs={4}.",
                    new Object[] {
                        terminalTasks,
                        expired,
                        lostWorkers,
                        dispatched,
                        completedJobs
                    }
                );
            }
        } catch (SQLException | RuntimeException e) {
            if (stillLeader(epoch)) {
                LOGGER.log(
                    Level.SEVERE,
                    "Coordinator persistence iteration failed; durable state will be retried.",
                    e
                );
            }
        }
    }

    private boolean stillLeader(long epoch) {
        return leadership.isLeader() && leadership.leadershipEpoch() == epoch;
    }
}
