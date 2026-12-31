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

import dev.mars.qraft.raft.api.ReplicatedStateMachine;

/**
 * Applies committed Raft log entries to the state machine.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @version 2.0
 * @since 2025-08-20
 */

public interface RaftLogApplicator extends ReplicatedStateMachine<RaftCommand, RaftCommandResult<?>> {

    /**
     * Prepares installation without changing the live replica. Implementations with a structured snapshot
     * validate it here, before Raft publishes it. The returned operation runs only after persistence succeeds.
     */
    default Runnable prepareSnapshot(byte[] snapshot) {
        return () -> restoreSnapshot(snapshot);
    }

    /** Validates the embedded applied index when the snapshot format carries one. */
    default Runnable prepareSnapshot(byte[] snapshot, long lastIncludedIndex) {
        return prepareSnapshot(snapshot);
    }

    /**
     * Reset the state machine to initial state.
     */
    void reset();
}
