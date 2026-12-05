package com.openradar.app.ui.map

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import androidx.compose.ui.graphics.Color as ComposeColor
import com.openradar.core.engine.rally.RallyPacenoteEngine
import com.openradar.core.engine.rally.RallyTurnAngleBucket
import com.openradar.core.engine.rally.RallyTurnDirection
import com.openradar.core.engine.rally.RallyTurnSpeedTier
import org.maplibre.android.maps.Style
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Shared vector curved turn-angle arrow renderer for both MapLibre SymbolLayers
 * and the Left Tactical Side Rail Compose Canvas.
 *
 * Pure arrow geometry (zero text) whose deflection angle matches the curve sweep
 * (25° gentle, 50° moderate, 85° sharp, 125° acute, 165° hairpin) and whose fill
 * color responds live to current vehicle speed relative to corner entry speed.
 */
object RallyTurnArrowRenderer {

    private val COLOR_OUTLINE = Color.parseColor("#060D1A")

    fun androidColorFor(tier: RallyTurnSpeedTier): Int = when (tier) {
        RallyTurnSpeedTier.SAFE -> Color.parseColor("#22C55E")
        RallyTurnSpeedTier.OPTIMAL -> Color.parseColor("#38BDF8")
        RallyTurnSpeedTier.CAUTION -> Color.parseColor("#FACC15")
        RallyTurnSpeedTier.HOT -> Color.parseColor("#F97316")
        RallyTurnSpeedTier.CRITICAL -> Color.parseColor("#EF4444")
    }

    fun composeColorFor(tier: RallyTurnSpeedTier): ComposeColor = ComposeColor(androidColorFor(tier))

    /** Registers all 2 (L/R) × 5 (angles) × 5 (speed tiers) = 50 crisp vector arrow icons on a MapLibre Style. */
    fun registerMapIcons(style: Style) {
        val directions = listOf(RallyTurnDirection.LEFT, RallyTurnDirection.RIGHT)
        for (dir in directions) {
            for (angle in RallyTurnAngleBucket.entries) {
                for (tier in RallyTurnSpeedTier.entries) {
                    val id = RallyPacenoteEngine.buildTurnArrowIconId(dir, angle, tier)
                    if (style.getImage(id) == null) {
                        style.addImage(id, createArrowBitmap(dir, angle, androidColorFor(tier), sizePx = 96))
                    }
                }
            }
        }
    }

    /**
     * Draws a crisp, high-contrast curved turn arrow pointing from bottom (approach direction)
     * into the curve's deflection angle (no text, no labels).
     */
    fun createArrowBitmap(
        direction: RallyTurnDirection,
        angleBucket: RallyTurnAngleBucket,
        fillColor: Int,
        sizePx: Int = 96,
    ): Bitmap {
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        drawArrowOnCanvas(canvas, sizePx.toFloat(), direction, angleBucket, fillColor, drawHalo = true)
        return bmp
    }

    fun drawArrowOnCanvas(
        canvas: Canvas,
        size: Float,
        direction: RallyTurnDirection,
        angleBucket: RallyTurnAngleBucket,
        fillColor: Int,
        drawHalo: Boolean,
    ) {
        canvas.save()
        if (direction == RallyTurnDirection.LEFT) {
            canvas.scale(-1f, 1f, size * 0.5f, size * 0.5f)
        }

        val geom = buildRightTurnGeometry(size, angleBucket)

        if (drawHalo) {
            val outlineShaft = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = COLOR_OUTLINE
                style = Paint.Style.STROKE
                strokeWidth = size * 0.21f
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            val outlineHead = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = COLOR_OUTLINE
                style = Paint.Style.FILL_AND_STROKE
                strokeWidth = size * 0.085f
                strokeJoin = Paint.Join.ROUND
            }
            canvas.drawPath(geom.shaftPath, outlineShaft)
            canvas.drawPath(geom.headPath, outlineHead)
        }

