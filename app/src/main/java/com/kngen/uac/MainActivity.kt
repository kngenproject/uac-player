package com.kngen.uac

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.provider.DocumentsContract
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import java.nio.ByteBuffer
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

object Native {
    init { System.loadLibrary("uac") }
    external fun open(fd: Int): String
    external fun start(rate: Int, ch: Int, srcBits: Int): String
    external fun writeDirect(buf: ByteBuffer, off: Int, len: Int, enc: Int)
    external fun writeBytes(arr: ByteArray, len: Int, enc: Int)
    external fun peaks(): Int
    external fun spectrumLo(): Long
    external fun spectrumHi(): Long
    external fun waveformLo(): Long
    external fun waveformHi(): Long
    external fun bufferPercent(): Int
    external fun setVolumePercent(pct: Int)
    external fun setEqEnabled(enabled: Boolean)
    external fun setEqBand(band: Int, gainDb: Float)
    external fun flush()
    external fun drain()
    external fun abort()
    external fun stop()
    external fun close()
}

class Track(val name: String, val folder: String, val uri: Uri, val size: Long = 0L)

sealed class ListRow {
    class Header(val folder: String, val count: Int, val collapsed: Boolean) : ListRow()
    class Item(val trackIdx: Int) : ListRow()
}

/**
 * Poweramp-style Vinyl / Cover Art Disc dengan cincin Hi-Res & animasi putaran halus
 */
class VinylDiscView(ctx: Context) : View(ctx) {
    var spinning = false
        set(value) {
            field = value
            if (value) postInvalidateOnAnimation()
        }
    var coverBitmap: Bitmap? = null
        set(value) {
            field = value
            circularArt = value?.let { makeCircleBitmap(it) }
            invalidate()
        }

    private var circularArt: Bitmap? = null
    private var angle = 0f
    private var lastFrameMs = 0L
    private var glowShader: RadialGradient? = null

    private val pGlow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pVinyl = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF0E1117.toInt() }
    private val pGroove = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f
        color = 0x28FFFFFF
    }
    private val pRim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = 0xFF2CE6C8.toInt()
    }
    private val pGoldRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = 0xFFE5A93C.toInt()
    }
    private val pLabel = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF171C26.toInt() }
    private val pSpindle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF06080C.toInt() }
    private val pText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE5A93C.toInt()
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val dstRect = RectF()

    private fun makeCircleBitmap(src: Bitmap): Bitmap {
        val sz = min(src.width, src.height).coerceAtLeast(1)
        val x0 = (src.width - sz) / 2
        val y0 = (src.height - sz) / 2
        val sq = Bitmap.createBitmap(src, x0, y0, sz, sz)
        val out = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888)
        val cv = Canvas(out)
        val pt = Paint(Paint.ANTI_ALIAS_FLAG)
        val r = sz / 2f
        cv.drawCircle(r, r, r, pt)
        pt.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        cv.drawBitmap(sq, 0f, 0f, pt)
        return out
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val cx = w * 0.5f
        val cy = h * 0.5f
        val r = min(w, h) * 0.5f
        glowShader = RadialGradient(
            cx, cy, r,
            intArrayOf(0x442CE6C8, 0x18E5A93C, 0x00000000),
            floatArrayOf(0.45f, 0.78f, 1.0f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val now = System.nanoTime() / 1_000_000L
        if (spinning) {
            if (lastFrameMs != 0L) {
                val dt = (now - lastFrameMs).coerceIn(0L, 100L)
                angle = (angle + dt * 0.028f) % 360f
            }
            lastFrameMs = now
        } else {
            lastFrameMs = 0L
        }

        val cx = w * 0.5f
        val cy = h * 0.5f
        val outerR = min(w, h) * 0.48f
        val discR = outerR * 0.86f

        pGlow.shader = glowShader
        c.drawCircle(cx, cy, outerR, pGlow)

        c.save()
        c.rotate(angle, cx, cy)

        c.drawCircle(cx, cy, discR, pVinyl)
        val art = circularArt
        if (art != null) {
            val artR = discR * 0.94f
            dstRect.set(cx - artR, cy - artR, cx + artR, cy + artR)
            c.drawBitmap(art, null, dstRect, null)
            c.drawCircle(cx, cy, discR * 0.34f, pGroove)
        } else {
            for (g in 1..5) {
                c.drawCircle(cx, cy, discR * (0.44f + g * 0.09f), pGroove)
            }
            c.drawCircle(cx, cy, discR * 0.36f, pLabel)
            c.drawCircle(cx, cy, discR * 0.36f, pGoldRing)
            pText.textSize = discR * 0.14f
            c.drawText("HI-RES", cx, cy - discR * 0.13f, pText)
            pText.textSize = discR * 0.10f
            c.drawText("USB DAC", cx, cy + discR * 0.21f, pText)
        }

        c.drawCircle(cx, cy, discR * 0.10f, pGoldRing)
        c.drawCircle(cx, cy, discR * 0.07f, pSpindle)
        c.restore()

        pRim.color = if (spinning) 0xFF2CE6C8.toInt() else 0xFF2D3548.toInt()
        c.drawCircle(cx, cy, discR, pRim)

        if (spinning) postInvalidateOnAnimation()
    }
}

/**
 * Poweramp 3-Mode Visualizer: 0 = Neon RTA Spectrum, 1 = Dual Analog VU, 2 = Stereo Oscilloscope
 */
class PowerampVisualizerView(ctx: Context) : View(ctx) {
    var active = false
    var mode = 0

    private var needleL = 0f
    private var needleR = 0f
    private val bars = FloatArray(16)
    private val caps = FloatArray(16)
    private val wavePts = FloatArray(16) { 0.5f }

    private var bgShader: LinearGradient? = null
    private var barShader: LinearGradient? = null
    private var vuShader: LinearGradient? = null

