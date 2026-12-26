# Java branch coverage follow-up

Jenkins build 113 is the baseline. The first two investigations concern possible loss of leadership notifications
and session locks. The tests are ready for the first Jenkins run. No defect has been confirmed by execution yet.

## 1. Closing a leader election

In `LeaderElectionStaleReadTest`, hold a consistent read after acquisition and close the election twice.
Refuse the release with HTTP 503, then separately refuse session destruction. Check the complete request sequence,
one elected and one lost callback, no leadership and no retained session. The existing stale-read case now waits
for the next consistent read after renewal.

- [ ] Check whether a release refusal skips the loss notification or session destruction.
- [ ] Confirm that refusing destruction still produces exactly one notification of loss.

## 2. Renewing during session expiry

In `SessionTtlExpiryTest`, hold the first expiry proposal before application. Use the manual clock and the real
state store to check the deadlines, proposed IDs and ownership of both keys.

- [ ] Renew the other session. Its lock should survive until the new deadline.
- [ ] Lose and regain leadership. The old scan must stop even if its first proposal commits.
- [ ] Try to renew the session whose own destruction is pending. A successful renewal must be honoured.

The working assumption for the last case is that submission of an unconditional expiry makes that session
unrenewable. The test expects an empty renewal result, which the current HTTP route maps to 404. Review this
choice before implementation, including what happens if the proposal fails. A session still waiting its turn in
the scan remains renewable.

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
