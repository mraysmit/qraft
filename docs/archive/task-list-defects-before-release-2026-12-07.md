# Task List: Defects to Fix Before a First Release

**Date:** 2026-12-04
**Status:** Complete and archived on 2026-12-05. At the owner's word of 2026-12-04, "fix the defects follow a strict
TDD approach", after the owner pointed out that a release must not come before the defects the handover of 2026-11-29
lists.
**Last updated:** 2026-12-07 (written 2026-12-04; items 1 to 9 done; the three suites passed locally on `afc037a`;
archived; Jenkins build 94 passed on `afc037a`)
**Active work:** complete on 2026-12-05
**Standards:** [`PROJECT_STANDARDS.md`](../PROJECT_STANDARDS.md)

## 1. Rules

- Strict test-first: each fix starts with a test seen to fail for the right reason. A mechanical rename or removal has
  no red step and is proved by a search.
- While working, only the classes a change affects are run, locally, in `C:\qx11`, each run captured through
  `Tee-Object` under `C:\qx11\logs\` and its logs audited. The three suites run on Jenkins once the owner has pushed.
- The documents that describe the changed behaviour are corrected with each item.

## 2. Decisions

Taken under the working rule "where options remain, take the recommended one, say so, and record it as reversible".

1. **The reads that apply no read option take `stale` alone.** `/raft/status`, `/v1/operator/raft/configuration`,
   `/v1/operator/autopilot/health`, `/v1/operator/raft/members`, `/v1/operator/raft/storage`,
   `/v1/operator/configuration` and `/v1/internal/ui/audit` answer from the server asked (the autopilot read from the
   leader alone) and never wait. `stale` asks for nothing more than that, and Consul's `operator raft list-peers
   -stale` sends it, so it stays (code defects list of 2026-11-21, item 13). `consistent`, `index` and `wait` ask for a
   confirmed leader or a blocking query these routes do not give, so they are refused with 400 `invalid_query`: a
   caller looping on `index` would otherwise spin. Reversible: a route that comes to apply an option can take it again.
2. **`server.shutdown.timeoutMs` bounds the whole stop**, as `AppConfig.getShutdownTimeoutMs`'s Javadoc says, drain
   included; `server.shutdown.drainTimeoutMs` bounds the drain phase within it. Each step gets what is left. A
   supervisor can then set its own kill timeout above one number: Kubernetes' `terminationGracePeriodSeconds`, 30
   seconds by default as this setting is, also covers the whole stop. Reversible: per-step limits again.
3. **`null` is refused for every configuration setting**, of the server and of the client, with the same message as
   any other value of the wrong type. The configuration reference already says "Do not write `null`"; Qraft refuses
   unknown keys, repeated keys and placeholders for the same reason, that a template's mistake must not quietly take a
   default. Consul reads a JSON `null` as absent. The service definitions of the client's local API are not settings
   and keep Consul's reading. Reversible: `null` as absent everywhere.
4. **The replicated metadata map is retired.** Nothing outside the state machine reads or writes it since the gRPC
   `DistributedStateService` went. Before a first release no deployed store holds it, and a release would fix it into
   the stored format. A stored entry of the retired command still decodes, in both its protobuf and its older JSON
   form, and is applied as a no-op; a stored snapshot's map is read and dropped. The tests that used it as a plain
   command use a key/value write. Reversible until a release.
5. **Each Compose file names its own project**, `qraft-` and the file's name without `docker-compose-`, so clusters
   no longer share volumes and `start-quick status`, which lists the volumes whose name holds `qraft`, finds them. A
   cluster started by hand before this change keeps its data under the old `compose_` volumes, which nothing removes;
   `docker/README.md` says how to list and remove them. A project given with `-p` or `COMPOSE_PROJECT_NAME`, as the
   Docker suite gives its own, still takes precedence.
6. **The shutdown timeout's messages name the budget, not the time left**, `timed out at the end of the 30000 ms the
   shutdown may take`, so the same stop logs the same line; a hook that starts with nothing left logs `timed out: the
   <n> ms the shutdown may take were spent before it ran`.

## 3. Items

| # | Defect | Test first |
|---|---|---|
| 1 | Seven reads accept `consistent`, `index` and `wait` and apply none | `HttpApiServer` route tests |
| 2 | The shutdown timeouts apply to each step, not to the whole stop | `ShutdownCoordinatorTest` |
| 3 | A configuration type error names the field, not its full key | `JsonSettingsTest`, `AppConfig` and `ClientConfiguration` tests |
| 4 | `null` is absent for some settings and refused for others | the same classes |
| 5 | The replicated metadata map has no reader or writer outside the state machine | codec and state store tests |
| 6 | Every Compose file falls into the one project `compose` | `DockerDeploymentContractTest` |
| 7 | Nothing mounts `docker/config/five-node-acceptance/` | `DockerDeploymentContractTest` |
| 8 | `docker/config/client.json` registers its service on the client's own HTTP port | `DockerDeploymentContractTest` |
| 9 | Found with item 2: no Compose file gives Qraft a stop grace period, so Docker kills it after 10 seconds | `DockerDeploymentContractTest` |

## 4. Record

Each item's red and green runs are kept in `C:\qx11\logs\` as `d<n>-red-*.log` and `d<n>-green-*.log`, and each was
audited: every line holding the word error or fatal, and every trace line, carries a flag or sits under a flagged
header, and no run left a crash file. The red runs failed only in the test written for them.

1. **The reads that answer from the server asked** take `stale` alone (`HttpApiServer.STALE_ONLY`, the audit read's
   `CoordinationUiRoutes.query`). Red: `HttpApiServerOperatorReadsTest`, `/raft/status?consistent` answered 200. Green
   with every class that reads these routes or the read options: 85 tests.
2. **`server.shutdown.timeoutMs` bounds the whole stop** and `drainTimeoutMs` the drain within it
   (`ShutdownCoordinator.Budget`). Red: `ShutdownCoordinatorTest`, the hook after one that spent the timeout was given
   all 300 ms again, in both phases. The first hook's expiry cannot fire before the deadline, so the next is left
   exactly nothing, and the test does not depend on timing. Green with the drain, lifecycle and configuration classes,
   73 tests, and `ShutdownCoordinatorTest` three more times, a lifecycle change.
3. **and 4. Configuration types and `null`**: every reader of `JsonSettings` takes its object's location, and `null`
   is refused for every setting of both modes (`AppConfig`, `ClientConfiguration`, `ClientAclSettings`, `DnsSettings`,
   `TlsSettings`, `DownPolicy`); a service definition's refusal names its place, `catalog.services[1]: ...`. Red:
   `AppConfigSettingTypesTest`, which walks every setting `AppConfig.effective()` lists, and
   `ClientConfigurationSettingTypesTest`. Given a value of the wrong type, 63 server settings and 25 client settings
   were refused by the field alone; given `null`, 33 server settings and 19 client settings took it as absent, and 40
   and 18 were refused by the field alone. `DnsSettingsTest` pinned `null` as absent and now pins its refusal. Green with every
   configuration class and every class that parses the repository's documents: 315 tests.
5. **The metadata map is retired** (`RetiredMetadataCommand`): a stored write decodes, from protobuf or JSON, and is
   applied as `NoOp`; a leader re-encodes it to the bytes it was stored as; a snapshot that holds the map restores,
   and none is written. `DistributedStateCommand`, its codec, `DistributedStateRaftCommand` and its codec, the
   `state.distributed` package and `QraftStateStore`'s map and getters are removed. Red: `RetiredMetadataMapTest`,
   the write was applied as `Success` and the snapshot held the map. The 46 test classes that used the map as their
   plain command use `RaftTestCommandsHelper`, a key/value write in the default scope; `QraftStateStoreIndexWaitTest`
   needed a write that is not key/value and uses a node registration, and the fixture tests check the map is read
   past. Green: 81 state, codec and fixture tests, 193 transport and HTTP tests, 298 `RaftNode*` tests and 43
   recovery tests.
6. **Each Compose file names its project.** Red: `DockerDeploymentContractTest`, `docker-compose-5node.yml` named
   none. `start-quick`'s help and `docker/README.md` describe the volumes, and the network-test example names its
   network `qraft-network-test_raft-cluster`.
7. **`docker/config/five-node-acceptance/` is removed**, with the contract test's two loops over it. Red: nothing
   mounted it.
8. **The example client's service `web` is on port 8000**, an application beside the client, in `client.json` and
   the configuration reference's example. Red: `web` was registered on 8080, the client's own API, which listens on
   the container's loopback address.
9. **Every server and client in `docker/compose/` has `stop_grace_period: 40s`**, so it can take its whole shutdown
   timeout before Docker kills it; the runbook says to give any supervisor a longer grace period than
   `server.shutdown.timeoutMs`. Red: `docker-compose-5node.yml` `server1` had none. Green: 32 contract tests.

The one line the audits left open is protoc's INFO advice `Enable debug logs (--debug --errors)`, written when
`commands.proto` changed, which is no error.

The work is committed one file per commit, at the owner's word, ending at `afc037a`, and pushed. On 2026-12-05 Jenkins
could not be reached: this machine's route to it, `192.168.137.32`, went through the NordVPN interface, and the host
did not answer ARP on the local network. As the handover of 2026-11-29 directs, the three suites ran locally on
`afc037a`, from `C:\qx11` on SapMachine 27.0.1.1, each through `Tee-Object` into `C:\qx11\logs\`:

- default (`clean install`): 2,126 tests and Vitest 381, every coverage gate met, in 6 min 28 s. The count is build
  93's 2,117, plus the 15 test methods these items added, less the six of the two removed metadata command classes;
- end-to-end: 38 tests in 4 min 2 s;
- Docker and `slow`: 52 tests in 27 min 39 s;
- no failures, errors or skips, and no crash file.

The audit read 635 files: the three Maven outputs, the application logs, the helper-JVM folders, the archives of the
Docker classes and the Surefire reports. Every line holding the word error or fatal, and every trace line, carries a
flag or sits under a flagged header, or is a Maven summary of zero failures, errors and skips. Five lines are none of
these and none is an error: protoc's INFO advice above, and Loki's INFO `errors=false`, twice in each of the two
observability archives, as in build 93 and the local run of 2026-11-25. No Docker archive holds a native
`level=error`, `level=fatal`, `err=` or `error=` field.

On 2026-12-06 Jenkins could be reached again, over the local network, and build 94 ran the three suites on
`afc037a`: SUCCESS in 30 min 34 s. Default 2,126 tests in 3 min 13 s, end-to-end 38 in 2 min 22 s, Docker and `slow`
52 in 24 min 29 s; no failures, errors or skips, and no crash file. The audit read 597 files: the console, every
archived log, the Docker archives and the Surefire reports of the three stages. It left six lines open, none an
error: the local run's five, protoc's INFO advice in the default stage's log and Loki's four INFO `errors=false`
lines, and protoc's advice once more in the console. No Docker archive holds a native error field.
