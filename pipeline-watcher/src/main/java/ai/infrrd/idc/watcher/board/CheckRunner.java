package ai.infrrd.idc.watcher.board;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import ai.infrrd.idc.watcher.check.Check;
import ai.infrrd.idc.watcher.check.CheckResult;
import ai.infrrd.idc.watcher.config.WatcherProperties;
import ai.infrrd.idc.watcher.env.EnvContext;
import ai.infrrd.idc.watcher.env.EnvRegistry;
import ai.infrrd.idc.watcher.env.MongoGuard;

import com.mongodb.MongoException;
import com.mongodb.MongoSecurityException;
import com.mongodb.MongoTimeoutException;

import jakarta.annotation.PreDestroy;

/**
 * Runs every (env, check) pair on its own interval in a small thread pool. A slow or unreachable
 * env never delays the others, and the same pair never runs twice at once.
 *
 * Safety, so watching never adds to a problem:
 *  - kill switch: while the pause file exists nothing runs (checked every tick, i.e. within 15 s)
 *  - back-off: after 3 failures in a row a pair waits 2x, 4x ... its interval (max 15 min) between tries
 *  - Mongo guard: Mongo-reading checks are skipped while the env's replication lag / lock queue is high
 *  - silent mode: findings of checks listed in watcher.silent-checks are shown as INFO only
 */
@Component
public class CheckRunner {

    private static final Logger log = LoggerFactory.getLogger(CheckRunner.class);
    /** Checks mostly wait on network I/O; enough threads that one slow env can't starve the rest. */
    private static final int THREADS = 16;
    static final Duration MAX_BACKOFF = Duration.ofMinutes(15);
    static final Duration MAX_START_DELAY = Duration.ofMinutes(3);

    /** First run after startup: a random delay below half the interval, at most 3 min. */
    static Duration startDelayBound(Duration interval) {
        var half = interval.dividedBy(2);
        return half.compareTo(MAX_START_DELAY) > 0 ? MAX_START_DELAY : half;
    }

    private final EnvRegistry envs;
    private final List<Check> checks;
    private final StatusBoard board;
    private final MongoGuard guard;
    private final WatcherProperties props;
    private final Path pauseFile;
    private final Map<String, Integer> failuresInARow = new ConcurrentHashMap<>();
    private final ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    private final Map<String, Instant> lastStart = new ConcurrentHashMap<>();
    private final Set<String> running = ConcurrentHashMap.newKeySet();

    public CheckRunner(EnvRegistry envs, List<Check> checks, StatusBoard board, MongoGuard guard,
            WatcherProperties props) {
        this.envs = envs;
        this.checks = checks;
        this.board = board;
        this.guard = guard;
        this.props = props;
        this.pauseFile = Path.of(props.pauseFile() == null ? "./pipeline-watcher.paused" : props.pauseFile());
        var startedAt = Instant.now();
        for (var env : envs.all()) {
            board.register(env.name(), checks.stream().anyMatch(c -> c.appliesTo(env)));
            // Spread first runs over each check's interval instead of firing everything at once on startup, but never
            // more than MAX_START_DELAY: hourly checks (indexes, ntp) left their pages empty for up to 30 min after a restart.
            for (var check : checks) {
                long jitterMs = ThreadLocalRandom.current().nextLong(Math.max(1, startDelayBound(check.interval()).toMillis()));
                lastStart.put(env.name() + "/" + check.name(), startedAt.minus(check.interval()).plusMillis(jitterMs));
            }
        }
    }

    @Scheduled(fixedDelay = 15_000, initialDelay = 2_000)
    public void tick() {
        var now = Instant.now();
        boolean paused = isPaused();
        board.setPaused(paused);
        if (paused) {
            return;
        }
        for (var env : envs.all()) {
            for (var check : checks) {
                var key = env.name() + "/" + check.name();
                var last = lastStart.get(key);
                var wait = waitAfter(check.interval(), failuresInARow.getOrDefault(key, 0));
                boolean due = last == null || !last.plus(wait).isAfter(now);
                if (check.appliesTo(env) && due && running.add(key)) {
                    lastStart.put(key, now);
                    var blocked = check.usesMongo() ? guard.blocked(env.name(), now) : java.util.Optional.<String>empty();
                    if (blocked.isPresent()) {
                        // A deliberate pause, not a failure: the check keeps its last result (the "mongo" check shows
                        // the pause as info) and it doesn't count toward back-off.
                        log.debug("{} skipped: {}", key, blocked.get());
                        running.remove(key);
                    } else {
                        pool.submit(() -> runOne(env, check, key));
                    }
                }
            }
        }
    }

    public boolean isPaused() {
        return Files.exists(pauseFile);
    }

    /** Kill switch from the API: creates or deletes the pause file. */
    public void setPaused(boolean pause) throws java.io.IOException {
        if (pause) {
            Files.writeString(pauseFile, "paused at " + Instant.now() + "\n");
        } else {
            Files.deleteIfExists(pauseFile);
        }
        board.setPaused(pause);
    }

    /** Normal interval; after 3+ failures in a row, 2x, 4x, 8x ... the interval, never more than 15 min. */
    static Duration waitAfter(Duration interval, int failures) {
        if (failures < 3) {
            return interval;
        }
        var backoff = interval.multipliedBy(1L << Math.min(failures - 2, 10));
        return backoff.compareTo(MAX_BACKOFF) > 0 ? (interval.compareTo(MAX_BACKOFF) > 0 ? interval : MAX_BACKOFF) : backoff;
    }

    private void runOne(EnvContext env, Check check, String key) {
        long started = System.currentTimeMillis();
        try {
            var result = check.run(env, Instant.now());
            failuresInARow.remove(key);
            if (props.silent(check.name())) {
                result = new CheckResult(result.findings().stream().map(f -> f.silenced()).toList(), result.values());
            }
            board.success(env.name(), check.name(), result, Instant.now());
            log.debug("{} ok in {} ms, {} findings", key, System.currentTimeMillis() - started, result.findings().size());
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            failuresInARow.merge(key, 1, Integer::sum);
            board.failure(env.name(), check.name(), shortError(e), Instant.now());
            log.warn("{} failed after {} ms: {}", key, System.currentTimeMillis() - started, scrub(e.toString()));
        } finally {
            running.remove(key);
        }
    }

    /** Shown on the TV: must be short and must never contain credentials or usernames. */
    public static String shortError(Exception e) {
        if (e instanceof MongoSecurityException) {
            return "Mongo login failed";
        }
        // The secondary-only filter (EnvRegistry) refused the one server the URI reaches: it's the primary.
        if (e instanceof MongoTimeoutException && String.valueOf(e.getMessage()).contains("type=REPLICA_SET_PRIMARY")
                && !String.valueOf(e.getMessage()).contains("type=REPLICA_SET_SECONDARY")) {
            return "Mongo address is the primary: reads refused, set a secondary's address";
        }
        if (e instanceof MongoTimeoutException) {
            return "Mongo unreachable (timeout)";
        }
        if (e instanceof MongoException && String.valueOf(e.getMessage()).contains("Connection pool")) {
            return "Mongo connection failed";
        }
        var msg = scrub(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        return msg.length() > 160 ? msg.substring(0, 160) + "…" : msg;
    }

    /** Usernames out of logs too (the driver's MongoSecurityException names the user). */
    static String scrub(String s) {
        return s.replaceAll("MongoCredential\\{[^}]*}", "<credential>").replaceAll("://[^@/\\s]+@", "://<credential>@");
    }

    @PreDestroy
    void shutdown() {
        pool.shutdownNow();
    }
}
