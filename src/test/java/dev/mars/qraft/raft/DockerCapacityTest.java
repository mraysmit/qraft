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
import dev.mars.qraft.testing.fault.ExpectedDockerErrorsHelper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.List;
import java.util.Map;

import static dev.mars.qraft.raft.DockerClusterApiHelper.send;
import static dev.mars.qraft.raft.DockerClusterApiHelper.status;
import static dev.mars.qraft.raft.ReadinessClusterFixture.docker;
import static dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_PEER_NAME_UNRESOLVED;
import static dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_PEER_UNREACHABLE;
import static dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_SNAPSHOT_CHUNK_UNANSWERED;
import static dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_SNAPSHOT_TRANSFER_INTERRUPTED;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Measures a closed-loop HTTP workload on real voters. The read, watch and renewal must
 * agree with the write receipt. A frozen replica must cross a new snapshot boundary.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2027-01-01
 * @version 1.0
 */
@Tag("docker")
@ExpectedDockerErrorsHelper({RAFT_PEER_NAME_UNRESOLVED, RAFT_PEER_UNREACHABLE,
        RAFT_SNAPSHOT_CHUNK_UNANSWERED, RAFT_SNAPSHOT_TRANSFER_INTERRUPTED})
class DockerCapacityTest {
    private static final Logger LOG = LoggerFactory.getLogger(DockerCapacityTest.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    @Timeout(value = 8, unit = TimeUnit.MINUTES)
    void acknowledgedValuesSurviveLoadCompactionAndFollowerCatchUp(@TempDir Path directory) throws Exception {
        try (var cluster = new ReadinessClusterFixture(directory)) {
            for (String node : List.of("server1", "server2", "server3")) {
                cluster.add(node, "server", Files.readString(
                        Path.of("docker/config/three-node-acceptance", node + ".json")));
                cluster.start(node);
            }
            List<String> servers = cluster.awaitCluster();
            int leader = DockerHealthApiHelper.leaderIndex(servers);
            String primary = servers.get(leader);
            int behind = (leader + 1) % servers.size();
            String follower = "server" + (behind + 1);
            var workload = new WorkloadHelper(primary, "measurement");
            workload.measure("warmup", 16);
            workload.measure("baseline", 100);
            long committed = status(primary).required("commitIndex").longValue();
            long previous = status(servers.get(behind)).required("lastApplied").longValue();
            docker("pause", cluster.name(follower));
            long boundary;
            try {
                workload.measure("majority", 100);
                long receipt = workload.index;
                await().atMost(Duration.ofSeconds(30)).until(() ->
                        status(primary).required("snapshotLastIndex").longValue() > committed);
                boundary = status(primary).required("snapshotLastIndex").longValue();
                LOG.info("Paused {} at applied={}, last receipt={}, leader snapshot={}",
                        follower, previous, receipt, boundary);
            } finally {
                docker("unpause", cluster.name(follower));
            }
            workload.measure("rejoin", 100);
            for (String server : servers) {
                await().atMost(Duration.ofSeconds(60)).until(() ->
                        DockerHealthApiHelper.snapshotLastIndex(server) >= boundary);
                workload.checkLocal(server);
            }
            assertTrue(DockerHealthApiHelper.leaderAgreed(servers));
            LOG.info("Capacity recovery verified at {} on {} voters", workload.index, servers.size());
        }
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    void activeWorkloadOutlivesTheIdleNodesSession(@TempDir Path directory) throws Exception {
        try (var cluster = new ReadinessClusterFixture(directory)) {
            var config = JSON.readTree(Path.of("docker/config/single/server.json").toFile());
            ((com.fasterxml.jackson.databind.node.ObjectNode) config.required("server"))
                    .putObject("health").put("nodeTtlMs", 8000).put("expiryIntervalMs", 100);
            cluster.add("server", "server", config.toString());
            String server = cluster.startSingleServer();
            var active = new WorkloadHelper(server, "active-worker");
            var idle = new WorkloadHelper(server, "idle-worker");
            String lookup = server + "/v1/session/info/";
            assertEquals(1, JSON.readTree(request(lookup + idle.session, "GET", null).body()).size());
            // The later registration is an independent clock for node expiry. Its lease is
            // also five minutes, so a missing session proves the node timeout was reached.
            int window = 0;
            do {
                active.measure("expiry-" + ++window, 16);
            } while (!JSON.readTree(request(lookup + idle.session, "GET", null).body()).isEmpty());
            active.measure("after-expiry", 1);
            assertEquals(active.session, JSON.readTree(request(lookup + active.session, "GET", null).body())
                    .required(0).required("ID").asText());
        }
    }

    /** Test helper retaining one last receipt and a bounded latency sample per operation. */
    static final class WorkloadHelper {
        private static final long HEARTBEAT_NANOS = Duration.ofSeconds(2).toNanos();
        private final String primary;
        private final String node;
        private long lastHeartbeat;
        private long sequence;
        private final String session;
        private final String key;
        private String value = "seed";
        private long index;

        WorkloadHelper(String primary, String name) throws Exception {
            this.primary = primary;
            node = name;
            lastHeartbeat = System.nanoTime();
            key = "/v1/kv/" + name;
            var registration = send(primary + "/v1/catalog/register", "PUT",
                    "{\"node\":{\"address\":\"10.0.0.9\"}}", Map.of("X-Qraft-Node", name));
            assertEquals(200, registration.statusCode(), registration.body());
            session = JSON.readTree(request(primary + "/v1/session/create", "PUT",
                    "{\"Node\":\"" + name + "\",\"TTL\":\"5m\"}").body()).required("ID").asText();
            assertFalse(session.isBlank(), "the server must return a session ID");
            assertEquals("true", request(primary + key + "?cas=0", "PUT", "seed").body());
            index = index(request(primary + key + "?raw&consistent", "GET", null));
        }

        void checkLocal(String server) {
            await().atMost(Duration.ofSeconds(60)).until(() ->
                    value.equals(request(server + key + "?raw&stale", "GET", null).body()));
        }

        int measure(String phase, int cycles) throws Exception {
            var writes = new ArrayList<Long>();
            var reads = new ArrayList<Long>();
            var watches = new ArrayList<Long>();
            var renewals = new ArrayList<Long>();
            long before = System.nanoTime();
            try (var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int cycle = 0; cycle < cycles; cycle++) {
                    heartbeatIfDue();
                    String next = phase + "-" + cycle;
                    long since = index;
                    var watch = tasks.submit(() -> watch(watches, since, next));
                    var renewal = tasks.submit(() -> renew(renewals));
                    assertEquals("true", time(writes, primary + key, "PUT", next).body());
                    var read = time(reads, primary + key + "?raw&consistent", "GET", null);
                    assertEquals(next, read.body());
                    long observed = watch.get(15, TimeUnit.SECONDS);
                    assertTrue(index(read) > since);
                    index = Math.max(index(read), observed);
                    assertEquals(session, renewal.get(15, TimeUnit.SECONDS));
                    value = next;
                }
            }
            double seconds = (System.nanoTime() - before) / 1e9;
            int requests = cycles * 3 + watches.size();
            LOG.info("Capacity {} requests={} seconds={} requestsPerSecond={} {}", phase, requests,
                    seconds, requests / seconds, status(primary));
            report(phase, "write", writes);
            report(phase, "read", reads);
            report(phase, "watch", watches);
            report(phase, "renew", renewals);
            return requests;
        }

        // The session TTL and the catalog node TTL are independent. Keep the original
        // registration alive across windows. A failed heartbeat must fail the exercise.
        private void heartbeatIfDue() throws Exception {
            long now = System.nanoTime();
            if (now - lastHeartbeat < HEARTBEAT_NANOS) return;
            var response = send(primary + "/v1/catalog/node/heartbeat", "PUT",
                    JSON.writeValueAsString(Map.of("sequenceNumber", ++sequence)), Map.of("X-Qraft-Node", node));
            assertEquals(200, response.statusCode(), response.body());
            assertTrue(JSON.readTree(response.body()).required("accepted").asBoolean(), response.body());
            lastHeartbeat = now;
        }

        // The index belongs to the entire KV store. A different writer can wake this watch
        // before our own write. Check every intermediate value and advance the cursor.
        private long watch(List<Long> samples, long cursor, String next) throws Exception {
            long started = System.nanoTime();
            while (System.nanoTime() - started < TimeUnit.SECONDS.toNanos(10)) {
                var observed = time(samples, primary + key + "?raw&consistent&index=" + cursor + "&wait=3s",
                        "GET", null);
                long now = index(observed);
                assertTrue(now > cursor, "watch did not advance");
                if (next.equals(observed.body())) return now;
                assertEquals(value, observed.body(), "only the preceding receipt can precede this write");
                cursor = now;
            }
            throw new AssertionError("Watch did not see " + next);
        }

        private String renew(List<Long> samples) throws Exception {
            var reply = time(samples, primary + "/v1/session/renew/" + session, "PUT", null);
            return JSON.readTree(reply.body()).required(0).required("ID").asText();
        }

        private static long index(HttpResponse<String> reply) {
            return reply.headers().firstValueAsLong("X-Qraft-Index").orElseThrow();
        }

        private static HttpResponse<String> time(List<Long> samples, String uri, String method, String body)
                throws Exception {
            long start = System.nanoTime();
            var response = request(uri, method, body);
            samples.add(System.nanoTime() - start);
            return response;
        }

        private static void report(String phase, String operation, List<Long> samples) {
            samples.sort(Long::compare);
            int count = samples.size();
            LOG.info("Capacity {} {} count={} p50us={} p95us={} p99us={}", phase, operation, count,
                    samples.get((count - 1) / 2) / 1000, samples.get((95 * count - 1) / 100) / 1000,
                    samples.get((99 * count - 1) / 100) / 1000);
        }
    }

    private static HttpResponse<String> request(String uri, String method, String body) throws Exception {
        var response = send(uri, method, body, Map.of());
        assertEquals(200, response.statusCode(), () -> uri + " " + response.body());
        return response;
    }
}
