package com.rustshell.client

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Lines, blocks and Powerline separators drawn to fill their cell exactly,
 * so frames, bars and prompts join without the seams a font leaves.
 */
class BoxDrawing {
    // Not smoothed: smoothed edges leave a seam even on whole pixels.
    private val fill = Paint().apply { isAntiAlias = false }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val smooth = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    fun handles(c: Int) = c in 0x2500..0x259F || c in 0xE0B0..0xE0B7

    /** Draws [c] into the cell; the edges are whole pixels. */
    fun draw(canvas: Canvas, c: Int, left: Float, top: Float, right: Float, bottom: Float, color: Int) {
        fill.color = color
        stroke.color = color
        smooth.color = color
        when (c) {
            in 0x256D..0x2570 -> arc(canvas, c, left, top, right, bottom)
            in 0x2571..0x2573 -> {
                stroke.strokeWidth = light(right - left)
                if (c != 0x2572) canvas.drawLine(left, bottom, right, top, stroke)
                if (c != 0x2571) canvas.drawLine(left, top, right, bottom, stroke)
            }
            in 0x2500..0x257F -> lines(canvas, c, left, top, right, bottom)
            in 0x2580..0x259F -> block(canvas, c, left, top, right, bottom, color)
            else -> powerline(canvas, c, left, top, right, bottom)
        }
    }

    private fun light(w: Float) = max(1f, (w / 8).roundToInt().toFloat())

    private fun lines(canvas: Canvas, c: Int, l: Float, t: Float, r: Float, b: Float) {
        val at = (c - 0x2500) * 4
        val up = ARMS[at] - '0'
        val right = ARMS[at + 1] - '0'
        val down = ARMS[at + 2] - '0'
        val left = ARMS[at + 3] - '0'
        val thin = light(r - l)
        val cx = l + ((r - l - thin) / 2).toInt() + thin / 2
        val cy = t + ((b - t - thin) / 2).toInt() + thin / 2

        val dashes = when (c) {
            in 0x2504..0x2507 -> 3
            in 0x2508..0x250B -> 4
            in 0x254C..0x254F -> 2
            else -> 0
        }
        if (dashes > 0) {
            val half = (if (max(up, right) == 2) thin * 2 else thin) / 2
            for (i in 0 until dashes) {
                val from = (i + 0.2f) / dashes
                val to = (i + 0.8f) / dashes
                if (right > 0) canvas.drawRect(l + (r - l) * from, cy - half, l + (r - l) * to, cy + half, fill)
                else canvas.drawRect(cx - half, t + (b - t) * from, cx + half, t + (b - t) * to, fill)
            }
            return
        }

        // Half the thickness of an arm as a whole: a double line is two thin
        // ones with a gap of one.
        fun half(weight: Int) = when (weight) {
            0 -> 0f
            1 -> thin / 2
            2 -> thin
            else -> thin * 1.5f
        }
        // How far each arm reaches past the center, to meet the crossing ones.
        val reachX = max(half(up), half(down))
        val reachY = max(half(left), half(right))

        fun horizontal(weight: Int, from: Float, to: Float, fromRight: Boolean) {
            if (weight == 0) return
            if (weight != 3) {
                canvas.drawRect(from, cy - half(weight), to, cy + half(weight), fill)
                return
            }
            // At a corner or junction with a double vertical, the line on
            // the side it opens to stops at the near vertical.
            for ((dy, vertical) in listOf(-thin to up, thin to down)) {
                val inset = if (vertical == 3) thin else if (up == 3 || down == 3) -thin else 0f
                val f = if (fromRight) cx + (if (vertical == 3) inset - thin / 2 else -reachX) else from
                val e = if (fromRight) to else cx - (if (vertical == 3) inset - thin / 2 else -reachX)
                canvas.drawRect(f, cy + dy - thin / 2, e, cy + dy + thin / 2, fill)
            }
        }

        fun vertical(weight: Int, from: Float, to: Float, fromBottom: Boolean) {
            if (weight == 0) return
            if (weight != 3) {
                canvas.drawRect(cx - half(weight), from, cx + half(weight), to, fill)
                return
            }
            for ((dx, side) in listOf(-thin to left, thin to right)) {
                val f = if (fromBottom) cy + (if (side == 3) thin / 2 else -reachY) else from
                val e = if (fromBottom) to else cy - (if (side == 3) thin / 2 else -reachY)
                canvas.drawRect(cx + dx - thin / 2, f, cx + dx + thin / 2, e, fill)
            }
        }
        // A single line passing a double one goes only to the center; one that
        // ends there covers it, except against a double line running past.
        val overX = if ((up == 3 || down == 3) && left > 0 && right > 0) 0f else reachX
        val overY = if ((left == 3 || right == 3) && up > 0 && down > 0) 0f else reachY
        horizontal(left, l, cx + if (right == 0 && (up == 3 && down == 3)) -thin / 2 else overX, false)
        horizontal(right, cx - if (left == 0 && (up == 3 && down == 3)) -thin / 2 else overX, r, true)
        vertical(up, t, cy + if (down == 0 && (left == 3 && right == 3)) -thin / 2 else overY, false)
        vertical(down, cy - if (up == 0 && (left == 3 && right == 3)) -thin / 2 else overY, b, true)
    }

