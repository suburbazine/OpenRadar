package com.openradar.core.engine.navigation

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.MILE_TO_METERS
import kotlinx.serialization.Serializable
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

@Serializable
enum class NavManeuverType {
    DEPART,
    STRAIGHT,
    SLIGHT_LEFT,
    LEFT,
    SHARP_LEFT,
    SLIGHT_RIGHT,
    RIGHT,
    SHARP_RIGHT,
    U_TURN_LEFT,
    U_TURN_RIGHT,
    MERGE_LEFT,
    MERGE_RIGHT,
    MERGE,
    RAMP_LEFT,
    RAMP_RIGHT,
    FORK_LEFT,
    FORK_RIGHT,
    ROUNDABOUT,
    ARRIVE,
}

@Serializable
data class SearchPlaceResult(
    val id: String,
    val name: String,
    val subtitle: String,
    val lat: Double,
    val lon: Double,
    val distanceMeters: Double? = null,
    val googlePlaceId: String? = null,
    val isExactPremise: Boolean = false,
)

@Serializable
data class NavStep(
    val index: Int,
    val maneuver: NavManeuverType,
    val instruction: String,
    val roadName: String,
    val distanceMeters: Double,
    val durationSeconds: Double,
    val maneuverLocation: GeoPoint,
    val routePointIndex: Int,
    val roundaboutExit: Int? = null,
)

@Serializable
enum class RouteTrafficSpeed {
    NORMAL,
    SLOW,
    TRAFFIC_JAM,
}

@Serializable
data class RouteTrafficInterval(
    val startPointIndex: Int,
    val endPointIndex: Int,
    val speed: RouteTrafficSpeed,
)

@Serializable
data class NavRoute(
    val id: String,
    val destinationName: String,
    val destinationSubtitle: String = "",
    val destination: GeoPoint,
    val geometry: List<GeoPoint>,
    val steps: List<NavStep>,
    val totalDistanceMeters: Double,
    val totalDurationSeconds: Double,
    val createdAtMs: Long = System.currentTimeMillis(),
    val provider: String = PROVIDER_OSRM,
    val staticDurationSeconds: Double = totalDurationSeconds,
    val trafficIntervals: List<RouteTrafficInterval> = emptyList(),
    val destinationPlaceId: String? = null,
) {
    companion object {
        const val PROVIDER_OSRM = "OSRM"
        const val PROVIDER_GOOGLE = "GOOGLE"
    }
}

data class NavAnnouncement(
    val key: String,
    val spokenText: String,
    val urgent: Boolean = false,
)

data class ActiveNavigationState(
    val route: NavRoute? = null,
    val isRouting: Boolean = false,
    val errorMessage: String? = null,
    val currentStepIndex: Int = 0,
    val currentStep: NavStep? = null,
    val nextStep: NavStep? = null,
    val distanceToManeuverMeters: Double = 0.0,
    val remainingRouteMeters: Double = 0.0,
    val remainingDurationSeconds: Double = 0.0,
    val trafficDelaySeconds: Double = 0.0,
    val etaEpochMs: Long = 0L,
    val crossTrackMeters: Double = 0.0,
    val offRoute: Boolean = false,
    val arrived: Boolean = false,
    val currentRoadName: String? = null,
) {
    val isActive: Boolean get() = route != null && !arrived
}

/**
 * Pure, deterministic turn-by-turn navigation guidance engine.
 * Projects driver position onto the route polyline, tracks monotonic step progress,
 * detects sustained off-route departures, and emits distance-gated voice callouts.
 */
class NavigationGuidanceEngine {

    private var activeRoute: NavRoute? = null
    private var cumulativeDistMeters: DoubleArray = DoubleArray(0)
    private var stepEndCumDist: DoubleArray = DoubleArray(0)
    private var lastMatchedSegIndex: Int = 0
    private var currentStepIndex: Int = 0
    private var offRouteSinceMs: Long = 0L
    private var lastRerouteRequestMs: Long = 0L
    private val spokenMilestones = HashSet<String>()

