package com.openradar.core.radar

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.settings.DetectorSettings
import com.openradar.core.engine.settings.SoftwareAutoMuteMode
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

enum class TempLockoutKind(val shortLabel: String) {
    BSD_CHANNEL("BSD TEMP"),
    VISION_VEHICLE("VISION BSD"),
    TRAFFIC_SENSOR_TEMP("SIGNAL K"),
}

data class TemporaryRadarLockout(
    val id: String,
    val band: RadarBand,
    val centerFreqMhz: Double,
    val toleranceMhz: Double,
    val kind: TempLockoutKind,
    val reasonLabel: String,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val hitCount: Int = 1,
) {
    fun matches(b: RadarBand, freqMhz: Double, nowMs: Long): Boolean {
        if (nowMs >= expiresAtMs) return false
        if (b != band) return false
        return abs(freqMhz - centerFreqMhz) <= toleranceMhz
    }

    fun remainingSeconds(nowMs: Long): Int =
        ((expiresAtMs - nowMs).coerceAtLeast(0L) / 1000L).toInt()
}

data class RadarVisionContext(
    val driverPos: GeoPoint? = null,
    val driverSpeedMph: Double = 0.0,
    val trafficLightVisible: Boolean = false,
    val trafficLightStateLabel: String = "",
    val emergencyVehicleVisible: Boolean = false,
    val nearbyPoliceThreatMeters: Double? = null,
    val nearbyTrafficSignalMeters: Double? = null,
    val nearbyTrafficSignalLabel: String? = null,
    val leadVehicleDistMeters: Double? = null,
    val leadVehicleRelSpeedMps: Double? = null,
    val visionVehicleCount: Int = 0,
    val closestVisionVehicleArea: Float = 0f,
    val streetName: String? = null,
)

data class SmartFilterResult(
    val bogeys: List<RadarBogey>,
    val shouldMuteHardwareSpeaker: Boolean = false,
    val shouldUnmuteHardwareSpeaker: Boolean = false,
    val hardwareMuteReason: String? = null,
    val activeTempLockouts: List<TemporaryRadarLockout> = emptyList(),
    val learnedTrafficSensor: LockoutEntry? = null,
    val bsdHardwareBlockCandidateMhz: Int? = null,
    val safetyOverrideActive: Boolean = false,
)

/**
 * Intelligent real-time radar noise-control & vision-correlation engine:
 *
 * 1. **Safety Invariant (Non-Negotiable):**
 *    - NEVER mutes, ducks, or locks out `LASER`, `KA`, or `KA_POP`.
 *    - Immediately suspends all temporary BSD / vision / traffic-sensor K-band suppression
 *      whenever an Emergency Vehicle lightbar is visually detected OR a nearby Police report
 *      is within 800 m.
 * 2. **K-Band Traffic Signal Sensor Auto-Filter:**
 *    - Correlates K-band alerts with live camera traffic-light detections AND/OR OSM/corridor
 *      `highway=traffic_signals` locations (<= 220 m), silences immediately (`TRAFFIC_SENSOR_LOCKOUT`),
 *      and permanently persists to [GpsLockoutStore] so future passes stay silent.
 * 3. **BSD / BSM Moving-Vehicle Channel Auto-Lockout & Vision Correlation:**
 *    - Identifies Blind Spot Monitoring K-band signatures (known OEM Honda/Acura/Mazda notches,
 *      moving-with-ego persistence > 320 m, and Comma lead / NPU vehicle proximity correlation)
 *      to apply self-expiring temporary frequency lockouts (`BSD_AUTO_LOCKOUT` / `VISION_TEMP_LOCKOUT`).
 * 4. **Software Auto-Mute / Auto-Duck & Rear K Mute:**
 *    - Smoothly ducks or mutes prolonged low/moderate X/K alerts after configurable delay,
 *      instantly unmuting if signal strength rises above threshold.
 */
