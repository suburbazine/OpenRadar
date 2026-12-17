package com.openradar.app.ui.ar

import android.graphics.Bitmap
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.view.TextureView
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.openradar.app.ui.obsidian.Obsidian
import com.openradar.core.engine.ar.ArAircraftMarker
import com.openradar.core.engine.ar.ArCameraLens
import com.openradar.core.engine.ar.ArCameraModel
import com.openradar.core.engine.ar.ArDisplayMode
import com.openradar.core.engine.ar.ArLeadMarker
import com.openradar.core.engine.ar.LeadAssistAlert
import com.openradar.core.engine.ar.LeadAssistAlertKind
import com.openradar.core.engine.ar.LeadAssistSeverity
import com.openradar.core.engine.ar.MultiEntityTrackingSnapshot
import com.openradar.core.engine.ar.PathIntersectAlert
import com.openradar.core.engine.ar.TboxThermalState
import com.openradar.core.engine.ar.TboxVisionSnapshot
import com.openradar.core.engine.ar.ThermalThrottleTier
import com.openradar.core.engine.ar.TrackThreatLevel
import com.openradar.core.engine.ar.TrackedEntityState
import com.openradar.core.engine.ar.VisionDetectionBox
import com.openradar.core.engine.ar.ArNavTurnMarker
import com.openradar.core.engine.ar.ArRenderScene
import com.openradar.core.engine.ar.ArRoadArrow
import com.openradar.core.engine.ar.ArSceneBuilder
import com.openradar.core.engine.ar.ArScreenPoint
import com.openradar.core.engine.ar.ArThreatMarker
import com.openradar.core.engine.ar.ArViewport
import com.openradar.core.engine.ar.ArVideoDisplayToneEngine
import com.openradar.core.engine.ar.ArVideoDisplayToneParams
import com.openradar.core.engine.ar.CommaArAtlasRect
import com.openradar.core.engine.ar.CommaArConnectionStatus
import com.openradar.core.engine.ar.CommaArLinkState
import com.openradar.core.engine.ar.CommaArSettings
import com.openradar.core.engine.ar.DashcamStatusState
import com.openradar.core.engine.ar.VisualNavStatus
import com.openradar.core.engine.model.EngineState
import com.openradar.core.engine.model.MPS_TO_KPH
import com.openradar.core.engine.model.MPS_TO_MPH
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.model.ThreatSeverity
import com.openradar.core.engine.navigation.ActiveNavigationState
import com.openradar.core.engine.navigation.NavManeuverType
import com.openradar.core.engine.navigation.NavigationGuidanceEngine
import com.openradar.core.engine.settings.AlertFilterSettings
import com.openradar.core.engine.threat.AircraftTrack
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Live Comma Four AR Camera Surface + 60 FPS Tactical 3D AR Overlay.
 *
 * Uses Android `TextureView` with exact `CENTER_CROP` matrix parity against [ArCameraModel]
 * so hardware-decoded HEVC/H.264 pixels align sub-pixel with Chronos path/lanes, radar leads,
 * OpenRadar 3D navigation route carpet & MBUX turn arrows, road threats, and 3D sky ADS-B aircraft.
 * Tuned for crisp legibility on both 800x480 T-Box screens and full HD tablets.
 */
