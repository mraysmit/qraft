# Java branch coverage to 90%

Use the default Java suite's JaCoCo branch counter, with the existing report scope and gates.
Compare the unrounded fraction against 90% on each build. The required number of covered
branches is the ceiling of 0.90 times the current total.

[Build 126](http://192.168.137.32:8080/job/Qraft/126/) on `dc97d8a` is the audited baseline after
[B1–B5](../docs/archive/task-list-java-branch-coverage-b-2026-12-29.md).

| Counter | Covered | Total | Coverage |
| --- | ---: | ---: | ---: |
| Branches | 7,625 | 9,095 | 83.84% |
| Lines | 16,461 | 17,646 | 93.28% |
| Methods | 3,623 | 3,783 | 95.77% |

At this size, 8,186 covered branches are required, another 561.

## First batch

The tests below are written and await their first Jenkins run. The separate
[lock delay regressions](task-list-lock-delay-precision-2026-12-30.md) also await their first run.

- [ ] Check replicated writes and snapshots, invalid session and tenancy inputs, and preservation
  of existing roles, methods and binding rules after rejected changes.
- [ ] Check malformed catalog and observation replies, client configuration and persisted data,
  missing records, and command-line handling of conditional writes and access decisions.
- [ ] Check HTTP input validation and stored state after refused writes, DNS responses, event
  queries, JWT validation and administrative interface paths.
- [ ] Check Raft construction, transport shutdown, snapshot storage and session expiry. Account
  for each refused or failed lapse submission in the intentional error audit.

## Verification and follow-up

- [ ] Run Jenkins on the pushed revision. Inspect the first failure of each regression before
  changing production code. Audit the console, retained Maven and application output, helper
  logs, Docker archives and test reports for each run.
- [ ] Record the new counts and gap from the report for that revision. Rank remaining missed
  branches by observable behaviour and use the results to select each subsequent batch.
- [ ] Verify at least 90% branch coverage on a successful, fully audited build, record the
  revision and results, and archive this list.
