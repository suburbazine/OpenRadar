package com.openradar.app.ui.map

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.Rect
import android.os.Bundle
import android.view.Choreographer
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.GoogleMapOptions
import com.google.android.gms.maps.MapView
import com.google.android.gms.maps.MapsInitializer
import com.google.android.gms.maps.model.BitmapDescriptor
import com.google.android.gms.maps.model.BitmapDescriptorFactory
import com.google.android.gms.maps.model.CameraPosition
import com.google.android.gms.maps.model.Circle
import com.google.android.gms.maps.model.CircleOptions
import com.google.android.gms.maps.model.Dash
import com.google.android.gms.maps.model.Gap
import com.google.android.gms.maps.model.JointType
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.MapColorScheme
import com.google.android.gms.maps.model.MapStyleOptions
import com.google.android.gms.maps.model.Marker
import com.google.android.gms.maps.model.MarkerOptions
import com.google.android.gms.maps.model.Polyline
import com.google.android.gms.maps.model.PolylineOptions
import com.google.android.gms.maps.model.RoundCap
import com.google.android.gms.maps.model.Tile
import com.google.android.gms.maps.model.TileOverlay
import com.google.android.gms.maps.model.TileOverlayOptions
import com.google.android.gms.maps.model.TileProvider
import com.openradar.app.engine.RadarEngineController
import com.openradar.core.engine.model.EngineState
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.model.ThreatSeverity
import com.openradar.core.engine.navigation.RouteTrafficInterval
import com.openradar.core.engine.navigation.RouteTrafficSpeed
import com.openradar.core.engine.rally.RallyCallout
import com.openradar.core.engine.rally.RallyCalloutCategory
import com.openradar.core.engine.rally.RallyPacenoteEngine
import com.openradar.core.engine.rally.RallySignKind
import com.openradar.core.engine.settings.GoogleMapLayerMode
import com.openradar.core.engine.viewport.HudLayoutMode
import com.openradar.core.engine.viewport.HudLayoutSpec
import com.openradar.core.engine.viewport.SafeInsetsPx
import com.openradar.core.engine.viewport.ViewportCameraConfig
import com.openradar.core.engine.viewport.ViewportCenteringSolver
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * 60 FPS Lockstep Google Maps SDK surface with full OpenRadar tactical parity:
 * - Native Google live traffic layer (`isTrafficEnabled`)
 * - Traffic-colored active route polylines (`TRAFFIC_ON_POLYLINE` cyan / amber / crimson)
 * - Obsidian tactical Night & clean Day JSON map styling
 * - Overzooming NEXRAD / RainViewer weather radar & enforcement heatmap TileOverlays
 * - Concentric dashed range rings, severity-colored WzSabre/ADS-B threats, Rally arrows, & RaceBox 25 Hz puck
 */
