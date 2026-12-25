# Task List: Interface Browser Journeys

**Date:** 2026-12-13
**Status:** Archived on 2026-12-13, committed as `5689da3`. Its steps are done; its goal was not met (section 8). At the owner's word of 2026-12-13, "ok", to the review
of the interface's tests that found its writes untested against a real server.
**Last updated:** 2026-12-14 (Jenkins build 99 recorded; the goal's claim corrected in section 8: it was not met)
**Standards:** [`PROJECT_STANDARDS.md`](../PROJECT_STANDARDS.md)

## 1. Goal

Every change the administrative interface can make is made once through the interface, in a real browser, against
a real cluster, and its effect is read back through the API. Access control, scope selection and a leader change are
used the way an operator meets them.

## 2. Why

- The 473 Vitest tests run against a fake API whose answers and assertions come from the same reading of the API. A
  wrong field name in a request body, a missing header or a wrong query parameter passes them all.
- `AdminUiDataContractTest` checks the answers the interface reads, from requests the Java test makes, not the
  requests the interface builds.
- `DockerAdminUiBrowserTest` made three of the client's 27 changes against a real server: a key created, changed and
  deleted. Tokens, policies, explanations, service instances, sessions, locks, tenants, namespaces and folder
  deletion were never sent by the interface to a server in any test.
- Every journey signed in with the management token, in the default scope, with a stable leader.

## 3. The references

- **Consul's UI**, from memory and not read again for this list, runs its acceptance tests in headless Chrome against
  mocked API answers (`@hashicorp/consul-api-double`), not a real server; they share the gap this list closes.
- **hashicorp/raft** has no interface; its leadership-transfer and failover tests are the model for the leader-change
  journey: stop the leader, wait for another, and check that a write commits.

## 4. Decisions

Taken under the working rule "where options remain, take the recommended one, say so, and record it as reversible".

1. **The journeys are Selenium journeys in Java, in the Docker suite,** as the existing three are, so they run on
   Jenkins with the cluster's logs audited. Reversible.
2. **The journeys that leave the cluster whole share one class and one cluster,** `DockerAdminUiBrowserTest`, and
   each signs in for itself, so none depends on another's order. The leader change, which stops a server and causes
   the peer-unreachable errors the audit must have declared, has its own class and cluster,
   `DockerAdminUiFailoverBrowserTest`. The browser, the sign-in and the journey helpers are a fixture both use,
   `AdminUiBrowserFixture`. Reversible.
3. **A write is checked twice:** the interface must show it committed, and the API, asked directly, must show the
   change. A page that says "Committed" for a request the server applied differently fails.
4. **A console message a journey causes on purpose is declared in that journey, matched whole:** the 403 of a read a
   restricted token is refused, the 403 of a revoked token's `self`. No pattern spans journeys.
5. **Each journey is shown able to fail** by a break in the interface's request or page for that area, all the breaks
   in one run, each journey failing on its own break; the breaks are then reverted.
6. **`-Dqraft.browser=headed`** runs every journey in a Chrome window on the machine for a person to watch (added
   2026-12-13 before this list).

## 5. Steps

1. [x] `AdminUiBrowserFixture`: the cluster's browser, the sign-in as any token, the journey with its console check
   and screenshot, the page helpers, and the API helpers the checks use.
2. [x] **Tokens and policies.** A policy created, its description changed; a token created with it and a TTL, its
   secret shown once and accepted by `self`; the token's description changed; a decision explained; the token
   replaced by a clone and deleted; the policy deleted.
3. [x] **A restricted operator.** A token that may read one key prefix signs in: the navigation leaves out Operate,
   Govern and Access, an operator page names the permission it lacks, a key it may read offers no change, and a key
   it may not read is refused. It signs out; an unknown secret is refused; a revoked token's session ends with the
   reason.
4. [x] **Services.** On a service's Changes tab an instance is registered on a catalog node with tags and metadata,
   its port changed, disabled and deregistered.
5. [x] **Sessions and locks.** A session created on a node with a TTL, renewed; a key acquired with it, released,
   acquired again; the session destroyed after a review that names the key, and the key released.
6. [x] **Tenants and namespaces.** A tenant created, a namespace created in it, its description changed, the
   namespace deleted, the tenant deleted.
7. [x] **Scope.** A tenant and namespace chosen in the header's selector: the services listed are that scope's, the
   address keeps it, and a key created there is in that scope and not the default.
8. [x] **A stale change and a folder.** A key changed by another writer while its editor is open: the page warns,
   the save is refused as stale with the difference shown, and the other writer's value stays. A folder deleted with
   every key under it, after a review that counts them.
9. [x] **A leader change** (`DockerAdminUiFailoverBrowserTest`). The interface, served by a follower, shows the
   leader; the leader is stopped; the interface shows the new leader, and a key created through it commits.
10. [x] The breaks of decision 5, one run, each journey failing on its own; reverted.
11. [x] The Docker class run locally, the logs audited; `docs/TESTING.md` updated; the handover updated.

## 6. What the journeys found

Each defect was fixed test first: a Vitest test that failed for the defect's reason, then the change.

1. **A lock release lost its outcome** (`LockChanges.tsx`). The release's review was shown only while the key had a
   holder, so the live read that found the key released replaced the outcome with the Acquire button. The release
   panel keeps the session it opened with (`locks.test.tsx`).
2. **The scope selector asked for what the token may not read** (`ScopeSelector.tsx`). It listed tenants and
   namespaces on every page of a token without `operator:read`, which the tenancy reads need: two refusals a page,
   and an error in the header. It asks only with `operator:read`, keeps the selected scope, and says "The scopes are
   listed with operator:read." (`scope.test.tsx`).
3. **A deleted token's and a deleted policy's pages showed a failure** (`TokensView.tsx`, `PoliciesView.tsx`). The
   page's next read is answered 404 `acl_not_found`, shown as "could not be read" beside the outcome that said the
   deletion committed. A 404 is now "No token … exists: it was deleted, or never existed.", the details and actions
   gone and the open change kept; the change panels are keyed, so Ant Design's `Space` does not remount them when the
   details go (`tokens.test.tsx`, `policies.test.tsx`; `isGone` in `common.tsx`).
4. **The browser test's setup ran within 15 s by luck.** `junit-platform.properties` gives a lifecycle method 15 s; a
   cluster, the management token and a Chromium container took longer on 2026-12-13, and the interrupted start logged
   Testcontainers' "Could not start container". Both classes' `@BeforeAll` and `@AfterAll` have 3 minutes.

Not changed, and said here: the token and policy pages are read every 5 s, as the ACL reads take no index, so a change
saved shows at the next read; and the empty top level of the Key/Value store is answered 404 `?keys`, as Consul's is,
which Chromium logs as a failed resource, declared by the journeys that open one.

## 7. Verification

- Both classes, locally in the Chromium container, 2026-12-13: 12 journeys passed in 228 s. The audit of the ten
  files the run left, the Maven log, the test log and the servers' and browsers' archives, found no unflagged error;
  the leader change logged no error, only the servers' start-up warnings.
- The breaks of decision 5, one run: each of the nine new journeys failed on its own break, the three unbroken
  passed; the breaks were applied to the `C:\qx11` clone only and removed.
- Vitest: 472 passed and 4 skipped outside Maven, with the coverage gate; `tsc` passes. `DockerLogCaptureTest` and
  `DockerDeploymentContractTest`, which read the Docker classes' sources, passed.
- Jenkins build 99, on `5689da3`, 2026-12-14: every stage passed; Docker and `slow` 64, with this class's 11 journeys
  in 156 s and the leader change in 26 s; the audit of 943 files clean.

## 8. Correction (2026-12-14)

This list was closed saying that its goal, every change the interface can make made once through a browser journey,
was met. It was not. Two of the 25 writes the client can send were never sent by a journey: removing a server on
Raft Members, and changing a tenant's description. The journey called "every view" loaded each page the navigation
links to and checked its heading and that no read failed; it used nothing on the page. The owner found, looking at the
interface, that most of its menu items, tabs, filters and controls were never used by a browser test. The inventory
of [`task-list-ui-browser-coverage-2026-12-25.md`](../../docs-design/task-list-ui-browser-coverage-2026-12-25.md)
originally counted 150 items. These journeys checked 47 and left 86 unused. The inventory records the follow-up.
