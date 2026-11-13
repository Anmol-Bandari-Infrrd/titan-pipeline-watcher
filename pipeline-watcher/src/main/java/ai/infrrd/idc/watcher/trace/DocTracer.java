package ai.infrrd.idc.watcher.trace;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.bson.Document;
import org.springframework.stereotype.Component;

import ai.infrrd.idc.watcher.check.CheckResult.Link;
import ai.infrrd.idc.watcher.check.StuckDocsCheck;
import ai.infrrd.idc.watcher.check.StuckRule;
import ai.infrrd.idc.watcher.config.WatcherProperties;
import ai.infrrd.idc.watcher.env.AccountNames;
import ai.infrrd.idc.watcher.env.EnvContext;
import ai.infrrd.idc.watcher.env.EnvRegistry;
import ai.infrrd.idc.watcher.env.MongoGuard;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Projections;
import com.mongodb.client.model.Sorts;

/**
 * DocTrace: one document or request id in, the document's path out (status, audit timeline, children,
 * a plain-language verdict, the first step and a Grafana logs link). Read-only, from the env's Mongo
 * secondary; at most 5 small queries per trace, each limited to 10 s.
 *
 * Only metadata is read: never extracted values, file names or document content.
 */
@Component
public class DocTracer {

    /** Document ids, request ids (UUIDs) and split/page suffixes; nothing that could be an operator. */
    static final Pattern VALID_ID = Pattern.compile("[A-Za-z0-9_.:-]{6,160}");
    private static final long MAX_TIME_SECONDS = 10;
    /** Audit rows read per trace: a 100-page doc writes ~1,000+ (one row per page per step). */
    private static final int MAX_TIMELINE = 5000;
    /** The same step seen again after this gap is a new run (retry / replay), shown as its own row. */
    static final Duration RERUN_GAP = Duration.ofMinutes(10);
    private static final int MAX_FAILURES_PER_STAGE = 5;
    private static final int MAX_CHILDREN = 100;
    /** Simple global budget so a stuck browser tab can't hammer prod Mongo. */
    private static final int MAX_TRACES_PER_MINUTE = 30;

    public record Match(String id, String status, boolean parent, Instant created) {
    }

    public record Doc(String id, String requestId, String status, String subStatus, boolean active, boolean parent,
            String parentId, String client, String model, Instant created, Instant lastModified, Boolean stp,
            Boolean callbackOk, Instant replayRequestedOn) {
    }

    public record Child(String id, String status, String subStatus, Instant lastModified) {
    }

    public record Step(Instant at, String module, String page, Long ms, boolean failed, String errorCode, String error) {
    }

    /**
     * One row of the timeline: all audit rows of one step (module) in one run, e.g. ConvertPdfToImageHandler
     * for pages 1..104. {@code slowestPage}: the page of the slowest row (of the only row, if just one).
     * {@code failures}: up to 5 failed rows, with page and error.
     */
    public record Stage(String module, Instant from, Instant to, int rows, int pages, int failed, Long minMs, Long maxMs,
            Long avgMs, String slowestPage, List<Step> failures) {
    }

    /** {@code state}: completed | failed | stuck | in_progress | review | parent | unknown. */
    public record Summary(String state, String verdict, String stage, long idleMinutes, String firstStep) {
    }

    public record Trace(String env, String query, String error, List<Match> matches, Doc doc, Summary summary,
            List<Stage> timeline, int auditRows, boolean truncated, Map<String, Long> childStatus, List<Child> children,
            List<Link> links) {

        static Trace error(String env, String query, String message) {
            return new Trace(env, query, message, List.of(), null, null, List.of(), 0, false, Map.of(), List.of(), List.of());
        }
    }

    private final EnvRegistry envs;
    private final AccountNames names;
    private final MongoGuard guard;
    private final WatcherProperties props;
    private final StuckRule rule;
    private final ArrayList<Instant> recent = new ArrayList<>();

    public DocTracer(EnvRegistry envs, AccountNames names, MongoGuard guard, WatcherProperties props) {
        this.envs = envs;
        this.names = names;
        this.guard = guard;
        this.props = props;
        this.rule = new StuckRule(props);
    }

