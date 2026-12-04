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

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.mars.qraft.raft.RaftCommand;
import dev.mars.qraft.raft.RaftCommandResult;
import dev.mars.qraft.raft.grpc.RaftCommandMessage;
import dev.mars.qraft.raft.grpc.SystemMetadataCommandProto;
import dev.mars.qraft.raft.grpc.SystemMetadataCommandType;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/**
 * The replicated metadata map is retired (defects before release, item 5): nothing outside the state machine read or
 * wrote it. A log entry that holds one of its writes, in its protobuf form or its older JSON form, still decodes and
 * is applied as a no-op, and a snapshot that holds the map still restores; the state keeps no map and a snapshot
 * holds none.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-12-04
 * @version 1.0
 */
class RetiredMetadataMapTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final ProtobufRaftCommandCodec codec = new ProtobufRaftCommandCodec();

    @Test
    void aStoredMetadataWriteStillDecodesAndChangesNothing() throws Exception {
        byte[] set = metadataWrite(SystemMetadataCommandType.SYSTEM_METADATA_CMD_SET, "feature", "on");
        byte[] delete = metadataWrite(SystemMetadataCommandType.SYSTEM_METADATA_CMD_DELETE, "version", "");
        byte[] legacy = "{\"type\":\"PUT\",\"key\":\"source\",\"value\":\"json\"}".getBytes(StandardCharsets.UTF_8);
        QraftStateStore store = new QraftStateStore();
        byte[] before = store.takeSnapshot();

        for (byte[] stored : List.of(set, delete, legacy)) {
            RaftCommand command = codec.deserialize(stored);
            assertInstanceOf(RaftCommandResult.NoOp.class, store.apply(command), "a retired write changes nothing");
        }

        assertArrayEquals(set, codec.serialize(codec.deserialize(set)),
                "a leader replicates a stored write as it was stored");
        assertArrayEquals(delete, codec.serialize(codec.deserialize(delete)));
        assertFalse(JSON.readTree(store.takeSnapshot()).has("metadata"), "the state keeps no metadata map");
        assertEquals(JSON.readTree(before), JSON.readTree(store.takeSnapshot()));
    }

    @Test
    void aSnapshotThatHoldsTheMapRestoresWithoutIt() throws Exception {
        QraftStateStore store = new QraftStateStore();

        store.restoreSnapshot(("{\"nodes\":{},\"metadata\":{\"feature\":\"on\",\"version\":\"3.0\"},"
                + "\"lastAppliedIndex\":7}").getBytes(StandardCharsets.UTF_8));

        assertEquals(7, store.getLastAppliedIndex());
        assertFalse(JSON.readTree(store.takeSnapshot()).has("metadata"), "a snapshot taken after it holds no map");
    }

    private static byte[] metadataWrite(SystemMetadataCommandType type, String key, String value) {
        return RaftCommandMessage.newBuilder().setSystemMetadataCommand(SystemMetadataCommandProto.newBuilder()
                .setType(type).setKey(key).setValue(value)).build().toByteArray();
    }
}
