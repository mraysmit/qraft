# Stabilisation review, 31 December 2026

## Remediation and regression evidence

### Results

All 24 review items have code or test changes. [Jenkins build 142](http://192.168.137.32:8080/job/Qraft/142/)
checked out `796c3fdc0d1e87887f5a04c295d34fe1d85f4382`. All **3,112 tests passed** with no skips.
The default Java suite ran 2,475 tests, the UI ran 497, end-to-end ran 38 and Docker ran 102.
Java coverage was 16,791 of 17,838 lines (94.13%) and 8,204 of 9,220 branches (88.98%).
At that denominator the [separate branch target](../docs/archive/task-list-java-branch-coverage-90-2026-12-30.md)
needed 94 more branches. The [production readiness review](production-readiness-2027-01-01.md)
records the subsequent 90.46% result on build 145.

The audit read 368,331 lines across 939 files, including retained console, Maven and application
output, 26 helper logs, 178 nonempty Docker logs and 350 paired XML and text reports. All 12
keyword matches were compiler help, a UI test name, video event names or recovery with
`errors=false`. No unattributed error, stack trace, native failure or crash file remained.

The three consistency servers each recorded graceful shutdown. The session test stopped server2
this time. Both election calls to that server retained their traces and carried the test's attribution.
Tempo completed replay for the same tenant and endpoint after its declared startup failure.
The launcher printed the actual host ports for Grafana (41323), Prometheus (41317), Tempo (41315),
Loki (41318), OTLP gRPC (41319) and OTLP HTTP (41320).

The table records the first failing checks, the fixes they drove and the behaviours checked afterwards.
T1 and T2 identified missing assertions in existing tests. The original review follows for comparison.
Its source line links and proposed experiments refer to the reviewed revision.

| ID | First evidence | Change and regression |
| --- | --- | --- |
| D1 | 135 returned `leader_unavailable` on direct and forwarded creation and exposed raw failures. | A failure after possible persistence or commit reports `503 outcome_unknown` with `retryable=false`. A real client leaves its second seed untouched. The successor has one creation. A separate test loses acknowledgement of a real WAL sync and checks replay after reopening. A proven refusal before submission still permits failover. |
| D2 | 135 returned 200 on renewal after fencing. | Fencing withdraws leadership and notifies role listeners. With the old HTTP port open, a successor expires the session at its own two-TTL deadline and releases the lock with the full delay. |
| D3 | 135 constructed a 4,194,745-byte message against a 4,194,304-byte limit. | AppendEntries accounts for the envelope and each whole entry's wire size. Two- and three-voter clusters catch up over gRPC with eight 512 KiB values. Tests compare indexes and values before snapshotting and again after restart. |
| C1 | 135 accepted a hard limit of one. | Validate the boundary slot and automatic threshold before opening storage. A single voter with threshold 3 and limit 4 compacts twice, restarts and continues writing. |
| C2 | 135 allowed self-advertisement on port zero. | Every advertised port in a multi-member map must be positive. A sole member can still request an ephemeral listener. |
| C3 | 133 printed six wrong ports. Both launcher checks failed in 137. | Resolve published endpoints with Compose. The Docker suite compares the output with all six mappings and uses dynamically assigned DNS ports as well. |
| C4 | 137 reported a successful stop after a failed Compose command and found missing PowerShell failure paths. | Propagate launch and stop failures. Refuse to announce readiness on timeout. A failing Compose command exercises the shell paths. |
| D4 | 135 reused 12:00:20 for a proposal at 12:00:23. | Read the clock for each expiry. Hold the first proposal, advance time and check the second deadline. |
| D5 | 135 installed a snapshot with a different applied index. | Validate the embedded boundary before installation or restore. Reject a mismatch without replacing the WAL and check recovery with matching indexes. |
| D6 | 135 accepted a null lock deadline. | Reject a malformed delay before publication. Preserve older snapshots that omit the list. |
| D7 | 135 lost saved checks and superseded registrations during refused startup. | Reject duplicate persisted check IDs and load required token files before merging definitions. Compare saved bytes and reopen after reverting a refused configuration. |
| R1 | 135 left storage and transport resources open after an invalid identity. | Close unclaimed stores and stop transport if startup fails before ownership transfers. Reopen the same directory immediately. |
| R2 | 135 exceeded the shutdown deadline on an outstanding discovery read. | Cancel outbound reads before waiting for local HTTP workers. A real upstream holds its response through shutdown. |
| R3 | 135 retained the client directory after cancellation. | Keep release on a private completion stage. Cancel the caller's future during departure and verify the next owner retains the lock. |
| R4 | 135 sent a second observation after removal. | Check ownership when a dispatched retry runs. Removing the check first leaves one send. |
| R5 | 135 retained deleted keys alongside a live delay. | Retire elapsed deadlines using replicated command time. Check the live delay after snapshot and restore. |
| A1 | 137 returned 200 on a former leader. | Repeat the leadership barrier after a blocking consistent read wakes. The step-down test requires 503. |
| A2 | 137 omitted the lag signal on both 200 and 409. | Relay the known outcome and set `X-Qraft-Local-Apply-Pending: true` when local application is unconfirmed. A three-voter test compares stale and consistent reads during a replication gap and verifies convergence. See the [forwarding contract](../docs/HTTP_API.md). |
| A3 | 135 narrowed 2⁶⁴ to zero. | Check sign and range before narrowing. Positive overflow caps at 60 seconds and negative overflow is rejected. |
| A4 | 138 approved zero TTL. 140 accepted three invalid units or fractions and refused the precise ISO value. | Check draft units and bounds before review. Leave TTL empty for no expiry. Show the exact ISO lock delay, send the same input and verify the 125 ns readback in a browser over HTTP. |
| A5 | 137 threw during client conversion and closed HTTP without a reply. | Both layers use bounded wait parsing. Invalid requests reach the standard `400 invalid_query` response. |
| T1 | 133 used elapsed time as evidence of a blocked request. | Observe the actual index waiter before releasing it with a write, then check the value and index. |
| T2 | 133 repeated an unconditional upsert. | Check the acknowledged instance on the successor before retry. Use conditional creation, distinguish a conflict from a new creation and verify identity and version. |
| T3 | 133 omitted shutdown. 137 silently accepted orphaned output. | The class owns teardown. Stop services before reading final logs, propagate failures and reject output without an owner. Check that a shutdown-only failure and its trace survive both an earlier drain and a single final capture. |

### Build history

[135](http://192.168.137.32:8080/job/Qraft/135/) at `e99a1f4` reproduced 20 failures or errors.
[137](http://192.168.137.32:8080/job/Qraft/137/) at `ee0da20` passed those checks and exposed 13 more.
Builds 134 and 136 stopped at test compilation. The corrected tests ran before the corresponding fixes.
[138](http://192.168.137.32:8080/job/Qraft/138/) at `97ae669` passed 2,468 Java tests and failed three
session form cases. [139](http://192.168.137.32:8080/job/Qraft/139/) at `c3965dc` exposed a race
in the expected late reply. The test now holds the third voter's reply until fencing and requires
exactly one matching event from that voter.

[140](http://192.168.137.32:8080/job/Qraft/140/) at `345815d` passed 2,473 Java tests, including
the controlled reply, automatic compaction and shutdown-only trace capture. Its four failing UI tests
isolated the separate lock-delay validation errors.

[141](http://192.168.137.32:8080/job/Qraft/141/) at `cfdcfa6` passed 2,474 Java, 497 UI and 38 end-to-end
tests. Its Docker audit failed on two outstanding election calls to the stopped session leader.
The archive shows server3 stopped at 09:05:12 UTC, server1 became leader at 09:05:13 and its shutdown
closed both calls to server3 at 09:05:20. The regression attributes only pre-vote and vote failures
to the specific stopped leader. A failed call to a surviving voter still fails the audit.

The [Linux Jenkins job](../docs/JENKINS.md) exercises the actual Compose shell launchers. The PowerShell
launchers have syntax and source-contract checks only. The coordinated upgrade rule in
[operations](../docs/OPERATIONS.md) still applies. These runs cover one revision at a time.

## Original review at `7e43a27`

**Recommendation at review time — keep feature work paused.** The [previous review](task-list-stabilisation-2026-12-30.md) records
the cases that passed on build 132. This pass follows the same six areas at `7e43a27`. Start with
**D1** (a committed write can be retried), **D2** (a fenced server can acknowledge renewals) and
**D3** (a recovered follower can remain behind). These can affect clients using ordinary inputs.

**Evidence.** “Observed” refers to a retained run. “Fixture” means a passing test supplies the
problematic input but omits the relevant assertion. The other findings follow from code inspection.
They still need a failing regression. No product or test code changed in this review.

For each case, commit its regression first, run it on Jenkins and record the revision, build and
first failing assertion. Verify the intended failure before correcting the code. Run the same test
afterwards and retain both audits. Use gates, manual clocks, real storage and transport at the
boundaries described below. Record each injected failure with its specific definition and test owner.

## 1. Configuration consistency

### C1. Automatic snapshots can become unreachable

[AppConfig:619](../src/main/java/dev/mars/qraft/server/config/AppConfig.java#L619) checks the log limit and snapshot threshold separately.
[RaftNode:1220](../src/main/java/dev/mars/qraft/raft/RaftNode.java#L1220) counts the boundary entry against the limit.
[RaftNode:3674](../src/main/java/dev/mars/qraft/raft/RaftNode.java#L3674) counts only entries applied since that boundary. With automatic snapshots
enabled and both values at 10, a stable leader can stop accepting ordinary writes at nine applied
entries. Its timer still needs a tenth. A limit of one leaves no room even after compaction.
The defaults of 100,000 and 10,000 avoid this combination.

**Regression.** Exercise a single voter with limits below, at and just above the threshold.
Drive the timer and verify that each accepted automatic configuration makes progress across
compaction and restart. Refuse impossible combinations before opening storage. Cover disabled
snapshots separately.

### C2. A member can advertise port zero to peers

[AppConfig:594](../src/main/java/dev/mars/qraft/server/config/AppConfig.java#L594) checks the bind port and other members' advertised ports.
With two members, a server called `east` can bind 9080 yet list `east=east:0` and
`west=west:9080`. The same map fails on `west`. [RaftNode:807](../src/main/java/dev/mars/qraft/raft/RaftNode.java#L807) advertises the listed
address, including during a rejoin.

**Regression.** Validate the map from both members and exercise a changed address at rejoin.
Preserve a sole member's ephemeral listener and distinct, reachable bind and advertised ports.

### C3. Observability startup prints the wrong host ports — observed

The [build 133 console](http://192.168.137.32:8080/job/Qraft/133/consoleText) at lines
80573–80584 shows six wrong endpoints. The [build 132 console](http://192.168.137.32:8080/job/Qraft/132/consoleText)
at lines 80895–80906 shows the same problem with different assignments.

| Service | Printed port | Actual host port in build 133 |
| --- | ---: | ---: |
| Grafana | 3000 | 40520 |
| Prometheus | 9090 | 40515 |
| Tempo | 3200 | 40513 |
| Loki | 3100 | 40512 |
| OTLP gRPC | 4317 | 40516 |
| OTLP HTTP | 4318 | 40517 |

[start-observability.sh:30](../docker/start-observability.sh#L30) and [start-observability.ps1:81](../docker/start-observability.ps1#L81) print defaults.
[Compose](../docker/compose/docker-compose-observability.yml#L32) can publish different ports.
[The Docker test](../src/test/java/dev/mars/qraft/runtime/DockerStartCommandsTest.java#L190)
logs startup output without checking the endpoints, checks container names and independently
discovers ports for its probes.
The server launcher checks in build 132 do not cover these observability URLs.

**Regression.** With `PUBLISHED_PORT=0`, compare every printed endpoint, including both OTLP
receivers, with Compose's actual mappings and probe the reported URLs. Run both launchers.
Also set `PUBLISHED_DNS_PORT` for the single-server fixture, which otherwise reserves host port
8600 for TCP and UDP even when the other ports are dynamic.

### C4. A failed launch or stop can look successful

[start-observability.ps1:50](../docker/start-observability.ps1#L50) can announce readiness after a failed start or a health
timeout. [start-quick.ps1:65](../docker/start-quick.ps1#L65) prints failure without setting a failing exit code.
[start.sh:34](../docker/start.sh#L34) and [start-quick.sh:21](../docker/start-quick.sh#L21) discard Compose stop failures.

**Regression.** Supply a command fixture that records invocations and returns a known failure or
a never-healthy status. Assert a failing exit code, useful diagnostics and no success announcement.
No live volume cleanup is needed.

## 2. Transaction integrity and message durability

### D1. A committed write can be reported as safe to repeat

[RaftNode:3602](../src/main/java/dev/mars/qraft/raft/RaftNode.java#L3602) completes the failed command with the original application exception after
commit. Other pending commands receive `CommandOutcomeUnknownException`. A similar distinction
is missing when [persistence fails](../src/main/java/dev/mars/qraft/raft/RaftNode.java#L1074)
after a WAL mutation. For a plain I/O or application failure, [HttpApiServer:1847](../src/main/java/dev/mars/qraft/server/http/HttpApiServer.java#L1847)
returns retryable `leader_unavailable`. [HttpCatalogClient:610](../src/main/java/dev/mars/qraft/client/catalog/HttpCatalogClient.java#L610) can then try the
next server. This conflicts with the [write outcome contract](../docs/HTTP_API.md#L210).
For example, each repeated `PUT /v1/session/create` generates a
[fresh session ID](../src/main/java/dev/mars/qraft/server/http/SessionApiRoutes.java#L239).

**Regression.** With three voters, fail application on the leader after quorum commit. Check
direct and forwarded writes separately and verify the original effect on the successor. On a
[sole voter](../src/main/java/dev/mars/qraft/raft/RaftNode.java#L1007), fail the completion of
a successful real WAL sync, then reopen the store and verify exactly one effect. Both cases
require `503 outcome_unknown` and `retryable=false`. In client mode count outbound attempts
and verify a single session with the given node and unique name. Include a proven pre-write
refusal as the retryable control. Keep the original failure and trace in the logs.

### D2. A fenced leader can acknowledge a session renewal

[Fencing](../src/main/java/dev/mars/qraft/raft/RaftNode.java#L561) emits an event and
[stops heartbeats](../src/main/java/dev/mars/qraft/raft/RaftNode.java#L2441) without notifying
the role listener that leadership ended. [SessionTtlExpiry:101](../src/main/java/dev/mars/qraft/server/session/SessionTtlExpiry.java#L101) caches that role.
[SessionApiRoutes:170](../src/main/java/dev/mars/qraft/server/http/SessionApiRoutes.java#L170) renews from local memory. A direct caller can receive success
from an unready server while the successor expires the session and releases its locks.

**Regression.** Create a TTL session and lock in a three-voter cluster. Fence the leader with a
separate storage failure. Elect a successor and advance both clocks partway through the
[successor's fresh two-TTL window](QRAFT_DISTRIBUTED_SERVICE_PLATFORM_DESIGN.md#L607).
Keep the session's node healthy. Require the fenced server to refuse a direct renewal.
Check the successor's expiry, release and lock delay against its own deadline.

### D3. A follower can remain behind after the network recovers

[RaftNode:3337](../src/main/java/dev/mars/qraft/raft/RaftNode.java#L3337) builds one request for the entire missing suffix, including when a
heartbeat finds a lagging follower. [GrpcRaftTransport:433](../src/main/java/dev/mars/qraft/raft/GrpcRaftTransport.java#L433) sends it as one unary RPC.
[GrpcRaftServer:172](../src/main/java/dev/mars/qraft/raft/GrpcRaftServer.java#L172) leaves the inbound limit at 4,194,304 bytes, verified in the installed
`grpc-netty` [1.68.1](../pom.xml#L30) builder. Eight legal [512 KiB values](../src/main/java/dev/mars/qraft/common/http/JsonApi.java#L50)
already fill that limit [before encoding overhead](../src/main/java/dev/mars/qraft/state/kv/KvCodec.java#L40).
A transport failure leaves the next index unchanged. A small heartbeat can maintain contact while
the same oversized request keeps failing. A low-volume cluster may never reach compaction.

**Regression.** Drop data appends to one follower, allow heartbeats and commit eight distinct
maximum-sized values through the remaining quorum. Restore delivery without a term change or
snapshot. Measure actual protobuf sizes on real gRPC and require ordered catch-up and identical
values after restart. Also exercise two voters with pending writes and no spare quorum.

### D4. One delayed expiry can consume another session's lock delay

[SessionTtlExpiry:194](../src/main/java/dev/mars/qraft/server/session/SessionTtlExpiry.java#L194) reads the clock once, then [submits expiries in sequence](../src/main/java/dev/mars/qraft/server/session/SessionTtlExpiry.java#L215)
using that same instant. The second session remains [renewable](../docs/HTTP_API.md#L371) while
the first is pending. If the first takes three seconds, the second session's one-second delay
can already be over when its destruction is proposed. [QraftStateStore:255](../src/main/java/dev/mars/qraft/state/QraftStateStore.java#L255) calculates
the deadline from the supplied command time.

**Regression.** Extend the [held expiry test](../src/test/java/dev/mars/qraft/server/session/SessionTtlExpiryTest.java#L168).
Give both expiring sessions a one-second lock delay. Advance the manual clock three seconds
while the first proposal is held, with no renewal. Check the second command's timestamp. A third
live session must be refused just before the second proposal time plus one second and succeed
at that boundary. Repeat after replay with different replica clocks.

### D5. A well-formed snapshot can disagree with its Raft boundary — fixture

[RaftNodeInstalledSnapshotRealRecoveryTest:302](../src/test/java/dev/mars/qraft/raft/RaftNodeInstalledSnapshotRealRecoveryTest.java#L302) applies a value to a fresh store and
advertises index 6 while the payload still records 0. [RaftNode:4332](../src/main/java/dev/mars/qraft/raft/RaftNode.java#L4332) prepares the store
without the advertised index. [Live installation](../src/main/java/dev/mars/qraft/raft/RaftNode.java#L4435)
sets the index to 6. [Restart](../src/main/java/dev/mars/qraft/raft/RaftNode.java#L858) restores 0
inside the store and sets only Raft's counters to 6. If the first following entry is a KV write
at 7, [QraftStateStore:195](../src/main/java/dev/mars/qraft/state/QraftStateStore.java#L195) can stamp it 1. No evidence showed a healthy leader producing
this mismatch.

**Regression.** Offer an otherwise valid snapshot with different internal and external indexes.
Require rejection before publication or WAL truncation and compare the previous snapshot, WAL
and state after reopening. With matching indexes, check that a follower applies the next KV entry
at the same index with and without a restart.

### D6. A missing deadline inside a snapshot can remove lock protection

[KvState:287](../src/main/java/dev/mars/qraft/state/kv/KvState.java#L287) accepts a null `until` on a delay record. Acquisition treats null as
no delay and [KvState:174](../src/main/java/dev/mars/qraft/state/kv/KvState.java#L174) dereferences it when listing delays.

**Regression.** Change only one active deadline to null in a real snapshot. Require refusal
before publication, unchanged prior storage and the original lock exclusion after restart.
Preserve support for old snapshots that omit the entire delay list.

### D7. Conflicting persisted checks can silently lose a record

[RegistrationStore:108](../src/main/java/dev/mars/qraft/client/service/RegistrationStore.java#L108) checks duplicate service IDs but accepts duplicate check
IDs. [LocalDefinitions:193](../src/main/java/dev/mars/qraft/client/service/LocalDefinitions.java#L193) skips the later check and rewrites the file.
The [existing regression](../src/test/java/dev/mars/qraft/client/service/LocalDefinitionsTest.java#L115)
covers duplicate services.

**Regression.** Store two checks with the same ID and different TTLs for an enabled service.
Use no file-defined checks. Require a specific refusal and byte-for-byte preservation of
`registrations.json`.

**Related policy question.** File definitions intentionally supersede saved API registrations.
[QraftClient:176](../src/main/java/dev/mars/qraft/client/QraftClient.java#L176) can purge the superseded service and token before a missing token file
aborts startup. Verify by reverting the failed configuration and reopening the directory.
The intended rollback behaviour of a refused start needs to be explicit.

## 3. Resource ownership and failure recovery

### R1. Startup refusal can leave the server directory locked

[QraftServerService:187](../src/main/java/dev/mars/qraft/server/QraftServerService.java#L187) opens the WAL and snapshot store before it loads `server-id`.
An invalid identity throws before the node takes ownership. The [fallback shutdown](../src/main/java/dev/mars/qraft/server/QraftServerService.java#L576)
only stops an existing node. The factory has already returned successfully. The
[transport's registered executor](../src/main/java/dev/mars/qraft/raft/GrpcRaftTransport.java#L199)
also lacks a shutdown path at that point.

**Regression.** Seed a real directory with an invalid identity. Run the server launcher, check
the precise refusal and immediately reopen the WAL in the same JVM. Verify both stores close,
the transport unregisters its executor and no prior data or identity bytes were replaced.

### R2. An outstanding local read can exceed the client shutdown deadline

[QraftClient:482](../src/main/java/dev/mars/qraft/client/QraftClient.java#L482) stops the local API before cancelling outbound calls.
[LocalApiServer:103](../src/main/java/dev/mars/qraft/client/service/LocalApiServer.java#L103) waits for its executor to close. A handler can still be
[waiting for an upstream read](../src/main/java/dev/mars/qraft/client/service/LocalDiscoveryRoutes.java#L114)
with the request timeout plus the blocking wait. The [single shutdown deadline](../docs/CONFIGURATION.md#L335)
is checked later.

**Regression.** Hold a real upstream read on one worker and allow deregistration to succeed
on another. Invoke shutdown on a separate task. Bound the call and completion of its future
by the same short deadline, releasing the read in cleanup. Check directory ownership until
the last worker terminates.

### R3. Cancelling the shutdown future can strand the client directory

[QraftClient:382](../src/main/java/dev/mars/qraft/client/QraftClient.java#L382) exposes and memoises the stage that runs the directory release callback.
A caller can cancel that dependent stage while departure is pending. Cleanup upstream can finish
without the callback running.

**Regression.** Hold deregistration, cancel the caller's future and release the reply. Wait for
actual termination while retaining a reference to the first client. Verify the directory stays
locked until termination, then open it with a second client in the same process. Repeated
shutdown of the first client must leave the second client's lock intact.

### R4. A dispatched health retry can outlive its check

[HealthPublisher:87](../src/main/java/dev/mars/qraft/client/health/HealthPublisher.java#L87) forgets a check and cancels its pending retry. A callback
already waiting to enter the monitor can [send an observation](../src/main/java/dev/mars/qraft/client/health/HealthPublisher.java#L245)
without checking the forgotten flag. Neither collection consulted by `stop()` owns that request.

**Regression.** Dispatch the retry, pause before it enters the publisher, remove the check and
then deliver the callback. Assert no further send. Keep a separate case for an already active
HTTP request that shutdown must await.

### R5. Expired lock delays survive snapshots of deleted keys

[KvState:98](../src/main/java/dev/mars/qraft/state/kv/KvState.java#L98) removes a delay on successful reacquisition. A query filters expired
delays without removing them. [Snapshots](../src/main/java/dev/mars/qraft/state/kv/KvState.java#L265)
retain and restore even the expired deadlines of one-use keys. Churn can grow both memory and
snapshot size indefinitely.

**Regression.** Use delete-on-expiry sessions with distinct keys. Advance replicated time, keep
one live delay, then compare retained records and snapshots before and after restart. Check
identical results on replicas with different wall clocks.

## 4. API and runtime behaviour

### A1. A blocking consistent read can finish on a former leader

[HttpApiServer:1763](../src/main/java/dev/mars/qraft/server/http/HttpApiServer.java#L1763) checks leadership before waiting up to ten minutes plus
jitter. It sets the consistency header after waking without another check. The
[API contract](../docs/HTTP_API.md#L142) says only the leader answers a consistent read.

**Regression.** Confirm a real HTTP request has entered its index wait. Change leaders, wake
the old server and require `503 leader_unavailable` with no consistent success header. Use
ordinary stale reads and a stable leader as controls.

### A2. A successful forwarded write can be followed by a stale local read

[HttpApiServer:2093](../src/main/java/dev/mars/qraft/server/http/HttpApiServer.java#L2093) relays the leader's response even when
[QraftStateStore:942](../src/main/java/dev/mars/qraft/state/QraftStateStore.java#L942) returns an applied index below the target. The
[API](../docs/HTTP_API.md#L199) bounds the wait. The [operations guide](../docs/OPERATIONS.md#L982)
promises visibility on the next read. A slow follower exposes the difference.

**Regression.** Hold data appends to the forwarding follower while allowing forwarding and
heartbeats. Set the HTTP deadline above the follower's apply timeout. After the other two voters
commit, compare the returned index, local GET and leader's consistent GET before restoring
replication. Repeat with a stale service edit that returns 409. Preserve the known outcome and
prevent resubmission. Check eventual convergence and the documented visibility guarantee.

### A3. A large numeric lock delay can become zero

[SessionApiRoutes:264](../src/main/java/dev/mars/qraft/server/http/SessionApiRoutes.java#L264) narrows an arbitrary JSON integer to a signed long before
applying the [60-second cap](../docs/HTTP_API.md#L364). The positive integer
`18446744073709551616` can wrap to zero and remove the delay.

**Regression.** Send raw JSON so the client cannot round the value. Check readback and lock
behaviour at 999, 1000, the signed limit, the value above and negative overflow. Enforce the
documented cap for positive inputs and refuse negative inputs without creating a session.

### A4. Session creation can approve a draft the server refuses

[sessions.ts:31](../src/main/ui/src/api/sessions.ts#L31) accepts fractional and sub-millisecond units and rounds
to milliseconds. [SessionChanges.tsx:56](../src/main/ui/src/views/SessionChanges.tsx#L56) can review `1us` as no delay
and submit the original text. [AclApiRoutes:350](../src/main/java/dev/mars/qraft/server/http/AclApiRoutes.java#L350) accepts ISO durations or whole
hours, minutes, seconds and milliseconds. It rejects `1us` and `1.5s`. A TTL of `0s` is also
accepted by the draft and refused by the server.

**Regression.** Use the creation form against real HTTP. Include fractional seconds,
microseconds, precise ISO input, whole milliseconds and empty versus zero TTL. Every approved
draft must agree with the submitted value, API response and readback. Check invalid input
before confirmation.

### A5. Large blocking waits can bypass normal query validation

[HttpApiServer:1751](../src/main/java/dev/mars/qraft/server/http/HttpApiServer.java#L1751) and [HttpCatalogClient:486](../src/main/java/dev/mars/qraft/client/catalog/HttpCatalogClient.java#L486) parse and multiply
the amount before checking its range. Excess digits can fail conversion and a representable
number of hours can overflow the duration.

**Regression.** Compare direct and client-mode requests at ten minutes, above the limit,
outside the signed range and at `9223372036854775807h`. Require a bounded `400 invalid_query`
for invalid inputs and no unhandled exception.

## 5. Test effectiveness and false positives

| ID | What a passing result establishes | Missing assertion |
| --- | --- | --- |
| T1 | [ConsistencyEndToEndTest:104](../src/test/java/dev/mars/qraft/runtime/ConsistencyEndToEndTest.java#L104) sees an incomplete future after 300 ms and the new value after a write. A delayed worker could issue its first GET after the write. | Wait for confirmation that the server entered the index wait. Prove the write wakes that request and check its value and index. |
| T2 | [DockerDurableRestartTest:249](../src/test/java/dev/mars/qraft/raft/DockerDurableRestartTest.java#L249) shows that a retry converges to one service identity. It discards the first outcome and repeats an [upsert](../src/main/java/dev/mars/qraft/state/catalog/ServiceCatalog.java#L56). | Separate pre-commit loss, lost reply and acknowledged commit. Check the original identity, scope, value and version on the new leader before any retry. Fail on an unrelated rejection. |
| T3 | [SharedDockerClusterFixture:704](../src/test/java/dev/mars/qraft/raft/SharedDockerClusterFixture.java#L704) captures running logs before stopping a disposable cluster. The [shared shutdown hook](../src/test/java/dev/mars/qraft/raft/SharedDockerClusterFixture.java#L857) also discards stop exceptions. [DockerLogCaptureHelper:103](../src/test/java/dev/mars/qraft/testing/fault/DockerLogCaptureHelper.java#L103) ignores output without an active owner. | Emit a uniquely identifiable test failure only on termination. Verify the inner run fails, its complete trace is retained and the outer regression attributes that exact event. Cover both shared and disposable clusters. |

C3 is an observed example of a passing check missing an operator-visible failure. D5 has a
passing fixture with inconsistent indexes. Both need assertions on the externally visible result.
T3 limits the conclusions that can be drawn from any clean archive. A final shutdown error cannot
be ruled out just because it is absent from the retained files.

## 6. Full regression and failure injection

[Build 133](http://192.168.137.32:8080/job/Qraft/133/) checked out
`7e43a27acaab4399853c4602461fee2a6bfef5d8` and finished successfully on 31 December 2026.
All 3,070 tests passed with zero skips.

| Suite | Passed | Selected evidence |
| --- | ---: | --- |
| Default Java | 2,438 | 15 log sequencing, 2 application failure, 24 installed snapshot sequencing, 9 installed snapshot recovery, 7 real storage recovery, 11 shutdown sequencing, 23 session TTL and 8 write forwarding tests |
| UI | 492 | All 40 test files passed |
| End-to-end | 38 | All 22 classes ran, including the blocking read in T1 |
| Docker | 102 | 9 durable restart, 2 lost quorum, 2 network partition, 48 admin browser and 7 startup command tests, plus the other cluster and client cases |

Java line coverage was **16,739/17,790 (94.09%)**. Branch coverage was **8,164/9,180
(88.93%)**, 98 branches short of 90% at this denominator. Build 132 covered four fewer branches.
The difference came from `RaftNode` (+2), `LeaderHealthExpiry` (+1) and
`BlockingTaskExecutor.PendingTask` (+1). Only documentation changed between the builds.
The four extra branches reflect run-to-run variation in the same tests.

The archive audit read 355,208 lines across 984 files, including the console, Maven output,
application logs, 26 helper logs, 220 Docker logs and 350 XML/text report pairs. All suite
names matched build 132. No report was unpaired. No unattributed error, stack trace, native
failure or crash file was found. The 12 unflagged keyword matches were compiler help, a UI
test name, video event names and recovery messages with `errors=false`. The four Grafana
database retries were attributed to `DockerStartCommandsTest`. Tempo completed WAL replay.

The three nonempty server logs under `DockerConsistencyTest` ended with two votes and a
command submission. They contain no final shutdown sequence. This is the limit described
in T3. The shell output in C3 was captured on Jenkins. Windows launcher execution remains
unverified. The full run exercised the existing tests only. The proposed regressions above
still need their first run.

### Original order proposed for Jenkins runs

1. Reproduce D1–D3 with real storage, HTTP and gRPC. Establish T3 independently so teardown
   failures are visible throughout the remaining work.
2. Exercise D4–D7, R1–R4 and C1. Inspect durable bytes, indexes, locks and resource ownership
   while each failure is held and again after recovery.
3. Complete C2–C4, R5, A1–A5 and T1–T2. Check the outcomes exposed to callers and operators.
4. After each reproduced issue has a passing regression, repeat the full pipeline and audit
   the retained console, application, helper, Docker and test reports. Keep the
   [coordinated upgrade requirement](../docs/OPERATIONS.md#L1242) in force. A mixed-version
   rollout under writes remains unverified.
