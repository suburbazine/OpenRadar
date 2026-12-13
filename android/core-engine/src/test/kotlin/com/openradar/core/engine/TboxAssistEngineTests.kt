package com.openradar.core.engine

import com.openradar.core.engine.ar.CommaArSettings
import com.openradar.core.engine.ar.EfficientDetRawDecoder
import com.openradar.core.engine.ar.EmergencyStrobeDetector
import com.openradar.core.engine.ar.EnforcementPostPassHoldTracker
import com.openradar.core.engine.ar.SpeedLimitSignOcrParser
import com.openradar.core.engine.ar.SpeedSignTemporalFilter
import com.openradar.core.engine.ar.TboxTacticalSynthesizer
import com.openradar.core.engine.ar.TboxVisionSnapshot
import com.openradar.core.engine.ar.TrafficLightColorClassifier
import com.openradar.core.engine.ar.TrafficLightState
import com.openradar.core.engine.ar.TrafficLightTemporalFilter
import com.openradar.core.engine.model.EngineState
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.GpsHealthState
import com.openradar.core.engine.model.GpsSourceKind
import com.openradar.core.engine.model.KinematicPose
import com.openradar.core.engine.model.MapThreat
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.model.ThreatSeverity
import com.openradar.core.engine.navigation.ActiveNavigationState
import com.openradar.core.engine.navigation.NavRoute
import com.openradar.core.engine.navigation.RouteTrafficInterval
import com.openradar.core.engine.navigation.RouteTrafficSpeed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TboxAssistEngineTests {

    private fun rgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    private fun makeTrafficLightBox(litZone: TrafficLightState): IntArray {
        val w = 30
        val h = 60
        val pixels = IntArray(w * h) { rgb(18, 18, 22) } // Dark housing
        val (cy, col) = when (litZone) {
            TrafficLightState.RED -> 12 to rgb(250, 30, 25)
            TrafficLightState.YELLOW -> 30 to rgb(252, 200, 20)
            TrafficLightState.GREEN -> 48 to rgb(20, 245, 130)
            TrafficLightState.NONE -> -1 to rgb(20, 20, 20)
        }
        if (cy > 0) {
            for (y in (cy - 5)..(cy + 5)) {
                for (x in 10..20) {
                    pixels[y * w + x] = col
                }
            }
        }
        return pixels
    }

    @Test
    fun trafficLightClassifier_accuratelyDistinguishesRedYellowGreenAndDark() {
        val (rState, rConf) = TrafficLightColorClassifier.classifyArgb(makeTrafficLightBox(TrafficLightState.RED), 30, 60, 0f, 0f, 1f, 1f)
        assertEquals(TrafficLightState.RED, rState)
        assertTrue(rConf > 0.6f)

        val (yState, yConf) = TrafficLightColorClassifier.classifyArgb(makeTrafficLightBox(TrafficLightState.YELLOW), 30, 60, 0f, 0f, 1f, 1f)
        assertEquals(TrafficLightState.YELLOW, yState)
        assertTrue(yConf > 0.6f)

        val (gState, gConf) = TrafficLightColorClassifier.classifyArgb(makeTrafficLightBox(TrafficLightState.GREEN), 30, 60, 0f, 0f, 1f, 1f)
        assertEquals(TrafficLightState.GREEN, gState)
        assertTrue(gConf > 0.6f)

        val (nState, _) = TrafficLightColorClassifier.classifyArgb(makeTrafficLightBox(TrafficLightState.NONE), 30, 60, 0f, 0f, 1f, 1f)
        assertEquals(TrafficLightState.NONE, nState)
    }

    @Test
    fun trafficLightTemporalFilter_firesGreenLightGoOnceWhenStoppedRedTurnsGreen() {
        val filter = TrafficLightTemporalFilter()
        // 2 frames of RED while stopped
        filter.update(TrafficLightState.RED, 0.85f, vEgoMps = 0.0, nowMs = 1_000L)
        val r2 = filter.update(TrafficLightState.RED, 0.85f, vEgoMps = 0.0, nowMs = 1_200L)
        assertEquals(TrafficLightState.RED, r2.state)
        assertFalse(r2.greenLightGoEvent)

        // Transitions to GREEN -> debounced 2 frames -> fires greenLightGoEvent ONCE
        val g1 = filter.update(TrafficLightState.GREEN, 0.88f, vEgoMps = 0.0, nowMs = 1_400L)
        assertFalse("1st green frame debounced", g1.greenLightGoEvent)
        val g2 = filter.update(TrafficLightState.GREEN, 0.88f, vEgoMps = 0.0, nowMs = 1_600L)
        assertEquals(TrafficLightState.GREEN, g2.state)
        assertTrue("2nd green frame after stopped RED must fire greenLightGoEvent", g2.greenLightGoEvent)

        // Next green frame does NOT re-fire
        val g3 = filter.update(TrafficLightState.GREEN, 0.88f, vEgoMps = 0.0, nowMs = 1_800L)
        assertFalse("greenLightGoEvent must be one-shot", g3.greenLightGoEvent)
    }

    @Test
    fun emergencyStrobeDetector_catchesAlternatingRedBlueStrobesAndRejectsSteadyTailLights() {
        val detector = EmergencyStrobeDetector()
        val w = 160
        val h = 120

        fun frameWithLightbar(color: Int): IntArray {
            val px = IntArray(w * h) { rgb(30, 35, 42) }
            // Paint a bright strobe cluster inside horizon band (y=42..56, x=72..88)
            for (y in 42..56) {
                for (x in 72..88) {
                    px[y * w + x] = color
                }
            }
            return px
        }

        // Steady red tail lights across 5 frames -> MUST NOT trigger emergency vehicle
        for (i in 0 until 5) {
            val res = detector.analyzeArgb(frameWithLightbar(rgb(235, 25, 25)), w, h, nowMs = 1_000L + i * 200L)
            assertFalse("Steady red tail lights must never trigger emergency strobe", res.emergencyVehicle)
        }

        // Alternating RED <-> BLUE lightbar across frames -> MUST trigger emergencyVehicle!
        var triggered = false
        for (i in 0 until 6) {
            val col = if (i % 2 == 0) rgb(25, 80, 255) else rgb(250, 20, 25)
            val res = detector.analyzeArgb(frameWithLightbar(col), w, h, nowMs = 3_000L + i * 200L)
            if (res.emergencyVehicle) {
                triggered = true
                assertNotNull(res.emergencyBox)
                assertTrue(res.emergencyConf >= 0.58f)
                break
            }
        }
        assertTrue("Alternating red/blue strobe must trigger emergencyVehicle", triggered)
    }

    @Test
    fun emergencyStrobeDetector_rejectsStaticAndScrollingRedBlueGasSignsAndPwmRipple_catchesBlueOnlyStrobe() {
        val w = 160
        val h = 120

        fun makeRedBlueSignFrame(x0: Int, redBoost: Int = 245, blueBoost: Int = 240): IntArray {
            val px = IntArray(w * h) { rgb(22, 28, 38) }
            // Top half blue logo + bottom half bright red LED price (e.g., Marathon gas sign / I-55 shield)
            for (y in 44..52) {
                for (x in x0..(x0 + 10).coerceAtMost(w - 1)) {
                    px[y * w + x] = rgb(20, 75, blueBoost)
                }
            }
            for (y in 53..60) {
                for (x in x0..(x0 + 10).coerceAtMost(w - 1)) {
                    px[y * w + x] = rgb(redBoost, 20, 25)
                }
            }
            return px
        }

        // 1. Static Marathon-style red+blue sign across 10 frames -> MUST NEVER trigger
        val det1 = EmergencyStrobeDetector()
        for (i in 0 until 10) {
            val res = det1.analyzeArgb(makeRedBlueSignFrame(x0 = 120), w, h, nowMs = 1_000L + i * 200L)
            assertFalse("Static red+blue gas station sign must never trigger emergency", res.emergencyVehicle)
        }

        // 2. Static red+blue sign with 20% LED PWM brightness flicker -> MUST NEVER trigger
        val det2 = EmergencyStrobeDetector()
        for (i in 0 until 10) {
            val rB = if (i % 2 == 0) 250 else 210
            val bB = if (i % 2 == 0) 220 else 250
            val res = det2.analyzeArgb(makeRedBlueSignFrame(x0 = 80, redBoost = rB, blueBoost = bB), w, h, nowMs = 1_000L + i * 200L)
            assertFalse("Minor PWM ripple on steady red+blue sign must never trigger emergency", res.emergencyVehicle)
        }

        // 3. Passing red+blue sign scrolling horizontally across grid cells -> MUST NEVER trigger
        val det3 = EmergencyStrobeDetector()
        for (i in 0 until 10) {
            val xPos = (40 + i * 10).coerceAtMost(w - 12)
            val res = det3.analyzeArgb(makeRedBlueSignFrame(x0 = xPos), w, h, nowMs = 1_000L + i * 200L)
            assertFalse("Scrolling roadside red+blue sign must never trigger emergency", res.emergencyVehicle)
        }

        // 4. Genuine flashing Blue-only state trooper strobe (ON -> OFF -> ON -> OFF -> ON) -> MUST trigger
        val det4 = EmergencyStrobeDetector()
        var blueTriggered = false
        for (i in 0 until 8) {
            val px = IntArray(w * h) { rgb(18, 22, 30) }
            if (i % 2 == 0) {
                for (y in 48..58) {
                    for (x in 74..86) {
                        px[y * w + x] = rgb(20, 75, 255)
                    }
                }
            }
            val res = det4.analyzeArgb(px, w, h, nowMs = 1_000L + i * 200L)
            if (res.emergencyVehicle) {
                blueTriggered = true
                break
            }
        }
        assertTrue("Flashing blue-only trooper strobe must trigger emergencyVehicle", blueTriggered)

        // 5. Nighttime overexposed cyan-blue core police LED (high-gain Comma Four night bloom, r=165, g=225, b=255)
        val det5 = EmergencyStrobeDetector()
        var nightCyanBlueTriggered = false
        for (i in 0 until 8) {
            val px = IntArray(w * h) { rgb(14, 16, 22) }
            if (i % 2 == 0) {
                for (y in 46..54) {
                    for (x in 102..110) {
                        px[y * w + x] = rgb(165, 225, 255) // Clipped night blue LED core
                    }
                }
            }
            val res = det5.analyzeArgb(px, w, h, nowMs = 1_000L + i * 100L)
            if (res.emergencyVehicle) {
                nightCyanBlueTriggered = true
                break
            }
        }
        assertTrue("Nighttime overexposed cyan-blue police strobe core must trigger emergencyVehicle", nightCyanBlueTriggered)

        // 6. Dual-sided alternating Left-Blue <-> Right-Blue trooper bar inside adjacent cells (Alabama/GA/TN style)
        val det6 = EmergencyStrobeDetector()
        var dualAltBlueTriggered = false
        for (i in 0 until 8) {
            val px = IntArray(w * h) { rgb(12, 15, 20) }
            val xRange = if (i % 2 == 0) 70..76 else 82..88 // Left cell (gx=7) vs Right cell (gx=8)
            for (y in 46..52) {
                for (x in xRange) {
                    px[y * w + x] = rgb(40, 120, 245)
                }
            }
            val res = det6.analyzeArgb(px, w, h, nowMs = 1_000L + i * 100L)
            if (res.emergencyVehicle) {
                dualAltBlueTriggered = true
                break
            }
        }
        assertTrue("Alternating Left-Blue <-> Right-Blue trooper bar must trigger via single-cell oscillation", dualAltBlueTriggered)

        // 7. Right-shoulder police cruiser at outer right column (gx = 15) passing at highway speed
        val det7 = EmergencyStrobeDetector()
        var shoulderBlueTriggered = false
        for (i in 0 until 8) {
            val px = IntArray(w * h) { rgb(12, 15, 20) }
            if (i % 2 == 0) {
                for (y in 48..56) {
                    for (x in 151..158) {
                        px[y * w + x] = rgb(35, 110, 250)
                    }
                }
            }
            val res = det7.analyzeArgb(px, w, h, nowMs = 1_000L + i * 100L)
            if (res.emergencyVehicle) {
                shoulderBlueTriggered = true
                break
            }
        }
        assertTrue("Right-shoulder flashing blue cruiser at outer edge must trigger emergencyVehicle", shoulderBlueTriggered)

        // 8. Overhead dark-sky / gantry sign top (above road horizon y < 0.42) flashing blue/cyan -> MUST NEVER trigger
        val det8 = EmergencyStrobeDetector()
        for (i in 0 until 10) {
            val px = IntArray(w * h) { rgb(10, 12, 16) }
            if (i % 2 == 0) {
                for (y in 28..45) { // y/h = 0.23..0.375 (dark sky & overhead highway gantry sign tops)
                    for (x in 80..98) {
                        px[y * w + x] = rgb(30, 100, 255)
                    }
                }
            }
            val res = det8.analyzeArgb(px, w, h, nowMs = 1_000L + i * 100L)
            assertFalse("Overhead dark-sky / gantry sign edge above horizon must never trigger emergency", res.emergencyVehicle)
        }

        // 9. Static blue windshield reflection vibrating +/-2 px across vertical grid cell boundary -> MUST NEVER trigger
        val det9 = EmergencyStrobeDetector()
        for (i in 0 until 12) {
            val px = IntArray(w * h) { rgb(10, 12, 16) }
            val yBase = if (i % 2 == 0) 64 else 68 // Oscillates across cell row boundary at y=67
            for (y in yBase..(yBase + 2)) {
                for (x in 133..135) { // Right-edge windshield LED reflection (~84% x)
                    px[y * w + x] = rgb(25, 85, 255)
                }
            }
            val res = det9.analyzeArgb(px, w, h, nowMs = 1_000L + i * 100L)
            assertFalse("Static blue windshield reflection vibrating across cell boundary must never trigger emergency", res.emergencyVehicle)
        }

        // 10. Mixed-resolution alternating 320x320 and 160x90 frames on a static blue dot -> auto-resets, MUST NEVER trigger
        val det10 = EmergencyStrobeDetector()
        for (i in 0 until 12) {
            val fw = if (i % 2 == 0) 320 else 160
            val fh = if (i % 2 == 0) 320 else 90
            val px = IntArray(fw * fh) { rgb(10, 12, 16) }
            // Paint static blue dot only on 320x320 frames (simulating sub-pixel resolution aliasing)
            if (i % 2 == 0) {
                for (y in 180..198) {
                    for (x in 260..278) {
                        px[y * fw + x] = rgb(20, 80, 255)
                    }
                }
            }
            val res = det10.analyzeArgb(px, fw, fh, nowMs = 1_000L + i * 100L)
            assertFalse("Mixed-resolution frames must auto-reset history and never synthesize false strobe", res.emergencyVehicle)
        }

        // 11. Dull red/blue highway reflectors flashing periodically at 78 mph -> MUST NEVER trigger
        val det11 = EmergencyStrobeDetector()
        for (i in 0 until 12) {
            val px = IntArray(w * h) { rgb(12, 14, 18) }
            if (i % 2 == 0) {
                for (y in 54..62) {
                    for (x in 72..82) {
                        px[y * w + x] = rgb(208, 32, 30) // Dull red reflector (r < 232)
                    }
                }
                for (y in 54..62) {
                    for (x in 94..104) {
                        px[y * w + x] = rgb(30, 80, 210) // Dull blue reflector (b < 225)
                    }
                }
            }
            val res = det11.analyzeArgb(px, w, h, nowMs = 1_000L + i * 100L)
            assertFalse("Dull retroreflective red/blue highway markers must never trigger emergency", res.emergencyVehicle)
        }

        // 12. Small bright 2x2 px red guardrail reflectors passing outer edge (gx=0, gx=15) & small taillight+headlight -> MUST NEVER trigger
        val det12 = EmergencyStrobeDetector()
        for (i in 0 until 12) {
            val px = IntArray(w * h) { rgb(12, 14, 18) }
            if (i % 2 == 0) {
                // Far-left & far-right guardrail reflectors
                for (y in 58..61) {
                    for (x in 1..4) px[y * w + x] = rgb(248, 20, 20)
                    for (x in 154..157) px[y * w + x] = rgb(248, 20, 20)
                }
                // Small red taillight at center horizon
                for (y in 60..61) {
                    for (x in 78..80) px[y * w + x] = rgb(245, 22, 22)
                }
            } else {
                // Oncoming white headlight in neighboring cell
                for (y in 58..62) {
                    for (x in 86..91) px[y * w + x] = rgb(252, 252, 250)
                }
            }
            val res = det12.analyzeArgb(px, w, h, nowMs = 1_000L + i * 100L)
            assertFalse("Edge guardrail reflectors and taillight+headlight must never trigger emergency", res.emergencyVehicle)
        }

        // 13. Genuine blinding Fire-Truck Red<->White alternating lightbar -> MUST trigger
        val det13 = EmergencyStrobeDetector()
        var fireRwTriggered = false
        for (i in 0 until 10) {
            val px = IntArray(w * h) { rgb(14, 16, 22) }
            val col = if (i % 2 == 0) rgb(252, 18, 20) else rgb(252, 252, 248)
            for (y in 52..60) {
                for (x in 72..86) {
                    px[y * w + x] = col
                }
            }
            val res = det13.analyzeArgb(px, w, h, nowMs = 1_000L + i * 100L)
            if (res.emergencyVehicle) {
                fireRwTriggered = true
                assertEquals("RW", res.emergencyMode)
                break
            }
        }
        assertTrue("Blinding fire-truck Red<->White strobe must trigger emergencyVehicle", fireRwTriggered)

        // 14. Genuine blinding Fire-Truck Red-only high-intensity roof lightbar -> MUST trigger
        val det14 = EmergencyStrobeDetector()
        var fireRedTriggered = false
        for (i in 0 until 10) {
            val px = IntArray(w * h) { rgb(14, 16, 22) }
            if (i % 2 == 0) {
                for (y in 52..60) {
                    for (x in 72..86) {
                        px[y * w + x] = rgb(252, 18, 20)
                    }
                }
            }
            val res = det14.analyzeArgb(px, w, h, nowMs = 1_000L + i * 100L)
            if (res.emergencyVehicle) {
                fireRedTriggered = true
                assertEquals("RED", res.emergencyMode)
                break
            }
        }
        assertTrue("Blinding fire-truck Red-only strobe must trigger emergencyVehicle", fireRedTriggered)
    }

    @Test
    fun speedLimitSignOcrParser_parsesStandardAndWorkZoneSigns_rejectsRouteAndMinimumSigns() {
        val std = SpeedLimitSignOcrParser.parse(listOf("SPEED LIMIT 55"))
        assertNotNull(std)
        assertEquals(55, std!!.speedMph)
        assertFalse(std.isWorkZone)

        val wz = SpeedLimitSignOcrParser.parse(listOf("WORK ZONE", "SPEED LIMIT", "45"))
        assertNotNull(wz)
        assertEquals(45, wz!!.speedMph)
        assertTrue(wz.isWorkZone)

        assertNull("Minimum speed sign must be ignored", SpeedLimitSignOcrParser.parse(listOf("MINIMUM SPEED 40")))
        assertNull("Truck speed sign must be ignored", SpeedLimitSignOcrParser.parse(listOf("TRUCKS SPEED LIMIT 55")))
        assertNull("Interstate shield must be ignored", SpeedLimitSignOcrParser.parse(listOf("INTERSTATE 55")))
        assertNull("Exit sign must be ignored", SpeedLimitSignOcrParser.parse(listOf("EXIT 45")))

        val filter = SpeedSignTemporalFilter()
        val confirmed = filter.update(std, nowMs = 1_000L)
        assertNotNull(confirmed)
        assertEquals(55, confirmed!!.speedMph)

        // Real-world Mississippi / Interstate combined pole ("SPEED LIMIT 70\nMINIMUM 40" and "TRUCKS 65" below!)
        val interstateCombo = SpeedLimitSignOcrParser.parse(listOf("SPEED LIMIT\n70\nMINIMUM 40"))
        assertNotNull("Interstate sign with MINIMUM 40 plaque below must parse 70", interstateCombo)
        assertEquals(70, interstateCombo!!.speedMph)
        assertTrue(interstateCombo.confidence >= 0.88f)

        val truckBelowCombo = SpeedLimitSignOcrParser.parse(listOf("SPEED LIMIT 70\nTRUCKS 65"))
        assertNotNull("Speed limit sign with TRUCKS 65 plaque below must parse 70", truckBelowCombo)
        assertEquals(70, truckBelowCombo!!.speedMph)

        // Split 3-line MUTCD R2-1 blocks + night headlight OCR substitutions ("5PEED", "L1MIT", "7O")
        val nightSplit = SpeedLimitSignOcrParser.parse(listOf("5PEED", "L1MIT", "7O"))
        assertNotNull("3-line night OCR sign must parse 70 cleanly", nightSplit)
        assertEquals(70, nightSplit!!.speedMph)
        assertTrue("Full 3-line SPEED/LIMIT/70 must confirm in a single crisp frame", nightSplit.confidence >= 0.88f)

        // Glare-degraded single-header inline read ("LIMIT 70" / "SPEED 70") parses at 0.82f (2-frame confirm)
        // while split-block non-car plaques ("MINIMUM" + "SPEED 40", "TRUCKS" + "LIMIT 65") stay rejected!
        val partialLimit = SpeedLimitSignOcrParser.parse(listOf("LIMIT 70"))
        assertNotNull("Glare-degraded 'LIMIT 70' must parse", partialLimit)
        assertEquals(70, partialLimit!!.speedMph)
        assertEquals(0.82f, partialLimit.confidence, 0.01f)
        assertNull("Split-block MINIMUM + SPEED 40 must be rejected", SpeedLimitSignOcrParser.parse(listOf("MINIMUM", "SPEED 40")))
        assertNull("Split-block TRUCKS + LIMIT 65 must be rejected", SpeedLimitSignOcrParser.parse(listOf("TRUCKS", "LIMIT 65")))

        val partialFilter = SpeedSignTemporalFilter()
        assertNull("1st partial-header frame requires confirmation", partialFilter.update(partialLimit, nowMs = 5_000L))
        val confirmedPartial = partialFilter.update(partialLimit, nowMs = 5_400L)
        assertNotNull("2nd matching partial-header frame must confirm", confirmedPartial)
        assertEquals(70, confirmedPartial!!.speedMph)

        // Verify 3-minute interstate sign hold
        val held = filter.update(null, nowMs = 1_000L + 120_000L)
        assertNotNull("Confirmed highway sign should hold for 2+ minutes", held)
        assertEquals(55, held!!.speedMph)
    }

    @Test
    fun tacticalSynthesizer_capsSpeedOnPoliceTrafficAndWorkZone_neverBelowSafetyFloor() {
        val origin = GeoPoint(30.50, -90.50)
        val jamPt = origin.offsetBy(400.0, 0.0)
        val endPt = origin.offsetBy(1_500.0, 0.0)
        val pose = KinematicPose(
            position = origin,
            speedMps = 33.5,
            bearingDeg = 0.0,
            accuracyM = 2.0,
            frameNanos = 1_000_000L,
            source = GpsSourceKind.RACEBOX_BLE,
            health = GpsHealthState.RACEBOX_LOCK,
            updateRateHz = 25.0,
        )

        val police = MapThreat(
            id = "cs_p1",
            kind = ThreatKind.POLICE,
            severity = ThreatSeverity.HIGH,
            position = origin.offsetBy(800.0, 0.0),
            title = "Police Ahead",
            distanceMeters = 800.0,
            inPathOfTravel = true,
        )
        val state = EngineState(
            pose = pose,
            activeThreats = listOf(police),
            postedSpeedLimitMps = 70.0 * TboxTacticalSynthesizer.MPH_TO_MPS,
        )
        val nav = ActiveNavigationState(
            route = NavRoute(
                id = "test_route",
                destination = endPt,
                destinationName = "Dest",
                geometry = listOf(origin, jamPt, endPt),
                steps = emptyList(),
                totalDistanceMeters = 1_500.0,
                totalDurationSeconds = 120.0,
                trafficIntervals = listOf(RouteTrafficInterval(1, 2, RouteTrafficSpeed.TRAFFIC_JAM)),
            ),
        )

        val adv = TboxTacticalSynthesizer.synthesize(
            engineState = state,
            navigationState = nav,
            vision = TboxVisionSnapshot(workZone = true, signSpeedLimitMph = 55, signWorkZone = true, signConf = 0.90f),
            settings = CommaArSettings(),
            heavyRainDetected = true,
        )
        assertTrue(adv.enforcementThreat)
        assertTrue(adv.trafficJamAhead)
        assertTrue(adv.heavyRain)
        // Traffic jam cap (45 mph) is lowest and safely above the 15 mph floor!
        assertEquals(45.0 * TboxTacticalSynthesizer.MPH_TO_MPS, adv.recommendedSpeedCapMps, 0.05)
        assertTrue(adv.recommendedSpeedCapMps >= TboxTacticalSynthesizer.MIN_SAFE_CAP_MPS)
        assertEquals(0.30, adv.recommendedHeadwayAddSec, 0.01)
    }

    @Test
    fun enforcementPostPassHold_keepsSpeedCapForQuarterMileAfterPassingPoliceAndCancelsOnDiscard() {
        val tracker = EnforcementPostPassHoldTracker()
        val cfg = CommaArSettings(bridgeEnforcementSlowdownEnabled = true)
        val checkpoint = GeoPoint(33.7000, -86.5000)
        val psl70 = 70.0 * TboxTacticalSynthesizer.MPH_TO_MPS

        fun stateAt(driverPos: GeoPoint, threats: List<MapThreat>) = EngineState(
            pose = KinematicPose(
                position = driverPos,
                bearingDeg = 0.0,
                speedMps = 31.3,
                accuracyM = 1.5,
                frameNanos = 1_000_000_000L,
                source = GpsSourceKind.RACEBOX_BLE,
                health = GpsHealthState.RACEBOX_LOCK,
                updateRateHz = 25.0,
            ),
            activeThreats = threats,
            postedSpeedLimitMps = psl70,
        )

        // 1. Approaching checkpoint (180 m south, heading North -> arms tracker)
        val approachingPos = checkpoint.offsetBy(180.0, 180.0)
        val policeAhead = MapThreat(
            id = "cs_wz_cop1",
            kind = ThreatKind.POLICE,
            severity = ThreatSeverity.HIGH,
            position = checkpoint,
            title = "Police Ahead",
            distanceMeters = 180.0,
            inPathOfTravel = true,
        )
        val holdApproach = tracker.update(stateAt(approachingPos, listOf(policeAhead)), cfg, nowMs = 1_000L)
        assertFalse("While still ahead in-path, active spatial threat drives slowdown without post-pass hold", holdApproach.active)

        // 2. Just passed checkpoint (150 m north of pin, no longer in-path) -> MUST hold cap!
        val passed150m = checkpoint.offsetBy(150.0, 0.0)
        val hold150 = tracker.update(stateAt(passed150m, emptyList()), cfg, nowMs = 6_000L)
        assertTrue("Must hold speed cap 150 m past police checkpoint", hold150.active)
        assertEquals("POLICE", hold150.kind)
        val advHold = TboxTacticalSynthesizer.synthesize(
            engineState = stateAt(passed150m, emptyList()),
            navigationState = ActiveNavigationState(),
            vision = TboxVisionSnapshot(),
            settings = cfg,
            postPassHold = hold150,
        )
        assertTrue(advHold.enforcementThreat)
        assertEquals("POLICE_POST_PASS", advHold.advisoryReason)
        assertEquals(psl70, advHold.recommendedSpeedCapMps, 0.05)

        // 3. Still inside quarter-mile zone at 380 m north -> MUST still hold!
        val passed380m = checkpoint.offsetBy(380.0, 0.0)
        val hold380 = tracker.update(stateAt(passed380m, emptyList()), cfg, nowMs = 13_000L)
        assertTrue("Must still hold speed cap 380 m (~0.24 mi) past checkpoint", hold380.active)

        // 4. Past quarter mile (450 m north) -> MUST release smoothly!
        val passed450m = checkpoint.offsetBy(450.0, 0.0)
        val hold450 = tracker.update(stateAt(passed450m, emptyList()), cfg, nowMs = 16_000L)
        assertFalse("Must release speed cap once >= 420 m (~0.26 mi) past checkpoint", hold450.active)

        // 5. Explicit discard ("Not there") must immediately cancel any hold
        tracker.update(stateAt(approachingPos, listOf(policeAhead)), cfg, nowMs = 20_000L)
        tracker.cancelForThreat("cs_wz_cop1")
        val holdAfterCancel = tracker.update(stateAt(passed150m, emptyList()), cfg, nowMs = 22_000L)
        assertFalse("Discarding a false police report must cancel post-pass hold immediately", holdAfterCancel.active)
    }

    @Test
    fun efficientDetRawDecoder_generatesExact19206AnchorsAndAppliesClassAwareNms() {
        val anchors = EfficientDetRawDecoder.buildLite0Anchors()
        assertEquals(EfficientDetRawDecoder.LITE0_NUM_ANCHORS * 4, anchors.size)
        // Verify first anchor (stride 8, cell 0,0, ar 1.0)
        assertEquals(0.0125f, anchors[0], 1e-5f)
        assertEquals(0.0125f, anchors[1], 1e-5f)
        assertEquals(0.075f, anchors[2], 1e-5f)
        assertEquals(0.075f, anchors[3], 1e-5f)
        // Verify last anchor (stride 128, cell 2,2, oct 2, ar 0.5)
        val lastBase = (EfficientDetRawDecoder.LITE0_NUM_ANCHORS - 1) * 4
        assertEquals(0.833333f, anchors[lastBase], 1e-4f)
        assertEquals(0.833333f, anchors[lastBase + 1], 1e-4f)
        assertEquals(1.122462f, anchors[lastBase + 2], 1e-4f)
        assertEquals(2.244924f, anchors[lastBase + 3], 1e-4f)

        // Simulate two overlapping traffic-light anchors + one distinct stop-sign anchor
        val numAnchors = 4
        val numClasses = 15
        val miniAnchors = floatArrayOf(
            0.50f, 0.25f, 0.10f, 0.20f, // a0
            0.51f, 0.25f, 0.10f, 0.20f, // a1 (overlaps a0 heavily -> should be suppressed by NMS)
            0.80f, 0.40f, 0.12f, 0.12f, // a2 (stop sign)
            0.20f, 0.50f, 0.10f, 0.10f, // a3 (low score -> ignored)
        )
        val scores = FloatArray(numAnchors * numClasses)
        scores[0 * numClasses + 9] = 0.88f  // a0 traffic light
        scores[1 * numClasses + 9] = 0.72f  // a1 duplicate traffic light
        scores[2 * numClasses + 12] = 0.79f // a2 stop sign
        scores[3 * numClasses + 0] = 0.15f  // a3 below threshold
        val boxes = FloatArray(numAnchors * 4) // zero deltas -> exact anchor boxes

        val dets = EfficientDetRawDecoder.decodeAndNms(
            scores = scores,
            boxes = boxes,
            anchors = miniAnchors,
            numAnchors = numAnchors,
            numClasses = numClasses,
            targetClasses = intArrayOf(0, 9, 12),
            scoreThreshold = 0.34f,
            iouThreshold = 0.45f,
        )
        assertEquals(2, dets.size)
        assertEquals(9, dets[0].classId)
        assertEquals(0.88f, dets[0].score, 1e-4f)
        assertEquals(0.45f, dets[0].x1, 1e-4f)
        assertEquals(0.15f, dets[0].y1, 1e-4f)
        assertEquals(12, dets[1].classId)
        assertEquals(0.79f, dets[1].score, 1e-4f)
    }
}
