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

import dev.mars.qraft.raft.api.SnapshotStore;
import dev.mars.qraft.testing.fault.InjectedFaultFixture;
import dev.mars.qraft.testing.fault.IntentionalErrorFixture;
import dev.mars.raftlog.storage.RaftStorage;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Test storage fixture whose next sync waits for the test, so an append stays in a follower's transition sequencer,
 * as one does behind a slow disk. Everything else is {@link TestRaftStorageFixture}'s, completed at once.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-12-12
 * @version 1.0
 */
final class SyncGatedRaftStorageFixture implements RaftStorage, SnapshotStore {
    private final TestRaftStorageFixture delegate = new TestRaftStorageFixture();
    private volatile CompletableFuture<Void> nextSyncGate;
    private volatile CompletableFuture<Void> blockedSync;
    private volatile CompletableFuture<Void> syncEntered;

    /** Makes the next sync wait until {@link #releaseBlockedSync} or {@link #failBlockedSync}. */
    void blockNextSync() {
        nextSyncGate = new CompletableFuture<>();
        syncEntered = new CompletableFuture<>();
    }

    /** Waits, up to ten seconds, until a sync has reached the gate. */
    void awaitBlockedSync() {
        try {
            syncEntered.get(10, TimeUnit.SECONDS);
        } catch (Exception error) {
            throw new AssertionError("sync did not reach its gate", error);
        }
    }

    /** Lets the held sync complete; does nothing when no sync is held. */
    void releaseBlockedSync() {
        CompletableFuture<Void> blocked = blockedSync;
        if (blocked != null) blocked.complete(null);
    }

    /** Fails the held sync with an outcome the follower cannot know, which fences it. */
    void failBlockedSync() {
        blockedSync.completeExceptionally(new IllegalStateException("uncertain sync outcome",
                new InjectedFaultFixture(IntentionalErrorFixture.RAFT_WAL_TRANSITION_FAILURE,
                        "uncertain sync outcome")));
    }

    @Override public CompletableFuture<Void> open(Path dataDir) { return delegate.open(dataDir); }
    @Override public CompletableFuture<Void> updateMetadata(long term, Optional<String> votedFor) {
        return delegate.updateMetadata(term, votedFor);
    }
    @Override public CompletableFuture<PersistentMeta> loadMetadata() { return delegate.loadMetadata(); }
    @Override public CompletableFuture<Void> appendEntries(List<LogEntryData> entries) {
        return delegate.appendEntries(entries);
    }
    @Override public CompletableFuture<Void> truncateSuffix(long fromIndex) { return delegate.truncateSuffix(fromIndex); }
    @Override public CompletableFuture<Void> truncatePrefix(long toIndex) { return delegate.truncatePrefix(toIndex); }
    @Override public CompletableFuture<Void> sync() {
        CompletableFuture<Void> persisted = delegate.sync();
        CompletableFuture<Void> gate = nextSyncGate;
        if (gate == null) return persisted;
        nextSyncGate = null;
        blockedSync = gate;
        syncEntered.complete(null);
        return persisted.thenCompose(ignored -> gate);
    }
    @Override public CompletableFuture<List<LogEntryData>> replayLog() { return delegate.replayLog(); }
    @Override public CompletableFuture<Void> saveAtomically(SnapshotData snapshot) {
        return delegate.saveAtomically(snapshot);
    }
    @Override public CompletableFuture<Optional<SnapshotData>> loadLatest() { return delegate.loadLatest(); }
    @Override public void close() { delegate.close(); }
    @Override public CompletableFuture<Void> closeAsync() { return SnapshotStore.super.closeAsync(); }
}
