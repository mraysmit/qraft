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
import dev.mars.qraft.raft.grpc.AppendEntriesRequest;
import dev.mars.qraft.raft.grpc.AppendEntriesResponse;
import dev.mars.qraft.raft.grpc.InstallSnapshotResponse;
import dev.mars.qraft.raft.grpc.VoteRequest;
import dev.mars.qraft.raft.grpc.VoteResponse;
import dev.mars.qraft.common.async.RaftExecutorsFixture;
import dev.mars.qraft.state.QraftStateStore;
import dev.mars.qraft.testing.RaftTestCommandsHelper;
import dev.mars.qraft.testing.fault.IntentionalErrorFixture;
import dev.mars.qraft.testing.fault.IntentionalErrorsHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static dev.mars.qraft.raft.ManualRaftClusterFixture.await;
import static dev.mars.qraft.raft.ManualRaftClusterFixture.serverIdOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests that a {@link RaftNode} counts votes and acknowledgements by server ID, as its configuration records them.
 * A peer that answers under its configured name with another server ID, as a server that lost its storage does,
 * is neither counted nor listened to, even when it reports a higher term; the configured server's answer to the
 * same request is counted. A snapshot answered by another server ID ends that transfer, and a removed server's
 * transfer is forgotten, so neither stops a later snapshot to the name. A configured follower can request a
 * chunk again, but only acknowledgement of the final chunk advances its progress. An invalid retry index ends
 * the transfer without advancing progress. An interrupted transfer starts over after backoff.
 * A non-voter's acknowledgement does not count towards a commit, and a server that is not a voter in any
 * configuration never campaigns.
 *
 * <p>The test answers each request by hand. Before asserting that something did not happen, it sends the node a
 * vote request, which the node's transition sequencer handles after every earlier transition, so the answer
 * under test has been applied.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-09-29
 * @version 1.0
 */
class RaftNodeServerIdCountingTest {
    private static final Set<String> MEMBERS = Set.of("a", "b", "c");
    // Four half-chunk values in the JSON snapshot occupy three chunks after Base64 encoding.
    private static final int LARGE_VALUE_SIZE = RaftNode.SNAPSHOT_CHUNK_SIZE / 2;
    private static final String WIPED = "00000000-0000-0000-0000-00000000dead";

    private RaftExecutorsFixture runtime;
    private ManualRaftClusterFixture cluster;
    private HeldRaftTransportFixture transport;
    private RaftNode node;

