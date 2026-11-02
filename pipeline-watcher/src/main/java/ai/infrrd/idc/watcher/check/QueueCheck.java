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
import ai.infrrd.idc.watcher.env.GrafanaClient;

/**
 * RabbitMQ health via the env's Grafana/Prometheus. The one infra signal that is shown as a
 * problem, because a dead or stalled consumer directly causes stuck documents.
 * Both queries verified on usprod 2026-10-19 (quiet; backlog rule 0 hits in a 7-day backtest).
 */
@Component
public class QueueCheck implements Check {

    private final WatcherProperties props;

    public QueueCheck(WatcherProperties props) {
        this.props = props;
    }

    @Override
    public String name() {
        return "queues";
    }

    @Override
    public Duration interval() {
        return Duration.ofMinutes(1);
    }

    @Override
    public boolean appliesTo(EnvContext env) {
        return env.grafana() != null;
    }

    @Override
    public CheckResult run(EnvContext env, Instant now) throws Exception {
        var ignored = env.config().ignoredQueues();
        var sel = ignored == null || ignored.isBlank() ? "" : "{queue!~\"" + ignored + "\"}";
        var ready = "sum by (queue) (rabbitmq_detailed_queue_messages_ready" + sel + ")";
        var consumers = "sum by (queue) (rabbitmq_detailed_queue_consumers" + sel + ")";

        // Messages waiting with zero consumers at every minute of the last 10, on a queue that DID
        // have a consumer in the last 7 days. The guard drops abandoned queues holding one stale
        // message (seen 2026-10-19 on caprod/euprod/rkt2prod) without hand-kept ignore lists.
        // It must be long: a 24h guard hid snprod ml-crop-classification, dead for over a day.
        var noConsumer = env.grafana().instantQuery(
                ready + " and on (queue) (count_over_time(((" + ready + " > 0) and on (queue) (" + consumers
                        + " == 0))[10m:1m]) >= 10)"
                        + " and on (queue) (max_over_time(" + consumers + "[7d:1h]) > 0)");
        // Never below the backlog threshold in 30 min and still growing: covers the "healthy pod,
        // stalled consumer" case (IDCST-18908) where consumers > 0 but nothing is delivered.
        int backlog = props.thresholds().queueBacklog();
        var notDraining = env.grafana().instantQuery(
                "(min_over_time(" + ready + "[30m:1m]) > " + backlog + ") and on (queue) (delta(" + ready + "[30m:1m]) > 0)");
        var current = env.grafana().instantQuery(ready);

        // Consumers took messages but don't ack them, while a backlog waits: hung workers (0 hits 2026-10-28).
        var unacked = "sum by (queue) (rabbitmq_detailed_queue_messages_unacked" + sel + ")";
        var hung = env.grafana().instantQuery(unacked + " and on (queue) (count_over_time(((" + unacked + " > 0) and on (queue) (" + ready
                + " > 500))[15m:1m]) >= 15)");
        // Dead-letter / retry queues holding messages for 10 min: something fails repeatedly (0 hits 2026-10-28).
        var dlq = "sum by (queue) (rabbitmq_detailed_queue_messages_ready{queue=~\".*([.-]dlq|dead|retry).*\"})";
        var dead = env.grafana().instantQuery(dlq + " and on (queue) (count_over_time((" + dlq + " > 0)[10m:1m]) >= 10)");

        var findings = new ArrayList<Finding>();
        noConsumer.forEach(s -> findings.add(new Finding(Severity.CRITICAL, "No consumers · " + s.labels().get("queue"),
                Math.round(s.value()), "messages waiting, 0 consumers for 10 min", List.of(), queueLinks(env, s.labels().get("queue"), now))
                .withFirstStep("Check the consumer deployment: scaled to 0, crash loop, image pull? An \"Autoscaler failing\" issue for it is a common cause. Docs resume on their own once consumers return.")));
        notDraining.forEach(s -> findings.add(new Finding(Severity.WARNING, "Queue not draining · " + s.labels().get("queue"),
                Math.round(s.value()), "backlog > " + backlog + " for 30 min and growing", List.of(),
                queueLinks(env, s.labels().get("queue"), now))
                .withFirstStep("Consumers are up but too slow or stuck: check their logs and restarts; restart via runbook if hung, or raise max replicas.")));
        hung.forEach(s -> findings.add(new Finding(Severity.WARNING, "Messages unacked · " + s.labels().get("queue"),
                Math.round(s.value()), "consumers hold messages without acking for 15 min while 500+ wait", List.of(),
                queueLinks(env, s.labels().get("queue"), now))
                .withFirstStep("Likely hung workers: check the consumer's logs; restart via runbook (in-flight messages go back on the queue).")));
        dead.forEach(s -> findings.add(new Finding(Severity.WARNING, "Dead-letter / retry · " + s.labels().get("queue"),
                Math.round(s.value()), "messages sitting in a dead-letter or retry queue for 10 min", List.of(),
                queueLinks(env, s.labels().get("queue"), now))
                .withFirstStep("Something fails repeatedly for these messages. Find why in the flow's logs; check its playbook before any replay from the DLQ.")));
        double totalReady = current.stream().mapToDouble(GrafanaClient.Sample::value).sum();
        return new CheckResult(findings, Map.of("queueReady", totalReady));
    }

    /** Consumers are services in "core"; their logs usually name the queue they read from. */
    private static List<ai.infrrd.idc.watcher.check.CheckResult.Link> queueLinks(EnvContext env, String queue, Instant now) {
        return GrafanaLinks.of(env, () -> env.grafana().logsLink("Core logs mentioning this queue",
                "core", null, "|= " + GrafanaLinks.literal(queue), now.minus(Duration.ofHours(6)), now));
    }
}
