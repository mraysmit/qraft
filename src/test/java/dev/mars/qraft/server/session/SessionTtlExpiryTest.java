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

package dev.mars.qraft.server.session;

import dev.mars.qraft.common.Node;
import dev.mars.qraft.raft.RaftCommand;
import dev.mars.qraft.raft.RaftCommandResult;
import dev.mars.qraft.server.health.ManualExpiryTimeHelper;
import dev.mars.qraft.state.NodeCommand;
import dev.mars.qraft.state.QraftStateStore;
import dev.mars.qraft.state.kv.KvCommand;
import dev.mars.qraft.state.kv.KvScope;
import dev.mars.qraft.state.session.Session;
import dev.mars.qraft.state.session.SessionBehavior;
import dev.mars.qraft.state.session.SessionCommand;
import dev.mars.qraft.testing.fault.InjectedFaultFixture;
import dev.mars.qraft.testing.fault.IntentionalErrorFixture;
import dev.mars.qraft.testing.fault.IntentionalErrorsHelper;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests session TTLs on the leader (sessions list, decision 2, Phase 2), as Consul's {@code session_ttl.go}: a timer at
 * twice the TTL, from the session's creation or renewal, or from this server's leadership; a renewal resets it and is
 * not replicated; a lapsed session is destroyed through Raft at the leader's time; a session without a TTL never
 * lapses; and only the leader renews. A scan must respect renewals and leadership changes while it waits for Raft.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2026-11-08
 * @version 1.0
 */
class SessionTtlExpiryTest {
    private static final Instant START = Instant.parse("2026-11-08T12:00:00Z");
    private static final Duration TTL = Duration.ofSeconds(10);
    private final ManualExpiryTimeHelper time = new ManualExpiryTimeHelper(START);
    private final QraftStateStore store = new QraftStateStore();
    private final List<SessionCommand.Destroy> destroyed = new ArrayList<>();
    private long index;

    private CompletableFuture<RaftCommandResult<?>> propose(RaftCommand command) {
        if (command instanceof SessionCommand.Destroy destroy) destroyed.add(destroy);
        RaftCommandResult<?> result = store.apply(command);
        store.setLastAppliedIndex(++index);
        return CompletableFuture.completedFuture(result);
    }

    @Test
    void aNonpositiveScanIntervalCannotScheduleWork() {
        for (Duration interval : List.of(Duration.ZERO, Duration.ofNanos(-1))) {
            assertThrows(IllegalArgumentException.class,
                    () -> new SessionTtlExpiry(store.getSessions(), this::propose, time, time, interval));
        }
        assertEquals(0, time.pendingTasks());
    }

    @RepeatedTest(3)
    void closingDuringAPendingLapsePreventsTheNextSubmissionAndEveryNewTimer() {
        CompletableFuture<Void> first = new CompletableFuture<>();
        List<String> submitted = new ArrayList<>();
        SessionTtlExpiry expiry = holdFirstLapse(submitted, first);
        try {
            session("a", TTL);
            session("b", TTL);
            expiry.leadershipChanged(true);
            expiry.leadershipChanged(true);
            assertEquals(1, time.pendingTasks());
            time.advance(TTL.multipliedBy(2));
            assertEquals(1, submitted.size());
        } finally {
            expiry.close();
            first.complete(null);
        }
        expiry.leadershipChanged(true);
        assertTrue(expiry.timers().isEmpty());
        assertThrows(IllegalStateException.class, () -> expiry.renew("a"));
        time.advance(TTL.multipliedBy(4));
        assertEquals(1, submitted.size());
        assertEquals(1, store.getSessions().list().size());
        assertEquals(0, time.pendingTasks());
    }

    @RepeatedTest(3)
    void aRefusedLapseIsRetriedAtTheNextScan() {
        IntentionalErrorsHelper.expect(IntentionalErrorFixture.SESSION_LAPSE_REFUSED, 1);
        verifyRetry(false);
    }

    @RepeatedTest(3)
    void aSynchronousFailureIsRetriedAtTheNextScan() {
        IntentionalErrorsHelper.expect(IntentionalErrorFixture.SESSION_LAPSE_SUBMISSION_WARNING, 1);
        verifyRetry(true);
    }

