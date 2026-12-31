# Stabilisation review, 2026-12-30

Feature work is paused. The review starts from `1ea0754`. A finding moves to remediation only
after a regression test has failed on Jenkins for the identified reason. Record the failing test,
build and revision, the fix, the passing build and the log audit for each finding. Keep test failures
visible. A high coverage percentage cannot establish correctness.

## Result

The [31 December follow-up](stabilisation-review-2026-12-31.md) records the 24 findings from
build 133 and inspection, the regressions and changes, and the successful audit of build 142.

[Build 132](http://192.168.137.32:8080/job/Qraft/132/) passed on `d832c50`. Feature work remains
paused. The default Java suite ran 2,438 tests, the UI ran 492, the end-to-end suite ran 38 and
Docker ran 102. All 3,070 passed with zero skips. Java branch coverage was 8,160 of 9,180
(88.89%) and line coverage was 16,739 of 17,790 (94.09%). The separate 90% branch target
needs 102 more covered branches if the denominator stays fixed.

The final audit read 356,512 lines in 982 files, including the console, retained Maven and
application logs, 26 helper logs, 220 Docker logs and 350 XML and text report pairs. No
unattributed error or stack trace remained. The 12 keyword matches were compiler help,
a UI test name, recording event labels and successful recovery messages with `errors=false`.
The attributed Tempo startup error was followed by completed WAL replay. The name lookup
warning belonged to the stopped peer in the browser failover test.

| Boundary | Final evidence |
| --- | --- |
| Configuration and launch | The configuration and UI path tests passed. All four launchers query Compose. The Linux Docker tests compared actual port assignments with the shell output for one, three and five servers and the network test cluster. The PowerShell scripts passed syntax and source checks. Windows execution remains unverified. |
| Snapshot recovery | `RaftNodeInstalledSnapshotRealRecoveryTest` passed nine tests, including refusal of invalid application state, preservation of all five log entries and successful restart. Snapshot preparation temporarily materialises another set of tables. Peak heap use on a large restore was not measured. |
| Persistence | The injected directory sync failure followed an actual file replacement. Live definitions, listener notification and token values agreed with the reopened files. The HTTP responses reported `durability_uncertain` with automatic retry disabled. Crash survival after a failed sync is inherently unknown. |
| Ownership | A worker held past shutdown kept the directory locked until it terminated. A missing CA and a DNS bind conflict after HTTP startup released the resources. A worker that never terminates will retain the directory until the process exits. |
| Forwarding | A real leader committed a forwarded update, then the test discarded its reply. The follower returned non-retryable `outcome_unknown`. The original leader and a full three-server restart both returned the final value without replay by the client. |
| Failure injection | All 24 installed snapshot sequencing tests, 11 shutdown sequencing tests and seven real storage recovery tests passed. Docker passed nine durable restarts, two quorum loss recoveries, two running partitions, TLS, ACL and browser failover. |

**Deployment constraint.** Follow the [coordinated server upgrade](../docs/OPERATIONS.md)
guidance in the operations guide. Earlier servers reject entries with precise lock timestamps.
A mixed-version rollout under writes was not tested.

## Evidence and priorities

[Build 126](http://192.168.137.32:8080/job/Qraft/126/) on `dc97d8a` was the last fully audited success.
It passed 2,279 Java tests, 484 UI tests, 38 end-to-end tests and 102 Docker tests. The Java branch
counter was 7,625 of 9,095. This is historical evidence.

[Build 127](http://192.168.137.32:8080/job/Qraft/127/) on `1ea0754` ran 2,364 Java tests. Twelve
assertions failed. All were lock-delay regressions. There were no errors or skips in the test
summary. The audit covered 632 files and 224,041 lines including 13 helper logs and 297 pairs
of test reports. The unflagged traces were accounted for by the failed assertions. UI, end-to-end,
Docker and coverage reporting did not complete on this revision.

[Build 128](http://192.168.137.32:8080/job/Qraft/128/) on `11d755f` reproduced S1.1–4, S2.2–4,
S3.1–2, S4.2–4 and S5.1 alongside the earlier lock regressions. Maven reported 2,423 tests,
62 failures, one error and no skips. The XML contained 2,425 executions including all three
shutdown repetitions. The error was the bracketed peer vote. The audit read 232,376 lines in
635 files including 13 helper logs and 298 pairs of reports. The failed assertions, directory
lock conflict, bad snapshot and vote parsing exception account for the unflagged traces.

[Build 129](http://192.168.137.32:8080/job/Qraft/129/) on `7e4ddf7` passed all 2,427 Java tests
including the original lock command bytes, precision checks, malformed entries and teardown.
Six UI formatting cases and the destruction review reproduced S4.1 in the browser layer.
The other 485 UI tests passed. The audit covered 635 files and 225,138 lines including 13
helper logs. Only the UI tests and consequent build failure needed investigation.

[Build 130](http://192.168.137.32:8080/job/Qraft/130/) on `8addd16` included the display fix.
Four of 2,431 Java tests failed. The audit read 224,587 lines in 635 files, including 13 helper
logs. The unflagged fencing error was a real consequence of publishing bad snapshot data.
A valid envelope with a null declaration replaced the snapshot and removed WAL indexes 1–4.
The fix prepares the restore on isolated state before saving anything or compacting the WAL.
The JDK ZIP filesystem allowed replacement but refused a directory channel. Both the token and
the service were visible after reopening while the running client retained the old state.
A blocked worker also outlived the directory lock.

[Build 131](http://192.168.137.32:8080/job/Qraft/131/) on `0bd44f4` passed all four regressions,
including a real WAL restart. The API test then showed that callers were still told the two
published changes had no effect. `LocalApiAclTest` checks both responses, the retry flag and
secret handling. The four launcher checks also failed. Three scripts printed fixed URLs
and the fourth lacked any lookup. The audit covered all 2,436 Java tests, 637 files and
224,056 lines. The five failed tests accounted for the assertion traces. The two directory
sync errors had exact declarations and were checked against the definitions in that revision.

**Reproduced** means a regression failed for the intended reason. **Pending** means a test is
written and awaits its first run. **Investigate** means a risk requires more evidence before
classifying it as a defect. Prioritise lost state, incorrect lock ownership and resource leaks.
Establish reliable failure reporting before accepting a green run.

## 1. Configuration consistency

The [configuration review](configuration-review-2026-12-30.md) traces the resolver, both JSON
parsers, effective settings, consumers, CLI defaults, UI, logging and deployment. The
[D1 and D2 list](task-list-configuration-d-2026-12-30.md) records proposed timing semantics.

| ID | Status | Risk and regression |
| --- | --- | --- |
| S1.1 | Passed, 132 | Two trimmed member names can become one entry. A name containing `=` changes during bootstrap. `AppConfigNodeIdentityTest` checks both before opening storage. |
| S1.2 | Passed, 132 | Peer parsing assumes one colon. Check malformed endpoints, numeric bounds and bracketed addresses in `AppConfigNodeIdentityTest` and a real vote in `GrpcRaftTransportTest`. |
| S1.3 | Passed, 132 | Local HTTP and DNS may bind the same TCP socket. `ClientConfigurationTest` covers wildcard overlap, literal aliases, distinct addresses and free ports. |
| S1.4 | Passed, 132 | A second JSON root or unread suffix can be ignored after a valid document. `JsonSettingsTest` checks the shared reader. |
| S1.5 | Passed, 132 | Check non-default effective settings, client port zero, advertised Raft ports, UI paths and the URLs of Docker servers with dynamically assigned host ports. |

## 2. Transaction integrity and message durability

Trace a request through encoding, durable append and sync, majority commit, state application and
the caller's completion. On the follower, `RaftNode` bounds commit by the index verified by the
request. In `applyLog` it applies the command and sets the applied index before completing the
pending command. A failed apply fences the node. Verify these boundaries on restart as well as
in memory. The process-local event journal has bounded retention and a boot ID. The audit sink
counts failed writes. Neither provides a durable acknowledgement of a Raft command.

| ID | Status | Risk and regression |
| --- | --- | --- |
| S2.1 | Passed, 132 | All five invalidation paths allowed early acquisition. An acquisition exactly at another deadline was refused. `QraftStateStoreSessionTest` exercises the command codec and snapshot path. Preserve the membership comparison precision and verify replay of old entries before changing the format. |
| S2.2 | Passed, 132 | `QraftStateStore.restoreSnapshot` clears tables before processing later records. `ReplicaDeterminismTest` supplies a bad check declaration and compares both the previous index and all snapshot bytes after rejection. |
| S2.3 | Passed, 132 | `LocalDefinitions.load` can discard one of two conflicting persisted service IDs and rewrite the file. `LocalDefinitionsTest` requires rejection and byte-for-byte preservation of both records. |
| S2.4 | Passed, 132 | Registration and token readers coerce the version with `asInt()`. Token values pass through `asText()`. `RegistrationStoreTest` and `ClientTokensTest` check ambiguous documents, duplicate fields, invalid versions, non-text values, file preservation and withheld token values. |
| S2.5 | Passed, 132 | Validate snapshot content before replacing durable state. The damaged payload must preserve the WAL, leave the follower available and permit restart. |
| S2.6 | Passed, 132 | Force a directory sync failure after replacing a file and compare the HTTP result, live state and reopened file. |

## 3. Resource ownership and recovery

| ID | Status | Risk and regression |
| --- | --- | --- |
| S3.1 | Passed, 132 | `QraftClient` acquires its data directory and creates an HTTP client before loading TLS. A constructor failure occurs before the launcher's cleanup block. `QraftClientTest` uses a missing CA file, checks both owned schedulers and attempts to reopen the directory immediately. Verify HTTP client cleanup too when remediating. |
| S3.2 | Passed, 132 | Departure and termination each get the full shutdown timeout. `QraftClientTest` advances the injected clock during deregistration and checks the budget offered to the scheduler. Retain a monotonic deadline for live elapsed time. |
| S3.3 | Passed, 132 | Verify directory ownership after the termination deadline and cleanup on DNS bind failure. |

## 4. API and runtime behaviour

| ID | Status | Risk and regression |
| --- | --- | --- |
| S4.1 | Passed, 132 | Six Java client lock delays lost precision before reaching the server. `QraftApiSessionsTest` compares the original request with readback. The UI also lost precision in build 129. See the [lock-delay evidence](task-list-lock-delay-precision-2026-12-30.md). |
| S4.2 | Passed, 132 | Prefix routing can turn a misspelled probe into a healthy response. `LocalApiServerTest` and `HttpApiServerReadinessTest` check four invalid paths against 404 and `not_found`, plus valid probes with a query. |
| S4.3 | Passed, 132 | The existing zero-jitter expectation contradicted the documented retry floor. `ServerRetryPolicyTest` checks fixed and narrow windows. `QraftClientTest` checks the first attempt and reset after success. |
| S4.4 | Passed, 132 | The five-second client DNS deadline can expire before the second server is tried. `QraftClientDnsTest` holds the first HTTP read and requires one DNS request to get the second server's answer. |
| S4.5 | Passed, 132 | Check direct and forwarded outcomes across leader changes and read the committed value after losing a reply and restarting the cluster. |

## 5. Test effectiveness

**S5.1 — Passed, 132.** Three runtime test classes used to catch and discard every exception from
`closeAsync().get(...)`. `RuntimeCleanupTest` exercises their actual teardown methods with a
failed client close and a successful server close. It requires the original failure to reach the
caller and checks reverse-order cleanup. The subprocess output audit must still run after a
cleanup failure.

Check existing broad exception assertions individually. For example, the launcher failure test
in `QraftRuntimeApplicationTest` also checks the identity of the failure and that the other mode
never started. A broad type alone does not establish a false positive. For time-sensitive tests
use manual clocks, gates and controlled completions. Keep bounded waits for hang diagnosis.
Verify concurrency tests repeatedly without retrying failed assertions away.

## 6. Regression and failure injection

Build 127's archived XML records these passing checks with zero skips. Counts are per class.

| Boundary | Evidence from build 127 |
| --- | --- |
| Append, sync, suffix replacement and fencing | `RaftNodeLogSequencingTest` 15, `RaftNodeFollowerLogTest` 5, `RaftNodeApplyFailureTest` 2 |
| Crash and restart with the real log | `RaftNodeRealStorageRecoveryTest` 7, `RaftLogStorageIntegrationTest` 5 |
| Snapshot publication, transfer and recovery | `FileSnapshotStoreTest` 19, `RaftNodeInstalledSnapshotSequencingTest` 24, `RaftNodeInstalledSnapshotRealRecoveryTest` 8 |
| Shutdown and event delivery | `RaftNodeShutdownSequencingTest` 11, `EventJournalTest` 6, `AuditFileSinkTest` 4 |

The retained console includes attributed WAL transition, metadata persistence, snapshot operation,
application, recovery storage and shutdown hook failures. Log counts can include repeated copies
of one failure. Use test reports to count executions.

- [x] Run the pending regression tests on the pushed revision. Separate product failures,
  test setup mistakes and unexpected logged failures. Record the first failing assertions by ID.
- [x] Reproduce remaining risks with controlled failures. Give each deliberate logged failure
  its specific definition and test owner before running it. Keep messages and traces intact.
- [x] Remediate only reproduced defects. Verify unchanged state after refusal, exact outcomes
  after restart and cleanup on every exit path.
- [x] Run the full Jenkins pipeline on the fixed revision, including Java, UI, end-to-end and
  Docker suites. Verify crash recovery, quorum loss, interrupted snapshots, TLS and ACL cases.
  Check the expected tests actually ran and investigate missing reports and unexpected skips.
- [x] Audit retained console, Maven, application, helper and Docker logs plus test reports.
  Resolve every unattributed error and trace. Record suite counts, coverage, revision and any
  unresolved risks before considering feature work again.