        val shaftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = fillColor
            style = Paint.Style.STROKE
            strokeWidth = size * 0.135f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = fillColor
            style = Paint.Style.FILL
        }
        canvas.drawPath(geom.shaftPath, shaftPaint)
        canvas.drawPath(geom.headPath, headPaint)

        canvas.restore()
    }

    private data class ArrowGeom(
        val shaftPath: Path,
        val headPath: Path,
    )

    /**
     * Builds canonical RIGHT-turn arrow geometry (approach from bottom going UP, bending right).
     * Mirrored horizontally for LEFT turns.
     */
    private fun buildRightTurnGeometry(s: Float, bucket: RallyTurnAngleBucket): ArrowGeom {
        val shaft = Path()
        val tipX: Float
        val tipY: Float
        // Exit direction in standard canvas radians (0 = +X right, -PI/2 = -Y straight up, +PI/2 = +Y down)
        val exitRad: Float

        when (bucket) {
            RallyTurnAngleBucket.GENTLE -> {
                // ~25° right sweeper
                shaft.moveTo(s * 0.44f, s * 0.85f)
                shaft.lineTo(s * 0.44f, s * 0.56f)
                shaft.quadTo(s * 0.44f, s * 0.38f, s * 0.58f, s * 0.23f)
                tipX = s * 0.61f
                tipY = s * 0.18f
                exitRad = ((-90.0 + 25.0) * PI / 180.0).toFloat()
            }

            RallyTurnAngleBucket.MODERATE -> {
                // ~50° right bend
                shaft.moveTo(s * 0.38f, s * 0.85f)
                shaft.lineTo(s * 0.38f, s * 0.56f)
                shaft.quadTo(s * 0.38f, s * 0.36f, s * 0.67f, s * 0.27f)
                tipX = s * 0.72f
                tipY = s * 0.23f
                exitRad = ((-90.0 + 50.0) * PI / 180.0).toFloat()
            }

            RallyTurnAngleBucket.SHARP -> {
                // ~85–90° sharp corner
                shaft.moveTo(s * 0.30f, s * 0.84f)
                shaft.lineTo(s * 0.30f, s * 0.48f)
                shaft.quadTo(s * 0.30f, s * 0.31f, s * 0.48f, s * 0.31f)
                shaft.lineTo(s * 0.71f, s * 0.31f)
                tipX = s * 0.78f
                tipY = s * 0.31f
                exitRad = ((-90.0 + 88.0) * PI / 180.0).toFloat()
            }

            RallyTurnAngleBucket.ACUTE -> {
                // ~125° acute turn back
                shaft.moveTo(s * 0.30f, s * 0.84f)
                shaft.lineTo(s * 0.30f, s * 0.39f)
                shaft.cubicTo(
                    s * 0.30f, s * 0.20f,
                    s * 0.54f, s * 0.20f,
                    s * 0.62f, s * 0.36f,
                )
                shaft.lineTo(s * 0.72f, s * 0.52f)
                tipX = s * 0.76f
                tipY = s * 0.58f
                exitRad = ((-90.0 + 125.0) * PI / 180.0).toFloat()
            }

            RallyTurnAngleBucket.HAIRPIN -> {
                // ~165–180° hairpin U-turn
                shaft.moveTo(s * 0.30f, s * 0.83f)
                shaft.lineTo(s * 0.30f, s * 0.36f)
                shaft.cubicTo(
                    s * 0.30f, s * 0.16f,
                    s * 0.70f, s * 0.16f,
                    s * 0.70f, s * 0.36f,
                )
                shaft.lineTo(s * 0.70f, s * 0.67f)
                tipX = s * 0.70f
                tipY = s * 0.75f
                exitRad = ((-90.0 + 178.0) * PI / 180.0).toFloat()
            }
        }

        // Sharp filled triangular arrowhead aligned precisely with exitRad
        val headLen = s * 0.25f
        val headHalfW = s * 0.17f
        val ux = cos(exitRad)
        val uy = sin(exitRad)
        val px = -uy
        val py = ux

        val apexX = tipX + ux * (headLen * 0.42f)
        val apexY = tipY + uy * (headLen * 0.42f)
        val baseX = tipX - ux * (headLen * 0.58f)
        val baseY = tipY - uy * (headLen * 0.58f)

        val head = Path().apply {
            moveTo(apexX, apexY)
            lineTo(baseX + px * headHalfW, baseY + py * headHalfW)
            lineTo(baseX - px * headHalfW, baseY - py * headHalfW)
            close()
        }
        return ArrowGeom(shaftPath = shaft, headPath = head)
    }
}
