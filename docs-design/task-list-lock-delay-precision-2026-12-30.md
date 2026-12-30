# Lock delay precision

[B1](../docs/archive/task-list-java-branch-coverage-b-2026-12-29.md) verified session creation and
HTTP readback on [build 125](http://192.168.137.32:8080/job/Qraft/125/). These checks follow the delay
through acquisition, the Java client and the administrative interface.

[Build 126](http://192.168.137.32:8080/job/Qraft/126/) on `dc97d8a` is the baseline before C1–C3.
It passed 2,279 default Java tests, 484 frontend tests, 38 end-to-end tests and 102 Docker tests.
All coverage checks passed, with 7,625 of 9,095 Java branches covered (83.84%). The audit read
353,242 lines in 968 files, including 26 helper logs and 220 Docker logs. It found no unexplained
errors or stack traces.

[Build 127](http://192.168.137.32:8080/job/Qraft/127/) on `1ea0754` reproduced C1 and C2. Of
2,364 Java tests, 12 failed, with no errors or skips. The audit read 224,041 lines across 632
files including 13 helper logs and 297 pairs of test reports. The 12 failures account for all
unflagged stack traces. The build stopped before C3, the coverage report and later suites.

- C1 reproduced early acquisition for all five invalidation paths and late acquisition at the exact
  deadline. Session destruction and KV acquisition encode epoch milliseconds. Node commands also
  truncate their timestamps before encoding. Preserve millisecond membership comparisons separately
  from the precise instant used for session invalidation.
- C2 reproduced six truncated delays. The Java client formats the requested duration through
  `Duration.toMillis()` before sending the create request.

## C1. Enforce the full delay

[Consul sessions](https://developer.hashicorp.com/consul/docs/automate/session) protect a released key for
the delay after invalidation. [HashiCorp Raft](https://github.com/hashicorp/raft/blob/main/fsm.go) requires
deterministic application of each entry. Qraft compares the times carried by the commands on every replica.

- [x] End the holding session by API destruction, TTL expiry, node deregistration, node expiry and node
  replacement. Replay the commands through the Raft codec. With the start one nanosecond before a
  millisecond boundary, a 1,000 ns delay must still block acquisition one nanosecond before its deadline.
- [x] Check the exact deadline and acquisition at that instant both before and after restoring a snapshot.
  Separately start at a whole millisecond and acquire after exactly 1,001,000 ns.
- [x] Check compatibility with earlier entries and document any rolling upgrade requirements.

## C2. Send the requested delay through the Java client

- [x] Create and read sessions on a real server with delays from one nanosecond to just under 60 seconds.
  Include the numeric API threshold at 1,000 and the millisecond boundary.

## C3. Show the full delay

- [x] Keep zero as `None`. Display positive delays below one millisecond in nanoseconds or microseconds.
  Preserve all significant digits for longer delays in seconds.
- [x] Check the session details and both descriptions of the delay in the destruction review.

Build 129 confirmed the Java fixes and reproduced six rounding failures and the destruction review
failure. Build 132 on `d832c50` passed all three groups, including all 492 UI tests. The
[stabilisation review](task-list-stabilisation-2026-12-30.md) records the full audit. See the
[operations guide](../docs/OPERATIONS.md) for the coordinated server upgrade requirement.
