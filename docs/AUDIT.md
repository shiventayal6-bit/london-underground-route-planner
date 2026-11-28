# Repository audit

Audit performed 2026-11-28 against the existing single-module application, before the rebuild.

## What exists

The repository is a single Gradle Kotlin/JVM application. `Main.kt` calls the TfL loader and starts an embedded Ktor/Netty server. `TflDataLoader.kt` fetches Tube lines and outbound route sequences, turns adjacent stops into two directed `Segment`s, and estimates each segment's travel time. `TravelModel.kt` defines mutable `Station` and `Line` objects plus `Segment` and `Route`. `RoutePlanner.kt` runs a Dijkstra search inside a Yen-style loop to return at most three paths. `Server.kt` serves a single embedded HTML/CSS/JavaScript page, station JSON, route JSON, and line-disruption JSON. The browser uses Leaflet and external CARTO tiles.

Other repository files: `build.gradle` configures the application and dependencies; `gradlew`, `gradlew.bat`, and `gradle/wrapper/` provide Gradle 8.10; `build.sh` runs compile, tests, and lint; `Dockerfile` builds a fat JAR in two stages; `railway.toml` configures Railway. The tests are `RoutePlannerTest.kt`, `TravelModelTest.kt`, and `ExtensionsTest.kt`; the latter two have their tests commented out.

### Data flow

```mermaid
flowchart LR
  TfL["TfL Open API"] --> Loader["TflDataLoader: names, coordinates, estimated times"]
  Loader --> Model["SubwayMap: directed Segments"]
  Model --> Router["Yen loop + Dijkstra"]
  Model --> Server["Ktor endpoints"]
  Router --> Server
  TfL -->|line status| Server
  Server --> Browser["Embedded HTML / JS"]
  Browser -->|Leaflet / CARTO| Map["Map tiles"]
```

The loader calls `GET https://api.tfl.gov.uk/Line/Mode/tube`, then `GET https://api.tfl.gov.uk/Line/{lineId}/Route/Sequence/outbound` for each returned line. The `/disruptions` endpoint separately calls `GET https://api.tfl.gov.uk/Line/Mode/tube/Status`. It has a process-local 60-second cache.

## Baseline run

The initial `./gradlew clean test` attempt could not write the default Gradle cache under the user's home from this sandbox. Retrying with `GRADLE_USER_HOME=/private/tmp/kjp-gradle` downloaded Gradle 8.10. The machine defaults to an early-access JDK 25, which Gradle 8.10 could not use for build-script analysis (`Unsupported class file major version 69`). With the installed JDK 21 and the temporary Gradle home, `./gradlew clean test --no-daemon` succeeded: **9 tests passed**.

Running `./gradlew run --no-daemon` with JDK 21 fetched TfL data and reported **272 stations, 11 lines, and 756 directed segments**. This was a real live API run, not a checked-in fixture. The line count was independently read from the live `/Line/Mode/tube` response. The app answered these HTTP requests:

| Request | Observed result |
| --- | --- |
| `/route?from=King%27s%20Cross%20St.%20Pancras&to=Victoria` | Victoria line direct, 8 estimated minutes, 0 changes |
| `/route?from=Holborn&to=Liverpool%20Street` | Central line direct, 5 estimated minutes, 0 changes |
| `/route?from=Waterloo&to=Canary%20Wharf` | Jubilee line direct, 13 estimated minutes, 0 changes |
| `/route?from=Oxford%20Circus&to=Bond%20Street` | Central line direct, 1 estimated minute, 0 changes |

The King's Cross result is affected by an uncommitted user change present at audit time: `RoutePlanner.kt` breaks equal-duration Dijkstra ties by fewer line changes. I preserved that change and will carry its intent into the compatibility layer. It does not remove the underlying zero-penalty interchange issue.

## Bugs, limitations, and risks found

