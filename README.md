# OpenRadar

[![OpenRadar CI](https://github.com/suburbazine/OpenRadar/actions/workflows/ci.yml/badge.svg)](https://github.com/suburbazine/OpenRadar/actions/workflows/ci.yml)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)

**OpenRadar** (`com.openradar.app`, **Apache-2.0**) is a modern, ground-up 60 FPS driving-awareness, navigation, rally co-pilot, **Comma Four 3D Augmented Reality**, and radar-detector companion platform designed for automotive head units (including `800×480` T-Box units & ultra-wide split-screen), Android phones/tablets, Floating HUD overlay over Google Maps/Waze, and Android Auto.

> **Interactive Config & Hosting Builder:** Open **[suburbazine.github.io/OpenRadar](https://suburbazine.github.io/OpenRadar/)** (or open `docs/index.html` locally) to generate, validate, import, and share your drop-in `manifest.json`, WHM/cPanel `.htaccess`, OSM monthly cron builder command, and Go ADS-B relay configs.

## Comma Four 3D Augmented Reality Link (`Comma AR Link v1`)

OpenRadar integrates directly with Comma Four (`sunnypilot` `ar_streamd`) over local car Wi-Fi (such as a 5 GHz Starlink router or hotspot) for a zero-bloat, low-latency 3D AR driving cockpit — **no `libwebrtc.so` and zero extra encoder load on Comma Four**:

- **Zero-Config Discovery & Low-Latency Transport:** Automatically discovers Comma Four on LAN via UDP port `8092` (global + directed Wi-Fi subnet broadcast, clean split-tunnel VPN coexistence) or connects to a manual LAN IP (`ws://<host>:8091/ar?cam=wide|narrow|qcam`, `GET /health` diagnostics).
- **Hardware-Decoded Camera Feeds:** Piggybacks directly on `encoderd`'s existing hardware streams (`wide` 120° `1344×760` HEVC, `narrow` `1344×760` HEVC, and `qcam` `526×330` H.264 low-bandwidth/fallback) using Android hardware `MediaCodec` (`video/hevc` + `video/avc`) into an exact `CENTER_CROP`-matched `TextureView` with `<50 ms` IDR GOP lens switching and `frameId`-synced 20 Hz telemetry.
- **Fused 3D AR Tactical Overlays:**
  - **Comma / Chronos Vision:** Calibrated 3D driving path ribbon (color-coded for engagement/`PIDD` + directional blinker edge pulses), lane lines, road edges, and perspective-scaled radar/vision lead vehicle target brackets with distance & closing-speed warnings.
  - **OpenRadar 3D Navigation:** Translucent 3D route carpet projected along the road ahead + Mercedes MBUX–style floating glowing turn arrows with street name, distance, and off-FOV edge cues.
  - **3D Road Threats & Sky Radar:** Geo-anchored distance pins for police, speed/red-light cameras, ALPR, and road hazards (with overlap decluttering), plus true-altitude 3D sky ADS-B patrol aircraft markers and top-edge compass pips for orbiting aircraft outside the camera FOV.
- **Cockpit Modes & Smart Lens Switching:** Cycle **Map → Split AR+Map → Fullscreen AR** in one tap from the right-hand HUD strip without reloading the MapLibre OpenGL context, or use **Auto Turn** mode (auto-expands Split AR within a configurable distance of upcoming maneuvers and holds briefly post-turn) and **Auto** lens switching (wide 120° at city speeds / turns, narrow on highway). Configure everything under **Settings → Comma AR Link**.

## Architecture

| Module | Responsibility |
| --- | --- |
| `android/core-engine` | Pure-Kotlin kinematic pose interpolator (1 Hz → 25 Hz+ → 60 FPS lockstep), true visible-viewport split-screen centering solver, **Comma AR Link v1** wire codecs (`CARV` binary header + 20 Hz telemetry), 3D pinhole + WGS-84 ENU AR projector (`ArCameraModel`, `ArSceneBuilder`) & `ArModeArbiter`, turn-by-turn `NavigationGuidanceEngine`, WRC `RallyPacenoteEngine`, GeoJSON GPU layer builder, Drop-In Manifest v1 codec (BOM-tolerant), persisted `OpenRadarSettings` & Settings Packs, astronomical Auto Day/Night solar solver, Predictive Risk Score (`0–10`) engine, Voice Command parser, and Spatial Threat Fusion with 1–5 severity dots & activation-speed gating. |
| `android/core-gps` | Native RaceBox Mini 25 Hz UBX BLE parser (`NAV-PVT` + `RaceBox Data Message`), System GPS provider, and Hybrid GPS Arbitrator with automatic **StingerLauncher high-rate mock-GPS bridge coexistence**. |
| `android/core-radar` | Pluggable `RadarDetectorDriver` interface, direct BLE GATT drivers for **Uniden R8 / R8w / R4 / R4w / R9** AND **Valentine One Gen 2 (V1G2 ESP)** (with Dark Mode), **Custom Frequency Rules** (`Mute` / `Lockout` / `Prioritize`) + software Quiet Ride speed-mute, and configurable atomic **GPS Auto-Lockout** store (auto-learns stationary X/K/MRCD/MRCT false alerts; never auto-locks Ka or Laser). |
| `android/core-audio` | Priority-aware audio router with zero-asset cosine-enveloped 16-bit PCM tone packs (`Tactical` / `Uniden Classic` / `Minimal Chime`), **dynamic strength-scaled Beeper**, configurable audio stream routing (Navigation/Media/Alarm/Notification), offline-preferred Android TTS (including WRC co-pilot pacenotes), transient music ducking, critical screen-edge flash, and haptic vibration. |
| `android/core-data` | Drop-in `ManifestRepository`, persistent `SettingsRepository` (Settings Packs, 365-day local sighting history, Alert Session Log), OSRM turn-by-turn routing & destination search, offline regional map + road/PSL/rally pack store, clean-room **PMTiles v3** reader + MVT protobuf decoder, **`ExCam` 13-type custom camera importer** (CSV/iGO/GeoJSON including ALPR & section cameras), live ADS-B v2 HTTP/WebSocket client with 90 s orbit detection, two-way **WzSabre (SABRE v1.2)** plugin client + pluggable Crowdsourced alert provider, GitHub Release APK updater, and Weather Radar tile resolver (RainViewer `{host}{path}` z7 GPU-overzoom + IEM NEXRAD z12). |
| `android/app` | MapLibre Native OpenGL ES 60 FPS `Choreographer` lockstep map surface, **`CommaArClient`** (UDP `8092` discovery + OkHttp WS + dedicated-thread hardware `MediaCodec` decoder) & **`CommaArCameraSurface`** (exact `CENTER_CROP` `TextureView` + 60 FPS 3D AR HUD Canvas), Adaptive Landscape Icon-First Tactical Side Rail (speed/PSL pod, bogey, turn-by-turn, alerts, rally arrows & quick dock), **Module Master–style Motorsport Obsidian Settings Studio** (12 categorized sections including `Comma AR Link`, live telemetry tiles, anchored scrolling), Hands-Free Wake-Word voice listener, CarPlay HUD Bridge, Bluetooth Auto-Start, **Floating HUD Overlay Service**, and **Android Auto `CarAppService`**. |
| `server/` | Drop-in static **WHM/cPanel** hosting kit (`.htaccess` with HTTP `Range:` + CORS + `no-gzip`, `manifest.json`, monthly OSM → PMTiles builder) plus optional zero-dependency **Go ADS-B fan-out relay** (`server/adsb-relay/`). |

## Drop-In Data Sources (Zero Hardcoded Proprietary Backends)

OpenRadar ships with working open defaults out of the box and supports loading any custom `manifest.json` URL (or local offline `file://` `.pmtiles` pack) from **Settings → Manifest & Cameras**:

- **Basemap:** WME-inspired tactical Day/Night styles using OpenFreeMap vector tiles + preloadable Offline Regions.
- **Roads / PSL, Rally Corridors & Fixed Cameras:** Static `.pmtiles` hosted via HTTP Range on WHM/cPanel or stored offline on device, with optional rate-limited OSM Overpass fallback.
- **Patrol Aircraft (ADS-B):** Open ADS-B v2 endpoints (`adsb.lol`, `airplanes.live`, or self-hosted `server/adsb-relay/` WebSocket/HTTP).
- **Crowdsourced Police & Hazards:** Two-way **WzSabre** plugin integration plus optional user-configured GeoJSON/alerts HTTP endpoint and external plugin broadcasts (`com.openradar.action.CROWDSOURCED_ALERTS` with `payload_json` extra).
- **Weather & Terrain:** Live RainViewer precipitation radar / IEM Mesonet NEXRAD + AWS Terrarium 3D DEM hillshade + optional custom enforcement heatmap XYZ tiles.
- **Comma Four AR Stream:** Local LAN `Comma AR Link v1` (`ar_streamd` on TCP `8091` / UDP `8092`).

## Building & Testing

### Android App & Unit Tests
```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
cd android
.\gradlew.bat :core-engine:test :core-gps:testDebugUnitTest :core-radar:testDebugUnitTest :core-audio:testDebugUnitTest :core-data:testDebugUnitTest :app:testDebugUnitTest :app:assembleDebug
```

### Optional WHM/cPanel Go ADS-B Fan-Out Relay
```powershell
cd server/adsb-relay
go test -v ./...
# Cross-compile static Linux binary for WHM/cPanel server:
$env:GOOS="linux"; $env:GOARCH="amd64"; $env:CGO_ENABLED="0"; go build -o openradar-adsb-relay .
```

## License

Licensed under the [Apache License 2.0](LICENSE).
