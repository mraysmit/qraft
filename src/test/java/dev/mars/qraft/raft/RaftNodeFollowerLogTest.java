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
import com.google.protobuf.ByteString;
import dev.mars.qraft.raft.grpc.AppendEntriesRequest;
import dev.mars.qraft.raft.grpc.AppendEntriesResponse;
import dev.mars.qraft.common.async.RaftExecutorsFixture;
import dev.mars.qraft.state.ProtobufRaftCommandCodec;
import dev.mars.qraft.state.QraftStateStore;
import dev.mars.qraft.testing.LogCapturesHelper;
import dev.mars.raftlog.storage.AppendPlan;
import dev.mars.qraft.testing.RaftTestCommandsHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests a follower's own log: it reports and commits only the entries a request verified, never a stale
 * uncommitted tail from an earlier term; it compacts its log on its own snapshot schedule; and it accepts
 * an append whose previous entry lies inside its snapshot, because everything a snapshot covers is
 * committed and identical on the leader; and it plans an append from the entries the request overlaps, not its
 * whole log.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-09-27
 * @version 1.2
 */
class RaftNodeFollowerLogTest {
    private static final long SNAPSHOT_INTERVAL_MS = 200;
    private static final ProtobufRaftCommandCodec CODEC = new ProtobufRaftCommandCodec();

    private final QraftStateStore store = new QraftStateStore();
    private RaftExecutorsFixture runtime;
    private ManualRaftTimersHelper timers;
    private RaftNode follower;

    @AfterEach
    void stop() throws Exception {
        if (follower != null) follower.stop().get(10, TimeUnit.SECONDS);
        if (runtime != null) runtime.close().get(10, TimeUnit.SECONDS);
    }

    @Test
    void aFollowerReportsAndCommitsOnlyWhatTheRequestVerifiedNeverAStaleTail() throws Exception {
        startFollower();
        // Term 1: entries 2 to 4 follow the bootstrap configuration, but only entry 2 commits before that
        // leader is lost.
        assertTrue(append(1, 1, 0, 2, "k1", "k2-stale", "k3-stale").getSuccess());

        // Term 2: the new leader's log is only [1, 2], so its heartbeat verifies no more than entry 2.
        AppendEntriesResponse heartbeat = append(2, 2, 1, 4);

        assertTrue(heartbeat.getSuccess());
        assertEquals(2, heartbeat.getMatchIndex(),
                "reporting the stale tail would let the new leader count this follower for entries it lacks");
        assertEquals(2, follower.getCommitIndex(), "a follower commits no further than the request verified");
        assertEquals(Optional.empty(), RaftTestCommandsHelper.find(store, "k2-stale"),
                "a stale uncommitted entry is never applied");
    }

    @Test
    void aFollowerCompactsItsOwnLogOnTheSnapshotSchedule() throws Exception {
        startFollower();
        assertTrue(append(1, 1, 0, 4, "k1", "k2", "k3").getSuccess());

        assertTrue(timers.hasPeriodic(SNAPSHOT_INTERVAL_MS), "a follower schedules snapshots as a leader does");
        timers.firePeriodic(SNAPSHOT_INTERVAL_MS);

        awaitSnapshotAt(4);
        assertEquals(Optional.of("k3"), RaftTestCommandsHelper.find(store, "k3"));
    }

    @Test
    void aFollowerAcceptsAnAppendWhosePreviousEntryIsInsideItsSnapshot() throws Exception {
        startFollower();
        assertTrue(append(1, 1, 0, 4, "k1", "k2", "k3").getSuccess());
        timers.firePeriodic(SNAPSHOT_INTERVAL_MS);
        awaitSnapshotAt(4);

        // A retransmission from before the snapshot, carrying entries it covers and one new entry.
        AppendEntriesResponse overlapping = append(1, 2, 1, 5, "k2", "k3", "k4");
        assertTrue(overlapping.getSuccess(), "entries a snapshot covers are committed and match the leader");
        assertEquals(5, overlapping.getMatchIndex());
        assertEquals(5, follower.getCommitIndex());
        assertEquals(Optional.of("k4"), RaftTestCommandsHelper.find(store, "k4"));

        AppendEntriesResponse staleHeartbeat = append(1, 3, 1, 5);
        assertTrue(staleHeartbeat.getSuccess());
        assertEquals(4, staleHeartbeat.getMatchIndex(),
                "a heartbeat inside the snapshot verifies the log only through the snapshot boundary");
        assertFalse(follower.isFenced());
    }

    /**
     * A follower compares a request only with the entries it overlaps and the one before them, as hashicorp/raft
     * does; building the whole log for each heartbeat made the cost of every AppendEntries grow with the log.
     */
    @Test
    void aHeartbeatToAFollowerWithALongLogIsPlannedFromThePreviousEntryAlone() throws Exception {
        startFollower();
        String[] keys = new String[50];
        for (int i = 0; i < keys.length; i++) keys[i] = "k" + (i + 2);
        assertTrue(append(1, 1, 0, 1, keys).getSuccess());

        List<String> plans = plannedWhile(() -> assertTrue(append(1, 51, 1, 51).getSuccess()));

        assertEquals(List.of("Calculating append plan: startIndex=52, incomingEntries=0, currentLog=1, "
                + "compactionBoundary=50"), plans);
        assertEquals(51, follower.getCommitIndex());
    }

