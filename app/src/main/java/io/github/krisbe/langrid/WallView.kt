package io.github.krisbe.langrid

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import java.util.Locale
import kotlin.math.max
import kotlin.math.sqrt

val STATE_COLORS = intArrayOf(
    0xFF2ECC40.toInt(), // green
    0xFFFF9F1A.toInt(), // orange
    0xFFE3242B.toInt(), // red
    0xFF3D434B.toInt(), // grey
)

/** Draws the whole tile wall on one canvas (cheap enough for 20+ fps with hundreds of hosts). */
class WallView(ctx: Context) : View(ctx) {
    var engine: Engine? = null
    var onServiceTap: ((Host, Service) -> Unit)? = null
    var onHostTap: ((Host) -> Unit)? = null

    private val d = resources.displayMetrics.density
    private val sp = d * resources.configuration.fontScale
    private val pad = 8 * d
    private val gap = 5 * d
    private val minW = 112 * d
    private val tileH = 76 * d
    private var cols = 1
    private var tw = minW

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bar = Paint()
    private val chipFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val chipLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val ipBold = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD); textSize = 13 * sp
    }
    private val ipDim = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE; textSize = 13 * sp
    }
    private val small = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE; textSize = 11 * sp
    }
    private val stat = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD); textSize = 12 * sp
    }
    private val chipText = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD); textSize = 9.5f * sp
    }
    private val chipH = 15 * d
    private val chipPadX = 3.5f * d
    private val chipGap = 3 * d

    private val rect = RectF()
    private val clip = Rect()
    private val order = ArrayList<Host>()

    /** Chip hit areas from the last frame. service == null means the "+N" chip. */
    private class Hit(val r: RectF, val host: Host, val service: Service?)
    private val hits = ArrayList<Hit>()
    private val fits = ArrayList<Service>()

    private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            handleTap(e.x, e.y)
            return true
        }
    })

    override fun onTouchEvent(event: MotionEvent): Boolean {
        gestures.onTouchEvent(event)
        if (event.action == MotionEvent.ACTION_UP) performClick()
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    private fun handleTap(x: Float, y: Float) {
        // Chips first, with a slightly enlarged touch area (they're small).
        val slopX = 2 * d
        val slopY = 6 * d
        for (i in hits.indices.reversed()) {
            val h = hits[i]
            if (x >= h.r.left - slopX && x <= h.r.right + slopX && y >= h.r.top - slopY && y <= h.r.bottom + slopY) {
                val s = h.service
                if (s != null) onServiceTap?.invoke(h.host, s) else onHostTap?.invoke(h.host)
                return
            }
        }
        // Otherwise: which tile?
        val col = ((x - pad) / (tw + gap)).toInt()
        val row = ((y - pad) / (tileH + gap)).toInt()
        if (x < pad || y < pad || col >= cols) return
        val tx = pad + col * (tw + gap)
        val ty = pad + row * (tileH + gap)
        if (x > tx + tw || y > ty + tileH) return // in the gap
        val i = row * cols + col
        if (i in order.indices) onHostTap?.invoke(order[i])
    }

    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val w = MeasureSpec.getSize(wSpec)
        cols = max(1, ((w - 2 * pad + gap) / (minW + gap)).toInt())
        tw = (w - 2 * pad - (cols - 1) * gap) / cols
        val e = engine
        val n = if (e == null) 0 else synchronized(e.lock) { e.hosts.size }
        val rows = (n + cols - 1) / cols
        setMeasuredDimension(w, (2 * pad + rows * tileH + max(0, rows - 1) * gap).toInt())
    }

    override fun onDraw(c: Canvas) {
        val e = engine ?: return
        val cfg = e.cfg
        val now = System.nanoTime()
        c.getClipBounds(clip)
        hits.clear()
        synchronized(e.lock) {
            order.clear()
            order.addAll(e.hosts)
            for (i in order.indices) {
                val x = pad + (i % cols) * (tw + gap)
                val y = pad + (i / cols) * (tileH + gap)
                if (y + tileH < clip.top || y > clip.bottom) continue
                drawTile(c, order[i], order[i].state(now, cfg), x, y, now, cfg, e.portscan)
            }
        }
    }

    private fun chipW(label: String) = chipText.measureText(label) + 2 * chipPadX

    /**
     * Picks the chips that fit in [avail] px, in priority order. If not all
     * fit, the last slots go to a "+N" chip. Returns the total width used.
     */
    private fun fitChips(list: List<Service>, avail: Float): Float {
        fits.clear()
        var used = 0f
        for (s in list) {
            val w = chipW(s.def.label) + if (fits.isEmpty()) 0f else chipGap
            if (used + w > avail) break
            fits.add(s)
            used += w
        }
        if (fits.size < list.size) {
            // make room for "+N"
            while (true) {
                val more = "+${list.size - fits.size}"
                val w = chipW(more) + if (fits.isEmpty()) 0f else chipGap
                if (used + w <= avail || fits.isEmpty()) {
                    used += w
                    break
                }
                val last = fits.removeAt(fits.size - 1)
                used -= chipW(last.def.label) + if (fits.isEmpty()) 0f else chipGap
            }
        }
        return used
    }

    private fun drawTile(c: Canvas, h: Host, st: Int, x: Float, y: Float, now: Long, cfg: Config, showPorts: Boolean) {
        fill.color = STATE_COLORS[st]
        rect.set(x, y, x + tw, y + tileH)
        c.drawRoundRect(rect, 6 * d, 6 * d, fill)

        val light = st == RED || st == GREY
        val fg = if (light) 0xFFF0F2F4.toInt() else Color.BLACK
        val ix = x + 7 * d
        val inner = tw - 14 * d
        val right = x + tw - 4 * d

        // ---- line 1: IP on the left, service chips on the right
        val dot = h.ip.lastIndexOf('.')
        val pre = h.ip.substring(0, dot + 1)
        val last = h.ip.substring(dot + 1)
        val fullW = ipDim.measureText(pre) + ipBold.measureText(last)
        val shortIp = ".$last"
        val shortW = ipBold.measureText(shortIp)

        val services = if (showPorts) h.services else null
        var useShort = false
        var chipsW = 0f
        if (!services.isNullOrEmpty()) {
            chipsW = fitChips(services, right - (ix + fullW + 5 * d))
            if (fits.isEmpty()) {
                // No room next to the full IP: show only the last octet (the
                // prefix is in the header, the full IP moves to line 2).
                useShort = true
                chipsW = fitChips(services, right - (ix + shortW + 5 * d))
            }
        } else {
            fits.clear()
        }

        ipDim.color = fg; ipDim.alpha = 140
        ipBold.color = fg
        if (useShort) {
            c.drawText(shortIp, ix, y + 17 * d, ipBold)
        } else {
            c.drawText(pre, ix, y + 17 * d, ipDim)
            c.drawText(last, ix + ipDim.measureText(pre), y + 17 * d, ipBold)
        }

        val chipTop = y + 5 * d
        if (services != null && services.isNotEmpty()) {
            var cx = right - chipsW
            for (s in fits) {
                val w = chipW(s.def.label)
                drawChip(c, cx, chipTop, w, s.def.label, s.hasGui, light)
                hits.add(Hit(RectF(cx, chipTop, cx + w, chipTop + chipH), h, s))
                cx += w + chipGap
            }
            if (fits.size < services.size) {
                val more = "+${services.size - fits.size}"
                val w = chipW(more)
                drawChip(c, cx, chipTop, w, more, gui = true, light = light, outlineOnly = true)
                hits.add(Hit(RectF(cx, chipTop, cx + w, chipTop + chipH), h, null))
            }
        } else if (showPorts && services == null && h.svcBusy) {
            val w = chipW("···")
            drawChip(c, right - w, chipTop, w, "···", gui = false, light = light)
        }

        // ---- line 2: hostname (or the full IP when line 1 shows only the last octet)
        val line2 = h.name?.substringBefore('.') ?: if (useShort) h.ip else null
        if (line2 != null) {
            small.color = fg; small.alpha = 190
            c.drawText(TextUtils.ellipsize(line2, small, inner, TextUtils.TruncateAt.END).toString(), ix, y + 32 * d, small)
        }

        // ---- line 3: RTT / state + loss
        val left = when {
            h.n == 0 -> "…"
            h.streak == 0 -> fmtRtt(h.rtt) + " ms"
            st == ORANGE -> "miss ×${h.streak}"
            else -> "down " + fmtAge((now - h.lastOk) / 1_000_000_000L)
        }
        stat.color = fg
        c.drawText(left, ix, y + 49 * d, stat)
        val loss = "${h.loss()}%"
        c.drawText(loss, x + tw - 7 * d - stat.measureText(loss), y + 49 * d, stat)

        drawSpark(c, h, x + 6 * d, y + 55 * d, tw - 12 * d, tileH - 60 * d, light, cfg.slowMs)
    }

    /**
     * Web UI chip: solid, high contrast ("tap me").
     * No-GUI chip: outline only, faded text ("it's there, but nothing to open").
     */
    private fun drawChip(
        c: Canvas, x: Float, y: Float, w: Float, label: String,
        gui: Boolean, light: Boolean, outlineOnly: Boolean = false,
    ) {
        val r = RectF(x, y, x + w, y + chipH)
        val radius = 3.5f * d
        val base = if (light) Color.WHITE else Color.BLACK
        if (gui && !outlineOnly) {
            chipFill.color = base
            chipFill.alpha = if (light) 235 else 215
            c.drawRoundRect(r, radius, radius, chipFill)
            chipText.color = if (light) 0xFF20252B.toInt() else Color.WHITE
            chipText.alpha = 255
        } else {
            chipLine.color = base
            chipLine.strokeWidth = max(1f, d * 0.9f)
            chipLine.alpha = if (gui) 200 else 110
            val inset = chipLine.strokeWidth / 2
            r.inset(inset, inset)
            c.drawRoundRect(r, radius, radius, chipLine)
            chipText.color = base
            chipText.alpha = if (gui) 220 else 120
        }
        val ty = y + chipH / 2 - (chipText.descent() + chipText.ascent()) / 2
        c.drawText(label, x + chipPadX, ty, chipText)
    }

    /** Last HIST pings, scaled to this host's own range (sqrt), misses as full-height bars. */
    private fun drawSpark(c: Canvas, h: Host, x: Float, top: Float, w: Float, hgt: Float, light: Boolean, slow: Float) {
        val n = h.hN
        if (n == 0) return
        var mx = 1f
        for (k in 0 until n) {
            val v = h.hist[(h.hPos - n + k + HIST) % HIST]
            if (v > mx) mx = v
        }
        mx *= 1.15f
        val sq = sqrt(mx)
        val bw = w / HIST
        val base = if (light) 255 else 0
        for (k in 0 until n) {
            val v = h.hist[(h.hPos - n + k + HIST) % HIST]
            val bx = x + (HIST - n + k) * bw
            val right = bx + max(1f, bw - 0.5f)
            if (v < 0) {
                bar.color = Color.argb(if (light) 150 else 190, base, base, base)
                c.drawRect(bx, top, right, top + hgt, bar)
            } else {
                val bh = max(d * 0.75f, hgt * sqrt(v) / sq)
                bar.color = Color.argb(if (v >= slow) 150 else 85, base, base, base)
                c.drawRect(bx, top + hgt - bh, right, top + hgt, bar)
            }
        }
        if (slow <= mx) {
            val ty = top + hgt - hgt * sqrt(slow) / sq
            bar.color = Color.argb(90, base, base, base)
            c.drawRect(x, ty, x + w, ty + max(1f, d * 0.5f), bar)
        }
    }

    private fun fmtRtt(r: Float): String = when {
        r < 1f -> String.format(Locale.US, "%.2f", r)
        r < 10f -> String.format(Locale.US, "%.1f", r)
        else -> String.format(Locale.US, "%.0f", r)
    }

    private fun fmtAge(s: Long): String = when {
        s < 60 -> "${s}s"
        s < 3600 -> "${s / 60}m"
        else -> "${s / 3600}h"
    }
}
