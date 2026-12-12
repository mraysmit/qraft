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
import dev.mars.qraft.state.ProtobufRaftCommandCodec;
import dev.mars.qraft.state.QraftStateStore;
import dev.mars.qraft.testing.RaftTestCommandsHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Tests the heartbeat fast path end to end over real gRPC (heartbeat fast path list, step 5): a leader whose two
 * followers are both busy, each with an append waiting for its WAL sync, keeps its leadership and its term for three
 * times its check-quorum window, because the followers answer its heartbeats while their appends wait. Without the
 * fast path the leader steps down after one window, although every server is up.
 *
 * <p>The followers are durable on {@link SyncGatedRaftStorageFixture}; the leader is volatile. Heartbeat rounds are
 * fired by hand, and after each one a read barrier, which completes only when a quorum has answered a request sent
 * after it began, confirms that the round's answers reached the leader before the next round counts them.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-12-12
 * @version 1.0
 */
@Execution(ExecutionMode.SAME_THREAD)
class GrpcRaftBusyFollowerTest {
    private static final long HEARTBEAT_MS = 200;
    /** Five heartbeat rounds: the leader steps down once a majority has been silent for more than five. */
    private static final long ELECTION_TIMEOUT_MS = 1_000;
    private static final int ROUNDS = 15;

    private RaftExecutorsFixture runtime;
    private final java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong();
    private final Map<String, String> addresses = new ConcurrentHashMap<>();
    private final List<Member> members = new ArrayList<>();

    private record Member(String id, RaftNode node, GrpcRaftServer server, ManualRaftTimersHelper timers,
                          SyncGatedRaftStorageFixture storage) {
        void stop() throws Exception {
            if (storage != null) storage.releaseBlockedSync();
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
    void aLeaderKeepsItsTermWhileBothFollowersWaitForASync() throws Exception {
        Member leader = startCluster();
        List<Member> followers = members.subList(1, 3);
        leader.timers().fireElectionTimeout();
        leader.node().awaitState(RaftNode.State.LEADER, 10_000).get(15, TimeUnit.SECONDS);
        for (Member follower : followers) {
            awaitTrue(() -> "node1".equals(follower.node().getLeaderId()), follower.id() + " follows node1");
        }
        leader.timers().firePeriodic(HEARTBEAT_MS);
        leader.node().readBarrier().get(10, TimeUnit.SECONDS);

        for (Member follower : followers) follower.storage().blockNextSync();
        CompletableFuture<RaftCommandResult<?>> write = leader.node().submitCommand(
                RaftTestCommandsHelper.put("held", "behind-a-sync"));
        for (Member follower : followers) follower.storage().awaitBlockedSync();

        for (int round = 1; round <= ROUNDS; round++) {
            leader.timers().firePeriodic(HEARTBEAT_MS);
            confirmRound(leader, round);
        }

        assertTrue(leader.node().isLeader(), "the leader kept its leadership through " + ROUNDS + " rounds");
        assertEquals(1, leader.node().getCurrentTerm(), "and its term");
        for (Member follower : followers) {
            assertEquals("node1", follower.node().getLeaderId(), follower.id() + " still follows node1");
            assertEquals(1, follower.node().getCurrentTerm());
        }
        assertFalse(write.isDone(), "the write waited throughout for the followers' syncs");

        for (Member follower : followers) follower.storage().releaseBlockedSync();
        leader.timers().firePeriodic(HEARTBEAT_MS);
        assertInstanceOf(RaftCommandResult.Success.class, write.get(10, TimeUnit.SECONDS),
                "once the syncs complete the write commits");
    }

    /** A read barrier begun after the round's heartbeats; it completes only when a quorum has answered since. */
    private static void confirmRound(Member leader, int round) throws Exception {
        try {
            leader.node().readBarrier().get(5, TimeUnit.SECONDS);
        } catch (TimeoutException silent) {
            fail("round " + round + ": no quorum answered the leader within 5 s while the followers' appends waited");
        } catch (java.util.concurrent.ExecutionException lost) {
            fail("round " + round + ": " + lost.getCause().getMessage());
        }
    }

    /**
     * Starts node1, volatile, and node2 and node3, durable on gated storage, each with a gRPC server on port 0, and
     * bootstraps them with a configuration of the addresses their servers bound. Returns node1.
     */
    private Member startCluster() throws Exception {
        Set<String> ids = Set.of("node1", "node2", "node3");
        for (String id : List.of("node1", "node2", "node3")) {
            GrpcRaftTransport transport = new GrpcRaftTransport(runtime.stateLoop(), id, addresses);
            ManualRaftTimersHelper timers = new ManualRaftTimersHelper(runtime, clock);
            SyncGatedRaftStorageFixture storage = id.equals("node1") ? null : new SyncGatedRaftStorageFixture();
            if (storage != null) storage.open(null).join();
            RaftNode node = RaftNode.builder().stateLoop(runtime.stateLoop()).blockingTasks(runtime.blockingTasks())
                    .nodeId(id).clusterNodes(ids).serverId(ManualRaftClusterFixture.serverIdOf(id))
                    .transport(transport).stateMachine(new QraftStateStore()).commandCodec(new ProtobufRaftCommandCodec())
                    .mode(storage == null ? RaftNodeMode.volatileMode() : RaftNodeMode.durable(storage, storage))
                    .snapshotEnabled(false)
                    .electionTimeout(ELECTION_TIMEOUT_MS).heartbeatInterval(HEARTBEAT_MS).timerScheduler(timers)
                    .build();
            GrpcRaftServer server = new GrpcRaftServer(runtime.blockingTasks(), 0, node,
                    new MembershipService(node, transport, "operator-secret"));
            server.start().get(10, TimeUnit.SECONDS);
            addresses.put(id, "localhost:" + server.port());
            members.add(new Member(id, node, server, timers, storage));
        }
        RaftConfiguration configuration = new RaftConfiguration(members.stream().map(member ->
                new RaftConfiguration.Server(ManualRaftClusterFixture.serverIdOf(member.id()), member.id(),
                        addresses.get(member.id()), true)).toList());
        for (Member member : members) {
            member.node().start().get(10, TimeUnit.SECONDS);
            if (member.node().getConfiguration().isEmpty()) {
                member.node().bootstrap(configuration).get(10, TimeUnit.SECONDS);
            }
        }
        return members.getFirst();
    }

    /** Bounds a wait for gRPC round trips; the bound only diagnoses a hang. */
    private static void awaitTrue(BooleanSupplier condition, String description) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(5);
        assertTrue(condition.getAsBoolean(), description);
    }
}
