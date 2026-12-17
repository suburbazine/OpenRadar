package com.openradar.core.engine.ar

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Normalized full-frame Region of Interest (`[0..1] x [0..1]`) used for dual-scale vision inference:
 * - [FULL] scans the entire camera FOV (close cut-ins, traffic lights, stop signs, pedestrians, strobes).
 * - [HORIZON_ZOOM] zooms ~1.8x–2.0x (~3.6x pixel area) into the forward highway corridor so
 *   EfficientDet-Lite0 and [NightTaillightDetector] resolve distant vehicles 2–3x farther ahead.
 */
data class VisionRoi(
    val x0: Float,
    val y0: Float,
    val width: Float,
    val height: Float,
) {
    val x1: Float get() = (x0 + width).coerceIn(0f, 1f)
    val y1: Float get() = (y0 + height).coerceIn(0f, 1f)
    val isFullFrame: Boolean get() = x0 <= 0.001f && y0 <= 0.001f && width >= 0.999f && height >= 0.999f

    fun mapXToFullFrame(rx: Float): Float = (x0 + rx * width).coerceIn(0f, 1f)
    fun mapYToFullFrame(ry: Float): Float = (y0 + ry * height).coerceIn(0f, 1f)

    fun mapDetectionToFullFrame(det: EfficientDetRawDecoder.DecodedDetection): EfficientDetRawDecoder.DecodedDetection {
        if (isFullFrame) return det
        val fx1 = mapXToFullFrame(det.x1)
        val fy1 = mapYToFullFrame(det.y1)
        val fx2 = mapXToFullFrame(det.x2)
        val fy2 = mapYToFullFrame(det.y2)
        return det.copy(x1 = fx1, y1 = fy1, x2 = fx2, y2 = fy2)
    }

    /**
     * Returns true when a full-frame normalized point `(cx, cy)` lies inside this ROI (shrunk by
     * [edgeMargin] on non-full ROIs so objects barely clipped by the zoom crop are not falsely
     * marked as missed by the multi-entity tracker).
     */
    fun coversPoint(cx: Float, cy: Float, edgeMargin: Float = 0.025f): Boolean {
        if (isFullFrame) return true
        return cx in (x0 + edgeMargin)..(x1 - edgeMargin) &&
            cy in (y0 + edgeMargin)..(y1 - edgeMargin)
    }

    /**
     * Returns true when a full-frame normalized bounding box is clipped against the left, right,
     * or bottom crop boundary of a non-full ROI (such as [HORIZON_ZOOM]). Clipped zoom boxes have
     * a shifted centroid, shrunk width, and/or truncated tire bottom that cause alternating
     * full-box vs half-box depth and lateral-velocity oscillation when fused with [FULL] frames.
     */
    fun isBoxClippedByCropEdge(
        bx1: Float,
        by1: Float,
        bx2: Float,
        by2: Float,
        edgeMargin: Float = 0.012f,
    ): Boolean {
        if (isFullFrame) return false
        return bx1 <= (x0 + edgeMargin) ||
            bx2 >= (x1 - edgeMargin) ||
            by2 >= (y1 - edgeMargin)
    }

    /**
     * Returns true when a full-frame normalized box lies comfortably inside this ROI without
     * straddling its left, right, or bottom crop boundaries (used so straddling tracks coast
     * cleanly across [HORIZON_ZOOM] passes without accumulating false misses).
     */
    fun coversBox(
        bx1: Float,
        by1: Float,
        bx2: Float,
        by2: Float,
        edgeMargin: Float = 0.020f,
    ): Boolean {
        if (isFullFrame) return true
        val cy = (by1 + by2) * 0.5f
        return bx1 >= (x0 + edgeMargin) &&
            bx2 <= (x1 - edgeMargin) &&
            by2 <= (y1 - edgeMargin) &&
            cy >= (y0 + edgeMargin)
    }

    companion object {
        val FULL = VisionRoi(0f, 0f, 1f, 1f)

        /**
         * Centered forward highway horizon crop (`x = 0.22..0.78`, `y = 0.28..0.78`, ~16:9 native aspect
         * on 800x480 / 1344x760 frames): gives distant vehicles ~3.57x pixel area in EfficientDet's 320x320 input.
         */
        val HORIZON_ZOOM = VisionRoi(x0 = 0.22f, y0 = 0.28f, width = 0.56f, height = 0.50f)
    }
}

/**
 * Adaptive color-preserving night/dusk RGB shadow-lift LUTs for EfficientDet-Lite0.
 *
 * Comma's `camerad` intentionally under-exposes night video (~10–18% luma) to avoid motion blur and
 * headlight bloom. Daytime-trained EfficientDet-Lite0 loses dark car bodies in the shadows (`RGB 15..55`)
 * and misreads isolated taillights as traffic lights. Applying a monotonic gamma lift with a quiet dark
 * noise floor ONLY when copying into the TFLite input tensor lifts vehicle silhouettes ~2–3x while
 * leaving raw ARGB pixels untouched for chromatic traffic-light, strobe, and taillight classifiers.
 */
object VisionNightEnhancer {

    const val NIGHT_MAX_LUMA = 48
    const val DUSK_MAX_LUMA = 74

    /** Night shadow-lift LUT (`gamma = 0.62`, lifts dark car bodies ~2x without over-boosting retroreflective signs). */
    val NIGHT_LIFT_LUT: IntArray = IntArray(256) { v ->
        if (v <= 8) {
            (v * 3) / 8
        } else {
            val t = ((v - 8).toDouble() / 247.0).coerceIn(0.0, 1.0)
            (3.0 + 252.0 * t.pow(0.62)).roundToInt().coerceIn(0, 255)
        }
    }

    /** Gentle twilight/dusk shadow-lift LUT (`gamma = 0.74`, suppresses `<= 6`). */
    val DUSK_LIFT_LUT: IntArray = IntArray(256) { v ->
        if (v <= 6) {
            (v * 3) / 6
        } else {
            val t = ((v - 6).toDouble() / 249.0).coerceIn(0.0, 1.0)
            (3.0 + 252.0 * t.pow(0.74)).roundToInt().coerceIn(0, 255)
        }
    }

    /** Returns the active RGB shadow-lift LUT for [roadMeanLuma], or `null` for daylight passthrough. */
    fun selectLutForLuma(roadMeanLuma: Int): IntArray? = when {
        roadMeanLuma < NIGHT_MAX_LUMA -> NIGHT_LIFT_LUT
        roadMeanLuma <= DUSK_MAX_LUMA -> DUSK_LIFT_LUT
        else -> null
    }

