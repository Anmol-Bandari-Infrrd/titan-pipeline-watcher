package ai.infrrd.idc.watcher.api;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import ai.infrrd.idc.watcher.trace.DocTracer;

/** DocTrace for the dashboard: GET /api/trace?env=usprod&id=<documentId or requestId>. */
@RestController
public class TraceController {

    private final DocTracer tracer;

    public TraceController(DocTracer tracer) {
        this.tracer = tracer;
    }

    @GetMapping("/api/trace")
    public DocTracer.Trace trace(@RequestParam String env, @RequestParam String id) {
        return tracer.trace(env, id);
    }
}
