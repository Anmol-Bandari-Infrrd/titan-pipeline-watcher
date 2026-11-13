package ai.infrrd.idc.watcher.check;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.bson.Document;
import org.springframework.stereotype.Component;

import ai.infrrd.idc.watcher.check.CheckResult.Finding;
import ai.infrrd.idc.watcher.check.CheckResult.Severity;
import ai.infrrd.idc.watcher.config.WatcherProperties;
import ai.infrrd.idc.watcher.env.EnvContext;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Projections;

/**
 * Docs the platform itself failed: a pod crash or restart made RabbitMQ redeliver their message, and the
 * orchestrator rejected the retry ("Skipping redelivered message"). Unlike bad client files, every one of these
 * is safe to replay, so even one is worth a row.
 *
 * Most redeliveries recover on their own (swbcprod, 2026-10-28 → 11-04: 170 docs hit it, 1 ended failed), so
 * only docs still PROCESSING_FAILED count. 2026-11-03: splitter OOM kills left 99a37204… failed and nothing caught it.
 */
@Component
public class PlatformDropCheck implements Check {

    /** Long enough that a drop overnight is still on the board in the morning; replaying it clears the row. */
    private static final Duration WINDOW = Duration.ofHours(24);
    static final Pattern REDELIVERED = Pattern.compile("Skipping redelivered message");

    static final String FIRST_STEP = "These docs failed because a pod crashed or restarted mid-way, not because of the file. "
            + "Check the Pods row for an OOMKilled / restart around the same time, then replay the docs (by runbook).";

    private static final Duration SLICE = Duration.ofHours(1);
    /** Re-read a little before the last scan's end: audit rows can land a few seconds late. */
    private static final Duration OVERLAP = Duration.ofMinutes(2);

    private record Drop(String module, Instant at) {
    }

    /** Per env: drops found in the last 24 h and how far the audit has been scanned (in memory; a restart backfills). */
    private static final class Seen {
        Instant scannedUntil;
        final Map<String, Drop> moduleByDoc = new HashMap<>();
    }

    private final Map<String, Seen> drops = new ConcurrentHashMap<>();
    private final WatcherProperties props;

    public PlatformDropCheck(WatcherProperties props) {
        this.props = props;
    }

    @Override
    public String name() {
        return "platform-drops";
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
        var seen = drops.computeIfAbsent(env.name(), k -> new Seen());
        synchronized (seen) {
            // Only scan what's new since the last run; one 24 h query timed out on auprod (2026-11-04, 17k failed rows/day).
            // After a restart the 24 h backfill goes in 1 h slices, and progress is kept if a slice fails.
            var from = seen.scannedUntil == null ? now.minus(WINDOW) : seen.scannedUntil.minus(OVERLAP);
            while (from.isBefore(now)) {
                var to = from.plus(SLICE).isBefore(now) ? from.plus(SLICE) : now;
                scan(env, from, to, seen.moduleByDoc);
                seen.scannedUntil = to;
                from = to;
            }
            seen.moduleByDoc.values().removeIf(d -> d.at().isBefore(now.minus(WINDOW)));
        }
        var moduleByDoc = new HashMap<String, String>();
        synchronized (seen) {
            seen.moduleByDoc.forEach((doc, d) -> moduleByDoc.put(doc, d.module()));
        }

        var stillFailed = new HashSet<String>();
        if (!moduleByDoc.isEmpty()) {
            env.db().getCollection("document")
                    .find(Filters.and(Filters.in("_id", moduleByDoc.keySet()), Filters.eq("status", "PROCESSING_FAILED")))
                    .projection(Projections.include("_id"))
                    .maxTime(DocQueries.MAX_TIME_SECONDS, TimeUnit.SECONDS)
                    .forEach((Document d) -> stillFailed.add(String.valueOf(d.get("_id"))));
        }

        var finding = finding(moduleByDoc, stillFailed, props.sampleSize());
        if (finding == null) {
            return CheckResult.healthy(Map.of("platformDrops24h", 0.0));
        }
        return new CheckResult(List.of(finding.withLinks(GrafanaLinks.docLinks(env, props.logNamespaces(),
                finding.sampleIds(), "dropped docs", now.minus(WINDOW), now))),
                Map.of("platformDrops24h", (double) finding.count()));
    }

    private static void scan(EnvContext env, Instant from, Instant to, Map<String, Drop> into) {
        // No documentId filter on the server: "documentId != null" let the planner try the documentId index and time out.
        env.db().getCollection("audit")
                .find(Filters.and(
                        Filters.gte("createdDate", Date.from(from)),
                        Filters.lt("createdDate", Date.from(to)),
                        Filters.eq("isFailed", true),
                        Filters.regex("error.errorMessage", REDELIVERED)))
                .projection(Projections.include("documentId", "moduleName", "createdDate"))
                .maxTime(DocQueries.MAX_TIME_SECONDS, TimeUnit.SECONDS)
                .forEach((Document d) -> {
                    var doc = d.getString("documentId");
                    if (doc != null) {
                        into.putIfAbsent(doc, new Drop(String.valueOf(d.get("moduleName")), d.getDate("createdDate").toInstant()));
                    }
                });
    }

    /** One amber row for the docs that are still failed, or null when none are. */
    static Finding finding(Map<String, String> moduleByDoc, java.util.Set<String> stillFailed, int sampleSize) {
        var docs = moduleByDoc.keySet().stream().filter(stillFailed::contains).sorted().toList();
        if (docs.isEmpty()) {
            return null;
        }
        var modules = new TreeSet<String>();
        docs.forEach(d -> modules.add(moduleByDoc.get(d)));
        var detail = docs.size() + (docs.size() == 1 ? " doc" : " docs") + " failed after a pod crash/restart in the last 24 h"
                + " (\"Skipping redelivered message\" at " + String.join(", ", modules) + "); safe to replay";
        return new Finding(Severity.WARNING, "Docs dropped by the platform", docs.size(), detail,
                new ArrayList<>(docs.stream().limit(sampleSize).toList())).withFirstStep(FIRST_STEP);
    }
}
