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
import dev.mars.qraft.raft.storage.RaftStorageFactory;
import dev.mars.qraft.common.async.RaftExecutorsFixture;
import dev.mars.qraft.state.ProtobufRaftCommandCodec;
import dev.mars.qraft.state.QraftStateStore;
import dev.mars.qraft.testing.fault.IntentionalErrorsHelper;
import dev.mars.qraft.testing.fault.SubprocessOutputAuditHelper;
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
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static dev.mars.qraft.raft.RaftAwaitHelper.await;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Crash-recovery tests for {@link RaftNode} after WAL truncate, append and sync checkpoints on real
 * {@link FileRaftStorage}, plus higher-term appends and WAL release on stop.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-09-14
 * @version 1.0
 */
class RaftNodeRealStorageRecoveryTest {
    private static final ProtobufRaftCommandCodec CODEC = new ProtobufRaftCommandCodec();
    private static final Set<String> MEMBERS = Set.of("node-1");
    /** The index of the obsolete entry the crash writer replaces; the bootstrap configuration is index 1. */
    private static final long REPLACEMENT_INDEX = 4;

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

    @Test
    void restartAfterSuffixTruncationRecoversTheRetainedPrefix() throws Exception {
        verifyRecovery(RealStorageCrashWriterFixture.Checkpoint.AFTER_TRUNCATE,
                List.of(1L, 2L, 3L), List.of(0L, 1L, 1L), 3, false);
    }

    @Test
    void restartAfterReplacementAppendRecoversTheWrittenReplacement() throws Exception {
        verifyRecovery(RealStorageCrashWriterFixture.Checkpoint.AFTER_APPEND,
                List.of(1L, 2L, 3L, 4L), List.of(0L, 1L, 1L, 2L), 4, true);
    }

    @Test
    void restartAfterStorageSyncRecoversTheDurableReplacement() throws Exception {
        verifyRecovery(RealStorageCrashWriterFixture.Checkpoint.AFTER_SYNC,
                List.of(1L, 2L, 3L, 4L), List.of(0L, 1L, 1L, 2L), 4, true);
    }

    @Test
    void higherTermAppendCompletesThroughTheRealWalExecutor() throws Exception {
        RaftStorageFactory.DurableStorage durable = await(
                RaftStorageFactory.createDurable(directory, true));
        durable.wal().updateMetadata(1, Optional.empty()).get(10, TimeUnit.SECONDS);
        runtime = RaftExecutorsFixture.create();
        node = RaftNode.builder()
                .stateLoop(runtime.stateLoop()).blockingTasks(runtime.blockingTasks())
                .nodeId("node-1")
                .serverId(ManualRaftClusterFixture.serverIdOf("node-1"))
                .initialConfiguration(ManualRaftClusterFixture.configurationOf(Set.of("node-1", "leader-1")))
                .clusterNodes(Set.of("node-1", "leader-1"))
                .transport(new PeerlessTransportFixture())
                .stateMachine(new QraftStateStore())
                .commandCodec(CODEC)
                .mode(RaftNodeMode.durable(durable.wal(), durable.snapshots()))
                .snapshotEnabled(false)
                .electionTimeout(60_000)
                .heartbeatInterval(60_000)
                .build();
        await(node.start());

        AppendEntriesResponse response = await(node.handleAppendEntriesRequest(
                AppendEntriesRequest.newBuilder()
                        .setTerm(2)
                        .setLeaderId("leader-1")
                        .setPrevLogIndex(1)
                        .setPrevLogTerm(0)
                        .addEntries(dev.mars.qraft.raft.grpc.LogEntry.newBuilder()
                                .setTerm(2)
                                .setData(ByteString.copyFrom(encodePut("real-wal", "ok")))
                                .build())
                        .build()));

        assertTrue(response.getSuccess());
        assertEquals(2, node.getCurrentTerm());
        assertEquals(2, node.getLastLogIndex(), "after the bootstrap configuration at index 1");
        assertFalse(node.isFenced());
    }

