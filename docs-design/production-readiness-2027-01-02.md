# Production readiness review, 2 January 2027

**Hold promotion.** This record continues the [1 January review](production-readiness-2027-01-01.md).
The deployment-specific acceptance criteria still apply. Report single-host results separately
from independent failure domains and human response times.

**A fresh 72-hour exercise started on Jenkins at 20:41 on 2 January (UTC+8).**
See the [qualification record](#jenkins-endurance-qualification) and the earlier
[workstation interruption](#interruption-of-the-72-hour-run).

## Findings from sustained load

### Missing node heartbeats

A two-worker run on three Linux containers passed five windows of 1,024 cycles. It then
failed to renew a session with HTTP 404 and `session_not_found`. The leader recorded the
two nodes' last contacts at 08:51:54.457 and 08:51:55.153 UTC and proposed marking them
unreachable at 08:53:24.463 and 08:53:25.158. Both contacts were over 90 seconds old.
The five-minute sessions had been renewed throughout. The server correctly ended them
when the nodes expired. Both earlier one-minute trials ended before that timeout.

The [regression](../src/test/java/dev/mars/qraft/raft/DockerCapacityTest.java) registers an
active worker and then an idle one on a server with an eight-second node timeout. It first
failed when the active node expired and renewal returned the same 404. The driver now sends
sequenced node heartbeats every two seconds during the workload. Only the idle node expired
on the corrected run. The active node renewed its original session after that expiry.
The two capacity tests passed. The audit covered 2,635 lines across eight files.

The failed long run's original logs and stopped data were retained. Its audit covered
23,918 lines in 22 files. The three reports of the failure came from the same test in the
Maven output and the two Surefire reports. No other failure was found in those logs.

### Startup logging after telemetry configuration

With server telemetry disabled the OpenTelemetry log bridge was still waiting for a provider
after startup. After 1,000 events it reported a full startup queue. The client also had no
installation step. The [fresh-process regression](../src/test/java/dev/mars/qraft/runtime/RuntimeLoggingTest.java)
reproduced the warning in both modes. The launcher now binds the bridge to the host's
existing provider or the library's no-op provider. It creates no exporter and registers no
global SDK on that path. Enabled server telemetry still installs its configured SDK.

The console, text and JSON outputs each contained all 1,001 test events in both modes.
The focused runtime and logging run passed 20 tests. The audit read 10,906 lines in 23 files.
The packaged run passed seven checks with 21,819 lines across 32 files. Neither run emitted
the startup queue warning or any unexplained error.

### Image ownership

An attached endurance run built the shared `qraft-runtime:test` image even when all three
voters already existed. The [callback test](../src/test/java/dev/mars/qraft/raft/DockerImageExtensionHelperTest.java)
observed one unwanted build. The callback now leaves the tag alone for attached runs.
The bounded Docker test and other Docker classes still build their image. Seven image and
endurance tests passed and the audit read 1,214 lines across eleven files.

## Alert delivery and duplicate suppression

The earlier [probe test](production-readiness-2027-01-01.md#p9-alert-detection-and-delivery)
checked the intended route label and retained only the latest state by alert name. The new
check failed on the first lag notification because it could not establish the destination
or the delivery history. The [exercise](../src/test/java/dev/mars/qraft/raft/DockerAlertRoutingTest.java)
now sends real probe results through Prometheus and a private Alertmanager to separate
operations and security paths. It retains each webhook body and path in order.

The lag fault stays active until Alertmanager has received at least two firing submissions
through its v2 API. An initial counter check omitted the version label. The live counters
showed seven v2 submissions and one webhook. The revised assertion checks both labels.
Each of the five faults produced a single firing and a single resolution at the expected
destination with the same fingerprint. The final focused run with the pipeline contract
passed six tests. The audit read 828 lines in 13 files. This private route cannot verify
deployment alert delivery or staff acknowledgement.

## Release integrity

[Archive verification](../docs/JENKINS.md#checking-a-downloaded-candidate) binds the downloaded
manifest to the digest recorded by Jenkins. It checks the checkout, Maven output, target JAR,
test image and tracked build inputs. The pipeline saves the image by immutable ID and hashes
the resulting archive before publication. An isolated local export contained one image with no
tags. Reloading it preserved its ID and the existing shared tag.

One positive and seven negative [archive tests](../src/test/release/verify-archive.test.mjs)
cover the package, image, manifest, Docker log, ambiguous package logs, failed builds and
wrong revisions. The pipeline contract first failed on the missing checks and then on the
missing image archive. Both checks now pass. A trusted console and Git history are required.
The archive digest, the local image ID and a published registry digest identify different
objects.

## Fifteen-minute endurance rehearsal

The repeat used the corrected local package on Docker Desktop. Each of three voters had one
CPU and 960 MiB of memory. The development profile had ACLs disabled, disposable data and
loopback-only HTTP ports. The local JAR SHA-256 was
`5701a154ed85a95be34b7e68eb36d5af6d01149594d88d020be7a2936722ca96`.
Two workers completed 65 windows, 66,560 cycles and 330,948 workload calls. The last window
finished before shutdown. The audit read 251,569 lines across 23 files before cleanup and
found no unexplained errors. All three voters recorded a graceful stop in their console,
text and JSON logs. The cleanup log confirmed removal of the exercise containers and network.

The median active request rate per window was 566.2 requests/s, with a range of 77.5 to
609.2. Each worker measured its own HTTP calls. The table summarises the 130 worker-window
p99 values per operation. The figures are in milliseconds and exclude node heartbeats.

| Operation | Minimum p99 | Median p99 (lower middle) | Maximum p99 |
|---|---:|---:|---:|
| Write | 20.830 | 28.616 | 1,433.751 |
| Read | 4.899 | 7.290 | 525.178 |
| Watch | 13.129 | 23.216 | 1,086.495 |
| Renew | 1.480 | 2.051 | 73.167 |

Window 26 had both the lowest throughput and the highest write p99. Leader snapshot duration
reached 1,524 ms and WAL compaction reached 1,155 ms during that window. These overlapped
in time on a shared host. The measurements do not establish a single cause. Window 27
reached 481.6 requests/s. Repeat this comparison on dedicated storage with the target load.

A separate HTTP client created a key at version 101 and verified the value on each voter.
With every voter at applied index 47,750 it repeated the check. Both duplicate creations
returned `false` with the original version and value intact. Across the run, all 19 leader
warnings about rejected snapshot transfers matched follower refusals of a stale snapshot
by request ID. Six other warnings identified the development access settings.

| Voter | Applied and snapshot index at end | Final WAL / snapshot bytes | Peak sampled threads / descriptors | Final old generation (KiB) |
|---|---:|---:|---:|---:|
| server1, leader | 67,397 | 31 / 4,617 | 61 / 34 | 38,435.4 |
| server2 | 67,397 | 31 / 4,617 | 47 / 26 | 11,345.0 |
| server3 | 67,397 | 31 / 4,617 | 51 / 25 | 11,689.6 |

There were 198 resource samples and no full collections. The final old generation sizes
cannot establish retained heap after collection. The longer exercise must compare equivalent
points after compaction and collection.

## Jenkins build 157

Jenkins checked out `e6aae0824d4718b22c337301a1fb015970f9e721`. All 2,532 default,
39 end-to-end, 111 Docker and 511 UI tests passed. The audit read 389,198 lines in 986
files, including 26 helper logs, 197 Docker logs and 361 XML and text report pairs. The
disk-full errors in the summaries matched the original, explicitly attributed storage,
fence and proposal failures. Tempo completed WAL replay after the declared startup failure.
All 125 recorded volume creations had matching removals. No unexplained error or stack
trace remained. None of the eleven synthetic markers appeared in 1,960 retained files.

| Coverage | Lines | Branches | Methods or functions |
|---|---:|---:|---:|
| Java | 94.68% | 90.50% | 96.78% |
| UI | 98.93% | 90.28% | 96.53% |

The backup drill preserved two of four acknowledged keys. It lost exactly the two writes
after the backup. The survivor drill preserved both acknowledged keys. From stop to verified
write the drills took 9,647 ms and 9,171 ms respectively. Neither time includes human response.

The [archive verifier](../src/test/release/verify-archive.mjs) confirmed JAR SHA-256
`d7ec4a06c2ac9887369f06de577a50c7497004272ad7cc4037e3b267c340a98e`.
Build 157 recorded the image ID but predates the archived image and subsequent fixes.

## Shutdown and downgrade isolation

The earlier [upgrade procedure](production-readiness-2027-01-01.md#p8-and-p10-compatibility-and-deployment)
called for an isolated downgrade. The original exercise left two voters and the client
running. The audit rejected a run that had passed its functional checks. At 09:21:57 UTC a
peer requested a vote while the old binary was shutting down. Its log contained an unflagged
`DrainingException` from `RequestVote`.

The [transport regression](../src/test/java/dev/mars/qraft/raft/GrpcRaftServerTest.java)
kept the listener open while the current node stopped. The first run returned `INTERNAL`
and the log check independently reported the unflagged trace. A request refused at admission
now returns `UNAVAILABLE` with an explicit shutdown reason. The term remains unchanged.
The span retains the exception and the log identifies the refused request. Storage failures
and other exceptions still take the existing error path. All 51 transport, shutdown and
transition logging tests passed. The audit read 14,535 lines in ten files.

The [upgrade regression](../src/test/java/dev/mars/qraft/raft/DockerRollingDeploymentTest.java)
found server2 running before the old reader opened server1. The exercise now stops the client,
confirms deregistration, waits for server1 to apply the leader's observed index and stops
all three voters. It checks the peers and client are offline before opening the old reader.
The candidate must then restore the original identity, voter configuration and receipt before
the client rejoins.

Overlapping local `npm ci` processes in the shared UI tree also caused a packaging failure
with `ENOTEMPTY`. The locked install and UI build succeeded once run separately. The tested
local package came from a private source copy with the three changed Java files checked by
digest against the working tree. Its JAR SHA-256 was
`cae356088bc11ad73c202c26a370fb62967a69e53048a58133b2cb8aaacffe2a`.

The rerun used previous JAR SHA-256
`93b62007e18dda1f6f86e18f41ebbec6f0293bf00136c36119c26399323e7dd3`.
The reader fenced on field 11 with readiness HTTP 503. The candidate restored all three
voters, completed the policy roll and verified both shutdown orders. The runtime image and
upgrade checks passed with 3,966 lines across ten files, including all four container logs.
The audit found no unexplained errors. This historical package exercises the format boundary.
It does not establish support for an arbitrary combination of releases.

## Endurance evidence retention

The [logging configuration](../src/main/resources/logback.xml) limits each rolling policy
to 1 GiB of archives. Compressing the leader's fifteen-minute sample and extrapolating to
seven days gave about 1,345 MiB of text and 1,487 MiB of JSON. Growth depends on workload
and leadership. Waiting for the last export alone would risk losing early evidence.

A copy of a rehearsal with one text event removed passed the initial local audit. The new
check rejected 498 events against 499 on the console. It accepted the copy after recovering
the event in a compressed roll. It also checked the untouched fifteen-minute trial. The
console, text and JSON counts were the same on each voter, with 72,258 events on server1,
4,831 on server2 and 4,818 on server3. Startup diagnostics and standard error are audited
separately from those counts.

The [long-run procedure](../docs/TESTING.md#extended-endurance-run) now includes copying
stable rolls while the servers run, then merging the final files and verifying the original
hashes. A disposable container test copied two compressed rolls once each and retained their
hashes after the final copy. The workload uses the JAR already inside the image and verifies
it against the separate package. Only configuration files are mounted.

The first two-stage check of that arrangement completed 7,168 cycles and 34,848 calls in
seven windows. The audit read 33,720 lines in 44 files, plus 709 lines of wrapper output.
Both stages completed cleanly with zero unexplained errors and matching event counts.

The final control used the same capture and shutdown scripts as the long run. Two fresh
projects completed 7,168 cycles and 35,057 calls across seven windows. There were 31,432
audited lines across 44 files and 748 wrapper lines. Every voter had matching console,
text and JSON counts. The second stage began only after the first passed its audit.
Both projects stopped cleanly. These short controls verify the procedure only.

## Jenkins build 158

The checkout was `f4194bf0fcb401aa7894cd7782542915b3f9abb6`. The current build exercised
both shutdown orders with the candidate alone. The historical reader used the separately
built local package described above.

### Recovery and load

The backup drill recovered index 16, seeded index 17, and lost the two post-backup writes
`after-backup` and `last-before-loss`. The first verified write took 10,029 ms from stop.
The survivor recovered index 10, seeded index 11 and retained both acknowledged keys.
Its first verified write took 8,780 ms. The WAL pressure exercise accepted 13 writes before
returning `leader_unavailable` at 16 of 16 entries.

Each capacity phase made 100 calls of each type. The table gives aggregate requests per
second and p99 latency in milliseconds on the Jenkins host. Phase order, warmup and the
small sample limit any comparison. These numbers cannot set a production load ceiling.

| Phase | Requests/s | Write | Read | Watch | Renew |
|---|---:|---:|---:|---:|---:|
| Three voters | 116.3 | 72.010 | 16.063 | 74.253 | 4.345 |
| Two reachable | 154.3 | 58.437 | 11.483 | 63.496 | 5.799 |
| Follower rejoining | 128.3 | 56.201 | 18.392 | 78.551 | 5.410 |

### Private alert deliveries

The receiver recorded exactly ten deliveries. Each fault fired once and cleared once on the
expected route. The table shows elapsed milliseconds to observe each notification from the
test's fault and recovery checkpoints. Expiry includes time waiting for the check to expire.

| Fault | Receiver | Firing | Resolution |
|---|---|---:|---:|
| Follower lag | Operations | 1,095 | 612 |
| Quorum loss | Operations | 2,069 | 818 |
| Storage | Operations | 859 | 1,128 |
| Expiry | Operations | 21,698 | 1,022 |
| TLS | Security | 653 | 924 |

### Regression results and log audit

Jenkins finished successfully in 2,944 seconds. All 3,205 tests passed with zero failures
or skips. This count includes the archive tests run outside Maven.

| Suite | Passed |
|---|---:|
| Default Java | 2,535 |
| UI | 511 |
| End-to-end | 39 |
| Docker | 112 |
| Archive verification | 8 |

| Coverage | Lines | Branches | Methods or functions |
|---|---:|---:|---:|
| Java | 94.69% | 90.51% | 96.78% |
| UI | 98.93% | 90.28% | 96.53% |

The log audit read 415,813 lines across 987 files, including 26 helper logs, 199 Docker
logs and 361 XML and text report pairs. The summaries for the failed WAL append, fence
and proposal matched the original attributed disk-full traces. The resource-limit
responses recorded the expected capacity refusal. Tempo completed WAL replay after its
declared startup failure. No unexpected error or unflagged stack trace remained. The
startup queue warning and the vote handling failure did not recur. Eleven synthetic secret
markers produced zero matches in 1,963 retained files. All 125 volume creations had
matching removals.

Eleven client logs reported incomplete departures. Ten recorded transport errors for
both service and node deregistration. The remaining client reached its shutdown deadline.
The deployment test verified expiry and removal after the servers returned. Clients
should stop first during a planned shutdown.

### Download recovery and provenance

The local downloader ran out of memory while buffering the successful build's ZIP in
32-bit PowerShell. A local regression first rejected the buffered path. The private
helpers now stream the archive to disk. The repeat retrieved the same 143.13 MiB ZIP
and extracted the build without retriggering Jenkins. The [recovery instructions](../docs/JENKINS.md#recovering-a-large-archive)
describe the change for other workstations. Credential-bearing helper files stay local.

| Build 158 object | SHA-256 |
|---|---|
| Inventory | `dba4a2fe5d4f84834e55a9173823c0e3c8f39459fff967859947becb047b1946` |
| JAR | `25b83e36faea98fea2456175510f8660d70529c541aa2bada039f144709c328b` |
| Image archive | `2b791087bdaf5b39e75d1baee2a69d356786706ec6aa452f93de63593bf15243` |
| OCI index reported by Jenkins | `cf51aa941c31b41bc0c44885df188232f8f9f6495eae28952efc19f69ae6e9ad` |
| Linux amd64 manifest | `ca10e7c96d51b187d30225fa1d483118e010f1b8945a87ff0434fa699c084db6` |
| Image configuration reported by Docker Desktop | `0f8fab62d2abb963d0bbcbef50b296223cdaf39fde2c957f16231ddb73c93fb6` |

The [archive checks](../docs/JENKINS.md#checking-a-downloaded-candidate) matched the
successful console, requested Git objects, logs, manifest, JAR and image archive. The
local launcher's original ID comparison refused the loaded image. The OCI index referenced
the Linux manifest, which referenced the configuration that Docker Desktop loaded. The
revised check validated the descriptor sizes and digests, platform, configuration and
eight layers in order. The bundled SLSA v0.2 provenance statement identified the same
platform manifest. This checks the references. A trusted signature and publication
record are still required for a distributed release.

The image ran as a non-root user. The JAR, entrypoint, licence and notice matched the
inventory. Loading the image preserved the existing test tag. All 446 top-level Qraft
classes in the Jenkins JAR had corresponding handwritten or generated sources. Seven of
eight UI resources matched the Windows build byte for byte. The only difference in
`index.html` was carriage returns, including one doubled carriage return in the Windows
output. Use the tested JAR and image for deployment rehearsals.

On 2 January the [OSV queries](production-readiness-2027-01-01.md#dependency-and-image-checks)
returned no matches for the 71 public Maven coordinates and 43 Alpine source packages in
build 158. The separate raftlog-core dependency is outside this query. The inventory
listed 73 runtime npm entries. Both runtime and full npm audits returned zero findings
using the exact Git lockfile verified against the inventory. The same checks on build
157 also returned no matches. These results are limited to the inventories and advisory
data queried on that date.

## Long-run status at launch

At 18:30:56 on 2 January 2027 (UTC+8), a dedicated local process started the 259,200-second
exercise with the verified build 158 image. Three disposable voters have one CPU, 960 MiB
of memory and a 512-process limit each. The two workers use loopback endpoints. This
development profile has ACLs disabled. The workload is a repeatable single-host baseline.
No production load, storage class or latency target was supplied.

The first twelve windows completed 12,288 cycles and 61,008 workload calls. A separate
HTTP client created a guarded key at version 9. Both duplicate creations were refused.
After all three voters had applied at least 7,412 entries, the same three voter IDs still
returned the original value and version. The leader was server2 in term 1 at both checks.

The driver stops on a failed workload check, a lost log reader or less than 32 GiB free
at a window boundary. It requires complete shutdown records and a successful audit before
starting 604,800 seconds on a fresh cluster. A stopped or incomplete stage cannot count
towards a later pass. The host, Docker and local processes must remain available. The
earliest possible completion is approximately 5 January for the first stage and 12 January
for both, allowing additional time for setup, full windows and log audits.

The evidence directory is `logs/duration-f4194bf/logs/run-qualify/` on the exercise host.
Each stage has its own `stage.json`, workload log, server output and application files.
The driver writes `result-1.json` and `result-2.json` in the parent directory. Use
`qualify.out`, `qualify.err` and the completion or failure marker one level above the run.
Repeated short trials cannot substitute for either interval.

## Interruption of the 72-hour run

**Failed, incomplete.** The first stage ended after 6,277 seconds of test execution.
The [first-hour checkpoint](endurance-build-158-first-hour.md) remains valid within its
recorded interval. The full attempt completed 598 windows, 612,352 cycles and
3,051,502 workload calls. At the last complete sample all three voters reported
applied and snapshot index 618,376, with server2 leading in term 1.

The following times are local to the exercise host on 2 January 2027 (UTC+8).

| Time | Observation |
|---|---|
| 20:15:35.111 | The driver recorded the last voter sample for window 598. |
| 20:15:36.816 | Docker Desktop recorded a menu Quit action. |
| 20:15:37.288 | The desktop application requested backend shutdown. |
| 20:15:40.201 | Docker requested Linux engine shutdown. |
| 20:15:40.253 | The leader began refusing new work. A consistent read received HTTP 503 with code `draining` and request ID `06aa998f-4d26-4836-9751-366f16a2bd38`. The workload failed its HTTP 200 assertion. |
| 20:15:40.432 | All three server consoles had recorded graceful shutdown. |

The wrapper could no longer reach the Docker API for its stop and final log export.
Its last stage marker says `stopping`. The driver and monitor both exited. The retained
console logs contained eight snapshot refusals, each matched by request ID to a stale
boundary on the named follower. The final application log merge, container inspection
and full audit could not be completed. There was no automatic retry or second stage.

The project-local archive `logs/evidence/build-158/interrupted-72h.tar.gz` preserves 26
files, including the captured console streams, test reports, failure markers and monitor
output. Every archived file matched its source. Archive SHA-256 is
`f0cdee308bdc14c6e507598ae8564864ee07869f85a0998bebbde62ce406240d`.
Preserve the stopped voters for inspection when Docker is available again. A fresh
uninterrupted 72-hour run on an available host must pass before starting seven days.

## Jenkins endurance qualification

[Qraft-Endurance](../docs/JENKINS.md#extended-endurance-runs) uses the archived Qraft build 158
JAR, original workload source and immutable image. Its separate workspace and timeout allow the
standard Qraft job to continue. The workload uses the same two workers and disposable voter limits
as the interrupted run. No time from that attempt counts toward the qualification.

[Build 1](http://192.168.137.32:8080/job/Qraft-Endurance/1/) established the failing baseline.
All four checks failed because the auditor was absent. Compilation passed. The checks cover
incomplete Maven evidence, a stack frame in helper output, missing compressed log rolls and a
duplicate operation in a latency window.

[Build 2](http://192.168.137.32:8080/job/Qraft-Endurance/2/) ran pipeline revision
`b9cce41d67c579220ea49a671a5e9a74b8ab8599`. The four audit checks passed. The 90-second rehearsal
completed four windows, 4,096 cycles and 20,104 requests. Each voter applied entry 4,201 and
advanced its snapshot. The audit read 20,346 lines in 34 files and found no errors. Console,
text and JSON events agreed at 4,883, 656 and 655 respectively for servers 1 through 3.
All three shut down gracefully. The build console, compilation, checks and cleanup were also
reviewed. All three downloaded checksums matched.

| Retained build 2 evidence | SHA-256 |
|---|---|
| [Stage archive](http://192.168.137.32:8080/job/Qraft-Endurance/2/artifact/evidence/smoke.tar.gz) | `8c9bbeefdf311983edf87e6096a155c41d45d4895781db863a28fa166a2706e4` |
| [Audit and samples](http://192.168.137.32:8080/job/Qraft-Endurance/2/artifact/evidence/smoke.json) | `82c0da30886cbee04ac903ea9e0aedb09e1bf3144f17ccc163fc85e374091fd6` |
| [Cleanup log](http://192.168.137.32:8080/job/Qraft-Endurance/2/artifact/evidence/smoke.cleanup.log) | `b93cdb5fb3c16fdc37957af760c7d93044530b1807a2c435e9ef60f7e9ddd7e8` |
| [Console](http://192.168.137.32:8080/job/Qraft-Endurance/2/consoleText) | `ae469c5332cd092969e0813b42c2fd9b3f18176b0e65550e87a987f62ae0809b` |

The downloaded evidence is in `logs/jenkins/Qraft-Endurance-2/` in the project workspace.
Jenkins retention is pinned for Qraft 158 and Qraft-Endurance 2 and 3.

[Build 3](http://192.168.137.32:8080/job/Qraft-Endurance/3/) checked out the same pipeline
revision with `RUN_KIND=qualification`. All four checks passed and Jenkins entered the
259,200-second stage at 20:41:07 on 2 January (UTC+8). The seven-day stage requires a
successful first audit and archived evidence. Both intervals remain open at this checkpoint.
The earliest completion dates are 5 and 12 January, respectively, allowing additional
time for the last workload window, shutdown, log audits and archival.

At 20:41:53 the first window completed 1,024 cycles and 4,888 requests. All three voters
reported server1 as leader in term 1 and had applied entry 1,062. The launch console
snapshot in `logs/jenkins/Qraft-Endurance-3/launch.log` has SHA-256
`5dedbb8e400e8885853c2d2e29d2780c0e7577fb0dc1df504b7322c6b9a24d5c`.

## Release decision

**Hold promotion.** Build 158 passed the bounded regression and log review. The Jenkins
qualification is still in progress. The following [acceptance work](production-readiness-2027-01-01.md#verification-still-needed-for-a-release-decision)
requires evidence outside that build.

| Phase | Evidence still needed |
|---|---|
| P2 and P7 | Partition and recovery drills on independent hosts, with the deployment backup, storage, agreed loss and recovery targets, and end-to-end restoration times. |
| P3 and P9 | Deployment trust chain, ACL and cache settings, network access, private metrics, production alert routes and acknowledgement. |
| P4 and P5 | Representative workload, resource limits, storage latency, service objectives and capacity margin. |
| P6 | Complete both intervals with the retained logs, growth measurements and latency results. Repeat at the target workload where it differs. |
| P8 and P10 | Supported version matrix, clean-host install, replacement and rollback on the real deployment configuration. |
| P11 | Published registry digest, release signature, verified publisher and deployment inventory. |
| P12 | An independent operator responding to an undisclosed fault using the [published runbooks](../docs/READINESS_REHEARSAL.md), with recorded timings and independent receipt checks. |

P1 and P13 have the [distributed history and test-effectiveness results](production-readiness-2027-01-01.md#p1-distributed-correctness).
No independent staging hosts, published release identity, deployment monitoring destination or
operator response record were available for this review.
