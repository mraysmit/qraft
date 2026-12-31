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

package dev.mars.qraft.server.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests that {@link AppConfig} takes an explicit node ID only from the document and allows a
 * host-derived ID for a single node.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-03-15
 * @version 1.0
 */
class AppConfigNodeIdentityTest {
    @ParameterizedTest
    @ValueSource(strings = {"\" \":\"b:9081\"", "\"b\":9081", "\"b\":\"  \"", "\"b\":null"})
    void aMalformedMemberCannotBeDroppedFromAnOtherwiseValidBootstrapList(String member) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> AppConfig.fromJson("""
                {"version":1,"server":{"id":"east","raft":{"nodes":{"east":"a:9080",%s}}}}
                """.formatted(member)));
        assertTrue(error.getMessage().contains("server.raft.nodes"), error::getMessage);
    }

    @Test
    void trimmingMemberNamesCannotSilentlyTurnTwoServersIntoOne() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> AppConfig.fromJson("""
                {"version":1,"server":{"id":"east","raft":{"nodes":{"east":"a:9080"," east ":"b:9080"}}}}
                """));
        assertTrue(error.getMessage().contains("server.raft.nodes"), error::getMessage);
        assertTrue(error.getMessage().contains("east"), error::getMessage);
    }

    @Test
    void aMemberNameCannotContainTheBootstrapSeparator() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> AppConfig.fromJson("""
                {"version":1,"server":{"id":"a","raft":{"nodes":{"a":"a:9080","b=west":"b:9080"}}}}
                """));
        assertTrue(error.getMessage().contains("server.raft.nodes"), error::getMessage);
        assertTrue(error.getMessage().contains("b=west"), error::getMessage);
    }

    @ParameterizedTest
    @ValueSource(strings = {"peer", ":9080", "peer:", "peer:no", "peer:-1", "peer:65536",
            "peer:9080:extra", "peer:9080:", "bad host:9080", "::1:9080", "[::1:9080", "[invalid]:9080"})
    void aMalformedPeerAddressIsRefusedBeforeAnyConnectionIsAttempted(String address) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> peer(address));
        assertTrue(error.getMessage().contains("server.raft.nodes"), error::getMessage);
        assertTrue(error.getMessage().contains("west"), error::getMessage);
    }

    @Test
    void aMemberCannotAdvertiseZeroEvenWhenItListensOnAnAssignedPort() {
        AppConfig self = AppConfig.fromJson("""
                {"version":1,"server":{"id":"east","raft":{"port":9080,"nodes":{"east":"east:0","west":"west:9080"}}}}
                """);
        var error = assertThrows(IllegalStateException.class, self::validate);
        assertTrue(error.getMessage().contains("server.raft.nodes.east"), error::getMessage);
    }

    @Test
    void aRemotePeerNeedsAnAssignedPort() {
        IllegalStateException error = assertThrows(IllegalStateException.class, () -> peer("west:0").validate());
        assertTrue(error.getMessage().contains("server.raft.nodes"), error::getMessage);
        assertTrue(error.getMessage().contains("west"), error::getMessage);
    }

    @ParameterizedTest
    @ValueSource(strings = {"peer.example:1", "10.2.3.4:65535", "[2001:db8::42]:9080"})
    void advertisedAddressesArePreservedWithoutResolvingOrBindingThem(String address) {
        AppConfig config = peer(" " + address + " ");
        config.validate();
        assertEquals(address, config.getClusterMembers().get("west"));
        assertEquals("east:19080", config.getClusterMembers().get("east"));
        assertEquals(9080, config.getRaftPort());
    }

    private static AppConfig peer(String address) {
        return AppConfig.fromJson("""
                {"version":1,"server":{"id":"east","raft":{"nodes":{"east":"east:19080","west":"%s"}}}}
                """.formatted(address));
    }

    @Test
    void explicitNodeIdentityComesOnlyFromTheDocument() {
        System.setProperty("qraft.node.id", "must-not-win");
        try {
            AppConfig config = AppConfig.fromJson("""
                    {"version":1,"server":{"id":"document-node"}}
                    """);
            assertEquals("document-node", config.getNodeId());
        } finally {
            System.clearProperty("qraft.node.id");
        }
    }

    /**
     * Code defects list, item 15: a server finds its own Raft address under its name in {@code server.raft.nodes};
     * one not listed there has no address to advertise and would count every listed server as a peer.
     */
    @Test
    void aServerMustBeListedInItsOwnNodeList() {
        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> AppConfig.fromJson("""
                {"version":1,"server":{"id":"c","raft":{"nodes":{"a":"a:9080","b":"b:9080"}}}}
                """).validate());
        assertEquals("server.id 'c' is not a key of server.raft.nodes, which lists: a, b", refused.getMessage());
        assertDoesNotThrow(() -> AppConfig.fromJson("""
                {"version":1,"server":{"id":"b","raft":{"nodes":{"a":"a:9080","b":"b:9080"}}}}
                """).validate());
    }

    @Test
    void singleNodeMayUseAHostDerivedIdentity() {
        AppConfig config = AppConfig.fromJson("{\"version\":1,\"server\":{}}");
        assertFalse(config.getNodeId().isBlank());
    }
}
