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
import dev.mars.qraft.testing.fault.ExpectedDockerErrorsHelper;
import dev.mars.qraft.testing.fault.IntentionalErrorFixture;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.List;
import java.util.Map;

import static dev.mars.qraft.raft.DockerClusterApiHelper.send;
import static dev.mars.qraft.raft.DockerClusterApiHelper.status;
import static dev.mars.qraft.raft.ReadinessClusterFixture.digest;
import static dev.mars.qraft.raft.ReadinessClusterFixture.docker;
import static dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_PEER_NAME_UNRESOLVED;
import static dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_PEER_UNREACHABLE;
import static dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_SNAPSHOT_CHUNK_UNANSWERED;
import static dev.mars.qraft.testing.fault.IntentionalErrorFixture.RAFT_SNAPSHOT_TRANSFER_INTERRUPTED;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Rehearses a rolling install on three persistent voters. A caller may supply a trusted,
 * digest-pinned pre-precision package for a coordinated upgrade and a refused downgrade.
 * The candidate then rolls a snapshot policy change and checks both shutdown orders.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2027-01-01
 * @version 1.0
 */
@Tag("docker")
@ExpectedDockerErrorsHelper({RAFT_PEER_NAME_UNRESOLVED, RAFT_PEER_UNREACHABLE,
        RAFT_SNAPSHOT_CHUNK_UNANSWERED, RAFT_SNAPSHOT_TRANSFER_INTERRUPTED,
        IntentionalErrorFixture.RAFT_RECOVERY_UNKNOWN_COMMAND, IntentionalErrorFixture.SERVER_UNKNOWN_LOCK_TIME})
@Timeout(value = 10, unit = TimeUnit.MINUTES)
class DockerRollingDeploymentTest {
    private static final Logger LOG = LoggerFactory.getLogger(DockerRollingDeploymentTest.class);
    private static final List<String> NODES = List.of("server1", "server2", "server3");
    private static final String KEY = "/v1/kv/upgrade";
    private static final Path CANDIDATE = Path.of("target/qraft.jar");

    @Test
    void rollVotersPreservingIdentityStorageAndTheClient(@TempDir Path directory) throws Exception {
        Path previous = previousPackage();
        try (var cluster = new ReadinessClusterFixture(directory)) {
            for (String node : NODES) {
                cluster.add(node, "server", Files.readString(
                        Path.of("docker/config/three-node-acceptance", node + ".json")));
                if (previous != null) install(cluster, node, previous);
                cluster.start(node);
            }
            var servers = cluster.awaitCluster();
            String initialDigest = digest(previous == null ? CANDIDATE : previous);
            for (String node : NODES) {
                assertEquals(initialDigest + "  /app/qraft.jar", cluster.exec(node, "sha256sum /app/qraft.jar"));
            }
            var voters = DockerClusterApiHelper.configuration(servers.getFirst());
            assertEquals(3, voters.size());
            assertTrue(voters.values().stream().allMatch(Boolean::booleanValue));
            var clientConfig = new ObjectMapper().readTree(Path.of("docker/config/client-acceptance/client.json").toFile());
            // Leave a full observation window after expiry before automatic removal.
            ((com.fasterxml.jackson.databind.node.ObjectNode) clientConfig.at("/catalog/services/0/checks/0"))
                    .put("deregisterAfterMs", 20000);
            cluster.add("client", "client", clientConfig.toString());
            if (previous != null) install(cluster, "client", previous);
            cluster.start("client");
            awaitClient(servers);
            for (int i = 0; i < 8; i++) write(servers, "before-" + i);
            DockerHealthApiHelper.awaitFirstSnapshotOnEveryServer(servers);
            String receipt = "before-7";
            replicated(servers, receipt);
            if (previous != null) {
                servers = coordinatedUpgrade(cluster, directory, voters, servers, receipt, previous);
            }
            for (String node : NODES) {
                servers = replace(cluster, directory, servers, voters, node, receipt);
                receipt = "after-" + node;
                write(servers, receipt);
                replicated(servers, receipt);
            }
            awaitClient(servers);
            cluster.stop("client");
            assertFalse(docker("logs", cluster.name("client")).contains("Client shutdown incomplete"));
            awaitRemoval(servers);
            install(cluster, "client", CANDIDATE);
            cluster.start("client");
            awaitClient(servers);

            // Deliberately leave no servers for the second shutdown. Check the actual expiry after restart.
            docker("stop", "--timeout", "45", cluster.name("server1"), cluster.name("server2"), cluster.name("server3"));
            cluster.stop("client");
            String clientLog = docker("logs", cluster.name("client"));
            // A pending heartbeat can consume the deadline before all deregistrations are attempted.
            // The observable guarantee is an incomplete departure followed by expiry on the restored voters.
            var warnings = clientLog.lines().filter(line -> line.contains("Client shutdown incomplete")).toList();
            assertEquals(1, warnings.size());
            assertTrue(warnings.getFirst().contains("automatic expiry may be required"));
            for (String node : NODES) cluster.start(node);
            var restarted = cluster.awaitCluster();
            await().atMost(Duration.ofSeconds(60)).until(() ->
                    restarted.stream().allMatch(DockerHealthApiHelper::anyCheckExpired));
            awaitRemoval(restarted);
            replicated(restarted, receipt);
            cluster.start("client");
            awaitClient(restarted);
            cluster.stop("client");
            awaitRemoval(restarted);
            LOG.info("Rolling deployment restored {} voters and verified both client shutdown orders", voters.size());
        }
    }