    @BeforeEach
    void setUp() throws Exception {
        runtime = RaftExecutorsFixture.create();
        cluster = new ManualRaftClusterFixture(runtime);
        transport = new HeldRaftTransportFixture();
        node = cluster.add(cluster.builder("a", MEMBERS, transport, new QraftStateStore(), RaftNodeMode.volatileMode()));
        await(node.start());
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            cluster.close();
        } finally {
            runtime.close().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void aVoteCountsOnlyFromTheServerConfiguredUnderThatName() throws Exception {
        cluster.timers(node).fireElectionTimeout();
        awaitTrue(() -> transport.votes.size() == 2, "the candidate asks both other voters");

        transport.vote("b").complete(VoteResponse.newBuilder()
                .setTerm(1).setVoteGranted(true).setVoterServerId(WIPED).build());
        barrier();
        assertEquals(RaftNode.State.CANDIDATE, node.getState(), "a vote from another server ID is not counted");

        transport.vote("c").complete(VoteResponse.newBuilder()
                .setTerm(1).setVoteGranted(true).setVoterServerId(serverIdOf("c")).build());
        barrier();
        assertEquals(RaftNode.State.LEADER, node.getState(), "the configured server's vote makes a majority");
    }

    @Test
    void aVoteFromAnotherServerIdCannotMoveTheCandidatesTerm() throws Exception {
        cluster.timers(node).fireElectionTimeout();
        awaitTrue(() -> transport.votes.size() == 2, "the candidate asks both other voters");

        transport.vote("b").complete(VoteResponse.newBuilder()
                .setTerm(99).setVoteGranted(false).setVoterServerId(WIPED).build());
        barrier();

        assertEquals(RaftNode.State.CANDIDATE, node.getState());
        assertEquals(1, node.getCurrentTerm(), "an unconfigured server cannot move the candidate's term");
    }

    @Test
    void anAcknowledgementCountsOnlyFromTheServerConfiguredUnderThatName() throws Exception {
        elect();
        long index = node.getLastLogIndex() + 1;
        CompletableFuture<?> write = node.submitCommand(RaftTestCommandsHelper.put("k", "v"));
        awaitTrue(() -> transport.appendCarrying(index, "b") != null && transport.appendCarrying(index, "c") != null,
                "the leader replicates the entry to both followers");

        transport.appendCarrying(index, "b").complete(ack(1, index, WIPED));
        barrier();
        assertTrue(node.getCommitIndex() < index, "an acknowledgement from another server ID is not counted");

        transport.appendCarrying(index, "c").complete(ack(1, index, serverIdOf("c")));
        await(write);
        assertEquals(index, node.getCommitIndex(), "the configured server's acknowledgement makes a majority");
    }

    @Test
    void anOlderAcknowledgementArrivingLateDoesNotMoveAFollowerBack() throws Exception {
        elect();
        awaitTrue(() -> transport.appends.stream().anyMatch(held -> held.target().equals("b")),
                "the new leader heartbeats b");
        CompletableFuture<AppendEntriesResponse> heartbeat = transport.appends.stream()
                .filter(held -> held.target().equals("b")).findFirst().orElseThrow().response();
        long heartbeatMatch = transport.appends.stream()
                .filter(held -> held.target().equals("b")).findFirst().orElseThrow().request().getPrevLogIndex();
        long index = node.getLastLogIndex() + 1;
        CompletableFuture<?> write = node.submitCommand(RaftTestCommandsHelper.put("k", "v"));
        awaitTrue(() -> transport.appendCarrying(index, "b") != null, "the entry is sent to b");

        transport.appendCarrying(index, "b").complete(ack(1, index, serverIdOf("b")));
        await(write);
        heartbeat.complete(ack(1, heartbeatMatch, serverIdOf("b")));
        barrier();

        assertEquals(index + 1, node.getNextIndex("b"), "b's reply to the earlier heartbeat arrived last");
    }

    @Test
    void anAnswerFromAnotherServerIdIsIgnoredEvenWithAHigherTerm() throws Exception {
        elect();
        awaitTrue(() -> !transport.appends.isEmpty(), "the leader heartbeats");

        transport.appends.getFirst().response().complete(AppendEntriesResponse.newBuilder()
                .setTerm(99).setSuccess(false).setFollowerServerId(WIPED).build());
        barrier();

        assertEquals(RaftNode.State.LEADER, node.getState());
        assertEquals(1, node.getCurrentTerm(), "an unconfigured server cannot move the leader's term");
    }

    @Test
    void aNonVotersAcknowledgementIsNotCountedTowardsACommit() throws Exception {
        HeldRaftTransportFixture held = new HeldRaftTransportFixture();
        RaftConfiguration withLearner = new RaftConfiguration(List.of(
                new RaftConfiguration.Server(serverIdOf("x"), "x", "x", true),
                new RaftConfiguration.Server(serverIdOf("y"), "y", "y", true),
                new RaftConfiguration.Server(serverIdOf("z"), "z", "z", false)));
        RaftNode leader = cluster.add(cluster.unconfiguredBuilder("x", Set.of("x", "y", "z"), held,
                new QraftStateStore(), RaftNodeMode.volatileMode())
                .serverId(serverIdOf("x")).initialConfiguration(withLearner));
        await(leader.start());
        cluster.timers(leader).fireElectionTimeout();
        awaitTrue(() -> held.votes.size() == 1, "the candidate asks only the other voter");
        held.vote("y").complete(VoteResponse.newBuilder()
                .setTerm(1).setVoteGranted(true).setVoterServerId(serverIdOf("y")).build());
        awaitTrue(() -> leader.getState() == RaftNode.State.LEADER, "x leads with y's vote");
        awaitTrue(() -> leader.getLastLogIndex() == 2, "leadership no-op appended before the tested write");
        long index = leader.getLastLogIndex() + 1;
        CompletableFuture<?> write = leader.submitCommand(RaftTestCommandsHelper.put("k", "v"));
        awaitTrue(() -> held.appendCarrying(index, "z") != null && held.appendCarrying(index, "y") != null,
                "the leader replicates to the voter and the non-voter");

        held.appendCarrying(index, "z").complete(ack(1, index, serverIdOf("z")));
        await(leader.handleVoteRequest(VoteRequest.newBuilder()
                .setTerm(0).setCandidateId("probe").setCandidateServerId("probe").build()));
        assertTrue(leader.getCommitIndex() < index, "a non-voter does not count towards a majority");

        held.appendCarrying(index, "y").complete(ack(1, index, serverIdOf("y")));
        await(write);
        assertEquals(index, leader.getCommitIndex());
    }

    @Test
    void aSnapshotInstallAnswerFromAnotherServerIdIsIgnored() throws Exception {
        HeldRaftTransportFixture held = new HeldRaftTransportFixture();
        RaftNode leader = leaderSendingCASnapshot(held);

        held.snapshots.getFirst().response().complete(InstallSnapshotResponse.newBuilder()
                .setTerm(99).setSuccess(false).setFollowerServerId(WIPED).build());
        barrier(leader);

        assertEquals(RaftNode.State.LEADER, leader.getState());
        assertEquals(1, leader.getCurrentTerm(), "an unconfigured server cannot move the leader's term");
    }

    /**
     * The server that answered is not the one the snapshot was for, so the transfer cannot go on. It ends and backs
     * off like any other failed transfer; left in place, it would stop every later snapshot to that name for the
     * rest of the term.
     */
    @Test
    void aSnapshotInstallAnswerFromAnotherServerIdEndsTheTransferAndTheSnapshotIsSentAgainAfterTheBackoff()
            throws Exception {
        HeldRaftTransportFixture held = new HeldRaftTransportFixture();
        RaftNode leader = leaderSendingCASnapshot(held);

        held.snapshots.getFirst().response().complete(InstallSnapshotResponse.newBuilder()
                .setTerm(1).setSuccess(false).setFollowerServerId(WIPED).build());
        barrier(leader);
        assertFalse(await(leader.isSendingSnapshotTo("c")), "the transfer to c has ended");
        cluster.timers(leader).firePeriodic(ManualRaftClusterFixture.HEARTBEAT_MS);
        barrier(leader);
        assertEquals(1, held.snapshots.size(), "inside the first backoff of 250 ms, no snapshot is sent");

        cluster.timers(leader).advanceTime(250);
        cluster.timers(leader).firePeriodic(ManualRaftClusterFixture.HEARTBEAT_MS);
        awaitTrue(() -> held.snapshots.size() == 2, "once the backoff has passed, c is sent the snapshot again");
        assertEquals(serverIdOf("c"), held.snapshots.get(1).request().getTargetServerId());
    }

    /**
     * A removed server's snapshot transfer is forgotten with the rest of its tracking, so a server later added under
     * its name is sent a snapshot of its own instead of waiting on one its predecessor never answered.
     */
    @Test
    void aRemovedServersSnapshotTransferIsForgottenSoANewServerUnderItsNameStartsAfresh() throws Exception {
        HeldRaftTransportFixture held = new HeldRaftTransportFixture();
        RaftNode leader = leaderSendingCASnapshot(held);
        assertTrue(await(leader.isSendingSnapshotTo("c")), "c's snapshot is under way and unanswered");

        long removal = leader.getLastLogIndex() + 1;
        CompletableFuture<Void> removed = leader.removeServer(serverIdOf("c"));
        awaitTrue(() -> held.appendCarrying(removal, "b") != null, "the removal is sent to b");
        held.appendCarrying(removal, "b").complete(ack(1, removal, serverIdOf("b")));
        await(removed);

        assertFalse(await(leader.isSendingSnapshotTo("c")), "the removed server's transfer is forgotten");
    }

    @RepeatedTest(3)
    void aFollowerCanResumeAtChunkOneAndOnlyTheFinalAcknowledgementAdvancesItsIndexes() throws Exception {
        HeldRaftTransportFixture held = new HeldRaftTransportFixture();
        TestRaftStorageFixture storage = new TestRaftStorageFixture();
        RaftNode leader = leaderSendingCASnapshot(held, storage, LARGE_VALUE_SIZE);
        byte[] published = await(storage.loadLatest()).orElseThrow().data();
        long boundary = leader.getSnapshotLastIndex();
        long next = follower(leader).nextIndex();
        assertTrue(next <= boundary);

        // After two acknowledgements c loses chunk one. It asks for it again when it sees chunk two.
        int[] order = {0, 1, 2, 1, 2};
        for (int sent = 0; sent < order.length; sent++) {
            int chunk = order[sent];
            assertEquals(sent + 1, held.snapshots.size(), "one request at a time");
            var request = held.snapshots.get(sent).request();
            assertEquals(serverIdOf("c"), request.getTargetServerId());
            assertEquals(boundary, request.getLastIncludedIndex());
            assertEquals(3, request.getTotalChunks());
            assertEquals(chunk, request.getChunkIndex());
            assertEquals(chunk == 2, request.getDone());
            int offset = chunk * RaftNode.SNAPSHOT_CHUNK_SIZE;
            int length = Math.min(RaftNode.SNAPSHOT_CHUNK_SIZE, published.length - offset);
            assertEquals(ByteString.copyFrom(published, offset, length), request.getData());
            assertTrue(await(leader.isSendingSnapshotTo("c")));
            assertProgress(leader, 0, next);

            if (sent == 2) answerChunk(leader, held, false, 1);
            else answerChunk(leader, held, true, chunk + 1);
        }

        assertEquals(order.length, held.snapshots.size());
        assertFalse(await(leader.isSendingSnapshotTo("c")));
        assertProgress(leader, boundary, boundary + 1);
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 3})
    void anInvalidRetryIndexEndsTheTransferAndTheNextHeartbeatStartsAtZero(int retry) throws Exception {
        HeldRaftTransportFixture held = new HeldRaftTransportFixture();
        RaftNode leader = leaderSendingCASnapshot(held, new TestRaftStorageFixture(), LARGE_VALUE_SIZE);
        long next = follower(leader).nextIndex();
        var first = held.snapshots.getFirst().request();
        assertEquals(3, first.getTotalChunks());
        assertEquals(0, first.getChunkIndex());
        answerChunk(leader, held, true, 1);
        assertEquals(1, held.snapshots.getLast().request().getChunkIndex());
        assertProgress(leader, 0, next);
        answerChunk(leader, held, false, retry);

        assertFalse(await(leader.isSendingSnapshotTo("c")));
        assertEquals(2, held.snapshots.size(), "an invalid index must not trigger an immediate resend");
        assertProgress(leader, 0, next);
        cluster.timers(leader).firePeriodic(ManualRaftClusterFixture.HEARTBEAT_MS);
        awaitTrue(() -> held.snapshots.size() == 3, "a later heartbeat starts a fresh transfer");
        assertEquals(first, held.snapshots.getLast().request());
        assertProgress(leader, 0, next);
    }

