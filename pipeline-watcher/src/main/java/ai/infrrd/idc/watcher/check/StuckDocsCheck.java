package ai.infrrd.idc.watcher.check;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import org.bson.Document;
import org.springframework.stereotype.Component;

import ai.infrrd.idc.watcher.check.CheckResult.Finding;
import ai.infrrd.idc.watcher.check.CheckResult.Severity;
import ai.infrrd.idc.watcher.config.WatcherProperties;
import ai.infrrd.idc.watcher.env.AccountNames;
import ai.infrrd.idc.watcher.env.EnvContext;

import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Projections;
import com.mongodb.client.model.Sorts;

/**
 * Leaf documents waiting on the machine pipeline with no activity past their stage limit.
 *
 * Only docs idle at least the smallest stage threshold are fetched, oldest first, so the
 * candidate set stays small. Each candidate's last audit row tells us its stage and whether it
 * actually moved more recently than lastModifiedDate.
 */
@Component
public class StuckDocsCheck implements Check {

    /** Safety caps per env per run. Hitting them is reported, never silently ignored. */
    private static final int MAX_CANDIDATES = 2000;
    private static final int MAX_AUDIT_LOOKUPS = 500;

    private final WatcherProperties props;
    private final DocQueries queries;
    private final StuckRule rule;
    private final AccountNames names;

    public StuckDocsCheck(WatcherProperties props, DocQueries queries, AccountNames names) {
        this.props = props;
        this.queries = queries;
        this.rule = new StuckRule(props);
        this.names = names;
    }

    private record Stuck(String id, String stage, long idleMinutes, String customerId) {
    }

    static final String FIRST_STEP = "Trace the oldest doc (click its ID) to see the stage it waits at. Check that stage's "
            + "service: pods running, its queue has consumers (see Queues / Pods issues for this env). Docs resume on their own "
            + "once consumers return; replay only by runbook (not in review, < 14 days old, max 50 per batch).";

    @Override
    public String name() {
        return "stuck-docs";
    }

    @Override
    public Duration interval() {
        return Duration.ofMinutes(5);
    }

    @Override
    public boolean usesMongo() {
        return true;
    }

    @Override
    public boolean appliesTo(EnvContext env) {
        return env.db() != null;
    }

    @Override
    public CheckResult run(EnvContext env, Instant now) {
        var db = env.db();
        var from = now.minus(Duration.ofHours(props.lookbackHours()));
        var to = now.minus(Duration.ofMinutes(props.minStuckMinutes()));

        var candidates = db.getCollection("document")
                .find(queries.inPipelineLeafDocs(db, from, to))
                .projection(Projections.include("parentDocumentId", "lastModifiedDate", "customerId"))
                .sort(Sorts.ascending("lastModifiedDate"))
                .limit(MAX_CANDIDATES)
                .maxTime(DocQueries.MAX_TIME_SECONDS, TimeUnit.SECONDS)
                .into(new ArrayList<>());

        var stuck = new ArrayList<Stuck>();
        var parentOf = new HashMap<String, String>();
        int lookups = 0;
        for (var doc : candidates) {
            if (lookups >= MAX_AUDIT_LOOKUPS) {
                break; // Unresolved candidates are not counted: better a partial count than a false one.
            }
            lookups++;
            var id = doc.getString("_id");
            var verdict = rule.evaluate(DocQueries.toInstant(doc.getDate("lastModifiedDate")), latestAudit(db, id), now);
            if (verdict.stuck()) {
                stuck.add(new Stuck(id, verdict.stage(), verdict.idleMinutes(), doc.getString("customerId")));
                var parent = doc.getString("parentDocumentId");
                if (parent != null) {
                    parentOf.put(id, parent);
                }
            }
        }
        var inReview = parentsInReview(db, parentOf.values());
        stuck.removeIf(s -> inReview.contains(parentOf.get(s.id())));

        boolean partial = candidates.size() >= MAX_CANDIDATES || lookups < candidates.size();
        return new CheckResult(findings(env, stuck, partial, now), Map.of("stuck", (double) stuck.size()));
    }

