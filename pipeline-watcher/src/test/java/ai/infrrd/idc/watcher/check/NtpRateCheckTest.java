package ai.infrrd.idc.watcher.check;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import org.bson.Document;
import org.junit.jupiter.api.Test;

import ai.infrrd.idc.watcher.config.WatcherProperties.NtpClient;
import ai.infrrd.idc.watcher.env.NtpRates.Day;
import ai.infrrd.idc.watcher.env.NtpRates.Series;

class NtpRateCheckTest {

    private static Document row(Document id, long n) {
        return new Document("_id", id).append("n", n);
    }

    @Test
    void ntpFlagCountsAMissingFlagAsNotNtp() {
        // usprod Ascensus, 2026-11-01..11: 1132 NTP, 45 not NTP, 261 with no flag (the team's query counts those as not NTP).
        var rows = List.of(
                row(new Document("d", "2026-11-03").append("ntp", true), 1132).append("pages", 2087),
                row(new Document("d", "2026-11-03").append("ntp", false), 45).append("pages", 84),
                row(new Document("d", "2026-11-03"), 261).append("pages", 725));
        var s = NtpRateCheck.ntpFlag(rows);
        assertEquals(1, s.size());
        assertEquals(List.of(new Day("2026-11-03", 1438, 1132, 261, 2087)), s.get(0).days());
    }

    @Test
    void noCorrectionSplitsListAndNonListAndCountsPendingReview() {
        // swbcprod SWBC Mortgage, 2026-11-01..11.
        var rows = List.of(
                row(new Document("d", "2026-11-03").append("s", "1").append("sub", "No correction needed"), 9007),
                row(new Document("d", "2026-11-03").append("s", "1").append("sub", "Corrected"), 3464),
                row(new Document("d", "2026-11-03").append("s", "1").append("sub", "To be reviewed"), 1),
                row(new Document("d", "2026-11-03").append("s", "2").append("sub", "No correction needed"), 3433),
                row(new Document("d", "2026-11-03").append("s", "2").append("sub", "Corrected"), 708));
        var s = NtpRateCheck.noCorrection(rows);
        assertEquals("NON-LIST", s.get(0).label());
        assertEquals(List.of(new Day("2026-11-03", 12472, 9007, 1, 0)), s.get(0).days());
        assertEquals("LIST", s.get(1).label());
        assertEquals(List.of(new Day("2026-11-03", 4141, 3433, 0, 0)), s.get(1).days());
    }

    @Test
    void pipelineKeepsTheTeamsFiltersAndAddsTheWindow() {
        var from = Instant.parse("2026-10-18T00:00:00Z");
        var swbc = new NtpClient("SWBC Auto", "swbcprod", "no-correction", "um-1", "InfrrdUser:x,KongUsername:y", null, null);
        var match = NtpRateCheck.pipeline(swbc, from).get(0).get("$match", Document.class);
        assertEquals("um-1", match.get("userModelId"));
        assertEquals("InfrrdUser:x,KongUsername:y", match.get("consumerId"));
        assertEquals(List.of("1", "2"), match.get("splitLevel", Document.class).get("$in"));
        assertTrue(match.containsKey("createdDate"));

        var asc = new NtpClient("Ascensus", "usprod", "ntp-flag", "um-2", null, null, null);
        var m2 = NtpRateCheck.pipeline(asc, from).get(0).get("$match", Document.class);
        assertEquals("PROCESSING_COMPLETED", m2.get("status"));
        assertFalse(m2.containsKey("consumerId"));

        assertThrows(IllegalArgumentException.class,
                () -> NtpRateCheck.pipeline(new NtpClient("X", "usprod", "typo", "um", null, null, null), from));
    }

    @Test
    void noTimezoneMeansUtcSpelledTheWayMongoAccepts() {
        // ZoneOffset.UTC's id is "Z", which Mongo's $dateToString rejects (error 40485, swbcprod 2026-11-20).
        var swbc = new NtpClient("SWBC Auto", "swbcprod", "no-correction", "um-1", null, null, null);
        var day = NtpRateCheck.pipeline(swbc, Instant.parse("2026-10-18T00:00:00Z")).get(1).get("$group", Document.class)
                .get("_id", Document.class).get("d", Document.class).get("$dateToString", Document.class);
        assertEquals("UTC", day.get("timezone"));
    }

    @Test
    void parentNoCorrectionCountsEveryParentDocAndReviewAsOpen() {
        // auprod MPMG, Adelaide day 2026-11-18: 23894 skipped of 30198, 3799 still to be reviewed.
        var rows = List.of(
                row(new Document("d", "2026-11-18").append("sub", "No correction needed"), 23894),
                row(new Document("d", "2026-11-18").append("sub", "To be reviewed"), 3799),
                row(new Document("d", "2026-11-18").append("sub", "Corrected"), 2208),
                row(new Document("d", "2026-11-18").append("sub", "Processing interrupted"), 284),
                row(new Document("d", "2026-11-18").append("sub", "Processing failed"), 11),
                row(new Document("d", "2026-11-18").append("sub", "Page Completed"), 2));
        var s = NtpRateCheck.parentNoCorrection(rows);
        assertEquals(List.of(new Day("2026-11-18", 30198, 23894, 3799, 0)), s.get(0).days());
    }

    @Test
    void parentNoCorrectionPipelineFiltersTheCustomerAndUsesTheZone() {
        var mpmg = new NtpClient("MPMG", "auprod", "parent-no-correction", null, null, "cust-1", "Australia/Adelaide");
        var p = NtpRateCheck.pipeline(mpmg, Instant.parse("2026-10-20T13:30:00Z"));
        var match = p.get(0).get("$match", Document.class);
        assertEquals("cust-1", match.get("customerId"));
        assertEquals("0", match.get("splitLevel"));
        assertFalse(match.containsKey("userModelId"));
        var day = p.get(1).get("$group", Document.class).get("_id", Document.class).get("d", Document.class)
                .get("$dateToString", Document.class);
        assertEquals("Australia/Adelaide", day.get("timezone"));
        assertThrows(IllegalArgumentException.class, () -> NtpRateCheck.pipeline(
                new NtpClient("MPMG", "auprod", "parent-no-correction", null, null, null, null), Instant.now()));
    }

    @Test
    void mergeKeepsOlderDaysAndTakesRecentDaysFromTheFreshRead() {
        var old = List.of(new Series("All", List.of(new Day("2026-10-19", 9, 9, 0, 0), new Day("2026-10-20", 10, 5, 0, 0),
                new Day("2026-11-17", 10, 6, 2, 0))));
        var fresh = List.of(new Series("All", List.of(new Day("2026-11-17", 10, 8, 0, 0), new Day("2026-11-19", 3, 1, 1, 0))));
        var m = NtpRateCheck.merge(old, fresh, LocalDate.parse("2026-11-17"), LocalDate.parse("2026-10-20"));
        assertEquals(List.of(new Day("2026-10-20", 10, 5, 0, 0), new Day("2026-11-17", 10, 8, 0, 0),
                new Day("2026-11-19", 3, 1, 1, 0)), m.get(0).days());
    }
}
