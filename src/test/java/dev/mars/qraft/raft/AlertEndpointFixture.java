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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Test process run by DockerAlertRoutingTest. Serves measured samples to a private Prometheus
 * and records the notifications it sends to an Alertmanager v2 endpoint. All assertions
 * on the measurements and received alerts live in DockerAlertRoutingTest.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2027-01-01
 * @version 1.0
 */
public final class AlertEndpointFixture {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, String> RECEIPTS = new ConcurrentHashMap<>();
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
        server.createContext("/api/v2/alerts", exchange -> {
            for (var alert : JSON.readTree(exchange.getRequestBody())) {
                var labels = alert.required("labels");
                String name = labels.required("alertname").asText();
                String state = Instant.parse(alert.required("endsAt").asText()).isAfter(Instant.now())
                        ? "firing" : "resolved";
                String value = String.join(" ", state, labels.required("route").asText(),
                        labels.required("node").asText(), alert.required("annotations").required("summary").asText());
                RECEIPTS.put(name, value);
                System.out.println(name + " " + value);
            }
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
