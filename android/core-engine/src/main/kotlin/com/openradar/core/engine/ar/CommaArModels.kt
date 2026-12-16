package com.openradar.core.engine.ar

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonTransformingSerializer
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale
import kotlin.math.abs

@Serializable
enum class ArDisplayMode {
    OFF,
    AUTO_TURN,
    SPLIT,
    FULLSCREEN,
}

@Serializable
enum class ArCameraLens {
    AUTO,
    WIDE,
    NARROW,
    QCAM,
    NARROW_HQ,
    WIDE_HQ,
    ATLAS_HQ,
    ;

    val wireName: String
        get() = when (this) {
            AUTO, WIDE -> "wide"
            NARROW -> "narrow"
            QCAM -> "qcam"
            NARROW_HQ -> "narrow_hq"
            WIDE_HQ -> "wide_hq"
            ATLAS_HQ -> "atlas_hq"
        }

    val isHq: Boolean
        get() = this == NARROW_HQ || this == WIDE_HQ || this == ATLAS_HQ

    val isAtlas: Boolean
        get() = this == ATLAS_HQ

    fun fallbackStandard(): ArCameraLens = when (this) {
        NARROW_HQ, ATLAS_HQ -> NARROW
        WIDE_HQ -> WIDE
        else -> this
    }

    companion object {
        fun fromWireName(name: String?): ArCameraLens = when (name?.trim()?.lowercase(Locale.US)) {
            "wide", "wide_road", "ecam" -> WIDE
            "narrow", "road", "fcam" -> NARROW
            "qcam" -> QCAM
            "narrow_hq" -> NARROW_HQ
            "wide_hq" -> WIDE_HQ
            "atlas_hq", "atlas" -> ATLAS_HQ
            else -> AUTO
        }
    }
}

@Serializable
enum class LeadAssistSensitivity {
    EARLY,
    NORMAL,
    LATE,
}

@Serializable
enum class DashcamStorageMode(val label: String) {
    /** Prefer mounted removable microSD card automatically; fall back to internal storage if absent. */
    AUTO_SD("Auto SD"),

    /** Strictly write to removable microSD only (zero internal eMMC/UFS wear; pauses if card absent). */
    SD_ONLY("SD Only"),

    /** Always write to internal storage. */
    INTERNAL("Internal"),
}

data class DashcamStorageCandidate(
    val path: String,
    val isRemovable: Boolean,
    val isMounted: Boolean,
    val isWritable: Boolean,
    val availableBytes: Long,
)

/**
 * Deterministic removable-SD vs internal-storage target selector for [CommaDashcamRecorder].
 */
object DashcamStorageSelector {
    fun select(
        candidates: List<DashcamStorageCandidate>,
        mode: DashcamStorageMode,
    ): DashcamStorageCandidate? {
        val usable = candidates.filter { it.isMounted && it.isWritable && it.path.isNotBlank() }
        val removable = usable.filter { it.isRemovable }.maxByOrNull { it.availableBytes }
        val internal = usable.filter { !it.isRemovable }.maxByOrNull { it.availableBytes }
        return when (mode) {
            DashcamStorageMode.AUTO_SD -> removable ?: internal
            DashcamStorageMode.SD_ONLY -> removable
            DashcamStorageMode.INTERNAL -> internal
        }
    }
}

/**
 * Pure policy governing cold-boot removable-SD mount retries and mid-recording
 * Internal -> SD promotion / SD-eject safety for [CommaDashcamRecorder].
 */
object DashcamStorageMountPolicy {
    /** Bounded cold-boot retry backoff delays (ms) when Android mounts microSD after app start. */
    val coldBootRetryDelaysMs: LongArray = longArrayOf(3_000L, 8_000L, 18_000L, 35_000L)

    /**
     * Returns the next retry delay in ms when removable SD is desired (`AUTO_SD` or `SD_ONLY`)
     * but not yet mounted at boot; returns `null` once mounted, in `INTERNAL` mode, or retries exhausted.
     */
    fun nextColdBootRetryDelayMs(
        mode: DashcamStorageMode,
        removableSdAvailable: Boolean,
        attemptIndex: Int,
    ): Long? {
        if (mode == DashcamStorageMode.INTERNAL || removableSdAvailable) return null
        if (attemptIndex < 0 || attemptIndex >= coldBootRetryDelaysMs.size) return null
        return coldBootRetryDelaysMs[attemptIndex]
    }

    /** True when a segment started on Internal fallback in `AUTO_SD` should rotate onto a newly mounted SD card. */
    fun shouldPromoteActiveSegmentToSd(
        mode: DashcamStorageMode,
        activeSegmentOnSd: Boolean,
        newlyResolvedOnSd: Boolean,
    ): Boolean = mode == DashcamStorageMode.AUTO_SD && !activeSegmentOnSd && newlyResolvedOnSd

    /** True when an active segment writing to removable SD must stop immediately because the card went away. */
    fun shouldAbortActiveSegmentOnUnmount(
        activeSegmentOnSd: Boolean,
        newlyResolvedOnSd: Boolean,
    ): Boolean = activeSegmentOnSd && !newlyResolvedOnSd
}