@Composable
fun CommaArCameraSurface(
    arState: CommaArLinkState,
    engineState: EngineState,
    navigationState: ActiveNavigationState,
    aircraftTracks: List<AircraftTrack>,
    arSettings: CommaArSettings,
    alertFilters: AlertFilterSettings,
    effectiveMode: ArDisplayMode,
    isFullscreen: Boolean,
    leadAssistAlert: LeadAssistAlert? = null,
    visionSnapshot: TboxVisionSnapshot = TboxVisionSnapshot(),
    multiEntityState: MultiEntityTrackingSnapshot = MultiEntityTrackingSnapshot(),
    thermalState: TboxThermalState = TboxThermalState(),
    dashcamState: DashcamStatusState = DashcamStatusState(),
    visualNavState: VisualNavStatus = VisualNavStatus(),
    secondaryHqSignOcrActive: Boolean = false,
    showLensAndRecInTopBar: Boolean = false,
    onLockDashcamClip: (() -> Unit)? = null,
    onToggleManualRecord: (() -> Unit)? = null,
    onVisionBitmapSample: ((Bitmap, Float, Float, Boolean) -> Unit)? = null,
    onVisionStrobeBitmap: ((Bitmap) -> Unit)? = null,
    onVisionSignOcrBitmap: ((Bitmap) -> Unit)? = null,
    syncedTelemetryProvider: () -> com.openradar.core.engine.ar.CommaArTelemetry?,
    onAttachSurface: (Surface?) -> Unit,
    onCycleLens: () -> Unit,
    onToggleFullscreenSplit: () -> Unit,
    onCloseToMap: () -> Unit,
    onReconnect: () -> Unit,
    topBarStartPadding: Dp = 6.dp,
    topBarTopPadding: Dp = 5.dp,
    topBarEndPadding: Dp = 6.dp,
    modifier: Modifier = Modifier,
) {
    val latestAttach by rememberUpdatedState(onAttachSurface)
    val latestVisionEnabled by rememberUpdatedState(arSettings.tboxVisionEnabled)
    val latestMultiEntityEnabled by rememberUpdatedState(arSettings.visionMultiEntityTrackingEnabled)
    val latestEmergencyLightsEnabled by rememberUpdatedState(arSettings.visionEmergencyLightsEnabled)
    val latestSignOcrEnabled by rememberUpdatedState(arSettings.visionSpeedSignOcrEnabled)
    val latestSecondaryHqSignOcr by rememberUpdatedState(secondaryHqSignOcrActive)
    val latestThermalState by rememberUpdatedState(thermalState)
    val latestVisionSampler by rememberUpdatedState(onVisionBitmapSample)
    val latestStrobeSampler by rememberUpdatedState(onVisionStrobeBitmap)
    val latestSignOcrSampler by rememberUpdatedState(onVisionSignOcrBitmap)
    val lastVisionSampleMs = remember { longArrayOf(0L) }
    val lastStrobeSampleMs = remember { longArrayOf(0L) }
    val lastSignOcrSampleMs = remember { longArrayOf(0L) }
    val lastToneSampleMs = remember { longArrayOf(0L) }
    val lastToneLogMs = remember { longArrayOf(0L) }
    val visionFrameSlot = remember { intArrayOf(0) }
    val displayToneEngine = remember { ArVideoDisplayToneEngine() }
    val toneArgbScratch = remember { IntArray(160 * 90) }
    val appliedToneParams = remember { arrayOfNulls<ArVideoDisplayToneParams>(1) }
    val lastToneCamera = remember { arrayOf("") }
    val density = LocalDensity.current.density

    var boundSurface by remember { mutableIntStateOf(0) }
    val surfaceHolder = remember { arrayOfNulls<Surface>(1) }
    val textureViewHolder = remember { arrayOfNulls<TextureView>(1) }

    val videoW = when {
        arState.videoWidth > 0 -> arState.videoWidth
        (arState.telemetry?.camWidth ?: 0) > 0 -> arState.telemetry!!.camWidth
        else -> 1344
    }
    val videoH = when {
        arState.videoHeight > 0 -> arState.videoHeight
        (arState.telemetry?.camHeight ?: 0) > 0 -> arState.telemetry!!.camHeight
        else -> 760
    }
    val atlasDisplayPanel: CommaArAtlasRect? = if (arState.activeCamera == "atlas_hq") {
        val p = arState.telemetry?.atlas?.panels?.get("narrow")
        val cap = arState.capabilities.atlasLayout?.narrow
        val pw = (p?.w ?: cap?.w ?: videoW).takeIf { it > 0 } ?: videoW
        val ph = (p?.h ?: cap?.h ?: ((videoH * 1520) / 2160)).takeIf { it > 0 } ?: ((videoH * 1520) / 2160)
        CommaArAtlasRect(
            x = p?.x ?: cap?.x ?: 0,
            y = p?.y ?: cap?.y ?: 0,
            w = pw,
            h = ph,
            srcCropY = 0,
        )
    } else {
        null
    }
    val latestVideoW by rememberUpdatedState(videoW)
    val latestVideoH by rememberUpdatedState(videoH)
    val latestAtlasPanel by rememberUpdatedState(atlasDisplayPanel)
    val latestActiveCamera by rememberUpdatedState(arState.activeCamera)

    // Subtle breathing animation for floating 3D turn chevron & orbiting patrol aircraft rings.
    // Keep as State<Float> and read ONLY inside Canvas draw lambda so CommaArCameraSurface
    // never recomposes at 60 FPS!
    val infiniteTransition = rememberInfiniteTransition(label = "ar_hud_pulse")
    val pulsePhaseState = infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "ar_pulse",
    )
    // Smooth near-to-far traveling glow wave along 3D road arrows inside the planner corridor
    val arrowWavePhaseState = infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1400, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "ar_arrow_wave",
    )

    DisposableEffect(Unit) {
        onDispose {
            latestAttach(null)
            surfaceHolder[0]?.release()
            surfaceHolder[0] = null
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .background(Color(0xFF04070D)),
    ) {
        val viewportWidthPx = (maxWidth.value * density).coerceAtLeast(1f)
        val viewportHeightPx = (maxHeight.value * density).coerceAtLeast(1f)
        val compactChrome = maxWidth < 460.dp || maxHeight < 360.dp

        // 1. Hardware MediaCodec Video Layer (TextureView with exact CENTER_CROP transform)
        AndroidView(
            factory = { ctx ->
                TextureView(ctx).apply {
                    isOpaque = true
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                            applyPanelCenterCropTransform(
                                tv = this@apply,
                                viewWidth = width,
                                viewHeight = height,
                                videoWidth = latestVideoW,
                                videoHeight = latestVideoH,
                                panelRect = latestAtlasPanel,
                            )
                            val s = Surface(st)
                            surfaceHolder[0]?.release()
                            surfaceHolder[0] = s
                            boundSurface++
                            latestAttach(s)
                        }

                        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                            applyPanelCenterCropTransform(
                                tv = this@apply,
                                viewWidth = width,
                                viewHeight = height,
                                videoWidth = latestVideoW,
                                videoHeight = latestVideoH,
                                panelRect = latestAtlasPanel,
                            )
                        }

                        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                            latestAttach(null)
                            surfaceHolder[0]?.release()
                            surfaceHolder[0] = null
                            return true
                        }

                        override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                            val now = SystemClock.elapsedRealtime()
                            val curVideoW = latestVideoW
                            val curVideoH = latestVideoH
                            val curAtlasPanel = latestAtlasPanel
                            val curCam = latestActiveCamera
                            if (lastToneCamera[0] != curCam) {
                                lastToneCamera[0] = curCam
                                displayToneEngine.reset()
                                appliedToneParams[0] = null
                                lastToneSampleMs[0] = 0L
                            }

                            // Dedicated ~10 FPS uniform 160x90 strobe feed + ~4 Hz adaptive GPU display tone probe
                            // share a single tiny 160x90 readback whenever both are due on the same tick.
                            val strobeSampler = latestStrobeSampler
                            val needStrobe = latestVisionEnabled &&
                                strobeSampler != null &&
                                latestEmergencyLightsEnabled &&
                                (now - lastStrobeSampleMs[0]) >= 100L
                            val needTone = (now - lastToneSampleMs[0]) >= 250L
                            if (needStrobe || needTone) {
                                val smallBmp = captureSurfaceBitmap(this@apply, 160, 90, curVideoH, curAtlasPanel)
                                if (smallBmp != null) {
                                    if (needTone) {
                                        lastToneSampleMs[0] = now
                                        val sw = smallBmp.width
                                        val sh = smallBmp.height
                                        if (sw > 0 && sh > 0 && sw * sh <= toneArgbScratch.size) {
                                            smallBmp.getPixels(toneArgbScratch, 0, sw, 0, 0, sw, sh)
                                            val tone = displayToneEngine.updateFromArgb(toneArgbScratch, sw, sh)
                                            if (tone.differsMateriallyFrom(appliedToneParams[0])) {
                                                appliedToneParams[0] = tone
                                                val cf = ColorMatrixColorFilter(ColorMatrix(tone.toColorMatrixArray()))
                                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                                    this@apply.setRenderEffect(RenderEffect.createColorFilterEffect(cf))
                                                } else {
                                                    val filterPaint = Paint().apply { colorFilter = cf }
                                                    this@apply.setLayerPaint(filterPaint)
                                                    this@apply.invalidate()
                                                }
                                            }
                                            if (lastToneLogMs[0] == 0L || (now - lastToneLogMs[0]) >= 15_000L) {
                                                lastToneLogMs[0] = now
                                                Log.i(
                                                    "ArDisplayTone",
                                                    "cam=$curCam in=(p5=${tone.inP5},p50=${tone.inP50},p95=${tone.inP95}) " +
                                                        "b=${"%.1f".format(tone.blackCut)} g=${"%.2f".format(tone.gain)} " +
                                                        "sat=${"%.2f".format(tone.saturation)} day=${"%.2f".format(tone.dayFactor)}",
                                                )
                                            }
                                        }
                                    }
                                    if (needStrobe) {
                                        lastStrobeSampleMs[0] = now
                                        strobeSampler?.invoke(smallBmp)
                                    }
                                    if (!smallBmp.isRecycled) smallBmp.recycle()
                                }
                            }

                            if (!latestVisionEnabled) return
                            val thermal = latestThermalState
                            val sampler = latestVisionSampler
                            if (sampler != null && now - lastVisionSampleMs[0] >= thermal.targetVisionIntervalMs) {
                                lastVisionSampleMs[0] = now
                                val useHorizonZoom = latestMultiEntityEnabled && ((visionFrameSlot[0] and 1) == 1)
                                visionFrameSlot[0]++
                                val bmp = if (useHorizonZoom) {
                                    val zw = this@apply.width.coerceIn(320, 640)
                                    val zh = this@apply.height.coerceIn(240, 384)
                                    captureSurfaceBitmap(this@apply, zw, zh, curVideoH, curAtlasPanel)
                                } else {
                                    captureSurfaceBitmap(this@apply, 320, 320, curVideoH, curAtlasPanel)
                                }
                                if (bmp != null) {
                                    // When atlas_hq panel is cropped directly from the full panel rect,
                                    // pass (0, 0) so MultiEntityTracker maps normalized coords 1:1 to panel pixels.
                                    val vpW = if (curAtlasPanel != null) 0f else this@apply.width.toFloat()
                                    val vpH = if (curAtlasPanel != null) 0f else this@apply.height.toFloat()
                                    sampler(bmp, vpW, vpH, useHorizonZoom)
                                    if (!bmp.isRecycled) bmp.recycle()
                                }
                            }
                            val ocrSampler = latestSignOcrSampler
                            val ocrProbeIntervalMs = if (thermal.tier == ThermalThrottleTier.THROTTLED) 300L else 180L
                            if (ocrSampler != null &&
                                latestSignOcrEnabled &&
                                !latestSecondaryHqSignOcr &&
                                thermal.signOcrAllowed &&
                                now - lastSignOcrSampleMs[0] >= ocrProbeIntervalMs
                            ) {
                                lastSignOcrSampleMs[0] = now
                                // Capture at native stream resolution (1344x760) instead of downscaled 800x480 screen size
                                // so distant highway speed-limit signs retain ~2.8x more pixels for night OCR.
                                val srcW = curAtlasPanel?.w ?: curVideoW
                                val srcH = curAtlasPanel?.h ?: curVideoH
                                val w = srcW.coerceIn(640, 1344)
                                val h = srcH.coerceIn(360, 760)
                                val hiBmp = captureSurfaceBitmap(this@apply, w, h, curVideoH, curAtlasPanel)
                                if (hiBmp != null) {
                                    ocrSampler(hiBmp)
                                    if (!hiBmp.isRecycled) hiBmp.recycle()
                                }
                            }
                        }
                    }
                    textureViewHolder[0] = this
                }
            },
            update = { tv ->
                if (tv.width > 0 && tv.height > 0) {
                    applyPanelCenterCropTransform(
                        tv = tv,
                        viewWidth = tv.width,
                        viewHeight = tv.height,
                        videoWidth = videoW,
                        videoHeight = videoH,
                        panelRect = atlasDisplayPanel,
                    )
                }
            },
            modifier = Modifier.fillMaxSize(),
        )

        val isStreamingVideo = arState.status == CommaArConnectionStatus.STREAMING &&
            (arState.telemetry?.started != false)

        // 2. Clean Dark Cockpit Standby / Discovering Backdrop when C4 is parked or offline
        if (!isStreamingVideo) {
            ArStandbyBackdrop(
                arState = arState,
                compact = compactChrome,
                onReconnect = onReconnect,
                modifier = Modifier.fillMaxSize(),
            )
        }

        // 3. Calibrated 3D AR Tactical Overlay Canvas
        val activeTelemetry = syncedTelemetryProvider() ?: arState.telemetry
        val viewport = ArViewport(viewportWidthPx, viewportHeightPx)
        val cameraModel = remember(
            arState.activeCamera,
            activeTelemetry?.cam,
            activeTelemetry?.camWidth,
            activeTelemetry?.camHeight,
            activeTelemetry?.focalPx,
            activeTelemetry?.calibTransform,
            activeTelemetry?.streamCalibs,
            activeTelemetry?.atlas,
            activeTelemetry?.rpyCalib,
            activeTelemetry?.wideFromDeviceEuler,
            videoW,
            videoH,
        ) {
            if (activeTelemetry != null) {
                ArCameraModel.fromStream(activeTelemetry, arState.activeCamera)
            } else {
                ArCameraModel(camWidth = videoW, camHeight = videoH, focalPx = 425.25)
            }
        }

        val egoPose = engineState.pose
        val scene: ArRenderScene = remember(
            cameraModel,
            viewportWidthPx,
            viewportHeightPx,
            activeTelemetry,
            egoPose?.position,
            egoPose?.bearingDeg,
            egoPose?.altitudeM,
            navigationState,
            engineState.activeThreats,
            aircraftTracks,
            arSettings,
            alertFilters,
        ) {
            runCatching {
                ArSceneBuilder.build(
                    camera = cameraModel,
                    viewport = viewport,
                    telemetry = activeTelemetry,
                    egoPos = egoPose?.position,
                    egoBearingDeg = egoPose?.bearingDeg,
                    egoAltM = egoPose?.altitudeM,
                    navState = navigationState,
                    threats = engineState.activeThreats,
                    aircraft = aircraftTracks,
                    settings = arSettings,
                    alertFilters = alertFilters,
                )
            }.getOrElse { err ->
                android.util.Log.e("CommaArSurface", "AR scene projection fallback: ${err.message}", err)
                ArRenderScene(viewport = viewport, horizonY = viewport.heightPx * 0.5f)
            }
        }

        val textPaint = remember {
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }
        }
        val bgPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG) }
        val borderPaint = remember {
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
            }
        }

        val unitMetric = engineState.unitMetric
        val engaged = activeTelemetry?.engaged == true
        val latActive = activeTelemetry?.latActive == true
        val leftBlinker = activeTelemetry?.leftBlinker == true
        val rightBlinker = activeTelemetry?.rightBlinker == true

        Canvas(modifier = Modifier.fillMaxSize()) {
            if (size.width < 8f || size.height < 8f) return@Canvas
            val pulsePhase = pulsePhaseState.value
            val arrowWavePhase = arrowWavePhaseState.value
            val scaleFactor = (size.width / 600f).safeCoerceIn(0.68f, 1.35f)

            // Subtle top-bar vignette strictly behind the status pill row so the sky stays bright & clear
            drawRect(
                brush = Brush.verticalGradient(
                    colors = listOf(Color(0x4D030711), Color.Transparent),
                    startY = 0f,
                    endY = size.height * 0.12f,
                ),
            )

            // Layer 1: GPS-only Navigation Carpet fallback (when C4 planner is unavailable)
            if (!scene.navCarpetLockedToPlanner &&
                scene.navCarpetLeft.size >= 2 &&
                scene.navCarpetLeft.size == scene.navCarpetRight.size
            ) {
                drawRibbonPolygon(
                    left = scene.navCarpetLeft,
                    right = scene.navCarpetRight,
                    topColor = Color(0x3800D4FF),
                    bottomColor = Color(0x660EA5E9),
                    edgeColor = Color(0xCC38BDF8),
                    strokePx = 2.2f * scaleFactor,
                )
            }

            // Layer 2: Road Edges & Lane Lines (proportional confidence alpha so low-certainty parking-lot edges fade cleanly)
            for (edge in scene.roadEdges) {
                val edgeAlpha = (((edge.confidence - 0.18f) / 0.82f) * 0.85f).coerceIn(0.08f, 0.82f)
                drawArPolyline(
                    points = edge.points,
                    color = Color(0xFFF59E0B).copy(alpha = edgeAlpha),
                    strokePx = 2.2f * scaleFactor,
                )
            }
            for (lane in scene.laneLines) {
                val laneAlpha = (((lane.confidence - 0.10f) / 0.90f) * 0.92f).coerceIn(0.10f, 0.92f)
                drawArPolyline(
                    points = lane.points,
                    color = Color(0xFFF8FAFC).copy(alpha = laneAlpha),
                    strokePx = 2.8f * scaleFactor,
                )
            }

            // Layer 3: Chronos C4 3D Driving Path Ribbon (outer planner corridor)
            if (scene.pathLeftEdge.size >= 2 && scene.pathLeftEdge.size == scene.pathRightEdge.size) {
                val parkedSubtle = !engaged && (activeTelemetry?.vEgoMps ?: 0.0) < 0.8
                val (topCol, botCol, edgeCol) = when {
                    engaged && latActive -> Triple(
                        Color(0x2834D399),
                        Color(0x7A10B981),
                        Color(0xE634D399),
                    )
                    engaged -> Triple(
                        Color(0x2238BDF8),
                        Color(0x660EA5E9),
                        Color(0xCC38BDF8),
                    )
                    parkedSubtle -> Triple(
                        Color(0x0EF59E0B),
                        Color(0x28F59E0B),
                        Color(0x66FB923C),
                    )
                    else -> Triple(
                        Color(0x18F59E0B),
                        Color(0x4AF59E0B),
                        Color(0xAAFB923C),
                    )
                }
                drawRibbonPolygon(
                    left = scene.pathLeftEdge,
                    right = scene.pathRightEdge,
                    topColor = topCol,
                    bottomColor = botCol,
                    edgeColor = edgeCol,
                    strokePx = 2.6f * scaleFactor,
                )

                // Directional blinker highlight along active turning edge
                if (leftBlinker) {
                    drawArPolyline(
                        points = scene.pathLeftEdge,
                        color = Color(0xFFFACC15).copy(alpha = 0.45f + 0.50f * pulsePhase),
                        strokePx = 4.5f * scaleFactor,
                    )
                }
                if (rightBlinker) {
                    drawArPolyline(
                        points = scene.pathRightEdge,
                        color = Color(0xFFFACC15).copy(alpha = 0.45f + 0.50f * pulsePhase),
                        strokePx = 4.5f * scaleFactor,
                    )
                }
            }

            // Layer 3b: Planner-Locked Navigation AR Path (nested cleanly INSIDE C4 planner, peeling out on divergence!)
            if (scene.navCarpetLockedToPlanner &&
                scene.navCarpetLeft.size >= 2 &&
                scene.navCarpetLeft.size == scene.navCarpetRight.size
            ) {
                val divIdx = scene.navDivergeIndex
                if (!scene.navCarpetDiverged || divIdx < 0 || divIdx >= scene.navCarpetLeft.size) {
                    // 100% locked inside C4 planner line: sleek inner guidance channel
                    drawRibbonPolygon(
                        left = scene.navCarpetLeft,
                        right = scene.navCarpetRight,
                        topColor = Color(0x2600D4FF),
                        bottomColor = Color(0x520EA5E9),
                        edgeColor = Color(0xB838BDF8),
                        strokePx = 1.6f * scaleFactor,
                    )
                } else {
                    // Near locked core nested inside C4 planner
                    val lockedEnd = (divIdx + 1).coerceAtMost(scene.navCarpetLeft.size)
                    if (lockedEnd >= 2) {
                        drawRibbonPolygon(
                            left = scene.navCarpetLeft.subList(0, lockedEnd),
                            right = scene.navCarpetRight.subList(0, lockedEnd),
                            topColor = Color(0x2600D4FF),
                            bottomColor = Color(0x520EA5E9),
                            edgeColor = Color(0xB838BDF8),
                            strokePx = 1.6f * scaleFactor,
                        )
                    }
                    // Diverging exit/turn branch peeling smoothly out of the C4 planner ribbon
                    val branchStart = (divIdx - 1).coerceAtLeast(0)
                    if (scene.navCarpetLeft.size - branchStart >= 2) {
                        drawRibbonPolygon(
                            left = scene.navCarpetLeft.subList(branchStart, scene.navCarpetLeft.size),
                            right = scene.navCarpetRight.subList(branchStart, scene.navCarpetRight.size),
                            topColor = Color(0x4C00F0FF),
                            bottomColor = Color(0x880284C7),
                            edgeColor = Color(0xF038BDF8),
                            strokePx = 2.6f * scaleFactor,
                        )
                    }
                }
            }

            // Layer 3c: 3D Road-Surface Perspective Chevrons & Turn Arrows Painted Inside the Planner Line
            if (scene.navRoadArrows.isNotEmpty()) {
                val totalArrows = scene.navRoadArrows.size.coerceAtLeast(1)
                for (arrow in scene.navRoadArrows) {
                    drawNavRoadArrow(
                        arrow = arrow,
                        totalArrows = totalArrows,
                        wavePhase = arrowWavePhase,
                        scaleFactor = scaleFactor,
                    )
                }
            }

            // Layer 4: Lead Vehicle Tactical Brackets
            val closestLeadIdx = scene.leads.indices.minByOrNull { scene.leads[it].dRel }
            for ((idx, lead) in scene.leads.withIndex()) {
                drawLeadBracket(
                    lead = lead,
                    activeAssistAlert = if (idx == closestLeadIdx) leadAssistAlert else null,
                    pulse = pulsePhase,
                    scaleFactor = scaleFactor,
                    unitMetric = unitMetric,
                    textPaint = textPaint,
                    bgPaint = bgPaint,
                    borderPaint = borderPaint,
                )
            }

            // Layer 4b: All-Vehicle 3D Trajectory Path Plotting & Tactical Entity Brackets
            if (arSettings.tboxVisionEnabled &&
                arSettings.visionMultiEntityTrackingEnabled &&
                multiEntityState.entities.isNotEmpty()
            ) {
                val plotAllowed = arSettings.visionEntityPathPlotEnabled && thermalState.pathPlotAllowed
                for (ent in multiEntityState.entities) {
                    if (!ent.confirmed && ent.conf < 0.44f) continue
                    // Skip entity box whenever THIS entity overlaps any drawn primary Comma lead bracket
                    // (by radarLeadIndex, 3D proximity, OR 2D screen-space overlap), while still rendering
                    // brackets & paths for all adjacent-lane and farther 32-track vehicles!
                    val isDrawnPrimaryLead = arSettings.showLeadBrackets && scene.leads.isNotEmpty() && (
                        ent.radarLeadIndex in 0..1 ||
                            scene.leads.any { ld ->
                                val close3d = kotlin.math.abs(ld.dRel - ent.xFwdM) <= kotlin.math.max(6.0, ld.dRel * 0.28) &&
                                    kotlin.math.abs((-ld.yRel) - ent.yRightM) <= 1.65
                                if (close3d) return@any true
                                // Also check exact 2D screen overlap against the drawn lead bracket rectangle
                                if (ent.x2 > ent.x1 + 0.01f && ent.y2 > ent.y1 + 0.01f) {
                                    val lw = ld.widthPx.safeCoerceIn(28f * scaleFactor, (size.width * 0.55f).coerceAtLeast(28f * scaleFactor))
                                    val lh = (lw * 0.56f).safeCoerceIn(20f * scaleFactor, (size.height * 0.42f).coerceAtLeast(20f * scaleFactor))
                                    val lLeft = ld.x - lw * 0.5f
                                    val lRight = ld.x + lw * 0.5f
                                    val lBottom = ld.y
                                    val lTop = lBottom - lh
                                    val eLeft = ent.x1 * size.width
                                    val eRight = ent.x2 * size.width
                                    val eTop = ent.y1 * size.height
                                    val eBottom = ent.y2 * size.height
                                    val ix = (minOf(lRight, eRight) - maxOf(lLeft, eLeft)).coerceAtLeast(0f)
                                    val iy = (minOf(lBottom, eBottom) - maxOf(lTop, eTop)).coerceAtLeast(0f)
                                    val inter = ix * iy
                                    val minArea = minOf(lw * lh, (eRight - eLeft) * (eBottom - eTop)).coerceAtLeast(1f)
                                    (inter / minArea) >= 0.28f || (ld.x in eLeft..eRight && ld.y in eTop..(eBottom + lh * 0.35f))
                                } else {
                                    false
                                }
                            }
                        )
                    drawTrackedEntityPathAndTag(
                        entity = ent,
                        camera = cameraModel,
                        viewport = viewport,
                        plotPath = plotAllowed && ent.confirmed,
                        skipBoxIfRadarLead = isDrawnPrimaryLead,
                        pulse = pulsePhase,
                        scaleFactor = scaleFactor,
                        unitMetric = unitMetric,
                        textPaint = textPaint,
                        bgPaint = bgPaint,
                        borderPaint = borderPaint,
                    )
                }
            }

            // Layer 5: OpenRadar 3D Geo-Anchored Road Threats (police, speed cams, ALPR, hazards)
            for (threat in scene.roadThreats) {
                drawRoadThreatPin(
                    marker = threat,
                    scaleFactor = scaleFactor,
                    unitMetric = unitMetric,
                    pulse = pulsePhase,
                    textPaint = textPaint,
                    bgPaint = bgPaint,
                    borderPaint = borderPaint,
                )
            }

            // Layer 5b: Tbox NPU Vision Bounding Boxes (traffic lights, stop signs, emergency strobes, work zones, hazards)
            if (arSettings.tboxVisionEnabled && visionSnapshot.boxes.isNotEmpty()) {
                for (box in visionSnapshot.boxes) {
                    drawVisionDetectionBox(
                        box = box,
                        pulse = pulsePhase,
                        scaleFactor = scaleFactor,
                        textPaint = textPaint,
                        bgPaint = bgPaint,
                        borderPaint = borderPaint,
                    )
                }
            }

            // Layer 6: Mercedes MBUX Floating 3D Navigation Turn Arrow
            scene.navTurnArrow?.let { turn ->
                drawNavTurnMarker(
                    turn = turn,
                    scaleFactor = scaleFactor,
                    unitMetric = unitMetric,
                    pulse = pulsePhase,
                    textPaint = textPaint,
                    bgPaint = bgPaint,
                    borderPaint = borderPaint,
                )
            }

            // Layer 7: 3D Sky ADS-B Patrol Aircraft & Top-Edge Compass Indicators
            val topSafeY = if (arSettings.showCommaStatusPills) {
                (topBarTopPadding.value + 30f) * density
            } else {
                (topBarTopPadding.value + 8f) * density
            }
            for (ac in scene.skyAircraft) {
                drawSkyAircraftMarker(
                    marker = ac,
                    scaleFactor = scaleFactor,
                    topSafeY = topSafeY,
                    unitMetric = unitMetric,
                    pulse = pulsePhase,
                    textPaint = textPaint,
                    bgPaint = bgPaint,
                    borderPaint = borderPaint,
                )
            }
        }

        // 4. Ultra-Slim 800x480-Friendly Top Comma Status & Quick Controls Pill
        if (arSettings.showCommaStatusPills) {
            CommaArTopBar(
                arState = arState,
                configuredLens = arSettings.cameraLens,
                effectiveMode = effectiveMode,
                isFullscreen = isFullscreen,
                compact = compactChrome,
                trackedCount = multiEntityState.confirmedCount,
                thermalState = thermalState,
                dashcamState = dashcamState,
                visualNavState = visualNavState,
                showLensAndRecInTopBar = showLensAndRecInTopBar,
                onLockDashcamClip = onLockDashcamClip,
                onToggleManualRecord = onToggleManualRecord,
                onCycleLens = onCycleLens,
                onToggleFullscreenSplit = onToggleFullscreenSplit,
                onCloseToMap = onCloseToMap,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .padding(start = topBarStartPadding, top = topBarTopPadding, end = topBarEndPadding),
            )
        }

        // 5. Path-Intersect Driver Intelligence Tactical Banner (cut-in / cross-traffic / lane-drift / pedestrian)
        val pathAlert = multiEntityState.activeAlert
        if (pathAlert != null && arSettings.visionPathIntersectAlertsEnabled && leadAssistAlert?.severity != LeadAssistSeverity.CRITICAL) {
            PathIntersectAlertPill(
                alert = pathAlert,
                unitMetric = unitMetric,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = topBarTopPadding + if (compactChrome) 28.dp else 34.dp),
            )
        }
    }
}

