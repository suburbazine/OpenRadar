package com.openradar.app.auto

import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.Surface
import androidx.car.app.AppManager
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.openradar.app.OpenRadarApp
import com.openradar.app.engine.RadarEngineController
import com.openradar.app.engine.RadarEngineService
import com.openradar.core.engine.model.EngineState
import com.openradar.core.engine.model.GpsHealthState
import com.openradar.core.engine.model.MILE_TO_METERS
import com.openradar.core.engine.model.MPS_TO_MPH
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.model.ThreatSeverity
import com.openradar.core.radar.DetectorStatus
import com.openradar.core.radar.RadarBand
import com.openradar.core.radar.RadarDirection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Android Auto Session managing the SurfaceCallback tactical radar projection alongside
 * the OpenRadar NavigationTemplate screen.
 */
class OpenRadarCarSession : Session() {

    private var surfaceRenderer: CarTacticalSurfaceRenderer? = null

    override fun onCreateScreen(intent: Intent): Screen {
        val app = carContext.applicationContext as OpenRadarApp
        val controller = app.engineController

        RadarEngineService.start(carContext)
        controller.startSensors()

        val renderer = CarTacticalSurfaceRenderer(controller)
        surfaceRenderer = renderer
        carContext.getCarService(AppManager::class.java).setSurfaceCallback(renderer)

        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                renderer.shutdown()
            }
        })

        return OpenRadarCarScreen(carContext, controller, renderer)
    }
}

