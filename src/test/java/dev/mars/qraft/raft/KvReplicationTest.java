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
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import dev.mars.qraft.raft.storage.RaftStorageFactory;
import dev.mars.qraft.state.QraftStateStore;
import dev.mars.qraft.state.kv.KvCommand;
import dev.mars.qraft.state.kv.KvEntry;
import dev.mars.qraft.state.kv.KvScope;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static dev.mars.qraft.raft.ManualRaftClusterFixture.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/**
 * Tests key/value replication (key/value list, Phase 1, decision 2): what the leader writes, every server holds at
 * the same creation and modification indexes, which are the entries' Raft indexes; and a durable server that
 * recovers from its snapshot and log holds them at the same indexes again.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-11-08
 * @version 1.0
 */
class KvReplicationTest {
    private static final KvScope SCOPE = new KvScope("acme", "prod");
    private static final Set<String> MEMBERS = Set.of("kv1", "kv2", "kv3");

    @TempDir
    Path tempDir;

    private RaftExecutorsFixture runtime;
    private ManualRaftClusterFixture cluster;

    @BeforeEach
    void setUp() {
        runtime = RaftExecutorsFixture.create();
        cluster = new ManualRaftClusterFixture(runtime);
        InMemoryTransportSimulatorFixture.clearAllTransports();
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            cluster.close();
        } finally {
            runtime.close().get(10, TimeUnit.SECONDS);
            InMemoryTransportSimulatorFixture.clearAllTransports();
        }
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void everyServerHoldsWhatTheLeaderWroteAtTheSameIndexes() throws Exception {
        QraftStateStore[] stores = {new QraftStateStore(), new QraftStateStore(), new QraftStateStore()};
        RaftNode[] nodes = new RaftNode[3];
        List<String> ids = List.of("kv1", "kv2", "kv3");
        for (int i = 0; i < 3; i++) {
            nodes[i] = cluster.add(cluster.builder(ids.get(i), MEMBERS,
                    new InMemoryTransportSimulatorFixture(ids.get(i)), stores[i], RaftNodeMode.volatileMode()));
        }
        ManualRaftClusterFixture.startAll(nodes);
        RaftNode leader = cluster.elect(nodes[0]);

        assertInstanceOf(RaftCommandResult.Success.class,
                await(leader.submitCommand(KvCommand.set(SCOPE, "app/a", bytes("1"), 5, null))));
        assertInstanceOf(RaftCommandResult.Success.class,
                await(leader.submitCommand(KvCommand.set(SCOPE, "app/a", bytes("2"), 5, null))));
        KvEntry written = stores[0].getKv().get(SCOPE, "app/a").orElseThrow();
        assertEquals(written.createIndex() + 1, written.modifyIndex(), "two consecutive entries");
        cluster.heartbeatUntil(leader, () -> List.of(stores).stream()
                .allMatch(store -> store.getKv().get(SCOPE, "app/a").map(written::equals).orElse(false)),
                "every server holds the entry at the leader's indexes");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {2, 3})
    void aLaggingFollowerRecoversMaximumSizedValuesOverGrpcWithoutCompaction(int voters) throws Exception {
        record Batch(AppendEntriesRequest request, CompletableFuture<AppendEntriesResponse> result) {}
        var batches = new LinkedBlockingQueue<Batch>();
        var gated = new java.util.concurrent.atomic.AtomicBoolean();
        var sender = new InMemoryTransportSimulatorFixture("kv1") {
            @Override public CompletableFuture<AppendEntriesResponse> sendAppendEntries(
                    String peer, AppendEntriesRequest request) {
                if (!gated.get() || !peer.equals("kv3")) return super.sendAppendEntries(peer, request);
                var answer = new CompletableFuture<AppendEntriesResponse>();
                batches.add(new Batch(request, answer));
                return answer;
            }
        };
        QraftStateStore first = new QraftStateStore();
        QraftStateStore lagging = new QraftStateStore();
        Set<String> members = voters == 3 ? MEMBERS : Set.of("kv1", "kv3");
        RaftNode leader = cluster.add(cluster.builder("kv1", members, sender, first, RaftNodeMode.volatileMode()));
        Path data = tempDir.resolve("lagging");
        var stores = await(RaftStorageFactory.createDurable(data, true));
        RaftNode follower = cluster.add(cluster.builder("kv3", members, new InMemoryTransportSimulatorFixture("kv3"),
                lagging, RaftNodeMode.durable(stores.wal(), stores.snapshots())));
        if (voters == 3) {
            RaftNode other = cluster.add(cluster.builder("kv2", members, new InMemoryTransportSimulatorFixture("kv2"),
                    new QraftStateStore(), RaftNodeMode.volatileMode()));
            await(other.start());
        }
        ManualRaftClusterFixture.startAll(leader, follower);
        cluster.elect(leader);
        cluster.heartbeatUntil(leader, () -> first.getLastAppliedIndex() >= 2
                && first.getLastAppliedIndex() == leader.getLastLogIndex()
                && leader.getNextIndex("kv3") > leader.getLastLogIndex()
                && lagging.getLastAppliedIndex() == first.getLastAppliedIndex(),
                "all voters at the initial commit");
        long term = leader.getCurrentTerm();
        long initial = first.getLastAppliedIndex();
        var writes = new java.util.ArrayList<CompletableFuture<RaftCommandResult<?>>>();
        gated.set(true);
        for (int i = 0; i < 8; i++) {
            byte[] value = new byte[dev.mars.qraft.common.http.JsonApi.MAX_BODY_BYTES];
            value[0] = (byte) i;
            writes.add(leader.submitCommand(KvCommand.set(SCOPE, "bulk/" + i, value, 0, null)));
            assertNotNull(batches.poll(5, TimeUnit.SECONDS), "drop this append before reconnecting");
            if (voters == 3) assertInstanceOf(RaftCommandResult.Success.class, await(writes.get(i)));
        }
        cluster.settle();
        assertEquals(initial + 8, leader.getLastLogIndex());
        assertEquals(initial, lagging.getLastAppliedIndex());
        assertEquals(voters == 3 ? initial + 8 : initial, first.getLastAppliedIndex());
        var receiver = new GrpcRaftServer(runtime.blockingTasks(), 0, follower);
        await(receiver.start());
        var grpc = new GrpcRaftTransport(runtime.stateLoop(), "kv1", Map.of("kv3", "127.0.0.1:" + receiver.port()));
        try {
            grpc.start(message -> { });
            for (int round = 0; round < 10 && lagging.getLastAppliedIndex() < initial + 8; round++) {
                if (batches.isEmpty()) cluster.timers(leader).firePeriodic(ManualRaftClusterFixture.HEARTBEAT_MS);
                Batch batch = batches.poll(5, TimeUnit.SECONDS);
                assertNotNull(batch, "the leader must resume sending the missing suffix");
                int size = batch.request().getSerializedSize();
                assertTrue(size <= 4 * 1024 * 1024, "AppendEntries exceeds gRPC's inbound limit: " + size);
                var reply = await(grpc.sendAppendEntries("kv3", batch.request()));
                assertTrue(reply.getSuccess(), reply.toString());
                batch.result().complete(reply);
                cluster.settle();
            }
            assertEquals(term, leader.getCurrentTerm());
            for (var write : writes) assertInstanceOf(RaftCommandResult.Success.class, await(write));
            assertEquals(initial + 8, first.getLastAppliedIndex());
            assertEquals(first.getLastAppliedIndex(), lagging.getLastAppliedIndex());
            for (int i = 0; i < 8; i++) {
                assertEquals(first.getKv().get(SCOPE, "bulk/" + i).orElseThrow(),
                        lagging.getKv().get(SCOPE, "bulk/" + i).orElseThrow());
            }
        } finally {
            grpc.stop();
            await(receiver.stop());
        }
        // Only after the unassisted catch-up, persist the matched boundary and prove restart equality.
        await(follower.takeSnapshot());
        await(follower.stop());
        var reopened = await(RaftStorageFactory.createDurable(data, true));
        var recovered = new QraftStateStore();
        var restarted = cluster.add(cluster.builder("kv3", members, new InMemoryTransportSimulatorFixture("kv3"),
                recovered, RaftNodeMode.durable(reopened.wal(), reopened.snapshots())));
        await(restarted.start());
        assertEquals(first.getLastAppliedIndex(), recovered.getLastAppliedIndex());
        assertEquals(first.getKv().list(SCOPE, "bulk/"), recovered.getKv().list(SCOPE, "bulk/"));
    }

