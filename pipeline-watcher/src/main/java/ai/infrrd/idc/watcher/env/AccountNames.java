package ai.infrrd.idc.watcher.env;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.mongodb.client.model.Projections;

/**
 * Client (account) and model display names per env, so the board says "Sedgwick-Vail" instead of
 * "08e430c2". Both collections are small; each is loaded at most once an hour per env.
 */
@Component
public class AccountNames {

    private static final Logger log = LoggerFactory.getLogger(AccountNames.class);
    private static final Duration TTL = Duration.ofHours(1);

    private record Cached(Map<String, String> names, Instant loadedAt) {
    }

    private final Map<String, Cached> accounts = new ConcurrentHashMap<>();
    private final Map<String, Cached> models = new ConcurrentHashMap<>();

    /** The client's accountName, or the first 8 characters of its id when unknown. */
    public String client(EnvContext env, String customerId) {
        return lookup(accounts, env, "account_config", "accountName", customerId);
    }

    public String model(EnvContext env, String userModelId) {
        return lookup(models, env, "user_model", "modelName", userModelId);
    }

    private String lookup(Map<String, Cached> cache, EnvContext env, String collection, String field, String id) {
        if (id == null) {
            return "unknown";
        }
        var c = cache.get(env.name());
        if ((c == null || c.loadedAt().plus(TTL).isBefore(Instant.now())) && env.db() != null) {
            try {
                var names = new HashMap<String, String>();
                env.db().getCollection(collection).find()
                        .projection(Projections.include(field))
                        .maxTime(30, TimeUnit.SECONDS)
                        .forEach((Document d) -> {
                            if (d.get(field) != null) {
                                names.put(String.valueOf(d.get("_id")), String.valueOf(d.get(field)));
                            }
                        });
                c = new Cached(names, Instant.now());
                cache.put(env.name(), c);
            } catch (RuntimeException e) {
                // Names are a nicety: keep the old map (or ids) rather than failing the check.
                log.debug("{}: could not load {} names: {}", env.name(), collection, e.toString());
            }
        }
        var name = c == null ? null : c.names().get(id);
        return name != null ? name : id.length() > 8 ? id.substring(0, 8) : id;
    }
}
