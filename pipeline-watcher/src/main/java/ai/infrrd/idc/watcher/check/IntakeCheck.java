package ai.infrrd.idc.watcher.check;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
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
 * Silent client outage: a client's uploads in the last 2 h far below its usual for that time of the
 * week (median of the same 2 h on each of the last 3 weeks). Nothing fails when a client stops
 * sending, so no other check sees it. Uploads = top-level documents (no parentDocumentId); split
 * children vary wildly with page counts. Uses the createdDate index.
 */
@Component
public class IntakeCheck implements Check {

    static final Duration WINDOW = Duration.ofHours(2);
    static final int WEEKS = 3;
    /** A spike this many times the usual (and at least SPIKE_MIN uploads) is shown as info: capacity heads-up. */
    static final double SPIKE_FACTOR = 3;
    static final int SPIKE_MIN = 100;
    static final String ALL = "*";

    record Verdict(String customerId, Severity severity, boolean drop, long current, long usual, List<Long> past) {
    }

    private final WatcherProperties props;
    private final AccountNames names;

    public IntakeCheck(WatcherProperties props, AccountNames names) {
        this.props = props;
        this.names = names;
    }

    @Override
    public String name() {
        return "intake";
    }

    @Override
    public Duration interval() {
        return Duration.ofMinutes(15);
    }

    @Override
    public boolean appliesTo(EnvContext env) {
        return env.db() != null;
    }

    @Override
    public boolean usesMongo() {
        return true;
    }

    @Override
    public CheckResult run(EnvContext env, Instant now) {
        var current = uploads(env.db(), now.minus(WINDOW), now);
        var past = new ArrayList<Map<String, Long>>();
        for (int w = 1; w <= WEEKS; w++) {
            var end = now.minus(Duration.ofDays(7L * w));
            past.add(uploads(env.db(), end.minus(WINDOW), end));
        }
        var findings = new ArrayList<Finding>();
        for (var v : evaluate(current, past, props.thresholds().intakeDropRatio(), props.thresholds().intakeMinBaseline())) {
            var who = ALL.equals(v.customerId()) ? "all clients" : names.client(env, v.customerId());
            var detail = v.current() + " uploads in the last 2 h; usually " + v.usual()
                    + " (same 2 h on the last 3 weeks: " + v.past().stream().map(String::valueOf).reduce((a, b) -> a + ", " + b).orElse("") + ")";
            findings.add(new Finding(v.severity(), (v.drop() ? "Intake drop · " : "Intake spike · ") + who, v.current(), detail, List.of())
                    .withFirstStep(v.drop()
                            ? "Client may have stopped sending (their outage, expired API key, SFTP job). Check our intake is healthy "
                                    + "(gateway, file-handler logs), then CS checks with the client."
                            : "Not a fault: expect longer queues. Watch backlog and autoscalers at max."));
        }
        long total = current.values().stream().mapToLong(Long::longValue).sum();
        return new CheckResult(findings, Map.of("uploads2h", (double) total));
    }

    /**
     * Pure rule, unit-tested. Per client and for the env as a whole ({@link #ALL}): drop when the usual
     * (median of the past windows, missing = 0) is at least {@code minBaseline} and the current count is
     * below {@code dropRatio} of it. The whole env dropping is CRITICAL (intake itself may be down).
     */
    static List<Verdict> evaluate(Map<String, Long> current, List<Map<String, Long>> past, double dropRatio, int minBaseline) {
        var verdicts = new ArrayList<Verdict>();
        var clients = new HashSet<>(current.keySet());
        past.forEach(p -> clients.addAll(p.keySet()));
        for (var c : clients) {
            var counts = past.stream().map(p -> p.getOrDefault(c, 0L)).toList();
            verdict(c, current.getOrDefault(c, 0L), counts, dropRatio, minBaseline, Severity.WARNING).ifPresent(verdicts::add);
        }
        var totals = past.stream().map(p -> p.values().stream().mapToLong(Long::longValue).sum()).toList();
        long now = current.values().stream().mapToLong(Long::longValue).sum();
        verdict(ALL, now, totals, dropRatio, minBaseline, Severity.CRITICAL).filter(Verdict::drop).ifPresent(verdicts::add);
        return verdicts;
    }

    private static java.util.Optional<Verdict> verdict(String id, long now, List<Long> past, double dropRatio, int minBaseline,
            Severity dropSeverity) {
        long usual = median(past);
        if (usual >= minBaseline && now < dropRatio * usual) {
            return java.util.Optional.of(new Verdict(id, dropSeverity, true, now, usual, past));
        }
        if (now >= SPIKE_MIN && now > SPIKE_FACTOR * Math.max(usual, 1)) {
            return java.util.Optional.of(new Verdict(id, Severity.INFO, false, now, usual, past));
        }
        return java.util.Optional.empty();
    }

    static long median(List<Long> values) {
        if (values.isEmpty()) {
            return 0;
        }
        var sorted = values.stream().sorted().toList();
        int n = sorted.size();
        return n % 2 == 1 ? sorted.get(n / 2) : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
    }

    private static Map<String, Long> uploads(MongoDatabase db, Instant from, Instant to) {
        var result = new HashMap<String, Long>();
        db.getCollection("document").aggregate(List.of(
                Aggregates.match(Filters.and(
                        Filters.gte("createdDate", Date.from(from)),
                        Filters.lt("createdDate", Date.from(to)),
                        Filters.eq("parentDocumentId", null))),
                Aggregates.group("$customerId", Accumulators.sum("n", 1))))
                .maxTime(DocQueries.MAX_TIME_SECONDS, TimeUnit.SECONDS)
                .forEach((Document d) -> result.put(String.valueOf(d.get("_id")), ((Number) d.get("n")).longValue()));
        return result;
    }
}
