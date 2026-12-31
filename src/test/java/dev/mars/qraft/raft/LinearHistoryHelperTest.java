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

import org.junit.jupiter.api.Test;

import java.util.List;

import static dev.mars.qraft.raft.LinearHistoryHelper.Call;
import static dev.mars.qraft.raft.LinearHistoryHelper.Outcome.*;
import static dev.mars.qraft.raft.LinearHistoryHelper.Request.*;
import static dev.mars.qraft.raft.LinearHistoryHelper.View;
import static dev.mars.qraft.raft.LinearHistoryHelper.admits;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Known legal and impossible histories to independently test real-time order, conditional writes,
 * lock ownership and the ambiguity of a lost reply. Each invalid history changes a visible outcome.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2027-01-01
 * @version 1.0
 */
class LinearHistoryHelperTest {
    private static final View A = new View("a", 7, null, 0);
    private static final Call CREATE = new Call(1, 2, cas(0, "a"), APPLIED, null);
    private static final Call READ = new Call(3, 4, read(), OBSERVED, A);

    @Test
    void aReadCanPrecedeAnOverlappingCreateButCannotMissAnAcknowledgedOne() {
        var absent = new Call(2, 3, read(), OBSERVED, View.EMPTY);
        assertTrue(admits(List.of(new Call(1, 4, cas(0, "a"), APPLIED, null), absent)));
        assertFalse(admits(List.of(CREATE, new Call(3, 4, read(), OBSERVED, View.EMPTY))));
        assertFalse(admits(List.of(READ, new Call(5, 6, cas(0, "a"), APPLIED, null))));
        assertThrows(IllegalArgumentException.class, () -> admits(List.of()));
        assertThrows(IllegalArgumentException.class, () -> new Call(2, 1, read(), OBSERVED, A));
    }

    @Test
    void aConflictCanReturnFirstButTwoWinnersOrTwoLosersAreImpossible() {
        var winner = new Call(6, 8, cas(7, "b"), APPLIED, null);
        var loser = new Call(5, 7, remove(7), REFUSED, null);
        var result = new Call(9, 10, read(), OBSERVED, new View("b", 10, null, 0));
        assertTrue(admits(List.of(CREATE, READ, loser, winner, result)));
        assertFalse(admits(List.of(CREATE, READ, new Call(5, 7, remove(7), APPLIED, null), winner)));
        assertFalse(admits(List.of(CREATE, READ, loser, new Call(6, 8, cas(7, "b"), REFUSED, null))));
        assertFalse(admits(List.of(CREATE, READ, winner, new Call(9, 10, read(), OBSERVED, A))));
    }

    @Test
    void anUnknownWriteMayCommitLateOrNeverButItCannotReappearAfterDeletion() {
        var lost = new Call(1, 2, cas(0, "a"), UNKNOWN, null);
        var empty = new Call(3, 4, read(), OBSERVED, View.EMPTY);
        var seen = new Call(5, 6, read(), OBSERVED, A);
        var deleted = new Call(7, 8, remove(7), APPLIED, null);
        assertTrue(admits(List.of(lost, empty)));
        assertTrue(admits(List.of(lost, empty, seen, deleted)));
        assertFalse(admits(List.of(lost, empty, seen, deleted,
                new Call(9, 10, read(), OBSERVED, new View("a", 9, null, 0)))));
        assertFalse(admits(List.of(READ, new Call(5, 6, cas(0, "a"), UNKNOWN, null))));
    }

    @Test
    void aDeletedIdentityCannotReuseItsVersionAndAnUnchangedRecordCannotChangeVersions() {
        var deleted = new Call(5, 6, remove(7), APPLIED, null);
        var recreated = new Call(7, 8, cas(0, "a"), APPLIED, null);
        var fresh = new Call(9, 10, read(), OBSERVED, new View("a", 11, null, 0));
        assertTrue(admits(List.of(CREATE, READ, deleted, recreated, fresh)));
        assertFalse(admits(List.of(CREATE, READ, fresh)));
        assertFalse(admits(List.of(CREATE, READ, deleted, recreated, new Call(9, 10, read(), OBSERVED, A))));
    }

    @Test
    void oneSessionAloneOwnsTheKeyUntilReleaseOrExpiry() {
        var first = new Call(1, 3, acquire("s1", "a"), APPLIED, null);
        var rival = new Call(2, 4, acquire("s2", "b"), APPLIED, null);
        var expiry = new Call(5, 6, expire("s1"), APPLIED, null);
        var second = new Call(7, 8, acquire("s2", "b"), APPLIED, null);
        var current = new Call(9, 10, read(), OBSERVED, new View("b", 22, "s2", 2));
        assertTrue(admits(List.of(first, expiry, second, current)));
        assertFalse(admits(List.of(first, rival)));
        assertFalse(admits(List.of(first, new Call(4, 5, release("s2", "b"), APPLIED, null))));
        assertFalse(admits(List.of(first, expiry, second,
                new Call(9, 10, read(), OBSERVED, new View("b", 22, "s2", 1)))));
        assertFalse(admits(List.of(first, expiry, second,
                new Call(9, 10, read(), OBSERVED, new View("b", 22, "s1", 2)))));
    }
}
