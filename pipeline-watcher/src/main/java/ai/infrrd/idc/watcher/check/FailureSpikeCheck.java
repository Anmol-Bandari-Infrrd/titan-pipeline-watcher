package ai.infrrd.idc.watcher.check;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.bson.Document;
import org.springframework.stereotype.Component;

import ai.infrrd.idc.watcher.check.CheckResult.Finding;
import ai.infrrd.idc.watcher.check.CheckResult.Severity;
import ai.infrrd.idc.watcher.config.WatcherProperties;
import ai.infrrd.idc.watcher.env.AccountNames;
import ai.infrrd.idc.watcher.env.EnvContext;

import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Accumulators;
import com.mongodb.client.model.Aggregates;
import com.mongodb.client.model.Filters;

/**
 * Failures per customer in the last 30 min vs the same window yesterday.
 * Uses the {status:1, lastModifiedDate:1} index. Baseline is approximate: a doc that failed
 * yesterday and was reprocessed since no longer counts toward yesterday.
 */
@Component
public class FailureSpikeCheck implements Check {

    private static final Duration WINDOW = Duration.ofMinutes(30);

    private final WatcherProperties props;
    private final AccountNames names;

    public FailureSpikeCheck(WatcherProperties props, AccountNames names) {
        this.props = props;
        this.names = names;
    }

    @Override
    public String name() {
        return "failure-spike";
    }

    @Override
    public Duration interval() {
        return Duration.ofMinutes(2);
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
        var current = failuresByCustomer(env.db(), now.minus(WINDOW), now);
        var baseline = failuresByCustomer(env.db(), now.minus(WINDOW).minus(Duration.ofDays(1)), now.minus(Duration.ofDays(1)));
        var t = props.thresholds();

        var findings = new ArrayList<Finding>();
        long total = 0;
        for (var e : current.entrySet()) {
            long count = e.getValue();
            total += count;
            long base = baseline.getOrDefault(e.getKey(), 0L);
            if (count > t.failureMinCount() && count > t.failureSpikeFactor() * (base + 1)) {
                var failed = sampleFailed(env.db(), e.getKey(), now);
                findings.add(new Finding(Severity.CRITICAL, "Failure spike · " + names.client(env, e.getKey()),
                        count, "last 30 min; same window yesterday: " + base, failed,
                        GrafanaLinks.docLinks(env, props.logNamespaces(), failed, "failed docs", now.minus(Duration.ofHours(1)), now))
                        .withFirstStep("Trace one of the failed docs (click its ID) to see which module failed and why. "
                                + "Then check that module's logs and whether a deploy or config change for this client just happened."));
            }
        }
        return new CheckResult(findings, Map.of("failed30m", (double) total));
    }

    /** A few of this client's latest failed docs, to trace. */
    private List<String> sampleFailed(MongoDatabase db, String customerId, Instant now) {
        return db.getCollection("document")
                .find(Filters.and(Filters.eq("status", "PROCESSING_FAILED"),
                        Filters.gte("lastModifiedDate", Date.from(now.minus(WINDOW))),
                        Filters.eq("customerId", customerId)))
                .projection(com.mongodb.client.model.Projections.include("_id"))
                .limit(5)
                .maxTime(DocQueries.MAX_TIME_SECONDS, TimeUnit.SECONDS)
                .map(d -> String.valueOf(d.get("_id")))
                .into(new ArrayList<>());
    }

    private Map<String, Long> failuresByCustomer(MongoDatabase db, Instant from, Instant to) {
        var result = new HashMap<String, Long>();
        db.getCollection("document").aggregate(List.of(
                Aggregates.match(Filters.and(
                        Filters.eq("status", "PROCESSING_FAILED"),
                        Filters.gte("lastModifiedDate", Date.from(from)),
                        Filters.lt("lastModifiedDate", Date.from(to)))),
                Aggregates.group("$customerId", Accumulators.sum("n", 1))))
                .maxTime(DocQueries.MAX_TIME_SECONDS, TimeUnit.SECONDS)
                .forEach((Document d) -> result.put(String.valueOf(d.get("_id")), ((Number) d.get("n")).longValue()));
        return result;
    }
}