    fun modeLabel(roadMeanLuma: Int): String = when {
        roadMeanLuma < NIGHT_MAX_LUMA -> "NIGHT"
        roadMeanLuma <= DUSK_MAX_LUMA -> "DUSK"
        else -> "DAY"
    }

    /**
     * Estimates mean BT.601 luma across the road-relevant band (`y_full = 0.25..0.90` on full-frame,
     * or the entire buffer on a horizon-zoom crop) using a fast strided probe (< 0.05 ms).
     */
    fun estimateRoadBandLuma(
        argb: IntArray,
        width: Int,
        height: Int,
        roi: VisionRoi = VisionRoi.FULL,
    ): Int {
        if (width <= 0 || height <= 0 || argb.size < width * height) return 0
        val yStart = if (roi.isFullFrame) (height * 0.25f).toInt().coerceIn(0, height - 1) else 0
        val yEnd = if (roi.isFullFrame) (height * 0.90f).toInt().coerceIn(yStart + 1, height) else height
        val strideY = max(1, (yEnd - yStart) / 16)
        val strideX = max(1, width / 16)
        var sum = 0L
        var count = 0
        var y = yStart
        while (y < yEnd) {
            val rowOff = y * width
            var x = 0
            while (x < width) {
                val px = argb[rowOff + x]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                sum += (r * 77 + g * 150 + b * 29) ushr 8
                count++
                x += strideX
            }
            y += strideY
        }
        return if (count > 0) (sum / count).toInt().coerceIn(0, 255) else 0
    }
}

/**
 * Lightweight nighttime symmetric taillight-pair detector (`< 0.6 ms` on Snapdragon 665).
 *
 * On pitch-black rural highways, distant vehicles (`45–115 m`) are nearly black silhouettes whose
 * crimson taillight pairs stand out cleanly at/below the horizon (`y_full = 0.45..0.83`).
 * Detects compact crimson blobs using the empirically calibrated Comma Four ISP signature, pairs
 * horizontally aligned symmetric left/right lamps (rejecting white/amber oncoming headlights,
 * overhead billboards, single roadside reflectors, and continuous neon banners), consumes optional
 * 3rd center high-mount brake lights, deduplicates against EfficientDet vehicle boxes, and emits
 * calibrated [RawEntityObservation] boxes into [MultiEntityTracker].
 */
object NightTaillightDetector {

    const val MAX_NIGHT_LUMA = 58
    private const val SCAN_MIN_X_FULL = 0.08f
    private const val SCAN_MAX_X_FULL = 0.92f
    private const val SCAN_MIN_Y_FULL = 0.485f
    private const val SCAN_MAX_Y_FULL = 0.74f
    private const val MAX_CANDIDATE_BLOBS = 48
    private const val MIN_PAIR_DX = 0.013f
    private const val MAX_PAIR_DX = 0.30f

    private data class RedBlob(
        val pixelCount: Int,
        val minPxX: Int,
        val maxPxX: Int,
        val minPxY: Int,
        val maxPxY: Int,
        val nx1: Float,
        val ny1: Float,
        val nx2: Float,
        val ny2: Float,
        val cx: Float,
        val cy: Float,
        val peakRedDelta: Int,
    ) {
        val bw: Float get() = (nx2 - nx1).coerceAtLeast(0f)
        val bh: Float get() = (ny2 - ny1).coerceAtLeast(0f)
    }

    /**
     * Empirical pure-crimson taillight halo/LED predicate for Comma Four night HEVC footage:
     * matches deep crimson LEDs & taillight halos while strictly rejecting fluorescent orange
     * traffic cones/barrels (`G` high relative to `B`), amber/yellow streetlights, and headlights.
     */
    fun isTaillightRedPixel(r: Int, g: Int, b: Int): Boolean {
        if (r < 120) return false
        val rg = r - g
        val rb = r - b
        if (rg < 68 || rb < 78) return false
        if (r * 100 < g * 265 || r * 100 < b * 240) return false
        return (g - b) * 3 <= rg
    }

