package ai.infrrd.idc.watcher.check;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import org.bson.Document;
import org.junit.jupiter.api.Test;

import ai.infrrd.idc.watcher.env.IndexInventory.Verdict;

class IndexCheckTest {

    private static final Instant NOW = Instant.parse("2026-11-06T10:00:00Z");

    @Test
    void readsKeysOptionsAndSize() {
        var ix = Document.parse("{v: 2, name: 'status_1_createdDate_-1', key: {status: 1, createdDate: -1},"
                + " partialFilterExpression: {status: 'IN_PROGRESS'}}");
        var i = IndexCheck.index("document", ix, Document.parse("{'status_1_createdDate_-1': 1048576}"), null, null, NOW);
        assertEquals("{\"status\": 1, \"createdDate\": -1}", i.keys());
        assertTrue(i.partial().contains("IN_PROGRESS"));
        assertEquals(1048576L, i.sizeBytes());
        assertNull(i.ops());
        assertEquals(Verdict.UNKNOWN, i.verdict());
    }

    @Test
    void usageIsMatchedByCollectionAndIndexName() {
        var ix = Document.parse("{name: 'documentId_Index', key: {documentId: 1}}");
        var ops = Map.of("audit/documentId_Index", 0L, "document/documentId_Index", 99L);
        var i = IndexCheck.index("audit", ix, null, ops, NOW.minus(Duration.ofDays(60)), NOW);
        assertEquals(0L, i.ops());
        assertEquals(Verdict.UNUSED, i.verdict());
    }

    @Test
    void ttlIsKept() {
        var ix = Document.parse("{name: 'expireAt_1', key: {expireAt: 1}, expireAfterSeconds: 0}");
        assertEquals(Verdict.KEEP, IndexCheck.index("x", ix, null, Map.of("x/expireAt_1", 0L), NOW.minus(Duration.ofDays(60)), NOW).verdict());
    }
}
