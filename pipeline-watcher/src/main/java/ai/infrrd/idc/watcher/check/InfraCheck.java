package ai.infrrd.idc.watcher.check;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import ai.infrrd.idc.watcher.check.CheckResult.Finding;
import ai.infrrd.idc.watcher.check.CheckResult.Severity;
import ai.infrrd.idc.watcher.config.WatcherProperties;
import ai.infrrd.idc.watcher.env.EnvContext;
import ai.infrrd.idc.watcher.env.GrafanaClient.Sample;

/**
 * Cluster signals beyond pod restarts (see {@link PodCheck}), all from Prometheus. Every query was run
 * on the 9 prods on 2026-10-28 before going in; what it found then is noted per rule.
 *
 * Left out on purpose: "container memory > 90% of limit" (noisy, see PodCheck). CPU throttling and
 * autoscalers at their max are INFO: common under normal load, useful context when something is slow.
 */
@Component
public class InfraCheck implements Check {

    private final WatcherProperties props;

    public InfraCheck(WatcherProperties props) {
        this.props = props;
    }

    @Override
    public String name() {
        return "infra";
    }

    @Override
    public Duration interval() {
        return Duration.ofMinutes(2);
    }

    @Override
    public boolean appliesTo(EnvContext env) {
        return env.grafana() != null;
    }

