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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every setting of the server's document, and every object that holds settings, refuses a value of the wrong type
 * and {@code null} alike, with a message that begins with its full key (defects before release, items 3 and 4). The
 * settings are those {@link AppConfig#effective()} lists, so a setting added later is covered without a change here.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-12-04
 * @version 1.0
 */
class AppConfigSettingTypesTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
    /** A document that holds every optional object, so that each of their settings is listed. */
    private static final String BASE = """
            {"version":1,"server":{"id":"s1","dns":{"port":8600},
             "tls":{"caFile":"ca.pem","certFile":"cert.pem","keyFile":"key.pem"}},"logging":{}}""";
    /** The settings whose value is an object of their own. */
    private static final Set<String> OBJECT_SETTINGS = Set.of("server.raft.nodes");

    @Test
    void everySettingRefusesAValueOfTheWrongTypeByItsFullKey() throws Exception {
        List<String> wrong = new ArrayList<>();
        for (String key : settings()) {
            JsonNode value = objectKey(key) ? NODES.numberNode(5) : NODES.arrayNode();
            check(key, value, wrong);
        }
        assertEquals(List.of(), wrong, "each must be refused with a message that begins with its full key");
    }

    @Test
    void everySettingRefusesNullByItsFullKey() throws Exception {
        List<String> wrong = new ArrayList<>();
        for (String key : settings()) check(key, NODES.nullNode(), wrong);
        assertEquals(List.of(), wrong, "null is refused as any other value of the wrong type");
    }

    @Test
    void theSettingsAndTheirObjectsAreAllCovered() throws Exception {
        Set<String> keys = settings();
        assertTrue(keys.contains("server.http.port") && keys.contains("server.dns.ttlSeconds")
                && keys.contains("server.tls.https.enabled") && keys.contains("server.raft.membership.cleanup")
                && keys.contains("server") && keys.contains("logging.directory"), keys.toString());
    }

    /** Each setting {@link AppConfig#effective()} lists for {@link #BASE}, and each object that holds one. */
    private static Set<String> settings() {
        Set<String> keys = new LinkedHashSet<>();
        for (EffectiveSetting setting : AppConfig.fromJson(BASE).effective().settings()) {
            String key = setting.key();
            for (int dot = key.indexOf('.'); dot > 0; dot = key.indexOf('.', dot + 1)) {
                keys.add(key.substring(0, dot));
            }
            keys.add(key);
        }
        return keys;
    }

    private static boolean objectKey(String key) {
        if (OBJECT_SETTINGS.contains(key)) return true;
        for (EffectiveSetting setting : AppConfig.fromJson(BASE).effective().settings()) {
            if (setting.key().startsWith(key + ".")) return true;
        }
        return false;
    }

    private static void check(String key, JsonNode value, List<String> wrong) throws Exception {
        ObjectNode document = (ObjectNode) JSON.readTree(BASE);
        set(document, key, value);
        IllegalArgumentException refusal;
        try {
            refusal = assertThrows(IllegalArgumentException.class, () -> AppConfig.fromJson(document.toString()));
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
