package journeyplan.core

import java.util.PriorityQueue

enum class RoutingAlgorithm {
    DIJKSTRA,
    YEN_K_SHORTEST,
    PARETO_LABEL_SETTING,
}

data class RouteQuery(
    val origin: StationId,
    val destination: StationId,
    val k: Int = 3,
    val interchangePenaltySeconds: Int = 180,
    val maxInterchanges: Int = 8,
    val avoidLines: Set<LineId> = emptySet(),
)

data class JourneyLeg(
    val line: LineId,
    val stationIds: List<StationId>,
    val runSeconds: Long,
    val transferPenaltySeconds: Long,
) {
    val from: StationId get() = stationIds.first()
    val to: StationId get() = stationIds.last()
    val stopCount: Int get() = stationIds.size - 1
    val durationSeconds: Long get() = runSeconds + transferPenaltySeconds
}

data class Journey(
    val stationIds: List<StationId>,
    val edgeIds: List<Int>,
    val legs: List<JourneyLeg>,
    val totalSeconds: Long,
    val interchanges: Int,
)

data class RoutingStats(
    val algorithm: RoutingAlgorithm,
    val settledStates: Int,
    val dijkstraRuns: Int,
    val generatedCandidates: Int,
)

sealed interface RoutingOutcome {
    data class Found(
        val journeys: List<Journey>,
        val stats: RoutingStats,
    ) : RoutingOutcome

    data class NoRoute(
        val stats: RoutingStats,
    ) : RoutingOutcome

    data class InvalidQuery(
        val code: String,
        val detail: String,
    ) : RoutingOutcome
}

/** Deterministic routing over an immutable [Network] and one [NetworkStatus] snapshot. */
object RoutingEngine {
    private const val DEFAULT_MAX_INTERCHANGES = 8
    private const val MAX_K = 10
    private const val MAX_PENALTY_SECONDS = 1_800
    private const val MIN_HEAP_CAPACITY = 16
    private const val INITIAL_HEAP_EDGE_DIVISOR = 4

    /** Returns the deterministic minimum-time journey using one Dijkstra search. */
    fun shortest(
        network: Network,
        status: NetworkStatus,
        query: RouteQuery,
    ): RoutingOutcome {
        val validation = validate(network, query, requireK = false)
        if (validation != null) return validation
        val origin =
            network.stationIndex(query.origin)
                ?: return RoutingOutcome.InvalidQuery("unknown_origin", "Origin station was not found.")
        val destination =
            network.stationIndex(query.destination)
                ?: return RoutingOutcome.InvalidQuery("unknown_destination", "Destination station was not found.")
        if (origin == destination) {
            val journey = makeJourney(network, origin, intArrayOf(), query.interchangePenaltySeconds)
            return RoutingOutcome.Found(listOf(journey), RoutingStats(RoutingAlgorithm.DIJKSTRA, 1, 0, 0))
        }

        val searches = SearchCounter()
        val context = SearchContext(network, status, query, searches, DijkstraWorkspace(network))
        val path =
            dijkstra(
                context = context,
                source = origin,
                destination = destination,
                arrivalLine = NO_LINE,
                blockedEdges = BooleanArray(network.edges.size),
                blockedStations = BooleanArray(network.stations.size),
            ) ?: return RoutingOutcome.NoRoute(searches.stats(RoutingAlgorithm.DIJKSTRA, 0))
        return RoutingOutcome.Found(
            listOf(makeJourney(network, origin, path, query.interchangePenaltySeconds)),
            searches.stats(RoutingAlgorithm.DIJKSTRA, 0),
        )
    }

