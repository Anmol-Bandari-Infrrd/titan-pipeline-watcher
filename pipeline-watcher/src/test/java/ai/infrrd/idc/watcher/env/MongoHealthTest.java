package ai.infrrd.idc.watcher.env;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import ai.infrrd.idc.watcher.config.TestProps;
import ai.infrrd.idc.watcher.env.MongoHealth.Disk;
import ai.infrrd.idc.watcher.env.MongoHealth.Member;
import ai.infrrd.idc.watcher.env.MongoHealth.Snapshot;

class MongoHealthTest {

    private final Instant now = Instant.parse("2026-10-30T10:00:00Z");
    private final List<Member> healthy = List.of(new Member("mng-mongodb-0", "PRIMARY", true),
            new Member("mng-mongodb-1", "SECONDARY", true), new Member("mng-mongodb-arbiter-0", "ARBITER", true));

    private Snapshot snap(List<Member> members, double lag5m, double lock5m, List<Disk> disks) {
        return new Snapshot(now, members, lag5m, lag5m, lag5m, lock5m, lock5m, 100.0, 50000.0, Map.of(), 1.0, 2.0, 17.0, 86400.0, disks);
    }

    private String status(Snapshot s, List<String> problems) {
        return MongoHealth.assess(s, TestProps.props().thresholds(), now, problems);
    }

    @Test
    void normalLagIsHealthy() {
        // 10-20 s of lag is normal on every prod (2026-10-28).
        assertEquals("OK", status(snap(healthy, 18, 0, List.of(new Disk("datadir-mng-mongodb-0", 0.70, 2551.0))), new ArrayList<>()));
    }

    @Test
    void fullDiskOrSoonFullIsCritical() {
        var problems = new ArrayList<String>();
        // swbcprod 2026-10-30: 96% used, ~12 days left.
        assertEquals("CRITICAL", status(snap(healthy, 0, 0, List.of(new Disk("datadir-mng-mongodb-1", 0.961, 11.7))), problems));
        assertTrue(problems.get(0).contains("96% used, full in ~12 d"), problems.toString());
        assertEquals("CRITICAL", status(snap(healthy, 0, 0, List.of(new Disk("d", 0.50, 3.0))), new ArrayList<>()));
        assertEquals("WARNING", status(snap(healthy, 0, 0, List.of(new Disk("d", 0.87, 57.6))), new ArrayList<>()));
    }

    @Test
    void missingOrDownMembersAreCritical() {
        var problems = new ArrayList<String>();
        var noSecondary = List.of(new Member("mng-mongodb-0", "PRIMARY", true), new Member("mng-mongodb-arbiter-0", "ARBITER", true));
        assertEquals("CRITICAL", status(snap(noSecondary, 0, 0, List.of()), problems));
        assertTrue(problems.get(0).startsWith("No healthy SECONDARY"), problems.toString());
        var arbiterDown = List.of(healthy.get(0), healthy.get(1), new Member("mng-mongodb-arbiter-0", "ARBITER", false));
        assertEquals("CRITICAL", status(snap(arbiterDown, 0, 0, List.of()), new ArrayList<>()));
    }

    @Test
    void sustainedLagIsCriticalAndLockQueueWarning() {
        assertEquals("CRITICAL", status(snap(healthy, 45, 0, List.of()), new ArrayList<>()));
        assertEquals("WARNING", status(snap(healthy, 0, 80, List.of()), new ArrayList<>()));
    }

    @Test
    void oldOrMissingDataIsUnknown() {
        assertEquals("UNKNOWN", status(null, new ArrayList<>()));
        var old = new Snapshot(now.minus(Duration.ofMinutes(10)), healthy, 0, 0, 0, 0, 0, null, null, Map.of(), null, null, null, null, List.of());
        assertEquals("UNKNOWN", status(old, new ArrayList<>()));
    }
}
