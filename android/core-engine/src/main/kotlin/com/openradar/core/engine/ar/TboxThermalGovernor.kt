package com.openradar.core.engine.ar

import kotlinx.serialization.Serializable

@Serializable
enum class ThermalThrottleTier(
    val shortLabel: String,
    val targetVisionIntervalMs: Long,
    val targetOcrIntervalMs: Long,
    val maxTrackedEntities: Int,
    val signOcrAllowed: Boolean,
    val pathPlotAllowed: Boolean,
) {
    /** Full accuracy mode (~5.0 FPS NPU, full multi-entity Kalman tracking & 4.5 FPS Sign OCR). */
    NOMINAL(
        shortLabel = "COOL",
        targetVisionIntervalMs = 200L,
        targetOcrIntervalMs = 220L,
        maxTrackedEntities = 12,
        signOcrAllowed = true,
        pathPlotAllowed = true,
    ),

    /** Gentle backoff (~3.3 FPS NPU, cuts thermal dissipation ~35% with full tracking accuracy). */
    WARM(
        shortLabel = "WARM",
        targetVisionIntervalMs = 300L,
        targetOcrIntervalMs = 650L,
        maxTrackedEntities = 10,
        signOcrAllowed = true,
        pathPlotAllowed = true,
    ),

    /** Active cooling (~2.0 FPS NPU, slows Sign OCR, focuses on 6 highest-risk entities). */
    THROTTLED(
        shortLabel = "THROTTLE",
        targetVisionIntervalMs = 500L,
        targetOcrIntervalMs = 1_400L,
        maxTrackedEntities = 6,
        signOcrAllowed = true,
        pathPlotAllowed = true,
    ),

    /** Thermal protection survival (~1.0 FPS NPU, pauses Sign OCR & non-critical overlays to protect SoC/CarPlay). */
    CRITICAL(
        shortLabel = "HOT",
        targetVisionIntervalMs = 1_000L,
        targetOcrIntervalMs = 5_000L,
        maxTrackedEntities = 4,
        signOcrAllowed = false,
        pathPlotAllowed = false,
    ),
}

@Serializable
data class TboxThermalState(
    val tier: ThermalThrottleTier = ThermalThrottleTier.NOMINAL,
    val socTempC: Float = Float.NaN,
    val npuTempC: Float = Float.NaN,
    val skinTempC: Float = Float.NaN,
    val androidThermalStatus: Int = 0,
    val targetVisionIntervalMs: Long = ThermalThrottleTier.NOMINAL.targetVisionIntervalMs,
    val targetOcrIntervalMs: Long = ThermalThrottleTier.NOMINAL.targetOcrIntervalMs,
    val maxTrackedEntities: Int = ThermalThrottleTier.NOMINAL.maxTrackedEntities,
    val signOcrAllowed: Boolean = true,
    val pathPlotAllowed: Boolean = true,
    val updatedAtMs: Long = 0L,
) {
    val throttlingActive: Boolean get() = tier != ThermalThrottleTier.NOMINAL

    val peakReportedTempC: Float
        get() {
            var peak = Float.NaN
            for (t in floatArrayOf(socTempC, npuTempC, skinTempC)) {
                if (t.isFinite() && (peak.isNaN() || t > peak)) peak = t
            }
            return peak
        }

    val targetFps: Float
        get() = if (targetVisionIntervalMs > 0L) 1000f / targetVisionIntervalMs.toFloat() else 0f
}

/**
 * Pure-Kotlin hysteresis-guarded thermal throttling governor for Tbox NPU vision.
 *
 * Escalates immediately when SoC, NPU, skin, or Android ThermalHAL thresholds are crossed,
 * and requires both a 5–7 °C temperature margin AND a sustained cooldown window before stepping
 * back down so NPU cadence never chatters around a thermal knee.
 */
