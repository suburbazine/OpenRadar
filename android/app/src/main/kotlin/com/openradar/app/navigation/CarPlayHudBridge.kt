package com.openradar.app.navigation

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Build
import androidx.core.app.NotificationCompat
import com.openradar.app.MainActivity
import com.openradar.core.engine.navigation.ActiveNavigationState
import com.openradar.core.engine.navigation.NavManeuverType
import com.openradar.core.engine.navigation.NavigationGuidanceEngine
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Multi-channel Turn-by-Turn HUD Bridge for CarPlay AI Boxes (Carlinkit/Lito Tbox),
 * OEM windshield HUDs, instrument clusters, and aftermarket HUD listeners.
 *
 * Emits:
 * 1. Standard Android `CATEGORY_NAVIGATION` ongoing notification with a crisp vector
 *    maneuver arrow `LargeIcon`, live countdown distance, road name, and ETA (consumed
 *    by Tbox CarPlay RouteGuidance notification listeners, Wear OS, and HUD mirrors).
 * 2. Standard automotive `AUTONAVI_STANDARD_BROADCAST_SEND` (`KEY_TYPE = 10001` GuideInfo
 *    and `KEY_TYPE = 10019` State) broadcasts consumed by Carlinkit/Lito/FYT cluster &
 *    CarPlay HUD forwarder daemons.
 */
class CarPlayHudBridge(context: Context) {

    private val appContext = context.applicationContext
    private val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
    private val etaFormat = SimpleDateFormat("h:mm a", Locale.US)

    @Volatile private var activeSessionPublished = false
    @Volatile private var lastEmitMs = 0L
    @Volatile private var lastStepIdx = -1
    @Volatile private var lastDistanceBucket = -1

    init {
        ensureChannel()
    }

    fun update(
        navState: ActiveNavigationState,
        unitMetric: Boolean,
        bridgeEnabled: Boolean,
        autoNaviBroadcastEnabled: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val step = navState.currentStep
        if (!bridgeEnabled || !navState.isActive || step == null) {
            if (activeSessionPublished) {
                clear(autoNaviBroadcastEnabled)
            }
            return
        }

        val distMeters = navState.distanceToManeuverMeters.roundToInt().coerceAtLeast(0)
        val distBucket = when {
            distMeters > 1_000 -> distMeters / 100
            distMeters > 200 -> distMeters / 25
            else -> distMeters / 10
        }

        // Rate-limit to ~1 Hz unless maneuver step or distance bucket changed
        if (activeSessionPublished &&
            step.index == lastStepIdx &&
            distBucket == lastDistanceBucket &&
            (nowMs - lastEmitMs) < 1_000L
        ) {
            return
        }

        val firstStart = !activeSessionPublished
        activeSessionPublished = true
        lastEmitMs = nowMs
        lastStepIdx = step.index
        lastDistanceBucket = distBucket

        val distText = NavigationGuidanceEngine.formatDisplayDistance(navState.distanceToManeuverMeters, unitMetric)
        val remDistText = NavigationGuidanceEngine.formatDisplayDistance(navState.remainingRouteMeters, unitMetric)
        val remTimeText = NavigationGuidanceEngine.formatDurationShort(navState.remainingDurationSeconds)
        val etaText = if (navState.etaEpochMs > 0L) etaFormat.format(Date(navState.etaEpochMs)) else ""

        // Channel 1: Ongoing Android CATEGORY_NAVIGATION Notification
        emitNavigationNotification(
            maneuver = step.maneuver,
            title = "$distText · ${step.instruction}",
            body = buildString {
                if (step.roadName.isNotBlank()) append(step.roadName).append(" · ")
                append(remDistText).append(" (").append(remTimeText).append(")")
                if (etaText.isNotBlank()) append(" · ETA ").append(etaText)
            },
            subText = navState.route?.destinationName ?: "OpenRadar Navigation",
        )

        // Channel 2: Automotive TBT Broadcast (Carlinkit/Lito/FYT CarPlay HUD bridge)
        if (autoNaviBroadcastEnabled) {
            if (firstStart) {
                sendAutoNaviState(STATE_NAVI_START)
            }
            sendAutoNaviGuideInfo(navState)
        }
    }