@Serializable
data class CommaArSettings(
    val enabled: Boolean = true,
    val autoDiscover: Boolean = true,
    val manualHost: String = "",
    val wsPort: Int = 8091,
    val discoveryPort: Int = 8092,
    val displayMode: ArDisplayMode = ArDisplayMode.AUTO_TURN,
    val cameraLens: ArCameraLens = ArCameraLens.AUTO,
    val autoArTriggerDistanceMeters: Double = 280.0,
    val autoArHoldAfterTurnSeconds: Double = 4.0,
    val wideLensBelowMph: Double = 28.0,
    val splitMapFraction: Float = 0.42f,
    val showChronosPath: Boolean = true,
    val showLaneLines: Boolean = true,
    val showLeadBrackets: Boolean = true,
    val showNavRouteCarpet: Boolean = true,
    val showNavTurnArrows: Boolean = true,
    val showRoadThreats: Boolean = true,
    val showSkyAircraft: Boolean = true,
    val showCommaStatusPills: Boolean = true,
    // Comma Driver Assistance (Lead-Vehicle Closing Speed / FCW & Cut-In Warnings)
    val leadAssistEnabled: Boolean = true,
    val closingSpeedWarningEnabled: Boolean = true,
    val cutInWarningEnabled: Boolean = true,
    val leadAssistSensitivity: LeadAssistSensitivity = LeadAssistSensitivity.NORMAL,
    val leadAssistAudioAlerts: Boolean = true,
    val leadAssistVoiceWarnings: Boolean = false,
    val leadAssistMinSpeedMph: Int = 15,
    // Tbox NPU Vision Co-Processor (5 FPS INT8 on Qualcomm Hexagon NNAPI + ML Kit OCR)
    val tboxVisionEnabled: Boolean = true,
    val visionTrafficLightsEnabled: Boolean = true,
    val visionEmergencyLightsEnabled: Boolean = true,
    val visionSpeedSignOcrEnabled: Boolean = true,
    val visionHazardsEnabled: Boolean = true,
    // Multi-Entity All-Vehicle 3D Kalman Tracking, Trajectory Plotting & Path-Intersect Alerts
    val visionMultiEntityTrackingEnabled: Boolean = true,
    val visionEntityPathPlotEnabled: Boolean = true,
    val visionPathIntersectAlertsEnabled: Boolean = true,
    val visionThermalThrottleEnabled: Boolean = true,
    // Bidirectional Tactical & Vision Bridge back to Comma (sunnypilot advisory uplink)
    val tboxTelemetryBridgeEnabled: Boolean = true,
    val bridgeEnforcementSlowdownEnabled: Boolean = true,
    val bridgeTrafficSlowdownEnabled: Boolean = true,
    val bridgeRainHeadwayEnabled: Boolean = true,
    // Native Vehicle BSM (LCA11), Ultrasonic Parking Sensors (PAS11), and OEM MFC Fusion
    val showBlindSpotIndicators: Boolean = true,
    val showParkingOverlay: Boolean = true,
    val mfcFusionEnabled: Boolean = true,
    // Comma AR Link v1 — 4K WDR Atlas (2688x2160) & 4MP HQ (2688x1520) Multi-Stream Vision & Ring Dashcam
    val atlas4kEnabled: Boolean = true,
    val atlasBitrateMbps: Int = 20,
    val atlasFps: Int = 15,
    val hqDualStreamVisionEnabled: Boolean = true,
    val hqDashcamEnabled: Boolean = false,
    val hqDashcamStorageMode: DashcamStorageMode = DashcamStorageMode.AUTO_SD,
    val hqDashcamMaxStorageGb: Int = 4,
    val hqDashcamSegmentSeconds: Int = 60,
    val hqDashcamAutoLockEvents: Boolean = true,
    val hqBitrateMbps: Int = 15,
    val hqFps: Int = 20,
    val allowHqOverNonLan: Boolean = false,
    // USB 3.0 / GNSS-denied Resilience: Comma Four GNSS failover + Visual-Inertial Road Map-Matching
    val commaGnssFailoverEnabled: Boolean = true,
    val visualRoadNavigationEnabled: Boolean = true,
)

/**
 * Pixel rectangle of a single panel inside the 4K UHD `atlas_hq` (`2688x2160`) frame-packed image.
 */
@Serializable
data class CommaArAtlasRect(
    val x: Int = 0,
    val y: Int = 0,
    val w: Int = 0,
    val h: Int = 0,
    val srcCropY: Int = 0,
)

/**
 * Dual-camera frame layout advertised in `capabilities.atlasLayout` for `atlas_hq` (`cam_id = 5`).
 */
@Serializable
data class CommaArAtlasLayout(
    val width: Int = 2688,
    val height: Int = 2160,
    val narrow: CommaArAtlasRect = CommaArAtlasRect(x = 0, y = 0, w = 2688, h = 1520, srcCropY = 0),
    val wide: CommaArAtlasRect = CommaArAtlasRect(x = 0, y = 1520, w = 2688, h = 640, srcCropY = 360),
)

/**
 * Per-panel optical geometry and 3x3 projection matrices exported inside `telemetry.atlas.panels`.
 * - [calibTransform]: projects `(xFwd, yRight, zDown)` directly into panel-local `[0..w) x [0..h)`.
 * - [atlasCalibTransform]: projects directly into full-atlas `[x..x+w) x [y..y+h)`.
 */
@Serializable
data class CommaArAtlasPanelCalib(
    val x: Int = 0,
    val y: Int = 0,
    val w: Int = 2688,
    val h: Int = 1520,
    val srcCropY: Int = 0,
    val focalPx: Double = 2283.0,
    val cx: Double = 1344.0,
    val cy: Double = 760.0,
    val isFisheye: Boolean = false,
    val calibTransform: List<Double> = emptyList(),
    val atlasCalibTransform: List<Double> = emptyList(),
)

/**
 * Dual-panel calibration block sent on every 20 Hz telemetry frame whenever `atlas_hq` is subscribed.
 */
@Serializable
data class CommaArAtlasTelemetry(
    val camId: Int = CommaArVideoFrameHeader.CAM_ATLAS_HQ,
    val width: Int = 2688,
    val height: Int = 2160,
    val panels: Map<String, CommaArAtlasPanelCalib> = emptyMap(),
)

/**
 * Server capability block advertised in both UDP :8092 discovery beacons and `GET /health`.
 */
