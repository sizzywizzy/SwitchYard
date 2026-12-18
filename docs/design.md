# Design

Architecture overview first, then the decision records. Decisions are numbered,
dated, and never deleted — a reversed decision gets a *new* record that
supersedes the old one, so the reasoning trail stays intact.

## Architecture overview

A request enters at the top and leaves at the bottom. Each stage is a filter that
can be switched on or off in config — the same shape Envoy and nginx use.

| # | Stage | Job | Without it |
|---|---|---|---|
| 01 | Listener | Accept the TCP connection, parse bytes into an HTTP request | Nothing works. This is the front door |
| 02 | Router | Read path + `Host`, choose a pool | Layer 4 only — far less interesting to discuss |
| 03 | Rate limit | Token bucket per key / IP / route. `429` with an accurate `Retry-After` | One script takes down every backend at once |
| 04 | Cache | Already have this answer in memory? | Identical work done thousands of times for nothing |
| 05 | Balancer | Given healthy backends and what's known about load and recent latency, pick exactly one | There is no project |
| 06 | Circuit breaker | Closed / open / half-open — is this backend allowed traffic right now? | Keep feeding a server already known to be broken |
| 07 | Proxy | Forward over a pooled keep-alive connection. Handle the timeout. Retry only within budget | Fresh TCP connection per request; latency doubles |
| 08 | Response path | Record duration, update the backend's health score, maybe cache, stream back | Stage 05 chooses blind |

Side modules: `health-checker` (active probes on a schedule + passive tracking of
real failures), `config-manager` (watches the YAML, swaps pool definitions live
without dropping connections), `metrics` (`/metrics` for Prometheus), `admin-api`
(inspect pool state, drain a backend before deploying to it, force a circuit open).

The six-week core is stages 01, 02, 05, 07, 08 plus the health checker and
metrics. Stages 03, 04 and 06 are extensions (E4, E5 / E1, E2).

### As built (2026-12-19)

What the table above describes is the target shape. What exists:

| Stage | Class | What it does today | What it does not |
|---|---|---|---|
| 01 Listener | `Switchyard.acceptLoop` / `handle`, `Http` | Accepts, one virtual thread per connection, parses the head byte by byte, reads a `Content-Length` body. `400` / `413` / `431` / `501` for input it will not forward | Chunked request bodies (`501`); client keep-alive |
| 02 Router | `Routing.match` | Longest path-prefix → pool. `404` when nothing matches | `Host`-based routing |
| 05 Balancer | `Balancer` + `Routing.Pool.pick` | Round robin, smooth weighted round robin, least connections, power of two choices; slow-start filter in front of all four | EWMA / latency-aware picking |
| 07 Proxy | `Switchyard.proxy` / `forward` | Fresh connection per attempt, connect + read timeouts, up to 3 attempts under the ADR-0007 rule, `502` / `503` / `504` | Connection pooling (ADR-0010); retry budget |
| 08 Response path | `Switchyard.finish`, `Metrics`, `Log` | Duration histogram, counters by status class, passive health update, one JSON log line | Caching |
| side | `HealthChecker` | `GET /health` per backend every 2 s on its own virtual thread | |
| side | `Main.watch` + `Switchyard.reload` | Polls the YAML, validates, swaps one reference | Admin API to drain a backend by hand |
| side | admin port | `/metrics` (Prometheus text), `/status` (JSON) | Authentication — bind it privately |

Stages 03, 04 and 06 do not exist. The README's architecture line shows only
what is built.

## Decision records

### How to write one

Each record answers four questions, briefly:

1. **Context** — what situation forced a choice?
2. **Decision** — what was chosen?
3. **Alternatives rejected** — and *why*, specifically.
4. **Consequences** — what this makes easier, what it makes harder, and what
   would change at 100× scale.

Write it when the decision is made, not weeks later. "I chose X because I didn't
know Y existed yet" is honest and useful. A reconstructed record that pretends
otherwise is neither.

### Index

| # | Date | Decision | Status |
|---|---|---|---|
| 0001 | 2026-09-20 | Java 21 with virtual threads for the core; Netty deferred to an extension | accepted |
| 0002 | 2026-09-20 | Maven, via the committed wrapper | accepted |
| 0003 | 2026-09-20 | Docker Compose, not Kubernetes | accepted |
| 0004 | 2026-12-19 | One `Balancer` interface, four algorithms, hot reload by snapshot swap | accepted |
| 0005 | 2026-12-19 | Health checking: active probe + passive ejection + slow start | accepted |
| 0006 | 2026-12-19 | Backend list concurrency: `AtomicReference` swap of an immutable snapshot | accepted |
| 0007 | 2026-12-19 | Retry policy, minimal version: connect failures always, safe methods on reset, timeouts never | accepted (budget still E2) |
| 0008 | — | Rate limiter: fail open vs fail closed when Redis is unreachable | pending (E4) |
| 0009 | 2026-11-06 | Hosting deferred to week 6; Oracle Cloud no longer the plan | accepted — outcome 2026-12-19: no hosting |
| 0010 | 2026-12-19 | One connection per request on both legs; no keep-alive in the core | accepted |
| 0011 | 2026-12-19 | Config: YAML via SnakeYAML, validated into immutable records, reloaded by polling | accepted |

