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

package dev.mars.qraft.client.catalog;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests how a forwarded request moves across the server seeds (key/value list, Phase 4): a read moves past a failed
 * server; a write moves past one that has no leader, and stops at one whose outcome is unknown, so that no write is
 * applied twice.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-11-08
 * @version 1.0
 */
class HttpCatalogClientForwardTest {
    private final List<HttpServer> servers = new ArrayList<>();
    private final HttpClient http = HttpClient.newHttpClient();
    private HttpCatalogClient client;

    @AfterEach
    void stop() {
        if (client != null) client.close();
        servers.forEach(server -> server.stop(0));
        http.close();
    }

    /** A server that answers every request with {@code status} and {@code body}, counting them. */
    private URI server(int status, String body, AtomicInteger hits) throws Exception {
        return server(status, body, (exchange, request) -> hits.incrementAndGet());
    }

    private URI server(int status, String body, BiConsumer<HttpExchange, byte[]> observe) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            observe.accept(exchange, exchange.getRequestBody().readAllBytes());
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        server.start();
        servers.add(server);
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    private HttpCatalogClient client(URI... seeds) {
        client = new HttpCatalogClient(http, new ObjectMapper(), List.of(seeds), "node", "default", "default",
                "dc", "region", Duration.ofSeconds(5));
        return client;
    }

    private static String error(String code) {
        return "{\"code\":\"" + code + "\",\"message\":\"m\",\"retryable\":true}";
    }

    private record WriteFixture(String seed, String method, String path, String requestId, String node, String body) { }

    private URI recordingServer(String seed, String index, int status, String body, List<WriteFixture> writes)
            throws Exception {
        return server(status, body, (exchange, request) -> {
            writes.add(new WriteFixture(seed, exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                    exchange.getRequestHeaders().getFirst("X-Request-Id"),
                    exchange.getRequestHeaders().getFirst("X-Qraft-Node"), new String(request, StandardCharsets.UTF_8)));
            exchange.getResponseHeaders().set("X-Qraft-Index", index);
        });
    }

    private static Stream<Arguments> deregistrationAnswers() {
        return Stream.of(
                Arguments.of(409, "{\"code\":\"service_conflict\",\"retryable\":false}", false),
                Arguments.of(503, "{\"code\":\"outcome_unknown\",\"retryable\":false}", false),
                Arguments.of(503, error("unclassified"), false),
                Arguments.of(503, "Service unavailable", false),
                Arguments.of(500, error("leader_unavailable"), false),
                Arguments.of(503, error("leader_unavailable"), true),
                Arguments.of(503, error("draining"), true),
                Arguments.of(429, error("busy"), true));
    }

    @ParameterizedTest
    @MethodSource("deregistrationAnswers")
    void aGuardedDeregistrationMovesOnOnlyWhenTheFirstServerAppliedNothing(
            int status, String body, boolean moveOn) throws Exception {
        List<WriteFixture> writes = new CopyOnWriteArrayList<>();
        String success = "{\"deregistered\":true}";
        HttpCatalogClient forwarding = client(recordingServer("first", "42", status, body, writes),
                recordingServer("second", "43", 200, success, writes));
        String path = "/v1/catalog/deregister";
        String remove = "{\"serviceId\":\"web-1\",\"expectedModifyIndex\":37}";
        ForwardedResponse answer = forwarding.forward("PUT", path, remove.getBytes(StandardCharsets.UTF_8), "r-5",
                Map.of("X-Qraft-Node", "host-a", "Content-Type", "application/json"))
                .get(15, TimeUnit.SECONDS).orElseThrow();

        WriteFixture first = new WriteFixture("first", "PUT", path, "r-5", "host-a", remove);
        WriteFixture second = new WriteFixture("second", "PUT", path, "r-5", "host-a", remove);
        assertEquals(moveOn ? List.of(first, second) : List.of(first), writes);
        assertEquals(moveOn ? 200 : status, answer.status());
        assertArrayEquals((moveOn ? success : body).getBytes(StandardCharsets.UTF_8), answer.body());
        assertEquals(moveOn ? "43" : "42", answer.headers().get("X-Qraft-Index"));
    }

