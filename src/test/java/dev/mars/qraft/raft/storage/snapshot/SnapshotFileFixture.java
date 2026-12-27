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

import dev.mars.qraft.raft.api.SnapshotStore.SnapshotData;

import java.nio.ByteBuffer;
import java.util.zip.CRC32C;

/**
 * Builds legacy snapshot files and changes published bytes for store and node recovery tests.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-12-27
 * @version 1.0
 */
public final class SnapshotFileFixture {
    private SnapshotFileFixture() { }

    /** The original file began with the index and term, without a magic number or version. */
    public static byte[] legacy(SnapshotData snapshot) {
        byte[] data = snapshot.data();
        ByteBuffer file = ByteBuffer.allocate(2 * Long.BYTES + Integer.BYTES + data.length + Integer.BYTES);
        file.putLong(snapshot.lastIncludedIndex()).putLong(snapshot.lastIncludedTerm()).putInt(data.length).put(data);
        return withChecksum(file.array());
    }

    /** Keep the checksum valid when the header alone should cause rejection. */
    static byte[] withChecksum(byte[] file) {
        int offset = file.length - Integer.BYTES;
        CRC32C crc = new CRC32C();
        crc.update(file, 0, offset);
        ByteBuffer.wrap(file).putInt(offset, (int) crc.getValue());
        return file;
    }

    /** Flip just the final payload bit, leaving the stored checksum intact. */
    public static void damagePayload(byte[] file) {
        file[file.length - Integer.BYTES - 1] ^= 1;
    }
}