@Composable
fun GoogleMapsSurface(
    controller: RadarEngineController,
    engineState: EngineState,
    layoutSpec: HudLayoutSpec,
    googleLayerMode: GoogleMapLayerMode = GoogleMapLayerMode.TERRAIN,
    terrainUrl: String? = null,
    weatherTileUrl: String?,
    weatherMaxZoom: Int,
    weatherOpacity: Float = 0.60f,
    heatmapUrl: String?,
    heatmapOpacity: Float,
    mapTiltDeg: Float = 60f,
    zoomBias: Float = 0f,
    navRoutePoints: List<GeoPoint> = emptyList(),
    navTrafficIntervals: List<RouteTrafficInterval> = emptyList(),
    navDestination: GeoPoint? = null,
    navDestinationName: String = "",
    rallyPathPoints: List<GeoPoint> = emptyList(),
    rallyCallouts: List<RallyCallout> = emptyList(),
    manualZoomDelta: Float,
    recenterNonce: Int,
    renderPaused: Boolean = false,
    onFreePanChanged: (Boolean) -> Unit,
    onMapLongPress: (GeoPoint) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val density = LocalDensity.current.density.toDouble()

    val latestState by rememberUpdatedState(engineState)
    val latestLayout by rememberUpdatedState(layoutSpec)
    // Shift the Google MapView start edge behind the left rail in SIDE_RAIL_LEFT mode so
    // innerLeft == innerRight and the 3D camera frustum's vanishing point sits dead-center
    // over the car puck (eliminating Google Maps' asymmetric setPadding counterclockwise skew!).
    val mapViewStartOffsetDp = remember(layoutSpec) {
        if (layoutSpec.mode == HudLayoutMode.SIDE_RAIL_LEFT) {
            (layoutSpec.leftInsetDp - layoutSpec.rightInsetDp).coerceAtLeast(0f)
        } else {
            0f
        }
    }
    val latestViewStartOffsetDp by rememberUpdatedState(mapViewStartOffsetDp)
    val latestZoomDelta by rememberUpdatedState(manualZoomDelta)
    val latestMapTilt by rememberUpdatedState(mapTiltDeg)
    val latestZoomBias by rememberUpdatedState(zoomBias)
    val latestRallyCallouts by rememberUpdatedState(rallyCallouts)
    val latestOnMapLongPress by rememberUpdatedState(onMapLongPress)
    val latestRenderPaused by rememberUpdatedState(renderPaused)

    var googleMap by remember { mutableStateOf<GoogleMap?>(null) }
    var freePanMode by remember { mutableStateOf(false) }
    var lastUserGestureMs by remember { mutableStateOf(0L) }

    // Persistent overlay handles updated in-place to eliminate flicker
    val overlayState = remember { GoogleHudOverlayState() }

    val mapView = remember {
        runCatching {
            MapsInitializer.initialize(context.applicationContext, MapsInitializer.Renderer.LATEST) {}
        }
        // Always initialize with LIGHT color scheme so custom MapStyleOptions JSON controls
        // both Day and Night natural-terrain palettes deterministically on Maps SDK 20.1.
        val options = GoogleMapOptions().mapColorScheme(MapColorScheme.LIGHT)
        MapView(context, options).apply {
            onCreate(Bundle())
        }
    }

    var hostStarted by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }
    var hostResumed by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    val lifecycleGate = remember {
        object {
            var started = false
            var resumed = false
            var destroyed = false

            fun sync(targetStart: Boolean, targetResume: Boolean, hideView: Boolean, map: GoogleMap?) {
                if (destroyed) return
                val wantStart = targetStart
                val wantResume = targetStart && targetResume
                if (!wantResume && resumed) {
                    // Halt Google Maps Dynamite background traffic polling while hidden behind fullscreen AR
                    if (hideView) {
                        runCatching { map?.isTrafficEnabled = false }
                    }
                    runCatching { mapView.onPause() }
                    resumed = false
                }
                if (!wantStart && started) {
                    runCatching { mapView.onStop() }
                    started = false
                }
                val desiredVisibility = if (hideView) View.INVISIBLE else View.VISIBLE
                if (mapView.visibility != desiredVisibility) {
                    mapView.visibility = desiredVisibility
                }
                if (wantStart && !started) {
                    runCatching { mapView.onStart() }
                    started = true
                }
                if (wantResume && !resumed) {
                    runCatching { mapView.onResume() }
                    resumed = true
                    // Force immediate snap to current GPS pose & overlays on the first resumed frame
                    overlayState.invalidateFrameSignatures()
                }
            }

            fun destroy() {
                if (destroyed) return
                sync(targetStart = false, targetResume = false, hideView = true, map = null)
                destroyed = true
                runCatching { mapView.onDestroy() }
            }
        }
    }

    LaunchedEffect(recenterNonce) {
        if (recenterNonce > 0) {
            freePanMode = false
            onFreePanChanged(false)
        }
    }

    LaunchedEffect(renderPaused, hostStarted, hostResumed, googleMap) {
        val active = !renderPaused
        lifecycleGate.sync(
            targetStart = hostStarted && active,
            targetResume = hostResumed && active,
            hideView = renderPaused,
            map = googleMap,
        )
    }

    DisposableEffect(lifecycleOwner, mapView) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    hostStarted = true
                    val active = !latestRenderPaused
                    lifecycleGate.sync(active, hostResumed && active, latestRenderPaused, googleMap)
                }
                Lifecycle.Event.ON_RESUME -> {
                    hostStarted = true
                    hostResumed = true
                    val active = !latestRenderPaused
                    lifecycleGate.sync(active, active, latestRenderPaused, googleMap)
                }
                Lifecycle.Event.ON_PAUSE -> {
                    hostResumed = false
                    lifecycleGate.sync(hostStarted && !latestRenderPaused, false, latestRenderPaused, googleMap)
                }
                Lifecycle.Event.ON_STOP -> {
                    hostResumed = false
                    hostStarted = false
                    lifecycleGate.sync(false, false, latestRenderPaused, googleMap)
                }
                Lifecycle.Event.ON_DESTROY -> {
                    hostResumed = false
                    hostStarted = false
                    lifecycleGate.destroy()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            overlayState.clearAll()
            lifecycleGate.destroy()
        }
    }

    // 1. Apply Natural-Terrain Day/Night JSON MapStyleOptions or Google Hybrid Satellite mode,
    //    live Traffic layer, and 3D Buildings. Keep MapColorScheme.LIGHT underneath so Dynamite
    //    always honors custom MapStyleOptions, and cycle through MAP_TYPE_NONE on theme/mode transitions
    //    to flush stale cached tiles cleanly.
    LaunchedEffect(
        googleMap,
        renderPaused,
        engineState.darkTheme,
        googleLayerMode,
        engineState.trafficOverlayEnabled,
        engineState.buildings3dEnabled,
    ) {
        if (renderPaused) return@LaunchedEffect
        val map = googleMap ?: return@LaunchedEffect
        val targetDark = engineState.darkTheme
        val targetMapType = if (googleLayerMode == GoogleMapLayerMode.SATELLITE) {
            GoogleMap.MAP_TYPE_HYBRID
        } else {
            GoogleMap.MAP_TYPE_NORMAL
        }
        val targetStyleJson = if (targetDark) {
            GoogleNaturalTerrainStyles.NIGHT_STYLE_JSON
        } else {
            GoogleNaturalTerrainStyles.DAY_STYLE_JSON
        }
        val modeKey = "${googleLayerMode.name}|dark=$targetDark"
        if (overlayState.appliedStyleModeKey != modeKey) {
            overlayState.appliedStyleModeKey = modeKey
            map.mapType = GoogleMap.MAP_TYPE_NONE
            map.mapColorScheme = MapColorScheme.LIGHT
            if (targetMapType == GoogleMap.MAP_TYPE_NORMAL) {
                val ok = map.setMapStyle(MapStyleOptions(targetStyleJson))
                android.util.Log.i("GoogleMapsSurface", "Applied ${if (targetDark) "NIGHT" else "DAY"} natural-terrain map style: ok=$ok")
            } else {
                map.setMapStyle(null)
                android.util.Log.i("GoogleMapsSurface", "Applied Google Hybrid Satellite map mode")
            }
            map.mapType = targetMapType
        } else if (map.mapType != targetMapType) {
            map.mapType = targetMapType
        }
        // Assert traffic & 3D extruded buildings AFTER mapType so Dynamite never resets them on theme flush
        map.isTrafficEnabled = engineState.trafficOverlayEnabled
        map.isBuildingsEnabled = engineState.buildings3dEnabled && targetMapType == GoogleMap.MAP_TYPE_NORMAL
    }

    // 1b. 3D Terrain Shaded-Relief TileOverlay (AWS Terrarium DEM -> alpha-transparent hillshade,
    //     overzooming cleanly above z14 so mountains pop in 3D at every cockpit zoom without
    //     obscuring flat roads, 3D extruded buildings, or live Google Traffic!)
    LaunchedEffect(
        googleMap,
        renderPaused,
        engineState.terrainOverlayEnabled,
        engineState.darkTheme,
        terrainUrl,
    ) {
        if (renderPaused) return@LaunchedEffect
        val map = googleMap ?: return@LaunchedEffect
        val targetKey = if (engineState.terrainOverlayEnabled && !terrainUrl.isNullOrBlank()) {
            "$terrainUrl|dark=${engineState.darkTheme}"
        } else ""

        if (overlayState.terrainKey != targetKey) {
            overlayState.terrainOverlay?.remove()
            overlayState.terrainOverlay = null
            overlayState.terrainKey = targetKey

            if (targetKey.isNotEmpty() && !terrainUrl.isNullOrBlank()) {
                val provider = TerrariumHillshadeTileProvider(
                    urlTemplate = terrainUrl,
                    darkTheme = engineState.darkTheme,
                    maxNativeZoom = 14,
                    client = overlayState.tileHttpClient,
                )
                overlayState.terrainOverlay = map.addTileOverlay(
                    TileOverlayOptions()
                        .tileProvider(provider)
                        .transparency(0f)
                        .fadeIn(true)
                        .zIndex(1f),
                )
            }
        }
    }

    // 2. Weather Radar TileOverlay (supports automatic overzoom above IEM/RainViewer native max zoom!)
    LaunchedEffect(
        googleMap,
        renderPaused,
        engineState.weatherOverlayEnabled,
        weatherTileUrl,
        weatherMaxZoom,
        weatherOpacity,
    ) {
        if (renderPaused) return@LaunchedEffect
        val map = googleMap ?: return@LaunchedEffect
        val targetKey = if (engineState.weatherOverlayEnabled && !weatherTileUrl.isNullOrBlank()) {
            "$weatherTileUrl|z$weatherMaxZoom"
        } else ""

        if (overlayState.weatherKey != targetKey) {
            overlayState.weatherOverlay?.remove()
            overlayState.weatherOverlay = null
            overlayState.weatherKey = targetKey

            if (targetKey.isNotEmpty() && !weatherTileUrl.isNullOrBlank()) {
                val lowerUrl = weatherTileUrl.lowercase()
                val safeMaxZoom = when {
                    lowerUrl.contains("rainviewer.com") -> weatherMaxZoom.coerceIn(1, 7)
                    lowerUrl.contains("mesonet.agron.iastate.edu") -> weatherMaxZoom.coerceIn(1, 12)
                    else -> weatherMaxZoom.coerceIn(1, 14)
                }
                val provider = OverzoomXyzTileProvider(
                    urlTemplate = weatherTileUrl,
                    maxNativeZoom = safeMaxZoom,
                    client = overlayState.tileHttpClient,
                )
                overlayState.weatherOverlay = map.addTileOverlay(
                    TileOverlayOptions()
                        .tileProvider(provider)
                        .transparency((1f - weatherOpacity.coerceIn(0.15f, 0.95f)).coerceIn(0.05f, 0.85f))
                        .fadeIn(false)
                        .zIndex(5f),
                )
            }
        } else {
            overlayState.weatherOverlay?.transparency =
                (1f - weatherOpacity.coerceIn(0.15f, 0.95f)).coerceIn(0.05f, 0.85f)
        }
    }

    // 3. Enforcement Heatmap TileOverlay
    LaunchedEffect(googleMap, renderPaused, engineState.heatmapOverlayEnabled, heatmapUrl, heatmapOpacity) {
        if (renderPaused) return@LaunchedEffect
        val map = googleMap ?: return@LaunchedEffect
        val targetKey = if (engineState.heatmapOverlayEnabled && !heatmapUrl.isNullOrBlank()) heatmapUrl else ""
        if (overlayState.heatmapKey != targetKey) {
            overlayState.heatmapOverlay?.remove()
            overlayState.heatmapOverlay = null
            overlayState.heatmapKey = targetKey
            if (targetKey.isNotEmpty() && !heatmapUrl.isNullOrBlank()) {
                val provider = OverzoomXyzTileProvider(
                    urlTemplate = heatmapUrl,
                    maxNativeZoom = 15,
                    client = overlayState.tileHttpClient,
                )
                overlayState.heatmapOverlay = map.addTileOverlay(
                    TileOverlayOptions()
                        .tileProvider(provider)
                        .transparency((1f - heatmapOpacity.coerceIn(0.1f, 0.9f)).coerceIn(0.1f, 0.9f))
                        .fadeIn(false)
                        .zIndex(6f),
                )
            }
        }
    }

    // 4. Active Turn-by-Turn Route Polyline with Google Live Traffic Color Segments + Destination Pin
    LaunchedEffect(googleMap, renderPaused, navRoutePoints, navTrafficIntervals, navDestination, navDestinationName) {
        if (renderPaused) return@LaunchedEffect
        val map = googleMap ?: return@LaunchedEffect
        overlayState.routePolylines.forEach { it.remove() }
        overlayState.routePolylines.clear()
        overlayState.destMarker?.remove()
        overlayState.destMarker = null

        if (navRoutePoints.size >= 2) {
            val allLatLngs = navRoutePoints.map { LatLng(it.lat, it.lon) }
            // Dark outer casing for crisp contrast on both Day and Night maps
            overlayState.routePolylines += map.addPolyline(
                PolylineOptions()
                    .addAll(allLatLngs)
                    .color(Color.parseColor("#E6041624"))
                    .width(16f)
                    .startCap(RoundCap())
                    .endCap(RoundCap())
                    .jointType(JointType.ROUND)
                    .zIndex(10f),
            )

            if (navTrafficIntervals.isNotEmpty()) {
                for (interval in navTrafficIntervals) {
                    val s = interval.startPointIndex.coerceIn(0, allLatLngs.lastIndex)
                    val e = interval.endPointIndex.coerceIn(s, allLatLngs.lastIndex)
                    if (e <= s) continue
                    val segColor = when (interval.speed) {
                        RouteTrafficSpeed.TRAFFIC_JAM -> Color.parseColor("#EF4444")
                        RouteTrafficSpeed.SLOW -> Color.parseColor("#F59E0B")
                        RouteTrafficSpeed.NORMAL -> Color.parseColor("#00D4FF")
                    }
                    overlayState.routePolylines += map.addPolyline(
                        PolylineOptions()
                            .addAll(allLatLngs.subList(s, e + 1))
                            .color(segColor)
                            .width(10f)
                            .startCap(RoundCap())
                            .endCap(RoundCap())
                            .jointType(JointType.ROUND)
                            .zIndex(11f),
                    )
                }
            } else {
                overlayState.routePolylines += map.addPolyline(
                    PolylineOptions()
                        .addAll(allLatLngs)
                        .color(Color.parseColor("#00D4FF"))
                        .width(10f)
                        .startCap(RoundCap())
                        .endCap(RoundCap())
                        .jointType(JointType.ROUND)
                        .zIndex(11f),
                )
            }
        }

        if (navDestination != null && navDestination.isValid()) {
            overlayState.destMarker = map.addMarker(
                MarkerOptions()
                    .position(LatLng(navDestination.lat, navDestination.lon))
                    .title(navDestinationName.ifBlank { "Destination" })
                    .icon(overlayState.destIcon())
                    .anchor(0.5f, 0.5f)
                    .zIndex(12f),
            )
        }
    }

    // 5. Rally Co-Pilot Forward Road Preview Polyline
    LaunchedEffect(googleMap, renderPaused, rallyPathPoints, navRoutePoints.isEmpty()) {
        if (renderPaused) return@LaunchedEffect
        val map = googleMap ?: return@LaunchedEffect
        overlayState.rallyPolyline?.remove()
        overlayState.rallyPolyline = null
        if (navRoutePoints.isEmpty() && rallyPathPoints.size >= 2) {
            overlayState.rallyPolyline = map.addPolyline(
                PolylineOptions()
                    .addAll(rallyPathPoints.map { LatLng(it.lat, it.lon) })
                    .color(Color.parseColor("#88F59E0B"))
                    .width(7f)
                    .startCap(RoundCap())
                    .endCap(RoundCap())
                    .jointType(JointType.ROUND)
                    .zIndex(9f),
            )
        }
    }

    // 6. Single-clock 60 FPS Choreographer lockstep loop (completely suspended while map is occluded)
    DisposableEffect(googleMap, mapView, renderPaused) {
        val map = googleMap
        if (map == null || renderPaused) {
            onDispose { }
        } else {
            val choreographer = Choreographer.getInstance()
            val frameCallback = object : Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    choreographer.postFrameCallback(this)

                    val pose = controller.samplePoseAt(frameTimeNanos) ?: return
                    val state = latestState
                    val layout = latestLayout

                    if (freePanMode && (System.currentTimeMillis() - lastUserGestureMs) > 10_000L) {
                        freePanMode = false
                        onFreePanChanged(false)
                    }

                    val driverLatLng = LatLng(pose.position.lat, pose.position.lon)

                    // 6a. Driver Car Puck (in-place update, flat-rotated to bearing)
                    val puckSig = "${(pose.position.lat * 1e6).toLong()}|${(pose.position.lon * 1e6).toLong()}|${(pose.bearingDeg * 10).toInt()}"
                    if (puckSig != overlayState.lastPuckSig) {
                        overlayState.lastPuckSig = puckSig
                        val existing = overlayState.driverMarker
                        if (existing == null) {
                            overlayState.driverMarker = map.addMarker(
                                MarkerOptions()
                                    .position(driverLatLng)
                                    .rotation(pose.bearingDeg.toFloat())
                                    .flat(true)
                                    .anchor(0.5f, 0.5f)
                                    .icon(overlayState.driverArrowIcon())
                                    .zIndex(30f),
                            )
                        } else {
                            existing.position = driverLatLng
                            existing.rotation = pose.bearingDeg.toFloat()
                        }
                    }

                    // 6b. Concentric Range Rings (updated in place via circle.center!)
                    val radii = if (state.showRangeRings) state.rangeRingDistancesMeters else emptyList()
                    val ringStrokeColor = if (state.darkTheme) {
                        Color.argb(105, 56, 189, 248)
                    } else {
                        Color.argb(125, 2, 132, 199)
                    }
                    val ringsConfigSig = "${radii.joinToString(",")}|$ringStrokeColor"
                    if (ringsConfigSig != overlayState.lastRingsConfigSig) {
                        overlayState.lastRingsConfigSig = ringsConfigSig
                        overlayState.rangeCircles.forEach { it.remove() }
                        overlayState.rangeCircles.clear()
                        for (r in radii) {
                            overlayState.rangeCircles += map.addCircle(
                                CircleOptions()
                                    .center(driverLatLng)
                                    .radius(r)
                                    .strokeColor(ringStrokeColor)
                                    .strokeWidth(3.2f)
                                    .strokePattern(listOf(Dash(16f), Gap(12f)))
                                    .fillColor(Color.TRANSPARENT)
                                    .zIndex(8f),
                            )
                        }
                        overlayState.lastRingsCenterSig = ""
                    }
                    val centerSig = "${(pose.position.lat * 1e5).toLong()}|${(pose.position.lon * 1e5).toLong()}"
                    if (centerSig != overlayState.lastRingsCenterSig && overlayState.rangeCircles.isNotEmpty()) {
                        overlayState.lastRingsCenterSig = centerSig
                        overlayState.rangeCircles.forEach { it.center = driverLatLng }
                    }

                    // 6c. Spatial Threats / Police / Cameras / Aircraft Markers (exclude ego-pinned radar/laser bogeys)
                    val spatialThreats = state.activeThreats.filter { it.isSpatialMapThreat }
                    val threatsSig = spatialThreats.joinToString("|") {
                        "${it.id}:${it.kind}:${(it.position.lat * 1e5).toLong()}:${(it.position.lon * 1e5).toLong()}:${it.severity}:${it.muted}"
                    }
                    if (threatsSig != overlayState.lastThreatsSig) {
                        overlayState.lastThreatsSig = threatsSig
                        val activeIds = HashSet<String>(spatialThreats.size)
                        for (t in spatialThreats) {
                            if (!t.position.isValid()) continue
                            activeIds.add(t.id)
                            val pos = LatLng(t.position.lat, t.position.lon)
                            val icon = overlayState.threatIconFor(t.kind, t.severity, t.muted)
                            val existing = overlayState.threatMarkers[t.id]
                            if (existing == null) {
                                map.addMarker(
                                    MarkerOptions()
                                        .position(pos)
                                        .title(t.title)
                                        .snippet(t.subtitle)
                                        .icon(icon)
                                        .anchor(0.5f, 0.5f)
                                        .zIndex(if (t.muted) 19f else 22f),
                                )?.let { overlayState.threatMarkers[t.id] = it }
                            } else {
                                existing.position = pos
                                existing.title = t.title
                                existing.snippet = t.subtitle
                                existing.setIcon(icon)
                                existing.zIndex = if (t.muted) 19f else 22f
                            }
                        }
                        val staleIds = overlayState.threatMarkers.keys.filter { it !in activeIds }
                        for (id in staleIds) {
                            overlayState.threatMarkers.remove(id)?.remove()
                        }
                    }

                    // 6d. Rally Co-Pilot Turn Arrows & Sign Markers
                    val rallyNow = latestRallyCallouts
                    val speedBucket = pose.speedMph.toInt()
                    val rallySig = if (rallyNow.isEmpty()) {
                        "EMPTY"
                    } else {
                        "$speedBucket|" + rallyNow.joinToString("|") {
                            "${it.id}:${it.advisorySpeedMph}:${it.entryBearingDeg.toInt()}"
                        }
                    }
                    if (rallySig != overlayState.lastRallySig) {
                        overlayState.lastRallySig = rallySig
                        overlayState.rallyMarkers.forEach { it.remove() }
                        overlayState.rallyMarkers.clear()
                        for (c in rallyNow) {
                            if (!c.position.isValid()) continue
                            if (c.category == RallyCalloutCategory.CURVE) {
                                val bucket = RallyPacenoteEngine.classifyTurnAngleBucket(c)
                                val tier = RallyPacenoteEngine.evaluateTurnSpeedTier(pose.speedMph, c)
                                val icon = overlayState.rallyArrowIcon(c.direction, bucket, tier)
                                map.addMarker(
                                    MarkerOptions()
                                        .position(LatLng(c.position.lat, c.position.lon))
                                        .icon(icon)
                                        .rotation(c.entryBearingDeg.toFloat())
                                        .flat(true)
                                        .anchor(0.5f, 0.5f)
                                        .zIndex(18f),
                                )?.let { overlayState.rallyMarkers += it }
                            } else {
                                val signColor = when (c.signKind) {
                                    RallySignKind.STOP_SIGN -> Color.parseColor("#EF4444")
                                    RallySignKind.TRAFFIC_SIGNAL, RallySignKind.RAIL_CROSSING -> Color.parseColor("#F97316")
                                    else -> Color.parseColor("#FACC15")
                                }
                                map.addMarker(
                                    MarkerOptions()
                                        .position(LatLng(c.position.lat, c.position.lon))
                                        .icon(overlayState.dotIcon(signColor, 18))
                                        .anchor(0.5f, 0.5f)
                                        .zIndex(17f),
                                )?.let { overlayState.rallyMarkers += it }
                            }
                        }
                    }

                    // 6e. True Visible-Viewport Camera Lockstep
                    if (!freePanMode && mapView.width > 0 && mapView.height > 0) {
                        val innerLeftDp = (layout.leftInsetDp - latestViewStartOffsetDp).coerceAtLeast(0f)
                        val insetsPx = SafeInsetsPx(
                            left = innerLeftDp * density,
                            top = layout.topInsetDp * density,
                            right = layout.rightInsetDp * density,
                            bottom = layout.bottomInsetDp * density,
                        )
                        val effectiveZoomDelta = latestZoomDelta + latestZoomBias
                        val googleTiltCap = latestMapTilt.toDouble().coerceIn(0.0, 67.5)
                        val baseSolved = ViewportCenteringSolver.solveCamera(
                            viewportWidthPx = mapView.width.toDouble(),
                            viewportHeightPx = mapView.height.toDouble(),
                            density = density,
                            safeInsetsPx = insetsPx,
                            pose = pose,
                            config = ViewportCameraConfig(tiltDeg = googleTiltCap),
                        )

                        // Google Maps SDK for Android enforces two strict zoom thresholds:
                        //  1) Full 67.5 deg deep 3D cockpit tilt requires googleZoom >= 15.5 (below 15.5, Google clamps tilt down to 45 deg).
                        //  2) Extruded 3D buildings only render when googleZoom >= 16.0.
                        // Compute a speed-adaptive Google auto-zoom that preserves deep 67.5 deg tilt and continuous
                        // 3D buildings from city (17.0) through highway (16.05), while manual +/- zoom always overrides freely.
                        val baseGoogleZoom = baseSolved.zoom + 1.0
                        val targetAutoGoogleZoom = when {
                            state.buildings3dEnabled -> {
                                val speedFrac = ((pose.speedMph - 25.0) / 50.0).coerceIn(0.0, 1.0)
                                val desired3dZoom = 17.0 - (0.95 * speedFrac) // 17.0 city -> 16.05 highway (>=16.0 for 3D + 67.5 deg tilt)
                                maxOf(baseGoogleZoom, desired3dZoom)
                            }
                            googleTiltCap >= 52.0 -> {
                                // Keep googleZoom >= 15.6 so Google Maps never flattens user's deep cockpit tilt
                                maxOf(baseGoogleZoom, 15.6)
                            }
                            else -> baseGoogleZoom
                        }
                        val desiredGoogleZoom = (targetAutoGoogleZoom + effectiveZoomDelta).coerceIn(11.5, 19.5)
                        val desiredMapLibreZoom = (desiredGoogleZoom - 1.0).coerceIn(10.5, 18.5)

                        // Re-solve camera target at the exact final zoom so forward look-ahead shift stays proportional
                        // and the car puck remains locked at ~68% down the unobstructed viewport at every zoom!
                        val solved = if (abs(desiredMapLibreZoom - baseSolved.zoom) > 0.02) {
                            ViewportCenteringSolver.solveCamera(
                                viewportWidthPx = mapView.width.toDouble(),
                                viewportHeightPx = mapView.height.toDouble(),
                                density = density,
                                safeInsetsPx = insetsPx,
                                pose = pose,
                                config = ViewportCameraConfig(
                                    tiltDeg = googleTiltCap,
                                    manualZoomOverride = desiredMapLibreZoom,
                                    maxZoom = 18.5,
                                ),
                            )
                        } else {
                            baseSolved
                        }
                        val googleZoom = (solved.zoom + 1.0).coerceIn(11.5, 19.5).toFloat()
                        val googleTilt = solved.tiltDeg.coerceIn(0.0, 67.5).toFloat()
                        val padL = solved.paddingLeftPx.toInt()
                        val padT = solved.paddingTopPx.toInt()
                        val padR = solved.paddingRightPx.toInt()
                        val padB = solved.paddingBottomPx.toInt()

                        val padSig = "$padL|$padT|$padR|$padB"
                        if (padSig != overlayState.lastPaddingSig) {
                            overlayState.lastPaddingSig = padSig
                            map.setPadding(padL, padT, padR, padB)
                        }

                        val camSig = "${(solved.target.lat * 1e6).toLong()}|${(solved.target.lon * 1e6).toLong()}|${(googleZoom * 200).toInt()}|${(solved.bearingDeg * 10).toInt()}|${(googleTilt * 10).toInt()}|$padSig"
                        if (camSig != overlayState.lastCamSig) {
                            overlayState.lastCamSig = camSig
                            val camPos = CameraPosition.Builder()
                                .target(LatLng(solved.target.lat, solved.target.lon))
                                .zoom(googleZoom)
                                .bearing(solved.bearingDeg.toFloat())
                                .tilt(googleTilt)
                                .build()
                            map.moveCamera(CameraUpdateFactory.newCameraPosition(camPos))
                        }
                    }
                }
            }
            choreographer.postFrameCallback(frameCallback)
            onDispose {
                choreographer.removeFrameCallback(frameCallback)
            }
        }
    }

    Box(modifier = modifier) {
        AndroidView(
            factory = {
                mapView.getMapAsync { map ->
                    map.uiSettings.apply {
                        isCompassEnabled = false
                        isMyLocationButtonEnabled = false
                        isMapToolbarEnabled = false
                        isZoomControlsEnabled = false
                        isRotateGesturesEnabled = true
                        isTiltGesturesEnabled = true
                        isIndoorLevelPickerEnabled = false
                    }
                    map.setOnCameraMoveStartedListener { reason ->
                        if (reason == GoogleMap.OnCameraMoveStartedListener.REASON_GESTURE) {
                            freePanMode = true
                            lastUserGestureMs = System.currentTimeMillis()
                            onFreePanChanged(true)
                        }
                    }
                    map.setOnMapLongClickListener { latLng ->
                        latestOnMapLongPress(GeoPoint(latLng.latitude, latLng.longitude))
                    }
                    map.moveCamera(
                        CameraUpdateFactory.newCameraPosition(
                            CameraPosition.Builder()
                                .target(LatLng(39.8283, -98.5795))
                                .zoom(5.2f)
                                .build(),
                        ),
                    )
                    googleMap = map
                }
                mapView
            },
            modifier = Modifier
                .fillMaxSize()
                .padding(start = mapViewStartOffsetDp.dp),
        )
        if (mapViewStartOffsetDp > 0f) {
            // Mask the strip of MapView tucked behind the left tactical rail (or AR split pane)
            // so the translucent rail sees a seamless uniform cockpit backdrop with zero vertical seam.
            val railBackdropWidthDp = if (layoutSpec.leftInsetDp > layoutSpec.railWidthDp + 10f) {
                (layoutSpec.leftInsetDp - 6f).coerceAtLeast(0f)
            } else {
                (layoutSpec.railWidthDp + 4f).coerceAtLeast(0f)
            }
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .width(railBackdropWidthDp.dp)
                    .background(ComposeColor.Black),
            )
        }
    }
}

