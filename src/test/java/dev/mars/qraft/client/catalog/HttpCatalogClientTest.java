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

package dev.mars.qraft.client.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.mars.qraft.client.health.CheckObservation;
import dev.mars.qraft.client.health.CheckStatus;
import dev.mars.qraft.client.health.ObservationOutcome;
import dev.mars.qraft.common.Node;
import dev.mars.qraft.common.ServiceDefinition;
import dev.mars.qraft.testing.LogCapturesHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests {@link HttpCatalogClient} request format, outcome classification, seed rotation, lookup,
 * timeouts, and close behaviour against a local HTTP server.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-09-24
 * @version 1.0
 */
class HttpCatalogClientTest {
    @Test
    void automaticSelectionRequiresSeedsAndExplicitWritesRequireHttpAndAnIdentity() {
        HttpCatalogClient direct = client(Duration.ofSeconds(1));
        assertThrows(IllegalStateException.class, () -> direct.resolveAcl(null));
        assertThrows(IllegalStateException.class, () -> direct.lookup(service()));
        assertThrows(IllegalStateException.class, direct::nodeServices);
        assertThrows(IllegalStateException.class, () -> direct.forwardRead("/v1/kv/key", "read", Map.of()));
        assertThrows(IllegalStateException.class, () -> direct.forward("PUT", "/v1/kv/key", new byte[0],
                "write", Map.of()));
        assertThrows(IllegalStateException.class, () -> direct.observe(observation(1)));
        assertThrows(IllegalStateException.class, direct::deregisterNode);
        URI unsupported = URI.create("ftp://localhost");
        assertThrows(IllegalArgumentException.class, () -> direct.register(unsupported, service()));
        for (String missing : new String[] {null, " "}) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> direct.deregister(unsupported, missing));
            assertEquals("serviceId is required", failure.getMessage());
        }
        direct.close();
        assertThrows(IllegalStateException.class, direct::nodeServices);
    }

    @Test
    void timeoutsMustBePositiveBeforeAnyRequestIsStarted() {
        try (HttpClient http = HttpClient.newHttpClient()) {
            for (Duration invalid : List.of(Duration.ZERO, Duration.ofMillis(-1))) {
                assertThrows(IllegalArgumentException.class, () -> new HttpCatalogClient(http, JSON,
                        "node-a", "tenant-a", "prod", "dc", "region", invalid));
            }
        }
    }

    @Test
    void malformedListsAreUnavailableAndForeignScopesDoNotCountAsLocalRegistrations() throws Exception {
        AtomicReference<String> reply = new AtomicReference<>();
        URI endpoint = start(exchange -> respond(exchange, 200, reply.get()));
        HttpCatalogClient client = selectedClient(List.of(endpoint));
        for (String body : List.of("{}", "null", "not-json")) {
            reply.set(body);
            CatalogLookupOutcome.Retryable error = assertInstanceOf(CatalogLookupOutcome.Retryable.class,
                    client.lookup(service()).get(10, TimeUnit.SECONDS));
            assertEquals("invalid_response", error.code());
            assertEquals(Optional.empty(), client.nodeServices().get(10, TimeUnit.SECONDS));
        }
        reply.set("""
                [{"nodeId":"node-a","tenantId":"other","namespace":"prod","serviceId":"payments-1"},
                 {"nodeId":"node-a","tenantId":"tenant-a","namespace":"test","serviceId":"payments-1"}]""");
        assertInstanceOf(CatalogLookupOutcome.Absent.class, client.lookup(service()).get(10, TimeUnit.SECONDS));
        assertEquals(Optional.of(java.util.Set.of()), client.nodeServices().get(10, TimeUnit.SECONDS));
    }

    @Test
    void aRejectedLookupStopsBeforeTheNextSeedEvenIfTheEnvelopeIsIncomplete() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        AtomicInteger second = new AtomicInteger();
        URI refused = start(exchange -> respond(exchange, 403, body.get()));
        URI other = start(exchange -> {
            second.incrementAndGet();
            respond(exchange, 200, "[]");
        });
        for (String invalid : List.of("[]", "{\"code\":\" \"}", "{\"code\":\"denied\"}",
                "{\"code\":\"denied\",\"message\":\"denied\",\"retryable\":\"yes\"}")) {
            body.set(invalid);
            HttpCatalogClient client = selectedClient(List.of(refused, other));
            CatalogLookupOutcome.Rejected rejection = assertInstanceOf(CatalogLookupOutcome.Rejected.class,
                    client.lookup(service()).get(10, TimeUnit.SECONDS));
            assertEquals("http_403", rejection.code());
        }
        assertEquals(0, second.get());
    }

    @Test
    void incompleteWriteRepliesCannotAcknowledgeANodeOrServiceChange() throws Exception {
        AtomicReference<String> reply = new AtomicReference<>();
        URI endpoint = start(exchange -> {
            exchange.getRequestBody().readAllBytes();
            respond(exchange, 200, reply.get());
        });
        HttpCatalogClient client = selectedClient(List.of(endpoint));
        for (String body : List.of("[]", "null", "{\"node\":\" \"}", "{\"node\":\"node-a\"}",
                "{\"service\":{\"serviceId\":\"payments-1\",\"registered\":1}}")) {
            reply.set(body);
            assertEquals("invalid_response", assertInstanceOf(CatalogOutcome.Retryable.class,
                    client.deregisterNode().get(10, TimeUnit.SECONDS)).code());
            assertEquals("invalid_response", assertInstanceOf(CatalogOutcome.Retryable.class,
                    client.register(endpoint, service()).get(10, TimeUnit.SECONDS)).code());
        }
    }

    @Test
    void anObservationNeedsAnIntegralSequenceAndAReadableDeadline() throws Exception {
        AtomicReference<String> reply = new AtomicReference<>();
        URI endpoint = start(exchange -> {
            exchange.getRequestBody().readAllBytes();
            respond(exchange, 200, reply.get());
        });
        HttpCatalogClient client = selectedClient(List.of(endpoint));
        for (String body : List.of("[]", "{\"sequenceNumber\":2.5}", "{\"sequenceNumber\":2}",
                "{\"sequenceNumber\":2,\"deadline\":\"tomorrow\"}", "{\"sequenceNumber\":9223372036854775808}")) {
            reply.set(body);
            assertEquals("invalid_response", assertInstanceOf(ObservationOutcome.Retryable.class,
                    client.observe(observation(2)).get(10, TimeUnit.SECONDS)).code());
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private final List<HttpServer> servers = new ArrayList<>();
    private final List<HttpCatalogClient> clients = new ArrayList<>();

    @AfterEach
    void closeResources() {
        clients.forEach(HttpCatalogClient::close);
        servers.forEach(server -> server.stop(0));
    }

    @Test
    void registerSendsExactSchemaIdentityHeadersAndUniqueRequestIds() throws Exception {
        List<CapturedRequest> requests = new CopyOnWriteArrayList<>();
        URI endpoint = start(exchange -> {
            requests.add(capture(exchange));
            respond(exchange, 200, "{\"node\":\"node-a\",\"service\":{\"serviceId\":\"payments-1\","
                    + "\"serviceName\":\"payments\",\"nodeId\":\"node-a\",\"tenantId\":\"tenant-a\","
                    + "\"namespace\":\"prod\",\"registered\":true}}");
        });
        HttpCatalogClient client = client(Duration.ofSeconds(10));
        ServiceDefinition service = service();

        assertInstanceOf(CatalogOutcome.Success.class, client.register(endpoint, service).get(10, TimeUnit.SECONDS));
        assertInstanceOf(CatalogOutcome.Success.class, client.register(endpoint, service).get(10, TimeUnit.SECONDS));

        assertEquals(2, requests.size());
        CapturedRequest first = requests.getFirst();
        assertEquals("PUT", first.method());
        assertEquals("/v1/catalog/register", first.path());
        assertEquals("node-a", first.header("X-Qraft-Node"));
        assertEquals("tenant-a", first.header("X-Qraft-Tenant"));
        assertEquals("prod", first.header("X-Qraft-Namespace"));
        JsonNode envelope = JSON.readTree(first.body());
        assertEquals(1, envelope.size(), "a service registration carries the service under one key");
        JsonNode body = envelope.path("service");
        assertEquals(10, body.size());
        assertEquals(List.of("http", "tcp"), JSON.convertValue(body.path("checks"), List.class));
        assertEquals("payments-1", body.path("serviceId").textValue());
        assertEquals("payments", body.path("serviceName").textValue());
        assertEquals("127.0.0.1", body.path("address").textValue());
        assertEquals(9090, body.path("port").intValue());
        assertEquals(List.of("blue"), JSON.convertValue(body.path("tags"), List.class));
        assertEquals(Map.of("team", "platform"), JSON.convertValue(body.path("metadata"), Map.class));
        assertEquals("dc-1", body.path("datacenter").textValue());
        assertEquals("eu-west", body.path("region").textValue());
        assertTrue(body.path("enabled").booleanValue());
        assertFalse(body.has("health"));
        assertFalse(first.header("X-Request-Id").isBlank());
        assertNotEquals(first.header("X-Request-Id"), requests.get(1).header("X-Request-Id"));
    }

    @Test
    void everyRequestOfAClientWithANodeIdCarriesItAndAClientWithoutOneSendsNone() throws Exception {
        String nodeUuid = "1b4e28ba-2fa1-4d2a-883f-0016d3cca427";
        List<CapturedRequest> requests = new CopyOnWriteArrayList<>();
        URI endpoint = start(exchange -> {
            requests.add(capture(exchange));
            respond(exchange, 200, "{\"node\":\"node-a\"}");
        });
        HttpCatalogClient identified = new HttpCatalogClient(HttpClient.newHttpClient(), JSON, List.of(endpoint),
                "node-a", nodeUuid, "tenant-a", "prod", "dc-1", "eu-west", Duration.ofSeconds(10),
                new ServerContactTracker(java.time.Clock.systemUTC()));
        clients.add(identified);

        identified.registerNode(Node.of("node-a", "127.0.0.1", "dc-1", "eu-west", Map.of()))
                .get(10, TimeUnit.SECONDS);
        identified.heartbeatNode(1, "reg-1").get(10, TimeUnit.SECONDS);
        identified.register(service()).get(10, TimeUnit.SECONDS);
        identified.deregisterNode().get(10, TimeUnit.SECONDS);
        assertEquals(4, requests.size());
        for (CapturedRequest request : requests) {
            assertEquals(nodeUuid, request.header("X-Qraft-Node-ID"), request.path());
        }

        requests.clear();
        client(Duration.ofSeconds(10)).register(endpoint, service()).get(10, TimeUnit.SECONDS);
        assertEquals(1, requests.size());
        assertNull(requests.getFirst().header("X-Qraft-Node-ID"), "a client without a node ID sends none");
    }

    @Test
    void deregisterTreatsAlreadyAbsentAsSuccess() throws Exception {
        List<CapturedRequest> requests = new CopyOnWriteArrayList<>();
        URI endpoint = start(exchange -> {
            requests.add(capture(exchange));
            respond(exchange, 200, "{\"node\":\"node-a\",\"serviceId\":\"payments-1\",\"deregistered\":false}");
        });
        HttpCatalogClient client = client(Duration.ofSeconds(10));

        CatalogOutcome.Success outcome = assertInstanceOf(CatalogOutcome.Success.class,
                client.deregister(endpoint, "payments-1").get(10, TimeUnit.SECONDS));
        assertFalse(outcome.changed());
        assertEquals("/v1/catalog/deregister", requests.getFirst().path());
        assertEquals(JSON.readTree("{\"serviceId\":\"payments-1\"}"), JSON.readTree(requests.getFirst().body()));
        assertEquals("node-a", requests.getFirst().header("X-Qraft-Node"));
    }

    @Test
    void classifiesEnvelopeAndStatusOutcomesAndExposesLeaderHint() throws Exception {
        URI endpoint = start(exchange -> {
            String id = JSON.readTree(exchange.getRequestBody()).path("serviceId").asText();
            switch (id) {
                case "retry-envelope" -> respond(exchange, 400,
                        "{\"code\":\"draining\",\"message\":\"later\",\"retryable\":true,"
                                + "\"leaderId\":\"node-b\"}");
                case "reject-envelope" -> respond(exchange, 503,
                        "{\"code\":\"invalid_registration\",\"message\":\"bad\","
                                + "\"retryable\":false}");
                case "malformed-server" -> respond(exchange, 500, "not-json");
                case "malformed-client" -> respond(exchange, 400, "not-json");
                case "rate-limited" -> respond(exchange, 429, "not-json");
                // Code defects list, decision 1: the server marks an unknown outcome not retryable; the
                // client's own writes are idempotent, so it replays them by the code.
                case "outcome-unknown" -> respond(exchange, 503,
                        "{\"code\":\"outcome_unknown\",\"message\":\"response lost\","
                                + "\"retryable\":false}");
                case "bad-gateway" -> respond(exchange, 502, "not-json");
                case "unavailable" -> respond(exchange, 503, "not-json");
                case "bad-success" -> respond(exchange, 200, "{\"serviceId\":\"bad-success\"}");
                default -> respond(exchange, 504, "not-json");
            }
        });
        HttpCatalogClient client = client(Duration.ofSeconds(10));

        CatalogOutcome.Retryable retry = assertInstanceOf(CatalogOutcome.Retryable.class,
                client.deregister(endpoint, "retry-envelope").get(10, TimeUnit.SECONDS));
        assertEquals("draining", retry.code());
        assertEquals("later", retry.message());
        assertEquals("node-b", retry.leaderId());
        CatalogOutcome.Rejected rejected = assertInstanceOf(CatalogOutcome.Rejected.class,
                client.deregister(endpoint, "reject-envelope").get(10, TimeUnit.SECONDS));
        assertEquals("invalid_registration", rejected.code());
        assertInstanceOf(CatalogOutcome.Retryable.class,
                client.deregister(endpoint, "malformed-server").get(10, TimeUnit.SECONDS));
        assertInstanceOf(CatalogOutcome.Rejected.class,
                client.deregister(endpoint, "malformed-client").get(10, TimeUnit.SECONDS));
        assertInstanceOf(CatalogOutcome.Retryable.class,
                client.deregister(endpoint, "rate-limited").get(10, TimeUnit.SECONDS));
        CatalogOutcome.Retryable unknown = assertInstanceOf(CatalogOutcome.Retryable.class,
                client.deregister(endpoint, "outcome-unknown").get(10, TimeUnit.SECONDS));
        assertEquals("outcome_unknown", unknown.code());
        assertInstanceOf(CatalogOutcome.Retryable.class,
                client.deregister(endpoint, "bad-gateway").get(10, TimeUnit.SECONDS));
        assertInstanceOf(CatalogOutcome.Retryable.class,
                client.deregister(endpoint, "unavailable").get(10, TimeUnit.SECONDS));
        assertInstanceOf(CatalogOutcome.Retryable.class,
                client.deregister(endpoint, "gateway-timeout").get(10, TimeUnit.SECONDS));
        CatalogOutcome.Retryable malformedSuccess = assertInstanceOf(CatalogOutcome.Retryable.class,
                client.deregister(endpoint, "bad-success").get(10, TimeUnit.SECONDS));
        assertEquals("invalid_response", malformedSuccess.code());
    }

    @Test
    void aRegistrationTheCatalogRejectsIsNotRetried() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        URI endpoint = start(exchange -> {
            attempts.incrementAndGet();
            respond(exchange, 409, "{\"code\":\"registration_rejected\","
                    + "\"message\":\"The replicated catalog did not accept the registration\","
                    + "\"retryable\":false,\"requestId\":\"r-1\"}");
        });
        HttpCatalogClient client = client(Duration.ofSeconds(10));

        CatalogOutcome.Rejected rejected = assertInstanceOf(CatalogOutcome.Rejected.class,
                client.register(endpoint, service()).get(10, TimeUnit.SECONDS));

        assertEquals("registration_rejected", rejected.code());
        assertEquals(1, attempts.get());
    }

    @Test
    void timeoutAndConnectionRefusalAreRetryableWithinTheBound() throws Exception {
        java.util.concurrent.CountDownLatch releaseResponse = new java.util.concurrent.CountDownLatch(1);
        URI slow = start(exchange -> {
            try {
                // Held until the client has returned, so a returned outcome proves the request timeout applied.
                releaseResponse.await(30, TimeUnit.SECONDS);
                respond(exchange, 200, "{\"serviceId\":\"slow\",\"deregistered\":true}");
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        HttpCatalogClient client = client(Duration.ofMillis(50));
        CatalogOutcome.Retryable timedOut;
        try {
            timedOut = assertInstanceOf(CatalogOutcome.Retryable.class,
                    client.deregister(slow, "slow").get(10, TimeUnit.SECONDS));
        } finally {
            releaseResponse.countDown();
        }
        assertEquals("request_timeout", timedOut.code());

        URI refused;
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            refused = URI.create("http://127.0.0.1:" + socket.getLocalPort());
        }
        // Windows retries a refused loopback connection for about two seconds, so the refusal is observed
        // with a bound that cannot expire first; the 50 ms client would report a timeout instead.
        CatalogOutcome.Retryable offline = assertInstanceOf(CatalogOutcome.Retryable.class,
                client(Duration.ofSeconds(10)).deregister(refused, "offline").get(20, TimeUnit.SECONDS));
        assertEquals("transport_error", offline.code());
    }

    @Test
    void closesOwnedHttpClientExactlyOnceAndRejectsLaterCalls() {
        CloseTrackingHttpClientFixture transport = new CloseTrackingHttpClientFixture(HttpClient.newHttpClient());
        HttpCatalogClient client = new HttpCatalogClient(transport, JSON, "node-a", "tenant-a", "prod",
                "dc-1", "eu-west", Duration.ofSeconds(10));
        clients.add(client);

        client.close();
        client.close();

        assertEquals(1, transport.closeCount.get());
        assertThrows(IllegalStateException.class,
                () -> client.deregister(URI.create("http://127.0.0.1:1"), "closed"));
    }

    @Test
    void rotatesRetryableSeedsAndPrefersTheEndpointThatSucceeded() throws Exception {
        URI refused;
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            refused = URI.create("http://127.0.0.1:" + socket.getLocalPort());
        }
        AtomicInteger retryableAttempts = new AtomicInteger();
        URI retryable = start(exchange -> {
            retryableAttempts.incrementAndGet();
            respond(exchange, 503, "{\"code\":\"outcome_unknown\","
                    + "\"message\":\"response lost\",\"retryable\":true}");
        });
        AtomicInteger successfulAttempts = new AtomicInteger();
        URI successful = start(exchange -> {
            successfulAttempts.incrementAndGet();
            respond(exchange, 200, "{\"node\":\"node-a\",\"service\":{\"serviceId\":\"payments-1\","
                    + "\"serviceName\":\"payments\",\"nodeId\":\"node-a\",\"tenantId\":\"tenant-a\","
                    + "\"namespace\":\"prod\",\"registered\":true}}");
        });
        HttpCatalogClient client = selectedClient(List.of(refused, retryable, successful));

        assertInstanceOf(CatalogOutcome.Success.class, client.register(service()).get(10, TimeUnit.SECONDS));
        assertEquals(1, retryableAttempts.get());
        assertEquals(1, successfulAttempts.get());

        assertInstanceOf(CatalogOutcome.Success.class, client.register(service()).get(10, TimeUnit.SECONDS));
        assertEquals(1, retryableAttempts.get(), "the preferred successful seed must be tried first");
        assertEquals(2, successfulAttempts.get());
    }

    @Test
    void whenEverySeedIsRetryableEachIsTriedExactlyOnceAndTheLastAnswerIsReturned() throws Exception {
        List<AtomicInteger> attempts = List.of(new AtomicInteger(), new AtomicInteger(), new AtomicInteger());
        List<URI> seeds = new java.util.ArrayList<>();
        for (int seed = 0; seed < attempts.size(); seed++) {
            AtomicInteger counter = attempts.get(seed);
            String code = "busy-" + seed;
            seeds.add(start(exchange -> {
                counter.incrementAndGet();
                respond(exchange, 503, "{\"code\":\"" + code + "\",\"message\":\"later\",\"retryable\":true}");
            }));
        }
        HttpCatalogClient client = selectedClient(seeds);

        CatalogOutcome registered = client.register(service()).get(10, TimeUnit.SECONDS);
        assertEquals(List.of(1, 1, 1), counts(attempts), "a registration cycle tries each seed once");
        assertEquals("busy-2", assertInstanceOf(CatalogOutcome.Retryable.class, registered).code());

        CatalogLookupOutcome lookedUp = client.lookup(service()).get(10, TimeUnit.SECONDS);
        assertEquals(List.of(2, 2, 2), counts(attempts), "a lookup cycle tries each seed once");
        assertEquals("busy-2", assertInstanceOf(CatalogLookupOutcome.Retryable.class, lookedUp).code());

        ObservationOutcome observed = client.observe(observation(7)).get(10, TimeUnit.SECONDS);
        assertEquals(List.of(3, 3, 3), counts(attempts), "an observation cycle tries each seed once");
        assertEquals("busy-2", assertInstanceOf(ObservationOutcome.Retryable.class, observed).code());
    }

    private static List<Integer> counts(List<AtomicInteger> attempts) {
        return attempts.stream().map(AtomicInteger::get).toList();
    }

    @Test
    void rejectedOutcomeStopsTheSeedCycle() throws Exception {
        AtomicInteger rejectedAttempts = new AtomicInteger();
        URI rejected = start(exchange -> {
            rejectedAttempts.incrementAndGet();
            respond(exchange, 400, "{\"code\":\"invalid_registration\","
                    + "\"message\":\"bad request\",\"retryable\":false}");
        });
        AtomicInteger laterAttempts = new AtomicInteger();
        URI later = start(exchange -> {
            laterAttempts.incrementAndGet();
            respond(exchange, 200, "{\"node\":\"node-a\",\"service\":{\"serviceId\":\"payments-1\",\"registered\":true}}");
        });
        HttpCatalogClient client = selectedClient(List.of(rejected, later));

        assertInstanceOf(CatalogOutcome.Rejected.class, client.register(service()).get(10, TimeUnit.SECONDS));
        assertEquals(1, rejectedAttempts.get());
        assertEquals(0, laterAttempts.get());
    }

    @Test
    void nodeServicesReadsThisNodesServicesInItsScopeAndKeepsOnlyThoseThatAreItsOwn() throws Exception {
        List<CapturedRequest> reads = new CopyOnWriteArrayList<>();
        URI endpoint = start(exchange -> {
            reads.add(capture(exchange));
            respond(exchange, 200, "[{\"serviceId\":\"payments-1\",\"nodeId\":\"node-a\","
                    + "\"tenantId\":\"tenant-a\",\"namespace\":\"prod\"},"
                    + "{\"serviceId\":\"another-node\",\"nodeId\":\"node-b\","
                    + "\"tenantId\":\"tenant-a\",\"namespace\":\"prod\"},"
                    + "{\"serviceId\":\"another-scope\",\"nodeId\":\"node-a\","
                    + "\"tenantId\":\"tenant-a\",\"namespace\":\"test\"}]");
        });

        Optional<Set<String>> services = selectedClient(List.of(endpoint)).nodeServices().get(10, TimeUnit.SECONDS);

        assertEquals(Optional.of(Set.of("payments-1")), services);
        assertEquals("GET", reads.getFirst().method());
        assertEquals("/v1/catalog/node-services/node-a", reads.getFirst().path());
        assertEquals("tenant-a", reads.getFirst().header("X-Qraft-Tenant"));
        assertEquals("prod", reads.getFirst().header("X-Qraft-Namespace"));
    }

    @Test
    void nodeServicesTriesTheNextSeedAndIsEmptyWhenNoSeedCanAnswer() throws Exception {
        AtomicInteger firstAttempts = new AtomicInteger();
        URI busy = start(exchange -> {
            firstAttempts.incrementAndGet();
            respond(exchange, 503, "{\"code\":\"busy\",\"message\":\"later\",\"retryable\":true}");
        });
        URI answering = start(exchange -> respond(exchange, 200, "[]"));

        assertEquals(Optional.of(Set.of()),
                selectedClient(List.of(busy, answering)).nodeServices().get(10, TimeUnit.SECONDS));
        assertEquals(1, firstAttempts.get());

        assertEquals(Optional.empty(),
                selectedClient(List.of(busy)).nodeServices().get(10, TimeUnit.SECONDS));
        URI malformed = start(exchange -> respond(exchange, 200, "{}"));
        assertEquals(Optional.empty(),
                selectedClient(List.of(malformed)).nodeServices().get(10, TimeUnit.SECONDS));
    }

    @Test
    void lookupMatchesTheCompleteScopedIdentityAndClassifiesAbsence() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        List<CapturedRequest> lookups = new CopyOnWriteArrayList<>();
        URI endpoint = start(exchange -> {
            attempts.incrementAndGet();
            lookups.add(capture(exchange));
            assertEquals("GET", exchange.getRequestMethod());
            assertEquals("/v1/catalog/service/payments", exchange.getRequestURI().getPath());
            respond(exchange, 200, "[{\"serviceId\":\"payments-1\","
                    + "\"serviceName\":\"payments\",\"nodeId\":\"other-node\","
                    + "\"tenantId\":\"tenant-a\",\"namespace\":\"prod\"}]");
        });
        HttpCatalogClient client = selectedClient(List.of(endpoint));

        assertInstanceOf(CatalogLookupOutcome.Absent.class,
                client.lookup(service()).get(10, TimeUnit.SECONDS));
        // The server confines a catalog read to the scope headers; without them it would read the
        // default scope, and a client in any other scope would find its own services absent.
        assertEquals("tenant-a", lookups.getFirst().header("X-Qraft-Tenant"));
        assertEquals("prod", lookups.getFirst().header("X-Qraft-Namespace"));

        servers.getFirst().removeContext("/");
        servers.getFirst().createContext("/", exchange -> respond(exchange, 200,
                "[{\"serviceId\":\"payments-1\",\"serviceName\":\"payments\","
                        + "\"nodeId\":\"node-a\",\"tenantId\":\"tenant-a\","
                        + "\"namespace\":\"prod\"}]"));
        assertInstanceOf(CatalogLookupOutcome.Present.class,
                client.lookup(service()).get(10, TimeUnit.SECONDS));
        assertEquals(1, attempts.get());
    }

    @Test
    void observeSendsTheObservationSchemaWithScopedIdentity() throws Exception {
        List<CapturedRequest> requests = new java.util.concurrent.CopyOnWriteArrayList<>();
        URI endpoint = start(exchange -> {
            requests.add(capture(exchange));
            respond(exchange, 200, "{\"serviceId\":\"payments-1\",\"checkId\":\"http\",\"nodeId\":\"node-a\","
                    + "\"tenantId\":\"tenant-a\",\"namespace\":\"prod\",\"sequenceNumber\":7,"
                    + "\"status\":\"WARNING\",\"deadline\":\"2026-09-26T10:00:30Z\",\"accepted\":true}");
        });
        HttpCatalogClient client = selectedClient(List.of(endpoint));

        ObservationOutcome outcome = client.observe(observation(7)).get(10, TimeUnit.SECONDS);

        assertEquals(new ObservationOutcome.Accepted(7, Instant.parse("2026-09-26T10:00:30Z")), outcome);
        CapturedRequest request = requests.getFirst();
        assertEquals("PUT", request.method());
        assertEquals("/v1/catalog/check/observe", request.path());
        assertEquals("node-a", request.header("X-Qraft-Node"));
        assertEquals("tenant-a", request.header("X-Qraft-Tenant"));
        assertEquals("prod", request.header("X-Qraft-Namespace"));
        assertEquals("application/json", request.header("Content-Type"));
        assertEquals(JSON.readTree("""
                {"serviceId":"payments-1","checkId":"http","status":"warning","sequenceNumber":7,
                 "observedAt":"2026-09-26T09:59:59.500Z","ttlMillis":30000,"required":false,
                 "output":"HTTP 429","deregisterAfterMillis":120000}
                """), JSON.readTree(request.body()));
    }

    @Test
    void classifiesStaleMissingRejectedRetryableAndMalformedObservationResponses() throws Exception {
        AtomicReference<String[]> reply = new AtomicReference<>();
        URI endpoint = start(exchange -> respond(exchange, Integer.parseInt(reply.get()[0]), reply.get()[1]));
        HttpCatalogClient client = selectedClient(List.of(endpoint));

        reply.set(new String[] {"409", "{\"code\":\"stale_observation\",\"message\":\"older\","
                + "\"retryable\":false,\"currentSequenceNumber\":9}"});
        assertEquals(new ObservationOutcome.Stale(9), client.observe(observation(7)).get(10, TimeUnit.SECONDS));

        reply.set(new String[] {"404", "{\"code\":\"service_not_found\",\"message\":\"missing\","
                + "\"retryable\":false}"});
        assertEquals(new ObservationOutcome.Rejected("service_not_found", "missing", null),
                client.observe(observation(7)).get(10, TimeUnit.SECONDS));

        reply.set(new String[] {"503", "{\"code\":\"leader_unavailable\",\"message\":\"no leader\","
                + "\"retryable\":true,\"leaderId\":\"node-2\"}"});
        assertEquals(new ObservationOutcome.Retryable("leader_unavailable", "no leader", "node-2"),
                client.observe(observation(7)).get(10, TimeUnit.SECONDS));

        reply.set(new String[] {"409", "{\"code\":\"stale_observation\",\"message\":\"older\","
                + "\"retryable\":false}"});
        assertInstanceOf(ObservationOutcome.Rejected.class, client.observe(observation(7)).get(10, TimeUnit.SECONDS));

        reply.set(new String[] {"409", "{\"currentSequenceNumber\":9}"});
        assertEquals(new ObservationOutcome.Rejected("http_409", "HTTP 409 returned a malformed error response", null),
                client.observe(observation(7)).get(10, TimeUnit.SECONDS));
        reply.set(new String[] {"409", "{\"code\":\"conflict\",\"message\":\"different check\","
                + "\"retryable\":false,\"currentSequenceNumber\":9}"});
        assertEquals(new ObservationOutcome.Rejected("conflict", "different check", null),
                client.observe(observation(7)).get(10, TimeUnit.SECONDS));

        reply.set(new String[] {"200", "{\"accepted\":true}"});
        ObservationOutcome malformed = client.observe(observation(7)).get(10, TimeUnit.SECONDS);
        assertEquals("invalid_response", ((ObservationOutcome.Retryable) malformed).code());
    }

    @Test
    void observeRotatesRetryableSeedsAndAStaleAnswerEndsTheCycle() throws Exception {
        URI refused;
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            refused = URI.create("http://127.0.0.1:" + socket.getLocalPort());
        }
        AtomicInteger staleAttempts = new AtomicInteger();
        URI stale = start(exchange -> {
            staleAttempts.incrementAndGet();
            respond(exchange, 409, "{\"code\":\"stale_observation\",\"message\":\"older\","
                    + "\"retryable\":false,\"currentSequenceNumber\":12}");
        });
        AtomicInteger laterAttempts = new AtomicInteger();
        URI later = start(exchange -> {
            laterAttempts.incrementAndGet();
            respond(exchange, 500, "{}");
        });
        ServerContactTracker contact = new ServerContactTracker(java.time.Clock.systemUTC());
        HttpCatalogClient client = new HttpCatalogClient(HttpClient.newHttpClient(), JSON,
                List.of(refused, stale, later), "node-a", "tenant-a", "prod", "dc-1", "eu-west",
                Duration.ofSeconds(10), contact);
        clients.add(client);

        assertEquals(new ObservationOutcome.Stale(12), client.observe(observation(7)).get(10, TimeUnit.SECONDS));
        assertEquals(1, staleAttempts.get());
        assertEquals(0, laterAttempts.get());
        assertNotNull(contact.lastSuccessfulContact(), "a stale answer is still a successful server contact");

        client.observe(observation(13)).get(10, TimeUnit.SECONDS);
        assertEquals(2, staleAttempts.get(), "the endpoint that answered is preferred next time");
    }

    private static CheckObservation observation(long sequenceNumber) {
        return new CheckObservation("payments-1", "http", CheckStatus.WARNING, sequenceNumber,
                Instant.parse("2026-09-26T09:59:59.500Z"), Duration.ofSeconds(30), false, "HTTP 429",
                Duration.ofMinutes(2));
    }

    private HttpCatalogClient client(Duration timeout) {
        HttpCatalogClient client = new HttpCatalogClient(HttpClient.newHttpClient(), JSON,
                "node-a", "tenant-a", "prod", "dc-1", "eu-west", timeout);
        clients.add(client);
        return client;
    }

    @Test
    void aForwardedReadCarriesItsRequestIdAndIdentityAndComesBackAsItCame() throws Exception {
        AtomicReference<CapturedRequest> request = new AtomicReference<>();
        AtomicReference<String> query = new AtomicReference<>();
        URI server = start(exchange -> {
            query.set(exchange.getRequestURI().getRawQuery());
            request.set(new CapturedRequest(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                    exchange.getRequestHeaders(), ""));
            exchange.getResponseHeaders().set("X-Qraft-Index", "7");
            exchange.getResponseHeaders().set("X-Qraft-Leader-Id", "server-2");
            respond(exchange, 200, "[1,2]");
        });

        ForwardedRead read = selectedClient(List.of(server)).forwardRead("/v1/health/service/web?passing", "request-7", java.util.Map.of())
                .get(10, TimeUnit.SECONDS).orElseThrow();

        assertEquals(new ForwardedRead(200, "[1,2]", java.util.Optional.of("7"), java.util.Optional.of("server-2"),
                java.util.Optional.empty()), read);
        assertEquals("GET", request.get().method());
        assertEquals("/v1/health/service/web", request.get().path());
        assertEquals("passing", query.get());
        assertEquals("request-7", request.get().header("X-Request-Id"));
        assertEquals("node-a", request.get().header("X-Qraft-Node"));
        assertEquals("tenant-a", request.get().header("X-Qraft-Tenant"));
    }

    @Test
    void aForwardedReadCarriesTheCallersScopeInPlaceOfTheClientsOwn() throws Exception {
        AtomicReference<CapturedRequest> request = new AtomicReference<>();
        URI server = start(exchange -> {
            request.set(new CapturedRequest(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                    exchange.getRequestHeaders(), ""));
            respond(exchange, 200, "[]");
        });
        HttpCatalogClient client = selectedClient(List.of(server));

        client.forwardRead("/v1/catalog/services", "r",
                java.util.Map.of("X-Qraft-Tenant", "acme", "X-Qraft-Namespace", "staging")).get(10, TimeUnit.SECONDS);
        assertEquals("acme", request.get().header("X-Qraft-Tenant"));
        assertEquals("staging", request.get().header("X-Qraft-Namespace"));

        client.forwardRead("/v1/catalog/services", "r", java.util.Map.of("X-Qraft-Namespace", "staging"))
                .get(10, TimeUnit.SECONDS);
        assertEquals("tenant-a", request.get().header("X-Qraft-Tenant"));
        assertEquals("staging", request.get().header("X-Qraft-Namespace"));
    }

    @Test
    void aForwardedReadThatARefusesIsPassedOnWithoutAskingAnotherSeed() throws Exception {
        AtomicInteger secondAttempts = new AtomicInteger();
        URI refusing = start(exchange -> respond(exchange, 404, "{\"code\":\"not_found\"}"));
        URI second = start(exchange -> {
            secondAttempts.incrementAndGet();
            respond(exchange, 200, "[]");
        });

        ForwardedRead read = selectedClient(List.of(refusing, second)).forwardRead("/v1/catalog/nodes", "r", java.util.Map.of())
                .get(10, TimeUnit.SECONDS).orElseThrow();

        assertEquals(404, read.status());
        assertEquals("{\"code\":\"not_found\"}", read.body());
        assertEquals(java.util.Optional.empty(), read.index());
        assertEquals(0, secondAttempts.get());
    }

    @Test
    void aForwardedReadTriesTheNextSeedWhenOneIsBusyOrDown() throws Exception {
        URI refused;
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            refused = URI.create("http://127.0.0.1:" + socket.getLocalPort());
        }
        URI busy = start(exchange -> respond(exchange, 503, "{\"code\":\"busy\",\"retryable\":true}"));
        URI limited = start(exchange -> respond(exchange, 429, "{\"code\":\"limited\",\"retryable\":true}"));
        URI answering = start(exchange -> respond(exchange, 200, "[]"));

        assertEquals(200, selectedClient(List.of(refused, busy, limited, answering))
                .forwardRead("/v1/catalog/nodes", "r", java.util.Map.of()).get(10, TimeUnit.SECONDS).orElseThrow().status());
    }

    @Test
    void aForwardedReadThatEverySeedRefusesGivesTheLastAnswerAndOneNoSeedAnswersGivesNothing() throws Exception {
        URI refused;
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            refused = URI.create("http://127.0.0.1:" + socket.getLocalPort());
        }
        URI busy = start(exchange -> respond(exchange, 503, "{\"code\":\"busy\",\"retryable\":true}"));

        assertEquals(503, selectedClient(List.of(refused, busy)).forwardRead("/v1/catalog/nodes", "r", java.util.Map.of())
                .get(10, TimeUnit.SECONDS).orElseThrow().status());
        assertEquals(503, selectedClient(List.of(busy, refused)).forwardRead("/v1/catalog/nodes", "r", java.util.Map.of())
                .get(10, TimeUnit.SECONDS).orElseThrow().status(), "the seed that did answer says more than one that did not");
        assertEquals(java.util.Optional.empty(), selectedClient(List.of(refused)).forwardRead("/v1/catalog/nodes", "r", java.util.Map.of())
                .get(10, TimeUnit.SECONDS));
    }

    /**
     * Open-items task list, decision 2: the analysis of 2026-11-13 had to infer from timings that a client had sent a
     * request again to another server, because it logged neither that nor giving up. Each request passed over to the
     * next server, and each that no server took, is logged at INFO with what the server answered.
     */
    @Test
    void eachRequestPassedOverToTheNextServerAndEachNoServerTookIsLoggedAtInfoWithWhatTheServerAnswered()
            throws Exception {
        String busy = "{\"code\":\"leader_unavailable\",\"message\":\"no leader\",\"retryable\":true}";
        URI first = start(exchange -> respond(exchange, 503, busy));
        URI second = start(exchange -> respond(exchange, 503, busy));
        HttpCatalogClient client = selectedClient(List.of(first, second));
        String code = "leader_unavailable";

        assertRetryLogged(() -> client.register(service()), "the registration of service payments-1", code,
                first, second);
        assertRetryLogged(() -> client.deregister("payments-1"), "the deregistration of service payments-1", code,
                first, second);
        assertRetryLogged(() -> client.registerNode(Node.of("node-a", "127.0.0.1", null, null, null)),
                "the registration of node node-a", code, first, second);
        assertRetryLogged(() -> client.heartbeatNode(4, "registration-1"), "the heartbeat of node node-a", code,
                first, second);
        assertRetryLogged(client::deregisterNode, "the deregistration of node node-a", code, first, second);
        assertRetryLogged(() -> client.lookup(service()), "the lookup of service payments", code, first, second);
        assertRetryLogged(() -> client.observe(observation(7)), "the observation of check payments-1/http", code,
                first, second);
        assertRetryLogged(client::nodeServices, "the read of node node-a's services", "HTTP 503", first, second);
        assertRetryLogged(() -> client.resolveAcl("secret"), "a token's resolution", "HTTP 503 leader_unavailable",
                first, second);
        // A path's query can carry a token (?token=), so the line names the path alone.
        assertRetryLogged(() -> client.forwardRead("/v1/catalog/nodes?index=3&token=s3cret", "r", Map.of()),
                "the forwarded read of /v1/catalog/nodes", "HTTP 503", first, second);
        assertRetryLogged(() -> client.forward("PUT", "/v1/kv/a?token=s3cret", new byte[0], "r", Map.of()),
                "the forwarded PUT of /v1/kv/a", "HTTP 503", first, second);
    }

    /**
     * Open-items task list, decision 3: an observation that must land by a time is given up on a server that has not
     * answered in its share of the time left, so the next server is still tried in time. With the 10 s request timeout
     * alone, the first attempt would outlast the observation's two seconds.
     */
    @Test
    void anObservationThatMustLandSoonIsGivenUpOnAServerThatDoesNotAnswerInItsShareOfTheTimeLeft() throws Exception {
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        URI silent = start(exchange -> {
            try {
                release.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        URI accepting = start(exchange -> respond(exchange, 200,
                "{\"sequenceNumber\":7,\"deadline\":\"2026-09-26T10:00:29.500Z\"}"));
        HttpCatalogClient client = selectedClient(List.of(silent, accepting));
        try {
            ObservationOutcome outcome = client.observe(observation(7), Instant.now().plusSeconds(2))
                    .get(5, TimeUnit.SECONDS);

            assertInstanceOf(ObservationOutcome.Accepted.class, outcome);
        } finally {
            release.countDown();
        }
    }

    @Test
    void anObservationWithNoTimeLeftToShareIsSentWithTheRequestTimeout() throws Exception {
        // Once the check's time has run out, nothing is saved by giving up early: the observation starts it afresh.
        URI accepting = start(exchange -> respond(exchange, 200,
                "{\"sequenceNumber\":7,\"deadline\":\"2026-09-26T10:00:29.500Z\"}"));

        assertInstanceOf(ObservationOutcome.Accepted.class, selectedClient(List.of(accepting))
                .observe(observation(7), Instant.now().minusSeconds(1)).get(5, TimeUnit.SECONDS));
    }

    @Test
    void aRequestTheFirstServerTakesLogsNoRetry() throws Exception {
        URI answering = start(exchange -> respond(exchange, 200, "{\"node\":\"node-a\",\"service\":{\"serviceId\":"
                + "\"payments-1\",\"serviceName\":\"payments\",\"nodeId\":\"node-a\",\"tenantId\":\"tenant-a\","
                + "\"namespace\":\"prod\",\"registered\":true}}"));
        HttpCatalogClient client = selectedClient(List.of(answering, start(exchange -> respond(exchange, 503, "{}"))));

        assertEquals(List.of(), infoLines(() -> client.register(service())));
    }

    private static void assertRetryLogged(java.util.concurrent.Callable<? extends CompletableFuture<?>> call,
            String what, String answer, URI first, URI second) throws Exception {
        assertEquals(List.of(
                        what + " was not taken by " + first + " (" + answer + "); trying " + second,
                        "No server took " + what + ": 2 tried, the last, " + second + ", answered " + answer),
                infoLines(call), what);
    }

    /** The INFO lines the client logs while {@code call} runs to its end. */
    private static List<String> infoLines(java.util.concurrent.Callable<? extends CompletableFuture<?>> call)
            throws Exception {
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(HttpCatalogClient.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            call.call().get(10, TimeUnit.SECONDS);
        } finally {
            logger.detachAppender(appender);
        }
        return LogCapturesHelper.snapshot(appender).stream()
                .filter(event -> event.getLevel() == ch.qos.logback.classic.Level.INFO)
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage).toList();
    }

    private HttpCatalogClient selectedClient(List<URI> endpoints) {
        HttpCatalogClient client = new HttpCatalogClient(HttpClient.newHttpClient(), JSON, endpoints,
                "node-a", "tenant-a", "prod", "dc-1", "eu-west", Duration.ofSeconds(10));
        clients.add(client);
        return client;
    }

    private URI start(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", handler);
        server.start();
        servers.add(server);
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    private static ServiceDefinition service() {
        return new ServiceDefinition("payments-1", "payments", "127.0.0.1", 9090,
                List.of("blue"), Map.of("team", "platform"), true).withCheckIds(List.of("tcp", "http"));
    }

    private static CapturedRequest capture(HttpExchange exchange) throws IOException {
        return new CapturedRequest(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                exchange.getRequestHeaders(), new String(exchange.getRequestBody().readAllBytes(),
                java.nio.charset.StandardCharsets.UTF_8));
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) { output.write(bytes); }
    }

    private record CapturedRequest(String method, String path, com.sun.net.httpserver.Headers headers, String body) {
        String header(String name) { return headers.getFirst(name); }
    }

    /** Test HTTP client fixture that delegates requests and records closes for ownership assertions. */
    private static final class CloseTrackingHttpClientFixture extends HttpClient {
        private final HttpClient delegate;
        private final AtomicInteger closeCount = new AtomicInteger();

        private CloseTrackingHttpClientFixture(HttpClient delegate) { this.delegate = delegate; }
        @Override public Optional<CookieHandler> cookieHandler() { return delegate.cookieHandler(); }
        @Override public Optional<Duration> connectTimeout() { return delegate.connectTimeout(); }
        @Override public Redirect followRedirects() { return delegate.followRedirects(); }
        @Override public Optional<ProxySelector> proxy() { return delegate.proxy(); }
        @Override public SSLContext sslContext() { return delegate.sslContext(); }
        @Override public SSLParameters sslParameters() { return delegate.sslParameters(); }
        @Override public Optional<Authenticator> authenticator() { return delegate.authenticator(); }
        @Override public Version version() { return delegate.version(); }
        @Override public Optional<Executor> executor() { return delegate.executor(); }
        @Override public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
                throws IOException, InterruptedException { return delegate.send(request, handler); }
        @Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(
                HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            return delegate.sendAsync(request, handler);
        }
        @Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                HttpResponse.BodyHandler<T> handler, HttpResponse.PushPromiseHandler<T> pushHandler) {
            return delegate.sendAsync(request, handler, pushHandler);
        }
        @Override public void close() { closeCount.incrementAndGet(); delegate.close(); }
    }
}
