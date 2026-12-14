package com.aglet.coordinator;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.Election;
import io.etcd.jetcd.Lease;
import io.etcd.jetcd.election.LeaderKey;
import io.etcd.jetcd.lease.LeaseKeepAliveResponse;
import io.etcd.jetcd.support.CloseableClient;
import io.grpc.stub.StreamObserver;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class CoordinatorLeadership implements AutoCloseable {
    private static final Logger LOGGER =
        Logger.getLogger(CoordinatorLeadership.class.getName());
    private static final long LEASE_TTL_SECONDS = 15;
    private static final long KEEPALIVE_STALE_MILLIS = 10_000;
    private static final long RETRY_DELAY_MILLIS = 1_000;
    private static final long CLEANUP_TIMEOUT_SECONDS = 5;
    private static final ByteSequence ELECTION_NAME =
        ByteSequence.from("/aglet/coordinator", StandardCharsets.UTF_8);

    private final Client client;
    private final Lease leaseClient;
    private final Election electionClient;
    private final ByteSequence candidateValue;
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean leader = new AtomicBoolean();
    private final AtomicLong lastKeepAliveNanos = new AtomicLong();
    private final AtomicLong leadershipEpoch = new AtomicLong();
    private Thread electionThread;

    public CoordinatorLeadership(String[] endpoints, String instanceId) {
        if (endpoints == null || endpoints.length == 0) {
            throw new IllegalArgumentException("At least one etcd endpoint is required.");
        }
        client = Client.builder().endpoints(endpoints).build();
        leaseClient = client.getLeaseClient();
        electionClient = client.getElectionClient();
        candidateValue = ByteSequence.from(instanceId, StandardCharsets.UTF_8);
    }

    public void start() {
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("Coordinator election is already running.");
        }
        electionThread = new Thread(this::runElection, "aglet-coordinator-election");
        electionThread.setDaemon(false);
        electionThread.start();
    }

    public boolean isLeader() {
        return leader.get() && keepAliveIsFresh();
    }

    public long leadershipEpoch() {
        return isLeader() ? leadershipEpoch.get() : 0;
    }

    @Override
    public void close() {
        running.set(false);
        leader.set(false);
        if (electionThread != null) {
            electionThread.interrupt();
            try {
                electionThread.join(TimeUnit.SECONDS.toMillis(CLEANUP_TIMEOUT_SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                LOGGER.log(Level.WARNING, "Interrupted while stopping coordinator election.", e);
            }
        }
        client.close();
    }

    private void runElection() {
        while (running.get()) {
            long leaseId = 0;
            CloseableClient keepAlive = null;
            LeaderKey leaderKey = null;
            try {
                leaseId = leaseClient.grant(LEASE_TTL_SECONDS).get().getID();
                lastKeepAliveNanos.set(System.nanoTime());
                keepAlive = leaseClient.keepAlive(
                    leaseId,
                    new StreamObserver<>() {
                        @Override
                        public void onNext(LeaseKeepAliveResponse response) {
                            if (response.getTTL() > 0) {
                                lastKeepAliveNanos.set(System.nanoTime());
                            } else {
                                leader.set(false);
                            }
                        }

                        @Override
                        public void onError(Throwable error) {
                            leader.set(false);
                            LOGGER.log(
                                Level.WARNING,
                                "Coordinator etcd lease keepalive failed.",
                                error
                            );
                        }

                        @Override
                        public void onCompleted() {
                            leader.set(false);
                        }
                    }
                );

                leaderKey = electionClient.campaign(
                    ELECTION_NAME,
                    leaseId,
                    candidateValue
                ).get().getLeader();
                if (!keepAliveIsFresh()) {
                    throw new IllegalStateException(
                        "Coordinator lease expired before leadership was established."
                    );
                }

                leadershipEpoch.set(leaderKey.getRevision());
                leader.set(true);
                LOGGER.log(
                    Level.INFO,
                    "Coordinator became leader at etcd revision {0}.",
                    leaderKey.getRevision()
                );

                while (running.get() && leader.get() && keepAliveIsFresh()) {
                    Thread.sleep(RETRY_DELAY_MILLIS);
                }
            } catch (InterruptedException e) {
                if (running.get()) {
                    LOGGER.log(Level.WARNING, "Coordinator election was interrupted.", e);
                }
                Thread.currentThread().interrupt();
                return;
            } catch (ExecutionException | RuntimeException e) {
                if (running.get()) {
                    LOGGER.log(
                        Level.SEVERE,
                        "Coordinator could not acquire or maintain etcd leadership.",
                        e
                    );
                }
            } finally {
                leader.set(false);
                leadershipEpoch.set(0);
                resign(leaderKey);
                if (keepAlive != null) {
                    keepAlive.close();
                }
                revoke(leaseId);
            }

            if (running.get()) {
                try {
                    Thread.sleep(RETRY_DELAY_MILLIS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private boolean keepAliveIsFresh() {
        long lastResponse = lastKeepAliveNanos.get();
        return lastResponse > 0
            && System.nanoTime() - lastResponse
                < TimeUnit.MILLISECONDS.toNanos(KEEPALIVE_STALE_MILLIS);
    }

    private void resign(LeaderKey leaderKey) {
        if (leaderKey == null) {
            return;
        }
        try {
            electionClient.resign(leaderKey)
                .get(CLEANUP_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            LOGGER.log(Level.FINE, "Could not resign coordinator election cleanly.", e);
        }
    }

    private void revoke(long leaseId) {
        if (leaseId == 0) {
            return;
        }
        try {
            leaseClient.revoke(leaseId).get(CLEANUP_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            LOGGER.log(Level.FINE, "Could not revoke coordinator lease cleanly.", e);
        }
    }
}