@Serializable
data class CommaArCapabilities(
    val multiStream: Boolean = false,
    val hq4mp: Boolean = false,
    val atlas4k: Boolean = false,
    val maxHqWidth: Int = 2688,
    val maxHqHeight: Int = 1520,
    val maxHqBitrateBps: Int = 25_000_000,
    val atlasLayout: CommaArAtlasLayout? = null,
)

/**
 * Live 4MP HQ encoder health block from `GET /health` (`hq`).
 */
@Serializable
data class CommaArHqHealth(
    val connected: Boolean = false,
    val activeMask: Int = 0,
    val activeCameras: List<String> = emptyList(),
    val bitrateBps: Int = 15_000_000,
    val fps: Int = 20,
)

/**
 * Per-stream camera calibration exported in telemetry `streamCalibs` when subscribed to 2+ streams.
 */
@Serializable
data class CommaArStreamCalib(
    val camId: Int = 0,
    val camWidth: Int = 1344,
    val camHeight: Int = 760,
    val focalPx: Double = 425.25,
    val isFisheye: Boolean = false,
    val calibTransform: List<Double> = emptyList(),
)

/**
 * UDP discovery beacon broadcast by Comma AR Link v1 on `discoveryPort` (default 8092).
 */
@Serializable
data class CommaArBeacon(
    val proto: String,
    val dongleId: String = "",
    val deviceType: String = "",
    val carFingerprint: String = "",
    val wsPort: Int = 8091,
    val cameras: List<String> = emptyList(),
    val hqCameras: List<String> = emptyList(),
    val capabilities: CommaArCapabilities = CommaArCapabilities(),
    val started: Boolean = false,
)

/**
 * Lane line or road edge polyline in calibrated device/car coordinates (`[xFwd, yRight, zDown]`).
 */
@Serializable
data class CommaArLane(
    val prob: Double = 0.0,
    val pts: List<List<Double>> = emptyList(),
)

/**
 * Accepts standard `CommaArLane` JSON objects (`{"prob": ..., "pts": [...]}`), road-edge objects
 * using `"std"` instead of `"prob"`, or bare point arrays (`[[x, y, z], ...]`).
 */
