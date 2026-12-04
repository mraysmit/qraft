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

package dev.mars.qraft.testing;

import dev.mars.qraft.raft.RaftCommand;
import dev.mars.qraft.state.QraftStateStore;
import dev.mars.qraft.state.kv.KvCommand;
import dev.mars.qraft.state.kv.KvEntry;
import dev.mars.qraft.state.kv.KvScope;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * The plain write a Raft test replicates and reads back: a key/value write of text in the default scope. The tests
 * used the replicated metadata map for this until it was retired (defects before release, item 5).
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-12-04
 * @version 1.0
 */
public final class RaftTestCommandsHelper {
    private RaftTestCommandsHelper() {
    }

    /** Sets {@code key} to {@code value}. */
    public static RaftCommand put(String key, String value) {
        return new KvCommand.Set(KvScope.DEFAULT, key, value.getBytes(StandardCharsets.UTF_8), 0, null);
    }

    /** Deletes {@code key}. */
    public static RaftCommand delete(String key) {
        return new KvCommand.Delete(KvScope.DEFAULT, key, null);
    }

    /** The value {@code store} holds under {@code key}, or {@code null} when it holds none. */
    public static String valueOf(QraftStateStore store, String key) {
        return find(store, key).orElse(null);
    }

    /** The value {@code store} holds under {@code key}, if it holds one. */
    public static Optional<String> find(QraftStateStore store, String key) {
        return store.getKv().get(KvScope.DEFAULT, key).map(KvEntry::value)
                .map(value -> new String(value, StandardCharsets.UTF_8));
    }

    /** The key and text value of {@code command} when it is a plain write, as {@link #put} makes one. */
    public static Optional<Written> written(RaftCommand command) {
        if (command instanceof KvCommand.Set set && set.scope().equals(KvScope.DEFAULT)) {
            return Optional.of(new Written(set.key(), new String(set.value(), StandardCharsets.UTF_8)));
        }
        return Optional.empty();
    }

    /** A plain write's key and value. */
    public record Written(String key, String value) {
    }
}
