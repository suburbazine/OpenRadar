package com.openradar.core.engine

import com.openradar.core.engine.ar.ArCameraLens
import com.openradar.core.engine.ar.ArCameraModel
import com.openradar.core.engine.ar.ArDisplayMode
import com.openradar.core.engine.ar.ArModeArbiter
import com.openradar.core.engine.ar.ArSceneBuilder
import com.openradar.core.engine.ar.ArViewport
import com.openradar.core.engine.ar.CommaArBeacon
import com.openradar.core.engine.ar.CommaArCodec
import com.openradar.core.engine.ar.CommaArLane
import com.openradar.core.engine.ar.CommaArLead
import com.openradar.core.engine.ar.CommaArSettings
import com.openradar.core.engine.ar.CommaArTelemetry
import com.openradar.core.engine.ar.CommaArVideoFrameHeader
import com.openradar.core.engine.ar.geoToCarFrame
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.MapThreat
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.model.ThreatSeverity
import com.openradar.core.engine.navigation.ActiveNavigationState
import com.openradar.core.engine.navigation.NavManeuverType
import com.openradar.core.engine.navigation.NavRoute
import com.openradar.core.engine.navigation.NavStep
import com.openradar.core.engine.settings.OpenRadarSettings
import com.openradar.core.engine.settings.SettingsCodec
import com.openradar.core.engine.threat.AircraftTrack
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.tan

class CommaArProjectionTest {

    @Test
    fun carvVideoHeader_roundTripsLittleEndianAndRejectsMalformedPackets() {
        val payload = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x29, 0x7F.toByte(), 0xAA.toByte())
        val largeUnsignedFrameId = 0x8000_0123L // Exceeds signed Int.MAX_VALUE to verify uint32 handling
        val tsEofNs = 1_780_123_456_789_012_345L

        val header = CommaArVideoFrameHeader(
            version = CommaArVideoFrameHeader.VERSION_1,
            camId = CommaArVideoFrameHeader.CAM_WIDE,
            codec = CommaArVideoFrameHeader.CODEC_HEVC,
            flags = CommaArVideoFrameHeader.FLAG_KEYFRAME,
            width = 1928,
            height = 1208,
            frameId = largeUnsignedFrameId,
            timestampEofNs = tsEofNs,
            payloadLen = payload.size,
        )

        val packet = header.encodePacket(payload)
        assertEquals(CommaArVideoFrameHeader.HEADER_SIZE + payload.size, packet.size)
        assertEquals('C'.code.toByte(), packet[0])
        assertEquals('A'.code.toByte(), packet[1])
        assertEquals('R'.code.toByte(), packet[2])
        assertEquals('V'.code.toByte(), packet[3])

        val parsed = CommaArVideoFrameHeader.parse(packet)
        assertNotNull("Valid CARV packet should parse cleanly", parsed)
        val (parsedHeader, parsedPayload) = parsed!!
        assertEquals(1, parsedHeader.version)
        assertEquals(CommaArVideoFrameHeader.CAM_WIDE, parsedHeader.camId)
        assertEquals("wide", parsedHeader.camName)
        assertEquals(CommaArVideoFrameHeader.CODEC_HEVC, parsedHeader.codec)
        assertEquals("HEVC", parsedHeader.codecName)
        assertTrue(parsedHeader.isKeyframe)
        assertEquals(1928, parsedHeader.width)
        assertEquals(1208, parsedHeader.height)
        assertEquals(largeUnsignedFrameId, parsedHeader.frameId)
        assertEquals(tsEofNs, parsedHeader.timestampEofNs)
        assertEquals(payload.size, parsedHeader.payloadLen)
        assertArrayEquals(payload, parsedPayload)

        // Zero-length payload packet (exact 28 bytes) is valid
        val emptyHeader = header.copy(camId = CommaArVideoFrameHeader.CAM_NARROW, codec = CommaArVideoFrameHeader.CODEC_H264, flags = 0, payloadLen = 0)
        val emptyParsed = CommaArVideoFrameHeader.parse(emptyHeader.encodePacket(ByteArray(0)))
        assertNotNull(emptyParsed)
        assertFalse(emptyParsed!!.first.isKeyframe)
        assertEquals("narrow", emptyParsed.first.camName)
        assertEquals("H264", emptyParsed.first.codecName)
        assertEquals(0, emptyParsed.second.size)

        // Malformed packet rejections
        assertNull("Header shorter than 28 bytes must fail", CommaArVideoFrameHeader.parse(packet.copyOf(27)))
        assertNull("Empty array must fail", CommaArVideoFrameHeader.parse(ByteArray(0)))

        val badMagic = packet.copyOf().apply { this[0] = 'X'.code.toByte() }
        assertNull("Bad magic must fail", CommaArVideoFrameHeader.parse(badMagic))

        val badVersion = packet.copyOf().apply { this[4] = 2 }
        assertNull("Unsupported version must fail", CommaArVideoFrameHeader.parse(badVersion))

        val truncatedPayload = packet.copyOf(packet.size - 1)
        assertNull("Truncated payload exceeding packet bounds must fail", CommaArVideoFrameHeader.parse(truncatedPayload))