    fun startRoute(route: NavRoute) {
        activeRoute = route
        lastMatchedSegIndex = 0
        currentStepIndex = 0
        offRouteSinceMs = 0L
        lastRerouteRequestMs = 0L
        spokenMilestones.clear()

        val pts = route.geometry
        cumulativeDistMeters = DoubleArray(pts.size)
        var acc = 0.0
        for (i in 1 until pts.size) {
            acc += pts[i - 1].distanceMetersTo(pts[i])
            cumulativeDistMeters[i] = acc
        }

        // Map each step's maneuver anchor to cumulative route distance
        stepEndCumDist = DoubleArray(route.steps.size)
        var stepCum = 0.0
        route.steps.forEachIndexed { idx, step ->
            val ptIdx = step.routePointIndex.coerceIn(0, max(0, pts.lastIndex))
            stepEndCumDist[idx] = if (pts.isNotEmpty() && ptIdx < cumulativeDistMeters.size) {
                cumulativeDistMeters[ptIdx]
            } else {
                stepCum
            }
            stepCum += step.distanceMeters
        }
        // Start on step 1 (first real maneuver) if step 0 is DEPART and there are subsequent steps
        if (route.steps.size > 1 && route.steps[0].maneuver == NavManeuverType.DEPART) {
            currentStepIndex = 1
        }
    }

    fun clearRoute() {
        activeRoute = null
        cumulativeDistMeters = DoubleArray(0)
        stepEndCumDist = DoubleArray(0)
        lastMatchedSegIndex = 0
        currentStepIndex = 0
        offRouteSinceMs = 0L
        spokenMilestones.clear()
    }

    data class UpdateResult(
        val state: ActiveNavigationState,
        val announcement: NavAnnouncement? = null,
        val shouldReroute: Boolean = false,
    )

    fun onPositionUpdate(
        pos: GeoPoint,
        speedMps: Double,
        unitMetric: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): UpdateResult {
        val route = activeRoute ?: return UpdateResult(ActiveNavigationState())
        val pts = route.geometry
        if (pts.size < 2 || route.steps.isEmpty()) {
            return UpdateResult(ActiveNavigationState(route = route))
        }

        // 1. Project onto route polyline (prefer local window around previous match, fall back to full route)
        val proj = projectOntoPolyline(pos, pts, lastMatchedSegIndex)
        lastMatchedSegIndex = proj.segmentIndex

        val totalLen = cumulativeDistMeters.lastOrNull()?.coerceAtLeast(1.0) ?: route.totalDistanceMeters.coerceAtLeast(1.0)
        val driverCumDist = (cumulativeDistMeters[proj.segmentIndex] + proj.distAlongSegMeters).coerceIn(0.0, totalLen)
        val remainingMeters = (totalLen - driverCumDist).coerceAtLeast(0.0)

        // 2. Arrival detection
        val distToDest = pos.distanceMetersTo(route.destination)
        if (distToDest <= ARRIVAL_RADIUS_METERS || remainingMeters <= 25.0) {
            val arrivalStep = route.steps.last()
            val arrKey = "${route.id}:arrive"
            val announcement = if (spokenMilestones.add(arrKey)) {
                NavAnnouncement(
                    key = arrKey,
                    spokenText = "You have arrived at ${route.destinationName}",
                    urgent = false,
                )
            } else null
            return UpdateResult(
                state = ActiveNavigationState(
                    route = route,
                    currentStepIndex = route.steps.lastIndex,
                    currentStep = arrivalStep,
                    nextStep = null,
                    distanceToManeuverMeters = distToDest,
                    remainingRouteMeters = 0.0,
                    remainingDurationSeconds = 0.0,
                    etaEpochMs = nowMs,
                    crossTrackMeters = proj.crossTrackMeters,
                    offRoute = false,
                    arrived = true,
                    currentRoadName = arrivalStep.roadName.ifBlank { null },
                ),
                announcement = announcement,
            )
        }

        // 3. Monotonic step advancement
        while (currentStepIndex < route.steps.lastIndex) {
            val stepAnchorCum = stepEndCumDist[currentStepIndex]
            val distToAnchor = stepAnchorCum - driverCumDist
            val directToAnchor = pos.distanceMetersTo(route.steps[currentStepIndex].maneuverLocation)
            if (distToAnchor < -18.0 || (distToAnchor < 15.0 && directToAnchor < 22.0)) {
                currentStepIndex++
            } else {
                break
            }
        }

        val activeStep = route.steps[currentStepIndex]
        val nextStep = route.steps.getOrNull(currentStepIndex + 1)
        val distToManeuver = max(0.0, stepEndCumDist[currentStepIndex] - driverCumDist)
            .let { if (it <= 1.0) pos.distanceMetersTo(activeStep.maneuverLocation) else it }

        // 4. Live remaining time & ETA (Google traffic-aware routes weight traffic duration heavily)
        val baseFraction = (remainingMeters / totalLen).coerceIn(0.0, 1.0)
        val routeEstSec = route.totalDurationSeconds * baseFraction
        val liveSec = if (speedMps > 4.0) {
            val instantSec = remainingMeters / speedMps
            if (route.provider == NavRoute.PROVIDER_GOOGLE) {
                routeEstSec * 0.90 + instantSec * 0.10
            } else {
                routeEstSec * 0.75 + instantSec * 0.25
            }
        } else {
            routeEstSec
        }
        val remainingSec = liveSec.coerceAtLeast(1.0)
        val remainingTrafficDelaySec = max(0.0, route.totalDurationSeconds - route.staticDurationSeconds) * baseFraction
        val etaMs = nowMs + (remainingSec * 1000.0).toLong()

        // 5. Off-route detection (sustained cross-track > 65 m for >= 4 s with 12 s reroute cooldown)
        val isOffRoute = proj.crossTrackMeters > OFF_ROUTE_METERS
        var triggerReroute = false
        if (isOffRoute) {
            if (offRouteSinceMs == 0L) offRouteSinceMs = nowMs
            if ((nowMs - offRouteSinceMs) >= OFF_ROUTE_SUSTAIN_MS && (nowMs - lastRerouteRequestMs) >= REROUTE_COOLDOWN_MS) {
                lastRerouteRequestMs = nowMs
                triggerReroute = true
            }
        } else {
            offRouteSinceMs = 0L
        }

        // 6. Voice guidance milestone selection (pre-alert, approach, immediate turn)
        val announcement = if (!isOffRoute) {
            evaluateVoiceMilestone(route.id, activeStep, distToManeuver, speedMps, unitMetric)
        } else if (triggerReroute) {
            NavAnnouncement(
                key = "${route.id}:reroute:$nowMs",
                spokenText = "Off route, recalculating",
                urgent = false,
            )
        } else null

        val prevRoad = route.steps.getOrNull(currentStepIndex - 1)?.roadName?.takeIf { it.isNotBlank() }
        return UpdateResult(
            state = ActiveNavigationState(
                route = route,
                currentStepIndex = currentStepIndex,
                currentStep = activeStep,
                nextStep = nextStep,
                distanceToManeuverMeters = distToManeuver,
                remainingRouteMeters = remainingMeters,
                remainingDurationSeconds = remainingSec,
                trafficDelaySeconds = remainingTrafficDelaySec,
                etaEpochMs = etaMs,
                crossTrackMeters = proj.crossTrackMeters,
                offRoute = isOffRoute,
                arrived = false,
                currentRoadName = prevRoad ?: activeStep.roadName.takeIf { it.isNotBlank() },
            ),
            announcement = announcement,
            shouldReroute = triggerReroute,
        )
    }

