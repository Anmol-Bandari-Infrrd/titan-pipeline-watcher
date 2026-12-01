package ai.infrrd.idc.watcher.check;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import ai.infrrd.idc.watcher.check.CheckResult.Finding;
import ai.infrrd.idc.watcher.check.CheckResult.Severity;
import ai.infrrd.idc.watcher.config.WatcherProperties;
import ai.infrrd.idc.watcher.env.EnvContext;
import ai.infrrd.idc.watcher.env.GrafanaClient;

/**
 * Pod health in the app namespaces, via the env's Grafana/Prometheus (kube-state-metrics + JVM metrics,
 * present on all 9 prods as of 2026-10-19). Everything is grouped per workload (pod name minus the
 * ReplicaSet hash) so a crash storm across many KEDA pods is one line, not fifty.
 *
 * Deliberately NOT included: "container memory > 90% of limit". On 2026-10-19 it matched ~20 pods
 * across prods (Mongo cache, JVMs sized to the limit) and almost none of them restarted in 7 days.
 */
@Component
public class PodCheck implements Check {

    private final WatcherProperties props;

    public PodCheck(WatcherProperties props) {
        this.props = props;
    }

    @Override
    public String name() {
        return "pods";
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
        var ns = "namespace=~\"" + String.join("|", props.podNamespaces()) + "\"";
        int minRestarts = props.thresholds().podRestarts();

        // In CrashLoopBackOff at every minute of the last 5.
        var crashLoop = g.instantQuery(byWorkload("count",
                "count_over_time((max by (namespace,pod) (kube_pod_container_status_waiting_reason{reason=\"CrashLoopBackOff\","
                        + ns + "}))[5m:1m]) >= 5"));
        // Last kill reason is OOMKilled AND the pod restarted in the last 30 min. The reason alone
        // sticks to a pod for days, so without the restart condition old kills would look new.
        var oom = g.instantQuery(byWorkload("count",
                "(max by (namespace,pod) (kube_pod_container_status_last_terminated_reason{reason=\"OOMKilled\"," + ns
                        + "}) == 1) and on (namespace,pod) (sum by (namespace,pod) (increase(kube_pod_container_status_restarts_total{"
                        + ns + "}[30m])) > 0)"));
        // Restarts for any reason, summed per workload. Caught the swbcprod pdf-tiff-splitter OOM storm
        // (Oct 12-17, ~100 restarts/day) and is quiet otherwise.
        var restarts = g.instantQuery(byWorkload("sum",
                "increase(kube_pod_container_status_restarts_total{" + ns + "}[30m])") + " >= " + minRestarts);
        // Java heap above the threshold for 15 min: early warning before an OutOfMemoryError.
        var heap = g.instantQuery(byWorkload("max",
                "min_over_time((sum by (namespace,pod) (jvm_memory_used_bytes{area=\"heap\"," + ns
                        + "} and on (namespace,pod,id) (jvm_memory_max_bytes{area=\"heap\"} > 0))"
                        + " / sum by (namespace,pod) (jvm_memory_max_bytes{area=\"heap\"," + ns + "} > 0))[15m:1m])")
                + " > " + props.thresholds().heapRatio());
        // Deployment missing replicas for 10 straight minutes (rollout stuck, can't schedule, image pull...).
        var unavailable = g.instantQuery("min_over_time((max by (namespace,deployment) (kube_deployment_status_replicas_unavailable{"
                + ns + "}))[10m:1m]) > 0");

        var findings = new ArrayList<Finding>();
        var flagged = new HashSet<String>();
        crashLoop.forEach(s -> {
            flagged.add(workload(s));
            findings.add(new Finding(Severity.CRITICAL, "Crash loop · " + workload(s), Math.round(s.value()),
                    "pods in CrashLoopBackOff for 5 min (" + s.labels().get("namespace") + ")", List.of(),
                    podLinks(env, s, now)));
        });
        oom.forEach(s -> {
            flagged.add(workload(s));
            findings.add(new Finding(Severity.CRITICAL, "OOMKilled · " + workload(s), Math.round(s.value()),
                    "pods killed for memory in the last 30 min (" + s.labels().get("namespace") + ")", List.of(),
                    podLinks(env, s, now)));
        });
        double totalRestarts = 0;
        for (var s : restarts) {
            totalRestarts += s.value();
            if (!flagged.contains(workload(s))) { // already shown as crash loop / OOM
                findings.add(new Finding(Severity.WARNING, "Restarting · " + workload(s), Math.round(s.value()),
                        "restarts in the last 30 min (" + s.labels().get("namespace") + ")", List.of(),
                        podLinks(env, s, now)));
            }
        }
        heap.forEach(s -> findings.add(new Finding(Severity.WARNING, "Heap high · " + workload(s),
                Math.round(s.value() * 100), "% Java heap used for 15 min (" + s.labels().get("namespace") + ")", List.of(),
                heapLinks(env, s, now))));
        unavailable.forEach(s -> findings.add(new Finding(Severity.WARNING, "Pods unavailable · " + s.labels().get("deployment"),
                Math.round(s.value()), "replicas missing for 10 min (" + s.labels().get("namespace") + ")", List.of(),
                links(env, s.labels().get("namespace"), s.labels().get("deployment"), now))));

        return new CheckResult(findings.stream().map(f -> f.withFirstStep(firstStep(f.title()))).toList(),
                Map.of("podRestarts30m", totalRestarts));
    }

