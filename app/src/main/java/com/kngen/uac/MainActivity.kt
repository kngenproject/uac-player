package com.kngen.uac

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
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
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.SeekBar
import android.widget.TextView
import java.nio.ByteBuffer
import kotlin.random.Random

object Native {
    init { System.loadLibrary("uac") }
    external fun open(fd: Int): String
    external fun start(rate: Int, ch: Int, srcBits: Int): String
    external fun writeDirect(buf: ByteBuffer, off: Int, len: Int, encoding: Int)
    external fun writeBytes(arr: ByteArray, len: Int, encoding: Int)
    external fun stats(): String
    external fun setVolumePercent(pct: Int)
    external fun hasHwVolume(): Boolean
    external fun flush()
    external fun drain()
    external fun abort()
    external fun stop()
    external fun close()
}

class Track(val name: String, val uri: Uri, val size: Long = 0L)

class MainActivity : Activity() {
    private val ACT = "com.kngen.uac.USB"
    private val BG = 0xFF0B0D11.toInt()
    private val CARD = 0xFF141820.toInt()
    private val CARD_HI = 0xFF1E2430.toInt()
    private val BORDER = 0xFF283040.toInt()
    private val ACC = 0xFFF59E0B.toInt()
    private val ACC_DIM = 0x2DF59E0B
    private val GREEN = 0xFF10B981.toInt()
    private val BLUE = 0xFF38BDF8.toInt()
    private val RED = 0xFFEF4444.toInt()
    private val TXT_PRI = 0xFFF8FAFC.toInt()
    private val TXT_SEC = 0xFF94A3B8.toInt()
    private val TXT_MUTED = 0xFF64748B.toInt()
    private val EXT = Regex("\\.(mp3|flac|wav|ogg|opus|m4a|aac|wma|aiff?|alac)$", RegexOption.IGNORE_CASE)

    private lateinit var um: UsbManager
    private lateinit var sp: SharedPreferences
    private lateinit var tvDacDot: TextView
    private lateinit var tvDac: TextView
    private lateinit var tvBpBadge: TextView
    private lateinit var tvTrackIdx: TextView
    private lateinit var tvTitle: TextView
    private lateinit var tvSubMeta: TextView
    private lateinit var tvSrcNode: TextView
    private lateinit var tvUsbNode: TextView
    private lateinit var tvDacNode: TextView
    private lateinit var tvMsg: TextView
    private lateinit var tvElapsed: TextView
    private lateinit var tvTotal: TextView
    private lateinit var tvVolMode: TextView
    private lateinit var tvVol: TextView
    private lateinit var tvListHdr: TextView
    private lateinit var etSearch: EditText
    private lateinit var sbPos: SeekBar
    private lateinit var sbVol: SeekBar
    private lateinit var btnPlay: Button
    private lateinit var btnShuffle: Button
    private lateinit var btnRepeat: Button
    private lateinit var list: ListView
    private lateinit var adapter: ArrayAdapter<String>

    private val allTracks = ArrayList<Track>()
    private val filteredIdx = ArrayList<Int>()
    private val names = ArrayList<String>()