private fun applyPanelCenterCropTransform(
    tv: TextureView,
    viewWidth: Int,
    viewHeight: Int,
    videoWidth: Int,
    videoHeight: Int,
    panelRect: CommaArAtlasRect? = null,
) {
    if (viewWidth <= 0 || viewHeight <= 0 || videoWidth <= 0 || videoHeight <= 0) return
    val vw = viewWidth.toFloat()
    val vh = viewHeight.toFloat()
    val cw = videoWidth.toFloat()
    val ch = videoHeight.toFloat()
    val matrix = if (panelRect != null && panelRect.w > 0 && panelRect.h > 0) {
        val px = panelRect.x.toFloat().coerceAtLeast(0f)
        val py = panelRect.y.toFloat().coerceAtLeast(0f)
        val pw = panelRect.w.toFloat().coerceIn(1f, cw)
        val ph = panelRect.h.toFloat().coerceIn(1f, ch)
        val cropScale = max(vw / pw, vh / ph)
        val offsetX = (vw - pw * cropScale) * 0.5f
        val offsetY = (vh - ph * cropScale) * 0.5f
        val sx = (cw * cropScale) / vw
        val sy = (ch * cropScale) / vh
        val tx = offsetX - px * cropScale
        val ty = offsetY - py * cropScale
        Matrix().apply {
            setScale(sx, sy)
            postTranslate(tx, ty)
        }
    } else {
        val cropScale = max(vw / cw, vh / ch)
        val sx = (cw * cropScale) / vw
        val sy = (ch * cropScale) / vh
        Matrix().apply {
            setScale(sx, sy, vw * 0.5f, vh * 0.5f)
        }
    }
    tv.setTransform(matrix)
}

