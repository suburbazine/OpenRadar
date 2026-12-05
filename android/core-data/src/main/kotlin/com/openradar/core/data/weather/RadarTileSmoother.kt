package com.openradar.core.data.weather

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import kotlin.math.min

/**
 * Fast O(1)-per-pixel premultiplied-alpha separable 2-pass Gaussian/box radar tile smoother.
 *
 * - Premultiplies RGB by alpha before smoothing and un-premultiplies afterward so rain edges
 *   blend smoothly into pure transparency with zero dark/gray border halos.
 * - Uses clamp-to-edge indexing to prevent transparent gridlines at 256×256 tile boundaries.
 * - Short-circuits completely transparent clear-sky tiles in ~0.1 ms with zero re-encoding.
 */
object RadarTileSmoother {

    /**
     * Smooths a raw PNG tile byte array in-memory with a 2-pass separable filter of radius [radiusPx].
     * Returns the original [pngBytes] untouched if [radiusPx] <= 0, decoding fails, or the tile is blank.
     */
    fun smoothPngBytes(pngBytes: ByteArray, radiusPx: Int): ByteArray {
        if (radiusPx <= 0 || pngBytes.size < 64) return pngBytes
        val src = BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size) ?: return pngBytes
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) {
            src.recycle()
            return pngBytes
        }

        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        src.recycle()

        // Fast skip for clear-sky transparent tiles (~90% of tiles on clear days)
        var hasVisiblePixel = false
        for (i in pixels.indices) {
            if ((pixels[i] ushr 24) > 2) {
                hasVisiblePixel = true
                break
            }
        }
        if (!hasVisiblePixel) return pngBytes

        val smoothed = smoothArgbPixels(pixels, w, h, radiusPx = radiusPx, passes = 2)
        val outBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        outBmp.setPixels(smoothed, 0, w, 0, 0, w, h)
        val baos = ByteArrayOutputStream(pngBytes.size.coerceAtLeast(4_096))
        outBmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
        outBmp.recycle()
        return baos.toByteArray()
    }

    /**
     * Pure-Kotlin premultiplied-alpha separable multi-pass sliding-window smoothing kernel.
     * Running 2 passes of a box kernel produces a smooth triangular/Gaussian tent filter in O(W*H).
     */
    fun smoothArgbPixels(
        src: IntArray,
        width: Int,
        height: Int,
        radiusPx: Int,
        passes: Int = 2,
    ): IntArray {
        val r = radiusPx.coerceIn(0, 16)
        val n = width * height
        if (r == 0 || width <= 1 || height <= 1 || src.size < n) return src.copyOf()

        // Convert to premultiplied channels (scaled 0..255)
        var aCur = IntArray(n)
        var rCur = IntArray(n)
        var gCur = IntArray(n)
        var bCur = IntArray(n)
        for (i in 0 until n) {
            val px = src[i]
            val a = (px ushr 24) and 0xFF
            aCur[i] = a
            if (a > 0) {
                rCur[i] = (((px ushr 16) and 0xFF) * a + 127) / 255
                gCur[i] = (((px ushr 8) and 0xFF) * a + 127) / 255
                bCur[i] = ((px and 0xFF) * a + 127) / 255
            }
        }

        var aTmp = IntArray(n)
        var rTmp = IntArray(n)
        var gTmp = IntArray(n)
        var bTmp = IntArray(n)

        val passCount = passes.coerceIn(1, 3)
        repeat(passCount) {
            boxBlurHorizontal(aCur, rCur, gCur, bCur, aTmp, rTmp, gTmp, bTmp, width, height, r)
            boxBlurVertical(aTmp, rTmp, gTmp, bTmp, aCur, rCur, gCur, bCur, width, height, r)
        }

        // Un-premultiply with subtle alpha boost so intense dBZ cores remain vivid
        val out = IntArray(n)
        val alphaBoost = if (r >= 6) 1.08f else 1.04f
        for (i in 0 until n) {
            val aRaw = aCur[i]
            if (aRaw <= 2) {
                out[i] = 0
            } else {
                val rr = min(255, (rCur[i] * 255 + (aRaw shr 1)) / aRaw)
                val gg = min(255, (gCur[i] * 255 + (aRaw shr 1)) / aRaw)
                val bb = min(255, (bCur[i] * 255 + (aRaw shr 1)) / aRaw)
                val aFinal = min(255, (aRaw * alphaBoost).toInt())
                out[i] = (aFinal shl 24) or (rr shl 16) or (gg shl 8) or bb
            }
        }
        return out
    }

    private fun boxBlurHorizontal(
        aIn: IntArray, rIn: IntArray, gIn: IntArray, bIn: IntArray,
        aOut: IntArray, rOut: IntArray, gOut: IntArray, bOut: IntArray,
        w: Int, h: Int, r: Int,
    ) {
        val div = r * 2 + 1
        val halfDiv = div shr 1
        val lastX = w - 1
        for (y in 0 until h) {
            val row = y * w
            var aSum = aIn[row] * (r + 1)
            var rSum = rIn[row] * (r + 1)
            var gSum = gIn[row] * (r + 1)
            var bSum = bIn[row] * (r + 1)
            for (k in 1..r) {
                val idx = row + min(k, lastX)
                aSum += aIn[idx]
                rSum += rIn[idx]
                gSum += gIn[idx]
                bSum += bIn[idx]
            }
            for (x in 0 until w) {
                val dst = row + x
                aOut[dst] = (aSum + halfDiv) / div
                rOut[dst] = (rSum + halfDiv) / div
                gOut[dst] = (gSum + halfDiv) / div
                bOut[dst] = (bSum + halfDiv) / div

                val addIdx = row + min(x + r + 1, lastX)
                val subIdx = row + (x - r).coerceAtLeast(0)
                aSum += aIn[addIdx] - aIn[subIdx]
                rSum += rIn[addIdx] - rIn[subIdx]
                gSum += gIn[addIdx] - gIn[subIdx]
                bSum += bIn[addIdx] - bIn[subIdx]
            }
        }
    }

    private fun boxBlurVertical(
        aIn: IntArray, rIn: IntArray, gIn: IntArray, bIn: IntArray,
        aOut: IntArray, rOut: IntArray, gOut: IntArray, bOut: IntArray,
        w: Int, h: Int, r: Int,
    ) {
        val div = r * 2 + 1
        val halfDiv = div shr 1
        val lastY = h - 1
        for (x in 0 until w) {
            var aSum = aIn[x] * (r + 1)
            var rSum = rIn[x] * (r + 1)
            var gSum = gIn[x] * (r + 1)
            var bSum = bIn[x] * (r + 1)
            for (k in 1..r) {
                val idx = min(k, lastY) * w + x
                aSum += aIn[idx]
                rSum += rIn[idx]
                gSum += gIn[idx]
                bSum += bIn[idx]
            }
            for (y in 0 until h) {
                val dst = y * w + x
                aOut[dst] = (aSum + halfDiv) / div
                rOut[dst] = (rSum + halfDiv) / div
                gOut[dst] = (gSum + halfDiv) / div
                bOut[dst] = (bSum + halfDiv) / div

                val addIdx = min(y + r + 1, lastY) * w + x
                val subIdx = (y - r).coerceAtLeast(0) * w + x
                aSum += aIn[addIdx] - aIn[subIdx]
                rSum += rIn[addIdx] - rIn[subIdx]
                gSum += gIn[addIdx] - gIn[subIdx]
                bSum += bIn[addIdx] - bIn[subIdx]
            }
        }
    }
}
