package ai.infrrd.idc.watcher.api;

import java.time.Instant;
import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import ai.infrrd.idc.watcher.env.IndexInventory;

/** The indexes page's data: each env's latest index inventory (from memory) and the drift between envs. */
@RestController
public class IndexController {

    public record Indexes(Instant generatedAt, List<IndexInventory.EnvIndexes> envs, List<IndexInventory.Drift> drift) {
    }

    private final IndexInventory inventory;

    public IndexController(IndexInventory inventory) {
        this.inventory = inventory;
    }

    @GetMapping("/api/indexes")
    public Indexes indexes() {
        var envs = inventory.all();
        return new Indexes(Instant.now(), envs, IndexInventory.drift(envs));
    }
}
