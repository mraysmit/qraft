# Task List: Interface Browser Coverage

**Date:** 2026-12-14
**Status:** In progress. At the owner's word of 2026-12-14, "yes proceed", to the inventory proposed after their
finding that most of the interface's menu items were never used by a browser test.
**Last updated:** 2026-12-24. Steps 1 to 5 passed on builds 100 and 101. Build 102 reproduced the session renewal
defect in step 6. All four new journeys passed on build 103 after the fix in section 8. Step 7 passed on build
105. Build 106 passed six of seven new journeys in steps 8 and 9. The Events download failed the console
check. All tests passed on build 107, but an unflagged error in the loopback relay blocks acceptance.
Steps 8 to 13 await a clean run. The inventory counts only verified coverage.
**Standards:** [`PROJECT_STANDARDS.md`](../docs/PROJECT_STANDARDS.md)
**Follows:** [`task-list-ui-browser-journeys-2026-12-14.md`](../docs/archive/task-list-ui-browser-journeys-2026-12-14.md)

## 1. Goal

Every menu item, tab, filter, control and change the administrative interface offers is used by a browser journey
against a real cluster, and what it shows or does is checked against the API. Where an item cannot be reached on a
real cluster, this list says why and which test covers it instead.

## 2. Why

On 2026-12-13 the previous list was closed with the claim "every change the interface can make is made once by a
browser journey", and the handover said "every view opens". The owner looked at the interface and found that most of
its menu items were never used. The inventory below, built from the source of every view on 2026-12-14, shows the
owner was right:

