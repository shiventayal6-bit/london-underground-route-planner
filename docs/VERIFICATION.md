# Verification record

Run on 2026-11-28 with Microsoft OpenJDK 21.0.13.1 and Node 24.13.0 on an Apple M2 MacBook Pro (8 GB RAM, macOS Darwin 25.2). The commands below were run against the checked-in TfL fixture or the final production JAR as appropriate.

## Build, lint, and tests

`make build` completed successfully and produced `server/build/libs/server-2.0.0-all.jar`. The frontend build emitted split app and MapLibre chunks, precompressed assets, local Inter and DM Mono fonts, and `robots.txt`.

A clean clone of commit `50fd5f6` was also built from scratch:

```sh
git clone --quiet /Users/shiventayal/Desktop/kotlinjourneyplanner_st3125 /private/tmp/kjp-fresh-clone
cd /private/tmp/kjp-fresh-clone
JAVA_HOME=/Users/shiventayal/Library/Java/JavaVirtualMachines/ms-21.0.13.1/Contents/Home make build
```

The clean clone reported `BUILD SUCCESSFUL in 22s`.

`make lint` passed with ktlint, detekt, ESLint, TypeScript, and Prettier. `make test` passed:

- Backend: 39 tests (core 23, TfL 6, server 10).
- Frontend: 7 Vitest tests.
- Browser: 4 Playwright E2E tests.
- Total: 50 passing tests, 0 failures.
- Core Kover line coverage: 92.7% (727/784 executable lines).

The property suite ran 1,000 seeded random graph examples for each of four properties (4,000 graph trials), checking Dijkstra, Yen, Pareto, route simplicity, and status constraints against the test-only exhaustive oracle.

## Follow-up regression verification (2026-11-30)

After a GitHub Actions run exposed a Yen loopless-path bug, a regression graph was added for a case where the cheapest state-graph walk contains a station cycle but a third valid station-simple path exists. The cycle corrector had confused path positions with global edge IDs; it now blocks the edge referenced by each cycle position.

