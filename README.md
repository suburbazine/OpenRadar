# OpenRadar

[![OpenRadar CI](https://github.com/suburbazine/OpenRadar/actions/workflows/ci.yml/badge.svg)](https://github.com/suburbazine/OpenRadar/actions/workflows/ci.yml)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)

**OpenRadar** (`com.openradar.app`, **Apache-2.0**) is a modern, ground-up 60 FPS driving-awareness and radar-detector companion platform designed for automotive head units (including `800×480` Tbox units & ultra-wide split-screen), Android phones/tablets, Floating HUD overlay over Google Maps/Waze, and Android Auto.

> **Interactive Config & Hosting Builder:** Open **[suburbazine.github.io/OpenRadar](https://suburbazine.github.io/OpenRadar/)** (or open `docs/index.html` locally) to generate, validate, import, and share your drop-in `manifest.json`, WHM/cPanel `.htaccess`, OSM monthly cron builder command, and Go ADS-B relay configs.

## Architecture & Completed Milestones (M1 – M4)

| Module | Responsibility |
| --- | --- |
| `android/core-engine` | Pure-Kotlin kinematic pose interpolator (1 Hz → 25 Hz+ → 60 FPS lockstep), true visible-viewport split-screen centering solver, GeoJSON GPU layer builder, Drop-In Manifest v1 codec, and Spatial Threat Fusion + Patrol Aircraft scoring engine. |
| `android/core-gps` | Native RaceBox Mini 25 Hz UBX BLE parser (`NAV-PVT` + `RaceBox Data Message`), System GPS provider, and Hybrid GPS Arbitrator with automatic **StingerLauncher high-rate mock-GPS bridge coexistence**. |
| `android/core-radar` | Pluggable `RadarDetectorDriver` interface, direct BLE GATT driver for **Uniden R8 / R8w / R4 / R4w / R9** (sequential `MTU=247` GATT queue, multi-bogey alerts, 20 laser gun IDs, telemetry voltage, `BTreqMUTE`/`BTreqMMEM`/`BTreqUMRK`), and atomic **GPS Auto-Lockout** store (auto-learns stationary X/K/MRCD/MRCT false alerts; never auto-locks Ka or Laser). |
| `android/core-audio` | Priority-aware audio router with zero-asset cosine-enveloped 16-bit PCM tone synthesis, Android TTS, transient music ducking (`AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`) for critical alerts, and non-ducking soft mix for low-priority advisories. |
| `android/core-data` | Drop-in `ManifestRepository`, clean-room **PMTiles v3** binary reader (HTTP `Range:` for WHM/cPanel & local offline `file://`), zero-dependency MVT protobuf decoder (`roads_psl` + `cameras`), live ADS-B v2 HTTP + WebSocket client with rolling orbit detection, pluggable Crowdsourced alert provider (HTTP JSON/GeoJSON + Sabre-compatible external broadcast plugin API), and Weather Radar tile resolver. |
| `android/app` | MapLibre Native OpenGL ES 60 FPS `Choreographer` lockstep map surface (WME Day/Night styles, 3D Terrarium hillshade, Weather Radar & optional Heatmap overlays), Adaptive Tactical HUD (Left Side-Rail / Compact Corner / Bottom Card + live Uniden RD bogey bar), **Floating HUD Overlay Service** over Google Maps/Waze, and **Android Auto `CarAppService`** (`NavigationTemplate` + `SurfaceCallback` radar projection). |
| `server/` | Drop-in static **WHM/cPanel** hosting kit (`.htaccess` with HTTP `Range:` + CORS + `no-gzip`, `manifest.json`, monthly OSM → PMTiles builder) plus optional zero-dependency **Go ADS-B fan-out relay** (`server/adsb-relay/`). |

## Drop-In Data Sources (Zero Hardcoded Proprietary Backends)

OpenRadar ships with working open defaults out of the box and supports loading any custom `manifest.json` URL (or local offline `file://` `.pmtiles` pack) from **Settings → Drop-In Manifest URL**:

- **Basemap:** WME-inspired tactical Day/Night styles using OpenFreeMap vector tiles.
- **Roads / PSL & Fixed Cameras:** Static `.pmtiles` hosted via HTTP Range on WHM/cPanel or stored offline on device, with optional rate-limited OSM Overpass fallback.
- **Patrol Aircraft (ADS-B):** Open ADS-B v2 endpoints (`adsb.lol`, `airplanes.live`, or self-hosted `server/adsb-relay/` WebSocket/HTTP).
- **Crowdsourced Police & Hazards:** Optional user-configured GeoJSON/alerts HTTP endpoint and/or external plugin broadcasts (`com.openradar.action.CROWDSOURCED_ALERTS` with `payload_json` extra).
- **Weather & Terrain:** Live RainViewer precipitation radar + AWS Terrarium 3D DEM hillshade + optional custom enforcement heatmap XYZ tiles.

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
