package ai.infrrd.idc.watcher.check;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import ai.infrrd.idc.watcher.check.CheckResult.Finding;
import ai.infrrd.idc.watcher.check.CheckResult.Severity;
import ai.infrrd.idc.watcher.config.WatcherProperties;
import ai.infrrd.idc.watcher.env.EnvContext;
import ai.infrrd.idc.watcher.env.MongoGuard;
import ai.infrrd.idc.watcher.env.MongoHealth;

/**
 * Replica-set health from the mongodb exporter (present on all 9 prods, checked 2026-10-28).
 * Every prod runs primary + one secondary + arbiter, so a missing secondary means no failover and
 * no safe place for our reads. Also feeds {@link MongoGuard}, which pauses our own Mongo reads.
 *
 * Note: two exporters report the same members, so counts come in pairs; only "zero secondaries" matters.
 */
@Component
public class MongoHealthCheck implements Check {

    private final WatcherProperties props;
    private final MongoGuard guard;
    private final MongoHealth health;

    public MongoHealthCheck(WatcherProperties props, MongoGuard guard, MongoHealth health) {
        this.props = props;
        this.guard = guard;
        this.health = health;
    }

    @Override
    public String name() {
        return "mongo";
    }

    @Override
    public Duration interval() {
        return Duration.ofMinutes(1);
    }

    @Override
    public boolean appliesTo(EnvContext env) {
        return env.grafana() != null;
    }

    @Override
    public CheckResult run(EnvContext env, Instant now) throws Exception {
        var g = env.grafana();
        var t = props.thresholds();
        double lagNow = value(g.instantQuery("max(mongodb_mongod_replset_member_replication_lag)"));
        double lockNow = value(g.instantQuery("max(mongodb_mongod_global_lock_current_queue)"));
        // The guard uses the lowest value of the last 3 min: lag of 10-20 s for a minute or two is normal
        // on every prod (snprod: 183 min above 10 s in one day, 2026-10-28), only sustained lag should pause us.
        double lag3m = value(g.instantQuery("min_over_time(max(mongodb_mongod_replset_member_replication_lag)[3m:1m])"));
        double lock3m = value(g.instantQuery("min_over_time(max(mongodb_mongod_global_lock_current_queue)[3m:1m])"));
        guard.record(env.name(), lag3m, lock3m, now);

        var findings = new ArrayList<Finding>();
        double lag5m = value(g.instantQuery("min_over_time(max(mongodb_mongod_replset_member_replication_lag)[5m:1m])"));
        if (lag5m > t.replLagSeconds()) {
            findings.add(new Finding(Severity.CRITICAL, "Mongo replication lag", Math.round(lagNow),
                    "secondary " + Math.round(lagNow) + " s behind the primary (above " + t.replLagSeconds() + " s for 5 min)",
                    List.of()).withFirstStep(DEVOPS_MONGO));
        }
        var members = members(g);
        boolean exporterUp = !members.isEmpty();
        var secondaries = members.stream().filter(m -> m.state().equals("SECONDARY")).toList();
        if (exporterUp && members.stream().noneMatch(m -> m.state().equals("PRIMARY") && m.healthy())) {
            findings.add(new Finding(Severity.CRITICAL, "Mongo has no primary", 0,
                    "no healthy PRIMARY member: every write (new docs, status updates) fails", List.of())
                    .withFirstStep(DEVOPS_MONGO));
        }
        for (var m : members) {
            if (!m.healthy()) {
                findings.add(new Finding(Severity.CRITICAL, "Mongo member down · " + m.name(), 0,
                        m.state() + " reported unhealthy by the replica set", List.of()).withFirstStep(DEVOPS_MONGO));
            }
        }
        if (exporterUp && secondaries.isEmpty()) {
            findings.add(new Finding(Severity.CRITICAL, "Mongo secondary missing", 0,
                    "no SECONDARY member: no failover, and the watcher's Mongo reads fail (they never fall back to the primary)",
                    List.of()).withFirstStep(DEVOPS_MONGO));
        }
        double lock5m = value(g.instantQuery("min_over_time(max(mongodb_mongod_global_lock_current_queue)[5m:1m])"));
        if (lock5m > t.guardLockQueue()) {
            findings.add(new Finding(Severity.WARNING, "Mongo lock queue", Math.round(lockNow),
                    "operations waiting on Mongo's global lock for 5 min", List.of())
                    .withFirstStep("Find the heavy operation (Mongo currentOp / slow-query log, by appName); DevOps if it's not ours."));
        }
        try {
            health.record(env.name(), snapshot(g, members, lagNow, lag5m, lockNow, lock5m, now));
        } catch (java.io.IOException | RuntimeException e) {
            // Page details only: never fail the health rules above because of them.
            org.slf4j.LoggerFactory.getLogger(MongoHealthCheck.class).debug("{}: mongo page snapshot failed: {}", env.name(), e.toString());
        }
        guard.blocked(env.name(), now).ifPresent(reason -> findings.add(new Finding(Severity.INFO,
                "Watcher's Mongo checks paused", 0, reason + " for 3 min: Mongo checks keep their last result until it recovers",
                List.of())));
        return new CheckResult(findings, Map.of("mongoLagSeconds", lagNow));
    }

