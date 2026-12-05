package com.openradar.app.auto

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarColor
import androidx.car.app.model.DateTimeWithZone
import androidx.car.app.model.Distance
import androidx.car.app.model.Template
import androidx.car.app.navigation.NavigationManager
import androidx.car.app.navigation.NavigationManagerCallback
import androidx.car.app.navigation.model.Destination
import androidx.car.app.navigation.model.Maneuver
import androidx.car.app.navigation.model.MessageInfo
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.navigation.model.RoutingInfo
import androidx.car.app.navigation.model.Step
import androidx.car.app.navigation.model.TravelEstimate
import androidx.car.app.navigation.model.Trip
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.openradar.app.engine.RadarEngineController
import com.openradar.core.engine.model.MILE_TO_METERS
import com.openradar.core.engine.model.ThreatSeverity
import com.openradar.core.engine.navigation.ActiveNavigationState
import com.openradar.core.engine.navigation.NavManeuverType
import com.openradar.core.engine.navigation.NavStep
import com.openradar.core.radar.RadarBand
import com.openradar.core.radar.RadarDirection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.util.TimeZone
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Android Auto NavigationTemplate Screen displaying:
 * 1. Priority Uniden / V1G2 radar bogeys & fused police/camera/aircraft threats
 * 2. Native Turn-by-Turn Navigation (`RoutingInfo` + `NavigationManager.updateTrip` for cluster/HUD!)
 * 3. Rally Co-Pilot corner / stop-sign pacenotes when Rally mode is active
 */
