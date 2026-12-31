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

package dev.mars.qraft.server.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.mars.qraft.common.async.RaftExecutorsFixture;
import dev.mars.qraft.raft.PeerlessTransportFixture;
import dev.mars.qraft.raft.RaftNode;
import dev.mars.qraft.raft.RaftNodeMode;
import dev.mars.qraft.state.ProtobufRaftCommandCodec;
import dev.mars.qraft.state.QraftStateStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests read consistency and blocking queries on the server (consistency list, Phase 3): {@code consistent},
 * {@code stale} and the default on the leader, {@code consistent} refused on a server without a leader, the
 * leader-contact headers, blocking key/value and catalog reads that wake on a change or answer at their wait, and the
 * refusal of malformed options; and (UI-4 list, decision 1) the answering server's name on every answer and the
 * consistency each read applied.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-11-08
 * @version 1.0
 */
class HttpApiServerConsistencyTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private RaftExecutorsFixture runtime;
    private RaftNode node;
    private QraftStateStore state;
    private HttpApiServer server;
    private final HttpClient http = HttpClient.newHttpClient();

    @AfterEach
    void stop() throws Exception {
        try {
            if (server != null) server.close();
            if (node != null) node.stop().get(10, TimeUnit.SECONDS);
        } finally {
            if (runtime != null) runtime.close().get(10, TimeUnit.SECONDS);
            http.close();
        }
    }

    private void start(Set<String> members) throws Exception {
        runtime = RaftExecutorsFixture.create();
        state = new QraftStateStore();
        node = RaftNode.builder().stateLoop(runtime.stateLoop()).blockingTasks(runtime.blockingTasks())
                .nodeId("c-node").clusterNodes(members).transport(new PeerlessTransportFixture())
                .stateMachine(state).commandCodec(new ProtobufRaftCommandCodec()).mode(RaftNodeMode.volatileMode())
                .electionTimeout(25).heartbeatInterval(10_000).build();
        node.start().get(10, TimeUnit.SECONDS);
        if (members.size() == 1) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!node.isLeader() && System.nanoTime() < deadline) Thread.sleep(10);
        }
        server = new HttpApiServer(0, node, state);
        server.start().get(10, TimeUnit.SECONDS);
    }

    private HttpResponse<String> send(String method, String pathAndQuery, String body, String... headers)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port()
                + pathAndQuery)).method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body));
        for (int i = 0; i < headers.length; i += 2) request.header(headers[i], headers[i + 1]);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String header(HttpResponse<String> response, String name) {
        return response.headers().firstValue(name).orElse(null);
    }

    private static String code(HttpResponse<String> response) throws Exception {
        return JSON.readTree(response.body()).path("code").asText();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"9223372036854775807h", "18446744073709551616s"})
    void anOverflowingWaitIsAnInvalidQuery(String wait) throws Exception {
        start(Set.of("c-node"));
        var reply = send("GET", "/v1/catalog/nodes?index=1&wait=" + wait, null);
        assertEquals(400, reply.statusCode(), reply.body());
        assertEquals("invalid_query", code(reply));
    }

    @Test
    void leadershipLostWhileAConsistentReadIsWaitingRequiresAnotherLeader() throws Exception {
        runtime = RaftExecutorsFixture.create();
        var cluster = new dev.mars.qraft.raft.ManualRaftClusterFixture(runtime);
        QraftStateStore store = new QraftStateStore();
        node = cluster.add(cluster.builder("c-node", Set.of("c-node"), new PeerlessTransportFixture(),
                store, RaftNodeMode.volatileMode()));
        node.start().get(10, TimeUnit.SECONDS);
        cluster.elect(node);
        server = new HttpApiServer(0, node, store);
        server.start().get(10, TimeUnit.SECONDS);
        assertEquals(200, send("PUT", "/v1/kv/ready", "yes").statusCode());
        long index = store.getLastAppliedIndex();
        var read = http.sendAsync(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port()
                + "/v1/catalog/nodes?consistent&index=" + index + "&wait=10s")).build(),
                HttpResponse.BodyHandlers.ofString());
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!dev.mars.qraft.server.IndexWaitHelper.waiting(store) && !read.isDone() && System.nanoTime() < end) Thread.sleep(5);
        assertTrue(dev.mars.qraft.server.IndexWaitHelper.waiting(store), "request did not reach the applied index wait");
        node.handleAppendEntriesRequest(dev.mars.qraft.raft.grpc.AppendEntriesRequest.newBuilder()
                .setTerm(node.getCurrentTerm() + 1).setLeaderId("replacement")
                .setPrevLogIndex(node.getLastLogIndex()).setPrevLogTerm(node.getLastLogTerm())
                .setLeaderCommit(index).build()).get(5, TimeUnit.SECONDS);
        assertFalse(node.isLeader());
        store.setLastAppliedIndex(index + 1);
        var reply = read.get(5, TimeUnit.SECONDS);
        assertEquals(503, reply.statusCode(), reply.body());
        assertEquals("leader_unavailable", code(reply));
    }

    @Test
    void theLeaderAnswersEveryModeAndSaysItIsTheLeader() throws Exception {
        start(Set.of("c-node"));
        send("PUT", "/v1/kv/a", "1");

        for (String query : new String[] {"", "?stale", "?consistent"}) {
            HttpResponse<String> kv = send("GET", "/v1/kv/a" + query, null);
            assertEquals(200, kv.statusCode(), query + ": " + kv.body());
            assertEquals("true", header(kv, "X-Qraft-Known-Leader"), query);
            assertEquals("0", header(kv, "X-Qraft-Last-Contact"), query);
            HttpResponse<String> nodes = send("GET", "/v1/catalog/nodes" + query, null);
            assertEquals(200, nodes.statusCode(), query + ": " + nodes.body());
            assertEquals("true", header(nodes, "X-Qraft-Known-Leader"), query);
        }
        assertEquals(200, send("GET", "/v1/health/service/web?passing&consistent", null).statusCode());
    }

    @Test
    void aServerWithoutALeaderRefusesAConsistentReadAndAnswersAStaleOne() throws Exception {
        start(Set.of("c-node", "absent-peer"));

        HttpResponse<String> consistent = send("GET", "/v1/catalog/nodes?consistent", null);
        assertEquals(503, consistent.statusCode(), consistent.body());
        assertEquals("leader_unavailable", code(consistent));
        assertEquals(503, send("GET", "/v1/kv/a?consistent", null).statusCode());

        HttpResponse<String> stale = send("GET", "/v1/catalog/nodes?stale", null);
        assertEquals(200, stale.statusCode(), stale.body());
        assertEquals("false", header(stale, "X-Qraft-Known-Leader"));
    }

    @Test
    void aBlockingKeyValueReadWakesOnAWriteAndOtherwiseAnswersAtItsWait() throws Exception {
        start(Set.of("c-node"));
        send("PUT", "/v1/kv/a", "1");
        long index = Long.parseLong(header(send("GET", "/v1/kv/a", null), "X-Qraft-Index"));

        long started = System.nanoTime();
        HttpResponse<String> timedOut = send("GET", "/v1/kv/a?index=" + index + "&wait=300ms", null);
        assertEquals(200, timedOut.statusCode());
        assertEquals(Long.toString(index), header(timedOut, "X-Qraft-Index"));
        assertTrue(System.nanoTime() - started >= TimeUnit.MILLISECONDS.toNanos(300), "it waited");

        CompletableFuture<HttpResponse<String>> blocked = CompletableFuture.supplyAsync(() -> {
            try {
                return send("GET", "/v1/kv/a?index=" + index + "&wait=30s", null);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        awaitIndexWait(blocked);
        assertFalse(blocked.isDone(), "nothing changed yet");
        send("PUT", "/v1/kv/a", "2");

        HttpResponse<String> woken = blocked.get(10, TimeUnit.SECONDS);
        assertTrue(Long.parseLong(header(woken, "X-Qraft-Index")) > index);
        assertTrue(woken.body().contains("\"Value\":\"Mg==\""), woken.body());
    }

    @Test
    void aBlockingCatalogReadWakesOnARegistration() throws Exception {
        start(Set.of("c-node"));
        long index = Long.parseLong(header(send("GET", "/v1/catalog/nodes", null), "X-Qraft-Index"));
        CompletableFuture<HttpResponse<String>> blocked = CompletableFuture.supplyAsync(() -> {
            try {
                return send("GET", "/v1/catalog/nodes?index=" + index + "&wait=30s", null);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        awaitIndexWait(blocked);
        assertFalse(blocked.isDone());

        HttpResponse<String> registered = send("PUT", "/v1/catalog/register",
                "{\"node\":{\"address\":\"127.0.0.1\"}}", "X-Qraft-Node", "web-1");
        assertEquals(200, registered.statusCode(), registered.body());

        HttpResponse<String> woken = blocked.get(10, TimeUnit.SECONDS);
        assertTrue(Long.parseLong(header(woken, "X-Qraft-Index")) > index);
        assertTrue(woken.body().contains("web-1"), woken.body());
    }

    private void awaitIndexWait(CompletableFuture<?> result) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!dev.mars.qraft.server.IndexWaitHelper.waiting(state) && !result.isDone()
                && System.nanoTime() < deadline) Thread.sleep(5);
        assertTrue(dev.mars.qraft.server.IndexWaitHelper.waiting(state), "the read must reach the index wait");
    }

    @Test
    void everyConsistentReadRefusesAnUnconfirmedLeaderWithoutLeakingASuccessHeader() throws Exception {
        start(Set.of("c-node", "absent-peer"));
        for (String path : new String[] {"/v1/catalog/nodes", "/v1/catalog/services", "/v1/catalog/service/web",
                "/v1/catalog/node-services/host", "/v1/health/state/any", "/v1/health/service/web",
                "/v1/session/list", "/v1/kv/a", "/v1/internal/ui/locks", "/v1/internal/ui/sessions",
                "/v1/internal/ui/services", "/v1/tenants", "/v1/tenant/default",
                "/v1/namespaces", "/v1/namespace/default"}) {
            var refused = send("GET", path + "?consistent", null);
            assertEquals(503, refused.statusCode(), path + " " + refused.body());
            assertEquals("leader_unavailable", code(refused), path);
            assertEquals(null, header(refused, "X-Qraft-Consistency"), path);
        }
    }

    @Test
    void invalidScopesAndMethodsAreRejectedBeforeSelectingAnyRecords() throws Exception {
        start(Set.of("c-node"));
        for (String path : new String[] {"/v1/catalog/services", "/v1/catalog/service/web",
                "/v1/catalog/node-services/host", "/v1/health/state/any", "/v1/health/service/web",
                "/v1/internal/ui/services"}) {
            var wrongVerb = send("POST", path, "{}");
            assertEquals(405, wrongVerb.statusCode(), path);
            assertEquals("method_not_allowed", code(wrongVerb), path);
            var wrongScope = send("GET", path, null, "X-Qraft-Namespace", "bad_scope");
            assertEquals(400, wrongScope.statusCode(), path + " " + wrongScope.body());
            assertEquals("invalid_scope", code(wrongScope), path);
            assertEquals(null, header(wrongScope, "X-Qraft-Index"), path);
            var stale = send("GET", path + "?&stale&&index=1&wait=1ms", null);
            assertEquals(200, stale.statusCode(), path + " " + stale.body());
            assertEquals("stale", header(stale, "X-Qraft-Consistency"), path);
        }
    }

    @Test
    void malformedOptionsAreRefused() throws Exception {
        start(Set.of("c-node"));

        for (String query : new String[] {"?stale&consistent", "?index=x", "?index=-1", "?wait=5", "?wait=11m",
                "?wait=x", "?other"}) {
            HttpResponse<String> nodes = send("GET", "/v1/catalog/nodes" + query, null);
            assertEquals(400, nodes.statusCode(), query + ": " + nodes.body());
            assertEquals("invalid_query", code(nodes), query);
            assertEquals(400, send("GET", "/v1/kv/a" + query, null).statusCode(), "kv " + query);
        }
    }

    @Test
    void anUnrecognisedSuffixCannotExposeAnOperatorsView() throws Exception {
        start(Set.of("c-node"));
        for (String path : new String[]{"/v1/internal/ui/locks", "/v1/internal/ui/sessions",
                "/v1/operator/configuration"}) {
            var answer = send("GET", path + "/other", null);
            assertEquals(404, answer.statusCode(), path);
            assertEquals("not_found", code(answer));
        }
        for (String path : new String[]{"/v1/internal/ui/sessions", "/v1/operator/autopilot/health",
                "/v1/operator/raft/members", "/v1/operator/raft/storage"}) {
            assertEquals(405, send("POST", path, "{}").statusCode(), path);
        }
        var current = send("GET", "/v1/internal/ui/sessions?&consistent&&", null);
        assertEquals(200, current.statusCode(), current.body());
        assertEquals("consistent", header(current, "X-Qraft-Consistency"));
    }

    @Test
    void everyAnswerNamesTheServerThatGaveIt() throws Exception {
        start(Set.of("c-node"));

        String[][] requests = {
                {"GET", "/v1/catalog/nodes"}, {"GET", "/raft/status"}, {"GET", "/health/live"},
                {"GET", "/v1/operator/raft/members"}, {"POST", "/v1/catalog/nodes"}, {"GET", "/no/such/route"},
                {"GET", "/v1/catalog/nodes?index=x"}};
        int[] statuses = {200, 200, 200, 200, 405, 404, 400};
        for (int i = 0; i < requests.length; i++) {
            HttpResponse<String> answer = send(requests[i][0], requests[i][1], null);
            String request = requests[i][0] + " " + requests[i][1];
            assertEquals(statuses[i], answer.statusCode(), request + ": " + answer.body());
            assertEquals("c-node", header(answer, "X-Qraft-Answered-By"), request);
        }
    }

    @Test
    void aReadNamesTheConsistencyItApplied() throws Exception {
        start(Set.of("c-node"));
        send("PUT", "/v1/kv/a", "1");

        String[][] modes = {{"", "default"}, {"?stale", "stale"}, {"?consistent", "consistent"}};
        for (String[] mode : modes) {
            for (String path : new String[] {"/v1/catalog/nodes", "/v1/kv/a", "/v1/internal/ui/services",
                    "/v1/health/state/any", "/v1/tenants"}) {
                HttpResponse<String> answer = send("GET", path + mode[0], null);
                assertEquals(200, answer.statusCode(), path + mode[0] + ": " + answer.body());
                assertEquals(mode[1], header(answer, "X-Qraft-Consistency"), path + mode[0]);
            }
        }
        // The operator reads answer this server's own state and take no consistency option.
        assertEquals(null, header(send("GET", "/raft/status", null), "X-Qraft-Consistency"));
        // A refused read applied no consistency.
        assertEquals(null, header(send("GET", "/v1/catalog/nodes?stale&consistent", null), "X-Qraft-Consistency"));
    }
}
