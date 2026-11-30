# Pipeline Watcher: what it does, in simple words

## In one line

A small service that **watches all 9 prods all the time** and shows any problem on **one screen (the office TV)**,
so we find out before the client does.

Prods watched: usprod, swbcprod, auprod, euprod, caprod, rkt1prod, rkt2prod, snprod, arkprod.
(The UATs are switched off, so red on the TV always means a client-facing problem.)

---

## Where it looks

For each prod it looks in two places:

| Place | What it is | What we read there |
|---|---|---|
| **Mongo** (the database) | Where every document's status and history is stored | `document` (status of each doc), `audit` (every step a doc went through), `llm_audit` (every AI call), `user_model` / `account_config` (model and client names) |
| **Grafana** (the monitoring site) | Gives us two things: **Prometheus** (numbers over time) and **Loki** (the services' log lines) | Queues, pods, nodes, disks, autoscalers, HTTP errors, Mongo health, error logs |

**It only reads. It never changes anything in any prod.**

---

## How it runs

- Every **15 seconds** it checks which tests are due and runs them.
- Each test has its own timer: every **1, 2, 5 or 15 minutes** (see below).
- 14 tests × 9 prods = 126 tests, plus NTP rates on the 2 prods with NTP clients, spread out so they don't all hit a prod at once.
- Results are kept in memory. The screen refreshes every **30 seconds**.

---

## What it looks for (the 15 tests)

🔴 = red (critical) · 🟠 = amber (warning) · ⚪ = info only (never colours the screen)

### Summary

| # | Test | Every | Where | One-line rule |
|---|---|---|---|---|
| 1 | Stuck docs | 5 min | Mongo | A doc made no progress for longer than its step's limit |
| 2 | SLA risk | 5 min | Mongo | A doc used 70% of its time to the due date and isn't done |
| 3 | Failure spike | 2 min | Mongo | A client's failures in 30 min are more than 5 and over 3× yesterday |
| 4 | LLM failures | 2 min | Mongo | Over 20% of an AI model's calls failed in 10 min |
| 5 | Module failures | 2 min | Mongo | One pipeline step failed more than 10 times in 15 min |
| 6 | Queues | 1 min | Prometheus | A queue isn't being read, or keeps growing |
| 7 | Pods | 2 min | Prometheus | A service keeps crashing, restarting or running out of memory |
| 8 | Error logs | 5 min | Loki | A known bad error passes its limit, or a brand-new error appears |
| 9 | Infra | 2 min | Prometheus | Pods can't start, nodes down, disks filling, autoscalers broken, HTTP errors |
| 10 | Mongo health | 1 min | Prometheus | Mongo's copy is far behind or missing, or Mongo is overloaded |
| 11 | Mongo slow queries | 15 min | Loki | Slow database queries jumped compared with yesterday and last week |
| 12 | Intake | 15 min | Mongo | A client stopped sending documents |
| 13 | Platform drops | 5 min | Mongo | A doc failed because a pod crashed mid-way (safe to replay) |
| 14 | Mongo indexes | 6 h | Mongo + Prometheus | Page only: every index per prod, differences between prods, unused indexes |
| 15 | NTP rates | 1 h | Mongo | Page only: each client's NTP / skip rate per day, last 30 days |

The exact rules for each are below.

> **"For N minutes" always means every minute of those N minutes.** The service checks the condition once per minute and
> only fires if it was true **every** time. One bad minute never fires a rule.

---

### 1. Stuck docs: "Are documents sitting still?" (every 5 min, Mongo)

**Step 1: pick the documents to look at.** From the `document` table, take documents that are **all** of these:
- status `IN_PROGRESS` and `isActive = true`,
- **not a parent** (a parent waits for its children, so it's always "in progress"),
- **not waiting for a person**: sub-status is not one of *Page to be reviewed, To be reviewed, To be validated, Page to be
  validated, Risk to be reviewed*,
- **not under a page-classification model** (those are in-between records, not real work),
- last changed **between 7 days ago and 20 minutes ago** (newer ones can't be stuck yet; older ones are old leftovers).

Oldest first, **at most 2,000** documents.

**Step 2: find where each one is.** For each document (at most **500** per run), read its **newest row in `audit`**.
That row's step name (e.g. `GENIE_VISION`) is the document's **stage**: the last thing that happened to it.
If it has no audit rows at all, the stage is `no_audit`.

**Step 3: how long has it been idle?** Last activity = the **later** of that audit row's time and the document's
`lastModifiedDate`. Idle time = now − last activity.

**Step 4: is it stuck?** It's stuck when idle time is **at least** the limit for its stage:

| Stage | Limit |
|---|---|
| OCROutputConsumer | 20 min |
| GENIE, GENIE_VISION, BIBOT, BIBOT_VISION | 45 min |
| TABL_GENIE | 60 min |
| anything else | 30 min |

**Step 5: double-check the parent.** If a stuck document's **parent** is waiting for a person (review sub-status), it's not
stuck: it's waiting for the review. Removed.

**Step 6: report, grouped by stage.**
- **More than 5** stuck at the same stage → 🔴 **"Docs stuck at GENIE_VISION"** (one row per stage).
- Stages with **5 or fewer** stuck: **every** such doc is shown (even a single one), all together in **one**
  🟠 **"Docs stuck"** row for the prod, e.g. "at KVP 1, TABL 3".
- Each row shows: how many, the oldest one's idle time, the **top 3 clients** (e.g. "clients: Sedgwick-Vail 12, Acme 3 +2 more")
  and up to **20 doc IDs**, oldest first.
- If it hit the 2,000 / 500 limits, the row says **"(partial scan)"**.

> "Stuck at GENIE_VISION" means GENIE_VISION was the **last thing that happened**. Usually the **next** step never started
> (its service is down, or its queue has no readers).

**First step shown:** trace the oldest doc, check that stage's service (pods running? queue has readers?).

---

### 2. SLA risk: "Will we miss a client's due date?" (every 5 min, Mongo)

- Runs **only on swbcprod**, the only prod that stores a due date on documents (`optionalParams.DocumentDueDate`).
- Takes the same documents as test 1 (in progress, not parent, not in review, changed in the last 7 days) that **have** a due date.
- For each: time allowed = due date − created date. Time used = now − created date.
- **At risk** when time used ≥ **70%** of time allowed. (Example: created Monday 9:00, due Tuesday 9:00 = 24 h allowed.
  At risk from Tuesday 01:48, i.e. 16.8 h in.)
- Any document at risk → 🟠 **"Docs at SLA risk"**, with the count and up to 20 IDs.

---

### 3. Failure spike: "Are documents suddenly failing for a client?" (every 2 min, Mongo)

- Count documents that turned `PROCESSING_FAILED` in the **last 30 min**, **per client**.
- Count the same for the **same 30 min yesterday**.
- 🔴 **"Failure spike · <client name>"** when **both** are true:
  - more than **5** failures now, **and**
  - more than **3 × (yesterday + 1)**.

| Yesterday | Needs more than |
|---|---|
| 0 | 5 (3 × 1 = 3, but the "more than 5" rule wins) |
| 2 | 9 |
| 10 | 33 |

- Shows **5 of the failed doc IDs** to trace.
- The "+1" means a client with 0 failures yesterday doesn't fire on a tiny number.

---

### 4. LLM failures: "Is an AI model failing?" (every 2 min, Mongo)

- From `llm_audit` (one row per AI call), the **last 10 min**, **per model**: total calls and calls with `isFailed = true`.
- 🔴 **"LLM failing · <model>"** when **both** are true:
  - the model had **at least 20 calls**, **and**
  - **more than 20%** of them failed.
- Example: 25 calls, 6 failed = 24% → fires. 10 calls, 8 failed → doesn't (too few calls to be sure).

**First step shown:** check the provider's status and rate limits; check the model's fallback is used; roll back a recent prompt/config change.

---

### 5. Module failures: "Is one pipeline step failing a lot?" (every 2 min, Mongo)

- From `audit`, rows in the **last 15 min** with `isFailed = true`, grouped by **step (module) name**.
- Only rows that belong to a document. (Training jobs also write failed rows with no document; they don't affect clients.)
- 🟠 **"Module failing · <module>"** when one module has **more than 10** failed rows.
- Shows how many failed rows, across how many docs, and up to 20 doc IDs.

---

### 6. Queues: "Are queues being read?" (every 1 min, Prometheus / RabbitMQ)

Four rules. usprod ignores 3 queues that are always idle (`celery`, `classification-correction-input`,
`ally-harness-audit-request`).

| Rule | Exact condition | Result |
|---|---|---|
| **No readers** | Messages waiting **and** 0 consumers, **every minute for 10 min**, **and** the queue had a consumer at some point in the **last 7 days** | 🔴 "No consumers · <queue>" |
| **Not draining** | Waiting messages **never dropped below 50** in the last 30 min **and** there are more now than 30 min ago | 🟠 "Queue not draining · <queue>" |
| **Hung workers** | Consumers hold messages without finishing them (unacked > 0) **while 500+ wait**, every minute for 15 min | 🟠 "Messages unacked · <queue>" |
| **Dead-letter / retry** | A queue whose name contains `.dlq`, `-dlq`, `dead` or `retry` held messages every minute for 10 min | 🟠 "Dead-letter / retry · <queue>" |

- The **"last 7 days"** part skips old, abandoned queues that hold one forgotten message forever.
- **Not draining** catches readers that are connected but stuck (pods look healthy, nothing moves).
- It also records the total waiting messages for the trend line.
- **auprod has no RabbitMQ numbers in Prometheus**, so queue rules can't fire there.

---

### 7. Pods: "Are services crashing?" (every 2 min, Prometheus)

Only the app areas (namespaces): orch, core, prep, cidc, portal, base, correction, feedback.
Pods are grouped by **service**: the pod name without its random ending (`llm-predictor-7d9f8c6b5-x2k9p` → `llm-predictor`),
so 50 crashing copies show as one row.

| Rule | Exact condition | Result |
|---|---|---|
| **Crash loop** | Pods in `CrashLoopBackOff` (keeps crashing on start) every minute for 5 min | 🔴 "Crash loop · <service>" |
| **Out of memory** | A pod's last stop reason is `OOMKilled` **and** it restarted in the last 30 min | 🔴 "OOMKilled · <service>" |
| **Restarting** | The service's pods restarted **3+ times in total** in the last 30 min (any reason) | 🟠 "Restarting · <service>" (not shown again if already a crash loop / OOM row) |
| **Heap high** | Java memory (heap) used **above 90%** every minute for 15 min | 🟠 "Heap high · <service>" (shown as %) |
| **Pods missing** | A deployment has fewer pods than it should, every minute for 10 min | 🟠 "Pods unavailable · <deployment>" |

- The OOM rule needs the recent restart because the "OOMKilled" reason stays on a pod for days; without it, old kills would look new.

---

### 8. Error logs: "Are services logging errors?" (every 5 min, Loki)

**What it reads:** the **last 15 min** of log lines containing the word `ERROR`, from orch, core, prep, cidc, portal,
correction, feedback (not `base`: Mongo's own logs are noise). **At most 5,000 lines** per prod per run.

**Step 1: drop known noise inside Loki.** 6 harmless messages (e.g. `Session expired`, ~66,000 an hour on auprod) are
filtered out before download.

**Step 2: match each line against the error list** (`ErrorCatalog`, 39 known errors). Each known error has a pattern,
a level, and a **limit per 15 min**. The first match wins.

| Level | How many | Result |
|---|---|---|
| CRITICAL | 9 | 🔴 once it happens **at least its limit** times in 15 min (e.g. "Classification silently defaulting (Gemini failing)", limit 3) |
| WARNING | 16 | 🟠 once at its limit (e.g. "Azure OCR failing", limit 15; "LLM rate limited", limit 150) |
| INFO | 8 | ⚪ always, listed under "Recurring errors" with a count |
| Below its limit | | ⚪ also listed under "Recurring errors" (it moves back to red/amber if it goes over again) |

**Step 3: new errors.** A line that matches nothing is turned into a **fingerprint**: the message with IDs, numbers and
JSON removed, plus the service name. So "Failed for doc 123" and "Failed for doc 456" are the same error.
- If that fingerprint was **not seen in the last 7 days** and appears **10+ times** in 15 min →
  🟠 **"New error · <service>"**. These usually come from a fresh deploy.
- At startup it first reads the **last 6 hours** of errors to learn what's normal, so old errors don't look new after a restart.
  (So "not seen in 7 days" really means "not seen since 6 h before the service started", until it has run 7 days.)

**Doc IDs** are only taken from places that clearly hold a document ID (the log's doc field, `docId:…`, IDs ending in
`_document-N`, or an ID right after the word "document"). Any other ID is ignored. Up to 20 per row.

---

### 9. Infra: "Is the cluster itself healthy?" (every 2 min, Prometheus)

| Rule | Exact condition | Result |
|---|---|---|
| **Can't start** | A pod waiting with `ImagePullBackOff`, `ErrImagePull`, `CreateContainerConfigError` or `InvalidImageName`, every minute for 5 min | 🔴 "Can't start · <pod>" |
| **Node down** | A node **not Ready** every minute for **15 min**, **and not cordoned** (not being emptied on purpose) | 🟠 "Node not ready · <node>" |
| **Node pressure** | A node reports `MemoryPressure`, `DiskPressure` or `PIDPressure` every minute for 5 min | 🟠 "<pressure> · <node>" |
| **Disk filling** | A disk (PVC) **more than 85%** used | 🟠 "Disk filling · <disk>" (shown as %) |
| **Disk critical** | A disk **90%+** used, **or** at the last 24 h's growth it will be **full within 7 days** | 🔴 "Disk filling · <disk>" |
| **Autoscaler broken** | A KEDA autoscaler had errors in **every** 5-min point of the last 30 min | 🟠 "Autoscaler failing · <name>", plus "erroring in N of the last 168 hours" |
| **HTTP 5xx** | A service had **10+** server errors (5xx) in 10 min **and** they're **more than 2%** of its requests | 🟠 "HTTP 5xx · <service>" (shown as %) |
| **Consumer errors** | A queue reader failed on **10+** messages in 10 min **and** that's **more than 5%** of them | 🟠 "Consumer errors · <queue>" |
| **401/403 spike** | **50+** rejected logins/permissions in 10 min (whole prod) **and** more than **3×** the same 10 min last week | 🟠 "401/403 spike" with the top endpoints; first step is a UI login (SAML) issue or a client's expired API key, depending on the top one |
| **CPU throttled** | A service slowed by its CPU limit **more than 25%** of the time, every minute for 15 min | ⚪ one row "CPU throttled" listing the services |
| **At max pods** | An autoscaler at its **maximum** pods every minute for 15 min | ⚪ one row "At max replicas" listing them |

- **Why 15 min for nodes:** when the autoscaler removes a node, it shows "not ready" for 1–4 min before it's deleted
  (rkt1prod: 66 such nodes in 7 days). Those must not fire.
- The Mongo exporter's `metrics` container is throttled in every prod, so it's left out of "CPU throttled".

---

### 10. Mongo health (every 1 min, Prometheus)

Every prod runs one main Mongo server (primary), one copy (secondary) and an arbiter.

| Rule | Exact condition | Result |
|---|---|---|
| **Copy behind** | The secondary is **more than 30 s behind** the primary, every minute for 5 min | 🔴 "Mongo replication lag" |
| **Copy missing** | The Mongo exporter is reporting, but there's **no secondary** | 🔴 "Mongo secondary missing" (no failover, and our reads fail) |
| **Lock queue** | **More than 50** operations waiting on Mongo's global lock, every minute for 5 min | 🟠 "Mongo lock queue" |
| **No primary** | No healthy primary member | 🔴 "Mongo has no primary" (every write fails) |
| **Member down** | Any member (primary, secondary, arbiter) reported unhealthy | 🔴 "Mongo member down · <member>" |

**Mongo health page:** the "Mongo health" button at the top of the dashboard opens one card per prod: members, lag,
lock queue, connections, operations/s, read/write latency, oplog window, last restart, slow queries and data disks
(% used and "full in ~N days"). Same red/amber limits as above plus the disk rules from test 9. The button's dot shows the
worst prod. The numbers come from this test's run every minute, so opening the page adds no load.

It also feeds the **Mongo guard**: if lag stays **above 60 s** for 3 min, or the lock queue stays **above 50** for 3 min,
all Mongo tests (1–5, 12 and DocTrace) pause, and ⚪ **"Watcher's Mongo checks paused"** is shown. Lag of 10–20 s for a
minute or two is normal on every prod, so the limits are set above that.

---

### 11. Mongo slow queries (every 15 min, Loki)

- Counts Mongo's **"Slow query"** log lines (area `base`) in the **last 15 min**, from the **primary** only (the
  watcher asks Prometheus which pod is the primary). Secondaries' slow lines are just replication copying writes
  (swbcprod: 6,447 an hour on a secondary vs 36 on the primary), so they're left out.
- Counts the same 15 min **yesterday** and **a week ago** (same pod). "Usual" = the **bigger** of those two.
- 🟠 **"Mongo slow queries jumped"** when **both** are true:
  - **200+** slow-query lines now, **and**
  - more than **3× usual**.
- Shows the **top 3 collections** with the most slow queries.
- Separately, ⚪ **"Mongo collection scans"** lists the top 3 collections queried **without an index** (`COLLSCAN`) in the last hour.

Why compare with the past: the number swings a lot (usprod went from 2,589 to 120 in a day), so only a clear jump matters.

---

### 12. Intake: "Has a client stopped sending?" (every 15 min, Mongo) · *starts silent*

When a client stops sending documents, nothing fails, so no other test notices.

- Count **uploads** per client in the **last 2 hours**. An upload = a top-level document (no `parentDocumentId`), by `createdDate`.
- Count the **same 2 hours on each of the last 3 weeks** (same weekday, same time).
- "Usual" = the **median** (middle value) of those 3, so one unusual week doesn't count. A week with no uploads counts as 0.

| Rule | Exact condition | Result |
|---|---|---|
| **Client drop** | Usual is **30+**, and now it's **below 30%** of usual | 🟠 "Intake drop · <client>" |
| **Whole prod drop** | Same rule on the prod's total | 🔴 "Intake drop · all clients" (our intake may be down) |
| **Spike** | **100+** now and more than **3×** usual | ⚪ "Intake spike · <client>" (expect longer queues) |

Example: a client sent 80, 100 and 95 in the same 2 h on the last 3 Mondays → usual = 95. Drop fires if it's sent fewer
than 28.5 (i.e. 28 or less) this Monday.

**Silent mode:** this test is new, so for now its rows show only as ⚪ "(silent mode, was warning)". Once it has run ~2 weeks
without false alarms, it's removed from `silent-checks` and starts colouring the screen.

### 13. Platform drops: "Did a crash make a good document fail?" (every 5 min, Mongo)

- Failed audit rows in the **last 24 h** with **"Skipping redelivered message"** (a pod crashed and the job was re-sent),
  for docs that are **still `PROCESSING_FAILED`**.
- 🟠 "Docs dropped by the platform" from **1 doc**: the file was fine, so replay it.

### 14. Mongo indexes (every 6 h, Mongo + Prometheus) · *page only, never on the board*

- Lists every index of every collection per prod, with its size, on the **indexes page**.
- Shows indexes that some prods have and others don't (same collection, same keys).
- **Unused** = no reads for 30+ days, counted on all Mongo members. Those counts must come from the Mongo exporter,
  which doesn't collect them yet (DevOps ask). Until then usage shows as "unknown". `_id`, unique and TTL indexes are
  never called unused.

### 15. NTP rates (every hour, Mongo) · *page only, never on the board*

- Shows each configured client's NTP / skip rate per day for the last 30 days on the **NTP rates page**.
- Uses each account team's own query (only a 30-day window added): Ascensus = `isNTPDocument` on completed docs;
  SWBC Mortgage / Auto = "No correction needed" share, NON-LIST vs LIST.
- An alert on a drop comes later, once we know each client's normal swing.

---

## What you see on the screen

- **Top:** one tile per prod: 🟢 healthy, 🟠 warning, 🔴 critical, ⚪ no data / starting.
- **Left, "Firing now":** the problems, red first, with **since when** and **how many**.
- **Right:** trend lines (stuck and failed docs over 24 h) and info items (recurring errors, silent tests).
- **Click a problem:** details, a **first step** (what to do first), **Grafana links** (open the Logs dashboard on the service that logged the problem, at the exact
  time, in UTC), and the **doc IDs**.
- **Click a doc ID, or paste one in the trace box (DocTrace):** shows where that document is now, every step it went
  through (failed steps in red with the error), its child docs, and a one-line verdict like
  *"Stuck after GENIE_VISION for 5 d (limit 45 min)"* or *"Failed at CHKB: <error>"*.
- **Acknowledge:** someone says "I'm on it" (name, reason, 1 h – 3 days). The problem stops colouring the screen, but
  **comes back** when the time is up, or if it gets worse (amber → red, or the count doubles).
- **Resolved:** fixed problems stay listed for 24 hours. A problem only counts as fixed when its test runs fine and no
  longer finds it. If the test itself can't run, the problem stays on screen marked "last confirmed N min ago".
- If the screen can't reach the service for 3 minutes, it shows a red **"Data is stale"** banner.

---

## Safety: how it protects the prods

| Rule | What it means |
|---|---|
| **Read-only** | It never writes, restarts, or replays anything. The "first step" is advice for a person. |
| **Copy only** | It reads Mongo's copy (secondary), never the main server. If the copy is down, that prod just shows as unreachable. |
| **Small, short queries** | Every Mongo query is stopped after 30 s. At most 5 connections per prod. At most 3 Grafana requests at a time per prod. Caps: 2,000 docs, 5,000 log lines and 20 doc IDs per run. |
| **Mongo guard** | If Mongo is struggling (copy more than 60 s behind for 3 min, or 50+ operations waiting on the lock), all Mongo tests pause on their own until it recovers. |
| **Back-off** | If a test fails 3 times in a row for a prod, it waits longer before trying again (up to 15 min). |
| **Kill switch** | One command (`POST /api/pause`, or creating the file `pipeline-watcher.paused`) stops **all** tests within 15 seconds. |
| **Grafana login** | Logs in **once** per prod and reuses the session, so it can't lock the account. If a login is rejected, it waits 5 min. |
| **No passwords shown** | Logins live only in a local file that's not in git. Error messages never show usernames or passwords. |
| **One copy only** | Only one copy of the service should run against the prods at a time. |

---

## What it does NOT do (yet)

- No Slack / email alerts. You have to look at the screen.
- No AI. Plain fixed rules.
- No login on the page. Anyone who can open it can acknowledge. Fine on a laptop, not on a shared server.
- Trend lines start empty after a restart (acks and "first seen" times are saved to files and survive).
- Runs on a laptop for the pilot.

---

## Files it keeps

| File | What's in it |
|---|---|
| `pipeline-watcher-acks.json` | Who acknowledged what, and until when |
| `pipeline-watcher-state.json` | When each problem was first and last seen |
| `pipeline-watcher/application-local.yml` | Your logins (you create it; never in git) |

Full details: [HOW-IT-WORKS.md](HOW-IT-WORKS.md).
