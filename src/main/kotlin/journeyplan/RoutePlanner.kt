package journeyplan

class SubwayMap(val segments: List<Segment>) {

  fun routesFrom(origin: Station, destination: Station): List<Route> {

    fun helper(current: Station, target: Station, visited: Set<Station>): List<Route> {
      if (current == target) return listOf(Route(emptyList()))

      val nextSegments = segments.filter { it.station1 == current && it.station2 !in visited }
      val routes = mutableListOf<Route>()

      for (seg in nextSegments) {
        val subRoutes = helper(seg.station2, target, visited + current)
        for (sub in subRoutes) {
          routes.add(Route(listOf(seg) + sub.segments))
        }
      }

      return routes
    }

    return helper(origin, destination, emptySet()).sortedBy { it.totalDuration() }
  }
}

class Route(val segments: List<Segment>) {

  override fun toString(): String {
    if (segments.isEmpty()) return "No segments (already at destination)"

    val origin = segments.first().station1
    val destination = segments.last().station2
    val header = "$origin to $destination - ${totalDuration()} minutes, ${totalChanges()} changes"
    val segmentLines = segments.joinToString("\n") { "- ${it.station1} to ${it.station2} by ${it.line}" }

    return "$header\n$segmentLines"
  }

  fun totalDuration(): Int {
    if (segments.isEmpty()) return 0
    val firstSeg = segments[0]
    val restRoute = Route(segments.drop(1))
    return firstSeg.time + restRoute.totalDuration()
  }

  fun totalChanges(): Int {
    if (segments.size <= 1) return 0

    var changes = 0
    for (i in 0 until segments.size - 1) {
      if (segments[i].line != segments[i + 1].line) changes++
    }
    return changes
  }
}