    /**
     * A crash mid-write leaves a structurally incomplete final record. Recovery repairs it and keeps
     * every complete record before it (design section 10.5).
     */
    @Test
    void aTornFinalRecordIsRepairedAndEveryCompleteRecordRecovers() throws Exception {
        seedWal();
        Path log = directory.resolve("raft.log");
        byte[] bytes = Files.readAllBytes(log);
        Files.write(log, java.util.Arrays.copyOf(bytes, bytes.length - 3));

        QraftStateStore state = new QraftStateStore();
        node = singleNode(state);
        await(node.start());

        assertTrue(node.isRunning());
        assertEquals(3, node.getLastApplied(),
                "the bootstrap configuration and the two complete records are recovered and applied");
        assertEquals("one", RaftTestCommandsHelper.valueOf(state, "retained-1"));
        assertEquals("two", RaftTestCommandsHelper.valueOf(state, "retained-2"));
        assertEquals(null, RaftTestCommandsHelper.valueOf(state, "obsolete"), "the torn record is not applied");
    }

    /**
     * A complete record whose checksum fails is not a torn write: it may be acknowledged data. The
     * node must refuse to start and must leave the log byte for byte as it found it, rather than
     * repair it by discarding the record (design section 10.5).
     */
    @Test
    void aCorruptCompleteRecordFailsStartupAndLeavesTheLogUntouched() throws Exception {
        IntentionalErrorsHelper.expect(dev.mars.qraft.testing.fault.IntentionalErrorFixture.WAL_AMBIGUOUS_CORRUPTION, 1);
        IntentionalErrorsHelper.expect(
                dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_RECOVERY_AMBIGUOUS_CORRUPTION, 2);
        seedWal();
        Path log = directory.resolve("raft.log");
        byte[] bytes = Files.readAllBytes(log);
        bytes[bytes.length / 2] ^= 0x01;
        Files.write(log, bytes);
        node = singleNode(new QraftStateStore());
        java.util.concurrent.ExecutionException failure = org.junit.jupiter.api.Assertions.assertThrows(
                java.util.concurrent.ExecutionException.class,
                () -> node.start().get(10, TimeUnit.SECONDS));

        Throwable cause = failure;
        while (cause != null && !(cause instanceof FileRaftStorage.CorruptLogException)) cause = cause.getCause();
        assertTrue(cause instanceof FileRaftStorage.CorruptLogException, failure.toString());
        assertFalse(node.isRunning());
        await(node.stop());
        node = null;
        org.junit.jupiter.api.Assertions.assertArrayEquals(bytes, Files.readAllBytes(log),
                "a corrupt log is evidence, never rewritten by recovery");
    }

