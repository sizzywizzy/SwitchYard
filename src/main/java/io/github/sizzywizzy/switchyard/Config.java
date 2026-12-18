package io.github.sizzywizzy.switchyard;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * Everything read from {@code switchyard.yaml}, validated, as immutable records.
 *
 * Immutable on purpose: a Config is built once, checked once, and then shared
 * between every request thread with no locking. A hot reload never edits a
 * Config; it builds a new one and swaps the reference (see {@link Switchyard#reload}).
 */
record Config(int listenPort, int adminPort, boolean virtualThreads, boolean accessLog,
              Timeouts timeouts, Health health, List<PoolConfig> pools, List<RouteConfig> routes) {

    /**
     * @param connectMs    how long to wait for the backend to accept the TCP connection
     * @param readMs       longest silence tolerated from a backend while waiting for bytes
     * @param clientReadMs longest silence tolerated from a client that is sending its request
     */
    record Timeouts(int connectMs, int readMs, int clientReadMs) {
    }

    /**
     * @param path             what the active probe requests
     * @param intervalMs       time between probe rounds
     * @param timeoutMs        connect and read timeout of one probe
     * @param failureThreshold consecutive failed real requests before passive ejection
     * @param ejectionMs       how long a passive ejection lasts
     * @param slowStartMs      ramp from 10% to 100% of normal share after coming back
     */
    record Health(String path, int intervalMs, int timeoutMs, int failureThreshold, int ejectionMs,
                  int slowStartMs) {
    }

    record PoolConfig(String name, String algorithm, List<BackendConfig> backends) {
    }

    record BackendConfig(String name, String host, int port, int weight) {
    }

    record RouteConfig(String prefix, String pool) {
    }

    /** A config file that parsed as YAML but does not describe a runnable balancer. */
    static final class ConfigException extends RuntimeException {
        ConfigException(String message) {
            super(message);
        }
    }

    static Config load(Path file) throws IOException {
        return parse(Files.readString(file, StandardCharsets.UTF_8));
    }

    /**
     * Parses and validates. Every problem is reported as a {@link ConfigException}
     * with a message that names the offending key — a hot reload logs that message
     * and keeps running on the old config.
     */
    static Config parse(String yaml) {
        Object loaded;
        try {
            // SafeConstructor builds only maps, lists, strings and numbers. The default
            // constructor can instantiate arbitrary Java classes named in the file.
            loaded = new Yaml(new SafeConstructor(new LoaderOptions())).load(yaml);
        } catch (RuntimeException e) {
            throw new ConfigException("not valid YAML: " + e.getMessage());
        }
        if (!(loaded instanceof Map<?, ?> root)) {
            throw new ConfigException("top level must be a mapping");
        }

        int listen = intOf(root, "listen", 8080);
        int admin = intOf(root, "admin", 8081);
        String threads = stringOf(root, "threads", "virtual");
        if (!threads.equals("virtual") && !threads.equals("platform")) {
            throw new ConfigException("threads must be 'virtual' or 'platform', not '" + threads + "'");
        }
        boolean accessLog = !(root.get("accessLog") instanceof Boolean b) || b;

        Map<?, ?> t = mapOf(root, "timeouts");
        Timeouts timeouts = new Timeouts(
                positive(t, "connectMs", 1000), positive(t, "readMs", 5000), positive(t, "clientReadMs", 30000));

        Map<?, ?> h = mapOf(root, "health");
        Health health = new Health(
                stringOf(h, "path", "/health"), positive(h, "intervalMs", 2000), positive(h, "timeoutMs", 1000),
                positive(h, "failureThreshold", 3), positive(h, "ejectionMs", 10000),
                intOf(h, "slowStartMs", 30000));

        List<PoolConfig> pools = new ArrayList<>();
        Set<String> poolNames = new HashSet<>();
        for (Object p : listOf(root, "pools")) {
            Map<?, ?> pm = asMap(p, "pools[]");
            String name = required(pm, "name", "pools[]");
            if (!poolNames.add(name)) {
                throw new ConfigException("duplicate pool name '" + name + "'");
            }
            String algorithm = stringOf(pm, "algorithm", "round_robin");
            if (!Balancer.NAMES.contains(algorithm)) {
                throw new ConfigException("pool '" + name + "': unknown algorithm '" + algorithm
                        + "', expected one of " + Balancer.NAMES);
            }
            List<BackendConfig> backends = new ArrayList<>();
            Set<String> backendNames = new HashSet<>();
            for (Object b : listOf(pm, "backends")) {
                Map<?, ?> bm = asMap(b, "pool '" + name + "' backends[]");
                String backendName = required(bm, "name", "backend in pool '" + name + "'");
                if (!backendNames.add(backendName)) {
                    throw new ConfigException("pool '" + name + "': duplicate backend '" + backendName + "'");
                }
                int port = intOf(bm, "port", -1);
                if (port < 1 || port > 65535) {
                    throw new ConfigException("backend '" + backendName + "': port must be 1-65535");
                }
                backends.add(new BackendConfig(backendName, stringOf(bm, "host", "localhost"), port,
                        positive(bm, "weight", 1)));
            }
            if (backends.isEmpty()) {
                throw new ConfigException("pool '" + name + "' has no backends");
            }
            pools.add(new PoolConfig(name, algorithm, List.copyOf(backends)));
        }
        if (pools.isEmpty()) {
            throw new ConfigException("no pools defined");
        }

        List<RouteConfig> routes = new ArrayList<>();
        for (Object r : listOf(root, "routes")) {
            Map<?, ?> rm = asMap(r, "routes[]");
            String prefix = required(rm, "prefix", "routes[]");
            String pool = required(rm, "pool", "routes[]");
            if (!prefix.startsWith("/")) {
                throw new ConfigException("route prefix '" + prefix + "' must start with /");
            }
            if (!poolNames.contains(pool)) {
                throw new ConfigException("route '" + prefix + "' points at unknown pool '" + pool + "'");
            }
            routes.add(new RouteConfig(prefix, pool));
        }
        if (routes.isEmpty()) {
            routes.add(new RouteConfig("/", pools.get(0).name()));   // no routes: everything to the first pool
        }

        return new Config(listen, admin, threads.equals("virtual"), accessLog, timeouts, health,
                List.copyOf(pools), List.copyOf(routes));
    }

    // ---- small typed getters; each failure names the key ----

    private static int intOf(Map<?, ?> map, String key, int fallback) {
        Object v = map.get(key);
        if (v == null) {
            return fallback;
        }
        if (v instanceof Integer i) {
            return i;
        }
        throw new ConfigException("'" + key + "' must be a whole number, not '" + v + "'");
    }

    private static int positive(Map<?, ?> map, String key, int fallback) {
        int v = intOf(map, key, fallback);
        if (v <= 0) {
            throw new ConfigException("'" + key + "' must be greater than 0");
        }
        return v;
    }

    private static String stringOf(Map<?, ?> map, String key, String fallback) {
        Object v = map.get(key);
        return v == null ? fallback : v.toString();
    }

    private static String required(Map<?, ?> map, String key, String where) {
        Object v = map.get(key);
        if (v == null || v.toString().isBlank()) {
            throw new ConfigException(where + ": missing '" + key + "'");
        }
        return v.toString();
    }

    private static Map<?, ?> mapOf(Map<?, ?> map, String key) {
        Object v = map.get(key);
        if (v == null) {
            return Map.of();
        }
        return asMap(v, key);
    }

    private static Map<?, ?> asMap(Object v, String where) {
        if (v instanceof Map<?, ?> m) {
            return m;
        }
        throw new ConfigException("'" + where + "' must be a mapping");
    }

    private static List<?> listOf(Map<?, ?> map, String key) {
        Object v = map.get(key);
        if (v == null) {
            return List.of();
        }
        if (v instanceof List<?> l) {
            return l;
        }
        throw new ConfigException("'" + key + "' must be a list");
    }
}
