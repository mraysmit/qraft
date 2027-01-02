# Production readiness review, 1 January 2027

See the [2 January follow-up](production-readiness-2027-01-02.md) for the sustained-load
findings, alert delivery checks and candidate verification. The [first-hour checkpoint](endurance-build-158-first-hour.md)
covers the continuing build 158 endurance run.

The [stabilisation review](stabilisation-review-2026-12-31.md) closed 24 findings on build 142.
This programme asks what else could prevent a safe release. The first phase covers distributed
correctness (P1) and the effectiveness of its tests (P13). The second covers network and process
failure (P2) and disaster recovery (P7). The third covers [security and isolation](#p3-security-and-isolation)
(P3). The [local release rehearsals](#local-release-rehearsals) cover performance, resource
pressure, compatibility, deployment, release integrity and monitoring. The [single-host results](#measurements-on-the-jenkins-host)
need a [separate-host rehearsal](#rehearsal-on-separate-hosts) before a deployment decision.

## P1. Distributed correctness

[DistributedHistoryTest](../src/test/java/dev/mars/qraft/raft/DistributedHistoryTest.java)
drives three servers through real HTTP, with independent durable Raft storage, a controlled
clock and a Raft transport that can delay or disconnect peers. The fixture records invocation
and completion at the client. The order of concurrent requests is deliberately left open.

| Scenario | Required observations |
|---|---|
| Conditional KV edits | Race two creates, two edits and then an edit against a delete. Each race has one winner. A stale delete cannot remove a replacement. Check the acknowledged value across election and reopen. |
| Conditional catalog edits | Run the same races on a service instance, using the version returned by a consistent read. Verify the identity, port and version after recovery. |
| Minority proposal | The isolated leader answers an uncertain write with `503 outcome_unknown` and `retryable=false`. The majority can commit a competing write. After healing, the returning server has the majority's value. |
| Session lock | Two sessions contend. The isolated server cannot renew the lease successfully. The successor refuses early takeover, expires the owner, admits one new owner and preserves the acquisition count through release. |
| Reconfiguration during snapshot transfer | Hold the snapshot while the leader demotes a voter and commits a later write. Check the receiving server's configuration and value after delivery and again after reopening storage. |

### What counts as a legal history

[HttpHistoryFixture](../src/test/java/dev/mars/qraft/raft/HttpHistoryFixture.java) records each response
and checks its status, shape and meaning. [LinearHistoryHelper](../src/test/java/dev/mars/qraft/raft/LinearHistoryHelper.java)
searches for a sequential execution that preserves the order of all completed, non-overlapping
calls. A write with an unknown outcome might have no effect, or take effect once at or after
invocation, even after the client timed out. Observed versions must remain stable until a change
and increase across changes, including deletion and recreation. The checker does not infer call
order from Raft indexes. Only consistent reads enter this check. Separate local reads check
convergence after replication.

[The checker tests](../src/test/java/dev/mars/qraft/raft/LinearHistoryHelperTest.java) include
legal overlaps and deliberately impossible observations. Two successful writers using the same
version, two simultaneous lock owners, a lost acknowledged change or a reused version must fail.
The search covers one initially absent object and up to 32 calls, with conditional writes based
on an observed version or zero. Expiry is an explicit event. This evidence is bounded to the
operations and schedules exercised. It does not establish correctness for arbitrary histories,
multi-key transactions or independent hosts.

### Supporting recovery and failure tests

- [Snapshot installation](../src/test/java/dev/mars/qraft/raft/RaftNodeInstalledSnapshotSequencingTest.java)
  checks transfer identity, restart from the first chunk and rejection of stale boundaries.
- [Offline recovery](../src/test/java/dev/mars/qraft/server/recovery/OfflineRecoveryTest.java)
  checks that a snapshot can seed a server after the WAL has been fully compacted, that a
  metadata-only directory cannot and that an unrelated output cannot be accepted as a completed
  recovery. Compare source contents before and after, then read recovered values from a running server.
- The [recovery runbook](../docs/OPERATIONS.md#recover-a-cluster-that-lost-its-quorum) still governs
  real quorum loss. The tests use isolated temporary directories.

## P13. Test effectiveness

A rejection must preserve the state it protects. Check the voter set and last log index on a
refused removal, the original instance on a refused service edit, and the stored value on a
refused key deletion. For blocking reads, observe the actual index wait before sending the write.
Exercise missing leaders across read routes and distinguish consistent reads from stale reads.
Exercise identity handling through HTTP and HTTPS, TLS key rotation across generations, DNS wire
format limits and malformed replies. The coverage measure is the default Java JaCoCo report.
Compare the unrounded fraction with the 90% target independently of the configured build gates.

For each confirmed defect retain a failing regression on the original behaviour before changing
production code. Run all suites on the corrected revision and follow [the audit procedure](../docs/TESTING.md).
Record the checkout, test totals, skipped tests, coverage denominator and disposition of log findings.

### A peer removal can select the wrong server

The [HTTP contract](../docs/HTTP_API.md) takes one peer name or ID. The old parser replaced a
repeated parameter with the last value. It also treated a second blank selector as absent.
An authorised request could remove a voter without unambiguously identifying one.

[Consul's removal endpoint](https://developer.hashicorp.com/consul/api-docs/operator/raft#delete-raft-peer)
identifies a peer by ID or address. [The Raft library](https://pkg.go.dev/github.com/hashicorp/raft#Raft.RemoveServer)
takes one server ID for removal. Qraft keeps its name or ID interface and checks the number of
selectors when parsing the HTTP request. A second selector, even with an identical value, now
returns `400 invalid_request` before calling the membership service.

[HttpApiServerOperatorTest](../src/test/java/dev/mars/qraft/server/http/HttpApiServerOperatorTest.java)
uses a fresh three-voter cluster for each case. It checks two distinct names, a percent-encoded
parameter name, an identical repeated name, both orders of a blank ID with a name and two IDs.
Each case verifies the response, the complete voter configuration and the last log index.
Existing positive controls exercise valid removals by name and by ID.

## Build evidence

[Jenkins 143](http://192.168.137.32:8080/job/Qraft/143/) checked out `c7dfdbd`. All five HTTP
histories and five checker tests passed. The full run passed 2,485 default Java tests, 497 UI
tests, 38 end-to-end tests and 102 Docker tests, with no skips. The audit covered 381,580 lines
in 945 files, including 26 helper logs, 178 Docker logs and 352 pairs of XML and text reports.
There were no unexplained errors. The default Java report covered 8,206 of 9,220 branches
(89.00%), leaving 92 to reach the target at that denominator.

[Jenkins 144](http://192.168.137.32:8080/job/Qraft/144/) checked out the test-only revision
`1314928`. Exactly six of 2,519 Java tests failed. Every ambiguous request returned `200 REMOVED`,
changed the voter set and advanced the log from 3 to 4. The audit covered 250,924 lines in 640
files. All failure traces came from these six cases and their reports. The pipeline stopped
before the later suites. The fix followed in `1412356`.

[Jenkins 145](http://192.168.137.32:8080/job/Qraft/145/) tested `1412356`. All 3,156 tests
passed with no skips. The default Java suite ran 2,519, the UI ran 497, end-to-end ran 38 and
Docker ran 102. All 14 operator tests passed, including the six regressions. The five histories
retained 69 calls with 138 distinct invocation and completion events within their respective
histories. The KV and catalog races each had nine overlapping pairs. The [coverage target](../docs/archive/task-list-java-branch-coverage-90-2026-12-30.md)
was met with 8,342 of 9,222 Java branches (90.46%).

The audit read 382,880 lines in 944 files, including 26 helper logs, 178 nonempty Docker logs
and 352 pairs of XML and text reports. The 12 keyword matches came from the compiler help,
a UI test name, video event names and successful WAL recovery. No unexplained errors or traces
remained. The attributed Tempo startup failure was followed by successful WAL replay. A follower
refused an old snapshot at its protected index of 19, then completed snapshots at 28 and 33.
Ten client logs reported incomplete deregistration during teardown after all three servers
were tried. The last attempt in each case reported a transport failure. The
[shutdown procedure](../docs/OPERATIONS.md#graceful-stop) explains when automatic expiry may
be needed. Include client shutdown order in the deployment rehearsal.

## P2. Network partitions and process failure

The [gRPC integration test](../src/test/java/dev/mars/qraft/raft/GrpcRaftIntegrationTest.java)
runs three Raft nodes with manually advanced timers and real loopback connections. A
[TCP relay](../src/test/java/dev/mars/qraft/raft/GrpcLinkFixture.java) on each leader connection
holds the bytes coming back from the follower. The test waits until **both** followers have
the proposed entry and both relays have a reply. A separate channel from the third voter
can still reach the leader. The leader's commit index must remain unchanged and the HTTP
write must remain pending until a reply is released.

Release one reply, commit another edit through the majority, then release the late reply.
All three state machines must converge. The HTTP history must admit a legal order, including
a refused retry using the older version. The [keepalive tests](../src/test/java/dev/mars/qraft/raft/GrpcRaftKeepaliveTest.java)
use the same relay to discard traffic on an existing connection. A subsequent RPC must reach
the peer on a new connection.

The [running partition tests](../src/test/java/dev/mars/qraft/raft/DockerRunningPartitionTest.java)
include a suspended leader whose process cannot advance its timers. Its peers must elect a
successor in a higher term. A conditional write must succeed once. Repeating the write with
the old version and attempting to delete with that version must both fail. After resumption,
check the local value and version on each named server, including the former leader.
The [durable restart tests](../src/test/java/dev/mars/qraft/raft/DockerDurableRestartTest.java)
also kill a leader during an HTTP request, check the previous acknowledgement and examine
the successor's state before retrying the interrupted creation.

## P7. Disaster recovery

The [Consul disaster recovery guidance](https://developer.hashicorp.com/consul/docs/manage/disaster-recovery)
calls for regular restore tests. Qraft's [backup procedure](../docs/OPERATIONS.md#backup) uses a
complete stopped directory. As in [Raft's RecoverCluster](https://pkg.go.dev/github.com/hashicorp/raft#RecoverCluster),
forcing a new voting configuration can commit entries that never reached the old quorum.

[DistributedHistoryTest](../src/test/java/dev/mars/qraft/raft/DistributedHistoryTest.java)
exercises both possible outcomes of an uncertain write. When a majority survives, its competing
write wins after healing. When only the former leader's directory is recovered, the tail can
become visible. In the latter case the test checks a local read before recovery, the inspection
report, the new voter ID, a consistent read before retry and the result of the conditional retry.

[DockerLostQuorumRecoveryTest](../src/test/java/dev/mars/qraft/raft/DockerLostQuorumRecoveryTest.java)
keeps a client record outside the data volumes. It creates distinct keys once with `cas=0`,
requires a successful reply and a consistent read, then checks each local replica. The
packaged `inspect` and `recover` commands must report the expected source ID, log and snapshot
boundaries, a fresh seed ID and the next log index and term.

- In the survivor exercise, both acknowledged keys must be present.
- In the backup exercise, both keys written before the copy must survive and both keys written
  after the copy must be absent. A missing key must return `404 key_not_found`. Timeouts and
  malformed responses fail the check.
- Each recovered seed must commit a fresh write. The isolated test then deliberately restarts
  the old majority, verifies that its history cannot enter the new cluster and rejoins the two
  empty replacements. The three voters must have new IDs and agree on all receipts. During an
  actual recovery, **keep excluded servers stopped** as the [runbook](../docs/OPERATIONS.md#recover-a-cluster-that-lost-its-quorum)
  requires.

The `Recovery drill` lines in the retained Maven output count the tracked KV writes only.
Elapsed time starts immediately before stopping the first server for the loss simulation and
ends after a consistent read confirms a fresh write on the sole recovered voter. It includes
shutdown, offline inspection, recovery and seed startup. Detection, operator decision time,
backup retrieval from another site, rebuilding three voters and restoring client traffic are outside
that interval.

### Measurements on the Jenkins host

[Jenkins 146](http://192.168.137.32:8080/job/Qraft/146/) checked out `63313cd`. Each row is
one exercise with three server containers on a single host, temporary storage and a small
synthetic workload. Read these as observations for a repeatable test. No service-level targets
were supplied for this environment.

| Source | Last source index | Recovery index | Acknowledged KV writes tracked | Missing after recovery | First verified new write |
|---|---:|---:|---:|---:|---:|
| Stopped survivor | 10 | 11 | 2 | 0 | 13.633 s |
| Offline backup | 13 | 14 | 4 | 2 | 12.275 s |

The backup lost precisely `after-backup` and `last-before-loss`. Both were acknowledged and
visible on every old replica before the simulated loss. Both pre-backup receipts matched the
restored entries, including their versions. The same comparisons passed on each of the three
replacement voters. The independent cold-start scenario returned `outcome_unknown` for a
conditional write against version 3, exposed its value at version 4 after recovery and refused
the old conditional retry. The eight recorded histories across P1, P2 and P7 contained 91 calls.
Each history had a distinct invocation and completion event for every call.

### Regression and audit record

The complete build passed 3,159 tests with no skips, including 2,521 default Java tests, 497 UI
tests, 38 end-to-end tests and 103 Docker and slow tests. JaCoCo covered 8,348 of 9,222 branches
(90.52%) and 16,888 of 17,840 lines (94.66%). No production code changed.

The audit covered 383,252 lines across 954 files, including 26 helper logs, 178 nonempty Docker
logs and 352 pairs of XML and text reports. The twelve keyword matches were compiler help, a
UI test name, video event names and successful WAL recovery. No unexplained errors or stack
traces remained. The attributed Tempo startup failure was followed by completed WAL replay.
Server 2 rejected an old snapshot at its protected index of 20, then completed a snapshot at 32.
As on build 145, ten clients logged incomplete deregistration during teardown. In every case all
three servers had been tried and the last attempt ended in a transport failure. Test client-first
shutdown separately in P10.

### Rehearsal on separate hosts

1. Record the release digest, three distinct failure domains, storage and network characteristics,
   expected workload, acceptable data loss and recovery time. Keep client receipts and backups
   outside the failure domains. Use disposable hosts isolated from production discovery and traffic.
2. Record voter IDs and addresses. From a separate client, record the start, end, result, request
   ID, expected version and observed value for each operation. Keep local reads separate from
   consistent reads. Use the same guarded writes and stale retries as in the histories above.
3. Exercise one direction at a time using the approved staging network controls. Verify the
   reverse path independently. Delay both followers' replies, release one, then release the other
   after a subsequent write. Separately suspend and then resume a leader. In another run stop it
   abruptly. Verify quorum, elections, committed values and retries after each fault. Restore
   reachability and verify each replica before the next fault.
4. Rehearse the [offline procedure](../docs/OPERATIONS.md#recover-a-cluster-that-lost-its-quorum)
   from a stopped survivor and separately from a retrieved backup. Keep the old cluster isolated.
   Check the inspection report, membership, precise missing receipts and any uncertain outcomes.
   Measure outage to first verified write, to full voting membership and to client traffic.
5. Preserve the operation history, logs, configuration with secrets removed, timestamps and
   membership before and after recovery. Investigate any unexplained outcome or disagreement.
   Accept the deployment only after comparing measured recovery and data loss with its targets.

## P3. Security and isolation

### What the checks establish

| Check | Evidence required |
|---|---|
| Production settings | [A running server](../src/test/java/dev/mars/qraft/server/QraftServerAclStartupTest.java) accepts its file-backed management token. An anonymous configuration read returns `403 permission_denied`. An authorised read reports the configured production profile, enabled ACLs, deny policy and management file path. Its body and the server log omit the token value. [Configuration tests](../src/test/java/dev/mars/qraft/server/config/AppConfigAclTest.java) reject open production profiles. |
| Isolation | [The HTTP KV test](../src/test/java/dev/mars/qraft/server/http/HttpApiServerKvTest.java) puts the same key in three populated scopes. A writer can read, replace and recursively delete its own copy. Raw reads, writes, single and recursive deletes outside that scope must return `403 permission_denied`. The other tenant and the sibling namespace must still return their original bytes. [Catalog checks](../src/test/java/dev/mars/qraft/server/http/HttpApiServerAclEnforcementTest.java) also cover service names, replacement and filtered reads. |
| Revocation | [Three Docker servers](../src/test/java/dev/mars/qraft/raft/DockerAclTest.java) must first return the same accessor for a valid token, then all answer `403 token_not_found` after deletion. The management token must still work on each replica. Require an actual client readiness response of 503 and check its explanation and log for disclosure. |
| Renewal | [Server handshakes](../src/test/java/dev/mars/qraft/server/QraftServerTlsReloadTest.java) must observe the changed certificate on both HTTPS and Raft. [Client heartbeats](../src/test/java/dev/mars/qraft/runtime/ClientTlsReloadTest.java) use mutual TLS with a test peer that closes each connection. Compare the peer certificate before and after live replacement against the two fixture certificates. A reload log alone cannot establish what a peer received. |
| Secrets | [Storage recovery](../src/test/java/dev/mars/qraft/raft/AclSecretStorageTest.java) exercises token lookup and checks WAL and snapshot contents. [The release JAR test](../src/test/java/dev/mars/qraft/runtime/PackagedSecretsEndToEndTest.java) reads every entry, including UI assets, checking sensitive names, the Docker management fixture and a marker from each test private key. |
| Runtime image | [The Docker test](../src/test/java/dev/mars/qraft/raft/DockerRuntimeImageTest.java) runs the built image without a network or host mounts, as its default user. Check UID and GID 1001, the application directory contents, read and write permissions and the JAR digest against `target/qraft.jar`. Record the JRE, Alpine release and installed source package revisions. |

Qraft, like [Consul](https://developer.hashicorp.com/consul/docs/secure/acl), authorises requests with
tokens and policies. The [Raft transport](https://pkg.go.dev/github.com/hashicorp/raft#NetworkTransport)
has a separate job. Verify peer authentication independently of HTTP permissions.

### Findings and regression evidence

| Jenkins build | Observation and disposition |
|---|---|
| 147 | Both [dependency checks](../src/test/java/dev/mars/qraft/runtime/ResolvedDependenciesTest.java) found the reviewed versions in the real test class path and npm lockfile. Build 146 had 11 matches among 72 third-party Java packages. All ten npm findings were development tools, with two locked versions of one package. The runtime npm check was clear. |
| 148 | Both dependency checks passed. Image tests detected the missing package refresh and recursive application ownership. Three metrics tests failed on a missing `BoundLongCounter` and the HTTP test recorded zero requests. Importing the matching OpenTelemetry stable and alpha dependencies together restored all four tests in 149. [The image](../docker/Dockerfile) now upgrades the base packages and grants ownership only of data and logs. |
| 149–150 | A running client logged renewal while its peer still observed the original RSA certificate over 68 heartbeat connections in 150. The [direct session check](../src/test/java/dev/mars/qraft/common/tls/TlsMaterialReloadTest.java) found the original identity still resumable. [Successful renewal](../src/main/java/dev/mars/qraft/common/tls/TlsMaterial.java) now invalidates cached sessions in the Java HTTPS contexts. A rejected key pair leaves the prior sessions intact. Both tests passed in 151. |
| 149 | A [journal test](../src/test/java/dev/mars/qraft/common/events/EventJournalTest.java) filled a 16-slot queue before the second consumer had taken event one. The test now waits for both independent consumers before the burst, checks all delivered sequences and releases the blocked consumer even on failure. |
| 151, 153 | The three-server scrape test timed out. The Prometheus exporter changed its default bind address from all interfaces to localhost. The configuration tests showed that operators could neither select nor inspect the address. `server.telemetry.prometheusHost` defaults to `127.0.0.1`. The three observability servers explicitly bind the metrics listener to all container interfaces. Follow the [upgrade instructions](../docs/OPERATIONS.md#metrics) for remote scrapers. |
| 152 | All five [session tests](../src/main/ui/src/api/access.test.ts) reproduced a late refusal signing out a different operator. The [HTTP client](../src/main/ui/src/api/client.ts) now compares the session credential it actually sent with the one in use when the response arrives. A refused sign-in candidate or anonymous request cannot expire a session. The original request still reports the refusal. |
| 154 | Two consecutive refusals occurred within one 100 ms step of the [registration test](../src/test/java/dev/mars/qraft/client/QraftClientTest.java). Its manual scheduler runs every task due by the end of that step, including new retries. The test now advances to one deadline at a time and checks the 10, 10 and 20 ms sequence. The runtime uses separate scheduled waits. |

### Dependency and image checks

On 1 January 2027, [OSV](https://osv.dev/docs/) returned no matches for the 71 third-party Maven
coordinates in the shade output of build 155 or its 43 Alpine 3.24 source packages. The separately maintained
`io.github.mraysmit:raftlog-core` JAR is outside the third-party count. [npm audit](https://docs.npmjs.com/cli/v11/commands/npm-audit/)
returned zero matches for the full UI lockfile and for the production selection. The old local
image was a separate observation. Its matched packages were BusyBox, Expat, OpenSSL, SQLite and zlib.
Use [the dependency inventory](../OPEN_SOURCE_USAGE.md) for the versions and redistribution checks.

To repeat the checks, collect the group, artifact and version of each third-party JAR from Maven's
`Including ... in the shaded jar` messages. Query OSV using ecosystem `Maven`. From the Docker test's
`alpine-release` and `alpine-origin` lines, use the distribution's major and minor series, for example
`Alpine:v3.24`, and every distinct source package and version pair. Require a complete response to
each query. Run `npm audit --package-lock-only --ignore-scripts` under `src/main/ui`, then repeat with
`--omit=dev`. Submit only public package names and versions. The regression tests catch the specific
versions seen in build 146. Fresh advisory checks are necessary for each candidate.

The build 155 container used [SapMachine 27.0.1.1](https://github.com/SAP/SapMachine/releases/tag/sapmachine-27.0.1.1)
on Alpine 3.24.4. The version matched the latest stable SapMachine 27 release listed on the review date.
The JAR inside the image and the one the build packaged had SHA-256 `c505a81678a92c6eaf5d64d98bc6dfab80a01a33e5941f57fa182da191cb370d`.
The package checks cover known advisories in the queried inventories. Check the JRE, other build tools
and separately deployed monitoring images against their own release inventories on each upgrade.

### Build 155 and log audit

Jenkins checked out `e046d6f16149fb20f298225eb794bae5327e711a`. All 3,186 tests passed with no skips.
The three-server Prometheus query returned three healthy targets and the span metrics query returned data.
The server logs showed the configured metrics address on all three containers. The six announced
observability ports matched their actual published ports.

| Suite | Passed | Branches | Lines |
|---|---:|---:|---:|
| Default Java | 2,532 | 8,354 / 9,228 (90.53%) | 16,901 / 17,852 (94.67%) |
| UI | 511 | 2,408 / 2,667 (90.28%) | 2,419 / 2,445 (98.93%) |
| End-to-end | 39 | — | — |
| Docker and slow | 104 | — | — |

Vitest 4 reports a different set of branches and statements from Vitest 3. Build 151 measured
89.69% UI branches after the change. Additional tests cover credential changes, policy and role
display, scope prefixes and interrupted watches. Coverage thresholds and exclusions are unchanged.
The [Jenkins archive](../docs/JENKINS.md) now includes the UI summary and branch data.

The build 155 audit covered 387,171 lines in 957 files, including 26 helper logs, 178 Docker logs
and 355 XML and text report pairs. All twelve keyword matches were compiler help, a UI test name,
video event names or successful WAL recovery. The attributed Tempo startup failure was followed
by completed WAL replay. No unexplained errors or stack traces remained. As in build 146, ten
clients warned of incomplete deregistration during teardown. Each tried all three servers for
both service and node deregistration. All ten final node requests and eight final service
requests failed in transport. Two final service requests returned `draining`. The P10
rehearsal tests both shutdown orders.

A separate byte search across 1,930 retained files found none of 11 distinct fixture markers.
These covered the test management and operator tokens, the durable ACL test secrets and a line
from each of five test keys. This check detects those values only. It cannot certify the absence
of arbitrary secrets in a deployment.

### Limits to check at deployment

- The production profile requires ACLs and default deny. Enable and verify TLS separately on HTTPS
  and Raft. Restrict the plain HTTP client listener to trusted callers. Qraft does not check certificate
  revocation. Existing connections can retain the old certificate until they close.
- Server convergence after deletion does not measure immediate rejection by every client.
  [The resolver test](../src/test/java/dev/mars/qraft/client/acl/ClientAclResolverTest.java) checks both
  sides of the default 30-second cache boundary with a reachable server. When servers are unavailable,
  the default `extend-cache` can keep a cached grant beyond that interval. Choose the
  [outage policy](../docs/OPERATIONS.md#enable-acls-on-a-new-cluster) before setting a revocation objective.
- For each release rebuild with fresh base metadata and package layers. Check the actual deployment
  image digest, its JRE, mounted files, listener reachability and the effective configuration at each
  server. Repeat [certificate renewal](../docs/OPERATIONS.md#certificate-renewal) and token revocation
  using the deployment's trust chain, cache policy and long-lived connections.

## Local release rehearsals

The [focused checks](../docs/TESTING.md#release-rehearsals) use the packaged application from
`78c1ebe` on Docker Desktop, Linux containers, loopback HTTP and disposable data. They implement
P4, P5, P8, P10, P11 and P9 and prepare P6 and P12. The local changes are tests, build checks
and documentation. The [operator exercise](../docs/READINESS_REHEARSAL.md) and
[deployment criteria](#verification-still-needed-for-a-release-decision) remain separate.

### P4. Performance and capacity

[DockerCapacityTest](../src/test/java/dev/mars/qraft/raft/DockerCapacityTest.java) warms up 16
cycles on a three-voter cluster. A measured cycle issues a write, a consistent read, an indexed
watch and a session renewal. The watch and renewal can overlap the write. Each response is checked
for status and value or session identity. The test records the nearest-rank percentiles of
individual HTTP calls, including scheduling and network time. It uses the acceptance configuration
with a snapshot threshold of five entries and a one-second check interval.

| Local window | Requests | Requests/s | Write p95 / p99 (ms) | Read p99 (ms) | Watch p99 (ms) | Renew p99 (ms) |
|---|---:|---:|---:|---:|---:|---:|
| Baseline | 400 | 147.8 | 25.745 / 30.089 | 18.128 | 38.780 | 5.803 |
| One follower paused | 400 | 188.3 | 25.028 / 31.021 | 11.048 | 37.232 | 4.026 |
| Follower returning | 400 | 183.4 | 26.102 / 32.974 | 9.954 | 36.145 | 5.515 |

Server 1 had applied index 121 before the pause. The leader reached snapshot 211 and the
last observed KV index was 221 before resumption. The final check required every voter to
cross the snapshot boundary, return the last value locally and agree on a leader and term.
Server 1 refused a stale transfer at its protected index of 162 and installed snapshot 246.
The rejoin window begins on resumption and includes calls after convergence. These short
sequential windows do not isolate the cost of a snapshot or prove a capacity improvement
during an outage. Warmup, caching and host contention affect comparisons.

The endurance smoke run increased concurrency to one, two and four writers on distinct keys.
The 32, 64 and 128 completed cycles took 129, 291 and 579 requests at 141.1, 201.8 and
344.2 requests/s respectively. The first multi-key trial exposed an incorrect test assumption.
The index advances for the entire KV store. A watch can legally return the last receipt while
another key changes. The driver now checks that intermediate value, requires a strictly advancing
cursor and counts each new watch. It requires the expected new value before the next write.
There is no retry of an uncertain write. Establish saturation and usable headroom with the
deployment mix, target rate and latency objective.

### P5. Resource limits and recovery

- [Resource pressure](../src/test/java/dev/mars/qraft/raft/DockerResourceLimitsTest.java)
  limited the CPU quota to half a core, memory to 640 MiB and descriptors to 128. A 192 MiB
  allocation on a private tmpfs and 32 live HTTP connections increased server descriptors
  from 24 to 56. The kernel recorded throttling in 59 of 92 periods since startup. The server
  remained ready and accepted a write. After release, the descriptor count returned within
  four of its initial value. A consistent read confirmed the receipt and a new write succeeded.
  This bounds resource use and exercises pressure. It does not induce an out-of-memory kill
  or consume every descriptor.
- With one CPU, 640 MiB and 256 descriptors, a separate server accepted 13 writes and
  refused the next at the 16-entry limit with `503 leader_unavailable`, `retryable=true` and
  an explicit capacity message. The last acknowledged value remained readable. A snapshot at
  index 15 freed space. The next write survived a graceful stop and restart at term 2.
- [Disk exhaustion](../src/test/java/dev/mars/qraft/raft/DockerDiskFullTest.java) first
  encountered the storage library's 64 MiB minimum at startup on a 16 MiB disk. The final
  test fills a private 96 MiB tmpfs only after a confirmed write. The next append returned
  `503 outcome_unknown` with `retryable=false`. The server fenced itself, answered 503
  on readiness and still refused writes after space was freed. The last acknowledged
  value remained available locally. The initiating I/O failure, sequencer fence, failed proposal
  and later refusal are identified individually in the log audit. The stopped tmpfs is ephemeral.
  The durable restart check above uses a separate persistent container layer.

### P8 and P10. Compatibility and deployment

There is no release tag for the older local JAR. The 20 December package has SHA-256
`93b62007e18dda1f6f86e18f41ebbec6f0293bf00136c36119c26399323e7dd3` and lacks
`PreciseLockTimeProto`. Its original source revision is unverified. Treat this as evidence about
these two packages and the tested operations only.

**A rolling downgrade across the lock time change is unsafe.** The initial mixed-version
exercise retained all three identities while replacing the servers, but the earlier binary
then fenced itself on field 11 of `RaftCommandMessage`. Client registration alone can produce
`precise_lock_time`. Follow the [coordinated upgrade instructions](../docs/OPERATIONS.md#rolling-upgrade).
The older reader must refuse the unknown command. Bypassing that refusal or rolling back
the data directory would compromise recovery.

[DockerRollingDeploymentTest](../src/test/java/dev/mars/qraft/raft/DockerRollingDeploymentTest.java)
now verifies the supported procedure for this pair. It requires three matching voter sets in
addition to readiness. During initial bootstrap, one observed follower already knew the leader
while the configuration endpoint still returned `503 not_configured`.

1. Start three older voters and the older client, commit eight edits and verify a snapshot on
   every server. Stop the client and all three servers. Copy each complete stopped directory.
2. Replace all three packages before starting any voter. Verify the latest receipt, original
   identities and membership. Exercise the older client against the new servers. Pause scheduled
   compaction for this part so the new command remains in the WAL.
3. In isolation, try the previous reader on one stopped voter. Require the precise command
   refusal, a fence and failed readiness. Reinstall the candidate on the same directory and
   verify the same voter ID, membership, receipt and client. No backup is copied over live state.
4. Roll the snapshot policy one server at a time, checking the digest, membership, local values,
   readiness and client checks before continuing. The [replacement test](../src/test/java/dev/mars/qraft/raft/DockerServerReplacementTest.java)
   separately verifies that a server rebuilt from empty storage acquires a different ID.
5. Stop the client first and check removal and a single passing registration after restart.
   Then stop all servers first. The client can exhaust its deadline waiting for outstanding
   requests or finish with refused deregistrations. Both require an incomplete departure warning.
   Verify expired checks after restart, eventual removal and a single passing registration on
   every voter. The candidate-only repeat passed both shutdown orders with an eight-second
   client deadline when the servers stopped first. Its audit covered 2,048 lines in eight
   files, including four container logs, with no unexplained errors.

### P11. Release integrity

The [inventory verifier](../src/test/release/verify-candidate.mjs) checks the checkout, successful
Maven logs, shaded coordinates, runtime UI lock entries and immutable local image. It compares the
JAR, entrypoint, licence and notice bytes with the inspected image and compares the Alpine inventory
with the test output. Separate negative controls changed the JAR digest, image ID and Alpine list
in copies of the evidence. Each was refused before a manifest was written.

| Local evidence | SHA-256 |
|---|---|
| Packaged JAR | `8a4fd5663e673407f0726e8a031ca8179d33b37b55b8910356eb33a37d4cc7e7` |
| Docker image configuration | `d1cdf775f6e9642424b8ba9544097fb7646986b2eb3f4b57fa71e116795a2f8c` |
| Initial local manifest, including log hashes | `7ac0161ad1d0cfc9108a91ef3314165ccec61bdada6e62f44d3d635434f49e81` |

Build 156 and the local inventory agreed on all 72 Maven coordinates and 43 Alpine origins.
The manifest also includes 73 runtime npm lock entries. The repeat advisory check returned
no matches for 71 public Maven coordinates and 43 Alpine origins, and zero findings for the
runtime and complete npm lockfile selections. The limitations of [the P3 inventory](#dependency-and-image-checks)
apply. The build 156 JAR digest was `51beb7ce87ace46713f6898840bef6c1027fc6d021bcd95a86541ac86e1ce260`.
Independent builds produced different bytes. Preserve the actual tested artifact. The local
build contained 466 top-level Qraft classes with matching handwritten or generated sources. The eight staged UI resources matched the generated files by digest. The local inventory
is unsigned and does not establish a published registry digest or reproducible packaging.

### P9. Alert detection and delivery

[DockerAlertRoutingTest](../src/test/java/dev/mars/qraft/raft/DockerAlertRoutingTest.java)
takes measurements from a real deployment and publishes one probe series at a time.
Prometheus evaluates [the test rules](../src/test/resources/readiness/rules.yml) at 500 ms
intervals. An isolated HTTP receiver implements the Alertmanager v2 notification endpoint.
Each receipt must carry the expected alert, routing label, affected node and diagnostic text.
Each recovery must produce a resolved notification for the same alert.

| Fault | Trigger and recovery | Route | First firing receipt (ms) | Resolution receipt (ms) |
|---|---|---|---:|---:|
| Lag | Pause a follower, make ten writes, observe lag on the leader, then resume and require zero lag | Operations | 790 | 637 |
| Quorum | Pause both followers, require HTTP 503 with `no_leader`, then restore agreement | Operations | 2,467 | 640 |
| Storage | Grow storage beyond 64 KiB, overwrite the value and wait for compaction below the threshold | Operations | 380 | 320 |
| Expiry | Let a ten-second TTL lapse, confirm the session has disappeared, then verify a replacement | Operations | 20,666 | 523 |
| TLS | Use the wrong root, require a failed handshake and verify a new connection with the correct root | Security | 5,364 | 418 |

Firing times include the action that introduced the fault, waiting for the observed condition
and notification delivery. Resolution times start after publishing the recovered sample. The
TLS check waits for the packaged server to start and uses the published IPv4 loopback address.
The test route labels do not page anyone. These probes are specific to the exercise. Test real scrape intervals, thresholds, routing,
deduplication and operator receipt with the deployment monitoring system.

### P6 and P12. Endurance and operator preparation

The [extended driver](../docs/TESTING.md#extended-endurance-run) completed a dedicated 60-second
trial with two workers, finishing the last window before exiting. It completed 3,072 cycles and
15,049 workload requests. All voters reached applied and snapshot index 3,082. Each WAL ended
at 31 bytes. The retained samples include heap and collection counters, thread counts, open
descriptors and storage. A minute cannot establish long-term growth or stability.

During the run a separate HTTP client followed the [operator checks](../docs/READINESS_REHEARSAL.md).
Three distinct voters reported ready, term 1 and leader server2. A guarded write returned
`200 true`. The duplicate returned `200 false`. Every local read returned the same original
value at version 1,213. The audit read 4,997 lines in ten files including the combined container log.
No unexplained errors remained. This was automated verification. An independent operator still
needs to diagnose an undisclosed fault, time recovery and record gaps using only the published
procedures.

The second dedicated 60-second trial verified the JAR digest on all three containers and
compared the three distinct server IDs with the voting configuration before writing. It
completed six full windows, 6,144 cycles and 30,560 workload requests. All three servers
reached applied and snapshot index 6,152, with a 31-byte WAL and a 4,272-byte snapshot each.
All three completed graceful shutdown. The audit covered 8,399 lines in nine files with no
unexplained errors.

### Focused verification record

The first combined run passed 12 tests from eight classes, including the pipeline contract and
the previous-package drill. The Docker checks used the local package. The audit read 6,482
lines in 37 files, including 19 captured container logs and eight pairs of reports. The six exception checks
on reprinted headers corresponded to three full-disk events in each of the Maven and application
logs. The matching Docker archive contained each original flagged exception and trace. The three
other matches were the JSON `error` field of the verified capacity refusal. No unexplained
errors remained. The client exhausted its eight-second deadline with the servers down. Every
restored voter reported expired checks before removal.

The final combined run verified the installed JARs, fresh shutdown records and log capture
rules. It passed 68 tests across ten classes with no skips. The audit covered 6,843 lines in
41 files, including 19 Docker logs and ten pairs of reports. The same nine matches were
accounted for. The archive showed the original full-disk failure on append 4, the fence,
the failed proposal and the subsequent refusal. The inventory verifier confirmed the same
JAR and image digests and dependency counts. The manifest for this run has SHA-256
`cd26d1820f197ee34df97917043aef80db62d8f3b6568597a2e8ac0e83e26de4`.

Earlier focused runs exposed the following issues in the verification procedure.

- The disposable disk had to exceed the storage startup minimum before testing a live failure.
  Java's termination status on the container's SIGTERM was 143. Verify exit status, the absence
  of an out-of-memory kill, the completed shutdown and the contents of reopened storage.
- An initial bootstrap needs a complete membership check in addition to leader agreement.
  A downgrade across the unknown command boundary needs a refusal check. Distinguish a client
  deadline from a completed attempt against every stopped endpoint.
- The Windows Docker CLI split the quoted shell expressions in the image inspection. The
  [inspection](../src/test/java/dev/mars/qraft/raft/SharedDockerClusterFixture.java) now uses
  fixed paths and the immutable image ID. The release checks passed on Windows.
- The initial TLS probe reached the listener during startup. A later five-second connection
  deadline expired during a trusted handshake. Wait for startup, use the published address
  and check a trust failure separately from successful connections on both sides.
- A second writer legitimately advances the store index. Keep checking watch values as
  described in P4.

## Jenkins build 156 and release decision

Jenkins checked out `78c1ebe0da26964bab35e2a7b07c8ffeb941e2a4`. All 3,186 tests passed in
46 minutes 26 seconds with no skips. The coverage gates passed.

| Suite | Passed | Branches | Lines |
|---|---:|---:|---:|
| Default Java | 2,532 | 8,353 / 9,228 (90.52%) | 16,902 / 17,852 (94.68%) |
| UI | 511 | 2,408 / 2,667 (90.28%) | 2,419 / 2,445 (98.93%) |
| End-to-end | 39 | — | — |
| Docker and slow | 104 | — | — |

The audit read 386,248 lines in 957 files, including 26 helper logs, 178 Docker logs and
355 paired XML and text reports. All twelve keyword matches were compiler help, a UI test
name, video event names or successful WAL recovery. The flagged Tempo startup failure was
followed by completed WAL replay. No unexplained errors or stack traces remained. None of
the eleven P3 fixture markers appeared in the 1,930 retained files.

- Ten clients reported incomplete departure during simultaneous shutdown. Each tried all
  three servers for service and node deregistration. Two final service attempts returned
  `draining`. The remaining eight and all ten final node attempts failed in transport.
  The P10 drills check the consequences and the client-first shutdown procedure.
- In the lost-quorum tests the surviving directory preserved both acknowledged keys and
  the first verified write took 10.136 seconds from stop. The backup preserved two of four
  keys, losing exactly the two written after the backup. Recovery took 10.340 seconds on
  the same host. These timings exclude retrieval and operator response.
- All six advertised observability ports matched the published ports. The development
  stack published ports on all host interfaces. Keep the test host isolated. The console
  recorded 125 test volume creations and 125 matching removals, each after creation.
  No removal lacked a matching creation.

**Hold promotion.** This build covers the pushed revision. The new checks and
[release inventory stage](../docs/JENKINS.md) were verified locally and the Jenkins pipeline
validator accepted the edited file. A full build of the revision containing those changes
must still produce the archived candidate, manifest and audit. Retain its digests for the
deployment checks below. The compatibility boundary and operator and endurance requirements
remain release conditions.

## Verification still needed for a release decision

Use isolated data, release artifacts and a representative deployment. Record the expected load,
topology, supported upgrade paths, latency and availability objectives, maximum acceptable data
loss and time to restore service before measuring them. The local and Jenkins evidence above
covers controlled scenarios on single hosts. The table below lists the deployment-specific
work required to make a release decision.

| Order | Verification | Evidence needed |
|---|---|---|
| P2 | Network partitions and process failure | Repeat the [Jenkins scenarios](#p2-network-partitions-and-process-failure) across independent hosts. Verify timing and convergence under the target workload. |
| P7 | Disaster recovery | Repeat both [recovery drills](#p7-disaster-recovery) with the deployment backup, storage and workload. Include retrieval, operator response and client restoration in the outage measurement. |
| P3 | Security and isolation | Repeat the [deployment checks](#limits-to-check-at-deployment) with the release image, private network, trust chain and cache policy. Confirm revocation timing and restrict access to metrics. |
| P4 | Performance and capacity | Record throughput and tail latency under representative read, write, watch and session loads. Repeat while a follower catches up and while snapshots run. Establish usable headroom. |
| P5 | Resource exhaustion | Bound CPU, memory, file descriptors and disk space. Verify backpressure, readiness, fencing, shutdown, durable restart and return to normal load. |
| P8 | Compatibility | Exercise supported mixed versions, old storage, snapshots, API clients and configuration. Rehearse the documented rollback or restore boundary. |
| P10 | Deployment | Install from clean hosts, roll a change, drain, replace a voter and rejoin clients. Check deregistration when clients stop first and expiry when servers stop first. |
| P11 | Release integrity | Trace the tested revision to each artifact digest. Verify dependencies, inventory, provenance and the contents of the shipped image and packages. |
| P9 | Observability | Use actual faults to trigger alerts for quorum, lag, storage, expiry and TLS. Check detection time, routing, diagnostic context and recovery signals. |
| P12 | Operational rehearsal | Have an operator use only the published runbooks to diagnose and recover a failure. Record time, actions, missing instructions and independent state checks. |
| P6 | Endurance | Propose a 72-hour run followed by seven days at the target workload. Track growth in heap, threads, descriptors, WAL, snapshots and latency across maintenance cycles. |

Retain results against the exact release candidate. Stop promotion on an unexplained error,
a violated safety condition, an unverified restore path or a missed operating target.
