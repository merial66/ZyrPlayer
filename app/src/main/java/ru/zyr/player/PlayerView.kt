package ru.zyr.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Ретро-экран плеера: спектр, пиковые индикаторы L/R, строка трека, кнопки. */
class PlayerView(context: Context) : View(context) {

    interface Listener {
        fun onPrev()
        fun onPlayPause()
        fun onNext()
        fun onVolume(delta: Int)
        fun onSeek(fraction: Float)
    }

    companion object {
        const val BANDS = 24   // полос на каждый канал
        private const val SEGS = 20
        private const val METER_SEGS = 40
        private const val BG = 0xFF140A18.toInt()
        private const val GREEN = 0xFF1FD6A0.toInt()
        private const val ORANGE = 0xFFFF7A1A.toInt()
        private const val RED = 0xFFFF3B1F.toInt()
        private const val DIM = 0xFF2B1F2E.toInt()
        private const val CREAM = 0xFFF1E6C8.toInt()
        private const val BEIGE = 0xFFE8DCC0.toInt()
        private const val INK = 0xFFB3261E.toInt()
    }

    var listener: Listener? = null
    var title = "..."
    var trackNo = 0
    var trackCount = 0
    var posMs = 0
    var durMs = 0
    var playing = false
    var volumePct = 100

    private val target = FloatArray(BANDS * 2)
    private val disp = FloatArray(BANDS * 2)
    private val peaks = FloatArray(BANDS * 2)
    @Volatile private var tL = 0f
    @Volatile private var tR = 0f
    private var dL = 0f
    private var dR = 0f
    private var pL = 0f
    private var pR = 0f

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rPrev = RectF()
    private val rPlay = RectF()
    private val rNext = RectF()
    private val rVolDn = RectF()
    private val rVolUp = RectF()
    private val rProg = RectF()

    fun feedSpectrum(l: FloatArray, r: FloatArray) {
        System.arraycopy(l, 0, target, 0, min(l.size, BANDS))
        System.arraycopy(r, 0, target, BANDS, min(r.size, BANDS))
    }
    fun feedLevels(l: Float, r: Float) { tL = l; tR = r }
    fun clearLevels() { target.fill(0f); tL = 0f; tR = 0f }

    private fun text(c: Canvas, s: String, x: Float, y: Float, size: Float, color: Int,
                     align: Paint.Align = Paint.Align.LEFT, bold: Boolean = true) {
        p.style = Paint.Style.FILL
        p.color = color
        p.textSize = size
        p.textAlign = align
        p.typeface = Typeface.create(Typeface.MONOSPACE, if (bold) Typeface.BOLD else Typeface.NORMAL)
        c.drawText(s, x, y, p)
    }

    private fun fit(s: String, size: Float, maxW: Float): String {
        p.textSize = size
        p.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        val n = p.breakText(s, true, maxW, null)
        return if (n >= s.length) s else s.substring(0, max(0, n - 1)) + "…"
    }

    private fun segColor(k: Int, n: Int): Int {
        val r = k.toFloat() / n
        return when { r < 0.70f -> GREEN; r < 0.90f -> ORANGE; else -> RED }
    }

