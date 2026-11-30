package ai.infrrd.idc.watcher.board;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;

import org.junit.jupiter.api.Test;

class CheckRunnerTest {

    @Test
    void backsOffOnlyAfterThreeFailuresAndCapsAt15Minutes() {
        var one = Duration.ofMinutes(1);
        // First run after startup: half the interval, capped at 3 min (hourly page checks fill their pages quickly).
        assertEquals(Duration.ofSeconds(30), CheckRunner.startDelayBound(one));
        assertEquals(Duration.ofMinutes(3), CheckRunner.startDelayBound(Duration.ofHours(1)));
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

    @Test
    void anAddressThatReachesOnlyThePrimaryIsNamed() {
        // The driver's message when the secondary-only filter refuses the one server a direct connection reaches.
        var primaryOnly = new com.mongodb.MongoTimeoutException("Timed out while waiting for a server that matches "
                + "ReadPreferenceServerSelector{...}. Client view of cluster state is {type=REPLICA_SET, servers=[{address=h:28000, "
                + "type=REPLICA_SET_PRIMARY, roundTripTime=1.2 ms, state=CONNECTED}]");
        assertEquals("Mongo address is the primary: reads refused, set a secondary's address", CheckRunner.shortError(primaryOnly));
        var down = new com.mongodb.MongoTimeoutException("Timed out ... servers=[{address=h:28000, type=UNKNOWN, state=CONNECTING}]");
        assertEquals("Mongo unreachable (timeout)", CheckRunner.shortError(down));
    }
}