    private static Path previousPackage() throws Exception {
        String input = System.getProperty("qraft.previousJar");
        String digest = System.getProperty("qraft.previousSha256");
        if (input == null && digest == null) {
            LOG.info("Candidate-only restart rehearsal, no previous package supplied");
            return null;
        }
        assertTrue(input != null && digest != null, "supply both previousJar and previousSha256");
        Path path = Path.of(input);
        assertEquals(digest, digest(path));
        assertFalse(digest.equals(digest(CANDIDATE)), "the previous package must be different");
        try (var archive = new java.util.jar.JarFile(path.toFile())) {
            assertTrue(archive.getEntry("dev/mars/qraft/raft/grpc/PreciseLockTimeProto.class") == null,
                    "this drill needs a pre-precision Qraft build");
        }
        LOG.info("Coordinated upgrade previous={} candidate={}", digest, digest(CANDIDATE));
        return path;
    }

    private static void install(ReadinessClusterFixture cluster, String node, Path jar) throws Exception {
        docker("cp", jar.toAbsolutePath().toString(), cluster.name(node) + ":/app/qraft.jar");
    }

    private static List<String> coordinatedUpgrade(ReadinessClusterFixture cluster, Path directory,
                                                    Map<String, Boolean> voters, List<String> servers,
                                                    String receipt, Path previous) throws Exception {
        cluster.stop("client");
        awaitRemoval(servers);
        docker("stop", "--timeout", "45", cluster.name("server1"), cluster.name("server2"), cluster.name("server3"));
        for (String node : NODES) {
            backup(cluster, node, directory);
            install(cluster, node, CANDIDATE);
            // Keep the first new registration in the WAL for the downgrade rehearsal.
            configure(cluster, node, directory, false);
        }
        for (String node : NODES) cluster.start(node);
        var live = cluster.awaitCluster();
        replicated(live, receipt);
        for (String server : live) assertEquals(voters, DockerClusterApiHelper.configuration(server));
        // Exercise an older HTTP client against the newer servers before upgrading the client.
        cluster.start("client");
        awaitClient(live);
        String id = status(live.getFirst()).required("serverId").asText();
        cluster.stop("client");
        awaitRemoval(live);
        long applied = status(live.get(DockerHealthApiHelper.leaderIndex(live))).required("lastApplied").asLong();
        String probe = live.getFirst();
        await().atMost(Duration.ofSeconds(30)).until(() -> status(probe).required("lastApplied").asLong() >= applied);
        // A fenced voter can still receive RPCs. Take every peer offline before reopening its WAL.
        docker("stop", "--timeout", "45", cluster.name("server1"), cluster.name("server2"), cluster.name("server3"));
        for (String other : List.of("server2", "server3", "client")) {
            assertEquals("false", docker("inspect", "--format", "{{.State.Running}}", cluster.name(other)),
                    "Downgrade probe must be isolated from " + other);
        }
        install(cluster, "server1", previous);
        cluster.start("server1");
        String old = cluster.endpoint("server1");
        await().atMost(Duration.ofSeconds(60)).until(() ->
                "true".equals(DockerClusterApiHelper.statusOrNull(old, "fenced")));
        assertEquals(503, send(old + "/health/ready", "GET", null, Map.of()).statusCode());
        assertTrue(status(old).required("fenceReason").asText().contains("field 11 of RaftCommandMessage"));
        LOG.info("Refused downgrade of {} at the precise lock time command", id);
        cluster.stop("server1");
        install(cluster, "server1", CANDIDATE);
        for (String node : NODES) cluster.start(node);
        live = cluster.awaitCluster();
        assertEquals(id, status(live.getFirst()).required("serverId").asText());
        for (String server : live) assertEquals(voters, DockerClusterApiHelper.configuration(server));
        replicated(live, receipt);
        cluster.start("client");
        awaitClient(live);
        return live;
    }