    /** Members as the replica set sees them (both exporters report them; the label set is the same). */
    private static List<MongoHealth.Member> members(ai.infrrd.idc.watcher.env.GrafanaClient g) throws java.io.IOException, InterruptedException {
        var list = new ArrayList<MongoHealth.Member>();
        for (var s : g.instantQuery("min by (member_idx, member_state) (mongodb_members_health)")) {
            var name = s.labels().getOrDefault("member_idx", "?");
            list.add(new MongoHealth.Member(name.contains(".") ? name.substring(0, name.indexOf('.')) : name,
                    s.labels().getOrDefault("member_state", "?"), s.value() >= 1));
        }
        list.sort(java.util.Comparator.comparing(MongoHealth.Member::name));
        return list;
    }

    /** The extra numbers for the Mongo health page: cheap instant queries, about 1 s each. */
    private static MongoHealth.Snapshot snapshot(ai.infrrd.idc.watcher.env.GrafanaClient g, List<MongoHealth.Member> members,
            double lagNow, double lag5m, double lockNow, double lock5m, Instant now) throws java.io.IOException, InterruptedException {
        // The primary's own exporter (my_state 1) gives its connections, operations and latency.
        var primary = "on (pod) (max by (pod) (mongodb_mongod_replset_my_state) == 1)";
        var ops = new java.util.TreeMap<String, Double>();
        for (var s : g.instantQuery("sum by (pod, type) (rate(mongodb_op_counters_total[5m])) and " + primary)) {
            ops.put(s.labels().getOrDefault("type", "?"), s.value());
        }
        var latency = new java.util.HashMap<String, Double>();
        for (var s : g.instantQuery("(sum by (pod, type) (rate(mongodb_mongod_op_latencies_latency_total[5m]))"
                + " / sum by (pod, type) (rate(mongodb_mongod_op_latencies_ops_total[5m]) > 0)) and " + primary)) {
            latency.put(s.labels().getOrDefault("type", "?"), s.value() / 1000); // microseconds -> ms
        }
        var disks = new ArrayList<MongoHealth.Disk>();
        var full = new java.util.HashMap<String, Double>();
        // Days left at the last 24 h's growth (only volumes that are growing).
        for (var s : g.instantQuery("max by (persistentvolumeclaim) (kubelet_volume_stats_available_bytes{persistentvolumeclaim=~\".*mongo.*\"})"
                + " / -(min by (persistentvolumeclaim) (deriv(kubelet_volume_stats_available_bytes{persistentvolumeclaim=~\".*mongo.*\"}[24h])) < 0) / 86400")) {
            if (s.value() < 365) { // "full in 4,301 days" is noise, not information
                full.put(s.labels().get("persistentvolumeclaim"), s.value());
            }
        }
        for (var s : g.instantQuery("max by (persistentvolumeclaim) (1 - kubelet_volume_stats_available_bytes{persistentvolumeclaim=~\".*mongo.*\"}"
                + " / kubelet_volume_stats_capacity_bytes{persistentvolumeclaim=~\".*mongo.*\"})")) {
            var name = s.labels().get("persistentvolumeclaim");
            disks.add(new MongoHealth.Disk(name, s.value(), full.get(name)));
        }
        disks.sort(java.util.Comparator.comparing(MongoHealth.Disk::name));
        return new MongoHealth.Snapshot(now, members, lagNow, lag5m,
                value(g.instantQuery("max(max_over_time(mongodb_mongod_replset_member_replication_lag[1h]))")),
                lockNow, lock5m,
                first(g.instantQuery("max(mongodb_connections{state=\"current\"} and " + primary + ")")),
                first(g.instantQuery("max(mongodb_connections{state=\"available\"} and " + primary + ")")),
                ops, latency.get("read"), latency.get("write"),
                first(g.instantQuery("min((mongodb_mongod_replset_oplog_head_timestamp - mongodb_mongod_replset_oplog_tail_timestamp) / 3600)")),
                first(g.instantQuery("min(mongodb_instance_uptime_seconds)")),
                disks);
    }

    private static Double first(List<ai.infrrd.idc.watcher.env.GrafanaClient.Sample> samples) {
        return samples.isEmpty() || Double.isNaN(samples.get(0).value()) ? null : samples.get(0).value();
    }

    static final String DEVOPS_MONGO = "DevOps: check the Mongo replica set (members, disk, network). "
            + "The watcher pauses its own Mongo reads while lag is above the guard limit.";

    private static double value(List<ai.infrrd.idc.watcher.env.GrafanaClient.Sample> samples) {
        return samples.stream().mapToDouble(ai.infrrd.idc.watcher.env.GrafanaClient.Sample::value).max().orElse(0);
    }
}
