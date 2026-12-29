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

package dev.mars.qraft.server.acl;

import dev.mars.qraft.raft.RaftCommand;
import dev.mars.qraft.raft.RaftCommandResult;
import dev.mars.qraft.server.health.ManualExpiryTimeHelper;
import dev.mars.qraft.state.AclCommand;
import dev.mars.qraft.state.acl.AclSecrets;
import dev.mars.qraft.state.acl.AclState;
import dev.mars.qraft.state.acl.AclToken;
import dev.mars.qraft.state.acl.AclView;
import dev.mars.qraft.testing.fault.InjectedFaultFixture;
import dev.mars.qraft.testing.fault.IntentionalErrorFixture;
import dev.mars.qraft.testing.fault.IntentionalErrorsHelper;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the leader's deletion of expired tokens (ACL list, Phase 8), after Consul's {@code reapExpiredACLTokens} and on
 * the pattern of {@code LeaderHealthExpiry}: while this server leads, at each interval, the tokens whose expiry has
 * passed by the leader's clock are deleted through the replicated command, in batches; nothing is proposed when none
 * has expired, or once leadership ends.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-11-07
 * @version 1.0
 */
class AclTokenExpiryTest {
    private static final Instant START = Instant.parse("2026-11-07T10:00:00Z");
    private static final Duration INTERVAL = Duration.ofSeconds(30);
    private static final Duration FIRST_EXPIRY = Duration.ofMinutes(1);

    private final ManualExpiryTimeHelper time = new ManualExpiryTimeHelper(START);
    private final AclState state = new AclState();
    private final List<AclCommand.DeleteExpiredTokens> proposed = new ArrayList<>();

    @Test
    void whileLeadingTheExpiredTokensAreDeletedAtEachInterval() {
        String first = token(Duration.ofMinutes(1));
        String second = token(Duration.ofMinutes(2));
        String lasting = token(null);
        AclTokenExpiry expiry = expiry(AclTokenExpiry.BATCH_SIZE);

        expiry.leadershipChanged(true);
        time.runDue();
        assertTrue(proposed.isEmpty(), "nothing has expired yet");

        time.advance(Duration.ofSeconds(60));
        assertEquals(List.of(List.of(first)), deleted());
        assertTrue(AclView.of(state).token(first).isEmpty());
        assertTrue(AclView.of(state).token(second).isPresent());

        time.advance(Duration.ofSeconds(60));
        assertEquals(List.of(List.of(first), List.of(second)), deleted());
        assertTrue(AclView.of(state).token(lasting).isPresent(), "a token without an expiry stays");
        assertEquals(START.plusSeconds(120), proposed.getLast().asOf(), "stamped with the leader's time");
    }

    @Test
    void manyExpiredTokensAreDeletedInBatches() {
        List<String> expired = new ArrayList<>();
        for (int i = 0; i < 5; i++) expired.add(token(Duration.ofMinutes(1)));
        AclTokenExpiry expiry = expiry(2);
        expiry.leadershipChanged(true);

        time.advance(Duration.ofMinutes(1));

        assertEquals(List.of(2, 2, 1), deleted().stream().map(List::size).toList());
        assertTrue(expired.stream().allMatch(id -> AclView.of(state).token(id).isEmpty()));
    }

    @Test
    void nothingIsProposedOnceLeadershipEnds() {
        token(Duration.ofMinutes(1));
        AclTokenExpiry expiry = expiry(AclTokenExpiry.BATCH_SIZE);
        expiry.leadershipChanged(true);
        expiry.leadershipChanged(false);

        time.advance(Duration.ofMinutes(5));

        assertTrue(proposed.isEmpty());
        expiry.leadershipChanged(true);
        time.runDue();
        assertEquals(1, proposed.size(), "a new leadership deletes what expired meanwhile");
        expiry.close();
    }

    @RepeatedTest(3)
    void anOldFullBatchCannotContinueAfterLeadershipReturns() {
        finishOldBatch(true);
    }

    @RepeatedTest(3)
    void aRefusedOldBatchCannotScheduleARetryInTheNewLeadership() {
        IntentionalErrorsHelper.expect(IntentionalErrorFixture.ACL_EXPIRY_BATCH_REFUSED, 1);
        finishOldBatch(false);
    }