    private static void configure(ReadinessClusterFixture cluster, String node, Path directory, boolean enabled)
            throws Exception {
        var config = new ObjectMapper().readTree(Path.of("docker/config/three-node-acceptance", node + ".json").toFile());
        var snapshot = (com.fasterxml.jackson.databind.node.ObjectNode) config.at("/server/raft/snapshot");
        snapshot.put("enabled", enabled).put("threshold", 8);
        Path file = Files.writeString(directory.resolve(node + "-settings.json"), config.toString());
        docker("cp", file.toString(), cluster.name(node) + ":/app/check.json");
    }

    private static void backup(ReadinessClusterFixture cluster, String node, Path directory) throws Exception {
        Path backup = Files.createTempDirectory(directory, "offline-");
        docker("cp", cluster.name(node) + ":/app/data/.", backup.toString());
        for (String file : List.of("server-id", "meta.dat", "raft.log", "snapshot.dat")) {
            assertTrue(Files.size(backup.resolve(file)) > 0, file);
        }
    }

    private static List<String> replace(ReadinessClusterFixture cluster, Path directory, List<String> servers,
                                        Map<String, Boolean> voters, String node, String receipt)
            throws Exception {
        int index = NODES.indexOf(node);
        String id = status(servers.get(index)).required("serverId").asText();
        assertEquals(Boolean.TRUE, voters.get(id));
        String marker = "Graceful shutdown completed";
        long before = docker("logs", cluster.name(node)).lines().filter(line -> line.contains(marker)).count();
        cluster.stop(node);
        assertEquals(before + 1, docker("logs", cluster.name(node)).lines().filter(line -> line.contains(marker)).count());
        backup(cluster, node, directory);
        configure(cluster, node, directory, true);
        cluster.start(node);
        var live = cluster.awaitCluster();
        assertEquals(digest(CANDIDATE) + "  /app/qraft.jar", cluster.exec(node, "sha256sum /app/qraft.jar"));
        assertEquals(id, status(live.get(index)).required("serverId").asText());
        for (String server : live) assertEquals(voters, DockerClusterApiHelper.configuration(server));
        replicated(live, receipt);
        awaitClient(live);
        LOG.info("Reopened {} voter={} package={} receipt={}", node, id, digest(CANDIDATE), receipt);
        return live;
    }

    private static void write(List<String> servers, String value) throws Exception {
        String leader = servers.get(DockerHealthApiHelper.leaderIndex(servers));
        var response = send(leader + KEY, "PUT", value, Map.of());
        assertEquals(200, response.statusCode(), response.body());
        assertEquals("true", response.body());
    }

    private static void replicated(List<String> servers, String value) {
        for (String server : servers) {
            await().atMost(Duration.ofSeconds(30)).until(() -> {
                var read = send(server + KEY + "?raw&stale", "GET", null, Map.of());
                return read.statusCode() == 200 && value.equals(read.body());
            });
        }
    }

    private static void awaitClient(List<String> servers) {
        await().atMost(Duration.ofSeconds(90)).until(() -> servers.stream().allMatch(server ->
                DockerHealthApiHelper.instanceCount(server) == 1 && DockerHealthApiHelper.passingWithBothChecks(server)));
    }

    private static void awaitRemoval(List<String> servers) {
        await().atMost(Duration.ofSeconds(60)).until(() ->
                servers.stream().allMatch(server -> DockerHealthApiHelper.instanceCount(server) == 0));
    }
}
