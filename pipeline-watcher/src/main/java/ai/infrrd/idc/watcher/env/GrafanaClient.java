package ai.infrrd.idc.watcher.env;

import java.io.IOException;
import java.net.CookieManager;
import java.net.HttpCookie;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;

import org.slf4j.LoggerFactory;

import ai.infrrd.idc.watcher.check.CheckResult;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Runs PromQL through an env's Grafana (datasource proxy), so we only need the Grafana URL +
 * read-only login that already works today, not network access to each Prometheus.
 */
public class GrafanaClient {

    public record Sample(Map<String, String> labels, double value) {
    }

    /** {@code time} is when the line was logged (null when unknown, e.g. in tests). */
    public record LogLine(Map<String, String> labels, String line, Instant time) {
        public LogLine(Map<String, String> labels, String line) {
            this(labels, line, null);
        }
    }

    /** Grafana's own data-proxy limit is 30s; waiting longer is pointless. */
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    /** The shared "Logs" dashboard; provisioned with this UID in every prod (checked 2026-10-28). */
    private static final String LOGS_DASHBOARD_UID = "a7e130cb82be229d6f3edbfd0a438001";
    private static final String ALL = "$__all";
    private static final java.time.format.DateTimeFormatter UTC_ISO =
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(java.time.ZoneOffset.UTC);
    private static final java.time.format.DateTimeFormatter UTC_LABEL =
            java.time.format.DateTimeFormatter.ofPattern("d MMM HH:mm").withZone(java.time.ZoneOffset.UTC);
    /**
     * Max requests in flight to one env's Grafana. Without it, startup (every check at once + the logs
     * check loading 6h of history) queued requests inside Grafana past the timeout (auprod, 2026-10-21).
     */
    private static final int MAX_IN_FLIGHT = 3;
    private final Semaphore inFlight = new Semaphore(MAX_IN_FLIGHT, true);
    /**
     * After a rejected login, stop calling this Grafana for a while: retrying while Grafana has the user
     * locked out just renews the lock (seen on usprod 2026-10-21).
     */
    private static final Duration AUTH_COOL_DOWN = Duration.ofMinutes(5);
    /** Renew the session this long before Grafana says it expires. */
    private static final Duration RENEW_BEFORE = Duration.ofSeconds(60);
    private volatile Instant authBlockedUntil = Instant.EPOCH;
    /** Log queries scan far more data than PromQL; give them longer. */
    private static final Duration LOG_TIMEOUT = Duration.ofSeconds(60);

    private final CookieManager cookies = new CookieManager();
    /** Replaced after a timeout (see {@link #send}); the cookies, and so the session, carry over. */
    private volatile HttpClient http = newHttp();
    private final ObjectMapper mapper;
    private final String baseUrl;
    private final String token;
    private final String user;
    private final String password;
    private final Object sessionLock = new Object();
    private volatile boolean loggedIn;
    private volatile String datasourceUid;
    private volatile String lokiUid;

    /**
     * Auth, in order of preference:
     *  - {@code token}: a Grafana service-account token (Bearer). Not a login at all.
     *  - otherwise user/password, but as a <b>session</b>: log in once, reuse the session cookie for every
     *    request, renew it before it expires (Grafana rotates sessions ~every 10 min), and log in again only
     *    if renewing fails. Sending user/password on every request would count each one as a login attempt,
     *    which is what got the shared user locked out.
     */
    public GrafanaClient(ObjectMapper mapper, String baseUrl, String token, String user, String password,
            String datasourceUid) {
        this.mapper = mapper;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.token = token == null || token.isBlank() ? null : token.trim();
        this.user = user;
        this.password = password;
        this.datasourceUid = datasourceUid == null || datasourceUid.isBlank() ? null : datasourceUid;
    }
    public List<Sample> instantQuery(String promQl) throws IOException, InterruptedException {
        var path = "/api/datasources/proxy/uid/" + datasourceUid() + "/api/v1/query?query="
                + URLEncoder.encode(promQl, StandardCharsets.UTF_8);
        var result = get(path).path("data").path("result");
        var samples = new ArrayList<Sample>();
        for (var series : result) {
            var labels = new HashMap<String, String>();
            series.path("metric").fields().forEachRemaining(e -> labels.put(e.getKey(), e.getValue().asText()));
            samples.add(new Sample(labels, series.path("value").path(1).asDouble()));
        }
        return samples;
    }

    /** A LogQL metric query (e.g. sum(count_over_time(...))) evaluated at {@code at}. */
    public List<Sample> logInstantQuery(String logQl, Instant at) throws IOException, InterruptedException {
        return logInstantQuery(logQl, at, LOG_TIMEOUT);
    }