    @Override
    public CheckResult run(EnvContext env, Instant now) throws Exception {
        var g = env.grafana();
        var t = props.thresholds();
        var ns = "namespace=~\"" + String.join("|", props.podNamespaces()) + "\"";
        var findings = new ArrayList<Finding>();

        // "For N min" rules count the minutes the condition held (count_over_time(...) >= N). min_over_time over an
        // already-filtered series is wrong: it only sees the bad minutes, so 1 bad minute in 15 would fire.

        // Image can't be pulled / container can't be created, for 5 straight minutes (0 hits on 2026-10-28).
        for (var s : g.instantQuery("count_over_time((max by (namespace,pod,reason) (kube_pod_container_status_waiting_reason{"
                + "reason=~\"ImagePullBackOff|ErrImagePull|CreateContainerConfigError|InvalidImageName\"," + ns + "}) == 1)[5m:1m]) >= 5")) {
            findings.add(new Finding(Severity.CRITICAL, "Can't start · " + s.labels().get("pod"), 1,
                    s.labels().get("reason") + " for 5 min (" + s.labels().get("namespace") + ")", List.of(),
                    GrafanaLinks.of(env, () -> g.logsLink("Logs of " + s.labels().get("namespace"), s.labels().get("namespace"), null, "",
                            now.minus(Duration.ofHours(1)), now)))
                    .withFirstStep("Usually a bad image tag or a missing secret/config: revert the image.tag commit (GitOps) or fix the referenced secret."));
        }

        // Nodes. Scale-down makes nodes NotReady for 1-4 min before they're deleted (rkt1prod: 66 nodes in 7 days,
        // 2026-10-28), so only a node NotReady for 15 full minutes and not cordoned counts.
        for (var s : g.instantQuery("count_over_time((max by (node) (kube_node_status_condition{condition=\"Ready\",status=\"true\"}) == 0)[15m:1m]) >= 15"
                + " and on (node) (max by (node) (kube_node_spec_unschedulable) == 0)")) {
            findings.add(new Finding(Severity.WARNING, "Node not ready · " + s.labels().get("node"), 1,
                    "for 15 min, and not cordoned (so not a normal scale-down)", List.of())
                    .withFirstStep("DevOps: node health. Pods on it are being evicted/rescheduled."));
        }
        for (var s : g.instantQuery("count_over_time((max by (node,condition) (kube_node_status_condition{"
                + "condition=~\"MemoryPressure|DiskPressure|PIDPressure\",status=\"true\"}) == 1)[5m:1m]) >= 5")) {
            findings.add(new Finding(Severity.WARNING, s.labels().get("condition") + " · " + s.labels().get("node"), 1,
                    "node under pressure for 5 min: Kubernetes may evict pods", List.of())
                    .withFirstStep("DevOps: free disk/memory on the node or move workloads off it."));
        }

        // Volumes: Mongo data disks were at 80-96% on 5 prods on 2026-10-28 (swbcprod 95.7%).
        var full7d = g.instantQuery("max by (namespace,persistentvolumeclaim) "
                + "(predict_linear(kubelet_volume_stats_available_bytes[24h], 7*24*3600)) < 0");
        var fillingSoon = new java.util.HashSet<String>();
        full7d.forEach(s -> fillingSoon.add(s.labels().get("persistentvolumeclaim")));
        for (var s : g.instantQuery("max by (namespace,persistentvolumeclaim) "
                + "(1 - kubelet_volume_stats_available_bytes / kubelet_volume_stats_capacity_bytes) > " + t.pvcWarnRatio())) {
            var pvc = s.labels().get("persistentvolumeclaim");
            boolean filling = fillingSoon.remove(pvc); // shown once, here, not again below
            boolean crit = s.value() >= t.pvcCritRatio() || filling;
            findings.add(disk(s, crit ? Severity.CRITICAL : Severity.WARNING, Math.round(s.value() * 100),
                    Math.round(s.value() * 1000) / 10.0 + "% used (" + s.labels().get("namespace") + ")"
                            + (crit && s.value() < t.pvcCritRatio() ? ", full within 7 days at the current rate" : "")));
        }
        for (var s : full7d) {
            if (fillingSoon.contains(s.labels().get("persistentvolumeclaim"))) {
                findings.add(disk(s, Severity.CRITICAL, 0, "full within 7 days at the last 24h's growth (" + s.labels().get("namespace") + ")"));
            }
        }

        // KEDA scalers failing for the whole last 30 min (min over the unfiltered error rate, so every point counts). On 2026-10-28 four had failed every hour for 7 days
        // (auprod data-matcher, caprod llm-infer-engines, rkt1prod checkbox-llm-extractor).
        for (var s : g.instantQuery("min_over_time((sum by (scaledObject) (increase(keda_scaled_object_errors_total[10m])))[30m:5m]) > 0")) {
            var days = g.instantQuery("count_over_time((sum by (scaledObject) (increase(keda_scaled_object_errors_total{scaledObject=\""
                    + s.labels().get("scaledObject") + "\"}[1h])) > 0)[7d:1h])");
            long hours = days.isEmpty() ? 0 : Math.round(days.get(0).value());
            findings.add(new Finding(Severity.WARNING, "Autoscaler failing · " + s.labels().get("scaledObject"), Math.round(s.value()),
                    "KEDA scaler errors for 30 min+ (erroring in " + hours + " of the last 168 hours): the service can't scale up",
                    List.of())
                    .withFirstStep("The scaler can't read its trigger (queue / metric / credentials). Fix the ScaledObject's trigger config; until then the service won't scale with load."));
        }

        // HTTP 5xx above 2% (and 10+ errors) in 10 min, per service (0 hits on 2026-10-28).
        for (var s : g.instantQuery("(sum by (namespace,job) (increase(http_server_requests_seconds_count{outcome=\"SERVER_ERROR\"}[10m])) >= 10)"
                + " / (sum by (namespace,job) (increase(http_server_requests_seconds_count[10m])) > 0) > 0.02")) {
            findings.add(new Finding(Severity.WARNING, "HTTP 5xx · " + s.labels().getOrDefault("job", "?"), Math.round(s.value() * 100),
                    "% of requests failing with 5xx in 10 min", List.of())
                    .withFirstStep("Check that service's logs for the failing endpoint and whether a deploy just happened."));
        }

        // Queue consumers throwing on more than 5% of messages (Spring listeners; 0 hits on 2026-10-28).
        for (var s : g.instantQuery("(sum by (namespace,job,queue) (increase(spring_rabbitmq_listener_seconds_count{result!=\"success\"}[10m])) >= 10)"
                + " / (sum by (namespace,job,queue) (increase(spring_rabbitmq_listener_seconds_count[10m])) > 0) > 0.05")) {
            findings.add(new Finding(Severity.WARNING, "Consumer errors · " + s.labels().getOrDefault("queue", "?"),
                    Math.round(s.value() * 100), "% of messages failing in " + s.labels().getOrDefault("job", "?") + " (10 min)", List.of())
                    .withFirstStep("The consumer throws while handling messages: check its logs for the exception."));
        }

        // 401/403 jump vs the same 10 min last week, split by endpoint: a UI login (SAML) problem and a client's API key need
        // different first steps (swbcprod 2026-11-16: 110 of 139 were /saml/user-details, a UI login session, not a client's key).
        var authByUri = g.instantQuery("sum by (uri) (increase(http_server_requests_seconds_count{status=~\"401|403\"}[10m])) > 0");
        var authLastWeek = g.instantQuery("sum(increase(http_server_requests_seconds_count{status=~\"401|403\"}[10m] offset 1w))");
        var authSpike = authSpike(authByUri, authLastWeek.isEmpty() ? 0 : authLastWeek.get(0).value());
        if (authSpike != null) {
            findings.add(authSpike);
        }

        // INFO: CPU throttling > 25% for 15 min (excludes the mongo exporter's "metrics" container,
        // throttled in every env) and autoscalers pinned at max for 15 min.
        var throttled = new ArrayList<String>();
        for (var s : g.instantQuery("max by (namespace,workload) (label_replace(min_over_time((sum by (namespace,pod) "
                + "(rate(container_cpu_cfs_throttled_periods_total{" + ns + ",container!=\"\",container!=\"metrics\"}[5m]))"
                + " / sum by (namespace,pod) (rate(container_cpu_cfs_periods_total{" + ns + ",container!=\"\",container!=\"metrics\"}[5m])))[15m:1m]),"
                + " \"workload\", \"$1\", \"pod\", \"(.*)-[a-z0-9]{8,10}-[a-z0-9]{5}\")) > 0.25")) {
            throttled.add(s.labels().getOrDefault("workload", "?") + " " + Math.round(s.value() * 100) + "%");
        }
        if (!throttled.isEmpty()) {
            findings.add(new Finding(Severity.INFO, "CPU throttled", throttled.size(),
                    "services throttled > 25% of the time for 15 min (they run slower than they could): " + String.join(", ", throttled),
                    List.of())
                    .withFirstStep("If one of these stages is slow, raise its CPU limit (values PR)."));
        }
        var atMax = new ArrayList<String>();
        var current = "max by (namespace,horizontalpodautoscaler) (kube_horizontalpodautoscaler_status_current_replicas)";
        for (var s : g.instantQuery(current + " and on (namespace,horizontalpodautoscaler) (count_over_time((" + current
                + " >= on (namespace,horizontalpodautoscaler) max by (namespace,horizontalpodautoscaler) (kube_horizontalpodautoscaler_spec_max_replicas))[15m:1m]) >= 15)")) {
            atMax.add(s.labels().get("horizontalpodautoscaler").replace("keda-hpa-", "").replace("-scaler", "") + " (" + Math.round(s.value()) + ")");
        }
        if (!atMax.isEmpty()) {
            findings.add(new Finding(Severity.INFO, "At max replicas", atMax.size(),
                    "autoscalers at their max pods for 15 min, can't scale further: " + String.join(", ", atMax), List.of())
                    .withFirstStep("If one of their queues keeps growing, raise its max (values PR) or check why each message is slow."));
        }

        return new CheckResult(findings, Map.of());
    }

