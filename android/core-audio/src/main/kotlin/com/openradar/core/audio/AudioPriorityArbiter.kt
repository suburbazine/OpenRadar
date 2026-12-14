package com.openradar.core.audio

/**
 * Unified alert sound categories ranked from highest safety priority (100) to lowest UI feedback (20).
 * Only the single highest-priority sound is allowed to play at any moment:
 * - Strictly higher priority immediately preempts active tones and speech.
 * - Strictly lower priority is suppressed while a higher-priority sound is playing or within its tail guard.
 */
enum class AlertSoundCategory(
    val priorityRank: Int,
    val tailGuardMs: Long,
    val displayLabel: String,
    val allowSameRankPreempt: Boolean = false,
) {
    COLLISION_CRITICAL(100, 1_400L, "Collision Warning", allowSameRankPreempt = true),
    CUT_IN_CRITICAL(98, 1_200L, "Cut-In Critical", allowSameRankPreempt = true),
    LASER(96, 1_400L, "Laser / LiDAR", allowSameRankPreempt = true),
    BLIND_SPOT_CRITICAL(94, 850L, "Blind Spot / Cross Traffic", allowSameRankPreempt = false),
    EMERGENCY_VEHICLE(92, 1_100L, "Emergency Vehicle", allowSameRankPreempt = false),
    RADAR_KA(88, 900L, "Ka / Critical Radar", allowSameRankPreempt = false),
    VISION_HAZARD(84, 900L, "Pedestrian / Animal", allowSameRankPreempt = false),
    COLLISION_CAUTION(80, 800L, "Closing Caution", allowSameRankPreempt = false),
    CUT_IN_CAUTION(78, 800L, "Cut-In Caution", allowSameRankPreempt = false),
    ROAD_INCIDENT(74, 800L, "Accident / Stopped", allowSameRankPreempt = false),
    POLICE(70, 750L, "Police Ahead", allowSameRankPreempt = false),
    AIRCRAFT(66, 750L, "Patrol Aircraft", allowSameRankPreempt = false),
    RADAR_BEEP_CRITICAL(64, 120L, "Ka / Laser Beeper", allowSameRankPreempt = true),
    RADAR_KX(60, 650L, "K / X Radar", allowSameRankPreempt = false),
    POTHOLE(56, 650L, "Pothole Ahead", allowSameRankPreempt = false),
    CAMERA_ALPR(52, 600L, "Camera / ALPR", allowSameRankPreempt = false),
    WORK_ZONE_HAZARD(48, 550L, "Work Zone / Hazard", allowSameRankPreempt = false),
    NAVIGATION_URGENT(44, 450L, "Urgent Nav / Co-Pilot", allowSameRankPreempt = true),
    RADAR_BEEP_STANDARD(40, 100L, "K / X Beeper", allowSameRankPreempt = true),
    NAVIGATION_ADVISORY(30, 300L, "Navigation / Voice", allowSameRankPreempt = true),
    GREEN_LIGHT(26, 250L, "Green Light Go", allowSameRankPreempt = false),
    UI_FEEDBACK(20, 150L, "Voice Ready", allowSameRankPreempt = true),
}

enum class RadarBeepBand(val bandPriority: Int) {
    LASER(5),
    KA(4),
    MRCD(3),
    K(2),
    X(1),
}

/**
 * Pure-Kotlin, thread-safe single-channel audio priority arbiter.
 * Guarantees that only one alert tone/speech stream owns the output channel at a time
 * and that lower-priority alerts never overlap or interrupt higher-priority warnings.
 */
class AudioPriorityArbiter {

    data class SlotGrant(
        val token: Long,
        val category: AlertSoundCategory,
        val preemptedPrevious: Boolean,
        val preemptedCategory: AlertSoundCategory?,
    )

