package ai.infrrd.idc.watcher.api;

import java.time.Instant;
import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import ai.infrrd.idc.watcher.env.NtpRates;

/** The NTP page's data: each configured client's daily rate for the last 30 days (from memory). */
@RestController
public class NtpController {

    public record Ntp(Instant generatedAt, List<NtpRates.ClientRates> clients) {
    }

    private final NtpRates rates;

    public NtpController(NtpRates rates) {
        this.rates = rates;
    }

    @GetMapping("/api/ntp")
    public Ntp ntp() {
        return new Ntp(Instant.now(), rates.all());
    }
}
