# Failure modes

What breaks, how Switchyard notices, how it behaves *while* broken, and how it
recovers. Every row here should be something actually induced and observed —
a `docker stop`, a `?delay=`, a `kill -9` — not reasoned about from the
armchair. Rows fill in as the mechanism that handles them is built; until then
they are marked open.

Reading this file should feel like reading experience.

## Legend

- **Detected by** — the mechanism that notices (active probe, passive tracker,
  timeout, circuit breaker…) and the *observed* time to detect
- **While broken** — what a client sees during the window
- **Recovery** — what has to happen for traffic to return, and how it ramps

## Backend failures

| Failure | Detected by | While broken | Recovery | Status |
|---|---|---|---|---|
| Backend process dies cleanly (process killed) | **Passive tracker first**, then the probe. Under 200 req/s: `backend_ejected` 160 ms after the kill (three requests hit `Connection refused`), `backend_down` from the probe 1.2–1.7 s later | Requests that pick the dead backend get a refused connect and are retried on another backend: 3 of 4,800 needed a second attempt, **0 failed**. After ejection it is not tried at all | Probe succeeds → `backend_up` within one 2 s interval of the restart, then slow start: its share per 3 s window went 11 → 48 → 70 of 600 | **seen 2026-12-19**, twice, `kill` + restart under LoadGen. Not yet seen as `docker stop` (Compose run pending) |
| Backend dies mid-request — after receiving, before answering | The read on the backend socket fails (reset / EOF before a status line) → counted as a passive failure | `GET` / `HEAD` / `OPTIONS`: retried on another backend, client sees `200`. Anything else: `502`, because the backend may already have acted on it (ADR-0007). If it dies *after* the first response byte was relayed, the client gets a truncated response and a `relay_aborted` log line — nothing can be done at that point | As above | **seen 2026-12-19**: backend killed 1 s into a 4 s request. `GET` → `200` from another backend after 5.07 s (`attempts: 2`). `POST` → `502` after 1.37 s, not retried. The truncated-response case is reasoned, **not induced** |
| Backend hangs — accepts connections, never responds | Read timeout (`readMs`, 5 s) on each request; three in a row → passive ejection. The probe also times out (1 s) → `backend_down` | The requests that reach it wait the full `readMs` and get `504 Gateway Timeout`. **Not retried** — a timeout means slow, not gone. Up to three clients pay 5 s each before ejection | Ejection ends after 10 s; if the probe is still failing it stays out | **seen 2026-12-19** in `slowBackendIs504AndIsNotRetried` (200 ms timeout, one backend hit exactly once). Not run at full 5 s under load |
| Backend slow (+150 ms on every request) but its `/health` says fine | Nothing ejects it — it is not failing. The *algorithm* handles it: least connections and P2C see its higher in-flight count | Round robin: it still gets a full third; mean 56 ms, p95 157 ms. P2C: it got 117 of 4,500 requests; mean 9 ms, p95 8 ms. Least connections: 121 of 4,500; mean 11 ms | n/a | **seen 2026-12-19**, 300 req/s × 15 s per algorithm |
| Backend returns a burst of 5xx | Passive tracker: each 5xx counts; three consecutive → ejected 10 s | The 5xx responses themselves are relayed to the client unchanged — they are answers, and are not retried | After 10 s it returns in slow start; three more 5xx eject it again | **seen 2026-12-19** in `backendErrorStatusIsRelayedAndCountsTowardEjection` |
| Backend recovers after ejection | Probe success (`backend_up`), or the 10 s ejection timer running out | Offered to the balancer with probability 0.1 rising to 1.0 over 30 s | Full share after 30 s | **seen 2026-12-19**: share per 3 s window 11 → 48 → 70 of 600 at 200 req/s |
| Every backend in a pool is down | Same mechanisms, on all of them | First request(s): three refused connects → `502 Bad Gateway`. Once all are ejected or probe-failed: `503 Service Unavailable` immediately, without touching the network | First successful probe | **seen 2026-12-19** in `everyBackendDownIsACleanErrorThen503` |

## Balancer-side failures

| Failure | Detected by | While broken | Recovery | Status |
|---|---|---|---|---|
| Config reload with malformed YAML | `Config.parse` throws; `Main.watch` catches it | Nothing changes. `config_rejected` log line with the parser's message; `switchyard_config_reloads_total{result="rejected"}` +1. Traffic unaffected | Save a valid file; picked up within 1 s | **seen 2026-12-19**: broken file saved under 200 req/s, 2,800 of 2,800 requests `200` |
| Config reload removes a backend with in-flight requests | n/a — by design | The in-flight request holds its own reference to the old snapshot and finishes normally; new requests never see the removed backend | n/a | **seen 2026-12-19** in `inFlightRequestSurvivesAReloadThatRemovesItsBackend` (600 ms request, backend removed mid-flight, response intact) |
| Connection pool to a backend exhausted | n/a — there is no pool; one connection per request (ADR-0010) | See the next row: the equivalent limit is ephemeral ports | — | not applicable |
| Local ports / sockets exhausted under load | **Wrongly.** The proxy's own `connect()` fails with `No buffer space available (maximum connections reached?)`. That is a *local* failure but it is counted against the backend | At ~7,800 held connections (2 ephemeral ports each, 16,384 on Windows) connects began failing; within milliseconds all three backends were passively ejected and 2,139 requests got `503` — with every backend perfectly healthy | Ejections expire after 10 s | **seen 2026-12-19**. Known flaw, not fixed. Fixes: connection pooling (fewer ports), a cap on the fraction of a pool that may be ejected, and not charging local errors to the backend |
| GC pause during load | — | — | — | open — needs the two-machine benchmark |
| Retry storm — retries amplify a slowdown into an outage | — | — | — | open (E2, retry budget) |
| Burst of new connections faster than `accept()` drains them | Nothing on the server side — the OS refuses the connection before the program sees it | Clients get `Connection refused`. Seen at 500 connections in one instant, at 1,000 new connections/s sustained, and 305 of 20,000 at 2,000 req/s. Windows caps the listen backlog well below the 4,096 requested (200 is the commonly cited limit; not measured) | Immediate once the burst passes | **seen 2026-12-19** |
| Thundering herd on a cold cache key | — | — | — | open (E1) |
| Proxy silently drops request bodies | Nothing — `200 OK` to the client, body never reaches the backend. Found only because the backend was made to *read* bodies, at which point it hung waiting | `POST` data lost with a success status. The worst kind: looks like it worked | Fixed in step 4: byte-level `Http.readHead` + `readNBytes(Content-Length)` on the same stream; `HttpTest` guards it | **seen and fixed 2026-11-05** |

## Dependency failures

| Failure | Detected by | While broken | Recovery | Status |
|---|---|---|---|---|
| Redis unreachable (rate limiter) — fail open or fail closed? | — | — | — | open (E4; decision goes in design.md) |
| Prometheus scrape landing inside a benchmark run | — | — | — | open — Prometheus was not running during the laptop runs |

## Not handled, on purpose

- **The balancer instance itself dying.** Single instance, no HA. Documented
  limitation; the fix is a second instance behind DNS or a VIP, which is out of scope.
- **Retrying non-idempotent requests after they were sent.** Never. A `POST` that timed out may or may
  not have been processed by the backend; retrying could charge a card twice.
  Timeouts on non-idempotent requests surface to the client as errors.
  The one exception is a failed TCP connect: nothing was sent, so any method is
  retried elsewhere (ADR-0007).
- **Retry budget.** None. Up to three attempts per request, limited only by ejection.
- **Chunked request bodies.** Refused with `501` rather than mishandled.
