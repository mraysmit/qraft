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

import dev.mars.qraft.common.async.RaftExecutorsFixture;
import dev.mars.qraft.raft.grpc.AppendEntriesRequest;
import dev.mars.qraft.raft.grpc.AppendEntriesResponse;
import dev.mars.qraft.raft.grpc.HeartbeatRequest;
import dev.mars.qraft.raft.grpc.HeartbeatResponse;
import dev.mars.qraft.raft.grpc.InstallSnapshotRequest;
import dev.mars.qraft.raft.grpc.InstallSnapshotResponse;
import dev.mars.qraft.raft.grpc.VoteRequest;
import dev.mars.qraft.raft.grpc.VoteResponse;
import dev.mars.qraft.state.ProtobufRaftCommandCodec;
import dev.mars.qraft.state.QraftStateStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests a leader's side of the heartbeat fast path (heartbeat fast path list, decision 5), driven by manual heartbeat
 * rounds: each round sends every peer a heartbeat beside its AppendEntries, and a heartbeat accepted by the configured
 * server counts as contact for check-quorum and for a consistent read's barrier, so a leader whose followers' appends
 * wait behind their syncs keeps leading and answering. A refusal, an answer from another server ID, a failure and a
 * peer without the RPC count nothing.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-12-12
 * @version 1.0
 */
class RaftNodeHeartbeatLeaderTest {
    /** Election timeout 300 ms over 100 ms heartbeats: contact must be no older than three rounds. */
    private static final long ELECTION_TIMEOUT_MS = 300;
    private static final long HEARTBEAT_MS = 100;
    private static final Set<String> MEMBERS = Set.of("node-1", "peer-2", "peer-3");

    private RaftExecutorsFixture runtime;
    private ManualRaftTimersHelper timers;
    private BusyFollowersTransportFixture transport;
    private RaftNode node;

    @BeforeEach
    void startALeader() throws Exception {
        runtime = RaftExecutorsFixture.create();
        timers = new ManualRaftTimersHelper(runtime);
        transport = new BusyFollowersTransportFixture();
        node = RaftNode.builder()
                .stateLoop(runtime.stateLoop()).blockingTasks(runtime.blockingTasks()).nodeId("node-1")
                .clusterNodes(MEMBERS).transport(transport)
                .serverId(ManualRaftClusterFixture.serverIdOf("node-1"))
                .initialConfiguration(ManualRaftClusterFixture.configurationOf(MEMBERS))
                .stateMachine(new QraftStateStore()).commandCodec(new ProtobufRaftCommandCodec())
                .mode(RaftNodeMode.volatileMode()).snapshotEnabled(false)
                .electionTimeout(ELECTION_TIMEOUT_MS).heartbeatInterval(HEARTBEAT_MS)
                .timerScheduler(timers).build();
        node.start().get(10, TimeUnit.SECONDS);
        timers.fireElectionTimeout();
        node.awaitState(RaftNode.State.LEADER, 10_000).get(15, TimeUnit.SECONDS);
        settle();
        heartbeats(1);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (node != null) node.stop().get(10, TimeUnit.SECONDS);
        if (runtime != null) runtime.close().get(10, TimeUnit.SECONDS);
    }

    @Test
    void eachRoundSendsEveryPeerAHeartbeatThatNamesTheLeaderAndThePeer() throws Exception {
        transport.heartbeats.clear();

        heartbeats(3);

        long term = node.getCurrentTerm();
        for (String peer : List.of("peer-2", "peer-3")) {
            List<HeartbeatRequest> sent = transport.heartbeats.stream()
                    .filter(held -> held.target().equals(peer)).map(Sent::request).toList();
            assertEquals(3, sent.size(), "one heartbeat to " + peer + " each round: " + transport.heartbeats);
            for (HeartbeatRequest request : sent) {
                assertEquals(term, request.getTerm());
                assertEquals("node-1", request.getLeaderId());
                assertEquals(ManualRaftClusterFixture.serverIdOf("node-1"), request.getLeaderServerId());
                assertEquals(ManualRaftClusterFixture.serverIdOf(peer), request.getTargetServerId());
            }
        }
    }

