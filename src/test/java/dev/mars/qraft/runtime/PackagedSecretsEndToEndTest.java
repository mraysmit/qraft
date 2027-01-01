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

import dev.mars.qraft.raft.SharedDockerClusterFixture;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Locale;
import java.util.jar.JarFile;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the shipped JAR, including the embedded UI, for accidental inclusion of configuration,
 * test credentials or private keys. Failures name the entry and never print its contents.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2027-01-01
 * @version 1.0
 */
@Tag("e2e")
class PackagedSecretsEndToEndTest {

    @Test
    void neitherFileNamesNorRepackagedContentsCarryTheTestSecrets() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        Path runtime = root.resolve("target/qraft.jar");
        SharedDockerClusterFixture.assertRuntimeJarIsCurrent(root, runtime);
        var markers = new ArrayList<String>();
        markers.add(Files.readString(root.resolve("docker/config/three-node-acl/management-token")).strip());
        try (var fixtures = Files.newDirectoryStream(root.resolve("src/test/resources/tls"), "*.key")) {
            for (Path key : fixtures) {
                // A full base64 line survives both a rename and a change of line endings.
                markers.add(Files.readAllLines(key).stream().filter(line -> !line.startsWith("-"))
                        .filter(line -> line.length() >= 48).findFirst().orElseThrow());
            }
        }
        assertTrue(markers.size() > 1);
        assertTrue(markers.stream().allMatch(marker -> marker.length() >= 32));
        try (JarFile jar = new JarFile(runtime.toFile())) {
            assertTrue(jar.stream().anyMatch(entry -> entry.getName().startsWith("META-INF/qraft/ui/assets/")));
            var entries = jar.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                String name = entry.getName().toLowerCase(Locale.ROOT);
                assertFalse(name.matches("(.*/)?(\\.env(\\..*)?|management-token|client-token|acl-tokens\\.json"
                        + "|.*\\.(key|jks|p12|pfx))"), name);
                try (var in = jar.getInputStream(entry)) {
                    String content = new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
                    assertFalse(markers.stream().anyMatch(content::contains), name);
                }
            }
        }
    }
}