    /** Same, giving up after {@code timeout} (waiting for a free slot included): for lookups a person is waiting on. */
    public List<Sample> logInstantQuery(String logQl, Instant at, Duration timeout) throws IOException, InterruptedException {
        var path = "/api/datasources/proxy/uid/" + lokiUid() + "/loki/api/v1/query?query="
                + URLEncoder.encode(logQl, StandardCharsets.UTF_8) + "&time=" + nanos(at);
        var samples = new ArrayList<Sample>();
        for (var series : get(path, timeout).path("data").path("result")) {
            var labels = new HashMap<String, String>();
            series.path("metric").fields().forEachRemaining(e -> labels.put(e.getKey(), e.getValue().asText()));
            samples.add(new Sample(labels, series.path("value").path(1).asDouble()));
        }
        return samples;
    }

    /** Log lines from the env's Loki (newest first), at most {@code limit}. */
    public List<LogLine> logQuery(String logQl, Instant start, Instant end, int limit)
            throws IOException, InterruptedException {
        var path = "/api/datasources/proxy/uid/" + lokiUid() + "/loki/api/v1/query_range?query="
                + URLEncoder.encode(logQl, StandardCharsets.UTF_8)
                + "&start=" + nanos(start) + "&end=" + nanos(end) + "&limit=" + limit + "&direction=backward";
        var lines = new ArrayList<LogLine>();
        for (var stream : get(path, LOG_TIMEOUT).path("data").path("result")) {
            var labels = new HashMap<String, String>();
            stream.path("stream").fields().forEachRemaining(e -> labels.put(e.getKey(), e.getValue().asText()));
            for (var value : stream.path("values")) {
                lines.add(new LogLine(labels, value.path(1).asText(), fromNanos(value.path(0).asText())));
            }
        }
        return lines;
    }

    /**
     * Link to the shared "Logs" dashboard (same UID in every prod), in the format developers share.
     * Dashboards, unlike Explore, open for Viewer accounts. The dashboard shows one namespace; a null
     * {@code deployment} means all of it. {@code filter} is raw LogQL pipeline text, e.g. {@code |= "ERROR"}.
     * The window is fixed and in UTC (not "now-1h"), so the link still shows the lines hours later or
     * after the issue resolved. The window is added to the label.
     */
    public CheckResult.Link logsLink(String label, String namespace, String deployment, String filter,
            Instant from, Instant to) throws IOException, InterruptedException {
        var vars = new java.util.LinkedHashMap<String, String>();
        vars.put("orgId", "1");
        vars.put("from", UTC_ISO.format(from));
        vars.put("to", UTC_ISO.format(to));
        vars.put("timezone", "utc");
        vars.put("var-logs", lokiUid());
        vars.put("var-logmetrics", lokiUid());
        vars.put("var-metrics", datasourceUid());
        vars.put("var-cluster", "");
        vars.put("var-namespace", namespace);
        vars.put("var-deployment", deployment == null ? ALL : deployment);
        vars.put("var-statefulset", ALL);
        vars.put("var-daemonset", ALL);
        vars.put("var-pod", ALL);
        vars.put("var-container", ALL);
        vars.put("var-level", ALL);
        vars.put("var-filter", filter == null ? "" : filter);
        var query = new StringBuilder();
        vars.forEach((k, v) -> query.append(query.isEmpty() ? "?" : "&").append(k).append('=')
                .append(URLEncoder.encode(v, StandardCharsets.UTF_8)));
        return new CheckResult.Link(label + " · " + window(from, to), baseUrl + "/d/" + LOGS_DASHBOARD_UID + "/logs" + query);
    }

    /** "Kubernetes / Views / Pods": restarts, OOM kills, CPU and memory vs limits per pod. */
    private static final String PODS_DASHBOARD_UID = "k8s_views_pods";
    /** "JVM (Micrometer)": heap per pool, GC pauses. One pod at a time. */
    private static final String JVM_DASHBOARD_UID = "2CNrwqS4k";
    /** Dashboard UID -> exists in this Grafana. Not every prod has every dashboard; a missing one gets no link. */
    private final Map<String, Boolean> dashboards = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Link to the Pods view for these pods (one or more, same namespace): the place to see restarts, OOM kills and
     * memory against the limit. Throws if the dashboard isn't in this Grafana, so the caller simply has no link.
     */
    public CheckResult.Link podsLink(String label, String namespace, List<String> pods, Instant from, Instant to)
            throws IOException, InterruptedException {
        requireDashboard(PODS_DASHBOARD_UID);
        var q = new ArrayList<String[]>();
        q.add(new String[] { "orgId", "1" });
        q.add(new String[] { "from", UTC_ISO.format(from) });
        q.add(new String[] { "to", UTC_ISO.format(to) });
        q.add(new String[] { "timezone", "utc" });
        q.add(new String[] { "var-datasource", datasourceUid() });
        q.add(new String[] { "var-cluster", "" });
        q.add(new String[] { "var-namespace", namespace });
        if (pods.isEmpty()) {
            q.add(new String[] { "var-pod", ALL });
        }
        pods.forEach(p -> q.add(new String[] { "var-pod", p }));
        q.add(new String[] { "var-resolution", "30s" });
        q.add(new String[] { "var-job", "kube-state-metrics" });
        return new CheckResult.Link(label + " · " + window(from, to),
                baseUrl + "/d/" + PODS_DASHBOARD_UID + "/kubernetes-views-pods" + query(q));
    }