    @Test
    void acceptedHeartbeatsKeepALeaderWhoseFollowersAppendsWait() throws Exception {
        long term = node.getCurrentTerm();
        transport.appendsWait = true;

        heartbeats(20);

        assertTrue(node.isLeader(), "both followers answer on the fast path while their appends wait");
        assertEquals(term, node.getCurrentTerm());
    }

    @Test
    void aConsistentReadCompletesOnHeartbeatAnswersWhileAppendsWait() throws Exception {
        transport.appendsWait = true;

        long readIndex = node.readBarrier().get(10, TimeUnit.SECONDS);

        assertEquals(node.getCommitIndex(), readIndex, "the barrier is confirmed by the heartbeats it sent");
    }

    @RepeatedTest(3)
    void lateHeartbeatRepliesConfirmOnlyTheReadThatSentThem() throws Exception {
        transport.appendsWait = true;
        confirmOverlappingReads();
    }

    @RepeatedTest(3)
    void lateAppendRepliesConfirmOnlyTheReadThatSentThem() throws Exception {
        transport.answerHeartbeats(Answer.UNSUPPORTED);
        confirmOverlappingReads();
    }

    private void confirmOverlappingReads() throws Exception {
        long term = node.getCurrentTerm();
        long index = node.getCommitIndex();
        assertEquals(index, node.getLastApplied());
        assertEquals(ManualRaftClusterFixture.configurationOf(MEMBERS), node.getConfiguration().orElseThrow());
        transport.heartbeats.clear();
        CompletableFuture<Void> earlier = transport.holdReplies();
        CompletableFuture<Long> first = node.readBarrier();
        settle();
        assertEquals(2, transport.heartbeats.size());
        CompletableFuture<Void> later = transport.holdReplies();
        CompletableFuture<Long> second = node.readBarrier();
        settle();
        assertEquals(4, transport.heartbeats.size());
        assertFalse(first.isDone());
        assertFalse(second.isDone());

        // Both voters answer the first round after the second read has started, in the same term at the same index.
        earlier.complete(null);
        assertEquals(index, first.get(10, TimeUnit.SECONDS));
        settle();
        assertFalse(second.isDone(), "a quorum from an earlier round cannot authorize the later read");
        later.complete(null);
        assertEquals(index, second.get(10, TimeUnit.SECONDS));
        assertTrue(node.isLeader());
        assertEquals(term, node.getCurrentTerm());
    }

    @Test
    void refusedHeartbeatsCountNothing() throws Exception {
        transport.appendsWait = true;
        transport.answerHeartbeats(Answer.REFUSE);

        heartbeats(4);

        assertEquals(RaftNode.State.FOLLOWER, node.getState(), "a refusal is not contact");
    }

    @Test
    void anAcceptedAnswerFromAnotherServerIdCountsNothing() throws Exception {
        transport.appendsWait = true;
        transport.answerHeartbeats(Answer.FROM_ANOTHER_SERVER);

        heartbeats(4);

        assertEquals(RaftNode.State.FOLLOWER, node.getState(), "a server that replaced the peer is not the peer");
    }

    @Test
    void aPeerWithoutHeartbeatsIsReachedByAppendEntriesAsBefore() throws Exception {
        transport.answerHeartbeats(Answer.UNSUPPORTED);

        heartbeats(20);
        assertTrue(node.isLeader(), "answered AppendEntries are contact as before");

        transport.appendsWait = true;
        heartbeats(4);
        assertEquals(RaftNode.State.FOLLOWER, node.getState(), "and without them nothing keeps the leader");
    }

    @Test
    void failedHeartbeatsCountNothing() throws Exception {
        transport.appendsWait = true;
        transport.answerHeartbeats(Answer.FAIL);

        heartbeats(4);

        assertEquals(RaftNode.State.FOLLOWER, node.getState());
    }