    @RepeatedTest(3)
    void anInterruptionAfterTheFirstChunkRestartsFromZeroAfterBackoff() throws Exception {
        HeldRaftTransportFixture held = new HeldRaftTransportFixture();
        RaftNode leader = leaderSendingCASnapshot(held, new TestRaftStorageFixture(), LARGE_VALUE_SIZE);
        long next = follower(leader).nextIndex();
        var first = held.snapshots.getFirst().request();
        assertEquals(0, first.getChunkIndex());
        answerChunk(leader, held, true, 1);
        var interrupted = held.snapshots.getLast();
        assertEquals(1, interrupted.request().getChunkIndex());
        IntentionalErrorsHelper.expect(IntentionalErrorFixture.RAFT_SNAPSHOT_TRANSFER_INTERRUPTED, 1);
        assertTrue(interrupted.response().completeExceptionally(new IOException("UNAVAILABLE: io exception")));
        barrier(leader);

        assertFalse(await(leader.isSendingSnapshotTo("c")));
        assertProgress(leader, 0, next);
        cluster.timers(leader).advanceTime(249);
        cluster.timers(leader).firePeriodic(ManualRaftClusterFixture.HEARTBEAT_MS);
        barrier(leader);
        assertFalse(await(leader.isSendingSnapshotTo("c")), "the first retry delay is 250 ms");
        assertEquals(2, held.snapshots.size());
        cluster.timers(leader).advanceTime(1);
        cluster.timers(leader).firePeriodic(ManualRaftClusterFixture.HEARTBEAT_MS);
        awaitTrue(() -> held.snapshots.size() == 3, "the retry delay has elapsed");
        assertEquals(first, held.snapshots.getLast().request());
        assertProgress(leader, 0, next);
    }