    fun detect(
        argb: IntArray,
        width: Int,
        height: Int,
        roi: VisionRoi = VisionRoi.FULL,
        sourceAspectRatio: Float = 16f / 9f,
        existingVehicleBoxes: List<EfficientDetRawDecoder.DecodedDetection> = emptyList(),
        maxPairs: Int = 6,
    ): List<RawEntityObservation> {
        if (width < 32 || height < 32 || argb.size < width * height) return emptyList()
        if (roi.width <= 0.01f || roi.height <= 0.01f) return emptyList()

        // Intersect full-frame road taillight band with active ROI
        val sx0 = (((SCAN_MIN_X_FULL - roi.x0) / roi.width) * width).toInt().coerceIn(0, width)
        val sx1 = (((SCAN_MAX_X_FULL - roi.x0) / roi.width) * width).toInt().coerceIn(sx0, width)
        val sy0 = (((SCAN_MIN_Y_FULL - roi.y0) / roi.height) * height).toInt().coerceIn(0, height)
        val sy1 = (((SCAN_MAX_Y_FULL - roi.y0) / roi.height) * height).toInt().coerceIn(sy0, height)
        val scanW = sx1 - sx0
        val scanH = sy1 - sy0
        if (scanW < 8 || scanH < 8) return emptyList()

        // 1. Mark crimson pixels within the road horizon band
        val scanSize = scanW * scanH
        val redMask = ByteArray(scanSize)
        var totalRed = 0
        for (ry in 0 until scanH) {
            val srcRow = (sy0 + ry) * width + sx0
            val dstRow = ry * scanW
            for (rx in 0 until scanW) {
                val px = argb[srcRow + rx]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                if (isTaillightRedPixel(r, g, b)) {
                    redMask[dstRow + rx] = 1
                    totalRed++
                }
            }
        }
        if (totalRed < 4) return emptyList()

        // 2. Compact 2-pixel-radius flood-fill blob extraction (merges halo around bright blown-out LED core)
        val visited = ByteArray(scanSize)
        val stack = IntArray(min(scanSize, 2048))
        val blobs = ArrayList<RedBlob>(16)

        for (ry in 0 until scanH) {
            val rowOff = ry * scanW
            for (rx in 0 until scanW) {
                val startIdx = rowOff + rx
                if (redMask[startIdx].toInt() == 0 || visited[startIdx].toInt() != 0) continue

                visited[startIdx] = 1
                var sp = 0
                stack[sp++] = startIdx

                var count = 0
                var minX = rx
                var maxX = rx
                var minY = ry
                var maxY = ry
                var sumX = 0L
                var sumY = 0L
                var peakRedDelta = 0

                while (sp > 0) {
                    val idx = stack[--sp]
                    val cy = idx / scanW
                    val cx = idx - cy * scanW
                    count++
                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy
                    if (cy > maxY) maxY = cy
                    sumX += cx
                    sumY += cy

                    val px = argb[(sy0 + cy) * width + (sx0 + cx)]
                    val rd = ((px ushr 16) and 0xFF) - ((px ushr 8) and 0xFF)
                    if (rd > peakRedDelta) peakRedDelta = rd

                    val ny0 = max(0, cy - 2)
                    val ny1 = min(scanH - 1, cy + 2)
                    val nx0 = max(0, cx - 2)
                    val nx1 = min(scanW - 1, cx + 2)
                    for (ny in ny0..ny1) {
                        val nRow = ny * scanW
                        for (nx in nx0..nx1) {
                            val nIdx = nRow + nx
                            if (redMask[nIdx].toInt() != 0 && visited[nIdx].toInt() == 0) {
                                visited[nIdx] = 1
                                if (sp < stack.size) {
                                    stack[sp++] = nIdx
                                }
                            }
                        }
                    }
                }

                if (count < 2) continue
                val pxMinX = sx0 + minX
                val pxMaxX = sx0 + maxX
                val pxMinY = sy0 + minY
                val pxMaxY = sy0 + maxY
                val nx1 = roi.mapXToFullFrame(pxMinX.toFloat() / width.toFloat())
                val nx2 = roi.mapXToFullFrame((pxMaxX + 1).toFloat() / width.toFloat())
                val ny1 = roi.mapYToFullFrame(pxMinY.toFloat() / height.toFloat())
                val ny2 = roi.mapYToFullFrame((pxMaxY + 1).toFloat() / height.toFloat())
                val bw = nx2 - nx1
                val bh = ny2 - ny1

                // Reject large red signs/glare and thin horizontal billboard border streaks
                if (bw > 0.085f || bh > 0.10f) continue
                if (bw > max(0.020f, bh * 3.8f)) continue

                val ncx = roi.mapXToFullFrame(((sx0 + sumX.toFloat() / count.toFloat()) + 0.5f) / width.toFloat())
                val ncy = roi.mapYToFullFrame(((sy0 + sumY.toFloat() / count.toFloat()) + 0.5f) / height.toFloat())

                // Exclude crimson blobs that already belong to an EfficientDet vehicle box BEFORE pairing,
                // preventing an already-tracked car's single taillight from pairing across lanes with a distant light.
                val insideExistingVehicle = existingVehicleBoxes.any { veh ->
                    ncx in (veh.x1 - 0.015f)..(veh.x2 + 0.015f) &&
                        ncy in (veh.y1 - 0.015f)..(veh.y2 + 0.015f)
                }
                if (insideExistingVehicle) continue

                blobs.add(
                    RedBlob(
                        pixelCount = count,
                        minPxX = pxMinX,
                        maxPxX = pxMaxX,
                        minPxY = pxMinY,
                        maxPxY = pxMaxY,
                        nx1 = nx1,
                        ny1 = ny1,
                        nx2 = nx2,
                        ny2 = ny2,
                        cx = ncx,
                        cy = ncy,
                        peakRedDelta = peakRedDelta,
                    ),
                )
                if (blobs.size >= MAX_CANDIDATE_BLOBS) break
            }
            if (blobs.size >= MAX_CANDIDATE_BLOBS) break
        }

        if (blobs.size < 2) return emptyList()

        // 3. Score and greedily match horizontally symmetric left/right taillight pairs
        data class CandidatePair(val leftIdx: Int, val rightIdx: Int, val dx: Float, val score: Float)
        val candidates = ArrayList<CandidatePair>(16)

        for (i in 0 until blobs.size) {
            for (j in (i + 1) until blobs.size) {
                val leftIdx: Int
                val rightIdx: Int
                if (blobs[i].cx <= blobs[j].cx) {
                    leftIdx = i; rightIdx = j
                } else {
                    leftIdx = j; rightIdx = i
                }
                val a = blobs[leftIdx]
                val b = blobs[rightIdx]

                // Must be two distinct horizontally separated lamps
                if (b.nx1 <= a.nx2) continue
                val dx = b.cx - a.cx
                val tailY = (a.cy + b.cy) * 0.5f
                // Perspective-depth width ceiling: vehicles near the horizon cannot span huge screen width
                val maxAllowedDx = (0.042f + (tailY - 0.50f).coerceAtLeast(0f) * 1.45f).coerceIn(0.042f, MAX_PAIR_DX)
                if (dx !in MIN_PAIR_DX..maxAllowedDx) continue

                val dy = abs(b.cy - a.cy)
                if (dy > max(0.012f, dx * 0.22f)) continue

                // Symmetry in area and height (same vehicle's left & right lamps)
                val minCnt = min(a.pixelCount, b.pixelCount).coerceAtLeast(1)
                val maxCnt = max(a.pixelCount, b.pixelCount)
                val areaRatio = maxCnt.toFloat() / minCnt.toFloat()
                if (areaRatio > 4.0f) continue

                val minH = min(a.bh, b.bh).coerceAtLeast(0.002f)
                val maxH = max(a.bh, b.bh)
                if (maxH > max(0.016f, minH * 3.0f)) continue

                // Reject oversized adjacent red neon signs barely separated by a gap
                if (a.bw > dx * 0.65f || b.bw > dx * 0.65f) continue
                if (maxH > max(0.026f, dx * 1.0f)) continue

                // Reject cross-vehicle mismatches where a 3rd same-height crimson lamp sits right in the middle
                val midMinX = a.cx + dx * 0.22f
                val midMaxX = b.cx - dx * 0.22f
                val maxSameRowDy = max(0.010f, dx * 0.16f)
                var hasInteriorLamp = false
                for (k in blobs.indices) {
                    if (k == leftIdx || k == rightIdx) continue
                    val mid = blobs[k]
                    if (mid.cx in midMinX..midMaxX && abs(mid.cy - tailY) <= maxSameRowDy) {
                        hasInteriorLamp = true
                        break
                    }
                }
                if (hasInteriorLamp) continue

                // Reject continuous red horizontal banners by checking interior gap is mostly non-crimson
                val gapStart = a.maxPxX + 1
                val gapEnd = b.minPxX - 1
                if (gapEnd > gapStart + 1) {
                    val midPyY = (((a.minPxY + a.maxPxY + b.minPxY + b.maxPxY) / 4)).coerceIn(0, height - 1)
                    val samples = min(8, gapEnd - gapStart + 1)
                    var gapRed = 0
                    for (s in 0 until samples) {
                        val gx = gapStart + ((s * (gapEnd - gapStart)) / max(1, samples - 1))
                        val gpx = argb[midPyY * width + gx]
                        if (isTaillightRedPixel((gpx ushr 16) and 0xFF, (gpx ushr 8) and 0xFF, gpx and 0xFF)) {
                            gapRed++
                        }
                    }
                    if (gapRed * 10 >= samples * 6) continue
                }

                // Prefer horizontally tight, same-scanline, area-matched pairs (never reward huge cross-lane dx)
                val alignPenalty = dy * 40.0f + dx * 12.0f
                val sizePenalty = (areaRatio - 1.0f) * 0.45f
                val rednessBonus = -((a.peakRedDelta + b.peakRedDelta) / 450f)
                candidates.add(CandidatePair(leftIdx, rightIdx, dx, alignPenalty + sizePenalty + rednessBonus))
            }
        }

        if (candidates.isEmpty()) return emptyList()
        candidates.sortBy { it.score }

        val safeAspect = if (sourceAspectRatio.isFinite() && sourceAspectRatio in 0.8f..3.0f) {
            sourceAspectRatio
        } else {
            16f / 9f
        }
        val used = BooleanArray(blobs.size)
        val results = ArrayList<RawEntityObservation>(min(maxPairs, candidates.size))

        // 3b. Collapse co-linear US FMVSS-108 semi-trailer ICC bumper rows (3+ red lamps / conspicuity tape
        // blocks across a single truck rear bar) into ONE unified TRUCK instead of splitting into 2-3 CARs!
        val rowOrder = blobs.indices.sortedByDescending { blobs[it].cy }
        for (seedIdx in rowOrder) {
            if (used[seedIdx] || results.size >= maxPairs) continue
            val seed = blobs[seedIdx]
            val maxRowSpan = (0.048f + (seed.cy - 0.50f).coerceAtLeast(0f) * 1.65f).coerceIn(0.048f, MAX_PAIR_DX)
            val rowDyTol = max(0.014f, maxRowSpan * 0.14f)
            val rowCandidates = blobs.indices
                .filter { idx -> !used[idx] && abs(blobs[idx].cy - seed.cy) <= rowDyTol }
                .sortedBy { blobs[it].cx }
            if (rowCandidates.size < 3) continue

            // Build contiguous tight cluster around seedIdx (every adjacent gap fits inside one 2.55m trailer bar)
            val seedPos = rowCandidates.indexOf(seedIdx)
            if (seedPos < 0) continue
            val maxGap = max(0.028f, maxRowSpan * 0.45f)
            var leftPos = seedPos
            while (leftPos > 0) {
                val gap = blobs[rowCandidates[leftPos]].cx - blobs[rowCandidates[leftPos - 1]].cx
                val nextSpan = blobs[rowCandidates[seedPos]].nx2 - blobs[rowCandidates[leftPos - 1]].nx1
                if (gap <= maxGap && nextSpan <= maxRowSpan) leftPos-- else break
            }
            var rightPos = seedPos
            while (rightPos < rowCandidates.lastIndex) {
                val gap = blobs[rowCandidates[rightPos + 1]].cx - blobs[rowCandidates[rightPos]].cx
                val nextSpan = blobs[rowCandidates[rightPos + 1]].nx2 - blobs[rowCandidates[leftPos]].nx1
                if (gap <= maxGap && nextSpan <= maxRowSpan) rightPos++ else break
            }
            val cluster = rowCandidates.subList(leftPos, rightPos + 1)
            if (cluster.size < 3) continue

            val leftBlob = blobs[cluster.first()]
            val rightBlob = blobs[cluster.last()]
            val rowSpanX = (rightBlob.nx2 - leftBlob.nx1).coerceAtLeast(0.01f)
            if (rowSpanX < 0.024f || rowSpanX > maxRowSpan) continue
            val rowTailY = cluster.map { blobs[it].cy }.average().toFloat()

            val roofY = scanUpperTruckRoofMarkers(
                argb = argb,
                width = width,
                height = height,
                roi = roi,
                leftXNorm = leftBlob.nx1,
                rightXNorm = rightBlob.nx2,
                tailYNorm = rowTailY,
                safeAspect = safeAspect,
            )
            // ALWAYS require confirmed FMVSS-108 upper roof clearance lights before synthesizing
            // a tall TRUCK box from a row of horizon red dots — prevents rows of traffic cones,
            // commercial strip lights, or multi-car distant taillights from hallucinating a TRUCK
            // over empty sky!
            if (roofY == null) continue

            for (idx in cluster) used[idx] = true
            val boxX1 = (leftBlob.nx1 - rowSpanX * 0.08f).coerceIn(0f, 1f)
            val boxX2 = (rightBlob.nx2 + rowSpanX * 0.08f).coerceIn(boxX1 + 0.020f, 1f)
            val truckW = boxX2 - boxX1
            val defaultTruckH = truckW * safeAspect * 1.42f
            val boxY1 = if (roofY != null) {
                min(roofY - truckW * safeAspect * 0.10f, rowTailY - defaultTruckH * 0.72f).coerceIn(0f, 0.90f)
            } else {
                (rowTailY - defaultTruckH * 0.78f).coerceIn(0f, 0.90f)
            }
            val boxY2 = (rowTailY + truckW * safeAspect * 0.44f).coerceIn(boxY1 + 0.028f, 0.96f)

            // Consume any additional upper/side marker blobs that fall inside this unified truck envelope
            for (k in blobs.indices) {
                if (!used[k]) {
                    val b2 = blobs[k]
                    if (b2.cx in (boxX1 - 0.015f)..(boxX2 + 0.015f) && b2.cy in (boxY1 - 0.02f)..(boxY2 + 0.02f)) {
                        used[k] = true
                    }
                }
            }

            val midX = (boxX1 + boxX2) * 0.5f
            val alreadyCovered = existingVehicleBoxes.any { veh ->
                val inside = midX in (veh.x1 - 0.02f)..(veh.x2 + 0.02f) &&
                    rowTailY in (veh.y1 - 0.02f)..(veh.y2 + 0.02f)
                inside || boxIoU(boxX1, boxY1, boxX2, boxY2, veh.x1, veh.y1, veh.x2, veh.y2) >= 0.16f
            }
            if (alreadyCovered) continue

            val duplicate = results.any { prev ->
                val horizOverlap = (min(boxX2, prev.x2) - max(boxX1, prev.x1)).coerceAtLeast(0f)
                val minW = min(boxX2 - boxX1, prev.x2 - prev.x1).coerceAtLeast(1e-4f)
                boxIoU(boxX1, boxY1, boxX2, boxY2, prev.x1, prev.y1, prev.x2, prev.y2) >= 0.15f ||
                    ((horizOverlap / minW) >= 0.45f && rowTailY in (prev.y1 - 0.04f)..(prev.y2 + 0.04f))
            }
            if (duplicate) continue

            results.add(
                RawEntityObservation(
                    kind = TrackedEntityKind.TRUCK,
                    conf = 0.45f,
                    x1 = boxX1,
                    y1 = boxY1,
                    x2 = boxX2,
                    y2 = boxY2,
                    isSyntheticTaillight = true,
                ),
            )
        }

        for (cand in candidates) {
            if (used[cand.leftIdx] || used[cand.rightIdx]) continue
            used[cand.leftIdx] = true
            used[cand.rightIdx] = true

            val a = blobs[cand.leftIdx]
            val b = blobs[cand.rightIdx]
            val tailY = (a.cy + b.cy) * 0.5f
            val spanX = max(b.nx2 - a.nx1, cand.dx)

            // Check for mandatory FMVSS-108 semi-trailer upper roof clearance / ID lights directly above the pair
            val truckRoofY = scanUpperTruckRoofMarkers(
                argb = argb,
                width = width,
                height = height,
                roi = roi,
                leftXNorm = a.nx1,
                rightXNorm = b.nx2,
                tailYNorm = tailY,
                safeAspect = safeAspect,
            )

            // Check for optional 3rd center high-mount brake light (CHMSL) centered slightly above the pair
            var hasThirdBrakeLight = false
            if (truckRoofY == null) {
                for (k in blobs.indices) {
                    if (used[k]) continue
                    val c = blobs[k]
                    if (c.cx in a.cx..b.cx && c.cy in (tailY - cand.dx * 1.10f)..(tailY - cand.dx * 0.08f)) {
                        used[k] = true
                        hasThirdBrakeLight = true
                        break
                    }
                }
            }

            // Synthesize calibrated rear-view vehicle bounding box (full trailer roof-to-road for TRUCK,
            // standard car proportions for CAR)
            val isTruck = truckRoofY != null
            val boxX1 = (a.nx1 - spanX * (if (isTruck) 0.08f else 0.10f)).coerceIn(0f, 1f)
            val boxX2 = (b.nx2 + spanX * (if (isTruck) 0.08f else 0.10f)).coerceIn(boxX1 + 0.014f, 1f)
            val boxW = boxX2 - boxX1
            val boxY1: Float
            val boxY2: Float
            if (isTruck) {
                val defaultTruckH = boxW * safeAspect * 1.42f
                boxY1 = min(truckRoofY!! - boxW * safeAspect * 0.10f, tailY - defaultTruckH * 0.72f).coerceIn(0f, 0.90f)
                boxY2 = (tailY + boxW * safeAspect * 0.44f).coerceIn(boxY1 + 0.026f, 0.96f)
                // Consume any remaining upper roof/side red marker blobs inside this truck envelope
                for (k in blobs.indices) {
                    if (!used[k]) {
                        val c = blobs[k]
                        if (c.cx in (boxX1 - 0.015f)..(boxX2 + 0.015f) && c.cy in (boxY1 - 0.02f)..(boxY2 + 0.02f)) {
                            used[k] = true
                        }
                    }
                }
            } else {
                val vehH = boxW * safeAspect * 0.78f
                boxY1 = (tailY - vehH * 0.45f).coerceIn(0f, 0.94f)
                boxY2 = (tailY + vehH * 0.55f).coerceIn(boxY1 + 0.018f, 0.96f)
            }

            // Deduplicate against vehicles already detected by EfficientDet-Lite0 on this frame
            val midX = (boxX1 + boxX2) * 0.5f
            val alreadyCovered = existingVehicleBoxes.any { veh ->
                val inside = midX in (veh.x1 - 0.02f)..(veh.x2 + 0.02f) &&
                    tailY in (veh.y1 - 0.02f)..(veh.y2 + 0.02f)
                inside || boxIoU(boxX1, boxY1, boxX2, boxY2, veh.x1, veh.y1, veh.x2, veh.y2) >= 0.16f
            }
            if (alreadyCovered) continue

            // Deduplicate against previously accepted taillight pairs (suppresses lower bumper-reflector
            // duplicates AND upper trailer marker duplicates on the same semi-truck)
            val duplicateTaillightBox = results.any { prev ->
                val horizOverlap = (min(boxX2, prev.x2) - max(boxX1, prev.x1)).coerceAtLeast(0f)
                val minW = min(boxX2 - boxX1, prev.x2 - prev.x1).coerceAtLeast(1e-4f)
                val maxH = max(boxY2 - boxY1, prev.y2 - prev.y1)
                val vCenterDist = abs(((boxY1 + boxY2) * 0.5f) - ((prev.y1 + prev.y2) * 0.5f))
                val insideTallTruck = prev.kind == TrackedEntityKind.TRUCK &&
                    (horizOverlap / minW) >= 0.35f &&
                    tailY in (prev.y1 - 0.04f)..(prev.y2 + 0.04f)
                insideTallTruck ||
                    boxIoU(boxX1, boxY1, boxX2, boxY2, prev.x1, prev.y1, prev.x2, prev.y2) >= 0.15f ||
                    ((horizOverlap / minW) >= 0.50f && vCenterDist <= maxH * 1.25f)
            }
            if (duplicateTaillightBox) continue

            // If this newly-found TRUCK envelope subsumes a smaller CAR already emitted from lower lamps,
            // replace the smaller CAR with the full TRUCK!
            if (isTruck) {
                results.removeAll { prev ->
                    prev.kind == TrackedEntityKind.CAR &&
                        (min(boxX2, prev.x2) - max(boxX1, prev.x1)).coerceAtLeast(0f) /
                        min(boxX2 - boxX1, prev.x2 - prev.x1).coerceAtLeast(1e-4f) >= 0.45f &&
                        ((prev.y1 + prev.y2) * 0.5f) in (boxY1 - 0.03f)..(boxY2 + 0.03f)
                }
            }

            results.add(
                RawEntityObservation(
                    kind = if (isTruck) TrackedEntityKind.TRUCK else TrackedEntityKind.CAR,
                    conf = when {
                        isTruck -> 0.45f
                        hasThirdBrakeLight -> 0.44f
                        else -> 0.38f
                    },
                    x1 = boxX1,
                    y1 = boxY1,
                    x2 = boxX2,
                    y2 = boxY2,
                    isSyntheticTaillight = true,
                ),
            )
            if (results.size >= maxPairs) break
        }

        return results
    }