/**
 * Captures a bitmap from `TextureView` while stripping the bottom `wide` panel whenever
 * 4K `atlas_hq` (`2688×2160`) is rendered directly, since `TextureView.getBitmap()` returns the
 * raw untransformed `SurfaceTexture` rather than the GPU `setTransform` panel crop.
 */
private fun captureSurfaceBitmap(
    tv: TextureView,
    targetW: Int,
    targetH: Int,
    videoHeight: Int,
    panelRect: CommaArAtlasRect?,
): Bitmap? {
    if (panelRect == null || panelRect.h <= 0 || videoHeight <= 0 || panelRect.h >= videoHeight) {
        return runCatching { tv.getBitmap(targetW, targetH) }.getOrNull()
    }
    val panelHFrac = (panelRect.h.toFloat() / videoHeight.toFloat()).coerceIn(0.35f, 1.0f)
    val fullH = (targetH / panelHFrac).roundToInt().coerceAtLeast(targetH)
    val raw = runCatching { tv.getBitmap(targetW, fullH) }.getOrNull() ?: return null
    val cropY = ((panelRect.y.toFloat() / videoHeight.toFloat()) * raw.height).roundToInt()
        .coerceIn(0, (raw.height - 1).coerceAtLeast(0))
    val cropH = targetH.coerceIn(1, (raw.height - cropY).coerceAtLeast(1))
    val cropped = runCatching { Bitmap.createBitmap(raw, 0, cropY, raw.width, cropH) }.getOrNull()
    if (cropped !== raw && !raw.isRecycled) {
        raw.recycle()
    }
    return cropped
}

private fun DrawScope.drawRibbonPolygon(
    left: List<ArScreenPoint>,
    right: List<ArScreenPoint>,
    topColor: Color,
    bottomColor: Color,
    edgeColor: Color,
    strokePx: Float,
) {
    val count = minOf(left.size, right.size)
    if (count < 2) return

    var minY = Float.POSITIVE_INFINITY
    var maxY = Float.NEGATIVE_INFINITY
    val fillPath = Path()
    fillPath.moveTo(left[0].x, left[0].y)
    for (i in 0 until count) {
        val pt = left[i]
        if (i > 0) fillPath.lineTo(pt.x, pt.y)
        if (pt.y < minY) minY = pt.y
        if (pt.y > maxY) maxY = pt.y
    }
    for (i in (count - 1) downTo 0) {
        val pt = right[i]
        fillPath.lineTo(pt.x, pt.y)
        if (pt.y < minY) minY = pt.y
        if (pt.y > maxY) maxY = pt.y
    }
    fillPath.close()

    val maxAllowedStart = (size.height - 1f).coerceAtLeast(0f)
    val safeMinY = minY.safeCoerceIn(0f, maxAllowedStart)
    val safeMaxY = maxY.safeCoerceIn(safeMinY + 1f, maxOf(size.height, safeMinY + 1f))
    drawPath(
        path = fillPath,
        brush = Brush.verticalGradient(
            colors = listOf(topColor, bottomColor),
            startY = safeMinY,
            endY = safeMaxY,
        ),
    )

    drawArPolyline(left, edgeColor, strokePx)
    drawArPolyline(right, edgeColor, strokePx)
}

private fun DrawScope.drawArPolyline(
    points: List<ArScreenPoint>,
    color: Color,
    strokePx: Float,
) {
    if (points.size < 2) return
    val p = Path()
    p.moveTo(points[0].x, points[0].y)
    for (i in 1 until points.size) {
        p.lineTo(points[i].x, points[i].y)
    }
    drawPath(
        path = p,
        color = color,
        style = Stroke(width = strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round),
    )
}

private fun DrawScope.drawVisionDetectionBox(
    box: VisionDetectionBox,
    pulse: Float,
    scaleFactor: Float,
    textPaint: Paint,
    bgPaint: Paint,
    borderPaint: Paint,
) {
    val left = (box.x1 * size.width).coerceIn(2f, size.width - 4f)
    val top = (box.y1 * size.height).coerceIn(2f, size.height - 4f)
    val right = (box.x2 * size.width).coerceIn(left + 8f, size.width - 2f)
    val bottom = (box.y2 * size.height).coerceIn(top + 8f, size.height - 2f)

    val (accent, label) = when (box.cls) {
        "traffic_light" -> when (box.sub) {
            "RED" -> Color(0xFFEF4444) to "RED"
            "YELLOW" -> Color(0xFFFACC15) to "YELLOW"
            "GREEN" -> Color(0xFF22C55E) to "GREEN"
            else -> Color(0xFF94A3B8) to "SIGNAL"
        }
        "stop_sign" -> Color(0xFFEF4444) to "STOP"
        "emergency" -> (if (pulse > 0.5f) Color(0xFF3B82F6) else Color(0xFFEF4444)) to "EMERGENCY"
        "work_zone" -> Color(0xFFF97316) to "WORK ZONE"
        "hazard" -> Color(0xFFF97316) to box.sub.ifBlank { "HAZARD" }
        else -> Color(0xFF38BDF8) to box.cls.uppercase()
    }

    drawRect(
        color = accent.copy(alpha = 0.85f),
        topLeft = Offset(left, top),
        size = androidx.compose.ui.geometry.Size(right - left, bottom - top),
        style = Stroke(width = 2.2f * scaleFactor),
    )
    drawTagPill(
        centerX = ((left + right) * 0.5f).safeCoerceIn(42f * scaleFactor, size.width - 42f * scaleFactor),
        bottomY = (top - 4f * scaleFactor).coerceAtLeast(22f * scaleFactor),
        text = label,
        accent = accent,
        textSizePx = 10f * scaleFactor * (density / 1.5f).coerceIn(0.85f, 1.4f),
        textPaint = textPaint,
        bgPaint = bgPaint,
        borderPaint = borderPaint,
    )
}

