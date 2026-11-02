package ai.infrrd.idc.watcher.check;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import ai.infrrd.idc.watcher.check.CheckResult.Finding;
import ai.infrrd.idc.watcher.check.CheckResult.Severity;
import ai.infrrd.idc.watcher.env.EnvContext;
import ai.infrrd.idc.watcher.env.GrafanaClient;
import ai.infrrd.idc.watcher.env.MongoHealth;

/**
 * Mongo "Slow query" log lines (Loki, namespace base) compared with the same 15 min yesterday and a
 * week ago. The level swings a lot by env and hour (usprod: 120 now vs 2,589 a day earlier on
 * 2026-10-28), so only a clear jump over both baselines fires. Collection scans are listed as info.
 * Only the primary's lines count (pod from the exporter's my_state), now and in the baselines: that's where the
 * apps' queries run. A secondary's lines are replication applying writes (swbcprod 2026-11-02: 6,447/h on a
 * secondary, 6,360 of them generic_model_raw_output, vs 36 on the primary). If the primary isn't known, all
 * members count. After a failover the baselines are the new primary's secondary days, so one false jump is possible.
 */
@Component
public class MongoSlowQueryCheck implements Check {

    private final MongoHealth health;

    public MongoSlowQueryCheck(MongoHealth health) {
        this.health = health;
    }

    /** Slow-query lines in 15 min before a jump is worth showing. */
    static final int MIN_LINES = 200;
    static final double JUMP_FACTOR = 3;


    @Override
    public String name() {
        return "mongo-slow";
    }

    @Override
    public Duration interval() {
        return Duration.ofMinutes(15);
    }

    @Override
    public boolean appliesTo(EnvContext env) {
        return env.grafana() != null;
    }

    @Override
    public CheckResult run(EnvContext env, Instant now) throws Exception {
        var g = env.grafana();
        var primary = primaryPod(g);
        var stream = primary == null ? "{namespace=\"base\"}" : "{namespace=\"base\", pod=\"" + primary + "\"}";
        var slow = stream + " |= \"Slow query\"";
        var where = primary == null ? "" : " on the primary (" + primary + ")";
        double current = total(g.logInstantQuery("sum(count_over_time(" + slow + " [15m]))", now));
        double dayAgo = total(g.logInstantQuery("sum(count_over_time(" + slow + " [15m] offset 1d))", now));
        double weekAgo = total(g.logInstantQuery("sum(count_over_time(" + slow + " [15m] offset 7d))", now));
        double usual = Math.max(dayAgo, weekAgo);
        health.recordSlow(env.name(), new MongoHealth.SlowQueries(now, current, dayAgo, weekAgo));

        var findings = new ArrayList<Finding>();
        if (current >= MIN_LINES && current > JUMP_FACTOR * usual) {
            var top = byNamespace(g, slow, "15m", now);
            findings.add(new Finding(Severity.WARNING, "Mongo slow queries jumped", Math.round(current),
                    "slow queries in 15 min" + where + " vs " + Math.round(dayAgo) + " yesterday, " + Math.round(weekAgo) + " last week · top: " + top,
                    List.of(),
                    GrafanaLinks.of(env, () -> g.logsLink("Mongo slow-query lines", "base", null, "|= \"Slow query\"",
                            now.minus(Duration.ofMinutes(15)), now)))
                    .withFirstStep("Look at the top collection: a missing index or a new heavy query. The log line's appName names the service."));
        }
        var scans = byNamespace(g, slow + " |= \"COLLSCAN\"", "1h", now);
        if (!scans.isEmpty()) {
            findings.add(new Finding(Severity.INFO, "Mongo collection scans", 0, "slow queries without an index" + where + ", last 1 h: " + scans,
                    List.of(),
                    GrafanaLinks.of(env, () -> g.logsLink("COLLSCAN lines", "base", null, "|= \"Slow query\" |= \"COLLSCAN\"",
                            now.minus(Duration.ofHours(1)), now)))
                    .withFirstStep("Add an index for the collection's query shape (DevOps / service owner)."));
        }
        return new CheckResult(findings, Map.of("mongoSlow15m", current));
    }

    /** The primary mongod's pod (e.g. mng-mongodb-0), or null when the exporter doesn't say. */
    static String primaryPod(GrafanaClient g) throws Exception {
        return g.instantQuery("max by (pod) (mongodb_mongod_replset_my_state) == 1").stream()
                .map(s -> s.labels().get("pod")).filter(java.util.Objects::nonNull).findFirst().orElse(null);
    }

    /** "ns (count), ..." for the top 3 namespaces; lines that aren't JSON are skipped. */
    private static String byNamespace(GrafanaClient g, String selector, String range, Instant now) throws Exception {
        var rows = g.logInstantQuery("topk(3, sum by (ns) (count_over_time(" + selector
                + " | json ns=\"attr.ns\" | __error__=\"\" [" + range + "])))", now);
        return rows.stream().sorted(Comparator.comparingDouble(GrafanaClient.Sample::value).reversed())
                .map(s -> s.labels().getOrDefault("ns", "?") + " (" + Math.round(s.value()) + ")")
                .collect(Collectors.joining(", "));
    }

    private static double total(List<GrafanaClient.Sample> samples) {
        return samples.stream().mapToDouble(GrafanaClient.Sample::value).sum();
    }
}
