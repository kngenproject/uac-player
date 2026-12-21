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
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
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
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.SeekBar
import android.widget.TextView
import java.nio.ByteBuffer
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
    external fun setVolumePercent(pct: Int)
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

class WalkmanMeterView(ctx: Context) : View(ctx) {
    var active = false
    var meterMode = 0 // 0 = Dual Analog VU, 1 = 16-Band Real DSP Spectrum

    private var needleL = 0f
    private var needleR = 0f
    private val bars = FloatArray(16)
    private val caps = FloatArray(16)

    private var vuShaderL: LinearGradient? = null
    private var vuShaderR: LinearGradient? = null
    private var specBgShader: LinearGradient? = null
    private var specBarShader: LinearGradient? = null

    private val pBg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pFrame = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = 0xFF3A3122.toInt()
    }
    private val pArc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
        color = 0x55D9A043
    }
    private val pTick = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 2f
        textSize = 18f
        typeface = Typeface.MONOSPACE
        textAlign = Paint.Align.CENTER
    }
    private val pNeedle = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 3.2f
        strokeCap = Paint.Cap.ROUND
        color = 0xFFFF5252.toInt()
    }
    private val pGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 7.5f
        strokeCap = Paint.Cap.ROUND
        color = 0x3DFF5252
    }
    private val pHub = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFD9A043.toInt()
    }
    private val pHubInner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF14110C.toInt()
    }
    private val pLabel = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFD9A043.toInt()
        textSize = 20f
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val pBar = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val arcRect = RectF()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val gap = 14f
        val dialW = (w - gap) / 2f
        vuShaderL = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            intArrayOf(0xFF1D1811.toInt(), 0xFF100D09.toInt()),
            null, Shader.TileMode.CLAMP
        )
        vuShaderR = LinearGradient(
            dialW + gap, 0f, dialW + gap, h.toFloat(),
            intArrayOf(0xFF1D1811.toInt(), 0xFF100D09.toInt()),
            null, Shader.TileMode.CLAMP
        )
        specBgShader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            intArrayOf(0xFF13161D.toInt(), 0xFF0A0C10.toInt()),
            null, Shader.TileMode.CLAMP
        )
        specBarShader = LinearGradient(
            0f, h.toFloat(), 0f, 16f,
            intArrayOf(0xFF9A681A.toInt(), 0xFFD9A043.toInt(), 0xFFFDE08D.toInt()),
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

        val targetL = if (active) toDbNorm(rawL) else 0f
        val targetR = if (active) toDbNorm(rawR) else 0f

        needleL += (targetL - needleL) * (if (targetL > needleL) 0.44f else 0.15f)
        needleR += (targetR - needleR) * (if (targetR > needleR) 0.44f else 0.15f)

        if (meterMode == 0) drawAnalogVu(c, w, h) else drawSpectrum(c, w, h)

        if (active || needleL > 0.004f || needleR > 0.004f || bars.any { it > 0.004f }) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawAnalogVu(c: Canvas, w: Float, h: Float) {
        val gap = 14f
        val dialW = (w - gap) / 2f
        val labels = arrayOf("-20", "-10", "-5", "0", "+3")
        val angles = floatArrayOf(-44f, -22f, 0f, 22f, 42f)

        for (ch in 0..1) {
            val left = ch * (dialW + gap)
            rect.set(left + 1f, 1f, left + dialW - 1f, h - 1f)

            pBg.shader = if (ch == 0) vuShaderL else vuShaderR
            c.drawRoundRect(rect, 16f, 16f, pBg)
            c.drawRoundRect(rect, 16f, 16f, pFrame)

            // Pivot terletak presisi di bagian bawah-tengah dial sehingga pangkal jarum & hub menyatu
            val cx = left + dialW * 0.5f
            val cy = h * 0.90f
            val r = min(dialW * 0.62f, h * 0.72f)

            arcRect.set(cx - r * 0.84f, cy - r * 0.84f, cx + r * 0.84f, cy + r * 0.84f)
            c.drawArc(arcRect, -134f, 88f, false, pArc)

            for (i in labels.indices) {
                val rad = Math.toRadians((angles[i] - 90f).toDouble())
                pTick.color = if (i >= 3) 0xFFF87171.toInt() else 0xFFD9A043.toInt()
                val x1 = cx + cos(rad).toFloat() * (r * 0.74f)
                val y1 = cy + sin(rad).toFloat() * (r * 0.74f)
                val x2 = cx + cos(rad).toFloat() * (r * 0.88f)
                val y2 = cy + sin(rad).toFloat() * (r * 0.88f)
                c.drawLine(x1, y1, x2, y2, pTick)

                val tx = cx + cos(rad).toFloat() * (r * 0.56f)
                val ty = cy + sin(rad).toFloat() * (r * 0.56f) + 6f
                c.drawText(labels[i], tx, ty, pTick)
            }

            pLabel.textAlign = Paint.Align.LEFT
            c.drawText(if (ch == 0) "CH-L" else "CH-R", left + 14f, 25f, pLabel)
            pLabel.textAlign = Paint.Align.RIGHT
            c.drawText("VU", left + dialW - 14f, 25f, pLabel)

            val level = if (ch == 0) needleL else needleR
            val deg = -44f + level * 86f
            val rad = Math.toRadians((deg - 90f).toDouble())
            val nx = cx + cos(rad).toFloat() * (r * 0.90f)
            val ny = cy + sin(rad).toFloat() * (r * 0.90f)
            c.drawLine(cx, cy, nx, ny, pGlow)
            c.drawLine(cx, cy, nx, ny, pNeedle)
            c.drawCircle(cx, cy, 8f, pHub)
            c.drawCircle(cx, cy, 3.5f, pHubInner)
        }
    }

    private fun drawSpectrum(c: Canvas, w: Float, h: Float) {
        rect.set(1f, 1f, w - 1f, h - 1f)
        pBg.shader = specBgShader
        c.drawRoundRect(rect, 16f, 16f, pBg)
        c.drawRoundRect(rect, 16f, 16f, pFrame)

        val lo = if (active) Native.spectrumLo() else 0L
        val hi = if (active) Native.spectrumHi() else 0L

        val n = bars.size
        val pad = 16f
        val gap = 7f
        val bw = (w - pad * 2f - gap * (n - 1)) / n
        val maxH = h - 34f
        pBar.shader = specBarShader

        for (i in 0 until n) {
            val rawByte = if (i < 8) ((lo ushr (i * 8)) and 0xFFL).toInt() else ((hi ushr ((i - 8) * 8)) and 0xFFL).toInt()
            val target = if (active) (rawByte / 255f).coerceIn(0f, 1f) else 0f

            bars[i] += (target - bars[i]) * (if (target > bars[i]) 0.55f else 0.18f)
            if (bars[i] >= caps[i]) caps[i] = bars[i] else caps[i] = max(0f, caps[i] - 0.011f)

            val x = pad + i * (bw + gap)
            val bh = max(3f, bars[i] * maxH)
            c.drawRoundRect(x, h - 11f - bh, x + bw, h - 11f, 4f, 4f, pBar)

            if (caps[i] > 0.02f) {
                val cy = h - 11f - caps[i] * maxH - 4f
                c.drawRect(x, cy, x + bw, cy + 2.5f, pHub)
            }
        }
        pLabel.textAlign = Paint.Align.LEFT
        c.drawText("50Hz", 16f, 22f, pLabel)
        pLabel.textAlign = Paint.Align.RIGHT
        c.drawText("16kHz • RTA", w - 16f, 22f, pLabel)
    }
}

