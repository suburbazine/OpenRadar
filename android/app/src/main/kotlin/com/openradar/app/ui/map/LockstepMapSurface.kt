package com.openradar.app.ui.map

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.Choreographer
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.openradar.app.engine.RadarEngineController
import com.openradar.core.engine.geojson.HudGeoJsonBuilder
import com.openradar.core.engine.model.EngineState
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.rally.RallyCallout
import com.openradar.core.engine.viewport.HudLayoutSpec
import com.openradar.core.engine.viewport.SafeInsetsPx
import com.openradar.core.engine.viewport.ViewportCameraConfig
import com.openradar.core.engine.viewport.ViewportCenteringSolver
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.HillshadeLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.RasterLayer
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.android.style.sources.RasterDemSource
import org.maplibre.android.style.sources.RasterSource
import org.maplibre.android.style.sources.TileSet

/**
 * 60 FPS Lockstep MapLibre OpenGL ES map surface.
 *
 * Driven by a single Choreographer vsync callback so camera movement, car puck icon,
 * concentric GPU range rings, and threat markers update in exact lockstep on every frame
 * with zero 200ms drop throttling and zero Binder-IPC circle recreation flicker.
 */
@Composable
fun LockstepMapSurface(
    controller: RadarEngineController,
    engineState: EngineState,
    layoutSpec: HudLayoutSpec,
    styleUri: String,
    terrainUrl: String?,
    satelliteTerrainUrl: String? = null,
    weatherTileUrl: String?,
    weatherMaxZoom: Int,
    weatherOpacity: Float = 0.60f,
    heatmapUrl: String?,
    heatmapOpacity: Float,
    mapTiltDeg: Float = 60f,
    zoomBias: Float = 0f,
    navRoutePoints: List<GeoPoint> = emptyList(),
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
    val latestZoomDelta by rememberUpdatedState(manualZoomDelta)
    val latestTerrainUrl by rememberUpdatedState(terrainUrl)
    val latestSatelliteTerrainUrl by rememberUpdatedState(satelliteTerrainUrl)
    val latestWeatherUrl by rememberUpdatedState(weatherTileUrl)
    val latestWeatherMaxZoom by rememberUpdatedState(weatherMaxZoom)
    val latestWeatherOpacity by rememberUpdatedState(weatherOpacity)
    val latestHeatmapUrl by rememberUpdatedState(heatmapUrl)
    val latestHeatmapOpacity by rememberUpdatedState(heatmapOpacity)
    val latestMapTilt by rememberUpdatedState(mapTiltDeg)
    val latestZoomBias by rememberUpdatedState(zoomBias)
    val latestNavRoute by rememberUpdatedState(navRoutePoints)
    val latestNavDest by rememberUpdatedState(navDestination)
    val latestNavDestName by rememberUpdatedState(navDestinationName)
    val latestRallyPath by rememberUpdatedState(rallyPathPoints)
    val latestRallyCallouts by rememberUpdatedState(rallyCallouts)
    val latestOnMapLongPress by rememberUpdatedState(onMapLongPress)
    val latestRenderPaused by rememberUpdatedState(renderPaused)

    var mapLibreMap by remember { mutableStateOf<MapLibreMap?>(null) }
    var freePanMode by remember { mutableStateOf(false) }
    var lastUserGestureMs by remember { mutableStateOf(0L) }
    var loadedStyleUri by remember { mutableStateOf<String?>(null) }
    var styleReadyNonce by remember { mutableStateOf(0) }
    var lastThreatsSig by remember { mutableStateOf("") }
    var lastRallySig by remember { mutableStateOf("") }
    var activeWeatherSourceId by remember { mutableStateOf<String?>(null) }
    var lastPuckSig by remember { mutableStateOf("") }
    var lastRingsSig by remember { mutableStateOf("") }
    var lastCamSig by remember { mutableStateOf("") }

    val mapView = remember {
        MapView(context).apply {
            onCreate(null)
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

            fun sync(targetStart: Boolean, targetResume: Boolean, hideView: Boolean) {
                if (destroyed) return
                val wantStart = targetStart
                val wantResume = targetStart && targetResume
                if (!wantResume && resumed) {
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
                    lastPuckSig = ""
                    lastRingsSig = ""
                    lastThreatsSig = ""
                    lastRallySig = ""
                    lastCamSig = ""
                }
            }

            fun destroy() {
                if (destroyed) return
                sync(targetStart = false, targetResume = false, hideView = true)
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

    LaunchedEffect(renderPaused, hostStarted, hostResumed) {
        val active = !renderPaused
        lifecycleGate.sync(
            targetStart = hostStarted && active,
            targetResume = hostResumed && active,
            hideView = renderPaused,
        )
    }

    DisposableEffect(lifecycleOwner, mapView) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    hostStarted = true
                    val active = !latestRenderPaused
                    lifecycleGate.sync(active, hostResumed && active, latestRenderPaused)
                }
                Lifecycle.Event.ON_RESUME -> {
                    hostStarted = true
                    hostResumed = true
                    val active = !latestRenderPaused
                    lifecycleGate.sync(active, active, latestRenderPaused)
                }
                Lifecycle.Event.ON_PAUSE -> {
                    hostResumed = false
                    lifecycleGate.sync(hostStarted && !latestRenderPaused, false, latestRenderPaused)
                }
                Lifecycle.Event.ON_STOP -> {
                    hostResumed = false
                    hostStarted = false
                    lifecycleGate.sync(false, false, latestRenderPaused)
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
            lifecycleGate.destroy()
        }
    }

    // Reload base style ONLY when Day/Night, basemap URL, terrain, or heatmap changes
    // (Weather radar hot-swaps in-place without tearing down the GL style!)
    LaunchedEffect(
        mapLibreMap,
        renderPaused,
        styleUri,
        engineState.darkTheme,
        engineState.terrainOverlayEnabled,
        terrainUrl,
        satelliteTerrainUrl,
        engineState.heatmapOverlayEnabled,
        heatmapUrl,
    ) {
        if (renderPaused) return@LaunchedEffect
        val map = mapLibreMap ?: return@LaunchedEffect
        val targetKey = listOf(
            styleUri,
            engineState.darkTheme,
            engineState.terrainOverlayEnabled,
            terrainUrl,
            satelliteTerrainUrl,
            engineState.heatmapOverlayEnabled,
            heatmapUrl,
        ).joinToString("|")
        if (loadedStyleUri == targetKey) return@LaunchedEffect
        loadedStyleUri = targetKey

        map.setStyle(Style.Builder().fromUri(styleUri)) { style ->
            style.getLayer(LAYER_BUILDINGS_3D)?.setProperties(
                PropertyFactory.visibility(if (latestState.buildings3dEnabled) Property.VISIBLE else Property.NONE),
            )
            activeWeatherSourceId = installHudLayers(
                style = style,
                darkTheme = latestState.darkTheme,
                terrainEnabled = latestState.terrainOverlayEnabled,
                terrainUrl = latestTerrainUrl,
                satelliteTerrainUrl = latestSatelliteTerrainUrl,
                weatherEnabled = latestState.weatherOverlayEnabled,
                weatherUrl = latestWeatherUrl,
                weatherMaxZoom = latestWeatherMaxZoom,
                weatherOpacity = latestWeatherOpacity,
                heatmapUrl = if (latestState.heatmapOverlayEnabled) latestHeatmapUrl else null,
                heatmapOpacity = latestHeatmapOpacity,
            )
            style.getSourceAs<GeoJsonSource>(SRC_NAV_ROUTE)
                ?.setGeoJson(HudGeoJsonBuilder.buildLineStringGeoJson(latestNavRoute))
            style.getSourceAs<GeoJsonSource>(SRC_NAV_DEST)
                ?.setGeoJson(HudGeoJsonBuilder.buildDestinationPinGeoJson(latestNavDest, latestNavDestName))
            style.getSourceAs<GeoJsonSource>(SRC_RALLY_PATH)
                ?.setGeoJson(HudGeoJsonBuilder.buildLineStringGeoJson(if (latestNavRoute.isEmpty()) latestRallyPath else emptyList()))
            style.getSourceAs<GeoJsonSource>(SRC_RALLY_CALLOUTS)
                ?.setGeoJson(HudGeoJsonBuilder.buildRallyCalloutsGeoJson(latestRallyCallouts))
            lastThreatsSig = ""
            lastPuckSig = ""
            lastRingsSig = ""
            lastCamSig = ""
            styleReadyNonce++
        }
    }

    // Hot-swap Weather Radar source & layer in-place with a fresh source ID so MapLibre
    // always fetches & repaints updated radar frames even while completely parked!
    LaunchedEffect(
        mapLibreMap,
        renderPaused,
        styleReadyNonce,
        engineState.weatherOverlayEnabled,
        weatherTileUrl,
        weatherMaxZoom,
    ) {
        if (renderPaused) return@LaunchedEffect
        val map = mapLibreMap ?: return@LaunchedEffect
        val st = map.style ?: return@LaunchedEffect
        if (!st.isFullyLoaded) return@LaunchedEffect
        activeWeatherSourceId = syncWeatherLayer(
            style = st,
            previousSourceId = activeWeatherSourceId,
            weatherEnabled = engineState.weatherOverlayEnabled,
            weatherUrl = weatherTileUrl,
            weatherMaxZoom = weatherMaxZoom,
            weatherOpacity = latestWeatherOpacity,
        )
        map.triggerRepaint()
    }

    // Update Navigation route polyline & destination pin live on GPU
    LaunchedEffect(mapLibreMap, renderPaused, navRoutePoints, navDestination, navDestinationName) {
        if (renderPaused) return@LaunchedEffect
        val st = mapLibreMap?.style ?: return@LaunchedEffect
        if (!st.isFullyLoaded) return@LaunchedEffect
        st.getSourceAs<GeoJsonSource>(SRC_NAV_ROUTE)
            ?.setGeoJson(HudGeoJsonBuilder.buildLineStringGeoJson(navRoutePoints))
        st.getSourceAs<GeoJsonSource>(SRC_NAV_DEST)
            ?.setGeoJson(HudGeoJsonBuilder.buildDestinationPinGeoJson(navDestination, navDestinationName))
    }

    // Update Rally Co-Pilot forward corridor & pure speed-colored turn-angle arrows live on GPU
    LaunchedEffect(mapLibreMap, renderPaused, styleReadyNonce, rallyPathPoints, rallyCallouts, navRoutePoints.isEmpty()) {
        if (renderPaused) return@LaunchedEffect
        val st = mapLibreMap?.style ?: return@LaunchedEffect
        if (!st.isFullyLoaded) return@LaunchedEffect
        st.getSourceAs<GeoJsonSource>(SRC_RALLY_PATH)
            ?.setGeoJson(HudGeoJsonBuilder.buildLineStringGeoJson(if (navRoutePoints.isEmpty()) rallyPathPoints else emptyList()))
        val curSpeedMph = latestState.pose?.speedMph ?: 0.0
        lastRallySig = ""
        st.getSourceAs<GeoJsonSource>(SRC_RALLY_CALLOUTS)
            ?.setGeoJson(HudGeoJsonBuilder.buildRallyCalloutsGeoJson(rallyCallouts, curSpeedMph))
    }

    // Toggle 3D buildings visibility live without reloading the entire GL style
    LaunchedEffect(mapLibreMap, renderPaused, engineState.buildings3dEnabled) {
        if (renderPaused) return@LaunchedEffect
        mapLibreMap?.style?.getLayer(LAYER_BUILDINGS_3D)?.setProperties(
            PropertyFactory.visibility(if (engineState.buildings3dEnabled) Property.VISIBLE else Property.NONE),
        )
    }

    // Adjust live weather radar opacity without reloading the entire GL style
    LaunchedEffect(mapLibreMap, renderPaused, weatherOpacity) {
        if (renderPaused) return@LaunchedEffect
        mapLibreMap?.style?.getLayer(LAYER_WEATHER)?.setProperties(
            PropertyFactory.rasterOpacity(weatherOpacity.coerceIn(0.15f, 0.95f)),
        )
    }

    // Single-clock 60 FPS Choreographer lockstep loop (completely suspended while map is occluded)
    DisposableEffect(mapLibreMap, mapView, renderPaused) {
        val map = mapLibreMap
        if (map == null || renderPaused) {
            onDispose { }
        } else {
            val choreographer = Choreographer.getInstance()
            val frameCallback = object : Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    choreographer.postFrameCallback(this)

                    val style = map.style
                    if (style == null || !style.isFullyLoaded) return

                    val pose = controller.samplePoseAt(frameTimeNanos) ?: return
                    val state = latestState
                    val layout = latestLayout

                    if (freePanMode && (System.currentTimeMillis() - lastUserGestureMs) > 10_000L) {
                        freePanMode = false
                        onFreePanChanged(false)
                    }

                    // 1. Update GPU Driver Car Puck only when pose moves or rotates (avoids parked GL thrash)
                    val puckSig = "${(pose.position.lat * 1e6).toLong()}|${(pose.position.lon * 1e6).toLong()}|${(pose.bearingDeg * 10).toInt()}"
                    if (puckSig != lastPuckSig) {
                        lastPuckSig = puckSig
                        style.getSourceAs<GeoJsonSource>(SRC_DRIVER_PUCK)
                            ?.setGeoJson(HudGeoJsonBuilder.buildDriverPuckFeature(pose))
                    }

                    // 2. Update GPU Concentric Range Rings only when position or ring config changes
                    val ringsSig = if (state.showRangeRings) {
                        "${(pose.position.lat * 1e5).toLong()}|${(pose.position.lon * 1e5).toLong()}|${state.rangeRingDistancesMeters}"
                    } else {
                        "OFF"
                    }
                    if (ringsSig != lastRingsSig) {
                        lastRingsSig = ringsSig
                        val ringsGeoJson = if (state.showRangeRings) {
                            HudGeoJsonBuilder.buildRangeRingsGeoJson(
                                center = pose.position,
                                radiiMeters = state.rangeRingDistancesMeters,
                                segments = 64,
                            )
                        } else {
                            """{"type":"FeatureCollection","features":[]}"""
                        }
                        style.getSourceAs<GeoJsonSource>(SRC_RANGE_RINGS)?.setGeoJson(ringsGeoJson)
                    }

                    // 3. Update GPU Threats layer only when spatial threat list changes (exclude ego-pinned radar/laser bogeys)
                    val spatialThreats = state.activeThreats.filter { it.isSpatialMapThreat }
                    val sig = spatialThreats.joinToString("|") {
                        "${it.id}:${it.position.lat}:${it.position.lon}:${it.severity}:${it.muted}"
                    }
                    if (sig != lastThreatsSig) {
                        lastThreatsSig = sig
                        style.getSourceAs<GeoJsonSource>(SRC_THREATS)
                            ?.setGeoJson(HudGeoJsonBuilder.buildThreatsGeoJson(spatialThreats))
                    }

                    // 3b. Recolor Rally Co-Pilot turn arrows live as vehicle speed changes vs corner entry speed
                    val rallyCalloutsNow = latestRallyCallouts
                    val speedBucketMph = pose.speedMph.toInt()
                    val rallySig = if (rallyCalloutsNow.isEmpty()) {
                        "EMPTY"
                    } else {
                        "$speedBucketMph|" + rallyCalloutsNow.joinToString("|") {
                            "${it.id}:${it.advisorySpeedMph}:${it.entryBearingDeg.toInt()}"
                        }
                    }
                    if (rallySig != lastRallySig) {
                        lastRallySig = rallySig
                        style.getSourceAs<GeoJsonSource>(SRC_RALLY_CALLOUTS)
                            ?.setGeoJson(HudGeoJsonBuilder.buildRallyCalloutsGeoJson(rallyCalloutsNow, pose.speedMph))
                    }

                    // 4. Solve True Visible-Viewport Camera & apply ONLY when camera actually changed
                    // (Prevents 60 FPS jumpTo() spam while parked, which stalls MapLibre raster weather tile fetches!)
                    if (!freePanMode && mapView.width > 0 && mapView.height > 0) {
                        val insetsPx = SafeInsetsPx(
                            left = layout.leftInsetDp * density,
                            top = layout.topInsetDp * density,
                            right = layout.rightInsetDp * density,
                            bottom = layout.bottomInsetDp * density,
                        )
                        val effectiveZoomDelta = latestZoomDelta + latestZoomBias
                        val solved = ViewportCenteringSolver.solveCamera(
                            viewportWidthPx = mapView.width.toDouble(),
                            viewportHeightPx = mapView.height.toDouble(),
                            density = density,
                            safeInsetsPx = insetsPx,
                            pose = pose,
                            config = ViewportCameraConfig(
                                tiltDeg = latestMapTilt.toDouble(),
                                manualZoomOverride = if (kotlin.math.abs(effectiveZoomDelta) > 0.05f) {
                                    (13.8 + effectiveZoomDelta).coerceIn(10.5, 17.8)
                                } else null,
                            ),
                        )

                        val camSig = "${(solved.target.lat * 1e6).toLong()}|${(solved.target.lon * 1e6).toLong()}|${(solved.zoom * 200).toInt()}|${(solved.bearingDeg * 10).toInt()}|${(solved.tiltDeg * 10).toInt()}|${solved.paddingLeftPx.toInt()}|${solved.paddingTopPx.toInt()}|${solved.paddingRightPx.toInt()}|${solved.paddingBottomPx.toInt()}"
                        if (camSig != lastCamSig) {
                            lastCamSig = camSig
                            map.cameraPosition = CameraPosition.Builder()
                                .target(LatLng(solved.target.lat, solved.target.lon))
                                .zoom(solved.zoom)
                                .bearing(solved.bearingDeg)
                                .tilt(solved.tiltDeg)
                                .padding(
                                    solved.paddingLeftPx,
                                    solved.paddingTopPx,
                                    solved.paddingRightPx,
                                    solved.paddingBottomPx,
                                )
                                .build()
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

    AndroidView(
        factory = {
            mapView.getMapAsync { map ->
                // Unlock steeper 3D cockpit perspective pitch up to 75 deg (MapLibre defaults to 60 deg)
                map.setMaxPitchPreference(75.0)
                map.uiSettings.apply {
                    isCompassEnabled = false
                    isLogoEnabled = false
                    isAttributionEnabled = false
                    isRotateGesturesEnabled = true
                    isTiltGesturesEnabled = true
                }
                map.addOnCameraMoveStartedListener { reason ->
                    if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) {
                        freePanMode = true
                        lastUserGestureMs = System.currentTimeMillis()
                        onFreePanChanged(true)
                    }
                }
                map.addOnMapLongClickListener { latLng ->
                    latestOnMapLongPress(GeoPoint(latLng.latitude, latLng.longitude))
                    true
                }
                map.cameraPosition = CameraPosition.Builder()
                    .target(LatLng(39.8283, -98.5795))
                    .zoom(4.2)
                    .build()
                mapLibreMap = map
            }
            mapView
        },
        modifier = modifier,
    )
}

private fun installHudLayers(
    style: Style,
    darkTheme: Boolean,
    terrainEnabled: Boolean,
    terrainUrl: String?,
    satelliteTerrainUrl: String?,
    weatherEnabled: Boolean,
    weatherUrl: String?,
    weatherMaxZoom: Int,
    weatherOpacity: Float,
    heatmapUrl: String?,
    heatmapOpacity: Float,
): String? {
    val roadAnchorLayer = when {
        style.getLayer("road-minor-casing") != null -> "road-minor-casing"
        style.getLayer("road-minor") != null -> "road-minor"
        else -> null
    }
    val terrainAnchorLayer = when {
        style.getLayer("water") != null -> "water"
        roadAnchorLayer != null -> roadAnchorLayer
        else -> null
    }

    // 1a. Natural-color satellite terrain imagery (Sentinel-2 Cloudless) blended beneath water & roads
    // so topography carries real earth/forest/valley colors instead of flat white/black.
    if (terrainEnabled && !satelliteTerrainUrl.isNullOrBlank()) {
        runCatching {
            val satTileSet = TileSet("2.1.0", satelliteTerrainUrl).apply {
                minZoom = 0f
                maxZoom = 14f
            }
            style.addSource(RasterSource(SRC_TERRAIN_SATELLITE, satTileSet, 256))
            val satLayer = RasterLayer(LAYER_TERRAIN_SATELLITE, SRC_TERRAIN_SATELLITE).withProperties(
                PropertyFactory.rasterOpacity(if (darkTheme) 0.72f else 0.68f),
                PropertyFactory.rasterBrightnessMin(if (darkTheme) 0.02f else 0.32f),
                PropertyFactory.rasterBrightnessMax(if (darkTheme) 0.38f else 0.96f),
                PropertyFactory.rasterContrast(if (darkTheme) 0.05f else -0.18f),
                PropertyFactory.rasterSaturation(if (darkTheme) 0.18f else 0.10f),
                PropertyFactory.rasterFadeDuration(150f),
                PropertyFactory.rasterResampling(Property.RASTER_RESAMPLING_LINEAR),
            )
            if (terrainAnchorLayer != null) {
                style.addLayerBelow(satLayer, terrainAnchorLayer)
            } else {
                style.addLayer(satLayer)
            }
        }
    }

    // 1b. Optional 3D Terrain Relief Hillshade (AWS Terrarium DEM) sculpted with natural warm/pine tones
    // instead of monochrome white/black so mountain ridges never blend with minor roadways.
    if (terrainEnabled && !terrainUrl.isNullOrBlank()) {
        runCatching {
            val demTileSet = TileSet("2.1.0", terrainUrl).apply {
                encoding = "terrarium"
                minZoom = 3f
                maxZoom = 14f
            }
            style.addSource(RasterDemSource(SRC_TERRAIN_DEM, demTileSet, 256))
            val hillshade = HillshadeLayer(LAYER_HILLSHADE, SRC_TERRAIN_DEM).withProperties(
                PropertyFactory.hillshadeExaggeration(if (darkTheme) 0.34f else 0.42f),
                PropertyFactory.hillshadeHighlightColor(arrayOf(if (darkTheme) "#3F5947" else "#FFF8E1")),
                PropertyFactory.hillshadeShadowColor(arrayOf(if (darkTheme) "#050A07" else "#1E2E22")),
                PropertyFactory.hillshadeAccentColor(if (darkTheme) "#1C2E24" else "#4E634D"),
            )
            if (terrainAnchorLayer != null) {
                style.addLayerBelow(hillshade, terrainAnchorLayer)
            } else {
                style.addLayer(hillshade)
            }
        }
    }

    // 2. Optional Weather Radar Raster Overlay (Rainbow.ai / RainViewer / IEM NEXRAD / custom XYZ)
    val weatherSourceId = syncWeatherLayer(
        style = style,
        previousSourceId = null,
        weatherEnabled = weatherEnabled,
        weatherUrl = weatherUrl,
        weatherMaxZoom = weatherMaxZoom,
        weatherOpacity = weatherOpacity,
    )

    // 3. Optional User-Supplied Enforcement Heatmap XYZ Overlay (from OpenRadarManifest)
    if (!heatmapUrl.isNullOrBlank()) {
        runCatching {
            val hmTileSet = TileSet("2.1.0", heatmapUrl).apply {
                minZoom = 4f
                maxZoom = 15f
            }
            style.addSource(RasterSource(SRC_HEATMAP, hmTileSet, 256))
            style.addLayer(
                RasterLayer(LAYER_HEATMAP, SRC_HEATMAP).withProperties(
                    PropertyFactory.rasterOpacity(heatmapOpacity.coerceIn(0.1f, 0.9f)),
                    PropertyFactory.rasterFadeDuration(0f),
                ),
            )
        }
    }

    // 4. Concentric Range Rings (GPU LineLayer)
    style.addSource(GeoJsonSource(SRC_RANGE_RINGS))
    style.addLayer(
        LineLayer(LAYER_RANGE_RINGS, SRC_RANGE_RINGS).withProperties(
            PropertyFactory.lineColor(if (darkTheme) "#38BDF8" else "#0284C7"),
            PropertyFactory.lineOpacity(if (darkTheme) 0.38f else 0.45f),
            PropertyFactory.lineWidth(1.6f),
            PropertyFactory.lineDasharray(arrayOf(4f, 3f)),
        ),
    )

    // 4b. Active Turn-by-Turn Route Polyline (casing + neon cyan line) & Destination Pin
    style.addSource(GeoJsonSource(SRC_NAV_ROUTE))
    style.addLayer(
        LineLayer(LAYER_NAV_ROUTE_CASING, SRC_NAV_ROUTE).withProperties(
            PropertyFactory.lineColor("#041624"),
            PropertyFactory.lineWidth(10.0f),
            PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
            PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
            PropertyFactory.lineOpacity(0.92f),
        ),
    )
    style.addLayer(
        LineLayer(LAYER_NAV_ROUTE, SRC_NAV_ROUTE).withProperties(
            PropertyFactory.lineColor("#00D4FF"),
            PropertyFactory.lineWidth(6.0f),
            PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
            PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
            PropertyFactory.lineOpacity(0.95f),
        ),
    )
    style.addSource(GeoJsonSource(SRC_NAV_DEST))
    style.addLayer(
        CircleLayer(LAYER_NAV_DEST, SRC_NAV_DEST).withProperties(
            PropertyFactory.circleRadius(10.5f),
            PropertyFactory.circleColor("#22C55E"),
            PropertyFactory.circleStrokeWidth(3.0f),
            PropertyFactory.circleStrokeColor("#FFFFFF"),
        ),
    )

    // 4c. Rally Co-Pilot Forward Road Preview & Pure Turn-Angle Arrows (no text, speed-vs-entry colored)
    RallyTurnArrowRenderer.registerMapIcons(style)
    style.addSource(GeoJsonSource(SRC_RALLY_PATH))
    style.addLayer(
        LineLayer(LAYER_RALLY_PATH, SRC_RALLY_PATH).withProperties(
            PropertyFactory.lineColor("#F59E0B"),
            PropertyFactory.lineWidth(3.6f),
            PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
            PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
            PropertyFactory.lineOpacity(0.50f),
        ),
    )
    style.addSource(GeoJsonSource(SRC_RALLY_CALLOUTS))
    style.addLayer(
        CircleLayer(LAYER_RALLY_SIGNS, SRC_RALLY_CALLOUTS)
            .withFilter(Expression.eq(Expression.get("kind"), Expression.literal("SIGN")))
            .withProperties(
                PropertyFactory.circleRadius(6.5f),
                PropertyFactory.circleColor(
                    Expression.match(
                        Expression.get("tier"),
                        Expression.literal("STOP"), Expression.color(Color.parseColor("#EF4444")),
                        Expression.literal("HIGH"), Expression.color(Color.parseColor("#F97316")),
                        Expression.color(Color.parseColor("#FACC15")),
                    ),
                ),
                PropertyFactory.circleStrokeWidth(1.8f),
                PropertyFactory.circleStrokeColor("#FFFFFF"),
            ),
    )
    style.addLayer(
        SymbolLayer(LAYER_RALLY_CALLOUTS, SRC_RALLY_CALLOUTS)
            .withFilter(Expression.eq(Expression.get("kind"), Expression.literal("CURVE")))
            .withProperties(
                PropertyFactory.iconImage(Expression.get("icon")),
                PropertyFactory.iconRotate(Expression.get("bearing")),
                PropertyFactory.iconRotationAlignment(Property.ICON_ROTATION_ALIGNMENT_MAP),
                PropertyFactory.iconPitchAlignment(Property.ICON_PITCH_ALIGNMENT_MAP),
                PropertyFactory.iconSize(0.46f),
                PropertyFactory.iconAllowOverlap(true),
                PropertyFactory.iconIgnorePlacement(true),
            ),
    )

    // 5. Threats / Alerts GPU Layer (color-coded by severity)
    style.addSource(GeoJsonSource(SRC_THREATS))
    style.addLayer(
        CircleLayer(LAYER_THREATS_CIRCLE, SRC_THREATS).withProperties(
            PropertyFactory.circleRadius(10f),
            PropertyFactory.circleColor(
                Expression.match(
                    Expression.get("severity"),
                    Expression.literal("CRITICAL"), Expression.color(Color.parseColor("#EF4444")),
                    Expression.literal("HIGH"), Expression.color(Color.parseColor("#F97316")),
                    Expression.literal("MEDIUM"), Expression.color(Color.parseColor("#FACC15")),
                    Expression.color(Color.parseColor("#38BDF8")),
                ),
            ),
            PropertyFactory.circleStrokeWidth(2.2f),
            PropertyFactory.circleStrokeColor("#FFFFFF"),
        ),
    )

    // 6. Driver Car Puck Icon (crisp 2x supersampled vector arrow rendered at half scale)
    style.addImage(IMG_DRIVER_ARROW, createDriverArrowBitmap())
    style.addSource(GeoJsonSource(SRC_DRIVER_PUCK))
    style.addLayer(
        SymbolLayer(LAYER_DRIVER_PUCK, SRC_DRIVER_PUCK).withProperties(
            PropertyFactory.iconImage(IMG_DRIVER_ARROW),
            PropertyFactory.iconSize(0.5f),
            PropertyFactory.iconAllowOverlap(true),
            PropertyFactory.iconIgnorePlacement(true),
            PropertyFactory.iconRotationAlignment(Property.ICON_ROTATION_ALIGNMENT_MAP),
            PropertyFactory.iconPitchAlignment(Property.ICON_PITCH_ALIGNMENT_MAP),
            PropertyFactory.iconRotate(Expression.get("bearing")),
        ),
    )
    return weatherSourceId
}

private fun syncWeatherLayer(
    style: Style,
    previousSourceId: String?,
    weatherEnabled: Boolean,
    weatherUrl: String?,
    weatherMaxZoom: Int,
    weatherOpacity: Float,
): String? {
    runCatching { style.removeLayer(LAYER_WEATHER) }
    previousSourceId?.let { runCatching { style.removeSource(it) } }
    runCatching { style.removeSource(SRC_WEATHER) }

    if (!weatherEnabled || weatherUrl.isNullOrBlank()) return null

    val freshSourceId = "${SRC_WEATHER}_${weatherUrl.hashCode().toUInt()}_z$weatherMaxZoom"
    runCatching { style.removeSource(freshSourceId) }

    return runCatching {
        val lowerUrl = weatherUrl.lowercase()
        val safeMaxZoom = when {
            lowerUrl.contains("rainviewer.com") -> weatherMaxZoom.coerceIn(1, 7)
            lowerUrl.contains("mesonet.agron.iastate.edu") -> weatherMaxZoom.coerceIn(1, 12)
            else -> weatherMaxZoom.coerceIn(1, 14)
        }
        val wxTileSet = TileSet("2.1.0", weatherUrl).apply {
            minZoom = 1f
            maxZoom = safeMaxZoom.toFloat()
        }
        style.addSource(RasterSource(freshSourceId, wxTileSet, 256))
        val isSmoothed = lowerUrl.contains("smooth=4x") || lowerUrl.contains("smooth=8x")
        val wxLayer = RasterLayer(LAYER_WEATHER, freshSourceId).withProperties(
            PropertyFactory.rasterOpacity(weatherOpacity.coerceIn(0.15f, 0.95f)),
            PropertyFactory.rasterFadeDuration(0f),
            PropertyFactory.rasterResampling(
                if (isSmoothed) Property.RASTER_RESAMPLING_LINEAR else Property.RASTER_RESAMPLING_NEAREST,
            ),
        )
        val roadAnchor = when {
            style.getLayer("road-minor-casing") != null -> "road-minor-casing"
            style.getLayer("road-minor") != null -> "road-minor"
            else -> null
        }
        if (roadAnchor != null) {
            style.addLayerBelow(wxLayer, roadAnchor)
        } else {
            style.addLayer(wxLayer)
        }
        freshSourceId
    }.getOrNull()
}

private fun createDriverArrowBitmap(): Bitmap {
    val size = 96
    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val c = Canvas(bmp)
    val cx = size / 2f
    val cy = size / 2f

    val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(65, 0, 212, 255)
        style = Paint.Style.FILL
    }
    c.drawCircle(cx, cy, 42f, haloPaint)

    val path = Path().apply {
        moveTo(cx, 12f)
        lineTo(size - 18f, size - 16f)
        lineTo(cx, size - 30f)
        lineTo(18f, size - 16f)
        close()
    }
    val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 6f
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

private const val LAYER_BUILDINGS_3D = "building-3d"
private const val SRC_TERRAIN_SATELLITE = "openradar-terrain-satellite"
private const val LAYER_TERRAIN_SATELLITE = "openradar-terrain-satellite-layer"
private const val SRC_TERRAIN_DEM = "openradar-terrain-dem"
private const val LAYER_HILLSHADE = "openradar-hillshade"
private const val SRC_WEATHER = "openradar-weather-src"
private const val LAYER_WEATHER = "openradar-weather-layer"
private const val SRC_HEATMAP = "openradar-heatmap-src"
private const val LAYER_HEATMAP = "openradar-heatmap-layer"
private const val SRC_RANGE_RINGS = "openradar-range-rings-src"
private const val LAYER_RANGE_RINGS = "openradar-range-rings-layer"
private const val SRC_NAV_ROUTE = "openradar-nav-route-src"
private const val LAYER_NAV_ROUTE_CASING = "openradar-nav-route-casing"
private const val LAYER_NAV_ROUTE = "openradar-nav-route-layer"
private const val SRC_NAV_DEST = "openradar-nav-dest-src"
private const val LAYER_NAV_DEST = "openradar-nav-dest-layer"
private const val SRC_RALLY_PATH = "openradar-rally-path-src"
private const val LAYER_RALLY_PATH = "openradar-rally-path-layer"
private const val SRC_RALLY_CALLOUTS = "openradar-rally-callouts-src"
private const val LAYER_RALLY_CALLOUTS = "openradar-rally-callouts-layer"
private const val LAYER_RALLY_SIGNS = "openradar-rally-signs-layer"
private const val SRC_THREATS = "openradar-threats-src"
private const val LAYER_THREATS_CIRCLE = "openradar-threats-circle"
private const val SRC_DRIVER_PUCK = "openradar-driver-puck-src"
private const val LAYER_DRIVER_PUCK = "openradar-driver-puck-layer"
private const val IMG_DRIVER_ARROW = "openradar-driver-arrow"