    /**
     * Scans directly above a lower rear taillight pair `(leftXNorm..rightXNorm, tailYNorm)` for
     * mandatory US FMVSS-108 semi-trailer / box-truck upper roof clearance & 3-lamp center ID markers.
     *
     * Strictly distinguishes a semi's high roofline (`0.72..1.65 * spanX * aspect` above bumper with
     * >= 2 distinct horizontally separated red clusters or a wide center 3-lamp ID cluster) from a
     * passenger car's single low CHMSL (`0.15..0.55 * spanX * aspect`).
     *
     * Returns the full-frame normalized Y coordinate of the detected roofline, or `null` if not a truck.
     */
    private fun scanUpperTruckRoofMarkers(
        argb: IntArray,
        width: Int,
        height: Int,
        roi: VisionRoi,
        leftXNorm: Float,
        rightXNorm: Float,
        tailYNorm: Float,
        safeAspect: Float,
    ): Float? {
        val spanX = (rightXNorm - leftXNorm).coerceAtLeast(0.012f)
        val expectedSpanY = spanX * safeAspect
        // FMVSS-108 trailer roofline sits ~2.0–4.0 m above bumper taillights (~0.72..1.68 * visual width)
        val roofMinYFull = (tailYNorm - expectedSpanY * 1.68f).coerceAtLeast(roi.y0 + 0.005f)
        val roofMaxYFull = (tailYNorm - expectedSpanY * 0.72f).coerceAtMost(tailYNorm - 0.018f)
        if (roofMaxYFull <= roofMinYFull + 0.010f) return null

        val roofMinXFull = (leftXNorm - spanX * 0.14f).coerceAtLeast(roi.x0)
        val roofMaxXFull = (rightXNorm + spanX * 0.14f).coerceAtMost(roi.x1)
        if (roofMaxXFull <= roofMinXFull + 0.010f) return null

        val rx0 = (((roofMinXFull - roi.x0) / roi.width) * width).toInt().coerceIn(0, width - 1)
        val rx1 = (((roofMaxXFull - roi.x0) / roi.width) * width).toInt().coerceIn(rx0 + 1, width)
        val ry0 = (((roofMinYFull - roi.y0) / roi.height) * height).toInt().coerceIn(0, height - 1)
        val ry1 = (((roofMaxYFull - roi.y0) / roi.height) * height).toInt().coerceIn(ry0 + 1, height)
        val sw = rx1 - rx0
        val sh = ry1 - ry0
        if (sw < 6 || sh < 4) return null

        // Count red marker pixels per row and detect distinct horizontal marker clusters on the peak roofline
        val rowRedCounts = IntArray(sh)
        var totalRed = 0
        for (y in 0 until sh) {
            val rowOff = (ry0 + y) * width + rx0
            var c = 0
            for (x in 0 until sw) {
                val px = argb[rowOff + x]
                if (isTaillightRedPixel((px ushr 16) and 0xFF, (px ushr 8) and 0xFF, px and 0xFF)) {
                    c++
                }
            }
            rowRedCounts[y] = c
            totalRed += c
        }
        if (totalRed < 4) return null

        // Reject giant solid red signs/banners directly behind the vehicle
        if (totalRed * 10 > sw * sh * 3) return null

        // Find the 3-row horizontal band with the strongest marker presence (roofline)
        var bestBandY = -1
        var bestBandCount = 0
        for (y in 0 until sh) {
            val c = rowRedCounts[y] +
                (if (y > 0) rowRedCounts[y - 1] else 0) +
                (if (y + 1 < sh) rowRedCounts[y + 1] else 0)
            if (c > bestBandCount) {
                bestBandCount = c
                bestBandY = y
            }
        }
        if (bestBandY < 0 || bestBandCount < 4) return null

        // Reject vertically tall glowing red signs/storefronts spanning most of the search height:
        // real FMVSS-108 trailer roof markers form a crisp horizontal bar over a dark trailer rear face!
        var activeRedRows = 0
        for (y in 0 until sh) {
            if (rowRedCounts[y] >= 2) activeRedRows++
        }
        if (sh >= 8 && activeRedRows * 10 > sh * 5) return null

        // Verify the trailer rear face strictly between the roof markers and lower taillights is mostly dark
        // (rejects brightly lit commercial strips, storefronts, traffic signal clusters, and vertical neon columns!).
        val roofYFull = roi.mapYToFullFrame((ry0 + bestBandY + 0.5f) / height.toFloat())
        val gapY0Full = roofYFull + (tailYNorm - roofYFull) * 0.25f
        val gapY1Full = roofYFull + (tailYNorm - roofYFull) * 0.75f
        val gy0 = (((gapY0Full - roi.y0) / roi.height) * height).toInt().coerceIn(0, height - 1)
        val gy1 = (((gapY1Full - roi.y0) / roi.height) * height).toInt().coerceIn(gy0, height)
        if (gy1 > gy0 + 2) {
            var midRed = 0
            var midBright = 0
            var midLumaSum = 0L
            val midArea = (gy1 - gy0) * sw
            for (y in gy0 until gy1) {
                val rowOff = y * width + rx0
                for (x in 0 until sw) {
                    val px = argb[rowOff + x]
                    val r = (px ushr 16) and 0xFF
                    val g = (px ushr 8) and 0xFF
                    val b = px and 0xFF
                    val luma = (77 * r + 150 * g + 29 * b) ushr 8
                    midLumaSum += luma
                    if (luma >= 140) midBright++
                    if (isTaillightRedPixel(r, g, b)) {
                        midRed++
                    }
                }
            }
            if (midArea > 0) {
                if (midRed * 100 > midArea * 12) return null
                if (midBright * 100 > midArea * 14) return null
                if ((midLumaSum / midArea) > 68L) return null
            }
        }

        // Project that roofline band onto X columns to count distinct marker lamps & horizontal span
        val bandY0 = max(0, bestBandY - 2)
        val bandY1 = min(sh - 1, bestBandY + 2)
        val colHasRed = BooleanArray(sw)
        for (y in bandY0..bandY1) {
            val rowOff = (ry0 + y) * width + rx0
            for (x in 0 until sw) {
                val px = argb[rowOff + x]
                if (isTaillightRedPixel((px ushr 16) and 0xFF, (px ushr 8) and 0xFF, px and 0xFF)) {
                    colHasRed[x] = true
                }
            }
        }

        // Count distinct horizontal lamp runs (allowing 1 px gap inside a single lamp)
        var clusterCount = 0
        var firstRedCol = -1
        var lastRedCol = -1
        var runLen = 0
        var gapLen = 99
        var maxRunLen = 0
        for (x in 0 until sw) {
            if (colHasRed[x]) {
                if (firstRedCol < 0) firstRedCol = x
                lastRedCol = x
                if (gapLen > 1) {
                    clusterCount++
                    runLen = 1
                } else {
                    runLen++
                }
                if (runLen > maxRunLen) maxRunLen = runLen
                gapLen = 0
            } else {
                gapLen++
            }
        }
        if (firstRedCol < 0) return null
        val roofSpanFrac = (lastRedCol - firstRedCol + 1).toFloat() / sw.toFloat()
        // Reject a single continuous neon bar spanning > 60% of the roofline with 1 giant run
        if (clusterCount == 1 && maxRunLen.toFloat() / sw.toFloat() > 0.55f) return null

        // Signature FMVSS-108 match:
        // 1) >= 2 distinct red lamps along the roofline (upper-left + upper-right corners, or corner + center ID bar), OR
        // 2) Merged 3-lamp center ID cluster at high roof height centered within middle 45% of trailer width (span 0.14..0.48)
        val centerCol = (firstRedCol + lastRedCol) * 0.5f / sw.toFloat()
        val isMultiMarkerRoof = clusterCount >= 2 && roofSpanFrac >= 0.16f
        val isCenterIdBar = clusterCount == 1 && bestBandCount >= 4 &&
            centerCol in 0.28f..0.72f && roofSpanFrac in 0.14f..0.48f
        if (!isMultiMarkerRoof && !isCenterIdBar) return null

        return roi.mapYToFullFrame((ry0 + bestBandY + 0.5f) / height.toFloat())
    }

