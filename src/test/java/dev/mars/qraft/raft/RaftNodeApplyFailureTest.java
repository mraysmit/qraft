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
import com.google.protobuf.ByteString;
import dev.mars.qraft.common.Node;
import dev.mars.qraft.server.http.HttpApiServer;
import dev.mars.qraft.server.session.SessionTtlExpiry;
import dev.mars.qraft.state.NodeCommand;
import dev.mars.qraft.state.session.SessionCommand;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import dev.mars.qraft.raft.grpc.AppendEntriesRequest;
import dev.mars.qraft.raft.grpc.AppendEntriesResponse;
import dev.mars.qraft.raft.grpc.InstallSnapshotRequest;
import dev.mars.qraft.raft.grpc.InstallSnapshotResponse;
import dev.mars.qraft.raft.grpc.LogEntry;
import dev.mars.qraft.raft.grpc.VoteRequest;
import dev.mars.qraft.raft.grpc.VoteResponse;
import dev.mars.qraft.common.async.RaftExecutorsFixture;
import dev.mars.qraft.state.ProtobufRaftCommandCodec;
import dev.mars.qraft.state.QraftStateStore;
import dev.mars.qraft.testing.fault.InjectedFaultFixture;
import dev.mars.qraft.testing.fault.IntentionalErrorsHelper;
import dev.mars.qraft.testing.RaftTestCommandsHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_FENCED_OPERATION;
import static dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_STATE_MACHINE_APPLY_FAILURE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests that a committed entry the state machine fails to apply fences the node instead of being
 * skipped. A replica that skipped it would diverge from every replica that applied it: one that failed
 * for a local reason, or an older server in a rolling upgrade that meets a command it does not know.
 * The node keeps its applied index before the entry, applies nothing after it, and stops serving.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-09-27
 * @version 1.0
 */
class RaftNodeApplyFailureTest {
    private static final ProtobufRaftCommandCodec CODEC = new ProtobufRaftCommandCodec();

    private RaftExecutorsFixture runtime;
    private RaftNode node;
    private PoisonedStateMachineFixture state;

    @AfterEach
    void tearDown() throws Exception {
        if (node != null) node.stop().get(10, TimeUnit.SECONDS);
        if (runtime != null) runtime.shutdown().get(10, TimeUnit.SECONDS);
    }

    @Test
    void aLeaderThatCannotApplyACommittedEntryFencesAndKeepsItsAppliedIndex() throws Exception {
        IntentionalErrorsHelper.expect(RAFT_FENCED_OPERATION, 1);
        start(Set.of("node-1"));
        awaitLeader();
        submit("before").get(10, TimeUnit.SECONDS);
        long appliedBefore = status().lastApplied();

        ExecutionException failed = assertThrows(ExecutionException.class,
                () -> submit(PoisonedStateMachineFixture.POISON).get(10, TimeUnit.SECONDS));

        assertSame(PoisonedStateMachineFixture.FAILURE,
                assertInstanceOf(CommandOutcomeUnknownException.class, failed.getCause()).getCause());
        RaftStatus status = status();
        assertTrue(status.fenced(), "a node that cannot apply a committed entry must not keep serving");
        assertEquals(PoisonedStateMachineFixture.FAILURE.toString(), status.fenceReason());
        assertEquals(appliedBefore, status.lastApplied(), "the entry that failed is not counted as applied");
        ExecutionException refused = assertThrows(ExecutionException.class,
                () -> submit("after").get(10, TimeUnit.SECONDS));
        assertInstanceOf(RaftTransitionSequencer.FencedException.class, refused.getCause());
        assertNull(RaftTestCommandsHelper.valueOf(state.store, "after"));
    }

