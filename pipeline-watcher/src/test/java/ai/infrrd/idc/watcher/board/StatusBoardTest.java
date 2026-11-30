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

        // Next two runs can't reach Mongo: the stuck docs are still there, just not re-confirmed.
        board.failure("caprod", "stuck-docs", "Mongo unreachable (timeout)", Instant.now());
        board.failure("caprod", "stuck-docs", "Mongo unreachable (timeout)", Instant.now());
        var titles = board.snapshot().get(0).findings().stream().map(f -> f.finding().title()).toList();
        assertTrue(titles.contains("Docs stuck at KVP"), titles.toString());
        assertTrue(titles.contains("Check failing · stuck-docs"), titles.toString());
        var kept = board.snapshot().get(0).findings().stream().filter(f -> f.finding().title().equals("Docs stuck at KVP")).findFirst().get();
        assertTrue(kept.finding().detail().contains("check failing now"), kept.finding().detail());
        assertEquals(List.of(), board.resolved());
    }

    @Test
    void oneFailedRunIsABlipNotAnIssue() {
        // 2026-11-16: every prod "failed" in the same 30 s (VPN blip) and recovered on the next run.
        var mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        var board = new StatusBoard(new AckStore(mapper, dir.resolve("acks.json").toString()), mapper,
                dir.resolve("state.json").toString());
        board.register("auprod", true);
        var stuck = new Finding(Severity.WARNING, "Docs stuck at OCR", 6, "oldest idle 40 min", List.of());
        board.success("auprod", "stuck-docs", new CheckResult(List.of(stuck), Map.of()), Instant.now());
        board.success("auprod", "queues", new CheckResult(List.of(), Map.of()), Instant.now());

        board.failure("auprod", "queues", "request timed out", Instant.now());
        board.failure("auprod", "stuck-docs", "ConnectException", Instant.now());
        var view = board.snapshot().get(0);
        var titles = view.findings().stream().map(f -> f.finding().title()).toList();
        assertEquals(List.of("Docs stuck at OCR"), titles);
        assertTrue(!view.findings().get(0).finding().detail().contains("check failing"));
        assertEquals(StatusBoard.EnvState.WARNING, view.state());

        board.success("auprod", "queues", new CheckResult(List.of(), Map.of()), Instant.now());
        assertEquals(List.of(), board.resolved()); // the blip never shows up in history either

        // A first run that fails once shows nothing yet, and doesn't crash the view.
        board.register("snprod", true);
        board.failure("snprod", "pods", "HTTP connect timed out", Instant.now());
        assertEquals(List.of(), board.snapshot().stream().filter(v -> v.env().equals("snprod")).findFirst().get().findings());
    }

    @Test
    void aResolvedIssueKeepsTheDocIdsItListed() {
        // 2026-11-17: "which doc was stuck yesterday?" couldn't be answered once the issue had cleared.
        var mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        var board = new StatusBoard(new AckStore(mapper, dir.resolve("acks.json").toString()), mapper,
                dir.resolve("state.json").toString());
        board.register("swbcprod", true);
        var stuck = new Finding(Severity.WARNING, "Docs stuck", 1, "1 doc idle 40 min", List.of("abc_document-1"));
        board.success("swbcprod", "stuck-docs", new CheckResult(List.of(stuck), Map.of()), Instant.now());
        board.success("swbcprod", "stuck-docs", new CheckResult(List.of(), Map.of()), Instant.now());
        assertEquals(List.of("abc_document-1"), board.resolved().get(0).sampleIds());
    }
}
