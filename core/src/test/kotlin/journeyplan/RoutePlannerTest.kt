package journeyplan

import org.junit.Test
import kotlin.test.assertEquals

class RoutePlannerTest {
    val northernLine = Line("Northern")
    val victoriaLine = Line("Victoria")
    val centralLine = Line("Central")

    val highgate = Station("Highgate")
    val archway = Station("Archway")
    val tufnellPark = Station("Tufnell Park")
    val kentishTown = Station("Kentish Town")
    val camden = Station("Camden Town")
    val euston = Station("Euston")
    val warrenStreet = Station("Warren Street")
    val oxfordCircus = Station("Oxford Circus")
    val bondStreet = Station("Bond Street")

    val tufnellParkToHighgate =
        Route(
            listOf(
                Segment(tufnellPark, archway, northernLine, 3),
                Segment(archway, highgate, northernLine, 3),
            ),
        )

    val highgateToOxfordCircus =
        Route(
            listOf(
                Segment(highgate, archway, northernLine, 3),
                Segment(archway, kentishTown, northernLine, 3),
                Segment(kentishTown, camden, northernLine, 3),
                Segment(camden, euston, northernLine, 3),
                Segment(euston, warrenStreet, victoriaLine, 3),
                Segment(warrenStreet, oxfordCircus, victoriaLine, 3),
            ),
        )

    val camdenToBondStreet =
        Route(
            listOf(
                Segment(camden, euston, northernLine, 3),
                Segment(euston, warrenStreet, victoriaLine, 3),
                Segment(warrenStreet, oxfordCircus, victoriaLine, 3),
                Segment(oxfordCircus, bondStreet, centralLine, 2),
            ),
        )

    @Test
    fun `can calculate number of changes`() {
        assertEquals(0, tufnellParkToHighgate.totalChanges())
        assertEquals(1, highgateToOxfordCircus.totalChanges())
        assertEquals(2, camdenToBondStreet.totalChanges())
    }

    @Test
    fun `can calculate total duration`() {
        assertEquals(6, tufnellParkToHighgate.totalDuration())
        assertEquals(18, highgateToOxfordCircus.totalDuration())
        assertEquals(11, camdenToBondStreet.totalDuration())
    }

    @Test
    fun `toString omits calling points`() {
        assertEquals(
"""
Tufnell Park to Highgate - 6 minutes, 0 changes
- Tufnell Park to Highgate by Northern Line
""".trimIndent(),
            tufnellParkToHighgate.toString(),
        )
    }

    @Test
    fun `toString shows changes`() {
        assertEquals(
"""
Highgate to Oxford Circus - 18 minutes, 1 changes
- Highgate to Euston by Northern Line
- Euston to Oxford Circus by Victoria Line
""".trimIndent(),
            highgateToOxfordCircus.toString(),
        )
    }

    val lineA = Line("LineA")
    val lineB = Line("LineB")

    val s1 = Station("S1")
    val s2 = Station("S2")
    val s3 = Station("S3")
    val s4 = Station("S4")
    val s5 = Station("S5")

    val routeSingleSegment = Route(listOf(Segment(s1, s2, lineA, 5)))

    val routeSameLine =
        Route(
            listOf(
                Segment(s1, s2, lineA, 5),
                Segment(s2, s3, lineA, 3),
                Segment(s3, s4, lineA, 2),
            ),
        )

    val routeWithChanges =
        Route(
            listOf(
                Segment(s1, s2, lineA, 5),
                Segment(s2, s3, lineB, 4),
                Segment(s3, s4, lineA, 2),
            ),
        )

    val emptyRoute = Route(emptyList())

    @Test
    fun `single segment route`() {
        assertEquals(5, routeSingleSegment.totalDuration())
        assertEquals(0, routeSingleSegment.totalChanges())
        assertEquals(
            "S1 to S2 - 5 minutes, 0 changes\n- S1 to S2 by LineA Line",
            routeSingleSegment.toString(),
        )
    }

    @Test
    fun `multi segment same line`() {
        assertEquals(10, routeSameLine.totalDuration())
        assertEquals(0, routeSameLine.totalChanges())
    }

    @Test
    fun `multi segment with line changes`() {
        assertEquals(11, routeWithChanges.totalDuration())
        assertEquals(2, routeWithChanges.totalChanges())
    }

    @Test
    fun `empty route`() {
        assertEquals(0, emptyRoute.totalDuration())
        assertEquals(0, emptyRoute.totalChanges())
        assertEquals("No segments (already at destination)", emptyRoute.toString())
    }

    @Test
    fun `routesFrom returns sorted routes`() {
        val segments =
            listOf(
                Segment(s1, s2, lineA, 2),
                Segment(s2, s3, lineA, 2),
                Segment(s1, s3, lineB, 5),
            )
        val map = SubwayMap(segments)
        val routes = map.routesFrom(s1, s3)
        assertEquals(2, routes.size)
        assertEquals(4, routes[0].totalDuration()) // quickest route first
        assertEquals(5, routes[1].totalDuration()) // slower route second
    }
}
