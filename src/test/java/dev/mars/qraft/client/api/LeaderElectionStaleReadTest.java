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

package dev.mars.qraft.client.api;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.mars.qraft.testing.fault.IntentionalErrorFixture;
import dev.mars.qraft.testing.fault.IntentionalErrorsHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests that a leader checks its hold on the key with consistent reads (client library list, Phase 4): against a
 * stub API whose default reads come from a server that has not yet applied the acquisition, as a client's first
 * server may be, a contender that acquired the key keeps its leadership, since only a consistent read sees the
 * acquisition, and a stale read is no reason to give it up. Closing during a consistent read ends leadership once
 * and attempts both cleanup calls even when the server refuses one of them.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-11-08
 * @version 1.0
 */
class LeaderElectionStaleReadTest {
    private static final String HELD = "[{\"Key\":\"leader\",\"Value\":\"\",\"Flags\":0,\"CreateIndex\":5,"
            + "\"ModifyIndex\":5,\"LockIndex\":1,\"Session\":\"s1\"}]";
    private final ExecutorService handlers = Executors.newVirtualThreadPerTaskExecutor();
    private final CountDownLatch reading = new CountDownLatch(1);
    private final CountDownLatch finished = new CountDownLatch(1);
    private final List<String> heard = new CopyOnWriteArrayList<>();
    private volatile boolean readTimedOut;
    private HttpServer stub;
    private QraftApi api;
    private LeaderElection election;

    @AfterEach
    void stop() throws InterruptedException {
        try {
            if (election != null) election.close();
        } finally {
            finished.countDown();
            if (api != null) api.close();
            if (stub != null) stub.stop(0);
            handlers.shutdown();
            assertTrue(handlers.awaitTermination(15, TimeUnit.SECONDS), "HTTP handlers did not finish");
            assertFalse(readTimedOut, "the held read timed out before teardown");
        }
    }

    private void start() throws InterruptedException {
        start("s1");
    }

    private void start(String expectedSession) throws InterruptedException {
        // The read stays open until close returns, so the cleanup PUTs need their own threads.
        stub.setExecutor(handlers);
        stub.start();
        api = QraftApi.builder().address(URI.create("http://127.0.0.1:" + stub.getAddress().getPort())).build();
        election = LeaderElection.builder(api, "leader").ttl(Duration.ofSeconds(10)).retryWait(Duration.ofMillis(200))
                .listener(new LeaderElection.Listener() {
                    @Override
                    public void elected() {
                        heard.add("elected");
                    }

                    @Override
                    public void lost() {
                        heard.add("lost");
                    }
                }).start();
        assertTrue(reading.await(15, TimeUnit.SECONDS), "the campaign did not reach the expected read");
        assertTrue(election.isLeader());
        assertEquals(expectedSession, election.session().orElseThrow());
    }

