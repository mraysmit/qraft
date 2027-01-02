# Getting started with Qraft

**Qraft helps applications find each other and work together.** It keeps a directory of
programs and their current addresses. You can use the web interface to look up a program
and see whether it's responding.

## What problem does Qraft solve?

Imagine you're buying shoes online. You choose a size and click **Buy**. Before accepting
the order, the shop's checkout needs to ask inventory whether a pair is in stock.

Checkout and inventory are separate programs. Each does one job for the shop. We call
each one a **service**. They can run on different computers, so checkout needs to know
where to send its question. What happens if the shop moves inventory to another computer?

With Qraft, checkout can look up inventory by name each time it needs a current address.

1. **Checkout** asks Qraft, "Where can I reach `inventory`?"
2. **Qraft** answers, "There's a copy at `10.24.0.12:8090` that passed its check."
3. **Checkout** asks inventory directly, "Do we have a pair in size 8?"

Inventory keeps track of the shoes. Qraft keeps track of how to reach inventory. Finding a
service by name like this is called **service discovery**.

**Your first task** is to find that address yourself, check whether inventory is responding
and see what changes when it moves. Allow about five minutes. You won't need to change anything.

## Open Qraft

**Just exploring?** Follow the shop example using the pictures below. You can complete
the tour without installing anything or signing in.

**Have a Qraft address?** Open the link your team gave you in a browser. If you started
the [local example](../README.md#run) on your computer, open
[http://127.0.0.1:8080/ui/](http://127.0.0.1:8080/ui/). That address works while your local
Qraft server is running.

If you see **Sign in**, paste the token secret your team supplied into the box and select
**Sign in**. A token secret works like a password. Keep it private. If you only have a token
name or ID, ask the person who set up Qraft for access.

![The sign-in screen has one password box and a Sign in button.](ui/sign-in.png)

If **Services** opens immediately, you can start there. On a server marked **No access control**,
anyone who can reach it can make changes. Stick to the viewing steps in this tour.

## Find a service

Choose **Services** under **Discover** at the top left. The table below the heading is the
directory. Qraft calls this list the **catalog**.

![The Services page shows one row for inventory. The service name is a blue link.](ui/first-services.png)

Start with three columns. You can leave all the controls along the top as they are.

| Column | What it tells you | In the shop |
|---|---|---|
| **Service** | The name another program looks up | `inventory` |
| **Instances** | How many copies of that service are registered | One copy |
| **Health** | A summary of how the copies are doing | **Passing** |

A running copy of a service is an **instance**. Just as you can open the same program on two
computers, the shop can run two instances of inventory. They share a service name, but each
has its own identity.

If your list has different names, choose one you recognize. You can also use the example
screens for the rest of the tour.

### What if the list is empty?

![A newly started Qraft server can show an empty Services table.](ui/empty.png)

An empty table is normal on a new server. A service appears when someone supplies its name
and address to Qraft. This is called **registration**. Starting Qraft alone does not start the
shop or register the programs on your computer.

Who keeps the directory up to date? In a typical setup a **Qraft client** runs alongside
inventory. It registers inventory and reports the results of its checks. A **Qraft server**
stores those details and serves the web pages you're looking at. You can close your browser
and the client will keep sending updates.

If you expected to see a service, check the line below **Services**. A **tenant** and a
**namespace** group related services, much like a folder and a subfolder. The first two
selectors at the top choose those groups. The shop uses `default` for both. Ask your team
which pair to use and whether your account can see the service.

## Find the address

Select the blue **inventory** link. The heading changes to **Service: inventory**.
You're now looking at one service. **Overview** is the first tab.

![The inventory overview shows one enabled instance. The Instances tab is immediately to the right of Overview.](ui/first-overview.png)

Select **Instances**. Read across the row starting with `inventory-a`.

![The inventory-a instance runs on shop-12 and can be reached at 10.24.0.12:8090.](ui/first-instance.png)

- **Instance** names this particular copy, `inventory-a`.
- **Node** names the computer it runs on, `shop-12`.
- **Address** tells checkout where to connect. In `10.24.0.12:8090`, the first part identifies
  the computer. The number after the colon is the **port**, which directs the connection to
  the right program on that computer.

You've found the first answer. Checkout can reach inventory at **`10.24.0.12:8090`** in this
example. The address belongs to the training system. You don't need to open it.

## Check whether it responds

Knowing an address tells you where to try. How do you know whether anything answers there?

Select **Health Checks** beside **Instances** on the service page. A health check is a small
test that runs regularly. In the shop, a check called `ready` asks inventory whether it is ready
to take requests.

![The ready check for inventory-a is Passing. The Output column reports that GET /ready returned 200.](ui/first-check.png)

Find `inventory-a` in the first column. **Status** says **Passing**. Under **Output**, the
number `200` means inventory answered the readiness question successfully. **Observed**
tells you when the check ran. That's evidence about the last check. The shop still needs to
ask inventory whether your size is in stock.

If your service shows no check results, it may have no checks configured yet. You can still
find its address. Leave the health question open until you have a result.

## See what happens when inventory moves

Return to **Instances**. In the shop, the team starts a second copy before it retires the
first one. With **Live updates on**, Qraft shows the new registration as it arrives. You can
follow the two pictures here without starting or stopping anything yourself.

![During the move, inventory-a and inventory-b are both registered and passing.](ui/two-instances.png)

Notice the heading still says **Service: inventory**. There is one service with two instances.
Now the team removes the old registration.

![After the move, inventory-b on shop-17 is the only remaining instance.](ui/moved.png)

**Try it yourself.** Look at the last row. What address should checkout get the next time
it looks up `inventory` in this example?

**Check your answer.** The remaining instance is `inventory-b` at **`10.24.0.17:8090`**. The shop
moved inventory from `shop-12` to `shop-17`. Checkout can keep asking for the same name.
That's the reason to use a directory instead of putting a fixed address into checkout.

Select **Services** above the service name to return to the list. If you signed in on a
shared computer, open the **Token** menu at the top right and select **Sign out**.

## What else can Qraft do?

Qraft also helps programs **coordinate** their work. Imagine two copies of a program
both trying to update the shop's price list. They can agree to ask Qraft for the same
**lock** before starting. Only one can hold the lock at a time. The other waits its turn.

You've already used **Discover**. Here's where the rest of the navigation leads.
Your permissions determine which groups appear.

| Group | When you would use it |
|---|---|
| **Discover** | Find a service, its computers and its latest checks. |
| **Coordinate** | Share a small value by name, watch it change or find out who holds a lock. |
| **Operate** | Check the computers that run Qraft itself. |
| **Govern** | See how services are grouped and who made a request. |
| **Access** | Check what someone is allowed to see or change. |

For a second read-only example, [investigate a failing checkout service](UI_REFERENCE.md#trace-a-failing-service).
If you have a test environment where you can make changes, [edit a practice value and watch it change](UI_REFERENCE.md#practice-with-a-disposable-key).
The [interface reference](UI_REFERENCE.md) covers the remaining screens.