    fun alternatives(
        network: Network,
        status: NetworkStatus,
        query: RouteQuery,
    ): RoutingOutcome {
        val validation = validate(network, query, requireK = true)
        if (validation != null) return validation
        val origin =
            network.stationIndex(query.origin) ?: return RoutingOutcome.InvalidQuery("unknown_origin", "Origin station was not found.")
        val destination =
            network.stationIndex(query.destination)
                ?: return RoutingOutcome.InvalidQuery("unknown_destination", "Destination station was not found.")

        if (origin == destination) {
            val journey = makeJourney(network, origin, intArrayOf(), query.interchangePenaltySeconds)
            return RoutingOutcome.Found(listOf(journey), RoutingStats(RoutingAlgorithm.YEN_K_SHORTEST, 1, 0, 0))
        }

        val searches = SearchCounter()
        val context = SearchContext(network, status, query, searches, DijkstraWorkspace(network))
        val firstPath =
            dijkstra(
                context = context,
                source = origin,
                destination = destination,
                arrivalLine = NO_LINE,
                blockedEdges = BooleanArray(network.edges.size),
                blockedStations = BooleanArray(network.stations.size),
            ) ?: return RoutingOutcome.NoRoute(searches.stats(RoutingAlgorithm.YEN_K_SHORTEST, 0))

        val acceptedPaths = mutableListOf(firstPath)
        val resultPaths = mutableListOf(firstPath)
        val resultIdentities = mutableSetOf(pathIdentity(network, origin, firstPath))
        val candidates = PriorityQueue<PathCandidate>(PATH_CANDIDATE_COMPARATOR)
        val candidateEdgePaths = mutableSetOf<EdgePathKey>(EdgePathKey(firstPath.toList()))
        var generatedCandidates = 0

        while (resultPaths.size < query.k) {
            val previousPath = acceptedPaths.last()
            val previousStations = pathStations(network, origin, previousPath)

            for (spurIndex in previousPath.indices) {
                val root = previousPath.copyOfRange(0, spurIndex)
                val spurStation = network.stationIndex(previousStations[spurIndex]) ?: continue
                val rootStations = previousStations.take(spurIndex + 1)
                val blockedEdges = BooleanArray(network.edges.size)

                acceptedPaths.forEach { path ->
                    if (path.size > spurIndex && path.copyOfRange(0, spurIndex).contentEquals(root)) {
                        blockedEdges[path[spurIndex]] = true
                    }
                }

                val blockedStations = BooleanArray(network.stations.size)
                rootStations.dropLast(1).forEach { id -> network.stationIndex(id)?.let { blockedStations[it] = true } }
                val arrivalLine = if (root.isEmpty()) NO_LINE else network.edgeLine(root.last())
                val spurPath =
                    dijkstra(
                        context = context,
                        source = spurStation,
                        destination = destination,
                        arrivalLine = arrivalLine,
                        blockedEdges = blockedEdges,
                        blockedStations = blockedStations,
                    ) ?: continue

                val combined = root + spurPath
                if (!isLoopless(network, origin, combined)) continue
                val identity = pathIdentity(network, origin, combined)
                val edgePathKey = EdgePathKey(combined.toList())
                if (edgePathKey in candidateEdgePaths) continue
                candidateEdgePaths += edgePathKey
                val metrics = pathMetrics(network, combined, query.interchangePenaltySeconds)
                val lineTieKey = combined.map { network.edges[it].line }
                candidates += PathCandidate(combined, identity, metrics.first, metrics.second, lineTieKey)
                generatedCandidates++
            }

            val next = candidates.poll() ?: break
            acceptedPaths += next.edgeIds
            if (resultIdentities.add(next.identity)) resultPaths += next.edgeIds
        }

        val journeys =
            resultPaths
                .map { makeJourney(network, origin, it, query.interchangePenaltySeconds) }
        return RoutingOutcome.Found(
            journeys,
            searches.stats(RoutingAlgorithm.YEN_K_SHORTEST, generatedCandidates),
        )
    }