private fun DrawScope.drawLeadBracket(
    lead: ArLeadMarker,
    activeAssistAlert: LeadAssistAlert?,
    pulse: Float,
    scaleFactor: Float,
    unitMetric: Boolean,
    textPaint: Paint,
    bgPaint: Paint,
    borderPaint: Paint,
) {
    val cx = lead.x
    val bottomY = lead.y
    if (cx < -100f || cx > size.width + 100f || bottomY < -40f || bottomY > size.height + 100f) return

    val w = lead.widthPx.safeCoerceIn(28f * scaleFactor, (size.width * 0.55f).coerceAtLeast(28f * scaleFactor))
    val h = (w * 0.56f).safeCoerceIn(20f * scaleFactor, (size.height * 0.42f).coerceAtLeast(20f * scaleFactor))
    val topY = bottomY - h
    val leftX = cx - w * 0.5f
    val rightX = cx + w * 0.5f
    val corner = (w * 0.22f).safeCoerceIn(8f * scaleFactor, 22f * scaleFactor)

    val closingFast = lead.vRel < -2.5
    val isAlertCrit = activeAssistAlert?.severity == LeadAssistSeverity.CRITICAL
    val isAlertCaut = activeAssistAlert?.severity == LeadAssistSeverity.CAUTION
    val accent = when {
        isAlertCrit -> Color(0xFFEF4444).copy(alpha = 0.72f + 0.28f * pulse)
        isAlertCaut -> Color(0xFFF97316).copy(alpha = 0.78f + 0.22f * pulse)
        closingFast && lead.dRel < 35.0 -> Color(0xFFEF4444)
        closingFast -> Color(0xFFF97316)
        lead.radar -> Color(0xFF38BDF8)
        else -> Color(0xFFFACC15)
    }
    val strokeW = (when {
        isAlertCrit -> 4.6f
        isAlertCaut -> 3.8f
        closingFast -> 3.4f
        else -> 2.6f
    }) * scaleFactor

    // 4 tactical corner brackets around lead vehicle
    val corners = listOf(
        // Top-left
        Offset(leftX, topY + corner) to Offset(leftX, topY),
        Offset(leftX, topY) to Offset(leftX + corner, topY),
        // Top-right
        Offset(rightX - corner, topY) to Offset(rightX, topY),
        Offset(rightX, topY) to Offset(rightX, topY + corner),
        // Bottom-left
        Offset(leftX, bottomY - corner) to Offset(leftX, bottomY),
        Offset(leftX, bottomY) to Offset(leftX + corner, bottomY),
        // Bottom-right
        Offset(rightX - corner, bottomY) to Offset(rightX, bottomY),
        Offset(rightX, bottomY) to Offset(rightX, bottomY - corner),
    )
    for ((a, b) in corners) {
        drawLine(color = accent, start = a, end = b, strokeWidth = strokeW, cap = StrokeCap.Round)
    }

    // Distance & closing speed pill floating just above top edge
    val distLabel = if (unitMetric) {
        "${lead.dRel.roundToInt()}m"
    } else {
        "${(lead.dRel * 3.28084).roundToInt()}ft"
    }
    val relDelta = if (unitMetric) {
        (lead.vRel * MPS_TO_KPH).roundToInt()
    } else {
        (lead.vRel * MPS_TO_MPH).roundToInt()
    }
    val label = buildString {
        if (activeAssistAlert != null) {
            append(
                when (activeAssistAlert.kind) {
                    LeadAssistAlertKind.CUT_IN -> "CUT-IN · "
                    LeadAssistAlertKind.CLOSING_FAST -> if (isAlertCrit) "BRAKE · " else "CLOSING · "
                },
            )
        } else if (lead.radar) {
            append("● ")
        }
        append(distLabel)
        if (abs(relDelta) >= 3) {
            append(if (relDelta > 0) " +$relDelta" else " $relDelta")
        }
    }

    drawTagPill(
        centerX = cx.safeCoerceIn(48f * scaleFactor, size.width - 48f * scaleFactor),
        bottomY = (topY - 6f * scaleFactor).coerceAtLeast(28f * scaleFactor),
        text = label,
        accent = accent,
        textSizePx = 11.5f * scaleFactor * (density / 1.5f).coerceIn(0.85f, 1.5f),
        textPaint = textPaint,
        bgPaint = bgPaint,
        borderPaint = borderPaint,
    )
}

private fun DrawScope.drawNavRoadArrow(
    arrow: ArRoadArrow,
    totalArrows: Int,
    wavePhase: Float,
    scaleFactor: Float,
) {
    val poly = arrow.polygon
    if (poly.size < 3) return

    // Smooth traveling glow wave sweeping near -> far along the in-lane arrows
    val slotPos = (arrow.phaseIndex.toFloat() + 0.5f) / totalArrows.toFloat()
    val rawDiff = abs(wavePhase - slotPos)
    val wrapDiff = minOf(rawDiff, 1f - rawDiff)
    val waveBoost = (1f - (wrapDiff * 3.2f).coerceIn(0f, 1f))

    // Gentle distance fade so distant arrows taper smoothly toward the vanishing point
    val distFade = (1.0 - ((arrow.distanceMeters - 12.0) / 68.0).coerceIn(0.0, 0.45)).toFloat()

    val fillPath = Path().apply {
        moveTo(poly[0].x, poly[0].y)
        for (i in 1 until poly.size) {
            lineTo(poly[i].x, poly[i].y)
        }
        close()
    }

    val baseFillColor = when {
        arrow.isDiverged -> Color(0xFF00F0FF)
        arrow.isTurnArrow -> Color(0xFF34D399)
        else -> Color(0xFF38BDF8)
    }
    val fillAlpha = when {
        arrow.isTurnArrow || arrow.isDiverged -> ((0.44f + 0.42f * waveBoost) * distFade).coerceIn(0.22f, 0.90f)
        else -> ((0.24f + 0.36f * waveBoost) * distFade).coerceIn(0.14f, 0.68f)
    }
    drawPath(path = fillPath, color = baseFillColor.copy(alpha = fillAlpha))

    // Crisp leading-edge highlight so the road-painted arrow pops in bright daylight
    if (arrow.outline.size >= 2) {
        val edgeColor = if (arrow.isTurnArrow || arrow.isDiverged) {
            Color(0xFFE0F2FE).copy(alpha = ((0.62f + 0.36f * waveBoost) * distFade).coerceIn(0.32f, 0.98f))
        } else {
            Color(0xFFBAE6FD).copy(alpha = ((0.42f + 0.42f * waveBoost) * distFade).coerceIn(0.22f, 0.88f))
        }
        drawArPolyline(
            points = arrow.outline,
            color = edgeColor,
            strokePx = (if (arrow.isTurnArrow) 2.2f else 1.7f) * scaleFactor,
        )
    }
}

private fun DrawScope.drawNavTurnMarker(
    turn: ArNavTurnMarker,
    scaleFactor: Float,
    unitMetric: Boolean,
    pulse: Float,
    textPaint: Paint,
    bgPaint: Paint,
    borderPaint: Paint,
) {
    val distStr = NavigationGuidanceEngine.formatDisplayDistance(turn.distanceMeters, unitMetric)
    val arrowGlyph = maneuverGlyph(turn.maneuver)
    val shortRoad = turn.roadName.trim().take(18)
    val urgent = turn.distanceMeters <= 150.0
    val accent = if (urgent) Color(0xFF34D399) else Color(0xFF00D4FF)

    if (turn.offScreenDir != 0 || turn.screenPoint == null) {
        // Off-FOV side chevron cue
        val isLeft = turn.offScreenDir < 0
        val edgeX = if (isLeft) 54f * scaleFactor else size.width - 54f * scaleFactor
        val edgeY = (size.height * 0.44f)
        val label = if (isLeft) "◀ $arrowGlyph $distStr" else "$distStr $arrowGlyph ▶"
        drawTagPill(
            centerX = edgeX,
            bottomY = edgeY,
            text = label,
            accent = accent,
            textSizePx = 13f * scaleFactor * (density / 1.5f).coerceIn(0.9f, 1.5f),
            textPaint = textPaint,
            bgPaint = bgPaint,
            borderPaint = borderPaint,
        )
        return
    }

    val sp = turn.screenPoint!!
    val cx = sp.x.safeCoerceIn(70f * scaleFactor, size.width - 70f * scaleFactor)
    val anchorY = sp.y.safeCoerceIn(size.height * 0.24f, size.height * 0.86f)

    if (turn.lockedToPlanner) {
        // Seated directly INSIDE the C4 planner corridor (no drifting sky tether!)
        val barHalfW = if (turn.plannerWidthPx > 24f) {
            (turn.plannerWidthPx * 0.30f).safeCoerceIn(12f * scaleFactor, 38f * scaleFactor)
        } else {
            18f * scaleFactor
        }
        drawLine(
            color = accent.copy(alpha = 0.55f + 0.35f * pulse),
            start = Offset(cx - barHalfW, anchorY),
            end = Offset(cx + barHalfW, anchorY),
            strokeWidth = 2.8f * scaleFactor,
            cap = StrokeCap.Round,
        )
        val title = if (shortRoad.isNotBlank()) "$arrowGlyph $distStr · $shortRoad" else "$arrowGlyph $distStr"
        drawTagPill(
            centerX = cx,
            bottomY = (anchorY - 5f * scaleFactor).coerceAtLeast(36f * scaleFactor),
            text = title,
            accent = accent,
            textSizePx = 12f * scaleFactor * (density / 1.5f).coerceIn(0.85f, 1.45f),
            textPaint = textPaint,
            bgPaint = bgPaint,
            borderPaint = borderPaint,
            bgAlpha = 216,
        )
        return
    }

    val bobOffset = (pulse - 0.5f) * 8f * scaleFactor
    val floatY = (anchorY - 38f * scaleFactor + bobOffset).coerceAtLeast(52f * scaleFactor)

    // GPS-only fallback: glowing ground target ring + vertical tether
    drawCircle(
        color = accent.copy(alpha = 0.25f + 0.25f * pulse),
        radius = (14f + 4f * pulse) * scaleFactor,
        center = Offset(cx, anchorY),
    )
    drawCircle(
        color = accent,
        radius = 5f * scaleFactor,
        center = Offset(cx, anchorY),
    )
    drawLine(
        color = accent.copy(alpha = 0.75f),
        start = Offset(cx, anchorY - 5f * scaleFactor),
        end = Offset(cx, floatY + 12f * scaleFactor),
        strokeWidth = 2.4f * scaleFactor,
        cap = StrokeCap.Round,
    )

    // Floating 3D chevron badge
    val title = if (shortRoad.isNotBlank()) "$arrowGlyph $distStr · $shortRoad" else "$arrowGlyph $distStr"
    drawTagPill(
        centerX = cx,
        bottomY = floatY + 10f * scaleFactor,
        text = title,
        accent = accent,
        textSizePx = 13f * scaleFactor * (density / 1.5f).coerceIn(0.9f, 1.5f),
        textPaint = textPaint,
        bgPaint = bgPaint,
        borderPaint = borderPaint,
        bgAlpha = 228,
    )
}

private fun DrawScope.drawRoadThreatPin(
    marker: ArThreatMarker,
    scaleFactor: Float,
    unitMetric: Boolean,
    pulse: Float,
    textPaint: Paint,
    bgPaint: Paint,
    borderPaint: Paint,
) {
    val accent = when (marker.threat.severity) {
        ThreatSeverity.CRITICAL -> Color(0xFFEF4444)
        ThreatSeverity.HIGH -> Color(0xFFF97316)
        ThreatSeverity.MEDIUM -> Color(0xFFFACC15)
        ThreatSeverity.ADVISORY -> Color(0xFF38BDF8)
    }
    val cx = marker.screenPoint.x.safeCoerceIn(58f * scaleFactor, size.width - 58f * scaleFactor)
    val groundY = marker.screenPoint.y.safeCoerceIn(48f * scaleFactor, size.height - 14f * scaleFactor)
    val pinLift = (26f * marker.scale * scaleFactor).safeCoerceIn(16f, 44f)
    val pillBottom = (groundY - pinLift).coerceAtLeast(36f * scaleFactor)

    // Asphalt pin dot & vertical stem
    if (marker.threat.severity == ThreatSeverity.CRITICAL || marker.threat.severity == ThreatSeverity.HIGH) {
        drawCircle(
            color = accent.copy(alpha = 0.22f + 0.28f * pulse),
            radius = (11f * marker.scale + 4f * pulse) * scaleFactor,
            center = Offset(cx, groundY),
        )
    }
    drawCircle(color = accent, radius = 4f * scaleFactor, center = Offset(cx, groundY))
    drawLine(
        color = accent.copy(alpha = 0.8f),
        start = Offset(cx, groundY - 3f),
        end = Offset(cx, pillBottom),
        strokeWidth = 2f * scaleFactor,
    )

    val kindTag = when (marker.threat.kind) {
        ThreatKind.POLICE -> "POLICE"
        ThreatKind.CAMERA -> "CAM"
        ThreatKind.ALPR -> "ALPR"
        ThreatKind.ACCIDENT -> "CRASH"
        ThreatKind.STOPPED_VEHICLE -> "STOPPED"
        ThreatKind.ANIMAL -> "ANIMAL"
        ThreatKind.POTHOLE -> "POTHOLE"
        else -> "HAZARD"
    }
    val distStr = NavigationGuidanceEngine.formatDisplayDistance(marker.distanceMeters, unitMetric)
    drawTagPill(
        centerX = cx,
        bottomY = pillBottom,
        text = "$kindTag · $distStr",
        accent = accent,
        textSizePx = (11.5f * marker.scale.coerceIn(0.8f, 1.15f)) * scaleFactor * (density / 1.5f).coerceIn(0.85f, 1.45f),
        textPaint = textPaint,
        bgPaint = bgPaint,
        borderPaint = borderPaint,
    )
}

