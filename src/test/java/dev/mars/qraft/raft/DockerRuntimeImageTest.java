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

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the user, file permissions and packaged JAR of the image built for this run.
 * Records source package revisions for the release advisory check.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2027-01-01
 * @version 1.0
 */
@Tag("docker")
class DockerRuntimeImageTest {
    private static final Logger LOG = LoggerFactory.getLogger(DockerRuntimeImageTest.class);

    @Test
    void theRuntimeCanWriteItsDataAndLogsButCannotReplaceItsCode() throws Exception {
        String image = ReadinessClusterFixture.docker("image", "inspect", "--format", "{{.Id}}", "qraft-runtime:test");
        assertTrue(image.matches("sha256:[a-f0-9]{64}"));
        LOG.info("Runtime image ID {}", image);
        String inventory = SharedDockerClusterFixture.inspectRuntimeImage(image);
        LOG.info("Runtime image inventory\n{}", inventory);
        List<String> lines = inventory.lines().toList();
        assertTrue(lines.contains("uid=1001 gid=1001"));
        assertEquals(List.of("writable=/app/data", "writable=/app/logs"),
                lines.stream().filter(line -> line.startsWith("writable=")).toList());
        assertEquals(List.of("app-entry=data", "app-entry=logs", "app-entry=qraft.jar"),
                lines.stream().filter(line -> line.startsWith("app-entry=")).sorted().toList());
        String digest = ReadinessClusterFixture.digest(Path.of("target/qraft.jar"));
        assertTrue(lines.contains(digest + "  /app/qraft.jar"), "the image must carry this build's JAR");
        assertTrue(lines.stream().anyMatch(line -> line.startsWith("alpine-release=")));
        assertTrue(lines.stream().anyMatch(line -> line.startsWith("alpine-origin=busybox=")));
    }
}
