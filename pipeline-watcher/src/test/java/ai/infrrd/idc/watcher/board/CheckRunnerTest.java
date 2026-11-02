package ai.infrrd.idc.watcher.board;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;

import org.junit.jupiter.api.Test;

class CheckRunnerTest {

    @Test
    void backsOffOnlyAfterThreeFailuresAndCapsAt15Minutes() {
        var one = Duration.ofMinutes(1);
        assertEquals(one, CheckRunner.waitAfter(one, 0));
        assertEquals(one, CheckRunner.waitAfter(one, 2));
        assertEquals(Duration.ofMinutes(2), CheckRunner.waitAfter(one, 3));
        assertEquals(Duration.ofMinutes(8), CheckRunner.waitAfter(one, 5));
        assertEquals(Duration.ofMinutes(15), CheckRunner.waitAfter(one, 9));
        // A check that normally runs less often than 15 min keeps its own interval.
        assertEquals(Duration.ofMinutes(30), CheckRunner.waitAfter(Duration.ofMinutes(30), 6));
    }

    @Test
    void neverPrintsCredentials() {
        var e = new RuntimeException("Timed out: mongodb://rohan:secret@host/db and MongoCredential{userName='x', password=<hidden>}");
        var msg = CheckRunner.shortError(e);
        assertEquals(false, msg.contains("secret") || msg.contains("rohan") || msg.contains("userName"));
    }
}
