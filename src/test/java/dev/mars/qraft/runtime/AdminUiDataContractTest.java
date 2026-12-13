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

package dev.mars.qraft.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.mars.qraft.client.catalog.CatalogOutcome;
import dev.mars.qraft.client.catalog.HttpCatalogClient;
import dev.mars.qraft.client.health.CheckObservation;
import dev.mars.qraft.client.health.CheckStatus;
import dev.mars.qraft.client.health.ObservationOutcome;
import dev.mars.qraft.common.Node;
import dev.mars.qraft.common.ServiceDefinition;
import dev.mars.qraft.common.acl.AclDefaultPolicy;
import dev.mars.qraft.common.async.RaftExecutorsFixture;
import dev.mars.qraft.common.events.EventJournal;
import dev.mars.qraft.raft.PeerlessTransportFixture;
import dev.mars.qraft.raft.RaftCommandResult;
import dev.mars.qraft.raft.RaftNode;
import dev.mars.qraft.raft.RaftNodeMode;
import dev.mars.qraft.server.config.AppConfig;
import dev.mars.qraft.server.config.SecurityProfile;
import dev.mars.qraft.server.http.AclHttpSettings;
import dev.mars.qraft.server.http.HttpApiServer;
import dev.mars.qraft.server.ui.AdminUiConfig;
import dev.mars.qraft.server.ui.ClasspathUiAssets;
import dev.mars.qraft.state.NodeCommand;
import dev.mars.qraft.state.ProtobufRaftCommandCodec;
import dev.mars.qraft.state.QraftStateStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The administrative interface's views read a server in server mode through the same public API this test reads:
 * below the base path the page's bootstrap object names, the reads and writes of {@code src/main/ui/src/api/client.ts}.
 * Each answer is saved below {@code target/ui-contract/} as {@code <answer>--<case>.json}, and
 * {@code src/main/ui/src/api/contract.test.ts}, which Maven runs after this test, parses each with the schema the
 * interface reads it with ({@code schemas.ts}): the schemas are the one definition of the fields, and a field renamed
 * or retyped on either side fails the build, not only a browser. This test checks what the schemas cannot: the
 * status, the headers, the values the scenario produces, and fields absent rather than null.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-11-14
 * @version 1.1
 */
class AdminUiDataContractTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern BOOTSTRAP = Pattern.compile(
            "<script id=\"qraft-bootstrap\" type=\"application/json\" nonce=\"[^\"]+\">(.*?)</script>");
    /** Where the answers are saved for {@code contract.test.ts}; below target/, where nothing is committed. */
    private static final Path ANSWERS = Path.of("target", "ui-contract");

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private RaftExecutorsFixture runtime;
    private RaftNode node;
    private QraftStateStore store;
    private HttpApiServer server;
    private HttpCatalogClient catalog;
    private final EventJournal journal = EventJournal.forBoot("server-1", Clock.systemUTC());

    @TempDir
    Path dataDirectory;

    /** Each run saves its own answers: none from an earlier run is left for the contract test to read. */
    @BeforeAll
    static void clearSavedAnswers() throws IOException {
        if (Files.exists(ANSWERS)) {
            try (Stream<Path> saved = Files.walk(ANSWERS)) {
                for (Path path : saved.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
        Files.createDirectories(ANSWERS);
    }

    @AfterEach
    void stop() throws Exception {
        new CleanupHelper()
                .run(() -> { if (catalog != null) catalog.close(); })
                .run(() -> { if (server != null) server.close(); })
                .run(() -> { if (node != null) node.stop().get(10, TimeUnit.SECONDS); })
                .run(() -> { if (runtime != null) runtime.close().get(10, TimeUnit.SECONDS); })
                .run(journal::close)
                .run(http::close)
                .rethrow();
    }

    @Test
    void theViewsDataIsAnsweredBelowTheBootstrapsBasePath() throws Exception {
        startServer();
        URI origin = URI.create("http://127.0.0.1:" + server.port());
        catalog = new HttpCatalogClient(HttpClient.newHttpClient(), JSON, List.of(origin), "client-a", "default",
                "default", "dc1", "eu-west", Duration.ofSeconds(2));
        assertInstanceOf(CatalogOutcome.Success.class, catalog.registerNode(Node.of("client-a", "127.0.0.1", "dc1",
                "eu-west", Map.of("qraft.version", "1.0-test"))).get(10, TimeUnit.SECONDS));
        assertInstanceOf(CatalogOutcome.Success.class, catalog.register(new ServiceDefinition("web-1", "web",
                "127.0.0.1", 8081, List.of("http"), Map.of("owner", "platform"), true).withCheckIds(List.of("http")))
                .get(10, TimeUnit.SECONDS));
        assertInstanceOf(ObservationOutcome.Accepted.class, catalog.observe(new CheckObservation("web-1", "http",
                CheckStatus.PASSING, 1, Instant.now(), Duration.ofSeconds(30), true, "200 OK", Duration.ZERO))
                .get(10, TimeUnit.SECONDS));

        String apiBase = bootstrap(get(origin, "/ui/")).path("apiBasePath").asText();
        URI api = origin.resolve(apiBase);

        saved("raft-status--leader", read(api, "raft/status", false));
        assertEquals("ready", saved("ready--ready", read(api, "health/ready", false)).path("status").asText());

        JsonNode services = saved("catalog-services--web", read(api, "v1/catalog/services", true));
        assertEquals(List.of("http"), JSON.convertValue(services.path("web"), List.class));

        JsonNode entries = saved("health-service--web", read(api, "v1/health/service/web", true));
        assertEquals(1, entries.size(), entries.toString());
        assertEquals("PASSING", entries.get(0).path("checks").path(0).path("status").asText());

        JsonNode nodes = saved("catalog-nodes--client", read(api, "v1/catalog/nodes", true));
        assertEquals(1, nodes.size(), nodes.toString());
        assertEquals("1.0-test", nodes.get(0).path("metadata").path("qraft.version").asText());
    }

    @Test
    void aRefusedReadAnswersTheErrorEnvelopeTheInterfaceReads() throws Exception {
        startServer();
        URI origin = URI.create("http://127.0.0.1:" + server.port());

        HttpResponse<String> refused = get(origin, "/v1/catalog/services?dc=dc-2");

        assertEquals(400, refused.statusCode());
        JsonNode envelope = saved("error--refused-read", JSON.readTree(refused.body()));
        assertEquals(refused.headers().firstValue("X-Request-Id").orElse(""), envelope.path("requestId").asText());
    }

    @Test
    void theScopedReadsAreAnsweredInTheScopeTheHeadersName() throws Exception {
        // UI-2 task list, Step 4: the scope selector's tenancy reads, the services summary and the check listing, as
        // client.ts sends them.
        startServer();
        URI origin = URI.create("http://127.0.0.1:" + server.port());
        assertEquals(200, send(origin, "PUT", "/v1/tenant", "{\"Name\":\"acme\"}", Map.of()).statusCode());
        assertEquals(200, send(origin, "PUT", "/v1/namespace", "{\"Name\":\"prod\"}", Map.of("X-Qraft-Tenant", "acme"))
                .statusCode());
        catalog = new HttpCatalogClient(HttpClient.newHttpClient(), JSON, List.of(origin), "client-b", "acme", "prod",
                "dc1", "eu-west", Duration.ofSeconds(2));
        assertInstanceOf(CatalogOutcome.Success.class, catalog.register(new ServiceDefinition("pay-1", "payments",
                "127.0.0.1", 8082, List.of("v2"), Map.of(), true).withCheckIds(List.of("http")))
                .get(10, TimeUnit.SECONDS));
        assertInstanceOf(ObservationOutcome.Accepted.class, catalog.observe(new CheckObservation("pay-1", "http",
                CheckStatus.WARNING, 1, Instant.now(), Duration.ofSeconds(30), true, "slow", Duration.ZERO))
                .get(10, TimeUnit.SECONDS));
        URI api = origin.resolve(bootstrap(get(origin, "/ui/")).path("apiBasePath").asText());
        Map<String, String> acmeProd = Map.of("X-Qraft-Tenant", "acme", "X-Qraft-Namespace", "prod");

        JsonNode tenants = saved("tenants--all", read(api, "v1/tenants", false, Map.of()));
        assertTrue(tenants.findValuesAsText("Name").contains("acme"), tenants.toString());
        JsonNode namespaces = saved("namespaces--acme", read(api, "v1/namespaces", false,
                Map.of("X-Qraft-Tenant", "acme")));
        assertEquals(List.of("default", "prod"), namespaces.findValuesAsText("Name"));

        JsonNode summary = saved("services-summary--acme-prod", read(api, "v1/internal/ui/services", true, acmeProd));
        assertEquals(1, summary.size(), summary.toString());
        assertEquals("prod", summary.get(0).path("namespace").asText());
        assertEquals(1, summary.get(0).path("health").path("warning").asInt());

        JsonNode checks = saved("health-state--acme-prod", read(api, "v1/health/state/any", true, acmeProd));
        assertEquals(1, checks.size(), checks.toString());
        assertTrue(checks.get(0).has("nodeStatus"), "nodeStatus is present, null for a node with no entry");
        assertEquals(0, saved("health-state--default", read(api, "v1/health/state/any", true, Map.of())).size(),
                "the default scope holds no check");
    }

    @Test
    void theOperatorReadsAreAnsweredAsTheOperateViewsReadThem() throws Exception {
        // UI-3 task list, Phase 2: the membership and storage reads, as client.ts sends them.
        startServer();
        URI origin = URI.create("http://127.0.0.1:" + server.port());
        URI api = origin.resolve(bootstrap(get(origin, "/ui/")).path("apiBasePath").asText());

        JsonNode members = saved("members--single-leader", read(api, "v1/operator/raft/members", false));
        assertEquals("leader", members.path("view").asText(), "the single server leads");

        JsonNode storage = saved("storage--leader", read(api, "v1/operator/raft/storage", false));
        for (String nullable : List.of("storageBytes", "snapshotAgeSeconds", "lastSnapshotFailure")) {
            assertTrue(storage.has(nullable), nullable + " is present, null where unknown: " + storage);
        }
    }

    @Test
    void theEventsTheConfigurationAndTheReadMetadataAreAnswered() throws Exception {
        // UI-4 task list, Phase 0: the event query, the configuration read, and the headers naming the answering
        // server and the consistency, as client.ts sends them.
        startServer();
        URI origin = URI.create("http://127.0.0.1:" + server.port());
        catalog = new HttpCatalogClient(HttpClient.newHttpClient(), JSON, List.of(origin), "client-c", "default",
                "default", "dc1", "eu-west", Duration.ofSeconds(2));
        assertInstanceOf(CatalogOutcome.Success.class, catalog.register(new ServiceDefinition("web-1", "web",
                "127.0.0.1", 8081, List.of(), Map.of(), true)).get(10, TimeUnit.SECONDS));
        URI api = origin.resolve(bootstrap(get(origin, "/ui/")).path("apiBasePath").asText());

        JsonNode page = saved("events--service", read(api,
                "v1/operator/events?service=web&tenant=default&namespace=default&limit=1000", false));
        assertEquals(1, page.path("events").size(), page.toString());
        assertEquals("web", page.path("events").get(0).path("event").path("serviceName").asText());
        JsonNode system = saved("events--system", read(api, "v1/operator/events?category=system", false))
                .path("events").get(0);
        assertTrue(!system.has("tenant") && !system.has("committedIndex"), "absent, not null: " + system);

        // The watch the Events page follows, from the journal's last cursor: one event, saved as the server sent it.
        String after = read(api, "v1/operator/events?limit=1000", false).path("next").asText();
        URI watching = api.resolve("v1/operator/events/watch?after="
                + java.net.URLEncoder.encode(after, java.nio.charset.StandardCharsets.UTF_8));
        HttpResponse<java.util.stream.Stream<String>> watch = http.sendAsync(HttpRequest.newBuilder(watching)
                .header("Accept", "text/event-stream").GET().build(), HttpResponse.BodyHandlers.ofLines())
                .get(10, TimeUnit.SECONDS);
        assertEquals(200, watch.statusCode());
        try (java.util.stream.Stream<String> lines = watch.body()) {
            assertInstanceOf(CatalogOutcome.Success.class, catalog.register(new ServiceDefinition("web-2", "web",
                    "127.0.0.1", 8082, List.of(), Map.of(), true)).get(10, TimeUnit.SECONDS));
            String stream = java.util.concurrent.CompletableFuture.supplyAsync(() -> firstEventOf(lines))
                    .get(10, TimeUnit.SECONDS);
            assertTrue(stream.contains("\"serviceId\":\"web-2\""), stream);
            // As a JSON string, which Vite imports from outside the interface's folder, where it refuses raw text.
            Files.createDirectories(ANSWERS.resolve("streams"));
            Files.writeString(ANSWERS.resolve("streams").resolve("service.json"), JSON.writeValueAsString(stream));
        }

        JsonNode configuration = saved("configuration--server", read(api, "v1/operator/configuration", false));
        for (JsonNode setting : configuration.path("settings")) {
            assertTrue(setting.has("value"), "value is present, null where none: " + setting);
        }

        for (String query : new String[] {"", "?stale", "?consistent"}) {
            HttpResponse<String> nodes = http.send(HttpRequest.newBuilder(api.resolve("v1/catalog/nodes" + query))
                    .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals("server-1", nodes.headers().firstValue("X-Qraft-Answered-By").orElse(null), query);
            assertEquals(query.isEmpty() ? "default" : query.substring(1),
                    nodes.headers().firstValue("X-Qraft-Consistency").orElse(null), query);
        }
    }

    @Test
    void theAccessAnswersAndTheWritesAreAnswered() throws Exception {
        // UI-5 task list, Phase 0: sign-in by self, the token menu, permission-shaped navigation, the security status,
        // Tokens, Policies, explanations, and a service's registration and deregistration, as client.ts sends them.
        startServer(new AclHttpSettings(true, dataDirectory, AclDefaultPolicy.DENY), SecurityProfile.PRODUCTION);
        URI origin = URI.create("http://127.0.0.1:" + server.port());
        assertEquals("token", bootstrap(get(origin, "/ui/")).path("authMode").asText());
        HttpResponse<String> bootstrapped = send(origin, "PUT", "/v1/acl/bootstrap", "", Map.of());
        assertEquals(200, bootstrapped.statusCode(), bootstrapped.body());
        Map<String, String> management = Map.of("X-Qraft-Token",
                JSON.readTree(bootstrapped.body()).path("secretId").asText());

        HttpResponse<String> unknown = send(origin, "GET", "/v1/acl/token/self", "",
                Map.of("X-Qraft-Token", "00000000-0000-4000-8000-00000000abcd"));
        assertEquals(403, unknown.statusCode());
        JsonNode refusal = saved("error--unknown-token", JSON.readTree(unknown.body()));
        assertEquals("token_not_found", refusal.path("code").asText(), "sign-in tells an unknown secret by its code");

        JsonNode self = saved("token--self", written(origin, "GET", "/v1/acl/token/self", "", management));
        assertEquals("<hidden>", self.path("secretId").asText());
        assertEquals("global-management", self.path("policies").path(0).path("name").asText());

        JsonNode authorized = saved("authorizations--three", written(origin, "POST", "/v1/internal/acl/authorize",
                "[{\"resource\":\"operator\",\"access\":\"write\"},{\"resource\":\"acl\",\"access\":\"read\"},"
                        + "{\"resource\":\"service\",\"segment\":\"web\",\"access\":\"write\","
                        + "\"tenant\":\"default\",\"namespace\":\"default\"}]", management));
        assertEquals(3, authorized.size(), authorized.toString());

        JsonNode policy = saved("policy--created", written(origin, "PUT", "/v1/acl/policy",
                "{\"name\":\"web-writer\",\"description\":\"writes web\",\"rules\":"
                        + "{\"service\":{\"web\":{\"policy\":\"write\"}}}}", management));
        JsonNode policies = saved("policies--all", written(origin, "GET", "/v1/acl/policies", "", management));
        assertTrue(policies.size() >= 3, "the two built-ins and the new one: " + policies);

        JsonNode created = saved("token--created", written(origin, "PUT", "/v1/acl/token",
                "{\"description\":\"web deployer\","
                + "\"policies\":[{\"name\":\"web-writer\"}],\"nodeIdentities\":[{\"nodeName\":\"node-a\"}],"
                + "\"serviceIdentities\":[{\"serviceName\":\"api\",\"tenant\":\"default\","
                + "\"namespace\":\"default\"}],\"expirationTtl\":\"30m\"}", management));
        assertFalse(created.path("secretId").asText().equals("<hidden>"), "the create answers the secret once");
        assertTrue(created.path("expirationTime").isTextual());
        String accessor = created.path("accessorId").asText();
        JsonNode linked = saved("tokens--by-policy", written(origin, "GET",
                "/v1/acl/tokens?policy=" + policy.path("id").asText(), "", management));
        assertEquals(accessor, linked.path(0).path("accessorId").asText());
        assertEquals("<hidden>", linked.path(0).path("secretId").asText());
        saved("token--updated", written(origin, "PUT", "/v1/acl/token/" + accessor,
                "{\"description\":\"web deployer, renamed\",\"policies\":[{\"name\":\"web-writer\"}]}", management));

        saved("explanation--policy-rule", written(origin, "POST", "/v1/acl/explain", "{\"accessorId\":\"" + accessor
                + "\",\"resource\":\"service\",\"name\":\"web\",\"access\":\"write\"}", management));

        JsonNode status = saved("acl-status--management", written(origin, "GET", "/v1/internal/ui/acl/status", "",
                management));
        assertEquals(accessor, status.path("expiringSoon").path(0).path("accessorId").asText());

        Map<String, String> onNode = new LinkedHashMap<>(management);
        onNode.put("X-Qraft-Node", "node-a");
        onNode.put("X-Qraft-Tenant", "default");
        onNode.put("X-Qraft-Namespace", "default");
        saved("registration--web", written(origin, "PUT", "/v1/catalog/register",
                "{\"node\":{\"address\":\"127.0.0.1\"},\"service\":{\"serviceId\":\"web-1\",\"serviceName\":\"web\","
                + "\"address\":\"127.0.0.1\",\"port\":8081,\"tags\":[\"http\"],\"metadata\":{},\"enabled\":false}}",
                onNode));
        saved("deregistration--web", written(origin, "PUT", "/v1/catalog/deregister", "{\"serviceId\":\"web-1\"}",
                onNode));

        assertTrue(saved("write-outcome--token-deleted", written(origin, "DELETE", "/v1/acl/token/" + accessor, "",
                management)).asBoolean(), "a deletion answers true");
    }

    @Test
    void theKeyValueAnswersAreAnswered() throws Exception {
        // UI-6 Key/Value task list, Phase 0: a folder's keys, an entry, a held entry, a filtered listing, a write's
        // true and a stale compare-and-set's false, and a key's events, as client.ts sends and reads them.
        startServer(new AclHttpSettings(true, dataDirectory, AclDefaultPolicy.DENY), SecurityProfile.PRODUCTION);
        URI origin = URI.create("http://127.0.0.1:" + server.port());
        URI api = origin.resolve(bootstrap(get(origin, "/ui/")).path("apiBasePath").asText());
        HttpResponse<String> bootstrapped = send(origin, "PUT", "/v1/acl/bootstrap", "", Map.of());
        assertEquals(200, bootstrapped.statusCode(), bootstrapped.body());
        Map<String, String> management = Map.of("X-Qraft-Token",
                JSON.readTree(bootstrapped.body()).path("secretId").asText());

        assertEquals(JSON.readTree("true"), saved("write-outcome--kv-set",
                written(origin, "PUT", "/v1/kv/app/config?flags=3", "{\"a\":1}", management)));
        assertEquals(JSON.readTree("true"), written(origin, "PUT", "/v1/kv/app/db/url", "jdbc", management));
        assertEquals(JSON.readTree("true"), written(origin, "PUT", "/v1/kv/other", "x", management));
        assertEquals(JSON.readTree("false"), saved("write-outcome--kv-stale",
                written(origin, "PUT", "/v1/kv/app/config?cas=0", "{}", management)),
                "a stale compare-and-set is answered false, 200");

        JsonNode level = saved("kv-keys--folder", read(api, "v1/kv/app/?keys&separator=/", true, management));
        assertEquals(JSON.readTree("[\"app/config\",\"app/db/\"]"), level, "a folder's keys, a folder ending in /");
        JsonNode entry = saved("kv-entries--entry", read(api, "v1/kv/app/config", true, management)).get(0);
        assertFalse(entry.has("Session"), "absent while no session holds it: " + entry);

        assertInstanceOf(RaftCommandResult.Success.class, node.submitCommand(NodeCommand.register(
                Node.of("node-a", "10.0.0.1", null, null, Map.of()), Instant.now())).get(10, TimeUnit.SECONDS));
        String session = written(origin, "PUT", "/v1/session/create", "{\"Node\":\"node-a\"}", management).path("ID")
                .asText();
        assertEquals(JSON.readTree("true"), written(origin, "PUT", "/v1/kv/app/lock?acquire=" + session, "", management));
        JsonNode held = saved("kv-entries--held", read(api, "v1/kv/app/lock", true, management)).get(0);
        assertEquals(session, held.path("Session").asText());

        written(origin, "PUT", "/v1/acl/policy", "{\"name\":\"app-reader\",\"rules\":"
                + "{\"key_prefix\":{\"app/\":{\"policy\":\"read\"}}}}", management);
        String reader = written(origin, "PUT", "/v1/acl/token", "{\"policies\":[{\"name\":\"app-reader\"}]}",
                management).path("secretId").asText();
        HttpResponse<String> filtered = http.send(HttpRequest.newBuilder(api.resolve("v1/kv/?keys&separator=/"))
                .header("X-Qraft-Token", reader).timeout(Duration.ofSeconds(5)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, filtered.statusCode(), filtered.body());
        assertEquals(JSON.readTree("[\"app/\"]"), saved("kv-keys--filtered", JSON.readTree(filtered.body())));
        assertEquals("true", filtered.headers().firstValue("X-Qraft-Results-Filtered-By-ACLs").orElse(null),
                "the browser says the server left keys out");

        JsonNode events = saved("events--key", read(api,
                "v1/operator/events?key=app/config&tenant=default&namespace=default", false, management))
                .path("events");
        assertEquals(1, events.size(), events.toString());
        assertEquals("app/config", events.get(0).path("event").path("key").asText());
        assertFalse(events.toString().contains("{\\\"a\\\":1}") || events.toString().contains("eyJhIjoxfQ"),
                "an event never carries the value");
    }

    @Test
    void theCoordinationAnswersAreAnswered() throws Exception {
        // UI-6 Sessions, Locks and Watches task list, Phase 0: a session with the leader's timer, a renewal, a held key,
        // an acquisition's true and a refused one's false, a running lock delay, and a session's events.
        startServer(new AclHttpSettings(true, dataDirectory, AclDefaultPolicy.DENY), SecurityProfile.PRODUCTION);
        java.util.concurrent.ScheduledExecutorService timers = java.util.concurrent.Executors
                .newSingleThreadScheduledExecutor();
        try (dev.mars.qraft.server.session.SessionTtlExpiry ttl = dev.mars.qraft.server.session.SessionTtlExpiry.attach(
                node, store.getSessions(), node::submitCommand,
                dev.mars.qraft.server.health.ExpiryScheduler.of(timers), Clock.systemUTC(), Duration.ofSeconds(1))) {
            server.useSessionTtl(ttl);
            URI origin = URI.create("http://127.0.0.1:" + server.port());
            URI api = origin.resolve(bootstrap(get(origin, "/ui/")).path("apiBasePath").asText());
            HttpResponse<String> bootstrapped = send(origin, "PUT", "/v1/acl/bootstrap", "", Map.of());
            assertEquals(200, bootstrapped.statusCode(), bootstrapped.body());
            Map<String, String> management = Map.of("X-Qraft-Token",
                    JSON.readTree(bootstrapped.body()).path("secretId").asText());
            assertInstanceOf(RaftCommandResult.Success.class, node.submitCommand(NodeCommand.register(
                    Node.of("node-a", "10.0.0.1", null, null, Map.of()), Instant.now())).get(10, TimeUnit.SECONDS));

            String holder = written(origin, "PUT", "/v1/session/create",
                    "{\"Node\":\"node-a\",\"Name\":\"worker\",\"TTL\":\"30s\",\"LockDelay\":\"5s\"}", management)
                    .path("ID").asText();
            String other = written(origin, "PUT", "/v1/session/create", "{\"Node\":\"node-a\"}", management).path("ID")
                    .asText();
            JsonNode sessions = saved("sessions--with-timer", read(api, "v1/internal/ui/sessions", true, management));
            assertTrue(sessions.path("TtlKnown").asBoolean(), "the leader keeps the timers");
            JsonNode timed = sessions.path("Sessions").get(holder.compareTo(other) < 0 ? 0 : 1);
            assertEquals(holder, timed.path("ID").asText());
            assertTrue(timed.path("ExpiresAt").isTextual(), "a session with a TTL lapses: " + timed);
            assertEquals(holder, saved("renewed-session--holder", written(origin, "PUT", "/v1/session/renew/" + holder,
                    "", management)).path(0).path("ID").asText());

            assertEquals(JSON.readTree("true"), saved("write-outcome--acquired", written(origin, "PUT",
                    "/v1/kv/app/lock?acquire=" + holder, "", management)), "an acquisition answers true");
            assertEquals(JSON.readTree("false"), saved("write-outcome--acquire-refused", written(origin, "PUT",
                    "/v1/kv/app/lock?acquire=" + other, "", management)),
                    "a key another session holds is refused false, 200");
            JsonNode locks = saved("locks--held", read(api, "v1/internal/ui/locks", true, management));
            assertEquals(holder, locks.path("Held").path(0).path("Session").asText(), locks.toString());

            assertEquals(JSON.readTree("true"), saved("write-outcome--session-destroyed", written(origin, "PUT",
                    "/v1/session/destroy/" + holder, "", management)));
            JsonNode delayed = saved("locks--delayed", read(api, "v1/internal/ui/locks", true, management));
            assertEquals(0, delayed.path("Held").size(), delayed.toString());
            Instant.parse(delayed.path("Delays").get(0).path("Until").asText());

            JsonNode events = saved("events--session", read(api, "v1/operator/events?session=" + holder, false,
                    management)).path("events");
            List<String> types = new java.util.ArrayList<>();
            events.forEach(event -> types.add(event.path("type").asText()));
            // The destroyed session's lock is released, and says so (code defects list, item 9).
            assertEquals(List.of("session.created", "lock.acquired", "lock.released", "session.destroyed"), types);
            assertEquals(holder, events.get(3).path("event").path("id").asText());
            assertEquals("destroyed", events.get(3).path("event").path("reason").asText());
        } finally {
            timers.shutdownNow();
        }
    }

    @Test
    void theGovernanceAnswersAreAnswered() throws Exception {
        // UI-6 Tenants, Namespaces and Audit task list, Phase 0: the tenancy reads and writes, what each scope holds,
        // a scope's events, and the audit read of a file this server writes.
        startServer(new AclHttpSettings(true, dataDirectory, AclDefaultPolicy.DENY), SecurityProfile.PRODUCTION);
        Path auditFile = dataDirectory.resolve("audit").resolve("qraft-audit.json");
        try (dev.mars.qraft.server.http.AuditFileSink sink = dev.mars.qraft.server.http.AuditFileSink.start(journal,
                auditFile)) {
            server.useAuditFile(auditFile);
            URI origin = URI.create("http://127.0.0.1:" + server.port());
            URI api = origin.resolve(bootstrap(get(origin, "/ui/")).path("apiBasePath").asText());
            HttpResponse<String> bootstrapped = send(origin, "PUT", "/v1/acl/bootstrap", "", Map.of());
            assertEquals(200, bootstrapped.statusCode(), bootstrapped.body());
            Map<String, String> management = Map.of("X-Qraft-Token",
                    JSON.readTree(bootstrapped.body()).path("secretId").asText());

            saved("tenant--created", written(origin, "PUT", "/v1/tenant",
                    "{\"Name\":\"acme\",\"Description\":\"Acme Ltd\"}", management));
            saved("namespace--created", written(origin, "PUT", "/v1/namespace",
                    "{\"Name\":\"prod\",\"Tenant\":\"acme\",\"Description\":\"\"}", management));
            assertEquals(JSON.readTree("true"), written(origin, "PUT", "/v1/kv/app/a", "x", Map.of("X-Qraft-Token",
                    management.get("X-Qraft-Token"), "X-Qraft-Tenant", "acme", "X-Qraft-Namespace", "prod")));

            JsonNode scopes = saved("scopes--holdings", read(api, "v1/internal/ui/scopes", true, management));
            JsonNode acme = scopes.path("Tenants").get(0);
            assertEquals(1, acme.path("Namespaces").get(1).path("Keys").asInt(), scopes.toString());

            JsonNode events = saved("events--tenancy", read(api,
                    "v1/operator/events?tenant=acme&namespace=prod&category=domain", false, management)).path("events");
            assertEquals("namespace.created", events.get(0).path("type").asText(), events.toString());

            assertEquals(JSON.readTree("true"), saved("write-outcome--namespace-deleted", written(origin, "DELETE",
                    "/v1/namespace/prod", "", Map.of("X-Qraft-Token", management.get("X-Qraft-Token"),
                            "X-Qraft-Tenant", "acme"))), "a deletion answers true");

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            JsonNode audit = read(api, "v1/internal/ui/audit?tenant=acme", false, management);
            while (audit.path("Records").isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(50);
                audit = read(api, "v1/internal/ui/audit?tenant=acme", false, management);
            }
            assertFalse(saved("audit--tenant", audit).path("Records").isEmpty(), audit.toString());
        }
    }

    /** A watch's text up to the end of its first event, comments included, each line ended as the stream ends it. */
    private static String firstEventOf(java.util.stream.Stream<String> lines) {
        StringBuilder text = new StringBuilder();
        boolean data = false;
        for (java.util.Iterator<String> line = lines.iterator(); line.hasNext(); ) {
            String next = line.next();
            text.append(next).append('\n');
            if (next.startsWith("data:")) data = true;
            if (next.isEmpty() && data) return text.toString();
        }
        throw new AssertionError("the watch ended before an event: " + text);
    }

    /** Saves an answer for the contract test of {@code src/api/contract.test.ts}, and returns it. */
    private static JsonNode saved(String answer, JsonNode content) throws IOException {
        Files.writeString(ANSWERS.resolve(answer + ".json"), JSON.writeValueAsString(content));
        return content;
    }

    /** A request the interface sends, answered 200 with JSON and the answering server named. */
    private JsonNode written(URI origin, String method, String path, String body, Map<String, String> headers)
            throws Exception {
        HttpResponse<String> response = send(origin, method, path, body, headers);
        assertEquals(200, response.statusCode(), method + " " + path + ": " + response.body());
        assertEquals("server-1", response.headers().firstValue("X-Qraft-Answered-By").orElse(null), path);
        return JSON.readTree(response.body());
    }

    private HttpResponse<String> send(URI origin, String method, String path, String body, Map<String, String> headers)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(origin.resolve(path)).timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body));
        headers.forEach(request::header);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** A read below the API base path: 200, JSON, and, for a catalog read, the applied index the views show. */
    private JsonNode read(URI api, String path, boolean indexed) throws Exception {
        return read(api, path, indexed, Map.of());
    }

    private JsonNode read(URI api, String path, boolean indexed, Map<String, String> headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(api.resolve(path))
                .header("Accept", "application/json").timeout(Duration.ofSeconds(5)).GET();
        headers.forEach(request::header);
        HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), path + " " + response.body());
        assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("application/json"), path);
        if (indexed) {
            assertTrue(response.headers().firstValue("X-Qraft-Index").orElse("").matches("\\d+"),
                    path + " carries its applied index");
        }
        return JSON.readTree(response.body());
    }

    private static JsonNode bootstrap(HttpResponse<String> index) throws Exception {
        assertEquals(200, index.statusCode());
        Matcher element = BOOTSTRAP.matcher(index.body());
        assertTrue(element.find(), "no bootstrap element in " + index.body());
        return JSON.readTree(element.group(1));
    }

    private HttpResponse<String> get(URI origin, String path) throws Exception {
        return http.send(HttpRequest.newBuilder(origin.resolve(path)).timeout(Duration.ofSeconds(5)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private void startServer() throws Exception {
        startServer(AclHttpSettings.disabled(), SecurityProfile.DEVELOPMENT);
    }

    private void startServer(AclHttpSettings acl, SecurityProfile profile) throws Exception {
        runtime = RaftExecutorsFixture.create();
        store = new QraftStateStore();
        node = RaftNode.builder()
                .stateLoop(runtime.stateLoop()).blockingTasks(runtime.blockingTasks())
                .nodeId("server-1")
                .clusterNodes(Set.of("server-1"))
                .transport(new PeerlessTransportFixture())
                .stateMachine(store)
                .commandCodec(new ProtobufRaftCommandCodec())
                .mode(RaftNodeMode.volatileMode())
                .electionTimeout(25)
                .heartbeatInterval(10_000)
                .events(journal)
                .build();
        node.start().get(10, TimeUnit.SECONDS);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!node.isLeader() && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(node.isLeader(), "the single server did not become leader");
        server = new HttpApiServer(0, node, store, Clock.systemUTC(), new AdminUiConfig(true, "/ui/", Optional.empty()),
                new ClasspathUiAssets(AdminUiDataContractTest.class.getClassLoader(), "ui-fixture/"),
                HttpApiServer.DEFAULT_RAFT_TIMEOUT, null, acl, Optional.empty(), profile);
        server.useEventJournal(journal);
        server.useConfiguration(AppConfig.fromJson("{\"version\":1,\"server\":{\"id\":\"server-1\"}}").effective());
        server.start().get(10, TimeUnit.SECONDS);
    }
}
