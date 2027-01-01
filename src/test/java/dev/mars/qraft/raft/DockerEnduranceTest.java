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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import static dev.mars.qraft.raft.DockerClusterApiHelper.status;
import static dev.mars.qraft.raft.ReadinessClusterFixture.docker;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises the endurance driver on disposable voters. The multi-day option uses an explicitly
 * labelled external test deployment so its logs and storage are managed outside the test JVM.
 * Each window retains a bounded number of samples and verifies receipts on all replicas.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2027-01-01
 * @version 1.0
 */
@Tag("docker")
class DockerEnduranceTest {
    private static final Logger LOG = LoggerFactory.getLogger(DockerEnduranceTest.class);

    @Test
    @Timeout(value = 8, unit = TimeUnit.DAYS)
    void repeatedWindowsKeepTheLastAcknowledgementOnAllVoters(@TempDir Path directory) throws Exception {
        String external = System.getProperty("qraft.soak.containers");
        if (external == null) {
            assertTrue(System.getProperty("qraft.soak.seconds") == null, "long runs require dedicated containers");
            try (var cluster = new ReadinessClusterFixture(directory)) {
                var names = new ArrayList<String>();
                for (String node : List.of("server1", "server2", "server3")) {
                    cluster.add(node, "server", Files.readString(
                            Path.of("docker/config/three-node-acceptance", node + ".json")));
                    cluster.start(node);
                    names.add(cluster.name(node));
                }
                exercise(names, cluster.awaitCluster(), Duration.ZERO, 4);
            }
            return;
        }

        List<String> names = List.of(external.split(",", -1));
        assertEquals(3, names.stream().distinct().count());
        assertEquals(3, names.size());
        long seconds = Long.parseLong(System.getProperty("qraft.soak.seconds"));
        assertTrue(seconds > 0 && seconds <= Duration.ofDays(7).toSeconds());
        int workers = Integer.parseInt(System.getProperty("qraft.soak.workers", "4"));
        assertTrue(workers > 0 && workers <= 32);
        var servers = new ArrayList<String>();
        for (String name : names) {
            assertTrue(name.matches("[a-zA-Z0-9][a-zA-Z0-9_.-]*"));
            String label = docker("inspect", "--format", "{{.Config.Labels.qraftsoak}}", name);
            assertEquals("disposable", label, "refuse to write to an unmarked deployment");
            String port = docker("port", name, "8080/tcp");
            assertTrue(port.matches("127[.]0[.]0[.]1:[0-9]+"));
            servers.add("http://" + port);
        }
        exercise(names, servers, Duration.ofSeconds(seconds), workers);
    }

    private static void exercise(List<String> names, List<String> servers, Duration duration, int workers)
            throws Exception {
        assertTrue(DockerHealthApiHelper.leaderAgreed(servers));
        var voters = DockerClusterApiHelper.configuration(servers.getFirst());
        assertEquals(3, voters.size());
        var identities = new HashSet<String>();
        String candidate = ReadinessClusterFixture.digest(Path.of("target/qraft.jar"));
        for (int i = 0; i < servers.size(); i++) {
            String server = servers.get(i);
            assertEquals(candidate + "  /app/qraft.jar", docker("exec", names.get(i), "sha256sum", "/app/qraft.jar"));
            assertEquals(voters, DockerClusterApiHelper.configuration(server));
            identities.add(status(server).required("serverId").asText());
        }
        assertEquals(voters.keySet(), identities);
        assertTrue(voters.values().stream().allMatch(Boolean::booleanValue));
        LOG.info("Endurance package={} voters={} workers={}", candidate, identities, workers);
        String primary = servers.get(DockerHealthApiHelper.leaderIndex(servers));
        var clients = new ArrayList<DockerCapacityTest.WorkloadHelper>();
        String prefix = "soak-" + UUID.randomUUID();
        for (int n = 0; n < workers; n++) {
            clients.add(new DockerCapacityTest.WorkloadHelper(primary, prefix + "-" + n));
        }
        long start = System.nanoTime();
        sample(names, servers, 0);
        long first = status(primary).required("snapshotLastIndex").longValue();
        int window = 0;
        try (var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            do {
                window++;
                int cycles = duration.isZero() ? 32 : 512;
                int width = duration.isZero() ? 1 << (window - 1) : workers;
                long before = System.nanoTime();
                var futures = new ArrayList<java.util.concurrent.Future<Integer>>();
                for (int n = 0; n < width; n++) {
                    var client = clients.get(n);
                    String phase = "window-" + window + "-worker-" + n;
                    futures.add(tasks.submit(() -> client.measure(phase, cycles)));
                }
                int requests = 0;
                for (var future : futures) requests += future.get(3, TimeUnit.MINUTES);
                double seconds = (System.nanoTime() - before) / 1e9;
                LOG.info("Endurance window={} workers={} cycles={} requests={} requestsPerSecond={}", window,
                        width, cycles * width, requests, requests / seconds);
                for (var client : clients) for (String server : servers) client.checkLocal(server);
                sample(names, servers, window);
            } while (duration.isZero() ? window < 3 : System.nanoTime() - start < duration.toNanos());
        }
        assertTrue(status(primary).required("snapshotLastIndex").longValue() > first, "no snapshot progress");
    }

    private static void sample(List<String> names, List<String> servers, int window) throws Exception {
        for (int i = 0; i < names.size(); i++) {
            JsonNode state = status(servers.get(i));
            assertFalse(state.required("fenced").booleanValue());
            assertTrue(DockerClusterApiHelper.ready(servers.get(i)));
            String resources = docker("exec", names.get(i), "sh", "-ec", """
                    echo threads=$(ls /proc/1/task | wc -l) descriptors=$(ls /proc/1/fd | wc -l)
                    wc -c /app/data/raft.log
                    if test -f /app/data/snapshot.dat; then wc -c /app/data/snapshot.dat; fi
                    jstat -gc 1
                    """);
            assertTrue(resources.contains("EU") && resources.contains("OU"), resources);
            LOG.info("Endurance sample window={} server={} state={} resources={}", window, names.get(i),
                    state, resources);
        }
    }
}
