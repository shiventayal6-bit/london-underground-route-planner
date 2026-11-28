# Architecture

## Module boundaries

```mermaid
flowchart LR
  web[React + TypeScript] -->|JSON, SSE| server[Ktor server]
  server --> core[Pure Kotlin routing core]
  server --> tfl[TfL client, loader, snapshots]
  tfl -->|immutable graph snapshot| core
  api[TfL Open Data API] --> tfl
  tfl -->|versioned JSON| disk[(last good snapshot)]
  bench[Benchmarks] --> core
  bench --> tfl
```

- `core` owns immutable station, line, edge, network, status, journey, and routing values. It has no framework, network, or filesystem dependencies.
- `tfl` owns HTTP calls, DTOs, TfL response parsing, validation, timing estimates, and versioned snapshot persistence. It creates core values through `Network.create`.
- `server` owns lifecycle, API validation, response mapping, cache, metrics, logging, and serving the compiled web assets.
- `web` owns the browser experience. `docs/openapi.yaml` is the API contract and `npm run openapi:types` generates the TypeScript contract declarations.
- `bench` loads the same bundled snapshot and times the routing operations.

## A journey request

1. The browser writes station IDs and options into the URL and requests `/api/v1/journeys`.
2. Ktor validates every query parameter and reads the current `RuntimeNetworkState` once. That value holds one network snapshot and one network-status snapshot.
3. A cache lookup uses the network snapshot timestamp, status version, mode, endpoints, K, penalty, and avoided lines. A hit returns the result with `cacheHit=true`.
4. On a miss, the server runs the selected pure routing function on `Dispatchers.Default` and records elapsed microseconds and search counters.
5. Ktor serializes journeys and statistics as JSON. RFC 9457 problem responses describe invalid or impossible requests.
6. The React Query cache updates result cards and the selected line-colored map route.

## TfL data lifecycle and failure handling

On startup the loader tries the configured disk snapshot, then the snapshot bundled in the JAR. This makes readiness independent of TfL availability. A background refresh builds and validates a replacement before saving and publishing it. Failed refreshes keep the last good snapshot and mark it stale. The server periodically fetches line status; each successful poll replaces the status value as a whole and increments its version. The frontend receives status changes over SSE and re-queries an affected journey.

The initial snapshot contains 272 stations, 11 lines, and 756 directed edges. TfL timetable intervals provide the time for 728 directed edges; the remaining 28 use an explicitly marked distance estimate. The fixture is captured data, not a live timetable. Failure modes and measured data coverage are detailed in [AUDIT.md](AUDIT.md), [BUILD_LOG.md](BUILD_LOG.md), and [PERFORMANCE.md](PERFORMANCE.md).

## Concurrency model

`Network`, `NetworkStatus`, and the published runtime state are immutable. The lifecycle creates a complete new state off-thread and swaps one reference through `AtomicReference`. A request reads that reference once and keeps it for validation, caching, and routing, so a poll cannot mix old graph data with new status data during a query. The server never mutates a `Line` or `Station` to report a disruption.

The HTTP client and refresh timers use I/O dispatchers. CPU-bound routing runs on `Dispatchers.Default`. The journey cache is bounded and expires entries; its key includes the state version so a status change makes previous results unreachable without a global cache clear.

## Deliberate limits

- The route model is a static graph: it has no departure-time, headway, fare, accessibility, or real-time train-position model.
- TfL status currently identifies suspended lines from status severity. Station closure data is not available in the captured status feed.
- Timetable intervals are aggregated to a median per adjacent stop pair. Reverse-edge durations mirror the outbound interval. The model does not represent a direction-specific timetable.
- The browser's production basemap uses CARTO's public style and tiles, which need network access. E2E tests intercept the style with a local deterministic background.