    private RaftNode singleNode(QraftStateStore state) {
        RaftStorageFactory.DurableStorage durable = await(
                RaftStorageFactory.createDurable(directory, true));
        runtime = RaftExecutorsFixture.create();
        return RaftNode.builder()
                .stateLoop(runtime.stateLoop()).blockingTasks(runtime.blockingTasks())
                .nodeId("node-1")
                .serverId(ManualRaftClusterFixture.serverIdOf("node-1"))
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

    @Test
    void stopCompletionReleasesWalForImmediateReopen() {
        RaftStorageFactory.DurableStorage durable = await(
                RaftStorageFactory.createDurable(directory, true));
        runtime = RaftExecutorsFixture.create();
        node = RaftNode.builder()
                .stateLoop(runtime.stateLoop()).blockingTasks(runtime.blockingTasks())
                .nodeId("node-1")
                .clusterNodes(Set.of("node-1"))
                .transport(new PeerlessTransportFixture())
                .stateMachine(new QraftStateStore())
                .commandCodec(CODEC)
                .mode(RaftNodeMode.durable(durable.wal(), durable.snapshots()))
                .snapshotEnabled(false)
                .electionTimeout(60_000)
                .heartbeatInterval(60_000)
                .build();
        await(node.start());

        await(node.stop());
        node = null;

        RaftStorageFactory.DurableStorage reopened = await(
                RaftStorageFactory.createDurable(directory, true));
        reopened.snapshots().closeAsync().join();
        reopened.wal().closeAsync().join();
    }

    private void verifyRecovery(
            RealStorageCrashWriterFixture.Checkpoint checkpoint,
            List<Long> expectedIndexes,
            List<Long> expectedTerms,
            long expectedLastApplied,
            boolean expectReplacement) throws Exception {
        seedWal();
        byte[] replacementPayload = encodePut("replacement", "new");
        ProcessResult crash = runCrashWriter(checkpoint, replacementPayload);
        assertEquals(RealStorageCrashWriterFixture.HALT_EXIT_CODE, crash.exitCode(), crash.output());

        try (FileRaftStorage reopened = storage()) {
            reopened.open(directory).get(10, TimeUnit.SECONDS);
            assertEquals(new RaftStorage.PersistentMeta(2, Optional.of("node-1")),
                    reopened.loadMetadata().get(10, TimeUnit.SECONDS));
            List<RaftStorage.LogEntryData> recovered = reopened.replayLog().get(10, TimeUnit.SECONDS);
            assertEquals(expectedIndexes, recovered.stream().map(RaftStorage.LogEntryData::index).toList());
            assertEquals(expectedTerms, recovered.stream().map(RaftStorage.LogEntryData::term).toList());
        }

        RaftStorageFactory.DurableStorage durable = await(
                RaftStorageFactory.createDurable(directory, true));
        runtime = RaftExecutorsFixture.create();
        QraftStateStore state = new QraftStateStore();
        node = RaftNode.builder()
                .stateLoop(runtime.stateLoop()).blockingTasks(runtime.blockingTasks())
                .nodeId("node-1")
                .serverId(ManualRaftClusterFixture.serverIdOf("node-1"))
                .clusterNodes(MEMBERS)
                .transport(new PeerlessTransportFixture())
                .stateMachine(state)
                .commandCodec(CODEC)
                .mode(RaftNodeMode.durable(durable.wal(), durable.snapshots()))
                .snapshotEnabled(false)
                .electionTimeout(10_000)
                .heartbeatInterval(10_000)
                .build();

        await(node.start());

        assertTrue(node.isRunning());
        assertEquals(2, node.getCurrentTerm());
        assertEquals(0, node.getSnapshotLastIndex());
        assertEquals(expectedLastApplied, node.getLastApplied());
        assertEquals("one", RaftTestCommandsHelper.valueOf(state, "retained-1"));
        assertEquals("two", RaftTestCommandsHelper.valueOf(state, "retained-2"));
        assertEquals(expectReplacement, "new".equals(RaftTestCommandsHelper.valueOf(state, "replacement")));
        assertNotEquals("old", RaftTestCommandsHelper.valueOf(state, "obsolete"),
                "the truncated suffix must never be resurrected");
    }

    private void seedWal() throws Exception {
        try (FileRaftStorage wal = storage()) {
            wal.open(directory).get(10, TimeUnit.SECONDS);
            wal.updateMetadata(2, Optional.of("node-1")).get(10, TimeUnit.SECONDS);
            wal.appendEntries(List.of(
                    ManualRaftClusterFixture.bootstrapEntry(MEMBERS),
                    entry(2, 1, "retained-1", "one"),
                    entry(3, 1, "retained-2", "two"),
                    entry(REPLACEMENT_INDEX, 1, "obsolete", "old"))).get(10, TimeUnit.SECONDS);
            wal.sync().get(10, TimeUnit.SECONDS);
        }
    }

    private ProcessResult runCrashWriter(
            RealStorageCrashWriterFixture.Checkpoint checkpoint,
            byte[] replacementPayload) throws Exception {
        String executable = System.getProperty("os.name", "").startsWith("Windows")
                ? "java.exe" : "java";
        Path java = Path.of(System.getProperty("java.home"), "bin", executable);
        String classPath = System.getProperty(
                "surefire.test.class.path", System.getProperty("java.class.path"));
        Path outputFile = directory.resolve("crash-writer.log");
        Process process = new ProcessBuilder(
                java.toString(),
                "-cp", classPath,
                RealStorageCrashWriterFixture.class.getName(),
                directory.toString(),
                checkpoint.name(),
                Base64.getEncoder().encodeToString(replacementPayload),
                Long.toString(REPLACEMENT_INDEX))
                .redirectErrorStream(true)
                .redirectOutput(outputFile.toFile())
                .start();
        boolean exited = process.waitFor(10, TimeUnit.SECONDS);
        if (!exited) {
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
            throw new AssertionError("crash writer did not reach " + checkpoint + ":\n"
                    + Files.readString(outputFile, StandardCharsets.UTF_8));
        }
        String output = Files.readString(outputFile, StandardCharsets.UTF_8);
        SubprocessOutputAuditHelper.requireNoErrors("crash-writer", output);
        return new ProcessResult(process.exitValue(), output);
    }

    private FileRaftStorage storage() {
        return new FileRaftStorage(RaftStorageConfig.builder()
                .dataDir(directory)
                .syncEnabled(true)
                .build());
    }

    private static RaftStorage.LogEntryData entry(
            long index, long term, String key, String value) {
        return new RaftStorage.LogEntryData(index, term, encodePut(key, value));
    }

    private static byte[] encodePut(String key, String value) {
        return CODEC.serialize(RaftTestCommandsHelper.put(key, value));
    }

    private record ProcessResult(int exitCode, String output) {
    }
}
