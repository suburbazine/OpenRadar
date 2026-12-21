# OpenRadar

[![OpenRadar CI](https://github.com/suburbazine/OpenRadar/actions/workflows/ci.yml/badge.svg)](https://github.com/suburbazine/OpenRadar/actions/workflows/ci.yml)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)

**OpenRadar** (`com.openradar.app`, **Apache-2.0**) is a modern, ground-up 60 FPS driving-awareness, navigation, rally co-pilot, and radar-detector companion platform designed for automotive head units (including `800×480` units & ultra-wide split-screen), Android phones/tablets, Floating HUD overlay over Google Maps/Waze, and Android Auto.

> **Interactive Config & Hosting Builder:** Open **[suburbazine.github.io/OpenRadar](https://suburbazine.github.io/OpenRadar/)** (or open `docs/index.html` locally) to generate, validate, import, and share your drop-in `manifest.json`, WHM/cPanel `.htaccess`, OSM monthly cron builder command, and Go ADS-B relay configs.

## Architecture

| Module | Responsibility |
| --- | --- |
| `android/core-engine` | Pure-Kotlin kinematic pose interpolator (1 Hz → 25 Hz+ → 60 FPS lockstep), true visible-viewport split-screen centering solver, turn-by-turn `NavigationGuidanceEngine`, WRC `RallyPacenoteEngine`, GeoJSON GPU layer builder, Drop-In Manifest v1 codec (BOM-tolerant), persisted `OpenRadarSettings` & Settings Packs, astronomical Auto Day/Night solar solver, Predictive Risk Score (`0–10`) engine, Pothole Auto-Map engine, Voice Command parser, and Spatial Threat Fusion with 1–5 severity dots & activation-speed gating. |
| `android/core-gps` | Native RaceBox Mini 25 Hz UBX BLE parser (`NAV-PVT` + `RaceBox Data Message`), System GPS provider, and Hybrid GPS Arbitrator with high-rate external bridge coexistence. |
| `android/core-radar` | Pluggable `RadarDetectorDriver` interface, direct BLE GATT drivers for **Uniden R8 / R8w / R4 / R4w / R9** (including full Hardware Settings studio, Smart Radar Filter, & Ka Auto-Mute/Auto-Duck sync) AND **Valentine One Gen 2 (V1G2 ESP)** (with Dark Mode), **Custom Frequency Rules** (`Mute` / `Lockout` / `Prioritize`) + software Quiet Ride speed-mute, and configurable atomic **GPS Auto-Lockout** store (auto-learns stationary X/K/MRCD/MRCT false alerts; never auto-locks Ka or Laser). |
| `android/core-audio` | Priority-aware audio router with zero-asset cosine-enveloped 16-bit PCM tone packs (`Tactical` / `Uniden Classic` / `Minimal Chime`), **dynamic strength-scaled Beeper**, configurable audio stream routing (Navigation/Media/Alarm/Notification), offline-preferred Android TTS (including WRC co-pilot pacenotes), transient music ducking, critical screen-edge flash, and haptic vibration. |
| `android/core-data` | Drop-in `ManifestRepository`, persistent `SettingsRepository` (Settings Packs, 365-day local sighting history, Alert Session Log), Google Routes v2 / OSRM turn-by-turn routing & destination search, offline regional map + road/PSL/rally pack store, clean-room **PMTiles v3** reader + MVT protobuf decoder, **`ExCam` 13-type custom camera importer** (CSV/iGO/GeoJSON including ALPR & section cameras), live ADS-B v2 HTTP/WebSocket client with 90 s orbit detection, two-way **WzSabre (SABRE v1.2)** plugin client + pluggable Crowdsourced alert provider, GitHub Release APK updater, and Weather Radar tile resolver (RainViewer `{host}{path}` z7 GPU-overzoom + IEM NEXRAD z12). |
| `android/app` | Dual 60 FPS Lockstep Map Surface (**Google Maps SDK** with live traffic, 3D buildings, 3D Terrarium hillshade & Terrain/Satellite switching + **MapLibre Native** offline with Sentinel-2 satellite terrain & hillshade), Adaptive Symmetric Edge Ribbons & Icon-Only Bottom HUD Dock, **Motorsport Obsidian Settings Studio**, Hands-Free Wake-Word voice listener, CarPlay HUD Bridge, Bluetooth Auto-Start, **Floating HUD Overlay Service**, and **Android Auto `CarAppService`**. |
| `server/` | Drop-in static **WHM/cPanel** hosting kit (`.htaccess` with HTTP `Range:` + CORS + `no-gzip`, `manifest.json`, monthly OSM → PMTiles builder) plus optional zero-dependency **Go ADS-B fan-out relay** (`server/adsb-relay/`). |

## Drop-In Data Sources (Zero Hardcoded Proprietary Backends)

OpenRadar ships with working open defaults out of the box and supports loading any custom `manifest.json` URL (or local offline `file://` `.pmtiles` pack) from **Settings → Manifest & Cameras**:

- **Basemap:** Dual-engine Google Maps (keyless by default in public builds; supply your own API key via `local.properties` `MAPS_API_KEY=...`) & MapLibre tactical Day/Night styles using OpenFreeMap vector tiles + preloadable Offline Regions.
- **Roads / PSL, Rally Corridors & Fixed Cameras:** Static `.pmtiles` hosted via HTTP Range on WHM/cPanel or stored offline on device, with optional rate-limited OSM Overpass fallback and heading-aligned road matching.
- **Patrol Aircraft (ADS-B):** Open ADS-B v2 endpoints (`adsb.lol`, `airplanes.live`, or self-hosted `server/adsb-relay/` WebSocket/HTTP).
- **Crowdsourced Police & Hazards:** Two-way **WzSabre** plugin integration plus optional user-configured GeoJSON/alerts HTTP endpoint and external plugin broadcasts (`com.openradar.action.CROWDSOURCED_ALERTS` with `payload_json` extra).
- **Weather & Terrain:** Live RainViewer precipitation radar / IEM Mesonet NEXRAD + AWS Terrarium 3D DEM hillshade + optional custom enforcement heatmap XYZ tiles.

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
