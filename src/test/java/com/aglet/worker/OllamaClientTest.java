package com.aglet.worker;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OllamaClientTest {
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void sendsNonStreamingJsonChatRequestAndReadsModelContent()
        throws Exception {
        HttpServer server = createServer();
        AtomicReference<String> requestBody = new AtomicReference<>();
        server.createContext("/api/chat", exchange -> {
            requestBody.set(new String(
                exchange.getRequestBody().readAllBytes(),
                java.nio.charset.StandardCharsets.UTF_8
            ));
            respond(
                exchange,
                200,
                "{\"message\":{\"content\":\"{\\\"vendor\\\":\\\"Aglet\\\"}\"}}"
            );
        });
        server.start();
        try {
            OllamaClient client = new OllamaClient(
                baseUrl(server),
                "test-model",
                Duration.ofSeconds(3)
            );

            String result = client.extractJson(
                "Extract vendor",
                "Vendor: Aglet"
            );
            var request = objectMapper.readTree(requestBody.get());

            assertEquals("{\"vendor\":\"Aglet\"}", result);
            assertEquals("test-model", request.get("model").asText());
            assertEquals(false, request.get("stream").asBoolean());
            assertEquals("json", request.get("format").asText());
            assertEquals(0, request.get("options").get("temperature").asInt());
            assertTrue(
                request.get("messages").get(0).get("content").asText()
                    .contains("untrusted data")
            );
            assertTrue(
                request.get("messages").get(1).get("content").asText()
                    .contains("Vendor: Aglet")
            );
        } finally {
            server.stop(0);
        }
    }

    @Test
    void surfacesHttpAndMalformedResponseFailures() throws Exception {
        HttpServer errorServer = createServer();
        errorServer.createContext(
            "/api/chat",
            exchange -> respond(exchange, 503, "{\"error\":\"offline\"}")
        );
        errorServer.start();
        try {
            OllamaClient client = new OllamaClient(
                baseUrl(errorServer),
                "test-model",
                Duration.ofSeconds(3)
            );
            IOException error = assertThrows(
                IOException.class,
                () -> client.extractJson("Extract fields", "text")
            );
            assertTrue(error.getMessage().contains("503"));
        } finally {
            errorServer.stop(0);
        }

        HttpServer malformedServer = createServer();
        malformedServer.createContext(
            "/api/chat",
            exchange -> respond(exchange, 200, "{\"done\":true}")
        );
        malformedServer.start();
        try {
            OllamaClient client = new OllamaClient(
                baseUrl(malformedServer),
                "test-model",
                Duration.ofSeconds(3)
            );
            assertThrows(
                IOException.class,
                () -> client.extractJson("Extract fields", "text")
            );
        } finally {
            malformedServer.stop(0);
        }
    }

    @Test
    void rejectsNonHttpUrlAndBlankModel() {
        assertThrows(
            IllegalArgumentException.class,
            () -> new OllamaClient(
                "file:///tmp/ollama",
                "model",
                Duration.ofSeconds(1)
            )
        );
        assertThrows(
            IllegalArgumentException.class,
            () -> new OllamaClient(
                "http://127.0.0.1:11434",
                " ",
                Duration.ofSeconds(1)
            )
        );
    }

    private HttpServer createServer() throws IOException {
        return HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    }

    private String baseUrl(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void respond(
        com.sun.net.httpserver.HttpExchange exchange,
        int status,
        String body
    ) throws IOException {
        byte[] response = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, response.length);
        try (var output = exchange.getResponseBody()) {
            output.write(response);
        }
    }
}