1. **Interchanges have no time cost.** A line change adds zero seconds/minutes. Distance-derived edge times and parallel tracks can therefore tie, and routes can include pointless changes. The pre-existing tie-break change avoids some such results but does not model transfer walking time.
2. **Dominance filtering is incomplete and scoped too narrowly.** The filter only considers routes already found among the three duration-ranked Yen candidates. It removes a candidate only when another is no slower and has fewer changes; it misses a strictly faster route with the same number of changes. It cannot provide the exact Pareto set.
3. **Neighbour lookup scans every segment.** Each popped state loops over all segments to find outgoing edges, instead of using adjacency lists. The state graph has more states than stations because arrival line matters.
4. **Mutable status fields are part of the domain objects.** `Line.isSuspended` and `Station.isClosed` can change while route searches read them. There is no background status poller currently mutating these fields; disruptions are fetched and displayed separately. If mutation is later wired into status polling, requests can observe a mix of states.
5. **Expected API errors return HTTP 200.** `/route` places error text in a JSON field but does not set a client-error status.
6. **Startup depends on TfL availability.** Failure to fetch the initial line list aborts startup. Individual line sequence failures are caught and skipped, which can silently produce an incomplete graph. There is no last-good snapshot.
7. **Station identity is a cleaned name string.** The loader caches stations by name and the domain model has no TfL ID. Distinct stations with the same name (including Edgware Road and Hammersmith station groups) can be merged; cleaned display names also determine matching.
8. **Times are estimates.** Segment times use straight-line Haversine distance at 33 km/h, rounded to whole minutes with a one-minute floor. They are not timetable running times and omit realistic interchange, wait, dwell, and service variation.
9. **`Route.totalDuration()` is unnecessarily quadratic.** It recursively creates `segments.drop(1)` at each call. A fold/loop is linear.
10. **Yen alternatives use segment-object paths.** Equivalent physical routes on shared track with different line labels appear distinct, and there is no explicit route-identity policy for this multigraph.
11. **Path copying and search instrumentation.** Dijkstra copies the full path (`path + seg`) on relaxations; the API exposes no counts or timings to help explain or measure route computation.
12. **Fuzzy station lookup is ambiguous.** The server selects the first station whose name contains the input, not an exact match or a ranked disambiguation list. The UI may suggest several names but has no stable ID to submit.
13. **Disruptions do not affect routing.** The endpoint fetches current status for display only. The route engine can still recommend a disrupted line. Errors in status fetching become an empty list, indistinguishable from no disruption.
14. **The “Arrive by” and last-service UI is not schedule-backed.** Arrive-by only subtracts the estimated route duration from the selected clock time. Last-service times and Night Tube flags are hard-coded in JavaScript and can be wrong; they must be removed unless backed by reliable service data.
15. **Disruption cache is mutable and unsynchronized.** Concurrent requests can trigger duplicate refreshes, and there is no stale-data timestamp or status stream.
16. **One large server file owns too much.** HTTP routing, JSON DTOs, line colors, route conversion, CSS, HTML, map behavior, and routing presentation live in `Server.kt`.
17. **External runtime assets are implicit dependencies.** Fonts, Leaflet, and map tiles load from public CDNs. There is no local frontend build, CSP, API versioning, request ID, structured logging, or explicit network timeout/retry policy.
18. **Test coverage is narrow.** The 9 passing tests focus on `Route` basics and a small route-ordering example. Extension and model tests are commented out. There are no tests for status constraints, tie rules, multigraph identity, endpoint errors, real TfL ingestion, or browser behavior.
19. **Build setup is not fresh-clone robust in this environment.** `build.sh` has no trailing newline and calls legacy tasks, while Gradle 8.10 is incompatible with the machine's default JDK 25. JDK 21 works. Versions are pinned but old; the rebuild will verify stable versions from official release sources before choosing updates.

## Phased plan

1. Turn the build into a version-catalog Gradle multi-module project and keep the coursework API as a tested adapter.
2. Implement the immutable ID-based graph and deterministic routing engines in a dependency-light core; test against exhaustive small-graph oracles and recorded fixtures.
3. Implement resilient TfL ingestion, identifiers, validation, snapshots, and immutable live-status updates.
4. Build a versioned Ktor API with proper error responses, observability, cache invalidation, and endpoint tests.
5. Build the React/TypeScript interface and tests around the real API and fixture network.
6. Add docs, measured benchmarks, container/CI/deploy configuration, then run the verification tasks that the available environment supports. Any unavailable checks or data will be stated explicitly rather than represented as passing.
