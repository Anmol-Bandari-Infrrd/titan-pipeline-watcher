package ai.infrrd.idc.watcher.env;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import ai.infrrd.idc.watcher.config.WatcherProperties;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.ReadPreference;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;

import jakarta.annotation.PreDestroy;

/**
 * Builds one small, read-only Mongo client and one Grafana client per enabled environment.
 * A missing URI just leaves that side null; the env then shows as "not configured" on the board.
 */
@Component
public class EnvRegistry {

    private static final Logger log = LoggerFactory.getLogger(EnvRegistry.class);

    private final List<EnvContext> envs = new ArrayList<>();
    private final List<MongoClient> clients = new ArrayList<>();

    public EnvRegistry(WatcherProperties props, ObjectMapper mapper) {
        for (var cfg : props.envs()) {
            if (!cfg.enabled()) {
                continue;
            }
            var db = isBlank(cfg.mongoUri()) ? null : connect(cfg.name(), cfg.mongoUri());
            var grafana = isBlank(cfg.grafanaUrl()) ? null
                    : new GrafanaClient(mapper, cfg.grafanaUrl(), cfg.grafanaToken(), cfg.grafanaUser(),
                            cfg.grafanaPassword(), cfg.promDatasourceUid());
            envs.add(new EnvContext(cfg, db, grafana));
            log.info("Env {}: mongo={}, grafana={}", cfg.name(), db != null, grafana != null);
        }
    }

    public List<EnvContext> all() {
        return envs;
    }

    /** Only secondaries; a URI that reaches only the primary fails (board: "Mongo address is the primary"). */
    public static final com.mongodb.selector.ServerSelector SECONDARY_ONLY = new com.mongodb.selector.ServerSelector() {
        @Override
        public List<com.mongodb.connection.ServerDescription> select(com.mongodb.connection.ClusterDescription cluster) {
            return cluster.getServerDescriptions().stream()
                    .filter(s -> s.getType() == com.mongodb.connection.ServerType.REPLICA_SET_SECONDARY).toList();
        }

    };

    private com.mongodb.client.MongoDatabase connect(String env, String uri) {
        var cs = new ConnectionString(uri);
        var settings = MongoClientSettings.builder()
                .applyConnectionString(cs)
                .applicationName("pipeline-watcher")
                // Never touch the primary. Our replica sets have one secondary: secondaryPreferred would
                // silently read from the primary while it is down, so fail instead (env shows unreachable).
                // A secondary lagging more than 2 min is skipped too.
                .readPreference(ReadPreference.secondary(120, TimeUnit.SECONDS))
                // ... but with directConnection=true (every prod URI: the replica set's own host names only resolve
                // inside the cluster) the driver ignores the read preference and reads whatever server the address
                // points at, which can be the primary (rkt1prod 2026-11-03). This filter applies in every mode.
                .applyToClusterSettings(b -> b.serverSelectionTimeout(15, TimeUnit.SECONDS).serverSelector(SECONDARY_ONLY))
                .applyToSocketSettings(b -> b.connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS))
                .applyToConnectionPoolSettings(b -> b.maxSize(5))
                .build();
        var client = MongoClients.create(settings);
        clients.add(client);
        var dbName = cs.getDatabase() == null ? "titanDB" : cs.getDatabase();
        log.info("Env {}: Mongo database {}", env, dbName);
        return client.getDatabase(dbName);
    }

    @PreDestroy
    void close() {
        clients.forEach(MongoClient::close);
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