private class GoogleHudOverlayState {
    val tileHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    var terrainOverlay: TileOverlay? = null
    var terrainKey: String = ""
    var weatherOverlay: TileOverlay? = null
    var weatherKey: String = ""
    var heatmapOverlay: TileOverlay? = null
    var heatmapKey: String = ""
    val routePolylines = mutableListOf<Polyline>()
    var destMarker: Marker? = null
    var rallyPolyline: Polyline? = null
    val rallyMarkers = mutableListOf<Marker>()
    var driverMarker: Marker? = null
    val rangeCircles = mutableListOf<Circle>()
    val threatMarkers = HashMap<String, Marker>()

    var appliedStyleModeKey: String = ""
    var lastPuckSig = ""
    var lastRingsConfigSig = ""
    var lastRingsCenterSig = ""
    var lastThreatsSig = ""
    var lastRallySig = ""
    var lastPaddingSig = ""
    var lastCamSig = ""

    fun invalidateFrameSignatures() {
        lastPuckSig = ""
        lastRingsCenterSig = ""
        lastThreatsSig = ""
        lastRallySig = ""
        lastPaddingSig = ""
        lastCamSig = ""
    }

    private var cachedDriverIcon: BitmapDescriptor? = null
    private var cachedDestIcon: BitmapDescriptor? = null
    private val cachedThreatIcons = HashMap<String, BitmapDescriptor>()
    private val cachedDotIcons = HashMap<String, BitmapDescriptor>()
    private val cachedRallyIcons = HashMap<String, BitmapDescriptor>()

