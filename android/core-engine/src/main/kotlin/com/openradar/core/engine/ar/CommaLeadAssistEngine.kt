package com.openradar.core.engine.ar

import com.openradar.core.engine.model.MPS_TO_KPH
import com.openradar.core.engine.model.MPS_TO_MPH
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class LeadAssistAlertKind {
    CLOSING_FAST,
    CUT_IN,
}

enum class LeadAssistSeverity {
    CAUTION,
    CRITICAL,
}

data class LeadAssistAlert(
    val kind: LeadAssistAlertKind,
    val severity: LeadAssistSeverity,
    val distanceMeters: Double,
    val closingSpeedMps: Double,
    val ttcSeconds: Double?,
    val timeHeadwaySeconds: Double?,
    val requiredDecelMps2: Double,
    val radarConfirmed: Boolean,
    val triggeredAtMs: Long,
    val shouldTriggerAudio: Boolean = false,
    val isPreview: Boolean = false,
) {
    val closingSpeedMph: Double get() = closingSpeedMps * MPS_TO_MPH
    val closingSpeedKph: Double get() = closingSpeedMps * MPS_TO_KPH

    fun title(): String = when (kind) {
        LeadAssistAlertKind.CLOSING_FAST ->
            if (severity == LeadAssistSeverity.CRITICAL) "BRAKE · CLOSING" else "CLOSING FAST"
        LeadAssistAlertKind.CUT_IN ->
            if (severity == LeadAssistSeverity.CRITICAL) "CUT-IN · CLOSE" else "CUT-IN AHEAD"
    }

    fun compactMetricLine(unitMetric: Boolean): String {
        val distTxt = if (unitMetric) {
            "${distanceMeters.roundToInt()}m"
        } else {
            "${(distanceMeters * METERS_TO_FEET).roundToInt()}ft"
        }
        val closeDelta = if (unitMetric) closingSpeedKph.roundToInt() else closingSpeedMph.roundToInt()
        val unitTxt = if (unitMetric) "km/h" else "mph"
        val sb = StringBuilder(32)
        sb.append(distTxt)
        if (closeDelta >= 2) {
            sb.append(" · -").append(closeDelta).append(' ').append(unitTxt)
        }
        if (ttcSeconds != null && ttcSeconds.isFinite() && ttcSeconds in 0.1..9.9) {
            sb.append(String.format(java.util.Locale.US, " · %.1fs", ttcSeconds))
        } else if (timeHeadwaySeconds != null && timeHeadwaySeconds.isFinite() && timeHeadwaySeconds in 0.1..9.9) {
            sb.append(String.format(java.util.Locale.US, " · %.1fs gap", timeHeadwaySeconds))
        }
        return sb.toString()
    }

    fun spokenCallout(): String = when (kind) {
        LeadAssistAlertKind.CLOSING_FAST ->
            if (severity == LeadAssistSeverity.CRITICAL) "Brake! Closing fast" else "Closing fast"
        LeadAssistAlertKind.CUT_IN ->
            if (severity == LeadAssistSeverity.CRITICAL) "Vehicle cut in!" else "Cut in ahead"
    }

    companion object {
        private const val METERS_TO_FEET = 3.280839895
    }
}

data class CommaLeadAssistState(
    val commaPaired: Boolean = false,
    val active: Boolean = false,
    val hasLead: Boolean = false,
    val leadDistanceMeters: Double? = null,
    val leadRelativeSpeedMps: Double? = null,
    val leadRelativeAccelMps2: Double? = null,
    val leadTimeHeadwaySec: Double? = null,
    val leadTtcSec: Double? = null,
    val leadRadarConfirmed: Boolean = false,
    val nativeRadarAvailable: Boolean = false,
    val nativeRadarTrackCount: Int = 0,
    val nativeRadarErrors: List<String> = emptyList(),
    val activeAlert: LeadAssistAlert? = null,
    // Native Vehicle Gear, BSM/RCTA/RCW (LCA11 0x58B), Ultrasonic Parking (PAS11 0x436), and OEM MFC
    val gear: String = "",
    val bsmAvailable: Boolean = false,
    val bsmLeftLevel: Int = 0,
    val bsmRightLevel: Int = 0,
    val bsmLeftBlinkerConflict: Boolean = false,
    val bsmRightBlinkerConflict: Boolean = false,
    val bsmRctaLeft: Int = 0,
    val bsmRctaRight: Int = 0,
    val bsmRcwWarning: Int = 0,
    val bsmFault: Boolean = false,
    val shouldTriggerBsmAudio: Boolean = false,
    val bsmAudioCallout: String? = null,
    val bsmAudioIsRcta: Boolean = false,
    val parking: CommaArParkingState? = null,
    val showParkingOverlay: Boolean = false,
    val mfcAvailable: Boolean = false,
    val mfcFcaWarning: Boolean = false,
    val mfcFcaEmergencyBraking: Boolean = false,
    val mfcLdwsLeft: Boolean = false,
    val mfcLdwsRight: Boolean = false,
    val mfcTsrSpeedKph: Int? = null,
    val mfcObjectCount: Int = 0,
)

/**
 * Pure-Kotlin ADAS Lead-Vehicle Driver Assistance Engine consuming Comma AR Link v1 20 Hz telemetry.
 *
 * Uses openpilot `radarState` lead tracks (`dRel`, `yRel`, `vRel`, `prob`, `radar`) combined with
 * the live predicted ego path (`path`) and driver intent (`leftBlinker`, `rightBlinker`, `steerDeg`)
 * to detect:
 * 1. **High Closing Speed / Forward Collision Warning (`CLOSING_FAST`)** via TTC + required braking
 *    deceleration (`v_close^2 / (2 * (d - buffer))`) with 2-frame debounce.
 * 2. **Vehicle Cut-In (`CUT_IN`)** via both sudden close lead acquisition / forward distance step-drop
 *    AND lateral encroachment from an adjacent lane into our ego path — gated against ego lane changes.
 */
