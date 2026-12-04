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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.mars.qraft.raft.RaftCommand;
import dev.mars.qraft.raft.api.CommandCodec;
import com.google.protobuf.ByteString;

import java.io.IOException;
import java.util.Objects;

/**
 * Command codec adapter backed by the existing protobuf command serializer.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-03-15
 * @version 1.0
 */
public class ProtobufRaftCommandCodec implements CommandCodec<RaftCommand> {

    private static final ObjectMapper LEGACY_JSON = new ObjectMapper();

    @Override
    public byte[] serialize(RaftCommand command) {
        return ProtobufCommandCodec.serialize(command).toByteArray();
    }

    @Override
    public RaftCommand deserialize(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        // Releases before catalog replication encoded the metadata map's writes as JSON. Retaining this read path
        // allows an existing server to recover those logs; the map is retired, so they are applied as no-ops.
        if (bytes.length > 0 && bytes[0] == '{') {
            return legacyMetadataWrite(bytes);
        }
        return ProtobufCommandCodec.deserialize(ByteString.copyFrom(bytes));
    }

    /** A metadata map write in its older JSON form: {@code {"type":"PUT"|"DELETE","key":...,"value":...}}. */
    private static RetiredMetadataCommand legacyMetadataWrite(byte[] bytes) {
        JsonNode entry;
        try {
            entry = LEGACY_JSON.readTree(bytes);
        } catch (IOException unreadable) {
            throw new RuntimeException("Failed to deserialize distributed state command", unreadable);
        }
        String key = entry.path("key").asText(null);
        if (key == null) throw new IllegalArgumentException("A stored metadata write names no key");
        return switch (entry.path("type").asText("")) {
            case "PUT" -> new RetiredMetadataCommand(false, key, entry.path("value").asText(""));
            case "DELETE" -> new RetiredMetadataCommand(true, key, "");
            default -> throw new IllegalArgumentException("Unknown distributed state command type: "
                    + entry.path("type").asText(""));
        };
    }
}