    fun pareto(
        network: Network,
        status: NetworkStatus,
        query: RouteQuery,
    ): RoutingOutcome {
        val validation = validate(network, query, requireK = false)
        if (validation != null) return validation
        val origin =
            network.stationIndex(query.origin) ?: return RoutingOutcome.InvalidQuery("unknown_origin", "Origin station was not found.")
        val destination =
            network.stationIndex(query.destination)
                ?: return RoutingOutcome.InvalidQuery("unknown_destination", "Destination station was not found.")

        if (origin == destination) {
            val journey = makeJourney(network, origin, intArrayOf(), query.interchangePenaltySeconds)
            return RoutingOutcome.Found(listOf(journey), RoutingStats(RoutingAlgorithm.PARETO_LABEL_SETTING, 1, 0, 0))
        }

        val lineSlots = network.lines.size + 1
        val stateCount = network.stations.size * lineSlots
        val labelsByState = Array(stateCount) { mutableListOf<ParetoLabel>() }
        val queue = PriorityQueue(PARETO_LABEL_COMPARATOR)
        var nextLabelId = 0
        var insertionOrder = 0L
        var settled = 0
        var generated = 0
        val startState = stateId(origin, NO_LINE, lineSlots)
        val start = ParetoLabel(nextLabelId++, startState, 0L, 0, intArrayOf(), insertionOrder++)
        labelsByState[startState] += start
        queue += start

        while (queue.isNotEmpty()) {
            val current = queue.poll()
            if (!current.active) continue
            settled++
            val stationIndex = current.state / lineSlots
            val arrivalSlot = current.state % lineSlots
            val arrivalLine = if (arrivalSlot == network.lines.size) NO_LINE else arrivalSlot
            if (stationIndex == destination) continue

            for (adjacencyIndex in network.outgoingEdgeStart(stationIndex) until network.outgoingEdgeEnd(stationIndex)) {
                val edgeIndex = network.outgoingEdgeAt(adjacencyIndex)
                val edge = network.edges[edgeIndex]
                val lineIndex = network.edgeLine(edgeIndex)
                val nextStation = network.edgeTo(edgeIndex)
                if (edge.line in status.suspendedLines || edge.line in query.avoidLines) continue
                if (nextStation == stationIndex || network.stationIndex(edge.to) == null) continue
                if (arrivalLine != NO_LINE &&
                    arrivalLine != lineIndex &&
                    network.stations[stationIndex].id in status.closedStations
                ) {
                    continue
                }

                val changedLine = arrivalLine != NO_LINE && arrivalLine != lineIndex
                val changes = current.changes + if (changedLine) 1 else 0
                if (changes > query.maxInterchanges) continue
                val nextId = network.stationId(nextStation)
                if (pathStations(network, origin, current.edgeIds).contains(nextId)) continue

                val transferSeconds = if (changedLine) query.interchangePenaltySeconds.toLong() else 0L
                val seconds = current.seconds + edge.runSeconds + transferSeconds
                val state = stateId(nextStation, lineIndex, lineSlots)
                val existing = labelsByState[state]
                if (existing.any { it.active && dominatesOrEquals(it.seconds, it.changes, seconds, changes) }) continue

                existing
                    .filter { it.active && dominatesOrEquals(seconds, changes, it.seconds, it.changes) }
                    .forEach { it.active = false }
                val path = current.edgeIds + edgeIndex
                val candidate = ParetoLabel(nextLabelId++, state, seconds, changes, path, insertionOrder++)
                existing += candidate
                queue += candidate
                generated++
            }
        }

        val destinationLabels =
            labelsByState.indices
                .filter { it / lineSlots == destination }
                .flatMap { state -> labelsByState[state].filter { it.active } }
        val journeys =
            destinationLabels
                .filter { candidate ->
                    destinationLabels.none { other ->
                        other.id != candidate.id &&
                            dominatesOrEquals(other.seconds, other.changes, candidate.seconds, candidate.changes) &&
                            (other.seconds < candidate.seconds || other.changes < candidate.changes)
                    }
                }.map { makeJourney(network, origin, it.edgeIds, query.interchangePenaltySeconds) }
                .groupBy { it.totalSeconds to it.interchanges }
                .values
                .mapNotNull { samePoint -> samePoint.minWithOrNull(JOURNEY_COMPARATOR) }
                .sortedWith(JOURNEY_COMPARATOR)

        val stats = RoutingStats(RoutingAlgorithm.PARETO_LABEL_SETTING, settled, 0, generated)
        return if (journeys.isEmpty()) RoutingOutcome.NoRoute(stats) else RoutingOutcome.Found(journeys, stats)
    }

