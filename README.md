# titan-pipeline-watcher

One central service that polls every production environment (Mongo + Grafana) and serves a
status board for the office TV. Read-only, secondary reads, bounded queries.

- **Dashboard:** `http://<host>:8530/pipeline-watcher/`: TV view; click anything for details, doc IDs, acknowledge.
  Add `?kiosk=1` on the office TV.
- **DocTrace:** paste a doc or request id in the trace box (or click any doc ID): its timeline, failed steps, verdict and first step.
- **JSON:** `/pipeline-watcher/api/status`, `/pipeline-watcher/api/envs/<env>`, `/pipeline-watcher/api/trace?env=&id=`
- **Kill switch:** `POST /pipeline-watcher/api/pause` (or create `pipeline-watcher.paused`); `DELETE` to resume.
- **How it works, in full detail (with flow diagrams):** [HOW-IT-WORKS.md](HOW-IT-WORKS.md)

## Run (pilot)

Needs `MONGO_<ENV>_CONN`, `GRAFANA_<ENV>_URL`, `GRAFANA_USERNAME`, `GRAFANA_PASSWORD` (same names as the
MCP servers), either as env vars or in `pipeline-watcher/application-local.yml`. That file is git-ignored, is
loaded automatically and never goes into the jar, so running from IntelliJ needs no setup. A missing value just
disables that side of the env.

```bash
cd pipeline-watcher
mvn clean package
java -jar target/pipeline-watcher-1.0.jar
# open http://localhost:8530/pipeline-watcher/  (office TV: google-chrome --kiosk 'http://localhost:8530/pipeline-watcher/?kiosk=1')
```

## Checks

| Check | Every | What turns the board red/amber |
|---|---|---|
| stuck-docs | 5 min | > 5 leaf docs at one stage idle past the stage limit |
| sla-risk | 5 min | in-pipeline docs past 70% of their due-date window (envs with a due-date key) |
| failure-spike | 2 min | > 5 failures / 30 min for a customer and > 3× yesterday |
| llm-failures | 2 min | > 20% failed calls for a model (≥ 20 calls / 10 min) |
| module-failures | 2 min | > 10 failed audit rows for one module / 15 min |
| platform-drops | 5 min | any doc still failed after a pod crash/restart ("Skipping redelivered message", last 24 h): safe to replay |
| indexes | 6 h | page only (`/indexes.html`): every Mongo index per prod, differences between prods, unused indexes (needs the exporter's `--collector.indexstats`) |
| ntp | 1 h | page only (`/ntp.html`): each configured client's NTP / skip rate per day, last 30 days (clients under `watcher.ntp-rates`) |
| queues | 1 min | messages + 0 consumers for 10 min; backlog > 50 for 30 min and growing |
| pods | 2 min | crash loop; OOMKilled + recent restart; 3+ restarts / 30 min; heap > 90%; deployment missing pods |
| logs | 5 min | known errors from `constants/ErrorCatalog.java` above their count; a new error (not seen in 7 days) 10+ times in 15 min |
| infra | 2 min | image pull / can't start; node not ready or under pressure; disk > 85% (red > 90% or full in 7 days); KEDA scaler erroring 30 min; HTTP 5xx > 2%; consumer errors > 5%; 401/403 spike. Info: CPU throttling, autoscaler at max |
| mongo | 1 min | replication lag > 30 s; no secondary; lock queue > 50. Also pauses our own Mongo reads above 10 s lag |
| mongo-slow | 15 min | slow-query lines 3× yesterday and last week (and 200+). Info: collection scans |
| intake | 15 min | a client's uploads (2 h) below 30% of its usual for that hour of the week. **Silent** for now (info only) |

Every issue carries a **first step** for the on-call. Checks back off after 3 failures in a row, and new checks can start
in **silent mode** (`watcher.silent-checks`).

All thresholds are in `application.yml` (`watcher.*`).
