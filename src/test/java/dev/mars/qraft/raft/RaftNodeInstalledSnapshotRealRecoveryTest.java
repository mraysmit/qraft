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

import dev.mars.qraft.testing.fault.InjectedFaultFixture;
import dev.mars.qraft.testing.fault.SubprocessOutputAuditHelper;

import com.google.protobuf.ByteString;
import dev.mars.qraft.raft.grpc.AppendEntriesRequest;
import dev.mars.qraft.raft.grpc.AppendEntriesResponse;
import dev.mars.qraft.raft.grpc.InstallSnapshotRequest;
import dev.mars.qraft.raft.grpc.InstallSnapshotResponse;
import dev.mars.qraft.raft.storage.RaftStorageFactory;
import dev.mars.qraft.raft.storage.snapshot.FileSnapshotStore;
import dev.mars.qraft.raft.storage.snapshot.InstalledSnapshotCrashWriterFixture;
import dev.mars.qraft.common.async.RaftExecutorsFixture;
import dev.mars.qraft.state.ProtobufRaftCommandCodec;
import dev.mars.qraft.state.QraftStateStore;
import dev.mars.qraft.raft.api.SnapshotStore;
import dev.mars.raftlog.storage.FileRaftStorage;
import dev.mars.raftlog.storage.RaftStorage;
import dev.mars.raftlog.storage.RaftStorageConfig;
import dev.mars.qraft.testing.RaftTestCommandsHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static dev.mars.qraft.raft.RaftAwaitHelper.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Crash-recovery tests for {@link RaftNode} after installed-snapshot checkpoints, using a separate
 * JVM crash writer with real {@link FileRaftStorage} and {@link FileSnapshotStore}.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-09-14
 * @version 1.0
 */
class RaftNodeInstalledSnapshotRealRecoveryTest {
    private static final ProtobufRaftCommandCodec CODEC = new ProtobufRaftCommandCodec();
    /** The follower's cluster, as the crash writer's follower and every restart of it know it. */
    private static final Set<String> MEMBERS = InstalledSnapshotCrashWriterFixture.MEMBERS;

    @TempDir
    Path directory;

    private RaftExecutorsFixture runtime;
    private RaftNode node;

    @AfterEach
    void tearDown() throws Exception {
        if (node != null) await(node.stop());
        if (runtime != null) {
            runtime.shutdown().get(10, TimeUnit.SECONDS);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "{\"nodes\":{},\"lastAppliedIndex\":4,\"declaredChecks\":[null]}",
            "{\"nodes\":{},\"lastAppliedIndex\":3}",
            "{\"nodes\":{},\"lastAppliedIndex\":4,\"kv\":{\"entries\":[],\"lastIndex\":4,"
                    + "\"lockDelays\":[{\"tenant\":\"default\",\"namespace\":\"default\",\"key\":\"key\","
                    + "\"until\":null}]}}"
    })
    void invalidApplicationStateCannotReplaceTheWalOrPreventRestart(String payload) throws Exception {
        seedWal();
        node = follower(new QraftStateStore());
        await(node.start());
        dev.mars.qraft.testing.fault.IntentionalErrorsHelper.expect(
                dev.mars.qraft.testing.fault.IntentionalErrorFixture.INVALID_INSTALLED_STATE, 1);
        byte[] invalid = ManualRaftClusterFixture.snapshotOf(MEMBERS,
                payload.getBytes(StandardCharsets.UTF_8));
        InstallSnapshotResponse answer = await(node.handleInstallSnapshot(InstallSnapshotRequest.newBuilder()
                .setTerm(3).setLeaderId("leader-1").setLastIncludedIndex(4).setLastIncludedTerm(2)
                .setChunkIndex(0).setTotalChunks(1).setDone(true).setData(ByteString.copyFrom(invalid)).build()));
        assertFalse(answer.getSuccess());
        boolean fenced = node.isFenced();
        await(node.stop());
        node = null;
        runtime.shutdown().get(10, TimeUnit.SECONDS);
        runtime = null;
        try (FileRaftStorage wal = wal()) {
            wal.open(directory).get(10, TimeUnit.SECONDS);
            var indexes = wal.replayLog().get(10, TimeUnit.SECONDS).stream()
                    .map(RaftStorage.LogEntryData::index).toList();
            org.junit.jupiter.api.Assertions.assertAll(
                    () -> assertFalse(Files.exists(directory.resolve("snapshot.dat")), "published damaged state"),
                    () -> assertEquals(List.of(1L, 2L, 3L, 4L, 5L), indexes, "the original log must survive"),
                    () -> assertFalse(fenced, "the follower can still accept a valid snapshot"));
        }

        QraftStateStore recovered = new QraftStateStore();
        node = follower(recovered);
        await(node.start());
        assertTrue(await(node.handleAppendEntriesRequest(commitRecoveredEntry())).getSuccess());
        awaitApplied(5);
        assertEquals("one", RaftTestCommandsHelper.valueOf(recovered, "key-1"));
        assertEquals("four", RaftTestCommandsHelper.valueOf(recovered, "key-4"));
    }

