# Interview guide

## 30-second explanation

“I rebuilt a London Tube journey planner around an immutable, ID-based graph. It loads ordered line branches and timetable intervals from TfL, keeps a validated snapshot so it can start offline, and serves a React map UI through a Ktor API. The routing core models the line you arrived on, so interchanges have a real cost. It offers a fastest route, Yen alternatives, and an exact time-versus-changes frontier. I tested the algorithms against exhaustive path enumeration on small random graphs and keep the live-data tests deterministic with recorded TfL fixtures.”

## Two-minute explanation

“The important modelling choice is that a routing node is not just a station. It is a station plus the line you arrived on. Otherwise the search can switch between services for free and return silly routes. The network is immutable and ID-based, and its adjacency is stored in compact integer arrays. Dijkstra runs over that expanded state graph; Yen reuses Dijkstra to generate station-distinct loopless alternatives; and a separate label-setting search returns the exact non-dominated journeys on time and interchange count.

“The TfL module reads ordered route sequences so branches stay separate, then joins adjacent stops using TfL station IDs. It uses timetable interval values where recorded and marks the remaining distance estimates. A validation report checks graph size, connectivity, and isolated stops. The server starts from a bundled or saved snapshot, refreshes in the background, and publishes immutable status snapshots with an atomic reference. Requests read one state once, and the status version is part of the result cache key.

“The web app uses React, strict TypeScript, runtime Zod validation, and MapLibre. It has URL-backed searches, a responsive results panel, live status over SSE, and an under-the-hood view of search counters. The tests include the preserved coursework regression tests, brute-force properties on random graphs, recorded golden journeys, server endpoint tests, and browser tests against a locally controlled map style. Current limits are static timetable costs, mirrored reverse intervals, no station-closure feed, and a public external basemap.”

## Hard questions and model answers

1. **Why is the state `(station, arrival line)`?**  
   Because the cost of an outgoing edge depends on whether it continues the current line. A station-only state loses that information and makes transfers free.

2. **Why Dijkstra instead of BFS?**  
   Edge costs are positive but not equal: run times vary and transfers add a configurable penalty. A binary-heap Dijkstra is the right single-cost search.

3. **What makes Dijkstra correct here?**  
   Every transition cost is positive, and the expanded graph makes transfer cost local to the transition. The first destination state removed from the min-heap therefore has minimum cost.

4. **Why use a binary heap and primitive arrays?**  
   The graph is small but each query can expand station-line states. Primitive distance and parent arrays plus an array-backed heap avoid per-relaxation map and queue-entry boxing.

5. **What is the graph size and search bound?**  
   The recorded snapshot has 272 stations, 11 lines, and 756 directed edges. With the no-line slot there are at most 3,264 states and 9,072 expanded transitions; Dijkstra is `O((S+T) log S)`.

6. **How are ties handled?**  
   The heap orders by time, changes, state index, then insertion order. Graph IDs and adjacency order are stable. Route alternatives use time, changes, station sequence, and then line IDs where a line tie remains.

7. **How does Yen's algorithm work here?**  
   It takes each edge position in the last accepted path as a spur point, blocks the next edge of accepted paths sharing that root, blocks earlier root stations, and searches the remaining graph for the cheapest spur.

8. **What does “different alternative” mean on shared track?**  
   Identity is the station sequence. A path that changes only its line label over identical station stops is not a meaningful alternative to the user, so it is deduplicated.

9. **How do you keep Yen paths loopless when states include lines?**  
   A cheapest expanded-state path can revisit a physical station on a different line. The spur helper detects a repeated station and branches by blocking cycle edges until it finds a station-simple candidate. This can add many Dijkstra runs in adversarial graphs.

10. **What is the bound for Yen in this implementation?**  
    Ordinary Yen needs up to `K × pathLength` spur searches. Here a spur may run extra searches for physical-station cycles, so I describe the cost as `O(KℓRD)`, with `R` the number of loopless repair searches; its worst case can be exponential.

11. **How is Pareto dominance defined?**  
    A journey dominates another when it is no slower and has no more interchanges, with at least one strict improvement. Anything not dominated is kept.

12. **Why not combine time and transfers into one weighted score?**  
    A weighted score can hide a non-dominated option and depends on an arbitrary conversion rate. The Pareto mode returns the actual trade-offs; the 180-second transfer cost is used for route time, not to erase the change-count dimension.

13. **Why cap interchanges at eight?**  
    It bounds the search state frontier and excludes itineraries with an unhelpful number of changes. It is an API/model limit, not a claim about all possible rail journeys.

14. **How was algorithm correctness tested?**  
    Test-only exhaustive simple-path enumeration acts as an oracle on seeded small graphs. The properties compare shortest cost, the first K station-distinct paths, and the Pareto frontier, then check looplessness and status constraints.

15. **Why use TfL IDs instead of station names?**  
    Names are presentation values and can collide. TfL station IDs preserve distinct facilities such as the two Hammersmith stations, while line membership helps present interchanges.

16. **Where do edge times come from?**  
    A median of adjacent-stop intervals from recorded TfL timetable responses when available. In the fixture, 728/756 directed edges (96.3%) have those values; the rest are marked distance estimates.

17. **Are those real predicted journey times?**  
    They are static edge costs, not departure-time predictions. Reverse edges mirror outbound samples and the model has no headways, timetable waiting, dwell-time distribution, fares, or live train positions.

18. **What happens when TfL is down at startup?**  
    The server loads the disk snapshot, then the bundled snapshot. It becomes ready and marks data stale; refresh failures keep the last good copy and expose a stale-data message.

19. **How do you avoid a status race?**  
    Network and status are immutable. The poller builds a new complete state and atomically swaps it; every request captures one reference once and routes against it.

20. **How does cache invalidation work?**  
    The key includes network snapshot time and status version, plus all query options. A status update creates a different key, so an old answer cannot be served under the new status.

21. **Why use SSE instead of WebSockets?**  
    Status only flows from server to browser; journey requests already use HTTP. SSE gives browser reconnect behavior without adding a bidirectional protocol.

22. **What do the HTTP error codes mean?**  
    Invalid query parameters produce 400, unknown stations 404, an impossible constrained journey 422, and missing network data 503. Error bodies use the problem JSON content type.

23. **How would you extend this to the whole UK rail network?**  
    Add a separate feed adapter and richer station/transfer model, preserve immutable snapshot publication, and model time-dependent timetable edges. I would benchmark and validate each operator's identity and topology before reusing the Tube assumptions.

24. **How would you serve millions of users?**  
    First measure real traffic and cache hit rates. Then scale stateless API instances behind a load balancer, distribute a versioned snapshot, move rate limiting and cache to shared infrastructure if needed, and use queue/concurrency limits so CPU-heavy Pareto searches cannot starve requests.

25. **How would real-time train positions change the design?**  
    Positions alone need map matching and a freshness model. To make them affect route advice, I would add a separate time-dependent service layer and keep the static topology snapshot immutable; each query would need a consistent version of both inputs.