    private val pBg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pFrame = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = 0xFF262E40.toInt()
    }
    private val pBar = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pCap = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE5A93C.toInt() }
    private val pWave = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = 0xFF2CE6C8.toInt()
    }
    private val pWaveGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 9f
        strokeCap = Paint.Cap.ROUND
        color = 0x382CE6C8
    }
    private val pGrid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 1f
        color = 0x1AFFFFFF
    }
    private val pArc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f
        color = 0x66E5A93C
    }
    private val pTick = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 2f
        textSize = 16f
        typeface = Typeface.MONOSPACE
        textAlign = Paint.Align.CENTER
    }
    private val pNeedle = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 3f
        strokeCap = Paint.Cap.ROUND
        color = 0xFFFF5E5E.toInt()
    }
    private val pNeedleGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 7f
        strokeCap = Paint.Cap.ROUND
        color = 0x40FF5E5E
    }
    private val pLabel = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF8C97B2.toInt()
        textSize = 18f
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val rect = RectF()
    private val arcRect = RectF()
    private val wavePath = Path()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        bgShader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            intArrayOf(0xFF121722.toInt(), 0xFF0A0D14.toInt()),
            null, Shader.TileMode.CLAMP
        )
        barShader = LinearGradient(
            0f, h.toFloat(), 0f, 12f,
            intArrayOf(0xFF1A8E88.toInt(), 0xFF2CE6C8.toInt(), 0xFFE5A93C.toInt()),
            null, Shader.TileMode.CLAMP
        )
        vuShader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            intArrayOf(0xFF1B1610.toInt(), 0xFF0F0C09.toInt()),
            null, Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val packed = if (active) Native.peaks() else 0
        val rawL = (packed and 0xFFFF) / 32767f
        val rawR = ((packed ushr 16) and 0xFFFF) / 32767f

        fun toDbNorm(v: Float): Float {
            if (v <= 0.0005f) return 0f
            val db = 20f * (ln(v.toDouble()) / ln(10.0)).toFloat()
            return ((db + 36f) / 36f).coerceIn(0f, 1f)
        }

        val tL = if (active) toDbNorm(rawL) else 0f
        val tR = if (active) toDbNorm(rawR) else 0f
        needleL += (tL - needleL) * (if (tL > needleL) 0.45f else 0.16f)
        needleR += (tR - needleR) * (if (tR > needleR) 0.45f else 0.16f)

        when (mode) {
            0 -> drawSpectrum(c, w, h)
            1 -> drawAnalogVu(c, w, h)
            else -> drawOscilloscope(c, w, h)
        }

        if (active || needleL > 0.004f || needleR > 0.004f || bars.any { it > 0.004f }) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawSpectrum(c: Canvas, w: Float, h: Float) {
        rect.set(1f, 1f, w - 1f, h - 1f)
        pBg.shader = bgShader
        c.drawRoundRect(rect, 14f, 14f, pBg)
        c.drawRoundRect(rect, 14f, 14f, pFrame)

        val lo = if (active) Native.spectrumLo() else 0L
        val hi = if (active) Native.spectrumHi() else 0L
        val n = bars.size
        val pad = 14f
        val gap = 6f
        val bw = (w - pad * 2f - gap * (n - 1)) / n
        val maxH = h - 30f
        pBar.shader = barShader

        for (i in 0 until n) {
            val rawByte = if (i < 8) ((lo ushr (i * 8)) and 0xFFL).toInt() else ((hi ushr ((i - 8) * 8)) and 0xFFL).toInt()
            val target = if (active) (rawByte / 255f).coerceIn(0f, 1f) else 0f
            bars[i] += (target - bars[i]) * (if (target > bars[i]) 0.56f else 0.18f)
            if (bars[i] >= caps[i]) caps[i] = bars[i] else caps[i] = max(0f, caps[i] - 0.012f)

            val x = pad + i * (bw + gap)
            val bh = max(3f, bars[i] * maxH)
            c.drawRoundRect(x, h - 10f - bh, x + bw, h - 10f, 4f, 4f, pBar)
            if (caps[i] > 0.02f) {
                val cy = h - 10f - caps[i] * maxH - 4f
                c.drawRect(x, cy, x + bw, cy + 2.5f, pCap)
            }
        }
        pLabel.textAlign = Paint.Align.LEFT
        c.drawText("32Hz", 14f, 20f, pLabel)
        pLabel.textAlign = Paint.Align.CENTER
        c.drawText("RTA SPECTRUM", w * 0.5f, 20f, pLabel)
        pLabel.textAlign = Paint.Align.RIGHT
        c.drawText("16kHz", w - 14f, 20f, pLabel)
    }

    private fun drawAnalogVu(c: Canvas, w: Float, h: Float) {
        val gap = 12f
        val dialW = (w - gap) / 2f
        val labels = arrayOf("-20", "-10", "-5", "0", "+3")
        val angles = floatArrayOf(-44f, -22f, 0f, 22f, 42f)

        for (ch in 0..1) {
            val left = ch * (dialW + gap)
            rect.set(left + 1f, 1f, left + dialW - 1f, h - 1f)
            pBg.shader = vuShader
            c.drawRoundRect(rect, 14f, 14f, pBg)
            c.drawRoundRect(rect, 14f, 14f, pFrame)

            val cx = left + dialW * 0.5f
            val cy = h * 0.90f
            val r = min(dialW * 0.62f, h * 0.72f)
            arcRect.set(cx - r * 0.84f, cy - r * 0.84f, cx + r * 0.84f, cy + r * 0.84f)
            c.drawArc(arcRect, -134f, 88f, false, pArc)

            for (i in labels.indices) {
                val rad = Math.toRadians((angles[i] - 90f).toDouble())
                pTick.color = if (i >= 3) 0xFFFF5E5E.toInt() else 0xFFE5A93C.toInt()
                c.drawLine(
                    cx + cos(rad).toFloat() * (r * 0.74f),
                    cy + sin(rad).toFloat() * (r * 0.74f),
                    cx + cos(rad).toFloat() * (r * 0.88f),
                    cy + sin(rad).toFloat() * (r * 0.88f),
                    pTick
                )
                c.drawText(
                    labels[i],
                    cx + cos(rad).toFloat() * (r * 0.55f),
                    cy + sin(rad).toFloat() * (r * 0.55f) + 5f,
                    pTick
                )
            }

            pLabel.textAlign = Paint.Align.LEFT
            c.drawText(if (ch == 0) "L-CH" else "R-CH", left + 12f, 22f, pLabel)
            pLabel.textAlign = Paint.Align.RIGHT
            c.drawText("VU", left + dialW - 12f, 22f, pLabel)

            val lvl = if (ch == 0) needleL else needleR
            val deg = -44f + lvl * 86f
            val rad = Math.toRadians((deg - 90f).toDouble())
            val nx = cx + cos(rad).toFloat() * (r * 0.90f)
            val ny = cy + sin(rad).toFloat() * (r * 0.90f)
            c.drawLine(cx, cy, nx, ny, pNeedleGlow)
            c.drawLine(cx, cy, nx, ny, pNeedle)
            c.drawCircle(cx, cy, 7f, pCap)
        }
    }

    private fun drawOscilloscope(c: Canvas, w: Float, h: Float) {
        rect.set(1f, 1f, w - 1f, h - 1f)
        pBg.shader = bgShader
        c.drawRoundRect(rect, 14f, 14f, pBg)
        c.drawRoundRect(rect, 14f, 14f, pFrame)

        c.drawLine(14f, h * 0.5f, w - 14f, h * 0.5f, pGrid)
        c.drawLine(w * 0.5f, 12f, w * 0.5f, h - 12f, pGrid)

        val wlo = if (active) Native.waveformLo() else 0x8080808080808080UL.toLong()
        val whi = if (active) Native.waveformHi() else 0x8080808080808080UL.toLong()
        for (i in 0 until 16) {
            val raw = if (i < 8) ((wlo ushr (i * 8)) and 0xFFL).toInt() else ((whi ushr ((i - 8) * 8)) and 0xFFL).toInt()
            val target = if (active) (raw / 255f).coerceIn(0.05f, 0.95f) else 0.5f
            wavePts[i] += (target - wavePts[i]) * 0.5f
        }

        wavePath.reset()
        val pad = 16f
        val step = (w - pad * 2f) / 15f
        for (i in 0 until 16) {
            val x = pad + i * step
            val y = 14f + (1f - wavePts[i]) * (h - 28f)
            if (i == 0) wavePath.moveTo(x, y) else wavePath.lineTo(x, y)
        }
        c.drawPath(wavePath, pWaveGlow)
        c.drawPath(wavePath, pWave)

        pLabel.textAlign = Paint.Align.LEFT
        c.drawText("PCM SCOPE", 14f, 20f, pLabel)
        pLabel.textAlign = Paint.Align.RIGHT
        c.drawText("TAP MODE", w - 14f, 20f, pLabel)
    }
}

/**
 * Poweramp Wavebar Seekbar: 64-bar waveform scrub bar dengan animasi & touch drag presisi
 */
class PowerampWaveBar(ctx: Context) : View(ctx) {
    var progress = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }
    var onSeek: ((Float, Boolean) -> Unit)? = null

    private val peaks = FloatArray(64) { i ->
        0.24f + 0.65f * kotlin.math.abs(sin(i * 0.37f) * cos(i * 0.19f))
    }
    private val pActive = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2CE6C8.toInt() }
    private val pInactive = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF262F42.toInt() }
    private val pHead = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE5A93C.toInt() }

    fun seedForTrack(seed: Int) {
        val rnd = Random(seed)
        for (i in peaks.indices) {
            val wave = kotlin.math.abs(sin(i * 0.25f + seed * 0.1f))
            peaks[i] = (0.20f + wave * 0.55f + rnd.nextFloat() * 0.25f).coerceIn(0.18f, 1.0f)
        }
        invalidate()
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        val w = width.toFloat().coerceAtLeast(1f)
        val p = ((ev.x - 12f) / (w - 24f)).coerceIn(0f, 1f)
        when (ev.action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                progress = p
                onSeek?.invoke(p, false)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                progress = p
                onSeek?.invoke(p, true)
                return true
            }
        }
        return super.onTouchEvent(ev)
    }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val pad = 10f
        val n = peaks.size
        val gap = 3f
        val bw = max(2f, (w - pad * 2f - gap * (n - 1)) / n)
        val midY = h * 0.5f
        val maxHalf = h * 0.42f
        val curX = pad + progress * (w - pad * 2f)

        for (i in 0 until n) {
            val x = pad + i * (bw + gap)
            val halfH = max(3f, peaks[i] * maxHalf)
            val paint = if (x <= curX) pActive else pInactive
            c.drawRoundRect(x, midY - halfH, x + bw, midY + halfH, bw * 0.5f, bw * 0.5f, paint)
        }
        c.drawRoundRect(curX - 2.5f, 4f, curX + 2.5f, h - 4f, 3f, 3f, pHead)
    }
}

/**
 * Poweramp Rotary Knob Control (Bass, Treble, Preamp)
 * Drag vertikal untuk memutar, ketuk 2x untuk reset ke 0.0 dB
 */
class RotaryKnobView(ctx: Context, private val title: String, private val accentColor: Int) : View(ctx) {
    var valueDb = 0f
        set(value) {
            field = value.coerceIn(-15f, 15f)
            invalidate()
        }
    var onChanged: ((Float) -> Unit)? = null