    @Volatile private var cur = -1
    @Volatile private var playing = false
    @Volatile private var paused = false
    @Volatile private var jump = -1
    @Volatile private var seekUs = -1L
    @Volatile private var posUs = 0L
    @Volatile private var durUs = 0L
    @Volatile private var srcInfo = "Menunggu file audio"
    @Volatile private var dacInfo = "Menunggu USB DAC"
    @Volatile private var nativeBp = true
    @Volatile private var hwVolActive = false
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
                    } else say("Izin USB DAC ditolak")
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
                sbPos.progress = (posUs * 1000 / durUs).toInt().coerceIn(0, 1000)
            }
            if (playing && !dragging) {
                tvElapsed.text = fmt(posUs)
                tvTotal.text = fmt(durUs)
            }
            tvSrcNode.text = srcInfo
            tvDacNode.text = dacInfo

            if (playing) {
                val st = Native.stats().split("|")
                val fill = st.getOrNull(0)?.toIntOrNull() ?: 0
                val ur = st.getOrNull(1)?.toIntOrNull() ?: 0
                tvUsbNode.text = if (ur == 0) "ISO LOCK · BUF $fill%" else "ISO SYNC · BUF $fill% (UR:$ur)"
                tvUsbNode.setTextColor(if (ur == 0) GREEN else ACC)
            } else {
                tvUsbNode.text = "DIRECT LIBUSB • IDLE"
                tvUsbNode.setTextColor(TXT_SEC)
            }

            val isHw = playing && hwVolActive
            tvVolMode.text = if (isHw) "HW" else "DSP"
            tvVolMode.setTextColor(if (isHw) GREEN else TXT_SEC)

            val volBp = (sbVol.progress == 100) || isHw
            val fullBp = volBp && nativeBp
            tvBpBadge.text = when {
                fullBp && isHw && sbVol.progress < 100 -> "★ BIT-PERFECT (HW VOL)"
                fullBp -> "★ BIT-PERFECT"
                volBp -> "BIT-EXACT VOL"
                else -> "DSP VOL ${sbVol.progress}%"
            }
            tvBpBadge.setTextColor(if (fullBp) ACC else TXT_SEC)
            tvBpBadge.background = pill(if (fullBp) ACC_DIM else CARD_HI, 8, if (fullBp) ACC else BORDER)
            btnPlay.text = if (playing && !paused) "❚❚" else "▶"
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

    private fun btn(l: String, hl: Boolean = false, f: () -> Unit) = Button(this).apply {
        text = l
        isAllCaps = false
        textSize = if (hl) 16f else 13f
        if (hl) setTypeface(null, Typeface.BOLD)
        setTextColor(if (hl) Color.BLACK else TXT_PRI)
        background = pill(if (hl) ACC else CARD_HI, 10, if (hl) 0 else BORDER)
        setPadding(dp(6), dp(9), dp(6), dp(9))
        minHeight = 0
        minimumHeight = 0
        minWidth = 0
        minimumWidth = 0
        setOnClickListener { f() }
    }

    private fun tint(s: SeekBar) {
        s.progressTintList = ColorStateList.valueOf(ACC)
        s.thumbTintList = ColorStateList.valueOf(ACC)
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
            setBackgroundColor(BG)
            setPadding(dp(12), dp(12), dp(12), dp(8))
        }

        // 1. Header Status DAC + Quick 100% Button
        val dacBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pill(CARD, 12, BORDER)
            setPadding(dp(12), dp(8), dp(10), dp(8))
        }
        tvDacDot = txt(12f, RED, true).apply { text = "● " }
        tvDac = txt(12f, TXT_PRI, true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val btn100 = TextView(this).apply {
            text = "100% MAX"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(ACC)
            background = pill(ACC_DIM, 8, ACC)
            setPadding(dp(9), dp(4), dp(9), dp(4))
            setOnClickListener {
                sbVol.progress = 100
                applyVol(100)
                say("Volume diatur ke 100% (0 dB)")
            }
        }
        dacBar.addView(tvDacDot)
        dacBar.addView(tvDac, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        dacBar.addView(btn100)

        // 2. Now Playing & 3-Stage Signal Path Card
        val playerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(CARD, 16, BORDER)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        val topMeta = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvTrackIdx = txt(11f, TXT_SEC, true).apply { text = "PLAYLIST KOSONG" }
        tvBpBadge = txt(10f, ACC, true).apply {
            text = "★ BIT-PERFECT"
            background = pill(ACC_DIM, 8, ACC)
            setPadding(dp(8), dp(3), dp(8), dp(3))
        }
        topMeta.addView(tvTrackIdx, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        topMeta.addView(tvBpBadge)

        tvTitle = txt(18f, TXT_PRI, true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            text = "Pilih Folder atau File Audio"
            setPadding(0, dp(4), 0, dp(2))
        }
        tvSubMeta = txt(11f, TXT_SEC).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            text = "Mendukung FLAC, WAV, ALAC, MP3, AAC, OGG, OPUS"
            setPadding(0, 0, 0, dp(8))
        }

        val signalBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(BG, 10, BORDER)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        fun nodeRow(tag: String, tagColor: Int, initial: String): Pair<LinearLayout, TextView> {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val badge = txt(10f, tagColor, true).apply {
                text = tag
                setPadding(0, 0, dp(8), 0)
            }
            val valTv = txt(11f, TXT_PRI, true).apply {
                text = initial
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            row.addView(badge, LinearLayout.LayoutParams(dp(42), ViewGroup.LayoutParams.WRAP_CONTENT))
            row.addView(valTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            return Pair(row, valTv)
        }
        val (rSrc, tSrc) = nodeRow("SRC", BLUE, srcInfo)
        val (rUsb, tUsb) = nodeRow("USB", TXT_SEC, "DIRECT LIBUSB • IDLE")
        val (rDac, tDac) = nodeRow("DAC", GREEN, dacInfo)
        rUsb.setPadding(0, dp(3), 0, dp(3))
        tvSrcNode = tSrc
        tvUsbNode = tUsb
        tvDacNode = tDac
        signalBox.addView(rSrc)
        signalBox.addView(rUsb)
        signalBox.addView(rDac)

        tvMsg = txt(11f, TXT_MUTED).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(6), 0, 0)
        }

        sbPos = SeekBar(this).apply {
            max = 1000
            tint(this)
            setPadding(dp(4), dp(8), dp(4), dp(2))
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

        btnShuffle = btn("🔀") {
            shuffle = !shuffle
            sp.edit().putBoolean("shuffle", shuffle).apply()
            updateModeButtons()
            say(if (shuffle) "Acak (Shuffle) aktif" else "Acak (Shuffle) mati")
        }
        val bPrev = btn("⏮") { prevTrack() }
        val bRew = btn("-10") { seekRelative(-10_000_000L) }
        btnPlay = btn("▶", true) { togglePlay() }
        val bFwd = btn("+10") { seekRelative(10_000_000L) }
        val bNext = btn("⏭") { nextTrack() }
        btnRepeat = btn("🔁") {
            repeatMode = (repeatMode + 1) % 3
            sp.edit().putInt("repeat", repeatMode).apply()
            updateModeButtons()
            say(when (repeatMode) {
                1 -> "Ulangi Semua (Repeat All)"
                2 -> "Ulangi 1 Lagu (Repeat One)"
                else -> "Ulangi Mati"
            })
        }
        updateModeButtons()

        val ctrl = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        listOf(
            btnShuffle to 0.85f,
            bPrev to 0.95f,
            bRew to 0.9f,
            btnPlay to 1.35f,
            bFwd to 0.9f,
            bNext to 0.95f,
            btnRepeat to 0.85f
        ).forEach { (v, w) ->
            ctrl.addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w).apply {
                setMargins(dp(2), 0, dp(2), 0)
            })
        }

        playerCard.addView(topMeta)
        playerCard.addView(tvTitle)
        playerCard.addView(tvSubMeta)
        playerCard.addView(signalBox)
        playerCard.addView(tvMsg)
        playerCard.addView(sbPos)
        playerCard.addView(timeRow)
        playerCard.addView(ctrl)

        // 3. Hardware/DSP Volume & Source Picker Card
        val toolCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(CARD, 14, BORDER)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }

        tvVolMode = txt(10f, TXT_SEC, true).apply {
            text = "DSP"
            gravity = Gravity.CENTER
        }
        val bVolDown = btn("−") {
            sbVol.progress = (sbVol.progress - 2).coerceIn(0, 100)
            applyVol(sbVol.progress)
        }
        val bVolUp = btn("+") {
            sbVol.progress = (sbVol.progress + 2).coerceIn(0, 100)
            applyVol(sbVol.progress)
        }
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
        tvVol = txt(12f, TXT_PRI, true).apply { gravity = Gravity.END; typeface = Typeface.MONOSPACE }
        val volRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(tvVolMode, LinearLayout.LayoutParams(dp(30), ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(bVolDown, LinearLayout.LayoutParams(dp(32), dp(30)))
            addView(sbVol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(bVolUp, LinearLayout.LayoutParams(dp(32), dp(30)))
            addView(tvVol, LinearLayout.LayoutParams(dp(42), ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        applyVol(sbVol.progress)

        val pickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        val bFolder = btn("📁 Pilih Folder") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 2)
        }
        val bFile = btn("🎵 Pilih File") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "audio/*"
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }, 1)
        }
        val bStop = btn("■ Stop") { stopPlay(); say("Playback dihentikan") }

        pickRow.addView(bFolder, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f).apply {
            setMargins(0, 0, dp(4), 0)
        })
        pickRow.addView(bFile, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            setMargins(dp(2), 0, dp(4), 0)
        })
        pickRow.addView(bStop, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.7f))

        toolCard.addView(volRow)
        toolCard.addView(pickRow)

        // 4. Playlist Card with Search Filter
        val listCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(CARD, 14, BORDER)
            setPadding(dp(10), dp(8), dp(10), dp(4))
        }

        val listTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), dp(6))
        }
        tvListHdr = txt(11f, TXT_SEC, true).apply { text = "DAFTAR PUTAR (0)" }
        etSearch = EditText(this).apply {
            hint = "Cari lagu…"
            setHintTextColor(TXT_MUTED)
            setTextColor(TXT_PRI)
            textSize = 12f
            isSingleLine = true
            background = pill(BG, 8, BORDER)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    applyFilter(s?.toString() ?: "")
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        listTopRow.addView(tvListHdr, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        listTopRow.addView(etSearch, LinearLayout.LayoutParams(dp(150), ViewGroup.LayoutParams.WRAP_CONTENT))

        adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, names) {
            override fun getView(p: Int, v: View?, par: ViewGroup): View {
                val t = super.getView(p, v, par) as TextView
                val realIdx = filteredIdx.getOrNull(p) ?: -1
                val active = realIdx == cur
                t.setTextColor(if (active) ACC else TXT_PRI)
                t.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
                t.setBackgroundColor(if (active) ACC_DIM else Color.TRANSPARENT)
                t.textSize = 13f
                t.maxLines = 1
                t.ellipsize = TextUtils.TruncateAt.END
                t.setPadding(dp(8), dp(10), dp(8), dp(10))
                return t
            }
        }
        list = ListView(this).apply {
            adapter = this@MainActivity.adapter
            divider = ColorDrawable(BORDER)
            dividerHeight = 1
            setOnItemClickListener { _, _, p, _ ->
                val realIdx = filteredIdx.getOrNull(p) ?: return@setOnItemClickListener
                playIndex(realIdx)
            }
        }
        listCard.addView(listTopRow)
        listCard.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val gap = { LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) } }
        root.addView(dacBar)
        root.addView(playerCard, gap())
        root.addView(toolCard, gap())
        root.addView(listCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(8) })
        setContentView(root)

        sp.getString("tree", null)?.let { try { loadFolder(Uri.parse(it)) } catch (_: Exception) {} }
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
        unregisterReceiver(rx)
        stopPlay()
    }

    override fun onKeyDown(k: Int, e: KeyEvent?): Boolean {
        when (k) {
            KeyEvent.KEYCODE_VOLUME_UP -> {
                sbVol.progress = (sbVol.progress + 4).coerceIn(0, 100)
                applyVol(sbVol.progress)
                return true
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                sbVol.progress = (sbVol.progress - 4).coerceIn(0, 100)
                applyVol(sbVol.progress)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> {
                togglePlay()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                nextTrack()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                prevTrack()
                return true
            }
        }
        return super.onKeyDown(k, e)
    }

    @Deprecated("API lama agar tanpa dependency")
    override fun onActivityResult(req: Int, res: Int, d: Intent?) {
        super.onActivityResult(req, res, d)
        if (res != RESULT_OK || d == null) return
        if (req == 2) {
            val t = d.data ?: return
            contentResolver.takePersistableUriPermission(t, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            sp.edit().putString("tree", t.toString()).apply()
            loadFolder(t)
        } else if (req == 1) {
            val l = ArrayList<Track>()
            val cd = d.clipData
            if (cd != null) {
                for (i in 0 until cd.itemCount) {
                    val u = cd.getItemAt(i).uri
                    val meta = metaOf(u)
                    l.add(Track(meta.first, u, meta.second))
                }
            } else d.data?.let {
                val meta = metaOf(it)
                l.add(Track(meta.first, it, meta.second))
            }
            setTracks(l)
        }
    }

    // ---------- helpers ----------
    private fun updateModeButtons() {
        btnShuffle.setTextColor(if (shuffle) ACC else TXT_SEC)
        btnShuffle.background = pill(if (shuffle) ACC_DIM else CARD_HI, 10, if (shuffle) ACC else BORDER)
        btnRepeat.text = if (repeatMode == 2) "🔂" else "🔁"
        btnRepeat.setTextColor(if (repeatMode > 0) ACC else TXT_SEC)
        btnRepeat.background = pill(if (repeatMode > 0) ACC_DIM else CARD_HI, 10, if (repeatMode > 0) ACC else BORDER)
    }

    private fun refreshDacStatus() {
        val d = findDac()
        if (d == null) {
            tvDacDot.setTextColor(RED)
            tvDac.text = "USB DAC tidak terdeteksi — hubungkan OTG DAC"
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

    private fun fmtSize(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
        bytes >= 1024 -> "${bytes / 1024} KB"
        else -> "$bytes B"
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

    private fun metaOf(u: Uri): Pair<String, Long> {
        var name: String? = null
        var size = 0L
        try {
            contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst()) {
                    name = it.getString(0)
                    if (!it.isNull(1)) size = it.getLong(1)
                }
            }
        } catch (_: Exception) {}
        return Pair(name ?: u.lastPathSegment ?: "audio", size)
    }

    private fun scan(tree: Uri): List<Track> {
        val out = ArrayList<Track>()
        fun walk(docId: String) {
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
                    if (m == DocumentsContract.Document.MIME_TYPE_DIR) walk(id)
                    else if (m.startsWith("audio/") || EXT.containsMatchIn(n))
                        out.add(Track(n, DocumentsContract.buildDocumentUriUsingTree(tree, id), sz))
                }
            }
        }
        walk(DocumentsContract.getTreeDocumentId(tree))
        return out.sortedWith { a, b -> a.name.compareTo(b.name, true) }
    }

    private fun loadFolder(t: Uri) {
        say("Memindai folder audio…")
        Thread {
            try {
                val l = scan(t)
                runOnUiThread {
                    setTracks(l)
                    tvMsg.text = "${l.size} lagu siap diputar"
                }
            } catch (e: Exception) { say("Gagal baca folder: " + e.message) }
        }.start()
    }

    private fun applyFilter(q: String) {
        val query = q.trim().lowercase()
        filteredIdx.clear()
        names.clear()
        allTracks.forEachIndexed { i, t ->
            if (query.isEmpty() || t.name.lowercase().contains(query)) {
                filteredIdx.add(i)
                val ext = t.name.substringAfterLast('.', "").uppercase()
                val tag = if (ext.isNotEmpty()) "  [$ext]" else ""
                val prefix = if (i == cur) "▶ " else "${i + 1}. "
                names.add("$prefix${t.name.substringBeforeLast('.')}$tag")
            }
        }
        adapter.notifyDataSetChanged()
        tvListHdr.text = if (query.isEmpty()) "DAFTAR PUTAR (${allTracks.size})"
        else "HASIL (${filteredIdx.size}/${allTracks.size})"
    }

    private fun setTracks(l: List<Track>) {
        stopPlay()
        allTracks.clear()
        allTracks.addAll(l)
        cur = -1
        srcInfo = "Menunggu file audio"
        dacInfo = "Menunggu USB DAC"
        etSearch.setText("")
        applyFilter("")
        tvTrackIdx.text = if (l.isEmpty()) "PLAYLIST KOSONG" else "SIAP • ${l.size} LAGU"
        tvTitle.text = if (l.isEmpty()) "Tidak ada lagu" else allTracks[0].name.substringBeforeLast('.')
        tvSubMeta.text = if (l.isEmpty()) "Pilih folder musik Anda" else "Ketuk lagu di daftar untuk memutar"
    }

    private fun setCur(i: Int) {
        cur = i
        seekUs = -1
        posUs = 0
        sp.edit().putString("last_name", allTracks[i].name).apply()
        runOnUiThread {
            val t = allTracks[i]
            val ext = t.name.substringAfterLast('.', "").uppercase()
            val sz = if (t.size > 0) " · ${fmtSize(t.size)}" else ""
            tvTrackIdx.text = "TRACK ${i + 1} / ${allTracks.size}"
            tvTitle.text = t.name.substringBeforeLast('.')
            tvSubMeta.text = "Format: $ext$sz"
            sbPos.progress = 0
            tvElapsed.text = "0:00"
            applyFilter(etSearch.text?.toString() ?: "")
            val listPos = filteredIdx.indexOf(i)
            if (listPos >= 0) list.smoothScrollToPosition(listPos)
        }
    }

    // ---------- kontrol ----------
    private fun togglePlay() {
        if (playing) {
            paused = !paused
            say(if (paused) "Dijeda" else "Memutar langsung ke USB DAC")
        } else if (allTracks.isNotEmpty()) {
            startSession(if (cur >= 0) cur else 0)
        }
    }

    private fun playIndex(i: Int) {
        if (i !in allTracks.indices) return
        if (playing) { jump = i; paused = false } else startSession(i)
    }

    private fun nextIndex(current: Int): Int {
        if (allTracks.isEmpty()) return -1
        if (repeatMode == 2) return current
        if (shuffle && allTracks.size > 1) {
            var r: Int
            do { r = Random.nextInt(allTracks.size) } while (r == current)
            return r
        }
        val next = current + 1
        return when {
            next in allTracks.indices -> next
            repeatMode == 1 -> 0
            else -> -1
        }
    }

    private fun nextTrack() {
        val nxt = if (repeatMode == 2) (cur + 1) % allTracks.size else nextIndex(cur)
        if (nxt in allTracks.indices) playIndex(nxt)
    }

    private fun prevTrack() {
        if (posUs > 3_000_000 && playing) {
            seekUs = 0L
            return
        }
        val prv = if (cur - 1 >= 0) cur - 1 else if (repeatMode == 1) allTracks.lastIndex else 0
        if (prv in allTracks.indices) playIndex(prv)
    }

    private fun stopPlay() {
        playing = false
        paused = false
        hwVolActive = false
        Native.abort()
        worker?.join(3000)
        worker = null
    }

    private fun findDac(): UsbDevice? = um.deviceList.values.firstOrNull { x ->
        (0 until x.interfaceCount).any { x.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_AUDIO }
    }

    private fun startSession(i: Int) {
        val d = findDac()
        if (d == null) { say("USB DAC tidak terdeteksi"); return }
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
        updateNotification("UAC Player", "Menyiapkan USB DAC…")
        worker = Thread { session(d, i) }.also { it.start() }
    }

    private fun updateNotification(title: String, spec: String) {
        try {
            val si = Intent(this, KeepAlive::class.java).apply {
                putExtra("title", title)
                putExtra("spec", spec)
            }
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(si) else startService(si)
        } catch (_: Exception) {}
    }

    // ---------- sesi playback ----------
    private fun session(d: UsbDevice, first: Int) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        var conn: UsbDeviceConnection? = null
        try {
            wl = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "uac:play").apply { acquire(6 * 60 * 60 * 1000L) }
            conn = um.openDevice(d) ?: throw Exception("Gagal membuka koneksi USB DAC")
            for (i in 0 until d.interfaceCount) {
                val itf = d.getInterface(i)
                if (itf.interfaceClass == UsbConstants.USB_CLASS_AUDIO) conn.claimInterface(itf, true)
            }
            val o = Native.open(conn.fileDescriptor)
            if (!o.startsWith("OK")) throw Exception(o)
            hwVolActive = Native.hasHwVolume()

            var i = first
            var lastRate = 0
            while (playing && i in allTracks.indices) {
                setCur(i)
                try {
                    lastRate = decode(allTracks[i], lastRate)
                } catch (e: Exception) {
                    say(allTracks[i].name + ": " + (e.message ?: e.toString()))
                    Thread.sleep(800)
                }
                if (!playing) break
                if (jump >= 0) {
                    i = jump
                    jump = -1
                } else {
                    i = nextIndex(i)
                }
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
            hwVolActive = false
            dacInfo = "Idle (USB siap)"
            try { stopService(Intent(this, KeepAlive::class.java)) } catch (_: Exception) {}
        }
    }

    private fun codecLabel(mime: String, fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").uppercase()
        return when {
            mime.contains("flac") -> "FLAC"
            mime.contains("alac") -> "ALAC"
            mime.contains("mpeg") -> "MP3"
            mime.contains("mp4a") -> "AAC"
            mime.contains("opus") -> "OPUS"
            mime.contains("vorbis") -> "OGG"
            mime.contains("raw") -> if (ext.isNotEmpty()) ext else "WAV"
            ext.isNotEmpty() -> ext
            else -> "AUDIO"
        }
    }

    private fun configureHiResDecoder(mime: String, baseFormat: MediaFormat): MediaCodec {
        val candidates = if (Build.VERSION.SDK_INT >= 31) {
            listOf(AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_16BIT)
        } else {
            listOf(AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_16BIT)
        }
        val ordered = ArrayList<Int>()
        if (baseFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            ordered.add(baseFormat.getInteger(MediaFormat.KEY_PCM_ENCODING))
        }
        for (c in candidates) if (!ordered.contains(c)) ordered.add(c)

        for (enc in ordered) {
            val codec = MediaCodec.createDecoderByType(mime)
            try {
                val fmtCopy = MediaFormat(baseFormat)
                fmtCopy.setInteger(MediaFormat.KEY_PCM_ENCODING, enc)
                codec.configure(fmtCopy, null, null, 0)
                codec.start()
                return codec
            } catch (_: Exception) {
                try { codec.release() } catch (_: Exception) {}
            }
        }
        val fallback = MediaCodec.createDecoderByType(mime)
        fallback.configure(baseFormat, null, null, 0)
        fallback.start()
        return fallback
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
            val metaBitsPerSample = if (f.containsKey("bits-per-sample")) f.getInteger("bits-per-sample") else 0
            val cName = codecLabel(mime, track.name)

            val codec = configureHiResDecoder(mime, f)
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
                        pcmEnc = if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            of.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        } else AudioFormat.ENCODING_PCM_16BIT

                        val decodedBits = when {
                            metaBitsPerSample > 0 -> metaBitsPerSample
                            pcmEnc == AudioFormat.ENCODING_PCM_24BIT_PACKED -> 24
                            pcmEnc == AudioFormat.ENCODING_PCM_32BIT || pcmEnc == AudioFormat.ENCODING_PCM_FLOAT -> 24
                            else -> 16
                        }

                        if (lastRate != 0 && rate != lastRate) Native.drain()
                        val r = Native.start(rate, ch, decodedBits)
                        if (!r.startsWith("OK")) throw Exception(r)

                        // Parse "OK|rate|outBits|slotBits|kbps|bp|hwVol"
                        val parts = r.split("|")
                        val outBits = parts.getOrNull(2)?.toIntOrNull() ?: 16
                        val slotBits = parts.getOrNull(3)?.toIntOrNull() ?: outBits
                        val outKbps = parts.getOrNull(4)?.toLongOrNull() ?: ((rate.toLong() * 2 * outBits) / 1000L)
                        nativeBp = parts.getOrNull(5) == "1"
                        hwVolActive = parts.getOrNull(6) == "1"

                        val rateStr = fmtRate(rate)
                        val srcKbpsStr = if (srcKbps > 0) " · $srcKbps kbps" else ""
                        srcInfo = "$cName · $decodedBits-bit · $rateStr · ${ch}ch$srcKbpsStr"

                        val slotNote = if (slotBits != outBits) " ($slotBits-bit slot)" else ""
                        val volNote = if (hwVolActive) " · HW Vol" else ""
                        dacInfo = "$outBits-bit$slotNote · $rateStr · $outKbps kbps$volNote"

                        updateNotification(track.name.substringBeforeLast('.'), "$outBits-bit / $rateStr → USB DAC")
                        rateOut = rate
                        started = true
                        say(if (hwVolActive) "USB DAC aktif (Hardware Volume)" else "USB DAC aktif (Software Volume)")
                    }
                    val bb = codec.getOutputBuffer(oi)!!
                    if (bi.size > 0) {
                        if (bb.isDirect) {
                            Native.writeDirect(bb, bi.offset, bi.size, pcmEnc)
                        } else {
                            bb.position(bi.offset)
                            bb.limit(bi.offset + bi.size)
                            val arr = ByteArray(bi.size)
                            bb.get(arr)
                            Native.writeBytes(arr, arr.size, pcmEnc)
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