    @Test
    void restartDuringInstalledSnapshotPublicationUsesSnapshotAndUntrimmedWal() throws Exception {
        verifyRecovery(InstalledSnapshotCrashWriterFixture.AFTER_INSTALLED_SNAPSHOT_PUBLICATION,
                List.of(1L, 2L, 3L, 4L, 5L), 2, true);
    }

    /**
     * The follower has no snapshot of its own and is killed while it writes the one it is installing, before
     * that snapshot is published. Nothing of the installation has taken effect, so the follower restarts from
     * its WAL alone, as it was before the installation began, and keeps the unpublished file aside.
     */
    @Test
    void crashBeforePublishingAFirstInstalledSnapshotRestartsFromTheWalAndKeepsTheFile() throws Exception {
        seedWal();
        ProcessResult crash = runCrashWriter(
                InstalledSnapshotCrashWriterFixture.BEFORE_INSTALLED_SNAPSHOT_PUBLICATION);
        assertEquals(InstalledSnapshotCrashWriterFixture.HALT_EXIT_CODE, crash.exitCode(), crash.output());
        Path temporary = directory.resolve("snapshot.dat.tmp");
        assertTrue(Files.exists(temporary));
        assertFalse(Files.exists(directory.resolve("snapshot.dat")));
        byte[] unpublished = Files.readAllBytes(temporary);

        QraftStateStore state = new QraftStateStore();
        node = follower(state);
        await(node.start());

        assertTrue(node.isRunning());
        assertEquals(3, node.getCurrentTerm());
        assertEquals(0, node.getSnapshotLastIndex());
        assertEquals(5, node.getLastLogIndex());
        assertNull(RaftTestCommandsHelper.valueOf(state, "key-1"),
                "nothing past the bootstrap entry is applied before a leader commits it");
        AppendEntriesResponse committed = await(node.handleAppendEntriesRequest(commitRecoveredEntry()));
        assertTrue(committed.getSuccess(), "the recovered log matches its leader's: " + committed);
        awaitApplied(5);
        assertEquals("one", RaftTestCommandsHelper.valueOf(state, "key-1"));
        assertEquals("four", RaftTestCommandsHelper.valueOf(state, "key-4"));
        assertFalse(Files.exists(temporary));
        assertFalse(Files.exists(directory.resolve("snapshot.dat")));
        org.junit.jupiter.api.Assertions.assertArrayEquals(unpublished,
                Files.readAllBytes(directory.resolve("snapshot.dat.interrupted")));
    }

    @Test
    void restartWhileShutdownDrainsCompactedInstallationUsesExactSuffix() throws Exception {
        verifyRecovery(InstalledSnapshotCrashWriterFixture.DURING_SHUTDOWN_AFTER_PREFIX_COMPACTION,
                List.of(5L), 2, true);
    }

    @Test
    void divergentSuffixIsAbsentFromWalAndRecoveryAfterInstallation() throws Exception {
        verifyRecovery(InstalledSnapshotCrashWriterFixture.AFTER_DIVERGENT_SUFFIX_INSTALL,
                List.of(), 99, false);
    }