    private void verifyRetry(boolean throwOnSubmit) {
        List<Instant> attempts = new ArrayList<>();
        try (SessionTtlExpiry expiry = expiry(command -> {
            attempts.add(assertInstanceOf(SessionCommand.Destroy.class, command).at());
            if (attempts.size() > 1) return propose(command);
            if (throwOnSubmit) {
                throw new InjectedFaultFixture(IntentionalErrorFixture.SESSION_LAPSE_SUBMISSION_FAILURE,
                        "First session lapse submission unavailable");
            }
            return CompletableFuture.completedFuture(new RaftCommandResult.Refused<>("not_leader",
                    "Session lapse refused"));
        })) {
            lock("retry");
            expiry.leadershipChanged(true);
            time.advance(TTL.multipliedBy(2));
            Instant due = time.instant();
            assertEquals("retry", holder("retry"));
            assertEquals(1, time.pendingTasks());
            time.advance(Duration.ofSeconds(1).minusNanos(1));
            assertEquals(List.of(due), attempts);
            time.advance(Duration.ofNanos(1));
            assertEquals(List.of(due, due.plusSeconds(1)), attempts);
            assertTrue(store.getSessions().get("retry").isEmpty());
            assertNull(holder("retry"));
        }
        assertEquals(0, time.pendingTasks());
    }


    private SessionTtlExpiry expiry() {
        return expiry(this::propose);
    }

    private SessionTtlExpiry expiry(Function<RaftCommand, CompletableFuture<RaftCommandResult<?>>> submit) {
        propose(NodeCommand.register(Node.of("host-a", "10.0.0.1", null, null, Map.of()), START));
        return new SessionTtlExpiry(store.getSessions(), submit, time, time, Duration.ofSeconds(1));
    }

    private void session(String id, Duration ttl) {
        propose(SessionCommand.create(new Session(id, "host-a", id, SessionBehavior.RELEASE, ttl, Duration.ZERO, 0,
                time.instant())));
    }

    /** Hold the first proposal before application. Later proposals apply immediately on the same thread. */
    private SessionTtlExpiry holdFirstLapse(List<String> submitted, CompletableFuture<Void> resume) {
        return expiry(command -> {
            submitted.add(assertInstanceOf(SessionCommand.Destroy.class, command).id());
            if (submitted.size() == 1) return resume.thenCompose(ignored -> propose(command));
            return propose(command);
        });
    }

    @Test
    void aDelayedExpiryCannotSpendTheNextSessionsLockDelay() {
        List<String> submitted = new ArrayList<>();
        CompletableFuture<Void> resume = new CompletableFuture<>();
        try (SessionTtlExpiry expiry = holdFirstLapse(submitted, resume)) {
            expiry.leadershipChanged(true);
            for (String id : List.of("one", "two")) {
                propose(SessionCommand.create(new Session(id, "host-a", id, SessionBehavior.RELEASE,
                        TTL, Duration.ofSeconds(1), 0, time.instant())));
                assertEquals(new RaftCommandResult.Success<>(true), propose(KvCommand.lock(KvScope.DEFAULT,
                        id, new byte[0], 0, id, time.instant())).join());
            }
            session("new", Duration.ZERO);
            time.advance(TTL.multipliedBy(2));
            assertEquals(1, submitted.size());
            time.advance(Duration.ofSeconds(3));
            resume.complete(null);
            assertEquals(2, destroyed.size());
            String key = submitted.get(1);
            assertEquals(time.instant(), destroyed.get(1).at());
            Instant until = time.instant().plusSeconds(1);
            QraftStateStore reopened = new QraftStateStore();
            reopened.restoreSnapshot(store.takeSnapshot());
            for (var state : List.of(store, reopened)) {
                assertEquals(new RaftCommandResult.Success<>(false), state.apply(KvCommand.lock(
                        KvScope.DEFAULT, key, new byte[0], 0, "new", until.minusNanos(1))));
                assertEquals(new RaftCommandResult.Success<>(true), state.apply(KvCommand.lock(
                        KvScope.DEFAULT, key, new byte[0], 0, "new", until)));
            }
        }
    }