class CarTacticalSurfaceRenderer(
    private val controller: RadarEngineController,
) : SurfaceCallback {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var renderJob: Job? = null

    @Volatile private var surface: Surface? = null
    @Volatile private var surfaceWidth: Int = 0
    @Volatile private var surfaceHeight: Int = 0
    @Volatile private var surfaceDpi: Int = 160
    @Volatile private var visibleArea: Rect? = null
    @Volatile private var rangeScaleMiles: Double = 2.0

    fun zoomIn() {
        rangeScaleMiles = (rangeScaleMiles * 0.7).coerceIn(0.5, 6.0)
    }

    fun zoomOut() {
        rangeScaleMiles = (rangeScaleMiles * 1.4).coerceIn(0.5, 6.0)
    }

    fun resetRange() {
        rangeScaleMiles = 2.0
    }

    override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
        surface = surfaceContainer.surface
        surfaceWidth = surfaceContainer.width
        surfaceHeight = surfaceContainer.height
        surfaceDpi = surfaceContainer.dpi.coerceAtLeast(120)
        startRenderLoop()
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        this.visibleArea = Rect(visibleArea)
    }

    override fun onStableAreaChanged(stableArea: Rect) {
        if (visibleArea == null) {
            visibleArea = Rect(stableArea)
        }
    }

    override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) {
        renderJob?.cancel()
        renderJob = null
        surface = null
    }

    override fun onScale(focusX: Float, focusY: Float, scaleFactor: Float) {
        if (scaleFactor > 1.05f) zoomIn()
        else if (scaleFactor < 0.95f) zoomOut()
    }

    fun shutdown() {
        renderJob?.cancel()
        renderJob = null
        surface = null
        scope.cancel()
    }

    private fun startRenderLoop() {
        renderJob?.cancel()
        renderJob = scope.launch {
            while (isActive) {
                drawFrame()
                delay(33L) // Smooth 30 FPS lockstep projection with low CPU/thermal draw
            }
        }
    }

    private fun drawFrame() {
        val s = surface ?: return
        if (!s.isValid || surfaceWidth <= 0 || surfaceHeight <= 0) return

        val canvas: Canvas = try {
            s.lockHardwareCanvas()
        } catch (_: Throwable) {
            try {
                s.lockCanvas(null)
            } catch (_: Throwable) {
                return
            }
        }

        try {
            val state = controller.engineState.value
            val det = controller.detectorStatus.value
            val pose = controller.samplePoseAt(SystemClock.elapsedRealtimeNanos()) ?: state.pose
            renderTacticalRadar(canvas, state, det, pose?.speedMph?.roundToInt() ?: 0)
        } finally {
            runCatching { s.unlockCanvasAndPost(canvas) }
        }
    }

    private fun renderTacticalRadar(
        canvas: Canvas,
        state: EngineState,
        det: DetectorStatus,
        speedMph: Int,
    ) {
        val density = surfaceDpi / 160f
        val dark = state.darkTheme
        val vis = visibleArea?.takeIf { it.width() > 60 && it.height() > 60 }
            ?: Rect(0, 0, surfaceWidth, surfaceHeight)

        // 1. Tactical Background
        canvas.drawColor(if (dark) Color.parseColor("#0B111C") else Color.parseColor("#E2E8F0"))

        val center = CarRadarProjection.computeDriverCenter(
            visibleLeft = vis.left,
            visibleTop = vis.top,
            visibleRight = vis.right,
            visibleBottom = vis.bottom,
        )
        val maxRadiusPx = min(vis.width(), vis.height()) * 0.44f
        val maxRangeMeters = rangeScaleMiles * MILE_TO_METERS
        val pxPerMeter = (maxRadiusPx / maxRangeMeters).toFloat()

        // 2. Heading-Up Crosshairs & Concentric Range Rings
        val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (dark) Color.argb(65, 56, 189, 248) else Color.argb(95, 2, 132, 199)
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * density
        }
        val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (dark) Color.argb(120, 56, 189, 248) else Color.argb(145, 2, 132, 199)
            style = Paint.Style.STROKE
            strokeWidth = 1.8f * density
            pathEffect = DashPathEffect(floatArrayOf(8f * density, 6f * density), 0f)
        }
        val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (dark) Color.parseColor("#94A3B8") else Color.parseColor("#334155")
            textSize = 11f * density
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }

        // Subtle forward corridor lines
        canvas.drawLine(center.x, vis.top.toFloat(), center.x, vis.bottom.toFloat(), gridPaint)
        canvas.drawLine(vis.left.toFloat(), center.y, vis.right.toFloat(), center.y, gridPaint)

        val ringFractions = listOf(0.25, 0.5, 1.0)
        for (frac in ringFractions) {
            val r = (maxRadiusPx * frac).toFloat()
            canvas.drawCircle(center.x, center.y, r, ringPaint)
            val miText = String.format(java.util.Locale.US, "%.1f mi", rangeScaleMiles * frac)
            canvas.drawText(miText, center.x + 6f * density, center.y - r + 13f * density, labelPaint)
        }

        // 3. Projected Spatial Threats (Police, Cameras, Patrol Aircraft)
        val threatFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val threatStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 2f * density
        }
        for (threat in state.activeThreats) {
            if (threat.kind == ThreatKind.RADAR || threat.kind == ThreatKind.LASER) continue
            val clampedDist = threat.distanceMeters.coerceAtMost(maxRangeMeters * 0.96)
            val pt = CarRadarProjection.projectRelativeThreat(
                driverCenter = center,
                pixelsPerMeter = pxPerMeter,
                distanceMeters = clampedDist,
                relativeBearingDeg = threat.relativeBearingDeg,
            )
            threatFill.color = when (threat.severity) {
                ThreatSeverity.CRITICAL -> Color.parseColor("#EF4444")
                ThreatSeverity.HIGH -> Color.parseColor("#F97316")
                ThreatSeverity.MEDIUM -> Color.parseColor("#FACC15")
                ThreatSeverity.ADVISORY -> Color.parseColor("#38BDF8")
            }
            val r = 9f * density
            canvas.drawCircle(pt.x, pt.y, r, threatFill)
            canvas.drawCircle(pt.x, pt.y, r, threatStroke)
            canvas.drawText(
                threat.title.take(18),
                pt.x + r + 5f * density,
                pt.y + 4f * density,
                labelPaint,
            )
        }

        // 4. Active Uniden Radar Directional Arc around Driver Puck
        val bogey = det.activeBogeys.firstOrNull { !it.muted }
        if (bogey != null) {
            val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = if (bogey.band == RadarBand.LASER || bogey.band == RadarBand.KA) {
                    Color.argb(190, 239, 68, 68)
                } else {
                    Color.argb(180, 245, 158, 11)
                }
                style = Paint.Style.STROKE
                strokeWidth = 7f * density
            }
            val arcR = 34f * density
            val arcBox = RectF(center.x - arcR, center.y - arcR, center.x + arcR, center.y + arcR)
            when (bogey.direction) {
                RadarDirection.FRONT -> canvas.drawArc(arcBox, 225f, 90f, false, arcPaint)
                RadarDirection.REAR -> canvas.drawArc(arcBox, 45f, 90f, false, arcPaint)
                RadarDirection.SIDE -> {
                    canvas.drawArc(arcBox, 135f, 90f, false, arcPaint)
                    canvas.drawArc(arcBox, 315f, 90f, false, arcPaint)
                }
                RadarDirection.UNKNOWN -> canvas.drawCircle(center.x, center.y, arcR, arcPaint)
            }
        }

        // 5. Crisp Driver Car Puck Chevron at True Safe Center
        val arrowSize = 18f * density
        val puckPath = Path().apply {
            moveTo(center.x, center.y - arrowSize)
            lineTo(center.x + arrowSize * 0.78f, center.y + arrowSize * 0.75f)
            lineTo(center.x, center.y + arrowSize * 0.35f)
            lineTo(center.x - arrowSize * 0.78f, center.y + arrowSize * 0.75f)
            close()
        }
        val puckFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00D4FF")
            style = Paint.Style.FILL
        }
        canvas.drawPath(puckPath, threatStroke)
        canvas.drawPath(puckPath, puckFill)

        // 6. Bottom-Right Speedometer + PSL Sign + GPS Health Dot inside visibleArea
        val speedCardW = 128f * density
        val speedCardH = 74f * density
        val cardRight = vis.right - 14f * density
        val cardBottom = vis.bottom - 14f * density
        val cardRect = RectF(cardRight - speedCardW, cardBottom - speedCardH, cardRight, cardBottom)
        val cardBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (dark) Color.argb(225, 15, 23, 42) else Color.argb(230, 255, 255, 255)
            style = Paint.Style.FILL
        }
        val cardBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#1E2D45")
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * density
        }
        canvas.drawRoundRect(cardRect, 12f * density, 12f * density, cardBg)
        canvas.drawRoundRect(cardRect, 12f * density, 12f * density, cardBorder)

        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = when (state.health) {
                GpsHealthState.RACEBOX_LOCK -> Color.parseColor("#00D4FF")
                GpsHealthState.SYSTEM_LOCK -> Color.parseColor("#22C55E")
                GpsHealthState.VISUAL_DR -> Color.parseColor("#A78BFA")
                GpsHealthState.ACQUIRING -> Color.parseColor("#F59E0B")
                GpsHealthState.NO_FIX -> Color.parseColor("#EF4444")
            }
        }
        canvas.drawCircle(cardRect.left + 12f * density, cardRect.top + 14f * density, 4.5f * density, dotPaint)

        val pslMph = state.postedSpeedLimitMps?.times(MPS_TO_MPH)?.roundToInt()
        val speeding = pslMph != null && speedMph >= pslMph + 10
        val speedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = when {
                speeding -> Color.parseColor("#EF4444")
                dark -> Color.parseColor("#F8FAFC")
                else -> Color.parseColor("#0F172A")
            }
            textSize = 32f * density
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        canvas.drawText(speedMph.toString(), cardRect.left + 14f * density, cardRect.bottom - 18f * density, speedPaint)
        canvas.drawText("MPH", cardRect.left + 16f * density, cardRect.bottom - 6f * density, labelPaint)

        if (pslMph != null) {
            val pslRect = RectF(cardRect.right - 38f * density, cardRect.top + 20f * density, cardRect.right - 10f * density, cardRect.top + 52f * density)
            val whitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
            val blackBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                style = Paint.Style.STROKE
                strokeWidth = 1.5f * density
            }
            val pslTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = 13f * density
                textAlign = Paint.Align.CENTER
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            }
            canvas.drawRoundRect(pslRect, 4f * density, 4f * density, whitePaint)
            canvas.drawRoundRect(pslRect, 4f * density, 4f * density, blackBorder)
            canvas.drawText(pslMph.toString(), pslRect.centerX(), pslRect.centerY() + 5f * density, pslTxt)
        }
    }
}
