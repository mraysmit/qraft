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

package dev.mars.qraft.state.kv;

import dev.mars.qraft.state.ProtobufRaftCommandCodec;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Checks whether a replicated value and its decoded copy can safely be used as keys.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-12-30
 * @version 1.0
 */
class KvValueSemanticsTest {
    private static final KvScope SCOPE = new KvScope("t", "n");
    private static final Instant NOW = Instant.parse("2026-12-30T00:00:00Z");

    @Test
    void distinctWritesStayDistinctAcrossSerialization() {
        byte[] value = {1};
        checkRoundTrip(KvCommand.set(SCOPE, "key", value, 0, null),
                KvCommand.set(KvScope.DEFAULT, "key", value, 0, null),
                KvCommand.set(SCOPE, "other", value, 0, null),
                KvCommand.set(SCOPE, "key", new byte[] {2}, 0, null),
                KvCommand.set(SCOPE, "key", value, 1, null),
                KvCommand.set(SCOPE, "key", value, 0, 0L));
        checkRoundTrip(KvCommand.unlock(SCOPE, "key", value, 0, "holder"),
                KvCommand.unlock(KvScope.DEFAULT, "key", value, 0, "holder"),
                KvCommand.unlock(SCOPE, "other", value, 0, "holder"),
                KvCommand.unlock(SCOPE, "key", new byte[] {2}, 0, "holder"),
                KvCommand.unlock(SCOPE, "key", value, 1, "holder"),
                KvCommand.unlock(SCOPE, "key", value, 0, "other"));
        checkRoundTrip(KvCommand.lock(SCOPE, "key", value, 0, "holder", NOW),
                KvCommand.lock(KvScope.DEFAULT, "key", value, 0, "holder", NOW),
                KvCommand.lock(SCOPE, "other", value, 0, "holder", NOW),
                KvCommand.lock(SCOPE, "key", new byte[] {2}, 0, "holder", NOW),
                KvCommand.lock(SCOPE, "key", value, 1, "holder", NOW),
                KvCommand.lock(SCOPE, "key", value, 0, "other", NOW),
                KvCommand.lock(SCOPE, "key", value, 0, "holder", NOW.plusMillis(1)));
    }

    private static void checkRoundTrip(KvCommand command, KvCommand... variants) {
        ProtobufRaftCommandCodec codec = new ProtobufRaftCommandCodec();
        KvCommand copy = (KvCommand) codec.deserialize(codec.serialize(command));
        assertEquals(command, copy);
        assertEquals(command.hashCode(), copy.hashCode());
        assertFalse(command.equals(null));
        for (KvCommand variant : variants) {
            assertNotEquals(variant, copy);
        }
    }

    @Test
    void snapshotEntriesDistinguishScopeHistoryAndOwnerAndCopyBytesInBothDirections() {
        byte[] bytes = {1};
        KvEntry entry = new KvEntry("t", "n", "k", bytes, 0, 2, 4, 1, "s");
        bytes[0] = 9;
        entry.value()[0] = 8;
        byte[] same = {1};
        KvEntry copy = new KvEntry("t", "n", "k", same, 0, 2, 4, 1, "s");
        assertEquals(entry, copy);
        assertEquals(entry.hashCode(), copy.hashCode());
        assertFalse(entry.equals(null));
        for (KvEntry different : List.of(
                new KvEntry("u", "n", "k", same, 0, 2, 4, 1, "s"),
                new KvEntry("t", "o", "k", same, 0, 2, 4, 1, "s"),
                new KvEntry("t", "n", "j", same, 0, 2, 4, 1, "s"),
                new KvEntry("t", "n", "k", null, 0, 2, 4, 1, "s"),
                new KvEntry("t", "n", "k", same, 1, 2, 4, 1, "s"),
                new KvEntry("t", "n", "k", same, 0, 1, 4, 1, "s"),
                new KvEntry("t", "n", "k", same, 0, 2, 5, 1, "s"),
                new KvEntry("t", "n", "k", same, 0, 2, 4, 2, "s"),
                new KvEntry("t", "n", "k", same, 0, 2, 4, 1, null))) {
            assertNotEquals(entry, different);
        }
    }

    @Test
    void writesAcceptEmptyValuesButRequireValidConditionsAndLockOwners() {
        assertArrayEquals(new byte[0], new KvCommand.Set(SCOPE, "key", null, 0, null).value());
        assertArrayEquals(new byte[0], new KvCommand.Lock(SCOPE, "key", null, 0, "s", NOW).value());
        assertArrayEquals(new byte[0], new KvCommand.Unlock(SCOPE, "key", null, 0, "s").value());
        assertThrows(IllegalArgumentException.class, () -> KvCommand.set(SCOPE, "key", null, 0, -1L));
        assertThrows(IllegalArgumentException.class, () -> KvCommand.delete(SCOPE, "key", -1L));
        for (String invalid : new String[] {null, " "}) {
            assertThrows(IllegalArgumentException.class, () -> KvCommand.lock(SCOPE, "key", null, 0, invalid, NOW));
            assertThrows(IllegalArgumentException.class, () -> KvCommand.unlock(SCOPE, "key", null, 0, invalid));
        }
    }
}
