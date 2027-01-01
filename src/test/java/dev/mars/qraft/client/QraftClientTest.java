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

package dev.mars.qraft.client;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.mars.qraft.client.acl.ClientAclSettings;
import dev.mars.qraft.client.catalog.ServerRetryPolicy;
import dev.mars.qraft.client.config.ClientConfiguration;
import dev.mars.qraft.client.service.LocalDefinitions;
import dev.mars.qraft.client.service.RegistrationClient;
import dev.mars.qraft.client.service.RegistrationStore;
import dev.mars.qraft.common.Node;
import dev.mars.qraft.common.QraftVersion;
import dev.mars.qraft.common.ServiceDefinition;
import dev.mars.qraft.common.tls.TlsSettings;
import dev.mars.qraft.testing.LogCapturesHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests {@link QraftClient} registration, retry, readiness, service reconciliation, and ordered
 * shutdown against a stub server. Retry delays and periodic heartbeats run on a
 * {@link ManualScheduledExecutorHelper}, so a test decides when they fire and proves exactly that none is
 * scheduled.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-03-15
 * @version 1.0
 */
class QraftClientTest {
    private HttpServer server;
    @TempDir
    Path dataDirectory;
    private final ManualScheduledExecutorHelper scheduler = new ManualScheduledExecutorHelper();

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void aMissingTlsAuthorityReleasesTheDirectoryAndBothOwnedSchedulers() throws Exception {
        TlsSettings tls = new TlsSettings("client.tls", dataDirectory.resolve("missing-ca.pem"),
                Optional.empty(), Optional.empty(), List.of("TLSv1.3"));
        ClientConfiguration config = ClientConfiguration.builder().nodeName("tls-client")
                .dataDirectory(dataDirectory).clientPort(0).serverUrl("https://localhost").tls(tls).build();
        ManualScheduledExecutorHelper checks = new ManualScheduledExecutorHelper();
        try {
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> new QraftClient(config, new ServerRetryPolicy(10, 100, () -> 0.0),
                            Clock.systemUTC(), scheduler, checks));
            assertTrue(failure.getMessage().contains("client.tls.caFile"), failure::getMessage);
            assertAll(
                    () -> assertTrue(scheduler.isTerminated(), "registration scheduler"),
                    () -> assertTrue(checks.isTerminated(), "check scheduler"),
                    () -> {
                        try (ClientDataDirectory reopened = ClientDataDirectory.open(dataDirectory)) {
                            assertFalse(reopened.nodeId().isBlank());
                        }
                    });
        } finally {
            scheduler.shutdownNow();
            checks.shutdownNow();
        }
    }

    @Test
    void aClientRegistersItsNodeWithItsVersionInTheMetadata() throws Exception {
        AtomicReference<String> registration = new AtomicReference<>();
        AtomicReference<String> identity = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext(NodeAnswerHelper.REGISTER, exchange -> {
            registration.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            identity.set(exchange.getRequestMethod() + " as " + exchange.getRequestHeaders().getFirst("X-Qraft-Node"));
            NodeAnswerHelper.answer(exchange, 200, "registered", true);
        });
        server.createContext(NodeAnswerHelper.DEREGISTER, NodeAnswerHelper::accept);
        server.start();
        ClientConfiguration config = ClientConfiguration.builder()
                .nodeName("client-1").dataDirectory(dataDirectory).address("127.0.0.1").clientPort(0)
                .datacenter("dc-1").region("eu-west")
                .serverUrl("http://localhost:" + server.getAddress().getPort())
                .heartbeatInterval(60_000)
                .build();
        QraftClient client = manuallyTimedClient(config);

        try {
            assertTrue(client.start().get(10, TimeUnit.SECONDS));
            assertTrue(client.localApi().port() > 0, "port zero binds a port the client is reached on");

            assertEquals("PUT as client-1", identity.get(), "the identity header names the node");
            JsonNode body = new ObjectMapper().readTree(registration.get());
            assertEquals(List.of("node"), fieldNames(body));
            JsonNode node = body.path("node");
            assertEquals(List.of("address", "datacenter", "region", "metadata"), fieldNames(node),
                    "a client sends no name, host name, port, status, or time for its node");
            assertEquals("127.0.0.1", node.path("address").asText());
            assertEquals("dc-1", node.path("datacenter").asText());
            assertEquals("eu-west", node.path("region").asText());
            assertEquals(Set.of(Node.VERSION_METADATA_KEY, Node.REGISTRATION_ID_METADATA_KEY),
                    Set.copyOf(fieldNames(node.path("metadata"))));
            assertEquals(QraftVersion.DEVELOPMENT, node.path("metadata").path(Node.VERSION_METADATA_KEY).asText(),
                    "the node's metadata carries the version of the client's build, which a test run does not"
                            + " take from the jar");
        } finally {
            client.shutdown().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void startsAndShutsDownAgainstServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext(NodeAnswerHelper.REGISTER, exchange -> {
            NodeAnswerHelper.answer(exchange, 200, "registered", true);
        });
        server.createContext(NodeAnswerHelper.DEREGISTER, exchange -> {
            NodeAnswerHelper.answer(exchange, 200, "deregistered", true);
        });
        server.start();

        ClientConfiguration config = ClientConfiguration.builder()
                .nodeName("client-1").dataDirectory(dataDirectory)
                .address("127.0.0.1")
                .clientPort(0)
                .serverUrl("http://localhost:" + server.getAddress().getPort())
                .heartbeatInterval(60_000)
                .build();
        QraftClient client = new QraftClient(config);

        assertTrue(client.start().join());
        assertTrue(client.isRunning());
        assertTrue(client.localApi().isHealthy());
        assertTrue(client.shutdown().join());
        assertFalse(client.isRunning());
        assertFalse(client.localApi().isHealthy());
    }

    @Test
    void aClientHoldsItsDataDirectoryFromConstructionUntilItsShutdownCompletes(@TempDir Path data) throws Exception {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext(NodeAnswerHelper.REGISTER, exchange -> NodeAnswerHelper.answer(exchange, 200,
                "registered", true));
        server.createContext(NodeAnswerHelper.DEREGISTER, exchange -> NodeAnswerHelper.answer(exchange, 200,
                "deregistered", true));
        server.start();
        ClientConfiguration config = ClientConfiguration.builder()
                .nodeName("client-1").dataDirectory(data).address("127.0.0.1").clientPort(0)
                .serverUrl("http://localhost:" + server.getAddress().getPort())
                .heartbeatInterval(60_000)
                .build();

        QraftClient client = new QraftClient(config);
        String nodeId = client.nodeId();
        assertEquals(Files.readString(data.resolve("node-id"), StandardCharsets.UTF_8), nodeId);
        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> new QraftClient(config));
        assertEquals(data + " is in use by another client in this process; a data directory belongs to one"
                + " client at a time", refused.getMessage());
        assertTrue(client.start().join());
        assertTrue(client.shutdown().join());

        QraftClient next = new QraftClient(config);
        try {
            assertEquals(nodeId, next.nodeId(), "the shut-down client let the directory go, with its node ID");
            assertTrue(next.start().join());
        } finally {
            assertTrue(next.shutdown().join());
        }
    }

    @Test
    void remainsLiveButUnreadyWhenInitialRegistrationFails() throws Exception {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext(NodeAnswerHelper.REGISTER, exchange -> {
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        server.start();
        ClientConfiguration config = ClientConfiguration.builder()
                .nodeName("client-1").dataDirectory(dataDirectory)
                .address("127.0.0.1")
                .clientPort(0)
                .serverUrl("http://localhost:" + server.getAddress().getPort())
                .build();
        QraftClient client = new QraftClient(config);

        try {
            assertFalse(client.start().join());
            assertTrue(client.isRunning());
            assertTrue(client.localApi().isHealthy());
            assertFalse(client.localApi().isReady());
        } finally {
            client.shutdown().join();
        }
    }

    @Test
    void rejectedNodeRegistrationIsLoggedAndNeverRetried() throws Exception {
        AtomicInteger registrations = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext(NodeAnswerHelper.REGISTER, exchange -> {
            registrations.incrementAndGet();
            byte[] body = ("{\"code\":\"invalid_registration\",\"message\":\"bad address\","
                    + "\"retryable\":false}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(400, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        server.createContext(NodeAnswerHelper.DEREGISTER, exchange -> {
            NodeAnswerHelper.answer(exchange, 200, "deregistered", false);
        });
        server.start();
        ClientConfiguration config = ClientConfiguration.builder()
                .nodeName("client-1").dataDirectory(dataDirectory).address("127.0.0.1")
                .clientPort(0).serverUrl("http://localhost:" + server.getAddress().getPort())
                .build();
        QraftClient client = manuallyTimedClient(config);
        Logger logger = (Logger) LoggerFactory.getLogger(RegistrationClient.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            assertFalse(client.start().get(10, TimeUnit.SECONDS));

            assertEquals(0, scheduler.pendingCount(), "no registration retry may be scheduled");
            assertEquals(1, registrations.get());
            assertEquals(1, LogCapturesHelper.snapshot(appender).stream().filter(event ->
                    event.getFormattedMessage().contains("nodeName=client-1")
                            && event.getFormattedMessage().contains("invalid_registration")
                            && event.getFormattedMessage().contains("bad address")).count());
        } finally {
            logger.detachAppender(appender);
            assertTrue(client.shutdown().get(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void retriesRegistrationAndBecomesReadyWhenServerRecovers() throws Exception {
        AtomicInteger registrations = new AtomicInteger();
        AtomicInteger heartbeats = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext(NodeAnswerHelper.REGISTER, exchange -> {
            NodeAnswerHelper.answer(exchange, registrations.incrementAndGet() == 1 ? 503 : 200, "registered", true);
        });
        server.createContext(NodeAnswerHelper.HEARTBEAT, exchange -> {
            heartbeats.incrementAndGet();
            NodeAnswerHelper.answer(exchange, 200, "accepted", true);
        });
        server.createContext(NodeAnswerHelper.DEREGISTER, exchange -> {
            NodeAnswerHelper.answer(exchange, 200, "deregistered", true);
        });
        server.start();
        ClientConfiguration config = ClientConfiguration.builder()
                .nodeName("client-1").dataDirectory(dataDirectory)
                .address("127.0.0.1")
                .clientPort(0)
                .serverUrl("http://localhost:" + server.getAddress().getPort())
                .heartbeatInterval(60_000)
                .build();
        QraftClient client = manuallyTimedClient(config);

        try {
            assertFalse(client.start().get(10, TimeUnit.SECONDS),
                    "the initial registration should expose the outage");
            assertEquals(1, scheduler.pendingCount(), "exactly one registration retry is scheduled");
            assertEquals(0, heartbeats.get());

            scheduler.advance(scheduler.nextDelay());
            awaitTrue(() -> scheduler.pendingCount() == 2, "reconciliation and heartbeat are scheduled");
            assertEquals(2, registrations.get(), "registration is retried once");
            assertTrue(client.localApi().isReady(), "successful retry must make the client ready");

            scheduler.advance(Duration.ofMillis(config.getHeartbeatInterval()));
            awaitTrue(() -> heartbeats.get() == 1, "heartbeats begin after recovery");
        } finally {
            client.shutdown().join();
        }
    }

    @Test
    void checksOfADisabledServiceAreNeverRun() throws Exception {
        ClientConfiguration config = ClientConfiguration.builder()
                .nodeName("client-1").dataDirectory(dataDirectory).address("127.0.0.1").clientPort(0)
                .serverUrl("http://localhost:1")
                .services(List.of(
                        new ServiceDefinition("web", "web", "127.0.0.1", 8080, List.of(), Map.of(), true),
                        new ServiceDefinition("legacy", "legacy", "127.0.0.1", 8081, List.of(), Map.of(), false)))
                .healthChecks(List.of(
                        new dev.mars.qraft.client.health.TtlCheck("web", "app", Duration.ofSeconds(30), true),
                        new dev.mars.qraft.client.health.TtlCheck("legacy", "legacy-app", Duration.ofSeconds(30), true)))
                .build();
        QraftClient client = new QraftClient(config);
        try {
            assertTrue(client.statusReporter("web", "app").isPresent(), "an enabled service's check runs");
            assertTrue(client.statusReporter("legacy", "legacy-app").isEmpty(),
                    "a disabled service is not registered, so its checks are never run or reported");
        } finally {
            client.shutdown().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void registrationBackoffGrowsWhileTheServerIsDownAndRestartsAfterSuccess() throws Exception {
        AtomicInteger registrations = new AtomicInteger();
        AtomicInteger heartbeats = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext(NodeAnswerHelper.REGISTER, exchange -> {
            NodeAnswerHelper.answer(exchange, registrations.incrementAndGet() <= 3 ? 503 : 200, "registered", true);
        });
        server.createContext(NodeAnswerHelper.HEARTBEAT, exchange -> {
            NodeAnswerHelper.answer(exchange, heartbeats.incrementAndGet() == 1 ? 404 : 200, "accepted", true);
        });
        server.createContext(NodeAnswerHelper.DEREGISTER, exchange -> {
            NodeAnswerHelper.answer(exchange, 200, "deregistered", true);
        });
        server.start();
        ClientConfiguration config = ClientConfiguration.builder()
                .nodeName("client-1").dataDirectory(dataDirectory).address("127.0.0.1")
                .clientPort(0).serverUrl("http://localhost:" + server.getAddress().getPort())
                .heartbeatInterval(60_000)
                .build();
        QraftClient client = manuallyTimedClient(config);

        try {
            assertFalse(client.start().get(10, TimeUnit.SECONDS));
            // A zero jitter sample reaches the floor, including on the first attempt after a reset.
            assertEquals(Duration.ofMillis(10), scheduler.nextDelay());
            advanceToRegistration(2, registrations);
            assertEquals(Duration.ofMillis(10), scheduler.nextDelay());
            advanceToRegistration(3, registrations);
            assertEquals(Duration.ofMillis(20), scheduler.nextDelay(), "the third retry waits longer");

            scheduler.advance(scheduler.nextDelay());
            awaitTrue(() -> registrations.get() == 4 && scheduler.pendingCount() == 2,
                    "the fourth attempt registers and schedules heartbeats");
            assertTrue(client.localApi().isReady());

            scheduler.advance(Duration.ofMillis(config.getHeartbeatInterval()));
            awaitTrue(() -> scheduler.pendingCount() == 3, "the rejected heartbeat schedules a retry");
            assertEquals(Duration.ofMillis(10), scheduler.nextDelay(),
                    "a successful registration restarts the backoff");
        } finally {
            client.shutdown().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void shutdownCancelsAPendingRegistrationRetry() throws Exception {
        AtomicInteger registrations = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext(NodeAnswerHelper.REGISTER, exchange -> {
            registrations.incrementAndGet();
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        server.start();
        ClientConfiguration config = ClientConfiguration.builder()
                .nodeName("client-1").dataDirectory(dataDirectory).address("127.0.0.1")
                .clientPort(0).serverUrl("http://localhost:" + server.getAddress().getPort())
                .build();
        QraftClient client = manuallyTimedClient(config);

        assertFalse(client.start().get(10, TimeUnit.SECONDS));
        assertEquals(1, scheduler.pendingCount(), "a registration retry is pending");

        client.shutdown().get(10, TimeUnit.SECONDS);

        assertEquals(0, scheduler.pendingCount(), "shutdown leaves no retry scheduled");
        scheduler.advance(Duration.ofHours(1));
        assertEquals(1, registrations.get(), "no registration is attempted after shutdown");
        assertTrue(client.isTerminated());
    }

    private void advanceToRegistration(int attempt, AtomicInteger registrations) throws InterruptedException {
        scheduler.advance(scheduler.nextDelay());
        awaitTrue(() -> registrations.get() == attempt && scheduler.pendingCount() == 1,
                "attempt " + attempt + " fails and schedules the next retry");
    }

    @Test
    void registersAgainWhenServerForgetsClient() throws Exception {
        AtomicInteger registrations = new AtomicInteger();
        AtomicInteger heartbeats = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext(NodeAnswerHelper.REGISTER, exchange -> {
            registrations.incrementAndGet();
            NodeAnswerHelper.answer(exchange, 200, "registered", true);
        });
        server.createContext(NodeAnswerHelper.HEARTBEAT, exchange -> {
            NodeAnswerHelper.answer(exchange, heartbeats.incrementAndGet() == 1 ? 404 : 200, "accepted", true);
        });
        server.createContext(NodeAnswerHelper.DEREGISTER, exchange -> {
            NodeAnswerHelper.answer(exchange, 200, "deregistered", true);
        });
        server.start();
        ClientConfiguration config = ClientConfiguration.builder()
                .nodeName("client-1").dataDirectory(dataDirectory)
                .address("127.0.0.1")
                .clientPort(0)
                .serverUrl("http://localhost:" + server.getAddress().getPort())
                .heartbeatInterval(60_000)
                .build();
        QraftClient client = manuallyTimedClient(config);
        Duration heartbeatInterval = Duration.ofMillis(config.getHeartbeatInterval());

        try {
            assertTrue(client.start().get(10, TimeUnit.SECONDS));
            assertEquals(2, scheduler.pendingCount(), "reconciliation and heartbeat are scheduled");

            scheduler.advance(heartbeatInterval);
            awaitTrue(() -> scheduler.pendingCount() == 3,
                    "the rejected heartbeat schedules a registration retry");
            assertEquals(1, heartbeats.get());
            assertFalse(client.localApi().isReady(), "a forgotten client is not ready");

            scheduler.advance(scheduler.nextDelay());
            awaitTrue(() -> registrations.get() == 2 && client.localApi().isReady(),
                    "the retry registers the client again");
            scheduler.advance(heartbeatInterval);
            awaitTrue(() -> heartbeats.get() == 2, "heartbeats resume after registration");
            assertEquals(2, registrations.get());
        } finally {
            client.shutdown().join();
        }
    }

    @Test
    void registersAgainWhenALaterRegistrationSupersedesItsOwnAndKeepsTryingWhileTheNameIsHeld() throws Exception {
        AtomicInteger registrations = new AtomicInteger();
        AtomicInteger heartbeats = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext(NodeAnswerHelper.REGISTER, exchange -> {
            int attempt = registrations.incrementAndGet();
            if (attempt == 2 || attempt == 3) {
                NodeAnswerHelper.send(exchange, 409, "{\"code\":\"node_name_reserved\",\"message\":\"Node name "
                        + "client-1 is reserved by node 9c5b94b1-35ad-49bb-b118-8e8fc24abf80 with name client-1\","
                        + "\"retryable\":false}");
            } else {
                NodeAnswerHelper.answer(exchange, 200, "registered", true);
            }
        });
        server.createContext(NodeAnswerHelper.HEARTBEAT, exchange -> {
            if (heartbeats.incrementAndGet() == 1) {
                NodeAnswerHelper.send(exchange, 409,
                        "{\"code\":\"registration_superseded\",\"message\":\"replaced\",\"retryable\":false}");
            } else {
                NodeAnswerHelper.answer(exchange, 200, "accepted", true);
            }
        });
        server.createContext(NodeAnswerHelper.DEREGISTER, exchange -> {
            NodeAnswerHelper.answer(exchange, 200, "deregistered", true);
        });
        server.start();
        ClientConfiguration config = ClientConfiguration.builder()
                .nodeName("client-1").dataDirectory(dataDirectory)
                .address("127.0.0.1")
                .clientPort(0)
                .serverUrl("http://localhost:" + server.getAddress().getPort())
                .heartbeatInterval(60_000)
                .build();
        QraftClient client = manuallyTimedClient(config);
        Duration heartbeatInterval = Duration.ofMillis(config.getHeartbeatInterval());

        try {
            assertTrue(client.start().get(10, TimeUnit.SECONDS));

            // Another node took the name: its registration replaced this client's.
            scheduler.advance(heartbeatInterval);
            awaitTrue(() -> scheduler.pendingCount() == 3 && !client.localApi().isReady(),
                    "the superseded client is no longer registered and schedules a registration");

            // While the other node holds the name, each attempt is refused and the client tries again later.
            for (int attempt = 2; attempt <= 3; attempt++) {
                int expected = attempt;
                // A fast HTTP reply can enqueue another retry before advance returns. Stop at this deadline.
                assertEquals(Duration.ofMillis(10), scheduler.nextDelay());
                scheduler.advance(scheduler.nextDelay());
                awaitTrue(() -> registrations.get() == expected && scheduler.pendingCount() == 3,
                        "refused attempt " + expected + " schedules another");
                assertFalse(client.localApi().isReady());
            }

            assertEquals(Duration.ofMillis(20), scheduler.nextDelay());
            scheduler.advance(scheduler.nextDelay());
            awaitTrue(() -> registrations.get() == 4 && client.localApi().isReady(),
                    "once the name is free again, the client registers and is ready");
        } finally {
            client.shutdown().join();
        }
    }

    @Test
    void startsServiceReconciliationAfterNodeRegistration() throws Exception {
        AtomicInteger serviceRegistrations = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext(NodeAnswerHelper.REGISTER, NodeAnswerHelper.dispatching("service", (exchange, body) -> {
            serviceRegistrations.incrementAndGet();
            NodeAnswerHelper.serviceRegistered(exchange, "web");
        }, exchange -> NodeAnswerHelper.answer(exchange, 200, "registered", true)));
        server.createContext(NodeAnswerHelper.DEREGISTER, NodeAnswerHelper.dispatching("serviceId",
                (exchange, body) -> NodeAnswerHelper.serviceDeregistered(exchange, body.path("serviceId").asText(), true),
                exchange -> NodeAnswerHelper.answer(exchange, 200, "deregistered", true)));
        server.start();
        ClientConfiguration config = ClientConfiguration.builder()
                .nodeName("client-1").dataDirectory(dataDirectory)
                .address("127.0.0.1")
                .clientPort(0)
                .serverUrl("http://localhost:" + server.getAddress().getPort())
                .heartbeatInterval(60_000)
                .services(List.of(new ServiceDefinition("web", "web", "127.0.0.1", 8080,
                        List.of(), Map.of(), true)))
                .build();
        QraftClient client = new QraftClient(config);

        try {
            assertTrue(client.start().get(10, TimeUnit.SECONDS));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (client.serviceReconciler().registeredCount() == 0
                    && System.nanoTime() < deadline) Thread.onSpinWait();

            assertEquals(1, serviceRegistrations.get());
            assertEquals(1, client.serviceReconciler().registeredCount());
            assertTrue(client.localApi().isReady());
        } finally {
            client.shutdown().join();
        }
    }

    @Test
    void remainsLiveButUnreadyWhenAnEnabledServiceIsRejected() throws Exception {
        AtomicInteger serviceRegistrations = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext(NodeAnswerHelper.REGISTER, NodeAnswerHelper.dispatching("service", (exchange, body) -> {
            serviceRegistrations.incrementAndGet();
            NodeAnswerHelper.send(exchange, 400, "{\"code\":\"invalid_registration\",\"message\":\"bad service\","
                    + "\"retryable\":false}");
        }, exchange -> NodeAnswerHelper.answer(exchange, 200, "registered", true)));
        server.createContext(NodeAnswerHelper.DEREGISTER, NodeAnswerHelper.dispatching("serviceId",
                (exchange, body) -> NodeAnswerHelper.serviceDeregistered(exchange, body.path("serviceId").asText(), true),
                exchange -> NodeAnswerHelper.answer(exchange, 200, "deregistered", true)));
        server.start();
        ClientConfiguration config = ClientConfiguration.builder()
                .nodeName("client-1").dataDirectory(dataDirectory).address("127.0.0.1")
                .clientPort(0).serverUrl("http://localhost:" + server.getAddress().getPort())
                .heartbeatInterval(60_000)
                .services(List.of(new ServiceDefinition("web", "web", "127.0.0.1", 8080,
                        List.of(), Map.of(), true)))
                .build();
        QraftClient client = new QraftClient(config);

        try {
            assertTrue(client.start().get(10, TimeUnit.SECONDS));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while ((serviceRegistrations.get() == 0 || client.serviceReconciler().isReconciling())
                    && System.nanoTime() < deadline) Thread.onSpinWait();

            assertEquals(1, serviceRegistrations.get());
            assertTrue(client.localApi().isHealthy());
            assertFalse(client.localApi().isReady());
        } finally {
            client.shutdown().join();
        }
    }

    @Test
    void remainsLiveWhenServerContactBecomesStale() throws Exception {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext(NodeAnswerHelper.REGISTER, exchange -> {
            NodeAnswerHelper.answer(exchange, 200, "registered", true);
        });
        server.createContext(NodeAnswerHelper.DEREGISTER, exchange -> {
            NodeAnswerHelper.answer(exchange, 200, "deregistered", true);
        });
        server.start();
        ClientConfiguration config = ClientConfiguration.builder()
                .nodeName("client-1").dataDirectory(dataDirectory).address("127.0.0.1")
                .clientPort(0).serverUrl("http://localhost:" + server.getAddress().getPort())
                .heartbeatInterval(60_000).contactFreshnessMs(1_000)
                .build();
        MutableClockHelper clock = new MutableClockHelper(Instant.parse("2026-09-24T10:00:00Z"));
        QraftClient client = new QraftClient(config,
                new ServerRetryPolicy(10, 100, () -> 0.0), clock);

        try {
            assertTrue(client.start().get(10, TimeUnit.SECONDS));
            assertTrue(client.localApi().isReady());

            clock.advance(Duration.ofMillis(1_001));

            assertTrue(client.localApi().isHealthy());
            assertFalse(client.localApi().isReady());
        } finally {
            client.shutdown().join();
        }
    }

    @Test
    void shutdownWithdrawsReadinessThenDeregistersServicesBeforeNodeAndStopsHealth() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        CountDownLatch servicesStarted = new CountDownLatch(1);
        CountDownLatch releaseServices = new CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext(NodeAnswerHelper.REGISTER, NodeAnswerHelper.dispatching("service", (exchange, body) -> {
            String id = body.path("service").path("serviceId").asText().equals("web") ? "web" : "api";
            NodeAnswerHelper.serviceRegistered(exchange, id);
        }, exchange -> NodeAnswerHelper.answer(exchange, 200, "registered", true)));
        server.createContext(NodeAnswerHelper.DEREGISTER, NodeAnswerHelper.dispatching("serviceId", (exchange, body) -> {
            String serviceId = body.path("serviceId").asText();
            events.add("service:" + serviceId);
            servicesStarted.countDown();
            try {
                releaseServices.await(30, TimeUnit.SECONDS);
                NodeAnswerHelper.serviceDeregistered(exchange, serviceId, true);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }, exchange -> {
            events.add("node");
            NodeAnswerHelper.answer(exchange, 200, "deregistered", true);
        }));
        server.start();
        // The test releases deregistration itself, so the deadline must never be what ends shutdown.
        ClientConfiguration config = clientConfigWithServices(60_000);
        QraftClient client = new QraftClient(config);

        assertTrue(client.start().get(10, TimeUnit.SECONDS));
        awaitRegisteredServices(client, 2);
        CompletableFuture<Boolean> shutdown = client.shutdown();
        CompletableFuture<Boolean> repeated = client.shutdown();

        assertSame(shutdown, repeated);
        assertFalse(client.localApi().isReady(), "readiness must be withdrawn synchronously");
        assertFalse(client.localApi().acceptsWrites(),
                "API writes are refused from the moment shutdown begins, before anything is deregistered");
        assertTrue(client.localApi().isHealthy(), "local health must remain live during deregistration");
        assertTrue(servicesStarted.await(10, TimeUnit.SECONDS));
        assertFalse(events.contains("node"), "node deregistration must wait for every service");
        releaseServices.countDown();

        assertTrue(shutdown.get(10, TimeUnit.SECONDS));
        assertEquals(Set.of("service:web", "service:api"), Set.copyOf(events.subList(0, 2)));
        assertEquals("node", events.get(2));
        assertFalse(client.localApi().isHealthy());
        assertTrue(client.isTerminated());
    }

    @RepeatedTest(3)
    void theTerminationWaitOnlyGetsTheBudgetLeftAfterDeregistration() throws Exception {
        MutableClockHelper clock = new MutableClockHelper(Instant.parse("2026-12-30T00:00:00Z"));
        Duration spent = Duration.ofSeconds(20);
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext(NodeAnswerHelper.REGISTER, NodeAnswerHelper::accept);
        server.createContext(NodeAnswerHelper.DEREGISTER, exchange -> {
            clock.advance(spent);
            NodeAnswerHelper.accept(exchange);
        });
        server.start();
        ClientConfiguration config = clientConfigWithoutServices();
        Duration total = Duration.ofMillis(config.getShutdownTimeoutMs());
        QraftClient client = new QraftClient(config, new ServerRetryPolicy(10, 100, () -> 0.0),
                clock, scheduler, new ManualScheduledExecutorHelper());
        try {
            assertTrue(client.start().get(10, TimeUnit.SECONDS));
            assertTrue(client.shutdown().get(10, TimeUnit.SECONDS));
            assertTrue(client.isTerminated());
            Duration budget = scheduler.terminationBudget();
            assertTrue(budget.isPositive() && budget.compareTo(total.minus(spent)) <= 0,
                    "after deregistration the executor was offered " + budget + " of " + total);
        } finally {
            client.shutdown().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void aBlockingDiscoveryReadDoesNotHoldShutdownPastItsDeadline() throws Exception {
        CountDownLatch readStarted = new CountDownLatch(1);
        CountDownLatch releaseRead = new CountDownLatch(1);
        CountDownLatch deregistered = new CountDownLatch(1);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor(); HttpClient local = HttpClient.newHttpClient()) {
            server = HttpServer.create(new InetSocketAddress(0), 0);
            server.setExecutor(workers);
            server.createContext(NodeAnswerHelper.REGISTER, NodeAnswerHelper::accept);
            server.createContext(NodeAnswerHelper.DEREGISTER, exchange -> {
                NodeAnswerHelper.accept(exchange);
                deregistered.countDown();
            });
            server.createContext("/v1/catalog/nodes", exchange -> {
                try (exchange) {
                    readStarted.countDown();
                    awaitRelease(releaseRead);
                }
            });
            server.start();
            ClientConfiguration config = ClientConfiguration.builder().nodeName("reader")
                    .dataDirectory(dataDirectory).clientPort(0).heartbeatInterval(60_000)
                    .serverUrl("http://localhost:" + server.getAddress().getPort())
                    .requestTimeoutMs(30_000).shutdownTimeoutMs(2_000).build();
            QraftClient client = new QraftClient(config);
            try {
                assertTrue(client.start().get(10, TimeUnit.SECONDS));
                URI uri = URI.create("http://127.0.0.1:" + client.localApi().port()
                        + "/v1/catalog/nodes?index=1&wait=5m");
                var read = local.sendAsync(HttpRequest.newBuilder(uri).timeout(Duration.ofMinutes(1)).build(),
                        HttpResponse.BodyHandlers.discarding());
                assertTrue(readStarted.await(10, TimeUnit.SECONDS));
                // Include both the call and the completion it returns. Only cleanup lets the upstream read go.
                var stopped = CompletableFuture.supplyAsync(client::shutdown, workers).thenCompose(result -> result);
                assertTrue(deregistered.await(10, TimeUnit.SECONDS));
                stopped.get(10, TimeUnit.SECONDS);
                assertEquals(1, releaseRead.getCount());
                read.handle((answer, failure) -> null).get(10, TimeUnit.SECONDS);
                awaitTrue(client::isTerminated, "the local listener and its upstream client both stopped");
                awaitDirectoryRelease(client);
            } finally {
                releaseRead.countDown();
                client.shutdown().get(10, TimeUnit.SECONDS);
                server.stop(0);
                server = null;
            }
        }
    }

    @Test
    void cancellingShutdownWhileDeregisteringCannotStrandTheDirectory() throws Exception {
        CountDownLatch deregistering = new CountDownLatch(1);
        CountDownLatch reply = new CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext(NodeAnswerHelper.REGISTER, NodeAnswerHelper::accept);
        server.createContext(NodeAnswerHelper.DEREGISTER, exchange -> {
            deregistering.countDown();
            awaitRelease(reply);
            NodeAnswerHelper.accept(exchange);
        });
        server.start();
        ClientConfiguration config = ClientConfiguration.builder().nodeName("leaving")
                .dataDirectory(dataDirectory).clientPort(0).heartbeatInterval(60_000)
                .serverUrl("http://localhost:" + server.getAddress().getPort())
                .requestTimeoutMs(60_000).shutdownTimeoutMs(60_000).build();
        QraftClient first = new QraftClient(config);
        try {
            assertTrue(first.start().get(10, TimeUnit.SECONDS));
            var shutdown = first.shutdown();
            assertTrue(deregistering.await(10, TimeUnit.SECONDS));
            assertTrue(shutdown.cancel(false));
            assertDirectoryHeld();
            reply.countDown();
            awaitTrue(first::isTerminated, "cancellation must not interrupt resource cleanup");
            awaitDirectoryRelease(first);
            QraftClient second = new QraftClient(config);
            try {
                assertEquals(first.nodeId(), second.nodeId());
                first.shutdown();
                assertDirectoryHeld();
            } finally {
                second.shutdown().get(10, TimeUnit.SECONDS);
            }
        } finally {
            reply.countDown();
            first.shutdown().handle((value, failure) -> null).get(10, TimeUnit.SECONDS);
            awaitTrue(first::isTerminated, "the first client must finish before test cleanup");
            // A regression can leave the cancelled client holding its file even after every worker stopped.
            var field = QraftClient.class.getDeclaredField("dataDirectory");
            field.setAccessible(true);
            ((ClientDataDirectory) field.get(first)).close();
        }
    }

    private void assertDirectoryHeld() {
        IllegalStateException held = assertThrows(IllegalStateException.class, () -> {
            try (var ignored = ClientDataDirectory.open(dataDirectory)) {
                // A successful open would violate exclusive ownership.
            }
        });
        assertTrue(held.getCause() instanceof java.nio.channels.OverlappingFileLockException, held::getMessage);
    }

    private static void awaitRelease(CountDownLatch release) throws java.io.IOException {
        try {
            if (!release.await(60, TimeUnit.SECONDS)) throw new java.io.IOException("Test did not release the reply");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new java.io.IOException(interrupted);
        }
    }

    @Test
    void aTimedOutWorkerRetainsTheDirectoryUntilItActuallyStops() throws Exception {
        var worker = Executors.newSingleThreadScheduledExecutor();
        ClientConfiguration config = ClientConfiguration.builder().nodeName("held")
                .dataDirectory(dataDirectory).clientPort(0).serverUrl("http://localhost").shutdownTimeoutMs(100).build();
        QraftClient client = new QraftClient(config, new ServerRetryPolicy(10, 100, () -> 0.0),
                Clock.systemUTC(), worker, scheduler);
        CountDownLatch entered = new CountDownLatch(1);
        CompletableFuture<Void> release = new CompletableFuture<>();
        worker.execute(() -> {
            entered.countDown();
            release.join();
        });
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            assertFalse(client.shutdown().get(10, TimeUnit.SECONDS));
            assertFalse(worker.isTerminated());
            IllegalStateException busy = assertThrows(IllegalStateException.class, () -> {
                try (var ignored = ClientDataDirectory.open(dataDirectory)) {
                    // Any successful acquisition while the worker is alive violates exclusive ownership.
                }
            });
            assertTrue(busy.getMessage().contains("in use by another client"));
        } finally {
            release.complete(null);
            client.shutdown().get(10, TimeUnit.SECONDS);
            assertTrue(worker.awaitTermination(10, TimeUnit.SECONDS));
        }
        awaitDirectoryRelease(client);
    }

    private void awaitDirectoryRelease(QraftClient client) throws InterruptedException {
        awaitTrue(() -> {
            try (var reopened = ClientDataDirectory.open(dataDirectory)) {
                return client.nodeId().equals(reopened.nodeId());
            } catch (IllegalStateException busy) {
                if (!(busy.getCause() instanceof java.nio.channels.OverlappingFileLockException)) throw busy;
                return false;
            } catch (java.io.IOException failure) {
                throw new java.io.UncheckedIOException(failure);
            }
        }, "the directory must be released after the last worker stops");
    }

    @Test
    void unreachableServerCannotExtendShutdownPastDeadlineAndLogsOnce() throws Exception {
        CountDownLatch releaseDeregistration = new CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext(NodeAnswerHelper.REGISTER, NodeAnswerHelper.dispatching("service",
                (exchange, body) -> NodeAnswerHelper.serviceRegistered(exchange, "web"),
                exchange -> NodeAnswerHelper.answer(exchange, 200, "registered", true)));
        server.createContext(NodeAnswerHelper.DEREGISTER, NodeAnswerHelper.dispatching("serviceId", (exchange, body) -> {
            try {
                // Held until the test has asserted, so a shutdown that completes cannot have waited for it.
                releaseDeregistration.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }, exchange -> NodeAnswerHelper.answer(exchange, 404, "deregistered", false)));
        server.start();
        ClientConfiguration config = clientConfigWithServices(100);
        QraftClient client = new QraftClient(config);
        Logger logger = (Logger) LoggerFactory.getLogger(QraftClient.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        try {
            assertTrue(client.start().get(10, TimeUnit.SECONDS));
            awaitRegisteredServices(client, 2);

            assertFalse(client.shutdown().get(10, TimeUnit.SECONDS),
                    "shutdown completes at its deadline while every deregistration is still held open");
            assertSame(client.shutdown(), client.shutdown());
            assertEquals(1, LogCapturesHelper.snapshot(appender).stream()
                    .filter(event -> event.getFormattedMessage().contains("shutdown incomplete"))
                    .count());
            assertFalse(client.localApi().isHealthy());
            assertTrue(client.isTerminated());
        } finally {
            releaseDeregistration.countDown();
            logger.detachAppender(appender);
            client.shutdown().join();
        }
    }

    @Test
    void aServiceRegisteredThroughTheLocalApiReachesTheServersWithItsChecksAndLeavesWhenDeregistered() throws Exception {
        List<JsonNode> registrations = new CopyOnWriteArrayList<>();
        List<String> deregistrations = new CopyOnWriteArrayList<>();
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext(NodeAnswerHelper.REGISTER, NodeAnswerHelper.dispatching("service", (exchange, body) -> {
            registrations.add(body.path("service"));
            NodeAnswerHelper.serviceRegistered(exchange, body.path("service").path("serviceId").asText());
        }, exchange -> NodeAnswerHelper.answer(exchange, 200, "registered", true)));
        server.createContext(NodeAnswerHelper.DEREGISTER, NodeAnswerHelper.dispatching("serviceId", (exchange, body) -> {
            deregistrations.add(body.path("serviceId").asText());
            NodeAnswerHelper.serviceDeregistered(exchange, body.path("serviceId").asText(), true);
        }, exchange -> NodeAnswerHelper.answer(exchange, 200, "deregistered", true)));
        server.start();
        QraftClient client = new QraftClient(clientConfigWithoutServices());

        try {
            assertTrue(client.start().get(10, TimeUnit.SECONDS));

            assertEquals(200, localApi(client, "PUT", "/v1/client/service/register", """
                    {"id":"api-1","name":"api","port":9000,"checks":[{"id":"app","type":"ttl","ttlMs":30000}]}
                    """));

            awaitTrue(() -> !registrations.isEmpty(), "a registration is sent without waiting for the periodic pass");
            assertEquals("api-1", registrations.getFirst().path("serviceId").asText());
            assertEquals("127.0.0.1", registrations.getFirst().path("address").asText());
            assertEquals("app", registrations.getFirst().path("checks").path(0).asText(),
                    "the service declares its check, or the server would refuse its observations");
            assertTrue(client.statusReporter("api-1", "app").isPresent(), "its check runs");

            assertEquals(200, localApi(client, "PUT", "/v1/client/check/deregister/app", null));
            awaitTrue(() -> registrations.size() == 2, "the service is sent again, no longer declaring the check");
            assertEquals(0, registrations.getLast().path("checks").size());
            assertTrue(client.statusReporter("api-1", "app").isEmpty(), "its check stopped");

            assertEquals(200, localApi(client, "PUT", "/v1/client/service/deregister/api-1", null));
            awaitTrue(() -> deregistrations.contains("api-1"), "a deregistration is sent at once as well");
        } finally {
            client.shutdown().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void aRequiredCheckRegisteredThroughTheLocalApiHoldsReadinessBackUntilItReportsOrGoes() throws Exception {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext(NodeAnswerHelper.REGISTER, NodeAnswerHelper.dispatching("service",
                (exchange, body) -> NodeAnswerHelper.serviceRegistered(exchange, body.path("service").path("serviceId").asText()),
                exchange -> NodeAnswerHelper.answer(exchange, 200, "registered", true)));
        server.createContext(NodeAnswerHelper.DEREGISTER, NodeAnswerHelper.dispatching("serviceId",
                (exchange, body) -> NodeAnswerHelper.serviceDeregistered(exchange, body.path("serviceId").asText(), true),
                exchange -> NodeAnswerHelper.answer(exchange, 200, "deregistered", true)));
        // The check's report is published to the servers as an observation. Without this route the JDK server
        // answers its own HTML 404, and the client logs it as a malformed error response.
        AtomicInteger observations = new AtomicInteger();
        server.createContext("/v1/catalog/check/observe", exchange -> {
            JsonNode body = new ObjectMapper().readTree(exchange.getRequestBody());
            observations.incrementAndGet();
            NodeAnswerHelper.send(exchange, 200, "{\"sequenceNumber\":" + body.path("sequenceNumber").asLong()
                    + ",\"deadline\":\"2030-01-01T00:00:00Z\"}");
        });
        server.start();
        QraftClient client = new QraftClient(clientConfigWithoutServices());

        try {
            assertTrue(client.start().get(10, TimeUnit.SECONDS));
            awaitTrue(() -> client.localApi().isReady(), "a client with nothing to register is ready");

            assertEquals(200, localApi(client, "PUT", "/v1/client/service/register", """
                    {"id":"api-1","name":"api","port":9000,"checks":[{"id":"app","type":"ttl","ttlMs":30000}]}
                    """));
            awaitTrue(() -> client.serviceReconciler().registeredCount() == 1, "the service is registered");
            assertFalse(client.localApi().isReady(), "its required check has not reported");

            assertTrue(client.statusReporter("api-1", "app").orElseThrow()
                    .report(dev.mars.qraft.client.health.CheckStatus.PASSING, "ok"));
            awaitTrue(() -> client.localApi().isReady(), "the check reported passing");
            awaitTrue(() -> observations.get() > 0, "the report reaches the servers");

            assertEquals(200, localApi(client, "PUT", "/v1/client/service/register", """
                    {"id":"api-1","name":"api","port":9000,"checks":[{"id":"late","type":"ttl","ttlMs":30000}]}
                    """));
            awaitTrue(() -> !client.localApi().isReady(), "another required check holds it back");

            assertEquals(200, localApi(client, "PUT", "/v1/client/check/deregister/late", null));
            awaitTrue(() -> client.localApi().isReady(), "a check that is gone holds nothing back");
        } finally {
            client.shutdown().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void whatTheLocalApiRegisteredIsRestoredByTheNextClientOnTheDirectory() throws Exception {
        ClientConfiguration config = ClientConfiguration.builder()
                .nodeName("client-1").dataDirectory(dataDirectory).address("127.0.0.1").clientPort(0)
                .serverUrl("http://localhost:1").shutdownTimeoutMs(2_000).requestTimeoutMs(500).build();
        QraftClient first = new QraftClient(config);
        first.localApi().start();
        try {
            assertEquals(200, localApi(first, "PUT", "/v1/client/service/register", """
                    {"id":"api-1","name":"api","port":9000,"checks":[{"id":"app","type":"ttl","ttlMs":30000}]}
                    """));
        } finally {
            first.shutdown().get(10, TimeUnit.SECONDS);
        }

        QraftClient restarted = new QraftClient(config);
        try {
            assertTrue(restarted.statusReporter("api-1", "app").isPresent(),
                    "the kept check runs again without the application registering it again");
        } finally {
            restarted.shutdown().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void aRegistrationsFileThatCannotBeReadStopsTheStartAndLetsTheDirectoryGo() throws Exception {
        Path kept = dataDirectory.resolve("registrations.json");
        Files.writeString(kept, "{ not json");
        ClientConfiguration config = ClientConfiguration.builder()
                .nodeName("client-1").dataDirectory(dataDirectory).address("127.0.0.1").clientPort(0)
                .serverUrl("http://localhost:1").build();

        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> new QraftClient(config));

        assertTrue(refused.getMessage().contains(kept.toString()), refused.getMessage());
        assertEquals("{ not json", Files.readString(kept), "what cannot be read is not replaced");
        ClientDataDirectory.open(dataDirectory).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aMissingTokenFileCannotPurgeThePreviouslyKeptRegistration(boolean serviceToken) throws Exception {
        ServiceDefinition saved = new ServiceDefinition("web", "web", "127.0.0.1", 8080, List.of(), Map.of(), true);
        RegistrationStore store = new RegistrationStore(dataDirectory);
        store.write(new RegistrationStore.Kept(List.of(saved), List.of(), null, Map.of(), Map.of("web", "saved")));
        Path kept = dataDirectory.resolve("registrations.json");
        byte[] before = Files.readAllBytes(kept);
        Path missing = dataDirectory.resolve("missing.token");
        var builder = ClientConfiguration.builder().nodeName("client-1").dataDirectory(dataDirectory)
                .clientPort(0).serverUrl("http://localhost:1")
                .services(List.of(new ServiceDefinition("web", "web", "127.0.0.1", 9090, List.of(), Map.of(), true)));
        if (serviceToken) builder.serviceTokenFiles(Map.of("web", missing));
        else builder.acl(ClientAclSettings.parse(new ObjectMapper().valueToTree(
                Map.of("tokens", Map.of("clientFile", missing.toString())))));
        ClientConfiguration config = builder.build();
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> new QraftClient(config));
        assertTrue(refused.getMessage().contains(missing.toString()), refused::getMessage);
        try (var reopened = ClientDataDirectory.open(dataDirectory)) {
            LocalDefinitions previous = LocalDefinitions.load(List.of(), List.of(), new RegistrationStore(reopened.path()));
            assertAll(
                    () -> assertArrayEquals(before, Files.readAllBytes(kept), "refused startup changed registrations"),
                    () -> assertEquals(List.of(saved), previous.services()),
                    () -> assertTrue(previous.registrationToken("web").filter("saved"::equals).isPresent()));
        }
    }

    @Test
    void aTtlStatusAndMaintenanceThroughTheLocalApiReachTheServersAsObservations() throws Exception {
        List<JsonNode> registrations = new CopyOnWriteArrayList<>();
        List<JsonNode> observations = new CopyOnWriteArrayList<>();
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext(NodeAnswerHelper.REGISTER, NodeAnswerHelper.dispatching("service", (exchange, body) -> {
            registrations.add(body.path("service"));
            NodeAnswerHelper.serviceRegistered(exchange, body.path("service").path("serviceId").asText());
        }, exchange -> NodeAnswerHelper.answer(exchange, 200, "registered", true)));
        server.createContext(NodeAnswerHelper.DEREGISTER, NodeAnswerHelper.dispatching("serviceId",
                (exchange, body) -> NodeAnswerHelper.serviceDeregistered(exchange, body.path("serviceId").asText(), true),
                exchange -> NodeAnswerHelper.answer(exchange, 200, "deregistered", true)));
        server.createContext("/v1/catalog/check/observe", exchange -> {
            JsonNode body = new ObjectMapper().readTree(exchange.getRequestBody());
            observations.add(body);
            NodeAnswerHelper.send(exchange, 200, "{\"sequenceNumber\":" + body.path("sequenceNumber").asLong()
                    + ",\"deadline\":\"2030-01-01T00:00:00Z\"}");
        });
        server.start();
        QraftClient client = new QraftClient(clientConfigWithoutServices());

        try {
            assertTrue(client.start().get(10, TimeUnit.SECONDS));
            assertEquals(200, localApi(client, "PUT", "/v1/client/service/register", """
                    {"id":"api-1","name":"api","port":9000,"checks":[{"id":"app","type":"ttl","ttlMs":30000}]}
                    """));
            awaitTrue(() -> client.serviceReconciler().registeredCount() == 1, "the service is registered");

            assertEquals(200, localApi(client, "PUT", "/v1/client/check/pass/app?note=all%20good", null));
            awaitTrue(() -> observations.stream().anyMatch(observed -> "app".equals(observed.path("checkId").asText())
                    && "passing".equals(observed.path("status").asText())
                    && "all good".equals(observed.path("output").asText())), "the status reaches the servers");
            awaitTrue(() -> client.localApi().isReady(), "the required check reported passing");

            assertEquals(200, localApi(client, "PUT", "/v1/client/service/maintenance/api-1?enable=true&reason=upgrade",
                    null));
            String checkId = "_service_maintenance:api-1";
            awaitTrue(() -> registrations.getLast().path("checks").toString().contains(checkId),
                    "the service declares the check, or the server would refuse its observations");
            awaitTrue(() -> observations.stream().anyMatch(observed -> checkId.equals(observed.path("checkId").asText())
                    && "maintenance".equals(observed.path("status").asText())
                    && "upgrade".equals(observed.path("output").asText())), "maintenance reaches the servers");
            awaitTrue(() -> client.localApi().isReady(), "maintenance does not hold readiness back once the service converges");

            assertEquals(200, localApi(client, "PUT", "/v1/client/service/maintenance/api-1?enable=false", null));
            awaitTrue(() -> !registrations.getLast().path("checks").toString().contains(checkId),
                    "the service stops declaring it, and the server prunes what it observed");
        } finally {
            client.shutdown().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void maintenanceThroughTheLocalApiPersistsAcrossARestart() throws Exception {
        ClientConfiguration config = ClientConfiguration.builder()
                .nodeName("client-1").dataDirectory(dataDirectory).address("127.0.0.1").clientPort(0)
                .serverUrl("http://localhost:1").shutdownTimeoutMs(2_000).requestTimeoutMs(500).build();
        QraftClient first = new QraftClient(config);
        first.localApi().start();
        try {
            assertEquals(200, localApi(first, "PUT", "/v1/client/service/register",
                    "{\"id\":\"api-1\",\"name\":\"api\",\"port\":9000}"));
            assertEquals(200, localApi(first, "PUT", "/v1/client/maintenance?enable=true&reason=rack%20move", null));
        } finally {
            first.shutdown().get(10, TimeUnit.SECONDS);
        }

        QraftClient restarted = new QraftClient(config);
        restarted.localApi().start();
        try {
            assertTrue(localApiBody(restarted, "/v1/client/checks").contains("rack move"));
        } finally {
            restarted.shutdown().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void aClientToldToLeaveDeregistersAnswersAndThenFinishesShuttingDown() throws Exception {
        List<String> departures = new CopyOnWriteArrayList<>();
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext(NodeAnswerHelper.REGISTER, NodeAnswerHelper.dispatching("service",
                (exchange, body) -> NodeAnswerHelper.serviceRegistered(exchange, body.path("service").path("serviceId").asText()),
                exchange -> NodeAnswerHelper.answer(exchange, 200, "registered", true)));
        server.createContext(NodeAnswerHelper.DEREGISTER, NodeAnswerHelper.dispatching("serviceId", (exchange, body) -> {
            departures.add("service " + body.path("serviceId").asText());
            NodeAnswerHelper.serviceDeregistered(exchange, body.path("serviceId").asText(), true);
        }, exchange -> {
            departures.add("node");
            NodeAnswerHelper.answer(exchange, 200, "deregistered", true);
        }));
        server.start();
        QraftClient client = new QraftClient(clientConfigWithoutServices());
        assertTrue(client.start().get(10, TimeUnit.SECONDS));
        assertEquals(200, localApi(client, "PUT", "/v1/client/service/register",
                "{\"id\":\"api-1\",\"name\":\"api\",\"port\":9000}"));
        awaitTrue(() -> client.serviceReconciler().registeredCount() == 1, "the service is registered");
        int port = client.localApi().port();

        java.net.http.HttpResponse<String> answer = java.net.http.HttpClient.newHttpClient().send(
                java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + port + "/v1/client/leave"))
                        .PUT(java.net.http.HttpRequest.BodyPublishers.noBody()).build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());

        assertEquals(200, answer.statusCode(), answer.body());
        assertTrue(new ObjectMapper().readTree(answer.body()).path("deregistered").asBoolean(), answer.body());
        assertEquals(List.of("service api-1", "node"), departures, "it has left the catalog by the time it answers");
        client.left().get(10, TimeUnit.SECONDS);
        assertTrue(client.shutdown().get(10, TimeUnit.SECONDS), "shutdown has begun and shares the departure");
        awaitTrue(client::isTerminated, "nothing of the client is left running");
        ClientDataDirectory.open(dataDirectory).close();
        assertEquals(1, departures.stream().filter("node"::equals).count());
    }

    @Test
    void aClientAnswersSelfAndMembersThroughTheLocalApi() throws Exception {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext(NodeAnswerHelper.REGISTER, NodeAnswerHelper::accept);
        server.createContext(NodeAnswerHelper.DEREGISTER, NodeAnswerHelper::accept);
        server.createContext("/v1/catalog/nodes", exchange ->
                NodeAnswerHelper.send(exchange, 200, "[{\"name\":\"client-1\"}]"));
        server.start();
        QraftClient client = new QraftClient(clientConfigWithoutServices());

        try {
            assertTrue(client.start().get(10, TimeUnit.SECONDS));
            awaitTrue(() -> client.localApi().isReady(), "the client is ready");

            JsonNode self = new ObjectMapper().readTree(localApiBody(client, "/v1/client/self"));
            assertEquals("client-1", self.path("node").path("name").asText());
            assertEquals(client.nodeId(), self.path("node").path("id").asText());
            assertTrue(self.path("readiness").path("ready").asBoolean(), self.toString());
            assertFalse(self.path("serverContact").path("lastSuccessfulContact").isNull());
            assertEquals("[{\"name\":\"client-1\"}]", localApiBody(client, "/v1/client/members"));
        } finally {
            client.shutdown().get(10, TimeUnit.SECONDS);
        }
    }

    private static String localApiBody(QraftClient client, String path) throws Exception {
        return java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create("http://127.0.0.1:" + client.localApi().port() + path)).GET().build(),
                java.net.http.HttpResponse.BodyHandlers.ofString()).body();
    }

    private ClientConfiguration clientConfigWithoutServices() {
        return ClientConfiguration.builder()
                .nodeName("client-1").dataDirectory(dataDirectory).address("127.0.0.1").clientPort(0)
                .serverUrl("http://localhost:" + server.getAddress().getPort())
                .heartbeatInterval(60_000)
                .build();
    }

    /** Makes a request to {@code client}'s local API, as an application on its host does, and gives the status. */
    private static int localApi(QraftClient client, String method, String path, String body) throws Exception {
        java.net.http.HttpResponse<String> response = java.net.http.HttpClient.newHttpClient().send(
                java.net.http.HttpRequest.newBuilder(
                                java.net.URI.create("http://127.0.0.1:" + client.localApi().port() + path))
                        .method(method, body == null ? java.net.http.HttpRequest.BodyPublishers.noBody()
                                : java.net.http.HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        return response.statusCode();
    }

    private ClientConfiguration clientConfigWithServices(long shutdownTimeoutMs) throws Exception {
        return ClientConfiguration.builder()
                .nodeName("client-1").dataDirectory(dataDirectory).address("127.0.0.1")
                .clientPort(0).serverUrl("http://localhost:" + server.getAddress().getPort())
                .heartbeatInterval(60_000).requestTimeoutMs(10_000)
                .shutdownTimeoutMs(shutdownTimeoutMs)
                .services(List.of(
                        new ServiceDefinition("web", "web", "127.0.0.1", 8080, List.of(), Map.of(), true),
                        new ServiceDefinition("api", "api", "127.0.0.1", 8081, List.of(), Map.of(), true)))
                .build();
    }

    private static void awaitRegisteredServices(QraftClient client, int count) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (client.serviceReconciler().registeredCount() < count && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertEquals(count, client.serviceReconciler().registeredCount());
    }

    private static List<String> fieldNames(JsonNode object) {
        List<String> names = new java.util.ArrayList<>();
        object.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private QraftClient manuallyTimedClient(ClientConfiguration config) {
        return new QraftClient(config, new ServerRetryPolicy(10, 100, () -> 0.0), Clock.systemUTC(),
                scheduler, Executors.newSingleThreadScheduledExecutor());
    }

    /** Bounds a wait for an HTTP exchange the manual scheduler started; the bound only diagnoses a hang. */
    private static void awaitTrue(BooleanSupplier condition, String description) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(5);
        assertTrue(condition.getAsBoolean(), description);
    }

    /** Test clock helper that lets the enclosing tests advance time explicitly. */
    private static final class MutableClockHelper extends Clock {
        private volatile Instant instant;

        private MutableClockHelper(Instant instant) { this.instant = instant; }
        private void advance(Duration duration) { instant = instant.plus(duration); }
        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return instant; }
    }
}
