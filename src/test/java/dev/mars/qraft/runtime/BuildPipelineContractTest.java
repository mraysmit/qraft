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

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Jenkins pipeline runs the frontend tests once, in the default stage. On build 75 (2026-11-14) the end-to-end and
 * Docker stages ran Vitest again on the same source, and one of its tests passed Vitest's 5 s in the Docker stage on a
 * node whose four executors other jobs share; a second run tests nothing the first did not. That run measures the
 * interface's coverage and fails below its thresholds (UI test coverage task list of 2026-12-12).
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-11-14
 * @version 1.1
 */
class BuildPipelineContractTest {
    private static final Path REPOSITORY = Path.of("").toAbsolutePath();

    @Test
    void releaseChecksRunBeforeTheCandidateIsArchived() throws Exception {
        String pipeline = Files.readString(REPOSITORY.resolve("Jenkinsfile"));
        String release = stage(pipeline, "Release inventory");
        int checks = release.indexOf("node --test src/test/release/verify-archive.test.mjs");
        int manifest = release.indexOf("node src/test/release/verify-candidate.mjs");
        int save = release.indexOf("logs/candidate.json --save-image");
        int archive = release.indexOf(
                "archiveArtifacts artifacts: 'target/qraft.jar,target/qraft-runtime.tar', fingerprint: true");
        assertTrue(checks >= 0 && checks < manifest && manifest < save && save < archive,
                "test the archive checks before generating the manifest and archiving the JAR");
    }

    @Test
    void theFrontendTestsRunInTheDefaultStageAndNotInTheTaggedStages() throws Exception {
        String pipeline = Files.readString(REPOSITORY.resolve("Jenkinsfile"));

        assertFalse(stage(pipeline, "Default tests and coverage gates").contains("-DskipVitest"),
                "the default stage runs Vitest");
        assertTrue(stage(pipeline, "End-to-end tests").contains("-DskipVitest=true"), "the end-to-end stage skips it");
        assertTrue(stage(pipeline, "Docker cluster tests").contains("-DskipVitest=true"), "the Docker stage skips it");
    }

    @Test
    void theVitestRunObeysItsOwnSwitchWhichFollowsSkipTests() throws Exception {
        String pom = Files.readString(REPOSITORY.resolve("pom.xml"));

        assertTrue(pom.contains("<skipVitest>${skipTests}</skipVitest>"), "-DskipTests skips Vitest too");
        int vitest = pom.indexOf("<id>vitest</id>");
        assertTrue(vitest > 0, "the vitest execution");
        String execution = pom.substring(vitest, pom.indexOf("</execution>", vitest));
        assertTrue(execution.contains("<skip>${skipVitest}</skip>"), execution);
    }

    /**
     * The interface's coverage is measured and checked in every build, as JaCoCo's is for the Java code: the test
     * script Maven runs ({@code npm test}) fails below the thresholds, and writes its report below {@code target/},
     * where nothing is committed. A run of chosen files, outside the build, measures nothing, so it is not failed for
     * the files it leaves out. The coverage provider is pinned to Vitest's own version, which it must match.
     */
    @Test
    void theInterfacesCoverageIsMeasuredAndCheckedInEveryBuild() throws Exception {
        String config = Files.readString(REPOSITORY.resolve("src/main/ui/vite.config.ts"));
        String packageJson = Files.readString(REPOSITORY.resolve("src/main/ui/package.json"));

        assertTrue(packageJson.contains("\"test\": \"vitest run --coverage\""), "npm test measures and checks coverage");
        int start = config.indexOf("coverage: {");
        assertTrue(start > 0, "vite.config.ts configures coverage");
        String coverage = config.substring(start);
        assertTrue(coverage.contains("provider: 'v8'"), "the v8 provider");
        assertTrue(coverage.contains("reportsDirectory: fileURLToPath(new URL('../../../target/"),
                "the report is written below target/");
        int thresholds = coverage.indexOf("thresholds: {");
        assertTrue(thresholds > 0, "a run below its thresholds fails");
        String limits = coverage.substring(thresholds, coverage.indexOf('}', thresholds));
        for (String metric : new String[]{"lines:", "statements:", "functions:", "branches:"}) {
            assertTrue(limits.contains(metric), "a threshold for " + metric);
        }

        String vitest = version(packageJson, "vitest");
        assertTrue(packageJson.contains("\"@vitest/coverage-v8\": \"" + vitest + "\""),
                "@vitest/coverage-v8 is pinned to vitest's version, " + vitest);
    }

    /**
     * Maven runs Vitest in its own mode, after the Java tests, so the contract test ({@code src/api/contract.test.ts})
     * requires the answers {@code AdminUiDataContractTest} saved, where a run outside the build skips without them.
     */
    @Test
    void theBuildRunsVitestInMavensModeAfterTheJavaTestsHaveSavedTheirAnswers() throws Exception {
        String pom = Files.readString(REPOSITORY.resolve("pom.xml"));

        int vitest = pom.indexOf("<id>vitest</id>");
        assertTrue(vitest > 0, "the vitest execution");
        String execution = pom.substring(vitest, pom.indexOf("</execution>", vitest));
        assertTrue(execution.contains("<arguments>test -- --mode=maven</arguments>"), execution);
        assertTrue(execution.contains("<phase>test</phase>"), "in test, which surefire's tests start first");
    }

    /** The exact version package.json pins for a dependency. */
    private static String version(String packageJson, String name) {
        String key = "\"" + name + "\": \"";
        int start = packageJson.indexOf(key);
        assertTrue(start >= 0, "package.json names " + name);
        int from = start + key.length();
        return packageJson.substring(from, packageJson.indexOf('"', from));
    }

    /** The text of a Jenkinsfile stage, from its declaration to the next one. */
    private static String stage(String pipeline, String name) {
        int start = pipeline.indexOf("stage('" + name + "')");
        assertTrue(start >= 0, "no stage " + name);
        int next = pipeline.indexOf("stage('", start + 1);
        return pipeline.substring(start, next < 0 ? pipeline.length() : next);
    }
}