    private var startY = 0f
    private var startVal = 0f
    private val gesture = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean {
            valueDb = 0f
            onChanged?.invoke(0f)
            return true
        }
    })

    private val pTrack = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 6f
        strokeCap = Paint.Cap.ROUND
        color = 0xFF232A3B.toInt()
    }
    private val pArc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 6f
        strokeCap = Paint.Cap.ROUND
        color = accentColor
    }
    private val pKnob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF151A26.toInt() }
    private val pRim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = 0xFF333D54.toInt()
    }
    private val pPtr = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 4f
        strokeCap = Paint.Cap.ROUND
        color = accentColor
    }
    private val pTitle = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF9AA4BC.toInt()
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val pVal = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF4F6FA.toInt()
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val arcRect = RectF()

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        gesture.onTouchEvent(ev)
        when (ev.action) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                startY = ev.y
                startVal = valueDb
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = startY - ev.y
                val delta = (dy / (height.coerceAtLeast(100) * 0.9f)) * 30f
                val snapped = (Math.round((startVal + delta) * 2f) / 2f).coerceIn(-15f, 15f)
                if (snapped != valueDb) {
                    valueDb = snapped
                    onChanged?.invoke(valueDb)
                }
                return true
            }
        }
        return true
    }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val cx = w * 0.5f
        val cy = h * 0.45f
        val r = min(w, h) * 0.31f

        arcRect.set(cx - r * 1.24f, cy - r * 1.24f, cx + r * 1.24f, cy + r * 1.24f)
        c.drawArc(arcRect, 135f, 270f, false, pTrack)

        val sweep = (valueDb / 15f) * 135f
        c.drawArc(arcRect, 270f, sweep, false, pArc)

        c.drawCircle(cx, cy, r, pKnob)
        c.drawCircle(cx, cy, r, pRim)

        val angleDeg = 270f + sweep
        val rad = Math.toRadians(angleDeg.toDouble())
        c.drawLine(
            cx + cos(rad).toFloat() * (r * 0.25f),
            cy + sin(rad).toFloat() * (r * 0.25f),
            cx + cos(rad).toFloat() * (r * 0.80f),
            cy + sin(rad).toFloat() * (r * 0.80f),
            pPtr
        )

        pTitle.textSize = max(18f, h * 0.11f)
        pVal.textSize = max(19f, h * 0.12f)
        c.drawText(title, cx, h - max(22f, h * 0.15f), pTitle)
        val sign = if (valueDb > 0.05f) "+" else ""
        c.drawText("$sign%.1f dB".format(valueDb), cx, h - 4f, pVal)
    }
}

class MainActivity : Activity() {
    private val ACT = "com.kngen.uac.USB"
    private val BG = 0xFF07090E.toInt()
    private val CARD = 0xFF10141E.toInt()
    private val CARD_HI = 0xFF171D2B.toInt()
    private val BORDER = 0xFF242C3E.toInt()
    private val CYAN = 0xFF2CE6C8.toInt()
    private val CYAN_DIM = 0x262CE6C8
    private val GOLD = 0xFFE5A93C.toInt()
    private val GOLD_DIM = 0x26E5A93C
    private val RED = 0xFFFF5E5E.toInt()
    private val TXT_PRI = 0xFFF4F6FA.toInt()
    private val TXT_SEC = 0xFF9AA4BC.toInt()
    private val TXT_MUTED = 0xFF5D6780.toInt()
    private val EXT = Regex("\\.(mp3|flac|wav|ogg|opus|m4a|aac|wma|aiff?|alac)$", RegexOption.IGNORE_CASE)
    private val EQ_FREQS = arrayOf("31", "62", "125", "250", "500", "1K", "2K", "4K", "8K", "16K")

    private lateinit var um: UsbManager
    private lateinit var sp: SharedPreferences

    // Header
    private lateinit var tvDacDot: TextView
    private lateinit var tvDac: TextView
    private lateinit var tvModeBadge: TextView

    // Pages
    private lateinit var pageDeck: LinearLayout
    private lateinit var pageEq: LinearLayout
    private lateinit var pageLib: LinearLayout
    private lateinit var tabBtns: List<Button>
    private var activeTab = 0

    // Deck Views
    private lateinit var vinylView: VinylDiscView
    private lateinit var tvArtist: TextView
    private lateinit var tvTitle: TextView
    private lateinit var tvCodecChip: TextView
    private lateinit var visView: PowerampVisualizerView
    private lateinit var tvSrcSpec: TextView
    private lateinit var tvDacSpec: TextView
    private lateinit var tvBufStat: TextView
    private lateinit var tvMsg: TextView

    // EQ Views
    private lateinit var btnEqPower: Button
    private lateinit var knobBass: RotaryKnobView
    private lateinit var knobTreble: RotaryKnobView
    private lateinit var knobPreamp: RotaryKnobView
    private val eqSliders = ArrayList<SeekBar>()
    private val eqLabels = ArrayList<TextView>()

    // Library Views
    private lateinit var tvListHdr: TextView
    private lateinit var etSearch: EditText
    private lateinit var list: ListView
    private lateinit var adapter: ArrayAdapter<String>

    // Persistent Dock
    private lateinit var waveBar: PowerampWaveBar
    private lateinit var tvElapsed: TextView
    private lateinit var tvTotal: TextView
    private lateinit var btnPlay: Button
    private lateinit var btnShuffle: Button
    private lateinit var btnRepeat: Button
    private lateinit var tvVolMode: TextView
    private lateinit var tvVol: TextView
    private lateinit var sbVol: SeekBar

    private var pulseAnim: ObjectAnimator? = null
    private val tracks = ArrayList<Track>()
    private val rows = ArrayList<ListRow>()
    private val labels = ArrayList<String>()
    private val collapsedFolders = HashSet<String>()

    @Volatile private var cur = -1
    @Volatile private var playing = false
    @Volatile private var paused = false
    @Volatile private var jump = -1
    @Volatile private var seekUs = -1L
    @Volatile private var posUs = 0L
    @Volatile private var durUs = 0L
    @Volatile private var srcSpec = "SRC  • Menunggu file"
    @Volatile private var dacOutSpec = "DAC  • Menunggu playback"
    @Volatile private var dacActive = false
    @Volatile private var nativeBp = true
    @Volatile private var hwVol = false
    private var eqOn = false
    private var shuffle = false
    private var repeatMode = 0
    private var dragging = false
    private var pendingIdx = -1
    private var worker: Thread? = null
    private var wl: PowerManager.WakeLock? = null
    private val ui = Handler(Looper.getMainLooper())