    private fun validate(
        network: Network,
        query: RouteQuery,
        requireK: Boolean,
    ): RoutingOutcome.InvalidQuery? {
        if (query.interchangePenaltySeconds !in 0..MAX_PENALTY_SECONDS) {
            return RoutingOutcome.InvalidQuery(
                "invalid_interchange_penalty",
                "Interchange penalty must be between 0 and $MAX_PENALTY_SECONDS seconds.",
            )
        }
        if (query.maxInterchanges !in 0..DEFAULT_MAX_INTERCHANGES) {
            return RoutingOutcome.InvalidQuery(
                "invalid_interchange_cap",
                "Maximum interchanges must be between 0 and $DEFAULT_MAX_INTERCHANGES.",
            )
        }
        if (requireK && query.k !in 1..MAX_K) {
            return RoutingOutcome.InvalidQuery("invalid_k", "K must be between 1 and $MAX_K.")
        }
        val unknownAvoided = query.avoidLines - network.lines.map { it.id }.toSet()
        if (unknownAvoided.isNotEmpty()) {
            return RoutingOutcome.InvalidQuery("unknown_avoided_line", "One or more avoided line IDs are unknown.")
        }
        if (query.origin !in network.stations.map { it.id }.toSet()) {
            return RoutingOutcome.InvalidQuery("unknown_origin", "Origin station was not found.")
        }
        if (query.destination !in network.stations.map { it.id }.toSet()) {
            return RoutingOutcome.InvalidQuery("unknown_destination", "Destination station was not found.")
        }
        return null
    }

    private fun dijkstra(
        context: SearchContext,
        source: Int,
        destination: Int,
        arrivalLine: Int,
        blockedEdges: BooleanArray,
        blockedStations: BooleanArray,
    ): IntArray? {
        val network = context.network
        val query = context.query
        val initialBlocks = blockedEdges.copyOf()
        val pending = PriorityQueue(LOOPLESS_CANDIDATE_COMPARATOR)
        val seenBlocks = mutableSetOf(edgeBlockKey(initialBlocks))
        val firstPath =
            dijkstraRaw(
                context,
                source,
                destination,
                arrivalLine,
                initialBlocks,
                blockedStations,
            ) ?: return null
        pending += looplessCandidate(network, firstPath, source, arrivalLine, query.interchangePenaltySeconds, initialBlocks)

        while (pending.isNotEmpty()) {
            val candidate = pending.remove()
            val cyclePositions = firstStationCycle(network, source, candidate.edgeIds)
            if (cyclePositions == null) return candidate.edgeIds

            // A station-state shortest path can revisit a station on another line. Each
            // branch excludes one edge from that cycle, covering every station-simple path.
            cyclePositions.forEach { cyclePosition ->
                val childBlocks = candidate.blockedEdges.copyOf()
                childBlocks[candidate.edgeIds[cyclePosition]] = true
                if (!seenBlocks.add(edgeBlockKey(childBlocks))) return@forEach
                val childPath =
                    dijkstraRaw(
                        context,
                        source,
                        destination,
                        arrivalLine,
                        childBlocks,
                        blockedStations,
                    ) ?: return@forEach
                pending += looplessCandidate(network, childPath, source, arrivalLine, query.interchangePenaltySeconds, childBlocks)
            }
        }
        return null
    }