    private void heartbeats(int rounds) throws Exception {
        for (int round = 0; round < rounds; round++) {
            if (!timers.hasPeriodic(HEARTBEAT_MS)) return;
            timers.firePeriodic(HEARTBEAT_MS);
            settle();
        }
    }

    /** Lets heartbeat sends, answers and sequenced transitions finish on the state loop. */
    private void settle() throws Exception {
        for (int pass = 0; pass < 5; pass++) {
            CompletableFuture<Void> marker = new CompletableFuture<>();
            runtime.runOnContext(ignored -> marker.complete(null));
            marker.get(10, TimeUnit.SECONDS);
        }
    }

    private enum Answer { ACCEPT, REFUSE, FROM_ANOTHER_SERVER, UNSUPPORTED, FAIL }

    private record Sent(String target, HeartbeatRequest request) { }

    /**
     * Grants every vote; answers AppendEntries as an up-to-date follower, or never while {@link #appendsWait}, as a
     * follower whose transitions wait behind a sync; and answers heartbeats as {@link #answerHeartbeats} says.
     */
    private static final class BusyFollowersTransportFixture implements RaftTransport {
        final List<Sent> heartbeats = new CopyOnWriteArrayList<>();
        volatile boolean appendsWait;
        private final Map<String, Answer> answers = new ConcurrentHashMap<>();
        private volatile CompletableFuture<Void> replies = CompletableFuture.completedFuture(null);

        CompletableFuture<Void> holdReplies() {
            replies = new CompletableFuture<>();
            return replies;
        }

        void answerHeartbeats(Answer answer) {
            answers.put("peer-2", answer);
            answers.put("peer-3", answer);
        }

        @Override public void start(Consumer<RaftMessage> messageHandler) { }
        @Override public void stop() { }

        @Override
        public CompletableFuture<VoteResponse> sendVoteRequest(String targetId, VoteRequest request) {
            return CompletableFuture.completedFuture(VoteResponse.newBuilder()
                    .setTerm(request.getTerm()).setVoteGranted(true)
                    .setVoterServerId(ManualRaftClusterFixture.serverIdOf(targetId)).build());
        }

        @Override
        public CompletableFuture<AppendEntriesResponse> sendAppendEntries(String targetId, AppendEntriesRequest request) {
            if (appendsWait) return new CompletableFuture<>();
            long matchIndex = request.getEntriesCount() == 0
                    ? request.getPrevLogIndex()
                    : request.getEntries(request.getEntriesCount() - 1).getIndex();
            return replies.thenApply(ignored -> AppendEntriesResponse.newBuilder().setTerm(request.getTerm())
                    .setSuccess(true).setMatchIndex(matchIndex)
                    .setFollowerServerId(ManualRaftClusterFixture.serverIdOf(targetId)).build());
        }

        @Override
        public CompletableFuture<HeartbeatResponse> sendHeartbeat(String targetId, HeartbeatRequest request) {
            heartbeats.add(new Sent(targetId, request));
            HeartbeatResponse.Builder answer = HeartbeatResponse.newBuilder().setTerm(request.getTerm())
                    .setAccepted(true).setFollowerServerId(ManualRaftClusterFixture.serverIdOf(targetId));
            return switch (answers.getOrDefault(targetId, Answer.ACCEPT)) {
                case ACCEPT -> replies.thenApply(ignored -> answer.build());
                case REFUSE -> CompletableFuture.completedFuture(answer.setAccepted(false).build());
                case FROM_ANOTHER_SERVER -> CompletableFuture.completedFuture(
                        answer.setFollowerServerId("a-server-that-replaced-" + targetId).build());
                case UNSUPPORTED -> RaftTransport.super.sendHeartbeat(targetId, request);
                case FAIL -> CompletableFuture.failedFuture(new java.io.IOException("connection reset"));
            };
        }

        @Override
        public CompletableFuture<InstallSnapshotResponse> sendInstallSnapshot(String targetId, InstallSnapshotRequest request) {
            return new CompletableFuture<>();
        }
    }
}
