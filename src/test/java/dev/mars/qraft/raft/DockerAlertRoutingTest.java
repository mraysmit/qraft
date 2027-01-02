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
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.mars.qraft.common.tls.TlsMaterial;
import dev.mars.qraft.common.tls.TlsSettings;
import dev.mars.qraft.testing.fault.ExpectedDockerErrorsHelper;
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
import java.util.concurrent.TimeUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.net.ssl.SSLHandshakeException;

import static dev.mars.qraft.raft.DockerClusterApiHelper.send;
import static dev.mars.qraft.raft.DockerClusterApiHelper.status;
import static dev.mars.qraft.raft.DockerTlsTest.fixture;
import static dev.mars.qraft.raft.ReadinessClusterFixture.docker;
import static dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_PEER_NAME_UNRESOLVED;
import static dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_PEER_UNREACHABLE;
import static dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_SNAPSHOT_CHUNK_UNANSWERED;
import static dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_SNAPSHOT_TRANSFER_INTERRUPTED;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Drives Prometheus rules from independent observations of real Qraft failures and recovery.
 * Checks Alertmanager routing, duplicate suppression and resolution at private webhook endpoints.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2027-01-01
 * @version 1.0
 */
@Tag("docker")
@ExpectedDockerErrorsHelper({RAFT_PEER_NAME_UNRESOLVED, RAFT_PEER_UNREACHABLE,
        RAFT_SNAPSHOT_CHUNK_UNANSWERED, RAFT_SNAPSHOT_TRANSFER_INTERRUPTED})
@Timeout(value = 8, unit = TimeUnit.MINUTES)
class DockerAlertRoutingTest {
    private static final Logger LOG = LoggerFactory.getLogger(DockerAlertRoutingTest.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String KEY = "/v1/kv/alert";
    private String receiver;
    private int deliveries;
    private String fingerprint;

    @Test
    void faultsReachTheExpectedRouteAndResolveAfterRepair(@TempDir Path directory) throws Exception {
        try (var cluster = new ReadinessClusterFixture(directory)) {
            startMonitor(cluster, directory);
            for (String node : List.of("server1", "server2", "server3")) {
                cluster.add(node, "server", Files.readString(
                        Path.of("docker/config/three-node-acceptance", node + ".json")));
                cluster.start(node);
            }
            var servers = cluster.awaitCluster();
            lagAndQuorum(cluster, servers);
            servers = cluster.awaitCluster();
            String server = servers.get(DockerHealthApiHelper.leaderIndex(servers));
            String node = status(server).required("nodeId").asText();
            storage(server, node);
            expiry(server, node);
            tls(cluster);
            assertEquals(10, receipts().size(), "exactly one firing and one resolution per alert");
        }
    }

    private void startMonitor(ReadinessClusterFixture cluster, Path directory) throws Exception {
        cluster.addTool("receiver", "--publish", "127.0.0.1::8080", "--entrypoint", "java", "qraft-runtime:test",
                "-cp", "/tmp/fixture:/app/qraft.jar", AlertEndpointFixture.class.getName());
        Path classes = Files.createDirectory(directory.resolve("fixture"));
        String binary = AlertEndpointFixture.class.getName().replace('.', '/') + ".class";
        Files.createDirectories(classes.resolve(binary).getParent());
        Files.copy(Path.of("target/test-classes", binary), classes.resolve(binary));
        docker("cp", classes.toString(), cluster.name("receiver") + ":/tmp/");
        cluster.start("receiver");
        receiver = cluster.endpoint("receiver");
        await().atMost(Duration.ofSeconds(30)).until(() ->
                DockerHealthApiHelper.status(receiver + "/receipts") == 200);
        assertTrue(receipts().isEmpty());
        cluster.addTool("router", "--tmpfs=/alertmanager:rw,size=16m,uid=65534,gid=65534,mode=0700",
                "prom/alertmanager:v0.26.0@sha256:361db356b33041437517f1cd298462055580585f26555c317df1a3caf2868552",
                "--config.file=/tmp/alertmanager.yml",
                "--storage.path=/alertmanager", "--cluster.listen-address=");
        docker("cp", Path.of("src/test/resources/readiness/alertmanager.yml").toAbsolutePath().toString(),
                cluster.name("router") + ":/tmp/alertmanager.yml");
        cluster.start("router");
        await().atMost(Duration.ofSeconds(30)).until(() -> docker("logs", cluster.name("router"))
                .contains("Listening on"));
        cluster.addTool("monitor", "--tmpfs=/prometheus:rw,size=64m,uid=65534,gid=65534,mode=0700",
                "prom/prometheus:v2.49.1", "--config.file=/tmp/prometheus.yml", "--storage.tsdb.path=/prometheus",
                "--rules.alert.resend-delay=2s");
        for (String file : List.of("prometheus.yml", "rules.yml")) {
            docker("cp", Path.of("src/test/resources/readiness", file).toAbsolutePath().toString(),
                    cluster.name("monitor") + ":/tmp/" + file);
        }
        cluster.start("monitor");
    }

    private void lagAndQuorum(ReadinessClusterFixture cluster, List<String> servers) throws Exception {
        int index = DockerHealthApiHelper.leaderIndex(servers);
        String leader = servers.get(index);
        String node = status(leader).required("nodeId").asText();
        String first = "server" + ((index + 1) % 3 + 1);
        String second = "server" + ((index + 2) % 3 + 1);
        await().atMost(Duration.ofSeconds(30)).until(() -> lag(leader, first) == 0);
        sample("lag_entries", first, lag(leader, first));
        long start = System.nanoTime();
        docker("pause", cluster.name(first));
        try {
            for (int n = 0; n < 10; n++) write(leader, "lag-" + n);
            long lag = lag(leader, first);
            assertTrue(lag >= 8);
            sample("lag_entries", first, lag);
            delivered("Lag", "firing", first, start);
            // Hold the fault until Alertmanager has seen a resend. The history must still
            // contain one firing delivery followed by one resolution on the same receiver.
            await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofSeconds(1)).until(() ->
                    cluster.exec("router", "wget -qO- http://127.0.0.1:9093/metrics").lines()
                            .filter(line -> line.startsWith("alertmanager_alerts_received_total{")
                                    && line.contains("status=\"firing\"") && line.contains("version=\"v2\""))
                            .anyMatch(line -> Double.parseDouble(line.substring(line.lastIndexOf(' ') + 1)) >= 2));
        } finally {
            docker("unpause", cluster.name(first));
        }
        await().atMost(Duration.ofSeconds(60)).until(() -> lag(leader, first) == 0);
        sample("lag_entries", first, lag(leader, first));
        delivered("Lag", "resolved", first, System.nanoTime());

        assertTrue(DockerClusterApiHelper.ready(leader));
        sample("no_leader", node, noLeader(leader));
        long lost = System.nanoTime();
        docker("pause", cluster.name(first));
        try {
            docker("pause", cluster.name(second));
            try {
                await().atMost(Duration.ofSeconds(30)).until(() -> noLeader(leader) == 1);
                sample("no_leader", node, noLeader(leader));
                delivered("Quorum", "firing", node, lost);
            } finally {
                docker("unpause", cluster.name(second));
            }
        } finally {
            docker("unpause", cluster.name(first));
        }
        cluster.awaitCluster();
        sample("no_leader", node, noLeader(leader));
        delivered("Quorum", "resolved", node, System.nanoTime());
    }

