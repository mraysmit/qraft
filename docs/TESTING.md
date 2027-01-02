# Running and Auditing the Tests

**Last updated:** 2027-01-02

This document says how to run Qraft's tests and how to audit what they log. The rules that tests must follow are in
[PROJECT_STANDARDS.md, section 4](PROJECT_STANDARDS.md#4-testing); the rules for an assistant working in this
repository are in [AGENTS.md](../AGENTS.md). The Jenkins job itself is described in [JENKINS.md](JENKINS.md).

## Prerequisites

- **JDK 27.** The enforcer refuses older JDKs. Point `JAVA_HOME`, and your IDE's test runtime, at it.
- **Maven.**
- **Docker**, for the Docker suite only.
- **PowerShell 7**, for the UTF-8 log capture below. Windows PowerShell 5.1 writes UTF-16 logs.
- Optional: the **Maven daemon**, `mvnd`, which takes the same arguments as `mvn` and keeps Maven warm between runs.
- **Network access to nodejs.org and the npm registry**, for the administrative interface in `src/main/ui`. No Node
  installation is needed: in `generate-resources`, `frontend-maven-plugin` installs the Node that `pom.xml` names into
  `target/node`, runs `npm ci` on the committed lockfile, and builds into `target/generated-resources/ui`. In `test`,
  Vitest runs the interface's tests after the Java tests. `-DskipTests` skips both; `-DskipVitest=true` skips Vitest
  alone. `EmbeddedUiResourcesTest` reads what that build embeds, so it passes only after a Maven build.
  `AdminUiDataContractTest` saves each answer it reads from a real server in `target/ui-contract/`, and Vitest, which
  Maven runs as `npm test -- --mode=maven`, parses each with the schema the interface reads it with
  (`src/main/ui/src/api/contract.test.ts`), and reads the event stream it saved, in `target/ui-contract/streams/`,
  with the interface's own watch. In that mode a missing answer fails the run; a run of Vitest outside Maven, with no
  saved answers, skips the contract test.

In PowerShell, quote every `-D` argument, for example `"-Dtest=RaftNodeTest"`; otherwise PowerShell splits the
argument at the dot.

## The three suites

| Suite | Selection | What it covers | Time on Jenkins |
|---|---|---|---|
| **Default** | everything not tagged `docker`, `slow` or `e2e` | Unit and in-process integration tests: Raft on manual timers, gRPC on local ports, HTTP, storage, client, the runtime's start-up; Vitest; the JaCoCo gates | about 3 min |
| **End-to-end** | `@Tag("e2e")` | Real server and client processes that wait out real TTLs and real leader changes | about 1 to 3 min |
| **Docker and slow** | `@Tag("docker")` or `@Tag("slow")` | Server clusters in containers: restarts, partitions, membership changes, clients, every start command of `docker/`, both observability stacks; and `GrpcRaftKeepaliveTest`, the one class tagged `slow` | 26 to 34 min |

A whole Jenkins build takes about 30 minutes. `pom.xml` sets `test.excludedGroups` to `docker,slow,e2e`, so the
default build runs none of the tagged tests. A tagged suite needs both `-Dgroups`, which selects it, and an empty
`-Dtest.excludedGroups=`, which lifts the default exclusion.

## Run every suite on Jenkins

Use Jenkins whenever available. Check the job and worker status first. Queue busy workers or use a separate
job for extended readiness and endurance runs that exceed the standard timeout. See the
[dedicated endurance job](JENKINS.md#extended-endurance-runs). Retain and audit all logs.

The standard suites run on the [Qraft job](http://192.168.137.32:8080/job/Qraft/), which builds the pushed `main`
branch, not a working tree. The job loads the root [`Jenkinsfile`](../Jenkinsfile) and runs these commands, in this
order, after checking its toolchain:

```bash
mvn -B --fail-at-end -Dstyle.color=never -Dmaven.repo.local="$WORKSPACE@repository" clean install
mvn -B -Dstyle.color=never -Dmaven.repo.local="$WORKSPACE@repository" test \
    -Dgroups=e2e -Dtest.excludedGroups= -DskipVitest=true
mvn -B -Dstyle.color=never -Dmaven.repo.local="$WORKSPACE@repository" test \
    '-Dgroups=docker|slow' -Dtest.excludedGroups= -DskipVitest=true
```

The first runs the default suite, Vitest and the coverage gates, and packages `target/qraft.jar`, from which the
Docker fixtures build their image. Vitest runs in that stage only. Each command's output goes through `tee` to the
console and to `logs/qraft-default-`, `qraft-e2e-` or `qraft-docker-<UTC timestamp>-<build>.log`, and the step exits
with Maven's status. A failed default suite stops the build; a failed end-to-end suite still lets the Docker stage
run. Stages, time limits, archived artifacts, and how to start a build and download its results through the API are in
[JENKINS.md](JENKINS.md). A run is accepted only after its logs are audited: see [Auditing a run](#auditing-a-run).

### Jenkins access

- **URL:** <http://192.168.137.32:8080/>
- **User name:** `mraysmit`
- **API token:** `.env/jenkins-api-token.txt`, relative to the repository root. `.env/` is git-ignored.

API requests use HTTP Basic authentication, with the user name and the API token as the password. Read the token from
the file inside the command; never print it or write its value into a document or a log.

## Run builds in a visible terminal, through `Tee-Object`

Keep local checks small and focused. If Jenkins is unavailable, document the outage and any fallback run,
then repeat the suite on Jenkins when service returns. Run local checks in a
console you can watch, and pipe the output through `Tee-Object` into the git-ignored `logs/` directory, so each run
leaves a timestamped UTF-8 log. The default suite, as Jenkins runs it:

```powershell
New-Item -ItemType Directory -Force .\logs | Out-Null
mvn -B --fail-at-end "-Dstyle.color=never" clean install 2>&1 | Tee-Object -FilePath ".\logs\qraft-default-$(Get-Date -Format 'yyyy-MM-dd_HH-mm-ss-fff').log"
$qraftBuildExitCode = $LASTEXITCODE
if ($qraftBuildExitCode -ne 0) { throw "Maven failed with exit code $qraftBuildExitCode" }
```

Check `$LASTEXITCODE` straight after every pipeline, with the last two lines above: a successful `Tee-Object` does
not prove that Maven passed. The tagged suites take the same capture and check:

```powershell
mvn -B "-Dstyle.color=never" test "-Dgroups=e2e" "-Dtest.excludedGroups=" "-DskipVitest=true" 2>&1 | Tee-Object -FilePath ".\logs\qraft-e2e-$(Get-Date -Format 'yyyy-MM-dd_HH-mm-ss-fff').log"
mvn -B "-Dstyle.color=never" test "-Dgroups=docker,slow" "-Dtest.excludedGroups=" "-DskipVitest=true" 2>&1 | Tee-Object -FilePath ".\logs\qraft-docker-$(Get-Date -Format 'yyyy-MM-dd_HH-mm-ss-fff').log"
```

On Windows write `docker,slow`: `mvn.cmd` runs through `cmd.exe`, which reads `|` as a pipe. Both forms select the
same tests.

**Run from a copy of the tree outside the IDE's workspace.** The IDE can rewrite `target/classes` while Maven runs,
which loses compiled classes mid-build, and the workspace's `src/main/ui/node_modules` can be held open, which makes
`npm ci` fail with `EPERM`. A clone at a short path, reset to the committed tree with the uncommitted files copied over
it, avoids both; `protobuf-maven-plugin` fails under a long path on Windows. Copying sources over a copy after its
build makes them newer than its jar, and the Docker suite then refuses to run until `mvn install` packages it again.

Keep Maven the only writer of `target/` during a run, and do not start a second build in the same tree while the
Docker suite runs: it overwrites the classes and the jar under test. A laptop must stay on mains power with its lid
open, or the machine suspends and a Docker test times out.

## While you work: focused runs

One class, or several:

```powershell
mvn -B "-Dstyle.color=never" test "-Dtest=RaftNodeMembershipTest" "-DskipVitest=true" 2>&1 | Tee-Object -FilePath ".\logs\qraft-tests-$(Get-Date -Format 'yyyy-MM-dd_HH-mm-ss-fff').log"
mvn -B "-Dstyle.color=never" test "-Dtest=RaftNodeMembershipTest,MembershipServiceTest" "-DskipVitest=true" 2>&1 | Tee-Object -FilePath ".\logs\qraft-tests-$(Get-Date -Format 'yyyy-MM-dd_HH-mm-ss-fff').log"
```

- Qraft is one Maven module: there is no `-pl` and nothing to install first.
- `-Dtest` does not stop Vitest; `-DskipVitest=true` does. Leave it out when the change touches `src/main/ui`.
- `-Dtest` does not lift the tag exclusion. To run a tagged class, add `"-Dgroups=<tag>"` and `"-Dtest.excludedGroups="`.
  A pattern such as `GrpcRaft*Test` leaves out `GrpcRaftKeepaliveTest` unless `slow` is selected.
- Add `clean` after deleting or renaming classes, so that `target/` holds none of the old ones, and when JaCoCo warns
  that its execution data does not match the classes.

A change to concurrency or lifecycle behaviour is run repeatedly before it is complete
([PROJECT_STANDARDS.md, section 4.4](PROJECT_STANDARDS.md#44-deterministic-tests)): run the selection several times
in a row, each as a separate command, and keep every capture. A failed run is investigated; a later pass does not
erase it.

### Focused selections by area

| Area | `-Dtest=` |
|---|---|
| Membership settings and their wiring | `AppConfigRaftMembershipTest,RaftMembershipPolicyTest,QraftServerLifecycleTest` |
| Promotion, failed-voter cleanup, disruptive servers | `RaftNodePromotionTest,RaftNodeCleanupTest,RaftNodeDisruptionTest,RaftNodeMembershipTest,MembershipServiceTest` |
| Elections, quorum and Raft sequencing | `RaftNode*Test,RaftTransitionSequencer*Test` |
| State loop, blocking executor, shutdown | `BlockingTaskExecutorTest,RaftStateLoopTest,ShutdownCoordinatorTest,QraftServerLifecycleTest` |
| gRPC transport and bootstrap | `GrpcRaft*Test,ClusterBootstrapTest` |
| Fencing diagnostics | `RaftTransitionSequencer*Test,RaftNodeApplyFailureTest,RaftNodeConfigurationTest,RaftNodeMetadataSequencingTest,HttpApiServerTest` |
| Package boundaries and protocol names | `PackageDependencyTest,ProtocolPackageTest` |
| Logging configuration and the error audit itself | `LoggingConfigurationTest,IntentionalErrorConfigurationTest,IntentionalErrorsTest,LogbackConfigurationAuditTest,DockerLogCaptureTest,SubprocessOutputAuditHelperTest` |
| The embedded interface | `EmbeddedUiResourcesTest,HttpApiServerAdminUiTest`, after a Maven build |

### Time limits

`src/test/resources/junit-platform.properties` gives every test 90 s and every lifecycle method 15 s. Vitest gives a
test 60 s (`src/main/ui/vite.config.ts`) and Testing Library's waits 15 s (`src/main/ui/src/setupTests.ts`). The
limits exist to report a hang, not to time a slow machine.

## Coverage: `mvn install`

`mvn test` does not check the Java code's coverage. JaCoCo instruments the tests from the start of the build, its
report is written in `test` to `target/site/jacoco/index.html`, and its check runs in `verify`, so a change can pass
`mvn test` and fail `mvn install`. The threshold and the classes the check leaves out are in
[PROJECT_STANDARDS.md, section 4.6](PROJECT_STANDARDS.md#46-coverage).

The interface's coverage is checked earlier, in `test`: Vitest runs as `npm test`, which is `vitest run --coverage`,
prints a summary, writes its report to `target/site/ui-coverage/index.html`, and fails the build below the thresholds
in `src/main/ui/vite.config.ts`. A run of chosen files, `npx vitest run src/views/kv.test.tsx` in `src/main/ui`,
measures nothing, so it is not failed for the files it leaves out.

`mvn install` also packages `target/qraft.jar`, the executable jar the Docker suite needs. To see which version of a
dependency the jar holds:

```bash
unzip -p target/qraft.jar META-INF/maven/io.github.mraysmit/raftlog-core/pom.properties
```

What a finished change needs beyond this is in
[PROJECT_STANDARDS.md, section 7](PROJECT_STANDARDS.md#7-verification-and-completion).

## The Docker suite

The Docker tests deploy themselves; nothing is deployed by hand first.

1. `SharedDockerClusterFixture` checks that `target/qraft.jar` exists and is newer than `pom.xml` and everything under
   `src/main`. Run `mvn install` first; `docker/build-runtime.ps1` is not needed after it.
2. `DockerImageExtensionHelper`, registered through `META-INF/services`, builds the `qraft-runtime:test` image once per
   run, before the first class tagged `docker`, with
   `docker compose -f src/test/resources/docker-compose-build-image.yml build`. It runs in a class callback, which no
   `@Timeout` bounds, so a slow build, such as one that pulls a base image the cache has lost, counts against no
   test's limit. A build that fails is never retried: every later class fails with that failure as its cause.
3. Each class starts its clusters from the compose files in `src/test/resources`, with the `docker/config/*-acceptance`
   configurations, and removes them when it finishes.

`DockerAdminUiBrowserTest` drives the interface in a real browser: a `selenium/standalone-chromium` container, of the
Selenium version `pom.xml` names, joins the cluster's network and loads the page a server container serves. The first
run on a machine pulls the image, about 1.5 GB. The journeys share one cluster and one browser, and each signs
in for itself. Build 108 verified 42 tests in this class. The 25 journeys verified by build 105 are listed first.

- a service arriving live, navigation through all 16 primary links, and detail pages checked for their headings
  and successful reads.
- a key created, changed and deleted; a change refused as stale while another writer changed the key; a folder deleted;
- the key/value folders walked by their links and breadcrumbs, and a key's value, fields and events, read against the
  API; its flags changed; a create the form or the server refuses;
- an acquisition refused while another session holds the key, and within the lock delay that session leaves;
- a policy and a token created, changed, explained, replaced and deleted;
- an operator with a token that may read one key prefix: what the navigation offers, what is refused, signing out,
  an unknown secret, and a session ended by the token's revocation;
- the Services list and every tab of a service's page read against the catalog, and what a token may do with the
  service explained;
- the Nodes and Clients tables and the Health Checks page with its status and text filters, read against the API;
- a service instance registered, enabled, changed, disabled and deregistered, and what the form refuses;
- a session created and renewed, a key acquired, released and acquired with it, and the session destroyed;
- a tenant and a namespace created, their descriptions changed, and deleted; a tenant and namespace chosen in the header's selector.

Four more journeys cover Sessions and Locks in detail.

- `session-creation` checks form validation, cancellation and deletion of held keys when a session ends.
- `sessions-pages` checks the leader and follower views, node filter, time left, scoped key links, events and the
  reasons a session ended.
- `session-renewal` compares the last renewal and deadline with the leader's API after Renew on the page (within
  5 seconds) and a renewal by a client (within 15 seconds).
- `locks` checks held keys, lock delays, recent invalidations and their links as keys are released and sessions end.

Five journeys start a watch, change the target through the API and check the delivery log. `watch-key` and
`watch-prefix` cover a single key and a folder. `watch-service` checks changes to a service's health,
`watch-sessions` follows creation and destruction, and `watch-events` compares the stream with the serving
server's own journal. These journeys also check missing names and saved watch addresses.

The remaining tests in this class cover Operate, Govern, Access, shared controls and recovery after a lost
response. The audit journeys check the journal on server1 and file paging on server2, the only server
in the ACL test cluster that keeps an audit file. For a forwarded write, `outcome-audit` compares the
commit index shown on the page with the exact value of `X-Qraft-Index`. The key's `ModifyIndex`
must be less than or equal to that value.

Across the four browser test classes, build 108 verified all 150 menu items, tabs, filters, controls and
changes in the [browser coverage inventory](archive/task-list-ui-browser-coverage-2027-01-02.md).
The [fault record](archive/task-list-ui-browser-coverage-2027-01-02.md#9-step-14-evidence) identifies the
31 deliberate defects the browser journeys detected on 2027-01-02. The isolated job recorded each
expected assertion failure and checked the browser console independently. When interrupting a journey
before its normal sign-out, end its session before revoking the token. Leave a polling page before
deleting its tenant.

The Events export starts a real JSON download and Copy uses the real clipboard. In headed mode
these use the workstation's download directory and clipboard.

For those two journeys, `AdminUiBrowserFixture` reaches server1 over loopback. In Docker a socat container
shares the browser's network namespace, listens on `127.0.0.1:18080` and forwards to `server1:8080`. Its log
is archived as `browser-loopback`. The relay ends a transfer at EOF. The export test opens Events with
updates paused and the clipboard test returns to the direct route after sign-in with the copied secret.
Headed Chrome already reaches server1 over loopback.

The journeys also check navigation, the token menu, read consistency, paused and resumed reads,
the status strip and both audit links. To lose an answer, the browser cancels one successful response body
before the page reads it. The test checks the committed key or token through the API, then uses the page's
recovery controls. A repeat conditional create must leave the first key intact. A token create offers no retry.

`DockerAdminUiFailoverBrowserTest` has its own cluster. After the leader stops, the page served by a follower
shows the newly elected leader. The test creates a key and verifies that it commits. It cancels a removal
review, then removes the stopped server through Raft Members. The retry journey partitions the two
surviving voters, checks the rejection of a policy write and submits again once both recover. The last
journey checks what the leader reports after removing itself.

`DockerAdminUiOpenBrowserTest` uses an isolated development cluster with a client. It checks the warnings
on a server without access control, the client's registration and the operator token for a single removal.
The corrupt follower test in `DockerDurableRestartTest` also opens a browser on that follower to compare
the storage warning with the reason the server gives for fencing itself.

Each journey fails on any browser console warning or error, including a content security policy violation,
unless the whole entry matches a pattern declared for that journey. The journeys declare specific responses
for invalid policy rules (400), refused access (403), missing resources (404), a blocked deletion of the last
permanent writer (409), a write during the partition (503) and a server reporting it is not ready (503).
A failing journey leaves the page in
`target/browser-screenshots/`. The browser container's own output is archived and audited with the cluster's. The
browser, the sign-in, the journey and the API checks are `AdminUiBrowserFixture`.

To watch the journeys, add `-Dqraft.browser=headed`: they run in a Chrome window on the machine, which reaches the
servers by their published ports, with a ChromeDriver Selenium Manager matches to the installed Chrome.

`DockerStartCommandsTest` runs every start command of `docker/` and of `start-observability`: the shell scripts on
Linux and the PowerShell scripts on Windows. It uses a Compose project of its own, `qraft-start-commands`, with
`PUBLISHED_PORT=0`, so it publishes on free host ports and removes only its own containers and volumes. It fails while
a cluster started by hand is running, because the container names are taken. Stop such a cluster first; the start
commands themselves are in [docker/README.md](../docker/README.md).

## Release rehearsals

The Docker suite runs the following bounded checks. They use loopback ports on a local Docker engine,
an isolated network per test and disposable container storage. The resource tests need Linux cgroup v2.
The alert test uses the same Prometheus version as the observability stack. A private Alertmanager
routes notifications to separate operations and security webhook paths inside the test network.
Its [routing configuration](../src/test/resources/readiness/alertmanager.yml) also records unmatched
notifications so that a missing label cannot silently pass. The [rules](../src/test/resources/readiness/rules.yml) use
measurements that the test publishes under `qraft_probe_*`. They require that probe. The production
metrics endpoint alone does not export these series.

| Check | Required evidence |
|---|---|
| `DockerCapacityTest` | Successful writes, consistent reads, watches and session renewals during baseline, follower pause, compaction and rejoin. Check local receipts and snapshot advancement. Verify the active node's session outlives a later idle registration. |
| `DockerResourceLimitsTest` | Bounded CPU, memory and descriptors, admission refusal, compaction, restart and recovery. |
| `DockerDiskFullTest` | A 96 MiB private tmpfs fills after an acknowledgement. Require an uncertain result, unready state and a persistent fence after space is freed. |
| `DockerRollingDeploymentTest` | Offline copies, stable IDs, three voters, one client, policy rollout, graceful departure and expiry on server-first shutdown. |
| `DockerRuntimeImageTest` | Inspect the immutable ID behind the test tag and match the packaged JAR. See [release inventory](JENKINS.md#stages). |
| `DockerAlertRoutingTest` | Check one firing and one matching resolution at the destination for each fault. Require at least two lag submissions and a single firing delivery. Check the receiver, path, node, fingerprint and diagnostic message. |
| `DockerEnduranceTest` | Sample JVM and storage use before and after windows of one, two and four writers. Require independent local reads on all three voters. |

For the optional historical rehearsal, supply `-Dqraft.previousJar=<path>` and
`-Dqraft.previousSha256=<lower-case-digest>` together to the focused Docker run. Use a trusted Qraft
package from before precise lock times that supports the three-voter acceptance configuration. The test
runs that binary, including its client, in disposable containers. Verify its provenance before supplying
it. The test upgrades the servers together and checks the old HTTP client. It stops the client,
waits for removal and catch-up, and stops all voters. It verifies that both peers and the client are
offline before starting the old reader on one voter's newer WAL. The reader must fence on field 11
and refuse readiness. The test restores the candidate before restarting the other voters, checks the
original membership and receipt, and rejoins the client. The normal Docker suite uses the current package alone.
See [the upgrade procedure](OPERATIONS.md#rolling-upgrade).

### Extended endurance run

Use a dedicated host with the packaged JAR, Docker, the project toolchain and monitored space for
the full logs. Keep this workload outside the 60-minute Jenkins job. First run the bounded checks.
Confirm the candidate image ID and the workload and abort criteria with the release owner. This
example uses the [disposable Compose file](../src/test/resources/readiness/soak.yml). It publishes
only loopback HTTP, uses the acceptance settings and has no persistent data volumes. Each repetition
uses a fresh project. Use the same candidate for all windows. When attached to the supplied
containers, the test verifies all three installed JARs against `target/qraft.jar` and skips
building the shared runtime tag. The bounded Jenkins check still builds its own image.

```bash
set -euo pipefail
# Set this to the loaded image ID from the verified candidate manifest.
: "${QRAFT_SOAK_IMAGE:?Set the verified image ID before starting the rehearsal}"
export QRAFT_SOAK_IMAGE
project="qraft-soak-$(date -u +%Y%m%d%H%M%S)"
compose=(docker compose -p "$project" -f src/test/resources/readiness/soak.yml)
mkdir -p "logs/$project"
"${compose[@]}" up -d --wait --wait-timeout 120
ids=$("${compose[@]}" ps -q | paste -sd, -)
mvn -B -Dstyle.color=never test -Dtest=DockerEnduranceTest -Dtest.excludedGroups= -DskipVitest=true \
  "-Dqraft.soak.containers=$ids" -Dqraft.soak.workers=2 -Dqraft.soak.seconds=259200 \
  "-Dtest.log.directory=$PWD/logs/$project" 2>&1 | tee "logs/$project/maven.log"
```

Choose the number of closed-loop workers from the target workload (1 to 32). A short validation
can use 60 seconds. Run 259200 seconds before 604800 seconds. A window completes all 512 cycles
per worker before the duration check. Each cycle writes its own key, reads it consistently, observes
it through an indexed read and renews its session. Changes to other keys may require additional
indexed reads. Each worker also sends a sequenced catalog heartbeat every two seconds while
it is running. A session renewal alone cannot keep a registered node reachable. The reported
workload request count excludes these maintenance calls. Their time is included in the window.
A rejected heartbeat or a lost session stops the run. No write with an uncertain result is replayed. The test fails on an unexpected
response, lost receipt, readiness failure, changed leader that prevents work or missing snapshot
progress. A worker continues to address the original leader. Plan a separate fault exercise for
maintenance that changes the leader.

Check every window. Compare active request rate and p50, p95 and p99 with the agreed limits.
Track `jstat -gc` heap usage (S0U, S1U, EU and OU in KiB), full collections, threads, open
descriptors, storage bytes, WAL and snapshot sizes, and applied and snapshot indexes. Compare
equivalent points after collection and compaction. Sample collection and replica checks are outside
the measured request interval. On the dedicated host, stream each container's stdout and stderr
with `docker logs --follow` from startup through shutdown. Check the readers stay alive and retain
application logs before removing the test containers. A final Compose log export alone can miss
rotated Docker logs. External containers remain under the operator's control even on failure.

Check the [application retention limits](../src/main/resources/logback.xml) against observed log
growth. Each rolling policy caps its archive at 1 GiB. A long run can exceed that before shutdown.
For the supplied deployment, list each voter's `/app/logs/archive` every 15 minutes. Copy compressed
files whose nonzero size has stayed the same across two observations into a separate directory per
voter. Keep the file name, byte count and SHA-256. Merge the stopped server's final log export into
the saved directory, preserving earlier rolls, and compare the hashes again. Shorten the interval
if the observed growth could reach the cap before two observations.

Check that each day's sequence for each format starts at zero with no missing number. Decompress
and audit every roll along with the active files. For this workload the count of timestamped
application events in the container output must agree with the event count in both the text and
JSON logs on each voter. Count an exception header and its continuation as one event. Separately
audit startup diagnostics, stack traces, standard error, wrapper output and shutdown records. Keep
any incomplete run for investigation.

After **every** run, including a failed Maven invocation, stop the isolated project and retain the
logs and reports before deciding whether to remove its containers. Preserve a failed server's complete
stopped directory for investigation. Run the [log audit](#intentional-error-flags-and-log-auditing)
before accepting any result.

```bash
"${compose[@]}" stop --timeout 45
"${compose[@]}" logs --no-color > "logs/$project/containers.log" 2>&1
cp -a target/surefire-reports "logs/$project/reports"
```

The [operator exercise](READINESS_REHEARSAL.md) records independent verification and recovery times.

## Making runs faster

- Name only the classes you need with `-Dtest` while you work, and leave the suites to Jenkins.
- Use `mvnd` in place of `mvn` for repeated small runs.
- Surefire runs the test classes one after another in one forked JVM. `-DforkCount=2` would run two JVMs at once, but
  it is not used: `TestPortsHelper.freePort()` keeps ports unique only within one JVM, so two forks can hand out the same
  port.
- On Windows, Docker Desktop reserves runs of ports for one protocol
  (`netsh int ipv4 show excludedportrange protocol=tcp`, and `protocol=udp`); a bind inside one fails as
  `Address already in use`.

## Results and logs

| Where | What |
|---|---|
| `target/surefire-reports/` | One XML and one text file per class, with its time; a `*.dumpstream` file when a forked JVM corrupted its channel to Surefire |
| `target/site/jacoco/index.html` | The coverage report, written in `test` |
| `target/site/ui-coverage/index.html` | The interface's coverage report, written by Vitest in `test` |
| `target/ui-contract/` | The answers `AdminUiDataContractTest` read from a real server, which Vitest's contract test parses |
| `target/browser-screenshots/` | The page as the browser showed it when a journey in `AdminUiBrowserFixture` failed |
| `logs/qraft-maven-tests-<timestamp>.log` | The application log of a test JVM, from `src/test/resources/logback-test.xml`. Each JVM writes its own file, named for the second it started, so a helper JVM on the test classpath writes one too |
| `logs/docker/<TestClass>/` | One archive per container or helper process of a Docker class, audited and flagged at class teardown |
| `logs/phase3-runtime-process-<mode>-<id>/` | The console and file logs of the fresh server and client JVMs that `RuntimeLoggingTest` starts with the production Logback configuration |
| `logs/qraft-<suite>-<timestamp>.log` | A captured Maven output: locally through `Tee-Object`; on Jenkins `qraft-default`, `qraft-e2e` and `qraft-docker-<timestamp>-<build>.log` |

Nothing trims `logs/` on a workstation. To compare two captures, use `git diff --no-index <older> <newer>`;
timestamps, UUIDs, temporary paths, ports and election timing differ between runs, so normalise them, or compare the
Surefire XML where an exact comparison matters.

## Intentional error flags and log auditing

Every error a test causes on purpose carries a flag that names the failure and the test responsible. Every other error
is a defect to investigate and fix. A passing test and a zero exit code do not show that the logs are acceptable.

| Flag | Meaning | Attribution |
|---|---|---|
| `*** INTENTIONAL ERROR: <entry>, caused by <test> ***` | The test arranged a condition that makes production code report an error. | `TestClass#testMethod`; a Docker archive names the test class. |
| `*** INJECTED FAILURE: <entry>, injected by <test> ***` | The test supplied a failure through `InjectedFaultFixture`. | The running test that owns the logging scope. |

A flag keeps the event's level, message, fields and stack trace. It filters, suppresses and downgrades nothing. A flag
on an exception header covers the stack trace that follows it; frames and `Caused by:` lines do not repeat it.

### The machinery

All of it is in `dev.mars.qraft.testing.fault`, under `src/test/java`.

- **`IntentionalErrorFixture`** lists every error the suite causes on purpose, and nowhere else. An intentional-error
  entry names the exact logger, level and full message pattern and, where the message alone is too broad, the
  exception the event carries, as the first line of its trace reads. `GRPC_ANSWER_TO_KILLED_PEER`, for example,
  accepts Netty's stream-error warning only with `Http2Exception$StreamException: Stream closed before write could
  take place`.
- **`IntentionalErrorsHelper`** declares an expected error inside the current test's scope, before the test causes it:
  `expect(error)` needs at least one occurrence, `expect(error, times)` exactly that many, and
  `expect(RAFT_PEER_UNREACHABLE, peer)` accepts the failure only for the named peer. A missing occurrence, or a count
  outside its bounds, fails the audit. `expectPeerShutdownDuringCleanup(peer)` declares, just before teardown closes a
  peer, the peer-unreachable errors that closing it may cause; it allows zero, and those errors never count towards a
  test's functional expectations.
- **`IntentionalErrorExtensionHelper`** opens a scope around each test, its teardown included, and one around each
  class. JUnit registers it for every test through `META-INF/services`, with
  `junit.jupiter.extensions.autodetection.enabled=true` in `junit-platform.properties`.
- **`IntentionalErrorCheckHelper`** is a Logback appender on the root logger that writes nothing and records each
  undeclared ERROR, and each event that carries an undeclared exception at any level. The extension refuses a test
  runtime in which it is not attached to the root logger.
- **`IntentionalErrorLabelHelper`** is the `%intentional` conversion word of `logback-test.xml`, which writes the flag
  after the level.
- **`LogbackConfigurationAuditHelper`** rejects a Logback configuration that could drop an error: a filter, a turbo
  filter, an include, a discarding asynchronous appender, or a prudent file appender. `IntentionalErrorConfigurationTest`
  applies it to `logback-test.xml`, and `LoggingConfigurationTest` to the production `logback.xml`.

A test or class fails for an undeclared error or an unmet count even when its assertions pass. Errors logged outside
any test's scope are checked when the class closes.

### Declared intentional errors

A declared error, as the console shows it:

```text
12:00:00.000 [qraft-state-loop] ERROR *** INTENTIONAL ERROR: RAFT_PEER_UNREACHABLE, caused by GrpcRaftTlsTest#aServerWithACertificateFromAnotherCaTakesNoPart *** dev.mars.qraft.raft.RaftNode [node1] [FOLLOWER/0] - Failed to retrieve pre-vote from node2
io.grpc.StatusRuntimeException: UNAVAILABLE: io exception
Channel Pipeline: [SslHandler#0, ProtocolNegotiators$ClientTlsHandler#0, WriteBufferingAndExceptionHandler#0, DefaultChannelPipeline$TailContext#0]
	at io.grpc.Status.asRuntimeException(Status.java:532)
```

The exception's message is two lines long: `Channel Pipeline: ...` is its second line, not a new event.

### Injected failures

`InjectedFaultFixture` is an exception that names an injected-failure entry. The helpers recognise it in the logged
exception, its causes or its suppressed exceptions, with no declaration needed; `expect` can add an exact count. The
flag sits on the event's header, and the `InjectedFaultFixture` line below it belongs to that event:

```text
12:00:00.000 [main] ERROR *** INJECTED FAILURE: SHUTDOWN_HOOK_FAILURE, injected by TimeoutHandlingTests#synchronousCriticalHookFailureIsReportedAsynchronously *** d.m.qraft.server.lifecycle.ShutdownCoordinator - Critical shutdown hook 'node-stop' failed with InjectedFaultFixture
dev.mars.qraft.testing.fault.InjectedFaultFixture: node stop failed before returning
	at dev.mars.qraft.server.lifecycle.ShutdownCoordinatorTest$TimeoutHandlingTests.synchronousCriticalHookFailureIsReportedAsynchronously(ShutdownCoordinatorTest.java:318)
```

### Helper subprocesses

A helper JVM that returns opens its own scope with `IntentionalErrorsHelper.inSubprocess(owner, body)` and returns
through the audit before it calls `System.exit`. `DirectoryLockProcessFixture` takes the calling test's name and an
`owner` or `contender` role; only the contender declares exactly one `WAL_DIRECTORY_ALREADY_LOCKED`, and it exits with
code `73` once its audit passes. The parent test checks that exit code, the flagged error, and the owner's success, so
an audit failure cannot pass as the contender's expected failure.

A helper JVM that never returns cannot audit itself: a crash writer halts at its checkpoint, and some end-to-end tests
kill the runtime they started. Once it has ended, its parent test passes its whole console output to
`SubprocessOutputAuditHelper.requireNoErrors`, which fails the test on any ERROR line, Logback status error or uncaught
exception, quoting each with its trace. These JVMs declare no error, so a flag does not excuse one. The callers are the
crash-writer tests `RaftNodeRealStorageRecoveryTest`, `RaftNodeRealSnapshotRecoveryTest`,
`RaftNodeInstalledSnapshotRealRecoveryTest` and `OfflineRecoveryProcessTest`, and the end-to-end tests
`ClientLeaveEndToEndTest`, `CrashedClientExpiryEndToEndTest`, `WipedClientDirectoryEndToEndTest` and
`PackagedAdminUiEndToEndTest`.

### Docker archives and uncaught exceptions

A Docker class declares its expected errors with the annotation `@ExpectedDockerErrorsHelper({...})`. At class
teardown, `DockerLogExtensionHelper` has `DockerLogCaptureHelper` audit every captured container and helper output
against those declarations and write it to `logs/docker/<TestClass>/`, with each matching line flagged and its
original timestamp and trace kept. A recognised error is also replayed into the main test log with the class as its
attribution; the replay's timestamp and `[main]` thread are those of the audit, not of the event. The audit fails the
class on any of these:

1. **An undeclared or unparseable ERROR line.**
2. **An uncaught exception** (`Exception in thread ...`) that does not match a declared rethrow signature together
   with the same failure, logged earlier by the same container or process and declared by the same class. The
   lock-conflict signature of `SERVER_STORAGE_ALREADY_LOCKED` requires the `CompletionException` and
   `FileRaftStorage$StorageException` types, the same directory and the same message. Docker merges stdout and
   stderr, so frames after an uncaught exception belong to it, and the recognised rethrow is not replayed a second
   time.
3. **An event below ERROR followed by stack-trace lines**, unless a definition names it at its own level. The one such
   definition is `RAFT_PEER_NAME_UNRESOLVED`, gRPC's WARN for a name lookup of a killed or disconnected peer;
   `DockerLogCaptureTest` checks that every class declaring `RAFT_PEER_UNREACHABLE` declares it too.
4. **A command's error line.** A command run once from the image, such as `operator raft remove-peer`, writes a refusal
   as `Error <status>: <code>: <message>`, with no logger or level. Such a line is audited as an ERROR of
   `dev.mars.qraft.runtime.RaftOperatorCommand`; `RAFT_OPERATOR_TOKEN_REFUSED` and `RAFT_OPERATOR_CHANGE_IN_PROGRESS`
   are its definitions.
5. **A native log error** of the observability programs: `level=error` or `level=fatal`, a tab-delimited error level,
   or an `error=` or `err=` field at any level (`err=null`, which Loki writes when there is none, is not an error). Two
   definitions exist. `TEMPO_METRICS_WAL_STARTUP` is Tempo's `error tailing WAL` race at start-up, accepted once per
   source and only with a later `Done replaying WAL` for the same tenant, remote name and endpoint.
   `GRAFANA_SQLITE_LOCK_RETRY` is Grafana's INFO-level `database is locked` retry, which `DockerStartCommandsTest`
   declares. A retry that runs out is an error: on Jenkins build 97 Grafana's five ran out at start, and the compose
   files now set `GF_DATABASE_WAL=true`, `GF_DATABASE_TRANSACTION_RETRIES=20` and `GF_DATABASE_QUERY_RETRIES=10`.
   `DockerStartCommandsTest` also checks the stacks' live output before it stops them.

An archived lock conflict, from `logs/docker/DockerDurableRestartTest/lock-contender.log`:

```text
12:00:00.000 [wal-executor] ERROR *** INTENTIONAL ERROR: SERVER_STORAGE_ALREADY_LOCKED, caused by DockerDurableRestartTest *** dev.mars.qraft.server.QraftServerService - Failed to initialize Raft storage: Cannot acquire exclusive lock on WAL directory: /app/data. Another process may be using this storage.
Exception in thread "main" *** INTENTIONAL ERROR: SERVER_STORAGE_ALREADY_LOCKED, caused by DockerDurableRestartTest *** java.util.concurrent.CompletionException: dev.mars.raftlog.storage.FileRaftStorage$StorageException: Cannot acquire exclusive lock on WAL directory: /app/data. Another process may be using this storage.
	at java.base/java.util.concurrent.CompletableFuture.wrapInCompletionException(Unknown Source)
```

### A library's warning inside the test JVM

A definition can name a library's logger and a level below ERROR. `GRPC_CONNECTION_ACCEPTED_AS_SERVER_STOPS` is Netty's
WARN `Failed to initialize a channel`, with an `IllegalReferenceCountException`: a stopping gRPC server releases its
resources and then marks itself terminated, and a connection prepared between the two is closed with this warning.
One test of `GrpcRaftServerTest` places a connection there and declares it once; in any other test it is a teardown
defect ([PROJECT_STANDARDS.md, section 4.3](PROJECT_STANDARDS.md#43-test-isolation)).

### Auditing a run

No audit checker is committed. Whoever accepts a run reads its logs to these rules:

- **What to read:** the captured Maven output of every suite, every `logs/qraft-maven-tests-*.log` the run wrote, the
  helper-JVM folders, every archive under `logs/docker/`, and the Surefire reports. For a Jenkins build, download its
  artifacts first ([JENKINS.md](JENKINS.md)).
- **What counts:** every line holding the word `error` or `fatal`, in any case, and every stack trace, at any level.
  Include native severity codes, in particular `socat[pid] E` and `socat[pid] F` in the loopback log.
  Each must carry a flag, or sit under an event whose header carries one.
- **Known lines under a flagged header:** the second line of gRPC's two-line exception message, `Channel Pipeline:
  ...`; and the `InjectedFaultFixture` line of an injected failure, whose flag is on the line before.
- **Crash files:** look for `hs_err_pid*`, `replay_pid*` and `*.dumpstream`. Any one is a defect.
- **Totals:** Surefire counts a class whose log audit fails at class close as one more test, beside its methods.

Check that each flag names the responsible test, and that its message and trace describe the failure that test caused.
An unflagged error is investigated and fixed. It is not dismissed as noise, filtered, lowered in severity, or covered
by a broader declaration. When evidence shows that a test causes it on purpose, give it its own definition and
declaration, then audit the run again.

## Mutation testing with PIT

PIT is shelved at the owner's decision: do not run, extend or propose it. Its configuration stays in `pom.xml`
(profiles `mutation-testing` and `pit-batch-01` to `pit-batch-05`) and in the Jenkinsfile's `MUTATION_TESTING`
parameter, which stays `off`.
