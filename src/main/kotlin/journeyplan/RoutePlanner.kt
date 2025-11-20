package journeyplan

// Add your code for the route planner in this file.

class SubwayMap(val segments: List<Segment>) {

  fun routesFrom(origin: Station, destination: Station): List<Route> {

    // Recursive helper
    fun helper(current: Station, target: Station, visited: Set<Station>): List<Route> {

      //  Base case: reached destination
      if (current == target) {
        return listOf(Route(emptyList()))
      }

      //  Find all next segments from current that haven't been visited yet
      val nextSegments = segments.filter { it.station1 == current && it.station2 !in visited }

      //  Container for all routes starting from current
      val routes = mutableListOf<Route>()

      //  Recursive step: for each next segment
      for (seg in nextSegments) {
        // Find all routes from the end of this segment to the destination
        val subRoutes = helper(seg.station2, target, visited + current)

        // Prepend the current segment to each sub-route
        for (sub in subRoutes) {
          routes.add(Route(listOf(seg) + sub.segments))
        }
      }
      // Return all routes
      return routes.sortedBy { it.totalDuration() }
    }

    // Start recursion with empty visited set
    return helper(origin, destination, emptySet())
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