    private static RaftMembership.Member follower(RaftNode leader) throws Exception {
        return await(leader.membership()).servers().stream()
                .filter(member -> member.name().equals("c")).findFirst().orElseThrow();
    }

    private static void assertProgress(RaftNode leader, long match, long next) throws Exception {
        RaftMembership.Member peer = follower(leader);
        assertEquals(match, peer.matchIndex());
        assertEquals(next, peer.nextIndex());
        assertEquals(leader.getSnapshotLastIndex(), leader.getCommitIndex(), "only the compacted log is committed");
    }

    private static void answerChunk(RaftNode leader, HeldRaftTransportFixture held, boolean success, int next)
            throws Exception {
        var sent = held.snapshots.getLast();
        assertTrue(sent.response().complete(InstallSnapshotResponse.newBuilder()
                .setTerm(sent.request().getTerm()).setFollowerServerId(serverIdOf("c"))
                .setSuccess(success).setNextChunkIndex(next).build()));
        barrier(leader);
    }

    /** Returns a leader of a, b and c that has compacted its log and is sending c, which never answered, a snapshot. */
    private RaftNode leaderSendingCASnapshot(HeldRaftTransportFixture held) throws Exception {
        return leaderSendingCASnapshot(held, new TestRaftStorageFixture(), 1);
    }

