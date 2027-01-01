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

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.mars.qraft.raft.LinearHistoryHelper.Outcome;
import dev.mars.qraft.raft.LinearHistoryHelper.Request;
import dev.mars.qraft.raft.LinearHistoryHelper.View;
import dev.mars.qraft.server.http.HttpApiServer;
import dev.mars.qraft.testing.fault.IntentionalErrorsHelper;

import dev.mars.qraft.raft.grpc.HeartbeatRequest;
import dev.mars.qraft.raft.grpc.HeartbeatResponse;
import dev.mars.qraft.raft.grpc.JoinRequest;
import dev.mars.qraft.raft.grpc.MembershipResponse;
import dev.mars.qraft.raft.grpc.PreVoteRequest;
import dev.mars.qraft.raft.grpc.PreVoteResponse;
import dev.mars.qraft.raft.grpc.RemoveServerRequest;
import dev.mars.qraft.common.async.RaftExecutorsFixture;
import dev.mars.qraft.state.ProtobufRaftCommandCodec;
import dev.mars.qraft.state.QraftStateStore;
import dev.mars.qraft.testing.RaftTestCommandsHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.slf4j.LoggerFactory;

import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests Raft over real gRPC: {@link GrpcRaftServer} and {@link GrpcRaftTransport} carrying elections,
 * heartbeats, and replication between {@link RaftNode}s.
 *
 * <p>Every server listens on port 0 and peers learn the port it bound before any node starts, so no test
 * races another process for a port. Elections happen only when a test fires a chosen node's timeout
 * through {@link ManualRaftTimersHelper}, so who leads, and in which term, is decided by the test.
 *
 * <p>An RPC to a stopped member fails asynchronously. A test that stops a member, or adds one that is not
 * there, declares that member's unreachable error and waits for it before it ends.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @version 2.0
 * @since 2026-01-08
 */
@Execution(ExecutionMode.SAME_THREAD)
class GrpcRaftIntegrationTest {
    private static final long HEARTBEAT_MS = 200;
    private static final String OPERATOR_TOKEN = "operator-secret";

    private RaftExecutorsFixture runtime;
    private final java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong();
    private final Map<String, String> addresses = new ConcurrentHashMap<>();
    private final List<Member> members = new ArrayList<>();
    /** The configuration the members bootstrap with, at the addresses their servers bound. */
    private RaftConfiguration configuration;

    private record Member(String id, RaftNode node, GrpcRaftServer server, ManualRaftTimersHelper timers,
                          QraftStateStore state, GrpcRaftTransport transport) {
        void stop() throws Exception {
            server.stop().get(10, TimeUnit.SECONDS);
            node.stop().get(10, TimeUnit.SECONDS);
        }
    }

    @BeforeEach
    void setUp() {
        runtime = RaftExecutorsFixture.create();
    }

    @AfterEach
    void tearDown() throws Exception {
        Exception failure = null;
        for (Member member : members) {
            try {
                member.stop();
            } catch (Exception error) {
                if (failure == null) failure = error;
                else failure.addSuppressed(error);
            }
        }
        runtime.close().get(10, TimeUnit.SECONDS);
        if (failure != null) throw failure;
    }

    @Test
    void aCandidateIsElectedOverGrpcAndEveryPeerFollowsIt() throws Exception {
        List<Member> cluster = startCluster("node1", "node2", "node3");

        Member leader = elect(cluster.get(0));

        assertEquals(1, leader.node().getCurrentTerm());
        for (Member follower : cluster.subList(1, 3)) {
            awaitTrue(() -> "node1".equals(follower.node().getLeaderId()), follower.id() + " follows node1");
            assertEquals(RaftNode.State.FOLLOWER, follower.node().getState());
            assertEquals(1, follower.node().getCurrentTerm());
        }
    }