    /**
     * 50+ rejected (401/403) requests in 10 min and more than 3× the same 10 min last week, else null. The detail names the top
     * endpoints; the first step follows the top one (UI login vs API key). The title stays fixed so acks keep matching.
     */
    static Finding authSpike(List<Sample> byUri, double lastWeek) {
        double now = byUri.stream().mapToDouble(Sample::value).sum();
        if (now < 50 || now <= 3 * lastWeek) {
            return null;
        }
        var top = byUri.stream().sorted((a, b) -> Double.compare(b.value(), a.value())).limit(3).toList();
        var parts = top.stream().map(s -> s.labels().getOrDefault("uri", "?") + " " + Math.round(s.value())).toList();
        String topUri = top.get(0).labels().getOrDefault("uri", "");
        boolean uiLogin = topUri.startsWith("/saml") || topUri.contains("login") || topUri.startsWith("/metabase");
        String step = uiLogin
                ? "Mostly UI login (single sign-on) calls: a user's session expired or login is looping. Fine if it stops in ~30 min;"
                        + " if users report they can't log in, check the SAML / identity provider setup (e.g. an expired certificate)."
                : "Mostly API calls: usually a client using an expired API key / credentials. CS to contact the client; no platform change needed.";
        return new Finding(Severity.WARNING, "401/403 spike", Math.round(now),
                "rejected requests in 10 min vs " + Math.round(lastWeek) + " same time last week · top: " + String.join(", ", parts),
                List.of())
                .withFirstStep(step);
    }

    /** {@code percent} is the count shown on the board (0 = not over the warn level yet). */
    private static Finding disk(Sample s, Severity severity, long percent, String detail) {
        return new Finding(severity, "Disk filling · " + s.labels().get("persistentvolumeclaim"), percent, detail, List.of())
                .withFirstStep("DevOps: expand the volume or free space before it fills. A full Mongo disk stops all writes.");
    }
}