    private RaftNode leaderSendingCASnapshot(HeldRaftTransportFixture held, TestRaftStorageFixture storage,
                                            int valueSize) throws Exception {
        storage.open(null).get(10, TimeUnit.SECONDS);
        RaftNode leader = cluster.add(cluster.builder("a", MEMBERS, held, new QraftStateStore(),
                        RaftNodeMode.durable(storage, storage))
                .snapshotEnabled(true).snapshotThreshold(3).snapshotCheckInterval(300));
        await(leader.start());
        cluster.timers(leader).fireElectionTimeout();
        awaitTrue(() -> held.votes.size() == 2, "the candidate asks both other voters");
        held.vote("b").complete(VoteResponse.newBuilder()
                .setTerm(1).setVoteGranted(true).setVoterServerId(serverIdOf("b")).build());
        awaitTrue(() -> leader.getState() == RaftNode.State.LEADER, "a leads with b's vote");
        awaitTrue(() -> leader.getLastLogIndex() == 2, "leadership no-op appended");
        for (int i = 0; i < 4; i++) {
            long index = leader.getLastLogIndex() + 1;
            CompletableFuture<?> write = leader.submitCommand(
                    RaftTestCommandsHelper.put("k" + i, String.valueOf(i).repeat(valueSize)));
            awaitTrue(() -> held.appendCarrying(index, "b") != null, "the entry is sent to b");
            held.appendCarrying(index, "b").complete(ack(1, index, serverIdOf("b")));
            await(write);
        }
        cluster.timers(leader).firePeriodic(300);
        awaitTrue(() -> leader.getSnapshotLastIndex() >= 3, "the leader compacts its log");
        // c never answered, so its next index is behind the snapshot and a heartbeat sends it the snapshot.
        cluster.timers(leader).firePeriodic(ManualRaftClusterFixture.HEARTBEAT_MS);
        awaitTrue(() -> !held.snapshots.isEmpty(), "the leader sends c its snapshot");
        return leader;
    }