    private fun fmt(ms: Int): String {
        val s = ms / 1000
        return "%d:%02d".format(s / 60, s % 60)
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val u = h / 1080f
        val m = 48f * u
        c.drawColor(BG)

        // затухание столбиков и пиков
        for (i in 0 until BANDS * 2) {
            disp[i] = if (target[i] > disp[i]) target[i] else max(0f, disp[i] - 0.035f)
            peaks[i] = if (disp[i] > peaks[i]) disp[i] else max(0f, peaks[i] - 0.008f)
        }
        dL = if (tL > dL) tL else max(0f, dL - 0.04f)
        dR = if (tR > dR) tR else max(0f, dR - 0.04f)
        pL = if (dL > pL) dL else max(0f, pL - 0.01f)
        pR = if (dR > pR) dR else max(0f, pR - 0.01f)

        // шапка
        val tri = Path().apply {
            moveTo(m, 44 * u); lineTo(m + 26 * u, 44 * u); lineTo(m + 13 * u, 66 * u); close()
        }
        p.style = Paint.Style.FILL; p.color = CREAM; c.drawPath(tri, p)
        text(c, "PEAK PROGRAM METER", m + 44 * u, 66 * u, 32 * u, CREAM)
        text(c, "ЗЫРЬ PLAYER", w - m, 66 * u, 32 * u, CREAM, Paint.Align.RIGHT)
        p.color = GREEN; c.drawRect(m, 82 * u, w - m, 86 * u, p)

        // спектр
        val top = 110 * u
        val bottom = 560 * u
        val gapC = 24 * u
        val chW = (w - 2 * m - gapC) / 2
        val bw = chW / BANDS
        val segH = (bottom - top) / SEGS
        for (i in 0 until BANDS * 2) {
            val x = m + (i / BANDS) * (chW + gapC) + (i % BANDS) * bw
            val on = (disp[i] * SEGS).roundToInt()
            val pk = (peaks[i] * SEGS).roundToInt().coerceIn(0, SEGS)
            for (k in 0 until SEGS) {
                val y = bottom - (k + 1) * segH
                p.style = Paint.Style.FILL
                p.color = when {
                    k < on -> segColor(k, SEGS)
                    k == pk - 1 && pk > 0 -> RED
                    else -> DIM
                }
                c.drawRect(x + bw * 0.1f, y + 2 * u, x + bw * 0.9f, y + segH - 2 * u, p)
            }
        }

        // индикаторы L / R
        drawMeter(c, "LEFT", m, 600 * u, w - m, u, dL, pL)
        drawMeter(c, "RIGHT", m, 662 * u, w - m, u, dR, pR)

        // строка трека
        val strip = RectF(m, 732 * u, w - m, 800 * u)
        p.style = Paint.Style.FILL; p.color = BEIGE
        c.drawRoundRect(strip, 8 * u, 8 * u, p)
        val stW = 200 * u
        val line = "%03d - %s".format(trackNo, title)
        text(c, fit(line, 36 * u, strip.width() - stW - 40 * u), strip.left + 20 * u,
            strip.centerY() + 12 * u, 36 * u, INK)
        val st = RectF(strip.right - stW, strip.top, strip.right, strip.bottom)
        p.color = RED; c.drawRoundRect(st, 8 * u, 8 * u, p)
        text(c, "STEREO", st.centerX(), st.centerY() + 12 * u, 34 * u, BEIGE, Paint.Align.CENTER)

        // статус
        val ty = 838 * u
        text(c, "${fmt(posMs)} / ${fmt(durMs)}", m, ty, 30 * u, CREAM)
        text(c, "VOL $volumePct%", w / 2, ty, 30 * u, CREAM, Paint.Align.CENTER)
        text(c, "$trackCount FILES", w - m, ty, 30 * u, CREAM, Paint.Align.RIGHT)

        // прогресс
        rProg.set(m, 856 * u, w - m, 876 * u)
        p.style = Paint.Style.FILL; p.color = DIM; c.drawRect(rProg, p)
        if (durMs > 0) {
            p.color = GREEN
            c.drawRect(rProg.left, rProg.top, rProg.left + rProg.width() * posMs / durMs, rProg.bottom, p)
        }

        // кнопки
        val by = 920 * u
        val bh = 110 * u
        val gap = 20 * u
        val bwid = (w - 2 * m - 4 * gap) / 5
        val rects = arrayOf(rPrev, rPlay, rNext, rVolDn, rVolUp)
        val labels = arrayOf("|<<", if (playing) "PAUSE" else "PLAY", ">>|", "VOL -", "VOL +")
        for (i in 0..4) {
            val r = rects[i]
            r.set(m + i * (bwid + gap), by, m + i * (bwid + gap) + bwid, by + bh)
            val active = (i == 1 && playing)
            p.style = Paint.Style.FILL; p.color = if (active) GREEN else 0xFF1E1420.toInt()
            c.drawRoundRect(r, 12 * u, 12 * u, p)
            p.style = Paint.Style.STROKE; p.strokeWidth = 3 * u; p.color = GREEN
            c.drawRoundRect(r, 12 * u, 12 * u, p)
            text(c, labels[i], r.centerX(), r.centerY() + 12 * u, 36 * u,
                if (active) BG else GREEN, Paint.Align.CENTER)
        }

        postInvalidateOnAnimation()
    }

    private fun drawMeter(c: Canvas, label: String, x: Float, y: Float, right: Float,
                          u: Float, level: Float, peak: Float) {
        val lab = RectF(x, y, x + 170 * u, y + 44 * u)
        p.style = Paint.Style.FILL; p.color = GREEN
        c.drawRect(lab, p)
        text(c, label, lab.centerX(), lab.centerY() + 11 * u, 30 * u, BG, Paint.Align.CENTER)
        val sx = lab.right + 20 * u
        val sw = (right - sx) / METER_SEGS
        val on = (level * METER_SEGS).roundToInt()
        val pk = (peak * METER_SEGS).roundToInt().coerceIn(0, METER_SEGS)
        for (k in 0 until METER_SEGS) {
            p.color = when {
                k < on -> segColor(k, METER_SEGS)
                k == pk - 1 && pk > 0 -> RED
                else -> DIM
            }
            c.drawRect(sx + k * sw + 1.5f * u, y + 4 * u, sx + (k + 1) * sw - 1.5f * u, y + 40 * u, p)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.action != MotionEvent.ACTION_DOWN) return true
        val x = e.x
        val y = e.y
        val l = listener ?: return true
        when {
            rPrev.contains(x, y) -> l.onPrev()
            rPlay.contains(x, y) -> l.onPlayPause()
            rNext.contains(x, y) -> l.onNext()
            rVolDn.contains(x, y) -> l.onVolume(-10)
            rVolUp.contains(x, y) -> l.onVolume(10)
            y in (rProg.top - 30f)..(rProg.bottom + 30f) && x in rProg.left..rProg.right ->
                l.onSeek((x - rProg.left) / rProg.width())
        }
        return true
    }
}