    fun driverArrowIcon(): BitmapDescriptor {
        cachedDriverIcon?.let { return it }
        val icon = BitmapDescriptorFactory.fromBitmap(createGoogleDriverArrowBitmap())
        cachedDriverIcon = icon
        return icon
    }

    fun destIcon(): BitmapDescriptor {
        cachedDestIcon?.let { return it }
        val icon = BitmapDescriptorFactory.fromBitmap(createCircularBadgeBitmap(Color.parseColor("#22C55E"), 32))
        cachedDestIcon = icon
        return icon
    }

    fun threatIconFor(kind: ThreatKind, severity: ThreatSeverity, muted: Boolean): BitmapDescriptor {
        val key = "${kind.name}_${severity.name}_$muted"
        cachedThreatIcons[key]?.let { return it }
        val icon = BitmapDescriptorFactory.fromBitmap(createTacticalThreatBadgeBitmap(kind, severity, muted))
        cachedThreatIcons[key] = icon
        return icon
    }

    fun dotIcon(color: Int, sizePx: Int): BitmapDescriptor {
        val key = "${color}_$sizePx"
        cachedDotIcons[key]?.let { return it }
        val icon = BitmapDescriptorFactory.fromBitmap(createCircularBadgeBitmap(color, sizePx))
        cachedDotIcons[key] = icon
        return icon
    }