    @Test
    void aServerThatIsNotAVoterInAnyConfigurationNeverCampaigns() throws Exception {
        HeldRaftTransportFixture unconfiguredTransport = new HeldRaftTransportFixture();
        RaftNode unconfigured = cluster.add(cluster.unconfiguredBuilder("d", Set.of("d", "e", "f"),
                unconfiguredTransport, new QraftStateStore(), RaftNodeMode.volatileMode()));
        await(unconfigured.start());

        cluster.timers(unconfigured).fireElectionTimeout();
        await(unconfigured.handleVoteRequest(VoteRequest.newBuilder()
                .setTerm(0).setCandidateId("probe").setCandidateServerId("probe").build()));

        assertEquals(RaftNode.State.FOLLOWER, unconfigured.getState());
        assertEquals(0, unconfigured.getCurrentTerm());
        assertEquals(List.of(), unconfiguredTransport.votes, "no vote was requested");
    }

    @Test
    void aServerThatDoesNotCampaignForgetsALeaderThatHasGoneSilent() throws Exception {
        HeldRaftTransportFixture unconfiguredTransport = new HeldRaftTransportFixture();
        RaftNode unconfigured = cluster.add(cluster.unconfiguredBuilder("d", Set.of("d", "e", "f"),
                unconfiguredTransport, new QraftStateStore(), RaftNodeMode.volatileMode()));
        await(unconfigured.start());
        await(unconfigured.handleAppendEntriesRequest(AppendEntriesRequest.newBuilder()
                .setTerm(1).setLeaderId("e").setLeaderServerId(serverIdOf("e")).build()));
        assertTrue(await(unconfigured.status()).knowsLeader(), "a heartbeat tells the server who leads");

        cluster.timers(unconfigured).fireElectionTimeout();
        await(unconfigured.handleVoteRequest(VoteRequest.newBuilder()
                .setTerm(0).setCandidateId("probe").setCandidateServerId("probe").build()));

        RaftStatus status = await(unconfigured.status());
        assertEquals(RaftNode.State.FOLLOWER, status.state());
        assertEquals(1, status.term(), "it does not campaign");
        assertEquals(List.of(), unconfiguredTransport.votes, "no vote was requested");
        assertFalse(status.knowsLeader(),
                "a leader that has been silent for an election timeout is not known any more, so the server is unready");
        assertNull(unconfigured.getLeaderId());

        await(unconfigured.handleAppendEntriesRequest(AppendEntriesRequest.newBuilder()
                .setTerm(1).setLeaderId("e").setLeaderServerId(serverIdOf("e")).build()));
        assertTrue(await(unconfigured.status()).knowsLeader(), "the next heartbeat makes the leader known again");
    }

    private void elect() throws Exception {
        cluster.timers(node).fireElectionTimeout();
        awaitTrue(() -> transport.votes.size() == 2, "the candidate asks both other voters");
        transport.vote("b").complete(VoteResponse.newBuilder()
                .setTerm(1).setVoteGranted(true).setVoterServerId(serverIdOf("b")).build());
        awaitTrue(() -> node.getState() == RaftNode.State.LEADER, "a leads with b's vote");
        barrier();
        awaitTrue(() -> node.getLastLogIndex() == 2, "leadership no-op appended before client writes");
    }

    private static AppendEntriesResponse ack(long term, long matchIndex, String followerServerId) {
        return AppendEntriesResponse.newBuilder()
                .setTerm(term).setSuccess(true).setMatchIndex(matchIndex).setFollowerServerId(followerServerId).build();
    }

    /** Returns once every transition the node had queued has been applied. */
    private void barrier() throws Exception {
        barrier(node);
    }

    private static void barrier(RaftNode raftNode) throws Exception {
        await(raftNode.handleVoteRequest(VoteRequest.newBuilder()
                .setTerm(0).setCandidateId("probe").setCandidateServerId("probe").build()));
    }

    /** Bounds a wait for the state loop; the bound only diagnoses a hang. */
    private static void awaitTrue(BooleanSupplier condition, String description) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(5);
        assertTrue(condition.getAsBoolean(), description);
    }

}
