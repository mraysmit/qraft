# Qraft administrative interface

Use the interface to find a failing service instance, inspect cluster health, or make and verify a change.
The first walkthrough only reads data. For a hands-on exercise, use a disposable key in a test namespace.

| I want to… | Start here |
|---|---|
| [Find out why a service is unhealthy](#trace-a-failing-service) | **Discover → Services** |
| [Change one registration safely](#change-a-service-instance) | **Services → service name → Changes** |
| [Check whether a save went through](#when-a-change-gets-an-unexpected-answer) | **Outcome** on the review page |
| [Practice creating, watching and editing a key](#practice-with-a-disposable-key) | **Coordinate → Key/Value** |
| [Find who holds a lock](#investigate-a-lock) | **Coordinate → Locks** |
| [Create or renew a session](#work-with-a-session) | **Coordinate → Sessions** |
| [Check the leader, quorum and storage](#check-cluster-health) | **Operate → Cluster Overview** |
| [Trace a request](#trace-a-request) | **Operate → Events** and **Govern → Audit** |
| [Check a token's permissions](#check-access-and-manage-tokens) | **Access → Explain** |
| [Inspect a tenant or namespace](#inspect-tenants-and-namespaces) | **Govern → Tenants** |

## Open the interface

Open the address of a Qraft **server** in your browser. For the [local example](../README.md#run),
use [http://127.0.0.1:8080/ui/](http://127.0.0.1:8080/ui/). On a shared deployment, use the
HTTPS address supplied by your operator. The interface normally opens on **Services**.

- If you see **Sign in**, enter your **Token secret** and select **Sign in**. The accessor ID identifies
  a token for lookups. Only the secret signs you in. Keep it out of URLs, screenshots and support tickets.
- The token menu shows the accessor ID, policies, identities and expiry. **Change token** returns you to
  sign-in. **Sign out** forgets the secret in this tab. The tab normally remembers it across reloads.
  If the browser blocks tab storage, reloading requires another sign-in.
- **No access control** means anyone who can reach the server can read and change it. Use an isolated
  environment for practice. If you see a management-token warning, switch to a scoped token for routine work.

If the page is missing, check that you used the server's HTTP port. A client can also listen on port
8080. Ask the operator to check [`server.ui.enabled` and `server.ui.path`](CONFIGURATION.md#212-serverui).

### Choose the right data

1. Select **Tenant**, then **Namespace**. Choosing a tenant resets the namespace to `default`.
   Without a selection, both are `default`. Services, checks and keys use this scope.
2. Check **Consistency**. For routine browsing, leave it at **Default**. For a critical verification,
   open the leader's interface and select **Consistent**.
3. Check **Live updates on**. Use **Pause live updates** to hold the displayed rows while you
   compare them. Other users and clients can still make changes. Select **Resume live updates**
   and check the latest answer before acting.

A bookmark keeps the page, scope and consistency. For example, `/ui/?tenant=shop&namespace=test`
opens Services for that scope. If you lack `operator:read`, the interface cannot list scopes.
Use a link to a scope you are allowed to read. A link never grants permission.

| Consistency | What the answer means |
|---|---|
| **Default** | The answering server shows what it has applied so far. A follower may be behind. |
| **Stale** | Qraft currently uses the same local state as Default. The page can also show how long ago the server heard from the leader. |
| **Consistent** | Only the leader can answer after confirming leadership and applying the required entries. A follower can return `leader_unavailable`. Reads are not forwarded. |

On pages that report **Answered by** and **Applied index**, check both when comparing results.
An index is a position in the replicated log. If the index moves backwards, **resynchronized**
means the interface read the data afresh. If a read fails, previously displayed rows may remain
visible. Check the error and retry before relying on them.

**Missing a page?** The header shows **Operate** and **Govern** with `operator:read`, and **Access**
with `acl:read` when access control is enabled. Write actions depend on the resource and scope.
A filtered list may omit items your token cannot read.

## Trace a failing service

Suppose one instance of `checkout` is failing while others still serve traffic. Substitute an
existing service in your environment. You can complete this investigation without changing anything.

1. Open **Discover → Services**. Check **Tenant / namespace** on the row. **Health** shows the
   worst instance status. **By health** tells you how many instances have each status. A critical
   summary can come from a single instance.
2. Select the service name. Under **Instances**, record the instance ID, node, address and port.
   Compare **Enabled**, **Node status** and **Health**. An enabled registration can still be unhealthy.
3. Open **Health Checks** on the service. Match the instance ID. Read the check's status, whether
   it is required, and its **Output**. Under **Result**, compare **Observed** with **Accepted**.
   **Expired** means the check missed its renewal deadline. A missing result gives you no evidence
   that the check passed.
4. Open **Discover → Nodes and Clients**. Find the same node under **Clients**. Check its last
   heartbeat and failing checks. Nodes span scopes, but their service and failing-check counts use
   the selected scope.
5. To see whether other services on the node are affected, open **Discover → Health Checks**.
   Filter by status and enter the node name. The search also matches service, instance, check
   and output text. Clear the filter to see the full visible list again.

If only one instance is affected, compare its **Metadata** and address with a healthy peer.
If several services on one node fail together, investigate that node and its heartbeat first.
Use the service's **Events** tab to look for recent registration or health changes.

## Change a service instance

You need `service:write` for the selected service and scope. First establish who maintains the
registration. A Qraft client periodically registers its own services again. For a lasting change
to a client-managed instance, update the client's
[service definition](CONFIGURATION.md#34-catalogservices-and-their-checks).

1. Open **Services**, select the service and choose **Changes**. Verify the scope, node and
   instance ID together. The node and instance ID are fixed when updating a registration.
2. Choose **Update** beside the intended instance. Change only the fields you own. Tags are
   comma-separated, such as `blue, canary`. Metadata uses pairs such as `zone=east, build=42`.
3. Select **Review**. Compare every old and new value, including **Enabled**. Choose **Cancel**
   to discard the proposal or **Save** to submit it.
4. Check the outcome. After **Committed and applied**, return to **Instances** and **Health Checks**.
   Verify the endpoint and check results separately. A successful registration does not establish
   that the application responds.

**Register an instance** adds an instance of the selected service on an existing catalog node.
Choose the node and a new instance ID, enter the address and port, then select **Review → Register**.
If the ID is already taken, use **Choose another instance ID** after checking the existing registration.
**Disable** keeps its registration, **Enable** turns it back on, and **Deregister** removes it.
If the row has no modification index, the interface cannot safely offer these edits.

### Another operator saved first

If you see `service_conflict`, select **Review again**. This reads the original instance again
without submitting a change. Suppose you changed the port while a colleague changed the address.
The next review keeps the colleague's address and proposes your port. If both of you edited the
port, compare the latest port with your proposed one before deciding whether to save.

Tags and metadata are each reviewed as a whole field. Check for a colleague's additions before
saving either. If the original instance has disappeared or been replaced, close the review and
select the intended registration again.

## When a change gets an unexpected answer

| Outcome | What to do |
|---|---|
| **Committed and applied** | Record the index if shown. Verify the resource in the same scope. |
| **Rejected by validation** | Correct the named field before submitting a new review. |
| **Conflict** | Read the latest version, compare changes and decide which edits to keep. |
| **Refused** | Check the named permission or integrity safeguard. For a permission issue, [explain the decision](#check-access-and-manage-tokens). |
| **Not applied** | The server explicitly refused this attempt. Resolve the cause, then use **Submit again** if offered. |
| **Outcome unknown** | The change may already have taken effect. Reconcile the result before considering another submission. |

For **Outcome unknown**, keep the panel open. Select **Read the current state** when offered.
Otherwise inspect the resource from the leader in a separate tab. Match the scope, identity and
intended values. Follow the [request links](#trace-a-request) if available. If the change is already
present, close the review. If you still cannot tell, keep the request details for investigation.
**Never repeat a token or session creation just because the reply was lost.**

## Practice with a disposable key

Use a test namespace where you can read and write keys at the top level. This exercise makes
three changes. It creates one key, edits it, then deletes it. Use a unique name and keep the
value free of credentials.

1. **Create.** In **Coordinate → Key/Value**, start at the top of the key list. Select **Create a key**.
   Enter `practice/alex/colour` in **Name**, substituting your own unique identifier for `alex`.
   Enter `blue` in **New value** and leave **Flags** at `0`. Select **Review**, check the full key
   and scope, then **Create**. If the key already exists, choose a different name.
2. **Inspect.** Follow **Open** and the key name. Check that **Value** is `blue` and note
   **Modified at index**. The slashes in the name create the folder view. When creating a key
   inside a folder, type only the part after the displayed prefix.
3. **Watch.** Keep the key open. In a second tab, sign in if prompted and check the same scope.
   Open **Coordinate → Watches**, choose **A key**, enter the full key name and select
   **Start watching**. Wait for the first answer.
4. **Edit.** In the first tab, choose **Edit**, change **New value** to `green`, then select
   **Review → Save**. Check that the modification index advanced. In the second tab, look for
   **Delivered** and a newer index. The watch reports changes without displaying the value.
5. **Clean up.** Reopen the individual key and check its name. Select **Delete**, verify the
   expected index, then confirm **Delete**. Verify that the key disappears and the watch reports
   its absence. Close the watch tab.

**Avoid Delete this folder for cleanup.** It removes every key under the prefix, including keys
that arrive between the count and the deletion. Individual edits and deletes check the modification
index. If another writer changed the key, compare the current value with your draft and reopen the
key before editing again.

JSON is formatted for reading. Qraft keeps the text as supplied. Binary values appear in base64
and cannot be edited here. The editor limits values to 512 KiB of UTF-8 text and blocks edits
when it cannot preserve the flags exactly.

**Watches** can also follow a prefix, a service, sessions or the answering server's event stream.
A prefix watch tracks key names. Use a single-key watch to follow changes to a value. A tab runs
one watch at a time and keeps the latest 500 rows, newest first. Starting another watch replaces it.
The server keeps no watch registration after the tab closes.

## Investigate a lock

1. Open **Coordinate → Locks** and locate the key under **Held keys**. Check **Scope** carefully.
   This view covers every tenant and namespace your token can read. The header selection does
   not narrow it.
2. Follow the session ID. Check its node, **Behaviour**, **Last renewed**, **Lapses** and all
   **Held keys**. If the time is known only to the leader, open the leader's interface.
3. If there is no holder, check **Lock delays**. A session that ended can leave a delay during
   which another session cannot acquire the key. **Recent invalidations** can help explain why.
   Processes waiting to acquire a lock are invisible to the server.

### Work with a session

In **Coordinate → Sessions**, choose **Create a session**, select a registered node and give
the session a recognizable name. Review these settings before choosing **Review → Create**.

| Setting | Effect |
|---|---|
| **TTL** | A duration from `10s` to `24h`. The session lapses unless renewed within twice its TTL. The interface never renews it automatically. Use **Renew** on the session page. |
| **No TTL** | Leave TTL empty. The session can still end if its node fails or leaves, or someone destroys it. |
| **Behaviour** | **Release its keys** keeps their values when the session ends. **Delete its keys** removes them. |
| **Lock delay** | A duration from `0s` to `60s` that delays reacquisition after the session ends. |

**Acquire and Release write the displayed value back to the key.** A newer value can be
overwritten. Use a dedicated lock key and coordinate with other writers before proceeding.

- To take a free key, open it in **Key/Value**, choose **Acquire**, select the session, then
  **Review → Acquire**. Confirm the holder under **Locks**.
- To free an individual key, use **Release** on the key page and verify the holding session.
  A normal release starts no lock delay. It requires `key:write` and `session:write` on the holder's node.
- Before choosing **Destroy** on a session, inspect **all** its held keys and the configured
  behaviour. Ending the session can delete data across several scopes.

## Check cluster health

With `operator:read`, check the strip under the navigation bar. **Answering node** identifies
the server you reached. **Leader** identifies the server currently responsible for coordinating
writes. **Term** identifies the election term. **Readiness** applies to the answering node.

| Question | Where to look |
|---|---|
| Can the cluster make progress? | **Operate → Cluster Overview** shows servers, quorum and recent system events. A voting majority is needed to commit changes. Three voters require two. |
| Is a replica falling behind? | On the leader, open **Raft Members**. Compare **Reachability**, **Lag** and **Last contact** across several updates. **Known to the leader** on a follower means the detail is unavailable there. |
| Is storage keeping up? | **Storage & Snapshots** shows the answering server's size, snapshot index and age, log, transition queue, fencing and last snapshot failure. Compare the affected server with its peers. |
| Where did a setting come from? | In **Configuration**, search by setting name. Filter **Configured** or **Default**. **Redacted** means the value is hidden. This read-only page shows settings loaded at startup. File changes require a restart. |

**No leader** means the answering node knows of no leader. Check another server before concluding
the whole cluster is unavailable. For **Not ready**, read the failed conditions. For **Storage fenced**,
record the node and reason, then follow [failure recovery](OPERATIONS.md#failure-recovery).

**Remove a server** changes cluster membership. Removing a leader starts an election.
Before considering removal, check the server ID, voter count and remaining quorum against the
[membership procedure](OPERATIONS.md#membership). An unreachable warning alone is insufficient
reason to remove a server.

## Trace a request

When an outcome includes **Audit events of this request** or **Audit records of this request**,
use those links to open the matching entries. For a manual investigation, start on the server
that answered the request.

- **Operate → Events** shows that server's recent journal. Filter by **Category**, **Least severity**,
  **Correlation ID**, term or committed index. **Export the events shown** saves the filtered events
  as JSON. The journal is bounded and disappears when the server stops. Export relevant events
  before a restart.
- **Govern → Audit** shows the answering server's recent audit events if it has no audit file.
  When a file is configured, enter the **Request ID** or
  **Accessor ID**, select **Apply**, then use **Older records** if necessary. Check the HTTP status
  alongside the decision. **Allowed** can include a request rejected by validation. It does not
  prove a write committed.

Audit recording is best effort. If the request is absent, check the answering server, filters
and [audit file configuration](OPERATIONS.md#audit-file). Verify the resource itself before retrying.

## Inspect tenants and namespaces

Open **Govern → Tenants** and select a tenant to see its namespaces. Open a namespace to see
its services, instances, key counts and held keys. **Govern → Namespaces** lists namespaces
across tenants. Check the **Tenant** column when several tenants use the same namespace name.

With `operator:write`, **Create a tenant** also creates its default namespace. To add an empty
namespace, open the tenant and choose **Create a namespace**. Use **Edit the description** to
change the description without affecting the resources in that scope.

Deleting a scope removes its services and keys, including held keys. The sessions can survive.
Review the affected resources and holders first. The default tenant is protected. A default
namespace can be deleted only with its tenant.

## Check access and manage tokens

Start with **Access → Status** to review transport, management tokens, anonymous access, expiry
warnings and who can change access control. Use **Explain** to investigate a refusal before
changing a policy.

1. In **Access → Tokens**, narrow the list by **Policy** or **Identity**. Check the description
   and copy the accessor ID. The signed-in token's menu also shows its accessor ID.
2. Open **Access → Explain**. Enter the **Accessor ID**, select the **Resource**, and supply the
   resource name when requested. For a service or key, enter the exact tenant and namespace.
3. Choose **read** or **write** and select **Explain**. Compare the result with the attempted
   operation. For example, being allowed to read `practice/alex/colour` does not establish permission
   to write it.

### Issue or replace a token

These changes require `acl:write`. Keep an independent administrative sign-in available before
changing the permissions of the token you are using.

1. Under **Policies**, inspect the rules and linked tokens of an existing policy. An edit affects
   everyone who depends on it. If a new policy is needed, choose **Create policy**, supply a
   name and **Rules (JSON)**, then review the resource, match, access and scope before creating it.
2. Under **Tokens**, choose **Create token**. Use a distinct description, select the required
   policies or identities and set **Time to live**. Leaving it blank creates a token without expiry.
3. Choose **Review → Create**. Copy **New secret** directly to approved secret storage before
   closing the panel. It cannot be displayed again. Check the new accessor with **Explain**.
4. To rotate an existing token, open it and choose **Replace → Clone**. The clone gets a new secret
   and retains the original expiry. Move consumers to the clone and verify they work before
   deleting the original. If the original is your current token, change tokens first.

For a support handoff, record the time and time zone, answering server, scope, resource name,
request ID, observed status and relevant index. Remove secrets and sensitive values from any
attachments. See the [operations guide](OPERATIONS.md) for recovery procedures and the
[HTTP API reference](HTTP_API.md) for response codes.
