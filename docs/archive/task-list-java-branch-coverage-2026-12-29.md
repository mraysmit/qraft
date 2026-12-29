# Java branch coverage follow-up

All seven tasks were verified by December 29, 2026. Java branch coverage rose from 7,539/9,080 (83.03%)
in build 113 to 7,592/9,088 (83.54%) in build 122.

Jenkins build 113 is the coverage baseline. [Build 114](http://192.168.137.32:8080/job/Qraft/114/) on
`c734e79` reproduced three failures in all three repetitions. The audit of 619 retained files found no
unrelated failures. The default suite failed before the end-to-end and Docker stages.

[Build 115](http://192.168.137.32:8080/job/Qraft/115/) on `73a9920` verified both fixes. All three cases
passed in every repetition. The default suite passed 2,180 Java tests and 484 frontend tests. The end-to-end
suite passed 38 tests and the Docker suite passed 102, including the lock and session failover check.
The audit covered 975 retained files, including 220 Docker logs, with no unexplained errors or stack traces.

The default suite met the coverage gates. JaCoCo branch coverage changed as follows.

| Scope | Build 113 | Build 115 |
|---|---:|---:|
| `LeaderElection` | 26/42 (61.90%) | 26/40 (65.00%) |
| `SessionTtlExpiry` | 54/76 (71.05%) | 65/86 (75.58%) |
| All Java classes | 7,539/9,080 (83.03%) | 7,550/9,088 (83.08%) |

Removing the redundant leadership check reduced the branch count in `LeaderElection`. The new tests cover
the release and destruction exceptions, which JaCoCo does not count as branches.

## 1. Closing a leader election

In `LeaderElectionStaleReadTest`, hold a consistent read after acquisition and close the election twice.
Refuse the release with HTTP 503, then separately refuse session destruction. Check the complete request sequence,
one elected and one lost callback, no leadership and no retained session. The existing stale-read case now waits
for the next consistent read after renewal.

- [x] Confirmed that refusing release skipped both the loss notification and session destruction.
- [x] Confirmed that refusing destruction alone still produced exactly one notification of loss.
- [x] Verified that the client reports loss exactly once and attempts both cleanup calls after a release refusal.

## 2. Renewing during session expiry

In `SessionTtlExpiryTest`, hold the first expiry proposal before application. Use the manual clock and the real
state store to check the deadlines, proposed IDs and ownership of both keys.

- [x] Reproduced the old scan destroying the other session and releasing its lock after a successful renewal.
- [x] Confirmed that losing and regaining leadership stopped the old scan even when its first proposal committed.
- [x] Reproduced a successful renewal while the same session's destruction was pending.
- [x] Verified that renewal wins until submission and the lock survives until the new deadline.
- [x] Verified that the leader refuses renewal once it has submitted that session's expiry.

The leader checks the deadline again and submits expiry under the same lock used for renewal. Once it starts
expiry for an ID, renewal returns empty (HTTP 404) for that ID during this leadership. Failed attempts are
retried at the next scan. A timeout cannot safely reopen renewal because the earlier command can still commit.
The next leadership starts with fresh timers.

This keeps the leader-local timers and replicated invalidation used by
[Consul](https://github.com/hashicorp/consul/blob/main/agent/consul/session_ttl.go).
[HashiCorp Raft](https://github.com/hashicorp/raft/blob/main/api.go#L795-L810) documents the uncertainty of
pending writes across leadership loss. The renewal cutoff is a Qraft decision and requires no wire format change.

## 3. Published snapshots and recovery

[Build 117](http://192.168.137.32:8080/job/Qraft/117/) on `a1ba406` passed all 14 new cases. The default
suite passed 2,194 Java tests and 484 frontend tests. All 38 end-to-end and 102 Docker tests passed.
The audit covered 974 retained files, including 220 Docker logs, with no unexplained errors or stack traces.

| JaCoCo branch coverage | Build 116 | Build 117 |
|---|---:|---:|
| `FileSnapshotStore.decode` | 10/20 (50%) | 20/20 (100%) |
| `FileSnapshotStore` | 24/44 (54.55%) | 34/44 (77.27%) |
| All Java classes | 7,553/9,088 (83.11%) | 7,563/9,088 (83.22%) |

- [x] The store rejected short files, incomplete headers, unknown versions, negative boundaries, empty or
  inconsistent lengths, trailing bytes and a changed payload bit. Each refusal gave the expected reason and
  left the file unchanged.
- [x] A legacy snapshot loaded unchanged. The next successful save wrote the current format.
- [x] The node restored a legacy snapshot at index 4 and replayed the remaining log entry at index 5.
- [x] A checksum mismatch fenced the node and preserved the damaged file and remaining log entries.
  Both recovery log sites attributed the exception to the test.

## 4. Interrupted and malformed snapshot transfers

[Build 118](http://192.168.137.32:8080/job/Qraft/118/) on `24703be` passed all 14 executions of the 10 new
scenarios. The default suite passed 2,208 Java tests and 484 frontend tests. All 38 end-to-end tests and 102
Docker tests passed. The audit covered 979 retained files, including 220 Docker logs, with no unexplained
errors or stack traces.

| JaCoCo branch coverage | Build 117 | Build 118 |
|---|---:|---:|
| `sendSnapshotChunk` | 5/10 | 6/10 |
| `applyOutboundSnapshotResponse` | 17/24 | 21/24 |
| `planInstalledSnapshot` | 37/44 | 40/44 |
| `RaftNode` | 982/1,166 (84.22%) | 990/1,166 (84.91%) |
| All Java classes | 7,563/9,088 (83.22%) | 7,571/9,088 (83.31%) |

- [x] Requesting chunk one again produced the sequence `0, 1, 2, 1, 2`. Each chunk matched the published bytes.
  Only the final acknowledgement advanced the follower's match and next indexes.
- [x] Retry indexes `-1` and `3` ended the transfer without advancing replication. The next heartbeat started
  a fresh transfer from zero.
- [x] Interrupting the second chunk produced one attributed failure per repetition. The manual clock showed
  no retry at 249 ms and a fresh first chunk at 250 ms.
- [x] The follower rejected zero and negative chunk counts, negative and out-of-range indexes, and early or
  missing final flags. It discarded the partial transfer, preserved committed state and published the correct
  bytes once when the transfer restarted.

## 5. Forwarded deregistration and client retries

[Build 120](http://192.168.137.32:8080/job/Qraft/120/) on `e05e340` passed 2,219 Java tests, 484 frontend
tests, 38 end-to-end tests and 102 Docker tests. All coverage gates passed. The audit covered 969 retained
files, including 26 helper logs and 220 Docker logs, with no unexplained errors or stack traces.
No production code changed.

| Scope | Build 119 | Build 120 |
|---|---:|---:|
| `HttpApiServer` | 648/754 (85.94%) | 651/754 (86.34%) |
| `HttpCatalogClient` | 257/322 (79.81%) | 260/322 (80.75%) |
| All Java classes | 7,568/9,088 (83.27%) | 7,577/9,088 (83.37%) |

- [x] All three repetitions in `QraftServerWriteForwardingTest` forwarded the stale removal to the elected
  leader and returned a non-retryable 409 `service_conflict`. The first reads on the follower and leader
  had reached the refusal index and showed the replacement unchanged.
- [x] All eight cases in `HttpCatalogClientForwardTest` verified the requests in order and the returned status,
  body and index. A conflict, an unknown outcome, an unclassified or malformed 503 and a 500 each produced
  one request. A 429 or a 503 reporting `leader_unavailable` or `draining` sent the same guarded request
  once to the second server.

## 6. Removing a scope or session after validation

`HttpApiServerWriteOrderingTest` uses two voters and manual Raft timers. The follower accepts the removal
and then the HTTP write. The test holds both acknowledgements until it has seen the second entry replicated
and verified that neither entry has been applied on the leader. This distinguishes a refusal at application
time from an identical response during initial validation.

[Build 121](http://192.168.137.32:8080/job/Qraft/121/) on `b43c220` passed 2,228 Java tests, 484 frontend tests,
38 end-to-end tests and 102 Docker tests. All coverage gates passed. The audit covered 973 retained files,
including 26 helper logs and 220 Docker logs, with no unexplained errors or stack traces.

| Scope | Build 120 | Build 121 |
|---|---:|---:|
| `HttpApiServer` | 651/754 (86.34%) | 658/754 (87.27%) |
| `KvApiRoutes` | 122/143 (85.31%) | 126/143 (88.11%) |
| All Java classes | 7,577/9,088 (83.37%) | 7,588/9,088 (83.49%) |

Each case passed three times. Both the commit and applied indexes advanced through the refused write.
Only the removal produced domain events, all at the removal's index.

- [x] Deleting the tenant before a key write returned 404 `tenant_not_found`. The key remained absent.
- [x] Deleting the namespace before a registration returned 404 `namespace_not_found`. The service list stayed empty.
- [x] Destroying the session before a lock acquisition returned 400 `invalid_session`. The original key, value,
  flags and indexes remained unchanged.

## 7. Conditional catalog commands during replay

[Build 122](http://192.168.137.32:8080/job/Qraft/122/) on `b2794cb` passed 2,241 Java tests, 484 frontend tests,
38 end-to-end tests and 102 Docker tests. All coverage gates passed. The audit covered 972 retained files,
including 26 helper logs and 220 Docker logs, with no unexplained errors or stack traces.

| Scope | Build 121 | Build 122 |
|---|---:|---:|
| `ProtobufCommandCodec` | 70/77 (90.91%) | 72/77 (93.51%) |
| `CatalogCommand.Register` | 11/14 (78.57%) | 12/14 (85.71%) |
| `CatalogCommand.Deregister` | 11/18 (61.11%) | 14/18 (77.78%) |
| All Java classes | 7,588/9,088 (83.49%) | 7,592/9,088 (83.54%) |

JaCoCo recorded all six previously missed branches in the four conditions under test. The overall gain was
four branches. Compared with build 121, `KvEntry` covered one more branch and `RaftNode`, `MembershipService`
and `BlockingTaskExecutor.PendingTask` each covered one fewer. No production code changed in this task.

All 20 cases in `CatalogCommandCodecTest` passed, including the 13 added here. The tests build protobuf
entries independently of the current encoder.

- [x] Registrations and removals without an index decoded as unconditional writes, including the older removal
  by service ID alone. An explicit zero preserved create-only registration. A positive removal index survived decoding.
- [x] The decoder rejected nine malformed entries before application. Each case changed one field and checked
  the rejection reason. These covered missing or unexpected indexes, missing or blank node names, a negative
  registration index and non-positive removal indexes.
- [x] Direct construction of a guarded removal rejected null, empty and whitespace-only node names even with
  a positive index.