    private void lock(String id) {
        session(id, TTL);
        assertEquals(new RaftCommandResult.Success<>(true),
                propose(KvCommand.lock(KvScope.DEFAULT, id, new byte[0], 0, id, time.instant())).join());
    }

    private String holder(String key) {
        return store.getKv().get(KvScope.DEFAULT, key).orElseThrow().session();
    }

    @RepeatedTest(3)
    void aRenewalWhileTheFirstLapseIsPendingKeepsTheOtherSessionAndItsLockUntilTheNewDeadline() {
        List<String> submitted = new ArrayList<>();
        CompletableFuture<Void> resume = new CompletableFuture<>();
        try (SessionTtlExpiry expiry = holdFirstLapse(submitted, resume)) {
            expiry.leadershipChanged(true);
            lock("s1");
            lock("s2");
            time.advance(TTL.multipliedBy(2));

            assertEquals(1, submitted.size());
            String first = submitted.getFirst();
            String other = first.equals("s1") ? "s2" : "s1";
            assertEquals(first, holder(first));
            assertEquals(other, expiry.renew(other).orElseThrow().id());
            Instant now = time.instant();
            var timer = new SessionTtlExpiry.Timer(now, now.plus(TTL.multipliedBy(2)));
            assertEquals(timer, expiry.timers().orElseThrow().get(other));

            resume.complete(null);
            assertAll(
                    () -> assertEquals(List.of(first), submitted, "the old scan must skip the renewed session"),
                    () -> assertTrue(store.getSessions().get(first).isEmpty()),
                    () -> assertNull(holder(first)),
                    () -> assertTrue(store.getSessions().get(other).isPresent()),
                    () -> assertEquals(other, holder(other)),
                    () -> assertEquals(Map.of(other, timer), expiry.timers().orElseThrow()));

            time.advance(Duration.ofSeconds(19));
            assertEquals(other, holder(other));
            time.advance(Duration.ofSeconds(1));
            assertEquals(List.of(first, other), submitted);
            assertEquals(timer.expiresAt(), destroyed.getLast().at());
            assertTrue(store.getSessions().get(other).isEmpty());
            assertNull(holder(other));
        }
    }

    @RepeatedTest(3)
    void aScanFromAnEarlierLeadershipCannotContinueWhenItsFirstLapseCommits() {
        List<String> submitted = new ArrayList<>();
        CompletableFuture<Void> resume = new CompletableFuture<>();
        try (SessionTtlExpiry expiry = holdFirstLapse(submitted, resume)) {
            expiry.leadershipChanged(true);
            lock("s1");
            lock("s2");
            time.advance(TTL.multipliedBy(2));
            assertEquals(1, submitted.size());
            String first = submitted.getFirst();
            String other = first.equals("s1") ? "s2" : "s1";

            expiry.leadershipChanged(false);
            expiry.leadershipChanged(true);
            resume.complete(null);
            assertEquals(List.of(first), submitted);
            assertNull(holder(first));
            assertEquals(other, holder(other));
            assertEquals(1, time.pendingTasks(), "only the current leader's scan is armed");
            time.advance(TTL.multipliedBy(2));
            assertEquals(List.of(first, other), submitted);
            assertNull(holder(other));
        }
    }

    @RepeatedTest(3)
    void aSessionCannotBeRenewedOnceItsOwnLapseHasBeenSubmitted() {
        List<String> submitted = new ArrayList<>();
        CompletableFuture<Void> resume = new CompletableFuture<>();
        try (SessionTtlExpiry expiry = holdFirstLapse(submitted, resume)) {
            expiry.leadershipChanged(true);
            lock("s1");
            time.advance(TTL.multipliedBy(2));
            assertEquals(List.of("s1"), submitted);
            assertEquals("s1", holder("s1"));

            Optional<Session> renewal = expiry.renew("s1");
            resume.complete(null);
            assertTrue(store.getSessions().get("s1").isEmpty());
            assertNull(holder("s1"));
            assertTrue(renewal.isEmpty(), "the leader acknowledged a renewal it could no longer honour");
        }
    }