    /**
     * A follower publishes an installed snapshot before it truncates the WAL suffix that conflicts
     * with it. The child process halts in that window; the follower restarts in its real cluster.
     * The WAL entry at the snapshot boundary, and everything after it, belong to the history the
     * snapshot replaced: recovery drops them, finishes the compaction, and a leader continues from
     * the boundary.
     */
    @Test
    void crashAfterPublishingAConflictingSnapshotDropsTheReplacedHistory() throws Exception {
        seedWal();
        ProcessResult crash = runCrashWriter(InstalledSnapshotCrashWriterFixture.AFTER_DIVERGENT_SNAPSHOT_PUBLICATION);
        assertEquals(InstalledSnapshotCrashWriterFixture.HALT_EXIT_CODE, crash.exitCode(), crash.output());
        assertDurableState(4, 99, List.of(1L, 2L, 3L, 4L, 5L));

        QraftStateStore state = new QraftStateStore();
        node = follower(state);
        await(node.start());

        RaftStatus recovered = await(node.status());
        assertEquals(4, recovered.snapshotLastIndex());
        assertEquals(4, recovered.lastLogIndex(), "no WAL entry of the replaced history is in the log");
        assertEquals(4, recovered.lastApplied());
        assertEquals("three", RaftTestCommandsHelper.valueOf(state, "key-3"));
        assertNull(RaftTestCommandsHelper.valueOf(state, "key-4"));

        AppendEntriesResponse appended = await(node.handleAppendEntriesRequest(appendAfterBoundary()));
        assertTrue(appended.getSuccess(), appended.toString());
        awaitApplied(5);
        assertEquals("after-recovery", RaftTestCommandsHelper.valueOf(state, "key-5"));

        await(node.stop());
        node = null;
        assertDurableState(4, 99, List.of(5L));
    }

    /**
     * Recovery's own compaction removes the suffix, syncs, then removes the covered prefix. A crash
     * between the two leaves the conflicting boundary entry without a suffix; the next recovery
     * finds the same conflict and completes the compaction.
     */
    @Test
    void recoveryCompletesACompactionThatWasItselfInterrupted() throws Exception {
        try (FileRaftStorage wal = wal()) {
            wal.open(directory).get(10, TimeUnit.SECONDS);
            wal.updateMetadata(3, Optional.of("follower-1")).get(10, TimeUnit.SECONDS);
            wal.appendEntries(List.of(
                    ManualRaftClusterFixture.bootstrapEntry(MEMBERS),
                    entry(2, 1, "key-1", "one"),
                    entry(3, 1, "key-2", "two"),
                    entry(4, 2, "key-3", "three"))).get(10, TimeUnit.SECONDS);
            wal.sync().get(10, TimeUnit.SECONDS);
        }
        saveConflictingSnapshot();

        QraftStateStore state = new QraftStateStore();
        node = follower(state);
        await(node.start());

        assertEquals(4, await(node.status()).lastLogIndex());
        assertEquals("leader-three", RaftTestCommandsHelper.valueOf(state, "key-3"));
        await(node.stop());
        node = null;
        assertDurableState(4, 99, List.of());
    }

    /**
     * A storage failure while recovery removes the replaced history must stop the node from
     * starting, never let it serve a half-compacted log. The next start completes the compaction.
     */
    @Test
    void aFailedCompactionFailsStartupAndTheNextStartCompletesIt() throws Exception {
        seedWal();
        saveConflictingSnapshot();
        RaftStorageFactory.DurableStorage durable = await(
                RaftStorageFactory.createDurable(directory, true));
        runtime = RaftExecutorsFixture.create();
        node = RaftNode.builder()
                .stateLoop(runtime.stateLoop()).blockingTasks(runtime.blockingTasks()).nodeId("follower-1").serverId(ManualRaftClusterFixture.serverIdOf("follower-1"))
                .clusterNodes(MEMBERS)
                .transport(new PeerlessTransportFixture()).stateMachine(new QraftStateStore()).commandCodec(CODEC)
                .mode(RaftNodeMode.durable(new FailingSyncStorageFixture(durable.wal()), durable.snapshots()))
                .snapshotEnabled(false).electionTimeout(60_000).heartbeatInterval(60_000)
                .build();
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> node.start().get(10, TimeUnit.SECONDS));

        assertEquals("Simulated recovery sync failure", rootMessage(failure), failure.toString());
        assertFalse(node.isRunning());
        await(node.stop());
        node = null;
        runtime.shutdown().get(10, TimeUnit.SECONDS);
        runtime = null;
        assertDurableState(4, 99, List.of(1L, 2L, 3L, 4L));