    fun clear(autoNaviBroadcastEnabled: Boolean = true) {
        activeSessionPublished = false
        lastStepIdx = -1
        lastDistanceBucket = -1
        runCatching { nm?.cancel(NAV_NOTIFICATION_ID) }
        if (autoNaviBroadcastEnabled) {
            sendAutoNaviState(STATE_NAVI_STOP)
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                NAV_CHANNEL_ID,
                "OpenRadar Turn-by-Turn HUD",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Ongoing turn-by-turn navigation guidance mirrored to CarPlay/Cluster HUD services"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
            runCatching { nm?.createNotificationChannel(ch) }
        }
    }

    private fun emitNavigationNotification(
        maneuver: NavManeuverType,
        title: String,
        body: String,
        subText: String,
    ) {
        val launchIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            appContext,
            101,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val arrowBmp = createManeuverArrowBitmap(maneuver)
        val notif = NotificationCompat.Builder(appContext, NAV_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_directions)
            .setLargeIcon(arrowBmp)
            .setContentTitle(title)
            .setContentText(body)
            .setSubText(subText)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(pi)
            .build()

        runCatching { nm?.notify(NAV_NOTIFICATION_ID, notif) }
    }

    private fun sendAutoNaviState(stateCode: Int) {
        runCatching {
            val intent = Intent(ACTION_AUTONAVI_BROADCAST).apply {
                putExtra("KEY_TYPE", KEY_TYPE_STATE)
                putExtra("EXTRA_STATE", stateCode)
            }
            appContext.sendBroadcast(intent)
        }
    }

    private fun sendAutoNaviGuideInfo(navState: ActiveNavigationState) {
        val step = navState.currentStep ?: return
        val route = navState.route ?: return
        runCatching {
            val intent = Intent(ACTION_AUTONAVI_BROADCAST).apply {
                putExtra("KEY_TYPE", KEY_TYPE_GUIDE_INFO)
                putExtra("TYPE", 0) // GPS Navigation
                putExtra("ICON", mapManeuverToAutoNaviIcon(step.maneuver))
                putExtra("CUR_ROAD_NAME", navState.currentRoadName.orEmpty())
                putExtra("NEXT_ROAD_NAME", step.roadName.ifBlank { step.instruction })
                putExtra("SEG_REMAIN_DIS", navState.distanceToManeuverMeters.roundToInt().coerceAtLeast(0))
                putExtra("SEG_REMAIN_TIME", step.durationSeconds.roundToInt().coerceAtLeast(0))
                putExtra("ROUTE_REMAIN_DIS", navState.remainingRouteMeters.roundToInt().coerceAtLeast(0))
                putExtra("ROUTE_REMAIN_TIME", navState.remainingDurationSeconds.roundToInt().coerceAtLeast(0))
                putExtra("ROUTE_ALL_DIS", route.totalDistanceMeters.roundToInt().coerceAtLeast(1))
                putExtra("ROUTE_ALL_TIME", route.totalDurationSeconds.roundToInt().coerceAtLeast(1))
                putExtra("ROUNG_ABOUT_NUM", step.roundaboutExit ?: 0)
                putExtra("CAR_DIRECTION", 0)
            }
            appContext.sendBroadcast(intent)
        }
    }