class SmartRadarFilterEngine(
    private val lockoutStore: GpsLockoutStore? = null,
) {
    private data class BogeyMotionTrack(
        val key: String,
        val band: RadarBand,
        val centerFreqMhz: Double,
        val firstSeenMs: Long,
        var lastSeenMs: Long,
        var lastPos: GeoPoint?,
        var totalTravelMeters: Double = 0.0,
        var maxStrength: Int = 0,
        var minStrength: Int = 8,
        var rearOrSideTicks: Int = 0,
        var totalTicks: Int = 0,
        var leadCorrelatedTicks: Int = 0,
        var visionVehicleTicks: Int = 0,
    )

    private val activeTracks = LinkedHashMap<String, BogeyMotionTrack>()
    private val tempLockouts = LinkedHashMap<String, TemporaryRadarLockout>()
    private val bsdSessionCounts = HashMap<Int, Int>()
    private val bsdPromotedBuckets = HashSet<Int>()

    private var lastHwMuteKey: String = ""
    private var lastHwMuteMs: Long = 0L
    private var hwMutedByAutoMute: Boolean = false

    @Synchronized
    fun activeTemporaryLockouts(nowMs: Long = System.currentTimeMillis()): List<TemporaryRadarLockout> {
        pruneExpired(nowMs)
        return tempLockouts.values.sortedByDescending { it.expiresAtMs }
    }

    @Synchronized
    fun removeTemporaryLockout(id: String): Boolean =
        tempLockouts.values.removeAll { it.id == id }

    @Synchronized
    fun clearTemporaryLockouts() {
        tempLockouts.clear()
    }

    @Synchronized
    fun reset() {
        activeTracks.clear()
        tempLockouts.clear()
        lastHwMuteKey = ""
        lastHwMuteMs = 0L
        hwMutedByAutoMute = false
    }

    @Synchronized
    fun evaluate(
        bogeys: List<RadarBogey>,
        settings: DetectorSettings,
        ctx: RadarVisionContext,
        nowMs: Long = System.currentTimeMillis(),
    ): SmartFilterResult {
        pruneExpired(nowMs)
        if (bogeys.isEmpty()) {
            hwMutedByAutoMute = false
            return SmartFilterResult(
                bogeys = emptyList(),
                activeTempLockouts = tempLockouts.values.sortedByDescending { it.expiresAtMs },
            )
        }

        val safetyOverride = ctx.emergencyVehicleVisible ||
            (ctx.nearbyPoliceThreatMeters != null && ctx.nearbyPoliceThreatMeters <= POLICE_OVERRIDE_METERS)

        var learnedSensor: LockoutEntry? = null
        var bsdHwCandidateMhz: Int? = null
        var newlySoftwareFiltered = false
        var newlyAutoMuted = false
        var hwMuteReason: String? = null
        val hwMuteKeyParts = ArrayList<String>(bogeys.size)

        fun applyPostAlertAutoMute(bogey: RadarBogey, track: BogeyMotionTrack?): RadarBogey {
            if (!settings.softwareAutoMuteEnabled ||
                settings.softwareAutoMuteMode == SoftwareAutoMuteMode.OFF ||
                track == null
            ) {
                return bogey
            }
            val isKa = bogey.band == RadarBand.KA || bogey.band == RadarBand.KA_POP
            if (isKa && !settings.softwareAutoMuteKaEnabled) {
                return bogey
            }
            val delayMs = settings.softwareAutoMuteDelaySec.coerceIn(2, 15) * 1000L
            val elapsedMs = nowMs - track.firstSeenMs
            val maxStr = settings.softwareAutoMuteMaxStrength.coerceIn(1, 8)
            if (elapsedMs >= delayMs && bogey.signalStrength <= maxStr) {
                return when (settings.softwareAutoMuteMode) {
                    SoftwareAutoMuteMode.FULL_MUTE -> {
                        newlyAutoMuted = true
                        hwMuteReason = hwMuteReason ?: "Auto-Mute (${settings.softwareAutoMuteDelaySec}s)"
                        hwMuteKeyParts += "AUTOMUTE_${track.key}"
                        bogey.copy(
                            muteReason = MuteReason.AUTO_MUTE_TIMER,
                            muteDetail = "Auto-Muted (${settings.softwareAutoMuteDelaySec}s)",
                        )
                    }
                    SoftwareAutoMuteMode.DUCK -> {
                        val gain = settings.softwareAutoDuckGain.coerceIn(0.15f, 0.75f)
                        newlyAutoMuted = true
                        hwMuteReason = hwMuteReason ?: "Auto-Duck (${settings.softwareAutoMuteDelaySec}s)"
                        hwMuteKeyParts += "AUTODUCK_${track.key}"
                        bogey.copy(
                            duckGain = gain,
                            muteDetail = "Ducked ${(gain * 100f).roundToInt()}%",
                        )
                    }
                    SoftwareAutoMuteMode.OFF -> bogey
                }
            }
            return bogey
        }

        val evaluated = bogeys.map { bogey ->
            // Non-negotiable safety invariant: NEVER suppress or auto-mute Laser / LiDAR
            if (bogey.band == RadarBand.LASER) {
                return@map bogey
            }

            // Already muted by hardware detector, frequency rule, Quiet Ride, or permanent GPS lockout
            if (bogey.muted) {
                if (bogey.muteReason == MuteReason.GPS_LOCKOUT ||
                    bogey.muteReason == MuteReason.TRAFFIC_SENSOR_LOCKOUT ||
                    bogey.muteReason == MuteReason.BLOCKED_MUTE
                ) {
                    newlySoftwareFiltered = true
                    hwMuteReason = hwMuteReason ?: (bogey.muteDetail ?: bogey.muteReason.name)
                    hwMuteKeyParts += "${bogey.band}_${bogey.frequencyMhz?.roundToInt() ?: 0}_${bogey.muteReason.name}"
                }
                return@map bogey
            }

            val freq = bogey.frequencyMhz
            val track = updateMotionTrack(bogey, freq ?: 0.0, ctx, nowMs)

            // Non-negotiable lockout invariant: NEVER lock out or false-filter Ka / Ka POP!
            // Still honor post-alert Software Auto-Mute / Auto-Duck after the initial full-volume delay.
            if (isProtectedEnforcementBand(bogey.band)) {
                return@map applyPostAlertAutoMute(bogey, track)
            }

            // If an Emergency Vehicle lightbar or nearby Police alert is active, suspend ALL temporary K/X filters,
            // while still honoring post-alert Software Auto-Mute / Auto-Duck after the initial full-volume delay!
            if (safetyOverride) {
                return@map applyPostAlertAutoMute(bogey, track)
            }

            // 1. Software Rear K Mute
            if (settings.rearKMuteEnabled &&
                bogey.band == RadarBand.K &&
                bogey.direction == RadarDirection.REAR &&
                !bogey.prioritized &&
                bogey.signalStrength <= 6
            ) {
                newlySoftwareFiltered = true
                hwMuteReason = hwMuteReason ?: "Rear K Mute"
                hwMuteKeyParts += "REARK_${freq?.roundToInt() ?: 0}"
                return@map bogey.copy(
                    muteReason = MuteReason.BLOCKED_MUTE,
                    muteDetail = "Rear K Mute",
                )
            }

            // 2. K-Band Traffic Signal Sensor Auto-Filter (Visual traffic light OR OSM traffic signal <= 220 m)
            if (settings.trafficSignalKFilterEnabled &&
                bogey.band == RadarBand.K &&
                !bogey.prioritized &&
                freq != null &&
                freq in TRAFFIC_SENSOR_K_MIN_MHZ..TRAFFIC_SENSOR_K_MAX_MHZ
            ) {
                val nearMapSignal = ctx.nearbyTrafficSignalMeters != null &&
                    ctx.nearbyTrafficSignalMeters <= TRAFFIC_SIGNAL_RADIUS_METERS
                val visualSignal = ctx.trafficLightVisible
                val plausibleStrength = bogey.signalStrength <= 6 || (visualSignal && nearMapSignal)
                if ((visualSignal || nearMapSignal) && plausibleStrength) {
                    val reasonLabel = buildString {
                        append("Traffic Signal K")
                        if (visualSignal && nearMapSignal) append(" (Cam+Map)")
                        else if (visualSignal) append(" (Camera)")
                        else append(" (Intersection)")
                        ctx.streetName?.takeIf { it.isNotBlank() }?.let { append(" · $it") }
                    }
                    // Permanently learn into GpsLockoutStore so this intersection stays silent on future passes
                    val pos = ctx.driverPos
                    if (pos != null && pos.isValid() && lockoutStore != null) {
                        learnedSensor = lockoutStore.learnTrafficSignalSensor(
                            band = RadarBand.K,
                            frequencyMhz = freq,
                            driverPos = pos,
                            label = reasonLabel,
                            fastLearn = settings.trafficSignalFastLearnEnabled,
                            nowEpochMs = nowMs,
                        )
                    }
                    // Also install a short temporary band window so multi-lane Wavetronix sub-frequencies stay silent
                    val lock = upsertTempLockout(
                        band = RadarBand.K,
                        centerFreqMhz = freq,
                        toleranceMhz = 16.0,
                        kind = TempLockoutKind.TRAFFIC_SENSOR_TEMP,
                        reasonLabel = reasonLabel,
                        ttlMs = 60_000L,
                        nowMs = nowMs,
                    )
                    newlySoftwareFiltered = true
                    hwMuteReason = hwMuteReason ?: reasonLabel
                    hwMuteKeyParts += "TEMP_${lock.id}"
                    return@map bogey.copy(
                        lockedOut = true,
                        muteReason = MuteReason.TRAFFIC_SENSOR_LOCKOUT,
                        muteDetail = reasonLabel,
                    )
                }
            }

            // 3. Check Existing Active Temporary Lockouts (BSD / Vision / Intersection)
            if (freq != null && !bogey.prioritized) {
                val existingTemp = findMatchingTempLockout(bogey.band, freq, nowMs)
                if (existingTemp != null) {
                    val strongFrontNoVehicle = bogey.signalStrength >= 8 &&
                        bogey.direction == RadarDirection.FRONT &&
                        !hasNearbyVehicle(ctx)
                    if (!strongFrontNoVehicle) {
                        val ttlMs = when (existingTemp.kind) {
                            TempLockoutKind.BSD_CHANNEL -> settings.bsdTempLockoutSeconds.coerceIn(30, 300) * 1000L
                            TempLockoutKind.VISION_VEHICLE -> settings.visionTempLockoutSeconds.coerceIn(30, 240) * 1000L
                            TempLockoutKind.TRAFFIC_SENSOR_TEMP -> 60_000L
                        }
                        refreshTempLockout(existingTemp.id, ttlMs, nowMs)
                        val reason = when (existingTemp.kind) {
                            TempLockoutKind.BSD_CHANNEL -> MuteReason.BSD_AUTO_LOCKOUT
                            TempLockoutKind.VISION_VEHICLE -> MuteReason.VISION_TEMP_LOCKOUT
                            TempLockoutKind.TRAFFIC_SENSOR_TEMP -> MuteReason.TRAFFIC_SENSOR_LOCKOUT
                        }
                        newlySoftwareFiltered = true
                        hwMuteReason = hwMuteReason ?: existingTemp.reasonLabel
                        hwMuteKeyParts += "TEMP_${existingTemp.id}"
                        return@map bogey.copy(
                            lockedOut = true,
                            muteReason = reason,
                            muteDetail = existingTemp.reasonLabel,
                        )
                    }
                }
            }

            // 4. Real-Time BSD / BSM Moving-Vehicle Detection + Vision Correlation Temporary Auto-Lockout
            if (bogey.band == RadarBand.K && !bogey.prioritized && freq != null && track != null) {
                val elapsedMs = nowMs - track.firstSeenMs
                val oemBsdBrand = classifyKnownOemBsdBand(freq)
                val pacingLead = isPacingLeadVehicle(ctx)
                val visionVehiclePresent = ctx.visionVehicleCount >= 1 &&
                    (ctx.closestVisionVehicleArea >= 0.012f || ctx.visionVehicleCount >= 2)
                val vehicleCorrelated = pacingLead || visionVehiclePresent
                val rearOrSideDominant = bogey.direction == RadarDirection.REAR ||
                    bogey.direction == RadarDirection.SIDE ||
                    (track.totalTicks >= 2 && track.rearOrSideTicks * 2 >= track.totalTicks)

                // Path A: Moving-with-ego BSD signature (carried > 320 m at >= 20 mph where stationary doors drop off)
                val isMovingBsd = settings.bsdAutoLockoutEnabled &&
                    ctx.driverSpeedMph >= 20.0 &&
                    track.totalTravelMeters >= BSD_MOVING_DISTANCE_METERS &&
                    bogey.signalStrength <= 6 &&
                    (oemBsdBrand != null || rearOrSideDominant || vehicleCorrelated)

                // Path B: Known OEM BSD band (Honda/Acura 24.199 or Mazda 24.168) + vehicle/rear-side confirmation
                val isOemBsdCorrelated = settings.bsdAutoLockoutEnabled &&
                    oemBsdBrand != null &&
                    elapsedMs >= 1_500L &&
                    bogey.signalStrength <= 6 &&
                    (rearOrSideDominant || (settings.visionRadarCorrelationEnabled && vehicleCorrelated))

                // Path C: Vision + Comma Lead correlated temporary lockout for general K-band moving vehicle noise
                val isVisionVehicleBsd = settings.visionRadarCorrelationEnabled &&
                    ctx.driverSpeedMph >= 18.0 &&
                    vehicleCorrelated &&
                    elapsedMs >= 2_500L &&
                    track.totalTravelMeters >= 110.0 &&
                    bogey.signalStrength <= 5

                if (isMovingBsd || isOemBsdCorrelated || isVisionVehicleBsd) {
                    val isVisionPrimary = isVisionVehicleBsd && !isOemBsdCorrelated && !isMovingBsd
                    val kind = if (isVisionPrimary) TempLockoutKind.VISION_VEHICLE else TempLockoutKind.BSD_CHANNEL
                    val ttlMs = if (isVisionPrimary) {
                        settings.visionTempLockoutSeconds.coerceIn(30, 240) * 1000L
                    } else {
                        settings.bsdTempLockoutSeconds.coerceIn(30, 300) * 1000L
                    }
                    val label = buildString {
                        if (oemBsdBrand != null) append("$oemBsdBrand BSD")
                        else if (isVisionPrimary) append("Vision Vehicle BSD")
                        else append("Moving BSD")
                        append(String.format(Locale.US, " %.3f", freq / 1000.0))
                    }
                    val lock = upsertTempLockout(
                        band = RadarBand.K,
                        centerFreqMhz = freq,
                        toleranceMhz = if (oemBsdBrand != null) 8.0 else 12.0,
                        kind = kind,
                        reasonLabel = label,
                        ttlMs = ttlMs,
                        nowMs = nowMs,
                    )
                    if (settings.bsdPromoteToHardwareBlock && lock.hitCount == 1) {
                        val bucket10 = (freq / 10.0).roundToInt() * 10
                        val count = (bsdSessionCounts[bucket10] ?: 0) + 1
                        bsdSessionCounts[bucket10] = count
                        if (count >= 3 && bucket10 !in bsdPromotedBuckets) {
                            bsdPromotedBuckets.add(bucket10)
                            bsdHwCandidateMhz = freq.roundToInt()
                        }
                    }
                    val reason = if (isVisionPrimary) MuteReason.VISION_TEMP_LOCKOUT else MuteReason.BSD_AUTO_LOCKOUT
                    newlySoftwareFiltered = true
                    hwMuteReason = hwMuteReason ?: label
                    hwMuteKeyParts += "TEMP_${lock.id}"
                    return@map bogey.copy(
                        lockedOut = true,
                        muteReason = reason,
                        muteDetail = label,
                    )
                }
            }

            // 5. Software Auto-Mute / Auto-Duck Timer (after initial full-volume alert delay)
            applyPostAlertAutoMute(bogey, track)
        }.sortedWith(
            compareBy<RadarBogey> { it.muted }
                .thenByDescending { it.prioritized }
                .thenByDescending { it.band == RadarBand.LASER }
                .thenByDescending { it.band == RadarBand.KA || it.band == RadarBand.KA_POP }
                .thenByDescending { it.signalStrength },
        )

        // Only mute the physical detector speaker when ZERO full-volume unmuted bogeys remain!
        // Post-alert Auto-Mute (FULL_MUTE) and Auto-Duck (DUCK) silence the physical detector speaker
        // after the initial full-volume alert delay so the detector doesn't blast over OpenRadar's
        // ducked/muted car-speaker audio. If a bogey later breaks out above maxStrength, unmute the
        // physical detector speaker cleanly when OpenRadar had muted it for Auto-Mute/Auto-Duck.
        val anyFullVolumeUnmutedRemaining = evaluated.any { !it.muted && it.duckGain >= 0.95f }
        var triggerHwMute = false
        var triggerHwUnmute = false
        val allowHwMute = newlyAutoMuted || (newlySoftwareFiltered && !safetyOverride)
        if (settings.syncHardwareMuteOnFilter &&
            allowHwMute &&
            !anyFullVolumeUnmutedRemaining
        ) {
            val key = hwMuteKeyParts.sorted().joinToString("|")
            if (key != lastHwMuteKey || (nowMs - lastHwMuteMs) >= HW_MUTE_REARM_MS) {
                triggerHwMute = true
                lastHwMuteKey = key
                lastHwMuteMs = nowMs
                hwMutedByAutoMute = newlyAutoMuted && !newlySoftwareFiltered
            }
        } else if (settings.syncHardwareMuteOnFilter && hwMutedByAutoMute && anyFullVolumeUnmutedRemaining) {
            triggerHwUnmute = true
            hwMutedByAutoMute = false
            lastHwMuteKey = ""
        }

        return SmartFilterResult(
            bogeys = evaluated,
            shouldMuteHardwareSpeaker = triggerHwMute,
            shouldUnmuteHardwareSpeaker = triggerHwUnmute,
            hardwareMuteReason = if (triggerHwMute) hwMuteReason else null,
            activeTempLockouts = tempLockouts.values.sortedByDescending { it.expiresAtMs },
            learnedTrafficSensor = learnedSensor,
            bsdHardwareBlockCandidateMhz = bsdHwCandidateMhz,
            safetyOverrideActive = safetyOverride,
        )
    }

    private fun updateMotionTrack(
        bogey: RadarBogey,
        freqMhz: Double,
        ctx: RadarVisionContext,
        nowMs: Long,
    ): BogeyMotionTrack {
        val bucket = (freqMhz / 20.0).roundToInt() * 20
        val key = "${bogey.band.name}_$bucket"
        val existing = activeTracks[key]
        val pos = ctx.driverPos?.takeIf { it.isValid() }
        val track = if (existing != null && (nowMs - existing.lastSeenMs) <= TRACK_GAP_TIMEOUT_MS) {
            if (pos != null && existing.lastPos != null) {
                val step = existing.lastPos!!.distanceMetersTo(pos)
                if (step in 0.5..400.0) {
                    existing.totalTravelMeters += step
                }
            }
            if (pos != null) existing.lastPos = pos
            existing.lastSeenMs = nowMs
            existing.maxStrength = maxOf(existing.maxStrength, bogey.signalStrength)
            existing.minStrength = minOf(existing.minStrength, bogey.signalStrength)
            existing.totalTicks++
            if (bogey.direction == RadarDirection.REAR || bogey.direction == RadarDirection.SIDE) {
                existing.rearOrSideTicks++
            }
            if (isPacingLeadVehicle(ctx)) existing.leadCorrelatedTicks++
            if (ctx.visionVehicleCount >= 1) existing.visionVehicleTicks++
            existing
        } else {
            BogeyMotionTrack(
                key = key,
                band = bogey.band,
                centerFreqMhz = freqMhz,
                firstSeenMs = nowMs,
                lastSeenMs = nowMs,
                lastPos = pos,
                maxStrength = bogey.signalStrength,
                minStrength = bogey.signalStrength,
                rearOrSideTicks = if (bogey.direction == RadarDirection.REAR || bogey.direction == RadarDirection.SIDE) 1 else 0,
                totalTicks = 1,
                leadCorrelatedTicks = if (isPacingLeadVehicle(ctx)) 1 else 0,
                visionVehicleTicks = if (ctx.visionVehicleCount >= 1) 1 else 0,
            ).also { activeTracks[key] = it }
        }
        return track
    }

    private fun findMatchingTempLockout(band: RadarBand, freqMhz: Double, nowMs: Long): TemporaryRadarLockout? =
        tempLockouts.values.firstOrNull { it.matches(band, freqMhz, nowMs) }

    private fun upsertTempLockout(
        band: RadarBand,
        centerFreqMhz: Double,
        toleranceMhz: Double,
        kind: TempLockoutKind,
        reasonLabel: String,
        ttlMs: Long,
        nowMs: Long,
    ): TemporaryRadarLockout {
        val existing = findMatchingTempLockout(band, centerFreqMhz, nowMs)
        return if (existing != null) {
            val updated = existing.copy(
                expiresAtMs = maxOf(existing.expiresAtMs, nowMs + ttlMs),
                hitCount = existing.hitCount + 1,
            )
            tempLockouts[existing.id] = updated
            updated
        } else {
            val id = "${kind.name}_${band.name}_${centerFreqMhz.roundToInt()}"
            val created = TemporaryRadarLockout(
                id = id,
                band = band,
                centerFreqMhz = centerFreqMhz,
                toleranceMhz = toleranceMhz,
                kind = kind,
                reasonLabel = reasonLabel,
                createdAtMs = nowMs,
                expiresAtMs = nowMs + ttlMs,
                hitCount = 1,
            )
            tempLockouts[id] = created
            created
        }
    }

    private fun refreshTempLockout(id: String, ttlMs: Long, nowMs: Long) {
        val cur = tempLockouts[id] ?: return
        val maxCap = cur.createdAtMs + MAX_TEMP_LOCKOUT_LIFETIME_MS
        val nextExp = (nowMs + ttlMs).coerceAtMost(maxCap)
        if (nextExp > cur.expiresAtMs) {
            tempLockouts[id] = cur.copy(expiresAtMs = nextExp)
        }
    }

    private fun pruneExpired(nowMs: Long) {
        activeTracks.entries.removeAll { (_, tr) -> (nowMs - tr.lastSeenMs) > TRACK_GAP_TIMEOUT_MS }
        tempLockouts.entries.removeAll { (_, lk) -> nowMs >= lk.expiresAtMs }
    }

    private fun isPacingLeadVehicle(ctx: RadarVisionContext): Boolean {
        val d = ctx.leadVehicleDistMeters ?: return false
        if (d !in 2.0..85.0) return false
        val vRel = ctx.leadVehicleRelSpeedMps ?: 0.0
        return abs(vRel) <= 7.0
    }

    private fun hasNearbyVehicle(ctx: RadarVisionContext): Boolean =
        isPacingLeadVehicle(ctx) || ctx.visionVehicleCount >= 1

    companion object {
        private const val POLICE_OVERRIDE_METERS = 800.0
        private const val TRAFFIC_SIGNAL_RADIUS_METERS = 220.0
        private const val TRAFFIC_SENSOR_K_MIN_MHZ = 24_000.0
        private const val TRAFFIC_SENSOR_K_MAX_MHZ = 24_260.0
        private const val BSD_MOVING_DISTANCE_METERS = 320.0
        private const val TRACK_GAP_TIMEOUT_MS = 10_000L
        private const val MAX_TEMP_LOCKOUT_LIFETIME_MS = 15 * 60_000L
        private const val HW_MUTE_REARM_MS = 8_000L

        fun isProtectedEnforcementBand(band: RadarBand): Boolean = when (band) {
            RadarBand.LASER, RadarBand.KA, RadarBand.KA_POP -> true
            else -> false
        }

        /**
         * Identifies high-confidence OEM K-band Blind Spot Monitoring (BSM/BSD) frequency notches.
         */
        fun classifyKnownOemBsdBand(freqMhz: Double): String? = when {
            freqMhz in 24_193.0..24_207.0 -> "Honda/Acura"
            freqMhz in 24_164.0..24_174.0 -> "Mazda"
            freqMhz in 24_120.0..24_130.0 -> "GM/Stellantis"
            else -> null
        }
    }
}
