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

import com.google.protobuf.ByteString;
import dev.mars.qraft.common.async.RaftExecutorsFixture;
import dev.mars.qraft.raft.grpc.AppendEntriesRequest;
import dev.mars.qraft.raft.grpc.AppendEntriesResponse;
import dev.mars.qraft.raft.grpc.HeartbeatRequest;
import dev.mars.qraft.raft.grpc.HeartbeatResponse;
import dev.mars.qraft.raft.grpc.PreVoteRequest;
import dev.mars.qraft.raft.grpc.VoteResponse;
import dev.mars.qraft.state.ProtobufRaftCommandCodec;
import dev.mars.qraft.state.QraftStateStore;
import dev.mars.qraft.testing.RaftTestCommandsHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static dev.mars.qraft.raft.RaftAwaitHelper.await;
import static dev.mars.qraft.raft.RaftAwaitHelper.awaitStateLoop;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests how a follower answers its leader's heartbeat (heartbeat fast path list): at once, even while an append waits
 * for its sync in the transition sequencer, and only for the leader it follows in its current term. Every other
 * heartbeat is refused with the follower's own term and changes nothing. An accepted heartbeat is leader contact: it
 * keeps the election timer from forgetting the leader, keeps votes and pre-votes refused, and resets the time since
 * contact.
 *
 * <p>The follower is durable on gated storage, so a test holds an append's sync open; it follows {@code leader-2} in
 * term 1 after one AppendEntries, as every follower first learns its leader.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-12-12
 * @version 1.0
 */
class RaftNodeHeartbeatReceiverTest {
    private static final Set<String> MEMBERS = Set.of("node-1", "leader-2", "peer-3");
    private static final long ELECTION_TIMEOUT_MS = 300;

    private RaftExecutorsFixture runtime;
    private ManualRaftTimersHelper timers;
    private HeldRaftTransportFixture transport;
    private SyncGatedRaftStorageFixture storage;
    private RaftNode node;

    @BeforeEach
    void startAFollower() throws Exception {
        runtime = RaftExecutorsFixture.create();
        timers = new ManualRaftTimersHelper(runtime);
        transport = new HeldRaftTransportFixture();
        storage = new SyncGatedRaftStorageFixture();
        storage.open(null).join();
        node = RaftNode.builder()
                .stateLoop(runtime.stateLoop()).blockingTasks(runtime.blockingTasks()).nodeId("node-1")
                .serverId(ManualRaftClusterFixture.serverIdOf("node-1")).clusterNodes(MEMBERS)
                .initialConfiguration(ManualRaftClusterFixture.configurationOf(MEMBERS))
                .transport(transport)
                .stateMachine(new QraftStateStore()).commandCodec(new ProtobufRaftCommandCodec())
                .mode(RaftNodeMode.durable(storage, storage)).snapshotEnabled(false)
                .electionTimeout(ELECTION_TIMEOUT_MS).heartbeatInterval(100)
                .timerScheduler(timers).build();
        node.start().get(10, TimeUnit.SECONDS);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (storage != null) storage.releaseBlockedSync();
        if (node != null) node.stop().get(10, TimeUnit.SECONDS);
        if (runtime != null) runtime.shutdown().get(10, TimeUnit.SECONDS);
    }

    @Test
    void aFollowerAcceptsItsLeadersHeartbeatWhileAnAppendWaitsForItsSync() throws Exception {
        followLeader2InTerm1();
        CompletableFuture<AppendEntriesResponse> held = appendHeldInItsSync();

        HeartbeatResponse answer = heartbeat("leader-2", 1, "node-1");

        assertTrue(answer.getAccepted(), answer.toString());
        assertEquals(1, answer.getTerm());
        assertEquals(ManualRaftClusterFixture.serverIdOf("node-1"), answer.getFollowerServerId());
        assertFalse(held.isDone(), "the append still waits for its sync: the heartbeat did not wait behind it");
    }

    @Test
    void aHeartbeatFromALaterTermIsRefusedAndChangesNothing() throws Exception {
        followLeader2InTerm1();

        HeartbeatResponse answer = heartbeat("leader-2", 2, "node-1");

        assertFalse(answer.getAccepted());
        assertEquals(1, answer.getTerm(), "the answer carries the follower's own term");
        assertUnchanged(1, "leader-2");
    }

    @Test
    void aHeartbeatFromAnEarlierTermIsRefusedAndChangesNothing() throws Exception {
        followLeader2InTerm1();

        HeartbeatResponse answer = heartbeat("leader-2", 0, "node-1");

        assertFalse(answer.getAccepted());
        assertEquals(1, answer.getTerm());
        assertUnchanged(1, "leader-2");
    }

