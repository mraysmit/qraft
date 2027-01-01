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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Keeps the affected resolutions recorded in the January release review out of the build. Check the
 * actual class path and all nested npm packages. New releases still need a fresh advisory check.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2027-01-01
 * @version 1.0
 */
class ResolvedDependenciesTest {

    @Test
    void runtimeDoesNotResolveTheAffectedReleasesFromBuild146() {
        String classPath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Set<String> jars = Arrays.stream(classPath.split(Pattern.quote(File.pathSeparator)))
                .map(entry -> Path.of(entry).getFileName().toString())
                .filter(name -> name.endsWith(".jar"))
                .collect(Collectors.toSet());
        var affected = new TreeSet<String>();
        for (String artifact : Set.of("opentelemetry-api-1.59.0", "jackson-databind-2.19.4", "jackson-core-2.19.4",
                "netty-codec-http2-4.1.110.Final", "netty-common-4.1.110.Final", "netty-codec-4.1.110.Final",
                "netty-handler-4.1.110.Final", "netty-codec-http-4.1.110.Final", "netty-handler-proxy-4.1.110.Final",
                "guava-33.5.0-jre", "logback-core-1.5.32")) {
            String name = artifact.split("-(?=[0-9])", 2)[0];
            Pattern jar = Pattern.compile(Pattern.quote(name) + "-[0-9].*\\.jar");
            assertTrue(jars.stream().anyMatch(file -> jar.matcher(file).matches()), "Missing " + name);
            if (jars.contains(artifact + ".jar")) {
                affected.add(artifact);
            }
        }
        assertTrue(affected.isEmpty(), () -> "Affected Java dependencies " + affected);
    }

    @Test
    void uiDoesNotLockTheAffectedDevelopmentToolsFromBuild146() throws IOException {
        JsonNode packages = new ObjectMapper().readTree(Path.of("src/main/ui/package-lock.json").toFile())
                .required("packages");
        for (String tool : Set.of("vitest", "@vitest/coverage-v8", "jsdom")) {
            assertFalse(packages.required("node_modules/" + tool).required("version").asText().isBlank());
        }
        Set<String> reviewed = Set.of("vitest@3.2.7", "@vitest/coverage-v8@3.2.7", "@vitest/mocker@3.2.7",
                "glob@10.5.0", "minimatch@9.0.9", "minimatch@10.2.6", "test-exclude@7.0.2", "tinypool@1.1.1",
                "jsdom@26.1.0", "parse5@7.3.0", "ws@8.23.0");
        var affected = new TreeSet<String>();
        for (Map.Entry<String, JsonNode> entry : packages.properties()) {
            String path = entry.getKey();
            int prefix = path.lastIndexOf("node_modules/");
            if (prefix >= 0) {
                String name = path.substring(prefix + "node_modules/".length());
                String resolution = name + "@" + entry.getValue().required("version").asText();
                if (reviewed.contains(resolution)) {
                    affected.add(resolution);
                }
            }
        }
        assertTrue(affected.isEmpty(), () -> "Affected UI dependencies " + affected);
    }
}
