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

package dev.mars.qraft.raft.storage.snapshot;

import dev.mars.qraft.raft.api.SnapshotStore;
import dev.mars.qraft.raft.api.SnapshotStore.PublicationOutcome;
import dev.mars.qraft.raft.api.SnapshotStore.SnapshotData;
import dev.mars.qraft.raft.api.SnapshotStore.SnapshotPublicationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link FileSnapshotStore} persistence across reopen, publication outcomes on failure
 * before or after the atomic move, and setting an unpublished first snapshot aside. Corrupt published
 * files are refused and preserved. A legacy snapshot stays intact until the next successful publication.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-09-12
 * @version 1.0
 */
class FileSnapshotStoreTest {
    @Test
    void reopeningAnOpenStoreIsHarmlessAndEveryCloseWaitsForTheSameShutdown() throws Exception {
        FileSnapshotStore store = new FileSnapshotStore();
        try {
            ExecutionException unopened = assertThrows(ExecutionException.class,
                    () -> store.loadLatest().get(10, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, unopened.getCause());
            store.open(directory).get(10, TimeUnit.SECONDS);
            store.open(directory).get(10, TimeUnit.SECONDS);
            assertTrue(store.loadLatest().get(10, TimeUnit.SECONDS).isEmpty());
        } finally {
            var shutdown = store.closeAsync();
            assertEquals(shutdown, store.closeAsync());
            shutdown.get(10, TimeUnit.SECONDS);
        }
    }

    private static final int VERSION_OFFSET = Integer.BYTES;
    private static final int INDEX_OFFSET = VERSION_OFFSET + Short.BYTES;
    private static final int TERM_OFFSET = INDEX_OFFSET + Long.BYTES;
    private static final int LENGTH_OFFSET = TERM_OFFSET + Long.BYTES;
    private static final int HEADER_SIZE = LENGTH_OFFSET + Integer.BYTES;
    private static final String INVALID_BOUNDARY = "Corrupt snapshot.dat: invalid boundary or data length";

    @TempDir
    Path directory;

    @Test
    void fileShorterThanTheSmallestHeaderAndChecksumIsRefused() throws Exception {
        int minimum = 2 * Long.BYTES + 2 * Integer.BYTES;
        assertRefused(Arrays.copyOf(publishedFile(), minimum - 1), "Corrupt snapshot.dat: file too short");
    }

    @Test
    void currentMagicWithAnIncompleteLengthFieldIsRefused() throws Exception {
        assertRefused(Arrays.copyOf(publishedFile(), HEADER_SIZE - 1), "Corrupt snapshot.dat: incomplete header");
    }

    @Test
    void unsupportedVersionIsRefusedEvenWithAValidChecksum() throws Exception {
        byte[] file = publishedFile();
        ByteBuffer.wrap(file).putShort(VERSION_OFFSET, Short.MAX_VALUE);
        assertRefused(SnapshotFileFixture.withChecksum(file), "Unsupported snapshot file version: " + Short.MAX_VALUE);
    }

    @Test
    void negativeIndexIsRefused() throws Exception {
        byte[] file = publishedFile();
        ByteBuffer.wrap(file).putLong(INDEX_OFFSET, -1);
        assertRefused(SnapshotFileFixture.withChecksum(file), INVALID_BOUNDARY);
    }

    @Test
    void negativeTermIsRefused() throws Exception {
        byte[] file = publishedFile();
        ByteBuffer.wrap(file).putLong(TERM_OFFSET, -1);
        assertRefused(SnapshotFileFixture.withChecksum(file), INVALID_BOUNDARY);
    }

    @Test
    void emptyPayloadIsRefusedEvenWhenTheFileSizeMatches() throws Exception {
        byte[] file = Arrays.copyOf(publishedFile(), HEADER_SIZE + Integer.BYTES);
        ByteBuffer.wrap(file).putInt(LENGTH_OFFSET, 0);
        assertRefused(SnapshotFileFixture.withChecksum(file), INVALID_BOUNDARY);
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 1, Integer.MAX_VALUE})
    void invalidDeclaredLengthIsRefusedBeforeReadingThePayload(int length) throws Exception {
        byte[] file = publishedFile();
        ByteBuffer.wrap(file).putInt(LENGTH_OFFSET, length);
        assertRefused(SnapshotFileFixture.withChecksum(file), INVALID_BOUNDARY);
    }

    @Test
    void aByteAfterTheChecksumIsRefused() throws Exception {
        byte[] file = publishedFile();
        assertRefused(Arrays.copyOf(file, file.length + 1), INVALID_BOUNDARY);
    }