    /** Link to the JVM (Micrometer) dashboard for one pod: heap per pool and GC. */
    public CheckResult.Link jvmLink(String label, String namespace, String pod, Instant from, Instant to)
            throws IOException, InterruptedException {
        requireDashboard(JVM_DASHBOARD_UID);
        var q = new ArrayList<String[]>();
        q.add(new String[] { "orgId", "1" });
        q.add(new String[] { "from", UTC_ISO.format(from) });
        q.add(new String[] { "to", UTC_ISO.format(to) });
        q.add(new String[] { "timezone", "utc" });
        q.add(new String[] { "var-namespace", namespace });
        q.add(new String[] { "var-pod", pod });
        return new CheckResult.Link(label + " · " + window(from, to),
                baseUrl + "/d/" + JVM_DASHBOARD_UID + "/jvm-micrometer" + query(q));
    }

    private static String query(List<String[]> pairs) {
        var sb = new StringBuilder();
        for (var kv : pairs) {
            sb.append(sb.isEmpty() ? "?" : "&").append(kv[0]).append('=')
                    .append(URLEncoder.encode(kv[1], StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    /** Asks Grafana once per dashboard; a 404 is remembered, other errors are retried next time. */
    private void requireDashboard(String uid) throws IOException, InterruptedException {
        var known = dashboards.get(uid);
        if (known == null) {
            try {
                get("/api/dashboards/uid/" + uid);
                known = true;
            } catch (IOException e) {
                if (!String.valueOf(e.getMessage()).contains("HTTP 404")) {
                    throw e;
                }
                known = false;
            }
            dashboards.put(uid, known);
        }
        if (!known) {
            throw new IOException("Dashboard " + uid + " not in " + baseUrl);
        }
    }

    /** "27 Oct 14:05 → 15:05 UTC" (the date is repeated only when the window crosses midnight). */
    private static String window(Instant from, Instant to) {
        var f = UTC_LABEL.format(from);
        var t = UTC_LABEL.format(to);
        boolean sameDay = f.substring(0, f.lastIndexOf(' ')).equals(t.substring(0, t.lastIndexOf(' ')));
        return f + " → " + (sameDay ? t.substring(t.lastIndexOf(' ') + 1) : t) + " UTC";
    }

    private static Instant fromNanos(String nanos) {
        try {
            long n = Long.parseLong(nanos);
            return Instant.ofEpochSecond(n / 1_000_000_000L, n % 1_000_000_000L);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String nanos(Instant t) {
        return t.getEpochSecond() + String.format("%09d", t.getNano());
    }

    private String lokiUid() throws IOException, InterruptedException {
        if (lokiUid == null) {
            for (var ds : get("/api/datasources")) {
                if ("loki".equals(ds.path("type").asText())) {
                    lokiUid = ds.path("uid").asText();
                    break;
                }
            }
            if (lokiUid == null) {
                throw new IOException("No Loki datasource found in " + baseUrl);
            }
        }
        return lokiUid;
    }

    private String datasourceUid() throws IOException, InterruptedException {
        if (datasourceUid == null) {
            for (var ds : get("/api/datasources")) {
                if ("prometheus".equals(ds.path("type").asText())
                        && (datasourceUid == null || ds.path("isDefault").asBoolean())) {
                    datasourceUid = ds.path("uid").asText();
                }
            }
            if (datasourceUid == null) {
                throw new IOException("No Prometheus datasource found in " + baseUrl);
            }
        }
        return datasourceUid;
    }

    private JsonNode get(String path) throws IOException, InterruptedException {
        return get(path, TIMEOUT);
    }

    private JsonNode get(String path, Duration timeout) throws IOException, InterruptedException {
        if (Instant.now().isBefore(authBlockedUntil)) {
            throw new IOException("Grafana login rejected (401); pausing calls until "
                    + authBlockedUntil.atZone(ZoneId.systemDefault()).toLocalTime().withNano(0));
        }
        if (token == null) {
            ensureSession();
        }
        var response = send(apiRequest(path, timeout));
        if (response.statusCode() == 401 && token == null) {
            // Session expired or was revoked (e.g. Grafana restarted): renew or log in once, then retry once.
            renewOrLogin();
            response = send(apiRequest(path, timeout));
        }
        if (response.statusCode() == 401) {
            loggedIn = false;
            authBlockedUntil = Instant.now().plus(AUTH_COOL_DOWN);
            throw new IOException("Grafana login rejected (401); pausing calls for 5 min so a lockout can expire");
        }
        if (response.statusCode() != 200) {
            throw new IOException("Grafana " + path.split("\\?")[0] + " returned HTTP " + response.statusCode());
        }
        return mapper.readTree(response.body());
    }

    private HttpRequest apiRequest(String path, Duration timeout) {
        var b = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(timeout).header("Accept", "application/json").GET();
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        return b.build();
    }

    /**
     * At most MAX_IN_FLIGHT requests per Grafana. A request waits for a free slot no longer than its own timeout:
     * when a Grafana is slow, requests used to queue without limit (auprod 2026-11-02: checks "failed after 116 s",
     * a DocTrace waited 1 min 46 s), now they fail fast with a clear reason and the back-off takes over.
     */
    private HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException {
        var wait = request.timeout().orElse(TIMEOUT);
        if (!inFlight.tryAcquire(wait.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)) {
            throw new java.net.http.HttpTimeoutException("Grafana busy: no free request slot in " + wait.toSeconds()
                    + " s (" + MAX_IN_FLIGHT + " slow requests already running)");
        }
        var client = http;
        try {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (java.net.http.HttpTimeoutException e) {
            // After a network drop the pooled connection can be dead without being closed (2026-11-02: laptop
            // network blip at 11:34, then every Grafana call on 8 prods timed out for 30+ min while curl worked).
            // Java keeps reusing it, so start a fresh pool; the next request opens a new connection.
            if (http == client) {
                http = newHttp();
                LoggerFactory.getLogger(GrafanaClient.class).info("Grafana timed out; reconnecting: {}", baseUrl);
            }
            throw e;
        } finally {
            inFlight.release();
        }
    }

    private HttpClient newHttp() {
        return HttpClient.newBuilder().connectTimeout(TIMEOUT).cookieHandler(cookies).build();
    }

    /** Logged in, and not about to expire. */
    private void ensureSession() throws IOException, InterruptedException {
        synchronized (sessionLock) {
            if (!loggedIn) {
                login();
            } else {
                var expiry = sessionExpiry();
                if (expiry != null && Instant.now().isAfter(expiry.minus(RENEW_BEFORE))) {
                    renewOrLogin();
                }
            }
        }
    }

    private void renewOrLogin() throws IOException, InterruptedException {
        synchronized (sessionLock) {
            if (!loggedIn || !rotate()) {
                login();
            }
        }
    }

    /** One real login. A rejection starts the cool-down instead of retrying. */
    private void login() throws IOException, InterruptedException {
        var body = mapper.writeValueAsString(Map.of("user", user == null ? "" : user, "password", password == null ? "" : password));
        var response = send(HttpRequest.newBuilder(URI.create(baseUrl + "/login")).timeout(TIMEOUT)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build());
        if (response.statusCode() != 200) {
            loggedIn = false;
            if (response.statusCode() == 401) {
                authBlockedUntil = Instant.now().plus(AUTH_COOL_DOWN);
            }
            throw new IOException("Grafana login failed (HTTP " + response.statusCode() + ")");
        }
        loggedIn = true;
        LoggerFactory.getLogger(GrafanaClient.class).info("Grafana session opened: {}", baseUrl);
    }

    /** Renews the session without a login (what the Grafana UI does in the background). */
    private boolean rotate() throws IOException, InterruptedException {
        var response = send(HttpRequest.newBuilder(URI.create(baseUrl + "/api/user/auth-tokens/rotate")).timeout(TIMEOUT)
                .POST(HttpRequest.BodyPublishers.noBody()).build());
        LoggerFactory.getLogger(GrafanaClient.class).info("Grafana session renew {}: {}",
                response.statusCode() == 200 ? "ok" : "failed (" + response.statusCode() + ")", baseUrl);
        return response.statusCode() == 200;
    }

    /** Grafana publishes the session's expiry (epoch seconds) in a readable cookie. */
    private Instant sessionExpiry() {
        for (HttpCookie c : cookies.getCookieStore().get(URI.create(baseUrl))) {
            if ("grafana_session_expiry".equals(c.getName())) {
                try {
                    return Instant.ofEpochSecond(Long.parseLong(c.getValue()));
                } catch (NumberFormatException e) {
                    return null;
                }
            }
        }
        return null;
    }
}
