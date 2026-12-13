# Task List: Administrative Interface Test Coverage

**Date:** 2026-12-12
**Status:** Complete and archived on 2026-12-12, uncommitted. At the owner's word of 2026-12-12, "ok proceed", after
the review of the interface's test coverage that day.
**Last updated:** 2026-12-12 (written; steps 1 to 7 done; the default suite passed locally; archived)
**Standards:** [`PROJECT_STANDARDS.md`](../PROJECT_STANDARDS.md)

## 1. Goal

The paths of the administrative interface that no test reached are tested, a defect one of them hid is fixed, and the
interface's coverage is measured and checked in every build, as the Java code's is.

## 2. Why

The review of 2026-12-12 measured the interface's coverage for the first time: of its own code, 98.4% of lines, 88.3%
of branches and 95.6% of functions, over 381 Vitest tests. Nothing measured it in the build and no rule set a floor,
so it could fall unnoticed. The paths no test reached were mostly recovery from failure:

1. no coverage measurement or threshold for the interface;
2. the Events feed's recovery: a gap or restart answered to a catch-up read, a failed catch-up read, a pause during
   the read, and a watch the server ended for another reason;
3. sign-in: a token check that failed, a token unknown at its check, and an empty secret;
4. the outcome of a write: a token the server no longer knows, an answer not in the expected form, a failure with no
   answer, a failed read of the current state, the key/value page's current state, and a refused write through the
   real client;
5. the "could not be read" state of every page but Services, Health Checks and the status strip;
6. warnings and validations never shown: the token-in-use warning, a malformed service identity, rules that are not
   an object, no management token, an Explain answer from a service identity, and the secret's copy control;
7. no test runs the built interface in a browser;
8. `AdminUiDataContractTest` keeps its own copy of the fields `schemas.ts` reads.

## 3. Decisions

Taken under the working rule "where options remain, take the recommended one, say so, and record it as reversible".

1. **The gate is on the build's run, `npm test`, which becomes `vitest run --coverage`,** not on every Vitest run
   (`enabled: true` in `vite.config.ts`). A run of chosen files measures nothing, so it is not failed for the files it
   leaves out. Maven's `vitest` execution runs `npm test`, so the default stage on Jenkins checks it. Reversible.
2. **One threshold for each metric over all the interface's files,** not one per file. Per file, a small file with
   one fallback branch untested (`Root.tsx`, 80% of branches) would fail at any useful level. The Java gate is per
   package; the interface has no packages of that size. Reversible.
3. **The thresholds sit about three points below what the tests reach on 2026-12-12:** 97% of lines and statements,
   93% of functions, 87% of branches, against 99.4%, 96.4% and 90.1%. Room for ordinary change, while a new file of
   some 200 untested lines, 3% of the code, fails the build. Reversible: the numbers are in `vite.config.ts`.
4. **The check leaves out the tests, their helpers and fixtures (`setupTests.ts`, `views/testing.ts`,
   `api/fixtures.ts`) and `main.tsx`,** which only mounts the interface into the page. The report is written to
   `target/site/ui-coverage/`, beside JaCoCo's, as a summary on the console and HTML and JSON summaries on disk.
5. **The provider, `@vitest/coverage-v8`, is pinned to Vitest's own version, 3.2.7,** which it must match;
   `BuildPipelineContractTest` checks both, the script, the provider and the four thresholds.
6. **A second submit after an unknown outcome is offered only once the current state was read.** Found while testing
   finding 4: a read that failed set the text shown, and the offer followed the text, so a failed read offered
   "Submit again" for an idempotent change. UI/UX design section 11: the interface offers "to read the current state,
   and then to submit again only a change that is idempotent". A failed read shows why and can be tried again.
7. **Findings 7 and 8 are not in this list:** a browser test needs a browser in the Jenkins image and a tool the
   project does not use, and taking the Java contract test's fields from `schemas.ts` changes how the two are kept in
   step. Both are the owner's to choose.

## 4. Rules

- Strict test-first for the defect and the gate: each seen to fail for the right reason before the change.
- A test of behaviour that exists passes at once, so each was also seen to fail against a deliberate break of the code
  it covers, made in a scratch copy of `src/main/ui` outside the workspace and undone after the run. Every break was
  caught by the test meant for it.
- No Mockito; no whole-page role queries (PROJECT_STANDARDS 8.2); time is driven by the manual scheduler.
- Small checks run locally, outside the workspace; the suites run on Jenkins once the owner has pushed.

## 5. Steps

1. **The Events feed** (finding 2).
2. **Sign-in** (finding 3).
3. **The outcome of a write,** and the defect of decision 6 (finding 4).
4. **Every page's failed read** (finding 5).
5. **Warnings and validations** (finding 6).
6. **The coverage gate** (finding 1).
7. **Documents:** PROJECT_STANDARDS 4.6, TESTING.md, the handover.

## 6. Record

Vitest runs are from a scratch copy of `src/main/ui` with its own `node_modules`; Maven runs from `C:\qx11`, a clone of
the workspace with the changed files copied over it. Jenkins could not be reached (handover of 2026-12-12, section 3).

- **Step 1, the Events feed** (2026-12-12), `views/events.test.tsx`, 8 tests: a catch-up read answered
  `history_gap`, `other_boot` or `invalid` reads the journal again from its start, dropping the events it held; a
  journal answering a gap from its very start is reported and read again after the retry delay; a failed journal read
  is tried again from the start; paused while the journal is read, no watch opens, and resuming follows from the
  cursor; a watch the server ended as `failed` or `server_stopping` is tried again from its cursor. Seven breaks of
  `eventFeed.ts` were each caught: the old events kept, `invalid` not read as a restart, every restart read as a gap,
  no error for a gap at the start, no retry after a failed read, a watch opened while paused, no retry after another
  end.
