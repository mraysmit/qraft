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

package dev.mars.qraft.common.config;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests {@link JsonSettings}: what it reads, and the exact message of each refusal. Both modes' configuration
 * rely on these messages, and their own tests check them through the documents they accept and refuse.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-10-10
 * @version 1.1
 */
class JsonSettingsTest{

    @ParameterizedTest
    @ValueSource(strings = {"{}", "null", "unparsed text"})
    void aSecondDocumentOrTrailingGarbageCannotBeSilentlyIgnored(String suffix) {
        String first = "{\"version\":1,\"server\":{\"id\":\"a\"}}";
        assertEquals("Server configuration is not valid JSON",
                refusal(() -> JsonSettings.readDocument(first + "\n" + suffix, "Server")));
    }

    @Test
    void aDocumentIsReadIntoItsRootObject() {
        JsonNode root = JsonSettings.readDocument("{\"version\":1,\"server\":{\"id\":\"a\"}}", "Server");

        assertEquals("a", root.path("server").path("id").textValue());
    }

    @Test
    void aDocumentThatIsNotOneJsonObjectIsRefusedInTheOwnersName() {
        assertEquals("Server configuration is not valid JSON", refusal(() -> JsonSettings.readDocument("{", "Server")));
        assertEquals("Client configuration is not valid JSON",
                refusal(() -> JsonSettings.readDocument("{\"a\":1,\"a\":2}", "Client")),
                "a repeated key is not valid");
        assertEquals("Client configuration must be a JSON object",
                refusal(() -> JsonSettings.readDocument("[]", "Client")));
        assertEquals("Server configuration must be a JSON object",
                refusal(() -> JsonSettings.readDocument("", "Server")));
    }

    @Test
    void aPlaceholderIsRefused() {
        assertThrows(IllegalArgumentException.class,
                () -> JsonSettings.readDocument("{\"server\":{\"id\":\"${NODE}\"}}", "Server"));
    }

    @Test
    void theOnlyFormatVersionIsOne() {
        JsonSettings.requireFormatVersion(object("{\"version\":1}"));

        assertEquals("Unsupported configuration version: 2",
                refusal(() -> JsonSettings.requireFormatVersion(object("{\"version\":2}"))));
        assertEquals("version must be an integer", refusal(() -> JsonSettings.requireFormatVersion(object("{}"))));
    }

    @Test
    void objectsAreRequiredOrDefaultToEmpty() {
        JsonNode parent = object("{\"raft\":{\"port\":9080},\"http\":null,\"io\":5}");

        assertEquals(9080, JsonSettings.requiredObject(parent, "server", "raft").path("port").intValue());
        assertEquals("server must be an object", refusal(() -> JsonSettings.requiredObject(parent, "", "server")));
        assertEquals("server.io must be an object",
                refusal(() -> JsonSettings.requiredObject(parent, "server", "io")));
        assertTrue(JsonSettings.optionalObject(parent, "server", "telemetry").isEmpty(),
                "an absent object is an empty one");
        assertEquals("server.http must be an object",
                refusal(() -> JsonSettings.optionalObject(parent, "server", "http")), "a null is refused");
        assertEquals("server.io must be an object",
                refusal(() -> JsonSettings.optionalObject(parent, "server", "io")));
    }

    @Test
    void numbersAndBooleansAreReadStrictly() {
        JsonNode parent = object("{\"port\":8080,\"big\":5000000000,\"text\":\"8080\",\"real\":1.5,\"on\":true,"
                + "\"none\":null}");

        assertEquals(8080, JsonSettings.requiredInt(parent, "server.http", "port"));
        assertEquals(8080, JsonSettings.optionalInt(parent, "server.http", "port", 1));
        assertEquals(1, JsonSettings.optionalInt(parent, "server.http", "absent", 1));
        assertEquals(5_000_000_000L, JsonSettings.optionalLong(parent, "server.http", "big", 1));
        assertEquals(7, JsonSettings.optionalLong(parent, "server.http", "absent", 7));
        assertTrue(JsonSettings.optionalBoolean(parent, "server.http", "on", false));
        assertFalse(JsonSettings.optionalBoolean(parent, "server.http", "absent", false));

        assertEquals("server.http.absent must be an integer",
                refusal(() -> JsonSettings.requiredInt(parent, "server.http", "absent")));
        assertEquals("server.http.text must be an integer",
                refusal(() -> JsonSettings.optionalInt(parent, "server.http", "text", 1)));
        assertEquals("server.http.big must be an integer",
                refusal(() -> JsonSettings.requiredInt(parent, "server.http", "big")),
                "a number too large for an int is not one");
        assertEquals("server.http.real must be an integer",
                refusal(() -> JsonSettings.optionalLong(parent, "server.http", "real", 1)));
        assertEquals("server.http.text must be a boolean",
                refusal(() -> JsonSettings.optionalBoolean(parent, "server.http", "text", true)));
        assertEquals("none must be an integer", refusal(() -> JsonSettings.optionalInt(parent, "", "none", 1)),
                "a null is refused, and a setting at the root is named alone");
        assertEquals("none must be an integer", refusal(() -> JsonSettings.optionalLong(parent, "", "none", 1)));
        assertEquals("none must be a boolean", refusal(() -> JsonSettings.optionalBoolean(parent, "", "none", true)));
    }

    @Test
    void aSettingThatIsNotAllowedIsRefusedByNameAndPlace() {
        JsonNode http = object("{\"host\":\"0.0.0.0\",\"prot\":8080}");

        JsonSettings.rejectUnknown(object("{\"host\":\"0.0.0.0\"}"), "server.http", "host", "port");
        assertEquals("Unknown server.http setting: prot",
                refusal(() -> JsonSettings.rejectUnknown(http, "server.http", "host", "port")));
    }

    private static JsonNode object(String json) {
        return JsonSettings.readDocument(json, "Test");
    }

    private static String refusal(Runnable reading) {
        return assertThrows(IllegalArgumentException.class, reading::run).getMessage();
    }
}
