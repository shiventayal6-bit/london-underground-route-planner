# Performance and coverage

## Core line coverage

Kover reports **93.1% line coverage (730 of 784 executable lines)** in `core` after the backend test suite. The HTML report is generated at `core/build/reports/kover/html/index.html`.

## Benchmark setup

The JMH 1.37 run used the recorded 272-station/756-directed-edge snapshot and five journeys: King's Cross–Victoria, Holborn–Liverpool Street, Waterloo–Canary Wharf, Oxford Circus–Bond Street, and South Kensington–North Acton. Each benchmark used one thread and one fork, two 250 ms warmups, seven 250 ms sampling iterations, and the JMH GC profiler. It ran on an Apple M2 MacBook Pro with 8 GB RAM, macOS Darwin 25.2, and OpenJDK 21.0.13.1.

The table reports the median of each route's JMH p50 and p99, then the median across the five routes. Allocation is the median `gc.alloc.rate.norm` in bytes per operation across those same route cases. These are local microbenchmarks, not service-level latency guarantees; p99 is particularly sensitive to desktop scheduling and garbage collection. Full raw results are in [benchmark-results.json](benchmark-results.json); the first run before workspace reuse is in [benchmark-results-before.json](benchmark-results-before.json).

## Current routing results

| Operation                        | p50 (µs) | p99 (µs) | Median allocation (B/op) |
| -------------------------------- | -------: | -------: | -----------------------: |
| Dijkstra, CSR + primitive arrays |    20.64 |    90.12 |                  113,303 |
| Yen, K=3                         |   196.10 |   436.18 |                  291,226 |
| Yen, K=5                         |   702.46 | 2,672.64 |                  985,102 |
| Yen, K=10                        | 3,543.04 | 6,129.25 |                4,068,519 |
| Pareto time/change frontier      |   236.80 |   789.40 |                  653,991 |

For comparison, a test benchmark that filters all 756 edges on each settled state and uses map-backed Dijkstra measured p50 **165.12 µs**, p99 **1,181.70 µs**, and **66,764 B/op**. The CSR/primitive-array search's median p50 across the same journeys is about **8.0× lower**. It uses more allocation for a one-route query because it initializes full expanded-state arrays; the speed comparison does not claim an allocation reduction.

## Measured optimization: reuse Dijkstra scratch arrays in Yen

The first benchmark showed that Yen's repeated spur searches allocated a fresh distance array, parent arrays, and heap for every inner Dijkstra run. I changed Yen to reuse a request-local `DijkstraWorkspace` across sequential spur searches. The workspace is local to one request, so concurrent requests do not share mutable scratch state. All core oracle and routing tests passed after the change.

| Yen mode | Before (B/op) | After (B/op) | Reduction |
| -------- | ------------: | -----------: | --------: |
| K=3      |     1,129,896 |      291,226 |     74.2% |
| K=5      |     5,104,822 |      985,102 |     80.7% |
| K=10     |    12,290,553 |    4,068,519 |     66.9% |

The before/after p50s were close but noisy on this laptop: for example, K=5's median across the five journeys was 628 µs before and 702 µs after. I claim the measured allocation reduction, not a latency improvement. The workspace retains the arrays only for the lifetime of one query.

## Reproduce

```sh
make bench
```

The command writes raw JMH JSON to `docs/benchmark-results.json`. `make bench` uses the JDK selected by `JAVA_HOME`, and the result file is overwritten on each run.

## Lighthouse

Lighthouse **13.6.0** audited the production JAR twice on an Apple M2 MacBook Pro (8 GB RAM, Darwin 25.2) using Chromium headless with SwiftShader WebGL. The mobile preset used Lighthouse's default mobile throttling; the desktop preset used its desktop settings. These scores are from a local build with the recorded snapshot and CARTO network access. Lighthouse results varied between the two runs, so timings and scores are shown as the measured range rather than selecting the better run.

| Preset  | Performance | Accessibility | Best Practices | SEO |       FCP |       LCP |            TBT |   CLS |
| ------- | ----------: | ------------: | -------------: | --: | --------: | --------: | -------------: | ----: |
| Mobile  |       27–28 |           100 |             96 | 100 | 7.9–8.3 s | 7.9–8.3 s | 3,750–3,970 ms | 0.000 |
| Desktop |       48–61 |           100 |             96 | 100 | 0.4–1.9 s | 0.4–1.9 s | 1,210–2,700 ms | 0.000 |

The 95+ Performance target was not reached. Lighthouse attributes the main cost to JavaScript startup and unused code, especially the client and MapLibre bundles (about 155 KiB and 303 KiB gzip in the measured build). Switching to Framer Motion's `m` components with `LazyMotion` reduced the main bundle from 170.53 KiB to 154.96 KiB gzip in the Vite build. The map is code-split, its worker is bundled explicitly, its startup waits for an idle callback, and Inter/DM Mono are self-hosted; these changes removed external font blocking and map worker/CSP errors. The remaining main-thread work still dominates on Lighthouse's throttled mobile profile. Treat these Lighthouse timings as local lab results, not as a field-user performance promise.