class MainActivity : Activity() {
    private val ACT = "com.kngen.uac.USB"
    private val BG = 0xFF060709.toInt()
    private val CARD = 0xFF101217.toInt()
    private val CARD_HI = 0xFF181B23.toInt()
    private val BORDER = 0xFF262A35.toInt()
    private val GOLD = 0xFFD9A043.toInt()
    private val GOLD_DIM = 0x2AD9A043
    private val GREEN = 0xFF34D399.toInt()
    private val RED = 0xFFF87171.toInt()
    private val TXT_PRI = 0xFFF5F6F8.toInt()
    private val TXT_SEC = 0xFF9AA1B2.toInt()
    private val TXT_MUTED = 0xFF5E6577.toInt()
    private val EXT = Regex("\\.(mp3|flac|wav|ogg|opus|m4a|aac|wma|aiff?|alac)$", RegexOption.IGNORE_CASE)

    private lateinit var um: UsbManager
    private lateinit var sp: SharedPreferences
    private lateinit var tvDacDot: TextView
    private lateinit var tvDac: TextView
    private lateinit var tvBpBadge: TextView
    private lateinit var tvTrackIdx: TextView
    private lateinit var tvTitle: TextView
    private lateinit var tvSrcSpec: TextView
    private lateinit var tvDacSpec: TextView
    private lateinit var tvMsg: TextView
    private lateinit var tvElapsed: TextView
    private lateinit var tvTotal: TextView
    private lateinit var tvVolMode: TextView
    private lateinit var tvVol: TextView
    private lateinit var tvListHdr: TextView
    private lateinit var etSearch: EditText
    private lateinit var meterView: WalkmanMeterView
    private lateinit var sbPos: SeekBar
    private lateinit var sbVol: SeekBar
    private lateinit var btnPlay: Button
    private lateinit var btnShuffle: Button
    private lateinit var btnRepeat: Button
    private lateinit var list: ListView
    private lateinit var adapter: ArrayAdapter<String>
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
                        say("DAC terputus")
                    }
                }
            }
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (playing && !dragging && durUs > 0) {
                sbPos.progress = (posUs * 1000 / durUs).toInt().coerceIn(0, 1000)
            }
            if (playing && !dragging) {
                tvElapsed.text = fmt(posUs)
                tvTotal.text = fmt(durUs)
            }
            tvSrcSpec.text = srcSpec
            tvDacSpec.text = dacOutSpec

            val activeStream = playing && !paused
            if (meterView.active != activeStream) {
                meterView.active = activeStream
                if (activeStream) meterView.postInvalidateOnAnimation()
            }

            val isHw = dacActive && hwVol
            tvVolMode.text = if (isHw) "HW" else "DSP"
            tvVolMode.setTextColor(if (isHw) GREEN else TXT_SEC)

            val bp = ((sbVol.progress == 100) || isHw) && nativeBp
            tvBpBadge.text = when {
                bp && isHw && sbVol.progress < 100 -> "DIRECT • HW VOL"
                bp -> "DIRECT • BIT-PERFECT"
                else -> "DSP VOL ${sbVol.progress}%"
            }
            tvBpBadge.setTextColor(if (bp) GOLD else TXT_SEC)
            tvBpBadge.background = pill(if (bp) GOLD_DIM else CARD_HI, 8, if (bp) GOLD else BORDER)

            if (activeStream && bp) {
                if (pulseAnim?.isRunning != true) pulseAnim?.start()
            } else {
                pulseAnim?.cancel()
                tvBpBadge.alpha = 1f
            }

            btnPlay.text = if (activeStream) "PAUSE" else "PLAY"
            ui.postDelayed(this, 250)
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
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(70).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.animate().scaleX(1f).scaleY(1f).setDuration(170).setInterpolator(OvershootInterpolator(2.0f)).start()
            }
            false
        }
    }

    private fun btn(l: String, hl: Boolean = false, f: () -> Unit) = Button(this).apply {
        text = l
        isAllCaps = false
        textSize = if (hl) 13f else 12f
        setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        setTextColor(if (hl) Color.BLACK else TXT_PRI)
        background = pill(if (hl) GOLD else CARD_HI, 10, if (hl) 0 else BORDER)
        setPadding(dp(4), dp(9), dp(4), dp(9))
        minHeight = 0
        minimumHeight = 0
        minWidth = 0
        minimumWidth = 0
        springTouch()
        setOnClickListener { f() }
    }

    private fun tint(s: SeekBar) {
        s.progressTintList = ColorStateList.valueOf(GOLD)
        s.thumbTintList = ColorStateList.valueOf(GOLD)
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
            setPadding(dp(12), dp(10), dp(12), dp(8))
        }

        // 1. Walkman Signature Header Bar
        val dacBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pill(CARD, 12, BORDER)
            setPadding(dp(10), dp(7), dp(10), dp(7))
        }
        val wmLogo = txt(11f, Color.BLACK, true).apply {
            text = "W."
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD_ITALIC)
            background = pill(GOLD, 6)
            setPadding(dp(7), dp(2), dp(7), dp(2))
        }
        tvDacDot = txt(11f, RED, true).apply { text = "  ● " }
        tvDac = txt(12f, TXT_PRI, true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val btn100 = TextView(this).apply {
            text = "DIRECT 100%"
            textSize = 10f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(GOLD)
            background = pill(GOLD_DIM, 8, GOLD)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            springTouch()
            setOnClickListener {
                sbVol.progress = 100
                applyVol(100)
                say("Direct Source 100% aktif")
            }
        }
        dacBar.addView(wmLogo)
        dacBar.addView(tvDacDot)
        dacBar.addView(tvDac, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        dacBar.addView(btn100)

        // 2. Walkman Reference Deck Card
        val playerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(CARD, 16, BORDER)
            setPadding(dp(14), dp(11), dp(14), dp(11))
        }

        val topMeta = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvTrackIdx = txt(10f, GOLD, true).apply {
            text = "WALKMAN USB TRANSPORT"
            typeface = Typeface.MONOSPACE
        }
        tvBpBadge = txt(10f, GOLD, true).apply {
            text = "DIRECT • BIT-PERFECT"
            typeface = Typeface.MONOSPACE
            background = pill(GOLD_DIM, 8, GOLD)
            setPadding(dp(7), dp(2), dp(7), dp(2))
        }
        pulseAnim = ObjectAnimator.ofFloat(tvBpBadge, "alpha", 1f, 0.58f).apply {
            duration = 950
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
        }
        topMeta.addView(tvTrackIdx, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        topMeta.addView(tvBpBadge)

        tvTitle = txt(17f, TXT_PRI, true).apply {
            maxLines = 1
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.MARQUEE
            marqueeRepeatLimit = -1
            isSelected = true
            text = "Tambah Folder Musik"
            setPadding(0, dp(4), 0, dp(6))
        }

        meterView = WalkmanMeterView(this).apply {
            meterMode = sp.getInt("meter_mode", 0)
            springTouch()
            setOnClickListener {
                meterMode = (meterMode + 1) % 2
                sp.edit().putInt("meter_mode", meterMode).apply()
                invalidate()
                say(if (meterMode == 0) "Meter: Dual Analog VU" else "Meter: 16-Band RTA Spectrum")
            }
        }

        val signalBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(BG, 10, BORDER)
            setPadding(dp(10), dp(7), dp(10), dp(7))
        }
        tvSrcSpec = txt(11f, TXT_SEC).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            typeface = Typeface.MONOSPACE
            text = srcSpec
        }
        tvDacSpec = txt(11f, GOLD, true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            typeface = Typeface.MONOSPACE
            text = dacOutSpec
            setPadding(0, dp(2), 0, 0)
        }
        signalBox.addView(tvSrcSpec)
        signalBox.addView(tvDacSpec)

        tvMsg = txt(11f, TXT_MUTED).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(5), 0, 0)
        }

        sbPos = SeekBar(this).apply {
            max = 1000
            tint(this)
            setPadding(dp(4), dp(6), dp(4), dp(2))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, u: Boolean) {
                    if (u && durUs > 0) tvElapsed.text = fmt(p * durUs / 1000)
                }
                override fun onStartTrackingTouch(sb: SeekBar) { dragging = true }
                override fun onStopTrackingTouch(sb: SeekBar) {
                    if (playing && durUs > 0) seekUs = sb.progress * durUs / 1000
                    dragging = false
                }
            })
        }

        val timeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tvElapsed = txt(11f, TXT_SEC).apply { text = "0:00"; typeface = Typeface.MONOSPACE }
        tvTotal = txt(11f, TXT_SEC).apply { text = "0:00"; gravity = Gravity.END; typeface = Typeface.MONOSPACE }
        timeRow.addView(tvElapsed, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        timeRow.addView(tvTotal, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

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

        btnPlay = btn("PLAY", true) { togglePlay() }
        val ctrl = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(7), 0, 0)
        }
        val bPrev = btn("|<") { prevTrack() }
        val bRew = btn("-10s") { seekRelative(-10_000_000L) }
        val bFwd = btn("+10s") { seekRelative(10_000_000L) }
        val bNext = btn(">|") { nextTrack() }

        listOf(
            btnShuffle to 0.9f,
            bPrev to 0.8f,
            bRew to 0.9f,
            btnPlay to 1.4f,
            bFwd to 0.9f,
            bNext to 0.8f,
            btnRepeat to 0.9f
        ).forEach { (v, w) ->
            ctrl.addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w).apply {
                setMargins(dp(2), 0, dp(2), 0)
            })
        }

        playerCard.addView(topMeta)
        playerCard.addView(tvTitle)
        playerCard.addView(meterView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(74)).apply {
            bottomMargin = dp(7)
        })
        playerCard.addView(signalBox)
        playerCard.addView(tvMsg)
        playerCard.addView(sbPos)
        playerCard.addView(timeRow)
        playerCard.addView(ctrl)

        // 3. Volume & Library Controls Card
        val toolCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(CARD, 14, BORDER)
            setPadding(dp(12), dp(7), dp(12), dp(7))
        }

        tvVolMode = txt(11f, TXT_SEC, true).apply { text = "DSP"; typeface = Typeface.MONOSPACE }
        tvVol = txt(12f, TXT_PRI, true).apply { gravity = Gravity.END; typeface = Typeface.MONOSPACE }
        val bVolDec = btn("-") { sbVol.progress = (sbVol.progress - 2).coerceIn(0, 100) }
        val bVolInc = btn("+") { sbVol.progress = (sbVol.progress + 2).coerceIn(0, 100) }
        sbVol = SeekBar(this).apply {
            max = 100
            tint(this)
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
            addView(tvVolMode, LinearLayout.LayoutParams(dp(34), ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(bVolDec, LinearLayout.LayoutParams(dp(32), dp(29)))
            addView(sbVol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(bVolInc, LinearLayout.LayoutParams(dp(32), dp(29)))
            addView(tvVol, LinearLayout.LayoutParams(dp(42), ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        applyVol(sbVol.progress)

        val pickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        val bAddFolder = btn("+ FOLDER") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 2)
        }
        val bScan = btn("SCAN") { scanAllFolders(keepPlayback = true) }
        val bClear = btn("CLEAR") {
            stopPlay()
            sp.edit().remove("trees").remove("last_uri").apply()
            applyLibrary(emptyList(), keepPlayback = false)
            say("Daftar folder dikosongkan")
        }
        val bStop = btn("STOP") { stopPlay(); say("Berhenti") }

        listOf(
            bAddFolder to 1.2f,
            bScan to 0.9f,
            bClear to 0.9f,
            bStop to 0.9f
        ).forEach { (v, w) ->
            pickRow.addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w).apply {
                setMargins(dp(2), 0, dp(2), 0)
            })
        }

        toolCard.addView(volRow)
        toolCard.addView(pickRow)

        // 4. Grouped Folder Library Card
        val listCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(CARD, 14, BORDER)
            setPadding(dp(10), dp(7), dp(10), dp(4))
        }
        val listHdrRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), dp(5))
        }
        tvListHdr = txt(10f, TXT_SEC, true).apply {
            text = "LIBRARY (0)"
            typeface = Typeface.MONOSPACE
        }
        etSearch = EditText(this).apply {
            hint = "Cari lagu / folder…"
            setHintTextColor(TXT_MUTED)
            setTextColor(TXT_PRI)
            textSize = 12f
            isSingleLine = true
            background = pill(BG, 8, BORDER)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) { rebuildRows() }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        listHdrRow.addView(tvListHdr, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        listHdrRow.addView(etSearch, LinearLayout.LayoutParams(dp(146), ViewGroup.LayoutParams.WRAP_CONTENT))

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
                    t.setTextColor(if (active) GOLD else TXT_PRI)
                    t.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
                    t.setBackgroundColor(if (active) GOLD_DIM else Color.TRANSPARENT)
                    t.textSize = 13f
                    t.setPadding(dp(14), dp(9), dp(8), dp(9))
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
                    is ListRow.Item -> playIndex(r.trackIdx)
                    null -> {}
                }
            }
        }
        listCard.addView(listHdrRow)
        listCard.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val gap = { LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(7) } }
        root.addView(dacBar)
        root.addView(playerCard, gap())
        root.addView(toolCard, gap())
        root.addView(listCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(7) })
        setContentView(root)

        scanAllFolders(keepPlayback = false)
    }

    @Deprecated("Back ke background agar audio & playlist tetap aktif")
    override fun onBackPressed() {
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

    // ---------- helpers ----------
    private fun updateModeBtns() {
        btnShuffle.setTextColor(if (shuffle) GOLD else TXT_SEC)
        btnShuffle.background = pill(if (shuffle) GOLD_DIM else CARD_HI, 10, if (shuffle) GOLD else BORDER)
        btnRepeat.text = if (repeatMode == 2) "REP 1" else "REP"
        btnRepeat.setTextColor(if (repeatMode > 0) GOLD else TXT_SEC)
        btnRepeat.background = pill(if (repeatMode > 0) GOLD_DIM else CARD_HI, 10, if (repeatMode > 0) GOLD else BORDER)
    }

    private fun refreshDacStatus() {
        val d = findDac()
        if (d == null) {
            tvDacDot.setTextColor(RED)
            tvDac.text = "USB DAC tidak terdeteksi"
        } else {
            tvDacDot.setTextColor(GREEN)
            val name = d.productName ?: d.deviceName
            tvDac.text = "DAC: $name"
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
                tvTrackIdx.text = "TRACK ${cur + 1}/${tracks.size} • ${tracks[cur].folder}"
                tvTitle.text = tracks[cur].name.substringBeforeLast('.')
            } else {
                tvTrackIdx.text = "WALKMAN USB TRANSPORT"
                tvTitle.text = "Tambah Folder Musik"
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
        sp.edit().putString("last_uri", tracks[i].uri.toString()).apply()
        runOnUiThread {
            tvTrackIdx.text = "TRACK ${i + 1}/${tracks.size} • ${tracks[i].folder}"
            tvTitle.text = tracks[i].name.substringBeforeLast('.')
            tvTitle.isSelected = true
            sbPos.progress = 0
            tvElapsed.text = "0:00"
            collapsedFolders.remove(tracks[i].folder)
            rebuildRows()
            val rowPos = rows.indexOfFirst { it is ListRow.Item && it.trackIdx == i }
            if (rowPos >= 0) list.smoothScrollToPosition(rowPos)
        }
    }

    // ---------- kontrol ----------
    private fun togglePlay() {
        if (playing) paused = !paused
        else if (tracks.isNotEmpty()) startSession(if (cur in tracks.indices) cur else 0)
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
        meterView.active = false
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
        try {
            val si = Intent(this, KeepAlive::class.java)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(si) else startService(si)
        } catch (_: Exception) {}
        worker = Thread { session(d, i) }.also { it.start() }
    }

    // ---------- sesi playback ----------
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