    companion object {
        const val NAV_CHANNEL_ID = "openradar_nav_hud"
        const val NAV_NOTIFICATION_ID = 4202
        const val ACTION_AUTONAVI_BROADCAST = "AUTONAVI_STANDARD_BROADCAST_SEND"
        const val KEY_TYPE_GUIDE_INFO = 10001
        const val KEY_TYPE_STATE = 10019
        const val STATE_NAVI_START = 8
        const val STATE_NAVI_STOP = 9

        /** Standard AutoNavi / Carlinkit TBT icon codes for cluster/HUD arrow mapping. */
        fun mapManeuverToAutoNaviIcon(maneuver: NavManeuverType): Int = when (maneuver) {
            NavManeuverType.LEFT -> 2
            NavManeuverType.RIGHT -> 3
            NavManeuverType.SLIGHT_LEFT, NavManeuverType.FORK_LEFT, NavManeuverType.MERGE_LEFT, NavManeuverType.RAMP_LEFT -> 4
            NavManeuverType.SLIGHT_RIGHT, NavManeuverType.FORK_RIGHT, NavManeuverType.MERGE_RIGHT, NavManeuverType.RAMP_RIGHT -> 5
            NavManeuverType.SHARP_LEFT -> 6
            NavManeuverType.SHARP_RIGHT -> 7
            NavManeuverType.U_TURN_LEFT, NavManeuverType.U_TURN_RIGHT -> 8
            NavManeuverType.STRAIGHT, NavManeuverType.DEPART, NavManeuverType.MERGE -> 9
            NavManeuverType.ROUNDABOUT -> 11
            NavManeuverType.ARRIVE -> 15
        }

        /** Renders a high-contrast 96x96 white-on-obsidian turn arrow for HUD/cluster icons. */
        fun createManeuverArrowBitmap(maneuver: NavManeuverType): Bitmap {
            val size = 96
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            c.drawColor(Color.parseColor("#0B111C"))

            val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                style = Paint.Style.STROKE
                strokeWidth = 10f
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#00D4FF")
                style = Paint.Style.FILL
            }

            val p = Path()
            when (maneuver) {
                NavManeuverType.LEFT, NavManeuverType.SHARP_LEFT -> {
                    p.moveTo(60f, 80f); p.lineTo(60f, 40f); p.lineTo(26f, 40f)
                    c.drawPath(p, stroke)
                    drawArrowHead(c, 22f, 40f, -1f, 0f, headPaint)
                }
                NavManeuverType.RIGHT, NavManeuverType.SHARP_RIGHT -> {
                    p.moveTo(36f, 80f); p.lineTo(36f, 40f); p.lineTo(70f, 40f)
                    c.drawPath(p, stroke)
                    drawArrowHead(c, 74f, 40f, 1f, 0f, headPaint)
                }
                NavManeuverType.SLIGHT_LEFT, NavManeuverType.RAMP_LEFT, NavManeuverType.FORK_LEFT, NavManeuverType.MERGE_LEFT -> {
                    p.moveTo(58f, 80f); p.lineTo(58f, 52f); p.lineTo(32f, 26f)
                    c.drawPath(p, stroke)
                    drawArrowHead(c, 28f, 22f, -0.7f, -0.7f, headPaint)
                }
                NavManeuverType.SLIGHT_RIGHT, NavManeuverType.RAMP_RIGHT, NavManeuverType.FORK_RIGHT, NavManeuverType.MERGE_RIGHT -> {
                    p.moveTo(38f, 80f); p.lineTo(38f, 52f); p.lineTo(64f, 26f)
                    c.drawPath(p, stroke)
                    drawArrowHead(c, 68f, 22f, 0.7f, -0.7f, headPaint)
                }
                NavManeuverType.U_TURN_LEFT, NavManeuverType.U_TURN_RIGHT -> {
                    p.moveTo(64f, 78f); p.lineTo(64f, 34f)
                    p.cubicTo(64f, 18f, 32f, 18f, 32f, 34f)
                    p.lineTo(32f, 64f)
                    c.drawPath(p, stroke)
                    drawArrowHead(c, 32f, 70f, 0f, 1f, headPaint)
                }
                NavManeuverType.ROUNDABOUT -> {
                    c.drawCircle(48f, 48f, 22f, stroke)
                    c.drawLine(48f, 82f, 48f, 70f, stroke)
                    c.drawLine(48f, 26f, 48f, 16f, stroke)
                    drawArrowHead(c, 48f, 14f, 0f, -1f, headPaint)
                }
                NavManeuverType.ARRIVE -> {
                    c.drawCircle(48f, 48f, 24f, stroke)
                    c.drawCircle(48f, 48f, 10f, headPaint)
                }
                else -> {
                    c.drawLine(48f, 80f, 48f, 24f, stroke)
                    drawArrowHead(c, 48f, 18f, 0f, -1f, headPaint)
                }
            }
            return bmp
        }

        private fun drawArrowHead(c: Canvas, tipX: Float, tipY: Float, dx: Float, dy: Float, paint: Paint) {
            val len = kotlin.math.sqrt(dx * dx + dy * dy).coerceAtLeast(0.01f)
            val ux = dx / len
            val uy = dy / len
            val px = -uy
            val py = ux
            val back = 16f
            val wing = 12f
            val path = Path().apply {
                moveTo(tipX, tipY)
                lineTo(tipX - ux * back + px * wing, tipY - uy * back + py * wing)
                lineTo(tipX - ux * back - px * wing, tipY - uy * back - py * wing)
                close()
            }
            c.drawPath(path, paint)
        }
    }
}
