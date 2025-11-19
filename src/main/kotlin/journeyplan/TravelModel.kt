package journeyplan

class Station(val name: String) {
  override fun toString(): String = name
}

class Line(val linename: String) {
  override fun toString(): String = "$linename Line"
}

class Segment(val station1: Station, val station2: Station, val line: Line, val time: Int) {
  override fun toString(): String = "${station1} -> ${station2} via ${line} (${time} min)"
}