    @Test
    void aCommandCommittedOverGrpcIsAppliedByEveryMember() throws Exception {
        List<Member> cluster = startCluster("node1", "node2", "node3");
        Member leader = elect(cluster.get(0));

        RaftCommandResult<?> result = submit(leader, "replicated", "over-grpc");

        assertInstanceOf(RaftCommandResult.Success.class, result);
        leader.timers().firePeriodic(HEARTBEAT_MS); // carries the leader's commit index to the followers
        for (Member member : cluster) {
            awaitTrue(() -> "over-grpc".equals(RaftTestCommandsHelper.valueOf(member.state(), "replicated")),
                    member.id() + " applies the committed command");
        }
    }

    @Test
    void aWriteWaitsForOneReplyAndALateReplyCannotUndoTheNextWrite() throws Exception {
        List<Member> voters = startCluster("node1", "node2", "node3");
        Member leader = elect(voters.getFirst());
        Member second = voters.get(1);
        Member third = voters.get(2);
        try (HttpClient http = HttpClient.newHttpClient();
             var api = new HttpApiServer(0, leader.node(), leader.state());
             var left = new GrpcLinkFixture(second.server().port());
             var right = new GrpcLinkFixture(third.server().port())) {
            api.start().get(5, TimeUnit.SECONDS);
            leader.transport().useAddresses(Map.of(second.id(), "127.0.0.1:" + left.port(),
                    third.id(), "127.0.0.1:" + right.port()));
            var history = new HttpHistoryFixture(http, false);
            assertEquals(Outcome.APPLIED, history.call(api, Request.cas(0, "baseline")).outcome());
            View before = history.observe(api);
            awaitApplied(voters, leader, before);
            assertEquals(1, left.connectionsAccepted());
            assertEquals(1, right.connectionsAccepted());
            long committed = leader.node().getCommitIndex();

            left.holdReplies();
            right.holdReplies();
            var write = history.send(api, Request.cas(before.version(), "one-reply"));
            awaitTrue(() -> second.node().getLastLogIndex() > committed && third.node().getLastLogIndex() > committed,
                    "both followers receive the entry while their replies are held");
            left.awaitHeldReply();
            right.awaitHeldReply();
            // A connection originating at the follower is independent of the stalled reply path.
            HeartbeatResponse reverse = third.transport().sendHeartbeat(leader.id(), HeartbeatRequest.newBuilder()
                    .setLeaderId(third.id()).setTerm(leader.node().getCurrentTerm())
                    .setLeaderServerId(ManualRaftClusterFixture.serverIdOf(third.id()))
                    .setTargetServerId(ManualRaftClusterFixture.serverIdOf(leader.id())).build())
                    .get(5, TimeUnit.SECONDS);
            assertEquals(ManualRaftClusterFixture.serverIdOf(leader.id()), reverse.getFollowerServerId());
            assertFalse(reverse.getAccepted(), "the leader is reachable and has not stepped down");
            assertFalse(write.isDone());
            assertEquals(committed, leader.node().getCommitIndex());

            left.releaseReplies();
            assertEquals(Outcome.APPLIED, write.get(5, TimeUnit.SECONDS).outcome());
            View first = history.observe(api);
            assertEquals("one-reply", first.value());
            assertEquals(Outcome.APPLIED, history.call(api, Request.cas(first.version(), "newer")).outcome());
            View latest = history.observe(api);
            assertEquals("newer", latest.value());
            right.releaseReplies();
            awaitApplied(voters, leader, latest);
            assertEquals(Outcome.REFUSED, history.call(api, Request.cas(first.version(), "retry")).outcome());
            assertEquals(latest, history.observe(api));
            history.verify();
            leader.transport().useAddresses(addresses);
        }
    }

    private static void awaitApplied(List<Member> voters, Member leader, View view) throws InterruptedException {
        awaitTrue(() -> {
            if (voters.stream().allMatch(voter -> voter.node().getLastApplied() >= view.version()
                    && view.value().equals(RaftTestCommandsHelper.valueOf(voter.state(), "history")))) return true;
            leader.timers().firePeriodic(HEARTBEAT_MS);
            return false;
        }, "each voter applies " + view);
    }

