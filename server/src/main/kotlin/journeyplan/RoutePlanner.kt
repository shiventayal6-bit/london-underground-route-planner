package journeyplan

import java.util.PriorityQueue

// Add your code for the route planner in this file.

class SubwayMap(val segments: List<Segment>) {

  /** Returns every unique station that appears in at least one segment. */
  fun stations(): Set<Station> =
    segments.flatMapTo(mutableSetOf()) { listOf(it.station1, it.station2) }


  fun routesFrom(
    origin: Station,
    destination: Station,
    sortBy: (Route) -> Int = { it.totalDuration() }
  ): List<Route> {

    // --- Yen's k-Shortest Paths algorithm ---
    //
    // Finds up to K simple (loop-free) paths ordered by total duration, then
    // re-sorts the final list by the caller's sortBy function.
    //
    // Why Yen's rather than plain Dijkstra:
    //   Plain Dijkstra finds only the single cheapest path. Yen's runs K
    //   modified Dijkstra calls, each time blocking edges/nodes to force the
    //   search to deviate from already-found paths, yielding the next-best
    //   alternative. Complexity is O(K · V · (E + V log V)) — far better than
    //   enumerating all exponentially many simple paths.
    //
    // Note: sortBy takes a complete Route, so it cannot be used as a Dijkstra
    // edge weight (partial paths don't have a final score yet). Duration is
    // used internally; sortBy is applied once all K paths are assembled.

    val K = 3  // maximum number of routes to return

    // ── Inner Dijkstra ────────────────────────────────────────────────────────
    // Finds the single cheapest path from source to target, respecting:
    //   • suspended lines and closed-station interchange rules (from Steps 1–2)
    //   • blockedEdges and blockedNodes supplied by the Yen's outer loop
    // Returns the ordered segment list, or null if no path exists.
    fun dijkstra(
      source: Station,
      target: Station,
      blockedEdges: Set<Segment>,
      blockedNodes: Set<Station>,
      arrivalLineAtSource: Line?
    ): List<Segment>? {

      // State = (station, arrivalLine): two arrivals at the same station via
      // different lines are distinct because closed stations restrict exits.
      data class State(val station: Station, val arrivalLine: Line?)
      // Entry carries both cost and changes so ties in cost are broken by fewest changes.
      data class Entry(val cost: Int, val changes: Int, val state: State, val path: List<Segment>)

      val queue    = PriorityQueue<Entry>(compareBy({ it.cost }, { it.changes }))
      // bestCost tracks (cost, changes) so a same-cost path with fewer changes can supersede.
      val bestCost = mutableMapOf<State, Pair<Int, Int>>()

      val start = State(source, arrivalLineAtSource)
      queue.add(Entry(0, 0, start, emptyList()))
      bestCost[start] = Pair(0, 0)

      while (queue.isNotEmpty()) {
        val (cost, changes, state, path) = queue.poll()
        val (current, arrivalLine) = state

        // Stale-entry check: skip if a better-or-equal (cost, changes) already settled.
        val best = bestCost[state]
        if (best != null && (cost > best.first || (cost == best.first && changes > best.second))) continue
        // Goal check: cheapest path (fewest changes on ties) to target is now known.
        if (current == target) return path

        for (seg in segments) {
          if (seg.station1 != current)                                    continue
          if (seg in blockedEdges)                                        continue
          if (seg.station2 in blockedNodes)                               continue
          if (seg.line.isSuspended)                                       continue
          // Closed station: no line change allowed (null arrivalLine = origin, unrestricted).
          if (arrivalLine != null && current.isClosed && seg.line != arrivalLine) continue

          val nextState  = State(seg.station2, seg.line)
          val newCost    = cost + seg.time
          val newChanges = changes + if (arrivalLine != null && seg.line != arrivalLine) 1 else 0

          // Relaxation: enqueue if strictly cheaper, or same cost with fewer changes.
          val prev = bestCost[nextState]
          if (prev == null || newCost < prev.first || (newCost == prev.first && newChanges < prev.second)) {
            bestCost[nextState] = Pair(newCost, newChanges)
            queue.add(Entry(newCost, newChanges, nextState, path + seg))
          }
        }
      }
      return null  // no path exists under the current constraints
    }

    // ── Yen's outer loop ──────────────────────────────────────────────────────
    // confirmed    – paths accepted as the i-th shortest, in duration order.
    // candidates   – spur paths found this iteration, not yet ranked.
    // candidateSet – mirrors candidates for O(1) duplicate detection.
    val confirmed    = mutableListOf<List<Segment>>()
    val candidates   = mutableListOf<List<Segment>>()
    val candidateSet = mutableSetOf<List<Segment>>()

    // Seed: find the single shortest path to start the iteration.
    val first = dijkstra(origin, destination, emptySet(), emptySet(), null)
      ?: return emptyList()
    confirmed.add(first)

    for (k in 1 until K) {
      val prevPath = confirmed[k - 1]

      // For each node along the previous path, try branching off from it.
      for (i in prevPath.indices) {
        val spurNode = prevPath[i].station1
        // rootPath is the prefix shared between prevPath and the new candidate.
        val rootPath = prevPath.take(i)

        // Block every edge that any confirmed path uses to leave spurNode after
        // the same rootPath — without this we would rediscover existing paths.
        val blockedEdges: Set<Segment> = confirmed
          .filter  { it.size > i && it.take(i) == rootPath }
          .mapTo(mutableSetOf()) { it[i] }

        // Remove all intermediate root-path nodes so the spur can't loop back.
        val blockedNodes: Set<Station> = rootPath.mapTo(mutableSetOf()) { it.station1 }

        // Carry the arrival-line context from the root path into the spur search.
        val arrivalAtSpur: Line? = rootPath.lastOrNull()?.line

        val spurPath = dijkstra(spurNode, destination, blockedEdges, blockedNodes, arrivalAtSpur)
        if (spurPath != null) {
          val totalPath = rootPath + spurPath
          // Only add genuinely new paths.
          if (totalPath !in confirmed && totalPath !in candidateSet) {
            candidates.add(totalPath)
            candidateSet.add(totalPath)
          }
        }
      }

      if (candidates.isEmpty()) break  // no more simple paths exist

      // Promote the cheapest candidate (by duration) to the confirmed list.
      val next = candidates.minByOrNull { path -> path.sumOf { it.time } }!!
      candidates.remove(next)
      candidateSet.remove(next)
      confirmed.add(next)
    }

    // Wrap in Route objects, remove dominated routes, then apply sort.
    // A route is removed if another route exists with duration <= its duration
    // AND strictly fewer changes — it offers nothing the better route doesn't.
    // This keeps routes that trade off against each other (e.g. faster but more
    // changes, vs slower but fewer changes) while discarding routes that are
    // equal in speed but worse in changes.
    val routes = confirmed.map { Route(it) }
    val nonDominated = routes.filter { candidate ->
      routes.none { other ->
        other !== candidate &&
          other.totalDuration() <= candidate.totalDuration() &&
          other.totalChanges() < candidate.totalChanges()
      }
    }
    return nonDominated.sortedBy { sortBy(it) }
  }
}
class Route(val segments: List<Segment>) {