class TboxThermalGovernor(
    private val minCooldownHoldMs: Long = 8_000L,
) {
    private var currentTier: ThermalThrottleTier = ThermalThrottleTier.NOMINAL
    private var cooldownCandidateTier: ThermalThrottleTier? = null
    private var cooldownCandidateSinceMs: Long = 0L

    @Synchronized
    fun reset() {
        currentTier = ThermalThrottleTier.NOMINAL
        cooldownCandidateTier = null
        cooldownCandidateSinceMs = 0L
    }

    @Synchronized
    fun update(
        socTempC: Float,
        npuTempC: Float,
        skinTempC: Float,
        androidThermalStatus: Int,
        governorEnabled: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
    ): TboxThermalState {
        val rawNeeded = if (!governorEnabled) {
            // Even when user disables soft throttling, always protect hardware on Android CRITICAL/EMERGENCY (>= 4)
            if (androidThermalStatus >= 4 || (socTempC.isFinite() && socTempC >= 90f)) {
                ThermalThrottleTier.CRITICAL
            } else {
                ThermalThrottleTier.NOMINAL
            }
        } else {
            evaluateRawTierWithHysteresis(socTempC, npuTempC, skinTempC, androidThermalStatus)
        }

        if (rawNeeded.ordinal > currentTier.ordinal) {
            // Escalate immediately on rising heat
            currentTier = rawNeeded
            cooldownCandidateTier = null
            cooldownCandidateSinceMs = 0L
        } else if (rawNeeded.ordinal < currentTier.ordinal) {
            // Step down cleanly one level at a time after sustained cooldown hold
            val stepTarget = ThermalThrottleTier.entries[(currentTier.ordinal - 1).coerceAtLeast(rawNeeded.ordinal)]
            if (cooldownCandidateTier != stepTarget) {
                cooldownCandidateTier = stepTarget
                cooldownCandidateSinceMs = nowMs
            } else if ((nowMs - cooldownCandidateSinceMs) >= minCooldownHoldMs) {
                currentTier = stepTarget
                cooldownCandidateTier = null
                cooldownCandidateSinceMs = 0L
            }
        } else {
            cooldownCandidateTier = null
            cooldownCandidateSinceMs = 0L
        }

        return TboxThermalState(
            tier = currentTier,
            socTempC = socTempC,
            npuTempC = npuTempC,
            skinTempC = skinTempC,
            androidThermalStatus = androidThermalStatus,
            targetVisionIntervalMs = currentTier.targetVisionIntervalMs,
            targetOcrIntervalMs = currentTier.targetOcrIntervalMs,
            maxTrackedEntities = currentTier.maxTrackedEntities,
            signOcrAllowed = currentTier.signOcrAllowed,
            pathPlotAllowed = currentTier.pathPlotAllowed,
            updatedAtMs = nowMs,
        )
    }

    private fun evaluateRawTierWithHysteresis(
        socTempC: Float,
        npuTempC: Float,
        skinTempC: Float,
        androidStatus: Int,
    ): ThermalThrottleTier {
        val soc = if (socTempC.isFinite()) socTempC else Float.NEGATIVE_INFINITY
        val npu = if (npuTempC.isFinite()) npuTempC else Float.NEGATIVE_INFINITY
        val skin = if (skinTempC.isFinite()) skinTempC else Float.NEGATIVE_INFINITY

        // Immediate escalation checks (enter thresholds)
        if (androidStatus >= 3 || soc >= CRIT_ENTER_SOC_C || npu >= CRIT_ENTER_NPU_C || skin >= CRIT_ENTER_SKIN_C) {
            return ThermalThrottleTier.CRITICAL
        }
        if (currentTier == ThermalThrottleTier.CRITICAL) {
            // Stay CRITICAL until below exit hysteresis thresholds
            if (androidStatus >= 2 || soc >= CRIT_EXIT_SOC_C || npu >= CRIT_EXIT_NPU_C || skin >= CRIT_EXIT_SKIN_C) {
                return ThermalThrottleTier.CRITICAL
            }
        }

        if (androidStatus >= 2 || soc >= THROT_ENTER_SOC_C || npu >= THROT_ENTER_NPU_C || skin >= THROT_ENTER_SKIN_C) {
            return ThermalThrottleTier.THROTTLED
        }
        if (currentTier == ThermalThrottleTier.THROTTLED) {
            if (androidStatus >= 1 || soc >= THROT_EXIT_SOC_C || npu >= THROT_EXIT_NPU_C || skin >= THROT_EXIT_SKIN_C) {
                return ThermalThrottleTier.THROTTLED
            }
        }

        if (androidStatus >= 1 || soc >= WARM_ENTER_SOC_C || npu >= WARM_ENTER_NPU_C || skin >= WARM_ENTER_SKIN_C) {
            return ThermalThrottleTier.WARM
        }
        if (currentTier == ThermalThrottleTier.WARM) {
            if (soc >= WARM_EXIT_SOC_C || npu >= WARM_EXIT_NPU_C || skin >= WARM_EXIT_SKIN_C) {
                return ThermalThrottleTier.WARM
            }
        }

        return ThermalThrottleTier.NOMINAL
    }

    companion object {
        // Calibrated for enclosed automotive Qualcomm SM6350/SM7250 (lito) CarPlay Tbox
        // (no human skin contact; internal board/xo-therm naturally cruises 58–64 °C in a console)
        const val WARM_ENTER_SOC_C = 68f
        const val WARM_EXIT_SOC_C = 62f
        const val WARM_ENTER_NPU_C = 69f
        const val WARM_EXIT_NPU_C = 63f
        const val WARM_ENTER_SKIN_C = 64f
        const val WARM_EXIT_SKIN_C = 59f

        const val THROT_ENTER_SOC_C = 76f
        const val THROT_EXIT_SOC_C = 70f
        const val THROT_ENTER_NPU_C = 77f
        const val THROT_EXIT_NPU_C = 71f
        const val THROT_ENTER_SKIN_C = 70f
        const val THROT_EXIT_SKIN_C = 65f

        const val CRIT_ENTER_SOC_C = 83f
        const val CRIT_EXIT_SOC_C = 76f
        const val CRIT_ENTER_NPU_C = 84f
        const val CRIT_EXIT_NPU_C = 77f
        const val CRIT_ENTER_SKIN_C = 76f
        const val CRIT_EXIT_SKIN_C = 70f

        fun parseRawSysfsTempC(rawText: String?): Float {
            val v = rawText?.trim()?.toFloatOrNull() ?: return Float.NaN
            val c = if (kotlin.math.abs(v) > 200f) v / 1000f else v
            return if (c in -10f..130f) c else Float.NaN
        }
    }
}
