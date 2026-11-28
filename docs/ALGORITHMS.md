# Routing algorithms

## Intuition: why the state includes the arrival line

A station-only graph cannot tell whether a train is already on the line used by the next edge. That makes an interchange look free. The search state is `(station, arrival line)`; the origin has a special `no line` state.

```text
                 Blue line
             ┌───────────────┐
Origin ──────┤ King's Cross  ├──── Victoria
             └───────────────┘
                    │
              Northern line
```

Arriving at King's Cross on Blue and leaving on Blue adds only the next edge's run time. Arriving on Northern and leaving on Blue adds the run time plus the configured interchange penalty. The default penalty is 180 seconds. It is a transparent product assumption, not a measured TfL transfer time; callers may set 0–1,800 seconds.

The graph stores `runSeconds` on directed edges. Same-line travel costs those seconds. A line change costs `runSeconds + interchangePenaltySeconds`. Suspended lines are excluded. A closed station can be passed through on the line already being used, but cannot be used to change lines. The origin may be closed.

## Dense graph and deterministic order

`Network` sorts stations and lines by stable TfL ID and stores outgoing edges in CSR-style integer arrays. A state index is `stationIndex * (lineCount + 1) + arrivalLineSlot`; the extra slot represents no line. Each adjacency list is ordered by destination station ID, line ID, run time, then source edge order.

The binary heap orders labels by total seconds, then number of changes, state index, and insertion order. Journey alternatives order by seconds, changes, station-ID sequence, then line-ID sequence where needed. Thus equal-cost queries are repeatable for the same snapshot. A status update can of course change the answer.

## Dijkstra: one fastest journey

Dijkstra settles the least-cost state first, skips stale heap entries, and stops as soon as a destination state is settled. Distances, change counts, parent states, and parent edge IDs use primitive arrays. The heap is also array-backed. This is the single-route engine and the inner shortest-path operation used by Yen's algorithm.

Let `V` be stations, `E` directed edges, `M` lines, and `S = V(M + 1)` expanded states. The expanded graph has at most `T = E(M + 1)` transitions because each arrival-line state can inspect each outgoing edge. With a binary heap, time is `O((S + T) log S)` and space is `O(S + T)` for heap entries and graph storage. A single query's distance/parent arrays use `O(S)`.

## Yen: K station-distinct alternatives

Yen first finds the cheapest path. For each spur point on the most recently accepted path, it keeps the shared root prefix, blocks the next edge used by an already accepted path with that same root, and blocks earlier root stations. A Dijkstra search from the spur produces a candidate. The least candidate is accepted, and the process repeats up to K alternatives.

The graph is a multigraph: two services can connect the same pair of stations. We define an alternative's identity as its **station sequence**, so changing only the line label on shared track does not create a fake extra choice. If the cheapest state-graph path revisits a physical station after changing lines, the spur search branches by blocking cycle edges until it finds a station-simple candidate. Returned paths therefore do not repeat a station.

For ordinary Yen with path length `ℓ ≤ V`, at most `Kℓ` spur searches are needed. If one shortest-path search costs `D = O((V(M+1) + E(M+1)) log(V(M+1)))`, the usual bound is `O(KℓD)` plus candidate-heap and path-copy work; space is `O(Kℓ + V(M+1) + E)` for candidate paths, search arrays, and the graph. This implementation may run extra Dijkstra searches to remove physical station cycles. If `R` is the maximum such searches per spur, its practical upper expression is `O(Kℓ R D)`; cycle-edge blocking can branch over many combinations, so `R` has an exponential worst case. `K ≤ 10` is enforced at the API.

## Pareto search: exact time/change trade-offs

The trade-off engine keeps a bag of labels at every expanded state. A label stores `(seconds, interchanges, path)`. Label A dominates B exactly when A is no slower and has no more changes, with at least one strict improvement. Dominated labels are discarded; labels over the configured interchange cap (default 8) are not expanded. Destination labels are filtered with the same rule and duplicate `(time, changes)` points collapse to one deterministic path.

Example:

```text
Direct path:          9 minutes, 0 changes
Faster transfer path: 7 minutes, 1 change
```

Neither option dominates the other, so both belong on the exact Pareto frontier. The UI labels the extremes “Fastest” and “Fewest changes”, and intermediate points “Trade-off”.

With `C` as the maximum changes and `M` lines, an expanded state has at most `C+1` active non-dominated labels because changes are integers and only the least-time label for each count can remain active. There are `S=V(M+1)` states and at most `T=E(M+1)` outgoing transitions. At most `G=O(T(C+1))` labels can be generated; heap work is `O(G log G)`. Relaxation also checks existing labels at the destination state. The current implementation retains inactive labels in each state's list until the query ends, so the conservative worst-case comparison cost is `O(G²)`; path copies add up to `O(Gℓ)`. Space is `O(S + Gℓ)` including paths. The cap keeps the active frontier bounded but does not guarantee a small number of generated paths.

## When to use each

- **Dijkstra** answers one fastest route with minimal search overhead.
- **Yen** gives a small set of loopless, station-distinct alternatives ordered by time.
- **Pareto** gives the exact set of non-dominated time/change choices up to the interchange cap. It is the default UI mode because it exposes the cost of avoiding changes.

## Network size used for these bounds

The recorded TfL snapshot has `V = 272` stations, `M = 11` lines, and `E = 756` directed edges (`378` undirected adjacent-stop pairs). Thus the expanded state array has at most `272 × 12 = 3,264` states, and the transition upper bound is `756 × 12 = 9,072` per unconstrained search. Suspensions, closures, and the selected arrival line reduce reachable transitions.