    @Test
    void aFollowerStopsApplyingAtTheEntryItCannotApply() throws Exception {
        IntentionalErrorsHelper.expect(RAFT_FENCED_OPERATION, 1);
        start(Set.of("node-1", "leader"));
        AppendEntriesResponse response = node.handleAppendEntriesRequest(AppendEntriesRequest.newBuilder()
                        .setTerm(1).setLeaderId("leader").setPrevLogIndex(1).setPrevLogTerm(0).setLeaderCommit(4)
                        .addEntries(entry(2, "first"))
                        .addEntries(entry(3, PoisonedStateMachineFixture.POISON))
                        .addEntries(entry(4, "third"))
                        .build())
                .get(10, TimeUnit.SECONDS);

        assertTrue(response.getSuccess(), "the entries were durably appended before application failed");
        RaftStatus status = status();
        assertTrue(status.fenced());
        assertEquals(PoisonedStateMachineFixture.FAILURE.toString(), status.fenceReason());
        assertEquals(2, status.lastApplied(), "the bootstrap configuration and the first command");
        assertEquals("first", RaftTestCommandsHelper.valueOf(state.store, "first"));
        assertNull(RaftTestCommandsHelper.valueOf(state.store, "third"), "nothing after the failed entry is applied");

        AppendEntriesResponse later = node.handleAppendEntriesRequest(AppendEntriesRequest.newBuilder()
                        .setTerm(1).setLeaderId("leader").setPrevLogIndex(4).setPrevLogTerm(1).setLeaderCommit(4)
                        .build())
                .get(10, TimeUnit.SECONDS);
        assertEquals(false, later.getSuccess(), "a fenced follower accepts no further appends");
        assertEquals(2, status().lastApplied());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void aCommittedSessionCreationCannotInviteAnotherAttempt(boolean forwarded) throws Exception {
        IntentionalErrorsHelper.expect(
                dev.mars.qraft.testing.fault.IntentionalErrorFixture.SESSION_APPEND_REPLY_AFTER_FENCE, 1);
        runtime = RaftExecutorsFixture.create();
        InMemoryTransportSimulatorFixture.clearAllTransports();
        try (var cluster = new ManualRaftClusterFixture(runtime); var http = HttpClient.newHttpClient()) {
            Set<String> members = Set.of("one", "two", "three");
            var poisoned = new PoisonedStateMachineFixture();
            var second = new QraftStateStore();
            var third = new QraftStateStore();
            var holdReply = new java.util.concurrent.atomic.AtomicBoolean();
            var releaseReply = new CompletableFuture<Void>();
            var firstTransport = new InMemoryTransportSimulatorFixture("one") {
                @Override public CompletableFuture<AppendEntriesResponse> sendAppendEntries(
                        String target, AppendEntriesRequest request) {
                    var reply = super.sendAppendEntries(target, request);
                    if (target.equals("three") && holdReply.get() && request.getEntriesCount() > 0) {
                        return reply.thenCombine(releaseReply, (response, ignored) -> response);
                    }
                    return reply;
                }
            };
            var firstNode = cluster.add(cluster.builder("one", members, firstTransport,
                    poisoned.store, RaftNodeMode.volatileMode()).stateMachine(poisoned));
            var secondNode = cluster.add(cluster.builder("two", members, new InMemoryTransportSimulatorFixture("two"),
                    second, RaftNodeMode.volatileMode()));
            var thirdNode = cluster.add(cluster.builder("three", members, new InMemoryTransportSimulatorFixture("three"),
                    third, RaftNodeMode.volatileMode()));
            ManualRaftClusterFixture.startAll(firstNode, secondNode, thirdNode);
            cluster.elect(firstNode);
            registerHost(firstNode);
            cluster.heartbeatUntil(firstNode, () -> second.getLastAppliedIndex() == poisoned.getLastAppliedIndex()
                    && third.getLastAppliedIndex() == poisoned.getLastAppliedIndex(), "host registration applied");
            var time = new dev.mars.qraft.server.health.ManualExpiryTimeHelper(Instant.now());
            try (var leader = new HttpApiServer(0, firstNode, poisoned.store, time);
                 var follower = new HttpApiServer(0, secondNode, second, time);
                 var originalExpiry = SessionTtlExpiry.attach(firstNode, poisoned.store.getSessions(),
                         firstNode::submitCommand, time, time, Duration.ofSeconds(1));
                 var successorExpiry = SessionTtlExpiry.attach(secondNode, second.getSessions(),
                         secondNode::submitCommand, time, time, Duration.ofSeconds(1))) {
                leader.useSessionTtl(originalExpiry);
                follower.useSessionTtl(successorExpiry);
                follower.useWriteForwarding((target, request) -> leader.forwardTarget().apply(request));
                leader.start().join();
                follower.start().join();
                var created = put(http, leader, "/v1/session/create",
                        "{\"Node\":\"host-a\",\"TTL\":\"10s\",\"LockDelay\":\"1s\"}");
                assertEquals(200, created.statusCode(), created.body());
                String holder = new ObjectMapper().readTree(created.body()).required("ID").asText();
                var acquired = put(http, leader, "/v1/kv/held?acquire=" + holder, "v");
                assertEquals("true", acquired.body());
                cluster.heartbeatUntil(firstNode, () -> second.getKv().held().size() == 1
                        && third.getKv().held().size() == 1, "both voters know the original lock");
                // Two forms a quorum with one. Three receives the same command but replies only after fencing.
                holdReply.set(true);
                var reply = createThroughClient(forwarded ? follower : leader);
                cluster.settle();
                assertTrue(firstNode.isFenced());
                releaseReply.complete(null);
                cluster.settle();
                assertEquals(503, reply.status());
                var answer = new ObjectMapper().readTree(reply.body());
                assertEquals("outcome_unknown", answer.required("code").asText());
                assertEquals(false, answer.required("retryable").booleanValue());
                assertEquals(forwarded, reply.headers().containsKey("X-Qraft-Forwarded-To"));
                // Leave HTTP available on the fenced server while the other two voters elect its successor.
                IntentionalErrorsHelper.expect(dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_PEER_UNREACHABLE);
                firstTransport.stop();
                cluster.elect(secondNode);
                cluster.heartbeatUntil(secondNode, () -> second.getSessions().list().size() == 2
                        && third.getSessions().list().size() == 2, "new leader commits the previous term");
                assertEquals(1, second.getSessions().list().stream().filter(s -> s.name().equals("poison")).count());
                time.advance(Duration.ofSeconds(15));
                assertEquals(503, put(http, leader, "/v1/session/renew/" + holder, "").statusCode());
                assertEquals(1, second.getKv().held().size());
                time.advance(Duration.ofSeconds(5));
                cluster.heartbeatUntil(secondNode, () -> second.getSessions().get(holder).isEmpty()
                        && third.getSessions().get(holder).isEmpty(), "successor expires the original session");
                assertTrue(second.getKv().held().isEmpty());
                assertEquals(time.instant().plusSeconds(1), second.getKv().lockDelaysAfter(time.instant())
                        .getFirst().until());
            }
        } finally {
            InMemoryTransportSimulatorFixture.clearAllTransports();
        }
    }

    @Test
    void aFencedServerCannotRenewAnExistingSession() throws Exception {
        start(Set.of("node-1"));
        awaitLeader();
        registerHost(node);
        try (var http = HttpClient.newHttpClient(); var api = new HttpApiServer(0, node, state.store);
             var ttl = SessionTtlExpiry.attach(node, state.store.getSessions(), node::submitCommand,
                     (task, delay) -> () -> { }, Clock.systemUTC(), Duration.ofSeconds(1))) {
            api.useSessionTtl(ttl);
            api.start().join();
            var created = put(http, api, "/v1/session/create", "{\"Node\":\"host-a\",\"TTL\":\"10s\"}");
            assertEquals(200, created.statusCode(), created.body());
            var path = "/v1/session/renew/" + new ObjectMapper().readTree(created.body()).required("ID").asText();
            assertEquals(200, put(http, api, path, "").statusCode());
            assertThrows(ExecutionException.class,
                    () -> submit(PoisonedStateMachineFixture.POISON).get(10, TimeUnit.SECONDS));
            assertTrue(status().fenced());
            var refused = put(http, api, path, "");
            assertEquals(503, refused.statusCode(), refused.body());
            assertThrows(IllegalStateException.class, () -> ttl.renew("no-session"));
        }
    }

    /** Offer a second reachable seed so that a mistaken retry cannot pass as a single creation. */
    private static dev.mars.qraft.client.catalog.ForwardedResponse createThroughClient(HttpApiServer first)
            throws Exception {
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var fallback = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        fallback.createContext("/v1/session/create", exchange -> {
            attempts.incrementAndGet();
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200, -1);
            }
        });
        fallback.start();
        var seeds = java.util.List.of(URI.create("http://127.0.0.1:" + first.port()),
                URI.create("http://127.0.0.1:" + fallback.getAddress().getPort()));
        try (var client = new dev.mars.qraft.client.catalog.HttpCatalogClient(HttpClient.newHttpClient(),
                new ObjectMapper(), seeds, "host-a", "default", "default", "dc", "region", Duration.ofSeconds(10))) {
            byte[] body = "{\"Node\":\"host-a\",\"Name\":\"poison\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            var reply = client.forward("PUT", "/v1/session/create", body, "create-once", Map.of())
                    .get(15, TimeUnit.SECONDS).orElseThrow();
            assertEquals(0, attempts.get(), "the client must never repeat a possibly committed creation");
            return reply;
        } finally {
            fallback.stop(0);
        }
    }

    private static void registerHost(RaftNode target) throws Exception {
        assertInstanceOf(RaftCommandResult.Success.class, target.submitCommand(NodeCommand.register(
                Node.of("host-a", "10.0.0.1", null, null, Map.of()), Instant.now())).get(10, TimeUnit.SECONDS));
    }

    private static HttpResponse<String> put(HttpClient client, HttpApiServer api, String path, String body)
            throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + api.port() + path))
                .timeout(Duration.ofSeconds(15)).PUT(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private void start(Set<String> members) throws Exception {
        runtime = RaftExecutorsFixture.create();
        state = new PoisonedStateMachineFixture();
        node = RaftNode.builder()
                .stateLoop(runtime.stateLoop()).blockingTasks(runtime.blockingTasks()).nodeId("node-1").serverId(ManualRaftClusterFixture.serverIdOf("node-1"))
                .initialConfiguration(ManualRaftClusterFixture.configurationOf(members))
                .clusterNodes(members).transport(new SilentTransportFixture())
                .stateMachine(state).commandCodec(CODEC)
                .mode(RaftNodeMode.volatileMode()).snapshotEnabled(false)
                .electionTimeout(members.size() == 1 ? 30 : 60_000).heartbeatInterval(60_000)
                .build();
        node.start().get(10, TimeUnit.SECONDS);
    }

    private void awaitLeader() throws Exception {
        node.awaitState(RaftNode.State.LEADER, 10_000)
                .get(15, TimeUnit.SECONDS);
    }

    private CompletableFuture<RaftCommandResult<?>> submit(String key) {
        return node.submitCommand(RaftTestCommandsHelper.put(key, key));
    }

    private RaftStatus status() throws Exception {
        return node.status().get(10, TimeUnit.SECONDS);
    }

    private static LogEntry entry(long index, String key) {
        byte[] data = CODEC.serialize(RaftTestCommandsHelper.put(key, key));
        return LogEntry.newBuilder().setIndex(index).setTerm(1).setData(ByteString.copyFrom(data)).build();
    }

    /**
     * Test state-machine fixture that injects application failures to exercise node failure handling.
     *
     * <p>Applies commands to a real store, except that a put of {@link #POISON} throws.
     */
    private static final class PoisonedStateMachineFixture implements RaftLogApplicator {
        static final String POISON = "poison";
        static final IllegalStateException FAILURE = new IllegalStateException("cannot apply the poison command",
                new InjectedFaultFixture(RAFT_STATE_MACHINE_APPLY_FAILURE, "cannot apply the poison command"));

        final QraftStateStore store = new QraftStateStore();

        @Override
        public RaftCommandResult<?> apply(RaftCommand command) {
            if (command instanceof SessionCommand.Create create && POISON.equals(create.session().name())) {
                throw FAILURE;
            }
            if (RaftTestCommandsHelper.written(command).filter(put -> POISON.equals(put.key())).isPresent()) {
                throw FAILURE;
            }
            return store.apply(command);
        }

        @Override public byte[] takeSnapshot() { return store.takeSnapshot(); }
        @Override public void restoreSnapshot(byte[] snapshot) { store.restoreSnapshot(snapshot); }
        @Override public long getLastAppliedIndex() { return store.getLastAppliedIndex(); }
        @Override public void setLastAppliedIndex(long index) { store.setLastAppliedIndex(index); }
        @Override public void reset() { store.reset(); }
    }

    /**
     * Test transport fixture for application-failure tests that do not require peer communication.
     *
     * <p>Never answers; the tests drive the node directly.
     */
    private static final class SilentTransportFixture implements RaftTransport {
        @Override public void start(Consumer<RaftMessage> messageHandler) { }
        @Override public void stop() { }
        @Override public CompletableFuture<VoteResponse> sendVoteRequest(String targetId, VoteRequest request) {
            return new CompletableFuture<VoteResponse>();
        }
        @Override public CompletableFuture<AppendEntriesResponse> sendAppendEntries(String targetId, AppendEntriesRequest request) {
            return new CompletableFuture<AppendEntriesResponse>();
        }
        @Override public CompletableFuture<InstallSnapshotResponse> sendInstallSnapshot(String targetId, InstallSnapshotRequest request) {
            return new CompletableFuture<InstallSnapshotResponse>();
        }
    }
}
