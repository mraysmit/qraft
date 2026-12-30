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

import dev.mars.qraft.common.async.RaftExecutorsFixture;
import dev.mars.qraft.state.ProtobufRaftCommandCodec;
import dev.mars.qraft.state.QraftStateStore;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Verifies required startup inputs before a node can start its timers or accept traffic.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-12-30
 * @version 1.0
 */
class RaftNodeBuilderTest {
    @Test
    void theBuilderIdentifiesEachMissingDependencyAndRejectsAnotherServersConfiguration() throws Exception {
        RaftExecutorsFixture runtime = RaftExecutorsFixture.create();
        try {
            RaftNode.Builder builder = RaftNode.builder();
            missing(builder, "stateLoop");
            missing(builder.stateLoop(runtime.stateLoop()), "blockingTasks");
            missing(builder.blockingTasks(runtime.blockingTasks()), "nodeId");
            missing(builder.nodeId("local"), "clusterNodes");
            missing(builder.clusterNodes(Set.of("local")), "transport");
            missing(builder.transport(new PeerlessTransportFixture()), "stateMachine");
            missing(builder.stateMachine(new QraftStateStore()), "commandCodec");
            missing(builder.commandCodec(new ProtobufRaftCommandCodec()), "mode");
            builder.mode(RaftNodeMode.volatileMode()).serverId("not-a-member")
                    .initialConfiguration(ManualRaftClusterFixture.configurationOf(Set.of("local")));
            assertEquals("initialConfiguration must include this server, not-a-member",
                    assertThrows(IllegalStateException.class, builder::build).getMessage());
        } finally {
            runtime.close().get(10, TimeUnit.SECONDS);
        }
    }

    private static void missing(RaftNode.Builder builder, String name) {
        assertEquals(name + " is required", assertThrows(IllegalStateException.class, builder::build).getMessage());
    }

    @Test
    void anEmptyIdentityNegativePromotionBoundsAndAnEmptyQueueAreRejected() {
        RaftNode.Builder builder = RaftNode.builder();
        assertThrows(IllegalArgumentException.class, () -> builder.serverId(null));
        assertThrows(IllegalArgumentException.class, () -> builder.serverId(" "));
        assertThrows(IllegalArgumentException.class, () -> builder.promotionStabilization(-1));
        assertThrows(IllegalArgumentException.class, () -> builder.promotionMaxTrailingEntries(-1));
        assertThrows(IllegalArgumentException.class, () -> builder.transitionQueueCapacity(0));
    }
}