    @Test
    void aSingleChangedPayloadBitFailsTheChecksum() throws Exception {
        byte[] file = publishedFile();
        SnapshotFileFixture.damagePayload(file);
        assertRefused(file, "Corrupt snapshot.dat: CRC mismatch");
    }

    @Test
    void legacySnapshotIsReadUnchangedAndTheNextSavePublishesTheCurrentFormat() throws Exception {
        Path published = directory.resolve("snapshot.dat");
        SnapshotData original = new SnapshotData("legacy".getBytes(StandardCharsets.UTF_8), 42, 7);
        byte[] legacy = SnapshotFileFixture.legacy(original);
        Files.write(published, legacy);
        SnapshotData replacement = new SnapshotData("replacement".getBytes(StandardCharsets.UTF_8), 43, 8);
        FileSnapshotStore store = new FileSnapshotStore();
        try {
            store.open(directory).get(10, TimeUnit.SECONDS);
            assertSnapshot(original, store.loadLatest().get(10, TimeUnit.SECONDS).orElseThrow());
            assertArrayEquals(legacy, Files.readAllBytes(published));
            store.saveAtomically(replacement).get(10, TimeUnit.SECONDS);
        } finally {
            store.closeAsync().get(10, TimeUnit.SECONDS);
        }

        ByteBuffer file = ByteBuffer.wrap(Files.readAllBytes(published));
        assertEquals(0x5152534E, file.getInt(), "QRSN magic");
        assertEquals(1, file.getShort(), "file version");
        FileSnapshotStore reopened = new FileSnapshotStore();
        try {
            reopened.open(directory).get(10, TimeUnit.SECONDS);
            assertSnapshot(replacement, reopened.loadLatest().get(10, TimeUnit.SECONDS).orElseThrow());
        } finally {
            reopened.closeAsync().get(10, TimeUnit.SECONDS);
        }
    }

    private static void assertSnapshot(SnapshotData expected, SnapshotData actual) {
        assertEquals(expected.lastIncludedIndex(), actual.lastIncludedIndex());
        assertEquals(expected.lastIncludedTerm(), actual.lastIncludedTerm());
        assertEquals(SnapshotStore.CURRENT_FORMAT_VERSION, actual.formatVersion());
        assertArrayEquals(expected.data(), actual.data());
    }

    private byte[] publishedFile() throws Exception {
        FileSnapshotStore writer = new FileSnapshotStore();
        try {
            writer.open(directory).get(10, TimeUnit.SECONDS);
            writer.saveAtomically(snapshot()).get(10, TimeUnit.SECONDS);
        } finally {
            writer.closeAsync().get(10, TimeUnit.SECONDS);
        }
        return Files.readAllBytes(directory.resolve("snapshot.dat"));
    }

