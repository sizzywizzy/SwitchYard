package io.github.sizzywizzy.switchyard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The health state machine of one backend, with time passed in by hand so
 * every transition can be checked at an exact millisecond.
 */
class UpstreamTest {

    private final Config.Health health = new Config.Health("/health", 2000, 1000, 3, 10_000, 30_000);
    private final Upstream u = new Upstream("b", "localhost", 9001, 1);

    @Test
    void threeConsecutiveFailuresEject() {
        assertFalse(u.recordFailure(100, health));
        assertFalse(u.recordFailure(100, health));
        assertTrue(u.available(100));

        assertTrue(u.recordFailure(100, health));       // the third one tips it

        assertFalse(u.available(100));
        assertFalse(u.available(10_099));
        assertTrue(u.available(10_100));                // ejection lasts exactly ejectionMs
    }

    @Test
    void aSuccessInBetweenResetsTheCount() {
        u.recordFailure(100, health);
        u.recordFailure(100, health);
        u.recordSuccess();

        assertFalse(u.recordFailure(100, health));
        assertTrue(u.available(100));
    }

    @Test
    void ejectionEndsInSlowStart() {
        for (int i = 0; i < 3; i++) {
            u.recordFailure(0, health);
        }

        assertEquals(0.1, u.ramp(10_000, 30_000), 1e-9);    // the moment it returns: 10%
        assertEquals(0.55, u.ramp(25_000, 30_000), 1e-9);   // halfway through the ramp
        assertEquals(1.0, u.ramp(40_000, 30_000), 1e-9);    // ramp over
    }

    @Test
    void probeFailureTakesItOutAndProbeSuccessBringsItBackRamping() {
        assertEquals(0, u.probeResult(true, 1));        // healthy and still healthy: no change
        assertEquals(-1, u.probeResult(false, 2));
        assertFalse(u.available(3));
        assertEquals(0, u.probeResult(false, 4));       // still down: no second event

        assertEquals(1, u.probeResult(true, 5000));

        assertTrue(u.available(5000));
        assertEquals(0.1, u.ramp(5000, 30_000), 1e-9);
    }

    @Test
    void aHealthyProbeDoesNotCancelAPassiveEjection() {
        for (int i = 0; i < 3; i++) {
            u.recordFailure(100, health);
        }

        u.probeResult(true, 200);                       // /health says fine; real traffic said otherwise

        assertFalse(u.available(200));
    }

    @Test
    void aBackendThatNeverFailedIsAtFullShare() {
        assertEquals(1.0, u.ramp(123, 30_000), 1e-9);
    }
}