class CommaLeadAssistEngine {

    private data class LeadObservation(
        val tsMs: Long,
        val dRel: Double,
        val lateralToPathM: Double,
        val vRel: Double,
        val aRel: Double = 0.0,
        val radar: Boolean,
        val trackId: Int = -1,
    )

    private data class RadarTrackHistorySample(
        val tsMs: Long,
        val dRel: Double,
        val signedLatToPathM: Double,
        val vRel: Double,
    )

    private var prevInPathLead: LeadObservation? = null
    private val recentNearestHistory = ArrayDeque<LeadObservation>(24)
    private val radarTrackHistory = HashMap<Int, ArrayDeque<RadarTrackHistorySample>>()
    private var lastSampleMs: Long = 0L
    private var streamWarmupSamples: Int = 0
    private var closingCautionFrames: Int = 0
    private var closingCriticalFrames: Int = 0

    private var heldAlert: LeadAssistAlert? = null
    private var heldAlertExpiresMs: Long = 0L

    private var lastAudioTimeMs: Long = 0L
    private var lastAudioKind: LeadAssistAlertKind? = null
    private var lastAudioSeverity: LeadAssistSeverity? = null
    private var lastBsmAudioTimeMs: Long = 0L
    private var lastBsmAudioKey: String? = null

    fun reset() {
        prevInPathLead = null
        recentNearestHistory.clear()
        radarTrackHistory.clear()
        lastSampleMs = 0L
        streamWarmupSamples = 0
        closingCautionFrames = 0
        closingCriticalFrames = 0
        heldAlert = null
        heldAlertExpiresMs = 0L
        lastAudioTimeMs = 0L
        lastAudioKind = null
        lastAudioSeverity = null
        lastBsmAudioTimeMs = 0L
        lastBsmAudioKey = null
    }