On Microsoft OpenJDK 21.0.13.1, `make test`, `make lint`, and `make build` all passed after the fix. The current suite has 40 backend tests (24 core, 6 TfL, 10 server), 7 Vitest tests, and 4 Playwright tests: 51 total. Kover reports 93.1% core line coverage (730/784 executable lines). The four property specifications still run 4,000 seeded graph trials against the exhaustive oracle. GitHub Actions run [46521716772](https://github.com/shiventayal6-bit/london-underground-route-planner/actions/runs/46521716772) passed all checks, including the Docker build, in 5m16s. After upgrading the workflow to Node 24 actions, [run 46523011197](https://github.com/shiventayal6-bit/london-underground-route-planner/actions/runs/46523011197) also passed the full workflow in 4m36s with no action deprecation warnings. Docker is not installed on this Mac, so it was verified by CI.

## Production startup and simulated TfL outage

The production JAR was started with the TfL host deliberately unreachable:

```sh
JAVA_HOME=/Users/shiventayal/Library/Java/JavaVirtualMachines/ms-21.0.13.1/Contents/Home \
TFL_API_BASE=http://127.0.0.1:9 \
SNAPSHOT_PATH=/private/tmp/kjp-final-snapshot.json \
make run
```

The process reported `Application started` and `Responding at http://0.0.0.0:8080`. `GET /health/ready` returned:

```json
{ "status": "ready", "stale": true }
```

`GET /api/v1/meta` returned 200 with `source: "bundled_snapshot"`, `stale: true`, 272 stations, 11 lines, 756 directed edges, and 28 fallback-time edges. `GET /` and `/robots.txt` returned 200. The app UI displayed its “Using saved Tube data” freshness notice. The screenshots below were saved by the Playwright browser suite using the recorded network and status fixtures:

- [Empty state](screenshots/empty-state.png)
- [Completed journey, desktop dark](screenshots/journey-desktop-dark.png)
- [Completed journey, desktop light](screenshots/journey-desktop-light.png)
- [Mobile bottom sheet](screenshots/mobile-bottom-sheet.png)
- [Captured disruption alert](screenshots/disruption-alert.png)
- [Under the hood panel](screenshots/under-the-hood.png)

## Golden journeys through the production HTTP API

The projections below retain the route, line, time, interchange, and routing-stat fields from actual production API responses. Runtime `computeTimeMicros` is intentionally omitted because it changes from request to request.

### King's Cross St. Pancras → Victoria

```sh
curl -sS -G 'http://127.0.0.1:8080/api/v1/journeys' \
  --data-urlencode 'from=940GZZLUKSX' --data-urlencode 'to=940GZZLUVIC' \
  --data-urlencode 'mode=alternatives' --data-urlencode 'k=1' \
| jq '{journeys:[.journeys[]|{label,totalSeconds,interchanges,lines:[.legs[].lineName]}],stats:{algorithm:.stats.algorithm,nodesSettled:.stats.nodesSettled,dijkstraRuns:.stats.dijkstraRuns}}'
```

```json
{
  "journeys": [
    { "label": "Direct", "totalSeconds": 540, "interchanges": 0, "lines": ["Victoria"] }
  ],
  "stats": { "algorithm": "yen-k-shortest", "nodesSettled": 67, "dijkstraRuns": 1 }
}
```

### Holborn → Liverpool Street

```sh
curl -sS -G 'http://127.0.0.1:8080/api/v1/journeys' \
  --data-urlencode 'from=940GZZLUHBN' --data-urlencode 'to=940GZZLULVT' \
  --data-urlencode 'mode=alternatives' --data-urlencode 'k=1' \
| jq '{journeys:[.journeys[]|{label,totalSeconds,interchanges,lines:[.legs[].lineName]}],stats:{algorithm:.stats.algorithm,nodesSettled:.stats.nodesSettled,dijkstraRuns:.stats.dijkstraRuns}}'
```

```json
{
  "journeys": [{ "label": "Direct", "totalSeconds": 420, "interchanges": 0, "lines": ["Central"] }],
  "stats": { "algorithm": "yen-k-shortest", "nodesSettled": 19, "dijkstraRuns": 1 }
}
```

### Waterloo → Canary Wharf

```sh
curl -sS -G 'http://127.0.0.1:8080/api/v1/journeys' \
  --data-urlencode 'from=940GZZLUWLO' --data-urlencode 'to=940GZZLUCYF' \
  --data-urlencode 'mode=alternatives' --data-urlencode 'k=1' \
| jq '{journeys:[.journeys[]|{label,totalSeconds,interchanges,lines:[.legs[].lineName]}],stats:{algorithm:.stats.algorithm,nodesSettled:.stats.nodesSettled,dijkstraRuns:.stats.dijkstraRuns}}'
```

```json
{
  "journeys": [{ "label": "Direct", "totalSeconds": 600, "interchanges": 0, "lines": ["Jubilee"] }],
  "stats": { "algorithm": "yen-k-shortest", "nodesSettled": 65, "dijkstraRuns": 1 }
}
```

### Oxford Circus → Bond Street

```sh
curl -sS -G 'http://127.0.0.1:8080/api/v1/journeys' \
  --data-urlencode 'from=940GZZLUOXC' --data-urlencode 'to=940GZZLUBND' \
  --data-urlencode 'mode=alternatives' --data-urlencode 'k=1' \
| jq '{journeys:[.journeys[]|{label,totalSeconds,interchanges,lines:[.legs[].lineName]}],stats:{algorithm:.stats.algorithm,nodesSettled:.stats.nodesSettled,dijkstraRuns:.stats.dijkstraRuns}}'
```

```json
{
  "journeys": [{ "label": "Direct", "totalSeconds": 60, "interchanges": 0, "lines": ["Central"] }],
  "stats": { "algorithm": "yen-k-shortest", "nodesSettled": 2, "dijkstraRuns": 1 }
}
```

### South Kensington → North Acton

```sh
curl -sS -G 'http://127.0.0.1:8080/api/v1/journeys' \
  --data-urlencode 'from=940GZZLUSKS' --data-urlencode 'to=940GZZLUNAN' \
  --data-urlencode 'mode=pareto' \
| jq '{journeys:[.journeys[]|{label,totalSeconds,interchanges,lines:[.legs[].lineName]}],stats:{algorithm:.stats.algorithm,nodesSettled:.stats.nodesSettled}}'
```

```json
{
  "journeys": [
    {
      "label": "Fastest · Fewest changes",
      "totalSeconds": 1241,
      "interchanges": 1,
      "lines": ["District", "Central"]
    }
  ],
  "stats": { "algorithm": "pareto-label-setting", "nodesSettled": 443 }
}
```

## Lighthouse

Lighthouse 13.6.0 ran twice against the final production build with headless Chromium and SwiftShader WebGL. Mobile scores ranged **27–28 Performance, 100 Accessibility, 96 Best Practices, 100 SEO**; desktop scores ranged **48–61 Performance**, with the other three categories 100/96/100 on both runs. The 95+ Performance goal was not reached; startup JavaScript work remains the main measured problem. See [PERFORMANCE.md](PERFORMANCE.md) for the measured FCP, LCP, TBT, CLS, and bundle-size ranges.

The local Docker image build was not run because Docker is not installed in this environment (`docker: command not found`). The GitHub Actions workflow includes a Docker build step.
