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

import dev.mars.qraft.testing.fault.IntentionalErrorsHelper;

import dev.mars.qraft.common.async.RaftExecutorsFixture;
import dev.mars.qraft.raft.grpc.HeartbeatRequest;
import dev.mars.qraft.raft.grpc.HeartbeatResponse;
import dev.mars.qraft.state.QraftStateStore;
import dev.mars.qraft.testing.RaftTestCommandsHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static dev.mars.qraft.raft.ManualRaftClusterFixture.await;
import static dev.mars.qraft.raft.ManualRaftClusterFixture.startAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests Raft over the in-memory network's faults: a partition, reordering, bandwidth throttling, and crashed,
 * slow and flaky nodes. Each fault leaves the cluster with one leader that every member follows, and
 * combined chaos never elects two leaders in one term.
 *
 * <p>Elections and heartbeats fire only when a test fires them through {@link ManualRaftClusterFixture}, so each
 * scenario decides who stands for election; the network's faults are seeded, so a run repeats.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @version 3.0
 * @since 2026-01-20
 */
class EnhancedInMemoryTransportTest {
    private RaftExecutorsFixture runtime;
    private ManualRaftClusterFixture cluster;
    private final Map<String, RaftNode> nodes = new LinkedHashMap<>();
    private final Map<String, InMemoryTransportSimulatorFixture> transports = new LinkedHashMap<>();
    private final Map<String, QraftStateStore> stores = new LinkedHashMap<>();

    @BeforeEach
    void setUp() {
        runtime = RaftExecutorsFixture.create();
        cluster = new ManualRaftClusterFixture(runtime);
        InMemoryTransportSimulatorFixture.clearAllTransports();
    }

    @AfterEach
    void tearDown() throws Exception {
        InMemoryTransportSimulatorFixture.healPartitions();
        try {
            cluster.close();
        } finally {
            runtime.close().get(10, TimeUnit.SECONDS);
            InMemoryTransportSimulatorFixture.clearAllTransports();
        }
    }

    @Test
    void aPartitionedLeaderIsReplacedAndFollowsTheNewLeaderOnceThePartitionHeals() throws Exception {
        IntentionalErrorsHelper.expect(dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_PEER_UNREACHABLE);
        build("node1", "node2", "node3");
        startAll(nodes.values().toArray(RaftNode[]::new));
        electAndFollow("node1");

        InMemoryTransportSimulatorFixture.createPartition(Set.of("node1"), Set.of("node2", "node3"));
        cluster.elect(node("node2"));
        assertEquals(2, node("node2").getCurrentTerm());

        InMemoryTransportSimulatorFixture.healPartitions();
        cluster.heartbeatUntil(node("node2"), () -> everyoneFollows("node2"), "node1 follows node2 once healed");
        assertEquals(List.of("node2"), leaders());
    }

    @Test
    void aHeartbeatCrossesTheNetworkToTheNodeItNamesAndIsAcceptedByAFollowerOfTheSender() throws Exception {
        build("node1", "node2");
        startAll(nodes.values().toArray(RaftNode[]::new));
        electAndFollow("node1");

        HeartbeatResponse answer = await(transports.get("node1").sendHeartbeat("node2", heartbeatFromNode1To("node2")));

        assertTrue(answer.getAccepted(), answer.toString());
        assertEquals(ManualRaftClusterFixture.serverIdOf("node2"), answer.getFollowerServerId());
    }

    @Test
    void aPartitionStopsHeartbeatsAsItStopsEveryOtherRequest() throws Exception {
        build("node1", "node2");
        startAll(nodes.values().toArray(RaftNode[]::new));
        electAndFollow("node1");
        InMemoryTransportSimulatorFixture.createPartition(Set.of("node1"), Set.of("node2"));

        Throwable failure = transports.get("node1").sendHeartbeat("node2", heartbeatFromNode1To("node2"))
                .handle((ignored, error) -> error).get(10, TimeUnit.SECONDS);

        assertEquals("Network partition", failure == null ? null : failure.getMessage());
    }

