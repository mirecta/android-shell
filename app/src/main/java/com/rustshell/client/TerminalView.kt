package com.rustshell.client

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.text.InputType
import android.util.TypedValue
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/** What the view needs from the screen around it. */
interface TerminalHost {
    /** Modifiers latched on the keys bar ([Native.CTRL]...), released by this call. */
    fun takeLatchedMods(): Int
    fun onTap()
    fun onFontSize(size: Float)
    /** Selecting ended (or a menu was asked for) at this position. */
    fun showSelectionMenu(x: Float, y: Float)
    fun hideSelectionMenu()
    fun copySelection()
    fun paste()
    fun openLink(url: String)
    /** App shortcuts of a hardware keyboard: next (1) or previous (-1) session, or close (0). */
    fun switchSession(direction: Int)
}

/** Draws the current session's screen and turns touch, mouse and keys into input for it. */
@SuppressLint("ViewConstructor")
class TerminalView(context: Context, private val look: Look, private val host: TerminalHost) : View(context) {

    var session: Session? = null
        set(value) {
            if (field == value) return
            field = value
            host.hideSelectionMenu()
            scroller.forceFinished(true)
            applyLook()
            fitSession()
            invalidate()
        }

    private val handle: Long get() = session?.takeIf { it in Sessions.all }?.handle ?: 0L

    // --- Font and geometry ---

    private val text = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val fill = Paint().apply { isAntiAlias = false }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val box = BoxDrawing()
    private var fonts = look.fonts()
    private var cellW = 1f
    private var cellH = 1
    private var baseline = 0f
    private var monospaced = true
    private val inset = (3 * resources.displayMetrics.density).roundToInt()
    private var cols = 0
    private var rows = 0