    @Test
    void aHeartbeatFromAServerOtherThanTheFollowedLeaderIsRefused() throws Exception {
        followLeader2InTerm1();

        assertFalse(heartbeat("peer-3", 1, "node-1").getAccepted());
        assertUnchanged(1, "leader-2");
    }

    @Test
    void aHeartbeatBeforeAnyLeaderIsKnownIsRefusedAndMakesNoLeaderKnown() throws Exception {
        HeartbeatResponse answer = heartbeat("leader-2", 0, "node-1");

        assertFalse(answer.getAccepted(), "the first contact of a term goes through an AppendEntries");
        assertUnchanged(0, null);
    }

    @Test
    void aHeartbeatMeantForAnotherServerIsRefused() throws Exception {
        followLeader2InTerm1();

        assertFalse(heartbeat("leader-2", 1, "peer-3").getAccepted());
        assertTrue(heartbeat("leader-2", 1, "node-1").getAccepted(), "the same heartbeat meant for this server is");
    }

    @Test
    void aStoppedFollowerRefuses() throws Exception {
        followLeader2InTerm1();
        node.stop().get(10, TimeUnit.SECONDS);

        assertFalse(heartbeat("leader-2", 1, "node-1").getAccepted());
    }

    @Test
    void aFencedFollowerRefusesSoItsLeaderStopsCountingIt() throws Exception {
        followLeader2InTerm1();
        CompletableFuture<AppendEntriesResponse> held = appendHeldInItsSync();
        storage.failBlockedSync();
        assertFalse(await(held).getSuccess());
        assertTrue(node.isFenced(), "a sync whose outcome is unknown fences the follower");

        assertFalse(heartbeat("leader-2", 1, "node-1").getAccepted());
    }

    @Test
    void aLeaderRefusesAHeartbeatInItsOwnTerm() throws Exception {
        becomeLeaderInTerm1();

        assertFalse(heartbeat("node-1", 1, "node-1").getAccepted(), "only a follower accepts a heartbeat");
        assertEquals(RaftNode.State.LEADER, node.getState());
    }

    @Test
    void anAcceptedHeartbeatIsLeaderContact() throws Exception {
        followLeader2InTerm1();
        appendHeldInItsSync();
        timers.advanceTime(250);
        assertEquals(250, node.millisSinceLeaderContact());

        assertTrue(heartbeat("leader-2", 1, "node-1").getAccepted());

        assertEquals(0, node.millisSinceLeaderContact());
    }

    @Test
    void aRefusedHeartbeatIsNotLeaderContact() throws Exception {
        followLeader2InTerm1();
        timers.advanceTime(250);

        assertFalse(heartbeat("peer-3", 1, "node-1").getAccepted());

        assertEquals(250, node.millisSinceLeaderContact());
    }

    @Test
    void preVotesStayRefusedWhileHeartbeatsArriveAndAnAppendWaits() throws Exception {
        followLeader2InTerm1();
        appendHeldInItsSync();
        timers.advanceTime(200);
        assertTrue(heartbeat("leader-2", 1, "node-1").getAccepted());
        timers.advanceTime(200);

        assertFalse(preVoteGranted("peer-3", 2), "the leader was heard 200 ms ago, within the election timeout");
        timers.advanceTime(100);
        assertTrue(preVoteGranted("peer-3", 2), "and is silent for a whole timeout 300 ms after its last heartbeat");
    }

    @Test
    void theElectionTimerKeepsTheLeaderWhileHeartbeatsArriveAndAnAppendWaits() throws Exception {
        followLeader2InTerm1();
        appendHeldInItsSync();
        heartbeatShortlyBeforeTheElectionTimerIsDue();

        timers.fireElectionTimeoutNow();
        awaitStateLoop(runtime);

        assertEquals("leader-2", node.getLeaderId(), "a leader heard 100 ms ago is not forgotten");
        assertTrue(transport.votes.isEmpty(), "and no election starts");
        assertEquals(1, timers.oneShotCount(), "the timer is armed again");
    }

    @Test
    void theElectionTimerStillForgetsALeaderWhoseHeartbeatsStop() throws Exception {
        followLeader2InTerm1();
        appendHeldInItsSync();
        heartbeatShortlyBeforeTheElectionTimerIsDue();
        timers.fireElectionTimeoutNow();
        awaitStateLoop(runtime);
        assertEquals("leader-2", node.getLeaderId());

        timers.fireElectionTimeout();
        awaitStateLoop(runtime);

        assertNull(node.getLeaderId(), "no heartbeat since the timer was armed again, so the leader is forgotten");
    }