    fun evaluate(
        telemetry: CommaArTelemetry?,
        commaConnected: Boolean,
        settings: CommaArSettings,
        nowMs: Long,
    ): CommaLeadAssistState {
        if (!commaConnected || telemetry == null || !telemetry.started) {
            reset()
            return CommaLeadAssistState(commaPaired = commaConnected, active = false)
        }
        if (!settings.enabled) {
            reset()
            return CommaLeadAssistState(commaPaired = true, active = false)
        }

        val vEgoMps = telemetry.vEgoMps.coerceAtLeast(0.0)
        // Extract native BSM (LCA11), Ultrasonic Parking (PAS11), and OEM MFC state even when stationary/reversing
        val resolvedBsm = telemetry.resolvedBsm()
        val bsmAvailable = resolvedBsm?.available == true
        val bsmLeftLevel = telemetry.resolvedLeftBlindspotLevel()
        val bsmRightLevel = telemetry.resolvedRightBlindspotLevel()
        val bsmLeftConflict = bsmLeftLevel > 0 && telemetry.leftBlinker
        val bsmRightConflict = bsmRightLevel > 0 && telemetry.rightBlinker
        val bsmRctaLeft = resolvedBsm?.rctaLeft?.takeIf { it in 1..2 } ?: 0
        val bsmRctaRight = resolvedBsm?.rctaRight?.takeIf { it in 1..2 } ?: 0
        val bsmRcwWarning = resolvedBsm?.rcwWarning?.takeIf { it in 1..2 } ?: 0
        val bsmFault = resolvedBsm?.isFaultOrBlinded == true

        // Cooldown-gated audio for urgent BSM/RCTA/RCW events (silent on Stage 1 amber passing cars with blinker off)
        val bsmAudioEvent: Triple<String, String, Boolean>? = when {
            bsmRctaLeft > 0 && bsmRctaRight > 0 -> Triple("rcta_both", "Cross traffic behind", true)
            bsmRctaLeft > 0 -> Triple("rcta_left", "Cross traffic left", true)
            bsmRctaRight > 0 -> Triple("rcta_right", "Cross traffic right", true)
            bsmLeftLevel == 2 || bsmLeftConflict -> Triple("bsm_left", "Blind spot left", false)
            bsmRightLevel == 2 || bsmRightConflict -> Triple("bsm_right", "Blind spot right", false)
            bsmRcwWarning >= 2 -> Triple("rcw_crit", "Rear collision warning", false)
            else -> null
        }
        var shouldTriggerBsmAudio = false
        var bsmAudioCallout: String? = null
        var bsmAudioIsRcta = false
        if (bsmAudioEvent != null && settings.showBlindSpotIndicators) {
            val (key, callout, isRcta) = bsmAudioEvent
            val elapsed = nowMs - lastBsmAudioTimeMs
            val keyChanged = key != lastBsmAudioKey
            if (lastBsmAudioTimeMs == 0L || (keyChanged && elapsed >= 650L) || elapsed >= BSM_AUDIO_COOLDOWN_MS) {
                shouldTriggerBsmAudio = true
                bsmAudioCallout = callout
                bsmAudioIsRcta = isRcta
                lastBsmAudioTimeMs = nowMs
                lastBsmAudioKey = key
            }
        } else if (bsmAudioEvent == null && lastBsmAudioTimeMs > 0L && (nowMs - lastBsmAudioTimeMs) >= BSM_AUDIO_COOLDOWN_MS) {
            lastBsmAudioKey = null
        }

        val parkingState = telemetry.parking?.takeIf { it.available }
        val showParkingOverlay = settings.showParkingOverlay &&
            (parkingState?.shouldShowOverlay(vEgoMps, telemetry.gear) == true)

        val mfcState = telemetry.mfc?.takeIf { it.available }
        val mfcActiveObjects = if (settings.mfcFusionEnabled) mfcState?.activeObjects().orEmpty() else emptyList()

        if (!settings.leadAssistEnabled) {
            prevInPathLead = null
            recentNearestHistory.clear()
            radarTrackHistory.clear()
            closingCautionFrames = 0
            closingCriticalFrames = 0
            heldAlert = null
            heldAlertExpiresMs = 0L
            return CommaLeadAssistState(
                commaPaired = true,
                active = false,
                gear = telemetry.gear,
                bsmAvailable = bsmAvailable,
                bsmLeftLevel = bsmLeftLevel,
                bsmRightLevel = bsmRightLevel,
                bsmLeftBlinkerConflict = bsmLeftConflict,
                bsmRightBlinkerConflict = bsmRightConflict,
                bsmRctaLeft = bsmRctaLeft,
                bsmRctaRight = bsmRctaRight,
                bsmRcwWarning = bsmRcwWarning,
                bsmFault = bsmFault,
                shouldTriggerBsmAudio = shouldTriggerBsmAudio,
                bsmAudioCallout = bsmAudioCallout,
                bsmAudioIsRcta = bsmAudioIsRcta,
                parking = parkingState,
                showParkingOverlay = showParkingOverlay,
                mfcAvailable = mfcState != null,
                mfcFcaWarning = mfcState?.isForwardCollisionWarning == true,
                mfcFcaEmergencyBraking = mfcState?.isFcaEmergencyBraking == true,
                mfcLdwsLeft = mfcState?.hasLaneDepartureLeft == true,
                mfcLdwsRight = mfcState?.hasLaneDepartureRight == true,
                mfcTsrSpeedKph = mfcState?.validTsrSpeedKph,
                mfcObjectCount = mfcActiveObjects.size,
            )
        }

        // If telemetry stalled (> 1.5s gap), reset temporal history so stale snapshots never cause fake step-drops
        if (lastSampleMs > 0L && (nowMs - lastSampleMs) > STALE_GAP_MS) {
            prevInPathLead = null
            recentNearestHistory.clear()
            radarTrackHistory.clear()
            streamWarmupSamples = 0
            closingCautionFrames = 0
            closingCriticalFrames = 0
        }

        // Prune observations older than 1.2s from sliding cut-in history
        while (recentNearestHistory.isNotEmpty() && (nowMs - recentNearestHistory.first().tsMs) > CUT_IN_HISTORY_WINDOW_MS) {
            recentNearestHistory.removeFirst()
        }
        val histIt = radarTrackHistory.entries.iterator()
        while (histIt.hasNext()) {
            val deque = histIt.next().value
            while (deque.isNotEmpty() && (nowMs - deque.first().tsMs) > CUT_IN_HISTORY_WINDOW_MS) {
                deque.removeFirst()
            }
            if (deque.isEmpty()) histIt.remove()
        }

        val vEgoMph = vEgoMps * MPS_TO_MPH
        val minSpeedMph = settings.leadAssistMinSpeedMph.coerceIn(5, 45).toDouble()
        val egoChangingLane = telemetry.leftBlinker || telemetry.rightBlinker || abs(telemetry.steerDeg) >= EGO_LANE_CHANGE_STEER_DEG
        val activeRadarTracks = telemetry.activeRadarTracks()

        // Score all valid leads relative to the live predicted ego path (handles curved highways accurately!),
        // enriching matched leads with Mando on-chip Doppler aRel and augmenting with active moving radar tracks.
        val validLeads = telemetry.leads.mapIndexedNotNull { leadIdx, lead ->
            if (!lead.dRel.isFinite() || !lead.yRel.isFinite() || !lead.vRel.isFinite()) return@mapIndexedNotNull null
            if (lead.dRel < MIN_LEAD_DIST_M || lead.dRel > MAX_LEAD_DIST_M) return@mapIndexedNotNull null
            if (!lead.radar && lead.prob < MIN_VISION_PROB) return@mapIndexedNotNull null
            val leadYRight = -lead.yRel
            val pathYRight = interpolatePathYRight(telemetry.path, lead.dRel)
            val latErr = abs(leadYRight - pathYRight)
            val matchedTrack = activeRadarTracks.firstOrNull { it.leadIndex == leadIdx }
                ?: activeRadarTracks.firstOrNull {
                    abs(it.dRel - lead.dRel) <= 2.5 && abs(it.yRightM - leadYRight) <= 1.2
                }
            LeadObservation(
                tsMs = nowMs,
                dRel = lead.dRel,
                lateralToPathM = latErr,
                vRel = lead.vRel,
                aRel = matchedTrack?.aRel?.takeIf { it.isFinite() } ?: 0.0,
                radar = lead.radar || matchedTrack != null,
                trackId = matchedTrack?.trackId ?: -1,
            )
        }.toMutableList()

        if (activeRadarTracks.isNotEmpty()) {
            for (trk in activeRadarTracks) {
                if (trk.dRel < MIN_LEAD_DIST_M || trk.dRel > MAX_LEAD_DIST_M) continue
                if (!trk.isLikelyVehicle(vEgoMps)) continue
                val pathYRight = interpolatePathYRight(telemetry.path, trk.dRel)
                val latErr = abs(trk.yRightM - pathYRight)
                val alreadyInLeads = validLeads.any {
                    abs(it.dRel - trk.dRel) <= 2.5 && abs(it.lateralToPathM - latErr) <= 1.0
                }
                if (!alreadyInLeads) {
                    validLeads += LeadObservation(
                        tsMs = nowMs,
                        dRel = trk.dRel,
                        lateralToPathM = latErr,
                        vRel = trk.vRel,
                        aRel = trk.aRel.takeIf { it.isFinite() } ?: 0.0,
                        radar = true,
                        trackId = trk.trackId,
                    )
                }
            }
        }

        val primaryInPath = validLeads
            .filter { it.lateralToPathM <= IN_PATH_HALF_WIDTH_M }
            .minByOrNull { it.dRel }

        val nearestAny = validLeads.minByOrNull { it.dRel }

        val primaryClosingMps = primaryInPath?.let { max(0.0, -it.vRel) } ?: 0.0
        val primaryARel = primaryInPath?.aRel?.takeIf { it.isFinite() } ?: 0.0
        val primaryConstVelTtc = if (primaryInPath != null && primaryClosingMps > 0.3) {
            primaryInPath.dRel / primaryClosingMps
        } else {
            null
        }
        // Predictive constant-acceleration TTC using Mando on-chip Doppler REL_ACCEL when lead is actively
        // braking (catches hard panic-braking ~0.5-0.8s earlier before vRel finishes ramping up!).
        val leadHardBraking = primaryInPath != null &&
            primaryInPath.radar &&
            primaryARel <= -HARD_BRAKE_MIN_DECEL_MPS2 &&
            (primaryInPath.vRel <= -0.5 || (primaryInPath.vRel <= 0.5 && primaryARel <= -3.2 && primaryInPath.dRel <= 28.0))
        val primaryPredictiveTtc = if (primaryInPath != null && primaryInPath.radar && primaryARel <= -0.6 && (primaryClosingMps > 0.5 || leadHardBraking)) {
            computePredictiveTtcSec(primaryInPath.dRel, primaryInPath.vRel, primaryARel)
        } else {
            null
        }
        val primaryTtc = when {
            primaryConstVelTtc != null && primaryPredictiveTtc != null -> minOf(primaryConstVelTtc, primaryPredictiveTtc)
            primaryConstVelTtc != null -> primaryConstVelTtc
            else -> primaryPredictiveTtc
        }
        // Projected closing speed 0.8s ahead when Mando Doppler reports active lead braking
        val effectiveClosingMps = if (leadHardBraking) {
            max(primaryClosingMps, (-(primaryInPath!!.vRel + primaryARel.coerceIn(-7.5, 0.0) * 0.8)).coerceAtLeast(0.0))
        } else {
            primaryClosingMps
        }
        val primaryHeadway = if (primaryInPath != null && vEgoMps > 1.0) {
            primaryInPath.dRel / vEgoMps
        } else {
            null
        }
        val primaryReqDecel = if (primaryInPath != null && effectiveClosingMps > 0.3) {
            computeRequiredDecelMps2(primaryInPath.dRel, effectiveClosingMps)
        } else {
            0.0
        }

        // 1. Evaluate High Closing Speed / Forward Collision Warning (FCW)
        var closingCandidate: LeadAssistAlert? = null
        if (settings.closingSpeedWarningEnabled && primaryInPath != null && vEgoMph >= minSpeedMph && effectiveClosingMps > 0.5) {
            val t = thresholdsFor(settings.leadAssistSensitivity)
            val ttc = primaryTtc ?: Double.POSITIVE_INFINITY
            val isCriticalRaw = effectiveClosingMps >= t.critMinCloseMps &&
                (ttc <= t.critTtcSec || (primaryReqDecel >= t.critDecelMps2 && ttc <= t.critDecelMaxTtcSec))
            val isCautionRaw = !isCriticalRaw &&
                effectiveClosingMps >= t.cautMinCloseMps &&
                (ttc <= t.cautTtcSec || (primaryReqDecel >= t.cautDecelMps2 && ttc <= t.cautDecelMaxTtcSec))

            if (isCriticalRaw) {
                closingCriticalFrames++
                closingCautionFrames++
            } else if (isCautionRaw) {
                closingCriticalFrames = 0
                closingCautionFrames++
            } else {
                closingCriticalFrames = 0
                closingCautionFrames = 0
            }

            if (closingCriticalFrames >= FCW_CRITICAL_DEBOUNCE_FRAMES) {
                closingCandidate = LeadAssistAlert(
                    kind = LeadAssistAlertKind.CLOSING_FAST,
                    severity = LeadAssistSeverity.CRITICAL,
                    distanceMeters = primaryInPath.dRel,
                    closingSpeedMps = primaryClosingMps,
                    ttcSeconds = primaryTtc,
                    timeHeadwaySeconds = primaryHeadway,
                    requiredDecelMps2 = primaryReqDecel,
                    radarConfirmed = primaryInPath.radar,
                    triggeredAtMs = nowMs,
                )
            } else if (closingCautionFrames >= FCW_CAUTION_DEBOUNCE_FRAMES) {
                closingCandidate = LeadAssistAlert(
                    kind = LeadAssistAlertKind.CLOSING_FAST,
                    severity = LeadAssistSeverity.CAUTION,
                    distanceMeters = primaryInPath.dRel,
                    closingSpeedMps = primaryClosingMps,
                    ttcSeconds = primaryTtc,
                    timeHeadwaySeconds = primaryHeadway,
                    requiredDecelMps2 = primaryReqDecel,
                    radarConfirmed = primaryInPath.radar,
                    triggeredAtMs = nowMs,
                )
            }
        } else {
            closingCriticalFrames = 0
            closingCautionFrames = 0
        }

        // 1b. Independent OEM Mobileye Q3 MFC / FCA11 hardware safety escalation:
        // If the factory Stinger AEB/FCW computer fires a collision warning or emergency braking,
        // fuse immediately (zero debounce lag) into closingCandidate!
        if (settings.closingSpeedWarningEnabled &&
            settings.mfcFusionEnabled &&
            mfcState != null &&
            mfcState.isForwardCollisionWarning
        ) {
            val mfcSev = if (mfcState.isCriticalForwardWarning) LeadAssistSeverity.CRITICAL else LeadAssistSeverity.CAUTION
            if (closingCandidate == null || mfcSev.ordinal > closingCandidate.severity.ordinal) {
                val estClose = max(
                    primaryClosingMps,
                    if (mfcState.fcaRelVelMps.isFinite() && mfcState.fcaRelVelMps < -0.5) -mfcState.fcaRelVelMps else 0.0,
                )
                val estTtc = mfcState.validFcaTtcSec ?: primaryTtc
                val estDist = primaryInPath?.dRel
                    ?: if (estTtc != null && estClose > 0.5) (estTtc * estClose).coerceIn(2.0, 80.0) else 15.0
                closingCandidate = LeadAssistAlert(
                    kind = LeadAssistAlertKind.CLOSING_FAST,
                    severity = mfcSev,
                    distanceMeters = estDist,
                    closingSpeedMps = estClose,
                    ttcSeconds = estTtc,
                    timeHeadwaySeconds = primaryHeadway,
                    requiredDecelMps2 = max(primaryReqDecel, computeRequiredDecelMps2(estDist, estClose)),
                    radarConfirmed = primaryInPath?.radar == true || mfcState.isFcaEmergencyBraking,
                    triggeredAtMs = nowMs,
                )
            }
        }

        // 2. Evaluate Vehicle Cut-In (Sudden Close Acquisition / Step-Drop OR 20 Hz Lateral Lane Intrusion)
        var cutInCandidate: LeadAssistAlert? = null
        val warmedUp = streamWarmupSamples >= STREAM_WARMUP_SAMPLES
        if (settings.cutInWarningEnabled && warmedUp && primaryInPath != null && vEgoMph >= minSpeedMph && !egoChangingLane) {
            val t = thresholdsFor(settings.leadAssistSensitivity)
            val maxCutInDistM = max(t.cutInBaseDistM, vEgoMps * t.cutInMaxHeadwaySec)
            val closeEnough = primaryInPath.dRel <= maxCutInDistM
            val notPullingFastAway = primaryInPath.vRel <= CUT_IN_MAX_PULLAWAY_MPS

            if (closeEnough && notPullingFastAway) {
                val prevPath = prevInPathLead

                // Signature A: Sudden close lead appearance (clear road -> close car) OR sudden large forward distance drop
                // (e.g., vehicle jumps between ego and a farther lead ahead).
                val suddenStepDrop = when {
                    prevPath == null -> {
                        val strongLead = primaryInPath.radar || telemetry.leads.any {
                            abs(it.dRel - primaryInPath.dRel) < 1.0 && it.prob >= CUT_IN_NEW_VISION_PROB
                        }
                        // Require newly acquired lead to be firmly inside ego lane (<= 1.20 m off centerline)
                        // so a side-lane vehicle grazing the lane edge never triggers a sudden cut-in when spotted!
                        strongLead &&
                            primaryInPath.lateralToPathM <= CUT_IN_NEW_ACQUIRE_MAX_LAT_M &&
                            primaryInPath.dRel <= max(24.0, vEgoMps * (t.cutInMaxHeadwaySec * 0.90))
                    }
                    else -> {
                        val dropM = prevPath.dRel - primaryInPath.dRel
                        val dropRatio = primaryInPath.dRel / prevPath.dRel.coerceAtLeast(1.0)
                        dropM >= t.cutInStepDropM && dropRatio <= CUT_IN_DROP_RATIO_MAX
                    }
                }

                // Signature B: Multi-frame lateral encroachment from an adjacent lane into our ego path
                // across the last 0.10..1.20 seconds (works accurately at 20 Hz!).
                var lateralIntrusion = false
                if (primaryInPath.lateralToPathM <= CUT_IN_INSIDE_LAT_M) {
                    for (old in recentNearestHistory) {
                        val elapsedMs = nowMs - old.tsMs
                        if (elapsedMs < 80L || elapsedMs > CUT_IN_HISTORY_WINDOW_MS) continue
                        if (abs(old.dRel - primaryInPath.dRel) > 10.0) continue
                        if (old.lateralToPathM < CUT_IN_OUTSIDE_LAT_M) continue
                        val inwardDeltaM = old.lateralToPathM - primaryInPath.lateralToPathM
                        val inwardSpeedMps = inwardDeltaM / (elapsedMs / 1000.0)
                        if (inwardDeltaM >= 0.55 && inwardSpeedMps >= CUT_IN_MIN_LAT_SPEED_MPS) {
                            lateralIntrusion = true
                            break
                        }
                    }
                }

                if (suddenStepDrop || lateralIntrusion) {
                    if (lateralIntrusion) {
                        // Consume the pre-cut-in adjacent history so a single merge doesn't re-trigger every frame
                        recentNearestHistory.clear()
                    }
                    val headway = primaryHeadway ?: Double.POSITIVE_INFINITY
                    val ttc = primaryTtc ?: Double.POSITIVE_INFINITY
                    val isCrit = headway <= t.cutInCritHeadwaySec ||
                        primaryInPath.dRel <= t.cutInCritDistM ||
                        (primaryClosingMps >= 2.5 && ttc <= t.critTtcSec + 0.6)
                    cutInCandidate = LeadAssistAlert(
                        kind = LeadAssistAlertKind.CUT_IN,
                        severity = if (isCrit) LeadAssistSeverity.CRITICAL else LeadAssistSeverity.CAUTION,
                        distanceMeters = primaryInPath.dRel,
                        closingSpeedMps = primaryClosingMps,
                        ttcSeconds = primaryTtc,
                        timeHeadwaySeconds = primaryHeadway,
                        requiredDecelMps2 = primaryReqDecel,
                        radarConfirmed = primaryInPath.radar,
                        triggeredAtMs = nowMs,
                    )
                }
            }
        }

        // 2b. Signature C: Persistent-trackId 20 Hz Native Mando Radar Adjacent-Lane Cut-In Detection!
        // Catches any tracked adjacent vehicle actively crossing into our ego corridor by its exact
        // persistent radar trackId (zero cross-vehicle confusion, works even before leadOne promotion!).
        if (activeRadarTracks.isNotEmpty()) {
            val t = thresholdsFor(settings.leadAssistSensitivity)
            val maxCutInDistM = max(t.cutInBaseDistM, vEgoMps * t.cutInMaxHeadwaySec)
            for (trk in activeRadarTracks) {
                if (trk.trackId < 0 || trk.dRel < MIN_LEAD_DIST_M || trk.dRel > MAX_LEAD_DIST_M) continue
                if (!trk.isLikelyVehicle(vEgoMps)) continue

                val pathYRight = interpolatePathYRight(telemetry.path, trk.dRel)
                val signedLat = trk.yRightM - pathYRight
                val absLat = abs(signedLat)
                val deque = radarTrackHistory.getOrPut(trk.trackId) { ArrayDeque(24) }

                if (settings.cutInWarningEnabled &&
                    warmedUp &&
                    vEgoMph >= minSpeedMph &&
                    !egoChangingLane &&
                    trk.dRel <= maxCutInDistM &&
                    trk.vRel <= CUT_IN_MAX_PULLAWAY_MPS &&
                    absLat <= CUT_IN_INSIDE_LAT_M
                ) {
                    var matchedCutIn = false
                    for (old in deque) {
                        val elapsedMs = nowMs - old.tsMs
                        if (elapsedMs < 80L || elapsedMs > CUT_IN_HISTORY_WINDOW_MS) continue
                        val oldAbsLat = abs(old.signedLatToPathM)
                        if (oldAbsLat < CUT_IN_OUTSIDE_LAT_M) continue
                        val inwardDeltaM = oldAbsLat - absLat
                        val inwardSpeedMps = inwardDeltaM / (elapsedMs / 1000.0)
                        if (inwardDeltaM >= 0.55 && inwardSpeedMps >= CUT_IN_MIN_LAT_SPEED_MPS) {
                            matchedCutIn = true
                            break
                        }
                    }
                    if (matchedCutIn) {
                        deque.clear()
                        val trkClosingMps = max(0.0, -trk.vRel)
                        val trkTtc = if (trkClosingMps > 0.3) trk.dRel / trkClosingMps else null
                        val trkHeadway = if (vEgoMps > 1.0) trk.dRel / vEgoMps else null
                        val trkReqDecel = if (trkClosingMps > 0.3) computeRequiredDecelMps2(trk.dRel, trkClosingMps) else 0.0
                        val isCrit = (trkHeadway ?: Double.POSITIVE_INFINITY) <= t.cutInCritHeadwaySec ||
                            trk.dRel <= t.cutInCritDistM ||
                            (trkClosingMps >= 2.5 && (trkTtc ?: Double.POSITIVE_INFINITY) <= t.critTtcSec + 0.6)
                        val candidate = LeadAssistAlert(
                            kind = LeadAssistAlertKind.CUT_IN,
                            severity = if (isCrit) LeadAssistSeverity.CRITICAL else LeadAssistSeverity.CAUTION,
                            distanceMeters = trk.dRel,
                            closingSpeedMps = trkClosingMps,
                            ttcSeconds = trkTtc,
                            timeHeadwaySeconds = trkHeadway,
                            requiredDecelMps2 = trkReqDecel,
                            radarConfirmed = true,
                            triggeredAtMs = nowMs,
                        )
                        if (cutInCandidate == null ||
                            candidate.severity.ordinal > cutInCandidate.severity.ordinal ||
                            (candidate.severity == cutInCandidate.severity && candidate.distanceMeters < cutInCandidate.distanceMeters)
                        ) {
                            cutInCandidate = candidate
                        }
                    }
                }

                if (deque.size >= 24) deque.removeFirst()
                deque.addLast(RadarTrackHistorySample(nowMs, trk.dRel, signedLat, trk.vRel))
            }
        }

        // Update history for next frame
        prevInPathLead = primaryInPath
        if (nearestAny != null) {
            if (recentNearestHistory.size >= 24) {
                recentNearestHistory.removeFirst()
            }
            recentNearestHistory.addLast(nearestAny)
        }
        lastSampleMs = nowMs
        if (streamWarmupSamples < STREAM_WARMUP_SAMPLES) {
            streamWarmupSamples++
        }

        // Arbitrate winning candidate (CRITICAL Closing > CRITICAL Cut-In > CAUTION Cut-In > CAUTION Closing)
        val rawWinner: LeadAssistAlert? = when {
            closingCandidate?.severity == LeadAssistSeverity.CRITICAL -> closingCandidate
            cutInCandidate?.severity == LeadAssistSeverity.CRITICAL -> cutInCandidate
            cutInCandidate != null -> cutInCandidate
            closingCandidate != null -> closingCandidate
            else -> null
        }

        val resolvedAlert: LeadAssistAlert? = if (rawWinner != null) {
            val fireAudio = shouldFireAudio(rawWinner.kind, rawWinner.severity, nowMs)
            val withAudio = rawWinner.copy(shouldTriggerAudio = fireAudio)
            if (fireAudio) {
                lastAudioTimeMs = nowMs
                lastAudioKind = rawWinner.kind
                lastAudioSeverity = rawWinner.severity
            }
            heldAlert = withAudio.copy(shouldTriggerAudio = false)
            heldAlertExpiresMs = nowMs + if (rawWinner.kind == LeadAssistAlertKind.CUT_IN) CUT_IN_HOLD_MS else CLOSING_HOLD_MS
            withAudio
        } else if (heldAlert != null && nowMs < heldAlertExpiresMs && primaryInPath != null) {
            // Keep visual banner readable with live updated distance/closing numbers during brief hold window
            heldAlert!!.copy(
                distanceMeters = primaryInPath.dRel,
                closingSpeedMps = primaryClosingMps,
                ttcSeconds = primaryTtc,
                timeHeadwaySeconds = primaryHeadway,
                requiredDecelMps2 = primaryReqDecel,
                radarConfirmed = primaryInPath.radar,
                shouldTriggerAudio = false,
            )
        } else {
            heldAlert = null
            heldAlertExpiresMs = 0L
            null
        }

        return CommaLeadAssistState(
            commaPaired = true,
            active = true,
            hasLead = primaryInPath != null,
            leadDistanceMeters = primaryInPath?.dRel,
            leadRelativeSpeedMps = primaryInPath?.vRel,
            leadRelativeAccelMps2 = primaryInPath?.aRel?.takeIf { it.isFinite() && abs(it) >= 0.05 },
            leadTimeHeadwaySec = primaryHeadway,
            leadTtcSec = primaryTtc,
            leadRadarConfirmed = primaryInPath?.radar == true,
            nativeRadarAvailable = telemetry.radarAvailable && telemetry.radarErrors.isEmpty(),
            nativeRadarTrackCount = activeRadarTracks.size,
            nativeRadarErrors = telemetry.radarErrors,
            activeAlert = resolvedAlert,
            gear = telemetry.gear,
            bsmAvailable = bsmAvailable,
            bsmLeftLevel = bsmLeftLevel,
            bsmRightLevel = bsmRightLevel,
            bsmLeftBlinkerConflict = bsmLeftConflict,
            bsmRightBlinkerConflict = bsmRightConflict,
            bsmRctaLeft = bsmRctaLeft,
            bsmRctaRight = bsmRctaRight,
            bsmRcwWarning = bsmRcwWarning,
            bsmFault = bsmFault,
            shouldTriggerBsmAudio = shouldTriggerBsmAudio,
            bsmAudioCallout = bsmAudioCallout,
            bsmAudioIsRcta = bsmAudioIsRcta,
            parking = parkingState,
            showParkingOverlay = showParkingOverlay,
            mfcAvailable = mfcState != null,
            mfcFcaWarning = mfcState?.isForwardCollisionWarning == true,
            mfcFcaEmergencyBraking = mfcState?.isFcaEmergencyBraking == true,
            mfcLdwsLeft = mfcState?.hasLaneDepartureLeft == true,
            mfcLdwsRight = mfcState?.hasLaneDepartureRight == true,
            mfcTsrSpeedKph = mfcState?.validTsrSpeedKph,
            mfcObjectCount = mfcActiveObjects.size,
        )
    }

