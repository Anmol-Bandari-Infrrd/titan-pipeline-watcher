package ai.infrrd.idc.watcher.check;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import ai.infrrd.idc.watcher.check.CheckResult.Link;
import ai.infrrd.idc.watcher.env.EnvContext;
import ai.infrrd.idc.watcher.env.GrafanaClient.LogLine;

/**
 * Builds "open in Grafana" links for findings. A link is a convenience: if it can't be built
 * (no Grafana for the env, datasource lookup failed) the finding simply has no link.
 */
public final class GrafanaLinks {

    private static final Logger log = LoggerFactory.getLogger(GrafanaLinks.class);

    public interface LinkMaker {
        Link make() throws Exception;
    }

    private GrafanaLinks() {
    }

    /** Collects the links that could be built; skips (and logs) the ones that couldn't. */
    public static List<Link> of(EnvContext env, LinkMaker... makers) {
        var links = new ArrayList<Link>();
        if (env.grafana() == null) {
            return links;
        }
        for (var m : makers) {
            try {
                links.add(m.make());
            } catch (Exception e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                log.debug("{}: could not build Grafana link: {}", env.name(), e.toString());
            }
        }
        return links;
    }


    /** Who logged about which docs: (env|filter) -> services found, kept 10 min so each run doesn't re-ask Loki. */
    private record Found(List<Service> services, Instant at) {
    }

    record Service(String namespace, String instance, long lines) {
    }

    private static final java.util.Map<String, Found> FOUND = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Duration FOUND_TTL = Duration.ofMinutes(10);
    /** Each lookup query gives up after this; a lookup that failed is remembered too, so a slow Loki isn't asked every run. */
    private static final Duration LOOKUP_TIMEOUT = Duration.ofSeconds(15);
    /** Loki lookups over longer ranges get slow (24 h for one doc: ~10 s on usprod), so they look at the last 24 h. */
    private static final Duration MAX_LOOKUP = Duration.ofHours(24);
    /** The orchestrator logs every doc's failure too, but only as the messenger: the real source goes first. */
    private static final String MESSENGER = "orchestrator";

    /**
     * Links to the services that logged about these docs, so the link opens where the problem is, not always on
     * {@code orch}. Asks Loki which (namespace, service) logged ERROR lines with any of these ids; if none, which
     * logged them at all; if still none (e.g. logs expired), falls back to the orchestrator.
     * Up to 3 links, busiest first, the orchestrator last. Verified 2026-10-30 on usprod: a doc failing at NER
     * had ERROR lines in core/ml-predictor (the source) and orch/orchestrator (reporting it).
     */
    public static List<Link> docLinks(EnvContext env, List<String> namespaces, List<String> docIds, String what,
            Instant from, Instant to) {
        return docLinks(env, namespaces, docIds, what, from, to, Duration.ofSeconds(40));
    }

    /**
     * {@code budget}: total time allowed for the lookup (DocTrace passes a short one: a person is waiting). When it runs
     * out, the orchestrator link is used.
     */
    public static List<Link> docLinks(EnvContext env, List<String> namespaces, List<String> docIds, String what,
            Instant from, Instant to, Duration budget) {
        var deadline = Instant.now().plus(budget);
        if (env.grafana() == null || docIds.isEmpty()) {
            return List.of();
        }
        var ids = docIds.stream().sorted().limit(5).toList(); // sorted: same docs, same Loki question, cache hit
        var idFilter = ids.size() == 1 ? "|= " + literal(ids.get(0))
                : "|~ " + regex(String.join("|", ids.stream().map(i -> i.replaceAll("[^A-Za-z0-9_-]", "\\\\$0")).toList()));
        var errFilter = "|= \"ERROR\" " + idFilter;
        var errors = found(env, namespaces, errFilter, from, to, deadline);
        if (!errors.isEmpty()) {
            return links(env, errors, errFilter, "errors for " + what, from, to);
        }
        var any = found(env, namespaces, idFilter, from, to, deadline);
        if (!any.isEmpty()) {
            return links(env, any, idFilter, "logs for " + what, from, to);
        }
        return of(env, () -> env.grafana().logsLink("orchestrator · logs for " + what, "orch", null, idFilter, from, to));
    }