    private val rx = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                ACT -> {
                    if (i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                        if (pendingIdx >= 0) startSession(pendingIdx)
                    } else say("Izin USB ditolak")
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> refreshDacStatus()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    refreshDacStatus()
                    if (findDac() == null && playing) {
                        stopPlay()
                        say("USB DAC terputus")
                    }
                }
            }
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (playing && !dragging && durUs > 0) {
                waveBar.progress = (posUs.toFloat() / durUs.toFloat()).coerceIn(0f, 1f)
            }
            if (playing && !dragging) {
                tvElapsed.text = fmt(posUs)
                tvTotal.text = fmt(durUs)
            }
            tvSrcSpec.text = srcSpec
            tvDacSpec.text = dacOutSpec

            val activeStream = playing && !paused
            if (visView.active != activeStream) {
                visView.active = activeStream
                if (activeStream) visView.postInvalidateOnAnimation()
            }
            if (vinylView.spinning != activeStream) {
                vinylView.spinning = activeStream
            }

            val bufPct = if (activeStream) Native.bufferPercent() else 0
            tvBufStat.text = if (activeStream) "ISO RING $bufPct%" else "STANDBY"
            tvBufStat.setTextColor(if (activeStream) CYAN else TXT_MUTED)

            val isHw = dacActive && hwVol
            tvVolMode.text = if (isHw) "HW" else "DSP"
            tvVolMode.setTextColor(if (isHw) CYAN else TXT_SEC)

            val bp = (!eqOn) && ((sbVol.progress == 100) || isHw) && nativeBp
            tvModeBadge.text = when {
                eqOn -> "DSP • 10-BAND EQ"
                bp && isHw && sbVol.progress < 100 -> "DIRECT • HW VOL"
                bp -> "DIRECT • BIT-PERFECT"
                else -> "DSP VOL ${sbVol.progress}%"
            }
            val badgeAccent = if (eqOn) CYAN else if (bp) GOLD else TXT_SEC
            val badgeFill = if (eqOn) CYAN_DIM else if (bp) GOLD_DIM else CARD_HI
            tvModeBadge.setTextColor(badgeAccent)
            tvModeBadge.background = pill(badgeFill, 8, if (eqOn || bp) badgeAccent else BORDER)

            if (activeStream && (bp || eqOn)) {
                if (pulseAnim?.isRunning != true) pulseAnim?.start()
            } else {
                pulseAnim?.cancel()
                tvModeBadge.alpha = 1f
            }

            btnPlay.text = if (activeStream) "❚❚" else "▶"
            ui.postDelayed(this, 220)
        }
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    private fun pill(fill: Int, radiusDp: Int, stroke: Int = 0) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radiusDp).toFloat()
        if (stroke != 0) setStroke(dp(1), stroke)
    }

    private fun txt(size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(null, Typeface.BOLD)
    }

    private fun View.springTouch() {
        setOnTouchListener { v, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.93f).scaleY(0.93f).setDuration(65).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.animate().scaleX(1f).scaleY(1f).setDuration(160).setInterpolator(OvershootInterpolator(2.0f)).start()
            }
            false
        }
    }

    private fun btn(l: String, accent: Int = 0, f: () -> Unit) = Button(this).apply {
        text = l
        isAllCaps = false
        textSize = if (accent != 0) 14f else 11.5f
        setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        setTextColor(if (accent != 0) Color.BLACK else TXT_PRI)
        background = pill(if (accent != 0) accent else CARD_HI, 10, if (accent != 0) 0 else BORDER)
        setPadding(dp(4), dp(8), dp(4), dp(8))
        minHeight = 0
        minimumHeight = 0
        minWidth = 0
        minimumWidth = 0
        springTouch()
        setOnClickListener { f() }
    }

    private fun tint(s: SeekBar, color: Int = CYAN) {
        s.progressTintList = ColorStateList.valueOf(color)
        s.thumbTintList = ColorStateList.valueOf(color)
        s.progressBackgroundTintList = ColorStateList.valueOf(BORDER)
    }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = BG
        window.navigationBarColor = BG

        um = getSystemService(USB_SERVICE) as UsbManager
        sp = getSharedPreferences("uac", MODE_PRIVATE)
        shuffle = sp.getBoolean("shuffle", false)
        repeatMode = sp.getInt("repeat", 0)
        eqOn = sp.getBoolean("eq_on", false)

        sp.getString("tree", null)?.let { oldTree ->
            val set = HashSet(sp.getStringSet("trees", emptySet()) ?: emptySet())
            if (set.add(oldTree)) sp.edit().putStringSet("trees", set).remove("tree").apply()
        }

        val filter = IntentFilter().apply {
            addAction(ACT)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(rx, filter, Context.RECEIVER_EXPORTED)
            requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 3)
        } else registerReceiver(rx, filter)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            setBackgroundColor(BG)
            setPadding(dp(10), dp(8), dp(10), dp(6))
        }

        // ================= 1. TOP POWERAMP STATUS BAR =================
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pill(CARD, 12, BORDER)
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        val brandChip = txt(11f, Color.BLACK, true).apply {
            text = "PA-UAC"
            typeface = Typeface.MONOSPACE
            background = pill(CYAN, 6)
            setPadding(dp(6), dp(2), dp(6), dp(2))
        }
        tvDacDot = txt(11f, RED, true).apply { text = " ● " }
        tvDac = txt(11.5f, TXT_PRI, true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        tvModeBadge = txt(9.5f, GOLD, true).apply {
            text = "DIRECT • BIT-PERFECT"
            typeface = Typeface.MONOSPACE
            background = pill(GOLD_DIM, 8, GOLD)
            setPadding(dp(7), dp(3), dp(7), dp(3))
            springTouch()
            setOnClickListener {
                if (eqOn) {
                    setEqMaster(false)
                    say("EQ dimatikan -> Bit-Perfect Direct aktif")
                } else {
                    sbVol.progress = 100
                    applyVol(100)
                    say("Direct Source 100% aktif")
                }
            }
        }
        pulseAnim = ObjectAnimator.ofFloat(tvModeBadge, "alpha", 1f, 0.62f).apply {
            duration = 900
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
        }
        topBar.addView(brandChip)
        topBar.addView(tvDacDot)
        topBar.addView(tvDac, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        topBar.addView(tvModeBadge)

        // ================= 2. CENTER WORKSPACE (3 TABS) =================
        val workspace = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // --- TAB 0: DECK (VINYL + VISUALIZER + SIGNAL CHAIN) ---
        pageDeck = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(CARD, 16, BORDER)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }

        val heroRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        vinylView = VinylDiscView(this)
        val metaCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvCodecChip = txt(9.5f, CYAN, true).apply {
            text = "HI-RES USB"
            typeface = Typeface.MONOSPACE
            background = pill(CYAN_DIM, 6, CYAN)
            setPadding(dp(6), dp(2), dp(6), dp(2))
        }
        tvBufStat = txt(9.5f, TXT_MUTED, true).apply {
            text = "STANDBY"
            typeface = Typeface.MONOSPACE
            gravity = Gravity.END
        }
        chipRow.addView(tvCodecChip)
        chipRow.addView(tvBufStat, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        tvTitle = txt(16.5f, TXT_PRI, true).apply {
            maxLines = 1
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.MARQUEE
            marqueeRepeatLimit = -1
            isSelected = true
            text = "Tambah Folder Musik"
            setPadding(0, dp(5), 0, dp(2))
        }
        tvArtist = txt(12f, TXT_SEC).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            text = "Pilih folder musik di tab LIBRARY"
        }
        metaCol.addView(chipRow)
        metaCol.addView(tvTitle)
        metaCol.addView(tvArtist)

        heroRow.addView(vinylView, LinearLayout.LayoutParams(dp(92), dp(92)))
        heroRow.addView(metaCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        visView = PowerampVisualizerView(this).apply {
            mode = sp.getInt("vis_mode", 0)
            springTouch()
            setOnClickListener {
                mode = (mode + 1) % 3
                sp.edit().putInt("vis_mode", mode).apply()
                invalidate()
                say(when (mode) {
                    0 -> "Visualizer: Neon RTA Spectrum"
                    1 -> "Visualizer: Dual Analog VU"
                    else -> "Visualizer: Live Stereo Oscilloscope"
                })
            }
        }

        val chainCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(BG, 10, BORDER)
            setPadding(dp(10), dp(7), dp(10), dp(7))
        }
        tvSrcSpec = txt(10.5f, TXT_SEC).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            typeface = Typeface.MONOSPACE
            text = srcSpec
        }
        tvDacSpec = txt(10.5f, GOLD, true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            typeface = Typeface.MONOSPACE
            text = dacOutSpec
            setPadding(0, dp(2), 0, 0)
        }
        chainCard.addView(tvSrcSpec)
        chainCard.addView(tvDacSpec)

        tvMsg = txt(10.5f, TXT_MUTED).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(2), dp(5), 0, 0)
        }

        pageDeck.addView(heroRow)
        pageDeck.addView(visView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            topMargin = dp(8)
            bottomMargin = dp(8)
        })
        pageDeck.addView(chainCard)
        pageDeck.addView(tvMsg)

        // --- TAB 1: EQ & TONE (POWERAMP DSP) ---
        pageEq = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(CARD, 16, BORDER)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            visibility = View.GONE
        }

        val eqTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        btnEqPower = btn(if (eqOn) "EQ: ON" else "EQ: OFF", if (eqOn) CYAN else 0) {
            setEqMaster(!eqOn)
        }
        val presetScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(dp(6), 0, 0, 0)
        }
        val presetRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val presets = listOf(
            "FLAT" to floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f),
            "BASS+" to floatArrayOf(6.5f, 5.5f, 3.5f, 1.0f, 0f, 0f, 0.5f, 1.5f, 2.0f, 2.5f, 4.5f, 1.0f),
            "V-SHAPE" to floatArrayOf(5.0f, 4.0f, 1.5f, -1.5f, -2.5f, -1.5f, 1.0f, 3.5f, 5.0f, 5.5f, 3.0f, 3.5f),
            "VOCAL" to floatArrayOf(-1.5f, -1.0f, 0f, 2.0f, 4.0f, 4.5f, 3.0f, 1.5f, 0f, -1.0f, -1.0f, 1.5f),
            "TREBLE" to floatArrayOf(0f, 0f, 0f, 0f, 0.5f, 1.5f, 3.0f, 5.0f, 6.5f, 7.0f, 0f, 5.0f),
            "WARM" to floatArrayOf(3.5f, 3.0f, 2.0f, 1.0f, 0.5f, -0.5f, -1.5f, -2.5f, -3.5f, -4.0f, 3.0f, -2.5f)
        )
        for ((pName, vals) in presets) {
            val pb = btn(pName) {
                applyEqPreset(vals)
                say("Preset EQ: $pName")
            }
            presetRow.addView(pb, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(4)
            })
        }
        presetScroll.addView(presetRow)
        eqTopRow.addView(btnEqPower, LinearLayout.LayoutParams(dp(74), ViewGroup.LayoutParams.WRAP_CONTENT))
        eqTopRow.addView(presetScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        // Rotary Knobs Row (Bass, Treble, Preamp)
        val knobsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = pill(BG, 12, BORDER)
            setPadding(dp(4), dp(2), dp(4), dp(4))
        }
        knobBass = RotaryKnobView(this, "BASS", CYAN).apply {
            valueDb = sp.getFloat("eq_10", 0f)
            onChanged = { v -> saveAndPushEq(10, v) }
        }
        knobTreble = RotaryKnobView(this, "TREBLE", CYAN).apply {
            valueDb = sp.getFloat("eq_11", 0f)
            onChanged = { v -> saveAndPushEq(11, v) }
        }
        knobPreamp = RotaryKnobView(this, "PREAMP", GOLD).apply {
            valueDb = sp.getFloat("eq_12", 0f)
            onChanged = { v -> saveAndPushEq(12, v) }
        }
        listOf(knobBass, knobTreble, knobPreamp).forEach { k ->
            knobsRow.addView(k, LinearLayout.LayoutParams(0, dp(88), 1f))
        }

        // 10-Band EQ Faders
        val fadersScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        val fadersRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        for (b in 0 until 10) {
            val savedDb = sp.getFloat("eq_$b", 0f)
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = pill(BG, 8, BORDER)
                setPadding(dp(3), dp(5), dp(3), dp(5))
            }
            val tvDb = txt(9f, CYAN, true).apply {
                typeface = Typeface.MONOSPACE
                text = "%+.0f".format(savedDb)
            }
            val sb = SeekBar(this).apply {
                max = 60 // -15.0 to +15.0 step 0.5
                progress = ((savedDb + 15f) * 2f).toInt().coerceIn(0, 60)
                tint(this, CYAN)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar, p: Int, u: Boolean) {
                        val db = (p - 30) * 0.5f
                        tvDb.text = "%+.0f".format(db)
                        if (u) saveAndPushEq(b, db)
                    }
                    override fun onStartTrackingTouch(s: SeekBar) {}
                    override fun onStopTrackingTouch(s: SeekBar) {}
                })
            }
            val tvHz = txt(9f, TXT_SEC, true).apply {
                typeface = Typeface.MONOSPACE
                text = EQ_FREQS[b]
            }
            eqSliders.add(sb)
            eqLabels.add(tvDb)
            col.addView(tvDb)
            col.addView(sb, LinearLayout.LayoutParams(dp(58), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
                bottomMargin = dp(4)
            })
            col.addView(tvHz)
            fadersRow.addView(col, LinearLayout.LayoutParams(dp(64), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(4)
            })
        }
        fadersScroll.addView(fadersRow)

        val eqHint = txt(9.5f, TXT_MUTED).apply {
            text = "Tip: Ketuk 2x kenop untuk reset 0 dB • Matikan EQ untuk Bit-Perfect Direct"
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, 0)
        }

        pageEq.addView(eqTopRow)
        pageEq.addView(knobsRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
            bottomMargin = dp(6)
        })
        pageEq.addView(fadersScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        pageEq.addView(eqHint)

        // --- TAB 2: LIBRARY (FOLDER TREE & SEARCH) ---
        pageLib = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(CARD, 16, BORDER)
            setPadding(dp(10), dp(8), dp(10), dp(6))
            visibility = View.GONE
        }

        val libTools = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val bAddFolder = btn("+ FOLDER", CYAN) {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 2)
        }
        val bScan = btn("SCAN") { scanAllFolders(keepPlayback = true) }
        val bClear = btn("CLEAR") {
            stopPlay()
            sp.edit().remove("trees").remove("last_uri").apply()
            applyLibrary(emptyList(), keepPlayback = false)
            say("Daftar folder dikosongkan")
        }
        listOf(bAddFolder to 1.3f, bScan to 0.9f, bClear to 0.9f).forEach { (v, w) ->
            libTools.addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w).apply {
                setMargins(dp(2), 0, dp(2), 0)
            })
        }

        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(6), dp(2), dp(5))
        }
        tvListHdr = txt(10f, TXT_SEC, true).apply {
            text = "LIBRARY (0)"
            typeface = Typeface.MONOSPACE
        }
        etSearch = EditText(this).apply {
            hint = "Cari lagu / folder…"
            setHintTextColor(TXT_MUTED)
            setTextColor(TXT_PRI)
            textSize = 11.5f
            isSingleLine = true
            background = pill(BG, 8, BORDER)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) { rebuildRows() }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        searchRow.addView(tvListHdr, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        searchRow.addView(etSearch, LinearLayout.LayoutParams(dp(150), ViewGroup.LayoutParams.WRAP_CONTENT))

        adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, labels) {
            override fun getView(p: Int, v: View?, par: ViewGroup): View {
                val t = super.getView(p, v, par) as TextView
                val row = rows.getOrNull(p)
                t.maxLines = 1
                t.ellipsize = TextUtils.TruncateAt.END
                if (row is ListRow.Header) {
                    t.setTextColor(GOLD)
                    t.setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                    t.setBackgroundColor(BG)
                    t.textSize = 11f
                    t.setPadding(dp(8), dp(7), dp(8), dp(7))
                } else if (row is ListRow.Item) {
                    val active = row.trackIdx == cur
                    t.setTextColor(if (active) CYAN else TXT_PRI)
                    t.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
                    t.setBackgroundColor(if (active) CYAN_DIM else Color.TRANSPARENT)
                    t.textSize = 12.5f
                    t.setPadding(dp(14), dp(8), dp(8), dp(8))
                }
                return t
            }
        }
        list = ListView(this).apply {
            adapter = this@MainActivity.adapter
            divider = ColorDrawable(BORDER)
            dividerHeight = 1
            setOnItemClickListener { _, _, p, _ ->
                when (val r = rows.getOrNull(p)) {
                    is ListRow.Header -> {
                        if (!collapsedFolders.add(r.folder)) collapsedFolders.remove(r.folder)
                        rebuildRows()
                    }
                    is ListRow.Item -> {
                        playIndex(r.trackIdx)
                        switchTab(0)
                    }
                    null -> {}
                }
            }
        }

        pageLib.addView(libTools)
        pageLib.addView(searchRow)
        pageLib.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        workspace.addView(pageDeck, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        workspace.addView(pageEq, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        workspace.addView(pageLib, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // ================= 3. PERSISTENT POWERAMP WAVEBAR & TRANSPORT DOCK =================
        val dockCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(CARD, 16, BORDER)
            setPadding(dp(10), dp(7), dp(10), dp(7))
        }

        val waveRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvElapsed = txt(10.5f, CYAN, true).apply { text = "0:00"; typeface = Typeface.MONOSPACE }
        tvTotal = txt(10.5f, TXT_SEC).apply { text = "0:00"; gravity = Gravity.END; typeface = Typeface.MONOSPACE }
        waveBar = PowerampWaveBar(this).apply {
            onSeek = { ratio, commit ->
                if (durUs > 0) {
                    val target = (ratio * durUs).toLong().coerceIn(0L, durUs)
                    tvElapsed.text = fmt(target)
                    dragging = !commit
                    if (commit && playing) seekUs = target
                }
            }
        }
        waveRow.addView(tvElapsed, LinearLayout.LayoutParams(dp(38), ViewGroup.LayoutParams.WRAP_CONTENT))
        waveRow.addView(waveBar, LinearLayout.LayoutParams(0, dp(30), 1f))
        waveRow.addView(tvTotal, LinearLayout.LayoutParams(dp(38), ViewGroup.LayoutParams.WRAP_CONTENT, 0f).apply {
            gravity = Gravity.END
        })

        // Transport Buttons
        btnShuffle = btn("SHUF") {
            shuffle = !shuffle
            sp.edit().putBoolean("shuffle", shuffle).apply()
            updateModeBtns()
            say(if (shuffle) "Shuffle aktif" else "Shuffle mati")
        }
        btnRepeat = btn("REP") {
            repeatMode = (repeatMode + 1) % 3
            sp.edit().putInt("repeat", repeatMode).apply()
            updateModeBtns()
            say(when (repeatMode) { 1 -> "Repeat Semua"; 2 -> "Repeat 1 Lagu"; else -> "Repeat Mati" })
        }
        updateModeBtns()

        btnPlay = btn("▶", CYAN) { togglePlay() }
        val ctrlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(5), 0, dp(5))
        }
        val bPrev = btn("|<") { prevTrack() }
        val bRew = btn("-10s") { seekRelative(-10_000_000L) }
        val bFwd = btn("+10s") { seekRelative(10_000_000L) }
        val bNext = btn(">|") { nextTrack() }
        val bStop = btn("■") { stopPlay(); say("Berhenti") }

        listOf(
            btnShuffle to 0.85f,
            bPrev to 0.75f,
            bRew to 0.85f,
            btnPlay to 1.35f,
            bFwd to 0.85f,
            bNext to 0.75f,
            btnRepeat to 0.85f,
            bStop to 0.65f
        ).forEach { (v, w) ->
            ctrlRow.addView(v, LinearLayout.LayoutParams(0, dp(36), w).apply {
                setMargins(dp(2), 0, dp(2), 0)
            })
        }

        // Master Volume Strip
        tvVolMode = txt(10f, TXT_SEC, true).apply { text = "DSP"; typeface = Typeface.MONOSPACE }
        tvVol = txt(10.5f, TXT_PRI, true).apply { gravity = Gravity.END; typeface = Typeface.MONOSPACE }
        val bVolDec = btn("-") { sbVol.progress = (sbVol.progress - 2).coerceIn(0, 100) }
        val bVolInc = btn("+") { sbVol.progress = (sbVol.progress + 2).coerceIn(0, 100) }
        sbVol = SeekBar(this).apply {
            max = 100
            tint(this, GOLD)
            progress = sp.getInt("vol", 100)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, u: Boolean) { applyVol(p) }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
        }
        val volRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(tvVolMode, LinearLayout.LayoutParams(dp(30), ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(bVolDec, LinearLayout.LayoutParams(dp(28), dp(26)))
            addView(sbVol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(bVolInc, LinearLayout.LayoutParams(dp(28), dp(26)))
            addView(tvVol, LinearLayout.LayoutParams(dp(38), ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        applyVol(sbVol.progress)

        dockCard.addView(waveRow)
        dockCard.addView(ctrlRow)
        dockCard.addView(volRow)

        // ================= 4. BOTTOM POWERAMP TAB BAR =================
        val navBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(5), 0, 0)
        }
        val bTabDeck = btn("◉ DECK") { switchTab(0) }
        val bTabEq = btn("⊞ EQ / TONE") { switchTab(1) }
        val bTabLib = btn("♫ LIBRARY") { switchTab(2) }
        tabBtns = listOf(bTabDeck, bTabEq, bTabLib)
        tabBtns.forEach { b ->
            navBar.addView(b, LinearLayout.LayoutParams(0, dp(34), 1f).apply {
                setMargins(dp(2), 0, dp(2), 0)
            })
        }

        root.addView(topBar)
        root.addView(workspace, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            topMargin = dp(6)
            bottomMargin = dp(6)
        })
        root.addView(dockCard)
        root.addView(navBar)
        setContentView(root)

        restoreEqFromPrefs()
        switchTab(0)
        scanAllFolders(keepPlayback = false)
    }

    private fun switchTab(idx: Int) {
        activeTab = idx
        pageDeck.visibility = if (idx == 0) View.VISIBLE else View.GONE
        pageEq.visibility = if (idx == 1) View.VISIBLE else View.GONE
        pageLib.visibility = if (idx == 2) View.VISIBLE else View.GONE
        tabBtns.forEachIndexed { i, b ->
            val sel = i == idx
            b.setTextColor(if (sel) Color.BLACK else TXT_SEC)
            b.background = pill(if (sel) CYAN else CARD, 10, if (sel) 0 else BORDER)
        }
    }

    private fun restoreEqFromPrefs() {
        for (b in 0 until 12) {
            Native.setEqBand(b, sp.getFloat("eq_$b", 0f))
        }
        Native.setEqBand(12, sp.getFloat("eq_12", 0f))
        Native.setEqEnabled(eqOn)
    }

    private fun setEqMaster(enabled: Boolean) {
        eqOn = enabled
        sp.edit().putBoolean("eq_on", eqOn).apply()
        Native.setEqEnabled(eqOn)
        btnEqPower.text = if (eqOn) "EQ: ON" else "EQ: OFF"
        btnEqPower.setTextColor(if (eqOn) Color.BLACK else TXT_PRI)
        btnEqPower.background = pill(if (eqOn) CYAN else CARD_HI, 10, if (eqOn) 0 else BORDER)
    }

    private fun saveAndPushEq(band: Int, db: Float) {
        sp.edit().putFloat("eq_$band", db).apply()
        Native.setEqBand(band, db)
        if (!eqOn && kotlin.math.abs(db) > 0.05f) setEqMaster(true)
    }

    private fun applyEqPreset(vals: FloatArray) {
        for (b in 0 until 10) {
            val v = vals[b]
            sp.edit().putFloat("eq_$b", v).apply()
            Native.setEqBand(b, v)
            eqSliders[b].progress = ((v + 15f) * 2f).toInt().coerceIn(0, 60)
            eqLabels[b].text = "%+.0f".format(v)
        }
        knobBass.valueDb = vals[10]
        saveAndPushEq(10, vals[10])
        knobTreble.valueDb = vals[11]
        saveAndPushEq(11, vals[11])
        setEqMaster(true)
    }

    @Deprecated("Back ke background agar audio & playlist tetap aktif")
    override fun onBackPressed() {
        if (activeTab != 0) {
            switchTab(0)
            return
        }
        if (playing) moveTaskToBack(true) else super.onBackPressed()
    }

    override fun onResume() {
        super.onResume()
        refreshDacStatus()
        ui.post(tick)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(tick)
    }

    override fun onDestroy() {
        super.onDestroy()
        pulseAnim?.cancel()
        try { unregisterReceiver(rx) } catch (_: Exception) {}
        if (isFinishing) stopPlay()
    }

    override fun onKeyDown(k: Int, e: KeyEvent?): Boolean {
        if (k == KeyEvent.KEYCODE_VOLUME_UP || k == KeyEvent.KEYCODE_VOLUME_DOWN) {
            sbVol.progress = (sbVol.progress + if (k == KeyEvent.KEYCODE_VOLUME_UP) 4 else -4).coerceIn(0, 100)
            return true
        }
        return super.onKeyDown(k, e)
    }

    @Deprecated("API lama agar tanpa dependency")
    override fun onActivityResult(req: Int, res: Int, d: Intent?) {
        super.onActivityResult(req, res, d)
        if (res != RESULT_OK || d == null) return
        if (req == 2) {
            val t = d.data ?: return
            try {
                contentResolver.takePersistableUriPermission(t, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {}
            val set = HashSet(sp.getStringSet("trees", emptySet()) ?: emptySet())
            set.add(t.toString())
            sp.edit().putStringSet("trees", set).apply()
            scanAllFolders(keepPlayback = playing)
        }
    }

    private fun updateModeBtns() {
        btnShuffle.setTextColor(if (shuffle) CYAN else TXT_SEC)
        btnShuffle.background = pill(if (shuffle) CYAN_DIM else CARD_HI, 10, if (shuffle) CYAN else BORDER)
        btnRepeat.text = if (repeatMode == 2) "REP 1" else "REP"
        btnRepeat.setTextColor(if (repeatMode > 0) CYAN else TXT_SEC)
        btnRepeat.background = pill(if (repeatMode > 0) CYAN_DIM else CARD_HI, 10, if (repeatMode > 0) CYAN else BORDER)
    }

    private fun refreshDacStatus() {
        val d = findDac()
        if (d == null) {
            tvDacDot.setTextColor(RED)
            tvDac.text = "USB DAC tidak terdeteksi"
        } else {
            tvDacDot.setTextColor(CYAN)
            val name = d.productName ?: d.deviceName
            tvDac.text = name
        }
    }

    private fun say(m: String) = runOnUiThread { tvMsg.text = m }

    private fun fmt(us: Long): String {
        val s = (us / 1_000_000).coerceAtLeast(0L)
        return "%d:%02d".format(s / 60, s % 60)
    }

    private fun fmtRate(hz: Int): String =
        if (hz % 1000 == 0) "${hz / 1000} kHz" else "%.1f kHz".format(hz / 1000.0)

    private fun applyVol(p: Int) {
        Native.setVolumePercent(p)
        tvVol.text = "$p%"
        sp.edit().putInt("vol", p).apply()
    }

    private fun seekRelative(deltaUs: Long) {
        if (playing && durUs > 0) {
            seekUs = (posUs + deltaUs).coerceIn(0L, durUs)
        }
    }

    private fun loadTrackMetadataAsync(track: Track, expectedIdx: Int) {
        Thread {
            var bmp: Bitmap? = null
            var artist: String? = null
            var album: String? = null
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(this, track.uri)
                artist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                album = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                val artBytes = mmr.embeddedPicture
                if (artBytes != null && artBytes.isNotEmpty()) {
                    val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                    bmp = BitmapFactory.decodeByteArray(artBytes, 0, artBytes.size, opts)
                }
            } catch (_: Exception) {
            } finally {
                try { mmr.release() } catch (_: Exception) {}
            }
            if (cur == expectedIdx) {
                val sub = listOfNotNull(
                    artist?.takeIf { it.isNotBlank() },
                    album?.takeIf { it.isNotBlank() }
                ).joinToString(" • ").ifEmpty { "Folder: ${track.folder}" }
                runOnUiThread {
                    if (cur == expectedIdx) {
                        vinylView.coverBitmap = bmp
                        tvArtist.text = sub
                    }
                }
            }
        }.start()
    }

    private fun folderTitleOf(tree: Uri): String {
        return try {
            val docId = DocumentsContract.getTreeDocumentId(tree)
            docId.substringAfterLast(':').substringAfterLast('/').ifEmpty { "Folder" }
        } catch (_: Exception) {
            "Folder"
        }
    }

    private fun scanTree(tree: Uri): List<Track> {
        val out = ArrayList<Track>()
        val rootName = folderTitleOf(tree)
        fun walk(docId: String, folderLabel: String) {
            val ch = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            contentResolver.query(ch, arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE
            ), null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    val n = c.getString(1) ?: ""
                    val m = c.getString(2) ?: ""
                    val sz = if (!c.isNull(3)) c.getLong(3) else 0L
                    if (m == DocumentsContract.Document.MIME_TYPE_DIR) {
                        walk(id, n.ifEmpty { folderLabel })
                    } else if (m.startsWith("audio/") || EXT.containsMatchIn(n)) {
                        out.add(Track(n, folderLabel, DocumentsContract.buildDocumentUriUsingTree(tree, id), sz))
                    }
                }
            }
        }
        walk(DocumentsContract.getTreeDocumentId(tree), rootName)
        return out
    }

    private fun scanAllFolders(keepPlayback: Boolean) {
        val saved = sp.getStringSet("trees", emptySet())?.toList().orEmpty()
        if (saved.isEmpty()) {
            applyLibrary(emptyList(), keepPlayback = false)
            return
        }
        say("Memindai ${saved.size} folder…")
        Thread {
            val merged = ArrayList<Track>()
            val seenUris = HashSet<String>()
            for (uriStr in saved) {
                try {
                    for (t in scanTree(Uri.parse(uriStr))) {
                        if (seenUris.add(t.uri.toString())) merged.add(t)
                    }
                } catch (_: Exception) {}
            }
            merged.sortWith(compareBy({ it.folder.lowercase() }, { it.name.lowercase() }))
            runOnUiThread {
                applyLibrary(merged, keepPlayback)
                tvMsg.text = "${merged.size} lagu dari ${saved.size} folder"
            }
        }.start()
    }

    private fun applyLibrary(l: List<Track>, keepPlayback: Boolean) {
        val activeUri = if (cur in tracks.indices) tracks[cur].uri.toString() else sp.getString("last_uri", null)
        if (!keepPlayback) stopPlay()

        tracks.clear()
        tracks.addAll(l)

        val restoredIdx = if (activeUri != null) tracks.indexOfFirst { it.uri.toString() == activeUri } else -1
        cur = if (restoredIdx >= 0) restoredIdx else if (tracks.isNotEmpty()) 0 else -1

        if (!keepPlayback) {
            srcSpec = "SRC  • Menunggu file"
            dacOutSpec = "DAC  • Menunggu playback"
            if (cur in tracks.indices) {
                val t = tracks[cur]
                tvCodecChip.text = "TRACK ${cur + 1}/${tracks.size}"
                tvTitle.text = t.name.substringBeforeLast('.')
                tvArtist.text = "Folder: ${t.folder}"
                waveBar.seedForTrack(t.uri.toString().hashCode())
                loadTrackMetadataAsync(t, cur)
            } else {
                tvCodecChip.text = "HI-RES USB"
                tvTitle.text = "Tambah Folder Musik"
                tvArtist.text = "Buka tab LIBRARY -> + FOLDER"
                vinylView.coverBitmap = null
            }
        }
        rebuildRows()
    }

    private fun rebuildRows() {
        val q = etSearch.text?.toString()?.trim()?.lowercase().orEmpty()
        rows.clear()
        labels.clear()

        val grouped = LinkedHashMap<String, ArrayList<Int>>()
        tracks.forEachIndexed { idx, t ->
            if (q.isEmpty() || t.name.lowercase().contains(q) || t.folder.lowercase().contains(q)) {
                grouped.getOrPut(t.folder) { ArrayList() }.add(idx)
            }
        }

        var visibleTracks = 0
        for ((folder, idxs) in grouped) {
            val isCollapsed = q.isEmpty() && collapsedFolders.contains(folder)
            val arrow = if (isCollapsed) "▸" else "▾"
            rows.add(ListRow.Header(folder, idxs.size, isCollapsed))
            labels.add("$arrow [DIR] $folder (${idxs.size})")
            if (!isCollapsed) {
                for ((localNo, idx) in idxs.withIndex()) {
                    val t = tracks[idx]
                    val ext = t.name.substringAfterLast('.', "").uppercase()
                    val tag = if (ext.isNotEmpty()) "  [$ext]" else ""
                    val mark = if (idx == cur) "▶ " else "${localNo + 1}. "
                    rows.add(ListRow.Item(idx))
                    labels.add("$mark${t.name.substringBeforeLast('.')}$tag")
                    visibleTracks++
                }
            }
        }

        adapter.notifyDataSetChanged()
        tvListHdr.text = if (q.isEmpty()) {
            "LIBRARY • ${tracks.size} TRK / ${grouped.size} DIR"
        } else {
            "FILTER • $visibleTracks/${tracks.size}"
        }
    }

    private fun setCur(i: Int) {
        cur = i
        seekUs = -1
        posUs = 0
        val t = tracks[i]
        sp.edit().putString("last_uri", t.uri.toString()).apply()
        loadTrackMetadataAsync(t, i)
        runOnUiThread {
            tvCodecChip.text = "TRACK ${i + 1}/${tracks.size}"
            tvTitle.text = t.name.substringBeforeLast('.')
            tvTitle.isSelected = true
            tvArtist.text = "Folder: ${t.folder}"
            waveBar.progress = 0f
            waveBar.seedForTrack(t.uri.toString().hashCode())
            tvElapsed.text = "0:00"
            collapsedFolders.remove(t.folder)
            rebuildRows()
            val rowPos = rows.indexOfFirst { it is ListRow.Item && it.trackIdx == i }
            if (rowPos >= 0) list.smoothScrollToPosition(rowPos)
        }
    }

    private fun togglePlay() {
        if (playing) paused = !paused
        else if (tracks.isNotEmpty()) startSession(if (cur in tracks.indices) cur else 0)
        else switchTab(2)
    }

    private fun playIndex(i: Int) {
        if (i !in tracks.indices) return
        if (playing) { jump = i; paused = false } else startSession(i)
    }

    private fun nextIndex(current: Int): Int {
        if (tracks.isEmpty()) return -1
        if (repeatMode == 2) return current
        if (shuffle && tracks.size > 1) {
            var r: Int
            do { r = Random.nextInt(tracks.size) } while (r == current)
            return r
        }
        val nxt = current + 1
        return when {
            nxt in tracks.indices -> nxt
            repeatMode == 1 -> 0
            else -> -1
        }
    }

    private fun nextTrack() {
        val nxt = if (repeatMode == 2 && tracks.isNotEmpty()) (cur + 1) % tracks.size else nextIndex(cur)
        if (nxt in tracks.indices) playIndex(nxt)
    }

    private fun prevTrack() {
        if (posUs > 3_000_000 && playing) {
            seekUs = 0L
            return
        }
        val prv = if (cur - 1 >= 0) cur - 1 else if (repeatMode == 1) tracks.lastIndex else 0
        if (prv in tracks.indices) playIndex(prv)
    }

    private fun stopPlay() {
        playing = false
        paused = false
        dacActive = false
        hwVol = false
        visView.active = false
        vinylView.spinning = false
        Native.abort()
        worker?.join(3000)
        worker = null
    }

    private fun findDac(): UsbDevice? = um.deviceList.values.firstOrNull { x ->
        (0 until x.interfaceCount).any { x.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_AUDIO }
    }

    private fun startSession(i: Int) {
        val d = findDac()
        if (d == null) { say("DAC tidak terdeteksi"); return }
        if (!um.hasPermission(d)) {
            pendingIdx = i
            var fl = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= 31) fl = fl or PendingIntent.FLAG_MUTABLE
            um.requestPermission(d, PendingIntent.getBroadcast(this, 0, Intent(ACT).setPackage(packageName), fl))
            return
        }
        pendingIdx = -1
        playing = true
        paused = false
        jump = -1
        seekUs = -1
        updateKeepAliveNotification(tracks[i].name.substringBeforeLast('.'), "Direct USB Audio Transport")
        worker = Thread { session(d, i) }.also { it.start() }
    }

    private fun updateKeepAliveNotification(title: String, spec: String) {
        try {
            val si = Intent(this, KeepAlive::class.java).apply {
                putExtra("title", title)
                putExtra("spec", spec)
            }
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(si) else startService(si)
        } catch (_: Exception) {}
    }

    private fun session(d: UsbDevice, first: Int) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        var conn: UsbDeviceConnection? = null
        try {
            wl = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "uac:play").apply { acquire(6 * 60 * 60 * 1000L) }
            conn = um.openDevice(d) ?: throw Exception("openDevice gagal")
            for (i in 0 until d.interfaceCount) {
                val itf = d.getInterface(i)
                if (itf.interfaceClass == UsbConstants.USB_CLASS_AUDIO) conn.claimInterface(itf, true)
            }
            val o = Native.open(conn.fileDescriptor)
            if (!o.startsWith("OK")) throw Exception(o)

            var i = first
            var lastRate = 0
            while (playing && i in tracks.indices) {
                setCur(i)
                try {
                    lastRate = decode(tracks[i], lastRate)
                } catch (e: Exception) {
                    say(tracks[i].name + ": " + (e.message ?: e.toString()))
                    Thread.sleep(800)
                }
                if (!playing) break
                if (jump >= 0) { i = jump; jump = -1 } else i = nextIndex(i)
            }
            if (playing) Native.drain()
            say("Selesai memutar")
        } catch (e: Exception) {
            say(e.message ?: e.toString())
        } finally {
            Native.stop()
            Native.close()
            conn?.close()
            try { wl?.release() } catch (_: Exception) {}
            playing = false
            paused = false
            dacActive = false
            hwVol = false
            dacOutSpec = "DAC  • Idle"
            try { stopService(Intent(this, KeepAlive::class.java)) } catch (_: Exception) {}
        }
    }

    private fun codecLabel(mime: String, fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").uppercase()
        return when {
            mime.contains("flac") -> "FLAC"
            mime.contains("alac") -> "ALAC"
            mime.contains("mpeg") -> "MP3"
            mime.contains("mp4a") -> "AAC/M4A"
            mime.contains("opus") -> "OPUS"
            mime.contains("vorbis") -> "OGG"
            mime.contains("raw") -> if (ext.isNotEmpty()) ext else "WAV"
            ext.isNotEmpty() -> ext
            else -> "AUDIO"
        }
    }

    private fun decode(track: Track, lastRate: Int): Int {
        var rateOut = lastRate
        val ex = MediaExtractor()
        var c: MediaCodec? = null
        try {
            ex.setDataSource(this, track.uri, null)
            val ti = (0 until ex.trackCount).firstOrNull {
                ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw Exception("Bukan file audio")
            ex.selectTrack(ti)
            val f = ex.getTrackFormat(ti)
            val mime = f.getString(MediaFormat.KEY_MIME) ?: "audio/*"
            durUs = if (f.containsKey(MediaFormat.KEY_DURATION)) f.getLong(MediaFormat.KEY_DURATION) else 0L

            val metaBitrate = if (f.containsKey(MediaFormat.KEY_BIT_RATE)) f.getInteger(MediaFormat.KEY_BIT_RATE) else 0
            val srcKbps = when {
                metaBitrate > 0 -> (metaBitrate + 500) / 1000
                track.size > 0 && durUs > 0 -> ((track.size * 8.0 * 1_000_000.0) / durUs / 1000.0).toInt()
                else -> 0
            }
            val metaBits = if (f.containsKey("bits-per-sample")) f.getInteger("bits-per-sample") else 0
            val cName = codecLabel(mime, track.name)

            val encList = buildList {
                if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) add(f.getInteger(MediaFormat.KEY_PCM_ENCODING))
                if (Build.VERSION.SDK_INT >= 31) add(AudioFormat.ENCODING_PCM_32BIT)
                add(AudioFormat.ENCODING_PCM_FLOAT)
                add(AudioFormat.ENCODING_PCM_16BIT)
            }.distinct()
            var codec: MediaCodec? = null
            for (enc in encList) {
                val cand = MediaCodec.createDecoderByType(mime)
                try {
                    val copy = MediaFormat(f).apply { setInteger(MediaFormat.KEY_PCM_ENCODING, enc) }
                    cand.configure(copy, null, null, 0)
                    cand.start()
                    codec = cand
                    break
                } catch (_: Exception) { try { cand.release() } catch (_: Exception) {} }
            }
            if (codec == null) codec = MediaCodec.createDecoderByType(mime).apply { configure(f, null, null, 0); start() }
            c = codec
            val bi = MediaCodec.BufferInfo()
            var inDone = false
            var started = false
            var pcmEnc = AudioFormat.ENCODING_PCM_16BIT

            while (playing && jump < 0) {
                if (paused) { Thread.sleep(40); continue }
                val sk = seekUs
                if (sk >= 0) {
                    seekUs = -1
                    ex.seekTo(sk, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    codec.flush()
                    Native.flush()
                    inDone = false
                    posUs = sk
                    continue
                }
                if (!inDone) {
                    val i = codec.dequeueInputBuffer(10000)
                    if (i >= 0) {
                        val b = codec.getInputBuffer(i)!!
                        val n = ex.readSampleData(b, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inDone = true
                        } else {
                            codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val oi = codec.dequeueOutputBuffer(bi, 10000)
                if (oi >= 0) {
                    if (!started) {
                        val of = codec.outputFormat
                        val rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        val ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        pcmEnc = if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) of.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                        val srcBits = when {
                            metaBits > 0 -> metaBits
                            pcmEnc == AudioFormat.ENCODING_PCM_24BIT_PACKED || pcmEnc == AudioFormat.ENCODING_PCM_32BIT || pcmEnc == AudioFormat.ENCODING_PCM_FLOAT -> 24
                            else -> 16
                        }
                        if (lastRate != 0 && rate != lastRate) Native.drain()
                        val r = Native.start(rate, ch, srcBits)
                        if (!r.startsWith("OK")) throw Exception(r)

                        val parts = r.split("|")
                        val outBits = parts.getOrNull(2)?.toIntOrNull() ?: 16
                        val slotBits = parts.getOrNull(3)?.toIntOrNull() ?: outBits
                        val outKbps = parts.getOrNull(4)?.toLongOrNull() ?: ((rate.toLong() * 2 * outBits) / 1000L)
                        nativeBp = parts.getOrNull(5) == "1"
                        hwVol = parts.getOrNull(6) == "1"

                        val rateStr = fmtRate(rate)
                        val srcKbpsStr = if (srcKbps > 0) " · $srcKbps kbps" else ""
                        srcSpec = "SRC  • $cName · ${srcBits}-bit · $rateStr · ${ch}ch$srcKbpsStr"

                        val slotNote = if (slotBits != outBits) " ($slotBits-bit slot)" else ""
                        val volNote = if (hwVol) " · HW Vol" else ""
                        dacOutSpec = "DAC  • $outBits-bit$slotNote · $rateStr · $outKbps kbps$volNote"
                        dacActive = true

                        runOnUiThread {
                            tvCodecChip.text = "$cName • $outBits-BIT / $rateStr"
                        }
                        updateKeepAliveNotification(
                            track.name.substringBeforeLast('.'),
                            "$cName $srcBits-bit/$rateStr ➔ USB DAC $outBits-bit"
                        )

                        rateOut = rate
                        started = true
                        say(if (hwVol) "Direct USB DAC (HW Volume)" else "Direct USB DAC (DSP Volume)")
                    }
                    val bb = codec.getOutputBuffer(oi)!!
                    if (bi.size > 0) {
                        if (bb.isDirect) Native.writeDirect(bb, bi.offset, bi.size, pcmEnc)
                        else {
                            bb.position(bi.offset); bb.limit(bi.offset + bi.size)
                            val a = ByteArray(bi.size); bb.get(a)
                            Native.writeBytes(a, a.size, pcmEnc)
                        }
                    }
                    posUs = bi.presentationTimeUs
                    codec.releaseOutputBuffer(oi, false)
                    if (bi.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
            if (jump >= 0) Native.flush()
        } finally {
            try { c?.stop(); c?.release() } catch (_: Exception) {}
            ex.release()
        }
        return rateOut
    }
}