    private static long noLeader(String server) throws Exception {
        var response = send(server + "/health/ready", "GET", null, Map.of());
        if (response.statusCode() == 200) return 0;
        assertEquals(503, response.statusCode());
        assertTrue(JSON.readTree(response.body()).required("conditions").toString().contains("\"no_leader\""));
        return 1;
    }

    private static long lag(String server, String node) throws Exception {
        JsonNode members = get(server + "/v1/operator/raft/members");
        assertEquals("leader", members.required("view").asText());
        for (var member : members.required("servers")) {
            if (node.equals(member.required("name").asText())) return member.required("lag").longValue();
        }
        throw new AssertionError("Missing voter " + node);
    }

    private void storage(String server, String node) throws Exception {
        long before = bytes(server);
        assertTrue(before > 0 && before < 65536);
        sample("storage_bytes", node, before);
        long start = System.nanoTime();
        write(server, "x".repeat(131072));
        sample("storage_bytes", node, bytes(server));
        delivered("Storage", "firing", node, start);
        for (int n = 0; n < 10; n++) write(server, "small-" + n);
        await().atMost(Duration.ofSeconds(30)).until(() -> bytes(server) < 65536);
        sample("storage_bytes", node, bytes(server));
        delivered("Storage", "resolved", node, System.nanoTime());
    }

    private static long bytes(String server) throws Exception {
        return status(server).required("storageBytes").longValue();
    }

    private static void write(String server, String value) throws Exception {
        var reply = send(server + KEY, "PUT", value, Map.of());
        assertEquals(200, reply.statusCode(), reply.body());
        assertEquals("true", reply.body());
    }

    private void expiry(String server, String node) throws Exception {
        assertEquals(200, send(server + "/v1/catalog/register", "PUT",
                "{\"node\":{\"address\":\"10.0.0.9\"}}", Map.of("X-Qraft-Node", "alarms")).statusCode());
        String session = lease(server);
        sample("session_present", node, get(session).size());
        long start = System.nanoTime();
        await().atMost(Duration.ofSeconds(60)).until(() -> get(session).isEmpty());
        sample("session_present", node, get(session).size());
        delivered("Expiry", "firing", node, start);
        sample("session_present", node, get(lease(server)).size());
        delivered("Expiry", "resolved", node, System.nanoTime());
    }