    private fun boxIoU(
        ax1: Float, ay1: Float, ax2: Float, ay2: Float,
        bx1: Float, by1: Float, bx2: Float, by2: Float,
    ): Float {
        val ix1 = max(ax1, bx1)
        val iy1 = max(ay1, by1)
        val ix2 = min(ax2, bx2)
        val iy2 = min(ay2, by2)
        val iw = (ix2 - ix1).coerceAtLeast(0f)
        val ih = (iy2 - iy1).coerceAtLeast(0f)
        val inter = iw * ih
        if (inter <= 0f) return 0f
        val areaA = (ax2 - ax1).coerceAtLeast(0f) * (ay2 - ay1).coerceAtLeast(0f)
        val areaB = (bx2 - bx1).coerceAtLeast(0f) * (by2 - by1).coerceAtLeast(0f)
        val union = areaA + areaB - inter
        return if (union > 1e-6f) inter / union else 0f
    }
}

/**
 * Consolidates raw EfficientDet-Lite0 motor-vehicle detections so semi-trucks + 53-ft trailers are
 * preserved as ONE unified `TRUCK` (or `BUS`) box rather than being rejected as narrow signs, grabbed
 * down low as a `CAR`, or fragmented into multiple overlapping `CAR`/`TRUCK` pieces.
 */