---

### ADR-0001 — Java 21 with virtual threads for the core; Netty deferred

**Context.** The balancer must hold thousands of concurrent connections. One
platform thread per connection costs roughly a megabyte of stack each, and past
a few hundred the OS spends its time context-switching instead of working. The
two ways out are an event loop (Netty) or virtual threads (JDK 21+).

**Decision.** Build the core with plain blocking I/O, and switch the executor to
virtual threads in week 3. The code keeps its simple, readable, blocking shape.
Netty becomes extension E3, where the deliverable is the *three-way comparison*
(platform threads vs virtual threads vs event loop) rather than Netty itself.

**Alternatives rejected.**
- *Netty from week 3, as the original plan had it.* For someone learning `ByteBuf`
  reference counting, the pipeline model and backpressure cold, that is realistically
  two to three weeks — and every later week depended on it. One slip stranded the
  whole project.
- *Stay on platform threads.* Caps the project at a few hundred connections and
  makes every later benchmark meaningless.

**Consequences.**
- Requires JDK 21+. The dev machine has JDK 24 installed (not on PATH as of this
  writing); the build targets `--release 21` so CI can run the LTS.
- Must understand *pinning* — a virtual thread blocking its carrier inside a
  `synchronized` block or a native call. This is the gotcha to watch for, and a
  genuinely good interview detail.
- At 100× scale an event loop with zero-copy buffers wins on CPU per request.
  That is exactly what E3 measures.

### ADR-0002 — Maven, via the committed wrapper

**Context.** Need a build, a test runner, and a CI step that behaves identically
on the laptop and on GitHub Actions.

**Decision.** Maven. Commit the Maven wrapper (`mvnw`, `mvnw.cmd`,
`.mvn/wrapper/`) so every environment runs the same Maven version without a
global install.

**Alternatives rejected.** Gradle — perfectly good, but Maven's rigid, boring
layout is easier to learn from, and the plan's CI step is literally `mvn test`.
Not worth a second learning curve alongside sockets and concurrency.

**Consequences.** Standard `src/main/java` / `src/test/java` layout. One
`pom.xml` that gets explained line by line the first time it's written.

### ADR-0003 — Docker Compose, not Kubernetes

**Context.** The stack is a balancer, three backends, Prometheus, Grafana, and
eventually Redis. It needs to come up with one command on a laptop and on the
Oracle box.

**Decision.** Docker Compose.

**Alternatives rejected.** Kubernetes — the single most common way a student
project of this kind dies. Nothing here needs scheduling, service discovery or
multi-node anything. It is one host.

**Consequences.** "Why not Kubernetes?" becomes a question with a good answer
(one host, no need). One `docker-compose.yml` is the entire deployment.

### ADR-0004 — One `Balancer` interface, four algorithms, hot reload by snapshot swap

**Context.** The algorithm must be a config choice, changeable while traffic
flows, and each algorithm must be testable without sockets.

