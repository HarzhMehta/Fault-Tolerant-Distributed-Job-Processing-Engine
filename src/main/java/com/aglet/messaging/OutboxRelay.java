package com.aglet.messaging;

import com.aglet.persistence.OutboxRepository;

import java.io.IOException;
import java.sql.SQLException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class OutboxRelay implements AutoCloseable {
    private static final Logger LOGGER =
        Logger.getLogger(OutboxRelay.class.getName());
    private static final int BATCH_SIZE = 10;
    private static final long IDLE_POLL_MILLIS = 1_000;
    private static final long FAILURE_RETRY_MILLIS = 2_000;

    private final OutboxRepository repository;
    private final RabbitMqPublisher publisher;
    private final AtomicBoolean running = new AtomicBoolean();
    private Thread worker;

    public OutboxRelay(
        OutboxRepository repository,
        RabbitMqPublisher publisher
    ) {
        this.repository = repository;
        this.publisher = publisher;
    }

    public void start() {
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("Outbox relay is already running.");
        }
        worker = new Thread(this::run, "aglet-outbox-relay");
        worker.setDaemon(false);
        worker.start();
    }

    @Override
    public void close() throws InterruptedException, IOException, TimeoutException {
        running.set(false);
        try {
            if (worker != null) {
                worker.interrupt();
                worker.join();
            }
        } finally {
            publisher.close();
        }
    }

    private void run() {
        while (running.get()) {
            try {
                int published =
                    repository.publishPendingBatch(publisher, BATCH_SIZE);
                if (published == 0) {
                    Thread.sleep(IDLE_POLL_MILLIS);
                }
            } catch (InterruptedException e) {
                if (running.get()) {
                    LOGGER.log(Level.WARNING, "Outbox relay was interrupted.", e);
                    Thread.currentThread().interrupt();
                }
                return;
            } catch (SQLException | IOException | TimeoutException
                     | RuntimeException e) {
                if (running.get()) {
                    LOGGER.log(
                        Level.SEVERE,
                        "Could not publish pending outbox events; they remain available for retry.",
                        e
                    );
                    try {
                        Thread.sleep(FAILURE_RETRY_MILLIS);
                    } catch (InterruptedException interrupted) {
                        if (running.get()) {
                            LOGGER.log(
                                Level.WARNING,
                                "Outbox relay was interrupted while waiting to retry.",
                                interrupted
                            );
                            Thread.currentThread().interrupt();
                        }
                        return;
                    }
                }
            }
        }
    }
}
