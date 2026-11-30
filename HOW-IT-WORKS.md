# Pipeline Watcher: how it works

This guide explains the whole monitoring system from the ground up, in plain words. It assumes no earlier knowledge of
our platform, of MongoDB, of Grafana or of Kubernetes: every term is explained the first time it's used, and there's a
glossary in section 3.

How to read it:
- **Sections 1–5** explain the platform being watched and the main idea. Read these first, in order.
- **Sections 6–12** explain how the service is built: how it starts, connects and decides what to run.
- **Section 13** describes every check: what it looks at, the exact rule, and what to do when it fires.
- **Sections 14–20** explain what you see on the screens and how to use them.
- **Sections 21–27** cover running it, testing it, changing it, and answers to common questions.

Flow diagrams are kept separately in [DIAGRAMS.md](DIAGRAMS.md).

---

## Contents

1. [The problem this solves](#1-the-problem-this-solves)
2. [The platform being watched, in plain words](#2-the-platform-being-watched-in-plain-words)
3. [Words you need to know](#3-words-you-need-to-know)
4. [What Pipeline Watcher is (and isn't)](#4-what-pipeline-watcher-is-and-isnt)
5. [The big picture](#5-the-big-picture)
6. [Where the code is](#6-where-the-code-is)
7. [What happens when you start it](#7-what-happens-when-you-start-it)
8. [Settings](#8-settings)
9. [How it talks to Mongo](#9-how-it-talks-to-mongo)
10. [How it talks to Grafana](#10-how-it-talks-to-grafana)
11. [How checks are run (the scheduler)](#11-how-checks-are-run-the-scheduler)
12. [What every check has in common](#12-what-every-check-has-in-common)
13. [The 15 checks, one by one](#13-the-15-checks-one-by-one)
14. [The error list](#14-the-error-list-constantserrorcatalogjava)
15. [Issues, colours and history (the status board)](#15-issues-colours-and-history-the-status-board)
16. [Acknowledging an issue](#16-acknowledging-an-issue)
17. [The dashboard page](#17-the-dashboard-page)
18. [DocTrace: following one document](#18-doctrace-following-one-document)
19. [The Mongo health page](#19-the-mongo-health-page)
20. [The indexes and NTP rates pages](#20-the-indexes-and-ntp-rates-pages)
21. [Web addresses (API)](#21-web-addresses-api)
22. [Files it saves](#22-files-it-saves)
23. [When things go wrong](#23-when-things-go-wrong)
24. [Running it and testing it](#24-running-it-and-testing-it)
25. [Changing it: adding a rule, an error or a check](#25-changing-it-adding-a-rule-an-error-or-a-check)
26. [Why the rules are like this](#26-why-the-rules-are-like-this)
27. [Limits, status and what's next](#27-limits-status-and-whats-next)
28. [Common questions](#28-common-questions)

---

## 1. The problem this solves

Our platform processes documents for clients in **9 production environments** ("prods"): `usprod`, `swbcprod`,
`auprod`, `euprod`, `caprod`, `rkt1prod`, `rkt2prod`, `snprod` and `arkprod`.

Each prod is a separate copy of the platform, with its own servers, its own database and its own monitoring tools.
Nothing is shared between them, so a problem in one prod doesn't affect another.

Things go wrong every day in some prod. For example:
- documents stop moving at some step and just sit there,
- a service keeps crashing and restarting,
- an AI model starts failing, so every document that needs it fails too,
- a disk fills up,
- a client stops sending documents because their side broke.

Before this service existed, we usually found out **when a client complained**. By then the problem might be hours or
days old. Finding the cause also meant opening the database and Grafana for that prod, one by one, and knowing what
to look for.

**Pipeline Watcher** checks all 9 prods all the time, using fixed rules written from real past problems. It puts
everything on **one screen**, made for a TV in the office:
- **Red** means something client-facing is wrong right now.
- **Amber** means something needs a look soon.
- **Green** means all good.

Every problem comes with a **first step** that says what to do first, and links that open the data behind it.

---

## 2. The platform being watched, in plain words

You need a rough idea of what the platform does to understand the checks. This is a simplified view.

### 2.1 What happens to a document

A client (for example a bank or an insurer) sends us files: scanned forms, loan packages, invoices and so on. For
each file the platform:

1. **Receives it** and creates a **document** record for it.
2. **Splits it.** One upload can hold many real documents (a 300-page loan package might contain 40 different forms).
   The upload becomes a **parent** document, and each piece becomes a **child** document.
3. **Reads the text** from the page images. This is called **OCR** (optical character recognition).
4. **Works out what each page or document is**, e.g. "this is a W-2 form". This is called **classification**.
5. **Pulls out the values** the client wants, e.g. name, amount, date. This is called **extraction**. Many of these
   steps call **AI models (LLMs)**.
6. Sometimes **waits for a person** to check or correct the result. This is called **review**.
7. **Sends the results back** to the client. This is called the **callback**.

Each of these jobs is done by a separate program called a **service** (or **module**). Example step names you'll see
on the board: `OCROutputConsumer`, `GENIE`, `GENIE_VISION`, `BIBOT`, `TABL_GENIE`, `PageMerge`, `SplitOutputConsumer`,
`LLMPredictor`, `CallbackHandler`.

### 2.2 How services pass work to each other: queues

Services don't call each other directly. When one service finishes its part, it puts a **message** ("document X is
ready for the next step") into a **queue**. The next service **consumes** (reads) messages from that queue.

```
 Service A ──puts message──► [ queue: ocr-input ] ──read by──► Service B (the "consumer")
```

It's like a to-do tray between two desks. If nobody sits at desk B, the tray fills up and nothing moves on.
That's why "a queue with messages but no consumers" is one of the most important things to watch.

The queue system is called **RabbitMQ**. After a consumer finishes a message, it **acks** (acknowledges) it, and the
message is removed. If the consumer crashes before acking, RabbitMQ **redelivers** the message to another consumer.

### 2.3 Where the platform runs: Kubernetes, pods and namespaces

Each prod runs on **Kubernetes**, a system that runs programs in containers across many machines.
- A **node** is one machine (a server).
- A **pod** is one running copy of a service. A busy service may have 50 pods; a quiet one may have 1.
- A **deployment** says "service X should have N pods". Kubernetes keeps that many running.
- A **namespace** is a folder that groups services. Ours: `orch` (the orchestrator), `core` (most processing
  services), `prep` (preparing files: splitting, converting), `cidc`, `portal`, `correction`, `feedback`, and `base`
  (shared things like the database).
- If a pod crashes, Kubernetes **restarts** it. If it keeps crashing right after starting, Kubernetes waits longer and
  longer between restarts. That state is called **CrashLoopBackOff**.
- If a pod uses more memory than allowed, it's killed. That's called **OOMKilled** ("out of memory killed").
- An **autoscaler** (we use one called **KEDA**) adds pods when a queue fills up, and removes them when it empties.

### 2.4 Where the platform keeps its records: MongoDB

Every prod has a **MongoDB** database (database name `titanDB`). Mongo stores data as **collections** (like tables)
of **documents** (like rows; confusingly, a Mongo "document" is just a record, not a client's file).

The collections the watcher reads most:

| Collection | One record per… | Important fields |
|---|---|---|
| `document` | client document (parent or child) | `status` (e.g. `IN_PROGRESS`, `PROCESSING_FAILED`), `subStatus` (e.g. `To be reviewed`), `customerId` (the client), `parentDocumentId`, `isParent`, `createdDate`, `lastModifiedDate`, `requestId` |
| `audit` | time a step ran on a document | `documentId`, `moduleName` (the step), `createdDate`, `isFailed`, `error.errorMessage` |
| `llm_audit` | call to an AI model | `model`, `isFailed`, `createdDate` |
| `user_model` | client model (a set of fields to extract) | `modelName`, `modelType` |
| `account_config` | client account | `accountName` (the client's readable name) |

The `audit` collection is a document's **history**: reading its audit records in time order shows every step the
document went through, and which ones failed.

Mongo keeps the same data on **several servers** for safety. This group is called a **replica set**:
- The **primary** is the main server. All writes go there, and the applications read from it.
- The **secondary** is a copy that follows the primary. It can be a few seconds behind; that gap is called
  **replication lag**.
- The **arbiter** holds no data. It only votes when a new primary must be chosen.

Every prod has one primary, one secondary and one arbiter. **The watcher only ever reads from the secondary**, so it
never slows down the server the platform depends on.

### 2.5 Where the platform's numbers and logs go: Grafana, Prometheus and Loki

Every prod has its own **Grafana**: a website for charts and logs. Behind it are two stores:
- **Prometheus** stores **numbers over time** ("metrics"): how many messages wait in each queue, how often each pod
  restarted, how full each disk is, and so on. It's queried with a language called **PromQL**.
- **Loki** stores **log lines**: the text every service prints while it works, e.g.
  `2026-11-03 10:12:01 ERROR ... Failed to process document ...`. It's queried with a language called **LogQL**.

Small helper programs called **exporters** collect the numbers. For example, the Mongo exporter turns Mongo's internal
statistics into Prometheus numbers.

---

## 3. Words you need to know

| Word | Meaning |
|---|---|
| **Prod / env** | One production environment, e.g. `usprod`. "Env" is short for environment. |
| **UAT** | A test environment (`uat`, `swbcuat`). The watcher knows them but has them switched off. |
| **Client / account / customer** | A company that sends us documents. Its id on a document is `customerId`; its readable name comes from `account_config.accountName`. |
| **Document** | One client file, or one piece of it. Has a `status` and a `subStatus`. |
| **Parent / child** | An upload that was split is the parent; the pieces are its children. Parents stay `IN_PROGRESS` until all children are done. |
| **Request id** | One id for a whole upload; every document from that upload carries it. |
| **Module / step / stage** | One processing step, e.g. `GENIE_VISION`. "Stage" in the watcher = the last step a document went through. |
| **Status `IN_PROGRESS`** | The document is still being worked on (or waiting for a person). |
| **Status `PROCESSING_FAILED`** | The platform gave up on the document. |
| **Review sub-status** | `To be reviewed`, `Page to be reviewed`, `To be validated`, `Page to be validated`, `Risk to be reviewed`: waiting for a person. Not stuck. |
| **STP** | Straight-through processing: a document that needed no person. |
| **Replay** | Sending a document through the pipeline again (a person does this, by runbook; the watcher never does). |
| **Runbook** | Written steps for fixing a known problem. |
| **MongoDB (Mongo)** | The database. See 2.4. |
| **Collection** | A "table" in Mongo. |
| **Index** | A lookup structure on a collection that makes certain searches fast (like a book's index). Without one, Mongo has to read the whole collection: a **collection scan** (`COLLSCAN`). |
| **Primary / secondary / arbiter** | The servers of a Mongo replica set. See 2.4. |
| **Replication lag** | How many seconds the secondary is behind the primary. |
| **Lock queue** | Mongo operations waiting for their turn. A long queue means Mongo is overloaded. |
| **Oplog** | Mongo's list of recent changes, which the secondary copies from. The **oplog window** is how long a secondary can be offline and still catch up. |
| **Grafana** | The monitoring website each prod has. |
| **Prometheus / PromQL** | The number store and its query language. |
| **Loki / LogQL** | The log store and its query language. |
| **Metric** | One kind of number in Prometheus, e.g. `rabbitmq_detailed_queue_messages_ready` (messages waiting per queue). |
| **Exporter** | A small program that publishes a system's numbers to Prometheus. |
| **Kubernetes** | The system that runs our services. See 2.3. |
| **Node** | One machine in Kubernetes. |
| **Pod** | One running copy of a service. |
| **Deployment / workload** | A service and its pods. The watcher's "workload" = the pod name without its random ending, e.g. `ml-predictor-7c9f8d6b5-x2k4p` → `ml-predictor`. |
| **Namespace** | A group of services, e.g. `core`. |
| **CrashLoopBackOff** | A pod that keeps crashing right after it starts. |
| **OOMKilled** | A pod killed for using more memory than its limit. |
| **Heap** | The memory a Java service uses for its data. Near 100% means it's close to crashing with an out-of-memory error. |
| **PVC** | A disk attached to a pod. E.g. `datadir-mng-mongodb-0` is a Mongo data disk. |
| **KEDA / autoscaler / HPA** | Adds or removes pods depending on load. "At max replicas" = it can't add more. |
| **CPU throttling** | A pod wanted more CPU than its limit allows, so it was slowed down. |
| **Queue / RabbitMQ** | See 2.2. |
| **Consumer** | A service reading from a queue. |
| **Ready / unacked messages** | Ready = waiting to be picked up. Unacked = picked up but not finished yet. |
| **Dead-letter queue (DLQ)** | Where messages go after failing too often. |
| **HTTP 5xx** | A server error answer from a web service. |
| **HTTP 401 / 403** | "Not logged in" / "not allowed": a user's expired login in the web UI, or a client calling the API with an expired key. |
| **LLM** | A large language model (an AI model), e.g. Gemini or GPT. |
| **Check** | One kind of health test in the watcher, e.g. "are documents stuck?". There are 15. |
| **Finding / issue** | A problem a check found, e.g. "9 docs stuck at GENIE_VISION". |
| **Severity** | **CRITICAL** (red), **WARNING** (amber) or **INFO** (information only, never colours anything). |
| **First step** | Advice on what a person should do first about an issue. |
| **Ack (acknowledge)** | A person saying "I know about this issue, I'm on it". See section 16. |
| **Kiosk mode** | The TV layout of the dashboard: no buttons, fits one screen. |
| **Kill switch** | A way to stop all checks at once. See 11.4. |
| **Silent mode** | A new check whose issues are shown only as INFO while it's being tried out. |
| **Spring Boot** | The Java framework the service is built with. |
| **Bean / component** | A Java object that Spring Boot creates once and hands to whoever needs it. |

---

## 4. What Pipeline Watcher is (and isn't)

It's **one Java (Spring Boot) application** that:

1. **Connects** to every prod's database (Mongo, the secondary only) and monitoring website (Grafana).
2. **Checks** each prod every few minutes for known kinds of problems: 13 checks that can put issues on the board,
   plus 2 that only fill their own pages: Mongo indexes, and each client's NTP rate.
3. **Shows** the results on one web page, made for a TV, with a **first step** and **Grafana links** for each problem.
4. **Traces** any single document on request (**DocTrace**): where it is now, every step it went through, and what
   went wrong.
5. Has two extra pages: **Mongo health** (database health of every prod) and **Indexes** (every index in every prod).

What it does **not** do:
- It never **changes** anything in any prod. It only reads. A "first step" is advice for a person; the service never
  restarts, replays, deletes or fixes anything by itself.
- It doesn't use **AI**. It's plain Java code with fixed rules, so the same data always gives the same answer.
- It doesn't send **Slack or email** messages (yet).
- It doesn't keep a **database** of its own. Results live in memory, plus three small files (section 22).
- It has no **login** on its pages yet (see 21).

---

## 5. The big picture

### 5.1 One picture

```
                                   ┌──────────────── one prod (×9) ─────────────────┐
                                   │                                                 │
 ┌──────────────────────┐  reads   │   MongoDB secondary   (document, audit, ...)    │
 │   Pipeline Watcher   │─────────►│                                                 │
 │                      │          │   Grafana ──► Prometheus (numbers)              │
 │  CheckRunner (timer) │─────────►│          └──► Loki       (log lines)            │
 │  15 checks           │  reads   │                                                 │
 │  StatusBoard (memory)│          └─────────────────────────────────────────────────┘
 │  web pages + API     │
 └──────────┬───────────┘
            │ every 30 s the page asks for the latest results
            ▼
     Browser / office TV  (dashboard, Mongo health, Indexes, DocTrace)
```

### 5.2 The same thing in 6 steps

1. The service starts and **reads its settings**: which prods exist, where they are, the logins, and the limits for
   every rule.
2. It **opens a connection** to each prod's Mongo and Grafana, and keeps it open.
3. Every **15 seconds** it looks at each check for each prod, and runs the ones that are **due**. Each check has its
   own timer: every 1, 2, 5 or 15 minutes, or every hour.
4. Each check **asks Mongo or Grafana a question**, applies its rule to the answer, and returns what it found.
5. The results are stored **in memory** in one place, the **status board**.
6. The web page **asks the service for the latest results every 30 seconds** and draws them.

### 5.3 One check run, start to finish (an example)

To make this concrete, here is what happens when the "stuck docs" check runs for auprod:

1. At 10:00:00 the timer (`CheckRunner`) sees that `auprod/stuck-docs` last started at 09:55:00 and runs every
   5 minutes, so it's due. It isn't already running, and auprod's Mongo isn't struggling, so it hands the job to a
   worker thread.
2. The check asks auprod's Mongo secondary: "give me documents that are `IN_PROGRESS`, active, not parents, not
   waiting for review, and last changed between 7 days ago and 20 minutes ago, oldest first". Mongo answers with, say,
   312 documents.
3. For each one it asks: "what's the newest `audit` record for this document?" One of them, `3f2a…_document-4`,
   last ran `TABL_GENIE` 3 hours ago. The limit for `TABL_GENIE` is 60 minutes, so it's **stuck**.
4. In total 9 documents are stuck at `TABL_GENIE`. That's more than 5, so the check returns one CRITICAL finding:
   **"Docs stuck at TABL_GENIE"**, count 9, with the age of the oldest, the clients they belong to, up to 20 document
   ids, a Grafana link and a first step. It also returns a number for the trend line: `stuck = 9`.
5. The status board stores the finding under the name `auprod|stuck-docs|Docs stuck at TABL_GENIE`. It's new, so it
   records "first seen 10:00:04".
6. auprod's tile turns **red**. Within 30 seconds the TV page fetches the new results and shows the row in
   "Firing now".
7. At 10:05 the check runs again. If the documents are still stuck, the row stays and "last seen" is updated. If they
   moved on, the finding is missing from the result, so the board moves it to "Resolved".

Every check works like this. Only the question (step 2) and the rule (step 3–4) differ.

---

## 6. Where the code is

Project folder: `TITAN REPOS/titan-pipeline-watcher/`.
Java code: `pipeline-watcher/src/main/java/ai/infrrd/idc/watcher/`.

| Folder / file | What's in it |
|---|---|
| `PipelineWatcherApplication.java` | The `main` method that starts everything. Also switches on Spring's timers (`@EnableScheduling`). |
| `config/WatcherProperties.java` | Reads all `watcher.*` settings from `application.yml` into one Java object. |
| `env/EnvRegistry.java` | Opens the connections to each prod (one Mongo client + one Grafana client per prod) at startup. |
| `env/EnvContext.java` | A small holder for one prod: its name, settings, Mongo connection and Grafana client. Every check receives one. |
| `env/GrafanaClient.java` | Talks to one prod's Grafana: logs in, asks Prometheus and Loki questions, builds dashboard links. |
| `env/AccountNames.java` | Turns client and model ids into readable names (cached for 1 hour per prod). |
| `env/MongoGuard.java` | Remembers each prod's Mongo lag and lock queue, so Mongo checks can pause while Mongo struggles. |
| `env/MongoHealth.java` | Keeps the latest Mongo numbers per prod for the Mongo health page, and decides each card's colour. |
| `env/IndexInventory.java` | Keeps each prod's list of indexes for the indexes page, and works out differences between prods. |
| `env/NtpRates.java` | Keeps each client's daily NTP rate (last 30 days) for the NTP rates page. |
| `check/` | The 15 checks (one class each), plus shared pieces: `Check` (what every check must provide), `CheckResult` (what a check returns), `DocQueries` (shared Mongo filters), `StuckRule` (the stuck and SLA rules), `GrafanaLinks` (builds "open in Grafana" links). |
| `constants/ErrorCatalog.java` | A fixed list of 39 known error messages and what they mean (used by the logs check). |
| `board/CheckRunner.java` | The timer that decides which checks to run, runs them, and handles failures. |
| `board/StatusBoard.java` | Stores all results, works out each prod's colour, remembers when issues started and ended. |
| `board/AckStore.java` | Stores acknowledgements. |
| `trace/DocTracer.java` | DocTrace (section 18). |
| `api/StatusController.java` | The web addresses for the dashboard: status, resolved issues, acks, kill switch. |
| `api/TraceController.java` | The web address for DocTrace. |
| `api/MongoController.java`, `api/IndexController.java`, `api/NtpController.java` | The web addresses for the Mongo health, indexes and NTP rates pages. |
| `src/main/resources/application.yml` | All settings and limits. **No passwords.** |
| `src/main/resources/static/index.html` | The dashboard page (HTML + JavaScript in one file). |
| `src/main/resources/static/mongo.html`, `indexes.html`, `ntp.html` | The Mongo health, indexes and NTP rates pages. |
| `pipeline-watcher/application-local.yml` | **Your logins**, on your machine only. Not in git, not in the built jar. |
| `src/test/java/...` | The automated tests (section 24). |

**How the pieces call each other:**

```
CheckRunner ──runs──► a Check ──uses──► EnvContext (Mongo + GrafanaClient)
     │                    │
     │                    └──returns──► CheckResult (findings + numbers)
     └──hands result to──► StatusBoard ◄──reads── StatusController ◄──calls── the web page
                               │
                               └──asks──► AckStore ("is this issue acknowledged?")
```

---

## 7. What happens when you start it

1. Spring Boot starts. Spring's automatic Mongo setup is **switched off**, because the watcher makes its own
   connection per prod.
2. Settings are loaded: first `application.yml` (inside the jar), then `application-local.yml` (your logins), which
   is looked for both in the current folder and in `pipeline-watcher/`, so it works whichever folder you start from.
3. **`EnvRegistry`** goes through the list of prods. For each prod that is switched on (`enabled: true`) it creates:
   - a **Mongo client**, if a Mongo connection string is set,
   - a **Grafana client**, if a Grafana address is set,
   - and logs a line like `Env usprod: mongo=true, grafana=true`.

   Creating a client doesn't contact the prod yet; the first real request happens when the first check runs.
4. Saved data from the last run is loaded: acknowledgements (`pipeline-watcher-acks.json`) and when each issue was
   first and last seen (`pipeline-watcher-state.json`; entries older than 24 hours are dropped).
5. **`CheckRunner`** registers each prod on the status board and gives every (prod, check) pair a **random start
   delay** of up to half its interval, but never more than 3 minutes (so hourly checks like indexes and NTP rates fill their pages soon after a restart). Without this, all ~128 pairs (14 checks × 9 prods, plus NTP rates on the 2 prods that have NTP clients) would hit the prods in the
   same second. Example: a 5-minute check starts somewhere in its first 2½ minutes.
6. The website starts at **`http://localhost:8530/pipeline-watcher/`**.

For the first few minutes, tiles show **STARTING** until each prod has at least one finished check. The logs check
also spends its first run per prod reading the last 6 hours of errors (see 13.8), so it's the slowest to appear.

---

## 8. Settings

### 8.1 Where settings live

| File | What it holds | In git? |
|---|---|---|
| `src/main/resources/application.yml` | Every rule's limits, the list of prods, which namespaces to watch. | Yes |
| `pipeline-watcher/application-local.yml` | Real Mongo connection strings, Grafana addresses and logins. | **No** (git-ignored; keep it readable only by you: `chmod 600`) |

**Rule: passwords never go into `application.yml`, or into anything that's committed or built into the jar.**

### 8.2 The main settings

All are under `watcher:` in `application.yml`.

| Setting | Value | What it means |
|---|---|---|
| `lookback-hours` | 168 (7 days) | Only documents changed in the last 7 days are looked at. Older `IN_PROGRESS` documents are old leftovers. |
| `default-stuck-minutes` | 30 | A document with no progress for 30 minutes counts as stuck… |
| `stage-stuck-minutes` | `OCROutputConsumer` 20; `GENIE`, `GENIE_VISION`, `BIBOT`, `BIBOT_VISION` 45; `TABL_GENIE` 60 | …unless its last step has its own limit. AI steps are slower, so they get more time. |
| `review-sub-statuses` | Page to be reviewed, To be reviewed, To be validated, Page to be validated, Risk to be reviewed | Waiting for a **person**: not stuck, so skipped. |
| `classifier-model-types` | `page_classification` | Documents under these models are in-between records, not real work, so they're skipped. |
| `sla-risk-fraction` | 0.7 | A document is "at SLA risk" once 70% of the time until its due date is used up. |
| `sample-size` | 20 | At most 20 document ids are kept per issue. |
| `pod-namespaces` | orch, core, prep, cidc, portal, base, correction, feedback | Namespaces whose pods are watched. Monitoring tools (telemetry, kube-system…) are left out, so their restarts don't turn the board red. |
| `log-namespaces` | the same, without `base` | Namespaces whose error logs are read. `base` holds Mongo, whose logs contain ~49,000 harmless "error" lines an hour on usprod. |
| `thresholds.*` | see each check | When something turns red or amber (table below). |
| `silent-checks` | `[intake]` | Checks whose issues are shown as INFO only while they're being tried out (11.5). |
| `pause-file` | `./pipeline-watcher.paused` | The kill switch file (11.4). |
| `envs` | one entry per prod | Name, on/off, where to connect (8.3). |

**Thresholds** (each is explained again in its check's section):

| Threshold | Value | Used by |
|---|---|---|
| `stuck-min-docs` | 5 | Stuck docs: more than 5 at one stage → red row for that stage |
| `failure-min-count` | 5 | Failure spike: more than 5 failures in 30 min for one client… |
| `failure-spike-factor` | 3 | …and more than 3 × (yesterday's number + 1) |
| `llm-failure-rate` | 0.2 | LLM failures: more than 20% of a model's calls failed… |
| `llm-min-calls` | 20 | …with at least 20 calls in 10 min |
| `module-failures` | 10 | Module failures: more than 10 failed audit records for one module in 15 min |
| `queue-backlog` | 50 | Queues: more than 50 waiting for 30 min and growing |
| `pod-restarts` | 3 | Pods: 3+ restarts of one service in 30 min |
| `heap-ratio` | 0.9 | Pods: Java heap above 90% for 15 min |
| `new-error-min-count` | 10 | Logs: a never-seen error 10+ times in 15 min |
| `pvc-warn-ratio` / `pvc-crit-ratio` | 0.85 / 0.90 | Infra: disk above 85% (amber) / 90% (red) |
| `repl-lag-seconds` | 30 | Mongo health: secondary more than 30 s behind for 5 min |
| `guard-lag-seconds` | 60 | Mongo guard: pause the watcher's own Mongo reads while lag stays above 60 s… |
| `guard-lock-queue` | 50 | …or more than 50 operations wait on the lock (also the Mongo lock queue rule) |
| `intake-drop-ratio` | 0.3 | Intake: uploads below 30% of usual… |
| `intake-min-baseline` | 30 | …when the client usually sends at least 30 in that 2-hour window |

### 8.3 One prod's entry

```yaml
- name: usprod
  enabled: true
  mongo-uri: ${MONGO_USPROD_CONN:}          # Mongo connection string
  grafana-url: ${GRAFANA_USPROD_URL:…}      # Grafana web address
  grafana-token: ${GRAFANA_USPROD_TOKEN:}   # optional Grafana token (better than a password)
  grafana-user: ${GRAFANA_USERNAME:}
  grafana-password: ${GRAFANA_PASSWORD:}
  prom-datasource-uid: prometheus           # optional: which Prometheus inside Grafana (found automatically if blank)
  sla-due-date-param: DocumentDueDate       # optional: only prods that store a due date (swbcprod)
  ignored-queues: "celery|…"                # optional: queue names (a pattern) the queue check ignores
```

`${MONGO_USPROD_CONN:}` means "use the value called `MONGO_USPROD_CONN`, or empty if there isn't one". The value comes
from your environment variables or from `application-local.yml`. If a value is empty, that part of the prod is simply
not checked: no Mongo string means no Mongo checks for that prod, and no Grafana address means no Grafana checks.

The UATs (`uat`, `swbcuat`) are in the list but switched off, so red on the TV always means a **client-facing** problem.

---

## 9. How it talks to Mongo

### 9.1 The basics

- **One connection per prod**, opened at startup and reused. It never opens a new connection for each question.
- **Read-only.** It only searches (`find`), counts and summarises (`aggregate`), and lists indexes. It never writes,
  updates or deletes.
- **At most 5 connections** per prod at once.
- It tells Mongo its name is **`pipeline-watcher`**, so database admins can see who is asking.
- **Every question is stopped by Mongo after 30 seconds** (DocTrace: 10 seconds). A slow query can never keep running
  on a prod. The check then fails for that run and tries again next time.
- It waits at most **15 seconds** to find a usable server and **15 seconds** to connect, and gives up on an answer
  after **60 seconds**.
- If the login fails, the board shows **"Mongo login failed"**. It never shows the username or password.

### 9.2 Secondary only, never the primary

The watcher must never add load to the primary, which the platform itself depends on. So:

1. It asks for the **secondary**, and only one that is no more than **2 minutes behind** the primary.
2. Every prod has exactly one secondary. If it's down or too far behind, the read **fails**. It does **not** quietly
   fall back to the primary; that prod's Mongo checks just show as failing.
3. Our prod addresses use `directConnection=true`. The replica set's internal server names only work inside the
   cluster, so we connect straight to one address. In that mode the Mongo driver **ignores** "secondary only" and
   reads from whatever server the address reaches. To stop that, the watcher adds its own filter (`SECONDARY_ONLY` in
   `EnvRegistry`) that refuses any server that isn't a secondary, in every mode.
4. If an address reaches the primary, every Mongo check on that prod shows **"Mongo address is the primary: reads
   refused, set a secondary's address"**. Fix: point that prod's address in `application-local.yml` at a secondary
   (several prods have a `mongodb-secondary.<prod>….infrrd.cloud` name) and restart.

### 9.3 The Mongo guard: pausing when Mongo struggles

If a prod's Mongo is in trouble, even small extra reads can make it worse. So the `mongo` check (13.10) reads two
numbers from Prometheus every minute and gives them to the **Mongo guard**:
- **replication lag**: the lowest value over the last 3 minutes,
- **lock queue**: the lowest value over the last 3 minutes.

"The lowest over 3 minutes" means the guard only reacts if the value stayed high for **all** of the 3 minutes.
While either is too high (lag above **60 s**, or more than **50** operations waiting), **every check that reads Mongo
is skipped** for that prod:
- The skipped checks keep their last result, so their issues stay on the board.
- A skip doesn't count as a failure (no back-off, no "check failing" row).
- An INFO row **"Watcher's Mongo checks paused"** says why.
- A reading older than 5 minutes is ignored, so a broken Prometheus can never block Mongo checks forever.

Why 60 seconds and not lower: lag of 10–20 seconds for a minute or two is normal on every prod. snprod spent 183
minutes above 10 seconds in one day, so a low limit would keep the watcher paused all the time.

---

## 10. How it talks to Grafana

### 10.1 Going through Grafana (the "datasource proxy")

Prometheus and Loki sit inside each prod's private network, so we can't reach them directly. Grafana can. So the
watcher **asks Grafana to pass the question on** and give back the answer:

```
watcher ──► Grafana ──► Prometheus   (numbers: queues, pods, disks, Mongo stats)
                   └──► Loki         (log lines)
```

That way the only things needed per prod are **Grafana's address and a Grafana login**.

Inside Grafana, Prometheus and Loki are known by an id (a "uid"). The watcher looks these up once per prod (by asking
Grafana for its list of data sources) and remembers them.

### 10.2 Logging in once, not on every request

The first version sent the username and password **with every request**: hundreds per minute. Grafana treated each
one as a login, and after a few failures it **locked the user out** for some minutes. That also locked people out of
Grafana in their browsers.

Now it works like a browser does:
1. **Log in once** per prod. Grafana gives back a **session cookie** (a temporary pass).
2. Every request after that shows only the **cookie**, not the password.
3. Grafana sessions last about **10 minutes**. A minute before that, the watcher **renews** the session. A renewal
   isn't a new login.
4. Only if renewing fails does it **log in again**.
5. If a login is **rejected**, it **stops calling that Grafana for 5 minutes**, so any lockout can expire instead of
   being renewed by retries. Checks show "Grafana login rejected (401); pausing calls…".

Even better: if DevOps creates a **read-only Grafana token** per prod (`GRAFANA_<ENV>_TOKEN`), the watcher uses it
instead. A token isn't a login, so a lockout can't happen.

### 10.3 Not overloading Grafana

- At most **3 requests at a time** per prod's Grafana. Others wait for a free slot, but never longer than their own
  timeout; then they fail with "Grafana busy: no free request slot…" and the back-off (11.3) takes over.
- A request is given up after **30 seconds** (log searches: **60 seconds**). Grafana itself stops proxied requests at
  30 seconds anyway.
- After a timeout, the watcher **throws away its open connections** to that Grafana and opens fresh ones. After a short
  network drop (e.g. the VPN reconnecting), old connections can be dead without anyone noticing; reusing them made
  every call time out for 30+ minutes once.

---

## 11. How checks are run (the scheduler)

### 11.1 The 15-second tick

`CheckRunner` wakes up **every 15 seconds** and goes through every prod × every check. For each pair it asks:

1. **Does this check apply to this prod?** E.g. Mongo checks need a Mongo connection; the SLA check needs a due-date
   setting.
2. **Is it due?** Has its interval (plus any back-off, 11.3) passed since it last started?
3. **Is it not already running?** The same check never runs twice at once for the same prod.
4. **For Mongo checks: is the Mongo guard happy?** (9.3)

If all are yes, the job goes to a pool of **16 worker threads** and runs in the background. The tick itself never
waits for a check, so one slow or broken prod never delays the others.

### 11.2 When a check finishes

- **Success** → its result goes to the status board (section 15).
- **Error** → the board stores a short, cleaned error message (never a username or password). **One** failed run is
  ignored on the board (it's almost always a network blip on our side) and only shows in the Checks list. After
  **2 failed runs in a row**, the prod shows a **"Check failing · <check>"** row. The check's last successful findings **stay** on the board, marked "last
  confirmed N min ago (check failing now)", so a problem doesn't vanish just because Grafana or Mongo was briefly
  unreachable.

### 11.3 Back-off: not hammering a broken prod

If a check fails **3 times in a row** for a prod, it waits longer before the next try: 2×, then 4×, then 8×… its
normal interval, but **never more than 15 minutes**. One success resets it.

Example for a 2-minute check: fail, fail, fail → wait 4 min → fail → wait 8 min → fail → wait 15 min → … → success →
back to every 2 minutes.

### 11.4 The kill switch

While the file `pipeline-watcher.paused` exists (next to where the service was started), **nothing runs**. It takes
effect within 15 seconds, and the page shows an amber **PAUSED** banner. It also survives a restart, since it's a file.

Ways to use it:
- create or delete the file by hand, or
- `POST /api/pause` to pause and `DELETE /api/pause` to resume.

Use it if the watcher ever looks like it's adding load to a prod.

### 11.5 Silent mode

New checks can be tried out without colouring the board. A check listed in `silent-checks` runs normally, but its
issues are turned into INFO, with "(silent mode, was warning)" in front. Once it has run for about 2 weeks without
false alarms, it's removed from the list and starts colouring the board like any other check.

---

## 12. What every check has in common

### 12.1 The shape of a check

Every check is one Java class that implements the `Check` interface:

| Method | What it says |
|---|---|
| `name()` | Its short name, e.g. `stuck-docs`. |
| `interval()` | How often it runs, e.g. every 5 minutes. |
| `appliesTo(env)` | Whether it can run for this prod (e.g. "needs Mongo"). |
| `usesMongo()` | Whether it reads Mongo (so the Mongo guard can pause it). |
| `run(env, now)` | Does the work and returns a `CheckResult`. |

A `CheckResult` holds:
- **findings**: the problems found right now. An empty list means healthy.
- **values**: a few numbers worth showing as trend lines even when healthy, e.g. `stuck = 0`.

A **finding** holds: severity, title, count, detail text, up to 20 document ids, Grafana links, and the first step.

### 12.2 Every check looks at the past, not just "since the watcher started"

Each check asks about a **time window**: "the last 30 minutes", "the last 24 hours", "the last 7 days". So right after
a restart the watcher already sees problems that started earlier.

### 12.3 "For N minutes" always means every minute of those N minutes

Many rules say "for 10 minutes" or "for 15 minutes". The watcher checks the condition **once per minute** over that
period and only fires if it was true **every** time. One bad minute never fires a rule.

In PromQL this is written as `count_over_time((condition)[15m:1m]) >= 15`: "of the 15 one-minute points, all 15 were
bad". An early version used a different formula that only looked at the bad minutes, so a single bad minute in 15 made
it fire. It flagged nodes that were being removed normally; that was caught when testing against the real prods.

### 12.4 Every issue says what to do first

Each finding carries a **first step**: written advice for the on-call person, shown in the issue's side panel. The
watcher itself never acts on it.

### 12.5 Every rule was tested on real data

Before a rule was added, its query was run on all 9 prods to check that the data exists there and that the rule isn't
noisy. The numbers quoted in section 13 ("found on…") come from those tests.

---

## 13. The 15 checks, one by one

| # | Check (name in code) | Runs every | Reads | Can turn the board |
|---|---|---|---|---|
| 1 | Stuck docs (`stuck-docs`) | 5 min | Mongo | red / amber |
| 2 | SLA risk (`sla-risk`) | 5 min | Mongo | amber |
| 3 | Failure spike (`failure-spike`) | 2 min | Mongo | red |
| 4 | LLM failures (`llm-failures`) | 2 min | Mongo | red |
| 5 | Module failures (`module-failures`) | 2 min | Mongo | amber |
| 6 | Queues (`queues`) | 1 min | Prometheus | red / amber |
| 7 | Pods (`pods`) | 2 min | Prometheus | red / amber |
| 8 | Logs (`logs`) | 5 min | Loki | red / amber |
| 9 | Infra (`infra`) | 2 min | Prometheus | red / amber |
| 10 | Mongo health (`mongo`) | 1 min | Prometheus | red / amber |
| 11 | Mongo slow queries (`mongo-slow`) | 15 min | Loki | amber |
| 12 | Intake (`intake`) | 15 min | Mongo | amber / red (silent for now) |
| 13 | Platform drops (`platform-drops`) | 5 min | Mongo | amber |
| 14 | Mongo indexes (`indexes`) | 1 h (reads every 6 h) | Mongo + Prometheus | never (page only) |
| 15 | NTP rates (`ntp`) | 1 h | Mongo | never (page only) |

Ideas behind checks 9–12, the first steps, DocTrace and the safety switches come from a colleague's design ("Wizrrd").

Each check below is described the same way: **in plain words**, **what it reads**, **the rule**, **what you see**,
**what to do first**, and, where useful, **why it's like this**.

---

### 13.1 Stuck docs: "Are documents sitting still?"

**In plain words:** find documents that haven't moved for longer than their current step should take.

**What it reads:** `document` and `audit`, every 5 minutes.

**The rule, step by step:**

1. **Find candidates** in `document`. A candidate is:
   - `IN_PROGRESS` and active (`isActive: true`),
   - **not a parent** (parents wait for their children, so they're always in progress),
   - **not waiting for a person** (not in a review sub-status),
   - **not under a page-classification model** (those are in-between records),
   - last changed **between 7 days ago and 20 minutes ago**. 20 minutes is the smallest stage limit, so anything newer
     can't be stuck yet.

   Oldest first, **at most 2,000**.
2. **Find each candidate's last step.** For each one (**at most 500 per run**), read its **newest `audit` record**.
   Its `moduleName` (e.g. `GENIE_VISION`) is the document's **stage**. A document with no audit records yet gets the
   stage `no_audit`.
3. **Decide.** "Last activity" = whichever is later: that audit record's time, or the document's `lastModifiedDate`.
   If the time since then is at least the stage's limit, the document is **stuck**. Limits: `OCROutputConsumer` 20 min;
   `GENIE`, `GENIE_VISION`, `BIBOT`, `BIBOT_VISION` 45 min; `TABL_GENIE` 60 min; everything else 30 min.
4. **Double-check the parent.** If a stuck document's parent is waiting for review, the child is waiting too, not
   stuck. It's dropped.
5. **Group by stage and report:**
   - **More than 5** stuck at the same stage → one 🔴 **"Docs stuck at <stage>"** row per stage.
   - **5 or fewer** at a stage → all of these, from all stages, go into **one** 🟠 **"Docs stuck"** row for the prod,
     e.g. "at KVP 1, TABL 3". Even one stuck document is worth a look, but one row per stage was too noisy (euprod once
     showed 6 rows for a single test client).

**What you see:** the count, the age of the oldest ("oldest idle 3 d 4 h"), the **clients** they belong to
("clients: Sedgwick-Vail 12, Acme 3"), up to 20 document ids, and a Grafana link to the services that logged about the
oldest stuck document. If the 2,000 / 500 limits were reached, the detail says "(partial scan)": only what was checked
is counted, so the real number may be higher.

**Trend number:** `stuck` (shown on the prod's tile and in the "Stuck docs · 24h" chart).

**What to do first:** trace the oldest document (click its id) to see the stage it waits at. Check that stage's
service: are its pods running, does its queue have consumers? Look for Queues or Pods issues for the same prod.
Documents resume on their own once consumers come back; replay only by runbook.

> **Careful:** "stuck at GENIE_VISION" means GENIE_VISION was the **last thing that happened**, not that GENIE_VISION
> is broken. Usually the step that should come **after** it never started.

---

### 13.2 SLA risk: "Will we miss a client's due date?"

**In plain words:** for clients who give each document a due date, warn when a document has used up most of its time
and is still in the pipeline.

**What it reads:** `document`, every 5 minutes. Only for prods with `sla-due-date-param` set: today only **swbcprod**,
field `optionalParams.DocumentDueDate`.

**The rule:**
- The same document filter as stuck docs (in pipeline, not a parent, not in review…), but only documents that have a
  due date.
- A document is **at risk** when **70%** of the time between "created" and "due" has passed and it's still in the
  pipeline. Example: created Monday 09:00, due Tuesday 09:00 (24 h). At Tuesday 01:48 (70% of 24 h = 16.8 h) it
  becomes at risk.
- Any at-risk document → 🟠 **"Docs at SLA risk"**, with up to 20 ids.

**Trend number:** `slaRisk`.

**What to do first:** trace the first document to see where it waits, and fix that first. If the due date will still
be missed, the CS team tells the client, with the number of affected documents.

---

### 13.3 Failure spike: "Are documents suddenly failing for a client?"

**In plain words:** some documents fail every day because of bad files. This check fires only when one client's
failures jump far above what's normal for that time of day.

**What it reads:** `document`, every 2 minutes.

**The rule:**
1. Count documents that became `PROCESSING_FAILED` in the **last 30 minutes**, per client.
2. Count the same for **the same 30 minutes yesterday**.
3. 🔴 **"Failure spike · <client name>"** when a client has **more than 5** failures **and** more than
   **3 × (yesterday + 1)**.

Examples:

| Now | Yesterday | 3 × (yesterday + 1) | Fires? |
|---|---|---|---|
| 4 | 0 | 3 | No: not more than 5 |
| 8 | 0 | 3 | **Yes** |
| 8 | 2 | 9 | No: not more than 9 |
| 40 | 10 | 33 | **Yes** |

"+1" is there so a client with 0 failures yesterday needs more than 3, not just more than 0.

**What you see:** the count, yesterday's count, 5 of the failed documents (to trace), and links to the services that
logged errors for them.

**Trend number:** `failed30m` (all clients together; shown on the tile and in the "Failures (30 min) · 24h" chart).

**What to do first:** trace one failed document to see which step failed and why. Then check that step's logs, and
whether a deploy or a config change for this client just happened.

---

### 13.4 LLM failures: "Is an AI model failing?"

**In plain words:** many steps call AI models. If a model starts failing (the provider is down, a key expired, rate
limits), every document that needs it fails.

**What it reads:** `llm_audit`, every 2 minutes.

**The rule:**
- For the **last 10 minutes**, per model: total calls and failed calls (`isFailed: true`).
- 🔴 **"LLM failing · <model>"** when **more than 20%** of the model's calls failed **and** it had at least **20 calls**.
  The minimum stops "1 failure out of 2 calls" from firing.

**What you see:** the percentage and number of calls, and links to the services that logged the model's name. Several
services call models, so the link isn't fixed to one service.

**Trend numbers:** `llmCalls10m`, `llmFailRate`.

**What to do first:** check the provider's status and rate limits. If the model has a fallback model configured, make
sure it's being used. If a prompt or config change just went out, roll it back.

---

### 13.5 Module failures: "Is one pipeline step failing a lot?"

**In plain words:** count failures per step. A step failing far more than usual usually means that step is broken.

**What it reads:** `audit`, every 2 minutes.

**The rule:**
- The **last 15 minutes**: failed audit records (`isFailed: true`) per module, **only records that belong to a
  document**. Training jobs also write failed records, but with no document; they don't affect clients (they were
  ~180 failures per 15 minutes on auprod and euprod), so they're skipped.
- 🟠 **"Module failing · <module>"** when one module failed **more than 10** times.

**What you see:** "N failed audit rows across M docs in 15 min", up to 20 document ids, and links.

**Trend number:** `moduleFailures15m`.

**What to do first:** trace one of the documents to read the module's error. Check the module's pods and logs, and
whether a deploy or config save came just before.

**Note:** this is a **window** rule. Once new failures stop, the row resolves, even if the documents that already
failed are still failed. That's expected; the row's job is to say "it's failing right now".

---

### 13.6 Queues: "Is any queue not being read?"

**In plain words:** look at every RabbitMQ queue and spot the ones where work piles up.

**What it reads:** Prometheus (RabbitMQ numbers), every minute. Queues listed in the prod's `ignored-queues` are
skipped (usprod: `celery`, `classification-correction-input`, `ally-harness-audit-request`).

**The rules:**

| Question | Result |
|---|---|
| Does the queue have messages waiting, with **zero consumers at every minute of the last 10**, and did it have a consumer at some point in the **last 7 days**? | 🔴 **"No consumers · <queue>"** |
| Has the queue had **more than 50 messages at every minute of the last 30**, and is it **still growing**? | 🟠 **"Queue not draining · <queue>"** |
| Do consumers hold messages **without finishing them (unacked) for 15 minutes**, while **500+** wait? | 🟠 **"Messages unacked · <queue>"** (hung workers) |
| Has a **dead-letter or retry** queue (name contains `.dlq`, `-dlq`, `dead` or `retry`) held messages for 10 minutes? | 🟠 **"Dead-letter / retry · <queue>"** (something keeps failing) |

**Why "had a consumer in the last 7 days":** some old, unused queues hold one forgotten message forever. Without this
condition, caprod, euprod and rkt2prod would be red all the time. It has to be long, though: a 24-hour version hid a
snprod queue whose consumer had been dead for over a day.

**Why "not draining":** a queue can have consumers that are connected but stuck. The consumer count looks fine, but
nothing moves. This rule catches that.

**Trend number:** `queueReady` (total messages waiting).

**What to do first:**
- No consumers: check the consumer deployment. Is it scaled to 0, crash-looping, failing to pull its image? An
  "Autoscaler failing" issue for it is a common cause. Documents resume on their own once consumers return.
- Not draining: consumers are up but too slow or stuck. Check their logs and restarts; restart by runbook if hung, or
  raise the max number of pods.
- Unacked: likely hung workers. Check the logs; restart by runbook (unfinished messages go back on the queue).
- Dead-letter: find why the messages fail in the flow's logs; check the playbook before replaying anything from it.

---

### 13.7 Pods: "Are services crashing?"

**In plain words:** watch every service's pods for crashing, being killed for memory, restarting, running out of
memory soon, or missing.

**What it reads:** Prometheus (Kubernetes numbers), every 2 minutes, only the namespaces in `pod-namespaces`.

Pods are grouped by **service** (the pod name without its random ending), so 50 crashing copies of one service show as
**one** row.

| Rule | Result |
|---|---|
| The service's pods were in **CrashLoopBackOff** at every minute of the last 5 | 🔴 "Crash loop · <service>" |
| A pod's last kill reason is **OOMKilled** **and** it restarted in the last 30 min | 🔴 "OOMKilled · <service>" |
| **3 or more restarts** in 30 minutes, for any reason | 🟠 "Restarting · <service>" (not shown again if already a crash loop or OOM row) |
| **Java heap above 90%** for 15 minutes | 🟠 "Heap high · <service>": a warning before it's killed |
| A deployment is **missing pods** at every minute of the last 10 | 🟠 "Pods unavailable · <deployment>" |

**Why OOMKilled also needs "restarted in the last 30 min":** Kubernetes remembers a pod's last kill reason for days. On
its own, an old kill would look new every time.

**Why there's no "memory above 90%" rule:** about 20 pods sit above 90% of their memory normally, and almost none of
them ever got killed.

**Trend number:** `podRestarts30m`.

**What you see:** a link to the service on the shared "Logs" dashboard, which shows its logs plus its restart, CPU and
memory charts for the last 6 hours.

**What to do first:**
- OOMKilled: look for a very large document or a memory leak in the logs before the kill. Raise the memory limit
  (values PR) if it's simply too small. If a new image went out just before, roll back.
- Crash loop / Restarting: read the last log lines before each restart. If a new image or config went out just before,
  roll back. Unfinished messages go back on the queue, so documents aren't lost; but see 13.13 for the exception.
- Heap high: look for a large document or a leak; restart by runbook if it's stuck.
- Pods unavailable: find why pods can't start (image, no space on the nodes, failing health check).

> **Tip:** the "current memory" chart can look low even for a pod that was OOMKilled. Memory is sampled every 15
> seconds, and a spike that kills the pod can happen between two samples.

---

### 13.8 Logs: "Are services logging errors?"

**In plain words:** read the error lines every service printed, recognise the known ones, count them, and spot brand
new ones.

**What it reads:** Loki, every 5 minutes: the **last 15 minutes of ERROR lines** from the namespaces in
`log-namespaces`, **at most 5,000 lines** per prod.

**Step by step:**

1. **Noise is removed inside Loki.** Known harmless lines (the error list's IGNORE entries, e.g. `Session expired`,
   ~66,000 per hour on auprod) are excluded in the query itself, so they're never even downloaded. Only lines with the
   whole word `ERROR` are kept.
2. **Each remaining line is compared with the error list** (`ErrorCatalog`, section 14). The first entry that matches
   wins.
   - **Known error, CRITICAL or WARNING, at or above its limit** → 🔴 or 🟠 with the error's title, e.g.
     "Azure OCR failing".
   - **Known error below its limit, or INFO** → an INFO item in "Recurring errors" with its count.
3. **Unknown errors** are turned into a **fingerprint**: the message with ids, numbers and JSON removed, plus the
   service name. So "Failed for doc 3f2a… after 3 tries" and "Failed for doc 77bc… after 5 tries" count as the same
   error. If a fingerprint was **not seen in the last 7 days** and appears **10+ times** in 15 minutes →
   🟠 **"New error · <service>"**. New errors like this usually come from a fresh deploy.
4. **Document ids** are taken only from places that clearly hold a document id:
   - the document field of the Python log prefix,
   - `docId:<id>` in Java logs,
   - ids ending in `_document-N` (optionally `_split-N`),
   - an id right after the word "document", "documentId" or "docId".

   Any other id, e.g. a model training id, is ignored.

**Learning what's normal:** the "seen" fingerprints are kept in memory. On its first run per prod, the check reads the
**last 6 hours** of errors (in 30-minute pieces, because one 6-hour query is too slow for Grafana) to learn them.
Without this, every old error would look new after a restart.

**If 5,000 lines were reached**, counts say "(sampled)": the real number is higher.

**Grafana links:** one per service that logged the error (up to 3, busiest first), filtered to those error lines, over
the time the lines were logged ±5 minutes.

**Trend number:** `errorLines15m`.

**What to do first (new error):** trace one of the document ids to see the impact. If it's a real, recurring error,
add it to `ErrorCatalog` with its meaning, so it's recognised next time (see 25.2).

---

### 13.9 Infra: "Is the cluster itself healthy?"

**In plain words:** problems below the services: machines, disks, autoscalers, web errors.

**What it reads:** Prometheus, every 2 minutes.

| Rule | Result | Found on 2026-10-28 |
|---|---|---|
| A pod can't start: **ImagePullBackOff**, ErrImagePull, bad config, bad image name, for 5 min | 🔴 "Can't start · <pod>" | none |
| A **node not ready** for 15 min **and not cordoned** | 🟠 "Node not ready · <node>" | none (see below) |
| A node under **memory / disk / PID pressure** for 5 min | 🟠 "DiskPressure · <node>" (etc.) | none |
| A **disk (PVC)** above **85%** used | 🟠 "Disk filling · <pvc>" | auprod, euprod, rkt2prod Mongo disks (86–89%) |
| …above **90%**, or **full within 7 days** at the last 24 hours' growth | 🔴 "Disk filling · <pvc>" | swbcprod Mongo disks 94–96% |
| A **KEDA autoscaler** erroring for the whole last 30 min | 🟠 "Autoscaler failing · <scaler>", with how many of the last 168 hours it erred | 4 erroring all week |
| **HTTP 5xx** above 2% (and 10+ errors) in 10 min, per service | 🟠 "HTTP 5xx · <service>" | none |
| A queue **consumer throwing** on more than 5% of messages (10+) in 10 min | 🟠 "Consumer errors · <queue>" | none |
| **401/403** jump: 50+ in 10 min **and** more than 3× the same 10 min last week | 🟠 "401/403 spike" | none |
| **CPU throttled** more than 25% of the time for 15 min | ⚪ INFO, one row "CPU throttled" listing the services | 5 services on usprod, 2 on auprod |
| Autoscaler **at its max** for 15 min | ⚪ INFO, one row "At max replicas" listing them | none |

**Why nodes need 15 full minutes and "not cordoned":** when the autoscaler removes a machine, it shows "not ready" for
1–4 minutes before it disappears (rkt1prod: 66 such machines in 7 days). A cordoned machine is being emptied on
purpose.

**Why the Mongo exporter is left out of CPU throttling:** its `metrics` container is throttled in every prod; it's
harmless.

**What to do first:**
- Can't start: usually a bad image tag or a missing secret. Revert the image change or fix the secret.
- Node / pressure: DevOps.
- Disk filling: DevOps expands the volume or frees space. **A full Mongo disk stops all writes.**
- Autoscaler failing: the scaler can't read its trigger (queue, metric or credentials). Until it's fixed, the service
  won't scale with load.
- HTTP 5xx / consumer errors: check that service's logs and whether a deploy just happened.
- 401/403: the card lists the top endpoints, and the first step follows the top one. If it is a UI login call (`/saml/...`, `/metabase-proxy/...`), a user's single sign-on session expired or is looping: fine if it stops in ~30 min, otherwise check the SAML / identity provider setup (for example, an expired certificate). If it is an API call (such as document upload), a client is using an expired key: the CS team contacts the client, and no platform change is needed.

---

### 13.10 Mongo health: "Is the database healthy?"

**In plain words:** check the replica set (primary, secondary, arbiter) from the Mongo exporter's numbers.

**What it reads:** Prometheus, every minute.

| Rule | Result |
|---|---|
| Secondary **more than 30 s behind** at every minute of the last 5 | 🔴 "Mongo replication lag" |
| **No secondary** at all | 🔴 "Mongo secondary missing": no failover, and the watcher's own Mongo reads fail |
| **No healthy primary** | 🔴 "Mongo has no primary": every write fails |
| A member (primary, secondary or arbiter) reported **unhealthy** | 🔴 "Mongo member down · <member>" |
| More than **50 operations waiting** on the lock for 5 minutes | 🟠 "Mongo lock queue" |
| The Mongo guard has paused the watcher's Mongo checks | ⚪ INFO "Watcher's Mongo checks paused" |

It also:
- feeds the **Mongo guard** (9.3), and
- collects the numbers for the **Mongo health page** (section 19).

**Trend number:** `mongoLagSeconds`.

**What to do first:** DevOps checks the replica set (members, disk, network). For a lock queue, find the heavy
operation (Mongo's current operations or the slow-query log name the service); DevOps if it's not ours.

---

### 13.11 Mongo slow queries: "Did the database suddenly get slow?"

**In plain words:** Mongo logs a "Slow query" line for every query that takes over 100 ms. Count them and compare with
normal.

**What it reads:** Loki (namespace `base`), every 15 minutes.

**The rule:**
1. Find the **primary**'s pod (from the exporter's `mongodb_mongod_replset_my_state == 1`). Only the primary's lines
   count, because that's where the applications' queries run. A secondary's slow lines are mostly replication copying
   writes (swbcprod: 6,447 per hour on a secondary vs 36 on the primary). If the primary is unknown, all pods count.
2. Count "Slow query" lines in the **last 15 minutes**, the same 15 minutes **yesterday**, and **a week ago**.
3. 🟠 **"Mongo slow queries jumped"** when there are **200+** lines **and** more than **3×** both yesterday and last
   week. The level swings a lot (usprod went from 2,589 to 120 in a day), so only a clear jump fires. The row names
   the top 3 collections.
4. Queries that **read a whole collection** (`COLLSCAN`, no index) in the last hour → ⚪ INFO "Mongo collection
   scans", with the collections.

Right after the primary changes to another server, the comparison uses the new primary's past (when it was a
secondary), so one false jump is possible.

**Trend number:** `mongoSlow15m`.

**What to do first:** look at the top collection: usually a missing index or a new heavy query. The log line's
`appName` names the service that sent it.

---

### 13.12 Intake: "Has a client stopped sending?"

**In plain words:** when a client stops sending documents, nothing fails, so no other check notices. This one compares
each client's uploads with what's normal for that day of the week and hour.

**What it reads:** `document`, every 15 minutes.

**The rule:**
1. Count **uploads** per client in the **last 2 hours**. An upload = a top-level document (no `parentDocumentId`).
   Children are left out because their number depends on page counts.
2. Count the same **2 hours on each of the last 3 weeks** (same weekday, same time).
3. "Usual" = the **median** of those 3 numbers (the middle one), so one unusually busy or quiet week doesn't count.

| Rule | Result |
|---|---|
| A client usually sends **30+** in that window, and now sends **less than 30%** of usual | 🟠 "Intake drop · <client>" |
| The whole prod drops like that | 🔴 "Intake drop · all clients" (our intake itself may be down) |
| A client sends **more than 3× its usual**, and at least 100 | ⚪ INFO "Intake spike · <client>": expect longer queues |

Example: a client sent 120, 90 and 100 in the same 2 hours on the last 3 Mondays. Usual = 100. Today 25 → below 30
(30% of 100) → "Intake drop".

**This check is silent for now** (`silent-checks`): its issues show as INFO until it has proven quiet for about
2 weeks.

**Trend number:** `uploads2h`.

**What to do first (drop):** the client may have stopped sending (their outage, an expired API key, a stopped file
job). First check that our intake is healthy (gateway and file-handler logs), then the CS team checks with the client.

**Dropped from the original design:** "callback failing per client". The field it relied on
(`isCallbackSuccess: false`) was never set in 2 weeks on usprod; it's only ever `true` or missing. Failed callbacks
still show up as "Module failing · CallbackHandler" (13.5).

---

### 13.13 Platform drops: "Did a crash make a good document fail?"

**In plain words:** single failed documents are normal (bad client files). But one kind of single failure is always
**our** fault: a document failed only because a pod crashed while working on it. This check finds those, because each
one is safe to replay.

**How it happens:**
1. A pod is working on a document.
2. The pod crashes or is restarted (e.g. OOMKilled).
3. RabbitMQ sees the job wasn't finished and **redelivers** it.
4. Sometimes the orchestrator refuses the second copy and fails the document with **"Skipping redelivered message"**.
5. The file was fine; the document is now `PROCESSING_FAILED`.

**What it reads:** `audit` and `document`, every 5 minutes.

**The rule:**
1. Find failed audit records in the **last 24 hours** whose error message contains "Skipping redelivered message".
2. To keep each query small, it reads only the **new** part each run (from where the last run stopped, minus 2 minutes
   in case records arrive late). After a restart it reads the 24 hours in **1-hour pieces**. (A single 24-hour query
   timed out on auprod, which has ~17,000 failed audit records a day.)
3. Keep only documents that are **still `PROCESSING_FAILED`**. Most redeliveries recover by themselves (swbcprod, 28 Oct
   → 4 Nov: 170 documents hit it, 1 ended failed), so those don't count.
4. 🟠 **"Docs dropped by the platform"** from **1 document**, with the ids and the steps where it happened.

**Why it exists:** on 3 Nov 2026, splitter pods were OOM-killed and one document failed. The Pods row fired, but
nothing said a document had been lost.

**When the row goes away:** as soon as the documents are replayed (they're no longer failed), or after 24 hours.

**Trend number:** `platformDrops24h`.

**What to do first:** check the Pods row for an OOMKilled or restart around the same time, then replay the documents
(by runbook).

---

### 13.14 Mongo indexes: "What indexes do we have, where do prods differ, and which are unused?"

**In plain words:** keep a list of every index in every prod, so we can compare prods and find indexes nothing uses.
This check **never puts anything on the board**; it only fills the indexes page (section 20).

**What it reads:**
- From Mongo (secondary), every **6 hours**: each collection's indexes (`listIndexes`) and their sizes (`$collStats`
  storage numbers). Both are descriptions of the data, not the data: **no documents are read**. At most 500
  collections per prod.
- From Prometheus, if available: how many times each index was used.

The check is due every hour but skips until 6 hours have passed since its last good read. So after a restart, the page
fills within about 30 minutes, and Mongo is still only asked every 6 hours.

**Differences between prods:** for every collection that 2+ prods have, an index (same keys and options; the name
doesn't matter) that some prods have and others don't. Usually that means an index change was applied to some prods
but not all.

**Unused indexes, and why it's harder than it looks:**
- Mongo counts index use **separately on each server**, starting from that server's last restart.
- The applications read from the **primary**. The watcher reads only the **secondary**. If the watcher asked its
  secondary, it would see almost no use and call nearly every index "unused", which is wrong and dangerous.
- So usage must come from the Mongo exporter in Prometheus (`mongodb_indexstats_accesses_ops`), which covers every
  server. **This is switched off on every prod (checked 6 Nov 2026)**; DevOps can switch it on by adding
  `--collector.indexstats` to the exporter.
- Until then, every index shows **unknown**. It never shows a false "unused".

**Verdicts:**

| Verdict | Meaning |
|---|---|
| **used** | read at least once since the counters started |
| **unused** | 0 reads, with **30+ days** of counting (counters restart whenever Mongo restarts) |
| **too early** | 0 reads, but less than 30 days of counting: could be a monthly job |
| **keep** | `_id`, unique and TTL indexes: they do their job without being read, so they're never flagged |
| **unknown** | no usage numbers available |

The page only **suggests**. Dropping an index is a decision made with DevOps, after checking the code and rare jobs.

### 13.15 NTP rates: "How many documents go through with no human touch?"

**In plain words:** for each client we report NTP for, count per day how many documents needed **no human
correction**, and show the rate on the NTP rates page (section 20.2). This check **never puts anything on the board**.

**Words:** **NTP** = "no touch processing": the document's data was good enough that nobody had to fix it. The
higher, the better for the client (fewer people needed) and for us (the models are doing their job).

**Each client has its own definition**, taken from the account team's own query, so our number matches theirs:

| Method (`method` in settings) | Used for | A document counts as NTP when… | Out of… |
|---|---|---|---|
| `ntp-flag` | Ascensus (usprod) | it has `isNTPDocument: true` | completed (`PROCESSING_COMPLETED`), active documents |
| `no-correction` | SWBC Mortgage, SWBC Auto (swbcprod) | its `subStatus` is "No correction needed" (the reviewer **skipped** it) | child documents (not the parent file) that reached a review outcome or are waiting for one, split into **NON-LIST** (`splitLevel` 1) and **LIST** (`splitLevel` 2) |

**What it reads:** from Mongo (secondary), every **hour**: the `document` collection, **last 30 days** by
`createdDate`, grouped per UTC day. The only change from the account teams' queries is that time window (the SWBC
ones had none, which would read every document ever).

**Cost (checked 2026-11-16):** SWBC Auto, the busiest, reads ~56k documents through an index in about 5 seconds.

**Things that make the numbers move, so you don't misread them:**
- **Ascensus:** about 15–20% of completed documents every day have **no `isNTPDocument` flag at all**. The
  account team's query counts them as "not NTP", so we do too, and the page shows how many there are. Counting
  only flagged documents would give a much higher rate (about 96% instead of 79% for 1–11 Nov 2026), so always say which.
- **SWBC:** documents still waiting for review count as "not skipped". **Today's and yesterday's** rates are
  therefore lower than they will end up; the page stripes those bars.
- **Weekends:** few documents, so the rate jumps around. Those bars are faded.
- SWBC counts only the client's main API consumer (`consumerId`); a few uploads from other logins are left out on purpose.

**Why no alert yet:** a drop in NTP usually means a model or config change went wrong, which no other check sees.
But first we need a few weeks of numbers to know each client's normal swing, or the alert would be noise.

---

## 14. The error list (`constants/ErrorCatalog.java`)

A fixed Java list of **39 known error messages**. It was built from ~20,000 real error lines from the prods, our
knowledge base and the services' code.

Each entry has:
- **an id** (e.g. `crop-util-no-value`),
- **a pattern** to search for in the log line,
- **a service** (optional: only lines from that service match),
- **a level**,
- **a limit**: how many times in 15 minutes before it fires,
- **a title** (what you see on the board),
- **a short explanation** of what it means.

The list is checked **top to bottom**; the **first** entry that matches wins. So specific patterns must come before
general ones.

| Level | How many | What happens on the board |
|---|---|---|
| **CRITICAL** | 9 | Red once it reaches its limit. E.g. "Classification silently defaulting (Gemini failing)", "Pagination Lambda missing". |
| **WARNING** | 16 | Amber once it reaches its limit. E.g. "Azure OCR failing" (limit 15), "LLM rate limited (429) heavily" (limit 150). |
| **INFO** | 8 | Never coloured. Listed under "Recurring errors" with a count. E.g. "NER code bug (token_type)". |
| **IGNORE** | 6 | Removed inside the Loki query; never downloaded. E.g. `Session expired`. |

**Why an error moves between the left and right of the board:** a WARNING with limit 15 that happened 20 times shows
in "Firing now" (left). If the next run counts only 8, it's below its limit, so it moves to "Recurring errors"
(right). If it goes back above 15, it returns to the left.

**A count is lines, not documents.** "Azure OCR failing · 66" means 66 error lines in 15 minutes. One page can log
several lines while retrying, and many retries succeed in the end. Trace a few documents before assuming 66 failed
documents.

Explanations sometimes mention a ticket (e.g. IDCST-18908). These were typed in from our knowledge base; the service
doesn't look anything up in Jira.

---

## 15. Issues, colours and history (the status board)

`StatusBoard` is the service's memory of what's going on.

### 15.1 How an issue is named

Each issue has a **key**: `prod|check|title`, e.g. `auprod|stuck-docs|Docs stuck at TABL_GENIE_VISION`. The key is how
the board recognises "the same issue" from one run to the next, and what acknowledgements attach to. The count isn't
part of the key, so "9 stuck" and "12 stuck" are the same issue.

### 15.2 What it remembers about each issue

- **First seen:** when a check first reported it. Saved to a file every minute, so a restart doesn't make a 5-day-old
  issue look brand new. "First seen" means first seen **by this service**, not when the problem really started.
- **Last seen:** the latest time it was reported.
- **Resolved:** when the check runs **successfully** and doesn't report the issue any more, it moves to the
  **Resolved** list (kept 24 hours). INFO items coming and going aren't listed there. Each resolved issue keeps the
  **document ids it last listed**; click one to DocTrace it and see where that document is now.
- **Still there while the check fails:** if the check can't run (Grafana or Mongo unreachable), its issues stay in
  "Firing now" with "· last confirmed N min ago (check failing now)", plus one **"Check failing"** row for the prod
  (or "N checks failing"). This happens only after **2 failed runs in a row**; a single failed run keeps the last
  result as it was and never reaches the Resolved list.

Many rules look at a recent window (e.g. module failures in the last 15 minutes). Such an issue resolves once new
failures stop, even if the documents that already failed are still failed. "Resolved" means "the rule no longer
fires", not "every document was fixed".

### 15.3 A prod's colour

| Tile | When |
|---|---|
| ⚪ NOT CONFIGURED | No Mongo and no Grafana set up for this prod |
| ⚪ STARTING | No check has finished yet |
| ⚪ NO DATA | **Every** check for this prod is failing: we're blind there. A red "No data from env" row also appears. |
| 🔴 CRITICAL | At least one red issue that nobody has acknowledged |
| 🟠 WARNING | At least one amber issue (including "check failing") that nobody has acknowledged |
| 🟢 HEALTHY | Nothing of the above. INFO items never count. |

### 15.4 Client and model names

Issues and DocTrace show the client's name from `account_config.accountName` (and model names from
`user_model.modelName`), loaded once an hour per prod. If a name can't be found, the first 8 characters of the id are
shown.

### 15.5 Trend lines

Each check also reports a few numbers (the "trend number" in each check's section). The board keeps 24 hours of these
**in memory**, so they start empty after a restart and fill up again as checks run.

---

## 16. Acknowledging an issue

"Acknowledge" (ack) means **"I know about this, someone is working on it"**. It:
- takes the issue out of "Firing now" (it's then listed at the bottom of the page instead), and
- stops it from colouring the prod's tile.

Rules:
- You must give your **name**, a **reason**, and **how long**: 1 hour, 4 hours, 24 hours or 3 days (maximum 7 days
  through the API).
- An ack **always ends** on its own:
  - when its time is up, or
  - when the issue gets **worse**: it turns red after being acked as amber, or its count **doubles** (e.g. acked at 6,
    now 12). It then comes back with a **REOPENED** tag.
- Acks are saved in `pipeline-watcher-acks.json`, so a restart doesn't lose them.
- Only red and amber issues can be acked. INFO can't.
- You can un-acknowledge from the issue's panel.

Ack an issue only when someone really is on it, and write a reason someone else can understand later ("waiting for
DevOps to expand disk, ticket DEVOPS-123").

---

## 17. The dashboard page

Address: **`http://localhost:8530/pipeline-watcher/`**. It asks the service for new data every **30 seconds**.

### 17.1 What you see

```
┌───────────────────────────────────────────────────────────────────────────────────────┐
│ Pipeline Watch   [Mongo health]  [Only since service start]  [Resolved / Checks]  trace│
├───────┬───────┬───────┬───────┬───────┬───────┬───────┬───────┬───────┐               │
│usprod │swbc   │auprod │euprod │caprod │rkt1   │rkt2   │snprod │arkprod│  ◄ tiles      │
│healthy│critic.│warning│ ...   │       │       │       │       │       │               │
├───────┴───────┴───────┴───────┴───────┴──┬────┴───────┴───────┴───────┴───────────────┤
│ FIRING NOW                               │ Stuck docs · 24h   Failures (30 min) · 24h │
│ 🔴 swbcprod · Docs stuck at TABL  9  2h  │ (small charts per prod)                     │
│ 🟠 auprod · Module failing · OCR  14 5m  │                                             │
│                                          │ INFO · recurring errors & silent checks     │
│                                          │ usprod · NER code bug   120                 │
├──────────────────────────────────────────┴─────────────────────────────────────────────┤
│ Acknowledged: auprod · Disk filling (by …, until 18:00, "DevOps expanding")            │
└────────────────────────────────────────────────────────────────────────────────────────┘
```

- **Top:** one **tile per prod** with its colour and two numbers: documents **stuck** now and documents **failed** in
  the last 30 minutes. A red tile pulses.
- **Left, "Firing now":** problems to fix now. Red first, then by count. Each row shows the prod, what's wrong,
  **since when**, and how many. When nothing is firing it says "All environments healthy".
- **Right:** context. **Trend lines** for stuck and failed documents per prod, and **"Info"**: known chronic errors,
  INFO findings (e.g. CPU throttling) and issues from silent checks, with counts.
- **Top right (desk only):** the **trace box**: pick a prod, paste a document id or request id, press Enter.
- **Bottom:** acknowledged issues and who acknowledged them.
- **"Mongo health" button:** its dot shows the worst prod on the Mongo health page, e.g. "Mongo health · 1 critical".
  On the TV it only appears when something is wrong.

### 17.2 What you can click

| Click | What happens |
|---|---|
| An issue (or an info item, or an acked item) | A **side panel** opens: count, first seen, last seen, the **first step**, the full explanation, Grafana links, **document ids** (click one to trace it, or "copy all"), and the Acknowledge / Un-acknowledge form. |
| A document id, or the trace box | **DocTrace** opens (section 18). "← back" returns to the issue. |
| A prod's tile | The page shows only that prod. Click again to show all. |
| "Resolved / Checks" | A panel with issues fixed in the last 24 hours, and any checks that are failing right now (with their error). |
| "Only since service start" | Hides issues and recurring errors first seen before the service started, and says how many are hidden. Tiles and trend lines don't change: it's a **view filter**, not a change to detection. Useful after a restart to see only what's new. |

After **2 minutes without any mouse or keyboard input**, the side panel and the prod filter close by themselves, so the
TV always goes back to the normal view.

If the page can't reach the service for **3 minutes**, a red **"Data is stale"** banner appears, so a frozen screen
never looks healthy.

### 17.3 Grafana links

Most issues come with **"Open in Grafana"** links: in the side panel, and as a small "Grafana ↗" button on the row
(not on the TV).

A link opens the shared **"Logs" dashboard** (the one developers already use; it has the same id in every prod) with the
namespace, service and log filter already filled in. It's a dashboard rather than Grafana's "Explore" page because the
shared Grafana account is a **Viewer**, and Viewers can't open Explore.

Times in a link are **fixed and in UTC** (e.g. `from=2026-10-27T18:30:00.000Z`), never "the last hour", so the link
still shows the right lines hours later or after the issue is resolved. The link's label shows the window, e.g.
"llm-predictor errors · 27 Oct 14:05 → 15:05 UTC".

| Issue | The link opens | Time window |
|---|---|---|
| Log error (known or new) | each service that logged it (up to 3), filtered to those lines | first to last matching line, ±5 min |
| Queue | `core` logs mentioning the queue's name | the 6 h before it was found |
| Pods | that service's logs plus its restart / CPU / memory panels | the 6 h before it was found |
| Stuck docs | the services that logged the oldest stuck document | 30 min before it last moved → 3 h after |
| SLA risk | the services that logged the first at-risk document | the 24 h before it was found |
| Module failures | the services that logged errors for the failed documents | the hour before it was found |
| LLM failures | the services that logged the model's name | the hour before it was found |
| Failure spike | the services that logged errors for the client's failed documents | the hour before it was found |
| Platform drops | the services that logged errors for the dropped documents | the last 24 h |

**Which service a document link opens.** The dashboard shows one service at a time. So for document issues (and
DocTrace) the watcher first asks Loki **which services logged ERROR lines containing those document ids** (looking
back at most 24 hours):
1. If some did, it links up to 3 of them, busiest first, with the **orchestrator last**: the orchestrator logs every
   failure too, but only as the messenger, so the real source should come first.
2. If none logged an error, it links the services that logged the ids at all.
3. If none did (e.g. the logs have expired), it links the orchestrator.

The answer is remembered for 10 minutes, so each run doesn't ask Loki again. Example (usprod): a document that failed
at NER links to `core/ml-predictor` first, then `orch/orchestrator`.

### 17.4 Special addresses

Add these to the end of the dashboard's address:

| Address ends with | Effect |
|---|---|
| `?kiosk=1` | **TV mode:** no buttons, no mouse pointer, fits the screen (at most 12 problems and 6 recurring errors, plus "+ N more"). |
| `?issue=<key>` | Opens that issue's panel straight away. |
| `?env=usprod` | Shows only usprod. |
| `?view=history` | Opens the Resolved / Checks panel. |
| `?since=start` | Starts with "Only since service start" switched on. |
| `?trace=usprod:<id>` | Opens DocTrace for that document. |

Without `?kiosk=1`, the page scrolls normally and shows everything.

---

## 18. DocTrace: following one document

**In plain words:** paste any document id or request id, and DocTrace tells you where the document is, every step it
went through, what failed, and what to do.

**How to open it:** the trace box on the dashboard, clicking any document id in an issue, or `?trace=<prod>:<id>`.

**What it reads** (from the prod's Mongo secondary, at most 5 small queries, each stopped after 10 seconds; at most 30
traces a minute in total):

1. **The document:** status, sub-status, client, model, created, last change, parent, STP, callback, replay.
   If you gave a **request id**, it traces that request's top-level document and lists the others.
2. **Its timeline:** its `audit` records (up to 5,000, plus always the newest), turned into **one row per step**:
   - Steps that run once **per page** are folded into one row, e.g. "ConvertPdfToImageHandler · 663 pages ·
     648 ms–20.0 s, avg 10.3 s, slowest page-663".
   - The same step seen again **more than 10 minutes later** (a retry or replay) gets its own row.
   - **Failed steps are red**, with up to 5 failed pages and their error message.
   - Example: a 663-page usprod document had 2,016 audit records; the timeline shows 6 rows.
3. **Its children**, if it's a parent: each child's status (up to 100; click one to trace it).

On top it writes a **verdict** in plain words:

| Verdict | When |
|---|---|
| "Failed at CHKB: <error>" | `PROCESSING_FAILED`; names the first failed step |
| "Completed · but these steps failed: CHKB" | finished, but a step failed on the way (its output may be missing) |
| "Waiting for human review (To be reviewed)" | in a review sub-status: not stuck |
| "Parent document: 12 children, 3 not completed" | a parent: trace a child |
| "Stuck after GENIE_VISION for 5 d 3 h (limit 45 min)" | the same stuck rule as the stuck docs check |
| "In progress, last step OCR 4 min ago" | moving normally |

Plus a **first step**, and Grafana links to the services that logged errors for this document (17.3).

**How long a trace takes:** the Mongo part is about 1 second. Finding which services logged the document asks Loki 1–2
questions (about 8 seconds each on auprod); that lookup gets at most **12 seconds**, after which the orchestrator link
is used instead. The answer is remembered for 10 minutes, so a second trace of the same document takes about 1 second.
The page shows the seconds while it waits and gives up after **45 seconds** with a **Retry** button.

**Safety:** it never reads extracted values, file names or document content. The id is checked first (letters,
digits and `_ . : -` only, 6–160 characters), so nothing but an id can reach Mongo.

---

## 19. The Mongo health page

Address: `/pipeline-watcher/mongo.html` (the "Mongo health" button on the dashboard).

**One card per prod**, worst first, showing:

| Row | Meaning |
|---|---|
| Members | each server with its role (PRIMARY, SECONDARY, ARBITER) and ✓ healthy / ✗ down |
| Replication lag | how far the secondary is behind now, and the maximum in the last hour |
| Lock queue | operations waiting now |
| Connections | open and free connections on the primary |
| Operations / s | queries, inserts, updates… per second on the primary (last 5 min) |
| Latency (avg) | average read and write time on the primary (last 5 min) |
| Oplog window | how long the secondary could be offline and still catch up without a full copy (amber under 6 h) |
| Last restart | how long ago the most recently restarted server started (amber under 1 h) |
| Slow queries (15 min) | now vs yesterday vs last week (from 13.11) |
| Data disks | % used, and "full in ~N d" at the last 24 hours' growth (shown only if under a year) |

**Colours** use the same limits as the board's rules: no primary or secondary, a member down, lag over 30 s for 5 min,
lock queue over 50 for 5 min, a disk 90%+ used or full within 7 days (amber above 85%). A card with no data for 5
minutes shows "No data" (grey).

The numbers are collected by the `mongo` check every minute (slow queries every 15 minutes) and kept in memory, so
**opening the page adds no load** on the prods. It refreshes every 30 seconds.

There's an **Indexes** button at the top, which opens the indexes page.

---

## 20. The indexes and NTP rates pages

### 20.1 The indexes page

Address: `/pipeline-watcher/indexes.html` (the "Indexes" button on the Mongo health page). Filled by check 13.14.

It has three parts:

1. **A card per prod:** number of collections and indexes, total index size, number of unused indexes (and their size),
   and when it was last read. Click a card to choose that prod for part 3. If the last read failed, the card says why
   (the older data is still shown).
2. **Differences between prods:** a table of collection, index (keys and options), which prods have it, and which are
   missing it. There's a search box.
3. **The index table** for the chosen prod: collection, number of documents, index name, keys, options (unique,
   sparse, TTL, partial), size, number of reads, and the verdict. You can search, show **unused only**, or sort
   **largest first**. A line above the table says where the usage numbers come from, or why there are none.

How to read **keys**: `{"status": 1, "createdDate": -1}` means "sorted by status, then by createdDate, newest first".

Like the other pages, it reads from the service's memory, so opening it adds no load.

### 20.2 The NTP rates page

Address: `/pipeline-watcher/ntp.html` (the "NTP rates" button at the top of the dashboard; hidden in TV mode). Filled
by check 13.15. Reads from the service's memory, so opening it adds no load.

One card per client:
- **Top line:** the client's name, its prod, when it was last read, and the definition in one sentence. If the last
  read failed, it says why and shows the previous numbers.
- **Per series** (one for Ascensus; NON-LIST and LIST for SWBC):
  - the **big number** is the rate over the **last 7 days**, with the documents behind it;
  - below it, the change against the **7 days before** (green up, amber down);
  - then the 30-day rate, yesterday, today so far, the count of unflagged or still-in-review documents, and (Ascensus)
    the number of NTP pages;
  - on the right, a **bar per day** for 30 days (0–100%). Hover a bar for that day's numbers. Faded = fewer than 20
    documents that day. Striped = some documents still waiting for review. A gap = no documents.

---

## 21. Web addresses (API)

All addresses start with `http://localhost:8530/pipeline-watcher`.

| Address | What it gives |
|---|---|
| `/` | The dashboard page. (`/tv.html` and `/console.html` are old addresses that now redirect here.) |
| `GET /api/status` | Everything about every prod, as JSON. The page calls this every 30 seconds. Includes document ids. |
| `GET /api/envs/usprod` | The same, for one prod. |
| `GET /api/resolved` | Issues resolved in the last 24 hours. |
| `GET /api/trace?env=usprod&id=…` | DocTrace for a document id or request id. |
| `/mongo.html`, `GET /api/mongo` | The Mongo health page, and its data. |
| `/indexes.html`, `GET /api/indexes` | The indexes page, and its data (each prod's index list, plus differences between prods). |
| `/ntp.html`, `GET /api/ntp` | The NTP rates page, and its data (each client's counts per day, last 30 days). |
| `POST /api/pause`, `DELETE /api/pause` | Kill switch on / off. |
| `POST /api/acks` | Acknowledge an issue. Body: `{"key": …, "hours": …, "reason": …, "by": …}`. |
| `DELETE /api/acks?key=…` | Remove an acknowledgement. |
| `/actuator/health` | Is the service itself alive? |

Example: `curl -s localhost:8530/pipeline-watcher/api/envs/auprod | jq '.findings[].finding.title'` lists auprod's
current issue titles.

There's **no login** on these yet: anyone who can open the page can acknowledge issues or pause the checks. That's
fine on one machine; it isn't on a shared server.

---

## 22. Files it saves

| File | What's in it | When it's written |
|---|---|---|
| `pipeline-watcher-acks.json` | Acknowledgements (who, why, until when) | Each time someone acks or un-acks |
| `pipeline-watcher-state.json` | When each issue was first and last seen | Every minute |
| `pipeline-watcher.paused` | Nothing; it exists only while the kill switch is on | When paused |
| `pipeline-watcher/application-local.yml` | Your logins (you create it once) | Never written by the service |

They're created in the folder you start the service from. All are ignored by git.

Everything else (results, trend lines, seen error fingerprints, Mongo health numbers, the index lists) lives **only in
memory** and is rebuilt after a restart.

---

## 23. When things go wrong

### 23.1 What the board says, and what it means

| What you see | What it means / what to do |
|---|---|
| "Mongo login failed" | The Mongo username or password for that prod is wrong. Fix it in `application-local.yml`. |
| "Mongo unreachable (timeout)" or "Mongo connection failed" | The watcher's machine can't reach that prod's Mongo (VPN down, wrong address, server down). |
| "Mongo address is the primary: reads refused…" | That prod's address reaches the primary; point it at a secondary and restart (9.2). |
| A Mongo check error mentioning "time limit" | Mongo stopped a query after 30 s. The check tries again next run. If it keeps happening, the query needs to be made cheaper (that's how 13.13 got its 1-hour pieces). |
| "Grafana … returned HTTP 502 / 503 / 504" | Grafana had a problem, often a slow query or a short hiccup on its side. Usually goes away by itself. |
| "Grafana login rejected (401); pausing calls…" | Wrong Grafana login, or the user is locked out. The watcher waits 5 min before trying again. |
| "request timed out" | Grafana didn't answer in 30 s (60 s for logs). |
| "Grafana busy: no free request slot in 30 s" | 3 slow requests were already running against that Grafana. The back-off takes over. |
| Tile **NO DATA** + "No data from env" | Every check for that prod is failing: usually the network to that prod. |
| **"Data is stale"** banner | The page can't reach the service: the service stopped, or the machine running it went to sleep. |
| **PAUSED** banner | The kill switch is on (11.4). |

Error messages are cleaned before they're shown: usernames and passwords are never displayed.

### 23.2 Why connection timeouts happen

Right now the watcher runs on a laptop and reaches the prods through a **personal VPN**. That causes most timeouts:
- If the VPN reconnects, the laptop sleeps or the Wi-Fi drops, **every prod times out at once**. The watcher recovers
  by itself within a run or two (it opens fresh connections after a timeout, 10.3).
- Some prod networks aren't reachable through the VPN at all (e.g. snprod's addresses time out while others work).
- Each prod is reached through **one** Mongo address. If that one server is slow or restarting, there's no other
  route.
- Grafana stops any request at 30 s. Heavy log searches on busy prods sometimes hit that limit; the checks split their
  searches into smaller pieces to avoid it, but it can still happen at peak times.

The lasting fix is to run the watcher **inside our infrastructure network** (e.g. as a pod in an operations cluster)
with permanent network routes to every prod, read-only service logins, and a stable secondary address per prod. A TV
then only needs a browser pointing at it. See section 27.

### 23.3 Limits that protect the prods

- Stuck docs checks at most 2,000 documents and 500 histories per run.
- Logs reads at most 5,000 lines per run.
- At most 20 document ids per issue.
- Every Mongo query stops after 30 s (DocTrace: 10 s); at most 5 Mongo connections per prod.
- At most 3 Grafana requests at once per prod.
- DocTrace: at most 30 traces a minute.
- History and "resolved" are kept for 24 hours.

**Run only one copy against the prods at a time.** Two copies double the load (this caused timeouts once).

---

## 24. Running it and testing it

### 24.1 Running it

```bash
cd "TITAN REPOS/titan-pipeline-watcher/pipeline-watcher"
mvn clean package                         # build + run the tests
java -jar target/pipeline-watcher-1.0.jar # start it
```

Or run `PipelineWatcherApplication` in IntelliJ. Your logins are read from `application-local.yml` automatically.

- Open **http://localhost:8530/pipeline-watcher/**
- On the office TV: `google-chrome --kiosk 'http://localhost:8530/pipeline-watcher/?kiosk=1'`
- A different port: `PORT=8531 java -jar …`

### 24.2 Useful log lines

| Log line | Meaning |
|---|---|
| `Env usprod: mongo=true, grafana=true` | Connections set up for usprod |
| `Grafana session opened` / `Grafana session renew ok` | Grafana login working |
| `Grafana timed out; reconnecting` | A Grafana call timed out; fresh connections are being used |
| `usprod/queues failed after … ms: …` | A check failed, with the reason |
| `Loaded N acks from …` | Saved acknowledgements were loaded |

### 24.3 The tests (65, all passing)

Tests run with `mvn test` (and as part of `mvn package`). They test the **rules and decisions** without connecting to
any prod:

| Test class | What it proves |
|---|---|
| `StuckRuleTest` | The stuck and SLA rules: per-stage limits, the later of audit and last change, SLA at 70%. |
| `LogErrorCheckTest` | Reading log lines, fingerprints, the error list, which ids count as document ids. |
| `AckStoreTest` | Acks expire, reopen when the issue gets worse, and survive a restart. |
| `IntakeCheckTest` | Intake drop and spike, the median, small clients never firing. |
| `DocTracerTest` | DocTrace verdicts, folding per-page steps into one row, only real ids accepted. |
| `CheckRunnerTest` | Back-off timing; credentials never shown in errors; "address is the primary" named clearly. |
| `MongoGuardTest` | Mongo reads pause on lag or lock queue, and old readings never block. |
| `MongoHealthTest` | The Mongo page's colours: normal lag is healthy, full or soon-full disks, missing or down members, stale data. |
| `EnvRegistryTest` | The primary is never chosen, even with a direct connection. |
| `StatusBoardTest` | An issue stays on the board while its check is failing; one failed run (a blip) shows nothing; a resolved issue keeps its document ids. |
| `InfraCheckTest` | 401/403 spike: names the top endpoints, tells UI login apart from API keys, ignores small or usual volumes. |
| `NtpRateCheckTest` | NTP counting (a missing flag counts as not NTP), LIST / NON-LIST split, docs waiting for review, the query keeps the account team's filters. |
| `PlatformDropCheckTest` | One dropped document is enough; recovered ones are ignored; the error text matches. |
| `IndexCheckTest`, `IndexInventoryTest` | Index keys, options and sizes; "unused" only with usage numbers and 30 days of counting; `_id`/unique/TTL kept; differences compare keys, not names; a failed read keeps the old data. |

The rest (the queries themselves, the pages, the logins) is tested by running it against the real prods.

---

## 25. Changing it: adding a rule, an error or a check

### 25.1 Changing a limit

Edit the value in `application.yml` (e.g. `thresholds.module-failures: 15`), rebuild and restart. No code change.

### 25.2 Teaching it a new known error

When a "New error · <service>" keeps coming back and you know what it means:

1. Open `constants/ErrorCatalog.java`.
2. Add an entry in the right section, **above** any more general pattern that would also match it:
   ```java
   e("my-error-id", "service-name-or-null",
           "regex that matches the line", Level.WARNING, 10,
           "Short title for the board",
           "One sentence: what it means and what to do."),
   ```
3. Pick the level: CRITICAL (clients are affected now), WARNING (needs a look), INFO (chronic, known, just count it)
   or IGNORE (pure noise; must be a plain text, not a regex).
4. Pick the limit: look at how often it happens on a normal day in Loki, and set the limit above that.
5. Add a line to `LogErrorCheckTest` that a real example line matches your entry, then `mvn test`.

### 25.3 Adding a new check

1. Create a class in `check/` that implements `Check`, marked `@Component` (Spring then finds it automatically; no
   list to update).
2. Give it a `name()`, an `interval()`, `appliesTo()` (e.g. `env.db() != null`), and `usesMongo()` if it reads Mongo.
3. In `run()`:
   - ask Mongo with a **time window** and `.maxTime(DocQueries.MAX_TIME_SECONDS, TimeUnit.SECONDS)`, or ask
     Prometheus/Loki through `env.grafana()`;
   - put the decision in a small **pure** method (no Mongo, no Grafana) so it can be unit-tested;
   - return `new CheckResult(findings, values)`, each finding with a clear title, detail, sample ids, links
     (`GrafanaLinks`) and `.withFirstStep(…)`.
4. **Run the query on all 9 prods first**, by hand, to check the data exists and the rule isn't noisy.
5. Add the check's name to `silent-checks` in `application.yml`, so it starts as INFO only.
6. Write a test for the pure method.
7. Add it to this guide (section 13), the README's check table, and `plan.md`.
8. After about 2 weeks of sensible results, remove it from `silent-checks`.

Rules every check must follow:
- **Read-only**, secondary only. Never write to a prod.
- Every Mongo query has a time window, a time limit and, where useful, a result limit.
- Never put a username, password or secret into a finding or log line.
- Prefer a few rows with counts over many rows: the TV fits about 12.

### 25.4 Adding a client to the NTP rates page

1. Get the account team's NTP query for that client, and find its prod and `userModelId`.
2. If it matches one of the two methods in section 13.15, add an entry under `ntp-rates` in `application.yml`:
   `name`, `env`, `method`, `user-model-id`, and `consumer-id` if their query filters on one. No code change.
3. If it counts NTP some other way, add a new method in `NtpRateCheck` (its `pipeline()` and a pure counting method)
   with a test.
4. Run their query and ours for the same dates by hand; the numbers must match before it goes on the page.

---

## 26. Why the rules are like this

All of these come from looking at real prod data:

- **Most `IN_PROGRESS` documents are fine** (usprod had 1.37 million). Many are waiting for review, are parents, or are
  page-classification records. That's why those are skipped.
- **7 days, not less:** with 3 days, documents stuck for more than 3 days silently dropped off the board.
- **Training errors are skipped:** they failed ~180 times per 15 minutes on auprod and euprod, without affecting
  clients.
- **Old unused queues are skipped:** otherwise caprod, euprod and rkt2prod would be red forever.
- **No "memory over 90%" rule:** about 20 pods sit above 90% normally, and almost none ever got killed.
- **Raw error counts don't work:** 95% of auprod's ~69,000 error lines per hour were one harmless message. Hence the
  error list and the noise filter.
- **Grafana login once:** sending the password with every request locked the user out.
- **"For N minutes" = every minute:** otherwise one bad minute fires a rule, and normal machine removals looked like
  broken nodes.
- **Secondary only, enforced in code:** one prod's address once reached the primary without anyone noticing.
- **Issues stay while their check fails:** before, issues vanished during short Grafana or Mongo outages and then came
  back, which looked like they'd been fixed.
- **Small queries:** one big 24-hour query timed out on auprod; reading new data in small pieces fixed it.

---

## 27. Limits, status and what's next

**Known limits:**
- No login on the pages yet.
- Trend lines and the "seen" error fingerprints are lost on restart.
- "First seen" means first seen **by this service**.
- LLM issues don't have document ids. Others have at most 20.
- DocTrace shows where a document stopped, but not yet the state of the queue it waits on.
- All limits are first guesses and need tuning against real tickets.
- It uses personal logins. It should get its own read-only Mongo users and Grafana tokens.
- It runs on a laptop over a personal VPN: if the laptop sleeps or the VPN drops, the board goes stale or every prod
  times out (23.2).
- Index usage isn't available until the Mongo exporter's index counters are switched on (13.14).
- No Slack messages yet.
- Not taken from the original design (needs DevOps or Security first): one collector per cluster, single sign-on, a
  database of its own, Jira-triggered traces, Slack paging, AI explanations, per-client pages, a queue rule based on
  ack rate (that number doesn't exist in any prod), and any queue rule on auprod (no RabbitMQ numbers there).

**Known environment problems (as of 2026-11-13):**
- rkt1prod: the Mongo login is rejected, so its Mongo checks fail; its Grafana checks work.
- snprod: its network can't be reached over the VPN.
- usprod: the configured Mongo address reaches the primary, so its Mongo reads are refused until a secondary address
  is set.

**Problems it has already found:**
- auprod: documents stuck at `TABL_GENIE_VISION` for ~5 days
- snprod: queue `ml-crop-classification` with no consumer for 2+ days
- swbcprod: pagination Lambda missing + AWS AccessDenied
- euprod / auprod: the scheduler can't reach `page-classification`
- rkt2prod: `groupId is null` errors
- auprod: Gemini classification silently using a default
- usprod: NER `token_type` code bug (chronic)
- swbcprod (past): a PDF splitter crashing ~100 times a day for 5 days
- swbcprod: a document lost to a splitter OOM kill (now caught by 13.13)

**Next steps:**
1. Run it on the office TV and compare it with real tickets every day; tune the limits.
2. Get read-only Mongo users and Grafana tokens per prod; fix rkt1prod's login; get secondary addresses everywhere.
3. Move it into our infrastructure network (e.g. Kubernetes) with permanent routes to all prods, and add a login to
   the pages. The TV then only runs a browser.
4. Switch on the Mongo exporter's index counters, so the indexes page can show unused indexes.
5. After a few weeks of NTP numbers, add an alert when a client's NTP rate drops well below its normal; add more clients.
6. Later: Slack messages, more checks, more document ids, and an AI-written first analysis for red issues.

**Still to decide:** the success target, the full list of "waiting for review" statuses, whether UATs go on the TV, and
who owns this long term.

---

## 28. Common questions

**Does the watcher fix anything?**
No. It only reads and shows. Every fix is done by a person, following the first step and the runbooks.

**Can it slow down a prod?**
It's built not to: it reads only from the secondary, every query has a time limit and a size limit, it pauses its Mongo
reads when Mongo struggles, it backs off when something keeps failing, and it never sends more than 3 Grafana requests
at once. If in doubt, use the kill switch (11.4).

**An issue disappeared from the board. Was it fixed?**
Not necessarily. Open "Resolved / Checks". Window rules (module failures, LLM failures, failure spike) resolve as soon as
new failures stop, even if the already-failed documents are still failed. Trace one of its documents to be sure.

**Why does a prod show amber "Check failing"?**
The watcher couldn't run one of its checks there (usually the network or a login). It means "we're partly blind
there", not that the prod itself is broken. The reason is in "Resolved / Checks". It only appears after 2 failed runs
in a row, so it's more than a blip. **If many prods show it at the same moment, the problem is on the watcher's side**
(VPN dropped, Wi-Fi, laptop asleep), not in the prods: check your VPN first.

**The board says 66 errors. Did 66 documents fail?**
Not necessarily. Log counts are **lines**, and one document can log many lines while retrying. Trace a few of the
listed documents.

**The pod's memory chart looks low, but it was OOMKilled. How?**
Memory is sampled every 15 seconds. A sudden spike (e.g. a huge file) can kill the pod between two samples.

**Why is everything on the dashboard after a restart "first seen" long ago?**
First-seen times are saved to a file, so a restart doesn't make old issues look new. Use "Only since service start" to
see only what appeared after the restart.

**Why don't I see the UATs?**
They're switched off on purpose, so red always means a client-facing problem.

**Where are the passwords?**
Only in `pipeline-watcher/application-local.yml` on the machine that runs it. Never in `application.yml`, git, or the
jar, and never shown on any page or in any log.

**Who do I ask about a red issue?**
Follow the issue's first step. Anything about the servers, disks, network or Mongo itself goes to DevOps. Anything about
a client's files or keys goes to the CS team. Anything about a service's code goes to that service's owners.