    private static List<Link> links(EnvContext env, List<Service> services, String filter, String label, Instant from, Instant to) {
        return of(env, services.stream().limit(3)
                .map(sv -> (LinkMaker) () -> env.grafana().logsLink(sv.instance() + " · " + label, sv.namespace(), sv.instance(),
                        filter, from, to))
                .toArray(LinkMaker[]::new));
    }

    /** (namespace, service) pairs with lines matching {@code filter}, busiest first, the orchestrator last. */
    private static List<Service> found(EnvContext env, List<String> namespaces, String filter, Instant from, Instant to,
            Instant deadline) {
        var key = env.name() + "|" + filter;
        var now = Instant.now();
        var cached = FOUND.get(key);
        if (cached != null && cached.at().plus(FOUND_TTL).isAfter(now)) {
            return cached.services();
        }
        var left = Duration.between(now, deadline);
        if (left.toSeconds() < 2) {
            return List.of(); // out of time: the caller falls back to the orchestrator link
        }
        var range = Duration.between(from, to);
        long seconds = Math.max(60, (range.compareTo(MAX_LOOKUP) > 0 ? MAX_LOOKUP : range).getSeconds());
        var services = new ArrayList<Service>();
        try {
            for (var s : env.grafana().logInstantQuery("sum by (namespace, instance) (count_over_time({namespace=~\""
                    + String.join("|", namespaces) + "\"} " + filter + " [" + seconds + "s]))", to,
                    left.compareTo(LOOKUP_TIMEOUT) < 0 ? left : LOOKUP_TIMEOUT)) {
                var ns = s.labels().get("namespace");
                var instance = s.labels().get("instance");
                if (ns != null && instance != null && s.value() > 0) {
                    services.add(new Service(ns, instance, Math.round(s.value())));
                }
            }
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.debug("{}: could not find who logged {}: {}", env.name(), filter, e.toString());
            FOUND.put(key, new Found(List.of(), now)); // remembered: a slow Loki isn't asked again every run
            return List.of();
        }
        services.sort(java.util.Comparator.comparing((Service sv) -> sv.instance().equals(MESSENGER))
                .thenComparing(Service::lines, java.util.Comparator.reverseOrder()));
        FOUND.values().removeIf(f -> f.at().plus(FOUND_TTL).isBefore(now));
        FOUND.put(key, new Found(List.copyOf(services), now));
        return services;
    }

    /** A LogQL string literal ("...") with quotes and backslashes escaped. */
    static String literal(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /** A LogQL regex filter value: raw backtick string when possible (no escaping surprises). */
    static String regex(String re) {
        return re.contains("`") ? literal(re) : "`" + re + "`";
    }

    /** Range around a moment: 30 min before to 3 h after (capped at now). */
    public static Instant[] around(Instant moment, Instant now) {
        var to = moment.plus(Duration.ofHours(3));
        return new Instant[] { moment.minus(Duration.ofMinutes(30)), to.isAfter(now) ? now : to };
    }

    /** The span of these log lines, padded 5 min each side; {@code fallback} back from now if no line has a time. */
    static Instant[] span(List<LogLine> lines, Instant now, Duration fallback) {
        var times = lines.stream().map(LogLine::time).filter(java.util.Objects::nonNull).sorted().toList();
        if (times.isEmpty()) {
            return new Instant[] { now.minus(fallback), now };
        }
        var pad = Duration.ofMinutes(5);
        var to = times.get(times.size() - 1).plus(pad);
        return new Instant[] { times.get(0).minus(pad), to.isAfter(now) ? now : to };
    }
}
