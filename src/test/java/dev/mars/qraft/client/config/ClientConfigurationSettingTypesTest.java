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

package dev.mars.qraft.client.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every setting of the client's document, and every object that holds settings, refuses a value of the wrong type
 * and {@code null} alike, with a message that begins with its full key (defects before release, items 3 and 4). A key
 * misspelt here is refused as unknown, which this test reports, so the list cannot name a setting that does not exist.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-12-04
 * @version 1.0
 */
class ClientConfigurationSettingTypesTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
    private static final Set<String> OBJECTS = Set.of("client", "servers", "catalog", "logging", "client.acl",
            "client.acl.tokens", "client.tls", "client.dns");
    private static final List<String> SETTINGS = List.of("client.nodeName", "client.dataDirectory", "client.address",
            "client.bindAddress", "client.httpPort", "client.heartbeatIntervalMs", "client.shutdownTimeoutMs",
            "client.datacenter", "client.region", "client.acl.enabled", "client.acl.defaultPolicy",
            "client.acl.downPolicy", "client.acl.tokenTtlMs", "client.acl.policyTtlMs", "client.acl.roleTtlMs",
            "client.acl.enableTokenPersistence", "client.acl.tokens.clientFile",
            "client.acl.tokens.configFileRegistrationFile", "client.acl.tokens.defaultFile",
            "client.acl.tokens.recoveryFile", "client.tls.caFile", "client.tls.certFile", "client.tls.keyFile",
            "client.tls.minVersion", "client.dns.host", "client.dns.port", "client.dns.domain",
            "client.dns.ttlSeconds", "client.dns.onlyPassing", "servers.urls", "servers.requestTimeoutMs",
            "catalog.tenant", "catalog.namespace", "catalog.registrationRetryMinMs", "catalog.registrationRetryMaxMs",
            "catalog.contactFreshnessMs", "catalog.services", "logging.directory");

    @TempDir
    Path directory;

    @Test
    void everySettingRefusesAValueOfTheWrongTypeByItsFullKey() throws Exception {
        List<String> wrong = new ArrayList<>();
        for (String key : OBJECTS) check(key, NODES.numberNode(5), wrong);
        for (String key : SETTINGS) check(key, NODES.objectNode(), wrong);
        assertEquals(List.of(), wrong, "each must be refused with a message that begins with its full key");
    }

    @Test
    void everySettingRefusesNullByItsFullKey() throws Exception {
        List<String> wrong = new ArrayList<>();
        for (String key : OBJECTS) check(key, NODES.nullNode(), wrong);
        for (String key : SETTINGS) check(key, NODES.nullNode(), wrong);
        assertEquals(List.of(), wrong, "null is refused as any other value of the wrong type");
    }

    @Test
    void aServiceDefinitionsRefusalNamesTheServiceItIsIn() throws Exception {
        ObjectNode document = base();
        ((ObjectNode) document.get("catalog")).set("services", JSON.readTree("""
                [{"id":"web","name":"web","address":"web","port":80},
                 {"id":"api","name":"api","address":"api","port":"81"}]"""));

        IllegalArgumentException refusal = assertThrows(IllegalArgumentException.class,
                () -> ClientConfiguration.fromJson(document.toString()));

        assertTrue(refusal.getMessage().startsWith("catalog.services[1]"), refusal.getMessage());
    }

    private ObjectNode base() throws Exception {
        String data = JSON.writeValueAsString(directory.toString());
        return (ObjectNode) JSON.readTree("""
                {"version":1,"client":{"dataDirectory":%s,"acl":{"tokens":{}},"tls":{"caFile":"ca.pem"},
                 "dns":{"port":8600}},"servers":{"urls":["http://server:8080"]},"catalog":{},"logging":{}}"""
                .formatted(data));
    }

    private void check(String key, JsonNode value, List<String> wrong) throws Exception {
        ObjectNode document = base();
        set(document, key, value);
        IllegalArgumentException refusal;
        try {
            refusal = assertThrows(IllegalArgumentException.class,
                    () -> ClientConfiguration.fromJson(document.toString()));
        } catch (AssertionError accepted) {
            wrong.add(key + " = " + value + " was accepted");
            return;
        }
        if (!refusal.getMessage().startsWith(key + " must ")) {
            wrong.add(key + " = " + value + ": " + refusal.getMessage());
        }
    }

    private static void set(ObjectNode document, String key, JsonNode value) {
        String[] path = key.split("\\.");
        ObjectNode parent = document;
        for (int index = 0; index < path.length - 1; index++) {
            JsonNode child = parent.get(path[index]);
            parent = child instanceof ObjectNode object ? object : parent.putObject(path[index]);
        }
        parent.set(path[path.length - 1], value);
    }
}
