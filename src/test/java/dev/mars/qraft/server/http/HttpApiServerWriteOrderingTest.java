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

package dev.mars.qraft.server.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.mars.qraft.common.Node;
import dev.mars.qraft.common.async.RaftExecutorsFixture;
import dev.mars.qraft.common.events.EventCursor;
import dev.mars.qraft.common.events.EventEnvelope;
import dev.mars.qraft.common.events.EventFilter;
import dev.mars.qraft.common.events.EventJournal;
import dev.mars.qraft.common.events.QraftEvent;
import dev.mars.qraft.raft.InMemoryTransportSimulatorFixture;
import dev.mars.qraft.raft.ManualRaftClusterFixture;
import dev.mars.qraft.raft.RaftCommand;
import dev.mars.qraft.raft.RaftCommandResult;
import dev.mars.qraft.raft.RaftNode;
import dev.mars.qraft.raft.RaftNodeMode;
import dev.mars.qraft.raft.grpc.AppendEntriesRequest;
import dev.mars.qraft.raft.grpc.AppendEntriesResponse;
import dev.mars.qraft.server.ui.AdminUiConfig;
import dev.mars.qraft.state.NodeCommand;
import dev.mars.qraft.state.QraftStateStore;
import dev.mars.qraft.state.kv.KvCommand;
import dev.mars.qraft.state.kv.KvEntry;
import dev.mars.qraft.state.kv.KvScope;
import dev.mars.qraft.state.session.Session;
import dev.mars.qraft.state.session.SessionBehavior;
import dev.mars.qraft.state.session.SessionCommand;
import dev.mars.qraft.state.session.SessionEvents;
import dev.mars.qraft.state.tenancy.TenancyCommand;
import dev.mars.qraft.state.tenancy.TenancyEvents;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static dev.mars.qraft.raft.ManualRaftClusterFixture.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the HTTP answer, stored state and domain events when a removal precedes an already validated write
 * in the committed log. The two voters replicate both entries before the leader can apply either.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-12-28
 * @version 1.0
 */
class HttpApiServerWriteOrderingTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-28T00:00:00Z"), ZoneOffset.UTC);
    private final QraftStateStore store = new QraftStateStore();
    private final EventJournal journal = EventJournal.forBoot("a", CLOCK);
    private final HttpClient http = HttpClient.newHttpClient();
    private final RaftExecutorsFixture runtime = RaftExecutorsFixture.create();
    private final ManualRaftClusterFixture cluster = new ManualRaftClusterFixture(runtime);
    private final HeldRepliesFixture transport = new HeldRepliesFixture();
    private RaftNode leader;
    private HttpApiServer server;

    @BeforeEach
    void start() throws Exception {
        InMemoryTransportSimulatorFixture.clearAllTransports();
        Set<String> members = Set.of("a", "b");
        RaftNode a = cluster.add(cluster.builder("a", members, transport, store, RaftNodeMode.volatileMode())
                .events(journal));
        RaftNode b = cluster.add(cluster.builder("b", members, new InMemoryTransportSimulatorFixture("b"),
                new QraftStateStore(), RaftNodeMode.volatileMode()));
        ManualRaftClusterFixture.startAll(a, b);
        leader = cluster.elect(a);
        server = new HttpApiServer(0, leader, store, CLOCK, AdminUiConfig.disabled(), null, Duration.ofSeconds(30));
        await(server.start());
    }

    @AfterEach
    void stop() throws Exception {
        transport.release.complete(null);
        try (http; journal; cluster) {
            if (server != null) server.close();
        } finally {
            InMemoryTransportSimulatorFixture.clearAllTransports();
            await(runtime.close());
        }
    }

    @RepeatedTest(3)
    void aKeyCannotBeWrittenIntoATenantDeletedAfterValidation() throws Exception {
        submit(TenancyCommand.createTenant("acme", ""));
        HttpRequest write = request("/v1/kv/config").header("X-Qraft-Tenant", "acme")
                .PUT(HttpRequest.BodyPublishers.ofString("new")).build();
        refusedAfter(TenancyCommand.deleteTenant("acme"), write, 404, "tenant_not_found",
                new TenancyEvents.NamespaceDeleted("acme", "default"), new TenancyEvents.TenantDeleted("acme"));

        assertFalse(store.getTenancy().tenantExists("acme"));
        assertTrue(store.getKv().get(new KvScope("acme", "default"), "config").isEmpty());
        HttpResponse<String> read = get(request("/v1/kv/config").header("X-Qraft-Tenant", "acme"));
        assertEquals(404, read.statusCode(), read.body());
        assertEquals("key_not_found", JSON.readTree(read.body()).required("code").asText());
    }

    @RepeatedTest(3)
    void aServiceCannotBeRegisteredInANamespaceDeletedAfterValidation() throws Exception {
        submit(TenancyCommand.createNamespace("default", "prod", ""));
        String registration = """
                {"service":{"serviceId":"web-1","serviceName":"web","address":"127.0.0.1","port":8080}}
                """;
        HttpRequest write = request("/v1/catalog/register").header("X-Qraft-Node", "host-a")
                .header("X-Qraft-Namespace", "prod").PUT(HttpRequest.BodyPublishers.ofString(registration)).build();
        refusedAfter(TenancyCommand.deleteNamespace("default", "prod"), write, 404, "namespace_not_found",
                new TenancyEvents.NamespaceDeleted("default", "prod"));

        assertTrue(store.getTenancy().tenantExists("default"));
        assertFalse(store.getTenancy().namespaceExists("default", "prod"));
        assertTrue(store.getServiceCatalog().instances().isEmpty());
        HttpResponse<String> read = get(request("/v1/catalog/service/web").header("X-Qraft-Namespace", "prod"));
        assertEquals(200, read.statusCode(), read.body());
        assertEquals(JSON.createArrayNode(), JSON.readTree(read.body()));
    }

    @RepeatedTest(3)
    void aSessionDestroyedAfterValidationCannotAcquireOrOverwriteAKey() throws Exception {
        submit(NodeCommand.register(Node.of("host-a", "10.0.0.1", null, null, Map.of()), CLOCK.instant()));
        submit(SessionCommand.create(new Session("s1", "host-a", "lock", SessionBehavior.RELEASE, Duration.ZERO,
                Duration.ZERO, 0, CLOCK.instant())));
        submit(KvCommand.set(KvScope.DEFAULT, "leader", "original".getBytes(StandardCharsets.UTF_8), 7, null));
        KvEntry original = store.getKv().get(KvScope.DEFAULT, "leader").orElseThrow();
        HttpRequest write = request("/v1/kv/leader?acquire=s1").PUT(HttpRequest.BodyPublishers.ofString("new")).build();
        refusedAfter(SessionCommand.destroy("s1", CLOCK.instant()), write, 400, "invalid_session",
                new SessionEvents.SessionDestroyed("s1", "destroyed"));

        assertTrue(store.getSessions().get("s1").isEmpty());
        assertEquals(original, store.getKv().get(KvScope.DEFAULT, "leader").orElseThrow());
        HttpResponse<String> read = get(request("/v1/kv/leader?raw"));
        assertEquals(200, read.statusCode(), read.body());
        assertEquals("original", read.body());
    }

    private void submit(RaftCommand command) throws Exception {
        assertInstanceOf(RaftCommandResult.Success.class, await(leader.submitCommand(command)));
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(40));
    }

    private HttpResponse<String> get(HttpRequest.Builder request) throws Exception {
        return http.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private void refusedAfter(RaftCommand removal, HttpRequest write, int status, String code,
                              QraftEvent... removalEvents) throws Exception {
        long before = store.getLastAppliedIndex();
        transport.holdFrom = before + 1;
        var removed = leader.submitCommand(removal);
        await(transport.removalReplicated);
        var response = http.sendAsync(write, HttpResponse.BodyHandlers.ofString());
        try {
            // An early HTTP refusal would produce the same status and code without exercising the state machine.
            await(CompletableFuture.anyOf(transport.writeReplicated, response));
            assertFalse(response.isDone(), "the HTTP request must pass validation and reach the follower");
            assertEquals(before + 2, leader.getLastLogIndex());
            assertEquals(before, store.getLastAppliedIndex());
        } finally {
            transport.release.complete(null);
        }

        assertInstanceOf(RaftCommandResult.Success.class, await(removed));
        HttpResponse<String> answer = await(response);
        assertEquals(status, answer.statusCode(), answer.body());
        JsonNode error = JSON.readTree(answer.body());
        assertEquals(code, error.required("code").asText());
        assertFalse(error.required("retryable").asBoolean(true));
        assertEquals(before + 2, leader.getCommitIndex());
        assertEquals(before + 2, store.getLastAppliedIndex());

        List<EventEnvelope> events = journal.recent(EventCursor.start(journal.bootId()), EventFilter.all(), 100)
                .events().stream().filter(event -> event.committedIndex().orElse(0) > before).toList();
        assertEquals(List.of(removalEvents), events.stream().map(EventEnvelope::event).toList());
        for (EventEnvelope event : events) assertEquals(before + 1, event.committedIndex().orElseThrow());
    }

    /** Withhold the real second voter's replies without blocking either node's state loop. */
    private static final class HeldRepliesFixture extends InMemoryTransportSimulatorFixture {
        private volatile long holdFrom = Long.MAX_VALUE;
        private final CompletableFuture<Void> removalReplicated = new CompletableFuture<>();
        private final CompletableFuture<Void> writeReplicated = new CompletableFuture<>();
        private final CompletableFuture<Void> release = new CompletableFuture<>();

        private HeldRepliesFixture() {
            super("a");
        }

        @Override
        public CompletableFuture<AppendEntriesResponse> sendAppendEntries(String target, AppendEntriesRequest request) {
            var reply = super.sendAppendEntries(target, request);
            if (request.getEntriesCount() == 0) return reply;
            long last = request.getEntriesList().getLast().getIndex();
            if (last < holdFrom) return reply;
            return reply.thenCompose(answer -> {
                if (answer.getSuccess()) {
                    if (last == holdFrom) removalReplicated.complete(null);
                    if (last == holdFrom + 1) writeReplicated.complete(null);
                }
                return release.thenApply(ignored -> answer);
            });
        }
    }
}
