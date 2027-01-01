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

import dev.mars.qraft.testing.fault.DockerLogCaptureHelper;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Test fixture for resource and upgrade drills. Each server owns the writable layer of a new
 * container on a private bridge. Stopping it preserves the WAL and snapshot. Only the loopback
 * interface exposes the HTTP port, including when running a previous package.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2027-01-01
 * @version 1.0
 */
final class ReadinessClusterFixture implements AutoCloseable {
    private final String network = "qraft-check-" + UUID.randomUUID();
    private final List<String> names = new ArrayList<>();
    private final Path directory;

    ReadinessClusterFixture(Path directory) throws Exception {
        this.directory = directory;
        docker("network", "create", network);
    }

    void add(String alias, String mode, String config, String... options) throws Exception {
        String name = name(alias);
        Path file = Files.writeString(directory.resolve(alias + ".json"), config);
        var args = new ArrayList<>(List.of("create", "--name", name, "--network", network,
                "--network-alias", alias, "--hostname", alias, "--publish", "127.0.0.1::8080"));
        args.addAll(List.of(options));
        args.addAll(List.of("qraft-runtime:test", mode, "--config", "/app/check.json"));
        docker(args.toArray(String[]::new));
        names.add(name);
        docker("cp", file.toString(), name + ":/app/check.json");
    }

    void addTool(String alias, String... options) throws Exception {
        var args = new ArrayList<>(List.of("create", "--name", name(alias), "--network", network,
                "--network-alias", alias));
        args.addAll(List.of(options));
        docker(args.toArray(String[]::new));
        names.add(name(alias));
    }

    String name(String alias) {
        return network + "-" + alias;
    }

    void start(String alias) throws Exception {
        docker("start", name(alias));
    }

    void stop(String alias) throws Exception {
        docker("stop", "--timeout", "45", name(alias));
        assertEquals("143 false", docker("inspect", "-f", "{{.State.ExitCode}} {{.State.OOMKilled}}", name(alias)));
    }

    String endpoint(String alias) throws Exception {
        return "http://" + docker("port", name(alias), "8080/tcp");
    }

    String startSingleServer() throws Exception {
        start("server");
        String server = endpoint("server");
        await().atMost(Duration.ofSeconds(60)).until(() ->
                DockerHealthApiHelper.leaderAgreed(List.of(server)) && DockerClusterApiHelper.ready(server));
        return server;
    }

    List<String> awaitCluster() throws Exception {
        List<String> servers = List.of(endpoint("server1"), endpoint("server2"), endpoint("server3"));
        await().atMost(Duration.ofSeconds(90)).until(() ->
                DockerHealthApiHelper.leaderAgreed(servers) && DockerClusterApiHelper.allReady(servers)
                        && allVotersConfigured(servers));
        return servers;
    }

    // A follower may already know the leader while still waiting for the initial configuration entry.
    private static boolean allVotersConfigured(List<String> servers) {
        var voters = DockerClusterApiHelper.configurationOrEmpty(servers.getFirst());
        return voters.size() == servers.size() && voters.values().stream().allMatch(Boolean::booleanValue)
                && servers.stream().allMatch(server -> voters.equals(DockerClusterApiHelper.configurationOrEmpty(server)));
    }

    String exec(String alias, String script) throws Exception {
        return docker("exec", name(alias), "sh", "-ec", script);
    }

    static String digest(Path path) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        try (var bytes = new DigestInputStream(Files.newInputStream(path), sha)) {
            bytes.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(sha.digest());
    }

    static String docker(String... arguments) throws Exception {
        var command = new ArrayList<>(List.of("docker"));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        try (var reader = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var bytes = reader.submit(() -> process.getInputStream().readAllBytes());
            try {
                if (!process.waitFor(90, TimeUnit.SECONDS)) throw new IOException("Docker timed out: " + command);
                String text = new String(bytes.get(10, TimeUnit.SECONDS), java.nio.charset.StandardCharsets.UTF_8);
                if (process.exitValue() != 0) throw new IOException(command + " failed: " + text);
                return text.strip();
            } finally {
                if (process.isAlive()) process.destroyForcibly();
            }
        }
    }

    @Override
    public void close() throws Exception {
        List<Exception> failures = new ArrayList<>();
        if (!names.isEmpty()) {
            var stop = new ArrayList<>(List.of("stop", "--timeout", "45"));
            stop.addAll(names);
            attempt(failures, stop);
        }
        for (String name : names) {
            try {
                DockerLogCaptureHelper.capture(name, name, docker("logs", name) + "\n");
            } catch (Exception failure) {
                failures.add(failure);
            }
            attempt(failures, List.of("rm", name));
        }
        attempt(failures, List.of("network", "rm", network));
        if (!failures.isEmpty()) {
            var failure = new IOException("Failed to stop, audit or remove the test cluster");
            failures.forEach(failure::addSuppressed);
            throw failure;
        }
    }

    private static void attempt(List<Exception> failures, List<String> arguments) {
        try {
            docker(arguments.toArray(String[]::new));
        } catch (Exception failure) {
            failures.add(failure);
        }
    }
}