        val hugePayloadLen = packet.copyOf().apply {
            this[24] = 0xFF.toByte()
            this[25] = 0xFF.toByte()
            this[26] = 0xFF.toByte()
            this[27] = 0xFF.toByte()
        }
        assertNull("Overflow uint32 payloadLen must fail", CommaArVideoFrameHeader.parse(hugePayloadLen))
    }

    @Test
    fun commaArJson_deserializesBeaconAndFullTelemetryIncludingFlexibleEdges() {
        val beaconJson = """
            {
              "proto": "comma-ar-link-v1",
              "dongleId": "a1b2c3d4e5f60708",
              "deviceType": "mici",
              "carFingerprint": "KIA_STINGER_2022",
              "wsPort": 8091,
              "cameras": ["wide", "narrow", "qcam"],
              "started": true,
              "extraFutureKey": 123
            }
        """.trimIndent()

        val beacon = CommaArCodec.parseBeacon("\uFEFF$beaconJson").getOrThrow()
        assertEquals("comma-ar-link-v1", beacon.proto)
        assertEquals("a1b2c3d4e5f60708", beacon.dongleId)
        assertEquals("mici", beacon.deviceType)
        assertEquals("KIA_STINGER_2022", beacon.carFingerprint)
        assertEquals(8091, beacon.wsPort)
        assertEquals(listOf("wide", "narrow", "qcam"), beacon.cameras)
        assertTrue(beacon.started)

        val telemetryJson = """
            {
              "type": "telemetry",
              "tsNs": 1780123456000000000,
              "frameId": 42019,
              "cam": "wide",
              "camWidth": 1928,
              "camHeight": 1208,
              "focalPx": 567.0,
              "isFisheye": true,
              "calibTransform": [964.0, 567.0, 0.0, 604.0, 0.0, 567.0, 1.0, 0.0, 0.0],
              "rpyCalib": [0.001, -0.02, 0.01],
              "wideFromDeviceEuler": [0.0, 0.005, -0.003],
              "camHeightM": 1.24,
              "vEgoMps": 29.05,
              "steerDeg": -3.2,
              "leftBlinker": false,
              "rightBlinker": true,
              "engaged": true,
              "latActive": true,
              "latMode": "MADS_CHRONOS",
              "hbaActive": true,
              "hbaHigh": false,
              "hbaReason": "ONCOMING_TRAFFIC",
              "started": true,
              "gpsValid": true,
              "gpsLat": 39.9612,
              "gpsLon": -82.9988,
              "gpsBearingDeg": 12.5,
              "gpsAltM": 248.4,
              "path": [[5.0, 0.0, 1.24], [20.0, 0.4, 1.24]],
              "lanes": [
                {"prob": 0.92, "pts": [[5.0, -1.8, 1.24], [30.0, -1.7, 1.24]]}
              ],
              "edges": [
                {"prob": 0.85, "pts": [[5.0, -3.6, 1.24], [30.0, -3.5, 1.24]]},
                [[5.0, 3.6, 1.24], [30.0, 3.5, 1.24]]
              ],
              "leads": [
                {"dRel": 34.5, "yRel": -0.2, "vRel": -1.8, "prob": 0.99, "radar": true}
              ]
            }
        """.trimIndent()

        val t = CommaArCodec.parseTelemetry(telemetryJson).getOrThrow()
        assertEquals("telemetry", t.type)
        assertEquals(1780123456000000000L, t.tsNs)
        assertEquals(42019L, t.frameId)
        assertEquals("wide", t.cam)
        assertEquals(1928, t.camWidth)
        assertEquals(1208, t.camHeight)
        assertEquals(567.0, t.focalPx, 1e-6)
        assertTrue(t.isFisheye)
        assertEquals(9, t.calibTransform.size)
        assertEquals(3, t.rpyCalib.size)
        assertEquals(3, t.wideFromDeviceEuler.size)
        assertEquals(1.24, t.camHeightM, 1e-6)
        assertEquals(29.05, t.vEgoMps, 1e-6)
        assertEquals(-3.2, t.steerDeg, 1e-6)
        assertFalse(t.leftBlinker)
        assertTrue(t.rightBlinker)
        assertTrue(t.engaged)
        assertTrue(t.latActive)
        assertEquals("MADS_CHRONOS", t.latMode)
        assertTrue(t.hbaActive)
        assertFalse(t.hbaHigh)
        assertEquals("ONCOMING_TRAFFIC", t.hbaReason)
        assertTrue(t.started)
        assertTrue(t.gpsValid)
        assertEquals(39.9612, t.gpsLat, 1e-6)
        assertEquals(-82.9988, t.gpsLon, 1e-6)
        assertEquals(12.5, t.gpsBearingDeg, 1e-6)
        assertEquals(248.4, t.gpsAltM, 1e-6)
        assertEquals(2, t.path.size)
        assertEquals(1, t.lanes.size)
        assertEquals(0.92, t.lanes[0].prob, 1e-6)
        assertEquals(2, t.edges.size)
        assertEquals(0.85, t.edges[0].prob, 1e-6)
        assertEquals(1.0, t.edges[1].prob, 1e-6)
        assertEquals(2, t.edges[1].pts.size)
        assertEquals(1, t.leads.size)
        assertEquals(34.5, t.leads[0].dRel, 1e-6)
        assertTrue(t.leads[0].radar)
    }

    @Test
    fun pinholeProjection_vanishingPointRoadPlaneFocalLengthsAndCenterCrop() {
        val camViewport = ArViewport(1928f, 1208f) // 1:1 with camera resolution
        val wideCam = ArCameraModel(camWidth = 1928, camHeight = 1208, focalPx = 567.0)
        val narrowCam = ArCameraModel(camWidth = 1928, camHeight = 1208, focalPx = 2648.0)

        // 1. Vanishing point (100, 0, 0) projects to exact optical center
        val vp = wideCam.project(100.0, 0.0, 0.0, camViewport)!!
        assertEquals(964f, vp.x, 0.05f)
        assertEquals(604f, vp.y, 0.05f)
        assertEquals(100f, vp.depthMeters, 0.05f)

        // 2. Road asphalt point (20, 0, 1.22) projects strictly below horizon at exact pinhole Y
        val roadPt = wideCam.project(20.0, 0.0, 1.22, camViewport)!!
        assertEquals(964f, roadPt.x, 0.05f)
        val expectedRoadY = (604.0 + 567.0 * (1.22 / 20.0)).toFloat()
        assertEquals(expectedRoadY, roadPt.y, 0.05f)
        assertTrue("Road point must be below horizon", roadPt.y > vp.y)

        // 3. Points behind or <= 0.5 m from camera are rejected
        assertNull(wideCam.project(0.5, 0.0, 1.22, camViewport))
        assertNull(wideCam.project(-10.0, 0.0, 1.22, camViewport))

        // 4. Narrow vs wide focal length scaling
        val wideRight = wideCam.project(20.0, 2.0, 1.22, camViewport)!!
        val narrowRight = narrowCam.project(20.0, 2.0, 1.22, camViewport)!!
        val wideDx = wideRight.x - 964f
        val narrowDx = narrowRight.x - 964f
        assertTrue("Narrow lens must magnify horizontal offset vs wide lens", narrowDx > wideDx * 4.5f)
        assertEquals(2648.0 / 567.0, (narrowDx / wideDx).toDouble(), 1e-3)

        // 5. CENTER_CROP aspect fill on wider (1920x1080) and taller split (800x1080) viewports
        val hdViewport = ArViewport(1920f, 1080f) // wider aspect than 1928x1208 -> width-matched, vertical crop
        val hdVp = wideCam.vanishingPoint(hdViewport)!!
        assertEquals(960f, hdVp.x, 0.05f)
        assertEquals(540f, hdVp.y, 0.05f)
        val hdScale = 1920.0 / 1928.0
        val hdRoad = wideCam.project(20.0, 0.0, 1.22, hdViewport)!!
        assertEquals((540.0 + 567.0 * hdScale * (1.22 / 20.0)).toFloat(), hdRoad.y, 0.1f)

        val splitViewport = ArViewport(800f, 1080f) // taller aspect than 1928x1208 -> height-matched, horizontal crop
        val splitVp = wideCam.vanishingPoint(splitViewport)!!
        assertEquals(400f, splitVp.x, 0.05f)
        assertEquals(540f, splitVp.y, 0.05f)
        val splitScale = 1080.0 / 1208.0
        val splitRight = wideCam.project(20.0, 2.0, 1.22, splitViewport)!!
        assertEquals((400.0 + 567.0 * splitScale * (2.0 / 20.0)).toFloat(), splitRight.x, 0.1f)

        // 6. Fallback rpyCalib rotation shifts vanishing point accurately by pitch & yaw
        val pitchRad = 0.05 // positive pitch raises horizon (smaller v)
        val yawRad = 0.04   // positive yaw shifts VP right (larger u)
        val tiltedCam = ArCameraModel(
            camWidth = 1928,
            camHeight = 1208,
            focalPx = 567.0,
            rpyCalib = listOf(0.0, pitchRad, yawRad),
        )
        val tiltedVp = tiltedCam.vanishingPoint(camViewport)!!
        assertEquals((964.0 + 567.0 * tan(yawRad)).toFloat(), tiltedVp.x, 0.2f)
        assertEquals((604.0 - 567.0 * tan(pitchRad) / kotlin.math.cos(yawRad)).toFloat(), tiltedVp.y, 0.2f)

        // Explicit 9-element matrix reproduces identical projection
        val explicitCam = ArCameraModel(
            camWidth = 1928,
            camHeight = 1208,
            focalPx = 567.0,
            calibTransform = tiltedCam.calibTransformList(),
        )
        val explicitRoad = explicitCam.project(25.0, -1.5, 1.22, hdViewport)!!
        val tiltedRoad = tiltedCam.project(25.0, -1.5, 1.22, hdViewport)!!
        assertEquals(tiltedRoad.x, explicitRoad.x, 1e-4f)
        assertEquals(tiltedRoad.y, explicitRoad.y, 1e-4f)
    }

    @Test
    fun geoToCarFrame_convertsBearingsAndProjectsSkyAircraftAt2000FtAglAboveHorizon() {
        val ego = GeoPoint(39.9612, -82.9988)
        val egoAltM = 250.0
        val camHeightM = 1.22

        val north100 = ego.offsetBy(100.0, 0.0)
        val east100 = ego.offsetBy(100.0, 90.0)
        val south100 = ego.offsetBy(100.0, 180.0)

        // Facing North (0 deg): North is straight ahead, East is right
        val nWhenNorth = geoToCarFrame(ego.lat, ego.lon, 0.0, egoAltM, north100.lat, north100.lon, egoAltM, camHeightM)
        assertEquals(100.0, nWhenNorth.xFwd, 0.2)
        assertEquals(0.0, nWhenNorth.yRight, 0.2)
        assertEquals(1.22, nWhenNorth.zDown, 1e-6)

        val eWhenNorth = geoToCarFrame(ego.lat, ego.lon, 0.0, egoAltM, east100.lat, east100.lon, egoAltM, camHeightM)
        assertEquals(0.0, eWhenNorth.xFwd, 0.2)
        assertEquals(100.0, eWhenNorth.yRight, 0.2)

        // Facing East (90 deg): East is straight ahead, North is left (-100), South is right (+100)
        val eWhenEast = geoToCarFrame(ego.lat, ego.lon, 90.0, egoAltM, east100.lat, east100.lon, egoAltM, camHeightM)
        assertEquals(100.0, eWhenEast.xFwd, 0.2)
        assertEquals(0.0, eWhenEast.yRight, 0.2)

        val nWhenEast = geoToCarFrame(ego.lat, ego.lon, 90.0, egoAltM, north100.lat, north100.lon, egoAltM, camHeightM)
        assertEquals(0.0, nWhenEast.xFwd, 0.2)
        assertEquals(-100.0, nWhenEast.yRight, 0.2)

        val sWhenEast = geoToCarFrame(ego.lat, ego.lon, 90.0, egoAltM, south100.lat, south100.lon, egoAltM, camHeightM)
        assertEquals(0.0, sWhenEast.xFwd, 0.2)
        assertEquals(100.0, sWhenEast.yRight, 0.2)

        // Antimeridian longitude wrap (+179.999 -> -179.999 is ~222 m East near equator, not 40,000 km West)
        val antiCar = geoToCarFrame(0.0, 179.999, 90.0, 0.0, 0.0, -179.999, 0.0, camHeightM)
        assertTrue("Antimeridian wrap should place target ~222 m ahead, got ${antiCar.xFwd}", antiCar.xFwd in 200.0..240.0)

        // 3D Sky elevation test: ADS-B aircraft 1,500 m ahead at 2,000 ft AGL (~609.6 m above ego)
        val aircraftPos = ego.offsetBy(1_500.0, 0.0)
        val aircraftAltM = egoAltM + (2_000.0 * ArSceneBuilder.FEET_TO_METERS)
        val skyCar = geoToCarFrame(ego.lat, ego.lon, 0.0, egoAltM, aircraftPos.lat, aircraftPos.lon, aircraftAltM, camHeightM)
        assertEquals(1_500.0, skyCar.xFwd, 2.0)
        assertEquals(0.0, skyCar.yRight, 2.0)
        assertEquals(1.22 - 609.6, skyCar.zDown, 0.05)

        val cam = ArCameraModel(1928, 1208, 567.0)
        val viewport = ArViewport(1928f, 1208f)
        val horizonY = cam.vanishingPoint(viewport)!!.y
        val skyScreen = cam.project(skyCar, viewport)!!
        val expectedSkyY = (604.0 + 567.0 * ((1.22 - 609.6) / 1_500.0)).toFloat()
        assertEquals(expectedSkyY, skyScreen.y, 1.0f)
        assertTrue("2,000 ft AGL aircraft must project well above horizon (${skyScreen.y} < $horizonY)", skyScreen.y < horizonY - 200f)
    }

    @Test
    fun arSceneBuilder_fusesChronosPathLeadsNavCarpetTurnArrowThreatsAndSkyAircraft() {
        val ego = GeoPoint(39.9612, -82.9988)
        val egoBearing = 0.0 // Heading due North
        val egoAltM = 250.0
        val viewport = ArViewport(1920f, 1080f)
        val camera = ArCameraModel(camWidth = 1928, camHeight = 1208, focalPx = 567.0)

        // Telemetry with Chronos path, lanes, road edges, and two leads
        val telemetry = CommaArTelemetry(
            cam = "wide",
            camWidth = 1928,
            camHeight = 1208,
            focalPx = 567.0,
            camHeightM = 1.22,
            vEgoMps = 26.8,
            engaged = true,
            latActive = true,
            latMode = "CHRONOS",
            gpsValid = true,
            gpsLat = ego.lat,
            gpsLon = ego.lon,
            gpsBearingDeg = egoBearing,
            gpsAltM = egoAltM,
            path = listOf(
                listOf(4.0, 0.0, 1.22),
                listOf(12.0, 0.0, 1.22),
                listOf(25.0, 0.1, 1.22),
                listOf(45.0, 0.3, 1.22),
                listOf(70.0, 0.5, 1.22),
            ),
            lanes = listOf(
                CommaArLane(prob = 0.95, pts = listOf(listOf(5.0, -1.8, 1.22), listOf(25.0, -1.8, 1.22), listOf(55.0, -1.8, 1.22))),
                CommaArLane(prob = 0.90, pts = listOf(listOf(5.0, 1.8, 1.22), listOf(25.0, 1.8, 1.22), listOf(55.0, 1.8, 1.22))),
                CommaArLane(prob = 0.01, pts = listOf(listOf(5.0, -5.0, 1.22), listOf(25.0, -5.0, 1.22))), // Below prob threshold -> skipped
            ),
            edges = listOf(
                CommaArLane(prob = 0.85, pts = listOf(listOf(5.0, -3.6, 1.22), listOf(55.0, -3.6, 1.22))),
                CommaArLane(prob = 0.85, pts = listOf(listOf(5.0, 3.6, 1.22), listOf(55.0, 3.6, 1.22))),
            ),
            leads = listOf(
                CommaArLead(dRel = 30.0, yRel = 0.0, vRel = -2.5, prob = 0.98, radar = true),
                CommaArLead(dRel = 45.0, yRel = 3.5, vRel = 1.0, prob = 0.85, radar = false), // Positive yRel = left lane
            ),
        )

        // OpenRadar navigation route: 200 m north -> right turn onto Polaris Pkwy (250 m east)
        val turnPt = ego.offsetBy(200.0, 0.0)
        val destPt = turnPt.offsetBy(250.0, 90.0)
        val route = NavRoute(
            id = "ar-test-route",
            destinationName = "Polaris Pkwy",
            destination = destPt,
            geometry = listOf(ego.offsetBy(50.0, 180.0), ego, turnPt, destPt),
            steps = listOf(
                NavStep(0, NavManeuverType.DEPART, "Head north on High St", "High St", 200.0, 12.0, ego, 1),
                NavStep(1, NavManeuverType.RIGHT, "Turn right onto Polaris Pkwy", "Polaris Pkwy", 250.0, 15.0, turnPt, 2),
                NavStep(2, NavManeuverType.ARRIVE, "Arrive at destination", "Polaris Pkwy", 0.0, 0.0, destPt, 3),
            ),
            totalDistanceMeters = 450.0,
            totalDurationSeconds = 27.0,
        )
        val navState = ActiveNavigationState(
            route = route,
            currentStepIndex = 1,
            currentStep = route.steps[1],
            nextStep = route.steps[2],
            distanceToManeuverMeters = 200.0,
            remainingRouteMeters = 450.0,
            remainingDurationSeconds = 27.0,
        )

        // Road threats: near police, slightly farther speed camera at almost same screen pixel (tests declutter),
        // far police within 1,500 m, behind police (excluded), out-of-range police (excluded), laser bogey (excluded)
        val threats = listOf(
            MapThreat("pol_near", ThreatKind.POLICE, ThreatSeverity.HIGH, ego.offsetBy(160.0, 0.0), "Police Ahead", inPathOfTravel = true),
            MapThreat("cam_mid", ThreatKind.CAMERA, ThreatSeverity.MEDIUM, ego.offsetBy(175.0, 0.0), "Speed Camera", inPathOfTravel = true),
            MapThreat("pol_far", ThreatKind.POLICE, ThreatSeverity.MEDIUM, ego.offsetBy(700.0, 10.0), "Police Far", inPathOfTravel = true),
            MapThreat("pol_behind", ThreatKind.POLICE, ThreatSeverity.HIGH, ego.offsetBy(120.0, 180.0), "Behind"),
            MapThreat("pol_too_far", ThreatKind.POLICE, ThreatSeverity.ADVISORY, ego.offsetBy(1_800.0, 0.0), "Too Far"),
            MapThreat("rd_laser", ThreatKind.LASER, ThreatSeverity.CRITICAL, ego, "LASER"),
        )

        // Sky ADS-B aircraft:
        // 1. Patrol helicopter ahead at 1,800 m and ~2,820 ft MSL (~2,000 ft AGL above 250 m / 820 ft MSL)
        // 2. Orbiting state-trooper aircraft behind-left at -125 deg (outside camera FOV -> directional sky compass)
        val aircraft = listOf(
            AircraftTrack(
                hex = "A12345",
                callsign = "OHP1",
                registration = "N1OHP",
                position = ego.offsetBy(1_800.0, 5.0),
                altitudeFeet = 2_820,
                groundSpeedKnots = 85.0,
                trackDeg = 180.0,
                category = "A7",
                isOrbiting = true,
                cumulativeTurnDeg = 310.0,
            ),
            AircraftTrack(
                hex = "A99999",
                callsign = "TROOP2",
                registration = "N2SP",
                position = ego.offsetBy(2_400.0, 235.0), // -125 deg relative to North
                altitudeFeet = 2_500,
                groundSpeedKnots = 90.0,
                trackDeg = 45.0,
                category = "A1",
                isOrbiting = true,
                cumulativeTurnDeg = 280.0,
            ),
        )

        val scene = ArSceneBuilder.build(
            camera = camera,
            viewport = viewport,
            telemetry = telemetry,
            egoPos = ego,
            egoBearingDeg = egoBearing,
            egoAltM = egoAltM,
            navState = navState,
            threats = threats,
            aircraft = aircraft,
            settings = CommaArSettings(),
        )

        // Horizon
        assertEquals(540f, scene.horizonY, 0.5f)

        // Chronos path ribbon sits on exact same road-plane y as lanes at x=25 m
        assertEquals(5, scene.pathLeftEdge.size)
        assertEquals(scene.pathLeftEdge.size, scene.pathRightEdge.size)
        for (i in scene.pathLeftEdge.indices) {
            assertTrue("Path left X must be < right X", scene.pathLeftEdge[i].x < scene.pathRightEdge[i].x)
            assertTrue("Path must sit below horizon", scene.pathLeftEdge[i].y > scene.horizonY)
        }
        assertEquals(
            "Chronos path and lane line at x=25 m must share the same road-plane screen Y",
            scene.laneLines[0].points[1].y,
            scene.pathLeftEdge[2].y,
            0.5f,
        )

        // Lanes (low-prob lane filtered) & road edges
        assertEquals(2, scene.laneLines.size)
        assertEquals(2, scene.roadEdges.size)

        // Lead vehicle brackets (sorted far-to-near, widthPx scaled by 1.9 * effectiveFocal / dRel)
        assertEquals(2, scene.leads.size)
        val farLead = scene.leads[0]
        val nearLead = scene.leads[1]
        assertEquals(45.0, farLead.dRel, 1e-6)
        assertEquals(30.0, nearLead.dRel, 1e-6)
        assertTrue("Radar flag preserved on near lead", nearLead.radar)
        assertEquals(-2.5, nearLead.vRel, 1e-6)
        val expectedNearWidth = (1.9 * camera.effectiveFocalPx(viewport) / 30.0).toFloat()
        assertEquals(expectedNearWidth, nearLead.widthPx, 0.25f)
        assertTrue("Left-lane lead (yRel > 0) must project left of center", farLead.x < scene.horizonX - 20f)
        assertEquals(scene.horizonX, nearLead.x, 1.0f)

        // Nav route carpet (densified smoothly up to 350 m, including right turn leg)
        assertTrue("Nav carpet should have dense projected ribbon points", scene.navCarpetLeft.size >= 25)
        assertEquals(scene.navCarpetLeft.size, scene.navCarpetRight.size)
        assertTrue("First carpet segment left < right", scene.navCarpetLeft.first().x < scene.navCarpetRight.first().x)

        // Nav turn arrow
        val turnArrow = scene.navTurnArrow
        assertNotNull(turnArrow)
        assertEquals(NavManeuverType.RIGHT, turnArrow!!.maneuver)
        assertEquals(200.0, turnArrow.distanceMeters, 0.5)
        assertEquals("Polaris Pkwy", turnArrow.roadName)
        assertEquals("Turn right onto Polaris Pkwy", turnArrow.instruction)
        assertEquals(0, turnArrow.offScreenDir)
        assertNotNull(turnArrow.screenPoint)
        assertTrue(turnArrow.screenPoint!!.y > scene.horizonY)

        // Road threats: only 3 eligible ahead within 1,500 m, sorted far-to-near, closer scales larger, decluttered!
        assertEquals(3, scene.roadThreats.size)
        assertEquals("pol_far", scene.roadThreats[0].threat.id)
        assertEquals("cam_mid", scene.roadThreats[1].threat.id)
        assertEquals("pol_near", scene.roadThreats[2].threat.id)
        assertTrue(
            "Near threat scale (${scene.roadThreats[2].scale}) must exceed far threat scale (${scene.roadThreats[0].scale})",
            scene.roadThreats[2].scale > scene.roadThreats[0].scale,
        )
        // Overlap decluttering: pol_near (HIGH) keeps road anchor while overlapping cam_mid (MEDIUM) lifts upward
        val camY = scene.roadThreats[1].screenPoint.y
        val nearPolY = scene.roadThreats[2].screenPoint.y
        assertTrue(
            "Overlapping threats should be decluttered vertically (camY=$camY, nearPolY=$nearPolY)",
            abs(camY - nearPolY) >= 40f,
        )

        // Sky ADS-B aircraft: 1 in-view above horizon, 1 off-screen orbiting patrol with directional bearing
        assertEquals(2, scene.skyAircraft.size)
        val ohp1 = scene.skyAircraft.first { it.callsign == "OHP1" }
        assertTrue("OHP1 should be in camera FOV", ohp1.inView)
        assertTrue("OHP1 should be flagged as patrol", ohp1.isPatrol)
        assertTrue("OHP1 should be orbiting", ohp1.isOrbiting)
        assertEquals(2_820, ohp1.altitudeFt)
        assertNotNull(ohp1.screenPoint)
        assertTrue("OHP1 must project into the sky above horizon", ohp1.screenPoint!!.y < scene.horizonY - 100f)

        val troop2 = scene.skyAircraft.first { it.callsign == "TROOP2" }
        assertFalse("TROOP2 behind-left must have inView=false", troop2.inView)
        assertNull("TROOP2 behind camera has null screenPoint", troop2.screenPoint)
        assertTrue("TROOP2 should be flagged as patrol", troop2.isPatrol)
        assertTrue("TROOP2 should be orbiting", troop2.isOrbiting)
        assertEquals(-125.0, troop2.edgeBearingDeg, 1.0)

        // Off-screen turn arrow direction check (turn 90 deg left of heading)
        val leftStep = NavStep(1, NavManeuverType.LEFT, "Turn left", "West St", 50.0, 5.0, ego.offsetBy(50.0, 270.0), 1)
        val leftTurnScene = ArSceneBuilder.build(
            camera = camera,
            viewport = viewport,
            egoPos = ego,
            egoBearingDeg = 0.0,
            egoAltM = egoAltM,
            navState = navState.copy(currentStep = leftStep, distanceToManeuverMeters = 50.0),
        )
        assertEquals(-1, leftTurnScene.navTurnArrow!!.offScreenDir)

        // Visibility flags suppress individual layers cleanly
        val hiddenScene = ArSceneBuilder.build(
            camera = camera,
            viewport = viewport,
            telemetry = telemetry,
            egoPos = ego,
            egoBearingDeg = egoBearing,
            egoAltM = egoAltM,
            navState = navState,
            threats = threats,
            aircraft = aircraft,
            settings = CommaArSettings(
                showChronosPath = false,
                showLaneLines = false,
                showLeadBrackets = false,
                showNavRouteCarpet = false,
                showNavTurnArrows = false,
                showRoadThreats = false,
                showSkyAircraft = false,
            ),
        )
        assertTrue(hiddenScene.pathLeftEdge.isEmpty())
        assertTrue(hiddenScene.laneLines.isEmpty())
        assertTrue(hiddenScene.roadEdges.isEmpty())
        assertTrue(hiddenScene.leads.isEmpty())
        assertTrue(hiddenScene.navCarpetLeft.isEmpty())
        assertNull(hiddenScene.navTurnArrow)
        assertTrue(hiddenScene.roadThreats.isEmpty())
        assertTrue(hiddenScene.skyAircraft.isEmpty())
    }

    @Test
    fun arModeArbiter_autoTurnTriggerPostTurnHoldAndLensHysteresis() {
        val arbiter = ArModeArbiter()
        val settings = CommaArSettings(
            enabled = true,
            displayMode = ArDisplayMode.AUTO_TURN,
            cameraLens = ArCameraLens.AUTO,
            autoArTriggerDistanceMeters = 280.0,
            autoArHoldAfterTurnSeconds = 4.0,
            wideLensBelowMph = 28.0,
        )

        val origin = GeoPoint(39.9612, -82.9988)
        val turnPt = origin.offsetBy(600.0, 0.0)
        val destPt = turnPt.offsetBy(1_500.0, 90.0)
        val route = NavRoute(
            id = "arbiter-route",
            destinationName = "Dest",
            destination = destPt,
            geometry = listOf(origin, turnPt, destPt),
            steps = listOf(
                NavStep(0, NavManeuverType.DEPART, "Depart", "A", 600.0, 30.0, origin, 0),
                NavStep(1, NavManeuverType.RIGHT, "Turn right", "B", 1_500.0, 60.0, turnPt, 1),
                NavStep(2, NavManeuverType.ARRIVE, "Arrive", "B", 0.0, 0.0, destPt, 2),
            ),
            totalDistanceMeters = 2_100.0,
            totalDurationSeconds = 90.0,
        )

        val farNav = ActiveNavigationState(route = route, currentStepIndex = 1, currentStep = route.steps[1], distanceToManeuverMeters = 500.0)
        val nearNav = farNav.copy(distanceToManeuverMeters = 260.0)
        val jitterNav = farNav.copy(distanceToManeuverMeters = 290.0) // +10 m GPS jitter inside 25 m release hysteresis
        val afterTurnNav = ActiveNavigationState(route = route, currentStepIndex = 2, currentStep = route.steps[2], distanceToManeuverMeters = 1_400.0)

        // 1. Disabled setting always returns OFF even with manual override
        assertEquals(
            ArDisplayMode.OFF,
            arbiter.effectiveDisplayMode(settings.copy(enabled = false), ArDisplayMode.FULLSCREEN, nearNav, 1_000L),
        )

        // 2. Manual overrides honored when enabled
        assertEquals(ArDisplayMode.FULLSCREEN, arbiter.effectiveDisplayMode(settings, ArDisplayMode.FULLSCREEN, farNav, 1_000L))
        assertEquals(ArDisplayMode.SPLIT, arbiter.effectiveDisplayMode(settings, ArDisplayMode.SPLIT, null, 1_000L))
        assertEquals(ArDisplayMode.OFF, arbiter.effectiveDisplayMode(settings, ArDisplayMode.OFF, nearNav, 1_000L))

        // 3. AUTO_TURN lifecycle: OFF at 500 m -> SPLIT at 260 m -> no flap on 290 m jitter -> holds 4.0 s after turn -> OFF
        assertEquals(ArDisplayMode.OFF, arbiter.effectiveDisplayMode(settings, null, farNav, 10_000L))
        assertEquals(ArDisplayMode.SPLIT, arbiter.effectiveDisplayMode(settings, null, nearNav, 15_000L))
        assertEquals(ArDisplayMode.SPLIT, arbiter.effectiveDisplayMode(settings, null, jitterNav, 15_500L))
        assertEquals(ArDisplayMode.SPLIT, arbiter.effectiveDisplayMode(settings, null, nearNav.copy(distanceToManeuverMeters = 20.0), 19_000L))

        // Turn completes at t = 20_000 ms -> enters 4,000 ms hold window [20_000, 24_000)
        assertEquals(ArDisplayMode.SPLIT, arbiter.effectiveDisplayMode(settings, null, afterTurnNav, 20_000L))
        assertEquals(ArDisplayMode.SPLIT, arbiter.effectiveDisplayMode(settings, null, afterTurnNav, 22_500L))
        assertEquals(ArDisplayMode.SPLIT, arbiter.effectiveDisplayMode(settings, null, afterTurnNav, 23_999L))
        assertEquals(ArDisplayMode.OFF, arbiter.effectiveDisplayMode(settings, null, afterTurnNav, 24_000L))

        // 4. AUTO lens switching with hysteresis (wide <= 28 mph or turn <= 340 m; narrow > 34 mph and clear)
        // Low speed -> WIDE
        assertEquals(ArCameraLens.WIDE, arbiter.desiredCameraLens(settings, speedMph = 25.0, navState = null, currentLens = ArCameraLens.NARROW))
        assertEquals(ArCameraLens.WIDE, arbiter.desiredCameraLens(settings, speedMph = 28.0, navState = null, currentLens = ArCameraLens.NARROW))

        // Deadband (28..34 mph) rising from WIDE -> stays WIDE (no flapping)
        assertEquals(ArCameraLens.WIDE, arbiter.desiredCameraLens(settings, speedMph = 31.0, navState = null, currentLens = ArCameraLens.WIDE))
        assertEquals(ArCameraLens.WIDE, arbiter.desiredCameraLens(settings, speedMph = 34.0, navState = null, currentLens = ArCameraLens.WIDE))

        // Strictly above 34 mph & clear of turns -> switches to NARROW
        assertEquals(ArCameraLens.NARROW, arbiter.desiredCameraLens(settings, speedMph = 34.5, navState = null, currentLens = ArCameraLens.WIDE))

        // Deadband (28..34 mph) falling from NARROW -> stays NARROW (no flapping)
        assertEquals(ArCameraLens.NARROW, arbiter.desiredCameraLens(settings, speedMph = 31.0, navState = null, currentLens = ArCameraLens.NARROW))

        // Highway speed (65 mph) approaching turn within trigger + 60 m (340 m) -> switches to WIDE
        val preTurnNav = farNav.copy(distanceToManeuverMeters = 335.0)
        assertEquals(ArCameraLens.WIDE, arbiter.desiredCameraLens(settings, speedMph = 65.0, navState = preTurnNav, currentLens = ArCameraLens.NARROW))
        assertEquals("wide", arbiter.desiredCameraName(settings, speedMph = 65.0, navState = preTurnNav, currentCameraName = "narrow"))

        // Clear of turn (500 m > 340 m) at 65 mph -> switches back to NARROW
        assertEquals(ArCameraLens.NARROW, arbiter.desiredCameraLens(settings, speedMph = 65.0, navState = farNav, currentLens = ArCameraLens.WIDE))
        assertEquals("narrow", arbiter.desiredCameraName(settings, speedMph = 65.0, navState = farNav, currentCameraName = "wide"))

        // Explicit camera lens locks always override AUTO heuristics
        assertEquals(ArCameraLens.NARROW, arbiter.desiredCameraLens(settings.copy(cameraLens = ArCameraLens.NARROW), speedMph = 5.0, navState = nearNav, currentLens = ArCameraLens.WIDE))
        assertEquals(ArCameraLens.QCAM, arbiter.desiredCameraLens(settings.copy(cameraLens = ArCameraLens.QCAM), speedMph = 70.0, navState = null, currentLens = ArCameraLens.NARROW))
        assertEquals(ArCameraLens.WIDE, arbiter.desiredCameraLens(settings.copy(cameraLens = ArCameraLens.WIDE), speedMph = 80.0, navState = null, currentLens = ArCameraLens.NARROW))
    }

    @Test
    fun settingsCodec_roundTripsDefaultAndCustomizedCommaArSettingsWithBackwardsCompatibility() {
        // Legacy JSON missing `commaAr` parses cleanly with exact defaults
        val legacy = SettingsCodec.parse("""{"schemaVersion":1,"activeProfileId":"default"}""").getOrThrow()
        assertEquals(CommaArSettings(), legacy.commaAr)
        assertTrue(legacy.commaAr.enabled)
        assertTrue(legacy.commaAr.autoDiscover)
        assertEquals("", legacy.commaAr.manualHost)
        assertEquals(8091, legacy.commaAr.wsPort)
        assertEquals(8092, legacy.commaAr.discoveryPort)
        assertEquals(ArDisplayMode.AUTO_TURN, legacy.commaAr.displayMode)
        assertEquals(ArCameraLens.AUTO, legacy.commaAr.cameraLens)
        assertEquals(280.0, legacy.commaAr.autoArTriggerDistanceMeters, 1e-6)
        assertEquals(4.0, legacy.commaAr.autoArHoldAfterTurnSeconds, 1e-6)
        assertEquals(28.0, legacy.commaAr.wideLensBelowMph, 1e-6)
        assertEquals(0.42f, legacy.commaAr.splitMapFraction, 1e-5f)

        // Customized CommaArSettings round-trip with UTF-8 BOM
        val customAr = CommaArSettings(
            enabled = true,
            autoDiscover = false,
            manualHost = "192.168.43.1",
            wsPort = 9091,
            discoveryPort = 9092,
            displayMode = ArDisplayMode.SPLIT,
            cameraLens = ArCameraLens.NARROW,
            autoArTriggerDistanceMeters = 350.0,
            autoArHoldAfterTurnSeconds = 6.5,
            wideLensBelowMph = 32.0,
            splitMapFraction = 0.38f,
            showChronosPath = true,
            showLaneLines = false,
            showLeadBrackets = true,
            showNavRouteCarpet = true,
            showNavTurnArrows = false,
            showRoadThreats = true,
            showSkyAircraft = false,
            showCommaStatusPills = false,
        )
        val encoded = SettingsCodec.encode(OpenRadarSettings(commaAr = customAr))
        val parsed = SettingsCodec.parse("\uFEFF$encoded").getOrThrow()
        assertEquals(customAr, parsed.commaAr)
    }

    @Test
    fun navCarpetAndArrows_lockStrictlyInsideC4PlannerEvenWithGpsLaneBias() {
        val ego = GeoPoint(39.9612, -82.9988)
        val viewport = ArViewport(1920f, 1080f)
        val camera = ArCameraModel(camWidth = 1928, camHeight = 1208, focalPx = 567.0)

        // C4 planner runs 4..80 m straight ahead with subtle real road curvature
        val telemetry = CommaArTelemetry(
            cam = "wide",
            camWidth = 1928,
            camHeight = 1208,
            focalPx = 567.0,
            camHeightM = 1.22,
            vEgoMps = 32.0,
            engaged = true,
            latActive = true,
            gpsValid = true,
            gpsLat = ego.lat,
            gpsLon = ego.lon,
            gpsBearingDeg = 0.0,
            path = listOf(
                listOf(4.0, 0.0, 1.22),
                listOf(15.0, 0.1, 1.22),
                listOf(35.0, 0.25, 1.22),
                listOf(60.0, 0.4, 1.22),
                listOf(80.0, 0.5, 1.22),
            ),
        )

        // Route polyline sits 3.5 m to the right (multi-lane highway centerline / GPS bias) with no near turn
        val biasedStart = ego.offsetBy(3.5, 90.0)
        val biasedFar = biasedStart.offsetBy(1_200.0, 0.0)
        val route = NavRoute(
            id = "hwy-cruise",
            destinationName = "Exit 42",
            destination = biasedFar,
            geometry = listOf(biasedStart.offsetBy(30.0, 180.0), biasedStart, biasedFar),
            steps = listOf(
                NavStep(0, NavManeuverType.RAMP_RIGHT, "Take exit 42", "Exit 42", 1_200.0, 40.0, biasedFar, 2),
            ),
            totalDistanceMeters = 1_200.0,
            totalDurationSeconds = 40.0,
        )
        val navState = ActiveNavigationState(
            route = route,
            currentStepIndex = 0,
            currentStep = route.steps[0],
            distanceToManeuverMeters = 1_200.0,
            remainingRouteMeters = 1_200.0,
            remainingDurationSeconds = 40.0,
        )

        val scene = ArSceneBuilder.build(
            camera = camera,
            viewport = viewport,
            telemetry = telemetry,
            egoPos = ego,
            egoBearingDeg = 0.0,
            egoAltM = 250.0,
            navState = navState,
            settings = CommaArSettings(),
        )

        assertTrue("Nav carpet must lock to C4 planner", scene.navCarpetLockedToPlanner)
        assertFalse("Steady-state GPS/lane bias must NOT trigger divergence", scene.navCarpetDiverged)
        assertEquals(-1, scene.navDivergeIndex)
        assertTrue(scene.navCarpetLeft.size >= 10)
        assertEquals(scene.navCarpetLeft.size, scene.navCarpetRight.size)

        // Verify near & far nav edges sit strictly INSIDE the C4 planner edges
        assertTrue(
            "Nav left edge (${scene.navCarpetLeft.first().x}) must sit inside C4 planner left (${scene.pathLeftEdge.first().x})",
            scene.navCarpetLeft.first().x > scene.pathLeftEdge.first().x,
        )
        assertTrue(
            "Nav right edge (${scene.navCarpetRight.first().x}) must sit inside C4 planner right (${scene.pathRightEdge.first().x})",
            scene.navCarpetRight.first().x < scene.pathRightEdge.first().x,
        )
        assertTrue(
            "Nav far tip left (${scene.navCarpetLeft.last().x}) must sit inside C4 planner far left (${scene.pathLeftEdge.last().x})",
            scene.navCarpetLeft.last().x > scene.pathLeftEdge.last().x,
        )
        assertTrue(
            "Nav far tip right (${scene.navCarpetRight.last().x}) must sit inside C4 planner far right (${scene.pathRightEdge.last().x})",
            scene.navCarpetRight.last().x < scene.pathRightEdge.last().x,
        )

        // 3D road chevrons & turn guidance badge must also be seated cleanly inside the planner corridor
        assertTrue("Should project 3D road chevrons inside planner", scene.navRoadArrows.size >= 3)
        for (arrow in scene.navRoadArrows) {
            assertFalse("Cruising chevrons must not be marked diverged", arrow.isDiverged)
            assertFalse("Far turn (>600m) uses straight flow chevrons", arrow.isTurnArrow)
            assertTrue(arrow.polygon.size >= 3)
        }
        val badge = scene.navTurnArrow
        assertNotNull(badge)
        assertTrue("Turn badge must lock cleanly inside planner corridor", badge!!.lockedToPlanner)
        assertEquals(0, badge.offScreenDir)
        assertTrue("Turn badge planner width must be computed", badge.plannerWidthPx > 10f)
    }

    @Test
    fun navCarpet_smoothlyDivergesFromC4PlannerForExitRampAndRendersInLaneTurnArrows() {
        val ego = GeoPoint(39.9612, -82.9988)
        val viewport = ArViewport(1920f, 1080f)
        val camera = ArCameraModel(camWidth = 1928, camHeight = 1208, focalPx = 567.0)

        // C4 planner stays straight down the interstate (y=0 from 4..90 m)
        val telemetry = CommaArTelemetry(
            cam = "wide",
            camWidth = 1928,
            camHeight = 1208,
            focalPx = 567.0,
            camHeightM = 1.22,
            vEgoMps = 26.0,
            engaged = true,
            latActive = true,
            gpsValid = true,
            gpsLat = ego.lat,
            gpsLon = ego.lon,
            gpsBearingDeg = 0.0,
            path = (4..90 step 8).map { x -> listOf(x.toDouble(), 0.0, 1.22) },
            leads = listOf(
                CommaArLead(dRel = 25.0, yRel = 0.0, vRel = 0.0, prob = 0.99, radar = true),
            ),
        )

        // Route goes straight 35 m, then peels sharply right onto an exit ramp (15 m east by 75 m north)
        val p0 = ego
        val pSplit = ego.offsetBy(35.0, 0.0)
        val pRamp1 = ego.offsetBy(55.0, 0.0).offsetBy(6.5, 90.0)
        val pRamp2 = ego.offsetBy(80.0, 0.0).offsetBy(16.0, 90.0)
        val pRamp3 = ego.offsetBy(115.0, 0.0).offsetBy(32.0, 90.0)
        val route = NavRoute(
            id = "exit-ramp-diverge",
            destinationName = "Exit 14B",
            destination = pRamp3,
            geometry = listOf(ego.offsetBy(20.0, 180.0), p0, pSplit, pRamp1, pRamp2, pRamp3),
            steps = listOf(
                NavStep(0, NavManeuverType.RAMP_RIGHT, "Take Exit 14B right", "Exit 14B", 45.0, 4.0, pRamp1, 2),
            ),
            totalDistanceMeters = 130.0,
            totalDurationSeconds = 9.0,
        )
        val navState = ActiveNavigationState(
            route = route,
            currentStepIndex = 0,
            currentStep = route.steps[0],
            distanceToManeuverMeters = 45.0,
            remainingRouteMeters = 130.0,
            remainingDurationSeconds = 9.0,
        )

        val scene = ArSceneBuilder.build(
            camera = camera,
            viewport = viewport,
            telemetry = telemetry,
            egoPos = ego,
            egoBearingDeg = 0.0,
            egoAltM = 250.0,
            navState = navState,
            settings = CommaArSettings(),
        )

        assertTrue("Nav carpet must start locked to C4 planner", scene.navCarpetLockedToPlanner)
        assertTrue("Exit ramp separating >3.2 m must trigger divergence", scene.navCarpetDiverged)
        assertTrue("Diverge index must start cleanly after locked prefix (${scene.navDivergeIndex})", scene.navDivergeIndex > 0)

        // Near prefix stays strictly inside C4 planner ribbon
        assertTrue(scene.navCarpetLeft.first().x > scene.pathLeftEdge.first().x)
        assertTrue(scene.navCarpetRight.first().x < scene.pathRightEdge.first().x)

        // Diverging far end peels well to the right of the straight C4 planner ribbon
        val farNavCenterX = (scene.navCarpetLeft.last().x + scene.navCarpetRight.last().x) * 0.5f
        val farPlanRightX = scene.pathRightEdge.last().x
        assertTrue(
            "Diverged exit branch ($farNavCenterX) must peel outside right edge of straight C4 planner ($farPlanRightX)",
            farNavCenterX > farPlanRightX + 30f,
        )

        // In-lane 3D arrows switch to directional RAMP_RIGHT turn arrows and skip the chevron occluded by the 25 m lead car
        assertTrue("Should project directional turn arrows inside corridor", scene.navRoadArrows.isNotEmpty())
        assertTrue("All upcoming exit arrows must be directional turn arrows", scene.navRoadArrows.all { it.isTurnArrow })
        assertTrue(
            "Chevron directly under 25 m lead car should be skipped for unobstructed visibility",
            scene.navRoadArrows.none { abs(it.distanceMeters - 25.0) < 3.5 },
        )

        // Turn guidance badge stays locked inside corridor and avoids covering the 25 m lead vehicle
        val badge = scene.navTurnArrow
        assertNotNull(badge)
        assertTrue(badge!!.lockedToPlanner)
        assertTrue(
            "Turn badge depth (${badge.screenPoint!!.depthMeters} m) should pull cleanly in front of 25 m lead car",
            badge.screenPoint!!.depthMeters < 22f,
        )
    }

    @Test
    fun stoppedShortPlannerPathWithActiveNavigationNeverCrashesCoerceIn() {
        val camera = ArCameraModel(camWidth = 1344, camHeight = 760, focalPx = 425.25)
        val viewport = ArViewport(1280f, 720f)
        val ego = GeoPoint(33.4450, -88.8180)

        // Reproduce live Tbox crash: parked/stopped C4 modelV2 planner path only 1.055 m long
        // while active navigation has an imminent right turn right outside the parking lot!
        val telemetry = CommaArTelemetry(
            cam = "wide",
            camWidth = 1344,
            camHeight = 760,
            focalPx = 425.25,
            camHeightM = 1.22,
            vEgoMps = 0.0,
            gpsValid = true,
            gpsLat = ego.lat,
            gpsLon = ego.lon,
            gpsBearingDeg = 0.0,
            path = listOf(
                listOf(0.0, 0.0, 1.22),
                listOf(0.35, 0.0, 1.22),
                listOf(0.70, 0.0, 1.22),
                listOf(1.055, 0.0, 1.22),
            ),
        )

        val turnPt = ego.offsetBy(15.0, 0.0)
        val afterTurn = turnPt.offsetBy(60.0, 90.0)
        val route = NavRoute(
            id = "stopped-short-planner",
            destinationName = "619 Oakwood Dr",
            destination = afterTurn,
            geometry = listOf(ego, turnPt, afterTurn),
            steps = listOf(
                NavStep(0, NavManeuverType.RIGHT, "Turn right onto Old Hwy 25", "Old Hwy 25", 15.0, 4.0, turnPt, 1),
                NavStep(1, NavManeuverType.ARRIVE, "Arrive", "619 Oakwood Dr", 0.0, 0.0, afterTurn, 2),
            ),
            totalDistanceMeters = 75.0,
            totalDurationSeconds = 12.0,
        )
        val navState = ActiveNavigationState(
            route = route,
            currentStepIndex = 0,
            currentStep = route.steps[0],
            distanceToManeuverMeters = 15.0,
            remainingRouteMeters = 75.0,
            remainingDurationSeconds = 12.0,
        )

        val scene = ArSceneBuilder.build(
            camera = camera,
            viewport = viewport,
            telemetry = telemetry,
            egoPos = ego,
            egoBearingDeg = 0.0,
            egoAltM = 100.0,
            navState = navState,
            settings = CommaArSettings(),
        )

        // Falls back cleanly to GPS route spine without throwing IllegalArgumentException
        assertFalse("Short 1.055 m stopped planner stub should not force planner lock", scene.navCarpetLockedToPlanner)
        assertTrue("Fallback GPS nav carpet should still project cleanly", scene.navCarpetLeft.isNotEmpty())
        assertNotNull("Upcoming turn marker should still render cleanly", scene.navTurnArrow)

        // Also test short-but-valid 7 m creeping planner with an 8 m imminent turn & 16 m lead car
        val creepingScene = ArSceneBuilder.build(
            camera = camera,
            viewport = viewport,
            telemetry = telemetry.copy(
                vEgoMps = 3.0,
                path = listOf(
                    listOf(0.0, 0.0, 1.22),
                    listOf(2.5, 0.0, 1.22),
                    listOf(5.0, 0.0, 1.22),
                    listOf(7.0, 0.0, 1.22),
                ),
                leads = listOf(CommaArLead(dRel = 16.0, yRel = 0.1, vRel = 0.0, prob = 0.95, radar = true)),
            ),
            egoPos = ego,
            egoBearingDeg = 0.0,
            egoAltM = 100.0,
            navState = navState.copy(distanceToManeuverMeters = 8.0),
            settings = CommaArSettings(),
        )
        assertNotNull(creepingScene)
    }

    @Test
    fun parkingLotEdgesClipToPlannerHorizonRejectLowConfidenceAndAvoidHood() {
        val viewport = ArViewport(800f, 480f)
        val wideCam = ArCameraModel(camWidth = 1928, camHeight = 1208, focalPx = 567.0)

        // Parked in a parking lot at 0 mph facing a storefront:
        // - Short planner path stops at 7.0 m (starting at 0.8 m over the hood)
        // - Hallucinated low-confidence road edges shoot out to 100 m and climb upward (z = -6 m) into the wall
        // - One confident curb edge extends to 80 m (must be truncated to exact planner pathMaxX = 7.0 m!)
        val telemetry = CommaArTelemetry(
            cam = "wide",
            camWidth = 1928,
            camHeight = 1208,
            focalPx = 567.0,
            camHeightM = 1.22,
            vEgoMps = 0.0,
            engaged = false,
            path = listOf(
                listOf(0.8, 0.0, 1.22),
                listOf(2.0, 0.0, 1.22),
                listOf(4.5, 0.0, 1.22),
                listOf(7.0, 0.0, 1.22),
            ),
            edges = listOf(
                CommaArLane(
                    prob = 0.22, // Typical uncertain parking-lot road edge -> must be suppressed
                    pts = listOf(listOf(1.0, -4.0, 1.22), listOf(30.0, -3.5, 0.2), listOf(90.0, -1.0, -6.0)),
                ),
                CommaArLane(
                    prob = 0.75, // Confident nearby curb -> kept, but clipped cleanly to [2.6m .. 7.0m]
                    pts = listOf(listOf(1.0, 3.5, 1.22), listOf(5.0, 3.5, 1.22), listOf(40.0, 3.5, 1.22), listOf(80.0, 3.5, -5.0)),
                ),
            ),
        )

        val scene = ArSceneBuilder.build(
            camera = wideCam,
            viewport = viewport,
            telemetry = telemetry,
            settings = CommaArSettings(),
        )

        // Hood clipping: wide-lens path must start at >= 2.6 m (not 0.8 m over the hood)
        assertTrue("Path should project cleanly past the hood", scene.pathLeftEdge.size >= 2)
        assertTrue("First path depth must be clipped past hood (>=2.55m)", scene.pathLeftEdge.first().depthMeters >= 2.55f)

        // Uncertain parking-lot road edge suppressed, confident curb clipped cleanly to pathMaxX (7.0 m)
        assertEquals("Only the confident curb edge should render while parked", 1, scene.roadEdges.size)
        val curbPts = scene.roadEdges.single().points
        assertTrue("Curb must start past hood (>=2.55m)", curbPts.first().depthMeters >= 2.55f)
        assertTrue("Curb must stop at planner horizon (<=7.1m), not shoot into building", curbPts.last().depthMeters <= 7.1f)
        assertTrue("Curb must stay below horizon", curbPts.all { it.y > scene.horizonY })
    }

    @Test
    fun projectLeads_deduplicatesOverlappingLeadOneAndLeadTwoOnSameVehicle() {
        val viewport = ArViewport(1920f, 1080f)
        val camera = ArCameraModel(camWidth = 1928, camHeight = 1208, focalPx = 567.0)
        val telemetry = CommaArTelemetry(
            cam = "wide",
            camWidth = 1928,
            camHeight = 1208,
            focalPx = 567.0,
            camHeightM = 1.22,
            leads = listOf(
                CommaArLead(dRel = 28.0, yRel = 0.0, vRel = -1.5, prob = 0.98, radar = true),
                CommaArLead(dRel = 30.8, yRel = 0.25, vRel = -1.4, prob = 0.86, radar = true), // Same lead vehicle / rig!
                CommaArLead(dRel = 62.0, yRel = 0.1, vRel = -0.5, prob = 0.90, radar = true),  // Distinct farther vehicle -> kept!
            ),
        )
        val scene = ArSceneBuilder.build(camera = camera, viewport = viewport, telemetry = telemetry, settings = CommaArSettings())
        assertEquals("Overlapping leadOne/leadTwo must collapse into 1 bracket while keeping distinct 62 m lead", 2, scene.leads.size)
        assertEquals(62.0, scene.leads[0].dRel, 1e-6)
        assertEquals(28.0, scene.leads[1].dRel, 1e-6)
    }

    @Test
    fun parseTelemetry_supportsBsmPas11AndMfcWhileRemainingLegacyCompatible() {
        // 1. Legacy C4 payload (no gear/bsm/parking/mfc fields) still decodes cleanly
        val legacy = CommaArCodec.parseTelemetry("""{"type":"telemetry","vEgoMps":25.0,"started":true}""").getOrThrow()
        assertEquals("", legacy.gear)
        assertNull(legacy.bsm)
        assertNull(legacy.parking)
        assertNull(legacy.mfc)
        assertEquals(0, legacy.resolvedLeftBlindspotLevel())

        // 2. Full Stinger LCA11 + PAS11 + MFC wire payload
        val fullJson = """
            {
              "type": "telemetry",
              "started": true,
              "vEgoMps": 2.4,
              "gear": "reverse",
              "leftBlindspot": true,
              "rightBlindspot": false,
              "bsm": {
                "available": true, "stat": 2, "indLeft": 2, "indRight": 0,
                "rctaStat": 1, "rctaLeft": 1, "rctaRight": 0,
                "rcwStat": 1, "rcwWarning": 0, "soundWarnStat": 1,
                "cornerWarnMask": 4, "cluSoundWarn": true
              },
              "parking": {
                "available": true, "option": 2, "systemOn": 1, "distanceMode": 0,
                "fl": 0, "fc": 1, "fr": 0, "rl": 2, "rc": 3, "rr": 1,
                "frontSound": 1, "rearSound": 3, "checkSound": 0,
                "avmActive": true, "avmView": 3
              },
              "mfc": {
                "available": true, "fcwSysState": 1, "fcwWarning": 1, "fcwBasReq": false,
                "ldwsLeftWarning": 0, "ldwsRightWarning": 1,
                "fcaStatus": 1, "fcaWarn": 2, "fcaCmdAct": true, "fcaStopReq": false,
                "fcaTtcMs": 820, "fcaRelVelMps": -8.5,
                "tsrStatus": 1, "tsrSpeedKph": 100,
                "objects": [
                  {"slot": 0, "trackId": 17, "dRel": 24.4, "yRel": -0.45, "widthM": 2.45, "vRel": -1.2, "objClass": 1, "state": 3}
                ]
              }
            }
        """.trimIndent()
        val parsed = CommaArCodec.parseTelemetry(fullJson).getOrThrow()
        assertEquals("reverse", parsed.gear)
        assertEquals(2, parsed.resolvedLeftBlindspotLevel())
        assertEquals(0, parsed.resolvedRightBlindspotLevel())
        assertTrue(parsed.bsm!!.hasActiveRcta)
        assertFalse(parsed.bsm!!.isFaultOrBlinded)

        assertTrue(parsed.parking!!.hasFrontSensors)
        assertEquals(1, parsed.parking!!.maxFrontLevel)
        assertEquals(3, parsed.parking!!.maxRearLevel)
        assertTrue("Reverse at 2.4 m/s must auto-show PAS11 overlay", parsed.parking!!.shouldShowOverlay(2.4, "reverse"))
        assertFalse("Highway speed (28 m/s) must NEVER show PAS11 overlay", parsed.parking!!.shouldShowOverlay(28.0, "drive"))

        assertTrue(parsed.mfc!!.isForwardCollisionWarning)
        assertTrue(parsed.mfc!!.isCriticalForwardWarning)
        assertTrue(parsed.mfc!!.isFcaEmergencyBraking)
        assertEquals(0.82, parsed.mfc!!.validFcaTtcSec!!, 1e-6)
        assertEquals(100, parsed.mfc!!.validTsrSpeedKph)
        assertEquals(1, parsed.mfc!!.activeObjects().size)
        assertEquals(
            com.openradar.core.engine.ar.TrackedEntityKind.TRUCK,
            parsed.mfc!!.activeObjects().single().inferredVehicleKind(),
        )
    }

    @Test
    fun fourMpContract_beaconCapabilitiesStreamCalibsCarvDemuxStreamPlannerAndAnnexBCsd() {
        // 1. Parse UDP :8092 discovery beacon with capabilities & hqCameras (§1)
        val beaconJson = """
            {
              "proto": "comma_ar_v1",
              "dongleId": "208f95b6156cdcad",
              "deviceType": "mici",
              "carFingerprint": "KIA_STINGER",
              "wsPort": 8091,
              "cameras": ["wide", "narrow", "qcam", "narrow_hq", "wide_hq"],
              "hqCameras": ["narrow_hq", "wide_hq"],
              "capabilities": {
                "multiStream": true,
                "hq4mp": true,
                "maxHqWidth": 2688,
                "maxHqHeight": 1520,
                "maxHqBitrateBps": 25000000
              },
              "started": true
            }
        """.trimIndent()
        val beacon = CommaArCodec.parseBeacon(beaconJson).getOrThrow()
        assertTrue(beacon.capabilities.multiStream)
        assertTrue(beacon.capabilities.hq4mp)
        assertEquals(2688, beacon.capabilities.maxHqWidth)
        assertEquals(1520, beacon.capabilities.maxHqHeight)
        assertEquals(25_000_000, beacon.capabilities.maxHqBitrateBps)
        assertEquals(listOf("narrow_hq", "wide_hq"), beacon.hqCameras)

        // 2. Parse multi-stream telemetry with streamCalibs (§4) & verify exact 2.0x narrow_hq projection!
        val narrowCalib = ArCameraModel(camWidth = 1344, camHeight = 760, focalPx = 1141.5).calibTransformList()
        val narrowHqCalib = ArCameraModel(camWidth = 2688, camHeight = 1520, focalPx = 2283.0).calibTransformList()
        val wideCalib = ArCameraModel(camWidth = 1344, camHeight = 760, focalPx = 425.25).calibTransformList()
        val telemJson = """
            {
              "type": "telemetry",
              "frameId": 42150,
              "cam": "wide",
              "camWidth": 1344,
              "camHeight": 760,
              "focalPx": 425.25,
              "isFisheye": true,
              "calibTransform": ${wideCalib.joinToString(prefix = "[", postfix = "]")},
              "streamCalibs": {
                "wide": {
                  "camId": 0, "camWidth": 1344, "camHeight": 760, "focalPx": 425.25,
                  "isFisheye": true, "calibTransform": ${wideCalib.joinToString(prefix = "[", postfix = "]")}
                },
                "narrow": {
                  "camId": 1, "camWidth": 1344, "camHeight": 760, "focalPx": 1141.5,
                  "isFisheye": false, "calibTransform": ${narrowCalib.joinToString(prefix = "[", postfix = "]")}
                },
                "narrow_hq": {
                  "camId": 3, "camWidth": 2688, "camHeight": 1520, "focalPx": 2283.0,
                  "isFisheye": false, "calibTransform": ${narrowHqCalib.joinToString(prefix = "[", postfix = "]")}
                }
              }
            }
        """.trimIndent()
        val telem = CommaArCodec.parseTelemetry(telemJson).getOrThrow()
        assertEquals(3, telem.streamCalibs.size)
        val narrowModel = ArCameraModel.fromStream(telem, "narrow")
        val hqModel = ArCameraModel.fromStream(telem, "narrow_hq")
        val p1 = narrowModel.projectToCameraPixel(35.0, 2.2, 1.22)!!
        val p2 = hqModel.projectToCameraPixel(35.0, 2.2, 1.22)!!
        assertEquals("narrow_hq u must equal exactly 2.0x narrow u", p1.u * 2.0, p2.u, 0.05)
        assertEquals("narrow_hq v must equal exactly 2.0x narrow v", p1.v * 2.0, p2.v, 0.05)

        // 3. CARV v1 binary header round-trip for cam_id=3 (narrow_hq 2688x1520), cam_id=4 (wide_hq),
        //    dynamic mainline qcam (672x380), and large 4MP IDR (> 512 KB)!
        val bigPayload = ByteArray(600_000) { (it and 0xFF).toByte() }
        val hqHdr = CommaArVideoFrameHeader(
            camId = CommaArVideoFrameHeader.CAM_NARROW_HQ,
            codec = CommaArVideoFrameHeader.CODEC_HEVC,
            flags = CommaArVideoFrameHeader.FLAG_KEYFRAME,
            width = 2688,
            height = 1520,
            frameId = 42150L,
            timestampEofNs = 123_456_789_000L,
            payloadLen = bigPayload.size,
        )
        val parsedHq = CommaArVideoFrameHeader.parse(hqHdr.encodePacket(bigPayload))!!
        assertEquals("narrow_hq", parsedHq.first.camName)
        assertTrue(parsedHq.first.isHqStream)
        assertTrue(parsedHq.first.isKeyframe)
        assertEquals(2688, parsedHq.first.width)
        assertEquals(1520, parsedHq.first.height)
        assertEquals(600_000, parsedHq.second.size)

        val qcamHdr = CommaArVideoFrameHeader(
            camId = CommaArVideoFrameHeader.CAM_QCAM,
            codec = CommaArVideoFrameHeader.CODEC_H264,
            flags = CommaArVideoFrameHeader.FLAG_KEYFRAME,
            width = 672,
            height = 380,
            frameId = 99L,
            timestampEofNs = 999L,
            payloadLen = 4,
        )
        val parsedQcam = CommaArVideoFrameHeader.parse(qcamHdr.encodePacket(byteArrayOf(0, 0, 0, 1)))!!
        assertEquals(672, parsedQcam.first.width)
        assertEquals(380, parsedQcam.first.height)

        // 4. CommaArStreamPlanner rules (LAN dual-stream, legacy fallback, WAN guard, thermal scaling, offroad teardown)
        val fullCaps = beacon.capabilities
        val lanDual = com.openradar.core.engine.ar.CommaArStreamPlanner.plan(
            settings = CommaArSettings(hqDualStreamVisionEnabled = true, hqBitrateMbps = 15, hqFps = 20),
            primaryCameraName = "wide",
            capabilities = fullCaps,
            hqConnected = true,
            host = "192.168.43.1",
            thermalTier = com.openradar.core.engine.ar.ThermalThrottleTier.NOMINAL,
            commaOnroad = true,
        )
        assertEquals(listOf("wide", "narrow_hq"), lanDual.cams)
        assertEquals("wide", lanDual.primary)
        assertTrue(lanDual.hqActive)
        assertEquals(15_000_000, lanDual.hqBitrateBps)
        assertEquals(20, lanDual.hqFps)

        val wanBlocked = com.openradar.core.engine.ar.CommaArStreamPlanner.plan(
            settings = CommaArSettings(hqDualStreamVisionEnabled = true, allowHqOverNonLan = false),
            primaryCameraName = "narrow_hq",
            capabilities = fullCaps,
            hqConnected = true,
            host = "203.0.113.10",
            commaOnroad = true,
        )
        assertFalse("Public non-LAN host must not subscribe to 4MP HQ by default", wanBlocked.hqActive)
        assertEquals(listOf("narrow"), wanBlocked.cams)

        val legacyFallback = com.openradar.core.engine.ar.CommaArStreamPlanner.plan(
            settings = CommaArSettings(hqDualStreamVisionEnabled = true),
            primaryCameraName = "wide_hq",
            capabilities = com.openradar.core.engine.ar.CommaArCapabilities(multiStream = false, hq4mp = false),
            hqConnected = false,
            host = "192.168.1.50",
            commaOnroad = true,
        )
        assertEquals(listOf("wide"), legacyFallback.cams)
        assertFalse(legacyFallback.hqActive)

        val thermalThrottled = com.openradar.core.engine.ar.CommaArStreamPlanner.plan(
            settings = CommaArSettings(hqDualStreamVisionEnabled = true, hqBitrateMbps = 22, hqFps = 20),
            primaryCameraName = "wide",
            capabilities = fullCaps,
            hqConnected = true,
            host = "10.0.0.5",
            thermalTier = com.openradar.core.engine.ar.ThermalThrottleTier.THROTTLED,
            commaOnroad = true,
        )
        assertEquals(8_000_000, thermalThrottled.hqBitrateBps)
        assertEquals(10, thermalThrottled.hqFps)

        val thermalCritical = com.openradar.core.engine.ar.CommaArStreamPlanner.plan(
            settings = CommaArSettings(hqDualStreamVisionEnabled = true),
            primaryCameraName = "narrow_hq",
            capabilities = fullCaps,
            hqConnected = true,
            host = "10.0.0.5",
            thermalTier = com.openradar.core.engine.ar.ThermalThrottleTier.CRITICAL,
            commaOnroad = true,
        )
        assertFalse("CRITICAL thermal tier must drop 4MP HQ stream", thermalCritical.hqActive)
        assertEquals(listOf("narrow"), thermalCritical.cams)

        val offroadIdle = com.openradar.core.engine.ar.CommaArStreamPlanner.plan(
            settings = CommaArSettings(hqDualStreamVisionEnabled = true),
            primaryCameraName = "wide",
            capabilities = fullCaps,
            hqConnected = true,
            host = "192.168.43.1",
            commaOnroad = false,
        )
        assertFalse("Offroad idle must not hold open Venus HQ session", offroadIdle.hqActive)

        // Never redundantly subscribe both `narrow` and `narrow_hq` simultaneously (upgrade cleanly to single `narrow_hq`)!
        val narrowUpgraded = com.openradar.core.engine.ar.CommaArStreamPlanner.plan(
            settings = CommaArSettings(hqDualStreamVisionEnabled = true, hqBitrateMbps = 15, hqFps = 20),
            primaryCameraName = "narrow",
            capabilities = fullCaps,
            hqConnected = true,
            host = "192.168.1.117",
            thermalTier = com.openradar.core.engine.ar.ThermalThrottleTier.NOMINAL,
            commaOnroad = true,
        )
        assertEquals("Must NEVER dual-decode both narrow and narrow_hq of the same camera", listOf("narrow_hq"), narrowUpgraded.cams)
        assertEquals("narrow_hq", narrowUpgraded.primary)
        assertTrue(narrowUpgraded.hqActive)

        // AUTO lens with dual-stream HQ active stays on WIDE at highway speed so `[wide, narrow_hq]` runs seamlessly!
        val autoArbiter = ArModeArbiter()
        assertEquals(
            ArCameraLens.WIDE,
            autoArbiter.desiredCameraLens(
                settings = CommaArSettings(cameraLens = ArCameraLens.AUTO, hqDualStreamVisionEnabled = true),
                speedMph = 70.0,
                navState = null,
                currentLens = ArCameraLens.WIDE,
                hqAvailable = true,
                preferWideForDualHq = true,
            ),
        )

        // Manual on-demand recording engages 4MP narrow_hq even when continuous dashcam & HQ vision are disabled!
        val manualRecPlan = com.openradar.core.engine.ar.CommaArStreamPlanner.plan(
            settings = CommaArSettings(hqDualStreamVisionEnabled = false, hqDashcamEnabled = false),
            primaryCameraName = "wide",
            capabilities = fullCaps,
            hqConnected = true,
            host = "192.168.1.117",
            thermalTier = com.openradar.core.engine.ar.ThermalThrottleTier.NOMINAL,
            commaOnroad = true,
            manualRecording = true,
        )
        assertEquals(listOf("wide", "narrow_hq"), manualRecPlan.cams)
        assertTrue("Manual record must activate 4MP HQ stream when eligible", manualRecPlan.hqActive)

        // 5. AnnexBCsdExtractor extracts HEVC VPS+SPS+PPS + detects IDR_W_RADL (NALU 19) for zero-reencode MP4 muxing
        val hevcIdrPayload = byteArrayOf(
            0, 0, 0, 1, 0x40, 0x01, 0x0C, 0x01, // NALU 32 (VPS)
            0, 0, 0, 1, 0x42, 0x01, 0x01, 0x60, // NALU 33 (SPS)
            0, 0, 0, 1, 0x44, 0x01, 0xC1.toByte(), // NALU 34 (PPS)
            0, 0, 0, 1, 0x26, 0x01, 0xAF.toByte(), 0x11, // NALU 19 (IDR_W_RADL: 19<<1 = 0x26)
        )
        val hevcCsd = com.openradar.core.engine.ar.AnnexBCsdExtractor.extract(
            CommaArVideoFrameHeader.CODEC_HEVC,
            hevcIdrPayload,
        )
        assertNotNull("HEVC keyframe must produce valid csd-0", hevcCsd)
        assertTrue(hevcCsd!!.hasKeySlice)
        assertNull(hevcCsd.csd1)
        assertEquals(4 + 4 + 4 + 4 + 4 + 3, hevcCsd.csd0.size)

        // Non-keyframe HEVC P-frame (NALU 1) returns null CSD cleanly
        val hevcPFrame = byteArrayOf(0, 0, 0, 1, 0x02, 0x01, 0x55, 0x66)
        assertNull(com.openradar.core.engine.ar.AnnexBCsdExtractor.extract(CommaArVideoFrameHeader.CODEC_HEVC, hevcPFrame))
    }

    @Test
    fun fourKAtlasContract_beaconDualPanelProjectionCarvCam5AndStreamPlanner() {
        // 1. Parse UDP :8092 beacon advertising 4K WDR Atlas (§1)
        val beaconJson = """
            {
              "proto": "comma_ar_v1",
              "dongleId": "208f95b6156cdcad",
              "deviceType": "mici",
              "carFingerprint": "HYUNDAI_PALISADE_2022",
              "wsPort": 8091,
              "cameras": ["wide", "narrow", "qcam", "narrow_hq", "wide_hq", "atlas_hq"],
              "hqCameras": ["narrow_hq", "wide_hq", "atlas_hq"],
              "capabilities": {
                "multiStream": true,
                "hq4mp": true,
                "atlas4k": true,
                "maxHqWidth": 2688,
                "maxHqHeight": 2160,
                "maxHqBitrateBps": 30000000,
                "atlasLayout": {
                  "width": 2688,
                  "height": 2160,
                  "narrow": {"x": 0, "y": 0, "w": 2688, "h": 1520, "srcCropY": 0},
                  "wide": {"x": 0, "y": 1520, "w": 2688, "h": 640, "srcCropY": 360}
                }
              },
              "started": true
            }
        """.trimIndent()
        val beacon = CommaArCodec.parseBeacon(beaconJson).getOrThrow()
        assertTrue(beacon.capabilities.atlas4k)
        assertEquals(2688, beacon.capabilities.maxHqWidth)
        assertEquals(2160, beacon.capabilities.maxHqHeight)
        assertEquals(30_000_000, beacon.capabilities.maxHqBitrateBps)
        val layout = beacon.capabilities.atlasLayout!!
        assertEquals(0, layout.narrow.y)
        assertEquals(1520, layout.narrow.h)
        assertEquals(1520, layout.wide.y)
        assertEquals(640, layout.wide.h)
        assertEquals(360, layout.wide.srcCropY)

        // 2. CARV v1 cam_id=5 (atlas_hq 2688x2160) with large 1.6 MiB IDR payload round-trip (§2)
        val bigAtlasIdr = ByteArray(1_600_000) { ((it * 31) and 0xFF).toByte() }
        val atlasHdr = CommaArVideoFrameHeader(
            camId = CommaArVideoFrameHeader.CAM_ATLAS_HQ,
            codec = CommaArVideoFrameHeader.CODEC_HEVC,
            flags = CommaArVideoFrameHeader.FLAG_KEYFRAME,
            width = 2688,
            height = 2160,
            frameId = 55001L,
            timestampEofNs = 987_654_321_000L,
            payloadLen = bigAtlasIdr.size,
        )
        val parsedAtlas = CommaArVideoFrameHeader.parse(atlasHdr.encodePacket(bigAtlasIdr))!!
        assertEquals(5, parsedAtlas.first.camId)
        assertEquals("atlas_hq", parsedAtlas.first.camName)
        assertTrue(parsedAtlas.first.isHqStream)
        assertTrue(parsedAtlas.first.isAtlasStream)
        assertTrue(parsedAtlas.first.isKeyframe)
        assertEquals(2688, parsedAtlas.first.width)
        assertEquals(2160, parsedAtlas.first.height)
        assertEquals(1_600_000, parsedAtlas.second.size)
        assertEquals(CommaArVideoFrameHeader.CAM_ATLAS_HQ, CommaArVideoFrameHeader.camIdForName("atlas_hq"))

        // 3. Telemetry `atlas` dual-panel calibration & exact panel-local / full-atlas projection (§5)
        val rpy = listOf(0.01, -0.02, 0.015)
        val wideEuler = listOf(0.004, 0.006, -0.008)
        val narrowStd = ArCameraModel(camWidth = 1344, camHeight = 760, focalPx = 1141.5, rpyCalib = rpy)
        val wideStd = ArCameraModel(camWidth = 1344, camHeight = 760, focalPx = 425.25, rpyCalib = rpy, wideFromDeviceEuler = wideEuler)
        val atlasNarrowLocal = ArCameraModel.buildCalibTransform(2688.0, 1520.0, 2283.0, rpy, emptyList(), cx = 1344.0, cy = 760.0).toList()
        val atlasWideLocal = ArCameraModel.buildCalibTransform(2688.0, 640.0, 850.5, rpy, wideEuler, cx = 1344.0, cy = 400.0).toList()
        val atlasWideFull = ArCameraModel.buildCalibTransform(2688.0, 2160.0, 850.5, rpy, wideEuler, cx = 1344.0, cy = 1920.0).toList()

        val atlasTelemJson = """
            {
              "type": "telemetry",
              "frameId": 55001,
              "cam": "atlas_hq",
              "camWidth": 2688,
              "camHeight": 2160,
              "focalPx": 2283.0,
              "isFisheye": false,
              "calibTransform": ${atlasNarrowLocal.joinToString(prefix = "[", postfix = "]")},
              "rpyCalib": ${rpy.joinToString(prefix = "[", postfix = "]")},
              "wideFromDeviceEuler": ${wideEuler.joinToString(prefix = "[", postfix = "]")},
              "atlas": {
                "camId": 5,
                "width": 2688,
                "height": 2160,
                "panels": {
                  "narrow": {
                    "x": 0, "y": 0, "w": 2688, "h": 1520, "srcCropY": 0,
                    "focalPx": 2283.0, "cx": 1344.0, "cy": 760.0,
                    "isFisheye": false,
                    "calibTransform": ${atlasNarrowLocal.joinToString(prefix = "[", postfix = "]")},
                    "atlasCalibTransform": ${atlasNarrowLocal.joinToString(prefix = "[", postfix = "]")}
                  },
                  "wide": {
                    "x": 0, "y": 1520, "w": 2688, "h": 640, "srcCropY": 360,
                    "focalPx": 850.5, "cx": 1344.0, "cy": 400.0,
                    "isFisheye": true,
                    "calibTransform": ${atlasWideLocal.joinToString(prefix = "[", postfix = "]")},
                    "atlasCalibTransform": ${atlasWideFull.joinToString(prefix = "[", postfix = "]")}
                  }
                }
              }
            }
        """.trimIndent()
        val telem = CommaArCodec.parseTelemetry(atlasTelemJson).getOrThrow()
        assertNotNull(telem.atlas)

        // Top narrow panel model (via fromStream & fromTelemetry) is exact 2x narrow standard (2688x1520)
        val narrowPanelModel = ArCameraModel.fromStream(telem, "atlas_hq")
        assertEquals(2688, narrowPanelModel.camWidth)
        assertEquals(1520, narrowPanelModel.camHeight)
        val ptNarrowStd = narrowStd.projectToCameraPixel(40.0, 2.5, 1.22)!!
        val ptNarrowAtlas = narrowPanelModel.projectToCameraPixel(40.0, 2.5, 1.22)!!
        assertEquals(ptNarrowStd.u * 2.0, ptNarrowAtlas.u, 0.05)
        assertEquals(ptNarrowStd.v * 2.0, ptNarrowAtlas.v, 0.05)

        // Bottom wide panel model matches 2x wide with srcCropY=360 baked in, and full-atlas v == local v + 1520!
        val widePanelLocal = ArCameraModel.fromAtlasPanel(telem, "wide", fullAtlasCoords = false)
        val widePanelFull = ArCameraModel.fromAtlasPanel(telem, "wide", fullAtlasCoords = true)
        assertEquals(2688, widePanelLocal.camWidth)
        assertEquals(640, widePanelLocal.camHeight)
        assertEquals(2160, widePanelFull.camHeight)
        val ptWideStd = wideStd.projectToCameraPixel(25.0, -3.5, 1.22)!!
        val ptWideLocal = widePanelLocal.projectToCameraPixel(25.0, -3.5, 1.22)!!
        val ptWideFull = widePanelFull.projectToCameraPixel(25.0, -3.5, 1.22)!!
        assertEquals(ptWideStd.u * 2.0, ptWideLocal.u, 0.05)
        assertEquals(ptWideStd.v * 2.0 - 360.0, ptWideLocal.v, 0.05)
        assertEquals(ptWideLocal.u, ptWideFull.u, 0.05)
        assertEquals(ptWideLocal.v + 1520.0, ptWideFull.v, 0.05)

        // 4. Stream planner rules for 4K WDR Atlas (dual-stream, single-stream, 30 Mbps cap, thermal, failover)
        val atlasCaps = beacon.capabilities
        val lanDualAtlas = com.openradar.core.engine.ar.CommaArStreamPlanner.plan(
            settings = CommaArSettings(atlas4kEnabled = true, hqDualStreamVisionEnabled = true),
            primaryCameraName = "wide",
            capabilities = atlasCaps,
            hqConnected = true,
            host = "192.168.1.117",
            thermalTier = com.openradar.core.engine.ar.ThermalThrottleTier.NOMINAL,
            commaOnroad = true,
        )
        assertEquals(listOf("wide", "atlas_hq"), lanDualAtlas.cams)
        assertEquals("wide", lanDualAtlas.primary)
        assertTrue(lanDualAtlas.atlasActive)
        assertEquals(20_000_000, lanDualAtlas.hqBitrateBps)
        assertEquals(15, lanDualAtlas.hqFps)

        val singleAtlas = com.openradar.core.engine.ar.CommaArStreamPlanner.plan(
            settings = CommaArSettings(atlas4kEnabled = true, atlasBitrateMbps = 30, atlasFps = 20),
            primaryCameraName = "atlas_hq",
            capabilities = atlasCaps,
            hqConnected = true,
            host = "192.168.1.117",
            thermalTier = com.openradar.core.engine.ar.ThermalThrottleTier.NOMINAL,
            commaOnroad = true,
        )
        assertEquals(listOf("atlas_hq"), singleAtlas.cams)
        assertEquals("atlas_hq", singleAtlas.primary)
        assertEquals(30_000_000, singleAtlas.hqBitrateBps)
        assertEquals(20, singleAtlas.hqFps)

        val warmAtlas = com.openradar.core.engine.ar.CommaArStreamPlanner.plan(
            settings = CommaArSettings(atlas4kEnabled = true, atlasBitrateMbps = 25, atlasFps = 20),
            primaryCameraName = "wide",
            capabilities = atlasCaps,
            hqConnected = true,
            host = "192.168.1.117",
            thermalTier = com.openradar.core.engine.ar.ThermalThrottleTier.WARM,
            commaOnroad = true,
        )
        assertEquals(16_000_000, warmAtlas.hqBitrateBps)
        assertEquals(15, warmAtlas.hqFps)

        val deviceFallback = com.openradar.core.engine.ar.CommaArStreamPlanner.plan(
            settings = CommaArSettings(atlas4kEnabled = true, hqDualStreamVisionEnabled = true),
            primaryCameraName = "wide",
            capabilities = atlasCaps,
            hqConnected = true,
            host = "192.168.1.117",
            atlasUnsupported = true,
            commaOnroad = true,
        )
        assertEquals("Atlas decoder failure must fall back cleanly to 4MP narrow_hq", listOf("wide", "narrow_hq"), deviceFallback.cams)
        assertFalse(deviceFallback.atlasActive)

        val atlasDisabled = com.openradar.core.engine.ar.CommaArStreamPlanner.plan(
            settings = CommaArSettings(atlas4kEnabled = false, hqDualStreamVisionEnabled = true),
            primaryCameraName = "wide",
            capabilities = atlasCaps,
            hqConnected = true,
            host = "192.168.1.117",
            commaOnroad = true,
        )
        assertEquals(listOf("wide", "narrow_hq"), atlasDisabled.cams)
        assertEquals(15_000_000, atlasDisabled.hqBitrateBps)
        assertEquals(20, atlasDisabled.hqFps)

        val wanAtlasBlocked = com.openradar.core.engine.ar.CommaArStreamPlanner.plan(
            settings = CommaArSettings(atlas4kEnabled = true, allowHqOverNonLan = false),
            primaryCameraName = "atlas_hq",
            capabilities = atlasCaps,
            hqConnected = true,
            host = "203.0.113.10",
            commaOnroad = true,
        )
        assertFalse(wanAtlasBlocked.hqActive)
        assertEquals(listOf("narrow"), wanAtlasBlocked.cams)

        // 5. ArModeArbiter lens fallback ladder for ATLAS_HQ
        val arbiter = ArModeArbiter()
        val atlasLensSettings = CommaArSettings(cameraLens = ArCameraLens.ATLAS_HQ)
        assertEquals(ArCameraLens.ATLAS_HQ, arbiter.desiredCameraLens(atlasLensSettings, 65.0, null, hqAvailable = true, atlasAvailable = true))
        assertEquals(ArCameraLens.NARROW_HQ, arbiter.desiredCameraLens(atlasLensSettings, 65.0, null, hqAvailable = true, atlasAvailable = false))
        assertEquals(ArCameraLens.NARROW, arbiter.desiredCameraLens(atlasLensSettings, 65.0, null, hqAvailable = false, atlasAvailable = false))
    }

    @Test
    fun dashcamStorageSelectorPrefersRemovableSdAndProtectsInternalInSdOnlyMode() {
        val internal = com.openradar.core.engine.ar.DashcamStorageCandidate(
            path = "/storage/emulated/0/Android/data/com.openradar.app/files/Movies",
            isRemovable = false,
            isMounted = true,
            isWritable = true,
            availableBytes = 80L * 1024L * 1024L * 1024L,
        )
        val sdSmall = com.openradar.core.engine.ar.DashcamStorageCandidate(
            path = "/storage/1111-2222/Android/data/com.openradar.app/files/Movies",
            isRemovable = true,
            isMounted = true,
            isWritable = true,
            availableBytes = 32L * 1024L * 1024L * 1024L,
        )
        val sdLarge = com.openradar.core.engine.ar.DashcamStorageCandidate(
            path = "/storage/ABCD-1234/Android/data/com.openradar.app/files/Movies",
            isRemovable = true,
            isMounted = true,
            isWritable = true,
            availableBytes = 128L * 1024L * 1024L * 1024L,
        )
        val sdUnmounted = sdLarge.copy(isMounted = false)
        val sdReadOnly = sdLarge.copy(isWritable = false)

        // AUTO_SD picks largest mounted writable removable SD card over internal eMMC/UFS
        val autoChosen = com.openradar.core.engine.ar.DashcamStorageSelector.select(
            listOf(internal, sdSmall, sdLarge),
            com.openradar.core.engine.ar.DashcamStorageMode.AUTO_SD,
        )
        assertEquals(sdLarge.path, autoChosen?.path)

        // AUTO_SD falls back seamlessly to internal when no removable SD is mounted/writable
        val autoFallback = com.openradar.core.engine.ar.DashcamStorageSelector.select(
            listOf(internal, sdUnmounted, sdReadOnly),
            com.openradar.core.engine.ar.DashcamStorageMode.AUTO_SD,
        )
        assertEquals(internal.path, autoFallback?.path)

        // SD_ONLY strictly refuses to write to internal eMMC/UFS when SD is absent or read-only
        val sdOnlyBlocked = com.openradar.core.engine.ar.DashcamStorageSelector.select(
            listOf(internal, sdUnmounted, sdReadOnly),
            com.openradar.core.engine.ar.DashcamStorageMode.SD_ONLY,
        )
        assertNull(sdOnlyBlocked)

        val sdOnlyOk = com.openradar.core.engine.ar.DashcamStorageSelector.select(
            listOf(internal, sdLarge),
            com.openradar.core.engine.ar.DashcamStorageMode.SD_ONLY,
        )
        assertEquals(sdLarge.path, sdOnlyOk?.path)

        // INTERNAL always chooses internal storage even when a removable SD is mounted
        val forcedInternal = com.openradar.core.engine.ar.DashcamStorageSelector.select(
            listOf(internal, sdLarge),
            com.openradar.core.engine.ar.DashcamStorageMode.INTERNAL,
        )
        assertEquals(internal.path, forcedInternal?.path)
    }

    @Test
    fun dashcamStorageMountPolicyHandlesColdBootRetriesPromotionAndUnmount() {
        val policy = com.openradar.core.engine.ar.DashcamStorageMountPolicy

        // Bounded cold-boot retry backoff triggers for AUTO_SD and SD_ONLY until mounted or exhausted
        assertEquals(3_000L, policy.nextColdBootRetryDelayMs(com.openradar.core.engine.ar.DashcamStorageMode.AUTO_SD, false, 0))
        assertEquals(8_000L, policy.nextColdBootRetryDelayMs(com.openradar.core.engine.ar.DashcamStorageMode.AUTO_SD, false, 1))
        assertEquals(18_000L, policy.nextColdBootRetryDelayMs(com.openradar.core.engine.ar.DashcamStorageMode.SD_ONLY, false, 2))
        assertEquals(35_000L, policy.nextColdBootRetryDelayMs(com.openradar.core.engine.ar.DashcamStorageMode.SD_ONLY, false, 3))
        assertNull(policy.nextColdBootRetryDelayMs(com.openradar.core.engine.ar.DashcamStorageMode.AUTO_SD, false, 4))

        // Stops immediately once SD is available or mode is INTERNAL
        assertNull(policy.nextColdBootRetryDelayMs(com.openradar.core.engine.ar.DashcamStorageMode.AUTO_SD, true, 0))
        assertNull(policy.nextColdBootRetryDelayMs(com.openradar.core.engine.ar.DashcamStorageMode.INTERNAL, false, 0))

        // Active Internal fallback segment promotes to SD on next IDR when AUTO_SD resolves a late-mounted SD
        assertTrue(
            policy.shouldPromoteActiveSegmentToSd(
                com.openradar.core.engine.ar.DashcamStorageMode.AUTO_SD,
                activeSegmentOnSd = false,
                newlyResolvedOnSd = true,
            ),
        )
        assertFalse(
            policy.shouldPromoteActiveSegmentToSd(
                com.openradar.core.engine.ar.DashcamStorageMode.AUTO_SD,
                activeSegmentOnSd = true,
                newlyResolvedOnSd = true,
            ),
        )
        assertFalse(
            policy.shouldPromoteActiveSegmentToSd(
                com.openradar.core.engine.ar.DashcamStorageMode.INTERNAL,
                activeSegmentOnSd = false,
                newlyResolvedOnSd = true,
            ),
        )

        // Active SD segment aborts cleanly if SD is ejected/unmounted mid-recording
        assertTrue(policy.shouldAbortActiveSegmentOnUnmount(activeSegmentOnSd = true, newlyResolvedOnSd = false))
        assertFalse(policy.shouldAbortActiveSegmentOnUnmount(activeSegmentOnSd = true, newlyResolvedOnSd = true))
        assertFalse(policy.shouldAbortActiveSegmentOnUnmount(activeSegmentOnSd = false, newlyResolvedOnSd = false))
    }

    @Test
    fun healthProbePolicyRecoversFromCameradStartupRaceInitialFailureAndHqStalls() {
        val policy = com.openradar.core.engine.ar.CommaArHealthProbePolicy

        // 1. Comma Four ar_streamd starts before camerad connects /tmp/camss_hq.sock:
        //    /health returns multiStream=true, hq4mp=false, atlas4k=false, hq.connected=false.
        //    OpenRadar MUST keep re-probing every 5 s while onroad instead of giving up permanently!
        val bootingC4Caps = com.openradar.core.engine.ar.CommaArCapabilities(
            multiStream = true,
            hq4mp = false,
            atlas4k = false,
        )
        assertEquals(
            policy.FAST_REPROBE_INTERVAL_MS,
            policy.nextHealthReprobeIntervalMs(
                commaOnroad = true,
                initialProbeSucceeded = true,
                capabilities = bootingC4Caps,
                hqConnected = false,
                consecutiveUnreadyProbes = 0,
            ),
        )
        assertEquals(
            policy.FAST_REPROBE_INTERVAL_MS,
            policy.nextHealthReprobeIntervalMs(
                commaOnroad = true,
                initialProbeSucceeded = true,
                capabilities = bootingC4Caps,
                hqConnected = false,
                consecutiveUnreadyProbes = 5,
            ),
        )
        // After 6 fast probes without HQ readiness, backs off gently to 30 s
        assertEquals(
            policy.SLOW_REPROBE_INTERVAL_MS,
            policy.nextHealthReprobeIntervalMs(
                commaOnroad = true,
                initialProbeSucceeded = true,
                capabilities = bootingC4Caps,
                hqConnected = false,
                consecutiveUnreadyProbes = 6,
            ),
        )

        // 2. Transient initial /health failure (default empty capabilities) MUST also re-probe every 5 s
        val emptyCaps = com.openradar.core.engine.ar.CommaArCapabilities()
        assertEquals(
            policy.FAST_REPROBE_INTERVAL_MS,
            policy.nextHealthReprobeIntervalMs(
                commaOnroad = true,
                initialProbeSucceeded = false,
                capabilities = emptyCaps,
                hqConnected = false,
                consecutiveUnreadyProbes = 0,
            ),
        )

        // 3. Confirmed legacy non-multiStream bridge (initial probe succeeded, multiStream=false) does NOT spam /health
        assertNull(
            policy.nextHealthReprobeIntervalMs(
                commaOnroad = true,
                initialProbeSucceeded = true,
                capabilities = emptyCaps,
                hqConnected = false,
                consecutiveUnreadyProbes = 0,
            ),
        )

        // 4. Healthy connected 4K Atlas bridge does NOT need periodic /health polling
        val readyAtlasCaps = com.openradar.core.engine.ar.CommaArCapabilities(
            multiStream = true,
            hq4mp = true,
            atlas4k = true,
        )
        assertNull(
            policy.nextHealthReprobeIntervalMs(
                commaOnroad = true,
                initialProbeSucceeded = true,
                capabilities = readyAtlasCaps,
                hqConnected = true,
                consecutiveUnreadyProbes = 0,
            ),
        )

        // 5. Offroad (parked) pauses periodic re-probing
        assertNull(
            policy.nextHealthReprobeIntervalMs(
                commaOnroad = false,
                initialProbeSucceeded = true,
                capabilities = bootingC4Caps,
                hqConnected = false,
                consecutiveUnreadyProbes = 0,
            ),
        )

        // 6. Active HQ/Atlas stream stall detection (e.g. camerad restarted under an open WebSocket)
        assertFalse(
            policy.shouldRecoverStalledHqStream(
                commaOnroad = true,
                hqStreamActive = true,
                lastHqPacketElapsedMs = 10_000L,
                hqSubscribedAtElapsedMs = 5_000L,
                lastRecoveryAttemptElapsedMs = 0L,
                nowElapsedMs = 17_999L,
            ),
        )
        assertTrue(
            policy.shouldRecoverStalledHqStream(
                commaOnroad = true,
                hqStreamActive = true,
                lastHqPacketElapsedMs = 10_000L,
                hqSubscribedAtElapsedMs = 5_000L,
                lastRecoveryAttemptElapsedMs = 0L,
                nowElapsedMs = 18_000L,
            ),
        )
        // Respects recovery cooldown after attempting recovery
        assertFalse(
            policy.shouldRecoverStalledHqStream(
                commaOnroad = true,
                hqStreamActive = true,
                lastHqPacketElapsedMs = 10_000L,
                hqSubscribedAtElapsedMs = 5_000L,
                lastRecoveryAttemptElapsedMs = 18_000L,
                nowElapsedMs = 25_000L,
            ),
        )
        assertTrue(
            policy.shouldRecoverStalledHqStream(
                commaOnroad = true,
                hqStreamActive = true,
                lastHqPacketElapsedMs = 10_000L,
                hqSubscribedAtElapsedMs = 5_000L,
                lastRecoveryAttemptElapsedMs = 18_000L,
                nowElapsedMs = 26_000L,
            ),
        )
        // Fresh subscription without any packet yet also triggers recovery after 8 s
        assertTrue(
            policy.shouldRecoverStalledHqStream(
                commaOnroad = true,
                hqStreamActive = true,
                lastHqPacketElapsedMs = 0L,
                hqSubscribedAtElapsedMs = 20_000L,
                lastRecoveryAttemptElapsedMs = 0L,
                nowElapsedMs = 28_000L,
            ),
        )
        // Offroad or inactive HQ never triggers stall recovery
        assertFalse(
            policy.shouldRecoverStalledHqStream(
                commaOnroad = false,
                hqStreamActive = true,
                lastHqPacketElapsedMs = 10_000L,
                hqSubscribedAtElapsedMs = 5_000L,
                lastRecoveryAttemptElapsedMs = 0L,
                nowElapsedMs = 50_000L,
            ),
        )
        assertFalse(
            policy.shouldRecoverStalledHqStream(
                commaOnroad = true,
                hqStreamActive = false,
                lastHqPacketElapsedMs = 10_000L,
                hqSubscribedAtElapsedMs = 5_000L,
                lastRecoveryAttemptElapsedMs = 0L,
                nowElapsedMs = 50_000L,
            ),
        )
    }
}
