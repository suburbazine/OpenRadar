package com.openradar.app.auto

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarColor
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.MessageInfo
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.openradar.app.engine.RadarEngineController
import com.openradar.core.engine.model.ThreatSeverity
import com.openradar.core.radar.RadarBand
import com.openradar.core.radar.RadarDirection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Android Auto NavigationTemplate Screen displaying live Uniden radar bogeys, fused spatial
 * police/camera/aircraft threats, and driver-safe 1-tap Mute / Lockout / Range controls.
 */
class OpenRadarCarScreen(
    carContext: CarContext,
    private val controller: RadarEngineController,
    private val surfaceRenderer: CarTacticalSurfaceRenderer,
) : Screen(carContext) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collectJob: Job? = null
    private var lastTemplateSig: String = ""

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                startObserving()
            }

            override fun onStop(owner: LifecycleOwner) {
                collectJob?.cancel()
                collectJob = null
            }

            override fun onDestroy(owner: LifecycleOwner) {
                scope.cancel()
            }
        })
    }

    private fun startObserving() {
        collectJob?.cancel()
        collectJob = scope.launch {
            combine(controller.engineState, controller.detectorStatus) { eng, det -> eng to det }
                .collect { (eng, det) ->
                    val bogey = det.activeBogeys.firstOrNull { !it.muted }
                    val threat = eng.activeThreats.firstOrNull { !it.muted }
                    val sig = listOf(
                        bogey?.band,
                        bogey?.frequencyLabel,
                        bogey?.signalStrength,
                        threat?.id,
                        threat?.subtitle,
                        eng.currentStreetName,
                        eng.audioMuted,
                        eng.detectorLabel,
                    ).joinToString("|")
                    if (sig != lastTemplateSig) {
                        lastTemplateSig = sig
                        invalidate()
                    }
                }
        }
    }

    override fun onGetTemplate(): Template {
        val state = controller.engineState.value
        val det = controller.detectorStatus.value
        val bogey = det.activeBogeys.firstOrNull { !it.muted }
        val topThreat = state.activeThreats.firstOrNull { !it.muted }

        val (title, subtitle, cardColor) = when {
            bogey != null -> {
                val arrow = when (bogey.direction) {
                    RadarDirection.FRONT -> "FRONT"
                    RadarDirection.SIDE -> "SIDE"
                    RadarDirection.REAR -> "REAR"
                    RadarDirection.UNKNOWN -> ""
                }
                val color = if (bogey.band == RadarBand.LASER || bogey.band == RadarBand.KA) {
                    CarColor.RED
                } else {
                    CarColor.YELLOW
                }
                Triple(
                    "${bogey.band.name} ${bogey.frequencyLabel}",
                    "Signal ${bogey.signalStrength}/8 ${if (arrow.isNotEmpty()) "· $arrow" else ""}".trim(),
                    color,
                )
            }
            topThreat != null -> {
                val color = when (topThreat.severity) {
                    ThreatSeverity.CRITICAL -> CarColor.RED
                    ThreatSeverity.HIGH -> CarColor.YELLOW
                    else -> CarColor.PRIMARY
                }
                Triple(topThreat.title, topThreat.subtitle.ifBlank { state.detectorLabel }, color)
            }
            else -> {
                Triple(
                    state.currentStreetName ?: "OpenRadar Clear",
                    "${state.detectorLabel} · ${state.manifestName}",
                    CarColor.PRIMARY,
                )
            }
        }

        val navInfo = MessageInfo.Builder(title)
            .setText(subtitle)
            .build()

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
        } else {
            actionStripBuilder.addAction(
                Action.Builder()
                    .setTitle(if (state.darkTheme) "Day" else "Night")
                    .setOnClickListener { controller.toggleDarkTheme() }
                    .build(),
            )
        }

        val mapActionStrip = ActionStrip.Builder()
            .addAction(
                Action.Builder()
                    .setTitle("+")
                    .setOnClickListener { surfaceRenderer.zoomIn() }
                    .build(),
            )
            .addAction(
                Action.Builder()
                    .setTitle("-")
                    .setOnClickListener { surfaceRenderer.zoomOut() }
                    .build(),
            )
            .build()

        return NavigationTemplate.Builder()
            .setBackgroundColor(cardColor)
            .setNavigationInfo(navInfo)
            .setActionStrip(actionStripBuilder.build())
            .setMapActionStrip(mapActionStrip)
            .build()
    }
}