    @Test
    void aMajorityKeepsCommittingAfterAFollowerStops() throws Exception {
        IntentionalErrorsHelper.expect(dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_PEER_UNREACHABLE,
                "node3");
        List<Member> cluster = startCluster("node1", "node2", "node3");
        Member leader = elect(cluster.get(0));
        try (RaftNodeLogFixture log = new RaftNodeLogFixture()) {
            cluster.get(2).stop();
            members.remove(cluster.get(2));

            RaftCommandResult<?> result = submit(leader, "after-stop", "two-of-three");

            assertInstanceOf(RaftCommandResult.Success.class, result, "two of three members are a majority");
            leader.timers().firePeriodic(HEARTBEAT_MS);
            awaitTrue(() -> "two-of-three".equals(RaftTestCommandsHelper.valueOf(cluster.get(1).state(), "after-stop")),
                    "the remaining follower applies it");
            awaitError(log, leader, "Raft peer node3 became unreachable during AppendEntries");
        }
    }

    @Test
    void aNewElectionAfterTheLeaderStopsAdvancesTheTerm() throws Exception {
        IntentionalErrorsHelper.expect(dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_PEER_UNREACHABLE,
                "node1");
        List<Member> cluster = startCluster("node1", "node2", "node3");
        Member first = elect(cluster.get(0));
        submit(first, "before", "failover");
        try (RaftNodeLogFixture log = new RaftNodeLogFixture()) {
            first.stop();
            members.remove(first);

            Member second = elect(cluster.get(1));

            assertEquals(2, second.node().getCurrentTerm(), "a new leader is elected in a later term");
            Member follower = cluster.get(2);
            awaitTrue(() -> "node2".equals(follower.node().getLeaderId()) && follower.node().getCurrentTerm() == 2,
                    "node3 follows the new leader in its term");
            // node2 held the entry but never heard it was committed; as leader it commits it together with the
            // no-op of its own term (Raft section 5.4.2), once node3 acknowledges.
            awaitTrue(() -> "failover".equals(RaftTestCommandsHelper.valueOf(second.state(), "before")),
                    "a committed entry survives the change of leader");
            // The failed vote request is logged by the transport's callback whatever node2 has become by then,
            // so the test must not end before it: it would otherwise be logged during a later test.
            awaitError(log, second, "Failed to retrieve vote from node1");
        }
    }

    @Test
    void simultaneousCandidaciesElectExactlyOneLeaderInTheirTerm() throws Exception {
        List<Member> cluster = startCluster("node1", "node2", "node3");
        Map<Long, Set<String>> leadersByTerm = recordLeaders(cluster);

        cluster.get(0).timers().fireElectionTimeout();
        cluster.get(1).timers().fireElectionTimeout();

        // node3 grants its single term-1 vote to whichever request arrives first, so exactly one candidate
        // reaches a majority. The other learns of it from the winner's first heartbeat and steps down.
        awaitTrue(() -> cluster.stream().filter(member -> member.node().isLeader()).count() == 1
                        && cluster.stream().allMatch(member -> member.node().getLeaderId() != null),
                "one leader emerges and every member knows it");
        String leaderId = cluster.stream().filter(member -> member.node().isLeader()).findFirst().orElseThrow().id();
        for (Member member : cluster) {
            assertEquals(leaderId, member.node().getLeaderId());
        }
        leadersByTerm.forEach((term, leaders) -> assertEquals(1, leaders.size(), "term " + term + ": " + leaders));
    }