    private fun shouldFireAudio(
        kind: LeadAssistAlertKind,
        severity: LeadAssistSeverity,
        nowMs: Long,
    ): Boolean {
        if (lastAudioTimeMs == 0L) return true
        val elapsed = nowMs - lastAudioTimeMs
        // Instant escalation bypass: if we previously played CAUTION and now escalated to CRITICAL, fire immediately!
        if (severity == LeadAssistSeverity.CRITICAL && lastAudioSeverity != LeadAssistSeverity.CRITICAL) {
            return true
        }
        // Instant kind switch bypass (e.g., cut-in suddenly turns into closing-fast critical or vice versa)
        if (kind != lastAudioKind && elapsed >= 900L) {
            return true
        }
        val cooldown = if (severity == LeadAssistSeverity.CRITICAL) AUDIO_COOLDOWN_CRITICAL_MS else AUDIO_COOLDOWN_CAUTION_MS
        return elapsed >= cooldown
    }

    private data class SensitivityThresholds(
        val critMinCloseMps: Double,
        val critTtcSec: Double,
        val critDecelMps2: Double,
        val critDecelMaxTtcSec: Double,
        val cautMinCloseMps: Double,
        val cautTtcSec: Double,
        val cautDecelMps2: Double,
        val cautDecelMaxTtcSec: Double,
        val cutInBaseDistM: Double,
        val cutInMaxHeadwaySec: Double,
        val cutInCritHeadwaySec: Double,
        val cutInCritDistM: Double,
        val cutInStepDropM: Double,
    )