    /** Horizontal squeeze of glyphs wider than their cell, by code point and style. */
    private val squeeze = HashMap<Int, Float>()

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        // The terminal draws its own cursor and focus.
        defaultFocusHighlightEnabled = false
        pointerIcon = PointerIcon.getSystemIcon(context, PointerIcon.TYPE_TEXT)
        measureFont()
    }

    private fun measureFont() {
        text.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, look.fontSize, resources.displayMetrics)
        text.typeface = fonts.regular
        text.textScaleX = 1f
        text.fontFeatureSettings = if (look.ligatures) null else "'calt' 0, 'liga' 0, 'clig' 0"
        cellW = max(1f, text.measureText("M"))
        monospaced = abs(text.measureText("i") - cellW) < 0.5f
        val m = text.fontMetrics
        cellH = max(1, ceil(m.descent - m.ascent).toInt())
        baseline = -m.ascent + (cellH - (m.descent - m.ascent)) / 2
        squeeze.clear()
    }

    /** Settings or the font size changed. */
    fun lookChanged() {
        fonts = look.fonts()
        measureFont()
        applyLook()
        fitSession()
        invalidate()
    }

    fun setFontSize(size: Float) {
        val s = size.coerceIn(Look.MIN_SIZE, Look.MAX_SIZE)
        if (s == look.fontSize) return
        look.fontSize = s
        measureFont()
        fitSession()
        invalidate()
        host.onFontSize(s)
    }

    private fun applyLook() {
        if (handle != 0L) Native.setLook(handle, look.theme.colors, look.cursor, look.blink)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = fitSession()

    private fun fitSession() {
        if (width == 0 || height == 0) return
        cols = max(2, ((width - 2 * inset) / cellW).toInt())
        rows = max(1, (height - 2 * inset) / cellH)
        if (handle == 0L) return
        Native.resize(handle, cols, rows, cellW.roundToInt(), cellH)
        session?.startNew()
    }

    private fun colAt(x: Float) = ((x - inset) / cellW).toInt().coerceIn(0, max(0, cols - 1))
    private fun rowAt(y: Float) = ((y - inset) / cellH).toInt().coerceIn(0, max(0, rows - 1))
    private fun rightHalf(x: Float) = (x - inset) / cellW - colAt(x) > 0.5f

    fun linkAt(x: Float, y: Float): String? = if (handle == 0L) null else Native.linkAt(handle, colAt(x), rowAt(y))

    // --- Drawing ---

    private var screen = IntArray(0)
    private var run = CharArray(256)
    private val wave = Path()
    private val extras = HashMap<Int, IntArray>()

    private var blinkOn = true
    private val blink = object : Runnable {
        override fun run() {
            blinkOn = !blinkOn
            invalidate()
            postDelayed(this, BLINK_MS)
        }
    }

    private fun restartBlink() {
        removeCallbacks(blink)
        blinkOn = true
        if (isAttachedToWindow && hasWindowFocus() && look.blink) postDelayed(blink, BLINK_MS)
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        restartBlink()
        invalidate()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(blink)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val h = handle
        if (h == 0L) return
        var needed = Native.snapshot(h, screen)
        while (needed > screen.size) {
            screen = IntArray(needed + needed / 4)
            needed = Native.snapshot(h, screen)
        }
        val s = screen
        val cols = s[0]
        val rows = s[1]
        val background = s[9]
        val cursorColor = s[10]
        canvas.drawColor(background)

        extras.clear()
        var at = HEADER + cols * rows * CELL
        repeat(s[at++]) {
            val cell = s[at]
            val n = s[at + 1]
            extras[cell] = s.copyOfRange(at + 2, at + 2 + n)
            at += 2 + n
        }

        val focused = hasWindowFocus()
        val cursorCol = s[2]
        val cursorRow = s[3]
        val cursorVisible = cursorRow >= 0 && (s[5] == 0 || blinkOn || !focused)
        val cursorCell = HEADER + (cursorRow * cols + cursorCol) * CELL
        val cursorWide = cursorVisible && s[cursorCell + 3] and WIDE != 0
        if (cursorVisible && s[4] == 0 && focused) {
            // A block cursor is the cell in reverse.
            for (i in 0..(if (cursorWide) 1 else 0)) {
                val c = cursorCell + i * CELL
                s[c + 1] = background
                s[c + 2] = cursorColor
                s[c + 3] = s[c + 3] and DEFAULT_BG.inv()
            }
        }

        for (row in 0 until rows) drawRow(canvas, s, row, cols)

        if (cursorVisible && !(s[4] == 0 && focused)) {
            val l = left(cursorCol)
            val r = left(cursorCol + if (cursorWide) 2 else 1)
            val t = (inset + cursorRow * cellH).toFloat()
            val b = t + cellH
            val thick = max(2f, cellW / 7).roundToInt().toFloat()
            fill.color = cursorColor
            when {
                !focused || s[4] == 3 -> {
                    line.color = cursorColor
                    line.strokeWidth = thick / 2
                    canvas.drawRect(l + thick / 4, t + thick / 4, r - thick / 4, b - thick / 4, line)
                }
                s[4] == 1 -> canvas.drawRect(l, b - thick, r, b, fill)
                else -> canvas.drawRect(l, t, l + thick, b, fill)
            }
        }

        // Where in the scrollback the view is.
        if (s[6] > 0) {
            val total = s[7] + rows
            val top = (s[7] - s[6]).toFloat() / total * height
            val size = max(rows.toFloat() / total * height, 24f)
            fill.color = (cursorColor and 0xffffff) or 0x80000000.toInt()
            canvas.drawRect(width - inset * 1f, top, width.toFloat(), top + size, fill)
        }
    }

    /** Whole pixels, so neighboring backgrounds meet without a seam. */
    private fun left(col: Int) = inset + (col * cellW).roundToInt().toFloat()

    private fun drawRow(canvas: Canvas, s: IntArray, row: Int, cols: Int) {
        val base = HEADER + row * cols * CELL
        val top = (inset + row * cellH).toFloat()
        val bottom = top + cellH

        var col = 0
        while (col < cols) {
            val c = base + col * CELL
            if (s[c + 3] and DEFAULT_BG != 0) {
                col++
                continue
            }
            val from = col
            while (col < cols && s[base + col * CELL + 2] == s[c + 2] && s[base + col * CELL + 3] and DEFAULT_BG == 0) col++
            fill.color = s[c + 2]
            canvas.drawRect(left(from), top, left(col), bottom, fill)
        }

        col = 0
        while (col < cols) {
            val c = base + col * CELL
            val code = s[c]
            val fg = s[c + 1]
            val flags = s[c + 3]
            val from = col
            if (flags and SPACER != 0) {
                col++
                continue
            }
            if (simple(code, flags)) {
                // Neighbors of the same look are drawn together: faster, and
                // needed for ligatures.
                var n = 0
                var blank = true
                while (col < cols && n < run.size) {
                    val i = base + col * CELL
                    if (!simple(s[i], s[i + 3]) || s[i + 1] != fg || (s[i + 3] xor flags) and STYLE != 0) break
                    if (s[i] != ' '.code) blank = false
                    run[n++] = s[i].toChar()
                    col++
                }
                if (!blank) {
                    style(flags, fg)
                    if (monospaced) {
                        canvas.drawText(run, 0, n, inset + from * cellW, top + baseline, text)
                    } else {
                        for (i in 0 until n) canvas.drawText(run, i, 1, inset + (from + i) * cellW, top + baseline, text)
                    }
                }
            } else {
                col += if (flags and WIDE != 0) 2 else 1
                if (box.handles(code)) {
                    box.draw(canvas, code, left(from), top, left(col), bottom, fg)
                } else if (code > ' '.code) {
                    style(flags, fg)
                    drawGlyph(canvas, code, extras[row * cols + from], flags, inset + from * cellW, top, (col - from) * cellW)
                }
            }
            if (flags and (UNDERLINES or STRIKEOUT or LINK) != 0) {
                decorate(canvas, flags, fg, s[c + 4], left(from), left(col), top)
            }
        }
    }

    /** Characters every terminal font has at the regular width. */
    private fun simple(code: Int, flags: Int) =
        (code in 0x20..0x7E || code in 0xA1..0x17F) && flags and (WIDE or EXTRA or SPACER) == 0

    private fun style(flags: Int, color: Int) {
        val style = (if (flags and BOLD != 0) Typeface.BOLD else 0) or (if (flags and ITALIC != 0) Typeface.ITALIC else 0)
        val face = fonts.get(style)
        if (text.typeface !== face) text.typeface = face
        text.color = color
    }

    /** A character that may come from another font: fitted to its cells. */
    private fun drawGlyph(canvas: Canvas, code: Int, marks: IntArray?, flags: Int, x: Float, top: Float, width: Float) {
        val string = String(Character.toChars(code)) + (marks?.joinToString("") { String(Character.toChars(it)) } ?: "")
        // Kept per character; marks do not change the width.
        val key = code or ((flags and (BOLD or ITALIC)) shl 21)
        val scale = squeeze.getOrPut(key) {
            val w = text.measureText(string)
            if (w > width * 1.02f) width / w else 1f
        }
        text.textScaleX = scale
        // Fallback glyphs narrower than their cells sit in the middle.
        val spare = if (flags and WIDE != 0) max(0f, width - text.measureText(string)) / 2 else 0f
        canvas.drawText(string, x + spare, top + baseline, text)
        text.textScaleX = 1f
    }

    private fun decorate(canvas: Canvas, flags: Int, fg: Int, underline: Int, l: Float, r: Float, top: Float) {
        val thick = max(1f, (cellH / 18f).roundToInt().toFloat())
        val y = min(top + baseline + thick * 2, top + cellH - thick)
        fill.color = underline
        when {
            flags and DOUBLE_UNDERLINE != 0 -> {
                canvas.drawRect(l, y - thick, r, y, fill)
                canvas.drawRect(l, y + thick, r, y + thick * 2, fill)
            }
            flags and UNDERCURL != 0 -> {
                val step = cellW / 2
                wave.rewind()
                wave.moveTo(l, y)
                var x = l
                var up = true
                while (x < r - 0.5f) {
                    wave.quadTo(x + step / 2, y + (if (up) -2 else 2) * thick * 1.2f, x + step, y)
                    x += step
                    up = !up
                }
                line.color = underline
                line.strokeWidth = thick
                canvas.drawPath(wave, line)
            }
            flags and (DOTTED_UNDERLINE or DASHED_UNDERLINE or LINK) != 0 && flags and UNDERLINE == 0 -> {
                val dash = if (flags and DASHED_UNDERLINE != 0) cellW * 0.6f else thick
                val gap = if (flags and DASHED_UNDERLINE != 0) cellW * 0.4f else thick
                var x = l
                while (x < r) {
                    canvas.drawRect(x, y, min(x + dash, r), y + thick, fill)
                    x += dash + gap
                }
            }
            flags and UNDERLINE != 0 -> canvas.drawRect(l, y, r, y + thick, fill)
        }
        if (flags and STRIKEOUT != 0) {
            fill.color = fg
            val middle = top + baseline * 0.68f
            canvas.drawRect(l, middle, r, middle + thick, fill)
        }
    }

    private fun min(a: Float, b: Float) = if (a < b) a else b

    /** The mode bits of the screen as last drawn. */
    private val mode: Int get() = if (screen.size > HEADER) screen[8] else 0
    private val hasSelection: Boolean get() = screen.size > HEADER && screen[11] != 0

    // --- Touch ---

    private val scroller = OverScroller(context)
    private var flungTo = 0
    private var scrollRest = 0f
    private var touchSelecting = false
    private var scaling = false
    private var scaleBase = 0f

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            scroller.forceFinished(true)
            scrollRest = 0f
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scaling || touchSelecting) return true
            scrollPixels(-dy, e2.x, e2.y)
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (scaling || touchSelecting || abs(vy) < abs(vx)) return true
            flungTo = 0
            flingX = e2.x
            flingY = e2.y
            scroller.fling(0, 0, 0, vy.toInt(), 0, 0, -1_000_000, 1_000_000)
            postInvalidateOnAnimation()
            return true
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (handle == 0L) return true
            if (hasSelection) {
                clearSelection()
                return true
            }
            val col = colAt(e.x)
            val row = rowAt(e.y)
            if (Native.mouse(handle, 0, true, false, col, row, 0)) Native.mouse(handle, 0, false, false, col, row, 0)
            host.onTap()
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (scaling || handle == 0L) return
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            touchSelecting = true
            Native.selectStart(handle, 1, colAt(e.x), rowAt(e.y), rightHalf(e.x))
        }
    }).apply { setOnDoubleTapListener(null) }

    private var flingX = 0f
    private var flingY = 0f

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            if (touchSelecting) return false
            scaling = true
            scaleBase = look.fontSize
            return true
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            // Half-point steps: every change resizes the remote terminal.
            val size = (scaleBase * d.scaleFactor * 2).roundToInt() / 2f
            if (size == look.fontSize) return false
            setFontSize(size)
            scaleBase = size
            return true
        }
    }).apply { isQuickScaleEnabled = false }

    override fun computeScroll() {
        if (!scroller.computeScrollOffset()) return
        val y = scroller.currY
        scrollPixels((y - flungTo).toFloat(), flingX, flingY)
        flungTo = y
        postInvalidateOnAnimation()
    }

    private fun scrollPixels(dy: Float, x: Float, y: Float) {
        scrollRest += dy
        val lines = (scrollRest / cellH).toInt()
        if (lines == 0) return
        scrollRest -= lines * cellH
        scrollLines(lines, x, y)
    }

    /** Positive is towards older output. The application gets it if it wants the mouse or has no scrollback. */
    private fun scrollLines(lines: Int, x: Float, y: Float) {
        if (handle == 0L) return
        when {
            mode and MOUSE_MODE != 0 -> repeat(abs(lines)) {
                Native.mouse(handle, if (lines > 0) 64 else 65, true, false, colAt(x), rowAt(y), 0)
            }
            mode and ALT_SCREEN != 0 -> if (mode and ALTERNATE_SCROLL != 0) repeat(abs(lines)) {
                Native.key(handle, if (lines > 0) KeyEvent.KEYCODE_DPAD_UP else KeyEvent.KEYCODE_DPAD_DOWN, 0)
            }
            else -> Native.scroll(handle, lines)
        }
    }

    private fun clearSelection() {
        if (handle != 0L) Native.selectClear(handle)
        host.hideSelectionMenu()
    }

    private fun selectTo(x: Float, y: Float) {
        // Dragging past an edge scrolls.
        if (y < 0) Native.scroll(handle, 1) else if (y > height) Native.scroll(handle, -1)
        Native.selectUpdate(handle, colAt(x), rowAt(y), rightHalf(x))
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.isFromSource(InputDevice.SOURCE_MOUSE)) return onMouse(e)
        if (e.actionMasked == MotionEvent.ACTION_DOWN) scaling = false
        pinch.onTouchEvent(e)
        gestures.onTouchEvent(e)
        if (touchSelecting && handle != 0L) when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> selectTo(e.x, e.y)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                touchSelecting = false
                host.showSelectionMenu(e.x, e.y)
            }
        }
        return true
    }

    // --- Mouse ---

    /** The button reported to the application, or -1. */
    private var reported = -1
    private var mouseSelecting = false
    private var clicks = 0
    private var lastClick = 0L
    private var lastCell = -1
    private var hoverCell = -1

    private fun mods(e: MotionEvent) = modsOf(e.metaState)

    private fun onMouse(e: MotionEvent): Boolean {
        val h = handle
        if (h == 0L) return true
        val col = colAt(e.x)
        val row = rowAt(e.y)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                requestFocus()
                host.hideSelectionMenu()
                val button = when {
                    e.buttonState and MotionEvent.BUTTON_SECONDARY != 0 -> 2
                    e.buttonState and MotionEvent.BUTTON_TERTIARY != 0 -> 1
                    else -> 0
                }
                // Shift takes the mouse back from the application, as in xterm.
                val shift = e.metaState and KeyEvent.META_SHIFT_ON != 0
                if (!shift && Native.mouse(h, button, true, false, col, row, mods(e))) {
                    reported = button
                    hoverCell = row * cols + col
                } else when (button) {
                    2 -> host.showSelectionMenu(e.x, e.y)
                    1 -> host.paste()
                    else -> {
                        if (e.metaState and KeyEvent.META_CTRL_ON != 0) {
                            Native.linkAt(h, col, row)?.let { host.openLink(it) }
                            return true
                        }
                        val cell = row * cols + col
                        val again = cell == lastCell && e.eventTime - lastClick < ViewConfiguration.getDoubleTapTimeout()
                        clicks = if (again) clicks % 3 + 1 else 1
                        lastClick = e.eventTime
                        lastCell = cell
                        mouseSelecting = true
                        if (clicks == 1) Native.selectClear(h)
                        Native.selectStart(h, clicks - 1, col, row, rightHalf(e.x))
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> when {
                reported >= 0 -> if (row * cols + col != hoverCell) {
                    hoverCell = row * cols + col
                    Native.mouse(h, reported, true, true, col, row, mods(e))
                }
                mouseSelecting -> selectTo(e.x, e.y)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (reported >= 0) Native.mouse(h, reported, false, false, col, row, mods(e))
                reported = -1
                mouseSelecting = false
            }
        }
        return true
    }

    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        if (!e.isFromSource(InputDevice.SOURCE_CLASS_POINTER) || handle == 0L) return super.onGenericMotionEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_SCROLL -> {
                val notches = e.getAxisValue(MotionEvent.AXIS_VSCROLL)
                if (e.metaState and KeyEvent.META_CTRL_ON != 0) {
                    setFontSize(look.fontSize + if (notches > 0) 1 else -1)
                } else {
                    scrollPixels(notches * 3 * cellH, e.x, e.y)
                }
            }
            MotionEvent.ACTION_HOVER_MOVE -> {
                val cell = rowAt(e.y) * cols + colAt(e.x)
                if (cell != hoverCell) {
                    hoverCell = cell
                    Native.mouse(handle, 3, true, true, colAt(e.x), rowAt(e.y), mods(e))
                }
            }
            else -> return super.onGenericMotionEvent(e)
        }
        return true
    }

    // --- Keys ---

    private var deadKey = 0

    private fun modsOf(meta: Int) = (if (meta and KeyEvent.META_SHIFT_ON != 0) Native.SHIFT else 0) or
        (if (meta and KeyEvent.META_ALT_ON != 0) Native.ALT else 0) or
        (if (meta and KeyEvent.META_CTRL_ON != 0) Native.CTRL else 0)

    /** A key of the keys bar. */
    fun tapKey(keycode: Int) {
        type { Native.key(handle, keycode, host.takeLatchedMods()) }
    }

    fun typeText(string: String) {
        if (string == "\n") return tapKey(KeyEvent.KEYCODE_ENTER)
        type { Native.text(handle, string, host.takeLatchedMods()) }
    }

    private inline fun type(send: () -> Unit) {
        if (handle == 0L) return
        host.hideSelectionMenu()
        restartBlink()
        send()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val h = handle
        if (h == 0L || KeyEvent.isModifierKey(keyCode)) return super.onKeyDown(keyCode, event)
        if (shortcut(keyCode, event)) return true
        if (session?.state == Session.State.ENDED && keyCode in ENTERS) {
            if (event.repeatCount == 0) session?.start()
            return true
        }

        var mods = modsOf(event.metaState)
        var meta = event.metaState and KeyEvent.META_CTRL_MASK.inv()
        // AltGr types the characters printed on the key; Alt is a modifier.
        val altGr = meta and KeyEvent.META_ALT_RIGHT_ON != 0 && event.getUnicodeChar(meta) != 0
        if (altGr) mods = mods and Native.ALT.inv() else meta = meta and KeyEvent.META_ALT_MASK.inv()

        var c = event.getUnicodeChar(meta)
        if (c < ' '.code || c == 0x7F) {
            // Not text; mods of a latch are used up only if this is a key we know.
            if (!isKey(keyCode)) return super.onKeyDown(keyCode, event)
            type { Native.key(h, keyCode, mods or host.takeLatchedMods()) }
            return true
        }
        if (isKey(keyCode)) {
            // Tab and Enter have a "character" too.
            type { Native.key(h, keyCode, mods or host.takeLatchedMods()) }
            return true
        }
        if (c and KeyCharacterMap.COMBINING_ACCENT != 0) {
            deadKey = c and KeyCharacterMap.COMBINING_ACCENT_MASK
            return true
        }
        if (deadKey != 0) {
            val composed = KeyCharacterMap.getDeadChar(deadKey, c)
            if (composed != 0) c = composed
            deadKey = 0
        }
        type { Native.text(h, String(Character.toChars(c)), (mods and Native.SHIFT.inv()) or host.takeLatchedMods()) }
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        if (isKey(keyCode)) true else super.onKeyUp(keyCode, event)

    private fun isKey(code: Int) = code in KEYS || code in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12

    private fun shortcut(code: Int, e: KeyEvent): Boolean {
        val ctrl = e.isCtrlPressed
        val shift = e.isShiftPressed
        when {
            ctrl && shift && code == KeyEvent.KEYCODE_C -> host.copySelection()
            ctrl && shift && code == KeyEvent.KEYCODE_V -> host.paste()
            shift && !ctrl && code == KeyEvent.KEYCODE_INSERT -> host.paste()
            ctrl && shift && code == KeyEvent.KEYCODE_W -> host.switchSession(0)
            ctrl && code == KeyEvent.KEYCODE_TAB -> host.switchSession(if (shift) -1 else 1)
            ctrl && code in PLUS -> setFontSize(look.fontSize + 1)
            ctrl && code in MINUS -> setFontSize(look.fontSize - 1)
            shift && !ctrl && code == KeyEvent.KEYCODE_PAGE_UP && mode and ALT_SCREEN == 0 -> Native.scroll(handle, rows - 1)
            shift && !ctrl && code == KeyEvent.KEYCODE_PAGE_DOWN && mode and ALT_SCREEN == 0 -> Native.scroll(handle, 1 - rows)
            else -> return false
        }
        return true
    }

    // --- On-screen keyboard ---

    /** Whether to offer the on-screen keyboard an input connection. Hardware keys never go through it. */
    var softKeyboard = false

    override fun onCheckIsTextEditor() = softKeyboard

    override fun onCreateInputConnection(attrs: EditorInfo): InputConnection? {
        if (!softKeyboard) return null
        // No suggestions, no composition, and Enter is Enter; as in rust-rdp.
        attrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        attrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_ENTER_ACTION or EditorInfo.IME_ACTION_NONE
        return object : BaseInputConnection(this, false) {
            private var composing = ""

            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                composing = ""
                if (session?.state == Session.State.ENDED && text.toString() == "\n") session?.start()
                else if (text.isNotEmpty()) typeText(text.toString())
                return true
            }

            // Keyboards that compose regardless: held back until final.
            override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
                composing = text.toString()
                return true
            }

            override fun finishComposingText(): Boolean {
                val text = composing
                composing = ""
                if (text.isNotEmpty()) typeText(text)
                return true
            }

            override fun performEditorAction(action: Int): Boolean {
                key(KeyEvent.KEYCODE_ENTER)
                return true
            }

            override fun deleteSurroundingText(before: Int, after: Int): Boolean {
                repeat(max(before, 1)) { key(KeyEvent.KEYCODE_DEL) }
                return true
            }

            private fun key(code: Int) {
                onKeyDown(code, KeyEvent(KeyEvent.ACTION_DOWN, code))
            }
        }
    }

    private companion object {
        const val BLINK_MS = 530L

        // See `Terminal::snapshot` and alacritty's cell flags in the Rust core.
        const val HEADER = 12
        const val CELL = 5
        const val BOLD = 1 shl 1
        const val ITALIC = 1 shl 2
        const val UNDERLINE = 1 shl 3
        const val WIDE = 1 shl 5
        const val SPACER = 1 shl 6
        const val STRIKEOUT = 1 shl 9
        const val DOUBLE_UNDERLINE = 1 shl 11
        const val UNDERCURL = 1 shl 12
        const val DOTTED_UNDERLINE = 1 shl 13
        const val DASHED_UNDERLINE = 1 shl 14
        const val LINK = 1 shl 16
        const val EXTRA = 1 shl 17
        const val DEFAULT_BG = 1 shl 18
        const val UNDERLINES = UNDERLINE or DOUBLE_UNDERLINE or UNDERCURL or DOTTED_UNDERLINE or DASHED_UNDERLINE
        const val STYLE = BOLD or ITALIC or STRIKEOUT or UNDERLINES or LINK

        // alacritty's TermMode.
        const val MOUSE_MODE = (1 shl 3) or (1 shl 6) or (1 shl 13)
        const val ALT_SCREEN = 1 shl 12
        const val ALTERNATE_SCROLL = 1 shl 15

        val ENTERS = setOf(KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)
        val PLUS = setOf(KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_NUMPAD_ADD)
        val MINUS = setOf(KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_NUMPAD_SUBTRACT)

        /** The non-text keys `encode_key` knows, besides F1-F12. */
        val KEYS = ENTERS + setOf(
            KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_MOVE_HOME, KeyEvent.KEYCODE_MOVE_END, KeyEvent.KEYCODE_INSERT,
            KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN,
        )
    }
}
