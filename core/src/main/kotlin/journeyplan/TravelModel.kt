package journeyplan

// Add your code for modelling public transport networks in this file.

class Station(
    val name: String,
    val lat: Double = 0.0,
    val lon: Double = 0.0,
) {
    var isClosed: Boolean = false
        private set

    fun close() {
        isClosed = true
    }

    fun open() {
        isClosed = false
    }

    override fun toString(): String = name
}

class Line(
    val linename: String,
) {
    var isSuspended: Boolean = false
        private set

    fun suspend() {
        isSuspended = true
    }

    fun resume() {
        isSuspended = false
    }

    override fun toString(): String = "$linename Line"
}

class Segment(
    val station1: Station,
    val station2: Station,
    val line: Line,
    val time: Int,
) {
    override fun toString(): String = "$station1 -> $station2 via $line ($time min)"
}
