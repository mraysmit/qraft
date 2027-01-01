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

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.mars.qraft.common.async.RaftExecutorsFixture;
import dev.mars.qraft.raft.grpc.AppendEntriesRequest;
import dev.mars.qraft.raft.grpc.AppendEntriesResponse;
import dev.mars.qraft.raft.grpc.InstallSnapshotRequest;
import dev.mars.qraft.raft.grpc.InstallSnapshotResponse;
import dev.mars.qraft.raft.storage.RaftStorageFactory;
import dev.mars.qraft.server.health.ManualExpiryTimeHelper;
import dev.mars.qraft.server.http.HttpApiServer;
import dev.mars.qraft.server.recovery.OfflineRecovery;
import dev.mars.qraft.server.recovery.RecoveryPlan;
import dev.mars.qraft.server.session.SessionTtlExpiry;
import dev.mars.qraft.state.QraftStateStore;
import dev.mars.qraft.testing.fault.IntentionalErrorsHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static dev.mars.qraft.raft.LinearHistoryHelper.Outcome;
import static dev.mars.qraft.raft.LinearHistoryHelper.Request;
import static dev.mars.qraft.raft.LinearHistoryHelper.View;
import static dev.mars.qraft.raft.ManualRaftClusterFixture.await;
import static dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_PEER_UNREACHABLE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test histories from real HTTP handlers on three durable voters. Manual time and transport gates
 * control overlap. The checker sees only invocations and replies, independent of the Raft fixtures.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2027-01-01
 * @version 1.0
 */
class DistributedHistoryTest {
    private static final Set<String> MEMBERS = Set.of("a", "b", "c");
    @TempDir Path directory;
    private final ManualExpiryTimeHelper time = new ManualExpiryTimeHelper(Instant.parse("2027-01-01T00:00:00Z"));
    private final HttpClient http = HttpClient.newHttpClient();
    private final RaftExecutorsFixture runtime = RaftExecutorsFixture.create();
    private final ManualRaftClusterFixture cluster = new ManualRaftClusterFixture(runtime);
    private final QraftStateStore first = new QraftStateStore();
    private final QraftStateStore second = new QraftStateStore();
    private final QraftStateStore third = new QraftStateStore();
    private GateTransportFixture transport;
    private RaftNode a;
    private RaftNode b;
    private RaftNode c;

    @BeforeEach
    void start() throws Exception {
        InMemoryTransportSimulatorFixture.clearAllTransports();
        for (String member : MEMBERS) {
            Path source = Files.createDirectory(directory.resolve(member));
            Files.writeString(source.resolve("server-id"), ManualRaftClusterFixture.serverIdOf(member));
        }
        transport = new GateTransportFixture();
        a = node("a", transport, first);
        b = node("b", new InMemoryTransportSimulatorFixture("b"), second);
        c = node("c", new InMemoryTransportSimulatorFixture("c"), third);
        ManualRaftClusterFixture.startAll(a, b, c);
        cluster.elect(a);
        converge(a);
    }

    private RaftNode node(String name, RaftTransport network, QraftStateStore store) throws Exception {
        var storage = await(RaftStorageFactory.createDurable(directory.resolve(name), true));
        return cluster.add(cluster.builder(name, MEMBERS, network, store,
                RaftNodeMode.durable(storage.wal(), storage.snapshots())).promotionStabilization(3_600_000));
    }

    private void converge(RaftNode leader) throws Exception {
        cluster.heartbeatUntil(leader, () -> leader.getLastLogIndex() >= 2
                && List.of(first, second, third).stream()
                .allMatch(store -> store.getLastAppliedIndex() == leader.getLastLogIndex()),
                "all three voters apply the leader's last entry");
    }

