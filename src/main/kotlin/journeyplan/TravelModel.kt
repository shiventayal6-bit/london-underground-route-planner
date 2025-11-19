package journeyplan

// Add your code for modelling public transport networks in this file.

class Station(val name: String) {
  override fun toString(): String {
    return "$name"
  }
}

class Line(val linename: String) {
  override fun toString(): String = "$linename Line"
}
class Segment(val station1: Station, val station2: Station, val line: Line, val time: Int) {
  override fun toString(): String {
    return "$station1 -> $station2 via $line ($time min)"
  }
}