    private fun arc(canvas: Canvas, c: Int, l: Float, t: Float, r: Float, b: Float) {
        val thin = light(r - l)
        // The same center as the straight lines it continues.
        val cx = l + ((r - l - thin) / 2).toInt() + thin / 2
        val cy = t + ((b - t - thin) / 2).toInt() + thin / 2
        val toRight = c == 0x256D || c == 0x2570
        val toBottom = c == 0x256D || c == 0x256E
        val radius = min(r - l, b - t) / 2
        val sx = if (toRight) 1 else -1
        val sy = if (toBottom) 1 else -1
        path.rewind()
        path.moveTo(cx, if (toBottom) b else t)
        path.lineTo(cx, cy + sy * radius)
        path.quadTo(cx, cy, cx + sx * radius, cy)
        path.lineTo(if (toRight) r else l, cy)
        stroke.strokeWidth = thin
        canvas.drawPath(path, stroke)
    }

    private fun block(canvas: Canvas, c: Int, l: Float, t: Float, r: Float, b: Float, color: Int) {
        val w = r - l
        val h = b - t
        val midX = l + (w / 2).roundToInt()
        val midY = t + (h / 2).roundToInt()
        when (c) {
            0x2580 -> canvas.drawRect(l, t, r, midY, fill)
            in 0x2581..0x2588 -> canvas.drawRect(l, b - ceil(h * (c - 0x2580) / 8), r, b, fill)
            in 0x2589..0x258F -> canvas.drawRect(l, t, l + (w * (0x2590 - c) / 8).roundToInt().coerceAtLeast(1), b, fill)
            0x2590 -> canvas.drawRect(midX, t, r, b, fill)
            in 0x2591..0x2593 -> {
                fill.color = (color and 0xffffff) or ((c - 0x2590) * 64 shl 24)
                canvas.drawRect(l, t, r, b, fill)
            }
            0x2594 -> canvas.drawRect(l, t, r, t + max(1f, (h / 8).roundToInt().toFloat()), fill)
            0x2595 -> canvas.drawRect(r - max(1f, (w / 8).roundToInt().toFloat()), t, r, b, fill)
            else -> {
                // Quadrants: bits upper left, upper right, lower left, lower right.
                val q = QUADRANTS[c - 0x2596]
                if (q and 8 != 0) canvas.drawRect(l, t, midX, midY, fill)
                if (q and 4 != 0) canvas.drawRect(midX, t, r, midY, fill)
                if (q and 2 != 0) canvas.drawRect(l, midY, midX, b, fill)
                if (q and 1 != 0) canvas.drawRect(midX, midY, r, b, fill)
            }
        }
    }

    private fun powerline(canvas: Canvas, c: Int, l: Float, t: Float, r: Float, b: Float) {
        val pointsRight = c < 0xE0B2 || c in 0xE0B4..0xE0B5
        val from = if (pointsRight) l else r
        val tip = if (pointsRight) r else l
        path.rewind()
        path.moveTo(from, t)
        if (c < 0xE0B4) {
            path.lineTo(tip, (t + b) / 2)
            path.lineTo(from, b)
        } else {
            // Half an ellipse out of two curves.
            val k = 0.5523f
            val h = (b - t) / 2
            val w = tip - from
            path.cubicTo(from + w * k, t, tip, t + h * (1 - k), tip, t + h)
            path.cubicTo(tip, t + h * (1 + k), from + w * k, b, from, b)
        }
        if (c and 1 == 0) {
            path.close()
            canvas.drawPath(path, smooth)
        } else {
            stroke.strokeWidth = light(r - l)
            canvas.drawPath(path, stroke)
        }
    }

    private companion object {
        /** Up, right, down, left of U+2500..U+257F: 0 none, 1 light, 2 heavy, 3 double. */
        const val ARMS =
            "0101020210102020010102021010202001010202101020200110021001200220" +
                "0011001200210022110012002100220010011002200120021110121021101120" +
                "2120221012202220101110122011102120212012102220220111011202110212" +
                "0121012202210222110111021201120221012102220122021111111212111212" +
                "2111112121212112221111221221221212222122222122220101020210102020" +
                "0303303003100130033000130031003313003100330010033001300313103130" +
                "3330101330313033031301310333130331013303131331313333011000111001" +
                "1100000000000000000110000100001000022000020000200201102001022010"
        val QUADRANTS = intArrayOf(2, 1, 8, 11, 9, 14, 13, 4, 6, 7)
    }
}
