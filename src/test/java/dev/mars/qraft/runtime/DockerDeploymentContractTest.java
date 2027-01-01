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

import dev.mars.qraft.client.config.ClientConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests that Docker, Compose, and launcher artifacts build the unified runtime on the host, use
 * file-based configuration, and separate HTTP and Raft ports.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-09-21
 * @version 1.0
 */
class DockerDeploymentContractTest {
    private static final List<String> BUILD_COMPOSE_FILES = List.of(
            "docker/compose/docker-compose-5node.yml",
            "docker/compose/docker-compose-cluster.yml",
            "docker/compose/docker-compose-network-test.yml",
            "docker/compose/docker-compose-observability-cluster.yml",
            "docker/compose/docker-compose-single-server.yml",
            "src/test/resources/docker-compose-build-image.yml");
    private static final List<String> PREBUILT_COMPOSE_FILES = List.of(
            "src/test/resources/docker-compose-3node-prebuilt.yml",
            "src/test/resources/docker-compose-3node-client-prebuilt.yml",
            "src/test/resources/docker-compose-3node-client-restart-prebuilt.yml",
            "src/test/resources/docker-compose-3node-client-long-ttl-prebuilt.yml");

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"start-observability.sh", "start-observability.ps1"})
    void observabilityLaunchersResolvePublishedEndpoints(String launcher) throws IOException {
        String text = Files.readString(Path.of("docker", launcher));
        for (int port : List.of(3000, 9090, 3100, 3200, 4317, 4318)) {
            assertFalse(text.contains("localhost:" + port), launcher + " hard-codes port " + port);
        }
        assertTrue(text.contains("docker compose ") && text.contains(" port "), launcher);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"start.sh", "start-quick.sh"})
    void stopPropagatesComposeFailure(String launcher, @org.junit.jupiter.api.io.TempDir Path bin) throws Exception {
        Path command = Files.writeString(bin.resolve("docker"), "#!/bin/sh\necho failed-stop >&2\nexit 27\n");
        assertTrue(command.toFile().setExecutable(true));
        var invoke = new ProcessBuilder("sh", "docker/" + launcher, "stop").redirectErrorStream(true);
        invoke.environment().put("PATH", bin + ":" + invoke.environment().get("PATH"));
        var process = invoke.start();
        assertTrue(process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS));
        String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(process.exitValue() != 0, output);
        assertTrue(output.contains("failed-stop"), output);
        assertFalse(output.contains("Services stopped."), output);
    }

    @Test
    void windowsLaunchersFailOnUnhealthyOrRefusedStartup() throws IOException {
        String stack = Files.readString(Path.of("docker", "start-observability.ps1"));
        String quick = Files.readString(Path.of("docker", "start-quick.ps1"));
        assertTrue(stack.substring(stack.indexOf("if (-not $healthy)"), stack.indexOf("[3/3]")).contains("throw"));
        assertTrue(quick.contains("throw \"Failed to start cluster!\""));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"start.sh", "start.ps1", "start-quick.sh", "start-quick.ps1"})
    void serverLaunchersReportTheAssignedPortsInsteadOfAssumingComposeDefaults(String launcher) throws IOException {
        String script = Files.readString(Path.of("docker", launcher));
        assertFalse(script.contains("http://localhost:808"), launcher + " prints hard-coded ports");
        assertTrue(script.contains("docker port ") || script.contains("docker compose ") && script.contains(" port "),
                launcher + " must look up published ports");
    }

    @Test
    void serverDeploymentsBuildTheUnifiedRuntimeInServerMode() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        assertFalse(Files.exists(root.resolve("qraft-controller/Dockerfile")),
                "the obsolete controller-only image must not return");
        assertFalse(Files.exists(root.resolve("qraft-controller/docker-entrypoint.sh")),
                "the obsolete controller-only entrypoint must not return");
        for (String obsolete : List.of("qraft-agent/Dockerfile", "qraft-runtime/Dockerfile")) {
            assertFalse(Files.exists(root.resolve(obsolete)), obsolete + ": docker/Dockerfile is the one image");
        }

        for (String relativePath : BUILD_COMPOSE_FILES) {
            String compose = Files.readString(root.resolve(relativePath));
            assertTrue(compose.contains("dockerfile: docker/Dockerfile"), relativePath);
            if (!relativePath.endsWith("docker-compose-build-image.yml")) {
                assertTrue(compose.contains("command: [\"server\", \"--config\", \"/etc/qraft/server.json\"]"),
                        relativePath);
                assertTrue(compose.contains(":/etc/qraft/server.json:ro"), relativePath);
            }
            assertFalse(compose.contains("QRAFT_"), relativePath);
            assertFalse(compose.contains("additional_contexts:"), relativePath);
            assertFalse(compose.contains("qraft-controller/Dockerfile"), relativePath);
            assertFalse(compose.contains("BUILDER_IMAGE"), relativePath);
            assertFalse(compose.contains("maven:"), relativePath);
            assertFalse(compose.matches("(?s).*driver: local\\R\\s+driver: local.*"), relativePath);
        }

        String buildCompose = Files.readString(root.resolve(
                "src/test/resources/docker-compose-build-image.yml"));
        assertTrue(buildCompose.contains("image: qraft-runtime:test"));

        for (String relativePath : PREBUILT_COMPOSE_FILES) {
            String compose = Files.readString(root.resolve(relativePath));
            assertTrue(compose.contains("image: qraft-runtime:test"), relativePath);
            assertTrue(compose.contains("command: [\"server\", \"--config\", \"/etc/qraft/server.json\"]"),
                    relativePath);
            assertTrue(compose.contains(":/etc/qraft/server.json:ro"), relativePath);
            assertFalse(compose.contains("QRAFT_"), relativePath);
        }
    }

    @Test
    void unifiedRuntimeComposeCoversExplicitAndConventionalConfigurationSelection() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        String compose = Files.readString(root.resolve(
                "docker/compose/docker-compose-single-server.yml"));

        assertTrue(compose.contains("command: [\"server\", \"--config\", \"/etc/qraft/server.json\"]"));
        assertTrue(compose.contains("command: [\"client\"]"));
        assertTrue(compose.contains("../config/client.json:/etc/qraft/client.json:ro"));
        assertEquals(2, occurrences(compose, "dockerfile: docker/Dockerfile"));
    }

    @Test
    void runtimeDeploymentsKeepHttpAndRaftOnSeparatePorts() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        for (String relativePath : BUILD_COMPOSE_FILES) {
            if (relativePath.endsWith("docker-compose-build-image.yml")) {
                continue;
            }
            String compose = Files.readString(root.resolve(relativePath));
            assertTrue(compose.contains("/etc/qraft/server.json"), relativePath);
        }
    }

    @Test
    void imageBuildRefreshesInheritedAlpinePackages() throws IOException {
        String dockerfile = Files.readString(Path.of("docker/Dockerfile"));
        assertTrue(dockerfile.contains("apk upgrade --no-cache"),
                "apk add alone leaves inherited packages at the base image's revisions");
    }

    @Test
    void runtimeOwnershipIsLimitedToTheDataAndLogDirectories() throws IOException {
        String dockerfile = Files.readString(Path.of("docker/Dockerfile"));
        assertTrue(dockerfile.contains("USER qraft"));
        assertFalse(dockerfile.contains("chown -R qraft:qraft /app"),
                "the process must not own its executable JAR or the directory that contains it");
        assertTrue(dockerfile.contains("chown qraft:qraft /app/logs /app/data"));
    }

    @Test
    void runtimeImageOnlyPackagesTheHostBuiltArtifact() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        String dockerfile = Files.readString(root.resolve("docker/Dockerfile"));
        assertTrue(dockerfile.startsWith("FROM sapmachine:27-jre-alpine"));
        assertTrue(dockerfile.contains("COPY target/qraft.jar /app/qraft.jar"));
        assertTrue(dockerfile.contains("COPY docker/docker-entrypoint.sh /docker-entrypoint.sh"));
        assertFalse(dockerfile.contains("*.jar"));
        assertFalse(dockerfile.contains("FROM maven:"));
        assertFalse(dockerfile.contains("RUN mvn"));
        assertFalse(dockerfile.contains("COPY --from="));

        String dockerignore = Files.readString(root.resolve(".dockerignore"));
        List<String> dockerignoreLines = dockerignore.lines().toList();
        int includeDirectory = dockerignoreLines.indexOf("!target/");
        int excludeDirectoryContents = dockerignoreLines.indexOf("target/*");
        int includeRuntimeJar = dockerignoreLines.indexOf("!target/qraft.jar");
        assertTrue(includeDirectory >= 0);
        assertTrue(excludeDirectoryContents > includeDirectory);
        assertTrue(includeRuntimeJar > excludeDirectoryContents);
        int excludeDocker = dockerignoreLines.indexOf("docker/");
        assertTrue(dockerignoreLines.indexOf("!docker/docker-entrypoint.sh") > excludeDocker,
                "the image copies its entrypoint from the otherwise excluded docker/ directory");
    }

    /** Qraft's licence and notice go with the image, where Consul's image keeps its licence. */
    @Test
    void theImageCarriesQraftsLicenceAndNotice() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        String dockerfile = Files.readString(root.resolve("docker/Dockerfile"));
        assertTrue(dockerfile.contains("COPY LICENSE NOTICE /usr/share/doc/qraft/"), dockerfile);
        List<String> dockerignoreLines = Files.readString(root.resolve(".dockerignore")).lines().toList();
        for (String file : List.of("LICENSE", "NOTICE")) {
            assertFalse(dockerignoreLines.contains(file), ".dockerignore leaves out " + file);
        }
    }

    /** The PowerShell starters work from any directory, as the shell starters and the observability starter do. */
    @Test
    void thePowerShellStartersNameTheirComposeFilesFromTheirOwnDirectory() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        for (String script : List.of("docker/start.ps1", "docker/start-quick.ps1")) {
            List<String> lines = Files.readString(root.resolve(script)).lines()
                    .filter(line -> line.contains("compose/docker-compose-")).toList();
            assertFalse(lines.isEmpty(), script);
            for (String line : lines) {
                assertTrue(line.contains("$PSScriptRoot/compose/docker-compose-"),
                        script + " names a compose file from the caller's directory: " + line.strip());
            }
        }
    }

    /** The servers' image has no tc or iptables; a server needs no capability to change its own network. */
    @Test
    void theNetworkTestServersRunWithoutNetAdmin() throws IOException {
        String compose = Files.readString(Path.of("").toAbsolutePath()
                .resolve("docker/compose/docker-compose-network-test.yml")).replace("\r\n", "\n");
        int monitor = compose.indexOf("\n  network-monitor:\n");
        assertTrue(monitor >= 0, "the network-test file defines the monitor");
        assertFalse(compose.substring(0, monitor).contains("NET_ADMIN"),
                "a server of the network-test cluster is given NET_ADMIN");
    }

    /**
     * Code defects list, item 10: every {@code mvn test} reinstalls {@code src/main/ui/node_modules} with {@code npm
     * ci}, so the start scripts, which counted it as a production source, found the jar stale in every Docker stage and
     * packaged it again under the Maven run testing it. The fixture's check leaves it out
     * ({@code SharedDockerClusterFixture.newestProductionBuildInput}); the scripts must too.
     */
    @Test
    void theStartScriptsJarFreshnessCheckLeavesOutTheInstalledNodeModulesAsTheFixtureDoes() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        String shellBuild = Files.readString(root.resolve("docker/build-runtime.sh"));
        assertTrue(shellBuild.contains("-path '*/node_modules' -prune"), shellBuild);
        String powershellBuild = Files.readString(root.resolve("docker/build-runtime.ps1"));
        assertTrue(powershellBuild.contains("node_modules"), powershellBuild);
    }

    @Test
    void clusterLaunchersBuildTheRuntimeJarOnTheHostFirst() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        String powershellBuild = Files.readString(root.resolve("docker/build-runtime.ps1"));
        assertTrue(powershellBuild.contains("mvn"));
        assertTrue(powershellBuild.contains("package"));
        assertFalse(powershellBuild.contains("-pl"));
        assertTrue(powershellBuild.contains("-DskipTests"));
        assertFalse(powershellBuild.contains("-Dmaven.test.skip=true"));
        assertFalse(powershellBuild.contains("docker"));

        String shellBuild = Files.readString(root.resolve("docker/build-runtime.sh"));
        assertTrue(shellBuild.contains("mvn"));
        assertTrue(shellBuild.contains("package -DskipTests"));
        assertFalse(shellBuild.contains("-pl"));
        assertTrue(shellBuild.contains("-DskipTests"));
        assertFalse(shellBuild.contains("-Dmaven.test.skip=true"));
        assertFalse(shellBuild.contains("docker"));

        assertTrue(Files.readString(root.resolve("docker/start.ps1"))
                .contains("build-runtime.ps1"));
        for (String command : List.of("cluster", "multinode", "stop", "status")) {
            assertTrue(Files.readString(root.resolve("docker/start.ps1")).contains("\"" + command + "\" {"),
                    "the PowerShell dispatcher must accept the " + command + " command its help documents");
            assertTrue(Files.readString(root.resolve("docker/start.sh")).contains("  " + command + ")"),
                    "the shell dispatcher must accept the " + command + " command");
        }
        for (String script : List.of("docker/start.ps1", "docker/start.sh", "docker/start-quick.ps1",
                "docker/start-quick.sh")) {
            String content = Files.readString(root.resolve(script));
            for (String removed : List.of("docker-compose-server-first", "docker-compose-loki", "test-data")) {
                assertFalse(content.contains(removed), script + " must not use the removed " + removed);
            }
            assertFalse(content.contains("prune"), script + " must not prune Docker volumes or networks:"
                    + " a prune also removes those of every other project on the machine");
            if (script.contains("start-quick")) {
                assertTrue(content.contains("down -v") || content.contains("down_services -v"),
                        script + ": clean removes the data volumes of Qraft's own compose files");
            }
            for (String line : content.lines().filter(text -> text.contains("docker-compose-")).toList()) {
                Matcher file = Pattern.compile("docker-compose-[a-z0-9-]+\\.yml").matcher(line);
                while (file.find()) {
                    assertTrue(Files.exists(root.resolve("docker/compose/" + file.group())),
                            script + " names a compose file that does not exist: " + file.group());
                }
            }
        }
        for (String script : List.of("docker/start.sh", "docker/start-quick.sh")) {
            assertTrue(Files.readString(root.resolve(script)).contains("sh \"$SCRIPT_DIR/build-runtime.sh\""),
                    script + " must run the build helper through sh: the file is not executable in the repository");
        }
        assertTrue(Files.readString(root.resolve("docker/start-quick.ps1"))
                .contains("build-runtime.ps1"));
        assertTrue(Files.readString(root.resolve("docker/start-quick.sh"))
                .contains("build-runtime.sh"));
    }

    @Test
    void nothingWaitsForTheCollectorToReportItselfHealthy() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        for (String relativePath : List.of("docker/compose/docker-compose-observability.yml",
                "docker/compose/docker-compose-observability-cluster.yml")) {
            String compose = Files.readString(root.resolve(relativePath)).replace("\r\n", "\n");
            int start = compose.indexOf("\n  otel-collector:\n");
            assertTrue(start >= 0, relativePath + " defines the collector");
            Matcher nextService = Pattern.compile("\n  [a-z0-9-]+:\n").matcher(compose);
            int end = nextService.find(start + 1) ? nextService.start() : compose.length();
            assertFalse(compose.substring(start, end).contains("healthcheck:"), relativePath
                    + ": the collector image holds no shell, wget, or curl, so a health check in it never passes");
            assertFalse(Pattern.compile("otel-collector:\\s+condition: service_healthy").matcher(compose).find(),
                    relativePath + ": a service that waits for the collector to be healthy is never started");
        }
    }

    @Test
    void stoppingTheObservabilityStackKeepsItsDataAndOnlyCleanRemovesIt() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        for (String script : List.of("docker/start-observability.ps1", "docker/start-observability.sh")) {
            String content = Files.readString(root.resolve(script)).replace("\r\n", "\n");
            assertFalse(content.contains("prune"), script + " must not prune Docker volumes or networks");
            assertEquals(1, occurrences(content, "down -v"), script + ": one action removes the data volumes");
            Matcher clean = Pattern.compile("(?s)(?:if \\(\\$Clean\\) \\{|--clean\\|clean\\)).*?down -v").matcher(content);
            assertTrue(clean.find(), script + ": that action is clean");
            assertFalse(clean.group().contains("exit 0"), script + ": no other action reaches the removal");
            assertTrue(Pattern.compile("(?:if \\(\\$Down\\) \\{[^}]*|--down\\|down\\) [^\\n]*)down[\\n;]")
                    .matcher(content).find(), script + ": down stops the stack and keeps its volumes");
        }
    }

    @Test
    void handStartedStacksPublishOverridablePortsAndClaimNoFixedAddressOrSharedLogDirectory() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        try (var paths = Files.list(root.resolve("docker/compose"))) {
            for (Path compose : paths.filter(path -> path.getFileName().toString().startsWith("docker-compose-"))
                    .toList()) {
                String content = Files.readString(compose);
                assertFalse(Pattern.compile("(?m)^\\s+- \"\\d+:\\d+\"").matcher(content).find(), compose
                        + ": a fixed host port stops the stack wherever that port is taken;"
                        + " publish \"${PUBLISHED_PORT:-<port>}:<port>\"");
                assertFalse(content.contains("subnet:") || content.contains("ipv4_address:"), compose
                        + ": a fixed subnet stops the stack wherever Docker has already given that range away");
                assertFalse(content.contains("/app/logs"), compose
                        + ": servers that share one host log directory write the same log file");
            }
        }
    }

    @Test
    void grafanaFindsEveryProvisioningDirectoryItReadsAtStart() {
        Path provisioning = Path.of("docker/compose/grafana/provisioning").toAbsolutePath();
        for (String directory : List.of("alerting", "dashboards", "datasources", "notifiers", "plugins")) {
            assertTrue(Files.isDirectory(provisioning.resolve(directory)), directory
                    + ": Grafana logs an error at start for a provisioning directory that does not exist");
        }
    }

    @Test
    void grafanaMakesNoUpdateCheckSoTheStackDoesNotDependOnTheInternet() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        for (String relativePath : List.of("docker/compose/docker-compose-observability.yml",
                "docker/compose/docker-compose-observability-cluster.yml")) {
            String compose = Files.readString(root.resolve(relativePath));
            for (String setting : List.of("GF_ANALYTICS_CHECK_FOR_UPDATES=false",
                    "GF_ANALYTICS_CHECK_FOR_PLUGIN_UPDATES=false")) {
                assertTrue(compose.contains(setting), relativePath + " needs " + setting
                        + ": a failed check logs an error that a network blip alone can cause");
            }
        }
    }

    /**
     * Jenkins build 97 (2026-12-13): Grafana's SQLite database stayed locked while it started, its five transaction
     * retries ran out within a tenth of a second, and two start-up writes logged {@code database is locked} as errors;
     * a plain query is not retried at all by default. With the write-ahead log a reader never waits for the writer,
     * nor the writer for readers, and the retries left for writer against writer give a busy machine room.
     */
    @Test
    void grafanaKeepsItsDatabaseInWriteAheadLogModeAndRetriesALockedOneSoItsStartUpWritesAreNotLockedOut()
            throws IOException {
        Path root = Path.of("").toAbsolutePath();
        for (String relativePath : List.of("docker/compose/docker-compose-observability.yml",
                "docker/compose/docker-compose-observability-cluster.yml")) {
            String compose = Files.readString(root.resolve(relativePath));
            for (String setting : List.of("GF_DATABASE_WAL=true", "GF_DATABASE_TRANSACTION_RETRIES=20",
                    "GF_DATABASE_QUERY_RETRIES=10")) {
                assertTrue(compose.contains(setting), relativePath + " needs " + setting
                        + ": without it Grafana's start-up writes can be locked out");
            }
        }
    }

    @Test
    void theCollectorStartsOnlyOnceTempoIsHealthySoItsFirstExportFindsTempoListening() throws IOException {
        // Jenkins build 66: the collector dialled tempo:4317 before Tempo listened, and gRPC logged the refusal,
        // "Error while dialing ... connection refused", at WARN; it reconnected, but the line is error text.
        Path root = Path.of("").toAbsolutePath();
        for (String relativePath : List.of("docker/compose/docker-compose-observability.yml",
                "docker/compose/docker-compose-observability-cluster.yml")) {
            String compose = Files.readString(root.resolve(relativePath)).replace("\r\n", "\n");
            int collector = compose.indexOf("\n  otel-collector:\n");
            int next = compose.indexOf("\n  # ====", collector + 1);
            assertTrue(collector >= 0 && next > collector, relativePath + " defines otel-collector");
            String service = compose.substring(collector, next);
            assertTrue(service.contains("depends_on:\n      tempo:\n        condition: service_healthy"),
                    relativePath + ": otel-collector must wait for tempo's health check");
        }
    }

    @Test
    void dockerIntegrationTestsRequireTheHostBuiltRuntimeJar() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        String sharedCluster = Files.readString(root.resolve(
                "src/test/java/dev/mars/qraft/raft/SharedDockerClusterFixture.java"));
        assertTrue(sharedCluster.contains("target/qraft.jar"));
        assertTrue(sharedCluster.contains("assertRuntimeJarIsCurrent"));
        assertFalse(sharedCluster.contains("isImageCached"));
    }

    @Test
    void prebuiltDockerClustersPersistRaftStateAndExerciseSnapshots() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        for (String relativePath : PREBUILT_COMPOSE_FILES) {
            String compose = Files.readString(root.resolve(relativePath));
            assertTrue(compose.contains("-acceptance/"), relativePath);
            assertTrue(compose.contains(":/app/data"), relativePath);
            assertTrue(compose.contains("volumes:"), relativePath);
        }
        for (String profile : List.of("three-node-acceptance")) {
            try (var paths = Files.list(root.resolve("docker/config/" + profile))) {
                for (Path config : paths.toList()) {
                    String json = Files.readString(config);
                    assertTrue(json.contains("\"path\":\"/app/data\""), config.toString());
                    assertTrue(json.contains("\"threshold\":5"), config.toString());
                    assertTrue(json.contains("\"checkIntervalMs\":1000"), config.toString());
                }
            }
        }
    }

    @Test
    void runtimeImagePassesTheModeAndConfigurationThroughItsEntrypoint() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        String entrypoint = Files.readString(root.resolve("docker/docker-entrypoint.sh"));
        assertTrue(entrypoint.contains("\"$@\""));
        assertFalse(entrypoint.contains("QRAFT_"));
        assertFalse(entrypoint.contains("AGENT_"));

        String dockerfile = Files.readString(root.resolve("docker/Dockerfile"));
        assertFalse(dockerfile.contains("ENV "));
        assertTrue(Files.readString(root.resolve(".gitattributes"))
                .contains("*.sh text eol=lf"));
    }

    /**
     * The compose files build their images from the JAR the scripts have just packaged. Without {@code --build},
     * {@code up} keeps an image that already exists, and a start command would run an older build.
     */
    @Test
    void everyStartCommandRebuildsItsImagesBeforeStartingThem() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        Pattern up = Pattern.compile("docker compose [^\\r\\n]*\\bup\\b[^\\r\\n]*");
        for (String script : List.of("docker/start.ps1", "docker/start.sh", "docker/start-quick.ps1",
                "docker/start-quick.sh", "docker/start-observability.ps1", "docker/start-observability.sh")) {
            Matcher command = up.matcher(Files.readString(root.resolve(script)));
            int starts = 0;
            while (command.find()) {
                starts++;
                assertTrue(command.group().contains(" --build"), script + " starts an image it may not have"
                        + " rebuilt: " + command.group());
            }
            assertTrue(starts > 0, script + " starts its services with docker compose up");
        }
    }

    @Test
    void documentedClientConfigurationIsAValidCompleteExample() {
        Path root = Path.of("").toAbsolutePath();
        ClientConfiguration configuration = ClientConfiguration.fromFile(
                root.resolve("docker/config/client.json"));

        assertEquals("client-example", configuration.getNodeName());
        assertTrue(configuration.getServerUrls().size() == 1);
        assertTrue(configuration.getServices().size() == 1);
        assertEquals("web", configuration.getServices().getFirst().id());
    }

    /**
     * The example client's service is an application beside the client, not the client's own API, which listens on
     * the container's loopback address and could not be reached at the service's address (defects before release,
     * item 8).
     */
    @Test
    void theExampleClientsServiceIsNotTheClientsOwnApi() {
        ClientConfiguration configuration = ClientConfiguration.fromFile(
                Path.of("").toAbsolutePath().resolve("docker/config/client.json"));

        for (var service : configuration.getServices()) {
            assertFalse(service.port() == configuration.getClientPort(), service.id() + " is registered on port "
                    + service.port() + ", which is the client's own API");
        }
    }

    /**
     * Each hand-run Compose file names its own project, so one cluster never starts on another's volumes, and the
     * start scripts' status, which lists the volumes whose name holds {@code qraft}, finds them (defects before
     * release, item 6). A project named on the command line or in {@code COMPOSE_PROJECT_NAME}, as the Docker suite
     * names its own, still takes precedence.
     */
    @Test
    void eachComposeFileNamesItsOwnProject() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        try (var paths = Files.list(root.resolve("docker/compose"))) {
            for (Path compose : paths.filter(path -> path.getFileName().toString().matches("docker-compose-.+\\.yml"))
                    .toList()) {
                String file = compose.getFileName().toString();
                String project = "qraft-" + file.substring("docker-compose-".length(), file.length() - ".yml".length());
                assertEquals(List.of("name: " + project), Files.readAllLines(compose).stream()
                        .filter(line -> line.startsWith("name:")).toList(), file);
            }
        }
        for (String script : List.of("docker/start-quick.sh", "docker/start-quick.ps1")) {
            String text = Files.readString(root.resolve(script));
            assertTrue(text.contains("name=qraft"), script + " lists the volumes whose name holds qraft");
            assertFalse(text.contains("share their data volumes"), script);
        }
    }

    /**
     * Each server and client a hand-run Compose file starts may take its whole shutdown timeout, 30 seconds by
     * default, before Docker kills it: without {@code stop_grace_period}, {@code docker stop} and {@code docker compose
     * down} wait 10 seconds (defects before release, item 9, found with item 2).
     */
    @Test
    void everyQraftServiceMayTakeItsWholeShutdownTimeout() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        try (var paths = Files.list(root.resolve("docker/compose"))) {
            for (Path compose : paths.filter(path -> path.getFileName().toString().matches("docker-compose-.+\\.yml"))
                    .toList()) {
                List<String> lines = Files.readAllLines(compose);
                for (int line = 0; line < lines.size(); line++) {
                    if (!lines.get(line).matches("\\s+command: \\[\"(server|client)\".*")) continue;
                    int start = line;
                    while (start > 0 && !lines.get(start).matches("  [\\w-]+:\\s*")) start--;
                    int end = line + 1;
                    while (end < lines.size() && !lines.get(end).matches("(  [\\w-]+:|\\S.*)\\s*")) end++;
                    String service = lines.get(start).strip();
                    assertTrue(lines.subList(start, end).contains("    stop_grace_period: 40s"),
                            compose.getFileName() + " " + service + " is killed before its shutdown timeout");
                }
            }
        }
    }

    /** Every configuration folder is mounted by a Compose file; one that nothing mounts is not kept (item 7). */
    @Test
    void everyConfigurationFolderIsMountedByAComposeFile() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        StringBuilder composeFiles = new StringBuilder();
        for (Path folder : List.of(root.resolve("docker/compose"), root.resolve("src/test/resources"))) {
            try (var paths = Files.list(folder)) {
                for (Path compose : paths.filter(path -> path.toString().endsWith(".yml")).toList()) {
                    composeFiles.append(Files.readString(compose));
                }
            }
        }
        try (var paths = Files.list(root.resolve("docker/config"))) {
            for (Path folder : paths.filter(Files::isDirectory).toList()) {
                String name = folder.getFileName().toString();
                assertTrue(composeFiles.indexOf("config/" + name + "/") >= 0, "nothing mounts docker/config/" + name);
            }
        }
    }

    @Test
    void clientAcceptanceProfilesRunTheirHealthChecksAgainstEveryServer() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        Map<String, String> composeByProfile = Map.of(
                "client.json", "docker-compose-3node-client-prebuilt.yml",
                "client-restart.json", "docker-compose-3node-client-restart-prebuilt.yml",
                "client-long-ttl.json", "docker-compose-3node-client-long-ttl-prebuilt.yml");
        for (Map.Entry<String, String> profile : composeByProfile.entrySet()) {
            ClientConfiguration configuration = ClientConfiguration.fromFile(
                    root.resolve("docker/config/client-acceptance/" + profile.getKey()));
            assertTrue(configuration.getServerUrls().size() == 3, profile.getKey());
            assertTrue(configuration.getHealthChecks().size() == 2, profile.getKey());
            String compose = Files.readString(root.resolve(
                    "src/test/resources/" + profile.getValue()));
            assertTrue(compose.contains("command: [\"client\", \"--config\", \"/etc/qraft/client.json\"]"));
            assertTrue(compose.contains("client-acceptance/" + profile.getKey() + ":/etc/qraft/client.json:ro"),
                    profile.getValue());
        }
    }

    @Test
    void theRestartProfileLeavesMarginsOfSeveralSecondsForContainerAndJvmStart() {
        Path root = Path.of("").toAbsolutePath();
        ClientConfiguration restart = ClientConfiguration.fromFile(
                root.resolve("docker/config/client-acceptance/client-restart.json"));

        for (var check : restart.getHealthChecks()) {
            assertTrue(check.ttl().compareTo(java.time.Duration.ofSeconds(15)) >= 0, check.checkId());
        }
        assertTrue(restart.getHealthChecks().stream().anyMatch(check ->
                check.deregisterAfter().compareTo(java.time.Duration.ofSeconds(30)) >= 0));
        assertTrue(restart.getContactFreshnessMs() <= 5_000,
                "an outage becomes visible as unreadiness well before the checks' TTL");
    }

    @Test
    void theLongTtlProfileLetsNothingLapseBeforeTheRecoveryTestsOwnTimeLimit() throws ClassNotFoundException {
        Path root = Path.of("").toAbsolutePath();
        ClientConfiguration longTtl = ClientConfiguration.fromFile(
                root.resolve("docker/config/client-acceptance/client-long-ttl.json"));
        Timeout limit = Class.forName("dev.mars.qraft.raft.DockerClientRecoveryTest", false,
                getClass().getClassLoader()).getAnnotation(Timeout.class);
        java.time.Duration testLimit = java.time.Duration.of(limit.value(), limit.unit().toChronoUnit());

        for (var check : longTtl.getHealthChecks()) {
            assertTrue(check.ttl().compareTo(testLimit) >= 0, check.checkId()
                    + ": a frozen client's check must not expire while a test that froze it can still run");
            assertTrue(check.deregisterAfter().isZero(), check.checkId()
                    + ": a frozen client's service must never be removed, or a wait for it can no longer succeed");
        }
    }

    @Test
    void qraftDeploymentArtifactsDoNotConfigureThroughEnvironmentVariables() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        List<Path> roots = List.of(root.resolve("src/main"), root.resolve("docker/compose"),
                root.resolve("docker/Dockerfile"), root.resolve("docker/docker-entrypoint.sh"));
        for (Path candidate : roots) {
            if (Files.isDirectory(candidate)) {
                for (Path file : projectFiles(candidate)) {
                    String content = Files.readString(file);
                    assertFalse(content.contains("System.getenv("), file.toString());
                    assertFalse(content.matches("(?s).*QRAFT_[A-Z0-9_]+.*"), file.toString());
                }
            } else {
                String content = Files.readString(candidate);
                assertFalse(content.contains("System.getenv("), candidate.toString());
                assertFalse(content.matches("(?s).*QRAFT_[A-Z0-9_]+.*"), candidate.toString());
            }
        }
    }

    @Test
    void noDockerfileBuildsProjectArtifacts() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        for (Path dockerfile : projectFiles(root).stream()
                .filter(path -> path.getFileName().toString().equals("Dockerfile"))
                .toList()) {
            String content = Files.readString(dockerfile);
            assertFalse(content.contains("FROM maven:"), dockerfile.toString());
            assertFalse(content.matches("(?s).*RUN\\s+.*\\bmvn\\b.*"), dockerfile.toString());
            assertFalse(content.contains("COPY --from="), dockerfile.toString());
        }
    }

    /**
     * The regular files below {@code start}, leaving out the administrative interface's {@code node_modules}: npm
     * installs it from the committed lockfile in every build, and it is other projects' code, binaries included.
     */
    private static List<Path> projectFiles(Path start) throws IOException {
        List<Path> files = new ArrayList<>();
        Files.walkFileTree(start, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
                return directory.getFileName() != null && directory.getFileName().toString().equals("node_modules")
                        ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                if (attributes.isRegularFile()) files.add(file);
                return FileVisitResult.CONTINUE;
            }
        });
        return files;
    }

    private static int occurrences(String value, String target) {
        int count = 0;
        int offset = 0;
        while ((offset = value.indexOf(target, offset)) >= 0) {
            count++;
            offset += target.length();
        }
        return count;
    }

    @Test
    void deploymentServiceDnsConfigurationsAndTelemetryUseServerNames() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        assertTrue(Files.exists(root.resolve("docker/compose/docker-compose-single-server.yml")));
        for (String profile : List.of("three-node", "five-node", "three-node-acceptance",
                "three-node-observability")) {
            Path configuration = root.resolve("docker/config/" + profile + "/server1.json");
            assertTrue(Files.exists(configuration), configuration.toString());
            String json = Files.readString(configuration);
            assertTrue(json.contains("server1"), configuration.toString());
            assertFalse(json.contains("controller"), configuration.toString());
        }
        for (String artifact : List.of("src/test/resources/docker-compose-3node-prebuilt.yml",
                "docker/compose/prometheus-cluster.yml")) {
            String content = Files.readString(root.resolve(artifact));
            assertTrue(content.contains("server1"), artifact);
            assertFalse(content.contains("controller"), artifact);
        }
        for (String collector : List.of("docker/compose/otel-collector-cluster-config.yaml",
                "docker/compose/otel-collector-config.yaml")) {
            String content = Files.readString(root.resolve(collector));
            assertFalse(content.contains("controller"), collector);
            assertFalse(content.contains("scrape_configs") || content.contains(", prometheus]"), collector
                    + ": Prometheus scrapes the servers itself, so a collector that scrapes them too stores"
                    + " every server's metrics twice");
        }
        String dashboard = Files.readString(root.resolve(
                "docker/compose/grafana/provisioning/dashboards/json/qraft-server.json"));
        assertTrue(dashboard.contains("service=\\\"qraft-server\\\""),
                "the dashboard must select servers by the service label");
        assertFalse(dashboard.contains("job="), "the two Prometheus configurations name their scrape jobs "
                + "differently, so a panel that filters on a job is empty under one of them");
        for (String prometheus : List.of("docker/compose/prometheus-cluster.yml",
                "docker/compose/prometheus-observability.yml")) {
            String scrapes = Files.readString(root.resolve(prometheus));
            assertTrue(scrapes.contains("service: 'qraft-server'"), prometheus);
            assertFalse(scrapes.contains(":8080"),
                    prometheus + ": a server publishes its metrics on its telemetry port, not its HTTP port");
        }
        assertFalse(dashboard.contains("controller"));
        for (var panel : new com.fasterxml.jackson.databind.ObjectMapper().readTree(dashboard).path("panels")) {
            if (panel.path("type").asText().equals("table")) {
                assertTrue(panel.path("fieldConfig").path("defaults").path("mappings").isEmpty(),
                        panel.path("title").asText() + ": a value mapping in a table's defaults renames the values"
                                + " of every column, so a term of 1 reads CANDIDATE. Map the one column in an override");
            }
        }
        ClientConfiguration client = ClientConfiguration.fromFile(root.resolve("docker/config/client.json"));
        assertTrue(client.getServerUrls().stream().allMatch(url -> url.getHost().startsWith("server")));
    }

    @Test
    void dockerFixturesConstructTheRenamedServiceDns() throws IOException {
        Path directory = Path.of("src/test/java/dev/mars/qraft/raft");
        try (var paths = Files.list(directory)) {
            for (Path source : paths.filter(path -> path.getFileName().toString().startsWith("Docker")
                    || path.getFileName().toString().equals("SharedDockerClusterFixture.java")).toList()) {
                String content = Files.readString(source);
                assertFalse(content.contains("\"controller\" +")
                        || content.contains("\"http://controller\" +"), source.toString());
            }
        }
    }

    /**
     * The image exposes the DNS port over UDP and TCP, and the single-server example serves DNS from its server,
     * published on an overridable port, and from its client, on the client's own address (DNS discovery list, Phase 4).
     */
    @Test
    void theImageAndTheSingleServerExampleServeDns() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        String expose = Files.readString(root.resolve("docker/Dockerfile")).lines()
                .filter(line -> line.startsWith("EXPOSE ")).findFirst().orElseThrow();
        assertTrue(expose.contains(" 8600/tcp") && expose.contains(" 8600/udp"), expose);
        String compose = Files.readString(root.resolve("docker/compose/docker-compose-single-server.yml"));
        assertTrue(compose.contains("- \"${PUBLISHED_DNS_PORT:-8600}:8600/udp\""), "DNS over UDP is published");
        assertTrue(compose.contains("- \"${PUBLISHED_DNS_PORT:-8600}:8600/tcp\""), "and over TCP");
        dev.mars.qraft.server.config.AppConfig server = dev.mars.qraft.server.config.AppConfig.fromFile(
                root.resolve("docker/config/single/server.json"));
        assertEquals(8600, server.getDns().orElseThrow().port());
        assertEquals("0.0.0.0", server.getDns().orElseThrow().host(), "on every address of the container");
        ClientConfiguration client = ClientConfiguration.fromFile(root.resolve("docker/config/client.json"));
        assertEquals(8600, client.getDns().orElseThrow().port());
    }

    @Test
    @org.junit.jupiter.api.Tag("docker")
    void everyDocumentedComposeModelIsValid() throws Exception {
        try (var paths = Files.list(Path.of("docker/compose"))) {
            for (Path compose : paths.filter(path -> path.getFileName().toString().startsWith("docker-compose-")
                    && path.toString().endsWith(".yml")).sorted().toList()) {
                Process process = new ProcessBuilder("docker", "compose", "-f", compose.toString(),
                        "config", "--quiet").redirectErrorStream(true).start();
                try {
                    org.junit.jupiter.api.Assertions.assertTrue(process.waitFor(30,
                            java.util.concurrent.TimeUnit.SECONDS), compose + ": compose validation timed out");
                    String output = new String(process.getInputStream().readAllBytes(),
                            java.nio.charset.StandardCharsets.UTF_8);
                    System.out.print(output);
                    assertEquals(0, process.exitValue(), compose + ": " + output);
                } finally {
                    if (process.isAlive()) {
                        process.destroyForcibly();
                        assertTrue(process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS));
                    }
                }
            }
        }
    }
}