  override fun toString(): String {
    if (segments.isEmpty()) return "No segments (already at destination)"

    val origin = segments.first().station1
    val destination = segments.last().station2

    val header = "$origin to $destination - ${totalDuration()} minutes, ${totalChanges()} changes"
    val lines = mutableListOf<String>()
    var currentstart = segments.first().station1
    var currentend = segments.first().station2
    var currentline = segments.first().line

    for (i in 1 until segments.size) {
      val seg = segments[i]

      if (currentline == seg.line) {
        currentend = seg.station2
      } else {
        lines.add("- $currentstart to $currentend by $currentline")
        currentstart = seg.station1
        currentend = seg.station2
        currentline = seg.line
      }
    }
    lines.add("- $currentstart to $currentend by $currentline")
    return header + "\n" + lines.joinToString("\n")
  }

  fun totalDuration(): Int {
    if (segments.isEmpty()) return 0

    val firstSeg = segments[0]
    val restRoute = Route(segments.drop(1))

    return firstSeg.time + restRoute.totalDuration()
  }
  fun totalChanges(): Int {
    if (segments.size <= 1) return 0  // 0 or 1 segment → no changes

    var changes = 0

    // Look at adjacent pairs
    for (i in 0 until segments.size - 1) {
      if (segments[i].line != segments[i + 1].line) {
        changes++  // increment when the line changes
      }
    }

    return changes
  } 
}
