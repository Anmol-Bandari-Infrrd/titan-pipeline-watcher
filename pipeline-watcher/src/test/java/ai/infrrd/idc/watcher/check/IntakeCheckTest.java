package ai.infrrd.idc.watcher.check;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import ai.infrrd.idc.watcher.check.CheckResult.Severity;

class IntakeCheckTest {

    private static List<IntakeCheck.Verdict> eval(Map<String, Long> now, List<Map<String, Long>> past) {
        return IntakeCheck.evaluate(now, past, 0.3, 30);
    }

    @Test
    void clientThatStoppedSendingIsADrop() {
        var v = eval(Map.of("a", 5L, "b", 40L), List.of(Map.of("a", 60L, "b", 40L), Map.of("a", 50L, "b", 40L), Map.of("a", 70L, "b", 40L)));
        assertEquals(1, v.size());
        assertEquals("a", v.get(0).customerId());
        assertTrue(v.get(0).drop());
        assertEquals(60, v.get(0).usual());
    }

    @Test
    void oneBurstyWeekDoesNotSetTheUsual() {
        // median ignores the one-off 293 burst (usprod, 2026-10-13): usual is 37, and 35 is normal.
        assertTrue(eval(Map.of("a", 35L), List.of(Map.of("a", 37L), Map.of("a", 293L), Map.of("a", 35L))).isEmpty());
    }

    @Test
    void smallClientsNeverFire() {
        assertTrue(eval(Map.of(), List.of(Map.of("a", 20L), Map.of("a", 25L), Map.of("a", 20L))).isEmpty());
    }

    @Test
    void wholeEnvDropIsCritical() {
        var v = eval(Map.of("a", 1L, "b", 1L), List.of(Map.of("a", 20L, "b", 20L), Map.of("a", 20L, "b", 20L), Map.of("a", 20L, "b", 20L)));
        assertEquals(1, v.size()); // neither client alone reaches the baseline floor, the env does
        assertEquals(IntakeCheck.ALL, v.get(0).customerId());
        assertEquals(Severity.CRITICAL, v.get(0).severity());
    }

    @Test
    void bigSpikeIsInfo() {
        var v = eval(Map.of("a", 400L), List.of(Map.of("a", 40L), Map.of("a", 50L), Map.of("a", 45L)));
        assertEquals(Severity.INFO, v.get(0).severity());
        assertTrue(!v.get(0).drop());
    }

    @Test
    void medianOfEvenAndOdd() {
        assertEquals(5, IntakeCheck.median(List.of(9L, 1L, 5L)));
        assertEquals(4, IntakeCheck.median(List.of(2L, 6L)));
        assertEquals(0, IntakeCheck.median(List.of()));
    }
}
