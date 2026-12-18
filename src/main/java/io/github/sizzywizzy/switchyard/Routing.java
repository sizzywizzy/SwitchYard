package io.github.sizzywizzy.switchyard;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * An immutable snapshot of "where can traffic go": the routes, the pools behind
 * them, and each pool's balancer.
 *
 * A request reads the current snapshot once and uses it to the end. A reload
 * builds a complete new snapshot off to the side and swaps one reference. So a
 * request can never observe a half-updated backend list, and no reader ever
 * takes a lock.
 */
record Routing(List<Route> routes, List<Pool> pools) {

    record Route(String prefix, Pool pool) {
    }

    /** A named group of interchangeable backends and the algorithm that chooses between them. */
    record Pool(String name, String algorithm, List<Upstream> upstreams, Balancer balancer) {

        /**
         * Chooses a backend for one attempt.
         *
         * @param tried backends already attempted for this request; never chosen again
         * @return the backend, or {@code null} if none is available
         */
        Upstream pick(Set<Upstream> tried, long now, int slowStartMs) {
            List<Upstream> available = new ArrayList<>(upstreams.size());
            List<Upstream> candidates = new ArrayList<>(upstreams.size());
            for (Upstream u : upstreams) {
                if (!u.available(now) || tried.contains(u)) {
                    continue;
                }
                available.add(u);
                // Slow start, applied the same way under every algorithm: a backend that
                // is ramping is shown to the balancer only with probability ramp() (0.1
                // rising to 1.0). At 10% it is a candidate for one request in ten, so it
                // takes a tenth of the share the algorithm would otherwise give it.
                double ramp = u.ramp(now, slowStartMs);
                if (ramp >= 1.0 || ThreadLocalRandom.current().nextDouble() < ramp) {
                    candidates.add(u);
                }
            }
            if (available.isEmpty()) {
                return null;
            }
            // If the dice hid every backend (all of them are ramping), ignore the dice:
            // slow start may reduce a backend's share, never refuse a request.
            return balancer.pick(candidates.isEmpty() ? available : candidates);
        }
    }

    /** The pool for a request path: the longest matching prefix wins. {@code null} if nothing matches. */
    Pool match(String path) {
        for (Route route : routes) {                    // sorted longest prefix first in build()
            if (path.startsWith(route.prefix())) {
                return route.pool();
            }
        }
        return null;
    }

    List<Upstream> allUpstreams() {
        List<Upstream> all = new ArrayList<>();
        for (Pool pool : pools) {
            all.addAll(pool.upstreams());
        }
        return all;
    }

    /**
     * Builds the snapshot for {@code config}.
     *
     * @param previous the snapshot being replaced, or {@code null} at startup. A
     *                 backend that is unchanged (same pool, name, address and weight)
     *                 keeps its existing {@link Upstream} object, and with it its
     *                 in-flight count and health state — a reload that only changes
     *                 the algorithm must not make an ejected backend look healthy.
     */
    static Routing build(Config config, Routing previous) {
        Map<String, Upstream> existing = new HashMap<>();
        Map<String, Pool> previousPools = new HashMap<>();
        if (previous != null) {
            for (Pool pool : previous.pools()) {
                previousPools.put(pool.name(), pool);
                for (Upstream u : pool.upstreams()) {
                    existing.put(key(pool.name(), u.name, u.host, u.port, u.weight), u);
                }
            }
        }

        Map<String, Pool> byName = new HashMap<>();
        List<Pool> pools = new ArrayList<>();
        for (Config.PoolConfig pc : config.pools()) {
            List<Upstream> upstreams = new ArrayList<>();
            for (Config.BackendConfig bc : pc.backends()) {
                Upstream kept = existing.get(key(pc.name(), bc.name(), bc.host(), bc.port(), bc.weight()));
                upstreams.add(kept != null ? kept : new Upstream(bc.name(), bc.host(), bc.port(), bc.weight()));
            }
            // Same algorithm and same members: keep the balancer too, so round robin
            // carries on from where it was instead of restarting at the first backend.
            Pool old = previousPools.get(pc.name());
            Balancer balancer = old != null && old.algorithm().equals(pc.algorithm())
                    && old.upstreams().equals(upstreams)
                    ? old.balancer() : Balancer.of(pc.algorithm());
            Pool pool = new Pool(pc.name(), pc.algorithm(), List.copyOf(upstreams), balancer);
            pools.add(pool);
            byName.put(pool.name(), pool);
        }

        List<Route> routes = new ArrayList<>();
        for (Config.RouteConfig rc : config.routes()) {
            routes.add(new Route(rc.prefix(), byName.get(rc.pool())));
        }
        routes.sort(Comparator.comparingInt((Route r) -> r.prefix().length()).reversed());
        return new Routing(List.copyOf(routes), List.copyOf(pools));
    }

    private static String key(String pool, String name, String host, int port, int weight) {
        return pool + "|" + name + "|" + host + "|" + port + "|" + weight;
    }
}