    @AfterEach
    void stop() throws Exception {
        try (http; cluster) {
            if (transport != null) transport.release();
            InMemoryTransportSimulatorFixture.healPartitions();
            cluster.settle();
        } finally {
            runtime.close().get(10, TimeUnit.SECONDS);
            InMemoryTransportSimulatorFixture.clearAllTransports();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void contestedCreateReplaceAndDeleteSurviveLeadershipChangeAndReopen(boolean catalog) throws Exception {
        var history = new HttpHistoryFixture(http, catalog);
        View acknowledged;
        try (var leader = new HttpApiServer(0, a, first, time);
             var successor = new HttpApiServer(0, b, second, time)) {
            await(leader.start());
            await(successor.start());
            if (catalog) registerHost(leader);
            assertEquals(View.EMPTY, history.observe(leader));
            race(history, leader, Request.cas(0, "8001"), Request.cas(0, "8002"));
            View created = history.observe(leader);
            assertTrue(created.version() > 0);
            race(history, leader, Request.cas(created.version(), "8003"), Request.cas(created.version(), "8004"));
            View edited = history.observe(leader);
            assertTrue(edited.version() > created.version());
            race(history, leader, Request.cas(edited.version(), "8005"), Request.remove(edited.version()));
            View result = history.observe(leader);
            if (!result.equals(View.EMPTY)) {
                assertEquals(Outcome.APPLIED, history.call(leader, Request.remove(result.version())).outcome());
                assertEquals(View.EMPTY, history.observe(leader));
            }
            assertEquals(Outcome.APPLIED, history.call(leader, Request.cas(0, "8006")).outcome());
            assertEquals(Outcome.REFUSED, history.call(leader, Request.remove(edited.version())).outcome());
            acknowledged = history.observe(leader);
            assertEquals("8006", acknowledged.value());
            converge(a);
            await(c.takeSnapshot());
            IntentionalErrorsHelper.expect(RAFT_PEER_UNREACHABLE);
            await(a.stop());
            cluster.elect(b);
            assertEquals(acknowledged, history.observe(successor));
            assertEquals(Outcome.APPLIED, history.call(successor, Request.cas(acknowledged.version(), "8007")).outcome());
            acknowledged = history.observe(successor);
            cluster.heartbeatUntil(b, () -> third.getLastAppliedIndex() == b.getLastLogIndex(),
                    "third voter applies the suffix beyond the snapshot");
        }
        await(b.stop());
        await(c.stop());
        var restored = new QraftStateStore();
        var reopenedC = node("c", new InMemoryTransportSimulatorFixture("c"), restored);
        var reopenedB = node("b", new InMemoryTransportSimulatorFixture("b"), new QraftStateStore());
        ManualRaftClusterFixture.startAll(reopenedB, reopenedC);
        cluster.elect(reopenedC);
        try (var endpoint = new HttpApiServer(0, reopenedC, restored, time)) {
            await(endpoint.start());
            assertEquals(acknowledged, history.observe(endpoint));
        }
        history.verify();
    }

    /** Hold both replies until both writers are in Raft, then overlap a consistent read with their commit. */
    private void race(HttpHistoryFixture history, HttpApiServer endpoint, Request left, Request right)
            throws Exception {
        transport.holdThrough(a.getLastLogIndex() + 2);
        var one = history.send(endpoint, left);
        var two = history.send(endpoint, right);
        CompletableFuture<LinearHistoryHelper.Call> overlap;
        try {
            transport.arrived.get(4, TimeUnit.SECONDS);
            assertFalse(one.isDone());
            assertFalse(two.isDone());
            overlap = history.send(endpoint, Request.read());
        } finally {
            transport.releaseAppends();
        }
        await(overlap);
        var results = List.of(await(one).outcome(), await(two).outcome());
        assertEquals(1, results.stream().filter(Outcome.APPLIED::equals).count(), results::toString);
        assertEquals(1, results.stream().filter(Outcome.REFUSED::equals).count(), results::toString);
    }

    @Test
    void aMinorityProposalCannotEraseAMajorityWriteAfterHealing() throws Exception {
        var history = new HttpHistoryFixture(http, false);
        try (var old = new HttpApiServer(0, a, first);
             var current = new HttpApiServer(0, b, second)) {
            await(old.start());
            await(current.start());
            assertEquals(Outcome.APPLIED, history.call(old, Request.cas(0, "original")).outcome());
            View original = history.observe(old);
            converge(a);
            IntentionalErrorsHelper.expect(RAFT_PEER_UNREACHABLE);
            InMemoryTransportSimulatorFixture.createPartition(Set.of("a"), Set.of("b", "c"));
            transport.holdThrough(a.getLastLogIndex() + 1);
            var pending = history.send(old, Request.cas(original.version(), "minority"));
            try {
                transport.arrived.get(4, TimeUnit.SECONDS);
                assertFalse(pending.isDone());
            } finally {
                transport.releaseAppends();
            }
            cluster.heartbeatUntilSteppedDown(a);
            assertEquals(Outcome.UNKNOWN, await(pending).outcome());
            cluster.elect(b);
            assertEquals(original, history.observe(current));
            assertEquals(Outcome.APPLIED, history.call(current, Request.cas(original.version(), "majority")).outcome());
            View winner = history.observe(current);
            assertEquals("majority", winner.value());
            InMemoryTransportSimulatorFixture.healPartitions();
            converge(b);
            assertEquals(winner, history.observe(current));
            assertEquals(winner, readReplica(old));
        }
        history.verify();
    }

    @Test
    void recoveringTheSurvivorCanCommitAnUnknownWriteThatTheOriginalQuorumNeverApplied() throws Exception {
        var history = new HttpHistoryFixture(http, false);
        View before;
        Request edit;
        long tail;
        try (var old = new HttpApiServer(0, a, first)) {
            await(old.start());
            assertEquals(Outcome.APPLIED, history.call(old, Request.cas(0, "acknowledged")).outcome());
            before = history.observe(old);
            converge(a);
            edit = Request.cas(before.version(), "unknown");
            IntentionalErrorsHelper.expect(RAFT_PEER_UNREACHABLE);
            await(b.stop());
            await(c.stop());
            tail = a.getLastLogIndex() + 1;
            transport.holdThrough(tail);
            var pending = history.send(old, edit);
            try {
                transport.arrived.get(4, TimeUnit.SECONDS);
                assertFalse(pending.isDone());
            } finally {
                transport.releaseAppends();
            }
            cluster.heartbeatUntilSteppedDown(a);
            assertEquals(Outcome.UNKNOWN, await(pending).outcome());
            assertEquals(tail, a.getLastLogIndex());
            assertTrue(a.getCommitIndex() < tail);
            assertEquals(before, readReplica(old));
        }
        await(a.stop());

        Path source = directory.resolve("a");
        Path output = directory.resolve("seed");
        var report = OfflineRecovery.inspect(source);
        assertTrue(report.startupRefusal().isEmpty());
        assertEquals(ManualRaftClusterFixture.serverIdOf("a"), report.serverId());
        assertEquals(tail, report.lastLogIndex());
        var result = OfflineRecovery.recover(new RecoveryPlan(source, report.serverId(), output, "a", "a:9080"));
        assertEquals(tail + 1, result.recoveryIndex());
        assertTrue(result.recoveryTerm() > Math.max(report.lastLogTerm(), report.currentTerm()));
        assertEquals(report, OfflineRecovery.inspect(source));

        var storage = await(RaftStorageFactory.createDurable(output, true));
        var restored = new QraftStateStore();
        RaftNode seed = cluster.add(cluster.unconfiguredBuilder("a", MEMBERS,
                        new InMemoryTransportSimulatorFixture("a"), restored,
                        RaftNodeMode.durable(storage.wal(), storage.snapshots()))
                .serverId(result.newServerId()).snapshotEnabled(false));
        await(seed.start());
        assertEquals(result.recoveryIndex(), seed.getCommitIndex());
        var only = new RaftConfiguration.Server(result.newServerId(), "a", "a:9080", true);
        assertEquals(List.of(only), seed.getConfiguration().orElseThrow().servers());
        cluster.elect(seed);
        try (var api = new HttpApiServer(0, seed, restored)) {
            await(api.start());
            View recovered = history.observe(api);
            assertEquals(new View("unknown", tail, null, 0), recovered);
            assertEquals(Outcome.REFUSED, history.call(api, edit).outcome());
            assertEquals(recovered, history.observe(api));
        }
        history.verify();
    }

    @Test
    void contestedLockFollowsTheSuccessorsExpiryAndCannotHaveTwoHolders() throws Throwable {
        var history = new HttpHistoryFixture(http, false);
        try (var old = new HttpApiServer(0, a, first, time);
             var current = new HttpApiServer(0, b, second, time);
             var timersA = SessionTtlExpiry.attach(a, first.getSessions(), a::submitCommand, time, time,
                     Duration.ofSeconds(1));
             var timersB = SessionTtlExpiry.attach(b, second.getSessions(), b::submitCommand, time, time,
                     Duration.ofSeconds(1))) {
            old.useSessionTtl(timersA);
            current.useSessionTtl(timersB);
            await(old.start());
            await(current.start());
            registerHost(old);
            String left = createSession(old, "left", "10s");
            String right = createSession(old, "right", "10s");
            String standby = createSession(old, "standby", "");
            race(history, old, Request.acquire(left, "left"), Request.acquire(right, "right"));
            View held = history.observe(old);
            assertTrue(Set.of(left, right).contains(held.holder()));
            assertEquals(1, held.locks());
            String challenger = left.equals(held.holder()) ? right : left;
            assertEquals(Outcome.REFUSED, history.call(old, Request.release(challenger, "not-owner")).outcome());
            assertEquals(Outcome.APPLIED, history.call(old, Request.acquire(held.holder(), "renewed")).outcome());
            View renewed = history.observe(old);
            assertEquals(1, renewed.locks());
            converge(a);
            time.advance(Duration.ofSeconds(9));
            IntentionalErrorsHelper.expect(RAFT_PEER_UNREACHABLE);
            InMemoryTransportSimulatorFixture.createPartition(Set.of("a"), Set.of("b", "c"));
            cluster.heartbeatUntilSteppedDown(a);
            cluster.elect(b);
            time.advance(Duration.ofSeconds(15));
            var refusal = put(old, "/v1/session/renew/" + held.holder(), "");
            assertEquals(503, refusal.statusCode(), refusal.body());
            assertEquals(renewed, history.observe(current));
            assertEquals(Outcome.REFUSED, history.call(current, Request.acquire(standby, "early")).outcome());
            history.expiry(held.holder(), () -> {
                time.advance(Duration.ofSeconds(5));
                cluster.heartbeatUntil(b, () -> second.getSessions().get(left).isEmpty()
                        && second.getSessions().get(right).isEmpty(), "both short sessions expire on the successor");
            });
            View freed = history.observe(current);
            assertEquals(new View("renewed", freed.version(), null, 1), freed);
            assertEquals(Outcome.APPLIED, history.call(current, Request.acquire(standby, "handover")).outcome());
            View next = history.observe(current);
            assertEquals(standby, next.holder());
            assertEquals(2, next.locks());
            InMemoryTransportSimulatorFixture.healPartitions();
            converge(b);
            assertEquals(next, readReplica(old));
            assertEquals(Outcome.APPLIED, history.call(current, Request.release(standby, "finished")).outcome());
            history.observe(current);
        }
        history.verify();
    }

    @Test
    void aSnapshotInFlightCannotRollBackANewerMembershipOrCommittedValue() throws Exception {
        var history = new HttpHistoryFixture(http, false);
        try (var endpoint = new HttpApiServer(0, a, first);
             var replica = new HttpApiServer(0, c, third)) {
            await(endpoint.start());
            await(replica.start());
            IntentionalErrorsHelper.expect(RAFT_PEER_UNREACHABLE);
            InMemoryTransportSimulatorFixture.createPartition(Set.of("a", "b"), Set.of("c"));
            assertEquals(Outcome.APPLIED, history.call(endpoint, Request.cas(0, "before")).outcome());
            View before = history.observe(endpoint);
            await(a.takeSnapshot());
            long boundary = a.getSnapshotLastIndex();
            assertTrue(boundary > c.getLastLogIndex());
            transport.holdSnapshot = true;
            InMemoryTransportSimulatorFixture.healPartitions();
            cluster.heartbeatUntil(a, transport.snapshotSent::isDone, "the lagging voter requires a snapshot");
            var change = new RaftConfiguration(a.getConfiguration().orElseThrow().servers().stream()
                    .map(peer -> peer.name().equals("c") ? new RaftConfiguration.Server(peer.serverId(),
                            peer.name(), peer.address(), false) : peer).toList());
            await(a.proposeConfiguration(change));
            assertEquals(Outcome.APPLIED, history.call(endpoint, Request.cas(before.version(), "after")).outcome());
            View after = history.observe(endpoint);
            assertEquals("after", after.value());
            assertTrue(c.getLastApplied() < boundary, "the old snapshot is still in flight");
            transport.release();
            cluster.heartbeatUntil(a, () -> c.getSnapshotLastIndex() == boundary
                    && c.getLastApplied() == a.getLastLogIndex(), "the snapshot and both suffix entries arrive");
            assertEquals(change, c.getConfiguration().orElseThrow());
            assertEquals(after, readReplica(replica));
            await(c.stop());
            var store = new QraftStateStore();
            var restarted = node("c", new InMemoryTransportSimulatorFixture("c"), store);
            await(restarted.start());
            cluster.heartbeatUntil(a, () -> restarted.getLastApplied() == a.getLastLogIndex(),
                    "the restarted member catches up");
            assertEquals(change, restarted.getConfiguration().orElseThrow());
            try (var recovered = new HttpApiServer(0, restarted, store)) {
                await(recovered.start());
                assertEquals(after, readReplica(recovered));
            }
            assertEquals(after, history.observe(endpoint));
        }
        history.verify();
    }

    private View readReplica(HttpApiServer endpoint) throws Exception {
        var reply = http.send(HttpHistoryFixture.request(endpoint, "/v1/kv/history?stale").GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, reply.statusCode(), reply.body());
        var rows = new ObjectMapper().readTree(reply.body());
        assertEquals(1, rows.size());
        return HttpHistoryFixture.keyView(rows.required(0));
    }

    private void registerHost(HttpApiServer endpoint) throws Exception {
        var reply = put(endpoint, "/v1/catalog/register", "{\"node\":{\"address\":\"10.1.0.1\"}}");
        assertEquals(200, reply.statusCode(), reply.body());
    }

    private String createSession(HttpApiServer api, String name, String ttl) throws Exception {
        var reply = put(api, "/v1/session/create", """
                {"Node":"host-a","Name":"%s","TTL":"%s","LockDelay":"0s"}
                """.formatted(name, ttl));
        assertEquals(200, reply.statusCode(), reply.body());
        return new ObjectMapper().readTree(reply.body()).required("ID").asText();
    }

    private HttpResponse<String> put(HttpApiServer api, String path, String body) throws Exception {
        return http.send(HttpHistoryFixture.request(api, path).PUT(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /** Test transport fixture delaying data delivery without blocking a state-loop thread. */
    private static final class GateTransportFixture extends InMemoryTransportSimulatorFixture {
        private volatile long through;
        private volatile CompletableFuture<Void> appends;
        private volatile CompletableFuture<Void> arrived;
        private volatile boolean holdSnapshot;
        private final CompletableFuture<Void> snapshotSent = new CompletableFuture<>();
        private final CompletableFuture<Void> snapshot = new CompletableFuture<>();

        GateTransportFixture() { super("a"); }

        void holdThrough(long index) {
            through = index;
            arrived = new CompletableFuture<>();
            appends = new CompletableFuture<>();
        }

        void releaseAppends() {
            var pending = appends;
            appends = null;
            if (pending != null) pending.complete(null);
        }

        void release() {
            releaseAppends();
            holdSnapshot = false;
            snapshot.complete(null);
        }

        @Override public CompletableFuture<AppendEntriesResponse> sendAppendEntries(
                String peer, AppendEntriesRequest request) {
            var pending = appends;
            int count = request.getEntriesCount();
            if (pending == null || count == 0) return super.sendAppendEntries(peer, request);
            var response = pending.thenCompose(ignored -> super.sendAppendEntries(peer, request));
            if (request.getEntries(count - 1).getIndex() >= through) arrived.complete(null);
            return response;
        }

        @Override public CompletableFuture<InstallSnapshotResponse> sendInstallSnapshot(
                String peer, InstallSnapshotRequest request) {
            if (!holdSnapshot || !"c".equals(peer)) return super.sendInstallSnapshot(peer, request);
            snapshotSent.complete(null);
            return snapshot.thenCompose(ignored -> super.sendInstallSnapshot(peer, request));
        }
    }
}
