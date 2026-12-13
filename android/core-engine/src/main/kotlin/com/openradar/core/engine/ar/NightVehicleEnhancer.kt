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
     * Empirical crimson taillight halo/LED predicate for Comma Four night HEVC footage:
     * matches deep crimson LEDs & taillight halos while rejecting white/cool-blue headlights
     * and amber/yellow streetlights or billboard highlights.
     */
    fun isTaillightRedPixel(r: Int, g: Int, b: Int): Boolean {
        if (r < 115) return false
        if (r - g < 58) return false
        if (r - b < 72) return false
        return r * 100 >= g * 180 && r * 100 >= b * 215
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

        for (cand in candidates) {
            if (used[cand.leftIdx] || used[cand.rightIdx]) continue
            used[cand.leftIdx] = true
            used[cand.rightIdx] = true

            val a = blobs[cand.leftIdx]
            val b = blobs[cand.rightIdx]
            val tailY = (a.cy + b.cy) * 0.5f

            // Check for optional 3rd center high-mount brake light (CHMSL) centered slightly above the pair
            var hasThirdBrakeLight = false
            for (k in blobs.indices) {
                if (used[k]) continue
                val c = blobs[k]
                if (c.cx in a.cx..b.cx && c.cy in (tailY - cand.dx * 1.10f)..(tailY - cand.dx * 0.08f)) {
                    used[k] = true
                    hasThirdBrakeLight = true
                    break
                }
            }

            // Synthesize calibrated rear-view vehicle bounding box around the taillight pair
            val spanX = max(b.nx2 - a.nx1, cand.dx)
            val boxX1 = (a.nx1 - spanX * 0.10f).coerceIn(0f, 1f)
            val boxX2 = (b.nx2 + spanX * 0.10f).coerceIn(boxX1 + 0.014f, 1f)
            val vehH = (boxX2 - boxX1) * safeAspect * 0.78f
            val boxY1 = (tailY - vehH * 0.45f).coerceIn(0f, 0.94f)
            val boxY2 = (tailY + vehH * 0.55f).coerceIn(boxY1 + 0.018f, 0.96f)

            // Deduplicate against vehicles already detected by EfficientDet-Lite0 on this frame
            val midX = (boxX1 + boxX2) * 0.5f
            val alreadyCovered = existingVehicleBoxes.any { veh ->
                val inside = midX in (veh.x1 - 0.02f)..(veh.x2 + 0.02f) &&
                    tailY in (veh.y1 - 0.02f)..(veh.y2 + 0.02f)
                inside || boxIoU(boxX1, boxY1, boxX2, boxY2, veh.x1, veh.y1, veh.x2, veh.y2) >= 0.16f
            }
            if (alreadyCovered) continue

            // Deduplicate against previously accepted taillight pairs (suppresses lower bumper-reflector duplicates on the same car)
            val duplicateTaillightBox = results.any { prev ->
                val horizOverlap = (min(boxX2, prev.x2) - max(boxX1, prev.x1)).coerceAtLeast(0f)
                val minW = min(boxX2 - boxX1, prev.x2 - prev.x1).coerceAtLeast(1e-4f)
                val maxH = max(boxY2 - boxY1, prev.y2 - prev.y1)
                val vCenterDist = abs(((boxY1 + boxY2) * 0.5f) - ((prev.y1 + prev.y2) * 0.5f))
                boxIoU(boxX1, boxY1, boxX2, boxY2, prev.x1, prev.y1, prev.x2, prev.y2) >= 0.15f ||
                    ((horizOverlap / minW) >= 0.50f && vCenterDist <= maxH * 1.25f)
            }
            if (duplicateTaillightBox) continue

            results.add(
                RawEntityObservation(
                    kind = TrackedEntityKind.CAR,
                    conf = if (hasThirdBrakeLight) 0.44f else 0.38f,
                    x1 = boxX1,
                    y1 = boxY1,
                    x2 = boxX2,
                    y2 = boxY2,
                ),
            )
            if (results.size >= maxPairs) break
        }

        return results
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