    private HeartbeatRequest heartbeatFromNode1To(String target) {
        return HeartbeatRequest.newBuilder().setTerm(node("node1").getCurrentTerm()).setLeaderId("node1")
                .setLeaderServerId(ManualRaftClusterFixture.serverIdOf("node1"))
                .setTargetServerId(ManualRaftClusterFixture.serverIdOf(target)).build();
    }

    @Test
    void reorderedMessagesStillElectOneLeaderAndReplicateInOrder() throws Exception {
        build("leader", "follower");
        for (InMemoryTransportSimulatorFixture transport : transports.values()) transport.setReorderingConfig(true, 0.3, 50);
        startAll(nodes.values().toArray(RaftNode[]::new));

        electAndFollow("leader");
        for (int value = 0; value < 5; value++) {
            assertInstanceOf(RaftCommandResult.Success.class, await(node("leader").submitCommand(put("k", "v" + value))));
        }

        cluster.heartbeatUntil(node("leader"),
                () -> "v4".equals(RaftTestCommandsHelper.valueOf(stores.get("follower"), "k")),
                "the follower applies the writes in log order");
        assertEquals("v4", RaftTestCommandsHelper.valueOf(stores.get("leader"), "k"));
        assertEquals(List.of("leader"), leaders());
    }

    @Test
    void aThrottledNetworkStillElectsOneLeader() throws Exception {
        build("node1", "node2");
        for (InMemoryTransportSimulatorFixture transport : transports.values()) transport.setThrottlingConfig(true, 1000);
        startAll(nodes.values().toArray(RaftNode[]::new));

        electAndFollow("node1");

        assertEquals(List.of("node1"), leaders());
    }

    @Test
    void aCrashedLeaderIsReplacedAndFollowsTheNewLeaderOnceRecovered() throws Exception {
        IntentionalErrorsHelper.expect(dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_PEER_UNREACHABLE);
        build("node1", "node2", "node3");
        startAll(nodes.values().toArray(RaftNode[]::new));
        electAndFollow("node1");

        transports.get("node1").setFailureMode(InMemoryTransportSimulatorFixture.FailureMode.CRASH);
        cluster.elect(node("node2"));

        transports.get("node1").recoverFromCrash();
        cluster.heartbeatUntil(node("node2"), () -> everyoneFollows("node2"), "node1 follows node2 once recovered");
        assertEquals(List.of("node2"), leaders());
    }

    @Test
    void aSlowNodeIsStillElected() throws Exception {
        build("node1", "node2");
        transports.get("node1").setFailureMode(InMemoryTransportSimulatorFixture.FailureMode.SLOW);
        startAll(nodes.values().toArray(RaftNode[]::new));

        electAndFollow("node1");

        assertEquals(List.of("node1"), leaders());
    }

    @Test
    void aFlakyFollowerStillFollowsTheLeader() throws Exception {
        build("node1", "node2", "node3");
        transports.get("node2").setFailureMode(InMemoryTransportSimulatorFixture.FailureMode.FLAKY);
        startAll(nodes.values().toArray(RaftNode[]::new));

        electAndFollow("node1");

        assertEquals(List.of("node1"), leaders());
    }

    @Test
    void combinedChaosNeverElectsTwoLeadersInOneTermAndALeaderEmergesOnceItClears() throws Exception {
        IntentionalErrorsHelper.expect(dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_PEER_UNREACHABLE);
        build("node1", "node2", "node3");
        for (InMemoryTransportSimulatorFixture transport : transports.values()) {
            transport.setChaosConfig(10, 30, 0.1);
            transport.setReorderingConfig(true, 0.2, 40);
        }
        Map<Long, Set<String>> leadersByTerm = new ConcurrentHashMap<>();
        nodes.values().forEach(node -> node.addStateChangeListener(state -> {
            if (state == RaftNode.State.LEADER) {
                leadersByTerm.computeIfAbsent(node.getCurrentTerm(), term -> ConcurrentHashMap.newKeySet())
                        .add(node.getNodeId());
            }
        }));
        startAll(nodes.values().toArray(RaftNode[]::new));

        // Seeded candidacies while messages are dropped and reordered. Every other round two members stand at
        // once: the second fires before the first's vote request can arrive, so both stand in the same term.
        Random candidacies = new Random(42);
        for (int round = 0; round < 20; round++) {
            List<RaftNode> eligible = new ArrayList<>(nodes.values().stream().filter(node -> !node.isLeader()).toList());
            Collections.shuffle(eligible, candidacies);
            List<RaftNode> standing = eligible.subList(0, Math.min(eligible.size(), round % 2 == 0 ? 1 : 2));
            for (RaftNode candidate : standing) {
                try {
                    cluster.timers(candidate).fireElectionTimeout();
                } catch (IllegalStateException notArmed) {
                    // mid-transition (becoming leader, or between elections): it cannot stand this round
                }
            }
            cluster.settle();
        }
        for (InMemoryTransportSimulatorFixture transport : transports.values()) {
            transport.setChaosConfig(5, 15, 0.0);
            transport.setReorderingConfig(false, 0.0, 0);
        }
        convergeOnTheHighestTerm();

        assertFalse(leadersByTerm.isEmpty());
        leadersByTerm.forEach((term, leaders) ->
                assertEquals(1, leaders.size(), "term " + term + " elected " + leaders));
    }