object VehicleBoxConsolidator {

    const val COCO_CAR = 2
    const val COCO_MOTORCYCLE = 3
    const val COCO_BUS = 5
    const val COCO_TRUCK = 7

    fun isHeavyVehicle(classId: Int): Boolean = classId == COCO_TRUCK || classId == COCO_BUS

    fun isMotorVehicle(classId: Int): Boolean =
        classId == COCO_CAR || classId == COCO_TRUCK || classId == COCO_BUS || classId == COCO_MOTORCYCLE

    fun isPlausibleVehicleBox(
        det: EfficientDetRawDecoder.DecodedDetection,
        sourceAspectRatio: Float,
    ): Boolean {
        val bw = (det.x2 - det.x1).coerceAtLeast(0f)
        val bh = (det.y2 - det.y1).coerceAtLeast(0f)
        val boxArea = bw * bh
        if (det.y2 < 0.46f || det.y1 >= 0.86f || boxArea < 0.00022f) return false
        if (bw < 0.014f || bh < 0.018f) return false
        // Reject dark ego-hood / dashboard / windshield-bottom shadow boxes
        if (det.y1 >= 0.72f && det.y2 >= 0.92f) return false
        if (det.classId == COCO_MOTORCYCLE) return true
        // Suppress low-confidence frame-edge dark-shoulder / A-pillar / rain shadow false TRUCKs & huge dark blobs
        if (isHeavyVehicle(det.classId)) {
            val clippedOuterEdge = det.x1 <= 0.025f || det.x2 >= 0.975f
            if (clippedOuterEdge && det.score < 0.48f) return false
            if (boxArea > 0.36f && det.score < 0.52f) return false
        } else if (boxArea > 0.42f && det.score < 0.50f) {
            return false
        }
        val safeAspect = if (sourceAspectRatio.isFinite() && sourceAspectRatio in 0.8f..3.0f) sourceAspectRatio else 16f / 9f
        val visualAspect = if (bh > 1e-4f) (bw * safeAspect) / bh else 0f
        // Tall 13'6" rear-view semi-trailers have physical W/H = 8.5/13.5 = 0.63 (dipping to ~0.46 with crop),
        // while long side-view tractor+trailers reach ~3.8. Keep stricter 0.60..3.2 for CAR road-sign immunity.
        return if (isHeavyVehicle(det.classId)) {
            visualAspect in 0.44f..3.80f
        } else {
            visualAspect in 0.60f..3.20f
        }
    }

