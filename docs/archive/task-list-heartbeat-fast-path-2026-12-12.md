# Task List: Heartbeat Fast Path

**Date:** 2026-12-12
**Status:** Complete and archived on 2026-12-12, uncommitted. At the owner's word of 2026-12-12, "build it anyway",
after the check of build 94 found no step-down caused by a busy follower (handover of 2026-12-12, section 5).
**Last updated:** 2026-12-12 (written; steps 1 to 6 done; the three suites passed locally; archived)
**Standards:** [`PROJECT_STANDARDS.md`](../PROJECT_STANDARDS.md)

## 1. Goal

A follower that is busy with a long transition, such as a WAL sync or a snapshot installation, still answers its
leader's heartbeats. A leader then keeps its leadership through the delay, and the follower keeps its leader, without
either side changing its term, role or log off the state loop's transition order.

## 2. Why

`RaftTransitionSequencer` runs one transition at a time. A follower's AppendEntries is one, a heartbeat included, so a
heartbeat waits behind an append's sync or a snapshot's installation. The leader counts check-quorum in heartbeat
rounds, from answers. While a majority of followers is busy for an election timeout, the leader steps down, although
every server is up (open-items list of 2026-11-20, decision 6). The follower's own election timer, which runs on the
state loop and not in the sequencer, also fires while the heartbeats wait: it forgets its leader and asks for
pre-votes.

## 3. The references

Read on 2026-12-12 from `hashicorp/raft` `main` and `hashicorp/consul` `main`.

- **`hashicorp/raft`.** `NewRaft` always installs the fast path: `trans.SetHeartbeatHandler(r.processHeartbeat)`,
  "to avoid head-of-line blocking where possible". `NetworkTransport.handleCommand` takes an AppendEntries whose
  `PrevLogEntry`, `PrevLogTerm`, `LeaderCommitIndex` and entries are all empty as a heartbeat and runs the handler on
  the connection's own goroutine, not the main loop. The leader sends such heartbeats from a goroutine of their own
  per follower, every `HeartbeatTimeout / 10`, apart from replication, and each answer refreshes that follower's
  `LastContact`, which `checkLeaderLease` counts. The in-memory transport has no fast path.
- **Its defects.** `processHeartbeat` calls the full `appendEntries`, so a heartbeat with a later term changes the
  term and the role on the connection goroutine. PR #701 (closed) describes it racing the leader loop and diverging
  logs; issue #742 (open) a node voting twice in a term, when a heartbeat's term overwrites a later term a vote had
  persisted; PR #753 (open) splits the fast path so that only a same-term heartbeat to a follower, and a stale-term
  refusal, are answered off the main loop, every heartbeat that changes the term or the role going to the main loop.
  A commenter on #742 reports that only that split held up under his checking.
- **Consul** creates a `NetworkTransport` (`agent/consul/server.go`, `setupRaft`) and calls `NewRaft`, so its
  servers run the fast path.

## 4. Decisions

Taken under the working rule "where options remain, take the recommended one, say so, and record it as reversible".

1. **A separate `Heartbeat` RPC,** with its own request and response, not a shape of AppendEntries as in
   `hashicorp/raft`. An AppendEntries with empty fields is still an AppendEntries to a server without the fast path,
   which would check an empty previous entry and might refuse it, moving the leader's `nextIndex` back. Pre-Vote made
   the same choice for the same reason (Pre-Vote list, decision 1). The wire gains one RPC and two messages; no
   existing field changes and no stored format changes. As for Pre-Vote, this decision list is the change's decision
   record (design principle 6); there are no stored bytes, so no upgrade fixture. Reversible until a release.
2. **The fast path never changes state,** after PR #753 and issue #742. A follower answers a heartbeat at once only
   when it is running, its sequencer is not fenced, the request is meant for its server ID, it is a follower, and the
   request's term is its current term and its sender the leader it follows in that term. Such an answer accepts and
   records the leader's contact. Any other heartbeat is answered "not accepted" with the follower's current term,
   and changes nothing: the AppendEntries of the same round, in the sequencer, does every transition. A follower knows
   its leader only from an AppendEntries or snapshot it applied, so the first contact of every term goes through the
   sequencer. Reversible.
3. **One published value for the leader a follower follows:** the term and the leader's name, written as one
   immutable value by `knownLeader` on the state loop and read by the fast path on the transport's thread, so the
   pair cannot be read torn.
4. **The follower's own clock sees the contact.** Leader contact recorded by the fast path counts wherever contact
   counts now: the election timer, which re-arms instead of forgetting the leader and asking for pre-votes while the
   leader it follows was heard within an election timeout, as `hashicorp/raft`'s `runFollower` checks `LastContact`;
   vote and pre-vote stickiness; and the reported time since leader contact. Reversible.
