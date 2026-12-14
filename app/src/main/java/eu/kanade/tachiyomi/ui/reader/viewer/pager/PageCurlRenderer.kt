package eu.kanade.tachiyomi.ui.reader.viewer.pager

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.view.View
import androidx.annotation.ColorInt
import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

// KMK -->
/**
 * Draws a page-curl ("page turn") effect for a horizontal [Pager], inspired by the page curl in
 * Tachimanga's horizontal paged mode.
 *
 * Instead of letting the pager slide its pages, the page that is being turned (the "top" sheet)
 * is folded along a line, showing the next page underneath and the back of the turned sheet as a
 * flap. Everything is driven by the pager's own scroll progress, so swipes, flings, tap/key
 * navigation and chapter transitions keep working exactly like the normal slide animation.
 *
 * Geometry is computed in a "logical" space where the sheet is hinged on the left edge (x = 0,
 * the spine) and its free edge is on the right (x = width). For right-to-left reading the whole
 * thing is mirrored horizontally.
 *
 * The fold line is the perpendicular bisector between the page corner being lifted (C) and the
 * point the corner has been dragged to (T). The part of the sheet on C's side of that line is
 * flipped over (reflected across the line) to form the flap.
 */
internal class PageCurlRenderer {

    /** Draws a child page of the pager with its top-left corner at the canvas origin. */
    fun interface PageDrawer {
        fun drawPage(canvas: Canvas, page: View)
    }

    private val rect = FloatArray(8)
    private val foldedPoly = FloatArray(MAX_POINTS * 2)
    private val remainingPoly = FloatArray(MAX_POINTS * 2)
    private val flapPoly = FloatArray(MAX_POINTS * 2)

    private val foldedPath = Path()
    private val remainingPath = Path()
    private val flapPath = Path()

    private val reflectMatrix = Matrix()
    private val mirrorMatrix = Matrix()
    private val matrixValues = FloatArray(9)