    @Test
    void aServerThatRecoversFromItsSnapshotAndLogHoldsTheSameIndexes() throws Exception {
        Path storage = tempDir.resolve("kv1");
        QraftStateStore original = new QraftStateStore();
        RaftNode first = durable(original, storage);
        await(first.start());
        cluster.elect(first);
        await(first.submitCommand(KvCommand.set(SCOPE, "snapshotted", bytes("s"), 0, null)));
        await(first.takeSnapshot());
        await(first.submitCommand(KvCommand.set(SCOPE, "logged", bytes("l"), 0, null)));
        List<KvEntry> before = original.getKv().list(SCOPE, "");
        long lastIndex = original.getKv().lastIndex();
        await(first.stop());

        QraftStateStore recovered = new QraftStateStore();
        RaftNode restarted = durable(recovered, storage);
        await(restarted.start());

        assertEquals(before, recovered.getKv().list(SCOPE, ""));
        assertEquals(lastIndex, recovered.getKv().lastIndex());
    }

    private RaftNode durable(QraftStateStore store, Path storage) throws Exception {
        RaftStorageFactory.DurableStorage durable = RaftStorageFactory.createDurable(storage, true)
                .get(10, TimeUnit.SECONDS);
        return cluster.add(cluster.builder("kv1", Set.of("kv1"), new InMemoryTransportSimulatorFixture("kv1"), store,
                RaftNodeMode.durable(durable.wal(), durable.snapshots())));
    }
}