    private fun evaluateVoiceMilestone(
        routeId: String,
        step: NavStep,
        distMeters: Double,
        speedMps: Double,
        unitMetric: Boolean,
    ): NavAnnouncement? {
        if (step.maneuver == NavManeuverType.DEPART) return null
        val immediateThreshold = max(45.0, speedMps * 3.5).coerceAtMost(110.0)
        val approachThreshold = max(160.0, speedMps * 8.0).coerceAtMost(360.0)
        val farThreshold = if (speedMps > 20.0) 850.0 else 450.0

        val (stage, text, urgent) = when {
            distMeters <= immediateThreshold -> Triple("now", step.instruction, true)
            distMeters <= approachThreshold -> Triple(
                "approach",
                "In ${formatSpokenDistance(distMeters, unitMetric)}, ${step.instruction}",
                false,
            )
            distMeters <= farThreshold -> Triple(
                "far",
                "In ${formatSpokenDistance(distMeters, unitMetric)}, ${step.instruction}",
                false,
            )
            else -> return null
        }

        val key = "$routeId:step:${step.index}:$stage"
        if (!spokenMilestones.add(key)) return null
        // When jumping directly to immediate/approach, suppress stale earlier stages
        if (stage == "now") {
            spokenMilestones.add("$routeId:step:${step.index}:approach")
            spokenMilestones.add("$routeId:step:${step.index}:far")
        } else if (stage == "approach") {
            spokenMilestones.add("$routeId:step:${step.index}:far")
        }
        return NavAnnouncement(key = key, spokenText = text, urgent = urgent)
    }

    private data class Projection(
        val segmentIndex: Int,
        val distAlongSegMeters: Double,
        val crossTrackMeters: Double,
    )

    private fun projectOntoPolyline(pos: GeoPoint, pts: List<GeoPoint>, hintIndex: Int): Projection {
        val lastSeg = pts.size - 2
        val localStart = (hintIndex - 6).coerceAtLeast(0)
        val localEnd = (hintIndex + 40).coerceAtMost(lastSeg)

        var best = findBestProjectionInRange(pos, pts, localStart, localEnd)
        if (best.crossTrackMeters > 80.0) {
            val full = findBestProjectionInRange(pos, pts, 0, lastSeg)
            if (full.crossTrackMeters + 5.0 < best.crossTrackMeters) {
                best = full
            }
        }
        return best
    }