private fun DrawScope.drawSkyAircraftMarker(
    marker: ArAircraftMarker,
    scaleFactor: Float,
    topSafeY: Float,
    unitMetric: Boolean,
    pulse: Float,
    textPaint: Paint,
    bgPaint: Paint,
    borderPaint: Paint,
) {
    val accent = when {
        marker.isOrbiting -> Color(0xFFEF4444)
        marker.isPatrol -> Color(0xFFF59E0B)
        else -> Color(0xFF38BDF8)
    }
    val altTxt = marker.altitudeFt?.let {
        if (it >= 1000) String.format(Locale.US, "%.1fk", it / 1000.0) else "${it}ft"
    } ?: ""
    val distTxt = NavigationGuidanceEngine.formatDisplayDistance(marker.distanceMeters, unitMetric)

    if (marker.inView && marker.screenPoint != null) {
        val sp = marker.screenPoint!!
        val cx = sp.x.safeCoerceIn(54f * scaleFactor, size.width - 54f * scaleFactor)
        val cy = sp.y.safeCoerceIn(topSafeY + 20f * scaleFactor, size.height * 0.52f)

        // Pulsing aviation radar diamond in the sky
        val r = (8f + if (marker.isOrbiting) 3f * pulse else 0f) * scaleFactor
        val diamond = Path().apply {
            moveTo(cx, cy - r)
            lineTo(cx + r, cy)
            lineTo(cx, cy + r)
            lineTo(cx - r, cy)
            close()
        }
        drawPath(diamond, color = accent.copy(alpha = 0.25f))
        drawPath(diamond, color = accent, style = Stroke(width = 2.2f * scaleFactor))

        val label = buildString {
            append("✈ ")
            append(marker.callsign.take(8))
            if (altTxt.isNotBlank()) append(" $altTxt")
            append(" · ")
            append(distTxt)
        }
        drawTagPill(
            centerX = cx,
            bottomY = cy - r - 4f * scaleFactor,
            text = label,
            accent = accent,
            textSizePx = 10.5f * scaleFactor * (density / 1.5f).coerceIn(0.85f, 1.4f),
            textPaint = textPaint,
            bgPaint = bgPaint,
            borderPaint = borderPaint,
        )
    } else if (marker.isPatrol || marker.isOrbiting) {
        // Off-screen top-edge sky compass pip for patrolling / orbiting aircraft
        val frac = ((marker.edgeBearingDeg.toFloat() / 90f).coerceIn(-1f, 1f) + 1f) * 0.5f
        val cx = (58f * scaleFactor + frac * (size.width - 116f * scaleFactor))
            .safeCoerceIn(58f * scaleFactor, size.width - 58f * scaleFactor)
        val dirPrefix = if (marker.edgeBearingDeg < 0.0) "◀ " else ""
        val dirSuffix = if (marker.edgeBearingDeg >= 0.0) " ▶" else ""
        val label = "${dirPrefix}✈ ${marker.callsign.take(6)} $distTxt$dirSuffix"
        drawTagPill(
            centerX = cx,
            bottomY = topSafeY + 22f * scaleFactor,
            text = label,
            accent = accent,
            textSizePx = 10f * scaleFactor * (density / 1.5f).coerceIn(0.85f, 1.35f),
            textPaint = textPaint,
            bgPaint = bgPaint,
            borderPaint = borderPaint,
        )
    }
}

private fun DrawScope.drawTagPill(
    centerX: Float,
    bottomY: Float,
    text: String,
    accent: Color,
    textSizePx: Float,
    textPaint: Paint,
    bgPaint: Paint,
    borderPaint: Paint,
    bgAlpha: Int = 212,
) {
    textPaint.textSize = textSizePx.coerceIn(13f, 34f)
    textPaint.color = Color(0xFFF8FAFC).toArgb()
    val textWidth = textPaint.measureText(text)
    val fm = textPaint.fontMetrics
    val textH = fm.descent - fm.ascent
    val padX = textSizePx * 0.65f
    val padY = textSizePx * 0.30f
    val pillW = textWidth + padX * 2f
    val pillH = textH + padY * 2f

    val left = (centerX - pillW * 0.5f).safeCoerceIn(4f, (size.width - pillW - 4f).coerceAtLeast(4f))
    val top = (bottomY - pillH).safeCoerceIn(4f, (size.height - pillH - 4f).coerceAtLeast(4f))
    val rect = RectF(left, top, left + pillW, top + pillH)
    val radius = pillH * 0.34f

    bgPaint.color = android.graphics.Color.argb(bgAlpha, 8, 13, 24)
    borderPaint.color = accent.toArgb()
    borderPaint.strokeWidth = (textSizePx * 0.11f).coerceIn(1.5f, 3.2f)

    drawIntoCanvas { canvas ->
        val nc = canvas.nativeCanvas
        nc.drawRoundRect(rect, radius, radius, bgPaint)
        nc.drawRoundRect(rect, radius, radius, borderPaint)
        val baseline = rect.centerY() - (fm.ascent + fm.descent) * 0.5f
        nc.drawText(text, rect.centerX(), baseline, textPaint)
    }
}

private fun Float.safeCoerceIn(minVal: Float, maxVal: Float): Float {
    if (!this.isFinite()) return minVal
    return if (maxVal <= minVal) minVal else this.coerceIn(minVal, maxVal)
}

private fun maneuverGlyph(m: NavManeuverType): String = when (m) {
    NavManeuverType.LEFT -> "↰"
    NavManeuverType.SHARP_LEFT -> "⮢"
    NavManeuverType.SLIGHT_LEFT, NavManeuverType.FORK_LEFT, NavManeuverType.RAMP_LEFT -> "↖"
    NavManeuverType.RIGHT -> "↱"
    NavManeuverType.SHARP_RIGHT -> "⮣"
    NavManeuverType.SLIGHT_RIGHT, NavManeuverType.FORK_RIGHT, NavManeuverType.RAMP_RIGHT -> "↗"
    NavManeuverType.U_TURN_LEFT, NavManeuverType.U_TURN_RIGHT -> "↶"
    NavManeuverType.ROUNDABOUT -> "↻"
    NavManeuverType.ARRIVE -> "⚑"
    else -> "↑"
}

@Composable
private fun PathIntersectAlertPill(
    alert: PathIntersectAlert,
    unitMetric: Boolean,
    modifier: Modifier = Modifier,
) {
    val accent = if (alert.severity == LeadAssistSeverity.CRITICAL) Obsidian.Crimson else Obsidian.Amber
    val distLabel = if (unitMetric) {
        "${alert.distanceMeters.roundToInt()} m"
    } else {
        "${(alert.distanceMeters * 3.28084).roundToInt()} ft"
    }
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(10.dp),
        color = Color(0xEE14090E),
        border = BorderStroke(1.5.dp, accent),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "⚠ ${alert.headline}",
                color = accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.Black,
                fontFamily = FontFamily.Monospace,
            )
            Text(
                text = distLabel,
                color = Obsidian.TextPrimary,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}