    public Trace trace(String envName, String rawId) {
        var id = rawId == null ? "" : rawId.trim();
        var env = envs.all().stream().filter(e -> e.name().equals(envName)).findFirst().orElse(null);
        if (env == null || env.db() == null) {
            return Trace.error(envName, id, "Unknown env, or no Mongo configured for it");
        }
        if (!VALID_ID.matcher(id).matches()) {
            return Trace.error(envName, id, "Not a document or request id");
        }
        var now = Instant.now();
        var blocked = guard.blocked(env.name(), now);
        if (blocked.isPresent()) {
            return Trace.error(envName, id, blocked.get());
        }
        if (!takeBudget(now)) {
            return Trace.error(envName, id, "Too many traces this minute; try again shortly");
        }
        try {
            return run(env, id, now);
        } catch (RuntimeException e) {
            return Trace.error(envName, id, "Trace failed: " + ai.infrrd.idc.watcher.board.CheckRunner.shortError(e));
        }
    }

    private synchronized boolean takeBudget(Instant now) {
        recent.removeIf(t -> t.isBefore(now.minus(Duration.ofMinutes(1))));
        if (recent.size() >= MAX_TRACES_PER_MINUTE) {
            return false;
        }
        recent.add(now);
        return true;
    }

    private Trace run(EnvContext env, String id, Instant now) {
        var docs = env.db().getCollection("document");
        var fields = Projections.include("requestId", "status", "subStatus", "isActive", "isParent", "parentDocumentId",
                "customerId", "userModelId", "createdDate", "lastModifiedDate", "isStpSuccess", "isCallbackSuccess",
                "replayMetadata.requestedOn");
        var d = docs.find(Filters.eq("_id", id)).projection(fields).maxTime(MAX_TIME_SECONDS, TimeUnit.SECONDS).first();
        var matches = new ArrayList<Match>();
        if (d == null) {
            // Maybe a request id: list its documents, trace the top-level one.
            docs.find(Filters.eq("requestId", id)).projection(fields).sort(Sorts.ascending("createdDate")).limit(50)
                    .maxTime(MAX_TIME_SECONDS, TimeUnit.SECONDS)
                    .forEach((Document m) -> matches.add(new Match(m.getString("_id"), m.getString("status"),
                            Boolean.TRUE.equals(m.getBoolean("isParent")), instant(m, "createdDate"))));
            if (matches.isEmpty()) {
                return Trace.error(env.name(), id, "No document with this id or request id in " + env.name());
            }
            var top = matches.stream().filter(m -> m.parent()).findFirst().orElse(matches.get(0));
            d = docs.find(Filters.eq("_id", top.id())).projection(fields).maxTime(MAX_TIME_SECONDS, TimeUnit.SECONDS).first();
        }
        var doc = toDoc(env, d);

        var auditFields = Projections.include("moduleName", "isFailed", "createdDate", "handlerResponseTime", "objectId",
                "error.errorCode", "error.errorMessage");
        var timeline = new ArrayList<Step>();
        env.db().getCollection("audit")
                .find(Filters.eq("documentId", doc.id()))
                .projection(auditFields)
                .sort(Sorts.ascending("createdDate"))
                .limit(MAX_TIMELINE)
                .maxTime(MAX_TIME_SECONDS, TimeUnit.SECONDS)
                .forEach((Document a) -> timeline.add(toStep(doc.id(), a)));
        boolean truncated = timeline.size() >= MAX_TIMELINE;
        if (truncated) {
            // The verdict needs the real last step, not the last one we happened to read.
            var newest = env.db().getCollection("audit").find(Filters.eq("documentId", doc.id())).projection(auditFields)
                    .sort(Sorts.descending("createdDate")).limit(1).maxTime(MAX_TIME_SECONDS, TimeUnit.SECONDS).first();
            if (newest != null) {
                timeline.add(toStep(doc.id(), newest));
            }
        }

        var children = new ArrayList<Child>();
        var childStatus = new LinkedHashMap<String, Long>();
        if (doc.parent()) {
            docs.find(Filters.eq("parentDocumentId", doc.id()))
                    .projection(Projections.include("status", "subStatus", "lastModifiedDate"))
                    .limit(MAX_CHILDREN)
                    .maxTime(MAX_TIME_SECONDS, TimeUnit.SECONDS)
                    .forEach((Document c) -> children.add(new Child(c.getString("_id"), c.getString("status"),
                            c.getString("subStatus"), instant(c, "lastModifiedDate"))));
            children.forEach(c -> childStatus.merge(c.status() == null ? "?" : c.status(), 1L, Long::sum));
        }

        var summary = summarize(doc, timeline, childStatus, now);
        var links = new ArrayList<Link>();
        if (env.grafana() != null && doc.created() != null) {
            var to = doc.lastModified() == null ? now : doc.lastModified().plus(Duration.ofMinutes(5));
            // A person is waiting: the "which service logged it" lookup gets 12 s, then the orchestrator link is used.
            links.addAll(ai.infrrd.idc.watcher.check.GrafanaLinks.docLinks(env, props.logNamespaces(), List.of(doc.id()), "this doc",
                    doc.created().minus(Duration.ofMinutes(5)), to.isAfter(now) ? now : to, Duration.ofSeconds(12)));
        }
        return new Trace(env.name(), id, null, matches, doc, summary, group(timeline), timeline.size(), truncated,
                childStatus, children, links);
    }

