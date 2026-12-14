package com.aglet.worker;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CoordinatorHttpClientFailoverTest {
    @Test
    void skipsStandbyAndContactsTheElectedCoordinator() throws Exception {
        AtomicInteger standbyRequests = new AtomicInteger();
        AtomicInteger leaderRequests = new AtomicInteger();
        AtomicBoolean firstIsLeader = new AtomicBoolean(false);
        AtomicBoolean secondIsLeader = new AtomicBoolean(true);
        HttpServer first = server(firstIsLeader, standbyRequests);
        HttpServer second = server(secondIsLeader, leaderRequests);

        try {
            first.start();
            second.start();
            CoordinatorHttpClient client = client(first, second);

            register(client);

            assertEquals(1, standbyRequests.get());
            assertEquals(1, leaderRequests.get());
        } finally {
            first.stop(0);
            second.stop(0);
        }
    }

    @Test
    void switchesToTheNewLeaderAfterThePreviousLeaderReturnsNotLeader()
        throws Exception {
        AtomicInteger firstRequests = new AtomicInteger();
        AtomicInteger secondRequests = new AtomicInteger();
        AtomicBoolean firstIsLeader = new AtomicBoolean(true);
        AtomicBoolean secondIsLeader = new AtomicBoolean(false);
        HttpServer first = server(firstIsLeader, firstRequests);
        HttpServer second = server(secondIsLeader, secondRequests);

        try {
            first.start();
            second.start();
            CoordinatorHttpClient client = client(first, second);
            register(client);

            firstIsLeader.set(false);
            secondIsLeader.set(true);
            register(client);

            assertEquals(2, firstRequests.get());
            assertEquals(1, secondRequests.get());
        } finally {
            first.stop(0);
            second.stop(0);
        }
    }

    private CoordinatorHttpClient client(HttpServer first, HttpServer second) {
        return new CoordinatorHttpClient(
            "http://127.0.0.1:" + first.getAddress().getPort()
                + ",http://127.0.0.1:" + second.getAddress().getPort(),
            "test-control-token"
        );
    }

    private void register(CoordinatorHttpClient client) throws Exception {
        client.registerWorker(
            UUID.randomUUID(),
            "failover-test-worker",
            new ObjectMapper().createObjectNode()
        );
    }

    private HttpServer server(
        AtomicBoolean isLeader,
        AtomicInteger requests
    ) throws Exception {
        HttpServer server = HttpServer.create(
            new InetSocketAddress("127.0.0.1", 0),
            0
        );
        server.createContext("/internal/workers/register", exchange -> {
            requests.incrementAndGet();
            int status = isLeader.get() ? 201 : 503;
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        return server;
    }
}
