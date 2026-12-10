package com.aglet.api;

import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

public class ApiServer {
    public static void main(String[] args) throws IOException {
        HttpServer server = HttpServer.create(
            new InetSocketAddress("127.0.0.1", 8080),
            0
        );

        server.createContext("/health", exchange -> {
            sendJson(exchange, 200, "{\"status\":\"ok\"}");
        });

        server.createContext("/jobs", exchange -> {
            if (!"/jobs".equals(exchange.getRequestURI().getPath())) {
                sendJson(exchange, 404, "{\"error\":\"Not Found\"}");
                return;
            }

            if (!"POST".equals(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", "POST");
                sendJson(exchange, 405, "{\"error\":\"Method Not Allowed\"}");
                return;
            }

            sendJson(
                exchange,
                501,
                "{\"error\":\"Not Implemented\","
                    + "\"message\":\"Job submission requires JSON parsing "
                    + "and PostgreSQL persistence.\"}"
            );
        });

        server.start();
        System.out.println("Server started at http://127.0.0.1:8080");
    }

    private static void sendJson(
        HttpExchange exchange,
        int statusCode,
        String json
    ) throws IOException {
        byte[] response = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set(
            "Content-Type",
            "application/json; charset=utf-8"
        );
        exchange.sendResponseHeaders(statusCode, response.length);

        try (var body = exchange.getResponseBody()) {
            body.write(response);
        } finally {
            exchange.close();
        }
    }
}