    @Test
    void anElectionTimerFiringWithNoFastPathHeartbeatSinceItWasArmedForgetsTheLeaderAsBefore() throws Exception {
        followLeader2InTerm1();
        appendHeldInItsSync();

        timers.fireElectionTimeoutNow();
        awaitStateLoop(runtime);

        assertNull(node.getLeaderId(), "contact through AppendEntries alone resets the timer as before, so a timer "
                + "that fires has not heard the leader since it was armed");
    }

    /** One AppendEntries from {@code leader-2} in term 1, through the sequencer, as every follower meets its leader. */
    private void followLeader2InTerm1() throws Exception {
        AppendEntriesResponse answer = node.handleAppendEntriesRequest(AppendEntriesRequest.newBuilder()
                .setTerm(1).setLeaderId("leader-2")
                .setLeaderServerId(ManualRaftClusterFixture.serverIdOf("leader-2"))
                .setPrevLogIndex(1).setPrevLogTerm(0).setLeaderCommit(1).build()).get(10, TimeUnit.SECONDS);
        assertTrue(answer.getSuccess(), answer.toString());
        assertEquals("leader-2", node.getLeaderId());
    }

    /** An append of index 2 from {@code leader-2}, held in the sequencer while its sync waits on the gate. */
    private CompletableFuture<AppendEntriesResponse> appendHeldInItsSync() {
        storage.blockNextSync();
        CompletableFuture<AppendEntriesResponse> held = node.handleAppendEntriesRequest(AppendEntriesRequest.newBuilder()
                .setTerm(1).setLeaderId("leader-2")
                .setLeaderServerId(ManualRaftClusterFixture.serverIdOf("leader-2"))
                .setPrevLogIndex(1).setPrevLogTerm(0).setLeaderCommit(1)
                .addEntries(dev.mars.qraft.raft.grpc.LogEntry.newBuilder().setTerm(1).setIndex(2)
                        .setData(ByteString.copyFrom(new ProtobufRaftCommandCodec()
                                .serialize(RaftTestCommandsHelper.put("held", "value")))))
                .build());
        storage.awaitBlockedSync();
        awaitStateLoop(runtime);
        assertFalse(held.isDone(), "the append waits for its sync");
        return held;
    }

    /** Advances to 100 ms before the armed election timer is due and has the leader's heartbeat accepted there. */
    private void heartbeatShortlyBeforeTheElectionTimerIsDue() {
        timers.advanceTime(timers.nextOneShotDelayMs() - 100);
        assertTrue(heartbeat("leader-2", 1, "node-1").getAccepted());
        timers.advanceTime(100);
    }

    private HeartbeatResponse heartbeat(String leader, long term, String target) {
        return node.handleHeartbeat(HeartbeatRequest.newBuilder()
                .setTerm(term).setLeaderId(leader)
                .setLeaderServerId(ManualRaftClusterFixture.serverIdOf(leader))
                .setTargetServerId(ManualRaftClusterFixture.serverIdOf(target)).build());
    }

    private boolean preVoteGranted(String candidate, long term) throws Exception {
        return node.handlePreVoteRequest(PreVoteRequest.newBuilder()
                .setTerm(term).setCandidateId(candidate)
                .setCandidateServerId(ManualRaftClusterFixture.serverIdOf(candidate))
                .setLastLogIndex(2).setLastLogTerm(1).build()).get(10, TimeUnit.SECONDS).getVoteGranted();
    }

    private void assertUnchanged(long term, String leader) throws Exception {
        awaitStateLoop(runtime);
        RaftStatus status = node.status().get(10, TimeUnit.SECONDS);
        assertEquals(term, status.term(), "the heartbeat adopted no term");
        assertEquals(RaftNode.State.FOLLOWER, status.state());
        assertEquals(leader, status.leaderId(), "and changed no known leader");
    }

    /** Elects the node in term 1: its election timeout fires, its pre-votes are unsupported, and one peer votes. */
    private void becomeLeaderInTerm1() throws Exception {
        timers.fireElectionTimeout();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (transport.votes.size() < 2 && System.nanoTime() < deadline) Thread.onSpinWait();
        assertEquals(2, transport.votes.size(), "a vote request went to each peer");
        transport.vote("peer-3").complete(VoteResponse.newBuilder().setTerm(1).setVoteGranted(true)
                .setVoterServerId(ManualRaftClusterFixture.serverIdOf("peer-3")).build());
        await(node.awaitState(RaftNode.State.LEADER, 10_000));
        assertEquals(1, node.getCurrentTerm());
    }
}