    @Test
    void aMemberStartedLaterCatchesUpWithTheLeader() throws Exception {
        List<Member> cluster = buildCluster("node1", "node2", "node3");
        start(cluster.get(0));
        start(cluster.get(1));
        Member leader = elect(cluster.get(0));
        submit(leader, "early", "before-node3");

        start(cluster.get(2));
        leader.timers().firePeriodic(HEARTBEAT_MS);

        Member late = cluster.get(2);
        awaitTrue(() -> "before-node3".equals(RaftTestCommandsHelper.valueOf(late.state(), "early")),
                "the late member receives and applies the entries it missed");
        assertEquals("node1", late.node().getLeaderId());
    }

    @Test
    void aConfiguredServerIsReachedAtItsConfiguredAddressAlone() throws Exception {
        List<Member> cluster = buildCluster("node1", "node2", "node3");
        // No transport lists node3 any more: only the configuration gives its address.
        addresses.remove("node3");
        for (Member member : cluster) start(member);
        Member leader = elect(cluster.get(0));

        submit(leader, "k", "reached");
        leader.timers().firePeriodic(HEARTBEAT_MS);

        awaitTrue(() -> "reached".equals(RaftTestCommandsHelper.valueOf(cluster.get(2).state(), "k")),
                "node3 is replicated to at its configured address");
    }

    @Test
    void aJoinSentToAFollowerIsForwardedOverGrpcToTheLeader() throws Exception {
        IntentionalErrorsHelper.expect(dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_PEER_UNREACHABLE,
                "node4");
        List<Member> cluster = startCluster("node1", "node2", "node3");
        Member leader = elect(cluster.get(0));
        submit(leader, "k", "v");
        leader.timers().firePeriodic(HEARTBEAT_MS);
        awaitTrue(() -> "node1".equals(cluster.get(1).node().getLeaderId()), "node2 knows the leader");

        try (RaftNodeLogFixture log = new RaftNodeLogFixture()) {
            MembershipResponse answer = cluster.get(2).transport().join("node2", JoinRequest.newBuilder()
                    .setServerId("joining-id").setName("node4").setAddress("localhost:1").build())
                    .get(15, TimeUnit.SECONDS);

            assertEquals(MembershipResponse.Status.JOINED, answer.getStatus(), answer.getMessage());
            assertEquals(new RaftConfiguration.Server("joining-id", "node4", "localhost:1", false),
                    leader.node().getConfiguration().orElseThrow().server("joining-id").orElseThrow());

            // Joining commits before the unreachable learner's asynchronous RPC necessarily fails.
            // Complete that deliberate fault before teardown, keeping the required error declaration.
            awaitError(log, leader, "Raft peer node4 became unreachable during AppendEntries");
        }
    }

    @Test
    void aRemovalSentToAFollowerIsForwardedWithItsTokenToTheLeader() throws Exception {
        List<Member> cluster = startCluster("node1", "node2", "node3");
        Member leader = elect(cluster.get(0));
        submit(leader, "k", "v");
        leader.timers().firePeriodic(HEARTBEAT_MS);
        awaitTrue(() -> "node1".equals(cluster.get(1).node().getLeaderId()), "node2 knows the leader");

        MembershipResponse answer = cluster.get(2).transport().removeServer("node2", RemoveServerRequest.newBuilder()
                .setName("node3").setToken(OPERATOR_TOKEN).build())
                .get(15, TimeUnit.SECONDS);

        assertEquals(MembershipResponse.Status.REMOVED, answer.getStatus(), answer.getMessage());
        assertTrue(leader.node().getConfiguration().orElseThrow().serverNamed("node3").isEmpty());
    }

