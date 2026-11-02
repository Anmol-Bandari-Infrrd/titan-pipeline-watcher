package ai.infrrd.idc.watcher.trace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import ai.infrrd.idc.watcher.config.TestProps;
import ai.infrrd.idc.watcher.trace.DocTracer.Doc;
import ai.infrrd.idc.watcher.trace.DocTracer.Step;

class DocTracerTest {

    private final DocTracer tracer = new DocTracer(null, null, null, TestProps.props());
    private final Instant now = Instant.parse("2026-10-28T10:00:00Z");

    private Doc doc(String status, String subStatus, boolean parent, Instant lastModified) {
        return new Doc("r_document-1", "r", status, subStatus, true, parent, null, "Acme", "Model", now.minus(Duration.ofDays(1)),
                lastModified, null, null, null);
    }

    private Step step(String module, Instant at, boolean failed, String error) {
        return new Step(at, module, null, 100L, failed, failed ? "5000" : null, error);
    }

    @Test
    void failedDocNamesTheFailingModule() {
        var s = tracer.summarize(doc("PROCESSING_FAILED", null, false, now),
                List.of(step("OCR", now, false, null), step("CHKB", now, true, "Missing data")), Map.of(), now);
        assertEquals("failed", s.state());
        assertEquals("Failed at CHKB: Missing data", s.verdict());
    }

    @Test
    void idleDocPastItsStageLimitIsStuck() {
        var s = tracer.summarize(doc("IN_PROGRESS", null, false, now.minus(Duration.ofHours(5))),
                List.of(step("GENIE", now.minus(Duration.ofHours(5)), false, null)), Map.of(), now);
        assertEquals("stuck", s.state());
        assertTrue(s.verdict().startsWith("Stuck after GENIE for 5 h"), s.verdict());
    }

    @Test
    void completedDocStillShowsFailedSteps() {
        // usprod 2026-10-27: a split completed although its CHKB step failed.
        var s = tracer.summarize(doc("PROCESSING_COMPLETED", null, false, now),
                List.of(step("CHKB", now, true, "Missing data"), step("FieldWrapperResponseHandler", now, false, null)), Map.of(), now);
        assertEquals("Completed · but these steps failed: CHKB", s.verdict());
    }

    @Test
    void reviewIsNotStuck() {
        var s = tracer.summarize(doc("IN_PROGRESS", "To be reviewed", false, now.minus(Duration.ofDays(3))), List.of(), Map.of(), now);
        assertEquals("review", s.state());
    }

    @Test
    void parentSummarisesChildren() {
        var s = tracer.summarize(doc("IN_PROGRESS", null, true, now), List.of(),
                Map.of("PROCESSING_COMPLETED", 3L, "IN_PROGRESS", 1L), now);
        assertEquals("parent", s.state());
        assertTrue(s.verdict().contains("4 children, 1 not completed"), s.verdict());
    }

    private Step page(String module, int page, Instant at, long ms, boolean failed) {
        return new Step(at, module, "page-" + page, ms, failed, failed ? "5000" : null, failed ? "bad page" : null);
    }

    @Test
    void perPageStepsFoldIntoOneRowEach() {
        // usprod 2026-10-30: a 104-page doc listed ConvertPdfToImage and ImageUtils once per page, interleaved.
        var t0 = now.minus(Duration.ofMinutes(5));
        var rows = new java.util.ArrayList<Step>();
        rows.add(new Step(t0, "PageSplitterHandler", null, 6500L, false, null, null));
        for (int p = 1; p <= 104; p++) {
            rows.add(page("ConvertPdfToImageHandler", p, t0.plusSeconds(p / 10), 9800 + p * 87, false));
            rows.add(page("ImageUtilsHandler", p, t0.plusSeconds(p / 10 + 1), 4800, p == 7));
        }
        var stages = DocTracer.group(rows);
        assertEquals(List.of("PageSplitterHandler", "ConvertPdfToImageHandler", "ImageUtilsHandler"),
                stages.stream().map(DocTracer.Stage::module).toList());
        var convert = stages.get(1);
        assertEquals(104, convert.pages());
        assertEquals("page-104", convert.slowestPage());
        var image = stages.get(2);
        assertEquals(1, image.failed());
        assertEquals("page-7", image.failures().get(0).page());
    }

    @Test
    void aStepRunAgainLaterIsItsOwnRow() {
        var stages = DocTracer.group(List.of(step("GENIE", now.minus(Duration.ofHours(2)), true, "timeout"),
                step("OCR", now.minus(Duration.ofHours(1)), false, null), step("GENIE", now, false, null)));
        assertEquals(List.of("GENIE", "OCR", "GENIE"), stages.stream().map(DocTracer.Stage::module).toList());
    }

    @Test
    void rejectsIdsThatAreNotIds() {
        assertTrue(DocTracer.VALID_ID.matcher("9f2406ac-0da7-4a1c-b4ff-ee1667d04e74_document-1_split-6").matches());
        assertTrue(!DocTracer.VALID_ID.matcher("{\"$ne\": null}").matches());
        assertTrue(!DocTracer.VALID_ID.matcher("abc").matches());
    }
}
