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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;
import java.util.Map;

import static dev.mars.qraft.raft.DockerClusterApiHelper.send;
import static dev.mars.qraft.raft.DockerClusterApiHelper.status;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises admission at the configured WAL limit under bounded CPU, memory and descriptor
 * budgets.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2027-01-01
 * @version 1.0
 */
@Tag("docker")
@Timeout(value = 4, unit = TimeUnit.MINUTES)
class DockerResourceLimitsTest {
    private static final Logger LOG = LoggerFactory.getLogger(DockerResourceLimitsTest.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String KEY = "/v1/kv/pressure";

    @Test
    void aConstrainedServerReturnsToNormalAfterConnectionAndMemoryPressure(@TempDir Path directory)
            throws Exception {
        try (var cluster = new ReadinessClusterFixture(directory)) {
            cluster.add("server", "server", Files.readString(Path.of("docker/config/single/server.json")),
                    "--cpus=0.5", "--memory=640m", "--ulimit=nofile=128:128",
                    "--tmpfs=/pressure:rw,size=192m,uid=1001,gid=1001,mode=0700");
            String server = cluster.startSingleServer();
            int idle = descriptors(cluster);
            var clients = new ArrayList<HttpClient>();
            try {
                // Only touch the private tmpfs. Its pages are charged to this container's memory limit.
                String occupied = cluster.exec("server", """
                        grep -q ' /pressure tmpfs ' /proc/mounts
                        dd if=/dev/zero of=/pressure/reserved bs=1048576 count=192 2>&1
                        wc -c < /pressure/reserved
                        """);
                assertEquals(192 * 1024 * 1024, Integer.parseInt(occupied.lines().toList().getLast().strip()));
                HttpRequest probe = HttpRequest.newBuilder(URI.create(server + "/health/live"))
                        .timeout(Duration.ofSeconds(10)).build();
                for (int n = 0; n < 32; n++) {
                    var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
                    clients.add(client);
                    assertEquals(200, client.send(probe, HttpResponse.BodyHandlers.discarding()).statusCode());
                }
                int loaded = descriptors(cluster);
                assertTrue(loaded >= idle + 24, "expected live keep-alive connections at the server");
                assertEquals("true", send(server + KEY, "PUT", "under-pressure", Map.of()).body());
                assertTrue(DockerClusterApiHelper.ready(server));
                LOG.info("Resource pressure descriptors idle={} loaded={} limits and usage={}", idle, loaded,
                        cluster.exec("server", "cat /sys/fs/cgroup/cpu.max /sys/fs/cgroup/cpu.stat "
                                + "/sys/fs/cgroup/memory.max /sys/fs/cgroup/memory.current; ulimit -n"));
            } finally {
                clients.forEach(HttpClient::close);
                cluster.exec("server", ": > /pressure/reserved");
            }
            await().atMost(Duration.ofSeconds(30)).until(() -> descriptors(cluster) <= idle + 4);
            assertEquals("under-pressure", send(server + KEY + "?raw&consistent", "GET", null, Map.of()).body());
            assertEquals("true", send(server + KEY, "PUT", "normal", Map.of()).body());
            assertEquals("normal", send(server + KEY + "?raw&consistent", "GET", null, Map.of()).body());
        }
    }

    private static int descriptors(ReadinessClusterFixture cluster) throws Exception {
        return Integer.parseInt(cluster.exec("server", "ls /proc/1/fd | wc -l"));
    }

    @Test
    void aFullLogRefusesNewWorkThenCompactsAndReopensDurably(@TempDir Path directory) throws Exception {
        try (var cluster = new ReadinessClusterFixture(directory)) {
            var config = JSON.readTree(Files.readString(Path.of("docker/config/single/server.json")));
            var raft = (com.fasterxml.jackson.databind.node.ObjectNode) config.at("/server/raft");
            raft.put("logHardLimit", 16);
            raft.withObject("snapshot").put("threshold", 10).put("checkIntervalMs", 5000);
            cluster.add("server", "server", config.toString(), "--cpus=1", "--memory=640m", "--ulimit=nofile=256:256");
            String server = cluster.startSingleServer();
            assertEquals("100000 100000\n671088640\n256", cluster.exec("server",
                    "cat /sys/fs/cgroup/cpu.max /sys/fs/cgroup/memory.max; ulimit -n").replace("\r", ""));
            String receipt = null;
            boolean refused = false;
            for (int n = 0; n < 64; n++) {
                String value = "item-" + n;
                var reply = send(server + KEY, "PUT", value, Map.of());
                if (reply.statusCode() == 503) {
                    var refusal = JSON.readTree(reply.body());
                    assertEquals("leader_unavailable", refusal.required("code").asText());
                    assertTrue(refusal.required("retryable").booleanValue());
                    assertTrue(refusal.required("message").asText().contains("Raft log at capacity"), reply.body());
                    LOG.info("WAL pressure after {} accepted writes: {}", n, reply.body());
                    refused = true;
                    break;
                }
                assertEquals(200, reply.statusCode(), reply.body());
                assertEquals("true", reply.body());
                receipt = value;
            }
            assertTrue(refused && receipt != null, "must reach admission limit after a receipt");
            assertEquals(receipt, send(server + KEY + "?raw&consistent", "GET", null, Map.of()).body());
            assertTrue(DockerClusterApiHelper.ready(server));
            long fullIndex = status(server).required("commitIndex").longValue();
            await().atMost(Duration.ofSeconds(30)).until(() ->
                    DockerHealthApiHelper.snapshotLastIndex(server) >= fullIndex);
            assertEquals("true", send(server + KEY, "PUT", "after-compaction", Map.of()).body());
            cluster.stop("server");
            String restarted = cluster.startSingleServer();
            assertEquals("after-compaction", send(restarted + KEY + "?raw&consistent", "GET", null, Map.of()).body());
            LOG.info("WAL pressure recovery {}", status(restarted));
        }
    }
}