    private val paperPaint = Paint()
    private val shadePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        color = Color.BLACK
    }

    /**
     * Draws one frame of the curl.
     *
     * @param progress 0 = top sheet lying flat, 1 = top sheet fully turned over.
     * @param fromBottom whether the bottom corner (true) or the top corner (false) is lifted.
     * @param dragDy vertical finger movement since touch down, used to tilt the curl.
     * @param mirrored true for right-to-left reading (spine on the right).
     * @return false when there is nothing to curl and the caller should draw normally.
     */
    fun draw(
        canvas: Canvas,
        width: Float,
        height: Float,
        progress: Float,
        fromBottom: Boolean,
        dragDy: Float,
        mirrored: Boolean,
        @ColorInt paperColor: Int,
        density: Float,
        topPage: View,
        underPage: View,
        drawer: PageDrawer,
    ): Boolean {
        val p = progress.coerceIn(0f, 1f)
        if (p <= MIN_PROGRESS || p >= 1f - MIN_PROGRESS || width <= 0f || height <= 0f) return false

        // Corner being lifted (C) and where it has been dragged to (T)
        val cx = width
        val cy = if (fromBottom) height else 0f
        val lift = (if (fromBottom) -1f else 1f) * height * LIFT_FACTOR * sin(PI * p).toFloat()
        var tx = width - 2f * width * p
        var ty = (cy + lift + dragDy * DRAG_TILT_FACTOR).coerceIn(0f, height)

        // Keep the sheet attached to the spine: T can't be further than one page width from the
        // spine end of the edge the corner sits on.
        val sy = cy
        val dist = hypot(tx, ty - sy)
        if (dist > width) {
            tx *= width / dist
            ty = sy + (ty - sy) * width / dist
        }

        var nx = cx - tx
        var ny = cy - ty
        val len = hypot(nx, ny)
        if (len < 1f) return false
        nx /= len
        ny /= len
        val mx = (cx + tx) / 2f
        val my = (cy + ty) / 2f

        // Split the page by the fold line
        rect[0] = 0f
        rect[1] = 0f
        rect[2] = width
        rect[3] = 0f
        rect[4] = width
        rect[5] = height
        rect[6] = 0f
        rect[7] = height
        val foldedCount = clipByLine(mx, my, nx, ny, keepCornerSide = true, out = foldedPoly)
        val remainingCount = clipByLine(mx, my, nx, ny, keepCornerSide = false, out = remainingPoly)
        if (foldedCount < 3) return false

        // Reflection across the fold line: p' = (I - 2nn^T) p + 2 (M.n) n
        val d = mx * nx + my * ny
        matrixValues[Matrix.MSCALE_X] = 1f - 2f * nx * nx
        matrixValues[Matrix.MSKEW_X] = -2f * nx * ny
        matrixValues[Matrix.MTRANS_X] = 2f * d * nx
        matrixValues[Matrix.MSKEW_Y] = -2f * nx * ny
        matrixValues[Matrix.MSCALE_Y] = 1f - 2f * ny * ny
        matrixValues[Matrix.MTRANS_Y] = 2f * d * ny
        matrixValues[Matrix.MPERSP_0] = 0f
        matrixValues[Matrix.MPERSP_1] = 0f
        matrixValues[Matrix.MPERSP_2] = 1f
        reflectMatrix.setValues(matrixValues)
        reflectMatrix.mapPoints(flapPoly, 0, foldedPoly, 0, foldedCount)

        polyToPath(foldedPoly, foldedCount, foldedPath)
        polyToPath(remainingPoly, remainingCount, remainingPath)
        polyToPath(flapPoly, foldedCount, flapPath)

        mirrorMatrix.setScale(-1f, 1f)
        mirrorMatrix.postTranslate(width, 0f)

        // Shadows fade in quickly and fade out at both ends of the turn
        val k = min(1f, 3f * sin(PI * p).toFloat())
        val opaquePaper = paperColor or 0xFF000000.toInt()
        paperPaint.color = opaquePaper

        val saveCount = canvas.save()
        if (mirrored) canvas.concat(mirrorMatrix)

        // 1. Next page, revealed where the sheet has been lifted
        canvas.save()
        canvas.clipPath(foldedPath)
        canvas.drawPaint(paperPaint)
        drawPhysical(canvas, underPage, mirrored, drawer)
        // Shadow cast by the curled sheet onto the next page, along the fold
        val castWidth = min(len * 0.5f, min(width, height) * 0.12f).coerceAtLeast(1f)
        shadePaint.shader = LinearGradient(
            mx,
            my,
            mx + nx * castWidth,
            my + ny * castWidth,
            intArrayOf(black(0.55f * k), black(0.18f * k), Color.TRANSPARENT),
            floatArrayOf(0f, 0.3f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawPaint(shadePaint)
        canvas.restore()

        // 2. The part of the sheet that is still lying flat
        if (remainingCount >= 3) {
            canvas.save()
            canvas.clipPath(remainingPath)
            canvas.drawPaint(paperPaint)
            drawPhysical(canvas, topPage, mirrored, drawer)
            // Soft drop shadow of the flap onto the flat part of the sheet
            for (i in 3 downTo 1) {
                edgePaint.strokeWidth = i * 4f * density
                edgePaint.alpha = (255 * 0.07f * k).toInt()
                canvas.drawPath(flapPath, edgePaint)
            }
            canvas.restore()
        }

        // 3. The flap: back side of the turned sheet
        canvas.save()
        canvas.clipPath(flapPath)
        canvas.drawPaint(paperPaint)
        canvas.save()
        canvas.concat(reflectMatrix)
        drawPhysical(canvas, topPage, mirrored, drawer)
        canvas.restore()
        // Wash it out so it reads as print showing through the back of the paper
        paperPaint.alpha = BACK_SIDE_WASH
        canvas.drawPaint(paperPaint)
        paperPaint.color = opaquePaper
        // Cylinder-like shading: dark at the fold, lighter in the middle, a bit darker at the edge
        val flapDepth = (len / 2f).coerceAtLeast(1f)
        shadePaint.shader = LinearGradient(
            mx,
            my,
            mx - nx * flapDepth,
            my - ny * flapDepth,
            intArrayOf(black(0.38f * k), black(0.08f * k), Color.TRANSPARENT, black(0.16f * k)),
            floatArrayOf(0f, 0.2f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawPaint(shadePaint)
        canvas.restore()

        shadePaint.shader = null
        canvas.restoreToCount(saveCount)
        return true
    }

    /**
     * Draws a page at its on-screen position. While drawing in the mirrored logical space the
     * mirror is undone so page content itself isn't flipped.
     */
    private fun drawPhysical(canvas: Canvas, page: View, mirrored: Boolean, drawer: PageDrawer) {
        canvas.save()
        if (mirrored) canvas.concat(mirrorMatrix)
        drawer.drawPage(canvas, page)
        canvas.restore()
    }

    /**
     * Sutherland–Hodgman clip of the page rectangle against the fold line. Keeps the side the
     * lifted corner is on when [keepCornerSide] is true, the other side otherwise.
     */
    private fun clipByLine(
        mx: Float,
        my: Float,
        nx: Float,
        ny: Float,
        keepCornerSide: Boolean,
        out: FloatArray,
    ): Int {
        val sign = if (keepCornerSide) 1f else -1f
        var count = 0
        for (i in 0 until 4) {
            val ax = rect[i * 2]
            val ay = rect[i * 2 + 1]
            val j = (i + 1) % 4
            val bx = rect[j * 2]
            val by = rect[j * 2 + 1]
            val da = sign * ((ax - mx) * nx + (ay - my) * ny)
            val db = sign * ((bx - mx) * nx + (by - my) * ny)
            val aIn = da >= 0f
            val bIn = db >= 0f
            if (aIn) {
                out[count * 2] = ax
                out[count * 2 + 1] = ay
                count++
            }
            if (aIn != bIn) {
                val t = da / (da - db)
                out[count * 2] = ax + t * (bx - ax)
                out[count * 2 + 1] = ay + t * (by - ay)
                count++
            }
        }
        return count
    }

    private fun polyToPath(poly: FloatArray, count: Int, path: Path) {
        path.rewind()
        if (count < 3) return
        path.moveTo(poly[0], poly[1])
        for (i in 1 until count) {
            path.lineTo(poly[i * 2], poly[i * 2 + 1])
        }
        path.close()
    }

    private fun black(alpha: Float): Int = Color.argb((alpha.coerceIn(0f, 1f) * 255).toInt(), 0, 0, 0)

    companion object {
        // A rectangle clipped by one line has at most 5 vertices
        private const val MAX_POINTS = 6
        private const val MIN_PROGRESS = 0.001f

        /** How much the lifted corner rises off its edge mid-turn, relative to page height. */
        private const val LIFT_FACTOR = 0.12f

        /** How strongly vertical finger movement tilts the curl. */
        private const val DRAG_TILT_FACTOR = 0.6f

        /** Alpha of the paper-colored wash over the back of the turned sheet. */
        private const val BACK_SIDE_WASH = 0xD0
    }
}
// KMK <--