    /**
     * Pure: folds audit rows (oldest first) into one row per step and run. Per-page steps interleave
     * (ConvertPdfToImage page-50, ImageUtils page-3, ...), so rows join their module's open group rather
     * than only the previous row's; a module seen again after {@link #RERUN_GAP} starts a new group.
     * Groups are ordered by when they started.
     */
    static List<Stage> group(List<Step> steps) {
        var groups = new ArrayList<List<Step>>();
        var open = new java.util.HashMap<String, List<Step>>();
        for (var st : steps) {
            var key = st.module() == null ? "?" : st.module();
            var g = open.get(key);
            var last = g == null ? null : g.get(g.size() - 1).at();
            if (g == null || (last != null && st.at() != null && Duration.between(last, st.at()).compareTo(RERUN_GAP) > 0)) {
                g = new ArrayList<>();
                groups.add(g);
                open.put(key, g);
            }
            g.add(st);
        }
        return groups.stream().map(DocTracer::stage).toList();
    }

    private static Stage stage(List<Step> g) {
        var times = g.stream().map(Step::ms).filter(java.util.Objects::nonNull).toList();
        var slowest = g.stream().filter(st -> st.ms() != null).max(java.util.Comparator.comparingLong(Step::ms)).orElse(null);
        var ats = g.stream().map(Step::at).filter(java.util.Objects::nonNull).sorted().toList();
        return new Stage(g.get(0).module(),
                ats.isEmpty() ? null : ats.get(0), ats.isEmpty() ? null : ats.get(ats.size() - 1),
                g.size(),
                (int) g.stream().map(Step::page).filter(java.util.Objects::nonNull).distinct().count(),
                (int) g.stream().filter(Step::failed).count(),
                times.isEmpty() ? null : times.stream().min(Long::compare).get(),
                times.isEmpty() ? null : times.stream().max(Long::compare).get(),
                times.isEmpty() ? null : Math.round(times.stream().mapToLong(Long::longValue).average().orElse(0)),
                slowest != null ? slowest.page() : g.get(0).page(),
                g.stream().filter(Step::failed).limit(MAX_FAILURES_PER_STAGE).toList());
    }

