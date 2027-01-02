/*
 * Copyright 2025 Mark Andrew Ray-Smith Cityline Ltd
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.mars.qraft.raft;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Test process run by DockerAlertRoutingTest. Serves measured samples to a private Prometheus
 * and records every webhook sent by the private Alertmanager. All assertions
 * on the measurements and received alerts live in DockerAlertRoutingTest.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2027-01-01
 * @version 1.0
 */
public final class AlertEndpointFixture {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<JsonNode> RECEIPTS = new CopyOnWriteArrayList<>();
    private static volatile String samples = "";

    private AlertEndpointFixture() {}

    public static void main(String[] args) throws Exception {
        var server = HttpServer.create(new InetSocketAddress(8080), 0);
        server.createContext("/metrics", exchange -> {
            if (exchange.getRequestMethod().equals("PUT")) {
                samples = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            }
            reply(exchange, samples);
        });
        server.createContext("/notify/", exchange -> {
            var event = JSON.createObjectNode();
            event.put("path", exchange.getRequestURI().getPath());
            event.set("payload", JSON.readTree(exchange.getRequestBody()));
            RECEIPTS.add(event);
            System.out.println(event);
            reply(exchange, "ok");
        });
        server.createContext("/receipts", exchange -> reply(exchange, JSON.writeValueAsString(RECEIPTS)));
        server.start();
    }

    private static void reply(HttpExchange exchange, String text) throws IOException {
        try (exchange) {
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/plain; version=0.0.4");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