    private static String lease(String server) throws Exception {
        var response = send(server + "/v1/session/create", "PUT",
                "{\"Node\":\"alarms\",\"TTL\":\"10s\"}", Map.of());
        assertEquals(200, response.statusCode(), response.body());
        String url = server + "/v1/session/info/" + JSON.readTree(response.body()).required("ID").asText();
        assertEquals(1, get(url).size());
        return url;
    }

    private void tls(ReadinessClusterFixture cluster) throws Exception {
        var config = JSON.readTree(Path.of("docker/config/single/server.json").toFile());
        var tls = ((ObjectNode) config.required("server")).putObject("tls");
        tls.put("caFile", "/app/ca.pem").put("certFile", "/app/server.pem").put("keyFile", "/app/server.key");
        tls.putObject("https").put("enabled", true);
        cluster.add("secure", "server", config.toString());
        for (String file : List.of("ca.pem", "server.pem", "server.key")) {
            docker("cp", fixture(file).toString(), cluster.name("secure") + ":/app/" + file);
        }
        cluster.start("secure");
        String endpoint = cluster.endpoint("secure").replace("http://", "https://");
        var request = HttpRequest.newBuilder(URI.create(endpoint + "/health/live"))
                .timeout(Duration.ofSeconds(10)).build();
        await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(500)).until(() ->
                docker("logs", cluster.name("secure")).contains("Qraft server started successfully"));
        try (var trusted = client("ca.pem"); var wrongRoot = client("other-ca.pem"); var renewed = client("ca.pem")) {
            assertEquals(200, trusted.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
            sample("tls_success", "secure", 1);
            long start = System.nanoTime();
            assertThrows(SSLHandshakeException.class, () ->
                    wrongRoot.send(request, HttpResponse.BodyHandlers.discarding()));
            sample("tls_success", "secure", 0);
            delivered("TLS", "firing", "secure", start);
            assertEquals(200, renewed.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
            sample("tls_success", "secure", 1);
            delivered("TLS", "resolved", "secure", System.nanoTime());
        }
    }

    private static HttpClient client(String trust) {
        var material = TlsMaterial.load(new TlsSettings("test.tls", fixture(trust),
                Optional.of(fixture("client.pem")), Optional.of(fixture("client.key")), List.of("TLSv1.3", "TLSv1.2")));
        return HttpClient.newBuilder().sslContext(material.clientContext())
                .sslParameters(material.clientParameters(true)).connectTimeout(Duration.ofSeconds(10)).build();
    }

    private void sample(String metric, String node, long value) throws Exception {
        String line = "qraft_probe_" + metric + "{node=\"" + node + "\"} " + value + "\n";
        var response = send(receiver + "/metrics", "PUT", line, Map.of());
        assertEquals(200, response.statusCode());
        assertEquals(line, response.body());
    }

    private void delivered(String alert, String state, String node, long start) throws Exception {
        String route = alert.equals("TLS") ? "security" : "operations";
        await().atMost(Duration.ofSeconds(45)).until(() -> receipts().size() > deliveries);
        var history = receipts();
        assertTrue(history.isArray(), "each webhook delivery must retain its destination and payload in order");
        assertEquals(deliveries + 1, history.size(), "unexpected or duplicate webhook");
        var record = history.required(deliveries++);
        assertEquals("/notify/" + route, record.required("path").asText());
        var message = record.required("payload");
        assertEquals(route, message.required("receiver").asText());
        assertEquals(state, message.required("status").asText());
        assertEquals(1, message.required("alerts").size());
        var notification = message.required("alerts").required(0);
        assertEquals(state, notification.required("status").asText());
        var labels = notification.required("labels");
        assertEquals(alert, labels.required("alertname").asText());
        assertEquals(route, labels.required("route").asText());
        assertEquals(node, labels.required("node").asText());
        String summary = notification.required("annotations").required("summary").asText();
        assertTrue(summary.endsWith(" on " + node), summary);
        String id = notification.required("fingerprint").asText();
        assertTrue(id.matches("[0-9a-f]{16}"), id);
        if ("firing".equals(state)) fingerprint = id;
        else assertEquals(fingerprint, id, "resolution must refer to the firing alert");
        LOG.info("Notification {} {} route={} node={} elapsedMs={}", alert, state, route, node,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
    }

    private JsonNode receipts() throws Exception {
        return get(receiver + "/receipts");
    }

    private static JsonNode get(String url) throws Exception {
        var response = send(url, "GET", null, Map.of());
        assertEquals(200, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }
}
