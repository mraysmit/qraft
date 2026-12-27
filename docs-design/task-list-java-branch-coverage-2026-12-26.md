# Java branch coverage follow-up

Jenkins build 113 is the coverage baseline. [Build 114](http://192.168.137.32:8080/job/Qraft/114/) on
`c734e79` reproduced three failures in all three repetitions. The audit of 619 retained files found no
unrelated failures. The default suite failed before the end-to-end and Docker stages. Both fixes await a
new build and log audit.

## 1. Closing a leader election

In `LeaderElectionStaleReadTest`, hold a consistent read after acquisition and close the election twice.
Refuse the release with HTTP 503, then separately refuse session destruction. Check the complete request sequence,
one elected and one lost callback, no leadership and no retained session. The existing stale-read case now waits
for the next consistent read after renewal.

- [x] Confirmed that refusing release skipped both the loss notification and session destruction.
- [x] Confirmed that refusing destruction alone still produced exactly one notification of loss.
- [ ] Verify that the client reports loss exactly once and attempts both cleanup calls after a release refusal.

## 2. Renewing during session expiry

In `SessionTtlExpiryTest`, hold the first expiry proposal before application. Use the manual clock and the real
state store to check the deadlines, proposed IDs and ownership of both keys.

- [x] Reproduced the old scan destroying the other session and releasing its lock after a successful renewal.
- [x] Confirmed that losing and regaining leadership stopped the old scan even when its first proposal committed.
- [x] Reproduced a successful renewal while the same session's destruction was pending.
- [ ] Verify that renewal wins until submission and the lock survives until the new deadline.
- [ ] Verify that the leader refuses renewal once it has submitted that session's expiry.

The leader checks the deadline again and submits expiry under the same lock used for renewal. Once it starts
expiry for an ID, renewal returns empty (HTTP 404) for that ID during this leadership. Failed attempts are
retried at the next scan. A timeout cannot safely reopen renewal because the earlier command can still commit.
The next leadership starts with fresh timers.

This keeps the leader-local timers and replicated invalidation used by
[Consul](https://github.com/hashicorp/consul/blob/main/agent/consul/session_ttl.go).
[HashiCorp Raft](https://github.com/hashicorp/raft/blob/main/api.go#L795-L810) documents the uncertainty of
pending writes across leadership loss. The renewal cutoff is a Qraft decision and requires no wire format change.

## Remaining coverage work

3. [ ] Check published snapshots with damaged headers, lengths and payloads. Verify recovery from a valid legacy
   file and preservation of corrupt files for diagnosis.
4. [ ] Exercise interrupted snapshot transfers, valid resume offsets, invalid cursors and incorrect final chunks.
   Check replication progress before and after the final acknowledgement.
5. [ ] Forward a stale deregistration through a follower. Verify the conflict and preservation of the replacement.
   Count client writes on conflicts, ambiguous outcomes and explicitly retryable refusals.
6. [ ] Remove a scope or session between validation and application. Check the refusal, stored state and events.
7. [ ] Reject inconsistent conditional commands during replay. Keep legacy commands and guarded creation at index
   zero working.

For each defect, inspect the failing assertion on Jenkins before changing production code. Verify the fix with
the repeated regression cases and audit the retained logs for all suites.