private fun DrawScope.drawTrackedEntityPathAndTag(
    entity: TrackedEntityState,
    camera: ArCameraModel,
    viewport: ArViewport,
    plotPath: Boolean,
    skipBoxIfRadarLead: Boolean,
    pulse: Float,
    scaleFactor: Float,
    unitMetric: Boolean,
    textPaint: Paint,
    bgPaint: Paint,
    borderPaint: Paint,
) {
    val (accent, strokeW) = when (entity.threatLevel) {
        TrackThreatLevel.CRITICAL -> Color(0xFFEF4444) to (3.4f * scaleFactor)
        TrackThreatLevel.CAUTION -> Color(0xFFF59E0B) to (2.6f * scaleFactor)
        TrackThreatLevel.CALM -> Color(0xFF38BDF8) to (1.7f * scaleFactor)
    }

    // 1. Project 2.5-second predicted ground-plane trajectory path onto the road surface
    if (plotPath && entity.predictedPathCarFrame.size >= 2) {
        val screenPts = ArrayList<ArScreenPoint>(entity.predictedPathCarFrame.size)
        for (pt in entity.predictedPathCarFrame) {
            camera.project(pt, viewport)?.let { sp ->
                if (sp.x in -120f..(size.width + 120f) && sp.y in -60f..(size.height + 120f)) {
                    screenPts.add(sp)
                }
            }
        }
        if (screenPts.size >= 2) {
            val alpha = when (entity.threatLevel) {
                TrackThreatLevel.CRITICAL -> 0.72f + 0.25f * pulse
                TrackThreatLevel.CAUTION -> 0.78f
                TrackThreatLevel.CALM -> 0.48f
            }
            // Soft outer glow for converging/critical vectors
            if (entity.threatLevel != TrackThreatLevel.CALM) {
                drawArPolyline(
                    points = screenPts,
                    color = accent.copy(alpha = (alpha * 0.35f).coerceIn(0.12f, 0.45f)),
                    strokePx = strokeW * 2.4f,
                )
            }
            drawArPolyline(
                points = screenPts,
                color = accent.copy(alpha = alpha),
                strokePx = strokeW,
            )
            // Directional arrowhead / target ring at trajectory tip
            val tip = screenPts.last()
            val prev = screenPts[screenPts.lastIndex - 1]
            val dx = tip.x - prev.x
            val dy = tip.y - prev.y
            val len = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (len >= 4f) {
                val ux = dx / len
                val uy = dy / len
                val headLen = (if (entity.threatLevel == TrackThreatLevel.CALM) 7f else 11f) * scaleFactor
                val leftX = tip.x - ux * headLen - uy * (headLen * 0.52f)
                val leftY = tip.y - uy * headLen + ux * (headLen * 0.52f)
                val rightX = tip.x - ux * headLen + uy * (headLen * 0.52f)
                val rightY = tip.y - uy * headLen - ux * (headLen * 0.52f)
                val arrow = Path().apply {
                    moveTo(tip.x, tip.y)
                    lineTo(leftX, leftY)
                    lineTo(rightX, rightY)
                    close()
                }
                drawPath(path = arrow, color = accent.copy(alpha = alpha))
            }
            if (entity.threatLevel == TrackThreatLevel.CRITICAL) {
                drawCircle(
                    color = accent.copy(alpha = 0.40f + 0.45f * pulse),
                    radius = (8f + 5f * pulse) * scaleFactor,
                    center = Offset(tip.x, tip.y),
                    style = Stroke(width = 2.0f * scaleFactor),
                )
            }
        }
    }

    // 2. Crisp 4-corner tactical bounding box + distance/converging pill (skip duplicate box on primary Comma lead)
    if (skipBoxIfRadarLead) return

    val hasValid2dBox = entity.x2 > entity.x1 + 0.01f && entity.y2 > entity.y1 + 0.01f
    val leftX: Float
    val topY: Float
    val rightX: Float
    val bottomY: Float
    if (hasValid2dBox) {
        leftX = (entity.x1 * size.width).safeCoerceIn(4f, size.width - 14f)
        topY = (entity.y1 * size.height).safeCoerceIn(4f, size.height - 14f)
        rightX = (entity.x2 * size.width).safeCoerceIn(leftX + 12f, size.width - 4f)
        bottomY = (entity.y2 * size.height).safeCoerceIn(topY + 12f, size.height - 4f)
    } else {
        val basePt = entity.predictedPathCarFrame.firstOrNull()?.let { camera.project(it, viewport) } ?: return
        if (basePt.x !in 10f..(size.width - 10f) || basePt.y !in 16f..(size.height - 8f)) return
        val halfW = ((entity.kind.halfWidthM / entity.xFwdM.coerceAtLeast(3.0)) * camera.effectiveFocalPx(viewport))
            .toFloat()
            .safeCoerceIn(14f * scaleFactor, 84f * scaleFactor)
        val boxH = (halfW * 1.25f).safeCoerceIn(16f * scaleFactor, 96f * scaleFactor)
        leftX = (basePt.x - halfW).safeCoerceIn(4f, size.width - 14f)
        rightX = (basePt.x + halfW).safeCoerceIn(leftX + 12f, size.width - 4f)
        bottomY = basePt.y.safeCoerceIn(18f, size.height - 4f)
        topY = (bottomY - boxH).safeCoerceIn(4f, bottomY - 12f)
    }

    val boxW = rightX - leftX
    val boxH = bottomY - topY
    val corner = (minOf(boxW, boxH) * 0.28f).safeCoerceIn(6f * scaleFactor, 20f * scaleFactor)
    val bracketAlpha = when {
        !entity.confirmed -> 0.45f
        entity.threatLevel == TrackThreatLevel.CRITICAL -> 0.78f + 0.22f * pulse
        entity.threatLevel == TrackThreatLevel.CAUTION -> 0.94f
        else -> 0.82f
    }
    val boxStroke = when {
        !entity.confirmed -> 1.6f * scaleFactor
        entity.threatLevel == TrackThreatLevel.CRITICAL -> 3.2f * scaleFactor
        entity.threatLevel == TrackThreatLevel.CAUTION -> 2.6f * scaleFactor
        else -> 2.1f * scaleFactor
    }

    if (entity.confirmed && entity.threatLevel != TrackThreatLevel.CALM) {
        drawRect(
            color = accent.copy(alpha = if (entity.threatLevel == TrackThreatLevel.CRITICAL) 0.14f else 0.09f),
            topLeft = Offset(leftX, topY),
            size = androidx.compose.ui.geometry.Size(boxW, boxH),
        )
    }

    // 4 crisp tactical corner brackets around the detected entity
    val bracketColor = accent.copy(alpha = bracketAlpha)
    // Top-left
    drawLine(bracketColor, Offset(leftX, topY + corner), Offset(leftX, topY), strokeWidth = boxStroke, cap = StrokeCap.Round)
    drawLine(bracketColor, Offset(leftX, topY), Offset(leftX + corner, topY), strokeWidth = boxStroke, cap = StrokeCap.Round)
    // Top-right
    drawLine(bracketColor, Offset(rightX - corner, topY), Offset(rightX, topY), strokeWidth = boxStroke, cap = StrokeCap.Round)
    drawLine(bracketColor, Offset(rightX, topY), Offset(rightX, topY + corner), strokeWidth = boxStroke, cap = StrokeCap.Round)
    // Bottom-left
    drawLine(bracketColor, Offset(leftX, bottomY - corner), Offset(leftX, bottomY), strokeWidth = boxStroke, cap = StrokeCap.Round)
    drawLine(bracketColor, Offset(leftX, bottomY), Offset(leftX + corner, bottomY), strokeWidth = boxStroke, cap = StrokeCap.Round)
    // Bottom-right
    drawLine(bracketColor, Offset(rightX - corner, bottomY), Offset(rightX, bottomY), strokeWidth = boxStroke, cap = StrokeCap.Round)
    drawLine(bracketColor, Offset(rightX, bottomY), Offset(rightX, bottomY - corner), strokeWidth = boxStroke, cap = StrokeCap.Round)

    if (!entity.confirmed) return

    val distLabel = if (unitMetric) {
        "${entity.xFwdM.roundToInt()}m"
    } else {
        "${(entity.xFwdM * 3.28084).roundToInt()}ft"
    }
    val tag = if (entity.timeToIntersectSec != null && entity.threatLevel != TrackThreatLevel.CALM) {
        "${entity.intersectKind.shortLabel} ${String.format(Locale.US, "%.1fs", entity.timeToIntersectSec)}"
    } else if (entity.radarOnly) {
        "RDR $distLabel"
    } else if (entity.radarAnchored) {
        "${entity.kind.label} $distLabel · R"
    } else {
        "${entity.kind.label} $distLabel"
    }
    if (entity.threatLevel != TrackThreatLevel.CALM || entity.xFwdM <= 115.0) {
        drawTagPill(
            centerX = ((leftX + rightX) * 0.5f).safeCoerceIn(44f * scaleFactor, size.width - 44f * scaleFactor),
            bottomY = (topY - 4f * scaleFactor).coerceAtLeast(24f * scaleFactor),
            text = tag,
            accent = accent,
            textSizePx = (if (entity.threatLevel == TrackThreatLevel.CALM) 9.6f else 11.0f) * scaleFactor * (density / 1.5f).coerceIn(0.85f, 1.35f),
            textPaint = textPaint,
            bgPaint = bgPaint,
            borderPaint = borderPaint,
            bgAlpha = if (entity.threatLevel == TrackThreatLevel.CALM) 186 else 228,
        )
    }
}

