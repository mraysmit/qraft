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

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Test helper checking a bounded history of one initially absent service instance or KV key against a
 * sequential specification. No Qraft data type, state machine, clock or log index from a write reply is
 * used to order calls. Conditional writes use only a previously read version or zero for create.
 *
 * @author Mark Andrew Ray-Smith Cityline Ltd
 * @since 2027-01-01
 * @version 1.0
 */
final class LinearHistoryHelper {
    enum Kind { READ, CAS, REMOVE, ACQUIRE, RELEASE, EXPIRE }
    enum Outcome { OBSERVED, APPLIED, REFUSED, UNKNOWN }

    record View(String value, long version, String holder, long locks) {
        static final View EMPTY = new View(null, 0, null, 0);
    }

    record Request(Kind kind, String value, long expected, String session) {
        static Request read() { return new Request(Kind.READ, null, 0, null); }
        static Request cas(long version, String value) { return new Request(Kind.CAS, value, version, null); }
        static Request remove(long version) { return new Request(Kind.REMOVE, null, version, null); }
        static Request acquire(String id, String value) { return new Request(Kind.ACQUIRE, value, 0, id); }
        static Request release(String id, String value) { return new Request(Kind.RELEASE, value, 0, id); }
        static Request expire(String id) { return new Request(Kind.EXPIRE, null, 0, id); }
    }

    record Call(long start, long finish, Request request, Outcome outcome, View observation) {
        Call {
            if (start >= finish || (request.kind() == Kind.READ) != (outcome == Outcome.OBSERVED)
                    || (outcome == Outcome.OBSERVED) != (observation != null) || request.expected() < 0) {
                throw new IllegalArgumentException("Invalid call interval or response");
            }
        }
    }

    // After a successful mutation the next version is fresh but opaque until a read exposes it.
    private record State(View item, long highestVersion) {
        State apply(Call call) {
            Request op = call.request();
            if (op.kind() == Kind.READ) {
                View actual = call.observation();
                if (item.version() != -1) return item.equals(actual) ? this : null;
                if (actual.version() <= highestVersion) return null;
                View bound = new View(item.value(), actual.version(), item.holder(), item.locks());
                return bound.equals(actual) ? new State(bound, actual.version()) : null;
            }

            boolean held = item.holder() != null;
            boolean allowed = switch (op.kind()) {
                case CAS -> item.version() == op.expected();
                case REMOVE -> item.version() == op.expected() && op.expected() > 0;
                case ACQUIRE -> !held || item.holder().equals(op.session());
                case RELEASE, EXPIRE -> held && item.holder().equals(op.session());
                case READ -> throw new AssertionError();
            };
            if (call.outcome() == Outcome.REFUSED) return allowed ? null : this;
            if (!allowed) return null;
            View next = switch (op.kind()) {
                case CAS -> new View(op.value(), -1, item.holder(), item.locks());
                case REMOVE -> View.EMPTY;
                case ACQUIRE -> new View(op.value(), -1, op.session(), item.locks() + (held ? 0 : 1));
                case RELEASE -> new View(op.value(), -1, null, item.locks());
                case EXPIRE -> new View(item.value(), -1, null, item.locks());
                case READ -> throw new AssertionError();
            };
            return new State(next, highestVersion);
        }
    }

    private record Search(long remaining, State state) { }

    private LinearHistoryHelper() { }

    static boolean admits(List<Call> history) {
        List<Call> calls = List.copyOf(history);
        if (calls.isEmpty() || calls.size() > 32) throw new IllegalArgumentException("Expected 1 to 32 calls");
        long[] before = new long[calls.size()];
        long optional = 0;
        for (int i = 0; i < calls.size(); i++) {
            Call prior = calls.get(i);
            if (prior.outcome() == Outcome.UNKNOWN) {
                // A lost answer leaves the operation pending. It can take effect once, even after the
                // caller heard the timeout, or never. It cannot take effect before its invocation.
                optional |= 1L << i;
                continue;
            }
            for (int j = 0; j < calls.size(); j++) {
                if (prior.finish() < calls.get(j).start()) before[j] |= 1L << i;
            }
        }
        return search(calls, before, optional, new Search((1L << calls.size()) - 1, new State(View.EMPTY, 0)),
                new HashSet<>());
    }

    private static boolean search(List<Call> calls, long[] before, long optional, Search at, Set<Search> visited) {
        if ((at.remaining() & ~optional) == 0) return true;
        if (!visited.add(at)) return false;
        for (long choices = at.remaining(); choices != 0; choices &= choices - 1) {
            int i = Long.numberOfTrailingZeros(choices);
            if ((before[i] & at.remaining()) != 0) continue;
            State next = at.state().apply(calls.get(i));
            if (next != null && search(calls, before, optional,
                    new Search(at.remaining() & ~(1L << i), next), visited)) return true;
        }
        return false;
    }
}
