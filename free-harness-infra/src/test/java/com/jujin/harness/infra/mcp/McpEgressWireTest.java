package com.jujin.harness.infra.mcp;

import com.jujin.harness.infra.web.EgressPolicy;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** D2d-1 wiring: McpToolsService must pass the configured EgressPolicy into providers. */
class McpEgressWireTest {

    @Test
    void loadPassesEgressPolicyToRemoteMcpProvider() {
        var svc = new McpToolsService(true, "",
            "[{\"name\":\"remote\",\"type\":\"streamable\",\"url\":\"https://blocked.example/mcp\"}]",
            200, new EgressPolicy(EgressPolicy.Mode.ALLOWLIST, List.of("allowed.example")));
        try {
            var providers = svc.load();
            assertEquals(1, providers.size());
            var ex = assertThrows(IllegalArgumentException.class,
                providers.get(0)::checkRemoteEgress);
            assertTrue(ex.getMessage().contains("出口策略"), ex.getMessage());
        } finally {
            svc.close();
        }
    }
}
