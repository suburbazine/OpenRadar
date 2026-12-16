package com.openradar.app.overlay

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import com.openradar.app.MainActivity
import com.openradar.app.OpenRadarApp
import com.openradar.app.engine.RadarEngineService
import com.openradar.core.engine.model.EngineState
import com.openradar.core.engine.model.GpsHealthState
import com.openradar.core.engine.model.MPS_TO_MPH
import com.openradar.core.engine.model.ThreatSeverity
import com.openradar.core.radar.DetectorStatus
import com.openradar.core.radar.RadarBand
import com.openradar.core.radar.RadarDirection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Lightweight, draggable Tactical Floating HUD overlay for driving over Google Maps or Waze.
 *
 * Uses a single hardware-accelerated custom View on TYPE_APPLICATION_OVERLAY (zero WebView/GL
 * overhead) sharing the exact same RadarEngineController state as the full app and Android Auto.
 */
class FloatingHudService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var windowManager: WindowManager? = null
    private var hudView: FloatingTacticalPillView? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        val app = application as OpenRadarApp
        val controller = app.engineController
        RadarEngineService.start(this)
        controller.startSensors()

        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm

        val density = resources.displayMetrics.density
        val widthPx = (248 * density).roundToInt()
        val heightPx = (86 * density).roundToInt()

        val lp = WindowManager.LayoutParams(
            widthPx,
            heightPx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (20 * density).roundToInt()
            y = (72 * density).roundToInt()
        }
        layoutParams = lp

        val view = FloatingTacticalPillView(
            context = this,
            onDragDelta = { dx, dy ->
                lp.x += dx
                lp.y += dy
                runCatching { wm.updateViewLayout(hudView, lp) }
            },
            onTapBody = {
                val launch = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                startActivity(launch)
            },
            onTapMute = {
                if (controller.detectorStatus.value.activeBogeys.isNotEmpty()) {
                    controller.muteDetector()
                } else {
                    controller.toggleMute()
                }
            },
            onTapClose = {
                stopSelf()
            },
        )
        hudView = view
        runCatching { wm.addView(view, lp) }
            .onSuccess { controller.setFloatingHudRunning(true) }
            .onFailure {
                stopSelf()
                return
            }

        scope.launch {
            combine(controller.engineState, controller.detectorStatus) { eng, det -> eng to det }
                .collect { (eng, det) ->
                    view.updateData(eng, det)
                }
        }
    }

    override fun onDestroy() {
        (application as? OpenRadarApp)?.engineController?.setFloatingHudRunning(false)
        scope.cancel()
        hudView?.let { v -> runCatching { windowManager?.removeView(v) } }
        hudView = null
        super.onDestroy()
    }

    companion object {
        fun start(context: Context) {
            if (!Settings.canDrawOverlays(context)) return
            context.startService(Intent(context, FloatingHudService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingHudService::class.java))
        }
    }
}