class OpenRadarCarScreen(
    carContext: CarContext,
    private val controller: RadarEngineController,
    private val surfaceRenderer: CarTacticalSurfaceRenderer,
) : Screen(carContext) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val navigationManager = carContext.getCarService(NavigationManager::class.java)
    private var collectJob: Job? = null
    private var lastTemplateSig: String = ""
    private var aaNavStarted = false

    init {
        navigationManager.setNavigationManagerCallback(object : NavigationManagerCallback {
            override fun onStopNavigation() {
                aaNavStarted = false
                controller.cancelNavigation()
            }
        })

        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                startObserving()
            }

            override fun onStop(owner: LifecycleOwner) {
                collectJob?.cancel()
                collectJob = null
                if (aaNavStarted) {
                    runCatching { navigationManager.navigationEnded() }
                    aaNavStarted = false
                }
            }

            override fun onDestroy(owner: LifecycleOwner) {
                navigationManager.clearNavigationManagerCallback()
                scope.cancel()
            }
        })
    }

    private fun startObserving() {
        collectJob?.cancel()
        collectJob = scope.launch {
            combine(
                controller.engineState,
                controller.detectorStatus,
                controller.navigationState,
                controller.rallyState,
            ) { eng, det, nav, rally -> QuadState(eng, det, nav, rally) }
                .collect { q ->
                    syncClusterTrip(q.nav, q.eng.unitMetric)

                    val bogey = q.det.activeBogeys.firstOrNull { !it.muted }
                    val threat = q.eng.activeThreats.firstOrNull { !it.muted }
                    val topRally = q.rally.upcomingCallouts.firstOrNull()
                    val sig = listOf(
                        bogey?.band,
                        bogey?.frequencyLabel,
                        bogey?.signalStrength,
                        threat?.id,
                        threat?.subtitle,
                        q.nav.currentStepIndex,
                        (q.nav.distanceToManeuverMeters / 20.0).roundToInt(),
                        q.nav.isActive,
                        topRally?.id,
                        topRally?.distanceMeters?.div(25.0)?.roundToInt(),
                        q.eng.currentStreetName,
                        q.eng.audioMuted,
                    ).joinToString("|")
                    if (sig != lastTemplateSig) {
                        lastTemplateSig = sig
                        invalidate()
                    }
                }
        }
    }

    private fun syncClusterTrip(nav: ActiveNavigationState, metric: Boolean) {
        val step = nav.currentStep
        val route = nav.route
        if (!nav.isActive || step == null || route == null) {
            if (aaNavStarted) {
                runCatching { navigationManager.navigationEnded() }
                aaNavStarted = false
            }
            return
        }
        runCatching {
            if (!aaNavStarted) {
                navigationManager.navigationStarted()
                aaNavStarted = true
            }
            val dest = Destination.Builder()
                .setName(route.destinationName)
                .apply {
                    if (route.destinationSubtitle.isNotBlank()) setAddress(route.destinationSubtitle)
                }
                .build()
            val etaZone = DateTimeWithZone.create(nav.etaEpochMs.coerceAtLeast(System.currentTimeMillis()), TimeZone.getDefault())
            val destEstimate = TravelEstimate.Builder(toCarDistance(nav.remainingRouteMeters, metric), etaZone)
                .setRemainingTimeSeconds(max(1L, nav.remainingDurationSeconds.roundToInt().toLong()))
                .build()
            val stepEstimate = TravelEstimate.Builder(toCarDistance(nav.distanceToManeuverMeters, metric), etaZone)
                .setRemainingTimeSeconds(max(1L, step.durationSeconds.roundToInt().toLong()))
                .build()

            val tripBuilder = Trip.Builder()
                .addDestination(dest, destEstimate)
                .addStep(buildCarStep(step), stepEstimate)
            val road = nav.currentRoadName
            if (!road.isNullOrBlank()) {
                tripBuilder.setCurrentRoad(road)
            }
            navigationManager.updateTrip(tripBuilder.build())
        }
    }

    override fun onGetTemplate(): Template {
        val state = controller.engineState.value
        val det = controller.detectorStatus.value
        val nav = controller.navigationState.value
        val rally = controller.rallyState.value
        val bogey = det.activeBogeys.firstOrNull { !it.muted }
        val topThreat = state.activeThreats.firstOrNull { !it.muted }

        val builder = NavigationTemplate.Builder()

        when {
            bogey != null -> {
                val arrow = when (bogey.direction) {
                    RadarDirection.FRONT -> "FRONT"
                    RadarDirection.SIDE -> "SIDE"
                    RadarDirection.REAR -> "REAR"
                    RadarDirection.UNKNOWN -> ""
                }
                val color = if (bogey.band == RadarBand.LASER || bogey.band == RadarBand.KA) CarColor.RED else CarColor.YELLOW
                builder
                    .setBackgroundColor(color)
                    .setNavigationInfo(
                        MessageInfo.Builder("${bogey.band.name} ${bogey.frequencyLabel}")
                            .setText("Signal ${bogey.signalStrength}/8 ${if (arrow.isNotEmpty()) "· $arrow" else ""}".trim())
                            .build(),
                    )
            }

            topThreat != null && (topThreat.severity == ThreatSeverity.CRITICAL || topThreat.severity == ThreatSeverity.HIGH) -> {
                val color = if (topThreat.severity == ThreatSeverity.CRITICAL) CarColor.RED else CarColor.YELLOW
                builder
                    .setBackgroundColor(color)
                    .setNavigationInfo(
                        MessageInfo.Builder(topThreat.title)
                            .setText(topThreat.subtitle.ifBlank { state.detectorLabel })
                            .build(),
                    )
            }

            nav.isActive && nav.currentStep != null -> {
                val activeStep = nav.currentStep!!
                val routingBuilder = RoutingInfo.Builder()
                    .setCurrentStep(
                        buildCarStep(activeStep),
                        toCarDistance(nav.distanceToManeuverMeters, state.unitMetric),
                    )
                nav.nextStep?.let { routingBuilder.setNextStep(buildCarStep(it)) }
                val etaZone = DateTimeWithZone.create(nav.etaEpochMs.coerceAtLeast(System.currentTimeMillis()), TimeZone.getDefault())
                val est = TravelEstimate.Builder(toCarDistance(nav.remainingRouteMeters, state.unitMetric), etaZone)
                    .setRemainingTimeSeconds(max(1L, nav.remainingDurationSeconds.roundToInt().toLong()))
                    .build()
                builder
                    .setBackgroundColor(CarColor.PRIMARY)
                    .setNavigationInfo(routingBuilder.build())
                    .setDestinationTravelEstimate(est)
            }

            rally.active && rally.upcomingCallouts.isNotEmpty() -> {
                val next = rally.upcomingCallouts.first()
                val color = when {
                    next.severityRank >= 5 -> CarColor.RED
                    next.severityRank >= 4 -> CarColor.YELLOW
                    else -> CarColor.PRIMARY
                }
                val ratePart = if (next.turnRateDegPerSec >= 6.0) " · ${next.turnRateDegPerSec.roundToInt()}°/s" else ""
                builder
                    .setBackgroundColor(color)
                    .setNavigationInfo(
                        MessageInfo.Builder("${next.badgeCode} · ${next.title}")
                            .setText("${com.openradar.core.engine.navigation.NavigationGuidanceEngine.formatDisplayDistance(next.distanceMeters, state.unitMetric)}$ratePart")
                            .build(),
                    )
            }

            else -> {
                builder
                    .setBackgroundColor(CarColor.PRIMARY)
                    .setNavigationInfo(
                        MessageInfo.Builder(state.currentStreetName ?: "OpenRadar Clear")
                            .setText("${state.detectorLabel} · ${state.manifestName}")
                            .build(),
                    )
            }
        }

        val actionStripBuilder = ActionStrip.Builder()
            .addAction(
                Action.Builder()
                    .setTitle(
                        when {
                            bogey != null -> "Mute RD"
                            state.audioMuted -> "Unmute"
                            else -> "Mute"
                        },
                    )
                    .setOnClickListener {
                        if (bogey != null) controller.muteDetector() else controller.toggleMute()
                    }
                    .build(),
            )

        if (bogey != null && bogey.band != RadarBand.LASER) {
            actionStripBuilder.addAction(
                Action.Builder()
                    .setTitle("Lockout")
                    .setOnClickListener { controller.lockoutPrimaryBogey() }
                    .build(),
            )
        } else if (nav.isActive) {
            actionStripBuilder.addAction(
                Action.Builder()
                    .setTitle("End Nav")
                    .setOnClickListener { controller.cancelNavigation() }
                    .build(),
            )
        } else {
            actionStripBuilder.addAction(
                Action.Builder()
                    .setTitle(if (rally.active) "Rally ON" else "Rally")
                    .setOnClickListener { controller.toggleRallyCopilot() }
                    .build(),
            )
        }

        val mapActionStrip = ActionStrip.Builder()
            .addAction(Action.Builder().setTitle("+").setOnClickListener { surfaceRenderer.zoomIn() }.build())
            .addAction(Action.Builder().setTitle("-").setOnClickListener { surfaceRenderer.zoomOut() }.build())
            .build()

        return builder
            .setActionStrip(actionStripBuilder.build())
            .setMapActionStrip(mapActionStrip)
            .build()
    }

    private fun buildCarStep(step: NavStep): Step {
        val mType = mapManeuverType(step.maneuver)
        val mb = Maneuver.Builder(mType)
        val exitNum = step.roundaboutExit
        if (mType == Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CCW && exitNum != null) {
            mb.setRoundaboutExitNumber(exitNum.coerceAtLeast(1))
        }
        val sb = Step.Builder(step.instruction).setManeuver(mb.build())
        if (step.roadName.isNotBlank()) sb.setRoad(step.roadName)
        return sb.build()
    }

    private fun mapManeuverType(m: NavManeuverType): Int = when (m) {
        NavManeuverType.DEPART -> Maneuver.TYPE_DEPART
        NavManeuverType.STRAIGHT -> Maneuver.TYPE_STRAIGHT
        NavManeuverType.SLIGHT_LEFT -> Maneuver.TYPE_TURN_SLIGHT_LEFT
        NavManeuverType.LEFT -> Maneuver.TYPE_TURN_NORMAL_LEFT
        NavManeuverType.SHARP_LEFT -> Maneuver.TYPE_TURN_SHARP_LEFT
        NavManeuverType.SLIGHT_RIGHT -> Maneuver.TYPE_TURN_SLIGHT_RIGHT
        NavManeuverType.RIGHT -> Maneuver.TYPE_TURN_NORMAL_RIGHT
        NavManeuverType.SHARP_RIGHT -> Maneuver.TYPE_TURN_SHARP_RIGHT
        NavManeuverType.U_TURN_LEFT -> Maneuver.TYPE_U_TURN_LEFT
        NavManeuverType.U_TURN_RIGHT -> Maneuver.TYPE_U_TURN_RIGHT
        NavManeuverType.MERGE_LEFT -> Maneuver.TYPE_MERGE_LEFT
        NavManeuverType.MERGE_RIGHT -> Maneuver.TYPE_MERGE_RIGHT
        NavManeuverType.MERGE -> Maneuver.TYPE_MERGE_SIDE_UNSPECIFIED
        NavManeuverType.RAMP_LEFT -> Maneuver.TYPE_OFF_RAMP_NORMAL_LEFT
        NavManeuverType.RAMP_RIGHT -> Maneuver.TYPE_OFF_RAMP_NORMAL_RIGHT
        NavManeuverType.FORK_LEFT -> Maneuver.TYPE_FORK_LEFT
        NavManeuverType.FORK_RIGHT -> Maneuver.TYPE_FORK_RIGHT
        NavManeuverType.ROUNDABOUT -> Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CCW
        NavManeuverType.ARRIVE -> Maneuver.TYPE_DESTINATION
    }

    private fun toCarDistance(meters: Double, metric: Boolean): Distance {
        val m = meters.coerceAtLeast(0.0)
        return if (metric) {
            if (m >= 1_000.0) Distance.create(m / 1_000.0, Distance.UNIT_KILOMETERS_P1)
            else Distance.create(m, Distance.UNIT_METERS)
        } else {
            val miles = m / MILE_TO_METERS
            if (miles >= 0.2) Distance.create(miles, Distance.UNIT_MILES_P1)
            else Distance.create(m * 3.28084, Distance.UNIT_FEET)
        }
    }

    private data class QuadState(
        val eng: com.openradar.core.engine.model.EngineState,
        val det: com.openradar.core.radar.DetectorStatus,
        val nav: ActiveNavigationState,
        val rally: com.openradar.core.engine.rally.RallyCopilotState,
    )
}
