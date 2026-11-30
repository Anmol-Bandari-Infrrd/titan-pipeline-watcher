package ai.infrrd.idc.watcher.env;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

/**
 * Each configured client's NTP rate per day for the last 30 days, for the NTP page. Filled by the "ntp" check
 * (hourly); opening the page adds no load.
 */
@Component
public class NtpRates {

    /**
     * One day (by createdDate, in the client's timezone). {@code hits}: NTP docs (ntp-flag) or "No correction needed" docs (no-correction).
     * {@code open}: counted in {@code total} but not settled: no isNTPDocument flag (ntp-flag), or still waiting for
     * review (no-correction), so recent days can still rise. {@code pages}: pages of the hits (ntp-flag only, else 0).
     */
    public record Day(String date, long total, long hits, long open, long pages) {
    }

    /** {@code label}: "All", or "NON-LIST" / "LIST" for no-correction clients. */
    public record Series(String label, List<Day> days) {
    }

    /**
     * {@code timezone}: the zone the days are in (e.g. UTC); {@code at}: when last read (null if never); {@code error}:
     * why the latest read failed (older data kept).
     */
    public record ClientRates(String name, String env, String method, String timezone, String definition, Instant at,
            String error, List<Series> series) {
    }

    private final Map<String, ClientRates> latest = new ConcurrentHashMap<>();

    public void record(ClientRates c) {
        latest.put(c.name(), c);
    }

    public void recordError(String name, String env, String method, String timezone, String definition, String error) {
        latest.compute(name, (k, old) -> old == null
                ? new ClientRates(name, env, method, timezone, definition, null, error, List.of())
                : new ClientRates(old.name(), old.env(), old.method(), old.timezone(), old.definition(), old.at(), error,
                        old.series()));
    }

    public ClientRates of(String name) {
        return latest.get(name);
    }

    public List<ClientRates> all() {
        return latest.values().stream().sorted(Comparator.comparing(ClientRates::name)).toList();
    }
}