    private fun dijkstraRaw(
        context: SearchContext,
        source: Int,
        destination: Int,
        arrivalLine: Int,
        blockedEdges: BooleanArray,
        blockedStations: BooleanArray,
    ): IntArray? {
        val network = context.network
        val status = context.status
        val query = context.query
        val counter = context.counter
        val workspace = context.workspace
        counter.dijkstraRuns++
        workspace.reset()
        val lineSlots = workspace.lineSlots
        val distance = workspace.distance
        val changes = workspace.changes
        val parentState = workspace.parentState
        val parentEdge = workspace.parentEdge
        val heap = workspace.heap
        val startState = stateId(source, arrivalLine, lineSlots)
        distance[startState] = 0L
        changes[startState] = 0
        heap.add(0L, 0, startState)

        while (!heap.isEmpty()) {
            heap.removeMin()
            val cost = heap.removedSeconds
            val transferCount = heap.removedChanges
            val state = heap.removedState
            if (cost != distance[state] || transferCount != changes[state]) continue
            counter.settledStates++

            val stationIndex = state / lineSlots
            val incomingSlot = state % lineSlots
            val incomingLine = if (incomingSlot == network.lines.size) NO_LINE else incomingSlot
            if (stationIndex == destination) return reconstruct(startState, state, parentState, parentEdge)

            for (adjacencyIndex in network.outgoingEdgeStart(stationIndex) until network.outgoingEdgeEnd(stationIndex)) {
                val edgeIndex = network.outgoingEdgeAt(adjacencyIndex)
                if (blockedEdges[edgeIndex]) continue
                val edge = network.edges[edgeIndex]
                if (edge.line in status.suspendedLines || edge.line in query.avoidLines) continue
                val nextStation = network.edgeTo(edgeIndex)
                if (blockedStations[nextStation]) continue

                val nextLine = network.edgeLine(edgeIndex)
                val changedLine = incomingLine != NO_LINE && incomingLine != nextLine
                if (changedLine && network.stations[stationIndex].id in status.closedStations) continue
                val newChanges = transferCount + if (changedLine) 1 else 0
                if (newChanges > query.maxInterchanges) continue
                val transferSeconds = if (changedLine) query.interchangePenaltySeconds.toLong() else 0L
                val nextCost = cost + edge.runSeconds + transferSeconds
                val nextState = stateId(nextStation, nextLine, lineSlots)
                if (nextCost < distance[nextState] || (nextCost == distance[nextState] && newChanges < changes[nextState])) {
                    distance[nextState] = nextCost
                    changes[nextState] = newChanges
                    parentState[nextState] = state
                    parentEdge[nextState] = edgeIndex
                    heap.add(nextCost, newChanges, nextState)
                }
            }
        }
        return null
    }

    private fun looplessCandidate(
        network: Network,
        edgeIds: IntArray,
        source: Int,
        arrivalLine: Int,
        penaltySeconds: Int,
        blockedEdges: BooleanArray,
    ): LooplessCandidate {
        var previousLine = arrivalLine
        var seconds = 0L
        var changes = 0
        edgeIds.forEach { edgeIndex ->
            val edge = network.edges[edgeIndex]
            val nextLine = network.edgeLine(edgeIndex)
            if (previousLine != NO_LINE && previousLine != nextLine) {
                seconds += penaltySeconds
                changes++
            }
            seconds += edge.runSeconds
            previousLine = nextLine
        }
        val stations = pathStations(network, source, edgeIds)
        val lines = edgeIds.map { network.edges[it].line }
        return LooplessCandidate(edgeIds, blockedEdges, seconds, changes, stations, lines)
    }

    private fun firstStationCycle(
        network: Network,
        source: Int,
        edgeIds: IntArray,
    ): IntRange? {
        val firstPositionByStation = mutableMapOf(source to 0)
        var station = source
        edgeIds.forEachIndexed { index, edgeIndex ->
            station = network.edgeTo(edgeIndex)
            val firstPosition = firstPositionByStation.putIfAbsent(station, index + 1)
            if (firstPosition != null) return firstPosition until index + 1
        }
        return null
    }