- Of the 25 writes the client can send, 2 were never sent by a journey: `removeServer` (Raft Members) and
  `updateTenant` (a tenant's description).
- "Every view opens" meant that each of the 16 primary links, and 5 detail pages, loaded by address with a heading
  and no failed read. Nothing on those pages was read or used.
- Of the 150 items in section 5, 47 were checked by a journey; 86 were not used at all.
- No journey used the consistency selector, resuming live updates, the token menu's details or "Change token", any
  filter on any page, any tab of a service page but Changes, the Watches page, the Events page's filters or export,
  the Audit page's filters, the Explain page, or any link from one page to another except the five "Open …" links a
  committed create offers.

At the start of this list, 477 Vitest tests exercised the interface in jsdom. The fake API used the same assumptions
as the interface, so those tests could miss a request that the real server interpreted differently.

## 3. The references

- **Consul's UI** runs its acceptance tests in headless Chrome against mocked API answers
  (`@hashicorp/consul-api-double`), from memory and not read again for this list. Its tests walk every route and
  filter, but against the double, not a server: the same split as the Vitest tests here.
- **hashicorp/raft** has no interface. Its membership tests remove a server only after the cluster has a leader, and
  check the configuration the leader then holds: the model for the removal journey.

## 4. Decisions

Taken under the working rule "where options remain, take the recommended one, say so, and record it as reversible".

1. **"Checked" means the journey uses the item and asserts what it shows or did, against the API where the item
   reads or writes.** A page loaded only to see its heading is "opened", not checked. Not reversible: it is the
   measure this list exists for.
2. **The removal journey goes in `DockerAdminUiFailoverBrowserTest`,** after its leader change: the stopped leader
   is the server an operator removes, as `operator raft remove-peer` is used in Consul. The class already has its
   own cluster and declares the peer-unreachable errors. Reversible.
3. **The items that need a cluster without access control** (section 5.12) are used by one journey on the cluster
   with a client, `startIsolatedThreeNodeClusterWithClient`, which also gives the Health Checks and Nodes pages a real
   client's checks and node. Its servers (`docker/config/three-node-acceptance/`) have no ACLs, the default
   `development` profile, which shows the banner, and an operator token, which the removal asks for without access
   control. A class of its own, `DockerAdminUiOpenBrowserTest`. Reversible.
4. **Only server2 of the test ACL cluster keeps an audit file.** Step 9 sets `server.audit.path` to
   `/app/data/audit.jsonl` in `docker/config/three-node-acl/server2.json`. Server1 still shows its journal.
   `DockerAclTest` and `DockerAdminUiFailoverBrowserTest` also use this configuration. Neither reads the Audit
   answer. The file uses the server's existing data volume. Reversible.
5. **Lose a single response body in Chromium.** After a successful response arrives for the chosen path,
   cancel its stream before the interface can read it. Restore the native reader first. This lets the server
   commit the real change and the test check its state independently. It needs no DevTools connection.
   This covers loss at the browser, leaving network failures before headers to other tests. Reversible.
6. **Use browser loopback for Export and Copy.** On build 106 Chromium reported the download from plain
   HTTP on the Compose network as insecure. Copy also needs a secure context. The same socat image that
   Testcontainers uses for Compose forwards the browser's `127.0.0.1:18080` to server1. It shares the browser
   container's network namespace and publishes no port. Headed Chrome already uses loopback. The browser's
   security settings, console checks and server's content security policy are unchanged. Reversible.
7. **Exercise the retryable refusal after the removal in the failover test.** With two voters left, either
   needs the other to commit. Disconnecting the leader until the follower forgets it gives a definite refusal.
   The browser stays on the follower and the network is restored before resubmission. Reversible.
8. **Check the exceptional status alerts where the server reports each condition.** The leader that removes
   itself knows its removal committed. A removed follower may never learn it. Use the last change in the
   isolated failover cluster for that alert. For fencing, open the failed follower in the existing corruption
   test in `DockerDurableRestartTest` and compare the warning with its recovery diagnosis. Reversible.

## 5. Inventory

Each item is marked **Checked** (decision 1), **Opened** (its page loaded by address, its heading seen), **Used**
(clicked as a step, its own effect not asserted), or **None**. The journeys are named by their screenshot names:
`arriving-service`, `every-view`, `key-changes`, `stale-change`, `folder-deletion`, `tokens-and-policies`, `restricted-operator`,
`service-changes`, `sessions-and-locks`, `tenancy-changes`, `scope`, `leader-change`, since step 3
`server-removal`, since step 4 `services` and `nodes-and-checks`, and since step 5 `key-navigation`, `key-refusals` and
`lock-refusals`. Step 6 adds `session-creation`, `sessions-pages`, `session-renewal` and `locks`. Step 7 adds
`watch-key`, `watch-prefix`, `watch-service`, `watch-sessions` and `watch-events`.

### 5.1 Every page

| # | Item | Status | By |
|---|------|--------|----|
| 1 | Primary navigation: 16 links in Discover, Coordinate, Operate, Govern, Access | Opened (each by its address). Clicked Events, Key/Value, Raft Members, Nodes and Clients, Health Checks, Sessions, Locks and Watches | `every-view`, `arriving-service`, `restricted-operator`, `scope`, `server-removal`, `nodes-and-checks`, `key-navigation`, `sessions-pages`, `locks`, `watch-key` |
| 2 | Navigation groups a restricted token sees | Checked | `restricted-operator` |
| 3 | Scope selector: Tenant | Checked | `scope` |
| 4 | Scope selector: Namespace | Checked | `scope` |
| 5 | "The scopes are listed with operator:read." | None | |
| 6 | Consistency selector: Default, Consistent, Stale | None | |
| 7 | Pause live updates | Checked | `restricted-operator` |
| 8 | Resume live updates | None | |
| 9 | Token menu button, its text | Checked | `restricted-operator` |
| 10 | Token details: accessor ID, description, policies, roles, identities, expiry, expiry warning | None | |
| 11 | Change token | None | |
| 12 | Sign out | Checked | `restricted-operator` |
| 13 | Management token banner | None | |
| 14 | No-access-control banner | None (ACL cluster) | |
| 15 | Status strip: answering node, role, leader, term, readiness, quorum, failure tolerance, lag, profile, access control | Leader and quorum checked; the rest none | `leader-change`, `server-removal` |
| 16 | Status strip alerts: Servers unreachable, Not ready, No leader, Storage fenced, Removed | Servers unreachable checked; the rest none | `server-removal` |
| 17 | Status strip for a token without operator:read | None | |
| 18 | Sign-in: secret and Sign in | Checked | every journey |
| 19 | Sign-in: unknown secret refused | Checked | `restricted-operator` |
| 20 | Sign-in: session ended, with the reason | Checked | `restricted-operator` |
| 21 | Sign-in: empty secret | None | |
| 22 | Token check failed: Try again | None | |
| 23 | A read that failed: its panel | Checked (a key outside the token's prefix) | `restricted-operator` |
| 24 | A read that failed: Read again | None | |
| 25 | Unknown address: "No such view" and its Services link | None | |
| 26 | A page an operator token lacks: "Your token may not read …" | Checked (Cluster Overview) | `restricted-operator` |

### 5.2 Every change (the `Mutation` panel)

| # | Item | Status | By |
|---|------|--------|----|
| 27 | The action button, committed outcome with its index | Committed outcome checked, exact index awaiting verification | `outcome-audit` |
| 28 | Cancel on a review | Checked | `server-removal` |
| 29 | Close on an outcome | Used | `tokens-and-policies` |
| 30 | "Audit events of this request" link | None | |
| 31 | "Audit records of this request" link | None | |
| 32 | A refusal: conflict | Checked (stale) | `stale-change` |
| 33 | A refusal: validation, permission, not found, integrity, retryable | None | |
| 34 | Unknown outcome: Read the current state, Submit again | None | |

### 5.3 Services

| # | Item | Status | By |
|---|------|--------|----|
| 35 | Services list: a service's link | Checked | `arriving-service`, `services` |
| 36 | Services list columns: health, instances, by health, tags, scope, location, last change; order by health | Checked | `services` |
| 37 | Service page: Services link | Checked | `services` |
| 38 | Tab Overview | Checked | `services` |
| 39 | Tab Instances | Checked | `services` |
| 40 | Tab Health Checks | Checked | `services` |
| 41 | Tab Metadata | Checked | `services` |
| 42 | Tab Events | Checked | `services` |
| 43 | Tab Changes: register with node, ID, address, port, tags, metadata | Checked | `service-changes` |
| 44 | Tab Changes: the Enabled box on register or update | Checked (on register) | `service-changes` |
| 45 | Tab Changes: update | Checked (port) | `service-changes` |
| 46 | Tab Changes: disable | Checked | `service-changes` |
| 47 | Tab Changes: enable | Checked | `service-changes` |
| 48 | Tab Changes: deregister | Checked | `service-changes` |
| 49 | Tab Changes: form Cancel; the form's problems (no node, port, metadata) | Checked, and the problem of no instance ID | `service-changes` |
| 50 | Tab Access: explain for the service | Checked (allowed and denied) | `services` |

### 5.4 Nodes and Clients, Health Checks

| # | Item | Status | By |
|---|------|--------|----|
| 51 | Nodes: Servers table | Names, addresses, roles, votes and reachability checked; match index, lag and last contact none | `nodes-and-checks` |
| 52 | Nodes: Clients table, its counts of services and failing checks | Checked | `nodes-and-checks` |
| 53 | Nodes: explain for a node | Checked (allowed and denied) | `nodes-and-checks` |
| 54 | Health Checks: the checks and their counts | Checked | `nodes-and-checks` |
| 55 | Health Checks: status filter (All, Critical, Warning, Maintenance, Unknown, Passing) | Checked (Unknown lists none: a check never observed is not listed) | `nodes-and-checks` |
| 56 | Health Checks: text filter | Checked | `nodes-and-checks` |
| 57 | Health Checks: a service's link | Checked | `nodes-and-checks` |

### 5.5 Key/Value

| # | Item | Status | By |
|---|------|--------|----|
| 58 | Folder: the keys table, a folder's link, a key's link | Checked, and a key another writer adds arriving | `key-navigation` |
| 59 | Breadcrumbs | Checked | `key-navigation` |
| 60 | Create a key | Checked | `key-changes`, `scope`, `leader-change` |
| 61 | Create a key: Cancel; a name ending in /; flags not a number | Checked, and an empty name | `key-refusals` |
| 62 | Create a key: "Open …" link | Checked | `key-changes` |
| 63 | Create a key that exists: refused as exists | Checked | `key-refusals` |
| 64 | Delete this folder, its count | Checked | `folder-deletion` |
| 65 | Key: value, size, flags, indexes, session | Checked (text and JSON values) | `key-navigation`, `restricted-operator` |
| 66 | Key: Edit and Save | Checked | `key-changes` |
| 67 | Key: Edit with flags changed | Checked, on a key a session holds | `key-navigation` |
| 68 | Key: "changed after you opened it", stale refusal, difference | Checked | `stale-change` |
| 69 | Key: Delete | Checked | `key-changes` |
| 70 | Key: no change offered without key:write | Checked | `restricted-operator` |
| 71 | Key: Recent events | Checked | `key-navigation` |
| 72 | Key: Acquire with a session | Checked | `sessions-and-locks` |
| 73 | Key: "Create a session first" link | Checked | `lock-refusals` |
| 74 | Key: an acquisition refused, and why | Checked (another holder, and the lock delay) | `lock-refusals` |
| 75 | Key: Release | Checked | `sessions-and-locks` |

### 5.6 Sessions and Locks

| # | Item | Status | By |
|---|------|--------|----|
| 76 | Create a session: node, name, TTL | Checked | `sessions-and-locks` |
| 77 | Create a session: lock delay, behaviour Delete | Checked | `session-creation` |
| 78 | Create a session: problems (no node, TTL, lock delay); Cancel | Checked | `session-creation` |
| 79 | "Open the session" link | Checked | `sessions-and-locks` |
| 80 | Sessions: node filter | Checked | `sessions-pages` |
| 81 | Sessions: table columns, a session's link | Checked | `sessions-pages` |
| 82 | Session page: its fields, time left | Checked | `sessions-pages`, `session-renewal` |
| 83 | Session page: Renew | Checked | `sessions-and-locks` |
| 84 | Session page: Destroy, its review naming the held key | Checked | `sessions-and-locks` |
| 85 | Session page: Held keys table and its key link | Checked | `sessions-pages` |
| 86 | Session page: All sessions link; Recent events; why it ended | Checked | `sessions-pages` |
| 87 | Locks: Held keys table, its key and session links | Checked | `every-view`, `locks` |
| 88 | Locks: Lock delays table | Checked | `every-view`, `locks` |
| 89 | Locks: Recent invalidations | Checked | `every-view`, `locks` |

### 5.7 Watches

| # | Item | Status | By |
|---|------|--------|----|
| 90 | Watch: a key | Checked | `watch-key` |
| 91 | Watch: the keys under a prefix | Checked | `watch-prefix` |
| 92 | Watch: a service's health | Checked | `watch-service` |
| 93 | Watch: the sessions | Checked | `watch-sessions` |
| 94 | Watch: the event stream | Checked | `watch-events` |
| 95 | Watch: missing key and service names, the log and the saved address | Checked | `watch-key`, `watch-prefix`, `watch-service`, `watch-sessions`, `watch-events` |

### 5.8 Operate

| # | Item | Status | By |
|---|------|--------|----|
| 96 | Cluster Overview: servers, quorum, services, client nodes, storage | Opened | `every-view` |
| 97 | Cluster Overview: Raft Members, Storage & Snapshots, All events links; recent events | None | |
| 98 | Raft Members: the table, the quorum | Checked (a server's reachability; its row gone once removed) | `server-removal` |
| 99 | Raft Members: Remove a server, its review | Checked | `server-removal` |
| 100 | Storage & Snapshots: its fields | Opened | `every-view` |
| 101 | Events: following, a new event shown | Checked | `arriving-service` |
| 102 | Events: Category | None | |
| 103 | Events: Least severity | None | |
| 104 | Events: tenant, namespace, term, correlation ID, least committed index | None | |
| 105 | Events: Export the events shown | None | |
| 106 | Configuration: settings, the file and time | Opened | `every-view` |
| 107 | Configuration: source filter, setting filter, Raft Members link | None | |

### 5.9 Govern

| # | Item | Status | By |
|---|------|--------|----|
| 108 | Tenants: Create a tenant | Checked | `tenancy-changes` |
| 109 | Tenants: the table, its counts, a tenant's link | None | |
| 110 | Create: a name that breaks the rule; Cancel | None | |
| 111 | Tenant page: Create a namespace | Checked | `tenancy-changes` |
| 112 | Tenant page: Edit the description (`updateTenant`) | Checked | `tenancy-changes` |
| 113 | Tenant page: Delete this tenant | Checked | `tenancy-changes` |
| 114 | Tenant page: All tenants link, Namespaces table, Recent events | None | |
| 115 | Namespaces: the table | Opened | `every-view` |
| 116 | Namespace page: Edit the description | Checked | `tenancy-changes` |
| 117 | Namespace page: Delete this namespace, its review | Checked | `tenancy-changes` |
| 118 | Namespace page: Tenant link, Services and Held keys tables, Recent events | None | |
| 119 | Audit: the journal shown without an audit file | Opened | `every-view` |
| 120 | Audit: the filters and Apply; the Result choice | None | |
| 121 | Audit: the records table, a request's link, Older and Newest records | None (no audit file) | |

### 5.10 Access

| # | Item | Status | By |
|---|------|--------|----|
| 122 | Access status page: profile, ACLs, management tokens, anonymous token, writers, expiring soon | Opened | `every-view` |
| 123 | Access pages links: Status, Tokens, Policies, Explain | None | |
| 124 | Tokens: Create token with description, a policy, a TTL | Checked | `tokens-and-policies` |
| 125 | Tokens: node and service identities | None | |
| 126 | Tokens: the secret shown once | Checked | `tokens-and-policies` |
| 127 | Tokens: Copy | None | |
| 128 | Tokens: the Policy, Identity and Expiring soon filters | None | |
| 129 | Tokens: the table and a token's link | None | |
| 130 | Token page: its fields and links to policies, nodes, services | None | |
| 131 | Token page: Edit | Checked (description) | `tokens-and-policies` |
| 132 | Token page: Edit its policies | None | |
| 133 | Token page: Replace (clone), then delete | Checked | `tokens-and-policies` |
| 134 | Token page: the Delete button and its review | None | |
| 135 | Token page: explain | Checked | `tokens-and-policies` |
| 136 | Token page: a deleted token said to be gone | Checked | `tokens-and-policies` |
| 137 | Policies: Create policy | Checked | `tokens-and-policies` |
| 138 | Policies: the table, linked counts, a policy's link | None | |
| 139 | Policy form: rules that are not JSON; rules the server refuses | None | |
| 140 | Policy page: Edit | Checked (description) | `tokens-and-policies` |
| 141 | Policy page: rules table, linked tokens and their links | None | |
| 142 | Policy page: Delete | Checked | `tokens-and-policies` |
| 143 | Policy page: explain | None | |
| 144 | Explain page | None | |

### 5.11 Leader change

| # | Item | Status | By |
|---|------|--------|----|
| 145 | A follower's interface shows the new leader and writes through it | Checked | `leader-change` |

### 5.12 Without access control

| # | Item | Status | By |
|---|------|--------|----|
| 146 | The no-access-control banner, "No access control" as the token, the Access page's warning | None | |
| 147 | Tokens, policies and explain pages: "This server has no access control" | None | |
| 148 | A change's warning that anyone can change the cluster | None | |
| 149 | Remove a server: the operator token asked for that request | None | |
| 150 | A service's Changes: the note that a client registers its instance again | None | |

**Totals** counted from the inventory tables above

| When | Checked | Partly checked | Opened or used | None |
|------|---------|----------------|----------------|------|
| Before this list (2026-12-14) | 47 | 2 (items 15, 65) | 15 | 86 |
| After step 3 | 51 | 3 (items 15, 16, 65) | 14 | 82 |
| After step 4 | 68 | 4 (items 15, 16, 51, 65) | 11 | 67 |
| After step 5 | 77 | 3 (items 15, 16, 51) | 11 | 59 |
| After step 6 | 87 | 3 (items 15, 16, 51) | 8 | 52 |
| After step 7 | 93 | 3 (items 15, 16, 51) | 8 | 46 |
| After reviewing item 27 | 92 | 4 (items 15, 16, 27, 51) | 8 | 46 |

## 6. What is not a browser item

The inventory leaves out what no operator does on a page: the address of each view, which `routing.test.tsx` covers;
layout at narrow widths, which `DockerAdminUiBrowserTest`'s window size checks once; and the schemas, which
`AdminUiDataContractTest` checks against a real server.

## 7. Steps

1. [x] The inventory of section 5, from the source of every view and the two browser classes.
2. [x] Correct the claims the inventory disproves: the archived browser-journeys list, `PROJECT_STANDARDS.md`
   section 8.2, `docs/TESTING.md` and the handover.
3. [x] **The two writes never sent.** In `DockerAdminUiFailoverBrowserTest`, after the leader change: Raft Members
   on the new leader shows the old one unreachable and the strip names it; Remove is reviewed (voters 3 → 2, quorum
   2 of 3 → 2 of 2), cancelled, reviewed again and committed; the leader's configuration then lacks it. In
   `DockerAdminUiBrowserTest`: a tenant's description edited (items 99, 16, 28, 112).
4. [x] **Services and nodes.** Every tab of a service page read against the catalog; an instance enabled; the
   Enabled box; the form's problems and Cancel; the service's Access tab; the Services list's columns and order; the
   Health Checks filters and link; the Nodes tables and a node's explanation (items 35 to 57).
5. [x] **Key/Value navigation.** Folders, breadcrumbs, links, a key's fields and flags, its events, the create
   problems and Cancel, a create refused as exists, "Create a session first", an acquisition refused (items 58 to 75).
6. [x] **Sessions and locks.** Lock delay and behaviour, the node filter, the links, a session's fields and held keys,
   renewals from the page and a client, why the session ended, and the Locks page's three tables (items 76 to 89).
7. [x] **Watches.** Each of the five targets started, a change made through the API, and its delivery logged
   (items 90 to 95). Verified on build 105.
8. [ ] **Operate.** Cluster Overview, Raft Members and Storage read against the API, a server's match index,
   lag and last contact with them (item 51); their links; the Events filters and export; the Configuration filters
   (items 96 to 107). All four passed on 107. Its loopback relay reported an error.
9. [ ] **Govern.** The tenants and namespaces tables and links, the scope pages' tables and events, the name rule,
   and the Audit page's filters, records and paging (items 108 to 121). Decision 4 settled. Three journeys
   passed on builds 106 and 107. Awaiting a clean build with step 8.
10. [ ] **Access.** The status page against `/v1/internal/ui/acl/status`, the Access links, identities, Copy, the token filters,
    the token and policy pages' fields and links, the Delete button, a policy's linked tokens, the refusals of
    section 5.2, and the Explain page (items 122 to 144, 33). Five tests and one further failover journey
    passed on 107. Awaiting a clean audit.
11. [ ] **Every page.** The consistency selector, Resume, the token details and Change token, Read again once a
    refusal is lifted, No such view, the strip against `/raft/status` and the members read, the empty secret, the
    banners, a restricted token's strip and scope text, the audit links of an outcome (items 1 to 31).
    The journeys passed on 107. The exact index check for item 27 awaits Jenkins. Step 13 covers the
    banner on a server without access control.
12. [ ] **Unknown outcome,** after decision 5 (item 34). Both passed on 107, awaiting a clean audit.
13. [ ] **Without access control** (`DockerAdminUiOpenBrowserTest`, decision 3, items 14 and 146 to 150).
    Passed on 107, awaiting a clean audit.
14. [ ] Each new journey shown able to fail on a break of its own, all in one run; reverted.
15. [ ] The browser classes run on Jenkins once the owner has pushed, the logs audited; the inventory's statuses
    updated; `docs/TESTING.md` and the handover updated.

## 8. Record

- **Step 3** (2026-12-14). `server-removal` in `DockerAdminUiFailoverBrowserTest`, after the leader change, on the
  new leader's interface: the strip names the stopped server unreachable and gives the quorum as 2 of 3 voters
  reachable; Raft Members marks it unreachable; the review says voters 3 → 2, quorum 2 of 3 → 2 of 2, failure tolerance
  after 0, and that it is unreachable; Cancel leaves the configuration's three servers; Remove commits, and the
  configuration then holds the other two, the strip 2 of 2 voters, and the page neither its row nor the alert.
  `tenancy-changes` in `DockerAdminUiBrowserTest` now edits the tenant's description, its review saying the change,
  and reads it back from `/v1/tenants`. Both classes passed locally, 1 and 11 tests, with their logs audited clean.
  With the removal sent by the server's address and the tenant's description saved unchanged, in `C:\qx11` alone,
  each journey failed on its own break: "Not found: No configured server is server1:9080", and "expected: <a tenant,
  changed> but was: <a tenant>"; the breaks were then removed.
- **A race the break run found.** With the removal broken, the failover class also failed its log audit: six errors
  "Failed to send InstallSnapshot chunk 1/1 to server1", the first DEADLINE_EXCEEDED, the rest UNAVAILABLE. The new
  leader compacts its log and sends the stopped server a snapshot within seconds of its election; in the passing run
  the transfer began at 10:37:30.4 and the removal came at 10:37:38.4, 2 s before the chunk's 10 s deadline, and ended
  it. A clean log depended on that timing. The errors are caused by the test stopping the leader, as the
  peer-unreachable errors it declares are, so the class now declares `RAFT_SNAPSHOT_CHUNK_UNANSWERED` and
  `RAFT_SNAPSHOT_TRANSFER_INTERRUPTED`; each of the six lines matches exactly one of them, and their patterns are
  unchanged. `RAFT_SNAPSHOT_CHUNK_UNANSWERED`'s Javadoc said a stopped peer refuses the connection instead; it now
  also names the chunk sent on the connection a just-stopped container left without a reset, which this run showed.
  Production was checked for the same race: a removed server's transfer is forgotten when the configuration changes
  (`RaftNode.trackNewPeers`), so its later failure is not current and is not logged; one to a stopped server is
  retried after a backoff, as `RaftNodeSnapshotRetryBackoffTest` covers; the ERROR level of that failure is
  unchanged. `DockerLogCaptureTest` and `DockerDeploymentContractTest` passed, 78 tests, their log clean; the failover
  class passed again after the declaration, its audit clean.
- **Step 4** (2026-12-23), three journeys in `DockerAdminUiBrowserTest`. `services` registers a service in each health,
  named so that the order of names is the reverse of the order of health, and checks every cell of their rows in the
  Services list, and the rows' order; opens the critical one by its link, leaves by the page's own Services link and
  opens it again; and compares every tab with the catalog: two instances, one of them disabled, their check, tags,
  metadata, indexes and events. `nodes-and-checks` does the same for the Servers and Clients tables and for Health Checks: its counts, its
  order, each status, and the text filter by service, instance, node, check and output, alone and with a status, to a
  service opened by its link. Both ask the explanation about a token that may only read the service, or the node:
  allowed to read, denied to write, each by the rule and policy named. `service-changes` now also checks what the form
  says is wrong with each field, that Cancel changes nothing, an instance registered disabled, and enabled.
  Two notes on the inventory: Health Checks' Unknown filter can only be empty, since a check never observed is not
  listed; and a server's match index, lag and last contact move between two reads, so item 51 is partly checked and
  step 8 has the rest.
- **What a cell shows is read in one script** (`AdminUiBrowserFixture.texts`), only where it is visible, and compared
  with the API until the two agree (`reads`): the page follows the cluster, so both may move while it catches up. A tab
  opened before stays on the page with `aria-hidden`, so a tab is read through `OPEN_TAB`.
- **A change to an instance starts from the page's last read.** Update, Enable and Disable send the whole instance as
  the page held it when the button was pressed. A journey that pressed the next button at once could therefore undo the
  change before it, so `service-changes` waits until the page's applied index has reached that change (`reached`) and
  then checks that disabling keeps the new port. The same holds for an operator: a change another writer makes while a
  review is open is overwritten when the review is submitted, and the review does not say so. This was read from
  `ServiceChanges.tsx`, not shown by a test. A key's edit is guarded against it by a compare-and-set;
  `/v1/catalog/register` has none. Nothing was changed; whether to guard it is the owner's decision.
- **Step 4's runs,** from `C:\qx11`. The three journeys passed. With one fault each in the interface there, the Services
  list sorted by name alone, the text filter without a check's output, and the Enabled box not sent, each failed on its
  own: the list in the order of names, "No check matches the filters." for a check's output, and a review without
  "Enabled: no". The faults were then removed, the jar packaged again, and both browser classes run whole: 13 and 1
  tests, no failures, errors or skips, in 260 s and 61 s. The audit of the run's 15 files was clean: the 12 flagged
  errors are the failover class's `RAFT_PEER_UNREACHABLE`, and the other lines with the word are Surefire's zero counts
  and the Selenium image's INFO list of its failure events.
- **Step 5** (2026-12-23), three journeys in `DockerAdminUiBrowserTest`. `key-navigation` walks from the navigation down
  three folders to a key by the links, back up by the breadcrumbs, and compares each folder's rows, their order, its
  breadcrumbs and its address with the API; a key another writer adds appears in the open folder. On a key's page it
  compares the value, its size in bytes, the flags, the three indexes and the session, before and after a session
  acquires it; the flags are then changed alone, the value and the lock stay, and the events of all this are compared
  with the journal. A JSON value is shown laid out, with its size as stored. `key-refusals` checks what the create form
  says of an empty name, a name ending in / and flags that are no number, that Cancel writes nothing, and
  that a create over a key that exists is refused, with its index and the difference, and leaves the key alone.
  `lock-refusals` follows "Create a session first" to the Sessions page, and has an acquisition refused twice: while
  another session holds the key, which the page names, and within the lock delay that session left, whose end it gives.
- **Left to the Vitest tests on these pages:** a value that is not UTF-8 text, shown in base64 and not edited; flags
  above the browser's safe integers; and a value over the server's limit. The inventory has no item for them.
- **Step 5's runs,** from `C:\qx11`. The three journeys passed. With one fault each in the interface there, a save
  sending the flags the entry had, a refused create taken for a commit, and the refusal looking for another key's lock
  delay, each failed on its own: "expected: <7> but was: <42>", "Committed and applied" where the refusal was due, and
  "Neither is the case now: it may be acquired." The faults were then removed, the jar packaged again, and
  `DockerAdminUiBrowserTest` run whole: 16 tests, no failures, errors or skips, in 322 s, and the audit of the
  run's 9 files clean, with no error, flagged or not. The failover class was not run again: nothing it uses had
  changed since step 4's run.
- **Steps 1 to 5 on Jenkins** (2026-12-23). Build 100, on `c3e46e9`, steps 1 to 3: 2,258 tests, `DockerAdminUiBrowserTest`
  11 in 140 s. Build 101, on `8208081`, steps 4 and 5: default 2,156 and Vitest 477, end-to-end 38, Docker and `slow` 69;
  `DockerAdminUiBrowserTest` 16 in 199 s and the failover class 1 in 32 s. Neither had a failure, error or skip, and both
  audits, of 960 and 957 files, were clean: every error carries its flag, and the five kinds of line left with the word
  are protoc's advice, a Vitest test's name, the Selenium image's list of its failure events, and Loki's
  `errors=false`, twice. The browser class's own servers logged no error, flagged or not.
- **Step 6** (2026-12-23). Build 102 ran four new journeys in `DockerAdminUiBrowserTest`. `session-creation` checks
  what the form says of a missing node, a TTL and a lock delay out of range or unreadable, that Cancel creates nothing
  from the form or from its review, and that a session created with its own lock delay and the behaviour that deletes
  its keys does so. `sessions-pages` reads the Sessions table on a follower, which cannot tell when sessions lapse, and
  on the leader, whose countdown it compares with the deadline the leader keeps; the node filter; a session's fields,
  held keys in two scopes and events; and the three ways a session ends. `locks` compares the Locks page's three tables
  with the API while keys are held, freed and released, and follows their links. `session-renewal` is on its own, for
  the next item.
- **Build 102 on `ac5ce97`.** Of the 20 journeys, only `session-renewal` failed. The leader recorded the page's
  renewal at 12:39:14 UTC and the client's at 12:39:20 UTC. The page still showed "Not renewed since this leader was
  elected" after the respective 5 s and 15 s limits. A renewal resets the leader's timer without moving the applied
  index. With no other writes a blocking read could wait 30 s and then pause 5 s between answers. The default suite
  (2,156), Vitest (477), coverage gates and end-to-end suite (38) passed. Docker and slow tests had one failure in
  73. The audit of 958 files found no other failure.
- **Renewal fix in `93d1db1`.** The detail page reads again immediately after a successful Renew.
  Both the Sessions list and detail page limit each blocking wait to 5 s. The existing 5 s pause after an
  unchanged index remains. This keeps Consul's leader-local timer semantics. Consul's UI shows no remaining lifetime
  and hashicorp/raft has no UI. Other views keep their existing waits. Three Vitest cases check the new deadline
  after Renew and the two pages' handling of a client renewal at the same index.
- **[Build 103](http://192.168.137.32:8080/job/Qraft/103/) on `93d1db1`, 2026-12-24.** All 2,156 default tests,
  480 Vitest tests, 38 end-to-end tests and 73 Docker and slow tests passed with no skips. The coverage gates
  passed. All 20 browser journeys passed in 280.4 s, including `session-creation` (12.6 s), `sessions-pages`
  (27.9 s), `session-renewal` (10.2 s) and `locks` (12.3 s). The failover test passed in 31.4 s. Both renewal
  times and deadlines matched the leader within the limits that failed on build 102. The audit of 960 files
  was clean. Step 6 brings the checked count to 87. Step 14 still needs deliberate faults for the other three
  new journeys.
- **[Build 104](http://192.168.137.32:8080/job/Qraft/104/) on `17edcdb`, 2026-12-24.** The documentation update
  after step 6 passed all coverage gates and the same test counts as build 103, with no failures, errors or skips.
  The audit of 962 files found no unflagged error or stack trace. The build predates the five Watches tests.
- **Step 7, Watches (2026-12-24).** Five independent journeys enter through the Watches link.
  Each starts its target on the page and checks the address, form, start row and log order. The four indexed
  watches compare deliveries with the response body and `X-Qraft-Index` from the server serving the page. The
  event stream uses that server's own journal. The distinction follows the
  [Watches design](../docs/archive/task-list-admin-ui-sessions-locks-watches-2026-11-17.md), decision 10.
  Consul also uses blocking queries for watches. HashiCorp's Raft library has no tab or watch log to test.
  - `watch-key` (90, 95) rejects a missing key name and reloads the saved address. A sibling write separates the
    store index from the watched key's modification index. A subsequent write changes the byte length. The log
    must keep the value private.
  - `watch-prefix` (91, 95) checks the addition of a nested key and removal of a direct child, waiting for each
    delivery before making the next change.
  - `watch-service` (92, 95) rejects a blank service name, trims a supplied name and checks the health counts
    after a critical observation and the registration of a second instance.
  - `watch-sessions` (93, 95) checks the count and IDs on creation and destruction. An unrelated commit can
    advance the applied index. Each change must cover its journal entry and stay within a subsequent API read.
  - `watch-events` (94, 95) checks the initial count between two journal reads because each read is itself
    audited. It checks that a key write and deletion appear once each, newest first, with their committed indexes.
- **[Build 105](http://192.168.137.32:8080/job/Qraft/105/) on `e58d2be`, 2026-12-24.** The 2,156 default
  tests, 480 Vitest tests, 38 end-to-end tests and 78 Docker and slow tests passed, with no skips. All coverage
  gates passed. All 25 journeys passed in 313.1 s, including `watch-key` (7.4 s), `watch-prefix` (5.8 s),
  `watch-service` (7.5 s), `watch-sessions` (6.0 s) and `watch-events` (4.9 s). The audit of 960 files
  found no unflagged error or stack trace. The verified count is 93. The seven journeys below came later.
- **Step 8, Operate (2026-12-24).** Four journeys in `DockerAdminUiBrowserTest`.
  - `cluster-overview` (51, 96 to 98, 100) checks the leader's summary, ten most recent system events or
    fewer, links, both membership tables, quorum and storage fields. It writes enough entries to exercise
    a real snapshot. As in hashicorp/raft, peer progress belongs to the leader. Pausing live updates lets
    each newly opened page read once. The test keeps the responses the page reads for the times, indexes,
    queue depth and system events that can change before a second request.
  - `follower-progress` (51, 98) checks both tables on another server and the explanation naming the leader.
  - `events-filter` (102 to 105) narrows a mix of commits and audit requests by category, severity, scope,
    term, least committed index and correlation ID. It checks the name and JSON of the file offered for
    download against two commits in newest-first order.
  - `configuration` (106, 107) compares the startup file, time and every setting with the server, combines the
    source and name filters, clears them and follows the Raft Members link.
- **Step 9, Govern (2026-12-24).** Three journeys in the same class.
  - `tenancy-pages` (109, 110, 114, 115, 118) checks both creation forms, their name rule and Cancel. It
    totals a tenant's namespaces, follows links in both directions and checks services, held keys and recent
    events in a scope containing both a free and a held key.
  - `audit-journal` (119) checks the warning about retention and a request arriving live on server1.
  - `audit-file` (120, 121) uses the per-server audit file of decision 4, as in Consul's file sink. The
    filter names a fresh scope so the audit reads themselves cannot displace a record. The 101 allowed
    requests fill one page and leave one record at the byte offset the server returns. The journey checks
    Older and Newest, all filters, the exclusive time boundary and a denied request's link to its event.
    The failed result filter expects an empty page. No server fault is injected.
- **[Build 106](http://192.168.137.32:8080/job/Qraft/106/) on `28ae594`, 2026-12-24.** The 2,156 default
  tests, 480 Vitest tests, 38 end-to-end tests and coverage gates passed. Of 85 Docker and slow tests, 84
  passed and `events-filter` failed. The filters, JSON and filename matched. The console check then caught
  Chromium's severe warning about a download from `blob:http://server1:8080` over an insecure connection.
  The other 31 browser tests passed, including all three Govern journeys. The separate failover test passed.
  The audit of 958 files traced all unflagged errors and stack traces to this one failure. Decision 6 changes
  how Chromium reaches the page. The download and console assertions still apply. The count stays at 93
  pending a clean run.
- **Step 10, Access (2026-12-24), run on build 107.** Five journeys in `DockerAdminUiBrowserTest` and one
  more in the existing failover test. The [Access design](../docs/archive/task-list-admin-ui-access-mutations-2026-11-15.md)
  compares Consul's identities and policy rules. HashiCorp's Raft library has no ACL pages. Its quorum rule
  determines when the last journey can commit.
  - `access-status` (122, 123, 144) compares the settings, management and anonymous tokens, permanent writer
    and expiring identities with the status read. It follows all four Access links and checks the server's
    explanations for the same service write in two namespaces.
  - `token-identities` (125, 127 to 130, 132, 134) creates a token with node and scoped service identities,
    signs in with the copied secret, checks the table and all three filters, and follows its node, service and
    policy links. Changing policies preserves the identities and expiry. The direct Delete review names the
    affected clients. Both the accessor and the secret stop working.
  - `policy-links` (138, 141, 143) counts direct links from the tokens, checks exact, prefix and single rules
    against the saved document, asks for a scoped decision, and opens a linked token.
  - `policy-refusals` (33, 139) distinguishes malformed JSON and a non-object from a rule the server rejects
    and a policy another writer deleted during review.
  - `access-guards` (33) checks that a temporary writer cannot revoke the last permanent writer and that a
    reviewed policy is refused after the reviewing token loses its write grant.
  - `retry-change` (33) checks that the refused policy is absent before and after the partition heals.
    After Submit again, each voter must hold one policy with the requested rule.
- **Step 11, shared controls (2026-12-24), run on build 107.** The [consistency decisions](../docs/archive/task-list-consistency-2026-11-08.md)
  compare Consul's defaults with Qraft's. The leader confirms a consistent read with a quorum, as in
  HashiCorp Raft's `VerifyLeader`. Qraft answers default and stale reads locally.
  - `every-view` (1, 13, 25) clicks all 16 links, checks their addresses, headings and management banner,
    then returns to Services from an unknown address. The direct address checks remain.
  - `read-consistency` (6 to 8) changes a paused key through the API before each selection on the leader.
    It compares the value and read mode, checks the saved path, resumes and follows another write.
  - `change-token` (10, 11, 13, 22) checks the banner, changes to an expiring token with a policy, role
    and both identities, loses one authorization answer, uses Try again and checks the menu against self.
    `restricted-operator` (5, 17, 21, 24) checks the scope and status messages, the empty secret and a
    refused key read that succeeds through Read again after a policy change while polling is paused.
  - `cluster-overview` and `follower-progress` (15) compare the strip with status, readiness, membership and
    ACL status. `retry-change` (16) resumes polling to see the lost leader and readiness warnings, then
    checks they clear. `removed-status` and `fenced-status` (16) cover the other two alerts under decision 8.
  - `outcome-audit` (30, 31) follows both links on server2. The event for a key create and the audit record
    for an edit must match the request IDs read independently from the response headers.
- **Step 12, unknown outcomes (2026-12-24), run on build 107.** `unknown-key` (34) reads the committed key
  before submitting again. The second conditional create must conflict and leave the first index and value
  intact. `unknown-token` finds the one created token by description and opens it by accessor ID. There is
  no second submission and no secret on the page.
- **Step 13, without access control (2026-12-24), run on build 107.** `open-cluster` (14, 146 to 150) uses
  the development cluster with its real client. It checks the Access messages, client version and checks,
  and the warnings when disabling the client's service. It cancels that change. It cancels a server removal,
  checks the operator token field is empty when reopened, submits the removal and verifies the two voters.
- **[Build 107](http://192.168.137.32:8080/job/Qraft/107/) on `16eeb41`, 2026-12-24.** All 2,156 default,
  480 frontend, 38 end-to-end and 96 Docker and slow tests passed, including 42 main browser tests, the
  open and failover clusters and the fenced follower. The coverage gates passed. The audit of 968 files
  found one unflagged error at line 48 of `DockerAdminUiBrowserTest/browser-loopback.log`. At 14:07:51 UTC,
  during Events teardown, socat child 11 read EOF on the browser socket (fd 6), tried to write 522 bytes
  to it and exited with status 1 after a broken pipe. Its native `E` level escaped the Docker log audit.
  - The relay now uses [socat's `-t0` option](https://manpages.debian.org/bookworm/socat/socat.1.en.html)
    to end the transfer at EOF. The export test pauses before opening Events, so changing category and leaving
    the page no longer cancel live streams through the relay. `arriving-service` checks live Events directly.
    The clipboard test uses loopback only through sign-in with the copied secret.
  - The Docker log audit now treats socat's `E` and `F` as errors. Its regression test includes the failed
    write from this run. The changes await Jenkins.
  - **Item 27 corrected.** The earlier browser assertion checked the start of the outcome message. The
    exact index was checked in Vitest alone. `outcome-audit` now creates through a follower to obtain
    `X-Qraft-Index`, compares the complete message with that header and checks the key's modification
    index against it. The audit event comes from that follower and the edit's file record from server2.
