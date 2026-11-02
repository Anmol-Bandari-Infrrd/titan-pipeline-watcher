package ai.infrrd.idc.watcher.env;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

import ai.infrrd.idc.watcher.config.WatcherProperties;

/**
 * The latest Mongo picture per env, for the Mongo health page. Filled by the "mongo" check (every minute)
 * and the "mongo-slow" check (every 15 min) from Prometheus / Loki, so opening the page adds no load.
 * The page's colour uses the same limits as the board's Mongo and disk rules.
 */
@Component
public class MongoHealth {

    /** A snapshot older than this is shown as "no recent data". */
    static final Duration FRESH = Duration.ofMinutes(5);

    public record Member(String name, String state, boolean healthy) {
    }

    public record Disk(String name, double usedRatio, Double daysToFull) {
    }

    /** {@code uptimeSeconds}: the most recently restarted mongod. Latencies in ms, on the primary. */
    public record Snapshot(Instant at, List<Member> members, double lagNow, double lag5m, double lagMax1h, double lockNow,
            double lock5m, Double connections, Double connectionsAvailable, Map<String, Double> opsPerSecond,
            Double readMs, Double writeMs, Double oplogHours, Double uptimeSeconds, List<Disk> disks) {
    }

    public record SlowQueries(Instant at, double last15m, double yesterday, double lastWeek) {
    }

    /** {@code status}: OK | WARNING | CRITICAL | UNKNOWN; {@code problems}: why, in plain words. */
    public record EnvHealth(String env, String status, List<String> problems, Snapshot snapshot, SlowQueries slow) {
    }

    private final WatcherProperties props;
    private final Map<String, Snapshot> snapshots = new ConcurrentHashMap<>();
    private final Map<String, SlowQueries> slow = new ConcurrentHashMap<>();

    public MongoHealth(WatcherProperties props) {
        this.props = props;
    }

    public void record(String env, Snapshot s) {
        snapshots.put(env, s);
    }

    public void recordSlow(String env, SlowQueries s) {
        slow.put(env, s);
    }

    public EnvHealth of(String env, Instant now) {
        var s = snapshots.get(env);
        var problems = new ArrayList<String>();
        var status = assess(s, props.thresholds(), now, problems);
        return new EnvHealth(env, status, problems, s, slow.get(env));
    }

    /** Pure: the env's colour and the reasons, from the same limits as the board's rules. */
    static String assess(Snapshot s, WatcherProperties.Thresholds t, Instant now, List<String> problems) {
        if (s == null) {
            problems.add("No data yet");
            return "UNKNOWN";
        }
        if (s.at().plus(FRESH).isBefore(now)) {
            problems.add("No data for " + Duration.between(s.at(), now).toMinutes() + " min (Grafana unreachable?)");
            return "UNKNOWN";
        }
        if (s.members().isEmpty()) {
            problems.add("Mongo exporter isn't reporting the replica set");
            return "UNKNOWN";
        }
        boolean crit = false;
        boolean warn = false;
        if (s.members().stream().noneMatch(m -> m.state().equals("PRIMARY") && m.healthy())) {
            problems.add("No healthy PRIMARY: writes fail");
            crit = true;
        }
        if (s.members().stream().noneMatch(m -> m.state().equals("SECONDARY") && m.healthy())) {
            problems.add("No healthy SECONDARY: no failover, and the watcher's reads fail");
            crit = true;
        }
        for (var m : s.members()) {
            if (!m.healthy()) {
                problems.add("Member down: " + m.name() + " (" + m.state() + ")");
                crit = true;
            }
        }
        if (s.lag5m() > t.replLagSeconds()) {
            problems.add("Secondary " + Math.round(s.lagNow()) + " s behind (over " + t.replLagSeconds() + " s for 5 min)");
            crit = true;
        }
        if (s.lock5m() > t.guardLockQueue()) {
            problems.add(Math.round(s.lockNow()) + " operations waiting on the global lock (over " + t.guardLockQueue() + " for 5 min)");
            warn = true;
        }
        for (var d : s.disks()) {
            long pct = Math.round(d.usedRatio() * 100);
            boolean soon = d.daysToFull() != null && d.daysToFull() < 7;
            if (d.usedRatio() >= t.pvcCritRatio() || soon) {
                problems.add("Disk " + d.name() + " " + pct + "% used" + (d.daysToFull() != null ? ", full in ~" + days(d.daysToFull()) : ""));
                crit = true;
            } else if (d.usedRatio() > t.pvcWarnRatio()) {
                problems.add("Disk " + d.name() + " " + pct + "% used" + (d.daysToFull() != null ? ", full in ~" + days(d.daysToFull()) : ""));
                warn = true;
            }
        }
        return crit ? "CRITICAL" : warn ? "WARNING" : "OK";
    }

    static String days(double d) {
        return d < 1 ? Math.round(d * 24) + " h" : Math.round(d) + " d";
    }
}
