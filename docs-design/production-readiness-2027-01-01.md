# Production readiness review, 1 January 2027

The [stabilisation review](stabilisation-review-2026-12-31.md) closed 24 findings on build 142.
This programme asks what else could prevent a safe release. The first phase covers distributed
correctness (P1) and the effectiveness of its tests (P13). The second covers network and process
failure (P2) and disaster recovery (P7). The third covers [security and isolation](#p3-security-and-isolation)
(P3). The [single-host results](#measurements-on-the-jenkins-host)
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
both service and node deregistration and ended with a transport failure. Keep the client-first
shutdown rehearsal in P10.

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

## Verification still needed for a release decision

Use isolated data, release artifacts and a representative deployment. Record the expected load,
topology, supported upgrade paths, latency and availability objectives, maximum acceptable data
loss and time to restore service before measuring them. P2, P3 and P7 have single-host evidence above. The remaining criteria require
deployment measurements.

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