- **Step 2, sign-in** (2026-12-12), `views/signin.test.tsx`, 3 tests: an empty secret is refused without a request;
  a held token whose check fails shows "The token could not be checked" and is checked again on Try again; a held
  token unknown at its check ends the session. Root's `StrictMode` mounts the gate twice in a test and discards the
  first check, so the test keeps the server unreachable until the retry rather than failing one numbered call. Five
  breaks of `access.tsx` were each caught.
- **Step 3, the outcome of a write** (2026-12-12). Red first: after an unknown outcome, a failed read of the current
  state left "Submit again" offered (`views/mutation.test.tsx`, "offers no second submit when the current state could
  not be read"); green once `Mutation` offers it only after a read that succeeded (decision 6). With it, 3 more
  outcome tests (a token the server no longer knows, an answer not in the expected form with its request's audit
  links, a failure with no answer and none), 1 client test (`api/writes.test.ts`: a refused write is the server's
  refusal, not an unknown outcome) and 3 key/value tests (`views/kvChanges.test.tsx`: flags above the safe integers
  are not edited; after an unknown deletion, the current state is read as the entry now or as gone). Eight breaks
  were each caught. The 94 tests of every page that uses `Mutation` pass.
- **Step 4, every page's failed read** (2026-12-12), `views/readFailures.test.tsx`, 21 tests: for each of 19 reads on
  16 pages, the page names the failure in its own words with the code and request ID, and reads again on "Read
  again"; and the scope selector says when the tenants or the namespaces cannot be listed. Twenty breaks, each
  disconnecting one page's retry or hiding the namespaces' failure, were each caught by that page's test alone.
- **Step 5, warnings and validations** (2026-12-12), 9 tests in `views/tokens.test.tsx`, `views/policies.test.tsx`
  and `views/security.test.tsx`: a malformed service identity refused before the review; the new secret copied to the
  clipboard; the token in use edited with its scoped identities as written and the acl:write warning shown, and no
  warning for another token; rules that are JSON but no object refused; the policy editor closed on Cancel; an Explain
  answer decided by a service identity in its scope; no management token. Nine breaks were each caught.
- **Step 6, the coverage gate** (2026-12-12). Red:
  `BuildPipelineContractTest.theInterfacesCoverageIsMeasuredAndCheckedInEveryBuild` failed on "npm test measures and
  checks coverage". Green with `@vitest/coverage-v8` 3.2.7 (`package.json` and the
  lockfile, 751 lines added, none changed), the `test` script and the coverage settings of decisions 1 to 4. `npm test`
  passed 431 tests with lines and statements at 99.43%, functions 96.43%, branches 90.14%; with the branches threshold
  raised to 95 in the scratch copy it failed: "Coverage for branches (90.14%) does not meet global threshold (95%)".
  The type check (`tsc --noEmit`, in the build) first refused a test table of functions typed `as const`; it was typed
  explicitly.
- **Step 7, documents** (2026-12-12): PROJECT_STANDARDS 4.6 names the interface's thresholds; TESTING.md says where
  its report goes and that a run of chosen files measures nothing.
- **The default suite, locally** (2026-12-12), `clean install` from `C:\qx11` after the earlier logs were moved out of
  the tree. The first run failed one test:
  `DockerDeploymentContractTest.qraftDeploymentArtifactsDoNotConfigureThroughEnvironmentVariables` read a PNG as UTF-8 (`MalformedInputException`). The copy into `C:\qx11` had carried an untracked
  `src/main/ui/coverage/` from the workspace, a report some run with Vitest's default settings left there at 19:50,
  before `vite.config.ts` sent the report to `target/`; the test rightly refuses generated files below `src/main`.
  Without that folder the second run passed in 5 min 9 s: 2,154 tests, one more than before, and Vitest 431 through
  `npm test`, lines and statements 99.43%, functions 96.43%, branches 90.14%, every JaCoCo gate met; no failures,
  errors or skips. The audit read 619 files, the console output, the application logs and the Surefire reports: no
  unflagged error line, no unflagged stack trace, no uncaught exception, no crash file, no Maven error line. Maven's
  warnings are the shade plugin's overlapping resources. The end-to-end and Docker suites skip Vitest and run no code
  this list changed; they run on Jenkins with the rest.
- **The stray report** (2026-12-12). The workspace's `src/main/ui/coverage/` was written at 19:50:13, after
  `vite.config.ts` had sent reports to `target/` at 19:49:30, so a runner outside the build that ignores the config
  wrote it, with Vitest's default directory and reporters. Test output has no place below `src/main`; nothing in it
  was tracked, and it was removed at the owner's word.
- **Jenkins build 96** (2026-12-12), on `f43c081`, which holds this list's work: default 2,154 and Vitest 431 through
  `npm test`, the interface's coverage as measured locally and every JaCoCo gate met; end-to-end 38; Docker and
  `slow` 52; no failures, errors or skips, in 31 min 24 s. The audit read 924 files, the console and the whole archive
  with its 25 Docker folders: no unflagged error line, no unflagged stack trace, no crash file. Build 95, on the same
  commit, passed its default and end-to-end stages and was cut off when Jenkins restarted during its Docker stage.
