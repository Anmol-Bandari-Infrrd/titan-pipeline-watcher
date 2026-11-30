package ai.infrrd.idc.watcher.check;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import org.bson.Document;
import org.springframework.stereotype.Component;

import ai.infrrd.idc.watcher.board.CheckRunner;
import ai.infrrd.idc.watcher.config.WatcherProperties;
import ai.infrrd.idc.watcher.config.WatcherProperties.NtpClient;
import ai.infrrd.idc.watcher.env.EnvContext;
import ai.infrrd.idc.watcher.env.NtpRates;
import ai.infrrd.idc.watcher.env.NtpRates.ClientRates;
import ai.infrrd.idc.watcher.env.NtpRates.Day;
import ai.infrrd.idc.watcher.env.NtpRates.Series;

/**
 * Reads each configured client's NTP rate per day (last 30 days, by createdDate) for the NTP page. The filters are the
 * account teams' own queries, unchanged except for the date window, so our numbers match theirs. Never puts anything
 * on the board yet: a rate drop alert comes once we know each client's normal day-to-day swing.
 *
 * Cost: a full 30-day read is heavy for MPMG (auprod, ~700k parent docs, ~8 s on 2026-11-19; only the createdDate
 * index fits), so the full window is read once a day and the hourly reads cover only the last {@link #RECENT_DAYS} days,
 * keeping older days from memory. Older days can therefore lag by up to a day (e.g. late reviews).
 */
@Component
public class NtpRateCheck implements Check {

    static final int DAYS = 30;
    static final String NTP_FLAG = "ntp-flag";
    static final String NO_CORRECTION = "no-correction";
    static final String PARENT_NO_CORRECTION = "parent-no-correction";
    static final int RECENT_DAYS = 3;
    static final Duration FULL_READ_EVERY = Duration.ofHours(24);
    static final String SKIPPED = "No correction needed";
    /** subStatuses the no-correction query counts: review outcomes, plus docs still waiting for one. */
    static final List<String> REVIEW_OUTCOMES = List.of("Corrected", "To be reviewed", "Not Relevant", "Processing interrupted",
            SKIPPED, "Processing failed", "To be validated", "Validated");
    static final Set<String> AWAITING_REVIEW = Set.of("To be reviewed", "To be validated");

    private final WatcherProperties props;
    private final NtpRates rates;
    /** Per client: when the full 30-day window was last read. */
    private final Map<String, Instant> lastFullRead = new ConcurrentHashMap<>();

    public NtpRateCheck(WatcherProperties props, NtpRates rates) {
        this.props = props;
        this.rates = rates;
    }

    @Override
    public String name() {
        return "ntp";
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
        return env.db() != null && !clients(env.name()).isEmpty();
    }

    private List<NtpClient> clients(String env) {
        return props.ntpRates() == null ? List.of() : props.ntpRates().stream().filter(c -> env.equals(c.env())).toList();
    }

    @Override
    public CheckResult run(EnvContext env, Instant now) throws Exception {
        Exception failed = null;
        for (var c : clients(env.name())) {
            var zone = c.zone();
            try {
                var today = now.atZone(zone).toLocalDate();
                var oldest = today.minusDays(DAYS - 1);
                var prev = rates.of(c.name());
                var lastFull = lastFullRead.get(c.name());
                boolean full = prev == null || prev.at() == null || lastFull == null
                        || !lastFull.plus(FULL_READ_EVERY).isAfter(now);
                var fromDay = full ? oldest : today.minusDays(RECENT_DAYS - 1);
                var rows = new ArrayList<Document>();
                env.db().getCollection("document").aggregate(pipeline(c, fromDay.atStartOfDay(zone).toInstant()))
                        .maxTime(DocQueries.MAX_TIME_SECONDS, TimeUnit.SECONDS).into(rows);
                var series = switch (c.method()) {
                    case NTP_FLAG -> ntpFlag(rows);
                    case PARENT_NO_CORRECTION -> parentNoCorrection(rows);
                    default -> noCorrection(rows);
                };
                if (!full) {
                    series = merge(prev.series(), series, fromDay, oldest);
                }
                rates.record(new ClientRates(c.name(), c.env(), c.method(), zone.getId(), definition(c), now, null, series));
                if (full) {
                    lastFullRead.put(c.name(), now);
                }
            } catch (Exception e) {
                // One client's failure must not hide the others: keep going, report it after.
                rates.recordError(c.name(), c.env(), c.method(), zone.getId(), definition(c), CheckRunner.shortError(e));
                failed = e;
            }
        }
        if (failed != null) {
            throw failed;
        }
        return CheckResult.healthy(Map.of());
    }

    static String definition(NtpClient c) {
        return switch (c.method()) {
            case NTP_FLAG -> "NTP docs ÷ completed docs (status PROCESSING_COMPLETED, active). Docs with no isNTPDocument flag"
                    + " count as not NTP.";
            case PARENT_NO_CORRECTION -> "\"No correction needed\" ÷ all parent docs (splitLevel 0) of the customer, any status."
                    + " Docs still in review, failed or interrupted count as not skipped, so recent days can rise.";
            default -> "\"No correction needed\" ÷ child docs with a review outcome (or waiting for one), split by NON-LIST"
                    + " (splitLevel 1) and LIST (splitLevel 2). Docs still waiting for review count as not skipped, so recent"
                    + " days can rise.";
        };
    }

