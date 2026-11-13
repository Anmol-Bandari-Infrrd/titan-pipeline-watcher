package ai.infrrd.idc.watcher.check;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.bson.Document;
import org.springframework.stereotype.Component;

import ai.infrrd.idc.watcher.board.CheckRunner;
import ai.infrrd.idc.watcher.env.EnvContext;
import ai.infrrd.idc.watcher.env.IndexInventory;
import ai.infrrd.idc.watcher.env.IndexInventory.Collection;
import ai.infrrd.idc.watcher.env.IndexInventory.EnvIndexes;
import ai.infrrd.idc.watcher.env.IndexInventory.Index;

import com.mongodb.client.model.Filters;

/**
 * Reads every collection's indexes and their sizes from the secondary for the indexes page (listIndexes and
 * $collStats storage stats: metadata only, no document scans). Never puts anything on the board: an index
 * inventory isn't an incident. Runs hourly so a restart refills the page soon, but reads Mongo only every 6 h.
 */
@Component
public class IndexCheck implements Check {

    private static final Duration REFRESH = Duration.ofHours(6);
    /** A safety cap: one read must stay small even if a prod grows thousands of collections. */
    static final int MAX_COLLECTIONS = 500;
    /** Per-index counters from mongodb_exporter --collector.indexstats; absent on every prod as of 2026-11-06. */
    static final String USAGE_METRIC = "mongodb_indexstats_accesses_ops";
    static final String NO_USAGE = "Not available: the Mongo exporter's per-index counters are off "
            + "(DevOps: add --collector.indexstats to the mongodb metrics container)";

    private final IndexInventory inventory;

    public IndexCheck(IndexInventory inventory) {
        this.inventory = inventory;
    }

    @Override
    public String name() {
        return "indexes";
    }

    @Override
    public Duration interval() {
        return Duration.ofHours(1);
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
    public CheckResult run(EnvContext env, Instant now) throws Exception {
        var last = inventory.of(env.name());
        if (last != null && last.error() == null && last.at() != null && last.at().plus(REFRESH).isAfter(now)) {
            return CheckResult.healthy(Map.of());
        }
        try {
            inventory.record(read(env, now));
        } catch (Exception e) {
            inventory.recordError(env.name(), CheckRunner.shortError(e));
            throw e;
        }
        return CheckResult.healthy(Map.of());
    }

    private EnvIndexes read(EnvContext env, Instant now) throws InterruptedException {
        var db = env.db();
        var names = new ArrayList<String>();
        db.listCollections().filter(Filters.eq("type", "collection")).forEach((Document d) -> {
            var n = d.getString("name");
            if (!n.startsWith("system.")) {
                names.add(n);
            }
        });
        names.sort(null);
        boolean truncated = names.size() > MAX_COLLECTIONS;

        // Usage first: if Grafana is down the inventory is still worth having, just without usage.
        Map<String, Long> ops = null;
        Instant countingSince = null;
        String usage = NO_USAGE;
        if (env.grafana() != null) {
            try {
                var samples = env.grafana().instantQuery("max by (collection, key_name) (" + USAGE_METRIC
                        + "{database=\"" + db.getName() + "\"})");
                var uptime = env.grafana().instantQuery("min(mongodb_instance_uptime_seconds)");
                if (!samples.isEmpty() && !uptime.isEmpty()) {
                    ops = new HashMap<>();
                    for (var s : samples) {
                        ops.put(IndexInventory.usageKey(s.labels().get("collection"), s.labels().get("key_name")),
                                Math.round(s.value()));
                    }
                    // Counters restart with any member, so count from the most recent restart.
                    countingSince = now.minusSeconds(Math.round(uptime.get(0).value()));
                    usage = "Reads per index on the busiest member (the primary takes the app's reads), "
                            + "counted since the last Mongo restart";
                }
            } catch (java.io.IOException e) {
                usage = "Not available right now: Grafana unreachable";
            }
        }

        var collections = new ArrayList<Collection>();
        for (var name : names.subList(0, Math.min(names.size(), MAX_COLLECTIONS))) {
            var coll = db.getCollection(name);
            var stats = coll.aggregate(List.of(new Document("$collStats", new Document("storageStats", new Document()))))
                    .maxTime(DocQueries.MAX_TIME_SECONDS, TimeUnit.SECONDS).first();
            var storage = stats == null ? null : stats.get("storageStats", Document.class);
            var sizes = storage == null ? null : storage.get("indexSizes", Document.class);
            var indexes = new ArrayList<Index>();
            for (var ix : coll.listIndexes()) {
                indexes.add(index(name, ix, sizes, ops, countingSince, now));
            }
            collections.add(new Collection(name, storage == null ? null : number(storage.get("count")),
                    storage == null ? null : number(storage.get("totalIndexSize")), indexes));
        }
        return new EnvIndexes(env.name(), now, null, usage, countingSince, truncated, collections);
    }

    /** Pure: one listIndexes entry plus its size and usage. */
    static Index index(String collection, Document ix, Document sizes, Map<String, Long> ops, Instant countingSince,
            Instant now) {
        var name = ix.getString("name");
        boolean unique = Boolean.TRUE.equals(ix.get("unique"));
        boolean ttl = ix.get("expireAfterSeconds") != null;
        var partial = ix.get("partialFilterExpression", Document.class);
        Long used = ops == null ? null : ops.get(IndexInventory.usageKey(collection, name));
        return new Index(name, ix.get("key", Document.class).toJson(), unique, Boolean.TRUE.equals(ix.get("sparse")), ttl,
                partial == null ? null : partial.toJson(), sizes == null ? null : number(sizes.get(name)), used,
                IndexInventory.verdict(name, unique, ttl, used, countingSince, now));
    }

    private static Long number(Object o) {
        return o instanceof Number n ? n.longValue() : null;
    }
}