    @Test
    void aWriteMovesPastAServerWithNoLeaderAndStopsAtAnUnknownOutcome() throws Exception {
        AtomicInteger first = new AtomicInteger();
        AtomicInteger second = new AtomicInteger();
        HttpCatalogClient forwarding = client(server(503, error("leader_unavailable"), first),
                server(200, "true", second));

        ForwardedResponse answer = forwarding.forward("PUT", "/v1/kv/a", new byte[] {1}, "r-1", Map.of())
                .join().orElseThrow();
        assertEquals(200, answer.status());
        assertEquals(1, first.get(), "a fresh client asks its seeds in order");
        assertEquals(1, second.get(), "and the write, which the first did not apply, reached the second");

        AtomicInteger unknown = new AtomicInteger();
        AtomicInteger never = new AtomicInteger();
        HttpCatalogClient stopping = client(server(503, error("outcome_unknown"), unknown), server(200, "true", never));
        ForwardedResponse passedOn = stopping.forward("PUT", "/v1/kv/a", new byte[] {1}, "r-2", Map.of())
                .join().orElseThrow();
        assertEquals(503, passedOn.status());
        assertEquals(1, unknown.get());
        assertEquals(0, never.get(), "a write whose outcome is unknown is not sent again");
    }

    /**
     * Code defects list, item 2: a write sent and never answered may have been applied. It was answered as no answer
     * at all, which the client's local API turned into a retryable {@code no_server_reachable}; it is answered as the
     * server answers such a write, {@code outcome_unknown}, not retryable, and no other server is asked.
     */
    @Test
    void aWriteSentAndNeverAnsweredIsAnUnknownOutcomeThatIsNotSentElsewhere() throws Exception {
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        HttpServer silent = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        silent.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            try {
                release.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        silent.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        silent.start();
        servers.add(silent);
        AtomicInteger never = new AtomicInteger();
        client = new HttpCatalogClient(http, new ObjectMapper(), List.of(
                URI.create("http://127.0.0.1:" + silent.getAddress().getPort()), server(200, "true", never)),
                "node", "default", "default", "dc", "region", Duration.ofMillis(500));
        try {
            ForwardedResponse answer = client.forward("PUT", "/v1/kv/a", new byte[] {1}, "r-3", Map.of())
                    .get(10, java.util.concurrent.TimeUnit.SECONDS).orElseThrow();

            assertEquals(503, answer.status());
            com.fasterxml.jackson.databind.JsonNode envelope = new ObjectMapper().readTree(answer.body());
            assertEquals("outcome_unknown", envelope.path("code").asText(), envelope.toString());
            assertEquals(false, envelope.path("retryable").asBoolean(true), envelope.toString());
            assertEquals("r-3", envelope.path("requestId").asText(), envelope.toString());
            assertEquals(0, never.get(), "a write that may have been applied is not sent to another server");
        } finally {
            release.countDown();
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"9223372036854775807h", "18446744073709551616s"})
    void anOverflowingWaitCanStillReachServerValidation(String wait) throws Exception {
        var hits = new AtomicInteger();
        var forwarding = client(server(400, error("invalid_query"), hits));
        String path = "/v1/kv/key?index=5&wait=" + wait;
        assertEquals(400, forwarding.forward("GET", path, new byte[0], "r", Map.of())
                .get(5, TimeUnit.SECONDS).orElseThrow().status());
        assertEquals(400, forwarding.forwardRead(path, "r", Map.of())
                .get(5, TimeUnit.SECONDS).orElseThrow().status());
        assertEquals(2, hits.get());
    }

    @Test
    void aBlockingReadWaitsAsLongAsItAsksPlusTheRequestTimeout() throws Exception {
        // Consistency list, Phase 4: the server holds a blocking read until its wait; the client must not give up first.
        HttpServer slow = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        slow.createContext("/", exchange -> {
            try {
                Thread.sleep(1_500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] bytes = "[]".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        slow.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        slow.start();
        servers.add(slow);
        client = new HttpCatalogClient(http, new ObjectMapper(),
                List.of(URI.create("http://127.0.0.1:" + slow.getAddress().getPort())), "node", "default", "default",
                "dc", "region", Duration.ofSeconds(1));

        assertEquals(200, client.forward("GET", "/v1/kv/a?index=5&wait=2s", new byte[0], "r-4", Map.of())
                .join().orElseThrow().status(), "the key/value read outlasts the 1 s request timeout");
        assertEquals(200, client.forwardRead("/v1/catalog/nodes?index=5&wait=2s", "r-5", Map.of())
                .join().orElseThrow().status(), "and so does the discovery read");
    }

    @Test
    void aReadMovesPastAFailedServer() throws Exception {
        AtomicInteger failing = new AtomicInteger();
        AtomicInteger answering = new AtomicInteger();
        HttpCatalogClient forwarding = client(server(500, error("internal"), failing), server(200, "[]", answering));

        ForwardedResponse answer = forwarding.forward("GET", "/v1/kv/a", new byte[0], "r-3", Map.of())
                .join().orElseThrow();

        assertEquals(200, answer.status());
        assertEquals(1, answering.get());
    }
}