    private fun thresholdsFor(sensitivity: LeadAssistSensitivity): SensitivityThresholds = when (sensitivity) {
        LeadAssistSensitivity.EARLY -> SensitivityThresholds(
            critMinCloseMps = 3.0,
            critTtcSec = 2.7,
            critDecelMps2 = 3.5,
            critDecelMaxTtcSec = 3.5,
            cautMinCloseMps = 3.8,
            cautTtcSec = 3.8,
            cautDecelMps2 = 2.3,
            cautDecelMaxTtcSec = 4.8,
            cutInBaseDistM = 32.0,
            cutInMaxHeadwaySec = 1.65,
            cutInCritHeadwaySec = 1.05,
            cutInCritDistM = 18.0,
            cutInStepDropM = 6.5,
        )
        LeadAssistSensitivity.NORMAL -> SensitivityThresholds(
            critMinCloseMps = 3.5,
            critTtcSec = 2.2,
            critDecelMps2 = 4.2,
            critDecelMaxTtcSec = 3.0,
            cautMinCloseMps = 4.5,
            cautTtcSec = 3.2,
            cautDecelMps2 = 2.8,
            cautDecelMaxTtcSec = 4.2,
            cutInBaseDistM = 28.0,
            cutInMaxHeadwaySec = 1.45,
            cutInCritHeadwaySec = 0.90,
            cutInCritDistM = 16.0,
            cutInStepDropM = 7.5,
        )
        LeadAssistSensitivity.LATE -> SensitivityThresholds(
            critMinCloseMps = 4.2,
            critTtcSec = 1.8,
            critDecelMps2 = 5.0,
            critDecelMaxTtcSec = 2.5,
            cautMinCloseMps = 5.5,
            cautTtcSec = 2.6,
            cautDecelMps2 = 3.4,
            cautDecelMaxTtcSec = 3.4,
            cutInBaseDistM = 22.0,
            cutInMaxHeadwaySec = 1.15,
            cutInCritHeadwaySec = 0.72,
            cutInCritDistM = 13.0,
            cutInStepDropM = 9.0,
        )
    }

