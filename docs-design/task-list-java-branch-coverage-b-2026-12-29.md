# Java branch coverage follow-up B1–B5

The [first seven tasks](../docs/archive/task-list-java-branch-coverage-2026-12-29.md) finished on
[build 122](http://192.168.137.32:8080/job/Qraft/122/). The following tests await Jenkins verification.
Check each failing assertion and the retained logs before changing production code.

## B1. Numeric session lock delays

- [ ] In `HttpApiServerSessionTest`, reject −1 without creating a session. Read back 0, 1, 999, 1000 and
  1000000000 and compare each with its duration string. Check the 60-second cap and the change from seconds
  to nanoseconds at 1000.
- [ ] In `QraftStateStoreSessionTest`, round-trip 1,001,000 nanoseconds and read an older session carrying
  only milliseconds. The [session API](../docs/HTTP_API.md) specifies nanoseconds. `SessionCodec` currently
  writes whole milliseconds, so the two precision cases need particular attention.

## B2. Role bindings and deletion

- [ ] In `HttpApiServerLoginTest`, match two JWT selectors to one role. Check that the resulting token links
  to the role once and can read a key but cannot overwrite it.
- [ ] Delete each rule directly. Verify the remaining rule still grants access, then verify a new login fails
  after the last deletion. The method remains registered and a previously issued token retains access.

## B3. Election failures

- [ ] In `LeaderElectionStaleReadTest`, refuse the first acquisition with `invalid_session`. Check that the
  next campaign uses a new session without reporting lost leadership.
- [ ] Refuse a consistent ownership read after election. Check the order of the loss callback, destruction
  of the old session and the next election. Hold the new ownership read while inspecting the request history.

## B4. ACL token expiry

- [ ] In `AclTokenExpiryTest`, hold a full deletion batch across loss and reacquisition of leadership.
  Complete it with a refusal and separately with a commit. Only the new leadership may schedule a scan
  or propose another batch.
- [ ] Fail the first submission while leadership continues. Advance the manual clock to just before the next
  interval and then to its boundary. Check that the retry includes both the retained and newly expired tokens.

## B5. Read barriers and voter cleanup

- [ ] In `RaftNodeHeartbeatLeaderTest`, start two reads in one term at the same commit index. Deliver the
  earlier round's replies after the second read begins. Check that only the first read completes,
  separately for fast heartbeats and AppendEntries.
- [ ] `RaftNodeCleanupTest` already covers recovery between successive removals. Check the first proposal too.
  Queue the returning voter's reply during the selection round so the state loop records contact before
  preparing the removal. Check membership and the log index through the restarted grace period.
- [ ] Repeat the existing operator configuration change during a cleanup pass. Verify the exact configuration,
  the committed index and the absence of a further proposal from the old pass.

Repeat each new or changed concurrency case three times. Audit the Maven output, application and helper logs,
Docker archives and reports. Compare the covered branches with the preceding build.