    @Test
    void aPreVoteIsAnsweredOverGrpcByTheServerAskedAndChangesNothingThere() throws Exception {
        List<Member> cluster = startCluster("node1", "node2", "node3");
        Member candidate = cluster.get(0);
        Member peer = cluster.get(1);
        long termBefore = peer.node().getCurrentTerm();

        PreVoteResponse answer = candidate.transport().sendPreVote("node2", PreVoteRequest.newBuilder()
                .setTerm(termBefore + 1).setCandidateId("node1")
                .setCandidateServerId(ManualRaftClusterFixture.serverIdOf("node1"))
                .setLastLogIndex(1).setLastLogTerm(0).build()).get(10, TimeUnit.SECONDS);

        assertEquals(ManualRaftClusterFixture.serverIdOf("node2"), answer.getVoterServerId(),
                "the answer comes from the server that was asked");
        assertEquals(termBefore, answer.getTerm(), "and carries that server's own term");
        assertEquals(termBefore, peer.node().getCurrentTerm(), "asking it adopted nothing");
        assertEquals(RaftNode.State.FOLLOWER, peer.node().getState());
    }

    @Test
    void aHeartbeatIsAnsweredOverGrpcByTheServerAskedAndChangesNothingThere() throws Exception {
        List<Member> cluster = startCluster("node1", "node2", "node3");
        Member sender = cluster.get(0);
        Member peer = cluster.get(1);
        long termBefore = peer.node().getCurrentTerm();

        HeartbeatResponse answer = sender.transport().sendHeartbeat("node2", HeartbeatRequest.newBuilder()
                .setTerm(termBefore + 1).setLeaderId("node1")
                .setLeaderServerId(ManualRaftClusterFixture.serverIdOf("node1"))
                .setTargetServerId(ManualRaftClusterFixture.serverIdOf("node2")).build()).get(10, TimeUnit.SECONDS);

        assertEquals(ManualRaftClusterFixture.serverIdOf("node2"), answer.getFollowerServerId(),
                "the answer comes from the server that was asked");
        assertEquals(termBefore, answer.getTerm(), "and carries that server's own term");
        assertFalse(answer.getAccepted(), "a server that follows no leader in that term does not accept it");
        assertEquals(termBefore, peer.node().getCurrentTerm(), "a heartbeat adopts no term");
        assertEquals(RaftNode.State.FOLLOWER, peer.node().getState());
        assertNull(peer.node().getLeaderId(), "and makes no leader known");
    }

    @Test
    void aSoleMemberElectsItself() throws Exception {
        Member solo = startCluster("solo").getFirst();

        elect(solo);

        assertEquals(1, solo.node().getCurrentTerm());
        assertInstanceOf(RaftCommandResult.Success.class, submit(solo, "solo", "committed-alone"));
    }

    // ---------------------------------------------------------------------------------------------------

    private List<Member> startCluster(String... ids) throws Exception {
        List<Member> cluster = buildCluster(ids);
        for (Member member : cluster) start(member);
        return cluster;
    }

    /**
     * Builds each member with its gRPC server listening on port 0, then records the port every server bound
     * as that member's address. Transports read the shared address map when they dial, so every address is
     * real before any node starts. The members bootstrap as they start, as a new cluster does, with a
     * configuration of those real addresses: a transport dials a configured server at its configured address.
     */
    private List<Member> buildCluster(String... ids) throws Exception {
        Set<String> memberIds = Set.of(ids);
        List<Member> cluster = new ArrayList<>();
        for (String id : ids) {
            GrpcRaftTransport transport = new GrpcRaftTransport(runtime.stateLoop(), id, addresses);
            ManualRaftTimersHelper timers = new ManualRaftTimersHelper(runtime, clock);
            QraftStateStore state = new QraftStateStore();
            RaftNode node = RaftNode.builder().stateLoop(runtime.stateLoop()).blockingTasks(runtime.blockingTasks()).nodeId(id).clusterNodes(memberIds)
                    .serverId(ManualRaftClusterFixture.serverIdOf(id))
                    .transport(transport).stateMachine(state).commandCodec(new ProtobufRaftCommandCodec())
                    .mode(RaftNodeMode.volatileMode()).snapshotEnabled(false)
                    .electionTimeout(1_000).heartbeatInterval(HEARTBEAT_MS).timerScheduler(timers)
                    .build();
            GrpcRaftServer server = new GrpcRaftServer(runtime.blockingTasks(), 0, node,
                    new MembershipService(node, transport, OPERATOR_TOKEN));
            server.start().get(10, TimeUnit.SECONDS);
            addresses.put(id, "localhost:" + server.port());
            Member member = new Member(id, node, server, timers, state, transport);
            cluster.add(member);
            members.add(member);
        }
        configuration = new RaftConfiguration(cluster.stream().map(member -> new RaftConfiguration.Server(
                ManualRaftClusterFixture.serverIdOf(member.id()), member.id(), addresses.get(member.id()), true)).toList());
        return cluster;
    }