5. **The leader sends a heartbeat to every peer each round, beside the AppendEntries it sends now,** which keeps
   replication, the commit index and the consistency check as they are; `hashicorp/raft` also keeps heartbeats and
   replication apart. An accepted answer from the configured server, in the current leadership, counts as contact for
   check-quorum, the read barrier, promotion health and failed-voter cleanup, through the sequencer as an
   AppendEntries answer does now, and moves no `matchIndex` or `nextIndex`. A refusal, a failure and an unsupported
   peer count nothing and are logged at debug: the AppendEntries beside it reports an unreachable peer as now.
   Reversible: sending the heartbeat alone to a caught-up follower would halve the messages, at the cost of changing
   how replication is driven.
6. **A compatible peer.** `RaftTransport.sendHeartbeat` is a default that fails as unsupported, and
   `GrpcRaftTransport` turns a peer's `UNIMPLEMENTED` into that failure, as for Pre-Vote. Such a peer is reached by
   AppendEntries alone, as before.
7. **The cost, accepted as in `hashicorp/raft`.** A follower whose state loop is stuck without fencing, for example
   on a hung disk, keeps answering heartbeats, so a leader keeps counting it; a fenced or stopped follower does not.
   Its commits stall either way, and `matchIndex` still shows it trailing. Reversible.

## 5. Rules

- Strict test-first: each step starts with a test seen to fail for the right reason. Where a test needs a method
  that does not exist yet, the method is added first with no behaviour, so the test compiles and fails on its
  assertion.
- No Mockito. Leader tests use a transport fixture; receiver tests a real node with gated storage.
- Existing log levels and messages are not changed.
- Small checks run locally, from a copy of the tree outside the workspace, each through `Tee-Object`, with their
  logs audited. The three suites run on Jenkins once the owner has pushed.
- Design section 8.4 is corrected with the change.

## 6. Steps

1. **Wire and transport.** `Heartbeat` RPC, `HeartbeatRequest` and `HeartbeatResponse` in `raft.proto`;
   `RaftTransport.sendHeartbeat` default; `GrpcRaftTransport.sendHeartbeat` with `UNIMPLEMENTED` as unsupported;
   `GrpcRaftServer.heartbeat`; the in-memory simulator routes it.
2. **Receiver.** `RaftNode.handleHeartbeat`: accepted for the followed leader in the current term while the
   sequencer is held; refused, with nothing changed, for every other case of decision 2.
3. **The follower's clock.** The election timer, stickiness and time since contact see fast-path contact.
4. **Leader.** The heartbeat round sends a heartbeat to each peer; accepted answers count as contact and for the read
   barrier; refusals, foreign server IDs, stale leaderships and failures count nothing.
5. **The scenario.** Three nodes on the in-memory transport, both followers' syncs held for several election
   timeouts: the leader stays leader in its term and the followers keep it (red today: it steps down).
6. **Documents.** Design section 8.4; the handover.

## 7. Record

