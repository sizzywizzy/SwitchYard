package io.github.sizzywizzy.switchyard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

/** Parsing and, more importantly, refusing: every bad config must fail with a message that names the problem. */
class ConfigTest {

    private static final String MINIMAL = """
            pools:
              - name: default
                backends:
                  - { name: b1, port: 9001 }
            """;

    @Test
    void minimalConfigGetsSensibleDefaults() {
        Config config = Config.parse(MINIMAL);

        assertEquals(8080, config.listenPort());
        assertTrue(config.virtualThreads());
        assertEquals("round_robin", config.pools().get(0).algorithm());
        assertEquals("localhost", config.pools().get(0).backends().get(0).host());
        assertEquals(1, config.pools().get(0).backends().get(0).weight());
        assertEquals(new Config.RouteConfig("/", "default"), config.routes().get(0));
        assertEquals(3, config.health().failureThreshold());
    }

    @Test
    void theCommittedConfigFilesAreValid() throws IOException {
        assertEquals(3, Config.load(Path.of("config/switchyard.yaml")).pools().get(0).backends().size());
        assertEquals(3, Config.load(Path.of("config/docker/switchyard.yaml")).pools().get(0).backends().size());
    }

    @Test
    void brokenYamlIsRejected() {
        assertRejected("pools: [ {name: x", "not valid YAML");
    }

    @Test
    void unknownAlgorithmIsRejectedByName() {
        assertRejected(MINIMAL.replace("name: default", "name: default\n    algorithm: fastest"),
                "unknown algorithm 'fastest'");
    }

    @Test
    void poolWithoutBackendsIsRejected() {
        assertRejected("pools:\n  - name: empty\n", "pool 'empty' has no backends");
    }

    @Test
    void routeToAMissingPoolIsRejected() {
        assertRejected(MINIMAL + "routes:\n  - { prefix: /api, pool: nope }\n", "unknown pool 'nope'");
    }

    @Test
    void badPortAndBadTypesAreRejected() {
        assertRejected(MINIMAL.replace("port: 9001", "port: 99999"), "port must be 1-65535");
        assertRejected(MINIMAL.replace("port: 9001", "port: abc"), "'port' must be a whole number");
        assertRejected("listen: 8080\n", "no pools defined");
    }

    private static void assertRejected(String yaml, String expectedInMessage) {
        Config.ConfigException e = assertThrows(Config.ConfigException.class, () -> Config.parse(yaml));
        assertTrue(e.getMessage().contains(expectedInMessage), e.getMessage());
    }
}
