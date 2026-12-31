# Java branch coverage to 90%

Use the default Java suite's JaCoCo branch counter, with the existing report scope and gates.
Compare the unrounded fraction against 90% on each build. The required number of covered
branches is the ceiling of 0.90 times the current total.

[Build 126](http://192.168.137.32:8080/job/Qraft/126/) on `dc97d8a` is the audited baseline after
[B1–B5](task-list-java-branch-coverage-b-2026-12-29.md).

| Counter | Covered | Total | Coverage |
| --- | ---: | ---: | ---: |
| Branches | 7,625 | 9,095 | 83.84% |
| Lines | 16,461 | 17,646 | 93.28% |
| Methods | 3,623 | 3,783 | 95.77% |

At this size, 8,186 covered branches are required, another 561.

## Completed on 1 January 2027

[Build 145](http://192.168.137.32:8080/job/Qraft/145/) on `1412356` passed all 3,156 tests
with no skips or unexplained errors in the 944 files audited. The report scope and coverage
gates are unchanged. At 9,222 branches, the minimum is 8,300. The default suite covered 42
more than required.

| Counter | Covered | Total | Coverage |
| --- | ---: | ---: | ---: |
| Branches | 8,342 | 9,222 | 90.46% |
| Lines | 16,888 | 17,840 | 94.66% |
| Methods | 3,700 | 3,823 | 96.78% |

The [production readiness review](../../docs-design/production-readiness-2027-01-01.md) records the distributed
histories on build 143, the six peer-removal failures on build 144 and the successful
regressions and full log audit on build 145.

## Audited progress

[Build 142](http://192.168.137.32:8080/job/Qraft/142/) on `796c3fd` completed the
[stabilisation follow-up](../../docs-design/stabilisation-review-2026-12-31.md). The default Java suite covered
8,204 of 9,220 branches (88.98%), 16,791 of 17,838 lines (94.13%) and 3,675 of 3,823 methods
(96.13%). The 90% threshold at this denominator is 8,298 branches, leaving 94.

[Build 132](http://192.168.137.32:8080/job/Qraft/132/) on `d832c50` covered 8,160 of
9,180 branches (88.89%), 16,739 of 17,790 lines (94.09%) and 3,663 of 3,812 methods
(96.09%). At this size, 8,262 covered branches reach 90%, leaving 102. The next candidates
are Raft transitions and recovery (`RaftNode`, 173 missed), HTTP responses (`HttpApiServer`,
96), catalog failover (`HttpCatalogClient`, 29), startup (`QraftRuntimeApplication`, 22) and
transport failures (`GrpcRaftTransport`, 21). Select cases with observable effects on callers,
persisted state or resource ownership.

## First batch

The first batch and [lock delay regressions](../../docs-design/task-list-lock-delay-precision-2026-12-30.md)
ran in the [stabilisation review](../../docs-design/task-list-stabilisation-2026-12-30.md).

- [x] Check replicated writes and snapshots, invalid session and tenancy inputs, and preservation
  of existing roles, methods and binding rules after rejected changes.
- [x] Check malformed catalog and observation replies, client configuration and persisted data,
  missing records, and command-line handling of conditional writes and access decisions.
- [x] Check HTTP input validation and stored state after refused writes, DNS responses, event
  queries, JWT validation and administrative interface paths.
- [x] Check Raft construction, transport shutdown, snapshot storage and session expiry. Account
  for each refused or failed lapse submission in the intentional error audit.

## Verification and follow-up

- [x] Run Jenkins on the pushed revision. Inspect the first failure of each regression before
  changing production code. Audit the console, retained Maven and application output, helper
  logs, Docker archives and test reports for each run.
- [x] Record the new counts and gap from the report for that revision. Rank remaining missed
  branches by observable behaviour and use the results to select each subsequent batch.
- [x] Verify at least 90% branch coverage on a successful, fully audited build, record the
  revision and results, and archive this list.
