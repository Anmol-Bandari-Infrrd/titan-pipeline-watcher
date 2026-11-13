package ai.infrrd.idc.watcher.board;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import ai.infrrd.idc.watcher.check.CheckResult;
import ai.infrrd.idc.watcher.check.CheckResult.Finding;
import ai.infrrd.idc.watcher.check.CheckResult.Severity;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

class StatusBoardTest {

    @TempDir
    Path dir;

    @Test
    void anIssueStaysWhileItsCheckIsFailing() {
        var mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        var board = new StatusBoard(new AckStore(mapper, dir.resolve("acks.json").toString()), mapper,
                dir.resolve("state.json").toString());
        board.register("caprod", true);
        var stuck = new Finding(Severity.CRITICAL, "Docs stuck at KVP", 7, "oldest idle 2 h", List.of());
        board.success("caprod", "stuck-docs", new CheckResult(List.of(stuck), Map.of()), Instant.now());

        // Next run can't reach Mongo: the stuck docs are still there, just not re-confirmed.
        board.failure("caprod", "stuck-docs", "Mongo unreachable (timeout)", Instant.now());
        var titles = board.snapshot().get(0).findings().stream().map(f -> f.finding().title()).toList();
        assertTrue(titles.contains("Docs stuck at KVP"), titles.toString());
        assertTrue(titles.contains("Check failing · stuck-docs"), titles.toString());
        var kept = board.snapshot().get(0).findings().stream().filter(f -> f.finding().title().equals("Docs stuck at KVP")).findFirst().get();
        assertTrue(kept.finding().detail().contains("check failing now"), kept.finding().detail());
        assertEquals(List.of(), board.resolved());
    }
}
