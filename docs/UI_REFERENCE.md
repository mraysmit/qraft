# Qraft interface reference

New to Qraft? [Start with the illustrated beginner guide](USER_INTERFACE.md).

> **Critical instance but no critical checks?** Select **Discover → Health Checks →
> All**, search for the instance ID and look for **Expired** under **Result**.
> [Read the expiry example](#when-a-passing-check-expires) and
> [check what callers can discover](#which-lookups-still-include-this-instance).

In the example below, `checkout` is critical.
Can you tell from this screen whether both of its instances are down?

![Services shows checkout with two instances, one critical and one passing. Three other services are passing.](ui/services.png)

Read across the **checkout** row. **Health** reports the worst result. **Instances** says there are
two registrations. **By health** says **1 critical, 1 passing**. One instance needs attention. The
[service walkthrough](#trace-a-failing-service) shows how to find it and check whether the node is at fault.

These are real screens from a three-server training cluster running Qraft build 158. The services,
addresses and check results are examples. Your server names, times, indexes and permissions will differ.

## Choose a task

| Task | Start in Qraft | What you will find |
|---|---|---|
| [Open the interface](#open-the-interface) | Server address | Sign-in, scope and live updates |
| [Trace a failing service](#trace-a-failing-service) | Discover → Services | Which instance failed and what its check reported |
| [Change one instance](#change-a-service-instance) | Services → Changes | How to review a change and preserve a colleague's edit |
| [Practice with a disposable key](#practice-with-a-disposable-key) | Coordinate → Key/Value | A two-tab exercise with a watch and a conditional save |
| [Investigate a lock](#investigate-a-lock) | Coordinate → Locks | Who holds a key and when it can be acquired |
| [Check cluster health](#check-cluster-health) | Operate → Cluster Overview | Whether the voters can commit changes |
| [Trace a request](#trace-a-request) | Operate → Events or Govern → Audit | Which server answered and what happened |
| [Inspect tenants and namespaces](#inspect-tenants-and-namespaces) | Govern → Tenants | Where services and keys belong |
| [Check a permission](#check-access-and-manage-tokens) | Access → Explain | Which rule decided a request |
| [Resolve an uncertain save](#when-a-change-gets-an-unexpected-answer) | Outcome panel | How to check for a change before trying again |

## Open the interface

Open the address of a Qraft **server** in your browser. For the [local example](../README.md#run),
use [http://127.0.0.1:8080/ui/](http://127.0.0.1:8080/ui/). On a shared deployment, use the
HTTPS address supplied by your operator. The interface normally opens on **Services**.

![Sign in with the single password box above the Sign in button.](ui/sign-in.png)

- If you see **Sign in**, enter your **token secret** in the password box and select **Sign in**. The accessor ID identifies
  a token for lookups. Only the secret signs you in. Keep it out of URLs, screenshots and support tickets.
- The token menu shows the accessor ID, policies, identities and expiry. **Change token** returns you to
  sign-in. **Sign out** forgets the secret in this tab. The tab normally remembers it across reloads.
  If the browser blocks tab storage, reloading requires another sign-in.
- **No access control** means anyone who can reach the server can read and change it. Use an isolated
  environment for practice. If you see a management-token warning, switch to a scoped token for routine work.

If the page is missing, check that you used the server's HTTP port. A client can also listen on port
8080. Ask the operator to check [`server.ui.enabled` and `server.ui.path`](CONFIGURATION.md#212-serverui).

### Choose the right data

On the [opening screen](#qraft-interface-reference) three adjacent selectors all show a form
of the word “default”. Read them from left to right.

1. Select **Tenant**, then **Namespace**. Choosing a tenant resets the namespace to `default`.
   Without a selection, both are `default`. Services, checks and keys use this scope.
2. The third selector is **Consistency**. For routine browsing, leave it at **Default**. For a critical verification,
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
means the interface read the data afresh. After a failed read, **Services**, **Health Checks**
and the **Clients** table in **Nodes and Clients** hide their rows. Other views can retain
previous data. Check the error and retry before interpreting empty tables or old results.

**Missing a page?** The header shows **Operate** and **Govern** with `operator:read`, and **Access**
with `acl:read` when access control is enabled. Write actions depend on the resource and scope.
A filtered list may omit items your token cannot read.

## Trace a failing service

**Discover → Services** · Read-only walkthrough

Start on the [Services screen](#qraft-interface-reference). If your own list is empty,
check the scope and token first. The local single-server example starts without any registered
applications. You can follow the screenshots below without creating anything.

### 1. Identify the endpoint

Choose **checkout**. The **Overview** tab summarizes the service. Select **Instances** to see
the two registrations side by side.

![Instances lists checkout-a on shop-11 and checkout-b on shop-12. The second instance is critical.](ui/instances.png)

Write down the **instance ID**, **node** and **address** for the critical row. Here they are
`checkout-b`, `shop-12` and `10.24.0.12:8081`. Both instances are enabled. **Enabled** tells you
the registration is switched on. **Health** tells you what the checks say. **Healthy** under
**Node status** refers to the Qraft client's heartbeat. **Last change** on **Services**
tracks registration changes. Health can change without advancing that index.

### 2. Read the failing check

Stay on the service and choose **Health Checks**. Find the row for `checkout-b` and read
across to **Output**. Compare it with `checkout-a`.

![The required ready check returns HTTP 503 on checkout-b and HTTP 200 on checkout-a.](ui/service-checks.png)

- A failed or expired **Required** check makes the instance **Critical**. An **Optional**
  failure or expiry alone makes it **Warning**. A warning result also counts as a warning.
  **Maintenance** takes precedence on that instance.
- **Observed** is when the check ran. **Accepted** is when Qraft accepted the result.
- **Renew by** gives the deadline for a fresh result. **Expired** means that deadline passed.
  Check the process reporting the result before treating an old response as current.

Here the failing check received HTTP `503`. The endpoint answered, but reported it was
unavailable. The response alone cannot explain why.

### When a passing check expires

Suppose `checkout-a` reported `200` at 14:13:46 UTC and then its client stopped reporting.
After Qraft marks the required check expired, **Instances** shows **Critical**.
**Health Checks** still shows **Passing** for the last report and **Expired** alongside
the missed 14:43:46 UTC deadline.

In build 158, **Discover → Health Checks** uses the reported status for both totals and
filters. This check still counts as passing. Select **All**, search for `checkout-a`
and read **Result**. **Critical** hides it. Check **Last heartbeat** under **Nodes and
Clients**, then confirm a fresh observation and the instance's current health.
See the [health and node states](USER_INTERFACE.md#what-do-the-other-states-mean).

### 3. Test the node hypothesis

In the top navigation, open **Discover → Health Checks**. This is the list across services.
Choose **All** and type `shop-12` in the search box beside **Passing**. Keep passing checks
visible for comparison.

![Filtering all checks by shop-12 shows a critical checkout instance and a passing inventory instance on the same node.](ui/checks.png)

**What would you investigate next?** The `inventory-a` check on the same node returned `200`.
Start with the readiness endpoint and application logs for `checkout-b`. A general node outage
is less likely. If every service on the node were failing, open **Nodes and Clients** and compare
the node's status and **Last heartbeat** with those of its peers.

Under **Clients**, the nodes themselves span scopes. The counts for services and failing checks
use your selected tenant and namespace. The service's **Metadata** and **Events** tabs can help
you spot differences between instances and recent registration changes.

> **Example incident note**
>
> In `default/default`, the required `ready` check on `checkout-b` at `10.24.0.12:8081` returned
> HTTP 503. On `shop-12`, inventory passed. On `shop-11`, checkout passed.
> Check the checkout application on `shop-12` before changing the registration.

### Which lookups still include this instance?

| Lookup | Eligibility of a visible registration |
|---|---|
| `/v1/catalog/service/{name}` or `/v1/health/service/{name}` | All registrations, including **Critical** and **Maintenance**. |
| `/v1/health/service/{name}?passing` | **Passing** only. **Unreachable** excludes the node. A missing node record or **Registering** status alone doesn't. |
| Qraft DNS | **Passing**, **Unknown** and, by default, **Warning**. The `onlyPassing` setting excludes **Warning** but keeps **Unknown**. **Unreachable** nodes are excluded. |

None of these lookups filters on **Enabled**. For planned work, use the owning client's
[service maintenance route](HTTP_API.md#53-services-checks-and-maintenance). Verify
**Maintenance** on the instance and check fresh lookups. Cached results and existing
connections can still deliver traffic. Confirm with the application's request logs.

## Change a service instance

You need `service:write` for the selected service and scope. First establish who maintains the
registration. A Qraft client periodically registers its own services again. For a lasting change
to a client-managed instance, update the client's
[service definition](CONFIGURATION.md#34-catalogservices-and-their-checks).

### Preview a port change without saving

Suppose a deployment plan says that `checkout-b` will move to port `8082`. The HTTP 503 in
the walkthrough alone gives you no reason to change ports. Use this example to practice reviewing
the proposed change, then cancel it.

1. Open **Services → checkout → Changes**. Find `checkout-b` on `shop-12` and select
   **Update checkout-b**. The node and instance ID are fixed for an update.
2. Replace only **Port** with `8082`. Keep the address, tags, metadata and **Enabled** unchanged.

![Instance form with shop-12 and checkout-b fixed, and the proposed port set to 8082.](ui/edit-instance.png)

3. Select **Review**. Check the service, ID, node and scope. In this example the only difference
   should be **Port 8081 → 8082**. If another line appears, check why before proceeding.

![Update checkout-b review shows one change, from port 8081 to 8082, above Save and Cancel.](ui/review-instance.png)

4. Choose **Cancel**. Go back to **Instances** and confirm the address still ends in `:8081`.

For an authorized change, choose **Save** at step 4 instead. After **Committed and applied**,
check the new endpoint under **Instances**. Look for a fresh result under **Health Checks**.
A successful registration alone does not establish that the application responds.

### Other actions on the Changes tab

**Register an instance** adds an instance of the selected service on an existing catalog node.
Choose the node and a new instance ID, enter the address and port, then select **Review → Register**.
If the ID is already taken, use **Choose another instance ID** after checking the existing registration.
**Disable** clears the enabled flag and keeps the registration. It does **not** take the
address out of [service lookups or DNS](#which-lookups-still-include-this-instance).
**Enable** sets the flag again. **Deregister** removes the registration.
If the row has no modification index, the interface cannot safely offer these edits.

### Another operator saved first

If you see `service_conflict`, select **Review again**. This reads the original instance again
without submitting a change. Suppose you changed the port while a colleague changed the address.
The next review keeps the colleague's address and proposes your port. If both of you edited the
port, compare the latest port with your proposed one before deciding whether to save.

When editing, separate tags with commas, such as `blue, canary`. Enter metadata as pairs
such as `zone=east, build=42`. Tags and metadata are each reviewed as a whole field. Check for a colleague's additions before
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

**Two tabs · About five minutes · A test namespace with permission to read and write keys**

You will create a text value in tab A, watch it in tab B, then change it and verify what each
tab reports. Use a unique key. In the examples, replace `alex` with your own identifier in both tabs.
If you only have read access, follow the screenshots without submitting anything.

### 1. Create the key in tab A

Open **Coordinate → Key/Value** at the top of the list and select **Create a key**.

| Control | Enter | Check before you continue |
|---|---|---|
| **Name** | `practice/alex/colour` | Inside a folder, type only the part after the prefix shown above the form. |
| Large text box above **Flags** | `blue` | Type four letters with no quotes or trailing newline. |
| **Flags** | `0` | Leave this at its initial value for the exercise. |

Select **Review**. Verify the full key name and scope, then **Create**. If the key exists,
pick another name. Follow **Open practice/alex/colour** and note **Modified at index**.
The example starts at 29. Your number will differ.

![The key page shows blue, 4 bytes, flags 0, modification index 29 and no holding session.](ui/key.png)

**Which number matters?** The page's **Applied index** describes how far the answering server
has progressed. **Modified at index** belongs to this specific key. Another write can advance
the server without changing this key.

### 2. Start the watch in tab B

Open the interface in a second tab and sign in if prompted. Match the server, tenant and
namespace in tab A. Open **Coordinate → Watches**. Choose **A key**, enter the full name
`practice/alex/colour` and select **Start watching**. Wait for **Delivered** and **4 bytes**.
Keep tab B on **Watches** with live updates on. Navigating away in tab B loses the
watch and its log. A hidden tab suspends live reads and may skip intermediate versions
when it resumes. Keep both windows visible side by side to follow each step.

### 3. Make one change in tab A

On the key page, select **Edit**. Replace `blue` with `green` in the large text box above
**Flags**. Choose **Review**.

![The review expects key version 29, changes the value size from four to five bytes and preserves the flags.](ui/key-review.png)

The review shows byte counts. If you are unsure what you typed, cancel and check the text.
**Expected index** must match the version you opened. Select **Save** once.

![Committed and applied, with links to audit events and audit records for this request.](ui/key-saved.png)

> **If you see both a stale warning and a success message**
>
> In build 158 the review can warn that the key changed as soon as your own save arrives.
> In this example the review still shows 29 while the key already shows `green` at 30.
> Read the outcome, close it and check the stored value. Do not submit the change again.

If a colleague changed the key while you were editing, saving the old version is refused.
Compare the current value with your draft and reopen the key. For a lost response, follow
[the uncertain save procedure](#when-a-change-gets-an-unexpected-answer).

### 4. Verify the result in both tabs

In tab B, read the watch from the bottom up. **Started** identifies the target. The first
delivery shows 4 bytes at index 29. The next shows 5 bytes at index 30.

![Watch log for practice/alex/colour with deliveries at 29 and 30, newest first.](ui/watch.png)

The watch reports size and index, so it cannot tell you which five letters were stored.
In tab A, close the outcome and check that `green` appears under the breadcrumbs.
Its **Modified at index** should
match the new delivery. An index can jump by more than one if other writes occurred.

**If the watch stays quiet**, check that you selected **A key**. A prefix watch follows
which key names were added or removed. Changing only the contents leaves the name unchanged.
Check the spelling, scope and **Resume live updates** if paused.

### 5. Clean up

In tab A, open the individual practice key. Confirm the name and version, select **Delete**,
then confirm **Delete** on the review. Verify its absence in tab B before closing the watch.

> **Delete this folder** removes every key under the prefix. The deletion can include keys
> written after you saw the count. Use the individual key's **Delete** for this exercise.

### Other values and watch targets

- **Text and JSON.** The editor accepts up to 512 KiB of UTF-8 text. JSON is formatted for
  reading. Qraft keeps the text as supplied.
- **Binary data.** The page displays base64. The editor cannot change binary values or values
  whose flags it cannot preserve exactly.
- **Other watches.** You can also watch a service's health, sessions or the answering server's
  event stream. Each tab runs one watch and keeps the newest 500 rows. Starting another replaces
  it. Leaving the page or closing the tab ends it and discards the log.

## Investigate a lock

1. Open **Coordinate → Locks** and locate the key under **Held keys**. Check **Scope** carefully.
   This view covers every tenant and namespace your token can read. The header selection does
   not narrow it.
2. Follow the session ID. Check its node, **Behaviour**, **Last renewed**, **Lapses** and all
   **Held keys**. If the time is known only to the leader, open the leader's interface.
3. If there is no holder, check **Lock delays**. A session that ended can leave a delay during
   which another session cannot acquire the key. **Recent invalidations** can help explain why.
   Processes waiting to acquire a lock are invisible to the server.

### Who holds the price refresh lock?

In this example, **Locks → Held keys** shows `locks/prices` in `default/default`.
The **Session** column gives you the holder's ID. Follow that ID, or match it in **Sessions**.

![Locks shows the session holding locks/prices and an empty Lock delays table.](ui/locks.png)

![Sessions identifies the same holder as price-refresh on shop-11. It holds one key.](ui/sessions.png)

A follower can show **Known to the leader** for **Time left**. Use the leader's
interface to check the remaining time.

The holder is `price-refresh` on `shop-11`. **Behaviour** is **Release its keys**. If this
session expires, the value stays and the lock delay is 15 seconds. The owner can also release
the key directly. Confirm with the owner before intervening.

### Work with a session

With `session:write` on the node, open **Coordinate → Sessions**. Choose **Create a session**,
select a registered node and give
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

**Operate → Cluster Overview** · Read-only walkthrough with `operator:read`

A service can be critical while the servers coordinating it are healthy. In the training cluster,
the checkout failure is still visible. To decide whether it is safe to make a change, check the
servers separately.

![Cluster Overview shows three servers, a quorum, service counts, storage and recent system events.](ui/overview.png)

### Can the servers commit a change?

Open **Raft Members** from the overview. Use the leader's interface for the replication details.
If a follower says **Known to the leader**, check which server it names. Missing progress on
the follower alone does not mean replication has stopped.

![Three reachable voters. Server3 leads, and both followers report zero lag.](ui/members.png)

| Read this | In this example | How to interpret it |
|---|---|---|
| **Vote** and **Reachability** | Three reachable voters | Two votes form a majority. If one voter becomes unreachable, two remain and no further failure can be tolerated. |
| **Role** and **Term** | `server3` leads in term 1 | The term identifies the election period. Check **Events** if the leader or term keeps changing. |
| **Match index** and **Lag** | All three at 30, lag 0 | The leader reports no outstanding gap. A gap that keeps growing across updates warrants investigation. |
| **Last contact** | Recent answers from both followers | A dash for the leader itself is expected. Compare the followers over several updates. |

### Is a snapshot behind the log a problem?

Open **Storage & Snapshots** and check which server answered. Each server has its own files.

![The snapshot covers index 26. The retained log begins at 27 and the server has applied through 30.](ui/storage.png)

Here the snapshot covers entries through 26. The retained log starts at 27, and **Last**,
**committed** and **applied** are all 30. The snapshot and log cover consecutive entries.
The difference between 26 and 30 alone is no reason to restore a backup.

To check a setting, open **Configuration** on the affected server. Enter `nodeTtlMs` in the
**Setting** search box. Select **All** so you can see the setting regardless of its source.

![Configuration identifies server.health.nodeTtlMs as explicitly configured and requiring restart.](ui/settings.png)

The training server uses `600000` milliseconds, or ten minutes. **Configured** means this value
came from that server's file. It is specific to the exercise. **Default** means Qraft supplied it.
**Redacted** hides a sensitive value. This page is read-only.

### Respond to a warning

| Banner | First action |
|---|---|
| **Servers unreachable** | On the leader, compare reachable voters with quorum and check the affected servers' last contact. |
| **Not ready** | Record the failed readiness conditions on the answering server. |
| **No leader** | Check a second server. The first may be isolated. Verify leadership before trying another write. |
| **Storage fenced** | Record the node and fence reason. The server has stopped writing to storage. Follow [failure recovery](OPERATIONS.md#failure-recovery). |
| **Removed from the cluster** | Confirm the server ID against the current membership. Follow the [membership procedure](OPERATIONS.md#membership) before rejoining any machine. |

**Remove a server** changes voting membership. Removing the leader starts an election.
An unreachable warning alone is insufficient reason to remove a server.

## Trace a request

When an outcome includes **Audit events of this request** or **Audit records of this request**,
use those links to open the matching entries. For a manual investigation, start on the server
that answered the request.

### Find the key edit from the exercise

1. In **Audit**, set **Method** to `PUT` and **Route** to `/v1/kv`. Select **Apply**.
   For the example, look for 14:14:11 UTC on `server3`. Compare the principal with the
   accessor ID in your token menu. The top row in the [audit screenshot](ui/audit.png)
   shows the training token's request, which begins `f8faa151`.
2. Copy the full **Request** value into **Request ID** to isolate the row. If you followed
   **Audit records of this request**, the interface already filled that filter.
3. Open the key in **Key/Value**. Its **Recent events** show `key.set` with `created=false`
   at committed index 30. Compare this with the watch entry at 30 and the value on the key page.

**What did each record establish?** The audit row identifies the caller, route and HTTP response.
The event identifies the key change. The current read tells you whether that value is still present.

### Choose a source

- **Operate → Events** shows that server's recent journal. Filter by **Category**, **Least severity**,
  **Correlation ID**, term or committed index. **Export the events shown** saves the filtered events
  as JSON. The journal is bounded and disappears when the server stops. Export relevant events
  before a restart.
- **Govern → Audit** shows the answering server's recent audit events if it has no audit file.
  When a file is configured, use **Request ID** or enter an accessor ID under **Principal**.
  Select **Apply**, then use **Older records** if necessary. Check the HTTP status
  alongside the decision. **Allowed** can include a request rejected by validation. It does not
  prove a write committed.

Audit recording is best effort. If the request is absent, check the answering server, filters
and [audit file configuration](OPERATIONS.md#audit-file). Verify the resource itself before retrying.

## Inspect tenants and namespaces

Open **Govern → Tenants** and select a tenant to see its namespaces. Open a namespace to see
its services, instances, key counts and held keys. **Govern → Namespaces** lists namespaces
across tenants. Check the **Tenant** column when several tenants use the same namespace name.

![The default tenant contains four services and two keys. The shop tenant has two namespaces and no services.](ui/tenants.png)

If you switch from `default/default` to `shop/test` here, the Services page becomes empty.
The training data belongs to the first tenant. Check **Tenant** and **Namespace** before
re-registering a missing service. The [namespace list](ui/namespaces.png) shows both tenants'
default namespaces.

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

![Explain allows a service read for checkout in default/default using the lab-operator policy.](ui/explain.png)

In the example, the operator requested **read** on the **service** named `checkout`.
The answer says **Allowed** and names the `lab-operator` policy. Its matching rule grants
**write**, which also permits this read. If the **Changes** tab is missing, run the same
explanation with **write** and check the exact tenant and namespace.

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