    static String firstStep(String title) {
        if (title.startsWith("OOMKilled")) {
            return "Out of memory: check for a very large doc or a leak in the logs before the kill; raise the memory limit "
                    + "(values PR) if it's simply too small. A new image just before it: roll back.";
        }
        if (title.startsWith("Crash loop") || title.startsWith("Restarting")) {
            return "Read the last log lines before each restart (Logs link). A new image or config just before it: roll back. "
                    + "In-flight messages go back on the queue, so docs aren't lost.";
        }
        if (title.startsWith("Heap high")) {
            return "Close to an OutOfMemoryError: look for a large doc or a leak; restart by runbook if it's stuck in GC.";
        }
        return "Check why pods can't start: image pull, no node capacity, failing readiness probe (Kubernetes events / logs).";
    }

    /** Restarts / OOM / crash loop: the Pods view (restarts, OOM kills, memory vs limit) first, then the logs. */
    private static List<CheckResult.Link> podLinks(EnvContext env, GrafanaClient.Sample s, Instant now) {
        return links(env, s.labels().get("namespace"), workload(s), now);
    }

    private static List<CheckResult.Link> links(EnvContext env, String namespace, String workload, Instant now) {
        var from = now.minus(Duration.ofHours(6));
        return GrafanaLinks.of(env,
                () -> env.grafana().podsLink("Pods: restarts & memory of " + workload, namespace,
                        podsOf(env.grafana(), namespace, workload), from, now),
                () -> env.grafana().logsLink("Logs of " + workload, namespace, workload, "", from, now));
    }

    /** Heap high: the JVM dashboard on the pod with the fullest heap, then the Pods view and the logs. */
    private static List<CheckResult.Link> heapLinks(EnvContext env, GrafanaClient.Sample s, Instant now) {
        var g = env.grafana();
        var namespace = s.labels().get("namespace");
        var w = workload(s);
        var from = now.minus(Duration.ofHours(6));
        var links = new ArrayList<CheckResult.Link>(GrafanaLinks.of(env, () -> {
            var top = g.instantQuery("topk(1, sum by (pod) (jvm_memory_used_bytes{area=\"heap\",namespace=\"" + namespace
                    + "\",pod=~\"" + podRegex(w) + "\"}) / sum by (pod) (jvm_memory_max_bytes{area=\"heap\",namespace=\""
                    + namespace + "\",pod=~\"" + podRegex(w) + "\"} > 0))");
            if (top.isEmpty()) {
                throw new java.io.IOException("no JVM pod for " + w);
            }
            var pod = top.get(0).labels().get("pod");
            return g.jvmLink("JVM heap of " + pod, namespace, pod, from, now);
        }));
        links.addAll(links(env, namespace, w, now));
        return links;
    }

    /** The workload's current pods (max 10), so the dashboard opens on them instead of the whole namespace. */
    private static List<String> podsOf(GrafanaClient g, String namespace, String workload) throws Exception {
        return g.instantQuery("max by (pod) (kube_pod_info{namespace=\"" + namespace + "\",pod=~\"" + podRegex(workload) + "\"})")
                .stream().map(p -> p.labels().get("pod")).filter(java.util.Objects::nonNull).sorted().limit(10).toList();
    }

    /** Pods of a Deployment (name-hash-suffix) or the StatefulSet pod itself (name). Names are [a-z0-9.-]. */
    private static String podRegex(String workload) {
        var w = workload.replace(".", "\\\\.");
        return w + "|" + w + "-[a-z0-9]{8,10}-[a-z0-9]{5}";
    }

    /**
     * Wraps a per-pod expression so it is aggregated per workload: pod name minus the ReplicaSet hash,
     * or the pod name itself when there is no hash (StatefulSets such as mng-mongodb-0).
     */
    private static String byWorkload(String agg, String perPodExpr) {
        return agg + " by (namespace, workload) (label_replace(label_replace(" + perPodExpr
                + ", \"workload\", \"$1\", \"pod\", \"(.*)\"), \"workload\", \"$1\", \"pod\", \"(.*)-[a-z0-9]{8,10}-[a-z0-9]{5}\"))";
    }

    private static String workload(GrafanaClient.Sample s) {
        var w = s.labels().get("workload");
        return w == null || w.isBlank() ? s.labels().getOrDefault("pod", "unknown") : w;
    }
}
