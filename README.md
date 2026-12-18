# Switchyard

[![CI](https://github.com/sizzywizzy/SwitchYard/actions/workflows/ci.yml/badge.svg)](https://github.com/sizzywizzy/SwitchYard/actions/workflows/ci.yml)

A Layer 7 HTTP load balancer, written from scratch in Java 21. No Netty, no
Spring, no HTTP library on the proxy path — `ServerSocket`, virtual threads, and
a hand-written HTTP/1.1 parser.

> **Status (2026-12-19): six-week core complete.** Routing, four balancing
> algorithms, active + passive health checking with slow start, hot config
> reload, Prometheus metrics. 44 tests. Verified running as JVM processes; the
> Docker Compose stack and Grafana dashboard are written but have not been run
> yet — see [Limitations](#limitations).

## What it does

Switchyard sits between clients and pools of backend servers. For each request it:

1. accepts the TCP connection on its own virtual thread and parses the HTTP request,
2. picks a pool by longest path prefix (`/api` → one pool, `/` → another),
3. asks the pool's balancer for one healthy backend,
4. forwards the request, with connect and read timeouts,
5. on a failure that is safe to retry, tries a different backend,
6. relays the response, then records duration, status and the backend's health.

*Layer 7* means it reads the HTTP itself — method, path, headers, status code —
rather than shovelling bytes. That is what lets it route by path, retry a `GET`
but not a `POST`, eject a backend for returning `500`s, and answer `502` / `503` /
`504` with the right meaning.

## Architecture

```
                         ┌──────────────── Switchyard ────────────────┐
client ──TCP──▶ Listener ─▶ Router ─▶ Balancer ─▶ Proxy ──TCP──▶ backend-1
                (accept,    (path     (pick one    (forward,          backend-2
                 parse)      prefix    healthy      timeouts,         backend-3
                             → pool)   backend)     retry)
                         │                 ▲                          │
                         │        health state per backend            │
                         │     ▲                        ▲             │
                         │  HealthChecker          passive tracker    │
                         │  (GET /health / 2 s)    (real failures)    │
                         │                                            │
                         │  Config watcher ─▶ atomic snapshot swap    │
                         │  Metrics ─▶ :8081/metrics ─▶ Prometheus ─▶ Grafana
                         └────────────────────────────────────────────┘
```

| Piece | File | In one line |
|---|---|---|
| Listener + proxy | [`Switchyard.java`](src/main/java/io/github/sizzywizzy/switchyard/Switchyard.java) | Accept loop, one virtual thread per connection, forward / retry / relay |
| HTTP parsing | [`Http.java`](src/main/java/io/github/sizzywizzy/switchyard/Http.java) | Reads a head byte by byte up to `\r\n\r\n`; nothing more than the proxy needs |
| Routing snapshot | [`Routing.java`](src/main/java/io/github/sizzywizzy/switchyard/Routing.java) | Immutable routes → pools → backends; replaced whole on reload |
| Algorithms | [`Balancer.java`](src/main/java/io/github/sizzywizzy/switchyard/Balancer.java) | Round robin, smooth weighted round robin, least connections, power of two choices |
| Backend state | [`Upstream.java`](src/main/java/io/github/sizzywizzy/switchyard/Upstream.java) | In-flight count, probe result, ejection timer, slow-start ramp |
| Health | [`HealthChecker.java`](src/main/java/io/github/sizzywizzy/switchyard/HealthChecker.java) | Active probes on a schedule |
| Config | [`Config.java`](src/main/java/io/github/sizzywizzy/switchyard/Config.java) | YAML → validated immutable records |
| Metrics / logs | [`Metrics.java`](src/main/java/io/github/sizzywizzy/switchyard/Metrics.java), [`Log.java`](src/main/java/io/github/sizzywizzy/switchyard/Log.java) | Micrometer → Prometheus text; one JSON line per request |
| Test tools | [`Backend.java`](src/main/java/io/github/sizzywizzy/switchyard/Backend.java), [`LoadGen.java`](src/main/java/io/github/sizzywizzy/switchyard/LoadGen.java) | A backend that can be made slow, failing or unhealthy; an open-loop load generator |

The reasoning behind each choice is in [`docs/design.md`](docs/design.md).

## Quickstart

Needs JDK 21 or newer. Maven is not required — the wrapper downloads it.

```sh
./mvnw verify                                    # compile, run the 44 tests, build the jar

JAR=target/switchyard-0.1.0-SNAPSHOT.jar
BACKEND=io.github.sizzywizzy.switchyard.Backend
java -cp $JAR $BACKEND 9001 backend-1 &          # three test backends
java -cp $JAR $BACKEND 9002 backend-2 &
java -cp $JAR $BACKEND 9003 backend-3 &
java -jar $JAR config/switchyard.yaml &          # the balancer, on :8080

curl localhost:8080/                             # hello from backend-1
curl localhost:8080/                             # hello from backend-2
curl localhost:8081/status                       # live pool state, JSON
curl localhost:8081/metrics                      # Prometheus metrics
```

Things to try:

```sh
# Kill a backend. Requests keep succeeding; the log shows backend_ejected, then backend_down.
# Restart it and watch its share ramp from 10% over 30 s.

# Change `algorithm:` in config/switchyard.yaml and save. Live within a second, no restart.

curl "localhost:8080/?delay=6000"                # slower than readMs → 504 Gateway Timeout
curl "localhost:9002/control?health=down"        # backend-2's /health now fails → probe removes it

# Fixed-rate load, latency measured from the intended send time:
java -cp $JAR io.github.sizzywizzy.switchyard.LoadGen http://localhost:8080/ rate=200 duration=20
```

With Docker (balancer, three backends, Prometheus, Grafana):

```sh
docker compose up --build        # then http://localhost:8080 and Grafana on http://localhost:3000
```

The Compose stack is written and passes `docker compose config`, but has not been
run end to end yet.

## Configuration

[`config/switchyard.yaml`](config/switchyard.yaml), commented line by line.
Pools, backends, weights, algorithm, timeouts and health settings reload live;
an invalid file is rejected with a log line and the running config stays.

## What has been observed

All on one laptop, as JVM processes over loopback. Details and caveats in
[`NOTES.md`](NOTES.md) and [`BENCHMARKS.md`](BENCHMARKS.md).

- A backend killed under 200 req/s: **0 of 4,800 requests failed**; ejected 160 ms after the kill.
- A `GET` in flight on a backend that dies is retried elsewhere; a `POST` is not, and gets `502`.
- One backend made 150 ms slower: round robin still gives it a third of the traffic; power of two
  choices gave it 117 of 4,500 requests.
- 5,000 connections held open on 39 JVM threads (virtual) versus 5,023 (platform).
- Config changed and a broken config saved, under load: no failed requests.

## Benchmarks

There is no benchmark here that meets the project's own rules yet — those need a
load generator on a second machine. [`BENCHMARKS.md`](BENCHMARKS.md) has the
rules, and a clearly separated section of same-machine observations that should
not be read as performance figures.

## Design decisions

Eleven decision records — what was chosen, what was rejected and why, and what
would change at 100× scale: [`docs/design.md`](docs/design.md).

## Failure modes

What breaks, how it is detected, what a client sees meanwhile, and which of those
have actually been induced: [`FAILURE_MODES.md`](FAILURE_MODES.md).

## Limitations

Kept honest and current.

- **One connection per request, on both sides.** No keep-alive, no connection
  pool. Every request pays a TCP handshake to the backend. This is the biggest
  gap between this and a production proxy (ADR-0010).
- **HTTP/1.1 only**, request bodies by `Content-Length` only. Chunked request
  bodies get `501`. Request bodies are buffered in memory (10 MB cap).
- **No retry budget, no circuit breaker, no rate limiting, no caching.** Retries
  are capped at three attempts per request and nothing else.
- **No cap on ejections.** If the proxy itself runs out of local ports, it blames
  the backends and ejects all of them. Observed; documented; not fixed.
- **Single balancer instance** — no HA for the balancer itself.
- **No TLS.** Meant to sit behind something that terminates it.
- **The admin port has no authentication.** Keep it off the public network.
- **Not yet run:** the Docker Compose stack, the Grafana dashboard, a two-machine
  benchmark, a pinning trace on JDK 21.