    @Test
    void aSessionThatIsNotRenewedLapsesAtTwiceItsTtlAndIsDestroyedAtTheLeadersTime() {
        SessionTtlExpiry expiry = expiry();
        expiry.leadershipChanged(true);
        session("s1", TTL);

        time.advance(Duration.ofSeconds(19));
        assertTrue(store.getSessions().get("s1").isPresent(), "within twice the TTL");
        time.advance(Duration.ofSeconds(2));

        assertEquals(Optional.empty(), store.getSessions().get("s1"));
        assertEquals(1, destroyed.size());
        assertTrue(!destroyed.getFirst().at().isBefore(START.plusSeconds(20)), "stamped with the leader's time");
        assertEquals(SessionCommand.Cause.TTL, destroyed.getFirst().cause(),
                "a lapse is recorded as one (Sessions, Locks and Watches list, decision 3)");
    }

    @Test
    void aRenewalResetsTheTimerAndASessionWithoutATtlNeverLapses() {
        SessionTtlExpiry expiry = expiry();
        expiry.leadershipChanged(true);
        session("s1", TTL);
        session("forever", Duration.ZERO);

        time.advance(Duration.ofSeconds(15));
        assertEquals("s1", expiry.renew("s1").orElseThrow().id());
        time.advance(Duration.ofSeconds(15));
        assertTrue(store.getSessions().get("s1").isPresent(), "twice the TTL has not passed since the renewal");
        time.advance(Duration.ofSeconds(6));
        assertEquals(Optional.empty(), store.getSessions().get("s1"));

        time.advance(Duration.ofHours(1));
        assertTrue(store.getSessions().get("forever").isPresent());
        assertEquals(Optional.empty(), expiry.renew("absent"), "a session that does not exist is not renewed");
    }

    @Test
    void aNewLeaderGivesEverySessionTwiceItsTtlAndOnlyTheLeaderRenews() {
        SessionTtlExpiry expiry = expiry();
        session("s1", TTL);
        assertThrows(IllegalStateException.class, () -> expiry.renew("s1"), "a follower does not renew");

        time.advance(Duration.ofMinutes(5));
        expiry.leadershipChanged(true);
        time.advance(Duration.ofSeconds(19));
        assertTrue(store.getSessions().get("s1").isPresent(), "a new leader starts it again at twice the TTL");
        time.advance(Duration.ofSeconds(2));
        assertEquals(Optional.empty(), store.getSessions().get("s1"));

        expiry.leadershipChanged(false);
        session("s2", TTL);
        time.advance(Duration.ofMinutes(5));
        assertTrue(store.getSessions().get("s2").isPresent(), "nothing lapses while this server does not lead");
        expiry.close();
    }

    /** The leader answers each session's timer (UI-6 Sessions, Locks and Watches list, decision 2); a follower none. */
    @Test
    void theLeaderAnswersEachSessionsTimerAndAFollowerNone() {
        SessionTtlExpiry expiry = expiry();
        session("s1", TTL);
        session("forever", Duration.ZERO);
        assertEquals(Optional.empty(), expiry.timers(), "a follower keeps no timers");

        time.advance(Duration.ofMinutes(5));
        expiry.leadershipChanged(true);
        Instant leading = time.instant();
        assertEquals(Optional.of(Map.of("s1", new SessionTtlExpiry.Timer(null, leading.plus(TTL.multipliedBy(2))))),
                expiry.timers(), "twice the TTL from the leadership's start, unrenewed, and none without a TTL");

        time.advance(Duration.ofSeconds(5));
        Instant renewed = time.instant();
        expiry.renew("s1");
        assertEquals(Optional.of(Map.of("s1", new SessionTtlExpiry.Timer(renewed, renewed.plus(TTL.multipliedBy(2))))),
                expiry.timers(), "a renewal moves the deadline");

        session("s2", TTL);
        assertEquals(time.instant().plus(TTL.multipliedBy(2)), expiry.timers().orElseThrow().get("s2").expiresAt(),
                "a session created while leading, before the next check");

        expiry.leadershipChanged(false);
        assertEquals(Optional.empty(), expiry.timers(), "no timers once the leadership is lost");
        expiry.close();
    }
}
