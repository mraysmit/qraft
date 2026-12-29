# Java branch coverage follow-up B1–B5

The [first seven tasks](../docs/archive/task-list-java-branch-coverage-2026-12-29.md) finished on
[build 122](http://192.168.137.32:8080/job/Qraft/122/). [Build 123](http://192.168.137.32:8080/job/Qraft/123/)
on `41e33c4` passed 2,865 tests. Its 969 retained files contained no unexplained errors or stack traces.

[Build 124](http://192.168.137.32:8080/job/Qraft/124/) on `c002cf2` reproduced two B1 failures and exposed
an invalid token lifetime in B4. B2, B3 and B5 passed. The audit of 622 retained files found no unrelated
failures. The build stopped in the default suite. The B1 fix and corrected B4 tests await verification.

## B1. Numeric session lock delays

- [ ] In `HttpApiServerSessionTest`, reject −1 without creating a session. Read back 0, 1, 999, 1000 and
  1000000000 and compare each with its duration string. Check the 60-second cap and the change from seconds
  to nanoseconds at 1000.
- [ ] In `QraftStateStoreSessionTest`, round-trip 1,001,000 nanoseconds and read an older session carrying
  only milliseconds. Verify that the original encoding is unchanged and that the new command rejects
  remainders outside 1 to 999,999 nanoseconds.

The [session API](../docs/HTTP_API.md) specifies nanoseconds. In build 124 the HTTP test read back zero
for 1,000 nanoseconds. The codec test read back 1,000,000 for 1,001,000. The leader serializes and decodes
its own entry before applying it, so truncation in `SessionCodec` affects the first read and replay alike.

The [Consul session API](https://developer.hashicorp.com/consul/api-docs/session) returns the lock delay
in nanoseconds. [HashiCorp Raft](https://github.com/hashicorp/raft/blob/main/fsm.go) requires replicas to
apply a command deterministically. Qraft keeps the old command for whole milliseconds and uses a separate
creation command for the remaining nanoseconds. Older servers cannot silently apply a shorter delay.
The [upgrade notes](../docs/OPERATIONS.md#appendix-format-compatibility) describe the rollout.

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

- [ ] In `AclTokenExpiryTest`, hold a full deletion batch across loss and reacquisition of leadership.
  Complete it with a refusal and separately with a commit. Only the new leadership may schedule a scan
  or propose another batch.
- [ ] Fail the first submission while leadership continues. Advance the manual clock to just before the next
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

Repeat each new or changed concurrency case three times. Audit the Maven output, application and helper logs,
Docker archives and reports. Compare the covered branches with the preceding build.