private class FloatingTacticalPillView(
    context: Context,
    private val onDragDelta: (Int, Int) -> Unit,
    private val onTapBody: () -> Unit,
    private val onTapMute: () -> Unit,
    private val onTapClose: () -> Unit,
) : View(context) {

    private var engineState = EngineState()
    private var detectorStatus = DetectorStatus()

    private val density = resources.displayMetrics.density
    private val bgRect = RectF()
    private val pslRect = RectF()
    private val muteBtnRect = RectF()
    private val closeBtnRect = RectF()

    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var dragging = false

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(232, 11, 17, 28)
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1E2D45")
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val speedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F8FAFC")
        textSize = 30f * density
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textSize = 10f * density
        typeface = Typeface.DEFAULT_BOLD
    }
    private val alertPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FDBA74")
        textSize = 11.5f * density
        typeface = Typeface.DEFAULT_BOLD
    }
    private val pslBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val pslBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }
    private val pslTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        textSize = 13f * density
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val btnBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1E293B")
        style = Paint.Style.FILL
    }
    private val btnTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F8FAFC")
        textSize = 10f * density
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    fun updateData(eng: EngineState, det: DetectorStatus) {
        engineState = eng
        detectorStatus = det
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val pad = 2f * density
        val radius = 14f * density

        val primaryBogey = detectorStatus.activeBogeys.firstOrNull { !it.muted }
        val topThreat = engineState.activeThreats.firstOrNull { !it.muted }

        // Border pulses red/amber on critical/high alert
        borderPaint.color = when {
            primaryBogey?.band == RadarBand.LASER -> Color.parseColor("#EF4444")
            primaryBogey?.band == RadarBand.KA -> Color.parseColor("#EF4444")
            topThreat?.severity == ThreatSeverity.CRITICAL -> Color.parseColor("#EF4444")
            topThreat?.severity == ThreatSeverity.HIGH -> Color.parseColor("#F97316")
            else -> Color.parseColor("#1E2D45")
        }

        bgRect.set(pad, pad, w - pad, h - pad)
        canvas.drawRoundRect(bgRect, radius, radius, bgPaint)
        canvas.drawRoundRect(bgRect, radius, radius, borderPaint)

        // GPS Health Dot (top-left)
        dotPaint.color = when (engineState.health) {
            GpsHealthState.RACEBOX_LOCK -> Color.parseColor("#00D4FF")
            GpsHealthState.SYSTEM_LOCK -> Color.parseColor("#22C55E")
            GpsHealthState.VISUAL_DR -> Color.parseColor("#A78BFA")
            GpsHealthState.ACQUIRING -> Color.parseColor("#F59E0B")
            GpsHealthState.NO_FIX -> Color.parseColor("#EF4444")
        }
        canvas.drawCircle(14f * density, 15f * density, 4.5f * density, dotPaint)

        val hz = engineState.gpsRateHz.roundToInt()
        val gpsText = when (engineState.health) {
            GpsHealthState.RACEBOX_LOCK -> if (hz >= 2) "RB ${hz}Hz" else "RB"
            GpsHealthState.SYSTEM_LOCK -> when {
                engineState.activeSource == com.openradar.core.engine.model.GpsSourceKind.COMMA_GNSS ->
                    if (hz >= 2) "C4 ${hz}Hz" else "C4 GPS"
                hz >= 2 -> "GPS ${hz}Hz"
                else -> "GPS"
            }
            GpsHealthState.VISUAL_DR -> "VIS DR"
            GpsHealthState.ACQUIRING -> "ACQ"
            GpsHealthState.NO_FIX -> "NO GPS"
        }
        canvas.drawText(gpsText, 24f * density, 18.5f * density, labelPaint)

        // Action buttons (top-right): MUTE + X
        val btnH = 22f * density
        closeBtnRect.set(w - 28f * density, 6f * density, w - 6f * density, 6f * density + btnH)
        muteBtnRect.set(w - 72f * density, 6f * density, w - 32f * density, 6f * density + btnH)

        btnBgPaint.color = if (engineState.audioMuted) Color.parseColor("#B45309") else Color.parseColor("#1E293B")
        canvas.drawRoundRect(muteBtnRect, 6f * density, 6f * density, btnBgPaint)
        canvas.drawText(
            if (primaryBogey != null) "MUTE" else if (engineState.audioMuted) "OFF" else "AUD",
            muteBtnRect.centerX(),
            muteBtnRect.centerY() + 3.5f * density,
            btnTextPaint,
        )

        btnBgPaint.color = Color.parseColor("#1E293B")
        canvas.drawRoundRect(closeBtnRect, 6f * density, 6f * density, btnBgPaint)
        canvas.drawText("×", closeBtnRect.centerX(), closeBtnRect.centerY() + 4f * density, btnTextPaint)

        // Left: Live Speed + PSL badge
        val speedMph = engineState.pose?.speedMph?.roundToInt() ?: 0
        val pslMph = engineState.postedSpeedLimitMps?.times(MPS_TO_MPH)?.roundToInt()
        val speeding = pslMph != null && speedMph >= pslMph + 10
        speedPaint.color = if (speeding) Color.parseColor("#EF4444") else Color.parseColor("#F8FAFC")
        canvas.drawText(speedMph.toString(), 12f * density, 58f * density, speedPaint)
        canvas.drawText("MPH", 14f * density, 72f * density, labelPaint)

        if (pslMph != null) {
            pslRect.set(66f * density, 34f * density, 96f * density, 62f * density)
            canvas.drawRoundRect(pslRect, 4f * density, 4f * density, pslBgPaint)
            canvas.drawRoundRect(pslRect, 4f * density, 4f * density, pslBorderPaint)
            canvas.drawText(pslMph.toString(), pslRect.centerX(), pslRect.centerY() + 5f * density, pslTextPaint)
        }

        // Right-middle: Live RD Bogey or Top Threat or Street Name
        val infoLeft = if (pslMph != null) 104f * density else 74f * density
        if (primaryBogey != null) {
            val arrow = when (primaryBogey.direction) {
                RadarDirection.FRONT -> "▲"
                RadarDirection.SIDE -> "◄►"
                RadarDirection.REAR -> "▼"
                RadarDirection.UNKNOWN -> "•"
            }
            alertPaint.color = if (primaryBogey.band == RadarBand.LASER || primaryBogey.band == RadarBand.KA) {
                Color.parseColor("#FCA5A5")
            } else {
                Color.parseColor("#FDE047")
            }
            val headline = "${primaryBogey.band.name} ${primaryBogey.frequencyLabel} $arrow"
            canvas.drawText(headline.take(20), infoLeft, 48f * density, alertPaint)

            // 8-segment signal bar
            val segW = 11f * density
            val segGap = 3f * density
            val barTop = 56f * density
            val barBottom = 67f * density
            for (i in 0 until 8) {
                val filled = i < primaryBogey.signalStrength
                barPaint.color = when {
                    !filled -> Color.parseColor("#1E293B")
                    i >= 6 -> Color.parseColor("#EF4444")
                    i >= 3 -> Color.parseColor("#F59E0B")
                    else -> Color.parseColor("#22C55E")
                }
                val left = infoLeft + i * (segW + segGap)
                canvas.drawRoundRect(left, barTop, left + segW, barBottom, 2f * density, 2f * density, barPaint)
            }
        } else if (topThreat != null) {
            alertPaint.color = Color.parseColor("#FDBA74")
            canvas.drawText(topThreat.title.take(20), infoLeft, 48f * density, alertPaint)
            canvas.drawText(topThreat.subtitle.take(22), infoLeft, 64f * density, labelPaint)
        } else {
            val road = engineState.currentStreetName ?: engineState.detectorLabel
            canvas.drawText(road.take(22), infoLeft, 50f * density, labelPaint)
            canvas.drawText("CLEAR", infoLeft, 65f * density, labelPaint)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                lastRawX = event.rawX
                lastRawY = event.rawY
                dragging = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = (event.rawX - lastRawX).roundToInt()
                val dy = (event.rawY - lastRawY).roundToInt()
                if (abs(event.rawX - downRawX) > 8f * density || abs(event.rawY - downRawY) > 8f * density) {
                    dragging = true
                }
                if (dragging && (dx != 0 || dy != 0)) {
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                    onDragDelta(dx, dy)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (!dragging) {
                    val x = event.x
                    val y = event.y
                    when {
                        closeBtnRect.contains(x, y) -> onTapClose()
                        muteBtnRect.contains(x, y) -> onTapMute()
                        else -> onTapBody()
                    }
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
