package com.openradar.core.engine

import com.openradar.core.engine.ar.CommaArCodec
import com.openradar.core.engine.ar.CommaArLead
import com.openradar.core.engine.ar.CommaArRadarTrack
import com.openradar.core.engine.ar.CommaArSettings
import com.openradar.core.engine.ar.CommaArTelemetry
import com.openradar.core.engine.ar.CommaLeadAssistEngine
import com.openradar.core.engine.ar.LeadAssistAlertKind
import com.openradar.core.engine.ar.LeadAssistSensitivity
import com.openradar.core.engine.ar.LeadAssistSeverity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommaLeadAssistEngineTests {

    private val defaultSettings = CommaArSettings(
        enabled = true,
        leadAssistEnabled = true,
        closingSpeedWarningEnabled = true,
        cutInWarningEnabled = true,
        leadAssistSensitivity = LeadAssistSensitivity.NORMAL,
        leadAssistMinSpeedMph = 15,
    )

    private fun telem(
        vEgoMps: Double = 31.3, // ~70 mph
        leads: List<CommaArLead> = emptyList(),
        path: List<List<Double>> = emptyList(),
        started: Boolean = true,
        leftBlinker: Boolean = false,
        rightBlinker: Boolean = false,
        steerDeg: Double = 0.0,
    ) = CommaArTelemetry(
        started = started,
        vEgoMps = vEgoMps,
        leads = leads,
        path = path,
        leftBlinker = leftBlinker,
        rightBlinker = rightBlinker,
        steerDeg = steerDeg,
    )

    @Test
    fun inactiveWhenCommaDisconnectedOrParkedOrDisabled() {
        val engine = CommaLeadAssistEngine()
        val sample = telem(leads = listOf(CommaArLead(dRel = 18.0, yRel = 0.0, vRel = -12.0, prob = 0.95, radar = true)))

        val disc = engine.evaluate(sample, commaConnected = false, settings = defaultSettings, nowMs = 1_000L)
        assertFalse(disc.commaPaired)
        assertFalse(disc.active)
        assertNull(disc.activeAlert)

        val parked = engine.evaluate(sample.copy(started = false), commaConnected = true, settings = defaultSettings, nowMs = 1_050L)
        assertTrue(parked.commaPaired)
        assertFalse(parked.active)
        assertNull(parked.activeAlert)

        val disabled = engine.evaluate(
            sample,
            commaConnected = true,
            settings = defaultSettings.copy(leadAssistEnabled = false),
            nowMs = 1_100L,
        )
        assertFalse(disabled.active)
        assertNull(disabled.activeAlert)
    }

    @Test
    fun closingSpeedWarning_triggersCautionThenEscalatesToCriticalWithInstantAudio() {
        val engine = CommaLeadAssistEngine()
        // Steady following behind the same lead car at ~26 m (no warning, no step-drop teleportation)
        for (i in 0 until 4) {
            val st = engine.evaluate(
                telem(leads = listOf(CommaArLead(dRel = 26.0 - i * 0.2, yRel = 0.05, vRel = -1.0, prob = 0.9, radar = true))),
                commaConnected = true,
                settings = defaultSettings,
                nowMs = 1_000L + i * 50L,
            )
            assertNull("No alert on gentle closing at ~26 m", st.activeAlert)
        }

        // Lead car brakes hard: dRel = 24.4 -> 24.0 m, vRel = -8.0 m/s (~18 mph closing, TTC = 3.0s -> CAUTION after 2 frames)
        val c1 = engine.evaluate(
            telem(leads = listOf(CommaArLead(dRel = 24.4, yRel = 0.0, vRel = -8.0, prob = 0.95, radar = true))),
            commaConnected = true,
            settings = defaultSettings,
            nowMs = 1_250L,
        )
        assertNull("1st frame debounced before CAUTION fires", c1.activeAlert)

        val c2 = engine.evaluate(
            telem(leads = listOf(CommaArLead(dRel = 24.0, yRel = 0.0, vRel = -8.0, prob = 0.95, radar = true))),
            commaConnected = true,
            settings = defaultSettings,
            nowMs = 1_300L,
        )
        assertNotNull("2nd sustained frame must trigger CAUTION", c2.activeAlert)
        assertEquals(LeadAssistAlertKind.CLOSING_FAST, c2.activeAlert!!.kind)
        assertEquals(LeadAssistSeverity.CAUTION, c2.activeAlert!!.severity)
        assertTrue("First CAUTION should trigger audio", c2.activeAlert!!.shouldTriggerAudio)

        // Rapid escalation to CRITICAL: continuous approach 21 -> 18.5 -> 16.5 -> 16.0 m at -11.0 m/s (TTC = 1.45s)
        engine.evaluate(
            telem(leads = listOf(CommaArLead(dRel = 21.0, yRel = 0.0, vRel = -8.5, prob = 0.98, radar = true))),
            commaConnected = true,
            settings = defaultSettings,
            nowMs = 1_350L,
        )
        engine.evaluate(
            telem(leads = listOf(CommaArLead(dRel = 18.5, yRel = 0.0, vRel = -10.5, prob = 0.98, radar = true))),
            commaConnected = true,
            settings = defaultSettings,
            nowMs = 1_400L,
        )
        val crit = engine.evaluate(
            telem(leads = listOf(CommaArLead(dRel = 16.5, yRel = 0.0, vRel = -11.0, prob = 0.98, radar = true))),
            commaConnected = true,
            settings = defaultSettings,
            nowMs = 1_450L,
        )
        assertNotNull(crit.activeAlert)
        assertEquals(LeadAssistAlertKind.CLOSING_FAST, crit.activeAlert!!.kind)
        assertEquals(LeadAssistSeverity.CRITICAL, crit.activeAlert!!.severity)
        assertTrue("Escalation from CAUTION to CRITICAL must bypass audio cooldown", crit.activeAlert!!.shouldTriggerAudio)
    }

    @Test
    fun closingSpeedWarning_ignoresSingleFrameRadarGlitchAndLowParkingLotSpeed() {
        val engine = CommaLeadAssistEngine()
        // Single noisy frame should be ignored by 2-frame debounce
        val spike = engine.evaluate(
            telem(leads = listOf(CommaArLead(dRel = 14.0, yRel = 0.0, vRel = -12.0, prob = 0.9, radar = true))),
            commaConnected = true,
            settings = defaultSettings,
            nowMs = 1_000L,
        )
        assertNull("Single-frame spike must not alert", spike.activeAlert)

        // Next frame returns to safe cruise -> counter resets
        val normal = engine.evaluate(
            telem(leads = listOf(CommaArLead(dRel = 55.0, yRel = 0.0, vRel = 0.0, prob = 0.9, radar = true))),
            commaConnected = true,
            settings = defaultSettings,
            nowMs = 1_050L,
        )
        assertNull(normal.activeAlert)

        // Below minimum speed gate (10 mph < 15 mph): no alert even at tight distance
        for (i in 0 until 5) {
            val slow = engine.evaluate(
                telem(
                    vEgoMps = 4.4, // ~9.8 mph
                    leads = listOf(CommaArLead(dRel = 6.0, yRel = 0.0, vRel = -4.0, prob = 0.95, radar = true)),
                ),
                commaConnected = true,
                settings = defaultSettings,
                nowMs = 2_000L + i * 50L,
            )
            assertNull("Must suppress alerts below minimum speed", slow.activeAlert)
        }
    }

    @Test
    fun cutInDetection_catchesSuddenStepDropInFrontOfFarLead_andSuppressesDuringOwnLaneChange() {
        val engine = CommaLeadAssistEngine()
        // Steady following behind a distant lead at 60 m at 70 mph (31.3 m/s)
        for (i in 0 until 4) {
            val st = engine.evaluate(
                telem(leads = listOf(CommaArLead(dRel = 60.0, yRel = 0.0, vRel = 0.0, prob = 0.95, radar = true))),
                commaConnected = true,
                settings = defaultSettings,
                nowMs = 1_000L + i * 50L,
            )
            assertNull(st.activeAlert)
        }

        // Another vehicle jumps into the lane 22 m ahead (~0.70 s headway -> CRITICAL CUT-IN!)
        val cutIn = engine.evaluate(
            telem(leads = listOf(CommaArLead(dRel = 22.0, yRel = 0.2, vRel = -2.0, prob = 0.9, radar = true))),
            commaConnected = true,
            settings = defaultSettings,
            nowMs = 1_200L,
        )
        assertNotNull("Sudden close step-drop must fire CUT_IN", cutIn.activeAlert)
        assertEquals(LeadAssistAlertKind.CUT_IN, cutIn.activeAlert!!.kind)
        assertEquals(LeadAssistSeverity.CRITICAL, cutIn.activeAlert!!.severity)
        assertTrue(cutIn.activeAlert!!.shouldTriggerAudio)

        // Now verify ego blinker suppresses cut-in false positives when WE change lanes behind someone
        val engine2 = CommaLeadAssistEngine()
        for (i in 0 until 4) {
            engine2.evaluate(
                telem(leads = listOf(CommaArLead(dRel = 65.0, yRel = 0.0, vRel = 0.0, prob = 0.95, radar = true))),
                commaConnected = true,
                settings = defaultSettings,
                nowMs = 5_000L + i * 50L,
            )
        }
        val ownLaneChange = engine2.evaluate(
            telem(
                leads = listOf(CommaArLead(dRel = 24.0, yRel = 0.1, vRel = -1.5, prob = 0.9, radar = true)),
                leftBlinker = true,
            ),
            commaConnected = true,
            settings = defaultSettings,
            nowMs = 5_200L,
        )
        assertNull("Driver's own signaled lane change must suppress CUT_IN alert", ownLaneChange.activeAlert)
    }

    @Test
    fun cutInDetection_catchesSmooth20HzLateralEncroachment_andIgnoresFastPasserPullingAway() {
        val engine = CommaLeadAssistEngine()
        // Adjacent-lane vehicle at 26 m smoothly merges inward across 10 frames (500 ms) from yRel=2.3m -> 1.1m
        var triggeredCutIn = false
        for (i in 0..10) {
            val yRel = 2.3 - (i * 0.12) // 2.3 -> 1.1 m (2.4 m/s inward!)
            val st = engine.evaluate(
                telem(leads = listOf(CommaArLead(dRel = 26.0, yRel = yRel, vRel = -1.0, prob = 0.92, radar = true))),
                commaConnected = true,
                settings = defaultSettings,
                nowMs = 10_000L + i * 50L,
            )
            if (st.activeAlert?.kind == LeadAssistAlertKind.CUT_IN) {
                triggeredCutIn = true
                break
            }
        }
        assertTrue("20 Hz smooth lateral encroachment into lane must fire CUT_IN", triggeredCutIn)

        // Car overtaking fast and pulling away (+6 m/s = +13 mph faster than us) should NOT alert cut-in
        val engineFastPass = CommaLeadAssistEngine()
        for (i in 0 until 4) {
            engineFastPass.evaluate(
                telem(leads = emptyList()),
                commaConnected = true,
                settings = defaultSettings,
                nowMs = 20_000L + i * 50L,
            )
        }
        val fastPass = engineFastPass.evaluate(
            telem(leads = listOf(CommaArLead(dRel = 20.0, yRel = 0.1, vRel = +6.0, prob = 0.95, radar = true))),
            commaConnected = true,
            settings = defaultSettings,
            nowMs = 20_200L,
        )
        assertNull("Faster vehicle pulling away must not fire CUT_IN", fastPass.activeAlert)

        // Side-lane vehicle grazing outer lane boundary (yRel = 1.55 m) when first spotted must NOT fire CUT_IN
        val engineSideLane = CommaLeadAssistEngine()
        for (i in 0 until 4) {
            engineSideLane.evaluate(telem(leads = emptyList()), commaConnected = true, settings = defaultSettings, nowMs = 30_000L + i * 50L)
        }
        val sideLaneSpot = engineSideLane.evaluate(
            telem(leads = listOf(CommaArLead(dRel = 24.0, yRel = 1.55, vRel = -1.5, prob = 0.92, radar = true))),
            commaConnected = true,
            settings = defaultSettings,
            nowMs = 30_200L,
        )
        assertNull("Side-lane vehicle outside ego lane (yRel=1.55m) must not false-trigger CUT_IN", sideLaneSpot.activeAlert)
    }

    @Test
    fun curvePathTracking_followsCurvedEgoPathSoInLaneLeadTriggersAndAdjacentLaneIgnored() {
        val engine = CommaLeadAssistEngine()
        // Sweeping right curve: at xFwd=30m, ego path bends right to yRight=+3.0m (openpilot yRel=-3.0m!)
        val curvedPath = listOf(
            listOf(0.0, 0.0, 0.0),
            listOf(15.0, 1.0, 0.0),
            listOf(30.0, 3.0, 0.0),
            listOf(50.0, 6.0, 0.0),
        )

        // Car straight ahead at yRel=0.0m is actually 3.0m LEFT of our curved path -> adjacent lane, MUST IGNORE!
        for (i in 0 until 5) {
            val adj = engine.evaluate(
                telem(
                    leads = listOf(CommaArLead(dRel = 30.0, yRel = 0.0, vRel = -12.0, prob = 0.95, radar = true)),
                    path = curvedPath,
                ),
                commaConnected = true,
                settings = defaultSettings,
                nowMs = 1_000L + i * 50L,
            )
            assertNull("Car in adjacent lane on a curve must not false-trigger", adj.activeAlert)
        }

        // Car ON the curved path at yRel=-3.0m (yRight=+3.0m) closing fast -> MUST TRIGGER!
        engine.evaluate(
            telem(
                leads = listOf(CommaArLead(dRel = 20.0, yRel = -1.67, vRel = -10.0, prob = 0.95, radar = true)),
                path = curvedPath,
            ),
            commaConnected = true,
            settings = defaultSettings,
            nowMs = 2_000L,
        )
        val inCurve = engine.evaluate(
            telem(
                leads = listOf(CommaArLead(dRel = 19.5, yRel = -1.60, vRel = -10.0, prob = 0.95, radar = true)),
                path = curvedPath,
            ),
            commaConnected = true,
            settings = defaultSettings,
            nowMs = 2_050L,
        )
        assertNotNull("In-path closing lead on a curved road must trigger", inCurve.activeAlert)
        assertEquals(LeadAssistAlertKind.CLOSING_FAST, inCurve.activeAlert!!.kind)
    }

    @Test
    fun nativeRadarShimContract_deserializesExactJsonAndGatesErrors() {
        val rawJson = """
            {
              "type": "telemetry",
              "started": true,
              "vEgoMps": 22.4,
              "radarAvailable": true,
              "radarErrors": [],
              "radarTracks": [
                {
                  "trackId": 101,
                  "dRel": 42.51,
                  "yRel": -0.31,
                  "vRel": -1.2,
                  "vLead": 21.2,
                  "aRel": -1.36,
                  "yvRel": 0.15,
                  "leadIndex": 0,
                  "rcs": 14,
                  "state": 3,
                  "state2": 3
                },
                {
                  "trackId": 108,
                  "dRel": 28.0,
                  "yRel": 3.4,
                  "vRel": 1.5,
                  "vLead": 23.9,
                  "aRel": 0.0,
                  "yvRel": 0.0,
                  "leadIndex": -1,
                  "rcs": 11,
                  "state": 3,
                  "state2": 3
                }
              ]
            }
        """.trimIndent()
        val parsed = CommaArCodec.parseTelemetry(rawJson).getOrThrow()
        assertTrue(parsed.radarAvailable)
        assertTrue(parsed.radarErrors.isEmpty())
        assertEquals(2, parsed.activeRadarTracks().size)
        assertEquals(101, parsed.radarTracks[0].trackId)
        assertEquals(0.31, parsed.radarTracks[0].yRightM, 1e-6) // +LEFT negated to +RIGHT
        assertEquals(-0.15, parsed.radarTracks[0].vyRightMps, 1e-6)
        assertEquals(-1.36, parsed.radarTracks[0].aRel, 1e-6)
        assertEquals(14, parsed.radarTracks[0].rcs)
        assertEquals(3, parsed.radarTracks[0].state)
        assertEquals(3, parsed.radarTracks[0].state2)
        assertEquals(0, parsed.radarTracks[0].leadIndex)
        assertEquals(-3.4, parsed.radarTracks[1].yRightM, 1e-6)

        // Active radar error MUST suppress all stale tracks
        val faulted = parsed.copy(radarErrors = listOf("radarUnavailableTemporary"))
        assertTrue("Active radar error must suppress stale radarTracks", faulted.activeRadarTracks().isEmpty())

        // Legacy C4 telemetry without radar fields stays 100% compatible
        val legacy = CommaArCodec.parseTelemetry("""{"type":"telemetry","started":true,"vEgoMps":25.0}""").getOrThrow()
        assertFalse(legacy.radarAvailable)
        assertTrue(legacy.activeRadarTracks().isEmpty())
    }

    @Test
    fun mandoOnChipDopplerARel_firesEarlyPredictiveFcwOnPanicBrakingAndIgnoresGentleBraking() {
        val engine = CommaLeadAssistEngine()
        // Steady following behind radar leadOne at 30 m
        for (i in 0 until 4) {
            val st = engine.evaluate(
                telemetry = CommaArTelemetry(
                    started = true,
                    vEgoMps = 31.3,
                    leads = listOf(CommaArLead(dRel = 30.0, yRel = 0.0, vRel = -0.4, prob = 0.96, radar = true)),
                    radarAvailable = true,
                    radarTracks = listOf(
                        CommaArRadarTrack(
                            trackId = 101, dRel = 30.0, yRel = 0.0, vRel = -0.4, vLead = 30.9,
                            aRel = -0.3, leadIndex = 0, rcs = 13, state = 3, state2 = 3,
                        ),
                    ),
                ),
                commaConnected = true,
                settings = defaultSettings,
                nowMs = 1_000L + i * 50L,
            )
            assertNull("Gentle braking (-0.3 m/s^2) at 30 m must not alert", st.activeAlert)
        }

        // Lead car slams brakes hard: vRel is STILL only -2.4 m/s (velocity-only TTC = 11.7s -> wouldn't alert yet!)
        // BUT Mando on-chip Doppler reports aRel = -5.6 m/s^2 -> predictive TTC = ~2.75s -> fires CAUTION after 2 frames!
        val panicLead = listOf(CommaArLead(dRel = 28.0, yRel = 0.0, vRel = -2.4, prob = 0.98, radar = true))
        val panicTrack = listOf(
            CommaArRadarTrack(
                trackId = 101, dRel = 28.0, yRel = 0.0, vRel = -2.4, vLead = 28.9,
                aRel = -5.6, leadIndex = 0, rcs = 13, state = 3, state2 = 3,
            ),
        )
        val p1 = engine.evaluate(
            telemetry = CommaArTelemetry(started = true, vEgoMps = 31.3, leads = panicLead, radarAvailable = true, radarTracks = panicTrack),
            commaConnected = true,
            settings = defaultSettings,
            nowMs = 1_250L,
        )
        assertNull("1st panic-brake frame debounced", p1.activeAlert)
        val p2 = engine.evaluate(
            telemetry = CommaArTelemetry(started = true, vEgoMps = 31.3, leads = panicLead, radarAvailable = true, radarTracks = panicTrack),
            commaConnected = true,
            settings = defaultSettings,
            nowMs = 1_300L,
        )
        assertNotNull("2nd sustained hard-braking frame (aRel=-5.6 m/s^2) must trigger early predictive FCW", p2.activeAlert)
        assertEquals(LeadAssistAlertKind.CLOSING_FAST, p2.activeAlert!!.kind)
        assertEquals(-5.6, p2.leadRelativeAccelMps2!!, 1e-6)
    }

    @Test
    fun nativeRadarTracks_persistentTrackIdDetectsAdjacentCutInAndIgnoresStationaryClutter() {
        val engine = CommaLeadAssistEngine()

        // 1. Stationary guardrail metal post (vLead = 0.0, vRel = -30.0, leadIndex = -1) in corridor -> NEVER triggers!
        val guardrail = CommaArRadarTrack(
            trackId = 201,
            dRel = 18.0,
            yRel = 0.0,
            vRel = -30.0,
            vLead = 0.0,
            leadIndex = -1,
        )
        for (i in 0 until 6) {
            val st = engine.evaluate(
                telemetry = CommaArTelemetry(
                    started = true,
                    vEgoMps = 30.0,
                    radarAvailable = true,
                    radarTracks = listOf(guardrail.copy(dRel = 24.0 - i * 1.2)),
                ),
                commaConnected = true,
                settings = defaultSettings,
                nowMs = 1_000L + i * 50L,
            )
            assertTrue(st.nativeRadarAvailable)
            assertEquals(1, st.nativeRadarTrackCount)
            assertNull("Stationary radar guardrail clutter must NEVER trigger FCW or CUT_IN", st.activeAlert)
        }

        // 2. Adjacent-lane vehicle (trackId=107, leadIndex=-1 — NOT even in leads yet!) moves smoothly
        //    from right lane (yRel = -2.6m -> yRight = +2.6m) into ego lane (yRel = -0.95m) over 600ms -> CUT_IN!
        var cutInAlert: com.openradar.core.engine.ar.LeadAssistAlert? = null
        val yRelSteps = doubleArrayOf(-2.6, -2.4, -2.15, -1.9, -1.65, -1.4, -1.15, -0.95)
        for (i in yRelSteps.indices) {
            val trk = CommaArRadarTrack(
                trackId = 107,
                dRel = 19.0 - i * 0.25,
                yRel = yRelSteps[i],
                vRel = -3.0,
                vLead = 27.0,
                leadIndex = -1,
            )
            val st = engine.evaluate(
                telemetry = CommaArTelemetry(
                    started = true,
                    vEgoMps = 30.0,
                    radarAvailable = true,
                    radarTracks = listOf(trk),
                ),
                commaConnected = true,
                settings = defaultSettings,
                nowMs = 2_000L + i * 100L,
            )
            if (st.activeAlert?.kind == LeadAssistAlertKind.CUT_IN) {
                cutInAlert = st.activeAlert
            }
        }
        assertNotNull("Persistent-trackId adjacent radar cut-in must trigger CUT_IN before leadOne promotion", cutInAlert)
        assertTrue("Native radar cut-in must report radarConfirmed=true", cutInAlert!!.radarConfirmed)
    }

    @Test
    fun bsmStage1SilentStage2AndRctaTriggerAudioParkingSpeedGatedAndMfcFcaEscalates() {
        val engine = CommaLeadAssistEngine()

        // 1. Stage 1 amber BSM (no blinker) -> visual level=1, NO audio chime!
        val st1 = engine.evaluate(
            telemetry = CommaArTelemetry(
                started = true,
                vEgoMps = 28.0,
                gear = "drive",
                bsm = com.openradar.core.engine.ar.CommaArBsmState(available = true, stat = 2, indLeft = 1),
                parking = com.openradar.core.engine.ar.CommaArParkingState(available = true, option = 2, systemOn = 1, rc = 2),
            ),
            commaConnected = true,
            settings = defaultSettings,
            nowMs = 1_000L,
        )
        assertTrue(st1.bsmAvailable)
        assertEquals(1, st1.bsmLeftLevel)
        assertFalse(st1.bsmLeftBlinkerConflict)
        assertFalse("Stage 1 blind spot without blinker must stay silent", st1.shouldTriggerBsmAudio)
        assertFalse("Highway speed must suppress parking overlay even if PAS11 is nonzero", st1.showParkingOverlay)

        // 2. Driver flips left blinker while vehicle is in left blind spot -> conflict fires audio immediately!
        val st2 = engine.evaluate(
            telemetry = CommaArTelemetry(
                started = true,
                vEgoMps = 28.0,
                gear = "drive",
                leftBlinker = true,
                bsm = com.openradar.core.engine.ar.CommaArBsmState(available = true, stat = 2, indLeft = 1),
            ),
            commaConnected = true,
            settings = defaultSettings,
            nowMs = 1_200L,
        )
        assertTrue(st2.bsmLeftBlinkerConflict)
        assertTrue("Blinker conflict into occupied blind spot must fire BSM audio", st2.shouldTriggerBsmAudio)
        assertEquals("Blind spot left", st2.bsmAudioCallout)

        // 3. Reversing in parking lot (2 m/s): RCTA right + PAS11 active -> shows parking overlay & triggers RCTA audio!
        val st3 = engine.evaluate(
            telemetry = CommaArTelemetry(
                started = true,
                vEgoMps = 2.0,
                gear = "reverse",
                bsm = com.openradar.core.engine.ar.CommaArBsmState(available = true, stat = 2, rctaStat = 1, rctaRight = 2),
                parking = com.openradar.core.engine.ar.CommaArParkingState(available = true, option = 2, systemOn = 1, rc = 3, rearSound = 3),
            ),
            commaConnected = true,
            settings = defaultSettings,
            nowMs = 2_100L, // > 650ms after bsm_left & key changed -> fires immediately!
        )
        assertTrue("Reversing at low speed must auto-show PAS11 parking overlay", st3.showParkingOverlay)
        assertEquals(2, st3.bsmRctaRight)
        assertTrue("RCTA alert must trigger audio", st3.shouldTriggerBsmAudio)
        assertTrue(st3.bsmAudioIsRcta)
        assertEquals("Cross traffic right", st3.bsmAudioCallout)

        // 4. OEM Mobileye MFC / FCA11 emergency braking escalates immediately to CRITICAL CLOSING_FAST!
        val st4 = engine.evaluate(
            telemetry = CommaArTelemetry(
                started = true,
                vEgoMps = 22.0,
                gear = "drive",
                leads = listOf(CommaArLead(dRel = 14.0, yRel = 0.0, vRel = -6.0, prob = 0.95, radar = true)),
                mfc = com.openradar.core.engine.ar.CommaArMfcState(
                    available = true,
                    fcaStatus = 1,
                    fcaWarn = 2,
                    fcaCmdAct = true,
                    fcaTtcMs = 900,
                    fcaRelVelMps = -7.5,
                ),
            ),
            commaConnected = true,
            settings = defaultSettings,
            nowMs = 3_000L,
        )
        assertTrue(st4.mfcAvailable)
        assertTrue(st4.mfcFcaEmergencyBraking)
        assertNotNull("OEM FCA emergency braking must immediately escalate to activeAlert", st4.activeAlert)
        assertEquals(LeadAssistAlertKind.CLOSING_FAST, st4.activeAlert!!.kind)
        assertEquals(LeadAssistSeverity.CRITICAL, st4.activeAlert!!.severity)
    }
}