    private var tokenSeq: Long = 0L
    private var activeToken: Long = 0L
    private var activeCategory: AlertSoundCategory? = null
    private var isPlaying: Boolean = false
    private var safetyExpireMs: Long = 0L
    private var tailGuardUntilMs: Long = 0L

    @Synchronized
    fun reset() {
        activeToken = 0L
        activeCategory = null
        isPlaying = false
        safetyExpireMs = 0L
        tailGuardUntilMs = 0L
    }

    @Synchronized
    fun currentToken(): Long = activeToken

    @Synchronized
    fun activeCategoryAt(nowMs: Long): AlertSoundCategory? {
        expireIfStaleLocked(nowMs)
        return if (isPlaying || nowMs < tailGuardUntilMs) activeCategory else null
    }

    /**
     * Attempts to acquire the single audio playback slot for [category].
     *
     * @param forcePreempt When `true` (used by manual Settings tone previews), always preempts.
     * @return [SlotGrant] if granted, or `null` if suppressed by a higher/active priority sound.
     */
    @Synchronized
    fun tryAcquire(
        category: AlertSoundCategory,
        estimatedMaxDurationMs: Long,
        nowMs: Long,
        forcePreempt: Boolean = false,
        allowSameRankPreempt: Boolean = category.allowSameRankPreempt,
    ): SlotGrant? {
        expireIfStaleLocked(nowMs)

        val curCat = activeCategory
        val heldByTail = !isPlaying && curCat != null && nowMs < tailGuardUntilMs
        val occupied = isPlaying || heldByTail

        if (!forcePreempt && occupied && curCat != null) {
            val curRank = curCat.priorityRank
            val reqRank = category.priorityRank

            if (reqRank < curRank) {
                // Allow critical Ka/Laser dynamic radar beeper to resume promptly once the initial
                // RADAR_KA announcement finishes playing (don't stall Geiger beeps for the full tail guard).
                val isCriticalBeepAfterKa = !isPlaying &&
                    curCat == AlertSoundCategory.RADAR_KA &&
                    category == AlertSoundCategory.RADAR_BEEP_CRITICAL
                if (!isCriticalBeepAfterKa) {
                    return null
                }
            } else if (reqRank == curRank) {
                if (isPlaying && !allowSameRankPreempt) {
                    return null
                }
            }
        }

        val wasPlaying = isPlaying
        val prevCat = if (wasPlaying) curCat else null
        val nextToken = ++tokenSeq
        activeToken = nextToken
        activeCategory = category
        isPlaying = true
        val safeDur = estimatedMaxDurationMs.coerceIn(150L, 12_000L)
        safetyExpireMs = nowMs + safeDur
        tailGuardUntilMs = safetyExpireMs + category.tailGuardMs
        return SlotGrant(
            token = nextToken,
            category = category,
            preemptedPrevious = wasPlaying,
            preemptedCategory = prevCat,
        )
    }

    /** Marks playback for [token] finished and starts its post-playback tail guard window. */
    @Synchronized
    fun markCompleted(token: Long, nowMs: Long) {
        if (token != activeToken) return
        val cat = activeCategory
        isPlaying = false
        safetyExpireMs = nowMs
        tailGuardUntilMs = nowMs + (cat?.tailGuardMs ?: 0L)
    }

    /** Releases the slot immediately without a tail guard (e.g. muted or failed playback). */
    @Synchronized
    fun markCancelled(token: Long) {
        if (token != activeToken) return
        isPlaying = false
        activeCategory = null
        safetyExpireMs = 0L
        tailGuardUntilMs = 0L
    }

    private fun expireIfStaleLocked(nowMs: Long) {
        if (isPlaying && nowMs >= safetyExpireMs) {
            isPlaying = false
            val cat = activeCategory
            tailGuardUntilMs = safetyExpireMs + (cat?.tailGuardMs ?: 0L)
        }
        if (!isPlaying && nowMs >= tailGuardUntilMs) {
            activeCategory = null
        }
    }
}