    // ---------------------------------------------------------------------------------------------------

    private void build(String... ids) {
        Set<String> members = Set.of(ids);
        for (String id : ids) {
            InMemoryTransportSimulatorFixture transport = new InMemoryTransportSimulatorFixture(id);
            QraftStateStore store = new QraftStateStore();
            transports.put(id, transport);
            stores.put(id, store);
            nodes.put(id, cluster.add(cluster.builder(id, members, transport, store, RaftNodeMode.volatileMode())));
        }
    }

    private RaftNode node(String id) {
        return nodes.get(id);
    }

    private void electAndFollow(String leaderId) throws Exception {
        cluster.elect(node(leaderId));
        cluster.heartbeatUntil(node(leaderId), () -> everyoneFollows(leaderId), "every member follows " + leaderId);
    }

    private boolean everyoneFollows(String leaderId) {
        return nodes.values().stream().allMatch(node -> leaderId.equals(node.getLeaderId()));
    }

    private List<String> leaders() {
        return nodes.values().stream().filter(RaftNode::isLeader).map(RaftNode::getNodeId).toList();
    }

    /**
     * Drives the cluster to one leader on a clear network. While a member leads, the leader with the highest
     * term sends a heartbeat: it brings the others to its term, or learns of a higher term and steps down. With
     * no leader, the member whose log is most up to date stands, since only it is sure to be granted votes:
     * every leadership leaves a no-op in its log, so the member with the highest term may hold a log that is
     * behind and could stand for ever without winning. A candidate behind on term learns the term from the
     * refusals and wins when it stands again.
     */
    private void convergeOnTheHighestTerm() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        cluster.settle();
        while (convergedLeader().isEmpty() && System.nanoTime() < deadline) {
            Optional<RaftNode> leader = nodes.values().stream().filter(RaftNode::isLeader)
                    .max(Comparator.comparingLong(RaftNode::getCurrentTerm));
            try {
                if (leader.isPresent()) {
                    cluster.timers(leader.get()).firePeriodic(ManualRaftClusterFixture.HEARTBEAT_MS);
                } else {
                    cluster.timers(nodes.values().stream()
                            .max(Comparator.comparingLong(RaftNode::getLastLogTerm)
                                    .thenComparingLong(RaftNode::getLastLogIndex)
                                    .thenComparingLong(RaftNode::getCurrentTerm))
                            .orElseThrow()).fireElectionTimeout();
                }
            } catch (IllegalStateException roleChanged) {
                cluster.settle();
                continue; // its role changed between the check and the fire
            }
            cluster.settle();
        }
        cluster.settle();
        List<String> leaders = leaders();
        assertEquals(1, leaders.size(), "one leader once the chaos clears: " + leaders);
        assertTrue(everyoneFollows(leaders.getFirst()), "every member follows " + leaders.getFirst());
    }

    /** The sole leader, only when every member currently follows it. */
    private Optional<String> convergedLeader() {
        List<String> leaders = leaders();
        if (leaders.size() != 1) return Optional.empty();
        String leader = leaders.getFirst();
        return everyoneFollows(leader) ? Optional.of(leader) : Optional.empty();
    }

    private static RaftCommand put(String key, String value) {
        return RaftTestCommandsHelper.put(key, value);
    }
}
