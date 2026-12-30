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


import dev.mars.qraft.raft.grpc.AppendEntriesRequest;
import dev.mars.qraft.raft.grpc.AppendEntriesResponse;
import dev.mars.qraft.raft.grpc.HeartbeatRequest;
import dev.mars.qraft.raft.grpc.InstallSnapshotRequest;
import dev.mars.qraft.raft.grpc.InstallSnapshotResponse;
import dev.mars.qraft.raft.grpc.JoinRequest;
import dev.mars.qraft.raft.grpc.PreVoteRequest;
import dev.mars.qraft.raft.grpc.PreVoteResponse;
import dev.mars.qraft.raft.grpc.RaftServiceGrpc;
import dev.mars.qraft.raft.grpc.RemoveServerRequest;
import dev.mars.qraft.raft.grpc.VoteRequest;
import dev.mars.qraft.raft.grpc.VoteResponse;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.stub.StreamObserver;

import dev.mars.qraft.state.ProtobufRaftCommandCodec;
import dev.mars.qraft.state.QraftStateStore;
import dev.mars.qraft.common.async.RaftExecutorsFixture;
import dev.mars.qraft.common.concurrent.Completions;
import dev.mars.qraft.testing.RaftTestCommandsHelper;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.io.IOException;
import java.time.Duration;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests GrpcRaftTransport (client-side gRPC transport) against live single-member targets on manual timers.
 * Tests cover:
 * - Vote and append requests reaching the named peer and its decision coming back intact
 * - Failures: nothing listening, a peer whose server stops, a node outside the cluster map, a request the
 *   peer rejects, and any send after the transport stopped
 * - The callback pool running an overflowing callback on the delivering thread
 * - Concurrent vote and append requests
 * - Transport lifecycle and pool size configuration
 * - Deadlines: a call a peer never answers fails with DEADLINE_EXCEEDED, a snapshot chunk after one round-trip
 *   deadline for every whole 256 KiB it carries (Consul's rule), and each call's deadline starts when it is sent
 * Retries are not tested here, nor keepalive, which takes real time ({@code GrpcRaftKeepaliveTest}).
 *
 * <p>Every transport, executor, server and node a test creates is released after it, even when the test
 * fails.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @version 1.3
 * @since 2026-01-08
 */
@Execution(ExecutionMode.SAME_THREAD)
class GrpcRaftTransportTest {

    private RaftExecutorsFixture runtime;
    private ManualRaftClusterFixture cluster;
    private GrpcRaftServer targetServer;
    private RaftNode targetNode;
    private int targetPort;
    private final List<GrpcRaftTransport> transports = new ArrayList<>();
    private final List<ExecutorService> executors = new ArrayList<>();
    private final List<Server> servers = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        runtime = RaftExecutorsFixture.create();
        cluster = new ManualRaftClusterFixture(runtime);
        // On manual timers the target never elects itself, so it stays a follower in term 0 with no vote until a
        // request changes that, and every decision it returns is the same on every run.
        targetNode = node("target");

        targetServer = new GrpcRaftServer(runtime.blockingTasks(), 0, targetNode);
        targetServer.start().get(10, TimeUnit.SECONDS);
        targetPort = targetServer.port();
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            executors.forEach(ExecutorService::shutdownNow);
            transports.forEach(GrpcRaftTransport::stop);
            for (Server server : servers) server.shutdownNow().awaitTermination(10, TimeUnit.SECONDS);
        } finally {
            try {
                if (targetServer != null) {
                    targetServer.stop().get(10, TimeUnit.SECONDS);
                }
            } finally {
                try {
                    if (cluster != null) {
                        cluster.close();
                    }
                } finally {
                    if (runtime != null) {
                        runtime.close().get(10, TimeUnit.SECONDS);
                    }
                }
            }
        }
    }

    /** A started sole-member node on manual timers, stopped after the test. */
    private RaftNode node(String nodeId) throws Exception {
        RaftNode node = cluster.add(cluster.builder(nodeId, Set.of(nodeId), new InMemoryTransportSimulatorFixture(nodeId),
                new QraftStateStore(), RaftNodeMode.volatileMode()));
        ManualRaftClusterFixture.await(node.start());
        return node;
    }

    private GrpcRaftTransport startedTransport(Map<String, String> peers) {
        GrpcRaftTransport transport = track(new GrpcRaftTransport(runtime.stateLoop(), "client", peers));
        transport.start(msg -> {});
        return transport;
    }

    /** Tracks {@code transport} so it is stopped after the test; stopping it twice is harmless. */
    private GrpcRaftTransport track(GrpcRaftTransport transport) {
        transports.add(transport);
        return transport;
    }

    /** A pool that is shut down after the test, even if the test fails before shutting it down. */
    private ExecutorService pool(int threads) {
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        executors.add(executor);
        return executor;
    }

    private static dev.mars.qraft.raft.grpc.LogEntry encodedEntry(
            long index, long term, String key, String value) {
        byte[] command = new ProtobufRaftCommandCodec().serialize(RaftTestCommandsHelper.put(key, value));
        return dev.mars.qraft.raft.grpc.LogEntry.newBuilder()
                .setIndex(index).setTerm(term).setData(com.google.protobuf.ByteString.copyFrom(command)).build();
    }

    /**
     * A port with nothing listening. It was free a moment ago; should another process take it meanwhile,
     * that process does not speak the Raft gRPC service either, so a send to it still fails.
     */
    private static int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    // ========== BASIC CONNECTIVITY TESTS ==========

    @Test
    void aBracketedAddressKeepsTheEntireHostWhenDiallingThePeer() throws Exception {
        // An IPv4-mapped literal also reaches the fixture on hosts without a native IPv6 loopback.
        GrpcRaftTransport transport = startedTransport(Map.of("target", "[::ffff:127.0.0.1]:" + targetPort));
        VoteResponse response = decided(transport.sendVoteRequest("target", vote(1, "client")));
        assertTrue(response.getVoteGranted());
        assertEquals(1, targetNode.getCurrentTerm());
    }

    @Test
    @DisplayName("A vote request reaches the peer, and the peer's decision comes back")
    void aVoteRequestReachesThePeerAndItsDecisionComesBack() throws Exception {
        GrpcRaftTransport transport = startedTransport(Map.of("target", "localhost:" + targetPort));

        VoteResponse response = decided(transport.sendVoteRequest("target", vote(1, "client")));

        assertTrue(response.getVoteGranted());
        assertEquals(1, response.getTerm());
        assertEquals(1, targetNode.getCurrentTerm(), "the peer itself moved to the candidate's term");
    }

    @Test
    @DisplayName("An append reaches the peer, and the peer's result comes back")
    void anAppendReachesThePeerAndItsResultComesBack() throws Exception {
        GrpcRaftTransport transport = startedTransport(Map.of("target", "localhost:" + targetPort));

        AppendEntriesResponse response = decided(transport.sendAppendEntries("target", AppendEntriesRequest.newBuilder()
                .setTerm(1).setLeaderId("client").setPrevLogIndex(0).setPrevLogTerm(0).setLeaderCommit(0).build()));

        assertTrue(response.getSuccess());
        assertEquals(1, response.getTerm());
        assertEquals(0, response.getMatchIndex());
        assertEquals("client", targetNode.getLeaderId(), "the peer itself now follows the sender");
    }

    @Test
    @DisplayName("A pre-vote reaches the peer, and the peer's answer comes back without changing the peer")
    void aPreVoteReachesThePeerAndItsAnswerComesBackWithoutChangingThePeer() throws Exception {
        GrpcRaftTransport transport = startedTransport(Map.of("target", "localhost:" + targetPort));

        PreVoteResponse response = decided(transport.sendPreVote("target", PreVoteRequest.newBuilder()
                .setTerm(1).setCandidateId("client").setCandidateServerId("client-server-id")
                .setLastLogIndex(1).setLastLogTerm(0).build()));

        assertEquals(targetNode.getServerId(), response.getVoterServerId(), "the answer comes from the peer");
        assertEquals(0, response.getTerm(), "and carries the peer's own term");
        assertFalse(response.getVoteGranted(), "the sender is not a voter in the peer's configuration");
        assertEquals(0, targetNode.getCurrentTerm(), "asking changed nothing");
    }

    @Test
    @DisplayName("A peer that does not implement PreVote fails the call as unsupported, not as a failed RPC")
    void aPeerThatDoesNotImplementPreVoteFailsTheCallAsUnsupported() throws Exception {
        Server olderServer = ServerBuilder.forPort(0).addService(new RaftServiceGrpc.RaftServiceImplBase() {
            @Override
            public void requestVote(VoteRequest request, StreamObserver<VoteResponse> responseObserver) {
                responseObserver.onNext(VoteResponse.getDefaultInstance());
                responseObserver.onCompleted();
            }
        }).build().start();
        try {
            GrpcRaftTransport transport = startedTransport(Map.of("older", "localhost:" + olderServer.getPort()));

            ExecutionException failed = assertThrows(ExecutionException.class, () -> transport.sendPreVote("older",
                    PreVoteRequest.newBuilder().setTerm(1).setCandidateId("client").build()).get(10, TimeUnit.SECONDS));

            assertInstanceOf(UnsupportedOperationException.class, failed.getCause(), failed.getCause().toString());
            assertTrue(failed.getCause().getMessage().contains("older"), failed.getCause().getMessage());
        } finally {
            olderServer.shutdownNow().awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    @Test
    @DisplayName("A peer that does not implement Heartbeat fails the call as unsupported, not as a failed RPC")
    void aPeerThatDoesNotImplementHeartbeatFailsTheCallAsUnsupported() throws Exception {
        Server olderServer = ServerBuilder.forPort(0).addService(new RaftServiceGrpc.RaftServiceImplBase() {
            @Override
            public void requestVote(VoteRequest request, StreamObserver<VoteResponse> responseObserver) {
                responseObserver.onNext(VoteResponse.getDefaultInstance());
                responseObserver.onCompleted();
            }
        }).build().start();
        try {
            GrpcRaftTransport transport = startedTransport(Map.of("older", "localhost:" + olderServer.getPort()));

            ExecutionException failed = assertThrows(ExecutionException.class, () -> transport.sendHeartbeat("older",
                    HeartbeatRequest.newBuilder().setTerm(1).setLeaderId("client").build()).get(10, TimeUnit.SECONDS));

            assertInstanceOf(UnsupportedOperationException.class, failed.getCause(), failed.getCause().toString());
            assertTrue(failed.getCause().getMessage().contains("older"), failed.getCause().getMessage());
        } finally {
            olderServer.shutdownNow().awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    // ========== CONNECTION FAILURE TESTS ==========

    @Test
    @DisplayName("Transport should fail when target server is down")
    void aVoteRequestToAPortWithNothingListeningFailsTheReturnedFuture() throws Exception {
        int deadPort = closedPort();

        Map<String, String> cluster = new HashMap<>();
        cluster.put("dead", "localhost:" + deadPort);

        GrpcRaftTransport transport = track(new GrpcRaftTransport(runtime.stateLoop(), "client", cluster));
        transport.start(msg -> {});

        VoteRequest request = VoteRequest.newBuilder()
                .setTerm(1)
                .setCandidateId("client")
                .setLastLogIndex(0)
                .setLastLogTerm(0)
                .build();

        CompletableFuture<VoteResponse> future = transport.sendVoteRequest("dead", request);

        assertThrows(ExecutionException.class, () ->
                future.get(30, TimeUnit.SECONDS));

        transport.stop();
    }

    @Test
    @DisplayName("A peer heard from while the channel backs off is tried again at once")
    void aPeerHeardFromWhileTheChannelBacksOffIsTriedAgainAtOnce() throws Exception {
        GrpcRaftTransport transport = startedTransport(Map.of("target", "localhost:" + targetPort));
        VoteRequest request = vote(1, "client");
        assertTrue(transport.sendVoteRequest("target", request).get(10, TimeUnit.SECONDS).getVoteGranted());
        targetServer.stop().get(10, TimeUnit.SECONDS);
        // The refused reconnection starts the channel's backoff, which gRPC begins at one second less a fifth.
        assertThrows(ExecutionException.class, () -> transport.sendVoteRequest("target", request).get(10, TimeUnit.SECONDS));
        targetServer = new GrpcRaftServer(runtime.blockingTasks(), targetPort, targetNode);
        targetServer.start().get(10, TimeUnit.SECONDS);

        transport.peerHeardFrom("target");

        // Well inside the shortest backoff, so only the reset can have let the channel connect.
        await().pollInterval(Duration.ofMillis(20)).atMost(Duration.ofMillis(600)).until(() -> {
            try {
                return transport.sendVoteRequest("target", request).get(5, TimeUnit.SECONDS).getTerm() >= 0;
            } catch (ExecutionException stillBackingOff) {
                return false;
            }
        });
    }

    @Test
    @DisplayName("Hearing from a peer the transport has no channel to changes nothing")
    void hearingFromAPeerWithNoChannelChangesNothing() {
        GrpcRaftTransport transport = startedTransport(Map.of("target", "localhost:" + targetPort));

        transport.peerHeardFrom("target");
        transport.peerHeardFrom("nobody");
    }

    @Test
    @DisplayName("A request sent after the peer's server stops fails the returned future")
    void aVoteRequestAfterThePeerServerStopsFailsTheReturnedFuture() throws Exception {
        Map<String, String> cluster = new HashMap<>();
        cluster.put("target", "localhost:" + targetPort);

        GrpcRaftTransport transport = track(new GrpcRaftTransport(runtime.stateLoop(), "client", cluster));
        transport.start(msg -> {});

        // First request should work
        VoteRequest request = vote(1, "client");

        VoteResponse response1 = transport.sendVoteRequest("target", request)
                .get(10, TimeUnit.SECONDS);
        assertTrue(response1.getVoteGranted(), "the peer answered while its server ran");

        // Shut down the server
        targetServer.stop().get(10, TimeUnit.SECONDS);
        targetServer = null;

        // Next request should fail
        CompletableFuture<VoteResponse> failFuture = transport.sendVoteRequest("target", request);

        assertThrows(ExecutionException.class, () ->
                failFuture.get(30, TimeUnit.SECONDS));

        transport.stop();
    }

    @Test
    @DisplayName("Transport should throw for unknown node")
    void sendingToANodeOutsideTheClusterMapThrowsIllegalArgumentException() {
        Map<String, String> cluster = new HashMap<>();
        cluster.put("known", "localhost:" + targetPort);

        GrpcRaftTransport transport = track(new GrpcRaftTransport(runtime.stateLoop(), "client", cluster));
        transport.start(msg -> {});

        VoteRequest request = VoteRequest.newBuilder()
                .setTerm(1)
                .setCandidateId("client")
                .setLastLogIndex(0)
                .setLastLogTerm(0)
                .build();

        assertThrows(IllegalArgumentException.class, () ->
                transport.sendVoteRequest("unknown", request));

        transport.stop();
    }

    // ========== CONCURRENT REQUEST TESTS ==========

    @Test
    @DisplayName("Transport should handle concurrent requests to same target")
    void fiftyConcurrentVoteRequestsToOnePeerAllReturnAResponse() throws Exception {
        Map<String, String> cluster = new HashMap<>();
        cluster.put("target", "localhost:" + targetPort);

        GrpcRaftTransport transport = track(new GrpcRaftTransport(runtime.stateLoop(), "client", cluster));
        transport.start(msg -> {});

        int numRequests = 50;
        ExecutorService executor = pool(10);
        CountDownLatch latch = new CountDownLatch(numRequests);
        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger errorCount = new AtomicInteger(0);

        for (int i = 0; i < numRequests; i++) {
            final int term = i + 1;
            executor.submit(() -> {
                try {
                    VoteRequest request = VoteRequest.newBuilder()
                            .setTerm(term)
                            .setCandidateId("client")
                            .setLastLogIndex(0)
                            .setLastLogTerm(0)
                            .build();

                    VoteResponse response = transport.sendVoteRequest("target", request)

                            .get(10, TimeUnit.SECONDS);

                    if (response != null) {
                        successCount.incrementAndGet();
                    }
                } catch (Exception e) {
                    errorCount.incrementAndGet();
                } finally {
                    latch.countDown();
                }
            });
        }

        assertTrue(latch.await(60, TimeUnit.SECONDS));
        executor.shutdown();

        assertEquals(numRequests, successCount.get());
        assertEquals(0, errorCount.get());

        transport.stop();
    }

    @Test
    @DisplayName("Transport should handle mixed concurrent vote and append requests")
    void aHundredConcurrentMixedVoteAndAppendRequestsAllCompleteWithoutError() throws Exception {
        Map<String, String> cluster = new HashMap<>();
        cluster.put("target", "localhost:" + targetPort);

        GrpcRaftTransport transport = track(new GrpcRaftTransport(runtime.stateLoop(), "client", cluster));
        transport.start(msg -> {});

        int numRequests = 100;
        ExecutorService executor = pool(10);
        CountDownLatch latch = new CountDownLatch(numRequests);
        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger errorCount = new AtomicInteger(0);

        for (int i = 0; i < numRequests; i++) {
            final int index = i;
            executor.submit(() -> {
                try {
                    if (index % 2 == 0) {
                        VoteRequest request = VoteRequest.newBuilder()
                                .setTerm(index + 1)
                                .setCandidateId("client")
                                .setLastLogIndex(0)
                                .setLastLogTerm(0)
                                .build();
                        transport.sendVoteRequest("target", request)

                                .get(10, TimeUnit.SECONDS);
                    } else {
                        AppendEntriesRequest request = AppendEntriesRequest.newBuilder()
                                .setTerm(1)
                                .setLeaderId("client")
                                .setPrevLogIndex(0)
                                .setPrevLogTerm(0)
                                .setLeaderCommit(0)
                                .build();
                        transport.sendAppendEntries("target", request)

                                .get(10, TimeUnit.SECONDS);
                    }
                    successCount.incrementAndGet();
                } catch (Exception e) {
                    errorCount.incrementAndGet();
                } finally {
                    latch.countDown();
                }
            });
        }

        assertTrue(latch.await(60, TimeUnit.SECONDS));
        executor.shutdown();

        assertEquals(numRequests, successCount.get());
        assertEquals(0, errorCount.get());

        transport.stop();
    }

    // ========== MULTI-TARGET TESTS ==========

    @Test
    @DisplayName("Each request goes to the peer it names")
    void eachRequestGoesToThePeerItNames() throws Exception {
        RaftNode secondNode = node("target2");
        GrpcRaftServer secondServer = new GrpcRaftServer(runtime.blockingTasks(), 0, secondNode);
        try {
            secondServer.start().get(10, TimeUnit.SECONDS);
            GrpcRaftTransport transport = startedTransport(Map.of(
                    "target1", "localhost:" + targetPort, "target2", "localhost:" + secondServer.port()));

            assertTrue(decided(transport.sendVoteRequest("target1", vote(5, "client"))).getVoteGranted());

            VoteResponse fromSecond = decided(transport.sendVoteRequest("target2", vote(1, "client")));
            assertTrue(fromSecond.getVoteGranted(), "target2 has seen no term yet");
            assertEquals(1, fromSecond.getTerm());
            VoteResponse fromFirst = decided(transport.sendVoteRequest("target1", vote(1, "client")));
            assertFalse(fromFirst.getVoteGranted(), "term 1 is stale for target1");
            assertEquals(5, fromFirst.getTerm());
            assertEquals(List.of(5L, 1L), List.of(targetNode.getCurrentTerm(), secondNode.getCurrentTerm()));
        } finally {
            secondServer.stop().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    @DisplayName("A server known only from the configuration is reached, and redialled when its address changes")
    void aConfiguredServerIsReachedAtItsConfiguredAddressAndRedialledWhenItChanges() throws Exception {
        RaftNode secondNode = node("target2");
        GrpcRaftServer secondServer = new GrpcRaftServer(runtime.blockingTasks(), 0, secondNode);
        try {
            secondServer.start().get(10, TimeUnit.SECONDS);
            GrpcRaftTransport transport = startedTransport(Map.of());

            transport.useAddresses(Map.of("peer", "localhost:" + targetPort));
            assertEquals(targetNode.getServerId(), decided(transport.describe("peer")).getServerId());

            // As a server that lost its storage rejoins under the same name at a new address.
            transport.useAddresses(Map.of("peer", "localhost:" + secondServer.port()));
            assertEquals(secondNode.getServerId(), decided(transport.describe("peer")).getServerId());
        } finally {
            secondServer.stop().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    @DisplayName("A join or removal for a server the transport cannot address fails the returned future")
    void aMembershipRequestToAnUnaddressableServerFailsTheReturnedFutureInsteadOfThrowing() {
        GrpcRaftTransport transport = startedTransport(Map.of());

        // A caller forwarding to the leader it was told of must get a failed future it can turn into an answer.
        ExecutionException join = assertThrows(ExecutionException.class, () -> transport
                .join("nobody", JoinRequest.getDefaultInstance())
                .get(10, TimeUnit.SECONDS));
        assertInstanceOf(IllegalArgumentException.class, join.getCause());
        ExecutionException removal = assertThrows(ExecutionException.class, () -> transport
                .removeServer("nobody", RemoveServerRequest.getDefaultInstance())
                .get(10, TimeUnit.SECONDS));
        assertInstanceOf(IllegalArgumentException.class, removal.getCause());
    }

    // ========== REQUEST CONTENT TESTS ==========

    @Test
    @DisplayName("Transport should handle large append entries")
    void anAppendCarryingAHundredKilobyteEntryIsAcceptedAtMatchIndexTwo() throws Exception {
        Map<String, String> cluster = new HashMap<>();
        cluster.put("target", "localhost:" + targetPort);

        GrpcRaftTransport transport = track(new GrpcRaftTransport(runtime.stateLoop(), "client", cluster));
        transport.start(msg -> {});

        // A real encoded command about 100 KB long. The term is beyond any the single-member target can
        // reach by electing itself, so the append is always from its current leader. Like the target, the
        // leader's log begins with the bootstrap configuration at index 1 in term 0.
        String largeValue = "X".repeat(100 * 1024);
        AppendEntriesRequest request = AppendEntriesRequest.newBuilder()
                .setTerm(100)
                .setLeaderId("client")
                .setPrevLogIndex(1)
                .setPrevLogTerm(0)
                .setLeaderCommit(0)
                .addEntries(encodedEntry(2, 100, "large", largeValue))
                .build();

        AppendEntriesResponse response = transport.sendAppendEntries("target", request)
                .get(10, TimeUnit.SECONDS);

        assertTrue(response.getSuccess(), response.toString());
        assertEquals(2, response.getMatchIndex());
        transport.stop();
    }

    @Test
    @DisplayName("Transport should handle multiple log entries in single request")
    void anAppendCarryingAHundredEntriesIsAcceptedAtMatchIndexOneHundredAndOne() throws Exception {
        Map<String, String> cluster = new HashMap<>();
        cluster.put("target", "localhost:" + targetPort);

        GrpcRaftTransport transport = track(new GrpcRaftTransport(runtime.stateLoop(), "client", cluster));
        transport.start(msg -> {});

        // The batch follows the bootstrap configuration at index 1 in term 0.
        AppendEntriesRequest.Builder requestBuilder = AppendEntriesRequest.newBuilder()
                .setTerm(100)
                .setLeaderId("client")
                .setPrevLogIndex(1)
                .setPrevLogTerm(0)
                .setLeaderCommit(0);
        for (int i = 0; i < 100; i++) {
            requestBuilder.addEntries(encodedEntry(i + 2, 100, "command-" + i, "value-" + i));
        }

        AppendEntriesResponse response = transport.sendAppendEntries("target", requestBuilder.build())
                .get(10, TimeUnit.SECONDS);

        assertTrue(response.getSuccess(), response.toString());
        assertEquals(101, response.getMatchIndex(), "every entry of the batch is verified");
        transport.stop();
    }

    // ========== TRANSPORT LIFECYCLE TESTS ==========

    @Test
    @DisplayName("After stop, however often repeated, a send fails at once and never reaches the peer")
    void aSendAfterStopFailsAtOnceAndNeverReachesThePeer() throws Exception {
        GrpcRaftTransport transport = track(new GrpcRaftTransport(runtime.stateLoop(), "client",
                Map.of("target", "localhost:" + targetPort)));
        transport.start(msg -> {});
        assertTrue(decided(transport.sendVoteRequest("target", vote(1, "client"))).getVoteGranted());

        transport.stop();
        transport.stop();

        ExecutionException vote = assertThrows(ExecutionException.class,
                () -> decided(transport.sendVoteRequest("target", vote(2, "client"))));
        assertInstanceOf(IllegalStateException.class, vote.getCause());
        ExecutionException append = assertThrows(ExecutionException.class,
                () -> decided(transport.sendAppendEntries("target", AppendEntriesRequest.newBuilder()
                        .setTerm(2).setLeaderId("client").build())));
        assertInstanceOf(IllegalStateException.class, append.getCause());
        assertEquals(1, targetNode.getCurrentTerm(), "neither request reached the peer");
        for (CompletableFuture<?> call : List.of(
                transport.sendPreVote("target", PreVoteRequest.getDefaultInstance()),
                transport.sendHeartbeat("target", HeartbeatRequest.getDefaultInstance()),
                transport.join("target", JoinRequest.getDefaultInstance()),
                transport.removeServer("target", RemoveServerRequest.getDefaultInstance()),
                transport.describe("target"),
                transport.sendInstallSnapshot("target", InstallSnapshotRequest.getDefaultInstance()))) {
            assertTrue(call.isCompletedExceptionally());
            ExecutionException rejected = assertThrows(ExecutionException.class, () -> decided(call));
            assertInstanceOf(IllegalStateException.class, rejected.getCause());
        }
        assertEquals(1, targetNode.getCurrentTerm());
    }

    /** The outcome of {@code future}; the bound only diagnoses a send that never completes. */
    private static <T> T decided(CompletableFuture<T> future) throws Exception {
        return future.get(10, TimeUnit.SECONDS);
    }

    /** A vote request from a candidate whose log, like the target's, holds only the bootstrap configuration. */
    private static VoteRequest vote(long term, String candidateId) {
        return VoteRequest.newBuilder()
                .setTerm(term).setCandidateId(candidateId).setLastLogIndex(1).setLastLogTerm(0).build();
    }

    @Test
    @DisplayName("A new transport reaches the peer after an earlier one for the same cluster stopped")
    void aNewTransportReachesThePeerAfterAnEarlierOneStopped() throws Exception {
        Map<String, String> peers = Map.of("target", "localhost:" + targetPort);
        GrpcRaftTransport first = startedTransport(peers);
        assertTrue(decided(first.sendVoteRequest("target", vote(1, "client"))).getVoteGranted());
        first.stop();

        GrpcRaftTransport second = startedTransport(peers);
        VoteResponse response = decided(second.sendVoteRequest("target", vote(2, "client")));

        assertTrue(response.getVoteGranted());
        assertEquals(2, response.getTerm());
    }

    // ========== DEADLINE TESTS ==========

    @Test
    @DisplayName("A vote, pre-vote or append that is never answered fails at the round-trip deadline")
    void aRoundTripThatIsNeverAnsweredFailsAtItsDeadline() throws Exception {
        GrpcRaftTransport transport = transportTo(silentServer(), Duration.ofMillis(200));

        assertDeadlineExceeded(transport.sendVoteRequest("silent", vote(1, "client")));
        assertDeadlineExceeded(transport.sendPreVote("silent", PreVoteRequest.newBuilder()
                .setTerm(1).setCandidateId("client").setLastLogIndex(1).setLastLogTerm(0).build()));
        assertDeadlineExceeded(transport.sendAppendEntries("silent", AppendEntriesRequest.newBuilder()
                .setTerm(1).setLeaderId("client").setPrevLogIndex(0).setPrevLogTerm(0).setLeaderCommit(0).build()));
    }

    @Test
    @DisplayName("A full snapshot chunk that is never answered fails only after four round-trip deadlines")
    void aFullSnapshotChunkThatIsNeverAnsweredFailsAfterFourRoundTripDeadlines() throws Exception {
        GrpcRaftTransport transport = transportTo(silentServer(), Duration.ofMillis(100));

        long sent = System.nanoTime();
        assertDeadlineExceeded(transport.sendInstallSnapshot("silent", snapshotChunk(RaftNode.SNAPSHOT_CHUNK_SIZE)));
        long waitedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sent);

        // A deadline never fires early, so the lower bound holds on any machine.
        assertTrue(waitedMillis >= 400, "a 1 MiB chunk waited " + waitedMillis + " ms, not the 400 ms of four deadlines");
    }

    @Test
    @DisplayName("A snapshot chunk waits one round-trip deadline for every whole 256 KiB it carries, and never less")
    void aSnapshotChunkWaitsOneRoundTripDeadlineForEveryWhole256KibAndNeverLess() {
        Duration roundTrip = Duration.ofSeconds(10);
        int scale = 256 * 1024;

        assertEquals(roundTrip, GrpcRaftTransport.snapshotChunkDeadline(roundTrip, 0));
        assertEquals(roundTrip, GrpcRaftTransport.snapshotChunkDeadline(roundTrip, scale - 1));
        assertEquals(roundTrip, GrpcRaftTransport.snapshotChunkDeadline(roundTrip, scale));
        assertEquals(Duration.ofSeconds(10), GrpcRaftTransport.snapshotChunkDeadline(roundTrip, 2 * scale - 1));
        assertEquals(Duration.ofSeconds(20), GrpcRaftTransport.snapshotChunkDeadline(roundTrip, 2 * scale));
        assertEquals(Duration.ofSeconds(40), GrpcRaftTransport.snapshotChunkDeadline(roundTrip,
                RaftNode.SNAPSHOT_CHUNK_SIZE), "a full chunk, like Consul's 10 s for every 256 KiB of a snapshot");
    }

    @Test
    @DisplayName("Each call's deadline starts when it is sent, not when the channel to the peer was opened")
    void aCallSentAfterAnEarlierCallsDeadlineHasPassedIsStillAnswered() throws Exception {
        GrpcRaftTransport transport = track(new GrpcRaftTransport(runtime.stateLoop(), "client",
                Map.of("target", "localhost:" + targetPort), 10, 1000, Duration.ofMillis(500),
                GrpcRaftTransport.KEEPALIVE_TIMEOUT));
        assertTrue(decided(transport.sendVoteRequest("target", vote(1, "client"))).getVoteGranted());

        await().pollDelay(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(2)).until(() -> true);

        assertEquals(1, decided(transport.sendVoteRequest("target", vote(1, "client"))).getTerm(),
                "a call sent a second later still has the whole of its deadline");
    }

    /**
     * A Raft service that takes every call and never answers, as a peer does behind a connection that died without
     * a reset. It is shut down after the test, which ends the calls it still holds.
     */
    private Server silentServer() throws IOException {
        Server server = ServerBuilder.forPort(0).addService(new RaftServiceGrpc.RaftServiceImplBase() {
            @Override
            public void requestVote(VoteRequest request, StreamObserver<VoteResponse> responseObserver) {
                // Never answered.
            }

            @Override
            public void preVote(PreVoteRequest request, StreamObserver<PreVoteResponse> responseObserver) {
                // Never answered.
            }

            @Override
            public void appendEntries(AppendEntriesRequest request,
                                      StreamObserver<AppendEntriesResponse> responseObserver) {
                // Never answered.
            }

            @Override
            public void installSnapshot(InstallSnapshotRequest request,
                                        StreamObserver<InstallSnapshotResponse> responseObserver) {
                // Never answered.
            }
        }).build().start();
        servers.add(server);
        return server;
    }

    private GrpcRaftTransport transportTo(Server peer, Duration roundTripDeadline) {
        return track(new GrpcRaftTransport(runtime.stateLoop(), "client", Map.of("silent", "localhost:" + peer.getPort()),
                10, 1000, roundTripDeadline, GrpcRaftTransport.KEEPALIVE_TIMEOUT));
    }

    /** A whole one-chunk snapshot of {@code bytes} zero bytes. */
    private static InstallSnapshotRequest snapshotChunk(int bytes) {
        return InstallSnapshotRequest.newBuilder()
                .setTerm(1).setLeaderId("client").setLastIncludedIndex(1).setLastIncludedTerm(1)
                .setChunkIndex(0).setTotalChunks(1).setData(com.google.protobuf.ByteString.copyFrom(new byte[bytes]))
                .setDone(true).build();
    }

    private static void assertDeadlineExceeded(CompletableFuture<?> call) {
        ExecutionException failed = assertThrows(ExecutionException.class, () -> call.get(10, TimeUnit.SECONDS));
        StatusRuntimeException status = assertInstanceOf(StatusRuntimeException.class,
                Completions.unwrap(failed.getCause()), failed.getCause().toString());
        assertEquals(Status.Code.DEADLINE_EXCEEDED, status.getStatus().getCode());
    }

    // ========== EDGE CASE REQUEST TESTS ==========

    @Test
    @DisplayName("A vote request naming no candidate fails with the peer's INVALID_ARGUMENT")
    void aVoteRequestNamingNoCandidateFailsWithThePeersInvalidArgument() throws Exception {
        GrpcRaftTransport transport = startedTransport(Map.of("target", "localhost:" + targetPort));

        ExecutionException failed = assertThrows(ExecutionException.class,
                () -> decided(transport.sendVoteRequest("target", vote(1, ""))));

        StatusRuntimeException status = assertInstanceOf(StatusRuntimeException.class, failed.getCause());
        assertEquals(Status.Code.INVALID_ARGUMENT, status.getStatus().getCode());
        assertEquals(0, targetNode.getCurrentTerm());
    }

    @Test
    @DisplayName("Maximum term and log position cross the wire intact")
    void maximumTermAndLogPositionCrossTheWireIntact() throws Exception {
        GrpcRaftTransport transport = startedTransport(Map.of("target", "localhost:" + targetPort));

        VoteResponse response = decided(transport.sendVoteRequest("target", VoteRequest.newBuilder()
                .setTerm(Long.MAX_VALUE).setCandidateId("client")
                .setLastLogIndex(Long.MAX_VALUE).setLastLogTerm(Long.MAX_VALUE).build()));

        assertTrue(response.getVoteGranted(), "a log at the maximum position is at least as up to date");
        assertEquals(Long.MAX_VALUE, response.getTerm());
    }

    // ========== T3.2 BOUNDED THREAD POOL TESTS ==========

    @Test
    @DisplayName("Transport should have configurable pool size")
    void getPoolSizeReportsThePoolSizeGivenToTheConstructor() {
        Map<String, String> cluster = new HashMap<>();
        cluster.put("target", "localhost:" + targetPort);

        // Test with custom pool size
        GrpcRaftTransport transport = track(new GrpcRaftTransport(runtime.stateLoop(), "client", cluster, 5, 500));
        assertEquals(5, transport.getPoolSize(), "Pool size should be configurable");
        transport.stop();
    }

    @Test
    @DisplayName("Transport should use default pool size of 10")
    void theDefaultPoolSizeIsTen() {
        Map<String, String> cluster = new HashMap<>();
        cluster.put("target", "localhost:" + targetPort);

        GrpcRaftTransport transport = track(new GrpcRaftTransport(runtime.stateLoop(), "client", cluster));
        assertEquals(10, transport.getPoolSize(), "Default pool size should be 10");
        transport.stop();
    }

    @Test
    @DisplayName("When the callback pool and its queue are full, the delivering thread runs the callback")
    void whenTheCallbackPoolAndQueueAreFullTheDeliveringThreadRunsTheCallback() throws Exception {
        ThreadPoolExecutor callbacks = GrpcRaftTransport.callbackExecutor("client", 1, 1);
        executors.add(callbacks);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch busy = new CountDownLatch(1);
        AtomicReference<Thread> poolThread = new AtomicReference<>();
        callbacks.execute(() -> {
            poolThread.set(Thread.currentThread());
            busy.countDown();
            awaitQuietly(release);
        });
        assertTrue(busy.await(10, TimeUnit.SECONDS));
        callbacks.execute(() -> { });

        AtomicReference<Thread> overflowThread = new AtomicReference<>();
        callbacks.execute(() -> overflowThread.set(Thread.currentThread()));
        release.countDown();

        assertEquals(Thread.currentThread(), overflowThread.get(), "the overflow ran at once, on the caller");
        assertTrue(poolThread.get().getName().startsWith("raft-grpc-io-client-"), poolThread.get().getName());
        assertTrue(poolThread.get().isDaemon(), "a callback thread never keeps the JVM alive");
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
