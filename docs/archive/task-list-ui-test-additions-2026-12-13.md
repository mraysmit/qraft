# Task List: UI Test Additions

**Date:** 2026-12-13
**Status:** Complete and archived on 2026-12-13, uncommitted. At the owner's word of 2026-12-13, "add more tests to
the UI".
**Last updated:** 2026-12-13 (written; steps 1 to 5 done; the default suite and the browser test passed locally;
archived)
**Standards:** [`PROJECT_STANDARDS.md`](../PROJECT_STANDARDS.md)

## 1. Goal

More of the administrative interface under test, where the tests that existed left it least covered: the paths no
Vitest test reached, the browser test's few views, and the one answer the contract test did not check, the live
event stream.

## 2. Decisions

Taken under the working rule "where options remain, take the recommended one, say so, and record it as reversible".

1. **Three places, in this order:** the Vitest gaps a fresh measurement named (lines 99.4%, branches 90.1%); two more
   browser journeys, every view and a key changed through the interface; and the event stream in the contract test.
2. **The browser journeys share one cluster and one browser, signed in once,** each with a console of its own, drained
   before it starts, and a screenshot of its own if it fails.
3. **An expected console error is declared in its journey, by a pattern matched whole,** never by loosening the
   console check: after a key is deleted, the page's blocking read of it is answered 404 `key_not_found`, as Consul's
   API answers a missing key, which the interface reads as "no key" and Chromium logs as a resource that failed to
   load. Only that key's address is expected, in that journey alone.
4. **The saved stream is a JSON string,** in `target/ui-contract/streams/`: Vite refuses to import raw text from
   outside the interface's folder, and imports JSON there. The contract test feeds it to the interface's own
   `watchEvents`, so the framing is checked as well as the events' schema.
5. **A thing a page shows that a live read finds gone stays for the change open on it** (step 4), through one hook,
   `useLastSeen` in `common.tsx`, keyed by the thing's name so that another page starts afresh. The change component
   then shows only the change already open, and offers none anew. It is a keyed child of its `Space`, which otherwise
   keys its items by position. Reversible.

## 3. Rules

- Strict test-first for the defect of step 4: each page's test seen to fail for the right reason first.
- A test of behaviour that exists was also seen to fail against a deliberate break of the code it covers, in a copy
  outside the workspace, undone after the run.
- No Mockito; no whole-page role queries (PROJECT_STANDARDS 8.2).

## 4. Steps

1. **The Vitest gaps.**
2. **The browser journeys.**
3. **The event stream in the contract test.**
4. **What the key journey found:** a deletion's outcome lost when the live read finds the thing gone.
5. **Documents:** TESTING.md, the handover.

## 5. Record

Vitest runs are from the scratch copy of `src/main/ui`; Maven and Docker runs from `C:\qx11`, a clone of the workspace
with the changed files copied over it.

- **Step 1, the Vitest gaps** (2026-12-13), 31 tests:
  - the Watches page logs a read that failed and a watch of the event stream that failed, once;
  - Cluster Overview on a follower and with the membership not read; Raft Members of a server never heard from;
  - the removal review of an unreachable server, one whose reachability only the leader knows, and a non-voter;
  - the watch stream with an event that is not JSON; a readiness answer that is neither ready nor not ready;
  - a line difference past its limit;
  - `common.test.tsx`, new: the consistency, sizes, times, counts and scopes in words, and the failure panel for a
    failure that is no error;
  - a registration on a node no client runs on; a namespace that does not exist; a configuration given as a document;
    a check's renewal deadline; an audit record of a type the interface does not know; an explanation that failed.

  Nineteen breaks, one for each path, were each caught by the test meant for it.
- **Step 2, the browser journeys** (2026-12-13). `DockerAdminUiBrowserTest` now holds three journeys on one cluster:
  the one it had; every page the navigation links to and a page of each thing one names, each opened with its heading
  and no read that failed; and a key created, changed and deleted through the interface, each checked through the API.
  With one view made to throw when it renders, in `C:\qx11` alone, the journey through every view failed. The key
  journey's first run found the defect of step 4.
- **Step 3, the event stream** (2026-12-13). Red first, in Maven's mode: "AdminUiDataContractTest saved no event
  stream". `AdminUiDataContractTest` opens the watch from the journal's last cursor, causes one event, and saves the
  stream as the server sent it, its comment and the event's frame; the contract test reads it with the interface's own
  watch. In `C:\qx11` alone, frames split on CRLF gave no event, and an event field the server does not send failed
  both the stream and the answers it was in; both failed the test.
- **Step 4, a deletion's outcome kept** (2026-12-13). In the browser, the key's blocking read answered "no key" as
  soon as the deletion committed, and the outcome, with its audit links, went with the entry: the journey timed out
  waiting for it, and the screenshot showed the key gone and no outcome. The tenant, namespace and session pages mount
  their changes the same way. Red first, for each of the four, in Vitest, with a live read that answers the thing gone
  once the change commits (`changingRead` in `views/testing.ts`; `fakeApi`'s own blocking reads wait for ever, so it
  is passed after it): "No … exists" was shown, and no outcome. Green with decision 5. Of ten breaks of the fix, seven
  were caught; the three that survived took away the key on the key, tenant and namespace pages, where the line saying
  the thing is gone takes the place of its fields, so the changes keep their position without it. The session page,
  where they do not, catches it; the keys stay on all four.
- **Step 5, documents** (2026-12-13): TESTING.md, the browser journeys and the saved stream; the handover.
- **The runs, locally** (2026-12-13). The default suite, `clean install` from `C:\qx11` after the earlier logs were
  moved out of the tree: 2,155 tests, and Vitest 473, 38 more than before this list, through
  `vitest run --coverage --mode=maven`; lines and statements 99.92%, functions 96.71%, branches 91.31%, every coverage
  gate met; no failures, errors or skips, in 4 min 24 s. `DockerAdminUiBrowserTest` alone, on the jar of the same
  sources: its three journeys in 66 s. The audits read 613 and 589 files: no unflagged error line, no unflagged stack
  trace, no crash file, no Maven error line.
- **Jenkins build 98** (2026-12-13), on `64a1eab`, which holds this list's work and the Grafana lock fix: default 2,156
  and Vitest 473, every coverage gate met; end-to-end 38; Docker and `slow` 55, `DockerAdminUiBrowserTest`'s three
  journeys in 54 s and `DockerStartCommandsTest` in 217 s; no failures, errors or skips, in 31 min 54 s. The audit
  read 935 files, the console and the whole archive: no unflagged error line, no unflagged stack trace, no crash file;
  the native error fields are flagged or `err=null`. Grafana applied the three database settings in both stacks and
  logged two and one lock retries, each answered, and no error.
