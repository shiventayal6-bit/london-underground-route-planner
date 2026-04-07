package journeyplan

fun main() {
  println("Fetching London Underground data from the TfL API...")

  val map = try {
    londonUnderground()
  } catch (e: Exception) {
    System.err.println("Failed to load TfL data: ${e.message}")
    return
  }

  println("Loaded ${map.segments.size} segments across ${map.stations().size} stations.")
  val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
  println("Server running at http://localhost:$port  (press Ctrl+C to stop)")

  startServer(map)
}
