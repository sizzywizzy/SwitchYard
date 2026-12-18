package io.github.sizzywizzy.switchyard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

/** The algorithms alone: no sockets, no threads, just lists of backends and the choices made. */
class BalancerTest {

    private final Upstream a = new Upstream("a", "h", 1, 5);
    private final Upstream b = new Upstream("b", "h", 2, 1);
    private final Upstream c = new Upstream("c", "h", 3, 1);
    private final List<Upstream> all = List.of(a, b, c);

    @Test
    void roundRobinCycles() {
        Balancer rr = Balancer.of("round_robin");

        assertEquals(List.of("a", "b", "c", "a", "b", "c"), names(rr, 6));
    }

    @Test
    void weightedRoundRobinHonoursWeightsAndSpreadsTheHeavyBackend() {
        Balancer wrr = Balancer.of("weighted_round_robin");

        List<String> order = names(wrr, 7);             // one full cycle: 5 + 1 + 1

        assertEquals(List.of("a", "a", "b", "a", "c", "a", "a"), order);   // smooth, not a a a a a b c
    }

    @Test
    void leastConnectionsPicksTheIdleBackend() {
        Balancer lc = Balancer.of("least_connections");
        a.begin();
        a.begin();
        b.begin();

        assertSame(c, lc.pick(all));
    }

    @Test
    void leastConnectionsSpreadsTiesEvenlyEvenNextToABusyBackend() {
        Balancer lc = Balancer.of("least_connections");
        c.begin();                                      // c is busy; a and b tie at zero

        Map<String, Integer> counts = new HashMap<>();
        for (int i = 0; i < 10_000; i++) {
            counts.merge(lc.pick(List.of(c, a, b)).name, 1, Integer::sum);
        }

        assertNull(counts.get("c"));
        assertTrue(Math.abs(counts.get("a") - counts.get("b")) < 600, counts.toString());
    }

    @Test
    void powerOfTwoChoicesNeverPicksTheBusiestOfThree() {
        Balancer p2c = Balancer.of("p2c");
        for (int i = 0; i < 10; i++) {
            a.begin();                                  // a is clearly the most loaded
        }

        // Any pair that includes a loses a; a pair without a cannot pick a.
        for (int i = 0; i < 1000; i++) {
            assertNotEquals(a, p2c.pick(all));
        }
    }

    @Test
    void powerOfTwoChoicesWithOneCandidateReturnsIt() {
        assertSame(b, Balancer.of("p2c").pick(List.of(b)));
    }

    // ---- Pool.pick: availability, exclusion, slow start ----

    @Test
    void poolSkipsUnavailableAndAlreadyTriedBackends() {
        Routing.Pool pool = new Routing.Pool("p", "round_robin", all, Balancer.of("round_robin"));
        b.probeResult(false, 1);                        // probe says b is down

        Upstream first = pool.pick(Set.of(), 2, 0);
        Upstream second = pool.pick(Set.of(first), 2, 0);

        assertNotEquals(b, first);
        assertNotEquals(b, second);
        assertNotEquals(first, second);
        assertNull(pool.pick(Set.of(a, c), 2, 0));      // nothing left
    }

    @Test
    void recoveredBackendGetsAboutATenthOfItsShareAtTheStartOfSlowStart() {
        Routing.Pool pool = new Routing.Pool("p", "round_robin", all, Balancer.of("round_robin"));
        c.probeResult(false, 1);
        c.probeResult(true, 1000);                      // back at t=1000: slow start begins

        Map<String, Integer> counts = new HashMap<>();
        for (int i = 0; i < 30_000; i++) {
            counts.merge(pool.pick(Set.of(), 1000, 30_000).name, 1, Integer::sum);
        }

        // Fair share would be 10,000. At 10% it should be near 1,000.
        assertTrue(counts.get("c") > 600 && counts.get("c") < 1500, counts.toString());
    }

    private List<String> names(Balancer balancer, int picks) {
        List<String> names = new ArrayList<>();
        for (int i = 0; i < picks; i++) {
            names.add(balancer.pick(all).name);
        }
        return names;
    }
}
