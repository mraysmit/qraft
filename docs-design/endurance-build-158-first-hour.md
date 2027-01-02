# Build 158 endurance run, first hour

**Interim result, 2 January 2027.** The first 351 complete windows passed their checks.
The [72-hour run](production-readiness-2027-01-02.md#long-run-status-at-launch) was still
running when the evidence was captured. The [release decision](production-readiness-2027-01-02.md#release-decision)
remains on hold.

The workload began at approximately 18:31:12 UTC+8. The cutoff was 19:31:12. The three
disposable voters ran the [verified Jenkins image](production-readiness-2027-01-02.md#download-recovery-and-provenance)
from commit `f4194bf0fcb401aa7894cd7782542915b3f9abb6` on one host. Two workers ran
512 cycles each per window. The count excludes the unfinished window at the cutoff.

## Integrity

- The workers completed 359,424 cycles with 1,791,130 workload requests. There were
  359,424 writes, the same number of consistent reads and session renewals, and 712,858
  indexed reads. The [driver](../src/test/java/dev/mars/qraft/raft/DockerCapacityTest.java)
  can issue extra indexed reads when another key changes. The workload totals exclude
  maintenance heartbeats.
- The [endurance test](../src/test/java/dev/mars/qraft/raft/DockerEnduranceTest.java)
  checks each worker's last value on all three voters after every window. Each voter kept
  its original identity and reported server2 as leader in term 1 throughout 352 sample
  sets, including the initial set. No sampled voter was fenced or removed. Applied and
  snapshot indexes never decreased.
- At the last complete sample, every voter had applied index 362,923. At 19:31:27 an
  independent client read the original guarded value at version 9 from the leader
  consistently and from both followers locally. All three voters were healthy with zero
  restarts. Their applied indexes had advanced to 365,069 or higher.

## Throughput and latency

The median active request rate was 601.82 requests/s across windows, with a range of
201.89 to 624.72. The count of completed calls divided by the full hour gives 497.54
requests/s, including resource sampling and replica checks. The first window had the
lowest active rate and the highest measured p99 for each operation.

Each row summarises 702 worker-window p99 measurements in milliseconds. The median
uses the lower middle value. The raw samples are grouped by worker and window, so the
table cannot establish an aggregate p99 for the hour.

| Operation | Minimum | Median | Maximum |
|---|---:|---:|---:|
| Write | 19.533 | 24.709 | 98.041 |
| Consistent read | 2.642 | 5.806 | 78.145 |
| Indexed read | 12.358 | 15.418 | 94.690 |
| Session renewal | 1.397 | 1.770 | 59.769 |

## Resource use

The 1,056 resource samples cover the initial state and every completed window. Peak
thread and descriptor counts are sample maxima. Each final snapshot held 4,619 bytes.

| Voter | Peak threads | Peak open descriptors | Peak WAL bytes | Final WAL bytes | Final snapshot index |
|---|---:|---:|---:|---:|---:|
| server1 | 49 | 26 | 4,996 | 31 | 362,923 |
| server2 | 62 | 34 | 611 | 31 | 362,923 |
| server3 | 58 | 26 | 611 | 611 | 362,919 |

For a comparison after compaction, select samples where the WAL was 31 bytes and the
snapshot and applied indexes were equal. Divide those samples in time order into four
groups of nearly equal size per voter. The following medians are old-generation heap
usage in KiB from `jstat -gc`.

| Voter | Samples | First group | Second | Third | Last group |
|---|---:|---:|---:|---:|---:|
| server1 | 206 | 11,305.9 | 11,536.5 | 11,682.5 | 11,838.8 |
| server2 | 337 | 29,237.3 | 35,359.9 | 32,673.9 | 28,813.1 |
| server3 | 344 | 11,383.1 | 11,621.6 | 11,818.8 | 11,995.9 |

No full collection occurred. After four periods of concurrent collection activity on
server2, observed old-generation usage fell to between 17,014 and 17,515 KiB.
The followers showed small increases without comparable collection activity. Compare
their post-collection values in the longer run before drawing conclusions about retained
heap. Median descriptor counts fell on all three voters between the first and last groups.

## Evidence audit

The [evidence directory](evidence/build-158/first-hour/README.md) contains the per-window
measurements, resource samples, audit results, source hashes and replay instructions.
The [manifest](evidence/build-158/first-hour/manifest.json) identifies the local archive
and the exact candidate tested.

A read-only capture saved 20 files and their SHA-256 digests under
`logs/duration-f4194bf/checkpoint/hour1/` on the exercise host, separately from the
running workload. The saved streams extend a few seconds beyond the cutoff. The event
comparison covers startup through the cutoff, including each event's timestamp to the
millisecond, level, logger class, request ID when present, message and occurrence count.
Events can reach the three destinations in different orders. The comparison used the
same cutoff for each destination.

| Voter | Console | Text | JSON |
|---|---:|---:|---:|
| server1 | 20,138 | 20,138 | 20,138 |
| server2 | 383,788 | 383,788 | 383,788 |
| server3 | 20,162 | 20,162 | 20,162 |

All 424,088 events matched. All 4,917 workload and sampling records agreed across the
Maven output, test application log and driver output after accounting for the date prefix.
The audit included startup diagnostics, standard error and monitor output. No unexplained
error or unflagged stack trace appeared. Ten local comparison checks covered reordered
records, missing and duplicated records, altered fields and a stack trace. The comparison
also passed on both short controls and the earlier fifteen-minute rehearsal.

Six warnings identified the development access settings. Each of the four remaining
leader warnings matched a follower's stale snapshot refusal by request ID. Each follower
subsequently advanced beyond the protected index.

| Follower | Proposed snapshot boundary | Protected index |
|---|---:|---:|
| server1 | 114,601 | 114,602 |
| server1 | 114,906 | 114,907 |
| server3 | 132,554 | 132,554 |
| server3 | 201,009 | 201,009 |

This checkpoint does not exercise the final archive merge, shutdown or transition to
the seven-day run. Those checks remain part of the [full procedure](../docs/TESTING.md#extended-endurance-run).