    private void holdRead(HttpExchange exchange) {
        try (exchange) {
            reading.countDown();
            readTimedOut = !finished.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void answer(HttpExchange exchange, int status, String body, long index) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("X-Qraft-Index", Long.toString(index));
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @RepeatedTest(3)
    void aRefusedAcquisitionReplacesTheInvalidSessionWithoutReportingLoss() throws Exception {
        holdSecondCampaign(false);
        assertEquals(List.of("PUT /v1/session/create", "PUT /v1/kv/leader?acquire=s1",
                "PUT /v1/session/create", "PUT /v1/kv/leader?acquire=s2", "elected",
                "GET /v1/kv/leader?consistent"), heard);
    }

    @RepeatedTest(3)
    void aFailedOwnershipCheckReportsLossAndEndsTheOldSessionBeforeCampaigningAgain() throws Exception {
        IntentionalErrorsHelper.expect(IntentionalErrorFixture.ELECTION_OWNERSHIP_READ_REFUSED, 1);
        holdSecondCampaign(true);
        assertEquals(List.of("PUT /v1/session/create", "PUT /v1/kv/leader?acquire=s1", "elected",
                "GET /v1/kv/leader?consistent", "lost", "PUT /v1/session/destroy/s1",
                "PUT /v1/session/create", "PUT /v1/kv/leader?acquire=s2", "elected",
                "GET /v1/kv/leader?consistent"), heard);
    }

    /** Record HTTP requests and listener calls together, stopping at the new leader's first ownership check. */
    private void holdSecondCampaign(boolean firstAcquired) throws Exception {
        AtomicInteger created = new AtomicInteger();
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/v1/", exchange -> {
            String request = exchange.getRequestMethod() + " " + exchange.getRequestURI();
            heard.add(request);
            exchange.getRequestBody().readAllBytes();
            switch (request) {
                case "PUT /v1/session/create" ->
                        answer(exchange, 200, "{\"ID\":\"s" + created.incrementAndGet() + "\"}", 5);
                case "PUT /v1/kv/leader?acquire=s1" -> {
                    if (firstAcquired) answer(exchange, 200, "true", 6);
                    else answer(exchange, 400, "{\"code\":\"invalid_session\",\"message\":\"Session ended\"}", 6);
                }
                case "GET /v1/kv/leader?consistent" -> {
                    if (created.get() == 1) {
                        answer(exchange, 503, "{\"code\":\"leader_unavailable\","
                                + "\"message\":\"Ownership check unavailable\",\"retryable\":true}", 6);
                    } else {
                        holdRead(exchange);
                    }
                }
                default -> answer(exchange, 200, "true", 7);
            }
        });
        start("s2");
    }

    @RepeatedTest(3)
    void closeReportsLossAndAttemptsSessionDestructionWhenReleaseIsRefused() throws Exception {
        closeDuringRead("PUT /v1/kv/leader?release=s1");
    }

    @RepeatedTest(3)
    void closeReportsLossOnlyOnceWhenSessionDestructionIsRefused() throws Exception {
        closeDuringRead("PUT /v1/session/destroy/s1");
    }

    private void closeDuringRead(String refused) throws Exception {
        List<String> requests = new CopyOnWriteArrayList<>();
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/v1/", exchange -> {
            String request = exchange.getRequestMethod() + " " + exchange.getRequestURI();
            requests.add(request);
            if (request.equals("GET /v1/kv/leader?consistent")) {
                holdRead(exchange);
            } else if (request.equals(refused)) {
                answer(exchange, 503, "{\"code\":\"leader_unavailable\",\"message\":\"No leader\",\"retryable\":true}", 5);
            } else {
                answer(exchange, 200, request.equals("PUT /v1/session/create") ? "{\"ID\":\"s1\"}" : "true", 5);
            }
        });
        start();
        election.close();
        election.close();
        assertAll(
                () -> assertEquals(List.of("elected", "lost"), heard),
                () -> assertFalse(election.isLeader()),
                () -> assertTrue(election.session().isEmpty()),
                () -> assertEquals(List.of("PUT /v1/session/create", "PUT /v1/kv/leader?acquire=s1",
                        "GET /v1/kv/leader?consistent", "PUT /v1/kv/leader?release=s1",
                        "PUT /v1/session/destroy/s1"), requests));
    }

    @RepeatedTest(3)
    void aLeaderKeepsItsLeadershipWhenADefaultReadIsBehindItsAcquisition() throws Exception {
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/v1/session/", exchange -> answer(exchange, 200,
                exchange.getRequestURI().getPath().endsWith("/create") ? "{\"ID\":\"s1\"}" : "true", 5));
        stub.createContext("/v1/kv/leader", exchange -> {
            String query = String.valueOf(exchange.getRequestURI().getRawQuery());
            if (!exchange.getRequestMethod().equals("GET")) {
                answer(exchange, 200, "true", 5);
            } else if (query.contains("consistent")) {
                if (query.contains("index=5")) holdRead(exchange);
                else answer(exchange, 200, HELD, 5);
            } else {
                answer(exchange, 404, "{\"code\":\"key_not_found\",\"message\":\"No such key: leader\"}", 4);
            }
        });
        start();
        // The second consistent read proves the first read and renewal completed without giving up the key.
        assertEquals(List.of("elected"), heard);
    }
}