    fun rallyArrowIcon(
        dir: com.openradar.core.engine.rally.RallyTurnDirection,
        bucket: com.openradar.core.engine.rally.RallyTurnAngleBucket,
        tier: com.openradar.core.engine.rally.RallyTurnSpeedTier,
    ): BitmapDescriptor {
        val key = RallyPacenoteEngine.buildTurnArrowIconId(dir, bucket, tier)
        cachedRallyIcons[key]?.let { return it }
        val bmp = RallyTurnArrowRenderer.createArrowBitmap(dir, bucket, RallyTurnArrowRenderer.androidColorFor(tier), sizePx = 56)
        val icon = BitmapDescriptorFactory.fromBitmap(bmp)
        cachedRallyIcons[key] = icon
        return icon
    }

    fun clearAll() {
        terrainOverlay?.remove()
        terrainOverlay = null
        weatherOverlay?.remove()
        weatherOverlay = null
        heatmapOverlay?.remove()
        heatmapOverlay = null
        routePolylines.forEach { it.remove() }
        routePolylines.clear()
        destMarker?.remove()
        destMarker = null
        rallyPolyline?.remove()
        rallyPolyline = null
        rallyMarkers.forEach { it.remove() }
        rallyMarkers.clear()
        driverMarker?.remove()
        driverMarker = null
        rangeCircles.forEach { it.remove() }
        rangeCircles.clear()
        threatMarkers.values.forEach { it.remove() }
        threatMarkers.clear()
    }
}

