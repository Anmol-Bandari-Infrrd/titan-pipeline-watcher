package ai.infrrd.idc.watcher.env;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

import ai.infrrd.idc.watcher.config.WatcherProperties;

/**
 * Never add load to a struggling replica set: the "mongo" check records each env's replication lag
 * and lock queue (from Prometheus), and Mongo-reading checks are skipped while either is too high.
 * Readings older than 5 min are ignored, so a broken Prometheus never blocks Mongo checks forever.
 */
@Component
public class MongoGuard {

    private static final Duration FRESH = Duration.ofMinutes(5);

    private record Reading(double lagSeconds, double lockQueue, Instant at) {
    }

    private final WatcherProperties props;
    private final Map<String, Reading> readings = new ConcurrentHashMap<>();

    public MongoGuard(WatcherProperties props) {
        this.props = props;
    }

    public void record(String env, double lagSeconds, double lockQueue, Instant at) {
        readings.put(env, new Reading(lagSeconds, lockQueue, at));
    }

    /** Why Mongo reads should pause for this env right now, or empty when they may run. */
    public Optional<String> blocked(String env, Instant now) {
        var r = readings.get(env);
        if (r == null || r.at().plus(FRESH).isBefore(now)) {
            return Optional.empty();
        }
        var t = props.thresholds();
        if (r.lagSeconds() > t.guardLagSeconds()) {
            return Optional.of("Mongo reads paused: replication lag " + Math.round(r.lagSeconds()) + "s");
        }
        if (r.lockQueue() > t.guardLockQueue()) {
            return Optional.of("Mongo reads paused: " + Math.round(r.lockQueue()) + " ops waiting on the lock");
        }
        return Optional.empty();
    }
}