    /** The plan sees only the entries the request overlaps; the tail it replaces is still removed whole. */
    @Test
    void aConflictBehindALongUncommittedTailStillReplacesTheWholeTail() throws Exception {
        startFollower();
        String[] stale = new String[40];
        for (int i = 0; i < stale.length; i++) stale[i] = "stale" + (i + 2);
        assertTrue(append(1, 1, 0, 1, stale).getSuccess());

        AppendEntriesResponse replaced = append(2, 1, 0, 3, "new2", "new3");

        assertTrue(replaced.getSuccess());
        assertEquals(3, replaced.getMatchIndex());
        assertEquals(3, follower.getCommitIndex());
        assertEquals(Optional.of("new3"), RaftTestCommandsHelper.find(store, "new3"));
        assertEquals(Optional.empty(), RaftTestCommandsHelper.find(store, "stale2"),
                "a replaced entry is never applied");
        AppendEntriesResponse beyond = append(2, 41, 1, 3);
        assertFalse(beyond.getSuccess(), "the replaced tail is gone: entry 41 is no longer held");
    }

    /** The append plans calculated while {@code action} runs, as raftlog's AppendPlan reports them at DEBUG. */
    private static List<String> plannedWhile(ThrowingRunnable action) throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(AppendPlan.class);
        Level level = logger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.setLevel(Level.DEBUG);
        logger.addAppender(appender);
        try {
            action.run();
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(level);
        }
        return LogCapturesHelper.snapshot(appender).stream().map(ILoggingEvent::getFormattedMessage)
                .filter(message -> message.startsWith("Calculating append plan")).toList();
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    /**
     * Starts a bootstrapped follower: its log begins with the configuration at index 1 in term 0, as a real
     * leader's does, so every entry the test sends follows it.
     */
    private void startFollower() throws Exception {
        runtime = RaftExecutorsFixture.create();
        timers = new ManualRaftTimersHelper(runtime);
        TestRaftStorageFixture storage = new TestRaftStorageFixture();
        storage.open(null).join();
        Set<String> members = Set.of("follower", "leader", "other");
        follower = RaftNode.builder().stateLoop(runtime.stateLoop()).blockingTasks(runtime.blockingTasks()).nodeId("follower")
                .serverId(ManualRaftClusterFixture.serverIdOf("follower"))
                .initialConfiguration(ManualRaftClusterFixture.configurationOf(members))
                .clusterNodes(members)
                .transport(new InMemoryTransportSimulatorFixture("follower"))
                .stateMachine(store).commandCodec(CODEC)
                .mode(RaftNodeMode.durable(storage, storage))
                .snapshotEnabled(true).snapshotThreshold(1).snapshotCheckInterval(SNAPSHOT_INTERVAL_MS)
                .electionTimeout(60_000).heartbeatInterval(50).timerScheduler(timers).build();
        follower.start().get(10, TimeUnit.SECONDS);
    }

    /** Sends one AppendEntries whose entries follow {@code prevIndex} and each put {@code key=key}. */
    private AppendEntriesResponse append(long term, long prevIndex, long prevTerm, long leaderCommit,
                                         String... keys) throws Exception {
        AppendEntriesRequest.Builder request = AppendEntriesRequest.newBuilder().setTerm(term).setLeaderId("leader")
                .setPrevLogIndex(prevIndex).setPrevLogTerm(prevTerm).setLeaderCommit(leaderCommit);
        long index = prevIndex;
        for (String key : keys) {
            index++;
            byte[] data = CODEC.serialize(RaftTestCommandsHelper.put(key, key));
            request.addEntries(dev.mars.qraft.raft.grpc.LogEntry.newBuilder()
                    .setTerm(term).setIndex(index).setData(ByteString.copyFrom(data)));
        }
        return follower.handleAppendEntriesRequest(request.build())
                .get(10, TimeUnit.SECONDS);
    }

    /** Waits until the follower, read on its own state loop, has compacted through {@code index}. */
    private void awaitSnapshotAt(long index) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        long snapshotIndex = snapshotIndexOnLoop();
        while (snapshotIndex != index && System.nanoTime() < deadline) snapshotIndex = snapshotIndexOnLoop();
        assertEquals(index, snapshotIndex, "the follower compacts every applied entry");
    }

    private long snapshotIndexOnLoop() throws Exception {
        CompletableFuture<Long> read = new CompletableFuture<>();
        runtime.runOnContext(ignored -> read.complete(follower.getSnapshotLastIndex()));
        return read.get(10, TimeUnit.SECONDS);
    }
}
