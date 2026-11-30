# London Underground Journey Planner

[![CI](https://github.com/shiventayal6-bit/london-underground-route-planner/actions/workflows/ci.yml/badge.svg)](https://github.com/shiventayal6-bit/london-underground-route-planner/actions/workflows/ci.yml)

A Tube journey planner that makes route choices understandable. It shows the time-versus-changes trade-off, draws the chosen route on a live map, and reports where its data and routing result came from.

## Screenshots

The browser test suite saves these from the real app and captured TfL fixtures:

| Plan a route                                       | Compare the map themes                                         |
| -------------------------------------------------- | -------------------------------------------------------------- |
| ![Empty planner](docs/screenshots/empty-state.png) | ![Dark journey map](docs/screenshots/journey-desktop-dark.png) |

| Journey details                                                           | Live disruption                                            |
| ------------------------------------------------------------------------- | ---------------------------------------------------------- |
| ![Under the hood journey statistics](docs/screenshots/under-the-hood.png) | ![Disruption alert](docs/screenshots/disruption-alert.png) |

| Mobile planner                                                    |
| ----------------------------------------------------------------- |
| ![Mobile journey sheet](docs/screenshots/mobile-bottom-sheet.png) |

## What it does

- Searches TfL station IDs without merging distinct stations that share a name.
- Finds fastest and fewest-change journeys, plus intermediate non-dominated trade-offs.
- Offers K shortest alternatives, line avoidance, and a configurable transfer penalty.
- Shows live line status over Server-Sent Events and re-routes when the selected line is disrupted.
- Keeps the last validated Tube snapshot so the app can start while TfL is unavailable.
- Shares a trip through URL state and serves the production UI and API from one JAR.

The recorded network fixture contains **272 stations, 11 lines, and 756 directed edges**. Timetable intervals cover **728 edges (96.3%)**; **28 edges (3.7%)** use marked distance estimates. Those are static pair costs, not departure-time predictions.

## Architecture

```mermaid
flowchart LR
  Browser[React + TypeScript + MapLibre] -->|JSON and SSE| API[Ktor server]
  API --> Core[Pure Kotlin routing core]
  API --> Data[TfL client and snapshot store]
  TfL[TfL Open Data] --> Data
  Data -->|immutable network snapshot| Core
  Data --> Snapshot[(versioned snapshot)]
  Bench[JMH benchmarks] --> Core
```

See [Architecture](docs/ARCHITECTURE.md) for module boundaries, request flow, snapshot lifecycle, concurrency, and failure handling.

## Run locally

Requirements: JDK 21 and Node.js 24.13 or newer. `make build` installs the pinned web dependencies on first use.

```sh
make dev       # Ktor at :8080 and Vite at :5173, with an API proxy
make test      # Kotlin, TypeScript, component, and Playwright tests
make lint      # ktlint, detekt, ESLint, TypeScript, and Prettier checks
make build     # one runnable server JAR containing the production web app
make run       # build and run the production JAR at http://localhost:8080
make bench     # JMH suite on the recorded Tube snapshot
make docker    # build the Docker Compose service
```

The optional `TFL_APP_KEY` improves TfL API access but is not required. The server starts from its bundled snapshot if TfL is down and then refreshes in the background. Map styles and tiles come from CARTO and need browser network access.

## Stack and why

| Technology                           | Role                                                                                             |
| ------------------------------------ | ------------------------------------------------------------------------------------------------ |
| Kotlin + Gradle multi-module         | Keeps the routing core separate from ingestion, HTTP, and benchmark code.                        |
| Ktor                                 | Provides the asynchronous API, SSE, and offline-testable HTTP client.                            |
| TfL Open Data                        | Supplies ordered route branches, timetable intervals, line status, station IDs, and coordinates. |
| React + strict TypeScript + Vite     | Makes the interactive planner and URL state testable while keeping the browser build fast.       |
| TanStack Query + Zod                 | Manages server state and checks responses at runtime.                                            |
| MapLibre + CARTO                     | Provides vector layers for station markers and animated route legs without a map API key.        |
| JUnit + Kotest + Vitest + Playwright | Covers legacy regressions, algorithm oracles, API behavior, UI components, and browser flows.    |
| JMH + Kover                          | Measures routing time/allocation and reports core line coverage.                                 |

## Verification and measurements

The recorded suite has **40 passing backend test cases**: 24 core, 6 TfL, and 10 server. Four core property specifications each run 1,000 seeded small-graph trials against an exhaustive path oracle. The browser suite has **7 component/unit tests and 4 Playwright E2E tests**, for 51 passing tests overall. Core line coverage is **93.1% (730/784 executable lines)** from Kover.

Measured JMH results below are medians across five recorded journeys on an Apple M2 laptop; p99 and allocation methodology are in [Performance](docs/PERFORMANCE.md).

| Operation |         p50 |         p99 |
| --------- | ----------: | ----------: |
| Dijkstra  |    20.64 µs |    90.12 µs |
| Yen K=3   |   196.10 µs |   436.18 µs |
| Yen K=5   |   702.46 µs | 2,672.64 µs |
| Yen K=10  | 3,543.04 µs | 6,129.25 µs |
| Pareto    |   236.80 µs |   789.40 µs |

Two Lighthouse 13.6.0 runs on the local production build measured mobile scores of **27–28 Performance, 100 Accessibility, 96 Best Practices, and 100 SEO**; desktop scores ranged from **48–61**, with Accessibility 100, Best Practices 96, and SEO 100 on both. The 95+ Performance target was not met; client and map JavaScript startup remain a bottleneck. Details are in [Performance](docs/PERFORMANCE.md). The raw JMH JSON and before/after workspace measurements are checked in under `docs/`.

## Deploy

The repository includes a non-root multi-stage `Dockerfile`, `docker-compose.yml`, and a Render Blueprint at [render.yaml](render.yaml). See [Deploy](docs/DEPLOY.md) for the exact Render setup. For a local container:

```sh
docker compose up --build
```

For Render, push the repository to GitHub, create a new **Blueprint** from that repository, and deploy the `london-journey-planner` service defined by `render.yaml`. Render supplies `PORT`; the server reads it and answers `/health/ready`. Set `TFL_APP_KEY` in the Render environment if you have one. Without persistent disk, the bundled snapshot remains the startup fallback after a restart.

## Data attribution

Powered by TfL Open Data. The network data and line status are provided by Transport for London. Map tiles and styles are provided by CARTO; the map includes their required attribution. This project does not use TfL roundel or logos.

## Technical reading order

Start with [the audit](docs/AUDIT.md), then [architecture](docs/ARCHITECTURE.md), [algorithms](docs/ALGORITHMS.md), [the decision records](docs/DECISIONS/), [the interview guide](docs/INTERVIEW_GUIDE.md), [the build log](docs/BUILD_LOG.md), and [verification](docs/VERIFICATION.md). Read [deployment](docs/DEPLOY.md) when you are ready to publish it.
