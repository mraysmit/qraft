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
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.function.Executable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Checks that a failed runtime close reaches the test runner even when the test body passed.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-12-30
 * @version 1.0
 */
class RuntimeCleanupTest {
    @TempDir
    Path directory;

    @Test
    void unifiedRuntimeReportsShutdownFailure() {
        UnifiedRuntimeEndToEndTest suite = new UnifiedRuntimeEndToEndTest();
        suite.temporaryDirectory = directory;
        verifyCleanup(suite.lifecycles, suite::closeRuntimeResources);
    }

    @Test
    void crashedClientExpiryReportsShutdownFailure() {
        CrashedClientExpiryEndToEndTest suite = new CrashedClientExpiryEndToEndTest();
        suite.temporaryDirectory = directory;
        verifyCleanup(suite.lifecycles, suite::closeResources);
    }

    @Test
    void wipedClientDirectoryReportsShutdownFailure() {
        WipedClientDirectoryEndToEndTest suite = new WipedClientDirectoryEndToEndTest();
        suite.temporaryDirectory = directory;
        verifyCleanup(suite.lifecycles, suite::closeResources);
    }

    private static void verifyCleanup(List<RuntimeLifecycle> lifecycles, Executable cleanup) {
        List<String> closed = new ArrayList<>();
        IOException failure = new IOException("client shutdown did not finish");
        lifecycles.add(new ManagedRuntimeLifecycle(() -> {
            closed.add("server");
            return CompletableFuture.completedFuture(null);
        }));
        lifecycles.add(new ManagedRuntimeLifecycle(() -> {
            closed.add("client");
            return CompletableFuture.failedFuture(failure);
        }));

        ExecutionException reported = assertThrows(ExecutionException.class, cleanup);
        assertSame(failure, reported.getCause());
        assertEquals(List.of("client", "server"), closed);
    }
}
