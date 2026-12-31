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

package dev.mars.qraft.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.mars.qraft.common.async.RaftExecutorsFixture;
import dev.mars.qraft.raft.InMemoryTransportSimulatorFixture;
import dev.mars.qraft.raft.ManualRaftClusterFixture;
import dev.mars.qraft.raft.RaftNodeMode;
import dev.mars.qraft.raft.grpc.AppendEntriesRequest;
import dev.mars.qraft.raft.grpc.AppendEntriesResponse;
import dev.mars.qraft.server.config.AppConfig;
import dev.mars.qraft.server.ui.AdminUiConfig;
import dev.mars.qraft.state.QraftStateStore;
import dev.mars.qraft.server.http.HttpApiServer;
import dev.mars.qraft.testing.fault.IntentionalErrorsHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static dev.mars.qraft.testing.TestPortsHelper.freePort;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests forwarding writes to the leader (write forwarding list, Phase 2, decisions 1 to 3) on three servers in one JVM:
 * a write to a follower is answered with the leader's answer, which names the leader, and is applied; a session
 * renewal, which only the leader can make, is answered by a follower; a write already forwarded once is refused by a
 * follower, and so is a write to a follower that is draining; and a follower whose leader is gone answers 503.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-11-08
 * @version 1.0
 */
class QraftServerWriteForwardingTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path root;

    private final List<RaftExecutorsFixture> executors = new ArrayList<>();
    private final List<QraftServerService> servers = new ArrayList<>();
    private final List<Integer> httpPorts = new ArrayList<>();
    private final HttpClient http = HttpClient.newHttpClient();

    @AfterEach
    void stop() throws Exception {
        try {
            // Each server is stopped on purpose while the others may still send to it: on Jenkins build 73 the
            // one left running held an election after server2 stopped, and logged it as unreachable.
            for (int i = servers.size() - 1; i >= 0; i--) {
                QraftServerService server = servers.get(i);
                if (server == null) continue;
                IntentionalErrorsHelper.expectPeerShutdownDuringCleanup("server" + (i + 1));
                server.stop().get(30, TimeUnit.SECONDS);
            }
        } finally {
            for (RaftExecutorsFixture executor : executors) executor.close().get(30, TimeUnit.SECONDS);
            http.close();
        }
    }

    private HttpResponse<String> send(int server, String method, String path, String body, String... headers)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + httpPorts.get(server)
                + path)).timeout(Duration.ofSeconds(30))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        for (int i = 0; i < headers.length; i += 2) request.header(headers[i], headers[i + 1]);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** The one server answering a consistent read, or -1. */
    private int leader() {
        int leader = -1;
        for (int i = 0; i < httpPorts.size(); i++) {
            if (servers.get(i) == null) continue;
            try {
                if (send(i, "GET", "/v1/catalog/nodes?consistent", null).statusCode() == 200) {
                    if (leader >= 0) return -1;
                    leader = i;
                }
            } catch (Exception unanswered) {
                return -1;
            }
        }
        return leader;
    }

    /**
     * Code defects list, item 8: every POST was forwarded as a write, so a follower sent the read-only token
     * resolution, authorization and explanation to the leader, which they depend on and can lose an answer to.
     */
    @Test
    void aFollowerAnswersTheReadOnlyPostRoutesItselfAndForwardsNoneOfThem() throws Exception {
        int leader = startClusterWithKnownLeader();
        int follower = (leader + 1) % 3;
        java.util.concurrent.atomic.AtomicInteger forwarded = new java.util.concurrent.atomic.AtomicInteger();
        servers.get(follower).httpApi().orElseThrow().useWriteForwarding((to, request) -> {
            forwarded.incrementAndGet();
            return CompletableFuture.failedFuture(new dev.mars.qraft.raft.ForwardNotSentException("counted"));
        });

        for (String path : List.of("/v1/internal/acl/resolve", "/v1/internal/acl/authorize", "/v1/acl/explain")) {
            HttpResponse<String> answer = send(follower, "POST", path, "{}");
            assertFalse(answer.headers().firstValue("X-Qraft-Forwarded-To").isPresent(), path + ": " + answer.body());
        }

        assertEquals(0, forwarded.get(), "a read-only route is answered from the follower's own applied state");
    }

    @RepeatedTest(3)
    void aStaleDeregistrationThroughAFollowerLeavesTheReplacementVisibleImmediately() throws Exception {
        int leader = startClusterWithKnownLeader();
        int follower = (leader + 1) % 3;
        String create = """
                {"service":{"serviceId":"web-1","serviceName":"web","address":"10.0.0.1","port":%d},
                 "expectedModifyIndex":0}
                """;
        HttpResponse<String> created = send(follower, "PUT", "/v1/catalog/register", create.formatted(8080),
                "X-Qraft-Node", "host-a");
        assertEquals(200, created.statusCode(), created.body());
        long reviewed = webInstance(follower, 0).required("modifyIndex").asLong();
        assertTrue(reviewed > 0);
        String remove = JSON.writeValueAsString(Map.of("serviceId", "web-1", "expectedModifyIndex", reviewed));

        // A second operator removes the reviewed instance and reuses its identity on the leader.
        HttpResponse<String> deleted = send(leader, "PUT", "/v1/catalog/deregister", remove,
                "X-Qraft-Node", "host-a");
        assertEquals(200, deleted.statusCode(), deleted.body());
        assertTrue(JSON.readTree(deleted.body()).required("deregistered").asBoolean());
        HttpResponse<String> recreated = send(leader, "PUT", "/v1/catalog/register", create.formatted(9090),
                "X-Qraft-Node", "host-a");
        assertEquals(200, recreated.statusCode(), recreated.body());
        JsonNode replacement = webInstance(leader, 0);
        assertEquals(9090, replacement.required("port").asInt());
        assertTrue(replacement.required("createIndex").asLong() > reviewed);

        HttpResponse<String> conflict = send(follower, "PUT", "/v1/catalog/deregister", remove,
                "X-Qraft-Node", "host-a");
        assertEquals(409, conflict.statusCode(), conflict.body());
        assertEquals("server" + (leader + 1), conflict.headers().firstValue("X-Qraft-Forwarded-To").orElseThrow());
        JsonNode error = JSON.readTree(conflict.body());
        assertEquals("service_conflict", error.required("code").asText());
        assertFalse(error.required("retryable").asBoolean(true));
        long refusedAt = Long.parseLong(conflict.headers().firstValue("X-Qraft-Index").orElseThrow());
        assertTrue(refusedAt > replacement.required("modifyIndex").asLong());
        // The first read after the 409 must already include the refusal. Polling would hide a stale answer.
        assertEquals(replacement, webInstance(follower, refusedAt));
        assertEquals(replacement, webInstance(leader, refusedAt));
    }

    private JsonNode webInstance(int server, long minimumIndex) throws Exception {
        HttpResponse<String> read = send(server, "GET", "/v1/catalog/service/web", null);
        assertEquals(200, read.statusCode(), read.body());
        assertTrue(Long.parseLong(read.headers().firstValue("X-Qraft-Index").orElseThrow()) >= minimumIndex);
        JsonNode instances = JSON.readTree(read.body());
        assertEquals(1, instances.size(), read.body());
        return instances.required(0);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {200, 409})
    void aForwardedAnswerDisclosesALocalApplyTimeoutWithoutReplayingTheRequest(int status) throws Exception {
        int leader = startClusterWithKnownLeader();
        int follower = (leader + 1) % 3;
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        servers.get(follower).httpApi().orElseThrow().useWriteForwarding((to, request) -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(dev.mars.qraft.raft.grpc.ForwardResponse.newBuilder()
                    .setStatus(status).putHeaders("X-Qraft-Index", "1000000")
                    .setBody(com.google.protobuf.ByteString.copyFromUtf8("{}")).build());
        });
        var reply = send(follower, "PUT", "/v1/catalog/register", "{}");
        assertEquals(status, reply.statusCode());
        assertEquals("1000000", reply.headers().firstValue("X-Qraft-Index").orElseThrow());
        assertEquals(1, calls.get());
        assertEquals("true", reply.headers().firstValue("X-Qraft-Local-Apply-Pending").orElse(""));
    }

    @Test
    void aLaggingForwarderConfirmsBothResultsBeforeItsLocalReadCatchesUp() throws Exception {
        var runtime = RaftExecutorsFixture.create();
        executors.add(runtime);
        InMemoryTransportSimulatorFixture.clearAllTransports();
        try (var cluster = new ManualRaftClusterFixture(runtime)) {
            var members = java.util.Set.of("one", "two", "three");
            var held = new java.util.concurrent.atomic.AtomicBoolean();
            var transport = new InMemoryTransportSimulatorFixture("one") {
                @Override public CompletableFuture<AppendEntriesResponse> sendAppendEntries(
                        String target, AppendEntriesRequest request) {
                    if (held.get() && target.equals("two") && request.getEntriesCount() > 0) {
                        return new CompletableFuture<>();
                    }
                    return super.sendAppendEntries(target, request);
                }
            };
            var first = new QraftStateStore();
            var lagging = new QraftStateStore();
            var leader = cluster.add(cluster.builder("one", members, transport, first, RaftNodeMode.volatileMode()));
            var follower = cluster.add(cluster.builder("two", members, new InMemoryTransportSimulatorFixture("two"),
                    lagging, RaftNodeMode.volatileMode()));
            var third = cluster.add(cluster.builder("three", members, new InMemoryTransportSimulatorFixture("three"),
                    new QraftStateStore(), RaftNodeMode.volatileMode()));
            ManualRaftClusterFixture.startAll(leader, follower, third);
            cluster.elect(leader);
            cluster.heartbeatUntil(leader, () -> lagging.getLastAppliedIndex() >= 2, "initial leadership applied");
            try (var upstream = new HttpApiServer(0, leader, first);
                 var local = new HttpApiServer(0, follower, lagging, java.time.Clock.systemUTC(),
                         AdminUiConfig.disabled(), null, Duration.ofSeconds(1))) {
                var calls = new java.util.concurrent.atomic.AtomicInteger();
                local.useWriteForwarding((to, request) -> {
                    calls.incrementAndGet();
                    return upstream.forwardTarget().apply(request);
                });
                upstream.start().join();
                local.start().join();
                httpPorts.add(upstream.port());
                httpPorts.add(local.port());
                held.set(true);
                String create = """
                        {"service":{"serviceId":"web-1","serviceName":"web","address":"10.0.0.1","port":8080},
                         "expectedModifyIndex":0}
                        """;
                for (int status : List.of(200, 409)) {
                    var reply = send(1, "PUT", "/v1/catalog/register", create, "X-Qraft-Node", "host-a");
                    assertEquals(status, reply.statusCode(), reply.body());
                    assertEquals("true", reply.headers().firstValue("X-Qraft-Local-Apply-Pending").orElse(""));
                    long index = Long.parseLong(reply.headers().firstValue("X-Qraft-Index").orElseThrow());
                    assertTrue(lagging.getLastAppliedIndex() < index);
                    assertEquals(index, first.getLastAppliedIndex());
                    var stale = send(1, "GET", "/v1/catalog/service/web", null);
                    assertEquals(200, stale.statusCode(), stale.body());
                    assertEquals(0, JSON.readTree(stale.body()).size());
                    var current = send(0, "GET", "/v1/catalog/service/web?consistent", null);
                    assertEquals(200, current.statusCode(), current.body());
                    assertEquals("web-1", JSON.readTree(current.body()).required(0).required("serviceId").asText());
                }
                assertEquals(2, calls.get());
                held.set(false);
                cluster.heartbeatUntil(leader, () -> first.getLastAppliedIndex() == lagging.getLastAppliedIndex(),
                        "the follower includes the rejected edit");
                assertEquals(webInstance(0, first.getLastAppliedIndex()), webInstance(1, first.getLastAppliedIndex()));
            }
        } finally {
            InMemoryTransportSimulatorFixture.clearAllTransports();
        }
    }

    @Test
    void aFollowerAnswersAWriteWithTheLeadersAnswer() throws Exception {
        int leader = startClusterWithKnownLeader();
        int follower = (leader + 1) % 3;

        HttpResponse<String> written = send(follower, "PUT", "/v1/kv/app/config?flags=7", "forwarded");
        assertEquals(200, written.statusCode(), written.body());
        assertEquals("true", written.body());
        assertEquals("server" + (leader + 1), written.headers().firstValue("X-Qraft-Forwarded-To").orElseThrow());
        long writtenAt = Long.parseLong(written.headers().firstValue("X-Qraft-Index").orElseThrow());
        long applied = Long.parseLong(send(follower, "GET", "/raft/status", null).headers()
                .firstValue("X-Qraft-Index").orElseThrow());
        assertTrue(applied >= writtenAt, "the follower answers once it has applied the write itself, so its own reads "
                + "see it: applied " + applied + ", written at " + writtenAt);
        HttpResponse<String> read = send(leader, "GET", "/v1/kv/app/config", null);
        assertEquals(200, read.statusCode(), read.body());
        assertEquals(7, JSON.readTree(read.body()).get(0).path("Flags").asInt(), "the query came with the write");

        assertEquals(200, send(follower, "PUT", "/v1/catalog/register", "{\"node\":{\"address\":\"10.0.0.1\"}}",
                "X-Qraft-Node", "host-a").statusCode(), "the identity header is carried to the leader");
        String createOnly = """
                {"service":{"serviceId":"web-1","serviceName":"web","address":"10.0.0.1","port":8080},
                 "expectedModifyIndex":0}
                """;
        assertEquals(200, send(follower, "PUT", "/v1/catalog/register", createOnly,
                "X-Qraft-Node", "host-a").statusCode());
        HttpResponse<String> conflict = send(follower, "PUT", "/v1/catalog/register", createOnly,
                "X-Qraft-Node", "host-a");
        assertEquals(409, conflict.statusCode(), conflict.body());
        assertEquals("service_conflict", JSON.readTree(conflict.body()).required("code").asText());
        assertFalse(JSON.readTree(conflict.body()).required("retryable").asBoolean());
        assertEquals("server" + (leader + 1), conflict.headers().firstValue("X-Qraft-Forwarded-To").orElseThrow());
        long refusedAt = Long.parseLong(conflict.headers().firstValue("X-Qraft-Index").orElseThrow());
        HttpResponse<String> reviewed = send(follower, "GET", "/v1/catalog/service/web", null);
        assertTrue(Long.parseLong(reviewed.headers().firstValue("X-Qraft-Index").orElseThrow()) >= refusedAt);
        assertEquals(1, JSON.readTree(reviewed.body()).size());
        HttpResponse<String> created = send(follower, "PUT", "/v1/session/create", "{\"Node\":\"host-a\",\"TTL\":\"10s\"}");
        assertEquals(200, created.statusCode(), created.body());
        String session = JSON.readTree(created.body()).path("ID").asText();
        assertEquals(200, send(follower, "PUT", "/v1/session/renew/" + session, null).statusCode(),
                "a renewal, which only the leader makes, through a follower");

        HttpResponse<String> twice = send(follower, "PUT", "/v1/kv/app/again", "x", "X-Qraft-Forwarded-By", "server9");
        assertEquals(503, twice.statusCode(), twice.body());
        assertEquals("leader_unavailable", JSON.readTree(twice.body()).path("code").asText());

        HttpApiServer followerApi = servers.get(follower).httpApi().orElseThrow();
        followerApi.useWriteForwarding((to, request) -> CompletableFuture.failedFuture(
                new dev.mars.qraft.raft.ForwardNotSentException("refused by the test")));
        HttpResponse<String> notSent = send(follower, "PUT", "/v1/kv/app/not-sent", "x");
        assertEquals(503, notSent.statusCode(), notSent.body());
        assertEquals("leader_unavailable", JSON.readTree(notSent.body()).path("code").asText(),
                "a write that never reached the leader was not applied, so the caller may send it elsewhere");
        followerApi.useWriteForwarding((to, request) -> CompletableFuture.failedFuture(
                new IllegalStateException("lost after it was sent")));
        HttpResponse<String> lost = send(follower, "PUT", "/v1/kv/app/lost", "x");
        assertEquals(503, lost.statusCode(), lost.body());
        assertEquals("outcome_unknown", JSON.readTree(lost.body()).path("code").asText(),
                "a write lost after it was sent may have been applied");
        assertFalse(JSON.readTree(lost.body()).path("retryable").asBoolean(true),
                "a write that may have been applied is not a retryable refusal (code defects list, decision 1)");
        followerApi.useWriteForwarding(servers.get(follower).forwardingTransport());

        int draining = (leader + 2) % 3;
        servers.get(draining).httpApi().orElseThrow().enterDrainMode().get(10, TimeUnit.SECONDS);
        HttpResponse<String> drained = send(draining, "PUT", "/v1/kv/app/draining", "x");
        assertEquals(503, drained.statusCode(), drained.body());
        assertEquals("draining", JSON.readTree(drained.body()).path("code").asText(),
                "a draining server takes no new write, not even to forward it");

        // The two servers are stopped on purpose; the survivor may log them as unreachable peers.
        IntentionalErrorsHelper.expectPeerShutdownDuringCleanup("server" + (leader + 1));
        servers.get(leader).stop().get(30, TimeUnit.SECONDS);
        servers.set(leader, null);
        int other = (leader + 2) % 3;
        IntentionalErrorsHelper.expectPeerShutdownDuringCleanup("server" + (other + 1));
        servers.get(other).stop().get(30, TimeUnit.SECONDS);
        servers.set(other, null);
        long started = System.nanoTime();
        HttpResponse<String> alone = send(follower, "PUT", "/v1/kv/app/alone", "x");
        assertEquals(503, alone.statusCode(), alone.body());
        assertEquals("leader_unavailable", JSON.readTree(alone.body()).path("code").asText());
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(4),
                "a follower whose leader has gone answers promptly, so its caller can try another server");
    }

    @Test
    void aWriteForwardedToALeaderThisServerStopsFollowingIsAnsweredAtOnceAsPerhapsApplied() throws Exception {
        int leader = startClusterWithKnownLeader();
        int follower = (leader + 1) % 3;

        // A leader cut off by the network takes a forwarded write on a connection that still looks ready and never
        // answers it (DockerClientTopologyTest, 2026-11-13); this forward never answers either.
        CompletableFuture<Long> forwardedAt = new CompletableFuture<>();
        servers.get(follower).httpApi().orElseThrow().useWriteForwarding((to, request) -> {
            forwardedAt.complete(System.nanoTime());
            return new CompletableFuture<>();
        });
        CompletableFuture<Long> answeredAt = new CompletableFuture<>();
        CompletableFuture<HttpResponse<String>> answer = http.sendAsync(HttpRequest.newBuilder(URI.create(
                        "http://localhost:" + httpPorts.get(follower) + "/v1/kv/app/held"))
                .PUT(HttpRequest.BodyPublishers.ofString("x")).build(), HttpResponse.BodyHandlers.ofString())
                .whenComplete((response, failure) -> answeredAt.complete(System.nanoTime()));
        long sent = forwardedAt.get(10, TimeUnit.SECONDS);

        // The leader is stopped on purpose; the others may log it as an unreachable peer.
        IntentionalErrorsHelper.expectPeerShutdownDuringCleanup("server" + (leader + 1));
        servers.get(leader).stop().get(30, TimeUnit.SECONDS);
        servers.set(leader, null);
        long stopped = System.nanoTime();

        HttpResponse<String> held = answer.get(30, TimeUnit.SECONDS);
        assertEquals(503, held.statusCode(), held.body());
        assertEquals("outcome_unknown", JSON.readTree(held.body()).path("code").asText(),
                "the write was sent, so it may have been applied");
        assertFalse(JSON.readTree(held.body()).path("retryable").asBoolean(true),
                "a write that may have been applied is not a retryable refusal (code defects list, decision 1)");
        long answered = answeredAt.get();
        assertTrue(answered - stopped < TimeUnit.SECONDS.toNanos(3), "answered within "
                + TimeUnit.NANOSECONDS.toMillis(answered - stopped) + " ms of the leader stopping: a follower answers "
                + "once it stops following that leader, so its caller can try another server while the write's check "
                + "still has time");
        assertTrue(answered - sent < HttpApiServer.DEFAULT_RAFT_TIMEOUT.multipliedBy(2).toNanos(), "answered before "
                + "the follower's own wait for the leader's answer ended");
    }

    @Test
    void aWriteNotYetSentWhenThisServerStopsFollowingItsLeaderIsAnsweredAsNotApplied() throws Exception {
        // Jenkins build 80: the leader stopped while a forward waited for its connection; the follower stopped
        // following it before the write was sent, and answered outcome_unknown, though the write was never sent.
        int leader = startClusterWithKnownLeader();
        int follower = (leader + 1) % 3;

        // A forward still waiting for its connection: a call that is never sent.
        CompletableFuture<dev.mars.qraft.raft.ForwardCall> waiting = new CompletableFuture<>();
        servers.get(follower).httpApi().orElseThrow().useWriteForwarding((to, request) -> {
            dev.mars.qraft.raft.ForwardCall call = new dev.mars.qraft.raft.ForwardCall();
            waiting.complete(call);
            return call;
        });
        CompletableFuture<HttpResponse<String>> answer = http.sendAsync(HttpRequest.newBuilder(URI.create(
                        "http://localhost:" + httpPorts.get(follower) + "/v1/kv/app/waiting"))
                .PUT(HttpRequest.BodyPublishers.ofString("x")).build(), HttpResponse.BodyHandlers.ofString());
        dev.mars.qraft.raft.ForwardCall call = waiting.get(10, TimeUnit.SECONDS);

        // The leader is stopped on purpose; the others may log it as an unreachable peer.
        IntentionalErrorsHelper.expectPeerShutdownDuringCleanup("server" + (leader + 1));
        servers.get(leader).stop().get(30, TimeUnit.SECONDS);
        servers.set(leader, null);

        HttpResponse<String> unsent = answer.get(30, TimeUnit.SECONDS);
        assertEquals(503, unsent.statusCode(), unsent.body());
        assertEquals("leader_unavailable", JSON.readTree(unsent.body()).path("code").asText(),
                "a write withdrawn before it was sent was not applied, so the caller may send it elsewhere");
        assertTrue(!call.markSent(), "the write was withdrawn, and is never sent");
    }

    @Test
    void aCommittedWriteWhoseForwardedReplyWasLostSurvivesAFullClusterRestart() throws Exception {
        int leader = startClusterWithKnownLeader();
        int follower = (leader + 1) % 3;
        String key = "/v1/kv/app/lost-reply";
        assertEquals(200, send(leader, "PUT", key, "before").statusCode());
        var forward = servers.get(follower).forwardingTransport();
        var committed = new CompletableFuture<Integer>();
        servers.get(follower).httpApi().orElseThrow().useWriteForwarding((to, request) ->
                forward.apply(to, request).thenCompose(reply -> {
                    committed.complete(reply.getStatus());
                    return CompletableFuture.failedFuture(new java.io.IOException("reply lost after commit"));
                }));
        HttpResponse<String> lost = send(follower, "PUT", key, "after");
        assertEquals(200, committed.get(10, TimeUnit.SECONDS));
        assertEquals(503, lost.statusCode());
        assertEquals("outcome_unknown", JSON.readTree(lost.body()).required("code").asText());
        assertFalse(JSON.readTree(lost.body()).required("retryable").asBoolean(true));
        assertEquals("after", send(leader, "GET", key + "?raw", null).body());

        // Stop the original leader first. Reopen every server from its own configuration and real WAL.
        for (int offset = 0; offset < 3; offset++) {
            int index = (leader + offset) % 3;
            IntentionalErrorsHelper.expectPeerShutdownDuringCleanup("server" + (index + 1));
            servers.get(index).stop().get(30, TimeUnit.SECONDS);
            servers.set(index, null);
        }
        for (RaftExecutorsFixture executor : executors) executor.close().get(30, TimeUnit.SECONDS);
        executors.clear();
        servers.clear();
        for (String id : List.of("server1", "server2", "server3")) {
            configureServer(root.resolve(id + ".json"));
        }
        int recovered = startConfiguredServers();
        HttpResponse<String> read = send(recovered, "GET", key + "?raw", null);
        assertEquals(200, read.statusCode());
        assertEquals("after", read.body(), "the client did not retry the ambiguous write");
    }

    private int startClusterWithKnownLeader() throws Exception {
        Map<String, Integer> raftPorts = new LinkedHashMap<>();
        Map<String, String> nodes = new LinkedHashMap<>();
        for (String id : List.of("server1", "server2", "server3")) {
            int raft = freePort();
            raftPorts.put(id, raft);
            nodes.put(id, "localhost:" + raft);
        }
        for (String id : nodes.keySet()) {
            int port = freePort();
            httpPorts.add(port);
            Path configuration = root.resolve(id + ".json");
            JSON.writeValue(configuration.toFile(), Map.of("version", 1, "server", Map.of(
                    "id", id, "http", Map.of("port", port),
                    "raft", Map.of("port", raftPorts.get(id), "nodes", nodes, "electionTimeoutMs", 600,
                            "heartbeatIntervalMs", 150, "storage", Map.of("path", root.resolve(id).toString())),
                    "telemetry", Map.of("enabled", false))));
            configureServer(configuration);
        }
        return startConfiguredServers();
    }

    private void configureServer(Path configuration) throws Exception {
        AppConfig config = AppConfig.fromFile(configuration);
        config.validate();
        RaftExecutorsFixture executor = RaftExecutorsFixture.create();
        executors.add(executor);
        servers.add(new QraftServerService(executor.stateLoop(), executor.blockingTasks(), config));
    }

    private int startConfiguredServers() throws Exception {
        for (QraftServerService server : servers) server.start().get(30, TimeUnit.SECONDS);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        do {
            int leader = leader();
            if (leader >= 0) {
                int follower = (leader + 1) % 3;
                HttpResponse<String> status = send(follower, "GET", "/raft/status", null);
                if (status.statusCode() == 200 && ("server" + (leader + 1)).equals(
                        JSON.readTree(status.body()).path("leaderId").asText())) return leader;
            }
            Thread.sleep(50);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("The follower did not identify the elected leader");
    }
}
