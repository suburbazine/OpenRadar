package com.openradar.core.engine

import com.openradar.core.engine.ar.EfficientDetRawDecoder
import com.openradar.core.engine.ar.EmergencyStrobeDetector
import com.openradar.core.engine.ar.NightTaillightDetector
import com.openradar.core.engine.ar.TrackedEntityKind
import com.openradar.core.engine.ar.VehicleBoxConsolidator
import com.openradar.core.engine.ar.VisionNightEnhancer
import com.openradar.core.engine.ar.VisionRoi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class NightVehicleEnhancerTest {

    private fun packRgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    private fun drawRect(buf: IntArray, w: Int, h: Int, x0: Int, y0: Int, x1: Int, y1: Int, color: Int) {
        for (y in y0.coerceIn(0, h - 1)..y1.coerceIn(0, h - 1)) {
            val row = y * w
            for (x in x0.coerceIn(0, w - 1)..x1.coerceIn(0, w - 1)) {
                buf[row + x] = color
            }
        }
    }

    @Test
    fun nightAndDuskShadowLiftLutsAreMonotonicAndLiftDarkCarBodies() {
        val nightLut = VisionNightEnhancer.NIGHT_LIFT_LUT
        val duskLut = VisionNightEnhancer.DUSK_LIFT_LUT
        assertEquals(256, nightLut.size)
        assertEquals(256, duskLut.size)
        assertEquals(0, nightLut[0])
        assertEquals(255, nightLut[255])
        assertEquals(0, duskLut[0])
        assertEquals(255, duskLut[255])

        for (i in 1..255) {
            assertTrue("NIGHT_LIFT_LUT must be monotonic at $i", nightLut[i] >= nightLut[i - 1])
            assertTrue("DUSK_LIFT_LUT must be monotonic at $i", duskLut[i] >= duskLut[i - 1])
        }

        // Dark car silhouette pixels (RGB 25..45) receive ~2x shadow lift at night
        assertTrue("Expected ~2x lift for dark body v=25", nightLut[25] >= 48)
        assertTrue("Expected strong lift for mid-dark body v=40", nightLut[40] >= 72)
        // Noise floor (<= 8) stays quiet
        assertTrue("Expected dark noise floor suppressed at v=6", nightLut[6] <= 3)

        // Luma thresholds select appropriate LUT or daylight passthrough
        assertSame(nightLut, VisionNightEnhancer.selectLutForLuma(22))
        assertSame(duskLut, VisionNightEnhancer.selectLutForLuma(60))
        assertNull(VisionNightEnhancer.selectLutForLuma(110))
    }

    @Test
    fun horizonZoomRoiMapsDetectionsAccuratelyToFullFrame() {
        val roi = VisionRoi.HORIZON_ZOOM // x0=0.22, y0=0.28, w=0.56, h=0.50
        val raw = EfficientDetRawDecoder.DecodedDetection(
            classId = 2,
            score = 0.42f,
            x1 = 0.25f,
            y1 = 0.40f,
            x2 = 0.50f,
            y2 = 0.60f,
        )
        val mapped = roi.mapDetectionToFullFrame(raw)
        assertEquals(0.22f + 0.25f * 0.56f, mapped.x1, 1e-5f)
        assertEquals(0.28f + 0.40f * 0.50f, mapped.y1, 1e-5f)
        assertEquals(0.22f + 0.50f * 0.56f, mapped.x2, 1e-5f)
        assertEquals(0.28f + 0.60f * 0.50f, mapped.y2, 1e-5f)

        assertTrue(roi.coversPoint(0.50f, 0.52f))
        assertFalse(roi.coversPoint(0.10f, 0.55f))
        assertFalse(roi.coversPoint(0.50f, 0.12f))
    }

    @Test
    fun nightTaillightDetectorFindsDistantSymmetricPairAndConsumesThirdBrakeLight() {
        val w = 320
        val h = 320
        val frame = IntArray(w * h) { packRgb(10, 12, 14) }
        val crimsonHalo = packRgb(178, 42, 18)

        // Distant highway SUV at ~60m: left taillight x=124..127, right taillight x=136..139, y=166..170
        drawRect(frame, w, h, 124, 166, 127, 170, crimsonHalo)
        drawRect(frame, w, h, 136, 166, 139, 170, crimsonHalo)
        // 3rd high-mount center brake light (CHMSL) centered slightly above at x=131..132, y=158..159
        drawRect(frame, w, h, 131, 158, 132, 159, packRgb(165, 45, 22))

        val dets = NightTaillightDetector.detect(
            argb = frame,
            width = w,
            height = h,
            roi = VisionRoi.FULL,
            sourceAspectRatio = 800f / 480f,
        )

        assertEquals("Expected exactly 1 synthesized CAR from taillight pair + CHMSL", 1, dets.size)
        val car = dets.single()
        assertEquals(TrackedEntityKind.CAR, car.kind)
        assertEquals("3rd brake light should boost confidence to 0.44", 0.44f, car.conf, 1e-4f)
        assertTrue("Box x1=${car.x1} should hug left taillight", car.x1 in 0.36f..0.40f)
        assertTrue("Box x2=${car.x2} should hug right taillight", car.x2 in 0.43f..0.47f)
        assertTrue("Box y2=${car.y2} should project below taillights to road tire contact", car.y2 in 0.53f..0.60f)
    }

    @Test
    fun nightTaillightDetectorWorksOnHorizonZoomCropForVeryFarCar() {
        val w = 358
        val h = 192
        val frame = IntArray(w * h) { packRgb(8, 10, 12) }
        val dimCrimson = packRgb(138, 34, 16)

        // Very distant car (~95-105m) inside HORIZON_ZOOM (x=0.22..0.78, y=0.28..0.78):
        // Left & right taillights 10 px apart in zoom crop (~0.016 full-frame dx), at y_crop=92 (y_full=0.52)
        drawRect(frame, w, h, 170, 91, 172, 93, dimCrimson)
        drawRect(frame, w, h, 181, 91, 183, 93, dimCrimson)

        val dets = NightTaillightDetector.detect(
            argb = frame,
            width = w,
            height = h,
            roi = VisionRoi.HORIZON_ZOOM,
            sourceAspectRatio = 800f / 480f,
        )

        assertEquals("Expected distant zoom-crop taillight pair to be detected", 1, dets.size)
        val car = dets.single()
        val midX = (car.x1 + car.x2) * 0.5f
        val midY = (car.y1 + car.y2) * 0.5f
        assertTrue("Mapped full-frame midX=$midX should lie near center", midX in 0.47f..0.53f)
        assertTrue("Mapped full-frame midY=$midY should lie near horizon road band", midY in 0.49f..0.56f)
    }

    @Test
    fun nightTaillightDetectorRejectsHeadlightsBillboardsSingleDotsAndDedupesEfficientDetCars() {
        val w = 320
        val h = 320
        val frame = IntArray(w * h) { packRgb(10, 10, 12) }

        // 1. Oncoming bright white/warm headlights (must NOT trigger)
        drawRect(frame, w, h, 80, 170, 84, 174, packRgb(255, 245, 220))
        drawRect(frame, w, h, 96, 170, 100, 174, packRgb(235, 185, 95))

        // 2. Overhead red billboard pair above horizon y=0.35 (must NOT trigger)
        drawRect(frame, w, h, 220, 108, 226, 114, packRgb(200, 35, 20))
        drawRect(frame, w, h, 244, 108, 250, 114, packRgb(200, 35, 20))

        // 3. Single unpaired roadside crimson reflector (must NOT trigger)
        drawRect(frame, w, h, 260, 180, 264, 184, packRgb(180, 32, 16))

        // 4. Continuous horizontal red neon banner across gap (must NOT trigger)
        drawRect(frame, w, h, 140, 200, 175, 204, packRgb(185, 30, 15))

        val falseCheck = NightTaillightDetector.detect(frame, w, h, VisionRoi.FULL)
        assertTrue("Expected zero false positives on headlights/billboards/single dots/banners", falseCheck.isEmpty())

        // 5. Real taillight pair suppressed when EfficientDet already detected that vehicle
        drawRect(frame, w, h, 124, 172, 128, 176, packRgb(185, 38, 16))
        drawRect(frame, w, h, 140, 172, 144, 176, packRgb(185, 38, 16))
        val existingCar = EfficientDetRawDecoder.DecodedDetection(
            classId = 2,
            score = 0.62f,
            x1 = 0.37f,
            y1 = 0.49f,
            x2 = 0.47f,
            y2 = 0.60f,
        )
        val deduped = NightTaillightDetector.detect(
            argb = frame,
            width = w,
            height = h,
            roi = VisionRoi.FULL,
            existingVehicleBoxes = listOf(existingCar),
        )
        assertTrue("Taillight pair already covered by EfficientDet car must be deduplicated", deduped.isEmpty())
    }

    @Test
    fun nightTaillightDetectorPreventsCrossLanePhantomsBumperDuplicatesAndHoodGlare() {
        val w = 320
        val h = 320
        val frame = IntArray(w * h) { packRgb(10, 12, 14) }
        val crimson = packRgb(190, 35, 14)

        // 1. Cross-lane phantom test (mirrors or_fp6.png):
        // Distant horizon car at x=154, y=167 AND Sprinter van in right lane (x=176..204, y=158..188)
        // with left taillight at x=180, y=167 and right taillight at x=199, y=168.
        drawRect(frame, w, h, 152, 166, 155, 168, crimson)
        drawRect(frame, w, h, 179, 165, 182, 170, crimson)
        drawRect(frame, w, h, 198, 166, 201, 171, crimson)
        val existingVan = EfficientDetRawDecoder.DecodedDetection(
            classId = 5,
            score = 0.55f,
            x1 = 0.54f,
            y1 = 0.49f,
            x2 = 0.64f,
            y2 = 0.59f,
        )
        val noPhantom = NightTaillightDetector.detect(
            argb = frame,
            width = w,
            height = h,
            roi = VisionRoi.FULL,
            existingVehicleBoxes = listOf(existingVan),
        )
        assertTrue("Distant light must NEVER pair with an already-detected van's taillight", noPhantom.isEmpty())

        // 2. Bumper-reflector duplicate suppression + ego hood reflection rejection (mirrors or_fp2.png):
        val frame2 = IntArray(w * h) { packRgb(10, 12, 14) }
        // Main taillights at y=182 (y_norm=0.569)
        drawRect(frame2, w, h, 210, 180, 218, 185, crimson)
        drawRect(frame2, w, h, 238, 181, 246, 186, crimson)
        // Lower bumper reflectors of the exact same car at y=198 (y_norm=0.619)
        drawRect(frame2, w, h, 212, 197, 217, 200, crimson)
        drawRect(frame2, w, h, 239, 198, 244, 201, crimson)
        // Ego hood reflection at bottom y=260 (y_norm=0.812 > SCAN_MAX_Y_FULL=0.74)
        drawRect(frame2, w, h, 210, 258, 222, 263, crimson)
        drawRect(frame2, w, h, 238, 258, 250, 263, crimson)

        val singleCar = NightTaillightDetector.detect(frame2, w, h, VisionRoi.FULL, sourceAspectRatio = 800f / 480f)
        assertEquals("Main taillights + lower reflectors + hood glare must yield exactly 1 CAR", 1, singleCar.size)
    }

    @Test
    fun emergencyStrobeDetectorDetectsFireTruckRedWhiteAndRedOnlyWhileRejectingSteadyBrakes() {
        val w = 320
        val h = 320
        val darkBg = packRgb(12, 14, 18)
        val brightRed = packRgb(235, 38, 22)
        val brightWhite = packRgb(250, 248, 245)

        // 1. Fire truck flashing alternating Red <-> White while sweeping across adjacent highway cells at 78 mph
        val fireDetector = EmergencyStrobeDetector()
        var fireTriggered = false
        for (frameIdx in 0 until 6) {
            val buf = IntArray(w * h) { darkBg }
            val shiftX = frameIdx * 4 // Sweeps across cell boundary as ego approaches at 78 mph
            val color = if (frameIdx % 2 == 0) brightRed else brightWhite
            drawRect(buf, w, h, 140 + shiftX, 152, 158 + shiftX, 168, color)
            val res = fireDetector.analyzeArgb(buf, w, h, nowMs = 1_000L + frameIdx * 500L)
            if (res.emergencyVehicle) fireTriggered = true
        }
        assertTrue("Fire truck alternating Red<->White strobe must trigger emergencyVehicle", fireTriggered)

        // 2. Fire truck / EMS high-intensity Red-only strobe (ON/OFF/ON/OFF)
        val redOnlyDetector = EmergencyStrobeDetector()
        var redOnlyTriggered = false
        for (frameIdx in 0 until 6) {
            val buf = IntArray(w * h) { darkBg }
            if (frameIdx % 2 == 0) {
                drawRect(buf, w, h, 140, 152, 160, 168, brightRed)
            }
            val res = redOnlyDetector.analyzeArgb(buf, w, h, nowMs = 2_000L + frameIdx * 450L)
            if (res.emergencyVehicle) redOnlyTriggered = true
        }
        assertTrue("High-intensity flashing Red-only emergency lightbar must trigger emergencyVehicle", redOnlyTriggered)

        // 3. Steady red brake lights must NEVER trigger emergencyVehicle
        val brakeDetector = EmergencyStrobeDetector()
        var brakeFalse = false
        for (frameIdx in 0 until 6) {
            val buf = IntArray(w * h) { darkBg }
            drawRect(buf, w, h, 140, 152, 160, 168, brightRed)
            val res = brakeDetector.analyzeArgb(buf, w, h, nowMs = 3_000L + frameIdx * 450L)
            if (res.emergencyVehicle) brakeFalse = true
        }
        assertFalse("Steady red brake lights must NEVER false-trigger emergencyVehicle", brakeFalse)
    }

    @Test
    fun nightTaillightDetectorRecognizesFmvss108SemiTrailerAsSingleFullHeightTruck() {
        val w = 320
        val h = 320
        val crimson = packRgb(195, 36, 16)

        // 1. Standard 53-ft semi-trailer at ~40m: lower left/right bumper taillights + 5 FMVSS-108 upper roof lamps
        //    (left corner, 3 center ID lamps, right corner) -> must emit ONE full-height TRUCK, never a low CAR or 2 CARs!
        val frame1 = IntArray(w * h) { packRgb(10, 12, 14) }
        // Lower ICC bumper taillights at y=188..192 (y_norm=0.594), x=140..145 & x=174..179 (spanX=0.122)
        drawRect(frame1, w, h, 140, 188, 145, 192, crimson)
        drawRect(frame1, w, h, 174, 188, 179, 192, crimson)
        // Upper FMVSS-108 roofline ~2.9m higher (~y_norm = 0.594 - 0.122*1.667*1.15 = 0.36 -> y=115..117)
        drawRect(frame1, w, h, 140, 115, 142, 117, crimson) // Upper-left corner marker
        drawRect(frame1, w, h, 156, 115, 163, 117, crimson) // 3-lamp center ID bar
        drawRect(frame1, w, h, 177, 115, 179, 117, crimson) // Upper-right corner marker

        val semi1 = NightTaillightDetector.detect(frame1, w, h, VisionRoi.FULL, sourceAspectRatio = 800f / 480f)
        assertEquals("Semi-trailer with FMVSS-108 roof lights must emit exactly 1 entity", 1, semi1.size)
        val truck1 = semi1.single()
        assertEquals("Semi-trailer must be classified as TRUCK, not CAR", TrackedEntityKind.TRUCK, truck1.kind)
        assertTrue("Truck box top y1=${truck1.y1} must wrap upper roofline (<= 0.38)", truck1.y1 <= 0.38f)
        assertTrue("Truck box bottom y2=${truck1.y2} must reach road tire contact (>= 0.64)", truck1.y2 >= 0.64f)

        // 2. Semi-trailer ICC bumper with 4 co-linear red taillights/conspicuity blocks + roof lights -> ONE TRUCK (not 2 side-by-side CARs!)
        val frame2 = IntArray(w * h) { packRgb(10, 12, 14) }
        drawRect(frame2, w, h, 136, 192, 140, 196, crimson)
        drawRect(frame2, w, h, 150, 192, 154, 196, crimson)
        drawRect(frame2, w, h, 166, 192, 170, 196, crimson)
        drawRect(frame2, w, h, 180, 192, 184, 196, crimson)
        // Upper corner markers
        drawRect(frame2, w, h, 137, 112, 139, 114, crimson)
        drawRect(frame2, w, h, 181, 112, 183, 114, crimson)

        val semi2 = NightTaillightDetector.detect(frame2, w, h, VisionRoi.FULL, sourceAspectRatio = 800f / 480f)
        assertEquals("Multi-lamp ICC bumper + conspicuity tape must collapse into 1 TRUCK (not 2 CARs)", 1, semi2.size)
        val truck2 = semi2.single()
        assertEquals(TrackedEntityKind.TRUCK, truck2.kind)
        assertTrue("Collapsed truck box must span full left-to-right width", truck2.x1 <= 0.43f && truck2.x2 >= 0.57f)
        assertTrue("Collapsed truck box must wrap upper roofline", truck2.y1 <= 0.37f)
    }

    @Test
    fun vehicleBoxConsolidatorPreservesTallTruckAndMergesLowerCarAndSplitTrailer() {
        val aspect = 1344f / 760f

        // 1. Tall rear-view 13'6" semi-trailer (visualAspect = 0.52) + higher-scoring lower-bumper CAR grab -> 1 TRUCK!
        val fullSemi = EfficientDetRawDecoder.DecodedDetection(
            classId = VehicleBoxConsolidator.COCO_TRUCK,
            score = 0.42f,
            x1 = 0.44f,
            y1 = 0.24f,
            x2 = 0.57f,
            y2 = 0.68f, // bw=0.13, bh=0.44 -> visualAspect = 0.13*1.768/0.44 = 0.522!
        )
        val lowBumperCar = EfficientDetRawDecoder.DecodedDetection(
            classId = VehicleBoxConsolidator.COCO_CAR,
            score = 0.52f, // Scores higher than TRUCK on just the bottom bumper!
            x1 = 0.45f,
            y1 = 0.52f,
            x2 = 0.56f,
            y2 = 0.68f,
        )
        // Overlapping tractor cab fragment scored as CAR next to trailer
        val splitCab = EfficientDetRawDecoder.DecodedDetection(
            classId = VehicleBoxConsolidator.COCO_CAR,
            score = 0.40f,
            x1 = 0.39f,
            y1 = 0.46f,
            x2 = 0.49f,
            y2 = 0.66f,
        )
        val consolidated = VehicleBoxConsolidator.consolidate(
            detections = listOf(lowBumperCar, fullSemi, splitCab),
            scoreFloor = 0.34f,
            sourceAspectRatio = aspect,
        )
        assertEquals("Semi + lower-bumper CAR + overlapping cab must unify into 1 TRUCK", 1, consolidated.size)
        val unified = consolidated.single()
        assertEquals(VehicleBoxConsolidator.COCO_TRUCK, unified.classId)
        assertEquals(0.39f, unified.x1, 1e-4f)
        assertEquals(0.24f, unified.y1, 1e-4f)
        assertEquals(0.57f, unified.x2, 1e-4f)
        assertEquals(0.68f, unified.y2, 1e-4f)

        // 2. Distinct closer car driving right in front of the semi (car.y2 = 0.78 >> truck.y2 = 0.64) -> MUST stay 2 vehicles!
        val farSemi = fullSemi.copy(y2 = 0.64f)
        val closerCar = EfficientDetRawDecoder.DecodedDetection(
            classId = VehicleBoxConsolidator.COCO_CAR,
            score = 0.70f,
            x1 = 0.46f,
            y1 = 0.58f,
            x2 = 0.55f,
            y2 = 0.78f,
        )
        val separate = VehicleBoxConsolidator.consolidate(
            detections = listOf(farSemi, closerCar),
            scoreFloor = 0.34f,
            sourceAspectRatio = aspect,
        )
        assertEquals("Closer car driving in front of a semi must remain 2 separate vehicles", 2, separate.size)

        // 3. Low-conf left-edge dark shoulder/A-pillar shadow TRUCK (x1=0.0, score=0.38) & ego hood shadow -> REJECTED!
        val leftEdgeShadowTruck = EfficientDetRawDecoder.DecodedDetection(
            classId = VehicleBoxConsolidator.COCO_TRUCK,
            score = 0.38f,
            x1 = 0.0f,
            y1 = 0.38f,
            x2 = 0.24f,
            y2 = 0.84f,
        )
        val hoodShadowBox = EfficientDetRawDecoder.DecodedDetection(
            classId = VehicleBoxConsolidator.COCO_TRUCK,
            score = 0.62f,
            x1 = 0.15f,
            y1 = 0.74f,
            x2 = 0.55f,
            y2 = 0.96f,
        )
        assertFalse(
            "Low-conf left-edge shadow TRUCK must be rejected",
            VehicleBoxConsolidator.isPlausibleVehicleBox(leftEdgeShadowTruck, aspect),
        )
        assertFalse(
            "Ego hood/dashboard bottom shadow must be rejected",
            VehicleBoxConsolidator.isPlausibleVehicleBox(hoodShadowBox, aspect),
        )

        // 4. NightTaillightDetector must NOT promote a car pair to TRUCK from 2 stray red pixels above it
        //    or from a glowing red neon storefront column!
        val w = 320
        val h = 320
        val crimson = packRgb(195, 36, 16)
        val neonFrame = IntArray(w * h) { packRgb(10, 12, 14) }
        // Two red lights on left side + lit red storefront wall extending upward between them
        drawRect(neonFrame, w, h, 42, 184, 46, 188, crimson)
        drawRect(neonFrame, w, h, 68, 184, 72, 188, crimson)
        drawRect(neonFrame, w, h, 44, 140, 70, 178, crimson) // Continuous red neon storefront wall
        val neonRes = NightTaillightDetector.detect(neonFrame, w, h, VisionRoi.FULL, sourceAspectRatio = 800f / 480f)
        assertTrue(
            "Glowing red neon storefront column must NEVER be classified as TRUCK",
            neonRes.none { it.kind == TrackedEntityKind.TRUCK },
        )

        // 5. Row of 4 fluorescent orange construction traffic cones -> ZERO taillight detections!
        val coneFrame = IntArray(w * h) { packRgb(12, 14, 16) }
        val coneOrange = packRgb(225, 92, 20)
        drawRect(coneFrame, w, h, 118, 186, 122, 192, coneOrange)
        drawRect(coneFrame, w, h, 136, 186, 140, 192, coneOrange)
        drawRect(coneFrame, w, h, 154, 186, 158, 192, coneOrange)
        drawRect(coneFrame, w, h, 172, 186, 176, 192, coneOrange)
        val coneRes = NightTaillightDetector.detect(coneFrame, w, h, VisionRoi.FULL, sourceAspectRatio = 800f / 480f)
        assertTrue("Orange traffic cones must NEVER trigger NightTaillightDetector (got ${coneRes.size})", coneRes.isEmpty())

        // 6. Row of 4 horizon crimson dots with NO upper FMVSS-108 roof lights -> MUST NEVER synthesize TRUCK!
        val horizonDotsFrame = IntArray(w * h) { packRgb(10, 12, 14) }
        drawRect(horizonDotsFrame, w, h, 126, 172, 129, 175, crimson)
        drawRect(horizonDotsFrame, w, h, 140, 172, 143, 175, crimson)
        drawRect(horizonDotsFrame, w, h, 154, 172, 157, 175, crimson)
        drawRect(horizonDotsFrame, w, h, 168, 172, 171, 175, crimson)
        val horizonRes = NightTaillightDetector.detect(horizonDotsFrame, w, h, VisionRoi.FULL, sourceAspectRatio = 800f / 480f)
        assertTrue(
            "Horizon red dots without FMVSS-108 upper roof lights must NEVER synthesize a TRUCK box",
            horizonRes.none { it.kind == TrackedEntityKind.TRUCK },
        )
    }
}