**Decision.** `Balancer` has one method: `Upstream pick(List<Upstream> candidates)`.
It is handed only backends that may take traffic right now, never an empty list.
Health filtering, "already tried" exclusion and slow start all happen *before*
the call, in `Routing.Pool.pick`, so every algorithm gets them for free and none
can get them wrong. Four implementations: round robin (`AtomicInteger` counter),
smooth weighted round robin (nginx's algorithm, under a `ReentrantLock`), least
connections (scan, ties broken uniformly at random), power of two choices.

Hot reload builds a complete new `Routing` (pools + balancers) and swaps it in
(ADR-0006). A backend whose pool, name, address and weight are unchanged keeps
its `Upstream` object, so its health state and in-flight count survive the
reload. A pool whose algorithm and members are unchanged keeps its balancer too.

**Alternatives rejected.**
- *Balancers that do their own health filtering.* Four copies of the same logic,
  four chances to disagree.
- *Slow start as modified weights.* Natural for weighted round robin, but
  round robin, least connections and P2C have no weights to modify. A probability
  filter in front of the balancer works identically for all four.
- *Least connections with "first minimum wins" or "scan from a rotating start".*
  Both were written. The first sends all low-load traffic to one backend. The
  second was measured sending 2,848 requests to one fast backend and 1,547 to the
  other, because whoever sits after a busy backend in the scan wins two ties out
  of three. Random tie-breaking measured 2,198 / 2,181.

**Consequences.** A new algorithm is one class and one line in `Balancer.of`.
P2C and least connections depend on the in-flight counter being exact, which is
why `begin()` / `end()` sit in a `try` / `finally`. The count is *this* balancer's
view only; with several balancer instances each would see a fraction of the load
— which is the usual argument for P2C over least connections at scale, since
P2C degrades gracefully with stale or partial information.

### ADR-0005 — Health checking: active probe + passive ejection + slow start

**Context.** A dead backend must stop receiving traffic within seconds, a sick
one that still answers `/health` must be caught too, and a backend coming back
must not be hit with full load while its caches and JIT are cold.

**Decision.** Three mechanisms, each covering what the others cannot:

1. **Active.** Every 2 s each backend gets `GET /health` with a 1 s timeout, on
   its own virtual thread. One failure marks it out; one success marks it back.
2. **Passive.** Every real request reports its outcome. Three consecutive
   failures (connect error, reset, timeout, or a 5xx) eject the backend for 10 s,
   *whatever the probe says*. Any success resets the count.
3. **Slow start.** A backend returning from either state is offered to the
   balancer with probability 0.1, rising linearly to 1.0 over 30 s.

A backend is available when `probeHealthy && now >= ejectedUntil`. Two
independent facts, not one enum, so neither mechanism can overwrite the other.

**Alternatives rejected.**
- *Active only.* Blind for up to one interval, and blind forever to a backend
  whose `/health` is fine while real requests fail.
- *Passive only.* Cannot notice recovery: no traffic goes to an ejected backend,
  so nothing can ever succeed there.
- *Thresholds on the probe (2 down / 2 up).* Standard practice (HAProxy defaults to 3 down / 2 up)
  and better against flapping. Left at 1/1 because the passive counter already
  covers real traffic and the milestone asked for rebalancing inside 2 s.

**Consequences.** Measured: backend killed under 200 req/s → ejected 160 ms after
the kill (three requests hit it, all three were retried elsewhere), zero failed
requests out of 4,800. Known weaknesses, all in `FAILURE_MODES.md`: no limit on
how much of a pool may be ejected (Envoy's `max_ejection_percent`), and a
failure on the *proxy's* side of a connect (port exhaustion) is charged to the
backend.

### ADR-0006 — Backend list concurrency: `AtomicReference` swap of an immutable snapshot

**Context.** Every request thread reads the backend list. A reload replaces it.
A reader must never see half of an update.

**Decision.** `AtomicReference<State>`, where `State` is an immutable record of
`(Config, Routing)`. A request calls `state.get()` once and uses that snapshot to
the end. A reload builds the new `State` completely, then `state.set(...)`. This is
read-copy-update: readers never lock, never wait, and never see a mixture.

**Alternatives rejected.**
- *`CopyOnWriteArrayList`.* Safe for one list, but a reload changes several
  things together (pools, routes, balancers, timeouts). Two separate structures
  updated one after the other can be observed between the two updates.
- *A `ReadWriteLock`.* Correct, but every request would take the read lock, and
  the lock is contended state that every core must write to.
- *`volatile State`.* Equivalent here — `set` on an `AtomicReference` is a
  volatile write. `AtomicReference` was kept because it says what it is for, and
  `compareAndSet` is there the day two things can trigger a reload.

**Consequences.** The mutable part — per-backend health and in-flight counts —
lives in `Upstream` objects, which are shared between snapshots and are
individually thread-safe (atomics and volatiles). An in-flight request on a
removed backend finishes normally: it holds its own reference, and the old
snapshot is garbage-collected when the last such request ends. Tested:
`inFlightRequestSurvivesAReloadThatRemovesItsBackend`.

### ADR-0007 — Retry policy, minimal version

**Context.** The week-4 milestone is "kill a backend mid-load, zero failed
requests". Without any retry, every request that was heading for the dead backend
fails until it is ejected.

**Decision.** At most 3 attempts per request, each on a backend not yet tried:

| What failed | Retried? | Why |
|---|---|---|
| TCP connect (refused, unreachable, connect timeout) | Yes, any method | Nothing was sent. The backend cannot have acted on it |
| Connection lost after the request was sent, before any response | Only `GET`, `HEAD`, `OPTIONS` | The backend may have processed it. Safe methods can be repeated; a `POST` cannot |
| Read timeout | Never | The backend is slow, not gone. Retrying slow requests multiplies load exactly when there is least capacity |
| A 5xx response | Never | It is an answer. It is relayed and counted toward ejection |
| Anything after the first response byte went to the client | Never | The response is committed; there is no way to take bytes back |

**Alternatives rejected.**
- *Retry every idempotent method (`PUT`, `DELETE` too).* Correct by the RFC, but
  many real APIs break the promise. Safe methods only is the conservative line.
- *Retry timeouts.* The classic way to turn a slowdown into an outage.

**Consequences.** There is **no retry budget**. In a full outage every request
makes up to three attempts, tripling connection attempts against backends that
are already failing; ejection limits this to the first few requests per backend.
A budget (retries capped at a fraction of live traffic) remains extension E2.

### ADR-0009 — Hosting deferred to week 6; Oracle Cloud no longer the plan

**Context.** The original plan provisioned an Oracle Cloud always-free ARM instance
in week 1, to discover capacity problems early. In practice the free ARM tier is a
capacity lottery in Indian regions, the signup needs a card and identity checks,
and the instance has two firewalls and an idle-reclamation timer. Nothing in
weeks 2–6 needs a server: every milestone runs under Docker Compose on the laptop,
and honest benchmarks need a *second machine on the same network*, which a free
1-core VM is worse at than a friend's laptop.

**Decision.** No hosting until week 6. Decide then, with the remaining hours known:
Azure for Students (no card, India region, hard spending limit) if an afternoon is
available; otherwise a Cloudflare quick tunnel from the laptop for live demos and
no URL on the resume.

**Alternatives rejected.**
- *Oracle Always Free.* The most machine for free, but the time cost during
  placement season is unbounded and the project's priority order is DSA → core →
  writing → features. Hosting is below all four.
- *Paid VPS now (~₹400/month).* Reasonable, but buys nothing before week 6.
- *PaaS free tiers (Render, Railway, Fly).* Built for one web app; a proxy plus
  three backends plus Prometheus does not fit, and most sleep when idle.

**Consequences.** The week-1 milestone drops "the Oracle box exists." The README's
quickstart is `docker compose up`, which is true on any machine. The resume line
says "one-command Docker Compose stack" unless and until a URL exists that will
stay up — a dead link is worse than no link. "Why not the free cloud box?" has a
one-sentence answer: I priced my time.

**Outcome (2026-12-19).** No hosting. The project is demonstrated with
`docker compose up` on the laptop. Nothing in the README links to a live URL.

### ADR-0010 — One connection per request on both legs

**Context.** HTTP/1.1 lets a connection carry many requests (keep-alive). Using
it on the backend leg means a connection pool; using it on the client leg means
knowing exactly where each response ends without relying on the close.

**Decision.** Neither, in the core. The proxy adds `Connection: close` toward the
backend and toward the client, opens a fresh backend connection per attempt, and
uses end-of-stream as the end of the response.

**Alternatives rejected.**
- *Pooled keep-alive to backends.* The right design for throughput, and what the
  target architecture describes. It needs response framing done properly
  (`Content-Length`, chunked decoding, bodiless statuses), stale-connection
  detection, and a per-backend pool with limits. Getting any of those subtly wrong
  produces responses delivered to the wrong client — the worst bug a proxy can
  have. Not attempted inside six weeks.
- *Client keep-alive only.* Same framing problem, less of the benefit.

**Consequences.**
- Every request pays a TCP handshake to the backend. On loopback that showed up
  as roughly 2 ms added at p50 (see `BENCHMARKS.md`, same-machine run).
- Every proxied request consumes two ephemeral ports that then sit in
  `TIME_WAIT`. On the laptop the ceiling for *held* connections was about 8,000
  for exactly this reason (16,384 ephemeral ports / 2).
- Streaming responses work: `transferTo` copies until the backend closes,
  whatever the framing.
- This is the first thing to change at 100× scale, and the honest answer to
  "what would you do next".

### ADR-0011 — Config: YAML, validated into immutable records, reloaded by polling

**Context.** Backends, algorithm and timeouts must change without a rebuild, and
(week 5) without a restart.

**Decision.** One YAML file parsed by SnakeYAML with `SafeConstructor` into plain
maps, then validated by hand into Java records. `Main.watch` polls the file's
modification time and size once a second; a change is parsed and validated, and
only a fully valid config is handed to `Switchyard.reload`.

**Alternatives rejected.**
- *Letting SnakeYAML build the config objects directly.* Less code, but the error
  messages name Java types instead of config keys, and the default constructor
  can instantiate arbitrary classes named in the file.
- *`WatchService`.* Event-driven and instant, but file events do not reliably
  cross a Docker bind mount from a Windows host, and editors that save by
  write-temp-then-rename produce event sequences that need debouncing. A `stat`
  per second is cheap and always works.
- *An admin HTTP endpoint for changes.* Needs authentication and leaves the file
  on disk out of date.

**Consequences.** A bad edit is logged (`config_rejected`) and ignored; the
running config stays. Reload latency is up to one second. `listen`, `admin` and
`threads` are read once at startup; changing them logs a warning.