Local runs are from `C:\qx11`, a clone of the workspace at `ea1d015` with the changed files copied over it and
stamped with the time of the copy; the logs are under `C:\qx11\logs\`. Jenkins could not be reached (handover of
2026-12-12, section 3).

- **Step 1, wire and transport** (2026-12-12). `Heartbeat`, `HeartbeatRequest` and `HeartbeatResponse` in
  `raft.proto`; `RaftTransport.sendHeartbeat`, a default that fails as unsupported; `GrpcRaftTransport.sendHeartbeat`
  and `GrpcRaftServer.heartbeat`, which answers on the gRPC thread; `RaftNode.handleHeartbeat` first added refusing
  everything, as scaffolding. Red: the round trip
  (`GrpcRaftIntegrationTest.aHeartbeatIsAnsweredOverGrpcByTheServerAskedAndChangesNothingThere`) failed with
  "GrpcRaftTransport cannot send a heartbeat to node2"; then the older peer
  (`GrpcRaftTransportTest.aPeerThatDoesNotImplementHeartbeatFailsTheCallAsUnsupported`) failed with a raw
  `StatusRuntimeException: UNIMPLEMENTED`. Both green.
- **Step 2, receiver** (2026-12-12). `RaftNode.handleHeartbeat` accepts only under decision 2; `knownLeader` publishes
  the followed term and leader as one value (`FollowedLeader`). `RaftNodeHeartbeatReceiverTest`, on a durable
  follower whose append waits on a gated sync (`SyncGatedRaftStorageFixture`): six tests failed first on their
  acceptance assertions; the refusal tests (a later term, an earlier term, another sender, no leader known yet, a
  stopped follower, and the server-ID half of the misdirected one) pass on the scaffold and guard decision 2.
- **Step 3, the follower's clock** (2026-12-12). `noteLeaderContact` keeps `lastLeaderContactNanos` monotonic across
  the two threads, comparing by difference as `System.nanoTime` requires; `onElectionTimer` arms the timer again when
  the fast path accepted a heartbeat from the followed leader since it was armed, within an election timeout. Red:
  the time since contact stayed at 250 ms, a pre-vote 200 ms after a heartbeat was granted, and the timer forgot the
  leader. The first timer tests were wrong: `ManualRaftTimersHelper.fireElectionTimeout` advances the clock by the
  timer's delay before it fires, so a heartbeat sent before it lies a whole timeout back; the helper gained
  `fireElectionTimeoutNow` and the tests place the heartbeat 100 ms before the timer is due. Rewritten after the
  code, they were seen to fail with the re-arm disabled in `C:\qx11` alone, which was then restored. A third timer
  test pins the old behaviour: with no fast-path heartbeat since the timer was armed, it forgets the leader as before.
  The Pre-Vote, election, timer and check-quorum classes pass unchanged.
- **Step 4, leader** (2026-12-12). `sendHeartbeats` sends `sendFastPathHeartbeat` beside each AppendEntries;
  `applyAcceptedHeartbeat` counts an accepted answer from the configured server in the current leadership, through
  the sequencer, for check-quorum and the read barrier. `RaftNodeHeartbeatLeaderTest`: red, no heartbeat was sent, a
  leader whose followers' appends wait stepped down, and a consistent read timed out; refusals, foreign server IDs,
  failures and an unsupported peer count nothing (guards, green before and after). The check of the leadership an
  answer belongs to mirrors `applyAppendEntriesResponse`, and has no test of its own: an answer to an earlier
  leadership changes nothing that a test can observe, since a new leadership resets every peer's contact.
- **Step 5, the scenario** (2026-12-12). `GrpcRaftBusyFollowerTest`: three nodes on real gRPC, both followers'
  syncs held while the leader fires fifteen rounds, three check-quorum windows, each confirmed by a read barrier;
  the leader keeps its term, the followers keep it, and the write commits once the syncs complete. Written after the
  code, it was seen to fail with the leader's heartbeat send disabled in `C:\qx11` alone ("round 1: no quorum
  answered the leader within 5 s"), which was then restored. The in-memory simulator's delivery threads wait for
  the target's answer, so held appends would use up its pool and hold heartbeats behind them, which gRPC does not:
  the scenario runs on gRPC.
- **The simulator** (2026-12-12, the rest of step 1). `InMemoryTransportSimulatorFixture.sendHeartbeat` carries a
  heartbeat under the crash, partition, drop and delay rules of every other request, and the target answers at once.
  Red, against the simulator as committed (put back in `C:\qx11` alone for the run): a heartbeat through it failed as
  unsupported, and across a partition failed as unsupported, not "Network partition"
  (`EnhancedInMemoryTransportTest`). Green with it, and the simulator-based partition and check-quorum tests, now
  running with the fast path, still see an isolated leader step down.
- **The Raft package** (2026-12-12), every default test under `dev.mars.qraft.raft`: 585, then 587 with the simulator
  tests, no failures, errors or skips. The audit of the second run read 175 files (the Maven output, 16 application
  logs and the Surefire reports): no unflagged error, no unflagged stack trace, no crash file.
- **The three suites, locally** (2026-12-12), with Jenkins out of reach, each after the earlier logs were moved out
  of the tree: default (`clean install`) 2,153 tests, 27 more than build 94, and Vitest 381, every coverage gate met,
  in 4 min 24 s; end-to-end 38 in 2 min 51 s; Docker and `slow` 52 in 25 min 50 s, on the jar that `install` built.
  No failures, errors or skips. The audits read 615, 637 and 904 files, the console output, every application and
  helper-process log, the Surefire reports and the 25 Docker archive folders: no unflagged error line, no unflagged
  stack trace, no uncaught exception, no native `level=error`, `err=` or `error=` field, no crash file. The Docker
  archives hold three check-quorum step-downs, in `DockerRunningPartitionTest`, `DockerDurableRestartTest` and
  `DockerClientTopologyTest`, the tests that partition or stop servers, as in build 94. Maven's warnings are the
  shade plugin's overlapping resources and the frontend plugin's deprecated parameter.
- **Jenkins build 96** (2026-12-12), on `f43c081`, which holds this list's work: default 2,154 and Vitest 431, every
  coverage gate met; end-to-end 38; Docker and `slow` 52; no failures, errors or skips, in 31 min 24 s. The audit read
  924 files, the console and the whole archive with its 25 Docker folders: no unflagged error line, no unflagged stack
  trace, no crash file; the native error fields are flagged or `err=null`. Build 95, on the same commit, passed its
  default and end-to-end stages and was cut off when Jenkins restarted during its Docker stage.

