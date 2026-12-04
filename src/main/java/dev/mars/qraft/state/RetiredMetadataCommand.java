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

package dev.mars.qraft.state;

import dev.mars.qraft.raft.RaftCommand;

import java.util.Objects;

/**
 * A write to the replicated metadata map, which is retired (defects before release, item 5): nothing outside the
 * state machine read or wrote the map once the gRPC {@code DistributedStateService} went. A log entry that holds such
 * a write, in its protobuf form or its older JSON form, still decodes to this command, and the state machine applies
 * it as a no-op. Nothing writes a new one. It is encoded again only when a leader replicates a stored entry to a
 * follower that lacks it, as it was stored.
 *
 * @param delete whether the write removed {@code key} rather than set it
 * @param key    the key the write named
 * @param value  the value it set; empty for a removal
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-12-04
 * @version 1.0
 */
public record RetiredMetadataCommand(boolean delete, String key, String value) implements RaftCommand {
    private static final long serialVersionUID = 1L;

    public RetiredMetadataCommand {
        Objects.requireNonNull(key, "key");
        value = value == null ? "" : value;
    }
}