    companion object {
        private const val MIN_LEAD_DIST_M = 1.2
        private const val MAX_LEAD_DIST_M = 120.0
        private const val MIN_VISION_PROB = 0.50
        private const val CUT_IN_NEW_VISION_PROB = 0.65
        private const val IN_PATH_HALF_WIDTH_M = 1.42
        private const val CUT_IN_NEW_ACQUIRE_MAX_LAT_M = 1.20
        private const val EGO_LANE_CHANGE_STEER_DEG = 18.0
        private const val STALE_GAP_MS = 1_500L
        private const val STREAM_WARMUP_SAMPLES = 3
        private const val CUT_IN_HISTORY_WINDOW_MS = 1_200L

        private const val FCW_CRITICAL_DEBOUNCE_FRAMES = 2
        private const val FCW_CAUTION_DEBOUNCE_FRAMES = 2

        private const val CUT_IN_DROP_RATIO_MAX = 0.74
        private const val CUT_IN_MAX_PULLAWAY_MPS = 1.5
        private const val CUT_IN_OUTSIDE_LAT_M = 1.65
        private const val CUT_IN_INSIDE_LAT_M = 1.28
        private const val CUT_IN_MIN_LAT_SPEED_MPS = 0.85
        private const val HARD_BRAKE_MIN_DECEL_MPS2 = 1.8

        /**
         * Solves constant-acceleration closing equation `d + vRel * t + 0.5 * aRel * t^2 = 0` for the
         * smallest positive TTC when a radar-confirmed lead is actively decelerating (`aRel < -0.5`).
         */
        fun computePredictiveTtcSec(distanceMeters: Double, vRelMps: Double, aRelMps2: Double): Double? {
            if (!distanceMeters.isFinite() || !vRelMps.isFinite() || !aRelMps2.isFinite()) return null
            if (distanceMeters <= 0.0) return 0.0
            val a = aRelMps2.coerceIn(-8.5, 0.0)
            if (a >= -0.2) return if (vRelMps < -0.3) distanceMeters / (-vRelMps) else null
            // 0.5 * (-a) * t^2 + (-vRel) * t - d = 0  ->  A*t^2 + B*t - d = 0, A > 0
            val halfDecel = -0.5 * a
            val vClose = -vRelMps
            val disc = vClose * vClose + 4.0 * halfDecel * distanceMeters
            if (!disc.isFinite() || disc < 0.0) return null
            val t = (-vClose + sqrt(disc)) / (2.0 * halfDecel)
            return t.takeIf { it.isFinite() && it in 0.05..15.0 }
        }

        private const val CLOSING_HOLD_MS = 1_400L
        private const val CUT_IN_HOLD_MS = 2_200L
        private const val AUDIO_COOLDOWN_CRITICAL_MS = 2_500L
        private const val AUDIO_COOLDOWN_CAUTION_MS = 4_000L
        private const val BSM_AUDIO_COOLDOWN_MS = 2_400L

        /** Constant deceleration (m/s^2) required to match lead velocity with a 2.0 m stopping cushion. */
        fun computeRequiredDecelMps2(distanceMeters: Double, closingSpeedMps: Double): Double {
            if (closingSpeedMps <= 0.0 || !distanceMeters.isFinite()) return 0.0
            val stoppingRoom = max(distanceMeters - 2.0, 0.5)
            return (closingSpeedMps * closingSpeedMps) / (2.0 * stoppingRoom)
        }

        /**
         * Linearly interpolates openpilot's predicted ego path `yRight` (meters right of vehicle centerline)
         * at forward distance [xFwd]. Falls back to `0.0` when no valid path polyline is present.
         */
        fun interpolatePathYRight(path: List<List<Double>>, xFwd: Double): Double {
            if (path.size < 2 || !xFwd.isFinite()) return 0.0
            var prevX = Double.NaN
            var prevY = 0.0
            for (pt in path) {
                if (pt.size < 2) continue
                val x = pt[0]
                val y = pt[1]
                if (!x.isFinite() || !y.isFinite()) continue
                if (prevX.isNaN()) {
                    if (xFwd <= x) return y
                    prevX = x
                    prevY = y
                    continue
                }
                if (xFwd <= x && x > prevX) {
                    val frac = ((xFwd - prevX) / (x - prevX)).coerceIn(0.0, 1.0)
                    return prevY + (y - prevY) * frac
                }
                prevX = x
                prevY = y
            }
            return if (prevX.isNaN()) 0.0 else prevY
        }
    }
}
