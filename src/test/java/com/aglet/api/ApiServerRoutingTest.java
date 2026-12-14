package com.aglet.api;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ApiServerRoutingTest {
    @Test
    void postCancellationRouteIsMatchedBeforeGetOnlyJobRoutes() throws Exception {
        HttpServer server = HttpServer.create(
            new InetSocketAddress("127.0.0.1", 0),
            0
        );
        new ApiServer(server, null, null);
        server.start();

        try {
            HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder()
                    .uri(URI.create(
                        "http://127.0.0.1:" + server.getAddress().getPort()
                            + "/jobs/not-a-uuid/cancel"
                    ))
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );

            assertEquals(400, response.statusCode());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void cancellationRouteOnlyAllowsPost() throws Exception {
        HttpServer server = HttpServer.create(
            new InetSocketAddress("127.0.0.1", 0),
            0
        );
        new ApiServer(server, null, null);
        server.start();

        try {
            HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder()
                    .uri(URI.create(
                        "http://127.0.0.1:" + server.getAddress().getPort()
                            + "/jobs/not-a-uuid/cancel"
                    ))
                    .GET()
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );

            assertEquals(405, response.statusCode());
            assertEquals("POST", response.headers().firstValue("Allow").orElseThrow());
        } finally {
            server.stop(0);
        }
    }
}