    private fun edgeBlockKey(blockedEdges: BooleanArray): List<Int> = blockedEdges.indices.filter { blockedEdges[it] }

    private fun reconstruct(
        startState: Int,
        goalState: Int,
        parentState: IntArray,
        parentEdge: IntArray,
    ): IntArray {
        var count = 0
        var state = goalState
        while (state != startState && state >= 0) {
            count++
            state = parentState[state]
        }
        val path = IntArray(count)
        state = goalState
        for (index in count - 1 downTo 0) {
            path[index] = parentEdge[state]
            state = parentState[state]
        }
        return path
    }

    private fun makeJourney(
        network: Network,
        origin: Int,
        edgeIds: IntArray,
        penaltySeconds: Int,
    ): Journey {
        if (edgeIds.isEmpty()) {
            val originId = network.stationId(origin)
            return Journey(listOf(originId), emptyList(), emptyList(), 0L, 0)
        }

        val stationIds = ArrayList<StationId>(edgeIds.size + 1)
        stationIds += network.stationId(origin)
        val legs = mutableListOf<JourneyLeg>()
        var currentLine = network.edges[edgeIds.first()].line
        var currentStations = mutableListOf(stationIds.first())
        var currentRunSeconds = 0L
        var currentPenaltySeconds = 0L
        var totalSeconds = 0L
        var interchanges = 0

        edgeIds.forEachIndexed { index, edgeIndex ->
            val edge = network.edges[edgeIndex]
            val changedLine = index > 0 && edge.line != currentLine
            if (changedLine) {
                legs += JourneyLeg(currentLine, currentStations.toList(), currentRunSeconds, currentPenaltySeconds)
                currentLine = edge.line
                currentStations = mutableListOf(edge.from)
                currentRunSeconds = 0L
                currentPenaltySeconds = penaltySeconds.toLong()
                interchanges++
                totalSeconds += penaltySeconds
            }
            currentRunSeconds += edge.runSeconds
            totalSeconds += edge.runSeconds
            currentStations += edge.to
            stationIds += edge.to
        }
        legs += JourneyLeg(currentLine, currentStations.toList(), currentRunSeconds, currentPenaltySeconds)
        return Journey(stationIds.toList(), edgeIds.toList(), legs.toList(), totalSeconds, interchanges)
    }

    private fun pathStations(
        network: Network,
        origin: Int,
        edgeIds: IntArray,
    ): List<StationId> {
        val stations = ArrayList<StationId>(edgeIds.size + 1)
        stations += network.stationId(origin)
        edgeIds.forEach { stations += network.edges[it].to }
        return stations
    }

    private fun pathIdentity(
        network: Network,
        origin: Int,
        edgeIds: IntArray,
    ): PathIdentity = PathIdentity(pathStations(network, origin, edgeIds))

    private fun isLoopless(
        network: Network,
        origin: Int,
        edgeIds: IntArray,
    ): Boolean {
        val stations = pathStations(network, origin, edgeIds)
        return stations.size == stations.toSet().size
    }

    private fun pathMetrics(
        network: Network,
        edgeIds: IntArray,
        penaltySeconds: Int,
    ): Pair<Long, Int> {
        var seconds = 0L
        var changes = 0
        var previousLine: LineId? = null
        edgeIds.forEach { edgeIndex ->
            val edge = network.edges[edgeIndex]
            if (previousLine != null && previousLine != edge.line) {
                seconds += penaltySeconds
                changes++
            }
            seconds += edge.runSeconds
            previousLine = edge.line
        }
        return seconds to changes
    }

    private fun stateId(
        station: Int,
        line: Int,
        lineSlots: Int,
    ): Int = station * lineSlots + if (line == NO_LINE) lineSlots - 1 else line

    private fun dominatesOrEquals(
        timeA: Long,
        changesA: Int,
        timeB: Long,
        changesB: Int,
    ): Boolean = timeA <= timeB && changesA <= changesB

    private data class PathIdentity(
        val stations: List<StationId>,
    )

