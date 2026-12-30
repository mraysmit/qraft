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

package dev.mars.qraft.client.catalog;

import org.junit.jupiter.api.Test;

import java.util.concurrent.ScheduledThreadPoolExecutor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests {@link ServerRetryPolicy} exponential backoff with a cap and injected jitter, and
 * prompt cancellation of a pending backoff.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-09-24
 * @version 1.0
 */
class ServerRetryPolicyTest {
    @Test
    void growsExponentiallyCapsAndUsesInjectedJitter() {
        ServerRetryPolicy minimumJitter = new ServerRetryPolicy(100, 1_000, () -> 0.0);
        assertEquals(100, minimumJitter.delayMillis(0));
        assertEquals(100, minimumJitter.delayMillis(1));
        assertEquals(400, minimumJitter.delayMillis(3));
        assertEquals(500, minimumJitter.delayMillis(20));

        ServerRetryPolicy maximumJitter = new ServerRetryPolicy(100, 1_000, () -> 0.999999);
        assertEquals(100, maximumJitter.delayMillis(0));
        assertEquals(1_000, maximumJitter.delayMillis(20));
    }

    @Test
    void jitterStaysWithinBothConfiguredBoundsEvenWhenTheWindowIsNarrow() {
        for (double sample : new double[] {0.0, 0.5, Math.nextDown(1.0)}) {
            ServerRetryPolicy fixed = new ServerRetryPolicy(250, 250, () -> sample);
            ServerRetryPolicy narrow = new ServerRetryPolicy(251, 300, () -> sample);
            for (int retry : new int[] {0, 1, 2, Integer.MAX_VALUE}) {
                assertEquals(250, fixed.delayMillis(retry));
                long delay = narrow.delayMillis(retry);
                assertTrue(delay >= 251 && delay <= 300, "retry " + retry + " gave " + delay + " ms");
            }
        }
    }

    @Test
    void aHugeRetryNumberStaysAtTheCapAndInvalidInputsAreRefused() {
        assertEquals(500, new ServerRetryPolicy(100, 1_000, () -> 0.0).delayMillis(Integer.MAX_VALUE),
                "growth stops at the cap instead of overflowing");
        assertThrows(IllegalArgumentException.class,
                () -> new ServerRetryPolicy(100, 1_000, () -> 0.0).delayMillis(-1));
        for (double sample : new double[] {-0.1, 1.0}) {
            assertThrows(IllegalStateException.class,
                    () -> new ServerRetryPolicy(100, 1_000, () -> sample).delayMillis(0), Double.toString(sample));
        }
    }

    @Test
    void cancellingBackoffCancelsItsScheduledWakeUp() throws Exception {
        try (var scheduler = new ScheduledThreadPoolExecutor(1)) {
            scheduler.setRemoveOnCancelPolicy(true);
            ServerRetryPolicy policy = new ServerRetryPolicy(10_000, 10_000, () -> 0.0);
            var delay = policy.delay(scheduler, 0);
            assertEquals(1, scheduler.getQueue().size(), "the backoff schedules one wake-up");

            assertTrue(delay.cancel(false));

            assertTrue(delay.isCancelled());
            assertEquals(0, scheduler.getQueue().size(),
                    "a cancelled backoff must not leave a wake-up behind to run later");
        }
    }
}