    private fun findBestProjectionInRange(
        pos: GeoPoint,
        pts: List<GeoPoint>,
        startIdx: Int,
        endIdx: Int,
    ): Projection {
        val cosLat = cos(pos.lat * PI / 180.0).coerceAtLeast(0.1)
        val metersPerDegLat = 111_320.0
        val metersPerDegLon = 111_320.0 * cosLat

        var bestIdx = startIdx
        var bestDist = Double.MAX_VALUE
        var bestAlong = 0.0

        for (i in startIdx..endIdx) {
            val a = pts[i]
            val b = pts[i + 1]
            val ax = (a.lon - pos.lon) * metersPerDegLon
            val ay = (a.lat - pos.lat) * metersPerDegLat
            val bx = (b.lon - pos.lon) * metersPerDegLon
            val by = (b.lat - pos.lat) * metersPerDegLat

            val dx = bx - ax
            val dy = by - ay
            val lenSq = dx * dx + dy * dy
            val t = if (lenSq > 1e-6) (-(ax * dx + ay * dy) / lenSq).coerceIn(0.0, 1.0) else 0.0
            val px = ax + t * dx
            val py = ay + t * dy
            val d = sqrt(px * px + py * py)
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
                bestAlong = t * sqrt(lenSq)
            }
        }
        return Projection(bestIdx, bestAlong, bestDist)
    }

    companion object {
        private const val ARRIVAL_RADIUS_METERS = 35.0
        private const val OFF_ROUTE_METERS = 65.0
        private const val OFF_ROUTE_SUSTAIN_MS = 4_000L
        private const val REROUTE_COOLDOWN_MS = 12_000L

        fun formatDisplayDistance(meters: Double, metric: Boolean): String {
            val m = meters.coerceAtLeast(0.0)
            return if (metric) {
                when {
                    m >= 10_000.0 -> "${(m / 1000.0).roundToInt()} km"
                    m >= 1_000.0 -> String.format(Locale.US, "%.1f km", m / 1000.0)
                    m >= 100.0 -> "${((m / 10.0).roundToInt() * 10)} m"
                    else -> "${max(10, (m / 5.0).roundToInt() * 5)} m"
                }
            } else {
                val miles = m / MILE_TO_METERS
                val feet = m * 3.28084
                when {
                    miles >= 10.0 -> "${miles.roundToInt()} mi"
                    miles >= 0.2 -> String.format(Locale.US, "%.1f mi", miles)
                    feet >= 150.0 -> "${((feet / 50.0).roundToInt() * 50)} ft"
                    else -> "${max(50, (feet / 10.0).roundToInt() * 10)} ft"
                }
            }
        }

        fun formatSpokenDistance(meters: Double, metric: Boolean): String {
            val m = meters.coerceAtLeast(0.0)
            return if (metric) {
                when {
                    m >= 1_500.0 -> String.format(Locale.US, "%.1f kilometers", m / 1000.0)
                    m >= 950.0 -> "1 kilometer"
                    else -> "${max(50, ((m / 50.0).roundToInt() * 50))} meters"
                }
            } else {
                val miles = m / MILE_TO_METERS
                val feet = m * 3.28084
                when {
                    miles >= 1.2 -> String.format(Locale.US, "%.1f miles", miles)
                    miles >= 0.7 -> "one mile"
                    miles >= 0.4 -> "half a mile"
                    miles >= 0.2 -> "a quarter mile"
                    else -> "${max(100, ((feet / 50.0).roundToInt() * 50))} feet"
                }
            }
        }

        fun formatDurationShort(seconds: Double): String {
            val mins = max(1, (seconds / 60.0).roundToInt())
            val hrs = mins / 60
            val rem = mins % 60
            return if (hrs > 0) "${hrs}h ${rem}m" else "${mins} min"
        }

        fun mapGoogleManeuver(maneuver: String?): NavManeuverType {
            return when (maneuver?.uppercase(Locale.US)?.trim().orEmpty()) {
                "DEPART" -> NavManeuverType.DEPART
                "TURN_SLIGHT_LEFT" -> NavManeuverType.SLIGHT_LEFT
                "TURN_LEFT" -> NavManeuverType.LEFT
                "TURN_SHARP_LEFT" -> NavManeuverType.SHARP_LEFT
                "TURN_SLIGHT_RIGHT" -> NavManeuverType.SLIGHT_RIGHT
                "TURN_RIGHT" -> NavManeuverType.RIGHT
                "TURN_SHARP_RIGHT" -> NavManeuverType.SHARP_RIGHT
                "UTURN_LEFT" -> NavManeuverType.U_TURN_LEFT
                "UTURN_RIGHT" -> NavManeuverType.U_TURN_RIGHT
                "MERGE" -> NavManeuverType.MERGE
                "RAMP_LEFT" -> NavManeuverType.RAMP_LEFT
                "RAMP_RIGHT" -> NavManeuverType.RAMP_RIGHT
                "FORK_LEFT" -> NavManeuverType.FORK_LEFT
                "FORK_RIGHT" -> NavManeuverType.FORK_RIGHT
                "ROUNDABOUT_LEFT", "ROUNDABOUT_RIGHT" -> NavManeuverType.ROUNDABOUT
                "STRAIGHT", "NAME_CHANGE", "FERRY", "FERRY_TRAIN", "MANEUVER_UNSPECIFIED", "" -> NavManeuverType.STRAIGHT
                else -> NavManeuverType.STRAIGHT
            }
        }

        fun mapOsrmManeuver(type: String?, modifier: String?): NavManeuverType {
            val t = type?.lowercase().orEmpty()
            val m = modifier?.lowercase().orEmpty()
            return when (t) {
                "depart" -> NavManeuverType.DEPART
                "arrive" -> NavManeuverType.ARRIVE
                "roundabout", "rotary", "roundabout turn", "exit roundabout", "exit rotary" -> NavManeuverType.ROUNDABOUT
                "merge" -> when {
                    m.contains("left") -> NavManeuverType.MERGE_LEFT
                    m.contains("right") -> NavManeuverType.MERGE_RIGHT
                    else -> NavManeuverType.MERGE
                }
                "on ramp", "off ramp" -> when {
                    m.contains("left") -> NavManeuverType.RAMP_LEFT
                    else -> NavManeuverType.RAMP_RIGHT
                }
                "fork" -> when {
                    m.contains("left") -> NavManeuverType.FORK_LEFT
                    else -> NavManeuverType.FORK_RIGHT
                }
                else -> when (m) {
                    "uturn" -> NavManeuverType.U_TURN_LEFT
                    "sharp left" -> NavManeuverType.SHARP_LEFT
                    "left" -> NavManeuverType.LEFT
                    "slight left" -> NavManeuverType.SLIGHT_LEFT
                    "sharp right" -> NavManeuverType.SHARP_RIGHT
                    "right" -> NavManeuverType.RIGHT
                    "slight right" -> NavManeuverType.SLIGHT_RIGHT
                    else -> NavManeuverType.STRAIGHT
                }
            }
        }

        fun buildHumanInstruction(
            maneuver: NavManeuverType,
            roadName: String,
            roundaboutExit: Int? = null,
        ): String {
            val onto = if (roadName.isNotBlank()) " onto $roadName" else ""
            return when (maneuver) {
                NavManeuverType.DEPART -> if (roadName.isNotBlank()) "Head out on $roadName" else "Proceed on route"
                NavManeuverType.STRAIGHT -> if (roadName.isNotBlank()) "Continue on $roadName" else "Continue straight"
                NavManeuverType.SLIGHT_LEFT -> "Keep left$onto"
                NavManeuverType.LEFT -> "Turn left$onto"
                NavManeuverType.SHARP_LEFT -> "Sharp left$onto"
                NavManeuverType.SLIGHT_RIGHT -> "Keep right$onto"
                NavManeuverType.RIGHT -> "Turn right$onto"
                NavManeuverType.SHARP_RIGHT -> "Sharp right$onto"
                NavManeuverType.U_TURN_LEFT, NavManeuverType.U_TURN_RIGHT -> "Make a U-turn$onto"
                NavManeuverType.MERGE_LEFT -> "Merge left$onto"
                NavManeuverType.MERGE_RIGHT -> "Merge right$onto"
                NavManeuverType.MERGE -> "Merge$onto"
                NavManeuverType.RAMP_LEFT -> "Take ramp left$onto"
                NavManeuverType.RAMP_RIGHT -> "Take ramp right$onto"
                NavManeuverType.FORK_LEFT -> "Keep left at fork$onto"
                NavManeuverType.FORK_RIGHT -> "Keep right at fork$onto"
                NavManeuverType.ROUNDABOUT -> {
                    val ord = when (roundaboutExit) {
                        1 -> "1st"
                        2 -> "2nd"
                        3 -> "3rd"
                        null -> "the"
                        else -> "${roundaboutExit}th"
                    }
                    "Take $ord exit at roundabout$onto"
                }
                NavManeuverType.ARRIVE -> "Arrive at destination"
            }
        }
    }
}