/**
 * Overzoom-capable XYZ TileProvider for Google Maps SDK.
 * Fetches tiles natively up to [maxNativeZoom] (e.g. IEM NEXRAD z12 or RainViewer z7) and
 * seamlessly crops & upscales the parent tile quadrant at higher highway driving zoom levels.
 */
private class OverzoomXyzTileProvider(
    private val urlTemplate: String,
    private val maxNativeZoom: Int,
    private val client: OkHttpClient,
) : TileProvider {

    override fun getTile(x: Int, y: Int, zoom: Int): Tile {
        if (zoom < 1 || x < 0 || y < 0) return TileProvider.NO_TILE
        return runCatching {
            if (zoom <= maxNativeZoom) {
                val bytes = fetchRawTile(zoom, x, y) ?: return TileProvider.NO_TILE
                Tile(TILE_SIZE, TILE_SIZE, bytes)
            } else {
                val dz = (zoom - maxNativeZoom).coerceAtMost(8)
                val factor = 1 shl dz
                val parentX = x shr dz
                val parentY = y shr dz
                val parentBytes = fetchRawTile(maxNativeZoom, parentX, parentY) ?: return TileProvider.NO_TILE
                val srcBmp = BitmapFactory.decodeByteArray(parentBytes, 0, parentBytes.size)
                    ?: return TileProvider.NO_TILE
                try {
                    val subX = x - (parentX shl dz)
                    val subY = y - (parentY shl dz)
                    val cellW = (srcBmp.width.toFloat() / factor).coerceAtLeast(1f)
                    val cellH = (srcBmp.height.toFloat() / factor).coerceAtLeast(1f)
                    val left = (subX * cellW).toInt().coerceIn(0, srcBmp.width - 1)
                    val top = (subY * cellH).toInt().coerceIn(0, srcBmp.height - 1)
                    val right = ((subX + 1) * cellW).toInt().coerceIn(left + 1, srcBmp.width)
                    val bottom = ((subY + 1) * cellH).toInt().coerceIn(top + 1, srcBmp.height)

                    val outBmp = Bitmap.createBitmap(TILE_SIZE, TILE_SIZE, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(outBmp)
                    val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                    canvas.drawBitmap(srcBmp, Rect(left, top, right, bottom), Rect(0, 0, TILE_SIZE, TILE_SIZE), paint)
                    val baos = ByteArrayOutputStream()
                    outBmp.compress(Bitmap.CompressFormat.PNG, 90, baos)
                    outBmp.recycle()
                    Tile(TILE_SIZE, TILE_SIZE, baos.toByteArray())
                } finally {
                    srcBmp.recycle()
                }
            }
        }.getOrElse { TileProvider.NO_TILE }
    }

    private fun fetchRawTile(z: Int, x: Int, y: Int): ByteArray? {
        val url = urlTemplate
            .replace("{z}", z.toString())
            .replace("{x}", x.toString())
            .replace("{y}", y.toString())
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "OpenRadar-Android/1.3")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            return resp.body?.bytes()?.takeIf { it.isNotEmpty() }
        }
    }

    companion object {
        private const val TILE_SIZE = 256
    }
}

