package ai.infrrd.idc.watcher.config;

import java.util.List;
import java.util.Map;

/** Watcher settings for unit tests, matching application.yml where it matters. */
public final class TestProps {

    public static final WatcherProperties.Thresholds THRESHOLDS = new WatcherProperties.Thresholds(
            5, 5, 3, 0.2, 20, 10, 50, 3, 0.9, 10, 0.85, 0.90, 30, 60, 50, 0.3, 30);

    public static WatcherProperties props() {
        return new WatcherProperties(List.of(), 168, List.of("To be reviewed"), List.of("page_classification"), 30,
                Map.of("GENIE", 45, "OCROutputConsumer", 20), 0.7, 20, List.of("core"), List.of("orch"),
                List.of(), "./target/test.paused", THRESHOLDS, List.of());
    }

    private TestProps() {
    }
}
