package com.aglet.api;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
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

    @Test
    void rejectsUnknownWorkloadBeforePersistingTheRequest() throws Exception {
        HttpServer server = createServer();
        server.start();

        try {
            HttpResponse<String> response = postJob(
                server.getAddress().getPort(),
                """
                    {"workloadType":"unknown","parameters":{},"artifactRefs":{"input":"ref"}}
                    """
            );

            assertEquals(422, response.statusCode());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void validatesArtifactRolesFromTheWorkloadCatalog() throws Exception {
        HttpServer server = createServer();
        server.start();

        try {
            HttpResponse<String> response = postJob(
                server.getAddress().getPort(),
                """
                    {"workloadType":"csv-transactions","parameters":{},"artifactRefs":{"bankStatement":"ref"}}
                    """
            );

            assertEquals(422, response.statusCode());
        } finally {
            server.stop(0);
        }
    }

    private HttpServer createServer() throws IOException {
        HttpServer server = HttpServer.create(
            new InetSocketAddress("127.0.0.1", 0),
            0
        );
        new ApiServer(server, null, null);
        return server;
    }

    private HttpResponse<String> postJob(int port, String body)
        throws IOException, InterruptedException {
        return HttpClient.newHttpClient().send(
            HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/jobs"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString()
        );
    }
}