object FlexibleCommaArLaneSerializer : JsonTransformingSerializer<CommaArLane>(CommaArLane.serializer()) {
    override fun transformDeserialize(element: JsonElement): JsonElement = when (element) {
        is JsonArray -> buildJsonObject {
            put("prob", JsonPrimitive(1.0))
            put("pts", element)
        }
        is JsonObject -> {
            if ("prob" !in element && "std" in element) {
                val std = element["std"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                buildJsonObject {
                    element.forEach { (k, v) -> put(k, v) }
                    put("prob", JsonPrimitive((1.0 - std).coerceIn(0.0, 1.0)))
                }
            } else {
                element
            }
        }
        else -> element
    }
}

/**
 * Lead vehicle track following openpilot `radarState` conventions:
 * [dRel] forward distance in meters, [yRel] lateral offset in meters (positive = left,
 * negated to `yRight = -yRel` when projecting in device frame), [vRel] relative speed in m/s.
 */
@Serializable
data class CommaArLead(
    val dRel: Double = 0.0,
    val yRel: Double = 0.0,
    val vRel: Double = 0.0,
    val prob: Double = 0.0,
    val radar: Boolean = false,
)

/**
 * Native millimeter-wave radar track exported by Comma AR Link v1 (`radarTracks` shim, up to 32 tracks at 20 Hz).
 *
 * Coordinate convention matches [CommaArLead] 1:1:
 * - [dRel]: meters forward from front bumper (`0.1°` azimuth-corrected on Mando)
 * - [yRel]: meters lateral **positive-LEFT** (negate to `yRight = -yRel` in OpenRadar car frame)
 * - [vRel]: relative longitudinal velocity (m/s; negative = closing)
 * - [vLead]: absolute longitudinal velocity (`vEgo + vRel`, m/s)
 * - [aRel]: on-chip Doppler relative longitudinal acceleration (`REL_ACCEL`, m/s²; negative = braking)
 * - [yvRel]: lateral velocity **positive-LEFT** (negate to `vyRight = -yvRel`)
 * - [leadIndex]: `0` (`leadOne`), `1` (`leadTwo`), or `-1` (adjacent / non-lead track)
 * - [rcs]: 77 GHz Radar Cross-Section in dBsm (`UNKNOWN_1`; typical cars `+8..+15 dBsm`, trucks `>= +20 dBsm`, clutter lower; `null` on non-Mando radars)
 * - [state]: Mando `STATE` (`3` = standard active track, `4` = alternate active state)
 * - [state2]: Mando `STATE_2` (`3` strongly correlates with moving vehicles; `0` more often stationary/clutter)
 */
@Serializable
data class CommaArRadarTrack(
    val trackId: Int = -1,
    val dRel: Double = 0.0,
    val yRel: Double = 0.0,
    val vRel: Double = 0.0,
    val vLead: Double = 0.0,
    val aRel: Double = 0.0,
    val yvRel: Double = 0.0,
    val leadIndex: Int = -1,
    val rcs: Int? = null,
    val state: Int = 0,
    val state2: Int = 0,
) {
    /** Lateral offset in OpenRadar car frame (meters positive-RIGHT). */
    val yRightM: Double get() = -yRel

    /** Lateral velocity in OpenRadar car frame (m/s positive-RIGHT). */
    val vyRightMps: Double get() = -yvRel

    /** True when openpilot `radard` promoted this track as `leadOne` (`0`) or `leadTwo` (`1`). */
    val isConfirmedLead: Boolean get() = leadIndex in 0..1

    /** True when extended Mando IPC metadata (`rcs`, `state`, `state2`) is present on this track. */
    val hasMandoMetadata: Boolean get() = rcs != null || state != 0 || state2 != 0

    /**
     * Hardware-level clutter discriminator using Mando `STATE_2` + 77 GHz `RCS`:
     * rejects weak curbs/guardrails/poles (`rcs <= -2`, or `state2 == 0` with `rcs < 4`)
     * while always passing confirmed leads and falling back cleanly when metadata is absent.
     */
    val isLikelyClutter: Boolean
        get() {
            if (isConfirmedLead || !hasMandoMetadata) return false
            if (rcs != null && rcs <= -2) return true
            if (state2 == 0 && rcs != null && rcs < 4) return true
            return false
        }

    /** Resolved absolute longitudinal speed (m/s), falling back to `vEgo + vRel` if `vLead` is zeroed. */
    fun resolvedWorldSpeedMps(vEgoMps: Double): Double =
        if (vLead.isFinite() && abs(vLead) > 1e-3) vLead else (vEgoMps + vRel)

    /**
     * Returns true when this radar track represents a real same-direction vehicle rather than
     * stationary roadside guardrail/curb/bridge clutter or oncoming opposite-lane traffic,
     * combining `leadIndex`, Mando `STATE_2`, 77 GHz `RCS`, and signed forward world speed.
     */
    fun isLikelyVehicle(vEgoMps: Double): Boolean {
        if (isConfirmedLead) return true
        if (isLikelyClutter) return false
        // Require positive same-direction forward speed (rejects oncoming left-lane traffic &
        // median/guardrail multipath reflections whose vLead is negative or near zero!)
        val signedWorldSpeed = resolvedWorldSpeedMps(vEgoMps)
        if (!signedWorldSpeed.isFinite() || signedWorldSpeed <= 0.0) return false
        if (!hasMandoMetadata) {
            return signedWorldSpeed >= 3.5
        }
        return when (state2) {
            3 -> (rcs == null || rcs >= 2) && signedWorldSpeed >= 2.2
            0 -> (rcs == null || rcs >= 8) && signedWorldSpeed >= 5.0
            else -> (rcs == null || rcs >= 3) && signedWorldSpeed >= 3.5
        }
    }

    /** Infers baseline vehicle class for radar-only tracks prior to camera classification. */
    fun inferredRadarVehicleKind(): TrackedEntityKind =
        if (rcs != null && rcs >= 20) TrackedEntityKind.TRUCK else TrackedEntityKind.CAR
}

/**
 * Rear corner radar Blind-Spot Monitoring (BSM), Rear Cross-Traffic Alert (RCTA), and Rear
 * Collision Warning (RCW) state exported from HKMC `LCA11` (`0x58B` @ 20 Hz, Bus 0).
 *
 * Indicator levels follow `hyundai_can.dbc`:
 * - `0` = Clear
 * - `1` = Stage 1 (Amber solid — vehicle in blind spot)
 * - `2` = Stage 2 (Red flashing critical — turn signal conflict / imminent lane change collision)
 * - `3` = Sensor fault / radar blinded
 */
@Serializable
data class CommaArBsmState(
    val available: Boolean = false,
    val stat: Int = 0,
    val indLeft: Int = 0,
    val indRight: Int = 0,
    val rctaStat: Int = 0,
    val rctaLeft: Int = 0,
    val rctaRight: Int = 0,
    val rcwStat: Int = 0,
    val rcwWarning: Int = 0,
    val soundWarnStat: Int = 0,
    val cornerWarnMask: Int = 0,
    val cluSoundWarn: Boolean = false,
) {
    /** True when the LCA/BSM corner radars report a fault or blockage (`CF_Lca_Stat == 3`). */
    val isFaultOrBlinded: Boolean
        get() = available && (stat == 3 || indLeft == 3 || indRight == 3)

    /** Effective left blind-spot alert level (`0` clear, `1` amber, `2` critical red). */
    fun leftLevel(fallbackFlag: Boolean = false): Int = when {
        indLeft == 2 -> 2
        indLeft == 1 -> 1
        indLeft == 0 && fallbackFlag -> 1
        else -> 0
    }

    /** Effective right blind-spot alert level (`0` clear, `1` amber, `2` critical red). */
    fun rightLevel(fallbackFlag: Boolean = false): Int = when {
        indRight == 2 -> 2
        indRight == 1 -> 1
        indRight == 0 && fallbackFlag -> 1
        else -> 0
    }

    val hasActiveRcta: Boolean
        get() = available && (rctaLeft in 1..2 || rctaRight in 1..2)

    val isCriticalRcta: Boolean
        get() = available && (rctaLeft == 2 || rctaRight == 2)

    val hasActiveRcw: Boolean
        get() = available && rcwWarning in 1..2
}

/**
 * Ultrasonic Parking Assist System (`PAS11`, `0x436` @ 20 Hz, Bus 0) and 360° Around-View Monitor
 * (`AVM_HU_PE_00`, `0x55B`) state.
 *
 * Each zone (`fl/fc/fr`, `rl/rc/rr`) encodes proximity per `hyundai_can.dbc`:
 * - `0` = Clear
 * - `1` = Far (Green)
 * - `2` = Mid (Amber)
 * - `3` = Close / Imminent (Red)
 * - `7` = Sensor fault / obstructed
 */
@Serializable
data class CommaArParkingState(
    val available: Boolean = false,
    val option: Int = 0,
    val systemOn: Int = 0,
    val distanceMode: Int = 0,
    val fl: Int = 0,
    val fc: Int = 0,
    val fr: Int = 0,
    val rl: Int = 0,
    val rc: Int = 0,
    val rr: Int = 0,
    val frontSound: Int = 0,
    val rearSound: Int = 0,
    val checkSound: Int = 0,
    val avmActive: Boolean = false,
    val avmView: Int = 0,
) {
    val hasFrontSensors: Boolean
        get() = option >= 2 || fl in 1..3 || fc in 1..3 || fr in 1..3

    val maxFrontLevel: Int
        get() = maxOf(validLevel(fl), validLevel(fc), validLevel(fr))

    val maxRearLevel: Int
        get() = maxOf(validLevel(rl), validLevel(rc), validLevel(rr))

    val maxZoneLevel: Int
        get() = maxOf(maxFrontLevel, maxRearLevel)

    val hasSensorFault: Boolean
        get() = available && (systemOn == 3 || fl == 7 || fc == 7 || fr == 7 || rl == 7 || rc == 7 || rr == 7)

    val hasActiveAlert: Boolean
        get() = available && (maxZoneLevel > 0 || frontSound in 1..3 || rearSound in 1..3)

    /**
     * Auto-visibility gate for the top-down ultrasonic overlay: displays ONLY during low-speed
     * maneuvers (`<= 6.5 m/s` / ~14.5 mph) when PAS/AVM/Reverse or an ultrasonic zone is active,
     * staying 100% hidden at normal road and highway speeds.
     */
    fun shouldShowOverlay(vEgoMps: Double, gear: String): Boolean {
        if (!available) return false
        val safeSpeed = if (vEgoMps.isFinite()) abs(vEgoMps) else 0.0
        if (safeSpeed > MAX_PARKING_OVERLAY_SPEED_MPS) return false
        val inReverse = gear.equals("reverse", ignoreCase = true)
        return hasActiveAlert || systemOn in 1..2 || avmActive || inReverse
    }

    companion object {
        const val MAX_PARKING_OVERLAY_SPEED_MPS = 6.5 // ~14.5 mph

        fun validLevel(raw: Int): Int = if (raw in 1..3) raw else 0
    }
}

/**
 * Optional OEM Mobileye Q3 MFC vision object slot (Bus 1 `0x238–0x24F` @ 33.3 Hz, Phase 2).
 * Uses the same coordinate convention as [CommaArRadarTrack]: `dRel` meters forward, `yRel`
 * meters lateral positive-LEFT (`yRightM = -yRel`), `widthM` optical vehicle width in meters.
 */
@Serializable
data class CommaArMfcObject(
    val slot: Int = 0,
    val trackId: Int = -1,
    val dRel: Double = 0.0,
    val yRel: Double = 0.0,
    val widthM: Double = 0.0,
    val vRel: Double = 0.0,
    val objClass: Int = 0,
    val state: Int = 0,
) {
    /** Lateral offset in OpenRadar car frame (meters positive-RIGHT). */
    val yRightM: Double get() = -yRel

    fun inferredVehicleKind(): TrackedEntityKind = when {
        widthM.isFinite() && widthM >= 2.25 -> TrackedEntityKind.TRUCK
        widthM.isFinite() && widthM in 0.35..1.05 -> TrackedEntityKind.MOTORCYCLE
        objClass == 2 -> TrackedEntityKind.TRUCK
        objClass == 3 -> TrackedEntityKind.MOTORCYCLE
        objClass == 4 -> TrackedEntityKind.PEDESTRIAN
        else -> TrackedEntityKind.CAR
    }
}

/**
 * OEM Mobileye Q3 Multi-Function Camera (`MFC`, e.g. Kia Stinger `95740-J5000`) telemetry exported
 * from Bus 2 `LKAS11` (`0x340`) & `LKAS12` (`0x53E`), Bus 0/1 `FCA11` (`0x38D`), and Phase 2
 * Bus 1 vision object slots (`0x238–0x24F`).
 */
@Serializable
data class CommaArMfcState(
    val available: Boolean = false,
    val fcwSysState: Int = 0,
    val fcwWarning: Int = 0,
    val fcwBasReq: Boolean = false,
    val fusionState: Int = 0,
    val ldwsLeftWarning: Int = 0,
    val ldwsRightWarning: Int = 0,
    val sysWarning: Int = 0,
    val hbaSysState: Int = 0,
    val hbaLamp: Boolean = false,
    val fcaStatus: Int = 0,
    val fcaWarn: Int = 0,
    val fcaCmdAct: Boolean = false,
    val fcaStopReq: Boolean = false,
    val fcaTtcMs: Int = 2550,
    val fcaRelVelMps: Double = 0.0,
    val dawStatus: Int = 0,
    val tsrStatus: Int = 0,
    val tsrSpeedKph: Int = 0,
    val objects: List<CommaArMfcObject> = emptyList(),
) {
    val isFcaEmergencyBraking: Boolean
        get() = available && (fcaCmdAct || fcaStopReq || fcwBasReq)

    val isForwardCollisionWarning: Boolean
        get() = available && (fcwWarning in 1..2 || fcaWarn in 1..2 || isFcaEmergencyBraking)

    val isCriticalForwardWarning: Boolean
        get() = available && (isFcaEmergencyBraking || fcwWarning == 2 || fcaWarn == 2)

    val hasLaneDepartureLeft: Boolean
        get() = available && ldwsLeftWarning in 1..2

    val hasLaneDepartureRight: Boolean
        get() = available && ldwsRightWarning in 1..2

    val validFcaTtcSec: Double?
        get() = if (available && fcaTtcMs in 50..2500) fcaTtcMs / 1000.0 else null

    val validTsrSpeedKph: Int?
        get() = tsrSpeedKph.takeIf { available && tsrStatus in 1..2 && it in 10..200 }

    fun activeObjects(): List<CommaArMfcObject> {
        if (!available || objects.isEmpty()) return emptyList()
        return objects.filter {
            it.dRel.isFinite() &&
                it.yRel.isFinite() &&
                it.vRel.isFinite() &&
                it.dRel in 0.5..180.0 &&
                abs(it.yRel) <= 30.0
        }
    }
}

/**
 * Real-time telemetry frame sent over WebSocket text messages in Comma AR Link v1.
 */
@Serializable
data class CommaArTelemetry(
    val type: String = "telemetry",
    val tsNs: Long = 0L,
    val frameId: Long = 0L,
    val cam: String = "wide",
    val camWidth: Int = 1928,
    val camHeight: Int = 1208,
    val focalPx: Double = 567.0,
    val isFisheye: Boolean = false,
    val calibTransform: List<Double> = emptyList(),
    val rpyCalib: List<Double> = emptyList(),
    val wideFromDeviceEuler: List<Double> = emptyList(),
    val camHeightM: Double = 1.22,
    val vEgoMps: Double = 0.0,
    val steerDeg: Double = 0.0,
    val leftBlinker: Boolean = false,
    val rightBlinker: Boolean = false,
    val engaged: Boolean = false,
    val latActive: Boolean = false,
    val latMode: String = "",
    val hbaActive: Boolean = false,
    val hbaHigh: Boolean = false,
    val hbaReason: String = "",
    val started: Boolean = false,
    val gpsValid: Boolean = false,
    val gpsLat: Double = 0.0,
    val gpsLon: Double = 0.0,
    val gpsBearingDeg: Double = 0.0,
    val gpsAltM: Double = 0.0,
    val path: List<List<Double>> = emptyList(),
    val lanes: List<CommaArLane> = emptyList(),
    val edges: List<@Serializable(with = FlexibleCommaArLaneSerializer::class) CommaArLane> = emptyList(),
    val leads: List<CommaArLead> = emptyList(),
    /** True when native vehicle millimeter-wave radar is configured/active with zero errors. */
    val radarAvailable: Boolean = false,
    /** Active flags from `RadarData.Error` (e.g. `canError`, `radarFault`, `radarUnavailableTemporary`). */
    val radarErrors: List<String> = emptyList(),
    /** Up to 32 nearest active native radar tracks sorted by `(dRel, |yRel|, trackId)` at 20 Hz. */
    val radarTracks: List<CommaArRadarTrack> = emptyList(),
    /** Optional 3-axis Comma Four windshield IMU acceleration `[ax, ay, az]` in m/s² (`accelerometer.acceleration.v`). */
    val accelMps2: List<Double> = emptyList(),
    /** Optional vehicle gear shifter enum from `carState.gearShifter` (e.g. `"drive"`, `"reverse"`, `"park"`). */
    val gear: String = "",
    /** Convenience blind-spot boolean directly from `carState.leftBlindspot`. */
    val leftBlindspot: Boolean = false,
    /** Convenience blind-spot boolean directly from `carState.rightBlindspot`. */
    val rightBlindspot: Boolean = false,
    /** Optional detailed BSM / RCTA / RCW state from HKMC `LCA11` (`0x58B`). */
    val bsm: CommaArBsmState? = null,
    /** Optional ultrasonic parking sensor (`PAS11` `0x436`) + 360° AVM state. */
    val parking: CommaArParkingState? = null,
    /** Optional OEM Mobileye Q3 MFC (`LKAS11`/`LKAS12`/`FCA11` + Bus 1 vision tracks). */
    val mfc: CommaArMfcState? = null,
    /** Per-stream exact camera calibrations when subscribed to >1 simultaneous camera streams. */
    val streamCalibs: Map<String, CommaArStreamCalib> = emptyMap(),
    /** Exact dual-panel calibration matrices whenever `atlas_hq` (`cam_id = 5`) is subscribed. */
    val atlas: CommaArAtlasTelemetry? = null,
) {
    /**
     * Returns finite-checked, in-bounds native radar tracks ONLY when hardware radar is available
     * with zero active errors; returns an empty list on older C4 builds or radar faults.
     */
    fun activeRadarTracks(): List<CommaArRadarTrack> {
        if (!radarAvailable || radarErrors.isNotEmpty() || radarTracks.isEmpty()) return emptyList()
        return radarTracks.filter {
            it.dRel.isFinite() &&
                it.yRel.isFinite() &&
                it.vRel.isFinite() &&
                it.vLead.isFinite() &&
                it.aRel.isFinite() &&
                it.yvRel.isFinite() &&
                it.dRel in 0.5..200.0 &&
                abs(it.yRel) <= 40.0 &&
                abs(it.vRel) <= 100.0
        }
    }

    /** Resolved BSM state, falling back cleanly to `carState.leftBlindspot/rightBlindspot` if `bsm` object is absent. */
    fun resolvedBsm(): CommaArBsmState? = when {
        bsm != null -> bsm
        leftBlindspot || rightBlindspot -> CommaArBsmState(
            available = true,
            stat = 2,
            indLeft = if (leftBlindspot) 1 else 0,
            indRight = if (rightBlindspot) 1 else 0,
        )
        else -> null
    }

    fun resolvedLeftBlindspotLevel(): Int = resolvedBsm()?.leftLevel(leftBlindspot) ?: if (leftBlindspot) 1 else 0

    fun resolvedRightBlindspotLevel(): Int = resolvedBsm()?.rightLevel(rightBlindspot) ?: if (rightBlindspot) 1 else 0
}

/**
 * Exact 28-byte little-endian binary header for Comma AR Link v1 video packets (`<4sBBBBHHIQI`).
 *
 * Layout:
 * - `[0..3]`   magic: `"CARV"` (ASCII)
 * - `[4]`      version: uint8 (`1`)
 * - `[5]`      camId: uint8 (`0` = wide, `1` = narrow, `2` = qcam)
 * - `[6]`      codec: uint8 (`1` = H264, `2` = HEVC)
 * - `[7]`      flags: uint8 (bit 0 = keyframe)
 * - `[8..9]`   width: uint16 LE
 * - `[10..11]` height: uint16 LE
 * - `[12..15]` frameId: uint32 LE (stored as unsigned [Long])
 * - `[16..23]` timestampEofNs: uint64/int64 LE
 * - `[24..27]` payloadLen: uint32 LE (validated `<= Int.MAX_VALUE` and within packet bounds)
 */
data class CommaArVideoFrameHeader(
    val version: Int = VERSION_1,
    val camId: Int,
    val codec: Int,
    val flags: Int,
    val width: Int,
    val height: Int,
    val frameId: Long,
    val timestampEofNs: Long,
    val payloadLen: Int,
) {
    val isKeyframe: Boolean
        get() = (flags and FLAG_KEYFRAME) != 0

    val camName: String
        get() = when (camId) {
            CAM_WIDE -> "wide"
            CAM_NARROW -> "narrow"
            CAM_QCAM -> "qcam"
            CAM_NARROW_HQ -> "narrow_hq"
            CAM_WIDE_HQ -> "wide_hq"
            CAM_ATLAS_HQ -> "atlas_hq"
            else -> "cam_$camId"
        }

    val isHqStream: Boolean
        get() = camId == CAM_NARROW_HQ || camId == CAM_WIDE_HQ || camId == CAM_ATLAS_HQ

    val isAtlasStream: Boolean
        get() = camId == CAM_ATLAS_HQ

    val codecName: String
        get() = when (codec) {
            CODEC_H264 -> "H264"
            CODEC_HEVC -> "HEVC"
            else -> "UNKNOWN($codec)"
        }

    fun toHeaderBytes(): ByteArray {
        val out = ByteArray(HEADER_SIZE)
        out[0] = MAGIC_B0
        out[1] = MAGIC_B1
        out[2] = MAGIC_B2
        out[3] = MAGIC_B3
        out[4] = (version and 0xFF).toByte()
        out[5] = (camId and 0xFF).toByte()
        out[6] = (codec and 0xFF).toByte()
        out[7] = (flags and 0xFF).toByte()
        writeU16Le(out, 8, width)
        writeU16Le(out, 10, height)
        writeU32Le(out, 12, frameId)
        writeI64Le(out, 16, timestampEofNs)
        writeU32Le(out, 24, payloadLen.toLong())
        return out
    }

    fun encodePacket(payload: ByteArray): ByteArray {
        val sizedHeader = if (payloadLen == payload.size) this else copy(payloadLen = payload.size)
        val out = ByteArray(HEADER_SIZE + payload.size)
        sizedHeader.toHeaderBytes().copyInto(out, destinationOffset = 0)
        payload.copyInto(out, destinationOffset = HEADER_SIZE)
        return out
    }

    companion object {
        const val MAGIC = "CARV"
        const val HEADER_SIZE = 28
        const val VERSION_1 = 1

        const val CAM_WIDE = 0
        const val CAM_NARROW = 1
        const val CAM_QCAM = 2
        const val CAM_NARROW_HQ = 3
        const val CAM_WIDE_HQ = 4
        const val CAM_ATLAS_HQ = 5

        fun camIdForName(name: String): Int = when (name.trim().lowercase(Locale.US)) {
            "wide", "wide_road", "ecam" -> CAM_WIDE
            "narrow", "road", "fcam" -> CAM_NARROW
            "qcam" -> CAM_QCAM
            "narrow_hq" -> CAM_NARROW_HQ
            "wide_hq" -> CAM_WIDE_HQ
            "atlas_hq", "atlas" -> CAM_ATLAS_HQ
            else -> -1
        }

        fun isHqCameraName(name: String?): Boolean = when (name?.trim()?.lowercase(Locale.US)) {
            "narrow_hq", "wide_hq", "atlas_hq" -> true
            else -> false
        }

        const val CODEC_H264 = 1
        const val CODEC_HEVC = 2

        const val FLAG_KEYFRAME = 0x01

        private const val MAGIC_B0: Byte = 'C'.code.toByte()
        private const val MAGIC_B1: Byte = 'A'.code.toByte()
        private const val MAGIC_B2: Byte = 'R'.code.toByte()
        private const val MAGIC_B3: Byte = 'V'.code.toByte()

        /**
         * Parses a binary `CARV` video packet, validating magic, protocol version, and payload bounds.
         * Returns `null` for any malformed or truncated packet.
         */
        fun parse(bytes: ByteArray): Pair<CommaArVideoFrameHeader, ByteArray>? {
            if (bytes.size < HEADER_SIZE) return null
            if (bytes[0] != MAGIC_B0 || bytes[1] != MAGIC_B1 || bytes[2] != MAGIC_B2 || bytes[3] != MAGIC_B3) {
                return null
            }

            val version = bytes[4].toInt() and 0xFF
            if (version != VERSION_1) return null

            val camId = bytes[5].toInt() and 0xFF
            val codec = bytes[6].toInt() and 0xFF
            val flags = bytes[7].toInt() and 0xFF
            val width = readU16Le(bytes, 8)
            val height = readU16Le(bytes, 10)
            val frameId = readU32Le(bytes, 12)
            val timestampEofNs = readI64Le(bytes, 16)
            val payloadLenUnsigned = readU32Le(bytes, 24)

            if (payloadLenUnsigned > Int.MAX_VALUE.toLong()) return null
            val totalNeeded = HEADER_SIZE.toLong() + payloadLenUnsigned
            if (totalNeeded > bytes.size.toLong()) return null

            val payloadLen = payloadLenUnsigned.toInt()
            val payload = if (payloadLen == 0) {
                ByteArray(0)
            } else {
                bytes.copyOfRange(HEADER_SIZE, HEADER_SIZE + payloadLen)
            }

            val header = CommaArVideoFrameHeader(
                version = version,
                camId = camId,
                codec = codec,
                flags = flags,
                width = width,
                height = height,
                frameId = frameId,
                timestampEofNs = timestampEofNs,
                payloadLen = payloadLen,
            )
            return header to payload
        }

        private fun readU16Le(buf: ByteArray, off: Int): Int =
            (buf[off].toInt() and 0xFF) or
                ((buf[off + 1].toInt() and 0xFF) shl 8)

        private fun readU32Le(buf: ByteArray, off: Int): Long =
            (buf[off].toLong() and 0xFFL) or
                ((buf[off + 1].toLong() and 0xFFL) shl 8) or
                ((buf[off + 2].toLong() and 0xFFL) shl 16) or
                ((buf[off + 3].toLong() and 0xFFL) shl 24)

        private fun readI64Le(buf: ByteArray, off: Int): Long =
            (buf[off].toLong() and 0xFFL) or
                ((buf[off + 1].toLong() and 0xFFL) shl 8) or
                ((buf[off + 2].toLong() and 0xFFL) shl 16) or
                ((buf[off + 3].toLong() and 0xFFL) shl 24) or
                ((buf[off + 4].toLong() and 0xFFL) shl 32) or
                ((buf[off + 5].toLong() and 0xFFL) shl 40) or
                ((buf[off + 6].toLong() and 0xFFL) shl 48) or
                ((buf[off + 7].toLong() and 0xFFL) shl 56)

        private fun writeU16Le(buf: ByteArray, off: Int, value: Int) {
            buf[off] = (value and 0xFF).toByte()
            buf[off + 1] = ((value ushr 8) and 0xFF).toByte()
        }

        private fun writeU32Le(buf: ByteArray, off: Int, value: Long) {
            buf[off] = (value and 0xFFL).toByte()
            buf[off + 1] = ((value ushr 8) and 0xFFL).toByte()
            buf[off + 2] = ((value ushr 16) and 0xFFL).toByte()
            buf[off + 3] = ((value ushr 24) and 0xFFL).toByte()
        }

        private fun writeI64Le(buf: ByteArray, off: Int, value: Long) {
            buf[off] = (value and 0xFFL).toByte()
            buf[off + 1] = ((value ushr 8) and 0xFFL).toByte()
            buf[off + 2] = ((value ushr 16) and 0xFFL).toByte()
            buf[off + 3] = ((value ushr 24) and 0xFFL).toByte()
            buf[off + 4] = ((value ushr 32) and 0xFFL).toByte()
            buf[off + 5] = ((value ushr 40) and 0xFFL).toByte()
            buf[off + 6] = ((value ushr 48) and 0xFFL).toByte()
            buf[off + 7] = ((value ushr 56) and 0xFFL).toByte()
        }
    }
}

enum class CommaArConnectionStatus {
    DISABLED,
    DISCOVERING,
    CONNECTING,
    CONNECTED_IDLE,
    STREAMING,
    RECONNECTING,
    ERROR,
}

data class CommaArLinkState(
    val status: CommaArConnectionStatus = CommaArConnectionStatus.DISABLED,
    val host: String? = null,
    val dongleId: String? = null,
    val carFingerprint: String? = null,
    val activeCamera: String = "wide",
    val codecName: String = "",
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val videoFps: Float = 0f,
    val latencyMs: Int = 0,
    val frameId: Long = 0L,
    val telemetry: CommaArTelemetry? = null,
    val lastError: String? = null,
    val capabilities: CommaArCapabilities = CommaArCapabilities(),
    val hqConnected: Boolean = false,
    val activeStreams: List<String> = emptyList(),
    val hqStreamActive: Boolean = false,
    val hqStreamName: String? = null,
    val hqVideoWidth: Int = 0,
    val hqVideoHeight: Int = 0,
    val hqVideoFps: Float = 0f,
    val hqBitrateBps: Int = 15_000_000,
    val hqTargetFps: Int = 20,
) {
    /** True ONLY when the connected Comma bridge reports 4MP/4K HQ capability and `hq.connected`. */
    val hqReady: Boolean get() = (capabilities.hq4mp || capabilities.atlas4k) && hqConnected

    /** True ONLY when the connected Comma bridge reports `capabilities.atlas4k` and `hq.connected`. */
    val atlasReady: Boolean get() = capabilities.atlas4k && hqConnected

    /** True whenever `atlas_hq` (`cam_id = 5`) is actively subscribed as primary or secondary stream. */
    val atlasActive: Boolean
        get() = activeCamera == "atlas_hq" || hqStreamName == "atlas_hq" || "atlas_hq" in activeStreams
}

data class DashcamStatusState(
    val enabled: Boolean = false,
    val recording: Boolean = false,
    val manualRecording: Boolean = false,
    val sourceCamera: String = "",
    val activeClipSeconds: Int = 0,
    val savedClipsCount: Int = 0,
    val lockedClipsCount: Int = 0,
    val usedStorageMb: Long = 0L,
    val storageTargetLabel: String = "Internal",
    val usingRemovableSd: Boolean = false,
    val removableSdAvailable: Boolean = false,
    val availableStorageMb: Long = 0L,
    val storagePath: String = "",
    val lastEventLabel: String? = null,
    val lastError: String? = null,
)

object CommaArCodec {
    val json: Json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        isLenient = true
        encodeDefaults = true
    }

    fun parseBeacon(rawJson: String): Result<CommaArBeacon> = runCatching {
        json.decodeFromString<CommaArBeacon>(rawJson.removePrefix("\uFEFF").trim())
    }

    fun parseTelemetry(rawJson: String): Result<CommaArTelemetry> = runCatching {
        json.decodeFromString<CommaArTelemetry>(rawJson.removePrefix("\uFEFF").trim())
    }

    fun encodeBeacon(beacon: CommaArBeacon): String = json.encodeToString(beacon)

    fun encodeTelemetry(telemetry: CommaArTelemetry): String = json.encodeToString(telemetry)
}