    /**
     * Performs truck-aware cross-class NMS & tractor+trailer fragment consolidation:
     * 1. Rejects implausible road-sign boxes while keeping tall rear-view semi-trailers (`aspect >= 0.44`).
     * 2. Prioritizes full `TRUCK`/`BUS` boxes over nested lower-bumper/cab `CAR` detections so a higher-scoring
     *    `CAR` sub-box on the undercarriage can NEVER overwrite or duplicate the whole semi-truck.
     * 3. Merges overlapping split fragments of the same tractor-trailer rig into a single unified `TRUCK`/`BUS` box.
     */
    fun consolidate(
        detections: List<EfficientDetRawDecoder.DecodedDetection>,
        scoreFloor: Float,
        sourceAspectRatio: Float,
        heavyScoreFloor: Float = scoreFloor,
    ): List<EfficientDetRawDecoder.DecodedDetection> {
        val plausible = detections.filter { det ->
            val minScore = if (isHeavyVehicle(det.classId)) max(scoreFloor, heavyScoreFloor) else scoreFloor
            det.score >= minScore && isMotorVehicle(det.classId) && isPlausibleVehicleBox(det, sourceAspectRatio)
        }
        if (plausible.size <= 1) return plausible

        // Rank heavy vehicles slightly ahead of cars with comparable scores (within +0.12) so a full TRUCK
        // box isn't killed by a slightly higher-scoring CAR sub-box grabbing only the lower ICC bumper.
        val ordered = plausible.sortedWith(
            compareByDescending<EfficientDetRawDecoder.DecodedDetection> { det ->
                det.score + (if (isHeavyVehicle(det.classId)) 0.12f else 0f)
            }.thenByDescending { (it.x2 - it.x1) * (it.y2 - it.y1) },
        )

        val kept = ArrayList<EfficientDetRawDecoder.DecodedDetection>(ordered.size)
        for (cand in ordered) {
            var mergedIntoIdx = -1
            for (idx in kept.indices) {
                val prev = kept[idx]
                val iou = boxIoU(prev, cand)
                val inter = boxIntersectionArea(prev, cand)
                val areaPrev = boxArea(prev)
                val areaCand = boxArea(cand)
                val ioMin = if (min(areaPrev, areaCand) > 1e-6f) inter / min(areaPrev, areaCand) else 0f

                val prevHeavy = isHeavyVehicle(prev.classId)
                val candHeavy = isHeavyVehicle(cand.classId)

                // Case 1: Standard high-IoU cross-class NMS (same vehicle scored as two classes)
                if (iou >= 0.35f) {
                    mergedIntoIdx = idx
                    break
                }

                // Case 2: CAR sub-box grabbing the lower bumper, undercarriage, or cab of an already-kept TRUCK/BUS
                // Do NOT absorb a distinct closer car driving in front of the semi (cand.y2 > prev.y2 + 0.040).
                if (prevHeavy && cand.classId == COCO_CAR) {
                    val sameOrHigherBottom = cand.y2 <= prev.y2 + 0.038f
                    val horizOverlap = (min(prev.x2, cand.x2) - max(prev.x1, cand.x1)).coerceAtLeast(0f)
                    val candW = (cand.x2 - cand.x1).coerceAtLeast(1e-4f)
                    val nestedSubBox = ioMin >= 0.42f && sameOrHigherBottom
                    val overlappingCab = iou >= 0.14f && sameOrHigherBottom && (horizOverlap / candW) >= 0.35f &&
                        abs(cand.y2 - prev.y2) <= 0.055f
                    if (nestedSubBox || overlappingCab) {
                        mergedIntoIdx = idx
                        break
                    }
                }

                // Case 3: Split tractor + 53-ft trailer detected as two overlapping TRUCK/BUS boxes
                if (prevHeavy && candHeavy) {
                    val horizOverlap = (min(prev.x2, cand.x2) - max(prev.x1, cand.x1)).coerceAtLeast(0f)
                    val vertOverlap = (min(prev.y2, cand.y2) - max(prev.y1, cand.y1)).coerceAtLeast(0f)
                    val minH = min(prev.y2 - prev.y1, cand.y2 - cand.y1).coerceAtLeast(1e-4f)
                    val touchingHoriz = max(prev.x1, cand.x1) <= min(prev.x2, cand.x2) + 0.015f
                    val alignedGround = abs(prev.y2 - cand.y2) <= 0.055f
                    if (ioMin >= 0.32f || (touchingHoriz && alignedGround && (vertOverlap / minH) >= 0.45f) ||
                        (horizOverlap > 0f && alignedGround && (vertOverlap / minH) >= 0.55f)
                    ) {
                        mergedIntoIdx = idx
                        break
                    }
                }

                // Case 4: Two nested CAR boxes (e.g. rear bumper sub-box inside full vehicle silhouette)
                if (prev.classId == COCO_CAR && cand.classId == COCO_CAR && ioMin >= 0.65f && cand.y2 <= prev.y2 + 0.025f) {
                    mergedIntoIdx = idx
                    break
                }
            }

            if (mergedIntoIdx >= 0) {
                val prev = kept[mergedIntoIdx]
                val prevHeavy = isHeavyVehicle(prev.classId)
                val candHeavy = isHeavyVehicle(cand.classId)
                // Union split truck+trailer fragments (and gently include lower tire/cab margin if a TRUCK absorbed a CAR)
                val shouldUnion = (prevHeavy && candHeavy) ||
                    (prevHeavy && cand.classId == COCO_CAR && cand.y2 <= prev.y2 + 0.038f &&
                        abs(cand.y2 - prev.y2) <= 0.055f &&
                        (min(prev.x2, cand.x2) - max(prev.x1, cand.x1)) > 0f)
                if (shouldUnion) {
                    kept[mergedIntoIdx] = prev.copy(
                        classId = if (prevHeavy) prev.classId else cand.classId,
                        score = max(prev.score, cand.score),
                        x1 = min(prev.x1, cand.x1),
                        y1 = min(prev.y1, cand.y1),
                        x2 = max(prev.x2, cand.x2),
                        y2 = max(prev.y2, cand.y2),
                    )
                } else if (!prevHeavy && candHeavy) {
                    kept[mergedIntoIdx] = cand.copy(
                        score = max(prev.score, cand.score),
                        x1 = min(prev.x1, cand.x1),
                        y1 = min(prev.y1, cand.y1),
                        x2 = max(prev.x2, cand.x2),
                        y2 = max(prev.y2, cand.y2),
                    )
                }
            } else {
                kept.add(cand)
            }
        }

        return kept
    }

    private fun boxArea(b: EfficientDetRawDecoder.DecodedDetection): Float =
        (b.x2 - b.x1).coerceAtLeast(0f) * (b.y2 - b.y1).coerceAtLeast(0f)

    private fun boxIntersectionArea(
        a: EfficientDetRawDecoder.DecodedDetection,
        b: EfficientDetRawDecoder.DecodedDetection,
    ): Float {
        val iw = (min(a.x2, b.x2) - max(a.x1, b.x1)).coerceAtLeast(0f)
        val ih = (min(a.y2, b.y2) - max(a.y1, b.y1)).coerceAtLeast(0f)
        return iw * ih
    }

    private fun boxIoU(
        a: EfficientDetRawDecoder.DecodedDetection,
        b: EfficientDetRawDecoder.DecodedDetection,
    ): Float {
        val inter = boxIntersectionArea(a, b)
        if (inter <= 0f) return 0f
        val union = boxArea(a) + boxArea(b) - inter
        return if (union > 1e-6f) inter / union else 0f
    }
}