    private data class EdgePathKey(
        val edgeIds: List<Int>,
    )

    private data class PathCandidate(
        val edgeIds: IntArray,
        val identity: PathIdentity,
        val seconds: Long,
        val changes: Int,
        val lineTieKey: List<LineId>,
    )

    private data class LooplessCandidate(
        val edgeIds: IntArray,
        val blockedEdges: BooleanArray,
        val seconds: Long,
        val changes: Int,
        val stations: List<StationId>,
        val lines: List<LineId>,
    )

    private data class ParetoLabel(
        val id: Int,
        val state: Int,
        val seconds: Long,
        val changes: Int,
        val edgeIds: IntArray,
        val order: Long,
        var active: Boolean = true,
    )

    private class SearchCounter(
        var settledStates: Int = 0,
        var dijkstraRuns: Int = 0,
    ) {
        fun stats(
            algorithm: RoutingAlgorithm,
            candidates: Int,
        ): RoutingStats = RoutingStats(algorithm, settledStates, dijkstraRuns, candidates)
    }

    private class SearchContext(
        val network: Network,
        val status: NetworkStatus,
        val query: RouteQuery,
        val counter: SearchCounter,
        val workspace: DijkstraWorkspace,
    )

    /** Yen runs sequential spur searches, so one request can reuse the scratch arrays safely. */
    private class DijkstraWorkspace(
        network: Network,
    ) {
        val lineSlots = network.lines.size + 1
        val distance = LongArray(network.stations.size * lineSlots)
        val changes = IntArray(distance.size)
        val parentState = IntArray(distance.size)
        val parentEdge = IntArray(distance.size)
        val heap = StateHeap(maxOf(MIN_HEAP_CAPACITY, network.edges.size / INITIAL_HEAP_EDGE_DIVISOR))

        fun reset() {
            distance.fill(Long.MAX_VALUE)
            changes.fill(Int.MAX_VALUE)
            parentState.fill(-1)
            parentEdge.fill(-1)
            heap.clear()
        }
    }

    /** Array-backed heap avoids allocating a boxed state entry for every relaxation. */
    private class StateHeap(
        initialCapacity: Int,
    ) {
        private var states = IntArray(initialCapacity)
        private var changes = IntArray(initialCapacity)
        private var seconds = LongArray(initialCapacity)
        private var orders = LongArray(initialCapacity)
        private var size = 0
        private var nextOrder = 0L
        var removedState = -1
            private set
        var removedChanges = -1
            private set
        var removedSeconds = Long.MAX_VALUE
            private set

        fun isEmpty(): Boolean = size == 0

        fun clear() {
            size = 0
            nextOrder = 0L
        }

        fun add(
            secondsValue: Long,
            changesValue: Int,
            stateValue: Int,
        ) {
            if (size == states.size) grow()
            var index = size++
            val order = nextOrder++
            while (index > 0) {
                val parent = (index - 1) ushr 1
                if (!less(
                        secondsValue,
                        changesValue,
                        stateValue,
                        order,
                        seconds[parent],
                        changes[parent],
                        states[parent],
                        orders[parent],
                    )
                ) {
                    break
                }
                copy(parent, index)
                index = parent
            }
            seconds[index] = secondsValue
            changes[index] = changesValue
            states[index] = stateValue
            orders[index] = order
        }

        fun removeMin() {
            removedSeconds = seconds[0]
            removedChanges = changes[0]
            removedState = states[0]
            size--
            if (size == 0) return
            val lastSeconds = seconds[size]
            val lastChanges = changes[size]
            val lastState = states[size]
            val lastOrder = orders[size]
            var index = 0
            while (true) {
                val left = index * 2 + 1
                if (left >= size) break
                val right = left + 1
                val child =
                    if (right < size &&
                        less(
                            seconds[right],
                            changes[right],
                            states[right],
                            orders[right],
                            seconds[left],
                            changes[left],
                            states[left],
                            orders[left],
                        )
                    ) {
                        right
                    } else {
                        left
                    }
                if (!less(
                        seconds[child],
                        changes[child],
                        states[child],
                        orders[child],
                        lastSeconds,
                        lastChanges,
                        lastState,
                        lastOrder,
                    )
                ) {
                    break
                }
                copy(child, index)
                index = child
            }
            seconds[index] = lastSeconds
            changes[index] = lastChanges
            states[index] = lastState
            orders[index] = lastOrder
        }

        private fun copy(
            from: Int,
            to: Int,
        ) {
            seconds[to] = seconds[from]
            changes[to] = changes[from]
            states[to] = states[from]
            orders[to] = orders[from]
        }

        private fun grow() {
            val capacity = states.size * 2
            states = states.copyOf(capacity)
            changes = changes.copyOf(capacity)
            seconds = seconds.copyOf(capacity)
            orders = orders.copyOf(capacity)
        }

        private fun less(
            secondsA: Long,
            changesA: Int,
            stateA: Int,
            orderA: Long,
            secondsB: Long,
            changesB: Int,
            stateB: Int,
            orderB: Long,
        ): Boolean =
            when {
                secondsA != secondsB -> secondsA < secondsB
                changesA != changesB -> changesA < changesB
                stateA != stateB -> stateA < stateB
                else -> orderA < orderB
            }
    }