@Composable
private fun CommaArTopBar(
    arState: CommaArLinkState,
    configuredLens: ArCameraLens,
    effectiveMode: ArDisplayMode,
    isFullscreen: Boolean,
    compact: Boolean,
    trackedCount: Int,
    thermalState: TboxThermalState,
    dashcamState: DashcamStatusState = DashcamStatusState(),
    visualNavState: VisualNavStatus = VisualNavStatus(),
    showLensAndRecInTopBar: Boolean = false,
    onLockDashcamClip: (() -> Unit)? = null,
    onToggleManualRecord: (() -> Unit)? = null,
    onCycleLens: () -> Unit,
    onToggleFullscreenSplit: () -> Unit,
    onCloseToMap: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val telem = arState.telemetry
    val statusColor = when (arState.status) {
        CommaArConnectionStatus.STREAMING -> Obsidian.Emerald
        CommaArConnectionStatus.CONNECTED_IDLE -> Obsidian.Cyan
        CommaArConnectionStatus.DISCOVERING, CommaArConnectionStatus.CONNECTING, CommaArConnectionStatus.RECONNECTING -> Obsidian.Amber
        CommaArConnectionStatus.ERROR -> Obsidian.Crimson
        CommaArConnectionStatus.DISABLED -> Obsidian.TextMuted
    }
    val statusLabel = when (arState.status) {
        CommaArConnectionStatus.STREAMING -> "C4 LIVE"
        CommaArConnectionStatus.CONNECTED_IDLE -> "C4 IDLE"
        CommaArConnectionStatus.DISCOVERING -> "SCAN"
        CommaArConnectionStatus.CONNECTING -> "LINK"
        CommaArConnectionStatus.RECONNECTING -> "RETRY"
        CommaArConnectionStatus.ERROR -> "ERR"
        CommaArConnectionStatus.DISABLED -> "OFF"
    }

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.Start),
    ) {
        // Left cluster: Live dot + ADAS + FPS/ms bounded with weight(1f, fill=false) + horizontalScroll
        // so growing status badges can NEVER push the right-side Split/Map buttons off the screen!
        Surface(
            modifier = Modifier.weight(1f, fill = false),
            shape = RoundedCornerShape(10.dp),
            color = Color(0xCC09101C),
            border = BorderStroke(
                1.dp,
                if (dashcamState.recording || dashcamState.manualRecording) {
                    Obsidian.Crimson.copy(alpha = 0.75f)
                } else {
                    statusColor.copy(alpha = 0.55f)
                },
            ),
        ) {
            Row(
                modifier = Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 7.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(statusColor),
                )
                Text(
                    text = statusLabel,
                    color = statusColor,
                    fontSize = if (compact) 9.sp else 10.sp,
                    fontWeight = FontWeight.Black,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                )
                if (dashcamState.recording || dashcamState.manualRecording) {
                    val recSec = dashcamState.activeClipSeconds.coerceAtLeast(0)
                    val recTimer = if (dashcamState.recording) {
                        String.format(Locale.US, "● %d:%02d", recSec / 60, recSec % 60)
                    } else {
                        "● REC"
                    }
                    Text(
                        text = recTimer,
                        color = Obsidian.Crimson,
                        fontSize = if (compact) 9.sp else 10.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                    )
                }
                if (telem != null && telem.started) {
                    val latTag = when {
                        telem.latMode.contains("pid", ignoreCase = true) -> "PIDD"
                        telem.latMode.contains("torque", ignoreCase = true) -> "TRQ"
                        telem.latMode.isNotBlank() && telem.latMode != "none" -> telem.latMode.take(4).uppercase(Locale.US)
                        else -> null
                    }
                    if (latTag != null) {
                        Text(
                            text = latTag,
                            color = if (telem.latActive) Obsidian.Emerald else Obsidian.TextMuted,
                            fontSize = if (compact) 9.sp else 10.sp,
                            fontWeight = FontWeight.ExtraBold,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                        )
                    }
                    if (telem.hbaActive || telem.hbaHigh) {
                        Text(
                            text = if (telem.hbaHigh) "HI" else "HBA",
                            color = if (telem.hbaHigh) Obsidian.Cyan else Obsidian.TextSecondary,
                            fontSize = if (compact) 9.sp else 10.sp,
                            fontWeight = FontWeight.ExtraBold,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                        )
                    }
                    if (telem.radarAvailable && telem.radarErrors.isEmpty()) {
                        val rdrCount = telem.radarTracks.size
                        Text(
                            text = if (rdrCount > 0) "RDR:$rdrCount" else "RDR",
                            color = Obsidian.Emerald,
                            fontSize = if (compact) 9.sp else 10.sp,
                            fontWeight = FontWeight.ExtraBold,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                        )
                    } else if (telem.radarErrors.isNotEmpty()) {
                        Text(
                            text = "RDR!",
                            color = Obsidian.Amber,
                            fontSize = if (compact) 9.sp else 10.sp,
                            fontWeight = FontWeight.ExtraBold,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                        )
                    }
                    val bsm = telem.resolvedBsm()
                    if (bsm != null && bsm.available) {
                        val bsmAlert = bsm.leftLevel(telem.leftBlindspot) > 0 ||
                            bsm.rightLevel(telem.rightBlindspot) > 0 ||
                            bsm.hasActiveRcta
                        val bsmColor = when {
                            bsm.isFaultOrBlinded -> Obsidian.Amber
                            bsmAlert -> Obsidian.Crimson
                            else -> Obsidian.Emerald
                        }
                        Text(
                            text = if (bsm.isFaultOrBlinded) "BSM!" else "BSM",
                            color = bsmColor,
                            fontSize = if (compact) 9.sp else 10.sp,
                            fontWeight = FontWeight.ExtraBold,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                        )
                    }
                    val mfc = telem.mfc
                    if (mfc != null && mfc.available) {
                        val mfcCount = mfc.objects.size
                        Text(
                            text = if (mfcCount > 0) "MFC:$mfcCount" else "MFC",
                            color = if (mfc.isForwardCollisionWarning) Obsidian.Crimson else Obsidian.Cyan,
                            fontSize = if (compact) 9.sp else 10.sp,
                            fontWeight = FontWeight.ExtraBold,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                        )
                    }
                    if (arState.hqStreamActive || arState.atlasActive) {
                        val isAtlas = arState.atlasActive
                        val hqFps = if (arState.hqVideoFps > 0.5f) arState.hqVideoFps else if (isAtlas) arState.videoFps else 0f
                        val prefix = if (isAtlas) "4K" else "4MP"
                        val hqLabel = if (hqFps > 0.5f) "$prefix:${hqFps.roundToInt()}f" else prefix
                        Text(
                            text = hqLabel,
                            color = if (isAtlas) Obsidian.Emerald else Obsidian.Cyan,
                            fontSize = if (compact) 9.sp else 10.sp,
                            fontWeight = FontWeight.ExtraBold,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                        )
                    }
                    if (visualNavState.active) {
                        val accInt = visualNavState.estimatedAccuracyM.roundToInt().coerceAtMost(999)
                        val anchorTag = visualNavState.lastAnchorKind.shortLabel
                        Text(
                            text = "V-DR±${accInt}m·$anchorTag",
                            color = Obsidian.Violet,
                            fontSize = if (compact) 9.sp else 10.sp,
                            fontWeight = FontWeight.ExtraBold,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                        )
                    }
                }
                if (arState.videoFps > 0.5f || arState.latencyMs > 0) {
                    val metrics = buildString {
                        if (arState.videoFps > 0.5f) append("${arState.videoFps.roundToInt()}f")
                        if (arState.latencyMs > 0) {
                            if (isNotEmpty()) append("·")
                            append("${arState.latencyMs}ms")
                        }
                    }
                    if (trackedCount > 0 || thermalState.peakReportedTempC.isFinite()) {
                        val tempStr = thermalState.peakReportedTempC.takeIf { it.isFinite() }?.let { "${it.roundToInt()}°C" }.orEmpty()
                        val thermalColor = when (thermalState.tier) {
                            ThermalThrottleTier.NOMINAL -> Obsidian.Emerald
                            ThermalThrottleTier.WARM -> Obsidian.Amber
                            ThermalThrottleTier.THROTTLED -> Obsidian.Orange
                            ThermalThrottleTier.CRITICAL -> Obsidian.Crimson
                        }
                        val statusBadge = buildString {
                            if (trackedCount > 0) append("T:$trackedCount")
                            if (tempStr.isNotEmpty()) {
                                if (isNotEmpty()) append(" ")
                                append(tempStr)
                            }
                            if (thermalState.throttlingActive) append(" ${thermalState.tier.shortLabel}")
                        }
                        Text(
                            text = statusBadge,
                            color = thermalColor,
                            fontSize = if (compact) 8.5.sp else 9.5.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                        )
                    }
                    Text(
                        text = metrics,
                        color = Obsidian.TextSecondary,
                        fontSize = if (compact) 8.5.sp else 9.5.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                    )
                }
            }
        }

        // Push right-side Split/Map buttons cleanly to the right edge while keeping them 100% pinned
        Spacer(Modifier.weight(0.01f, fill = true))

        // Right cluster: Pinned Split/Full + Map buttons (Lens switcher & Record button live in the
        // stationary LeftControlRibbon on landscape/Tbox; shown here only in portrait/compact layouts!)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (showLensAndRecInTopBar) {
                val isRec = dashcamState.recording || dashcamState.manualRecording
                Surface(
                    onClick = { (onToggleManualRecord ?: onLockDashcamClip)?.invoke() },
                    shape = RoundedCornerShape(8.dp),
                    color = if (isRec) Color(0xCC22060A) else Color(0xCC09101C),
                    border = BorderStroke(
                        1.dp,
                        if (isRec) Obsidian.Crimson.copy(alpha = 0.85f) else Obsidian.BorderHi,
                    ),
                ) {
                    Text(
                        text = if (isRec) "■ REC" else "● REC",
                        color = if (isRec) Obsidian.Crimson else Obsidian.TextSecondary,
                        fontSize = if (compact) 8.5.sp else 9.5.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                    )
                }
                val lensChipText = when (configuredLens) {
                    ArCameraLens.AUTO -> "A:${arState.activeCamera.take(1).uppercase(Locale.US)}"
                    ArCameraLens.ATLAS_HQ -> "4K·ATL"
                    ArCameraLens.NARROW_HQ -> "4MP·N"
                    ArCameraLens.WIDE_HQ -> "4MP·W"
                    else -> configuredLens.name.take(4)
                }
                Surface(
                    onClick = onCycleLens,
                    shape = RoundedCornerShape(8.dp),
                    color = Color(0xCC09101C),
                    border = BorderStroke(1.dp, Obsidian.Cyan.copy(alpha = 0.6f)),
                ) {
                    Text(
                        text = lensChipText,
                        color = Obsidian.Cyan,
                        fontSize = if (compact) 9.sp else 10.sp,
                        fontWeight = FontWeight.ExtraBold,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                        maxLines = 1,
                    )
                }
            }

            Surface(
                onClick = onToggleFullscreenSplit,
                shape = RoundedCornerShape(8.dp),
                color = Color(0xCC09101C),
                border = BorderStroke(1.dp, Obsidian.BorderHi),
            ) {
                Box(
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (isFullscreen) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                        contentDescription = if (isFullscreen) "Split AR + Map" else "Fullscreen AR",
                        tint = Obsidian.TextPrimary,
                        modifier = Modifier.size(if (compact) 14.dp else 16.dp),
                    )
                }
            }

            Surface(
                onClick = onCloseToMap,
                shape = RoundedCornerShape(8.dp),
                color = Color(0xCC09101C),
                border = BorderStroke(1.dp, Obsidian.Border),
            ) {
                Box(
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Default.Map,
                        contentDescription = "Back to Map ($effectiveMode)",
                        tint = Obsidian.TextSecondary,
                        modifier = Modifier.size(if (compact) 14.dp else 16.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ArStandbyBackdrop(
    arState: CommaArLinkState,
    compact: Boolean,
    onReconnect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val (headline, detail, accent) = when (arState.status) {
        CommaArConnectionStatus.CONNECTED_IDLE -> Triple(
            "Comma Four Connected · Parked",
            "Live HEVC camera feed starts automatically on ignition",
            Obsidian.Cyan,
        )
        CommaArConnectionStatus.DISCOVERING -> Triple(
            "Scanning LAN for Comma Four…",
            "Listening on UDP 8092 (Starlink 5 GHz / Hotspot)",
            Obsidian.Amber,
        )
        CommaArConnectionStatus.CONNECTING, CommaArConnectionStatus.RECONNECTING -> Triple(
            "Connecting to ${arState.host ?: "Comma Four"}…",
            arState.lastError ?: "Establishing Comma AR Link v1 WebSocket",
            Obsidian.Amber,
        )
        CommaArConnectionStatus.ERROR -> Triple(
            "Comma AR Link Offline",
            arState.lastError ?: "Check Starlink 5 GHz Wi-Fi or set C4 IP in Settings",
            Obsidian.Crimson,
        )
        else -> Triple(
            "Comma AR Standby",
            "Waiting for video keyframe…",
            Obsidian.TextSecondary,
        )
    }

    Box(
        modifier = modifier
            .background(
                Brush.verticalGradient(
                    colors = listOf(Color(0xFF070C16), Color(0xFF0B1424), Color(0xFF060A12)),
                ),
            ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(horizontal = 16.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(if (compact) 36.dp else 44.dp)
                    .clip(CircleShape)
                    .background(accent.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (arState.status == CommaArConnectionStatus.ERROR) {
                        Icons.Default.VideocamOff
                    } else {
                        Icons.Default.Videocam
                    },
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(if (compact) 20.dp else 24.dp),
                )
            }
            Text(
                text = headline,
                color = Obsidian.TextPrimary,
                fontSize = if (compact) 12.sp else 14.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = detail,
                color = Obsidian.TextSecondary,
                fontSize = if (compact) 10.sp else 11.5.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val meta = listOfNotNull(
                arState.host?.takeIf { it.isNotBlank() },
                arState.carFingerprint?.takeIf { it.isNotBlank() },
                arState.dongleId?.takeIf { it.isNotBlank() }?.let { "ID:${it.take(8)}" },
            ).joinToString(" · ")
            if (meta.isNotBlank()) {
                Text(
                    text = meta,
                    color = accent,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(2.dp))
            Surface(
                onClick = onReconnect,
                shape = RoundedCornerShape(8.dp),
                color = accent.copy(alpha = 0.16f),
                border = BorderStroke(1.dp, accent.copy(alpha = 0.6f)),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(Icons.Default.Refresh, null, tint = accent, modifier = Modifier.size(13.dp))
                    Text(
                        text = "Reconnect",
                        color = accent,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    }
}
