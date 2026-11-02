package ai.infrrd.idc.watcher.board;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.Test;

import ai.infrrd.idc.watcher.config.TestProps;
import ai.infrrd.idc.watcher.env.MongoGuard;

class MongoGuardTest {

    private final Instant now = Instant.parse("2026-10-28T10:00:00Z");

    @Test
    void pausesOnLagOrLockQueueOnly() {
        var g = new MongoGuard(TestProps.props());
        g.record("usprod", 20, 0, now);   // normal blips (10-20 s) never pause
        assertTrue(g.blocked("usprod", now).isEmpty());
        g.record("usprod", 75, 0, now);
        assertTrue(g.blocked("usprod", now).get().contains("lag 75s"));
        g.record("usprod", 0, 80, now);
        assertTrue(g.blocked("usprod", now).isPresent());
    }

    @Test
    void oldOrMissingReadingsNeverBlock() {
        var g = new MongoGuard(TestProps.props());
        assertTrue(g.blocked("euprod", now).isEmpty());
        g.record("euprod", 99, 0, now.minus(Duration.ofMinutes(6)));
        assertTrue(g.blocked("euprod", now).isEmpty());
    }
}