    /** The account team's query for this client, with a createdDate window and grouped per day in the client's zone. */
    static List<Document> pipeline(NtpClient c, Instant from) {
        var match = new Document();
        if (c.userModelId() != null && !c.userModelId().isBlank()) {
            match.append("userModelId", c.userModelId());
        }
        if (c.consumerId() != null && !c.consumerId().isBlank()) {
            match.append("consumerId", c.consumerId());
        }
        var day = new Document("$dateToString", new Document("format", "%Y-%m-%d").append("date", "$createdDate")
                .append("timezone", c.zone().getId()));
        if (PARENT_NO_CORRECTION.equals(c.method())) {
            // MPMG's query (2026-11-19): every parent doc of the customer counts, whatever its status.
            if (c.customerId() == null || c.customerId().isBlank()) {
                throw new IllegalArgumentException(c.name() + ": " + PARENT_NO_CORRECTION + " needs customer-id");
            }
            match.append("customerId", c.customerId()).append("splitLevel", "0")
                    .append("createdDate", new Document("$gte", Date.from(from)));
            return List.of(new Document("$match", match), new Document("$group",
                    new Document("_id", new Document("d", day).append("sub", "$subStatus"))
                            .append("n", new Document("$sum", 1))));
        }
        if (match.isEmpty()) {
            throw new IllegalArgumentException(c.name() + ": user-model-id is required for " + c.method());
        }
        if (NTP_FLAG.equals(c.method())) {
            match.append("isActive", true).append("status", "PROCESSING_COMPLETED")
                    .append("createdDate", new Document("$gte", Date.from(from)));
            return List.of(new Document("$match", match), new Document("$group",
                    new Document("_id", new Document("d", day).append("ntp", "$isNTPDocument"))
                            .append("n", new Document("$sum", 1))
                            .append("pages", new Document("$sum", new Document("$ifNull", List.of("$totalPages", 0))))));
        }
        if (!NO_CORRECTION.equals(c.method())) {
            throw new IllegalArgumentException("Unknown NTP method '" + c.method() + "' for " + c.name());
        }
        match.append("isParent", new Document("$ne", true)).append("isActive", new Document("$ne", false))
                .append("subStatus", new Document("$in", REVIEW_OUTCOMES))
                .append("splitLevel", new Document("$in", List.of("1", "2")))
                .append("createdDate", new Document("$gte", Date.from(from)));
        return List.of(new Document("$match", match), new Document("$group",
                new Document("_id", new Document("d", day).append("s", "$splitLevel").append("sub", "$subStatus"))
                        .append("n", new Document("$sum", 1))));
    }

    /** Pure: rows {_id: {d, ntp}, n, pages} → one "All" series. A missing flag counts as not NTP (as in the team's query). */
    static List<Series> ntpFlag(List<Document> rows) {
        var days = new TreeMap<String, long[]>();
        for (var r : rows) {
            var id = r.get("_id", Document.class);
            var d = days.computeIfAbsent(id.getString("d"), k -> new long[4]);
            long n = count(r.get("n"));
            Object flag = id.get("ntp");
            d[0] += n;
            if (Boolean.TRUE.equals(flag)) {
                d[1] += n;
                d[3] += count(r.get("pages"));
            } else if (flag == null) {
                d[2] += n;
            }
        }
        return List.of(new Series("All", toDays(days)));
    }

    /** Pure: rows {_id: {d, s, sub}, n} → NON-LIST (splitLevel 1) and LIST (splitLevel 2) series. */
    static List<Series> noCorrection(List<Document> rows) {
        var nonList = new TreeMap<String, long[]>();
        var list = new TreeMap<String, long[]>();
        for (var r : rows) {
            var id = r.get("_id", Document.class);
            var d = ("2".equals(id.getString("s")) ? list : nonList).computeIfAbsent(id.getString("d"), k -> new long[4]);
            long n = count(r.get("n"));
            String sub = id.getString("sub");
            d[0] += n;
            if (SKIPPED.equals(sub)) {
                d[1] += n;
            } else if (AWAITING_REVIEW.contains(sub)) {
                d[2] += n;
            }
        }
        return List.of(new Series("NON-LIST", toDays(nonList)), new Series("LIST", toDays(list)));
    }

    /** Pure: rows {_id: {d, sub}, n} → one "All" series of parent docs. */
    static List<Series> parentNoCorrection(List<Document> rows) {
        var days = new TreeMap<String, long[]>();
        for (var r : rows) {
            var id = r.get("_id", Document.class);
            var d = days.computeIfAbsent(id.getString("d"), k -> new long[4]);
            long n = count(r.get("n"));
            String sub = id.getString("sub");
            d[0] += n;
            if (SKIPPED.equals(sub)) {
                d[1] += n;
            } else if (AWAITING_REVIEW.contains(sub)) {
                d[2] += n;
            }
        }
        return List.of(new Series("All", toDays(days)));
    }

    /**
     * Pure: the earlier read's days from {@code oldest} up to (not incl.) {@code fromDay}, plus the fresh read's days from
     * {@code fromDay} on. A label missing from the fresh read keeps only its older days.
     */
    static List<Series> merge(List<Series> old, List<Series> fresh, LocalDate fromDay, LocalDate oldest) {
        String from = fromDay.toString(), min = oldest.toString();
        var out = new ArrayList<Series>();
        for (var f : fresh) {
            var days = new ArrayList<Day>();
            old.stream().filter(o -> o.label().equals(f.label())).findFirst().ifPresent(o -> o.days().stream()
                    .filter(d -> d.date().compareTo(min) >= 0 && d.date().compareTo(from) < 0).forEach(days::add));
            f.days().stream().filter(d -> d.date().compareTo(from) >= 0).forEach(days::add);
            out.add(new Series(f.label(), days));
        }
        return out;
    }

    private static List<Day> toDays(TreeMap<String, long[]> days) {
        var out = new ArrayList<Day>();
        days.forEach((date, v) -> out.add(new Day(date, v[0], v[1], v[2], v[3])));
        return out;
    }

    private static long count(Object o) {
        return o instanceof Number n ? n.longValue() : 0;
    }
}
