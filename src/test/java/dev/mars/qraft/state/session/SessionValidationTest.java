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

package dev.mars.qraft.state.session;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Verifies the defaults and rejected fields of a session before replication.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-12-30
 * @version 1.0
 */
class SessionValidationTest {
    @Test
    void anOmittedNameAndDurationsRepresentAnUnnamedSessionWithoutTimers() {
        Session session = session("id", "host", null, null);
        assertEquals("", session.name());
        assertEquals(Duration.ZERO, session.ttl());
        assertEquals(Duration.ZERO, session.lockDelay());
    }

    @Test
    void everySessionNeedsAnIdentityAndNonnegativeDurations() {
        for (String missing : new String[] {null, "  "}) {
            assertThrows(IllegalArgumentException.class, () -> session(missing, "host", null, null));
            assertThrows(IllegalArgumentException.class, () -> session("id", missing, null, null));
            assertThrows(IllegalArgumentException.class, () -> SessionCommand.destroy(missing, Instant.EPOCH));
        }
        Duration negative = Duration.ofNanos(-1);
        assertThrows(IllegalArgumentException.class, () -> session("id", "host", negative, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> session("id", "host", Duration.ZERO, negative));
    }

    private static Session session(String id, String node, Duration ttl, Duration delay) {
        return new Session(id, node, null, SessionBehavior.RELEASE, ttl, delay, 0, Instant.EPOCH);
    }
}