    private val PATH_CANDIDATE_COMPARATOR =
        Comparator<PathCandidate> { first, second ->
            when {
                first.seconds != second.seconds -> first.seconds.compareTo(second.seconds)
                first.changes != second.changes -> first.changes.compareTo(second.changes)
                else -> {
                    val identityOrder = compareIdentities(first.identity, second.identity)
                    if (identityOrder != 0) identityOrder else compareLineSequences(first.lineTieKey, second.lineTieKey)
                }
            }
        }

    private val LOOPLESS_CANDIDATE_COMPARATOR =
        Comparator<LooplessCandidate> { first, second ->
            when {
                first.seconds != second.seconds -> first.seconds.compareTo(second.seconds)
                first.changes != second.changes -> first.changes.compareTo(second.changes)
                else -> {
                    val stationOrder = compareStationSequences(first.stations, second.stations)
                    if (stationOrder != 0) stationOrder else compareLineSequences(first.lines, second.lines)
                }
            }
        }

    private val JOURNEY_COMPARATOR =
        Comparator<Journey> { first, second ->
            when {
                first.totalSeconds != second.totalSeconds -> first.totalSeconds.compareTo(second.totalSeconds)
                first.interchanges != second.interchanges -> first.interchanges.compareTo(second.interchanges)
                else -> compareStationSequences(first.stationIds, second.stationIds)
            }
        }

    private val PARETO_LABEL_COMPARATOR =
        Comparator<ParetoLabel> { first, second ->
            when {
                first.seconds != second.seconds -> first.seconds.compareTo(second.seconds)
                first.changes != second.changes -> first.changes.compareTo(second.changes)
                first.state != second.state -> first.state.compareTo(second.state)
                else -> first.order.compareTo(second.order)
            }
        }

    private fun compareIdentities(
        first: PathIdentity,
        second: PathIdentity,
    ): Int = compareStationSequences(first.stations, second.stations)

    private fun compareLineSequences(
        first: List<LineId>,
        second: List<LineId>,
    ): Int {
        for (index in 0 until minOf(first.size, second.size)) {
            val result = first[index].compareTo(second[index])
            if (result != 0) return result
        }
        return first.size.compareTo(second.size)
    }

    private fun compareStationSequences(
        first: List<StationId>,
        second: List<StationId>,
    ): Int {
        val commonSize = minOf(first.size, second.size)
        for (index in 0 until commonSize) {
            val comparison = first[index].compareTo(second[index])
            if (comparison != 0) return comparison
        }
        return first.size.compareTo(second.size)
    }

    private const val NO_LINE = -1
}
