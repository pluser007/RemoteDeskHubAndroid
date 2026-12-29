package com.remotedeskhub.android

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharsetDecoder
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class TermCell(
    var ch: Char = ' ',
    var fg: Int = 0xFFD4D4D4.toInt(),
    var bg: Int = 0xFF000000.toInt(),
    var bold: Boolean = false,
    var underline: Boolean = false,
    var inverse: Boolean = false
)

/** VT100/xterm ANSI screen emulator with scrollback history. */
class AnsiBuffer(var cols: Int = 80, var rows: Int = 24) {
    private val lines = ArrayList<Array<TermCell>>()
    private var curRow = 0 // absolute index into lines
    private var curCol = 0
    private var savedRow = 0
    private var savedCol = 0
    private var fg = 0xFFD4D4D4.toInt()
    private var bg = 0xFF000000.toInt()
    private var bold = false
    private var underline = false
    private var inverse = false
    private val maxHistory = 2000
    var scrollBack = 0 // lines scrolled up from bottom
        private set

    private val decoder: CharsetDecoder = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE)
    private val pending = java.io.ByteArrayOutputStream()

    private enum class State { NORMAL, ESC, CSI, OSC }
    private var state = State.NORMAL
    private val csi = StringBuilder()
    private val osc = StringBuilder()

    init { reset() }

    fun reset() {
        lines.clear()
        repeat(rows) { lines.add(newLine()) }
        curRow = 0; curCol = 0; scrollBack = 0
        fg = 0xFFD4D4D4.toInt(); bg = 0xFF000000.toInt()
        bold = false; underline = false; inverse = false
        state = State.NORMAL; csi.clear(); osc.clear()
    }

    fun resize(newCols: Int, newRows: Int) {
        if (newCols <= 0 || newRows <= 0 || (newCols == cols && newRows == rows)) return
        val oldLines = ArrayList(lines)
        val oldRow = curRow
        cols = newCols; rows = newRows
        lines.clear()
        for (old in oldLines) {
            val nl = newLine()
            for (c in 0 until min(cols, old.size)) nl[c] = old[c].copy()
            lines.add(nl)
        }
        while (lines.size < rows) lines.add(newLine())
        curRow = min(oldRow, lines.size - 1)
        curCol = min(curCol, cols - 1)
    }

    private fun newLine() = Array(cols) { TermCell() }

    fun feed(bytes: ByteArray) {
        pending.write(bytes)
    }

    /** Call periodically to flush decoded characters into the screen. */
    fun flush() {
        if (pending.size() == 0) return
        val raw = pending.toByteArray()
        pending.reset()
        val cb = decoder.decode(ByteBuffer.wrap(raw))
        for (ch in cb.array().copyOfRange(cb.position(), cb.limit())) process(ch)
    }

    private fun ensureRow(idx: Int): Array<TermCell> {
        while (lines.size <= idx) {
            lines.add(newLine())
            if (lines.size > rows + maxHistory) lines.removeAt(0)
        }
        return lines[idx]
    }

    private fun line(idx: Int): Array<TermCell> = if (idx in 0 until lines.size) lines[idx] else ensureRow(idx)

    private fun scrollUpOne() {
        if (curRow == lines.size - 1) {
            lines.add(newLine())
            if (lines.size > rows + maxHistory) lines.removeAt(0)
        }
    }

    private fun newline() {
        curCol = 0
        if (curRow + 1 >= lines.size) scrollUpOne()
        curRow++
    }

    private fun process(ch: Char) {
        when (state) {
            State.NORMAL -> when (ch) {
                '\u001B' -> { state = State.ESC; csi.clear(); osc.clear() }
                '\r' -> curCol = 0
                '\n' -> newline()
                '\b' -> if (curCol > 0) curCol--
                '\t' -> curCol = min(cols - 1, (curCol / 8 + 1) * 8)
                '\u0007' -> {}
                else -> {
                    if (ch >= ' ' || ch == '\u00A0') {
                        // Do not force scrollBack to 0 here: incoming output must not
                        // yank the user out of scrollback history. Sending a command
                        // (or tapping the scrollbar bottom) returns to the live prompt.
                        val ln = line(curRow)
                        if (curCol >= cols) { curCol = 0; if (curRow + 1 >= lines.size) scrollUpOne(); curRow++ }
                        ln[curCol] = TermCell(ch, fg, bg, bold, underline, inverse)
                        curCol++
                    }
                }
            }
            State.ESC -> when (ch) {
                '[' -> { state = State.CSI; csi.clear() }
                ']' -> { state = State.OSC; osc.clear() }
                'P', 'X', '^', '_' -> state = State.OSC // DCS / SOS / PM / APC
                else -> state = State.NORMAL
            }
            State.CSI -> {
                if (ch in '@'..'~') { handleCsi(ch, csi.toString()); state = State.NORMAL }
                else if (csi.length < 64) csi.append(ch)
                else state = State.NORMAL
            }
            State.OSC -> {
                if (ch == '\u0007' || (ch == '\\' && osc.lastOrNull() == '\u001B')) state = State.NORMAL
                else if (osc.length < 4096) osc.append(ch)
            }
        }
    }

    private fun csiParams(raw: String): IntArray {
        if (raw.isEmpty()) return intArrayOf()
        return raw.split(';').map { it.trim().toIntOrNull() ?: 0 }.toIntArray()
    }

    private fun handleCsi(final: Char, raw: String) {
        val p = csiParams(raw)
        fun arg(i: Int, def: Int = 1): Int = if (i < p.size && p[i] > 0) p[i] else def
        when (final) {
            'A' -> curRow = max(0, curRow - arg(0))
            'B' -> curRow = min(lines.size - 1, curRow + arg(0))
            'C' -> curCol = min(cols - 1, curCol + arg(0))
            'D' -> curCol = max(0, curCol - arg(0))
            'E' -> { curRow = min(lines.size - 1, curRow + arg(0)); curCol = 0 }
            'F' -> { curRow = max(0, curRow - arg(0)); curCol = 0 }
            'G', '`' -> curCol = min(cols - 1, arg(0) - 1)
            'H', 'f' -> { curRow = max(0, arg(0) - 1); curCol = min(cols - 1, arg(1) - 1) }
            'J' -> when (p.firstOrNull() ?: 0) {
                0 -> clearRegion(curRow, curCol, curRow, cols - 1)
                1 -> clearRegion(0, 0, curRow, curCol)
                2, 3 -> { for (r in 0 until lines.size) clearRegion(r, 0, r, cols - 1); curRow = 0; curCol = 0 }
            }
            'K' -> when (p.firstOrNull() ?: 0) {
                0 -> clearRegion(curRow, curCol, curRow, cols - 1)
                1 -> clearRegion(curRow, 0, curRow, curCol)
                2 -> clearRegion(curRow, 0, curRow, cols - 1)
            }
            'm' -> applySgr(p)
            's' -> { savedRow = curRow; savedCol = curCol }
            'u' -> { curRow = min(lines.size - 1, savedRow); curCol = min(cols - 1, savedCol) }
            'S' -> repeat(arg(0)) { scrollUpOne(); curRow++ }
            'T' -> {}
            'L', 'M', 'P', '@' -> {} // insert/delete lines/chars (rare in shell output)
            'h', 'l' -> {} // DEC private modes
        }
    }

    private fun clearRegion(r1: Int, c1: Int, r2: Int, c2: Int) {
        for (r in max(0, r1)..min(lines.size - 1, r2)) {
            val ln = line(r)
            for (c in max(0, c1)..min(cols - 1, c2)) ln[c] = TermCell(' ', fg, bg)
        }
    }

    private fun ansiColor(idx: Int, bright: Boolean): Int {
        val base = intArrayOf(
            0xFF000000.toInt(), 0xFFCD3131.toInt(), 0xFF0DBC79.toInt(), 0xFFE5E510.toInt(),
            0xFF2472C8.toInt(), 0xFFBC3FBC.toInt(), 0xFF11A8CD.toInt(), 0xFFE5E5E5.toInt()
        )
        val brightBase = intArrayOf(
            0xFF666666.toInt(), 0xFFF14C4C.toInt(), 0xFF23D18B.toInt(), 0xFFF5F543.toInt(),
            0xFF3B8EEA.toInt(), 0xFFD670D6.toInt(), 0xFF29B8DB.toInt(), 0xFFFFFFFF.toInt()
        )
        return if (bright) brightBase[idx and 7] else base[idx and 7]
    }

    private fun xterm256(n: Int): Int {
        if (n < 16) return ansiColor(n and 7, n >= 8)
        if (n < 232) {
            val v = n - 16
            val level = intArrayOf(0, 95, 135, 175, 215, 255)
            val r = level[v / 36]
            val g = level[(v / 6) % 6]
            val b = level[v % 6]
            return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        val g = 8 + (n - 232) * 10
        return (0xFF shl 24) or (g shl 16) or (g shl 8) or g
    }

    private fun applySgr(p: IntArray) {
        if (p.isEmpty()) { fg = 0xFFD4D4D4.toInt(); bg = 0xFF000000.toInt(); bold = false; underline = false; inverse = false; return }
        var i = 0
        while (i < p.size) {
            when (val a = p[i]) {
                0 -> { fg = 0xFFD4D4D4.toInt(); bg = 0xFF000000.toInt(); bold = false; underline = false; inverse = false }
                1 -> bold = true
                4 -> underline = true
                7 -> inverse = true
                22 -> bold = false
                24 -> underline = false
                27 -> inverse = false
                39 -> fg = 0xFFD4D4D4.toInt()
                49 -> bg = 0xFF000000.toInt()
                in 30..37 -> fg = ansiColor(a - 30, false)
                in 40..47 -> bg = ansiColor(a - 40, false)
                in 90..97 -> fg = ansiColor(a - 90, true)
                in 100..107 -> bg = ansiColor(a - 100, true)
                38, 48 -> {
                    if (i + 2 < p.size && p[i + 1] == 5) {
                        val c = xterm256(p[i + 2]); if (a == 38) fg = c else bg = c; i += 2
                    } else if (i + 4 < p.size && p[i + 1] == 2) {
                        val c = (0xFF shl 24) or (p[i + 2] shl 16) or (p[i + 3] shl 8) or p[i + 4]
                        if (a == 38) fg = c else bg = c; i += 4
                    }
                }
            }
            i++
        }
    }

    fun maxScrollBack(visibleRows: Int = rows): Int = max(0, lines.size - visibleRows)

    fun scrollBy(delta: Int, visibleRows: Int = rows) {
        scrollBack = (scrollBack + delta).coerceIn(0, maxScrollBack(visibleRows))
    }

    fun setScrollBack(value: Int, visibleRows: Int = rows) {
        scrollBack = value.coerceIn(0, maxScrollBack(visibleRows))
    }

    /** Jump back to the live bottom (latest output / prompt). */
    fun scrollToBottom() { scrollBack = 0 }

    fun visibleLines(): List<Array<TermCell>> {
        val end = lines.size - scrollBack
        val start = max(0, end - rows)
        return lines.subList(start, min(lines.size, end))
    }

    fun cursorVisible(): Boolean = scrollBack == 0
    fun cursorPosition(): Pair<Int, Int> = Pair(curRow - (lines.size - min(lines.size, rows)), curCol)
    /** Absolute index of the cursor line inside the backing line list. */
    fun cursorRowAbsolute(): Int = curRow
    fun cursorCol(): Int = curCol
    fun lineCount(): Int = lines.size
    fun lineAt(idx: Int): Array<TermCell>? = if (idx in lines.indices) lines[idx] else null
}