/**
 * Real-time AWS Terrarium DEM -> alpha-transparent 3D Shaded-Relief TileProvider for Google Maps SDK.
 * Caches rendered relief bitmaps in a bounded LRU map and smoothly bilinear-overzooms z14 DEM tiles
 * up to z19 so 3D mountain ridges stay crisp at cockpit driving zoom (16.0–17.5).
 */
private class TerrariumHillshadeTileProvider(
    private val urlTemplate: String,
    private val darkTheme: Boolean,
    private val maxNativeZoom: Int,
    private val client: OkHttpClient,
) : TileProvider {

    private val renderedCacheLock = Any()
    private val renderedCache = object : LinkedHashMap<String, ByteArray>(96, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean =
            size > 96
    }

    override fun getTile(x: Int, y: Int, zoom: Int): Tile {
        if (zoom < 3 || x < 0 || y < 0) return TileProvider.NO_TILE
        return runCatching {
            val cacheKey = "$zoom/$x/$y"
            synchronized(renderedCacheLock) {
                renderedCache[cacheKey]?.let { return Tile(TILE_SIZE, TILE_SIZE, it) }
            }

            val pngBytes = if (zoom <= maxNativeZoom) {
                renderNativeTilePng(zoom, x, y)
            } else {
                val dz = (zoom - maxNativeZoom).coerceAtMost(6)
                val factor = 1 shl dz
                val parentX = x shr dz
                val parentY = y shr dz
                val parentKey = "$maxNativeZoom/$parentX/$parentY"
                val parentPng = synchronized(renderedCacheLock) { renderedCache[parentKey] }
                    ?: renderNativeTilePng(maxNativeZoom, parentX, parentY)?.also { bytes ->
                        synchronized(renderedCacheLock) { renderedCache[parentKey] = bytes }
                    }
                    ?: return TileProvider.NO_TILE

                val srcBmp = BitmapFactory.decodeByteArray(parentPng, 0, parentPng.size)
                    ?: return TileProvider.NO_TILE
                try {
                    val subX = x - (parentX shl dz)
                    val subY = y - (parentY shl dz)
                    val cellW = (srcBmp.width.toFloat() / factor).coerceAtLeast(1f)
                    val cellH = (srcBmp.height.toFloat() / factor).coerceAtLeast(1f)
                    val left = (subX * cellW).toInt().coerceIn(0, srcBmp.width - 1)
                    val top = (subY * cellH).toInt().coerceIn(0, srcBmp.height - 1)
                    val right = ((subX + 1) * cellW).toInt().coerceIn(left + 1, srcBmp.width)
                    val bottom = ((subY + 1) * cellH).toInt().coerceIn(top + 1, srcBmp.height)

                    val outBmp = Bitmap.createBitmap(TILE_SIZE, TILE_SIZE, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(outBmp)
                    val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                    canvas.drawBitmap(srcBmp, Rect(left, top, right, bottom), Rect(0, 0, TILE_SIZE, TILE_SIZE), paint)
                    val baos = ByteArrayOutputStream()
                    outBmp.compress(Bitmap.CompressFormat.PNG, 90, baos)
                    outBmp.recycle()
                    baos.toByteArray()
                } finally {
                    srcBmp.recycle()
                }
            } ?: return TileProvider.NO_TILE

            synchronized(renderedCacheLock) { renderedCache[cacheKey] = pngBytes }
            Tile(TILE_SIZE, TILE_SIZE, pngBytes)
        }.getOrElse { TileProvider.NO_TILE }
    }

    private fun renderNativeTilePng(z: Int, x: Int, y: Int): ByteArray? {
        val url = urlTemplate
            .replace("{z}", z.toString())
            .replace("{x}", x.toString())
            .replace("{y}", y.toString())
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "OpenRadar-Android/1.3")
            .build()
        val rawDemBytes = client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            resp.body?.bytes()?.takeIf { it.isNotEmpty() }
        } ?: return null

        val demBmp = BitmapFactory.decodeByteArray(rawDemBytes, 0, rawDemBytes.size) ?: return null
        return try {
            val w = demBmp.width
            val h = demBmp.height
            val rawPixels = IntArray(w * h)
            demBmp.getPixels(rawPixels, 0, w, 0, 0, w, h)
            val shaded = TerrariumHillshadeRenderer.renderHillshadeArgb(
                terrariumArgb = rawPixels,
                width = w,
                height = h,
                zoom = z,
                tileY = y,
                darkTheme = darkTheme,
            )
            val outBmp = Bitmap.createBitmap(shaded, w, h, Bitmap.Config.ARGB_8888)
            val baos = ByteArrayOutputStream()
            outBmp.compress(Bitmap.CompressFormat.PNG, 90, baos)
            outBmp.recycle()
            baos.toByteArray()
        } finally {
            demBmp.recycle()
        }
    }

    companion object {
        private const val TILE_SIZE = 256
    }
}

