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
import java.util.Map;

import static dev.mars.qraft.raft.DockerClusterApiHelper.send;
import static dev.mars.qraft.raft.DockerClusterApiHelper.status;
import static dev.mars.qraft.raft.ReadinessClusterFixture.docker;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Fills a private RAM disk and verifies the failed WAL append and persistent fence.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2027-01-01
 * @version 1.0
 */
@Tag("docker")
@ExpectedDockerErrorsHelper({IntentionalErrorFixture.WAL_DISK_FULL, IntentionalErrorFixture.WAL_DISK_FULL_FENCE,
        IntentionalErrorFixture.WAL_DISK_FULL_PROPOSAL, IntentionalErrorFixture.RAFT_FENCED_OPERATION})
@Timeout(value = 3, unit = TimeUnit.MINUTES)
class DockerDiskFullTest {
    private static final Logger LOG = LoggerFactory.getLogger(DockerDiskFullTest.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String KEY = "/v1/kv/pressure";

    @Test
    void aFullPrivateWalDiskFencesTheServerAndRejectsFurtherWrites(@TempDir Path directory) throws Exception {
        try (var cluster = new ReadinessClusterFixture(directory)) {
            cluster.add("server", "server", Files.readString(Path.of("docker/config/single/server.json")),
                    "--tmpfs=/app/data:rw,size=96m,uid=1001,gid=1001,mode=0700");
            String server = cluster.startSingleServer();
            assertEquals("true", send(server + KEY, "PUT", "before", Map.of()).body());
            // Refuse to allocate a byte unless this is the private, size-limited mount.
            String free = cluster.exec("server", """
                    grep -q ' /app/data tmpfs ' /proc/mounts
                    blocks=$(df -k /app/data | awk 'END {print $4}')
                    test "$blocks" -gt 0 && test "$blocks" -le 98304 || exit 2
                    dd if=/dev/zero of=/app/data/reserved bs=1024 count=$blocks 2>&1
                    df -k /app/data | awk 'END {print $4}'
                    """);
            assertEquals("0", free.lines().toList().getLast());
            var interrupted = send(server + KEY, "PUT", "x".repeat(65536), Map.of());
            assertEquals(503, interrupted.statusCode(), interrupted.body());
            var response = JSON.readTree(interrupted.body());
            assertEquals("outcome_unknown", response.required("code").asText());
            assertEquals("false", response.required("retryable").asText());
            await().atMost(Duration.ofSeconds(30)).until(() -> status(server).required("fenced").booleanValue());
            assertEquals(503, send(server + "/health/ready", "GET", null, Map.of()).statusCode());
            String log = docker("logs", cluster.name("server"));
            assertTrue(log.contains("at /app/data: No space left on device"));
            assertTrue(log.contains("Raft transition sequencer fenced:"));
            LOG.info("Disk pressure {}", status(server));
            cluster.exec("server", ": > /app/data/reserved");
            assertEquals(503, send(server + KEY, "PUT", "after", Map.of()).statusCode());
            assertEquals("before", send(server + KEY + "?raw&stale", "GET", null, Map.of()).body());
            assertTrue(status(server).required("fenced").booleanValue());
        }
    }
}
