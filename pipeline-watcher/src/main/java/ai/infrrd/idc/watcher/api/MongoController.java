package ai.infrrd.idc.watcher.api;

import java.time.Instant;
import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import ai.infrrd.idc.watcher.env.EnvRegistry;
import ai.infrrd.idc.watcher.env.MongoHealth;

/** The Mongo health page's data: the latest snapshot per env, read from memory (no Prometheus call per request). */
@RestController
public class MongoController {

    public record MongoStatus(Instant generatedAt, List<MongoHealth.EnvHealth> envs) {
    }

    private final EnvRegistry envs;
    private final MongoHealth health;

    public MongoController(EnvRegistry envs, MongoHealth health) {
        this.envs = envs;
        this.health = health;
    }

    @GetMapping("/api/mongo")
    public MongoStatus mongo() {
        var now = Instant.now();
        return new MongoStatus(now, envs.all().stream()
                .filter(e -> e.grafana() != null)
                .map(e -> health.of(e.name(), now))
                .toList());
    }
}
