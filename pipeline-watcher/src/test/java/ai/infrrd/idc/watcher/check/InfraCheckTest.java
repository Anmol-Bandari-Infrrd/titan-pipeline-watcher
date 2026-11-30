package ai.infrrd.idc.watcher.check;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import ai.infrrd.idc.watcher.env.GrafanaClient.Sample;

class InfraCheckTest {

    private static Sample uri(String uri, double n) {
        return new Sample(Map.of("uri", uri), n);
    }

    @Test
    void uiLoginSpikeNamesTheEndpointAndPointsAtSso() {
        // swbcprod 2026-11-16: 139 rejected vs 0 last week, mostly the UI's SAML user-details call.
        var f = InfraCheck.authSpike(List.of(uri("/user-models/v2/{userModelId}/documents", 17), uri("/saml/user-details", 110),
                uri("/metabase-proxy/**", 21)), 0);
        assertEquals(148, f.count());
        assertEquals("401/403 spike", f.title());
        assertTrue(f.detail().contains("top: /saml/user-details 110, /metabase-proxy/** 21"));
        assertTrue(f.firstStep().contains("single sign-on"));
    }

    @Test
    void apiSpikePointsAtTheClientKey() {
        var f = InfraCheck.authSpike(List.of(uri("/user-models/v2/{userModelId}/documents", 80)), 5);
        assertTrue(f.firstStep().contains("API key"));
    }

    @Test
    void smallOrUsualVolumesAreIgnored() {
        assertNull(InfraCheck.authSpike(List.of(uri("/saml/user-details", 40)), 0));
        assertNull(InfraCheck.authSpike(List.of(uri("/user-models/v2/{userModelId}/documents", 90)), 40));
        assertNull(InfraCheck.authSpike(List.of(), 0));
    }
}
