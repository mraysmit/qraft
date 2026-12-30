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

package dev.mars.qraft.client.api;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises session and key reads over HTTP with missing records and alternate server responses.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-12-30
 * @version 1.0
 */
class LibraryResponseTest {
    private HttpServer server;
    private QraftApi api;
    private final AtomicReference<URI> requested = new AtomicReference<>();
    private final AtomicReference<byte[]> sent = new AtomicReference<>();
    private volatile int status = 200;
    private volatile String answer = "[]";

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                requested.set(exchange.getRequestURI());
                sent.set(exchange.getRequestBody().readAllBytes());
                byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        api = QraftApi.builder().address(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/")).build();
    }

    @AfterEach
    void stop() {
        try {
            if (api != null) api.close();
        } finally {
            if (server != null) server.stop(0);
        }
    }

    @Test
    void onlyTheSessionNotFoundCodeMakesRenewReturnFalse() {
        Sessions sessions = api.sessions();
        status = 404;
        answer = "{\"code\":\"session_not_found\"}";
        assertFalse(sessions.renew("gone"));
        answer = "{\"code\":\"not_found\"}";
        assertEquals("not_found", assertThrows(QraftApiException.class, () -> sessions.renew("s")).code());
        status = 403;
        answer = "{}";
        assertEquals("http_403", assertThrows(QraftApiException.class, () -> sessions.info("s")).code());
        assertEquals(403, assertThrows(QraftApiException.class, () -> sessions.destroy("s")).status());
        assertThrows(IllegalArgumentException.class, () -> sessions.info(" "));
    }

    @Test
    void sessionReadsPreserveCompoundDurationsAndRejectMalformedTimes() {
        Sessions sessions = api.sessions();
        answer = "{}";
        assertTrue(sessions.info("absent").isEmpty());
        answer = "[{\"ID\":\"s\",\"TTL\":\"1h2m3.000000001s\"}]";
        assertEquals(Duration.ofSeconds(3723).plusNanos(1), sessions.info("s").orElseThrow().ttl());
        answer = "[{\"ID\":\"s\",\"TTL\":\"1m\"}]";
        assertEquals(Duration.ofMinutes(1), sessions.info("s").orElseThrow().ttl());
        answer = "[{\"ID\":\"s\",\"TTL\":\"soon\"}]";
        assertThrows(IllegalArgumentException.class, () -> sessions.info("s"));
    }

    @Test
    void missingKeysAndUnknownRoutesAreDifferentResults() {
        KeyValue keys = api.keyValue();
        status = 404;
        answer = "{\"code\":\"key_not_found\"}";
        assertEquals(List.of(), keys.keys("a", null));
        assertTrue(keys.get("a").isEmpty());
        answer = "missing route";
        assertEquals("http_404", assertThrows(QraftApiException.class, () -> keys.get("a")).code());
        status = 403;
        answer = "{\"code\":\"denied\"}";
        assertEquals("denied", assertThrows(QraftApiException.class, () -> keys.keys("a", "/")).code());
    }

    @Test
    void readsUseTheDefaultWaitAndDistinguishEmptyValuesFromAbsentKeys() {
        KeyValue keys = api.keyValue();
        answer = "[{\"Key\":\"a\",\"Value\":null}]";
        assertArrayEquals(new byte[0], keys.get("a", QueryOptions.waitPast(17, Duration.ZERO))
                .value().orElseThrow().value());
        assertEquals("/v1/kv/a", requested.get().getPath());
        assertEquals("index=17", requested.get().getQuery());
        keys.get("a", QueryOptions.stale());
        assertEquals("stale", requested.get().getQuery());
        answer = "true";
        assertTrue(keys.put("a", null));
        assertArrayEquals(new byte[0], sent.get());
    }

    @Test
    void electionsRejectMissingKeysAndBusyRetryLoopsBeforeStarting() {
        assertThrows(IllegalArgumentException.class, () -> LeaderElection.builder(api, " "));
        for (Duration wait : List.of(Duration.ZERO, Duration.ofNanos(-1))) {
            assertThrows(IllegalArgumentException.class, () -> LeaderElection.builder(api, "lock").retryWait(wait));
        }
    }
}
