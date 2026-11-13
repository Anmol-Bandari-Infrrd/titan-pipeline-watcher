package ai.infrrd.idc.watcher.env;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

/**
 * Every index of every collection per env, for the indexes page: what exists, where prods differ (drift), and
 * which indexes nothing uses. Filled by the "indexes" check (every 6 h); opening the page adds no load.
 *
 * Usage never comes from our secondary: $indexStats counts only the member it runs on, and the apps read the
 * primary, so a secondary would call nearly every index unused. It comes from the exporter's per-index counters
 * (all members) once enabled; until then usage is UNKNOWN, never a false UNUSED.
 */
@Component
public class IndexInventory {

    /** Counters restart with mongod: below this much counting, zero uses proves nothing (monthly jobs etc.). */
    static final Duration MIN_COUNTING = Duration.ofDays(30);

    /** KEEP: _id, unique and TTL indexes do their job without being read, never flagged. */
    public enum Verdict { USED, UNUSED, TOO_EARLY, KEEP, UNKNOWN }

    /** {@code ops}: reads using it on the busiest member since {@code countingSince}; null when unknown. */
    public record Index(String name, String keys, boolean unique, boolean sparse, boolean ttl, String partial,
            Long sizeBytes, Long ops, Verdict verdict) {
    }

    public record Collection(String name, Long docs, Long indexBytes, List<Index> indexes) {
    }

    /**
     * {@code at}: when the data was read (null if never); {@code error}: why the latest read failed (older data kept).
     * {@code usage}: plain words on where usage came from, or why there is none.
     */
    public record EnvIndexes(String env, Instant at, String error, String usage, Instant countingSince,
            boolean truncated, List<Collection> collections) {
    }

    /** An index (by keys and options) that some prods have on a collection and others with that collection lack. */
    public record Drift(String collection, String index, List<String> presentIn, List<String> missingIn) {
    }

    private final Map<String, EnvIndexes> latest = new ConcurrentHashMap<>();

    public void record(EnvIndexes e) {
        latest.put(e.env(), e);
    }

    /** Keep what we had, just say the latest read failed. */
    public void recordError(String env, String error) {
        latest.compute(env, (k, old) -> old == null ? new EnvIndexes(env, null, error, null, null, false, List.of())
                : new EnvIndexes(env, old.at(), error, old.usage(), old.countingSince(), old.truncated(), old.collections()));
    }

    public EnvIndexes of(String env) {
        return latest.get(env);
    }

    public List<EnvIndexes> all() {
        return latest.values().stream().sorted(Comparator.comparing(EnvIndexes::env)).toList();
    }

    public static Verdict verdict(String name, boolean unique, boolean ttl, Long ops, Instant countingSince, Instant now) {
        if (name.equals("_id_") || unique || ttl) {
            return Verdict.KEEP;
        }
        if (ops == null) {
            return Verdict.UNKNOWN;
        }
        if (ops > 0) {
            return Verdict.USED;
        }
        return countingSince != null && !countingSince.plus(MIN_COUNTING).isAfter(now) ? Verdict.UNUSED : Verdict.TOO_EARLY;
    }

    /** What makes two indexes the same across prods: keys and options, not the name (names differ by who made them). */
    static String signature(Index i) {
        return i.keys() + (i.unique() ? " unique" : "") + (i.sparse() ? " sparse" : "")
                + (i.ttl() ? " ttl" : "") + (i.partial() != null ? " partial " + i.partial() : "");
    }

    /** Pure. Only collections present in 2+ envs are compared; a collection missing from an env isn't drift. */
    public static List<Drift> drift(List<EnvIndexes> envs) {
        var envsByCollection = new TreeMap<String, List<String>>();
        var sigs = new TreeMap<String, Map<String, TreeSet<String>>>(); // collection -> signature -> envs having it
        for (var e : envs) {
            for (var c : e.collections()) {
                envsByCollection.computeIfAbsent(c.name(), k -> new ArrayList<>()).add(e.env());
                for (var i : c.indexes()) {
                    sigs.computeIfAbsent(c.name(), k -> new TreeMap<>()).computeIfAbsent(signature(i), k -> new TreeSet<>())
                            .add(e.env());
                }
            }
        }
        var result = new ArrayList<Drift>();
        envsByCollection.forEach((coll, having) -> {
            if (having.size() < 2) {
                return;
            }
            sigs.getOrDefault(coll, Map.of()).forEach((sig, present) -> {
                var missing = having.stream().filter(env -> !present.contains(env)).sorted().toList();
                if (!missing.isEmpty()) {
                    result.add(new Drift(coll, sig, List.copyOf(present), missing));
                }
            });
        });
        return result;
    }

    /** How per-index usage is looked up: collection and index name, as the exporter labels them. */
    public static String usageKey(String collection, String index) {
        return collection + "/" + index;
    }
}
