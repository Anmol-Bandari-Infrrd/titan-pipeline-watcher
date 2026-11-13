package ai.infrrd.idc.watcher.check;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import ai.infrrd.idc.watcher.check.CheckResult.Severity;

class PlatformDropCheckTest {

    @Test
    void oneDroppedDocIsEnough() {
        var f = PlatformDropCheck.finding(Map.of("99a37204_document-1", "SplitOutputConsumer"),
                Set.of("99a37204_document-1"), 20);
        assertEquals(Severity.WARNING, f.severity());
        assertEquals(1, f.count());
        assertEquals(List.of("99a37204_document-1"), f.sampleIds());
        assertTrue(f.detail().startsWith("1 doc failed"));
        assertTrue(f.detail().contains("SplitOutputConsumer"));
    }

    @Test
    void redeliveriesThatRecoveredAreIgnored() {
        // swbcprod 2026-10-28 → 11-04: most PageMerge redeliveries went on to complete.
        assertNull(PlatformDropCheck.finding(Map.of("a", "PageMerge", "b", "PageMerge"), Set.of(), 20));
    }

    @Test
    void onlyStillFailedDocsCountAndModulesAreListed() {
        var f = PlatformDropCheck.finding(Map.of("a", "PageMerge", "b", "SplitOutputConsumer", "c", "PageMerge"),
                Set.of("a", "b"), 1);
        assertEquals(2, f.count());
        assertEquals(1, f.sampleIds().size());
        assertTrue(f.detail().contains("PageMerge, SplitOutputConsumer"));
    }

    @Test
    void patternMatchesTheOrchestratorMessage() {
        assertTrue(PlatformDropCheck.REDELIVERED.matcher("java.lang.Exception: Base Exception: Skipping redelivered message for id x")
                .find());
    }
}