    private List<Finding> findings(EnvContext env, List<Stuck> stuck, boolean partial, Instant now) {
        Map<String, List<Stuck>> byStage = new TreeMap<>();
        stuck.forEach(s -> byStage.computeIfAbsent(s.stage(), k -> new ArrayList<>()).add(s));
        var findings = new ArrayList<Finding>();
        // Many stuck at one stage: one red row per stage.
        var lonely = new ArrayList<Stuck>();
        byStage.forEach((stage, docs) -> {
            docs.sort(Comparator.comparingLong(Stuck::idleMinutes).reversed());
            if (docs.size() > props.thresholds().stuckMinDocs()) {
                findings.add(stuckFinding(env, Severity.CRITICAL, "Docs stuck at " + stage, docs, partial, now));
            } else {
                lonely.addAll(docs);
            }
        });
        // Even one stuck doc is worth a look (2026-11-02; before, a few were hidden until idle 4 h). One amber row
        // per env, not per stage: one row per stage was noisy (euprod 2026-10-28: 6 rows for one test client).
        if (!lonely.isEmpty()) {
            lonely.sort(Comparator.comparingLong(Stuck::idleMinutes).reversed());
            var stages = new TreeMap<String, Integer>();
            lonely.forEach(d -> stages.merge(d.stage(), 1, Integer::sum));
            var f = stuckFinding(env, Severity.WARNING, "Docs stuck", lonely, partial, now);
            var where = "at " + stages.entrySet().stream().map(e -> e.getKey() + " " + e.getValue())
                    .collect(java.util.stream.Collectors.joining(", "));
            findings.add(new Finding(f.severity(), f.title(), f.count(), where + " · " + f.detail(), f.sampleIds(), f.links(), f.firstStep()));
        }
        return findings;
    }

    /** {@code docs} sorted oldest first. */
    private Finding stuckFinding(EnvContext env, Severity severity, String title, List<Stuck> docs, boolean partial, Instant now) {
        var oldest = docs.get(0);
        var range = GrafanaLinks.around(now.minus(Duration.ofMinutes(oldest.idleMinutes())), now);
        return new Finding(severity, title, docs.size(),
                "oldest idle " + idle(oldest.idleMinutes()) + " · " + clients(env, docs) + (partial ? " (partial scan)" : ""),
                docs.stream().limit(props.sampleSize()).map(Stuck::id).toList(),
                GrafanaLinks.docLinks(env, props.logNamespaces(), List.of(oldest.id()), "oldest stuck doc", range[0], range[1]))
                .withFirstStep(FIRST_STEP);
    }

    /** "clients: Sedgwick-Vail 12, Acme 3" (top 3 by stuck docs). */
    private String clients(EnvContext env, List<Stuck> docs) {
        var byClient = new java.util.HashMap<String, Integer>();
        docs.forEach(d -> byClient.merge(names.client(env, d.customerId()), 1, Integer::sum));
        return "clients: " + byClient.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(3).map(e -> e.getKey() + " " + e.getValue())
                .collect(java.util.stream.Collectors.joining(", "))
                + (byClient.size() > 3 ? " +" + (byClient.size() - 3) + " more" : "");
    }

    /** "45 min", "5 h", "3 d 4 h". */
    public static String idle(long minutes) {
        return minutes < 120 ? minutes + " min" : minutes < 2880 ? minutes / 60 + " h" : minutes / 1440 + " d " + (minutes % 1440) / 60 + " h";
    }

    /** audit has a documentId index; sorting one doc's rows in memory is cheap. */
    private Optional<StuckRule.Activity> latestAudit(MongoDatabase db, String documentId) {
        var row = db.getCollection("audit")
                .find(Filters.and(Filters.eq("documentId", documentId), Filters.exists("moduleName")))
                .projection(Projections.include("moduleName", "createdDate"))
                .sort(Sorts.descending("createdDate"))
                .limit(1)
                .maxTime(DocQueries.MAX_TIME_SECONDS, TimeUnit.SECONDS)
                .first();
        if (row == null || row.getDate("createdDate") == null) {
            return Optional.empty();
        }
        return Optional.of(new StuckRule.Activity(row.getString("moduleName"), row.getDate("createdDate").toInstant()));
    }

    /** A child of a parent in a review state is waiting for a human, not stuck. */
    private HashSet<String> parentsInReview(MongoDatabase db, java.util.Collection<String> parentIds) {
        var result = new HashSet<String>();
        if (parentIds.isEmpty()) {
            return result;
        }
        db.getCollection("document")
                .find(Filters.and(Filters.in("_id", new HashSet<>(parentIds)),
                        Filters.in("subStatus", props.reviewSubStatuses())))
                .projection(Projections.include("_id"))
                .maxTime(DocQueries.MAX_TIME_SECONDS, TimeUnit.SECONDS)
                .forEach((Document d) -> result.add(d.getString("_id")));
        return result;
    }
}