    private void finishOldBatch(boolean commit) {
        Set<String> expired = Set.of(token(FIRST_EXPIRY), token(FIRST_EXPIRY));
        String lasting = token(null);
        CompletableFuture<RaftCommandResult<?>> held = new CompletableFuture<>();
        try (AclTokenExpiry expiry = new AclTokenExpiry(AclView.of(state), command -> {
            if (!proposed.isEmpty()) return apply(command);
            proposed.add(assertInstanceOf(AclCommand.DeleteExpiredTokens.class, command));
            return held;
        }, time, time, INTERVAL, 1)) {
            expiry.leadershipChanged(true);
            time.advance(FIRST_EXPIRY);
            assertEquals(1, proposed.size());
            AclCommand.DeleteExpiredTokens first = proposed.getFirst();
            assertEquals(1, first.accessorIds().size());
            String selected = first.accessorIds().getFirst();
            assertTrue(expired.contains(selected));
            assertEquals(0, time.pendingTasks());

            expiry.leadershipChanged(false);
            time.advance(INTERVAL);
            expiry.leadershipChanged(true);
            // The next leadership has armed its immediate scan, but that scan has not run.
            held.complete(commit ? state.deleteExpiredTokens(first.asOf(), first.accessorIds())
                    : new RaftCommandResult.Refused<>("not_leader", "Old ACL expiry batch refused"));
            assertEquals(1, proposed.size(), "the old scan must not propose a second batch");
            assertEquals(1, time.pendingTasks(), "only the new leadership owns a timer");
            assertEquals(time.instant(), time.nextTaskAt());
            assertEquals(commit, AclView.of(state).token(selected).isEmpty());

            time.runDue();
            List<String> retried = proposed.stream().skip(1).flatMap(batch -> batch.accessorIds().stream()).toList();
            assertEquals(expired.stream().filter(id -> !commit || !id.equals(selected)).sorted().toList(),
                    retried.stream().sorted().toList());
            assertTrue(proposed.stream().skip(1).allMatch(batch -> batch.asOf().equals(time.instant())));
            assertTrue(expired.stream().allMatch(id -> AclView.of(state).token(id).isEmpty()));
            assertTrue(AclView.of(state).token(lasting).isPresent());
            assertEquals(1, time.pendingTasks());
        }
        assertEquals(0, time.pendingTasks());
    }

    @RepeatedTest(3)
    void aFailedSubmissionRetriesAtTheNextIntervalWithANewExpiryCutoff() {
        String first = token(FIRST_EXPIRY);
        String later = token(FIRST_EXPIRY.plus(INTERVAL));
        String lasting = token(null);
        IntentionalErrorsHelper.expect(IntentionalErrorFixture.ACL_EXPIRY_SUBMISSION_WARNING, 1);
        try (AclTokenExpiry expiry = new AclTokenExpiry(AclView.of(state), command -> {
            if (!proposed.isEmpty()) return apply(command);
            proposed.add(assertInstanceOf(AclCommand.DeleteExpiredTokens.class, command));
            throw new InjectedFaultFixture(IntentionalErrorFixture.ACL_EXPIRY_SUBMISSION_FAILURE,
                    "First ACL expiry submission unavailable");
        }, time, time, INTERVAL, 2)) {
            expiry.leadershipChanged(true);
            time.advance(FIRST_EXPIRY);
            assertEquals(List.of(List.of(first)), deleted());
            assertTrue(AclView.of(state).token(first).isPresent());
            assertEquals(START.plus(FIRST_EXPIRY).plus(INTERVAL), time.nextTaskAt());
            time.advance(INTERVAL.minusNanos(1));
            assertEquals(1, proposed.size());
            time.advance(Duration.ofNanos(1));
            assertEquals(2, proposed.size());
            assertEquals(time.instant(), proposed.getLast().asOf());
            assertEquals(Set.of(first, later), Set.copyOf(proposed.getLast().accessorIds()));
            assertTrue(AclView.of(state).token(first).isEmpty());
            assertTrue(AclView.of(state).token(later).isEmpty());
            assertTrue(AclView.of(state).token(lasting).isPresent());
        }
        assertEquals(0, time.pendingTasks());
    }

    private AclTokenExpiry expiry(int batchSize) {
        return new AclTokenExpiry(AclView.of(state), this::apply, time, time, INTERVAL, batchSize);
    }

    private CompletableFuture<RaftCommandResult<?>> apply(RaftCommand command) {
        AclCommand.DeleteExpiredTokens deletion = assertInstanceOf(AclCommand.DeleteExpiredTokens.class, command);
        proposed.add(deletion);
        return CompletableFuture.completedFuture(state.deleteExpiredTokens(deletion.asOf(), deletion.accessorIds()));
    }

    private List<List<String>> deleted() {
        return proposed.stream().map(AclCommand.DeleteExpiredTokens::accessorIds).toList();
    }

    /** A token created now, expiring after {@code ttl}, or never; returns its accessor ID. */
    private String token(Duration ttl) {
        String accessor = UUID.randomUUID().toString();
        assertInstanceOf(RaftCommandResult.Success.class, state.createToken(new AclToken(accessor,
                AclSecrets.hash(UUID.randomUUID().toString()), "", List.of(), List.of(), List.of(), List.of(), START,
                ttl == null ? null : START.plus(ttl), false)));
        return accessor;
    }
}
