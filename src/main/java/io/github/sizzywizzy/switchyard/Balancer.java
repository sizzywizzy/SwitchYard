package io.github.sizzywizzy.switchyard;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The one decision this project exists for: given the backends that may take
 * traffic right now, choose exactly one.
 *
 * Implementations are called from every request thread at once and must be
 * thread-safe. They never see an unhealthy backend — filtering is done before
 * the call — and they never see an empty list.
 */
interface Balancer {

    /** @param candidates the backends available right now; never empty */
    Upstream pick(List<Upstream> candidates);

    /** The names accepted in {@code algorithm:} in the config. */
    List<String> NAMES = List.of("round_robin", "weighted_round_robin", "least_connections", "p2c");

    static Balancer of(String name) {
        return switch (name) {
            case "round_robin" -> new RoundRobin();
            case "weighted_round_robin" -> new WeightedRoundRobin();
            case "least_connections" -> new LeastConnections();
            case "p2c" -> new PowerOfTwoChoices();
            default -> throw new IllegalArgumentException("unknown algorithm: " + name);
        };
    }

    /**
     * Each backend in turn. Fair when every backend is equally fast and every
     * request costs the same; blind to everything else — a backend that is ten
     * times slower still gets its full third.
     */
    final class RoundRobin implements Balancer {
        private final AtomicInteger next = new AtomicInteger();

        @Override
        public Upstream pick(List<Upstream> candidates) {
            // getAndIncrement is one atomic step, so two threads never get the same
            // number. floorMod, not %, because the counter wraps negative after 2^31.
            return candidates.get(Math.floorMod(next.getAndIncrement(), candidates.size()));
        }
    }

    /**
     * Smooth weighted round robin, the algorithm nginx uses. Weights 5,1,1 give
     * the order a a b a c a a — not a a a a a b c — so the heavy backend is never
     * hit with its whole share in one burst.
     *
     * Each pick: every candidate's running score rises by its weight; the highest
     * score wins and is pushed down by the total of all weights.
     */
    final class WeightedRoundRobin implements Balancer {
        private final Map<Upstream, Integer> current = new HashMap<>();
        private final ReentrantLock lock = new ReentrantLock();   // the scores must change as one step

        @Override
        public Upstream pick(List<Upstream> candidates) {
            lock.lock();
            try {
                int total = 0;
                Upstream best = null;
                int bestScore = Integer.MIN_VALUE;
                for (Upstream u : candidates) {
                    int score = current.merge(u, u.weight, Integer::sum);
                    total += u.weight;
                    if (score > bestScore) {
                        bestScore = score;
                        best = u;
                    }
                }
                current.merge(best, -total, Integer::sum);
                return best;
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * The backend with the fewest requests in flight. Adapts to slow backends
     * by itself — a slow one holds its requests longer, so its count stays high
     * and it is chosen less. Costs a scan of every candidate on every request.
     */
    final class LeastConnections implements Balancer {
        @Override
        public Upstream pick(List<Upstream> candidates) {
            ThreadLocalRandom random = ThreadLocalRandom.current();
            Upstream best = null;
            int bestLoad = Integer.MAX_VALUE;
            int ties = 0;
            for (Upstream u : candidates) {
                int load = u.inFlight();
                if (load < bestLoad) {
                    bestLoad = load;
                    best = u;
                    ties = 1;
                } else if (load == bestLoad && random.nextInt(++ties) == 0) {
                    // Ties are broken uniformly at random: the k-th backend seen at the
                    // lowest load replaces the current choice with probability 1/k, which
                    // leaves each of them equally likely. "First one wins" sends all the
                    // traffic to one backend at low load, when everything is a tie; and
                    // "scan from a rotating start" gives whoever sits after a busy
                    // backend a double share. Both were tried; the second was measured.
                    best = u;
                }
            }
            return best;
        }
    }

    /**
     * Power of two choices: pick two backends at random, send to the less loaded.
     *
     * Why not just take the global minimum? Because many request threads read
     * the same counts at the same moment, all see the same "least loaded"
     * backend, and all pile onto it — the herd. Two random samples break the
     * herd (different threads look at different pairs) while still steering
     * away from loaded backends. Mitzenmacher's result: with n backends, purely
     * random placement gives a worst-case queue of about log n / log log n;
     * the best of two random choices gives about log log n. Exponentially
     * better for one extra read, and O(1) instead of O(n) per pick.
     */
    final class PowerOfTwoChoices implements Balancer {
        @Override
        public Upstream pick(List<Upstream> candidates) {
            int n = candidates.size();
            if (n == 1) {
                return candidates.get(0);
            }
            ThreadLocalRandom random = ThreadLocalRandom.current();   // per-thread: no contention
            int i = random.nextInt(n);
            int j = random.nextInt(n - 1);
            if (j >= i) {
                j++;                                    // shift past i so the two are always different
            }
            Upstream a = candidates.get(i);
            Upstream b = candidates.get(j);
            return a.inFlight() <= b.inFlight() ? a : b;
        }
    }
}