private fun createGoogleDriverArrowBitmap(): Bitmap {
    val size = 64
    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val c = Canvas(bmp)
    val cx = size / 2f
    val cy = size / 2f

    val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(72, 0, 212, 255)
        style = Paint.Style.FILL
    }
    c.drawCircle(cx, cy, 28f, haloPaint)

    val path = Path().apply {
        moveTo(cx, 8f)
        lineTo(size - 12f, size - 10f)
        lineTo(cx, size - 20f)
        lineTo(12f, size - 10f)
        close()
    }
    val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 4.2f
        strokeJoin = Paint.Join.ROUND
    }
    val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00D4FF")
        style = Paint.Style.FILL
    }
    c.drawPath(path, strokePaint)
    c.drawPath(path, fillPaint)
    return bmp
}

private fun createTacticalThreatBadgeBitmap(
    kind: ThreatKind,
    severity: ThreatSeverity,
    muted: Boolean,
): Bitmap {
    val sizePx = if (muted) 36 else 44
    val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    val c = Canvas(bmp)
    val cx = sizePx / 2f
    val cy = sizePx / 2f
    val r = cx - 2f

    val baseFill = when (kind) {
        ThreatKind.POLICE -> Color.parseColor("#2563EB") // Iconic police blue
        ThreatKind.ACCIDENT -> Color.parseColor("#DC2626") // High-contrast crash red
        ThreatKind.CAMERA -> Color.parseColor("#7C3AED") // Enforcement camera violet
        ThreatKind.ALPR -> Color.parseColor("#0891B2") // ALPR cyan
        ThreatKind.AIRCRAFT -> Color.parseColor("#0284C7") // Patrol aircraft sky blue
        ThreatKind.STOPPED_VEHICLE,
        ThreatKind.OBJECT_ON_ROAD,
        ThreatKind.ANIMAL,
        ThreatKind.POTHOLE,
        ThreatKind.HAZARD,
        -> Color.parseColor("#D97706") // Amber hazard
        else -> when (severity) {
            ThreatSeverity.CRITICAL -> Color.parseColor("#EF4444")
            ThreatSeverity.HIGH -> Color.parseColor("#F97316")
            ThreatSeverity.MEDIUM -> Color.parseColor("#EAB308")
            ThreatSeverity.ADVISORY -> Color.parseColor("#38BDF8")
        }
    }
    val ringColor = when {
        muted -> Color.argb(215, 226, 232, 240)
        kind == ThreatKind.POLICE && severity == ThreatSeverity.HIGH -> Color.parseColor("#EF4444")
        else -> Color.WHITE
    }
    val alpha = if (muted) 210 else 255
    val fillWithAlpha = Color.argb(alpha, Color.red(baseFill), Color.green(baseFill), Color.blue(baseFill))

    val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(if (muted) 95 else 155, 0, 0, 0)
        style = Paint.Style.FILL
    }
    c.drawCircle(cx, cy + 1.5f, r, shadow)

    val outer = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ringColor
        style = Paint.Style.FILL
    }
    c.drawCircle(cx, cy, r, outer)

    val inner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = fillWithAlpha
        style = Paint.Style.FILL
    }
    c.drawCircle(cx, cy, (r - if (muted) 2.6f else 3.4f).coerceAtLeast(6f), inner)

    val glyph = when (kind) {
        ThreatKind.POLICE -> "P"
        ThreatKind.ACCIDENT -> "!"
        ThreatKind.CAMERA -> "C"
        ThreatKind.ALPR -> "A"
        ThreatKind.AIRCRAFT -> "✈"
        ThreatKind.STOPPED_VEHICLE -> "S"
        ThreatKind.POTHOLE -> "O"
        ThreatKind.ANIMAL -> "D"
        else -> "!"
    }
    val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(if (muted) 235 else 255, 255, 255, 255)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = sizePx * 0.50f
    }
    val fm = textPaint.fontMetrics
    val textY = cy - (fm.ascent + fm.descent) / 2f
    c.drawText(glyph, cx, textY, textPaint)
    return bmp
}

private fun createCircularBadgeBitmap(fillColor: Int, sizePx: Int): Bitmap {
    val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    val c = Canvas(bmp)
    val r = sizePx / 2f
    val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = fillColor
        style = Paint.Style.FILL
    }
    c.drawCircle(r, r, r - 1f, stroke)
    c.drawCircle(r, r, (r - 4f).coerceAtLeast(3f), fill)
    return bmp
}