    /** Starts the member and bootstraps it; a sole member bootstraps itself as it starts. */
    private void start(Member member) throws Exception {
        member.node().start().get(10, TimeUnit.SECONDS);
        if (member.node().getConfiguration().isEmpty()) {
            member.node().bootstrap(configuration)
                    .get(10, TimeUnit.SECONDS);
        }
    }

    private static Member elect(Member candidate) throws Exception {
        candidate.timers().fireElectionTimeout();
        candidate.node().awaitState(RaftNode.State.LEADER, 10_000)
                .get(15, TimeUnit.SECONDS);
        return candidate;
    }

    private static RaftCommandResult<?> submit(Member leader, String key, String value) throws Exception {
        return leader.node().submitCommand(RaftTestCommandsHelper.put(key, value))
                .get(10, TimeUnit.SECONDS);
    }

    private static Map<Long, Set<String>> recordLeaders(List<Member> cluster) {
        Map<Long, Set<String>> leadersByTerm = new ConcurrentHashMap<>();
        for (Member member : cluster) {
            member.node().addStateChangeListener(state -> {
                if (state == RaftNode.State.LEADER) {
                    leadersByTerm.computeIfAbsent(member.node().getCurrentTerm(),
                            term -> ConcurrentHashMap.newKeySet()).add(member.id());
                }
            });
        }
        return leadersByTerm;
    }

    /** Bounds a wait for gRPC round trips; the bound only diagnoses a hang. */
    private static void awaitTrue(BooleanSupplier condition, String description) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(5);
        assertTrue(condition.getAsBoolean(), description);
    }

    /**
     * Waits until a node has logged the ERROR {@code message}, which is the unreachable-peer error the test
     * declares, sending {@code leader}'s heartbeats meanwhile. An RPC to a member that is stopped or was never
     * there fails asynchronously, and the assertions before this call can all hold before it does. Without the
     * wait, teardown could stop the leader first, and the declared error would never be logged.
     */
    private static void awaitError(RaftNodeLogFixture log, Member leader, String message)
            throws InterruptedException {
        awaitTrue(() -> {
            leader.timers().firePeriodic(HEARTBEAT_MS);
            return log.sawError(message);
        }, "a node logs the error \"" + message + "\"");
    }

    /**
     * Test log fixture that records what {@link RaftNode} logs while it is open. A test opens it before it stops
     * a member, so the failure that follows cannot be missed, and passes it to {@link #awaitError}.
     */
    private static final class RaftNodeLogFixture implements AutoCloseable {
        private final Logger logger = (Logger) LoggerFactory.getLogger(RaftNode.class);
        private final ListAppender<ILoggingEvent> events = new ListAppender<>();

        RaftNodeLogFixture() {
            events.list = new CopyOnWriteArrayList<>();
            events.start();
            logger.addAppender(events);
        }

        /** Whether a node has logged exactly {@code message} at ERROR since this fixture was opened. */
        boolean sawError(String message) {
            return events.list.stream().anyMatch(event -> event.getLevel() == Level.ERROR
                    && event.getFormattedMessage().equals(message));
        }

        @Override
        public void close() {
            logger.detachAppender(events);
            events.stop();
        }
    }
}
