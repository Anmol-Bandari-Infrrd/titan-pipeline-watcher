package ai.infrrd.idc.watcher.config;

import java.util.List;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "watcher")
public record WatcherProperties(
        List<EnvConfig> envs,
        int lookbackHours,
        List<String> reviewSubStatuses,
        List<String> classifierModelTypes,
        int defaultStuckMinutes,
        Map<String, Integer> stageStuckMinutes,
        double slaRiskFraction,
        int sampleSize,
        /* Kubernetes namespaces whose pods are watched by the pods check (app namespaces only). */
        List<String> podNamespaces,
        /* Kubernetes namespaces whose ERROR logs are read by the logs check. */
        List<String> logNamespaces,
        /* Checks whose findings are shown as INFO only (new rules start here until they prove quiet). */
        List<String> silentChecks,
        /* While this file exists no check runs (kill switch). Create/delete it by hand or via /api/pause. */
        String pauseFile,
        Thresholds thresholds,
        /* Clients whose NTP / skip rate is shown on the NTP page (read hourly, 30 days). */
        List<NtpClient> ntpRates) {

    /**
     * One client's NTP rate, defined the way the business reports it. {@code method}: "ntp-flag" (completed docs with
     * isNTPDocument true) or "no-correction" (child docs that reached a review outcome, skipped = "No correction needed",
     * split into NON-LIST / LIST by splitLevel 1 / 2) or "parent-no-correction" (parent docs, splitLevel 0, of one
     * customer; skipped = "No correction needed"). {@code consumerId}: optional, limits to one API consumer.
     * {@code customerId}: required by parent-no-correction. {@code timezone}: the business day, e.g. Australia/Adelaide
     * (default UTC); a zone id, not a fixed offset, so daylight saving is handled.
     */
    public record NtpClient(String name, String env, String method, String userModelId, String consumerId,
            String customerId, String timezone) {

        public java.time.ZoneId zone() {
            return java.time.ZoneId.of(timezone == null || timezone.isBlank() ? "UTC" : timezone); // "UTC", not ZoneOffset.UTC: its id "Z" is rejected by Mongo
        }
    }

    /**
     * One monitored environment. Credentials come from env vars (same names the MCP servers use),
     * never from this file.
     */
    public record EnvConfig(
            String name,
            boolean enabled,
            String mongoUri,
            String grafanaUrl,
            /* Service-account token (preferred over user/password: can't trigger Grafana's login lockout). */
            String grafanaToken,
            String grafanaUser,
            String grafanaPassword,
            /* Optional: auto-discovered (default Prometheus datasource) when blank. */
            String promDatasourceUid,
            /* optionalParams key holding the client due date; blank = no SLA check for this env. */
            String slaDueDateParam,
            /* Regex of abandoned queues to ignore; blank = none. */
            String ignoredQueues) {
    }

    public record Thresholds(
            int stuckMinDocs,
            int failureMinCount,
            double failureSpikeFactor,
            double llmFailureRate,
            int llmMinCalls,
            int moduleFailures,
            int queueBacklog,
            int podRestarts,
            double heapRatio,
            int newErrorMinCount,
            double pvcWarnRatio,
            double pvcCritRatio,
            int replLagSeconds,
            /* Mongo-reading checks pause while replication lag or the lock queue is above these. */
            int guardLagSeconds,
            int guardLockQueue,
            /* Uploads in the last 2h below this fraction of the usual (median of the same 2h, last 3 weeks) ... */
            double intakeDropRatio,
            /* ... when the usual is at least this many uploads. */
            int intakeMinBaseline) {
    }

    public boolean silent(String check) {
        return silentChecks != null && silentChecks.contains(check);
    }

    public int stuckMinutesFor(String stage) {
        if (stage == null || stageStuckMinutes == null) {
            return defaultStuckMinutes;
        }
        return stageStuckMinutes.getOrDefault(stage, defaultStuckMinutes);
    }

    /** Smallest stuck threshold across all stages: docs idle less than this can't be stuck. */
    public int minStuckMinutes() {
        int min = defaultStuckMinutes;
        if (stageStuckMinutes != null) {
            for (int v : stageStuckMinutes.values()) {
                min = Math.min(min, v);
            }
        }
        return min;
    }
}
