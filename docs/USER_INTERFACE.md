# Getting started with Qraft

**Qraft helps programs find each other and agree on who should do a job.** Its web interface
shows you the information they share through Qraft. You can answer questions like
"Where is the stock system running?", "Did it answer its last check?" and "Which worker
holds the right to update prices right now?"

Imagine you look after an online shop. A colleague says, "We're moving inventory to a new
computer this afternoon. Can you check that checkout will be able to find it?" This guide
walks you through that conversation, including what you can tell your colleague with
confidence and what still needs checking.

**About this tutorial.** For first-time users of the web interface. Allow about
30 minutes for the full shop story. The examples use Qraft build 158 and were
reviewed on 2 January 2027. This is a guided selection of screens. For individual
tasks, go straight to the [interface reference](UI_REFERENCE.md).

> **Investigating an incident?** Open the affected service under **Discover →
> Services** and select **Instances**. Record the instance ID and node. On **Discover →
> Health Checks**, choose **All** and search for the ID. Read **Result** even
> if **Status** says **Passing**. The **Critical** filter can hide an
> [expired check](#why-can-a-passing-check-be-expired).
> Then [check which callers can still find the instance](#is-traffic-still-going-there).

**Your first visit** starts with [why the shop needs Qraft](#what-problem-does-qraft-solve).
You'll [open the interface](#open-qraft), [find a service](#find-a-service),
[locate its address](#find-the-address), [read its health check](#check-whether-it-responds)
and [follow it to a new computer](#see-what-happens-when-inventory-moves).

**After that**, choose a question that interests you. [Why is checkout red?](#investigate-a-failing-checkout)
[Did our setting change?](#read-a-shared-setting-and-follow-a-change)
[Who has the price list?](#find-out-who-is-updating-prices)
[Can I trust the directory?](#check-the-directory-itself)

## What problem does Qraft solve?

You choose a pair of shoes, select size 8 and click **Buy**. The shop needs to find out
whether there's a pair left before it takes your money.

Behind that one button are several programs. **Checkout** takes your order. **Inventory**
keeps track of stock. **Payments** handles the money. Each program provides a particular
service to the others, so people often call the programs themselves **services**.

Suppose checkout has the address of the inventory computer written in its settings. That
works until someone replaces the computer. The new one has a different address. Inventory
can be running perfectly on it while checkout keeps sending questions to the old one.
How many other programs have a copy of that old address? How would you find them all?

Qraft gives them a shared directory. The shop gives the stock service a name, `inventory`,
and keeps its current addresses in the directory under that name. Here's how checkout
could use it to handle your order.

1. **Checkout asks Qraft**, "Where can I reach `inventory`?"
2. **Qraft answers**, "There's a copy at `10.24.0.12:8090` that passed its check."
3. **Checkout asks inventory directly**, "Do we have a pair in size 8?"

That first exchange is called **service discovery**. Checkout then contacts inventory
directly to ask about the shoes. This distinction matters when
something goes wrong. You can look in Qraft to see whether checkout has somewhere to send
its question. Only the stock system can tell you whether there are shoes on the shelf.

### Where do you fit in?

When you open Qraft in a browser, you're looking at the directory the programs use.
You can inspect the information a program would look up, follow a change and investigate
a failure. Nobody needs to keep the browser open to make the shop work.

We'll follow inventory through its move first. Then we'll investigate a checkout problem
and use the same shop to explore **coordination**, where several programs use Qraft to
share a setting or take turns doing a job. All the examples use existing records.
You can follow every step using just the pictures.

## Open Qraft

### Choose how to follow along

**If you're here to learn**, start with the pictures below. They show a training shop.
Read the question above each picture, find the answer on the screen and compare it
with the explanation underneath. In the browser edition of this guide you can select
a picture to enlarge it and press **Esc** to return to the text.

**If your team already uses Qraft**, open the HTTPS link they gave you. Find out the name
of one service you expect to see and which environment it belongs to. A test environment
and a live shop can both have a service called `inventory`. Knowing which one you intend
to look at is as important as knowing its name.

**If you've started the [local example](../README.md#run)**, open
[http://127.0.0.1:8080/ui/](http://127.0.0.1:8080/ui/). The address `127.0.0.1` means
"this computer". Opening that link on a colleague's laptop would look for Qraft on
their laptop. The `8080` selects the port the example server listens on, and `/ui/`
asks for the web interface.

**Want an example you can inspect locally?** The server above starts with an empty
directory. For a populated example, use the [Docker demo](../docker/README.md)
instead. With Docker running, open PowerShell in the repository's `docker` directory
and run `.\start.ps1 cluster`. It builds the example if needed and starts one server
and one client. Use the printed server address with `/ui/` appended. Check that the
default port 8080 is free before starting it.

Look for **web** in `default/default`. Its node is `client-example` and its port is
`8000`. The demo registers the service without a check, so **Unknown** is expected.
Use this row to practise finding an address, then use the shop pictures for the check
and the move.

If the browser can't connect, check where Qraft is running and whether you have the
server's web address. If you reach a server but the page is missing, check the path
with the person who runs it. Teams can change the path or turn the interface off.
You can carry on here while you sort out access.

### Sign in if prompted

![Sign in has a single box for the token secret and a Sign in button below it.](ui/sign-in.png)

1. Find the **secret** of the token supplied to you. Treat it like a password.
   The token name helps people recognise it. The **accessor ID** lets someone look it up.
   Neither of those will sign you in.
2. Paste the secret into the box and select **Sign in**. Keep it out of links, screenshots
   and messages. You won't need to paste it again to change pages.
3. Look at **Token** at the top right. In the first example it reads **Shop reader**.
   Your token determines which pages, records and actions you can see. Open the menu
   to check its identity and expiry if you're unsure which one you're using.

The tab normally remembers the secret across a reload. If your browser blocks tab
storage, it may ask you to sign in again. **Change token** lets you switch to another
token. If you see a management-token warning, use a token with just the permissions
you need for browsing.

**Already looking at Services?** Continue from there. If the header says **No access control**, anyone who can reach this server can make changes. For the exercises below
you'll only open pages, follow links and narrow down lists. Leave buttons such as
**Edit**, **Delete** and **Acquire** alone.

## Find a service

Choose **Discover → Services**. The arrow means "find the group called Discover, then
choose Services inside it". If you arrived through a link to a specific record, this is
also an easy way to get back to familiar ground.

Look for the **Services** heading and read the line immediately below it. Which part
of the shop's directory is open? Now look down the **Service** column. How many
different services can you see?

![Services shows one inventory row in the default tenant and namespace. The blue service name opens its details.](ui/first-services.png)

### Check where you are

The directory is called the **catalog**. Qraft can keep several groups of records
separate in the same system. Think of a **tenant** as the main folder and a **namespace**
as a folder inside it. Together they describe the **scope** of the list you're reading.

The three controls at the top of the picture all say some form of "default". Here's
how to tell them apart, reading from left to right.

| Control | Question it answers | Example |
|---|---|---|
| **Tenant** | Whose group of records am I looking in? | `default` |
| **Namespace** | Which subdivision of that group? | `default` |
| **Consistency** | How does the server decide which version of the records to show? | **Default** uses what this server has applied so far. |

If your team says "look in `shop/test`", select `shop` first and `test` second.
Changing the tenant resets the namespace to `default`, so check the line below the
heading again. Leave the third control at **Default** for this exercise. If you can't
list tenants, a colleague can send you a link to the right scope. You'll still need
permission to read it.

### Read the row as a sentence

Start with **Service**, **Instances** and **By health**. In the picture you can read
them together as "Inventory has one registered copy, and one copy is passing its checks."

Each copy of a service is an **instance**. A shop might run two copies of the same
program on two computers so that it can serve more customers. Qraft groups the copies
under one service name. If the shop adds another copy of inventory, look for the count
to change on this row. You'll see that happen later.

The other columns give you context.

- **Health** gives a quick summary. When copies disagree, read **By health** to see
  how many are affected. We'll work through a mixed result later.
- **Tags** are short labels supplied with the registration. The shop chose `stock`
  to help people recognise what inventory does.
- **Tenant / namespace** confirms the scope of this entry. **Datacenter / region**
  gives the location labels supplied for it, here `dc1 / east`.
- **Last change** says **Changed at index 7**. Think of an index as a numbered place
  in Qraft's record of changes. The line above the table says **Applied index 9**.
  The server has processed changes through 9. The latest registration change among
  the listed instances was at 7. **Health changes leave this number alone.** A row
  can turn **Critical** while still saying 7. Use the check times to investigate when.

### What if the list is empty?

![An empty catalog says that no service is registered in the default tenant and namespace.](ui/empty.png)

A new installation can look exactly like this. Starting Qraft gives you the directory.
Someone still has to supply a service's name and address. Adding that entry is called
**registration**. Qraft doesn't scan your computer and add every program it finds.

In a typical installation the work is split between two modes of Qraft.

- On the computer running inventory, Qraft in **client mode** registers the service
  and reports the results of checks. You'll hear people call this a Qraft client.
- Qraft in **server mode** keeps the records, answers lookups and serves the web
  interface. Several servers can work together to keep copies of the same directory.

This explains how an empty directory can be perfectly healthy. If you're using the
local example, follow the shop pictures from here. If you expected records, first
check the tenant and namespace. Next, compare your token's access with the service
you expected. Finally, ask the service owner whether the instance has registered.
If a read fails, **Services**, **Health Checks** and the **Clients** list under
**Nodes and Clients** hide the affected rows. An error banner with no rows is different from the empty catalog
pictured above. Retry the read before concluding that a registration disappeared.

## Find the address

Select the blue **inventory** link in the **Service** column. If you're following along
on another system, pick a familiar service. The heading now names the service you're
inspecting. The row of tabs just below the heading belongs to that one service.

![The inventory Overview shows one instance, one enabled, and a Passing health summary.](ui/first-overview.png)

The **Overview** is a useful place to pause. Imagine a colleague told you there should
be two copies ready for the move. Here **Instances** says **1, 1 enabled**. You'd already
have a reason to call them before they retired the old computer. Even though the health
summary is green, there's only one copy in this view.

### Match a name to a computer

Choose **Instances** next to **Overview**. Follow the row from left to right. Which
part of that row would checkout need to make a connection?

![The Instances tab pairs inventory-a with address 10.24.0.12:8090 and node shop-12.](ui/first-instance.png)

| What you found | How to use it |
|---|---|
| `inventory` in the heading | The **service name**. This is what checkout asks Qraft to find. |
| `inventory-a` in **Instance** | The **instance ID**. Use it to follow this particular copy from tab to tab. |
| `10.24.0.12:8090` in **Address** | The **endpoint**. This is where a program can try to connect. |
| `shop-12` in **Node** | The computer that hosts the copy. Use this name to find other services running alongside it. |
| `server2` in **Answered by** | The Qraft server that supplied this page's data. It's the computer answering your directory lookup. |

The endpoint has two parts. The **IP address** `10.24.0.12` gets a request to the
computer. The **port** `8090` directs it to the right program there. Think of a building
with several offices. Getting to the street address is only half the trip. You still
need the office number. Later you'll see two programs sharing one IP address and
listening on different ports.

You don't need to open the endpoint in your browser. It belongs to the training shop's
network, and a service may speak a protocol your browser can't use. Keep the Qraft page
open. The next tab will tell you what happened when a check actually contacted inventory.

### Why are there so many positive status labels?

Imagine the inventory program stops answering while the computer keeps running.
The following labels can now tell different stories.

- **Node status – Healthy** means Qraft has been receiving heartbeats from the
  client on this computer. Inventory can fail while the client keeps reporting.
- **Enabled** describes a choice about this registration. Someone has left it switched
  on. It doesn't tell you whether [callers will use it](#is-traffic-still-going-there).
- **Health – Passing** describes the instance's reported health. To understand the
  evidence behind it, open the checks.
- **Readiness – Ready** in the strip across the top refers to Qraft itself. That label
  can stay green throughout a shop outage.

**Try it yourself.** Someone asks which computer to investigate if `inventory-a` stops
responding. Would you start with `server2` or `shop-12`?

**Check your answer.** Start with **`shop-12`**, the node in the instance row.
You'd investigate `server2` if you were concerned about how Qraft answered the lookup.

## Check whether it responds

Select **Health Checks** beside **Instances**. Stay on the page headed **Service: inventory**. There's also a Health Checks link in the main navigation. We'll use that
one later when we want to compare several services.

A **health check** is a small test that someone has arranged to run regularly.
The shop has given inventory a way to answer "Are you ready to accept requests?"
without buying a pair of shoes. Look for the check called `ready` and follow it
across to the **Output** column.

![The required ready check for inventory-a is Passing. Its output reads GET /ready returned 200.](ui/first-check.png)

### Translate the result

Read `GET /ready returned 200` in three parts. **GET** is the kind of web request
the check sent. **/ready** is the path the shop set up for that question.
**200** is the success code inventory sent back. Your own service may use a different
path or a different kind of test, so read its output before comparing results.

Match the **Instance** first. Both required and optional checks affect its health.
If this **Required** check fails or expires, the instance becomes **Critical**.
If only an **Optional** check fails or expires, the instance becomes **Warning**.
A check reporting **Warning** also gives a warning, even when required. Maintenance
takes precedence on that instance.

### Decide how recent the evidence is

The **Result** column gives you three times. These screenshots use **UTC**, a common
time reference so that people in different places can compare the same event.
The times below all refer to 2 January 2027 in the example.

| Label | Time in UTC | What happened |
|---|---|---|
| **Observed** | 14:34:46 | The check ran and obtained the answer. |
| **Accepted** | 14:34:46 | Qraft accepted the report in the same second. |
| **Renew by** | 15:04:46 | Qraft needs a fresh report by this deadline. |

Suppose you read this result at 14:35. It was observed 14 seconds ago. If you read
the same output at 15:05 with no later report, the deadline has passed. That old
`200` still tells you what happened at 14:34:46. It can't tell you whether inventory
is answering now.

### Why can a passing check be expired?

Suppose the Qraft client on `shop-12` stops reporting after that `200`. Once Qraft
marks the required check expired, you can see all three of these at once.

| Where you look | What you see | What it means |
|---|---|---|
| **Instances → Health** | **Critical** | The required check missed its deadline. |
| **Health Checks → Status** | **Passing** | The last report was successful. |
| **Health Checks → Result** | **Expired: no renewal by** followed by the deadline | That report is too old to rely on. |

**How to find it.** Under **Discover → Health Checks**, choose **All**, clear the
search box and enter `inventory-a`. This page counts and filters by the last reported
status, so this check counts as passing and disappears under **Critical**. Look for
**Expired** in **Result**. Compare **Last heartbeat** for `shop-12` under **Nodes
and Clients** with the check times. If both stopped, investigate the client and its
connection to Qraft. If heartbeats continue, investigate this check's reporting.
Confirm a new **Observed** time and a current result before reporting recovery.

If there are no results, check whether the service has a check configured and whether
your token can read it. You can still report the registered address. Leave the question
of readiness open until you have evidence.

> **What you can tell your colleague so far**
>
> "I found one enabled copy of inventory on shop-12. Its required readiness check
> returned 200 at 14:34:46 UTC. I haven't seen a second registration yet."
>
> That's useful even before the move. It tells your colleague exactly what you saw
> and gives them a time to compare with their own records.

### What do the other states mean?

Read the instance and its node separately. The first describes the service checks.
The second tells you whether the Qraft client is in touch.

| Where | State | What to check next |
|---|---|---|
| Instance | **Passing** | Checks are passing. Look at the node as well. |
| Instance | **Warning** | Look for a warning result or an optional check that failed or expired. |
| Instance | **Critical** | Look for a required failure or expiry. Include passing rows in your search. |
| Instance | **Maintenance** | A maintenance check takes priority. Confirm the planned work with the owner. |
| Instance | **Unknown** | There may be no check or no result yet. Verify the check configuration. |
| Node | **Registering** | The client registered. Look for its first heartbeat. |
| Node | **Healthy** | The client has been sending heartbeats. Check the application separately. |
| Node | **Unreachable** | The heartbeat deadline passed. Check the client, host and network path. |
| Node | **Node not registered** | Qraft has no matching node record. Verify the node ID on the registration. |

## See what happens when inventory moves

Go back to **Instances**. The shop team is about to replace `shop-12`. If they remove
the only registration first, checkout could look up inventory in the middle of the move
and get an empty list. Instead they start the replacement while the original is still
available. Follow the two pictures here. There's no need to start or stop anything.

### Watch the overlap

Find **Live updates on** near the top of the screen. While you read, the page can
receive new results. **Pause live updates** holds the display for comparison. Other
people and programs can carry on making changes. Select **Resume live updates**
before deciding which records are current.

![During the move, inventory-a on shop-12 and inventory-b on shop-17 are both enabled and passing.](ui/two-instances.png)

The heading still says **Service: inventory**. Now there are two rows. The new one,
`inventory-b`, has a different IP address and the same port. That's fine because
each computer has its own ports. Both copies are passing. If the second one were
critical, the extra row alone would be poor evidence that the replacement was ready.

To compare the two copies more closely, open **Metadata**. A tag such as `stock`
is a label. A pair such as `version=2` gives a named piece of information if the
service owner supplied it. Look for differences relevant to the move. The **Events**
tab can also show recent activity. Each server keeps a limited record of recent events
and loses it on restart, so a missing event doesn't establish that nothing happened.

### Check the result of the move

After checking the replacement, the team removes the original registration.
Look again at the instance ID, node and address.

![After the move, the only row is inventory-b on shop-17 at 10.24.0.17:8090.](ui/moved.png)

**Try it yourself.** If checkout looks up `inventory` using this view of the directory,
which address will it find?

**Check your answer.** The remaining instance is **`inventory-b` at `10.24.0.17:8090`**.
The computer changed from `shop-12` to `shop-17`. Checkout can keep asking for `inventory`.
The service name was the one piece of information it needed to keep through the move.

### Has checkout switched yet?

This is the question your colleague is likely to ask next. A program can keep a saved
address for a while or reuse a connection it already opened. Qraft answers lookups.
It doesn't move existing connections to a new computer.

You can confirm the new address is in the directory and its check is passing. To
confirm checkout has switched, look for a request from checkout in the new instance's
logs or ask the shop team to verify a test order in their test environment. Those
checks cover the last part of the journey, from checkout to inventory.

Select **Services** above the service name to return to the catalog. If you have
your own example open, try describing it in one sentence using the service name,
the instance, its address and the time of its last check.

## Investigate a failing checkout

A colleague sends a message. "Checkout is red. Is the whole shop down?" Your task
is to find out how far the problem extends before anyone starts changing things.

These pictures come from **a separate training example**, taken before the move.
You'll see `inventory-a` back on `shop-12`, a different token and more tabs.
Start again at **Discover → Services**.

### How many copies are affected?

![The catalog lists checkout, inventory, payments and shipping. Only checkout is Critical.](ui/services.png)

There are four services. Counting the **Instances** column gives five copies in
total. **Checkout** is the reason the numbers differ. It has two copies.

The **Health** column shows the worst reported health among a service's instances.
That makes problems easy to spot, even when most copies are fine. Look one column
past the instance count. **By health** says **1 critical, 1 passing**. We already
know something useful. One copy still passes its check. We don't yet know whether
customers are getting through to it.

### Which copy needs attention?

Select **checkout → Instances**. Compare what the copies have in common
and what differs between them.

![Both checkout copies are enabled on healthy nodes. Checkout-b at 10.24.0.12:8081 is Critical.](ui/instances.png)

Both are enabled and both computers report **Healthy**. The instance IDs and host
addresses differ. Write down `checkout-b`, `shop-12` and `10.24.0.12:8081` together.
This gives the shop team a specific place to look, even if someone adds more copies
while you're investigating.

Now choose the **Health Checks** tab on the checkout page. Compare the check name,
the time it ran and the output on the two rows.

![At 14:13:46 UTC the same ready check returned 200 on checkout-a and 503 on checkout-b.](ui/service-checks.png)

This is a useful comparison because both checks asked the same question at the
same time. `checkout-a` returned `200`. The request to `checkout-b` received
`503`, the web response code for "Service Unavailable". Something answered the
request. A timeout would be different evidence. A `503` alone can't tell you
whether the application was starting up, waiting for another system or experiencing
a different problem.

### Is traffic still going there?

**Possibly.** Qraft supplies addresses. The caller decides which one to use.
Ask the caller which lookup it uses to find `checkout`. Here's what a new lookup can
return for a caller allowed to see both instances.

| How the caller looks up checkout | Can it get the critical `checkout-b`? |
|---|---|
| `/v1/catalog/service/checkout` or `/v1/health/service/checkout` | **Yes.** Both list all visible registrations, including unhealthy ones. |
| `/v1/health/service/checkout?passing` | **No.** The instance must be **Passing** and its node must not be **Unreachable**. A missing node record or a node still registering doesn't by itself exclude a passing instance. |
| Qraft DNS, which answers name lookups | **No.** It skips **Critical** and **Maintenance** instances and those on **Unreachable** nodes. It includes **Unknown** and normally **Warning**. The DNS setting `onlyPassing` removes **Warning** but still allows **Unknown**. |

**Disable** changes the registration's enabled flag. All three lookup methods
ignore that flag. For planned work, the service owner can use
[service maintenance](HTTP_API.md#53-services-checks-and-maintenance) on the Qraft
client. Once the instance shows **Maintenance**, new `?passing` and DNS answers
exclude it. Plain lookups can still list it.

To answer the traffic question, check recent requests in `checkout-b`'s logs.
A caller may still have a cached address or an open connection. Verify where
requests actually arrive before taking the instance offline.

### Is anything else failing on that computer?

1. Open **Discover → Health Checks** in the main navigation. You should now see a
   **Service** column and status filters including **All** and **Critical**.
2. Choose **All**. Here we need successful checks as well as failed ones.
3. Type `shop-12` in the search box alongside the filters. Read the **Service**
   and **Instance** columns together.

![With All selected and shop-12 in the search box, checkout-b is Critical and inventory-a is Passing.](ui/checks.png)

The summary above the filters counts five checks across the scope. The search has
narrowed the visible rows to two. One is the failing checkout copy. The other is
inventory. Remember the building with several offices? Checkout on this computer
uses port `8081`. Inventory uses `8090`. One answered `503` while the other returned
`200`. If you'd selected **Critical**, you'd have hidden the comparison that helps
you decide where to look next.

**Try it yourself.** Which would you investigate first, the entire computer or
the checkout program on it?

**Check your answer.** Start with **`checkout-b`**. Another program on that computer
answered successfully at the same time. A complete computer outage looks less likely.
Ask the checkout team to examine what their readiness test checks and their logs
around 14:13:46 UTC. If several services on the same computer were failing together,
open **Nodes and Clients** and compare its **Last heartbeat** with the other nodes.
A heartbeat is a regular message that lets Qraft know the client is still in touch.

### Give the next person a useful starting point

> "At 14:13:46 UTC on 2 January in default/default, checkout-b on shop-12
> (10.24.0.12:8081) returned 503 to its required ready check. Checkout-a passed.
> Inventory on shop-12 also passed. Can you check the checkout-b logs for that time?"

That message preserves the observation, the comparison and the outstanding question.
Clear the search box and choose **All** when you're done so the next service you look
for isn't hidden by the previous search.

## Read a shared setting and follow a change

So far we've been looking up programs. What if two copies of the shop's website
need to agree on the colour of a banner? The shop could store the colour in one
place and have both copies read it. Qraft calls that place the **Key/Value** store.

A **key** is the name you look up. Its **value** is the information you get back.
The shop has set aside a practice area for Alex. We'll use the pictures to follow
a change Alex made there. You won't need permission to edit anything.

### Find the current value

Under **Coordinate**, choose **Key/Value**. In the example, follow `practice/`, then
`alex/` and open `colour`. The heading gives the full key, `practice/alex/colour`.
The slashes let the browser group related names like folders. Check the scope as
well, because the same name can appear in more than one namespace.

![The key practice/alex/colour holds blue, occupies four bytes and was last modified at index 29.](ui/key.png)

Read the text above **Scope** first. The value is `blue`. **Size** is four bytes,
the amount of space those four letters take here. **Flags** is an extra number
an application can use. Alex left it at zero. **Session** says **None holds it**,
so nobody holds a lock on this key.

**Created at index** and **Modified at index** both say 29. That's the starting
version. If Alex edits the colour, creation stays at 29 while modification moves
forward. It's the modification number you'd compare to answer "Am I still looking
at the version I opened?"

### Read a watch from the bottom up

A **watch** lets you follow a result over time. Keep the key open in one browser
tab. In a second tab, open Qraft with the same scope and choose **Coordinate →
Watches**. Select **A key**, enter `practice/alex/colour` and select **Start watching**.
A prefix watch follows names added or removed under a prefix like `practice/alex/`.
Use **A key** to follow a change to the colour itself.

![The watch starts at the bottom, delivers four bytes at index 29 and then five bytes at index 30.](ui/watch.png)

The newest row is at the top. Reading upwards from **Started** gives you the sequence.

1. At 14:14:10 the watch started on `practice/alex/colour`. Check the scope in
   **Detail** before comparing it with the key page.
2. The first **Delivered** row shows four bytes at 29. That's the starting result.
   Simply starting a watch can produce a delivery even when nobody has edited the key.
3. At 14:14:12 another delivery shows five bytes at 30. Alex changed `blue` to
   `green`. The watch shows the size and version. Check the word in the first tab.
   Plenty of other words have five letters.

Does this mean the banner turned green? Only if the website was written to read
the new value and apply it. Your watch shows what reached this browser tab.
Leaving **Watches** in that tab, closing it or starting another watch ends this
watch and loses its log. A hidden tab pauses live reads and can miss intermediate
changes when it catches up. To compare both views, keep them visible side by side
in separate windows. The watch can't provide a complete history.

## Find out who is updating prices

Every morning the shop imports a supplier's price list. Two computers can do that
job so there's a spare if one fails. Running both imports at once could cause
duplicate work. How can the two programs decide whose turn it is?

The shop gives them a shared rule. Before importing, each must acquire a **lock**
on the key `locks/prices`. Only one can hold that lock at a time. The other needs
to wait or try later. This works because both programs follow the rule. Qraft
doesn't reach into a program and stop it from writing prices.

### Follow the holder from Locks to Sessions

Open **Coordinate → Locks**. Start with **Held keys** and look for `locks/prices`.
Read **Scope** on that row. This screen spans the scopes you can read, even if the
header selects just one.

![Held keys shows locks/prices in default/default with a session ID. No lock delay is running.](ui/locks.png)

The long string under **Session** identifies the holder. A session here is a record
a program uses to claim and maintain ownership. It's separate from your browser
sign-in. Follow the ID, or open **Coordinate → Sessions** and match the full ID
to the one in **Locks**. Sessions themselves sit outside tenants and namespaces.

![The matching session is price-refresh on shop-11. It holds one key and has a 15-second lock delay.](ui/sessions.png)

**Try it yourself.** A colleague wants to know which computer to check for progress
on the import. Is it `shop-11` or the Qraft server `server3`?

**Check your answer.** The holder is the **`price-refresh` session on `shop-11`**.
The **Keys held** count of one agrees with what we saw. Check the import's own
progress there. The lock tells you who holds the right to work. It can't tell you
how many prices have been updated or how many other programs are waiting.

### What if that computer stops responding?

The shop requires this session to be renewed. **TTL** stands for "time to live".
On a follower, **Time left** can say **Known to the leader**. Open the leader's
interface to check the countdown. In the picture, **TTL** says 15 minutes while
**Time left** is almost 30.
Qraft allows twice the TTL for renewal. A fresh renewal moves the deadline forward.
Opening the page doesn't renew the session.

If the session lapses, **Release its keys** means the stored value remains while
ownership ends. In this example a **Lock delay** of 15 seconds then gives the old
worker time to stand down before another can acquire the key. This explains a
brief interval when nobody holds the lock and a new worker still can't acquire it.
Look under **Lock delays** for that interval. Check with the job owner before
intervening. Ending someone else's session can let a second worker start while
the first is still busy.

## Check the directory itself

You now know how to check on the programs that use Qraft. What if two colleagues
open the same page and see different results? Before either person changes anything,
check which Qraft server supplied the answer and how current the answer is.

### Compare the status strip with Cluster Overview

Find **Answering node**, **Role** and **Leader** in the strip near the top of
the [full Services screen](ui/services.png). If you can see **Operate**, open
**Cluster Overview**. A **cluster** is a group of Qraft servers working together.
The picture shows the overview with the strip cropped out.

![Cluster Overview counts three reachable servers, four services, five instances and four client nodes.](ui/overview.png)

Read **Servers** and **Services** as answers to two different questions. Three
Qraft servers keep the directory available. Four names are listed in this part of the
directory, representing five copies of shop programs. Adding another checkout
instance would change the instance count. It wouldn't give Qraft another server.

One server takes the **leader** role and coordinates changes. The others are
**followers** that keep copies. **Answering node** tells you which server handled
your request. **Leader** tells you which one currently leads. Those names can
differ. **Term** numbers the election period. It's useful when comparing reports
from before and after a leadership change.

**Seeing "Known to the leader"?** In this example two of the three servers are
followers. On either one, the strip and overview can direct you to the leader for
quorum and replication figures. **Raft Members** also leaves progress details to
the leader. Open the server named under **Leader** and check its **Role** before
comparing the numbers below. Missing figures on a follower say nothing about lag.

### Why does the page say both three and two?

Choose **Raft Members**. Raft is the method the servers use to agree on changes.
Each server marked **Voter** has a say in that agreement. The minimum number of
voters needed to reach agreement is called a **quorum**.

![All three voters are reachable. Two form a quorum. Server3 leads and the two followers have zero lag.](ui/members.png)

In this picture **3 of 3** voters are reachable. A majority of three is **2**.
If one voter becomes unreachable, the remaining two can still form a majority.
That's why **Failure tolerance** is **1**. With only one voter left, the group
couldn't agree on a new change. An older list might still be visible in a browser.

**Match index** tells you how far each member has caught up according to the leader.
All three show 30, so the reported **Lag** is zero. A small gap during a change
can close on the next update. A gap that keeps growing deserves investigation.
These numbers describe copies of the directory. They can look fine even while
`checkout-b` is returning `503`.

### Compare two readings fairly

1. Match the service name, tenant, namespace and filters. Check that both tokens
   can see the same records. A bookmark can select a scope but can't grant access.
2. Resume live updates and look for a read error. Some detail pages keep earlier
   data while the three **Discover** lists hide their rows on failure. Retry before
   comparing. **Resynchronized** means the interface read the data afresh after
   the index went backwards.
3. Compare **Answered by**, **Applied index** and the consistency selector on
   the service pages. If one server has processed through 29 and the other through
   30, a change at 30 could explain the difference. Check the record itself.
4. For an important confirmation, open the leader's interface and select
   **Consistent**. This asks the leader to confirm it still leads and apply the
   required changes before answering. A follower can return `leader_unavailable`
   because it doesn't forward that read. **Stale** currently reads the same local
   data as **Default**, so choosing it won't force a fresher answer.

## Finish your first visit

Try one last exercise with a service you recognise, or use the checkout pictures.
Imagine someone will pick up the investigation from your notes tomorrow. Can they
find the same record, understand your evidence and see what's still uncertain?

- Name the **tenant and namespace**, the **service** and the **instance**.
- Give the **node** and the full **address**, including the port.
- Quote the check's **output** and **observed time** with its time zone.
- Compare one other instance or another program on the same node. Explain what
  that comparison suggests and what you'd check next.

If you're signed in, open **Token → Sign out** when you're finished. This forgets
the secret in that tab. Sign out in any other tabs you used, particularly on a
shared computer. The shop's registrations and checks carry on.

### Where to go next

Use the [interface reference](UI_REFERENCE.md) when you have a particular task.
For your first hands-on change, the practice key exercise uses a disposable value
in a test namespace and lets you see the result in a second tab.

| When someone asks... | Start here |
|---|---|
| "Can I try changing a setting safely?" | [Create a practice key and watch it change](UI_REFERENCE.md#practice-with-a-disposable-key) |
| "Is another worker holding this job?" | [Investigate a lock](UI_REFERENCE.md#investigate-a-lock) |
| "Is a server falling behind?" | [Check cluster health and storage](UI_REFERENCE.md#check-cluster-health) |
| "Which namespace should I be looking in?" | [Inspect tenants and namespaces under Govern](UI_REFERENCE.md#inspect-tenants-and-namespaces) |
| "Why is a page missing for me?" | [Check permissions under Access](UI_REFERENCE.md#check-access-and-manage-tokens) |
| "Who made this request?" | [Follow a request through Audit](UI_REFERENCE.md#trace-a-request) |
| "Someone else edited this while I was working. What now?" | [Understand the outcome before trying again](UI_REFERENCE.md#when-a-change-gets-an-unexpected-answer) |