    /** Pure: the verdict a person reads first. */
    Summary summarize(Doc doc, List<Step> timeline, Map<String, Long> childStatus, Instant now) {
        var lastStep = timeline.isEmpty() ? null : timeline.get(timeline.size() - 1);
        var firstFail = timeline.stream().filter(Step::failed).findFirst();
        var status = doc.status() == null ? "" : doc.status();
        if (status.equals("PROCESSING_FAILED")) {
            var where = firstFail.map(f -> " at " + f.module() + (f.error() != null ? ": " + f.error() : "")).orElse("");
            return new Summary("failed", "Failed" + where, firstFail.map(Step::module).orElse(null), 0,
                    "Fix the cause shown in the failed step first (module logs, recent deploy or config change), "
                            + "then replay by runbook (not in review, < 14 days old, max 50 per batch).");
        }
        if (status.equals("PROCESSING_COMPLETED")) {
            // Completed can still hide a failed module (e.g. CHKB): its fields are then missing from the output.
            var failed = timeline.stream().filter(Step::failed).map(Step::module).distinct().toList();
            return new Summary("completed", "Completed" + (Boolean.TRUE.equals(doc.callbackOk()) ? ", callback delivered" : "")
                    + (failed.isEmpty() ? "" : " · but these steps failed: " + String.join(", ", failed)),
                    lastStep == null ? null : lastStep.module(), 0,
                    failed.isEmpty() ? null : "Output may be missing what those steps produce. Read the failed step's error below.");
        }
        if (doc.subStatus() != null && props.reviewSubStatuses().contains(doc.subStatus())) {
            return new Summary("review", "Waiting for human review (" + doc.subStatus() + ")", null, 0,
                    "Not stuck in the pipeline: it's in the review queue.");
        }
        if (doc.parent()) {
            long notDone = childStatus.entrySet().stream().filter(e -> !e.getKey().equals("PROCESSING_COMPLETED"))
                    .mapToLong(Map.Entry::getValue).sum();
            return new Summary("parent", "Parent document: " + childStatus.values().stream().mapToLong(Long::longValue).sum()
                    + " children, " + notDone + " not completed" + (childStatus.isEmpty() ? "" : " " + childStatus), null, 0,
                    notDone > 0 ? "Trace a child that isn't completed (click it below)." : null);
        }
        var activity = lastStep == null ? Optional.<StuckRule.Activity>empty()
                : Optional.of(new StuckRule.Activity(lastStep.module(), lastStep.at()));
        var v = rule.evaluate(doc.lastModified(), activity, now);
        var failNote = firstFail.map(f -> " (a step failed earlier: " + f.module() + ")").orElse("");
        if (v.stuck()) {
            return new Summary("stuck", "Stuck after " + v.stage() + " for " + StuckDocsCheck.idle(v.idleMinutes()) + " (limit "
                    + props.stuckMinutesFor(v.stage()) + " min)" + failNote, v.stage(), v.idleMinutes(),
                    "Find the next stage's service: are its pods running and does its queue have consumers? "
                            + "It resumes on its own once consumers return; replay only by runbook.");
        }
        return new Summary("in_progress", "In progress, last step " + v.stage() + " " + StuckDocsCheck.idle(v.idleMinutes()) + " ago" + failNote,
                v.stage(), v.idleMinutes(), null);
    }

    private Doc toDoc(EnvContext env, Document d) {
        var replay = d.get("replayMetadata", Document.class);
        return new Doc(d.getString("_id"), d.getString("requestId"), d.getString("status"), d.getString("subStatus"),
                Boolean.TRUE.equals(d.getBoolean("isActive")), Boolean.TRUE.equals(d.getBoolean("isParent")),
                d.getString("parentDocumentId"),
                d.getString("customerId") == null ? null : names.client(env, d.getString("customerId")),
                d.getString("userModelId") == null ? null : names.model(env, d.getString("userModelId")),
                instant(d, "createdDate"), instant(d, "lastModifiedDate"),
                d.getBoolean("isStpSuccess"), d.getBoolean("isCallbackSuccess"),
                replay == null || replay.getDate("requestedOn") == null ? null : replay.getDate("requestedOn").toInstant());
    }

    private static Step toStep(String docId, Document a) {
        var err = a.get("error", Document.class);
        String message = err == null || err.get("errorMessage") == null ? null : String.valueOf(err.get("errorMessage"));
        if (message != null && message.length() > 300) {
            message = message.substring(0, 300) + "…";
        }
        var obj = a.getString("objectId");
        var page = obj != null && obj.startsWith(docId) && obj.length() > docId.length() ? obj.substring(docId.length() + 1) : null;
        var ms = a.get("handlerResponseTime") instanceof Number n ? n.longValue() : null;
        return new Step(instant(a, "createdDate"), a.getString("moduleName"), page, ms, Boolean.TRUE.equals(a.getBoolean("isFailed")),
                err == null || err.get("errorCode") == null ? null : String.valueOf(err.get("errorCode")), message);
    }

    private static Instant instant(Document d, String field) {
        return d.get(field) instanceof Date date ? date.toInstant() : null;
    }
}
