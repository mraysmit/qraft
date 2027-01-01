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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.mars.qraft.server.http.HttpApiServer;
import org.junit.jupiter.api.function.Executable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static dev.mars.qraft.raft.LinearHistoryHelper.Call;
import static dev.mars.qraft.raft.LinearHistoryHelper.Kind;
import static dev.mars.qraft.raft.LinearHistoryHelper.Outcome;
import static dev.mars.qraft.raft.LinearHistoryHelper.Request;
import static dev.mars.qraft.raft.LinearHistoryHelper.View;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test fixture recording logical invocation and completion times at the HTTP client. Only consistent
 * reads participate. A local follower read can lag and has no such ordering guarantee.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2027-01-01
 * @version 1.0
 */
final class HttpHistoryFixture {
    private static final Logger LOG = LoggerFactory.getLogger(HttpHistoryFixture.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String KEY = "/v1/kv/history";
    private final HttpClient client;
    private final boolean catalog;
    private final AtomicLong events = new AtomicLong();
    private final ConcurrentLinkedQueue<Call> history = new ConcurrentLinkedQueue<>();

    HttpHistoryFixture(HttpClient client, boolean catalog) {
        this.client = client;
        this.catalog = catalog;
    }

    Call call(HttpApiServer endpoint, Request op) throws Exception {
        return call(base(endpoint), op);
    }

    Call call(String endpoint, Request op) throws Exception {
        return send(endpoint, op).get(15, TimeUnit.SECONDS);
    }

    View observe(HttpApiServer endpoint) throws Exception {
        return call(endpoint, Request.read()).observation();
    }

    View observe(String endpoint) throws Exception {
        return call(endpoint, Request.read()).observation();
    }

    CompletableFuture<Call> send(HttpApiServer endpoint, Request op) throws IOException {
        return send(base(endpoint), op);
    }

    private CompletableFuture<Call> send(String endpoint, Request op) throws IOException {
        HttpRequest request = catalog ? serviceRequest(endpoint, op) : keyRequest(endpoint, op);
        long start = events.incrementAndGet();
        return client.sendAsync(request, HttpResponse.BodyHandlers.ofString()).thenApply(response -> {
            long finish = events.incrementAndGet();
            Call call;
            try {
                call = decode(op, start, finish, response);
            } catch (IOException malformed) {
                throw new AssertionError(response.body(), malformed);
            }
            history.add(call);
            return call;
        });
    }

    /** A local read establishes convergence independently of the consistent-read history. */
    View localKey(String endpoint, String server) throws Exception {
        HttpResponse<String> reply = client.send(request(endpoint, KEY + "?stale").GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, reply.statusCode(), reply.body());
        assertEquals(server, reply.headers().firstValue("X-Qraft-Answered-By").orElseThrow());
        assertEquals("stale", reply.headers().firstValue("X-Qraft-Consistency").orElseThrow());
        JsonNode rows = JSON.readTree(reply.body());
        assertTrue(rows.isArray(), reply.body());
        assertEquals(1, rows.size(), reply.body());
        return keyView(rows.required(0));
    }

    void expiry(String holder, Executable expire) throws Throwable {
        long start = events.incrementAndGet();
        expire.execute();
        history.add(new Call(start, events.incrementAndGet(), Request.expire(holder), Outcome.APPLIED, null));
    }

    void verify() {
        List<Call> calls = new ArrayList<>(history);
        calls.sort(Comparator.comparingLong(Call::start));
        assertEquals(events.get(), 2L * calls.size(), "a call is missing its result");
        LOG.info("Recorded HTTP history for {} ({} calls) {}", catalog ? "catalog" : "KV", calls.size(), calls);
        assertTrue(LinearHistoryHelper.admits(calls), () -> "No legal order for " + calls);
    }

    private static String base(HttpApiServer api) {
        return "http://127.0.0.1:" + api.port();
    }

    static HttpRequest.Builder request(HttpApiServer api, String path) {
        return request(base(api), path);
    }

    private static HttpRequest.Builder request(String endpoint, String path) {
        return HttpRequest.newBuilder(URI.create(endpoint + path))
                .timeout(Duration.ofSeconds(12)).header("X-Qraft-Node", "host-a");
    }

    private HttpRequest keyRequest(String api, Request op) {
        return switch (op.kind()) {
            case READ -> request(api, KEY + "?consistent").GET().build();
            case REMOVE -> request(api, KEY + "?cas=" + op.expected()).DELETE().build();
            case CAS, ACQUIRE, RELEASE -> {
                String condition = switch (op.kind()) {
                    case ACQUIRE -> "acquire=" + op.session();
                    case RELEASE -> "release=" + op.session();
                    default -> "cas=" + op.expected();
                };
                yield request(api, KEY + "?" + condition).PUT(HttpRequest.BodyPublishers.ofString(op.value())).build();
            }
            case EXPIRE -> throw new IllegalArgumentException("Expiry is driven by the test clock");
        };
    }

    private HttpRequest serviceRequest(String api, Request op) throws IOException {
        if (op.kind() == Kind.READ) return request(api, "/v1/catalog/service/web?consistent").GET().build();
        String path = op.kind() == Kind.CAS ? "/v1/catalog/register" : "/v1/catalog/deregister";
        Map<String, ?> body = switch (op.kind()) {
            case CAS -> Map.of("expectedModifyIndex", op.expected(), "service", Map.of("serviceId", "web-1",
                    "serviceName", "web", "address", "10.1.0.1", "port", Integer.parseInt(op.value())));
            case REMOVE -> Map.of("expectedModifyIndex", op.expected(), "serviceId", "web-1");
            default -> throw new IllegalArgumentException(op.toString());
        };
        return request(api, path).header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build();
    }

    private Call decode(Request op, long start, long finish, HttpResponse<String> reply) throws IOException {
        String body = reply.body();
        JsonNode json = JSON.readTree(body);
        int status = reply.statusCode();
        if (op.kind() == Kind.READ) {
            assertEquals("consistent", reply.headers().firstValue("X-Qraft-Consistency").orElseThrow(), body);
            View view;
            if (!catalog && status == 404) {
                assertEquals("key_not_found", json.required("code").asText());
                view = View.EMPTY;
            } else {
                assertEquals(200, status, body);
                assertTrue(json.isArray(), body);
                assertTrue(json.size() == 1 || catalog && json.isEmpty(), body);
                view = json.isEmpty() ? View.EMPTY : row(json.required(0));
            }
            return new Call(start, finish, op, Outcome.OBSERVED, view);
        }

        Outcome result;
        if (status == 503) {
            assertEquals("outcome_unknown", json.required("code").asText(), body);
            assertTrue(json.required("retryable").isBoolean(), body);
            assertFalse(json.required("retryable").booleanValue(), body);
            result = Outcome.UNKNOWN;
        } else if (catalog && status == 409) {
            assertEquals("service_conflict", json.required("code").asText(), body);
            result = Outcome.REFUSED;
        } else {
            assertEquals(200, status, body);
            if (catalog) {
                boolean removal = op.kind() == Kind.REMOVE;
                JsonNode record = removal ? json : json.required("service");
                assertEquals("web-1", record.required("serviceId").textValue(), body);
                JsonNode changed = record.required(removal ? "deregistered" : "registered");
                assertTrue(changed.isBoolean() && changed.booleanValue(), body);
                result = Outcome.APPLIED;
            } else {
                assertTrue(json.isBoolean(), body);
                result = json.booleanValue() ? Outcome.APPLIED : Outcome.REFUSED;
            }
        }
        return new Call(start, finish, op, result, null);
    }

    private View row(JsonNode row) {
        if (catalog) {
            assertEquals("host-a", row.required("nodeId").asText());
            assertEquals("web-1", row.required("serviceId").asText());
            return new View(Long.toString(number(row, "port")), number(row, "modifyIndex"), null, 0);
        }
        return keyView(row);
    }

    static View keyView(JsonNode row) {
        assertEquals("history", row.required("Key").asText());
        String value = new String(Base64.getDecoder().decode(row.required("Value").asText()), StandardCharsets.UTF_8);
        return new View(value, number(row, "ModifyIndex"), row.path("Session").asText(null), number(row, "LockIndex"));
    }

    private static long number(JsonNode row, String field) {
        JsonNode value = row.required(field);
        assertTrue(value.isIntegralNumber() && value.canConvertToLong(), () -> field + " in " + row);
        return value.longValue();
    }
}