class TerminalView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {
    val buffer = AnsiBuffer()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        isFakeBoldText = false
    }
    private val boldTypeface: Typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    private var cellW = 18f
    private var cellH = 34f
    /** Character size in sp, configured per SSH session. */
    private var fontSizeSp = 14f
    var onSizeChangedListener: ((cols: Int, rows: Int, widthPx: Int, heightPx: Int) -> Unit)? = null

    // Scrollback gesture / scrollbar state.
    private val density = resources.displayMetrics.density
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var barTrackTop = 0f
    private var barTrackH = 0f
    private var barThumbH = 0f
    private var barX = 0f
    private var barW = 4f * density
    private var barHighlightUntil = 0L
    private var draggingBar = false
    private var twoFingerDrag = false
    private var lastDragY = 0f
    private var pendingLines = 0f

    init { applyMetrics() }

    private fun applyMetrics() {
        paint.textSize = fontSizeSp * resources.displayMetrics.density
        val fm = paint.fontMetrics
        cellH = (fm.descent - fm.ascent) * 1.08f
        cellW = paint.measureText("M").coerceAtLeast(8f)
    }

    fun setFontSize(sp: Float) {
        val next = sp.coerceIn(8f, 32f)
        if (next == fontSizeSp) return
        fontSizeSp = next
        applyMetrics()
        postInvalidate()
    }

    fun cellWidthPx(): Float = cellW
    fun cellHeightPx(): Float = cellH

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyMetrics()
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.BLACK)
        buffer.flush()

        // Keep the cursor anchored to the bottom of the VISIBLE area. When the soft
        // keyboard appears, the view shrinks: we show the last `visRows` lines ending at
        // the cursor, bottom-aligned, so the prompt/latest output is never pushed off
        // screen. The remote PTY size is NOT changed by the keyboard.
        val availH = (height - paddingTop - paddingBottom).coerceAtLeast(1)
        val visRows = max(1, (availH / cellH).toInt())
        val cursor = buffer.cursorRowAbsolute()
        val total = buffer.lineCount()
        val start: Int
        val end: Int
        val baseY: Float
        if (buffer.scrollBack == 0 && total > 0) {
            start = maxOf(0, minOf(total - visRows, cursor - visRows + 1))
            end = minOf(total, maxOf(start + visRows, cursor + 1))
            val drawnRows = end - start
            baseY = (height - paddingBottom - drawnRows * cellH).coerceAtLeast(paddingTop.toFloat())
        } else {
            // Show scrollback history from the top of the visible area; use visRows
            // (actual on-screen rows) rather than buffer.rows so keyboard-driven
            // viewport changes never draw past the bottom.
            end = total - minOf(buffer.scrollBack, maxOf(0, total - visRows))
            start = maxOf(0, end - visRows)
            baseY = (height - paddingBottom - (end - start) * cellH).coerceAtLeast(paddingTop.toFloat())
        }

        for (idx in start until end) {
            val ln = buffer.lineAt(idx) ?: continue
            val r = idx - start
            val y = baseY + r * cellH
            var c = 0
            while (c < ln.size) {
                val cell = ln[c]
                val x = paddingLeft + c * cellW
                val fg = if (cell.inverse) cell.bg else cell.fg
                val bg = if (cell.inverse) cell.fg else cell.bg
                if (bg != Color.BLACK && bg != 0xFF000000.toInt()) {
                    paint.color = bg
                    canvas.drawRect(x, y, x + cellW, y + cellH, paint)
                }
                if (cell.ch != ' ') {
                    paint.color = fg
                    paint.typeface = if (cell.bold) boldTypeface else Typeface.MONOSPACE
                    canvas.drawText(cell.ch.toString(), x, y - paint.fontMetrics.ascent, paint)
                    if (cell.underline) canvas.drawLine(x, y + cellH - 2, x + cellW, y + cellH - 2, paint)
                }
                c++
            }
        }
        if (buffer.cursorVisible()) {
            val cr = cursor - start
            val cc = buffer.cursorCol()
            if (cr in 0 until (end - start) && cc in 0 until buffer.cols) {
                paint.color = 0x80CCCCCC.toInt()
                canvas.drawRect(paddingLeft + cc * cellW, baseY + cr * cellH,
                    paddingLeft + (cc + 1) * cellW, baseY + (cr + 1) * cellH, paint)
            }
        }
        drawScrollbar(canvas, start, visRows, total)
    }

    /** Slim right-edge scrollbar showing position in scrollback history. */
    private fun drawScrollbar(canvas: Canvas, start: Int, visRows: Int, total: Int) {
        val trackH = (height - paddingTop - paddingBottom).coerceAtLeast(1).toFloat()
        barTrackTop = paddingTop.toFloat()
        barTrackH = trackH
        barX = (width - paddingRight - barW - 2 * density).coerceAtLeast(0f)
        val maxScroll = buffer.maxScrollBack(visRows)
        if (total <= visRows || maxScroll <= 0) {
            barThumbH = 0f
            return
        }
        val thumbH = max(24f * density, trackH * visRows / total)
        val frac = (start.toFloat() / maxOf(1, total - visRows)).coerceIn(0f, 1f)
        val thumbTop = barTrackTop + (trackH - thumbH) * frac
        barThumbH = thumbH
        val active = draggingBar || twoFingerDrag || System.currentTimeMillis() < barHighlightUntil
        barPaint.color = if (active) 0x55FFFFFF.toInt() else 0x1CFFFFFF.toInt()
        canvas.drawRect(barX, barTrackTop, barX + barW, barTrackTop + trackH, barPaint)
        barPaint.color = if (active) 0xE0BBBBBB.toInt() else 0x66AAAAAA.toInt()
        canvas.drawRoundRect(barX, thumbTop, barX + barW, thumbTop + thumbH,
            barW / 2f, barW / 2f, barPaint)
    }

    private fun averageY(ev: MotionEvent): Float {
        var sum = 0f
        for (i in 0 until ev.pointerCount) sum += ev.getY(i)
        return sum / ev.pointerCount
    }

    private fun visibleRows(): Int {
        val availH = (height - paddingTop - paddingBottom).coerceAtLeast(1)
        return max(1, (availH / cellH).toInt())
    }

    private fun setBarFromY(y: Float) {
        val maxScroll = buffer.maxScrollBack(visibleRows())
        if (maxScroll <= 0 || barTrackH <= 0 || barThumbH <= 0) return
        val span = (barTrackH - barThumbH).coerceAtLeast(1f)
        val frac = ((y - barTrackTop - barThumbH / 2f) / span).coerceIn(0f, 1f)
        buffer.setScrollBack((frac * maxScroll).roundToInt(), visibleRows())
    }

    /**
     * Two-finger vertical drag scrolls through history (drag down = older lines,
     * drag up = back to bottom). A single finger on the right-edge scrollbar also
     * drags the thumb directly. Single-finger touches elsewhere are ignored so the
     * on-screen keyboard and system gestures remain unaffected.
     */
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val hitBar = barTrackH > 0 && barThumbH > 0 &&
                    event.x >= barX - 14 * density
                draggingBar = hitBar
                twoFingerDrag = false
                lastDragY = event.y
                pendingLines = 0f
                if (hitBar) {
                    setBarFromY(event.y)
                    barHighlightUntil = System.currentTimeMillis() + 1500L
                    postInvalidate()
                }
                // Always consume DOWN so a second finger's ACTION_POINTER_DOWN reaches
                // this view when the user starts the two-finger scroll gesture.
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount >= 2) {
                    draggingBar = false
                    twoFingerDrag = true
                    lastDragY = averageY(event)
                    pendingLines = 0f
                    parent?.requestDisallowInterceptTouchEvent(true)
                    barHighlightUntil = System.currentTimeMillis() + 1500L
                    postInvalidate()
                    return true
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (draggingBar) {
                    setBarFromY(event.y)
                    barHighlightUntil = System.currentTimeMillis() + 1500L
                    postInvalidate()
                    return true
                }
                if (twoFingerDrag || event.pointerCount >= 2) {
                    twoFingerDrag = true
                    val y = averageY(event)
                    pendingLines += (y - lastDragY) / cellH
                    lastDragY = y
                    val whole = pendingLines.toInt()
                    if (whole != 0) {
                        pendingLines -= whole
                        buffer.scrollBy(whole, visibleRows())
                        barHighlightUntil = System.currentTimeMillis() + 1500L
                        postInvalidate()
                    }
                    return true
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (event.pointerCount <= 2) {
                    twoFingerDrag = false
                    pendingLines = 0f
                } else {
                    // One finger lifted, keep scrolling with the remaining anchor.
                    val idx = event.actionIndex
                    val remaining = (0 until event.pointerCount).filter { it != idx }
                    lastDragY = remaining.map { event.getY(it) }.average().toFloat()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                draggingBar = false
                twoFingerDrag = false
                pendingLines = 0f
                parent?.requestDisallowInterceptTouchEvent(false)
                postInvalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
