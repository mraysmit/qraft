# Java branch coverage follow-up B1–B5

All five tasks passed on [build 125](http://192.168.137.32:8080/job/Qraft/125/) on December 29, 2026.
The [first seven tasks](task-list-java-branch-coverage-2026-12-29.md) finished on
[build 122](http://192.168.137.32:8080/job/Qraft/122/). [Build 123](http://192.168.137.32:8080/job/Qraft/123/)
on `41e33c4` passed 2,865 tests. Its 969 retained files contained no unexplained errors or stack traces.

[Build 124](http://192.168.137.32:8080/job/Qraft/124/) on `c002cf2` reproduced two B1 failures and exposed
an invalid token lifetime in B4. B2, B3 and B5 passed. The audit of 622 retained files found no unrelated
failures. The build stopped in the default suite.

Build 125 on `c0c75a9` verified the B1 fix and corrected B4 tests. All 2,903 tests passed, including
2,279 default Java tests, 484 frontend tests, 38 end-to-end tests and 102 Docker tests. Each new or
changed concurrency case passed three times. All coverage checks passed.

The audit read 347,888 lines across 968 files, including the console, Maven output, application logs,
26 helper logs, 220 Docker logs and 344 pairs of XML and text reports. It found no unexplained errors
or stack traces. Tempo completed WAL replay for the same tenant, remote and endpoint after its declared
startup error.

## Java branch coverage

The last successful build before B1–B5 was build 123. The default suite covered 30 more branches in
build 125, with seven branches added by the session codec.

| Scope | Build 123 | Build 125 |
|---|---:|---:|
| `SessionApiRoutes` | 98/134 | 104/134 |
| `SessionCodec` | 11/13 | 18/20 |
| `AuthApiRoutes` | 146/193 | 152/193 |
| `AuthState` | 46/62 | 47/62 |
| `LeaderElection` | 26/40 | 31/40 |
| `AclTokenExpiry` | 32/50 | 39/50 |
| `RaftNode` | 990/1,166 | 989/1,166 |
| All Java classes | 7,593/9,088 (83.55%) | 7,623/9,095 (83.82%) |

In `RaftNode.quorumAnsweredSince`, JaCoCo recorded three of four branches on
`answered != null && answered >= sequence` in build 125 and all four in build 123. B5 verified that
an earlier reply cannot complete a later read, for both heartbeat and AppendEntries replies.
Across the other classes, `MembershipService` and `KeyValue` each gained one covered branch.
`KvEntry`, `BlockingTaskExecutor.PendingTask` and `QraftClient` each covered one fewer.

## B1. Numeric session lock delays

- [x] In `HttpApiServerSessionTest`, reject −1 without creating a session. Read back 0, 1, 999, 1000 and
  1000000000 and compare each with its duration string. Check the 60-second cap and the change from seconds
  to nanoseconds at 1000.
- [x] In `QraftStateStoreSessionTest`, round-trip 1,001,000 nanoseconds and read an older session carrying
  only milliseconds. Verify that the original encoding is unchanged and that the new command rejects
  remainders outside 1 to 999,999 nanoseconds.

The [session API](../HTTP_API.md) specifies nanoseconds. In build 124 the HTTP test read back zero
for 1,000 nanoseconds. The codec test read back 1,000,000 for 1,001,000. The leader serializes and decodes
its own entry before applying it, so truncation in `SessionCodec` affects the first read and replay alike.

The [Consul session API](https://developer.hashicorp.com/consul/api-docs/session) returns the lock delay
in nanoseconds. [HashiCorp Raft](https://github.com/hashicorp/raft/blob/main/fsm.go) requires replicas to
apply a command deterministically. Qraft keeps the old command for whole milliseconds and uses a separate
creation command for the remaining nanoseconds. Upgrade all servers before using finer delays.
An older leader truncates the fraction and an older follower rejects the new command.
The [upgrade notes](../OPERATIONS.md#appendix-format-compatibility) describe the rollout.

## B2. Role bindings and deletion

- [x] In `HttpApiServerLoginTest`, match two JWT selectors to one role. Check that the resulting token links
  to the role once and can read a key but cannot overwrite it.
- [x] Delete each rule directly. Verify the remaining rule still grants access, then verify a new login fails
  after the last deletion. The method remains registered and a previously issued token retains access.

## B3. Election failures

- [x] In `LeaderElectionStaleReadTest`, refuse the first acquisition with `invalid_session`. Check that the
  next campaign uses a new session without reporting lost leadership.
- [x] Refuse a consistent ownership read after election. Check the order of the loss callback, destruction
  of the old session and the next election. Hold the new ownership read while inspecting the request history.

## B4. ACL token expiry

All nine new executions in build 124 stopped during setup. The test used the 30-second scan interval
as a token lifetime, below the one-minute minimum. The corrected fixture keeps the scan interval and
creates tokens that expire at 60 and 90 seconds.

- [x] In `AclTokenExpiryTest`, hold a full deletion batch across loss and reacquisition of leadership.
  Complete it with a refusal and separately with a commit. Only the new leadership may schedule a scan
  or propose another batch.
- [x] Fail the first submission while leadership continues. Advance the manual clock to just before the next
  interval and then to its boundary. Check that the retry includes both the retained and newly expired tokens.

## B5. Read barriers and voter cleanup

- [x] In `RaftNodeHeartbeatLeaderTest`, start two reads in one term at the same commit index. Deliver the
  earlier round's replies after the second read begins. Check that only the first read completes,
  separately for fast heartbeats and AppendEntries.
- [x] `RaftNodeCleanupTest` already covers recovery between successive removals. Check the first proposal too.
  Queue the returning voter's reply during the selection round so the state loop records contact before
  preparing the removal. Check membership and the log index through the restarted grace period.
- [x] Repeat the existing operator configuration change during a cleanup pass. Verify the exact configuration,
  the committed index and the absence of a further proposal from the old pass.