    private void assertRefused(byte[] damaged, String reason) throws Exception {
        Path published = directory.resolve("snapshot.dat");
        Files.write(published, damaged);
        FileSnapshotStore reader = new FileSnapshotStore();
        try {
            reader.open(directory).get(10, TimeUnit.SECONDS);
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> reader.loadLatest().get(10, TimeUnit.SECONDS));
            assertEquals(reason, assertInstanceOf(IOException.class, failure.getCause()).getMessage());
        } finally {
            reader.closeAsync().get(10, TimeUnit.SECONDS);
        }
        assertArrayEquals(damaged, Files.readAllBytes(published), "keep the corrupt file intact for diagnosis");
    }

    @Test
    void snapshotSurvivesCloseAndReopen() throws Exception {
        byte[] state = "catalog-state".getBytes(StandardCharsets.UTF_8);

        try (FileSnapshotStore store = new FileSnapshotStore()) {
            store.open(directory).get(10, TimeUnit.SECONDS);
            assertTrue(store.loadLatest().get(10, TimeUnit.SECONDS).isEmpty());
            store.saveAtomically(new SnapshotData(state, 42, 7)).get(10, TimeUnit.SECONDS);
        }

        try (FileSnapshotStore reopened = new FileSnapshotStore()) {
            reopened.open(directory).get(10, TimeUnit.SECONDS);
            SnapshotData snapshot = reopened.loadLatest().get(10, TimeUnit.SECONDS).orElseThrow();
            assertArrayEquals(state, snapshot.data());
            assertEquals(42, snapshot.lastIncludedIndex());
            assertEquals(7, snapshot.lastIncludedTerm());
        }
    }

    @Test
    void failureBeforeAtomicMoveReportsNotPublished() throws Exception {
        try (FileSnapshotStore store = new FileSnapshotStore(checkpoint -> {
            if (checkpoint == FileSnapshotStore.PersistenceCheckpoint.AFTER_TEMPORARY_FORCE) {
                throw new IllegalStateException("fail before move");
            }
        })) {
            store.open(directory).get(10, TimeUnit.SECONDS);

            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> store.saveAtomically(snapshot()).get(10, TimeUnit.SECONDS));
            SnapshotPublicationException publicationFailure = assertInstanceOf(
                    SnapshotPublicationException.class, failure.getCause());

            assertEquals(PublicationOutcome.NOT_PUBLISHED, publicationFailure.outcome());
        }
    }

    @Test
    void failureAfterAtomicMoveReportsPublicationMayHaveOccurred() throws Exception {
        try (FileSnapshotStore store = new FileSnapshotStore(checkpoint -> {
            if (checkpoint == FileSnapshotStore.PersistenceCheckpoint.AFTER_ATOMIC_PUBLICATION) {
                throw new IllegalStateException("fail after move");
            }
        })) {
            store.open(directory).get(10, TimeUnit.SECONDS);

            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> store.saveAtomically(snapshot()).get(10, TimeUnit.SECONDS));
            SnapshotPublicationException publicationFailure = assertInstanceOf(
                    SnapshotPublicationException.class, failure.getCause());

            assertEquals(PublicationOutcome.PUBLICATION_MAY_HAVE_OCCURRED,
                    publicationFailure.outcome());
            assertTrue(store.loadLatest().get(10, TimeUnit.SECONDS).isPresent());
        }
    }

    @Test
    void unpublishedFirstSnapshotTemporaryFileIsSetAsideAndTheStoreOpensEmpty() throws Exception {
        Path temporary = directory.resolve("snapshot.dat.tmp");
        byte[] evidence = "incomplete-first-snapshot".getBytes(StandardCharsets.UTF_8);
        Files.write(temporary, evidence);

        try (FileSnapshotStore store = new FileSnapshotStore()) {
            store.open(directory).get(10, TimeUnit.SECONDS);
            assertTrue(store.loadLatest().get(10, TimeUnit.SECONDS).isEmpty(),
                    "an unpublished snapshot is never loaded");
        }
        assertFalse(Files.exists(temporary));
        assertFalse(Files.exists(directory.resolve("snapshot.dat")));
        assertArrayEquals(evidence, Files.readAllBytes(directory.resolve("snapshot.dat.interrupted")),
                "the unpublished snapshot is kept, unchanged, for diagnosis");
    }

    @Test
    void aSecondInterruptedFirstSnapshotReplacesTheOneSetAsideBefore() throws Exception {
        Path setAside = directory.resolve("snapshot.dat.interrupted");
        Files.write(setAside, "earlier".getBytes(StandardCharsets.UTF_8));
        Files.write(directory.resolve("snapshot.dat.tmp"), "later".getBytes(StandardCharsets.UTF_8));

        try (FileSnapshotStore store = new FileSnapshotStore()) {
            store.open(directory).get(10, TimeUnit.SECONDS);
        }

        assertArrayEquals("later".getBytes(StandardCharsets.UTF_8), Files.readAllBytes(setAside));
        try (var files = Files.list(directory)) {
            assertEquals(java.util.List.of("snapshot.dat.interrupted"),
                    files.map(file -> file.getFileName().toString()).toList(),
                    "one file is kept aside, however often a first snapshot is interrupted");
        }
    }

    @Test
    void aSnapshotSetAsideIsNeverLoadedAndLeavesLaterSnapshotsAlone() throws Exception {
        Path setAside = directory.resolve("snapshot.dat.interrupted");
        byte[] evidence = "incomplete-first-snapshot".getBytes(StandardCharsets.UTF_8);
        Files.write(setAside, evidence);

        try (FileSnapshotStore store = new FileSnapshotStore()) {
            store.open(directory).get(10, TimeUnit.SECONDS);
            assertTrue(store.loadLatest().get(10, TimeUnit.SECONDS).isEmpty());
            store.saveAtomically(snapshot()).get(10, TimeUnit.SECONDS);
        }
        try (FileSnapshotStore reopened = new FileSnapshotStore()) {
            reopened.open(directory).get(10, TimeUnit.SECONDS);
            assertEquals(1, reopened.loadLatest().get(10, TimeUnit.SECONDS).orElseThrow().lastIncludedIndex());
        }
        assertArrayEquals(evidence, Files.readAllBytes(setAside));
    }

    private static SnapshotData snapshot() {
        return new SnapshotData("state".getBytes(StandardCharsets.UTF_8), 1, 1);
    }
}
