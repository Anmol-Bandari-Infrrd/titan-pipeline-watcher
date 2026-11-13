package ai.infrrd.idc.watcher.env;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import ai.infrrd.idc.watcher.env.IndexInventory.Collection;
import ai.infrrd.idc.watcher.env.IndexInventory.EnvIndexes;
import ai.infrrd.idc.watcher.env.IndexInventory.Index;
import ai.infrrd.idc.watcher.env.IndexInventory.Verdict;

class IndexInventoryTest {

    private static final Instant NOW = Instant.parse("2026-11-06T10:00:00Z");
    private static final Instant LONG_AGO = NOW.minus(Duration.ofDays(40));

    @Test
    void unusedOnlyWithUsageDataAndAMonthOfCounting() {
        assertEquals(Verdict.UNUSED, IndexInventory.verdict("status_1", false, false, 0L, LONG_AGO, NOW));
        assertEquals(Verdict.TOO_EARLY, IndexInventory.verdict("status_1", false, false, 0L, NOW.minus(Duration.ofDays(3)), NOW));
        assertEquals(Verdict.USED, IndexInventory.verdict("status_1", false, false, 12L, NOW.minus(Duration.ofDays(3)), NOW));
        // No per-index counters (every prod today): unknown, never a false "unused".
        assertEquals(Verdict.UNKNOWN, IndexInventory.verdict("status_1", false, false, null, null, NOW));
    }

    @Test
    void idUniqueAndTtlAreNeverFlagged() {
        assertEquals(Verdict.KEEP, IndexInventory.verdict("_id_", false, false, 0L, LONG_AGO, NOW));
        assertEquals(Verdict.KEEP, IndexInventory.verdict("requestId_1", true, false, 0L, LONG_AGO, NOW));
        assertEquals(Verdict.KEEP, IndexInventory.verdict("expireAt_1", false, true, 0L, LONG_AGO, NOW));
    }

    @Test
    void driftComparesKeysNotNamesAndOnlySharedCollections() {
        var a = env("auprod", coll("audit", ix("documentId_Index", "{\"documentId\": 1}"), ix("createdDate_1", "{\"createdDate\": 1}")),
                coll("only_here", ix("x_1", "{\"x\": 1}")));
        var b = env("euprod", coll("audit", ix("documentId_1", "{\"documentId\": 1}")));
        var c = env("caprod", coll("audit", ix("documentId_Index", "{\"documentId\": 1}"), ix("createdDate_1", "{\"createdDate\": 1}")));

        var drift = IndexInventory.drift(List.of(a, b, c));

        assertEquals(1, drift.size());
        var d = drift.get(0);
        assertEquals("audit", d.collection());
        assertEquals("{\"createdDate\": 1}", d.index());
        assertEquals(List.of("auprod", "caprod"), d.presentIn());
        assertEquals(List.of("euprod"), d.missingIn());
    }

    @Test
    void uniqueVersusPlainIsDrift() {
        var a = env("a", coll("document", new Index("requestId_1", "{\"requestId\": 1}", true, false, false, null, null, null, Verdict.KEEP)));
        var b = env("b", coll("document", ix("requestId_1", "{\"requestId\": 1}")));
        assertEquals(2, IndexInventory.drift(List.of(a, b)).size());
    }

    @Test
    void aFailedReadKeepsTheLastData() {
        var inv = new IndexInventory();
        inv.record(env("auprod", coll("audit", ix("_id_", "{\"_id\": 1}"))));
        inv.recordError("auprod", "Mongo unreachable (timeout)");
        var e = inv.of("auprod");
        assertEquals("Mongo unreachable (timeout)", e.error());
        assertEquals(1, e.collections().size());
    }

    private static Index ix(String name, String keys) {
        return new Index(name, keys, false, false, false, null, 4096L, null, Verdict.UNKNOWN);
    }

    private static Collection coll(String name, Index... indexes) {
        return new Collection(name, 10L, 8192L, List.of(indexes));
    }

    private static EnvIndexes env(String name, Collection... colls) {
        return new EnvIndexes(name, NOW, null, "n/a", null, false, List.of(colls));
    }
}
