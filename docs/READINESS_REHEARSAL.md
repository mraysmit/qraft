# Release rehearsal for operators

Use this exercise on an isolated deployment with synthetic data, a disposable client, separate
test credentials and a private notification route. A facilitator chooses and records one fault
at a time. The responding operator sees the alert and uses this page and the linked runbooks.
A separate observer checks the client receipts and recovery. Record a prompt from the
facilitator as a gap in the instructions.

## Before the exercise

1. Record the release revision, package digest, image digest, configuration and supported upgrade
   path. Agree on the traffic mix, target load, availability, latency, recovery time and maximum
   data loss. Identify the person authorised to decide on a restore. Leave unagreed targets open.
2. Verify the hosts, networks, backup store and receiver belong to the exercise. Keep the client
   receipts and the incident log outside the three server failure domains. Confirm time
   synchronisation. Verify backups using [the backup procedure](OPERATIONS.md#backup).
3. Use three distinct voter IDs. Save the baseline on **each** server. Use the deployment's TLS
   trust chain, client identity and least-privileged tokens. Keep credentials out of the log.
   Check [readiness](OPERATIONS.md#liveness-and-readiness), [Raft status](OPERATIONS.md#raft-status),
   [membership and storage](OPERATIONS.md#membership-storage-and-autopilot-reads) and service health.
4. Register one client with two passing checks and an explicit deregistration delay on one check.
   Have the observer write a unique, non-secret value once under a fresh exercise key with
   `PUT /v1/kv/<key>?cas=0`. Require HTTP 200 and body `true`. Read it back with
   `GET /v1/kv/<key>?consistent`. Keep the returned value, `ModifyIndex`, request ID and time.
   Verify the local value on all three servers with `?stale` before introducing a fault.

## Triage

Record the first affected operation, first alert, delivery route and acknowledgement time. Check
the scope from a second client. Preserve the exact request ID and error code from each failed
operation. Compare the following observations with the baseline.

| Observation | How to diagnose and recover |
|---|---|
| A voter is behind | Check the leader's `GET /v1/operator/raft/members` and the named voter's `lastApplied`. Compare `lag`, local storage, connectivity and the snapshot boundary. Restore reachability or resume the stopped process. Confirm catch-up and a new local receipt. Use [replacement](OPERATIONS.md#replace-a-server-that-lost-its-storage) only for a lost or unusable replica with a healthy majority. |
| No leader | Compare all three terms, voter IDs and readiness responses. Restore the interrupted links or processes. Wait for one leader, a common term, quorum and a successful consistent read. Keep excluded servers isolated during a [lost-quorum recovery](OPERATIONS.md#recover-a-cluster-that-lost-its-quorum). Permanent quorum loss requires a separate recovery decision. |
| Writes refused at log capacity | Inspect the response message, the log limit, disk space and `GET /v1/operator/raft/storage`. Check snapshot progress and `lastSnapshotFailure`. Follow [snapshots and log size](OPERATIONS.md#snapshots-and-log-size). Verify the last accepted value and a fresh guarded write after compaction. |
| WAL failure or a fenced server | Remove the unready server from traffic. Preserve the error, complete directory and last acknowledged receipt. Freeing disk space alone leaves the fence in place. Follow [fencing](OPERATIONS.md#detecting-corruption-and-fencing) and [replica recovery](OPERATIONS.md#recover-a-corrupt-replica-from-peers). Never truncate a WAL or restore an older term or vote. |
| Missing session | Check `GET /v1/session/info/<id>?consistent` and read the lock. Stop work under the old lease. Check the previous owner, expiry and lock delay before acquiring under a new session. Confirm only one owner can act. See [sessions and locks](OPERATIONS.md#sessions-and-locks). |
| TLS refusal | Check the failing listener, CA chain, validity period, requested name and client certificate. Follow [certificate renewal](OPERATIONS.md#certificate-renewal). Verify a fresh trusted connection and rejection of the wrong root. Check Raft separately. Keep peer verification enabled. |
| A required check stops reporting after a pass | Compare the instance's **Critical** health with the check's last **Passing** status and **Expired** result. In **Discover → Health Checks**, record the totals and whether **Critical** finds the row. Build 158 hides it. Use **All** and search for the instance ID. Verify that a fresh pass clears expiry and restores health when the other checks pass. See [the expired-check example](UI_REFERENCE.md#when-a-passing-check-expires). |
| A client left while the servers were down | Check for incomplete shutdown or a spent deadline. After quorum returns inspect `GET /v1/health/service/<name>` on each server. Verify expiry and eventual removal under the configured policy. Start the client and verify a single instance with two passing checks. See [graceful stop](OPERATIONS.md#graceful-stop). |
| Old binary refuses a new command | Preserve the stopped directory. Check the format boundary and install the compatible binary on that same directory. Confirm the same voter ID and every receipt. Follow [format compatibility](OPERATIONS.md#appendix-format-compatibility) before any further changes. |

For a `503 outcome_unknown`, record the operation as uncertain. Resolve it from a consistent
read and the original receipt before deciding whether a guarded retry is safe. If the read is
unavailable, keep the operation uncertain. See [write forwarding](HTTP_API.md#3-write-forwarding).

## Independent completion check

Have the observer use a separate client and compare the original receipt with a consistent read
and then a local read from every named voter. Any missing, different or unexpected value needs
an explanation. After a restore, compare missing receipts with the approved restore point and
data-loss objective. Check the new membership against the recovery plan.

Write a fresh exercise key. Verify it on all voters, reject a second `cas=0` creation for that key
with HTTP 200 and body `false`, then confirm the value and version stayed unchanged. Check
client traffic, readiness, the absence of fences, follower convergence and alert resolution.
For an automatic restart or software upgrade, compare durable IDs as well. A deliberate
replacement must have a new ID.

Record the timeline below in UTC for each exercise. Keep the unedited logs, receipts and
sanitised configuration with the evidence. Stop promotion if any safety check fails, the restore
is unverified, an error remains unexplained or a target is missed.

| Evidence | Record |
|---|---|
| Deployment | Candidate, topology, workload, operator, observer, agreed targets |
| Detection | First failed request, alert, destination, acknowledgement, diagnosis |
| Action | Commands, times, operator decisions, prompts needed, preserved evidence |
| Recovery | First verified write, all voters current, normal traffic, alert cleared |
| Integrity | Missing or uncertain receipts, duplicate check, old and new identities |
| Decision | Observed times and losses against targets, gaps, owner and retest result |