        QraftStateStore state = new QraftStateStore();
        node = follower(state);
        await(node.start());

        assertEquals(4, await(node.status()).lastLogIndex());
        await(node.stop());
        node = null;
        assertDurableState(4, 99, List.of());
    }

    /**
     * A server added to a running cluster starts with an empty WAL and no configuration, so it does not
     * bootstrap: it waits for its leader, which here brings it up to date with a snapshot.
     */
    @Test
    void emptyWalFollowerCanInstallSnapshotBeyondItsLastIndex() throws Exception {
        RaftStorageFactory.DurableStorage durable = await(
                RaftStorageFactory.createDurable(directory, true));
        runtime = RaftExecutorsFixture.create();
        QraftStateStore state = new QraftStateStore();
        Set<String> members = Set.of("leader", "empty-follower", "peer");
        node = RaftNode.builder()
                .stateLoop(runtime.stateLoop()).blockingTasks(runtime.blockingTasks()).nodeId("empty-follower").serverId(ManualRaftClusterFixture.serverIdOf("empty-follower"))
                .clusterNodes(members)
                .transport(new PeerlessTransportFixture()).stateMachine(state).commandCodec(CODEC)
                .mode(RaftNodeMode.durable(durable.wal(), durable.snapshots()))
                .snapshotEnabled(false).electionTimeout(60_000).heartbeatInterval(60_000)
                .build();
        await(node.start());
        assertEquals(0, node.getLastLogIndex(), "a server with no configuration does not bootstrap");
        QraftStateStore source = new QraftStateStore();
        source.apply(RaftTestCommandsHelper.put("installed", "snapshot"));
        source.setLastAppliedIndex(6);

        InstallSnapshotResponse response = await(node.handleInstallSnapshot(
                InstallSnapshotRequest.newBuilder()
                        .setTerm(1).setLeaderId("leader")
                        .setLastIncludedIndex(6).setLastIncludedTerm(1)
                        .setChunkIndex(0).setTotalChunks(1).setDone(true)
                        .setData(ByteString.copyFrom(ManualRaftClusterFixture.snapshotOf(members, source.takeSnapshot())))
                        .build()));

        assertTrue(response.getSuccess(), response.toString());
        assertEquals(6, node.getSnapshotLastIndex());
        assertEquals("snapshot", RaftTestCommandsHelper.valueOf(state, "installed"));
        assertEquals(Optional.of(ManualRaftClusterFixture.configurationOf(members)), node.getConfiguration(),
                "the installed snapshot brings the cluster configuration with it");
    }

    /**
     * Seeds the WAL, halts the crash writer at {@code checkpoint}, checks what is durable, and restarts the
     * follower in its cluster. The snapshot is at index 4; the WAL entry after it, key-4 at index 5, is kept
     * unless the snapshot's term conflicts with the WAL. A restarted follower of a two-member cluster treats
     * only its snapshot as committed, so a kept entry is proved recovered by being in the log, matching its
     * leader's previous entry, and being applied once the leader commits it.
     */
    private void verifyRecovery(String checkpoint, List<Long> expectedWalIndexes,
                                long expectedSnapshotTerm, boolean expectFourthEntry) throws Exception {
        seedWal();
        ProcessResult crash = runCrashWriter(checkpoint);
        assertEquals(InstalledSnapshotCrashWriterFixture.HALT_EXIT_CODE, crash.exitCode(), crash.output());

        try (FileSnapshotStore snapshots = new FileSnapshotStore()) {
            snapshots.open(directory).get(10, TimeUnit.SECONDS);
            SnapshotStore.SnapshotData snapshot = snapshots.loadLatest()
                    .get(10, TimeUnit.SECONDS).orElseThrow();
            assertEquals(4, snapshot.lastIncludedIndex());
            assertEquals(expectedSnapshotTerm, snapshot.lastIncludedTerm());
        }

        try (FileRaftStorage wal = wal()) {
            wal.open(directory).get(10, TimeUnit.SECONDS);
            assertEquals(new RaftStorage.PersistentMeta(3, Optional.of("follower-1")),
                    wal.loadMetadata().get(10, TimeUnit.SECONDS));
            assertEquals(expectedWalIndexes, wal.replayLog().get(10, TimeUnit.SECONDS)
                    .stream().map(RaftStorage.LogEntryData::index).toList());
        }

        QraftStateStore state = new QraftStateStore();
        node = follower(state);
        await(node.start());

        assertTrue(node.isRunning());
        assertEquals(3, node.getCurrentTerm());
        assertEquals(4, node.getSnapshotLastIndex());
        assertEquals(4, node.getLastApplied(), "a restarted follower treats only its snapshot as committed");
        assertEquals(expectFourthEntry ? 5 : 4, node.getLastLogIndex());
        assertEquals("one", RaftTestCommandsHelper.valueOf(state, "key-1"));
        assertEquals("two", RaftTestCommandsHelper.valueOf(state, "key-2"));
        assertEquals("three", RaftTestCommandsHelper.valueOf(state, "key-3"));
        assertNull(RaftTestCommandsHelper.valueOf(state, "key-4"), "key-4 is not applied before its leader commits it");
        if (expectFourthEntry) {
            AppendEntriesResponse committed = await(node.handleAppendEntriesRequest(commitRecoveredEntry()));
            assertTrue(committed.getSuccess(), "the recovered entry matches its leader's: " + committed);
            awaitApplied(5);
            assertEquals("four", RaftTestCommandsHelper.valueOf(state, "key-4"));
        }
        assertFalse(Files.exists(directory.resolve("snapshot.dat.tmp")));
    }

    private void saveConflictingSnapshot() throws Exception {
        QraftStateStore installed = new QraftStateStore();
        installed.apply(RaftTestCommandsHelper.put("key-3", "leader-three"));
        installed.setLastAppliedIndex(4);
        try (FileSnapshotStore snapshots = new FileSnapshotStore()) {
            snapshots.open(directory).get(10, TimeUnit.SECONDS);
            snapshots.saveAtomically(new SnapshotStore.SnapshotData(
                            ManualRaftClusterFixture.snapshotOf(MEMBERS, installed.takeSnapshot()), 4, 99))
                    .get(10, TimeUnit.SECONDS);
        }
    }

    private static String rootMessage(Throwable error) {
        Throwable root = error;
        while (root.getCause() != null) root = root.getCause();
        return String.valueOf(root.getMessage());
    }

    /**
     * Test storage fixture that injects sync failure to exercise installed-snapshot recovery.
     *
     * <p>Delegates to the real WAL except that {@code sync} fails.
     */
    private record FailingSyncStorageFixture(RaftStorage delegate, java.util.concurrent.atomic.AtomicBoolean afterSync)
            implements RaftStorage {
        FailingSyncStorageFixture(RaftStorage delegate) { this(delegate, null); }
        @Override public java.util.concurrent.CompletableFuture<Void> open(Path dataDir) { return delegate.open(dataDir); }
        @Override public java.util.concurrent.CompletableFuture<Void> updateMetadata(long term, Optional<String> votedFor) {
            return delegate.updateMetadata(term, votedFor);
        }
        @Override public java.util.concurrent.CompletableFuture<PersistentMeta> loadMetadata() { return delegate.loadMetadata(); }
        @Override public java.util.concurrent.CompletableFuture<Void> appendEntries(List<LogEntryData> entries) {
            return delegate.appendEntries(entries);
        }
        @Override public java.util.concurrent.CompletableFuture<Void> truncateSuffix(long fromIndex) {
            return delegate.truncateSuffix(fromIndex);
        }
        @Override public java.util.concurrent.CompletableFuture<Void> truncatePrefix(long toIndex) {
            return delegate.truncatePrefix(toIndex);
        }
        @Override public java.util.concurrent.CompletableFuture<Long> compactionBoundary() {
            return delegate.compactionBoundary();
        }
        @Override public java.util.concurrent.CompletableFuture<Void> sync() {
            if (afterSync != null) {
                if (!afterSync.getAndSet(false)) return delegate.sync();
                return delegate.sync().thenCompose(ignored -> CompletableFuture.failedFuture(
                        new java.io.IOException("Lost completion after durable sync", new InjectedFaultFixture(
                                dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_WAL_TRANSITION_FAILURE,
                                "Lost completion after durable sync"))));
            }
            return java.util.concurrent.CompletableFuture.failedFuture(
                    new java.io.IOException("Simulated recovery sync failure",
                            new InjectedFaultFixture(
                                    dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_RECOVERY_STORAGE_FAILURE,
                                    "Simulated recovery sync failure")));
        }
        @Override public java.util.concurrent.CompletableFuture<List<LogEntryData>> replayLog() { return delegate.replayLog(); }
        @Override public void close() { delegate.close(); }
        @Override public java.util.concurrent.CompletableFuture<Void> closeAsync() { return delegate.closeAsync(); }
    }

    @Test
    void aLostSyncCompletionIsUnknownToHttpEvenWhenTheWriteReplays() throws Exception {
        runtime = RaftExecutorsFixture.create();
        var inject = new java.util.concurrent.atomic.AtomicBoolean();
        try (var cluster = new ManualRaftClusterFixture(runtime)) {
            var stores = await(RaftStorageFactory.createDurable(directory, true));
            var state = new QraftStateStore();
            RaftNode first = cluster.add(cluster.builder("first", Set.of("first"), new PeerlessTransportFixture(),
                    state, RaftNodeMode.durable(new FailingSyncStorageFixture(stores.wal(), inject),
                            stores.snapshots())));
            await(first.start());
            cluster.elect(first);
            await(first.submitCommand(RaftTestCommandsHelper.put("before", "ok")));
            long expected = first.getLastApplied() + 1;
            try (var http = java.net.http.HttpClient.newHttpClient();
                 var api = new dev.mars.qraft.server.http.HttpApiServer(0, first, state)) {
                await(api.start());
                inject.set(true);
                var request = java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create("http://127.0.0.1:" + api.port() + "/v1/kv/durable"))
                        .timeout(java.time.Duration.ofSeconds(10))
                        .PUT(java.net.http.HttpRequest.BodyPublishers.ofString("once")).build();
                var reply = http.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
                assertEquals(503, reply.statusCode(), reply.body());
                var json = new com.fasterxml.jackson.databind.ObjectMapper().readTree(reply.body());
                assertEquals("outcome_unknown", json.required("code").asText());
                assertFalse(json.required("retryable").asBoolean());
                assertTrue(first.isFenced());
                assertNull(RaftTestCommandsHelper.valueOf(state, "durable"));
            }
            await(first.stop());
            var reopened = await(RaftStorageFactory.createDurable(directory, true));
            var recovered = new QraftStateStore();
            RaftNode second = cluster.add(cluster.builder("first", Set.of("first"), new PeerlessTransportFixture(),
                    recovered, RaftNodeMode.durable(reopened.wal(), reopened.snapshots())));
            await(second.start());
            assertEquals("once", RaftTestCommandsHelper.valueOf(recovered, "durable"));
            assertEquals(expected, recovered.getKv().lastIndex());
            assertEquals(expected, second.getLastLogIndex());
        }
    }

    /** The follower the crash writer ran, restarted in the same two-member cluster. */
    private RaftNode follower(QraftStateStore state) {
        RaftStorageFactory.DurableStorage durable = await(
                RaftStorageFactory.createDurable(directory, true));
        runtime = RaftExecutorsFixture.create();
        return RaftNode.builder()
                .stateLoop(runtime.stateLoop()).blockingTasks(runtime.blockingTasks())
                .nodeId("follower-1")
                .serverId(ManualRaftClusterFixture.serverIdOf("follower-1"))
                .clusterNodes(MEMBERS)
                .transport(new PeerlessTransportFixture())
                .stateMachine(state)
                .commandCodec(CODEC)
                .mode(RaftNodeMode.durable(durable.wal(), durable.snapshots()))
                .snapshotEnabled(false)
                .electionTimeout(60_000)
                .heartbeatInterval(60_000)
                .build();
    }

    /** A leader of the next term appending index 5 directly after the conflicting snapshot boundary. */
    private static AppendEntriesRequest appendAfterBoundary() {
        return AppendEntriesRequest.newBuilder()
                .setTerm(4).setLeaderId("leader-1")
                .setPrevLogIndex(4).setPrevLogTerm(99).setLeaderCommit(5)
                .addEntries(dev.mars.qraft.raft.grpc.LogEntry.newBuilder()
                        .setTerm(4).setIndex(5)
                        .setData(ByteString.copyFrom(entry(5, 4, "key-5", "after-recovery").payload())))
                .build();
    }

    /** The term-3 leader's heartbeat whose previous entry is key-4 at index 5, committing through it. */
    private static AppendEntriesRequest commitRecoveredEntry() {
        return AppendEntriesRequest.newBuilder()
                .setTerm(3).setLeaderId("leader-1")
                .setPrevLogIndex(5).setPrevLogTerm(2).setLeaderCommit(5)
                .build();
    }

    private void awaitApplied(long index) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (await(node.status()).lastApplied() < index && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(index, await(node.status()).lastApplied());
    }

    private void assertDurableState(long snapshotIndex, long snapshotTerm, List<Long> walIndexes)
            throws Exception {
        try (FileSnapshotStore snapshots = new FileSnapshotStore()) {
            snapshots.open(directory).get(10, TimeUnit.SECONDS);
            SnapshotStore.SnapshotData snapshot = snapshots.loadLatest()
                    .get(10, TimeUnit.SECONDS).orElseThrow();
            assertEquals(snapshotIndex, snapshot.lastIncludedIndex());
            assertEquals(snapshotTerm, snapshot.lastIncludedTerm());
        }
        try (FileRaftStorage wal = wal()) {
            wal.open(directory).get(10, TimeUnit.SECONDS);
            assertEquals(walIndexes, wal.replayLog().get(10, TimeUnit.SECONDS).stream()
                    .map(RaftStorage.LogEntryData::index).toList());
        }
    }

    /** The follower's WAL: its bootstrap configuration, then key-1 to key-4 at indexes 2 to 5. */
    private void seedWal() throws Exception {
        try (FileRaftStorage wal = wal()) {
            wal.open(directory).get(10, TimeUnit.SECONDS);
            wal.updateMetadata(3, Optional.of("follower-1")).get(10, TimeUnit.SECONDS);
            wal.appendEntries(List.of(
                    ManualRaftClusterFixture.bootstrapEntry(MEMBERS),
                    entry(2, 1, "key-1", "one"),
                    entry(3, 1, "key-2", "two"),
                    entry(4, 2, "key-3", "three"),
                    entry(5, 2, "key-4", "four"))).get(10, TimeUnit.SECONDS);
            wal.sync().get(10, TimeUnit.SECONDS);
        }
    }

    private ProcessResult runCrashWriter(String checkpoint) throws Exception {
        String executable = System.getProperty("os.name", "").startsWith("Windows")
                ? "java.exe" : "java";
        Path java = Path.of(System.getProperty("java.home"), "bin", executable);
        String classPath = System.getProperty(
                "surefire.test.class.path", System.getProperty("java.class.path"));
        Path outputFile = directory.resolve("installed-snapshot-crash-writer.log");
        Process process = new ProcessBuilder(
                java.toString(), "-cp", classPath,
                InstalledSnapshotCrashWriterFixture.class.getName(),
                directory.toString(), checkpoint)
                .redirectErrorStream(true)
                .redirectOutput(outputFile.toFile())
                .start();
        boolean exited = process.waitFor(15, TimeUnit.SECONDS);
        if (!exited) {
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
            throw new AssertionError("installed-snapshot crash writer did not reach "
                    + checkpoint + ":\n" + Files.readString(outputFile, StandardCharsets.UTF_8));
        }
        String output = Files.readString(outputFile, StandardCharsets.UTF_8);
        SubprocessOutputAuditHelper.requireNoErrors("installed-snapshot-crash-writer", output);
        return new ProcessResult(process.exitValue(), output);
    }

    private FileRaftStorage wal() {
        return new FileRaftStorage(RaftStorageConfig.builder()
                .dataDir(directory)
                .syncEnabled(true)
                .build());
    }

    private static RaftStorage.LogEntryData entry(
            long index, long term, String key, String value) {
        RaftCommand command =
                RaftTestCommandsHelper.put(key, value);
        return new RaftStorage.LogEntryData(index, term, CODEC.serialize(command));
    }

    private record ProcessResult(int exitCode, String output) { }
}
