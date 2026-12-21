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
    external fun writeDirect(buf: ByteBuffer, off: Int, len: Int, enc: Int)
    external fun writeBytes(arr: ByteArray, len: Int, enc: Int)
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

class MainActivity : Activity() {
    private val ACT = "com.kngen.uac.USB"
    private val BG = 0xFF0E0F12.toInt()
    private val CARD = 0xFF17191E.toInt()
    private val CARD_HI = 0xFF21242C.toInt()
    private val BORDER = 0xFF2A2D37.toInt()
    private val ACC = 0xFFF5A623.toInt()
    private val ACC_DIM = 0x33F5A623
    private val GREEN = 0xFF34D399.toInt()
    private val RED = 0xFFF87171.toInt()
    private val TXT_PRI = 0xFFF3F4F6.toInt()
    private val TXT_SEC = 0xFF9CA3AF.toInt()
    private val TXT_MUTED = 0xFF6B7280.toInt()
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
    private lateinit var sbPos: SeekBar
    private lateinit var sbVol: SeekBar
    private lateinit var btnPlay: Button
    private lateinit var btnShuffle: Button
    private lateinit var btnRepeat: Button
    private lateinit var list: ListView
    private lateinit var adapter: ArrayAdapter<String>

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
    @Volatile private var srcSpec = "Siap memutar"
    @Volatile private var dacOutSpec = "Output DAC: Menunggu playback"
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

            val isHw = dacActive && hwVol
            tvVolMode.text = if (isHw) "HW" else "DSP"
            tvVolMode.setTextColor(if (isHw) GREEN else TXT_SEC)

            val bp = ((sbVol.progress == 100) || isHw) && nativeBp
            tvBpBadge.text = when {
                bp && isHw && sbVol.progress < 100 -> "BIT-PERFECT (HW)"
                bp -> "BIT-PERFECT"
                else -> "DSP VOL ${sbVol.progress}%"
            }
            tvBpBadge.setTextColor(if (bp) ACC else TXT_SEC)
            tvBpBadge.background = pill(if (bp) ACC_DIM else CARD_HI, 8, if (bp) ACC else BORDER)
            btnPlay.text = if (playing && !paused) "❚❚" else "▶"
            ui.postDelayed(this, 300)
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
        um = getSystemService(USB_SERVICE) as UsbManager
        sp = getSharedPreferences("uac", MODE_PRIVATE)
        shuffle = sp.getBoolean("shuffle", false)
        repeatMode = sp.getInt("repeat", 0)

        // Migrasi penyimpanan single-folder lama ke multi-folder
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
            setBackgroundColor(BG)
            setPadding(dp(12), dp(28), dp(12), dp(8))
        }

        // 1. Header Status DAC + Quick Bit-Perfect Button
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
            text = "100% BP"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(ACC)
            background = pill(ACC_DIM, 8, ACC)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener {
                sbVol.progress = 100
                applyVol(100)
                say("Volume 100% (Bit-Perfect)")
            }
        }
        dacBar.addView(tvDacDot)
        dacBar.addView(tvDac, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        dacBar.addView(btn100)

        // 2. Now Playing & Audio Signal Path Card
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
            text = "BIT-PERFECT"
            background = pill(ACC_DIM, 8, ACC)
            setPadding(dp(7), dp(2), dp(7), dp(2))
        }
        topMeta.addView(tvTrackIdx, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        topMeta.addView(tvBpBadge)

        tvTitle = txt(18f, TXT_PRI, true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            text = "Tambah Folder Musik"
            setPadding(0, dp(4), 0, dp(6))
        }

        val signalBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(BG, 10, BORDER)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        tvSrcSpec = txt(11f, TXT_SEC).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            text = srcSpec
        }
        tvDacSpec = txt(12f, GREEN, true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            text = dacOutSpec
            setPadding(0, dp(2), 0, 0)
        }
        signalBox.addView(tvSrcSpec)
        signalBox.addView(tvDacSpec)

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
        tvElapsed = txt(11f, TXT_SEC).apply { text = "0:00" }
        tvTotal = txt(11f, TXT_SEC).apply { text = "0:00"; gravity = Gravity.END }
        timeRow.addView(tvElapsed, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        timeRow.addView(tvTotal, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        btnShuffle = btn("🔀") {
            shuffle = !shuffle
            sp.edit().putBoolean("shuffle", shuffle).apply()
            updateModeBtns()
            say(if (shuffle) "Shuffle aktif" else "Shuffle mati")
        }
        btnRepeat = btn("🔁") {
            repeatMode = (repeatMode + 1) % 3
            sp.edit().putInt("repeat", repeatMode).apply()
            updateModeBtns()
            say(when (repeatMode) { 1 -> "Repeat Semua"; 2 -> "Repeat 1 Lagu"; else -> "Repeat Mati" })
        }
        updateModeBtns()

        btnPlay = btn("▶", true) { togglePlay() }
        val ctrl = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        val bPrev = btn("⏮") { prevTrack() }
        val bRew = btn("-10") { seekRelative(-10_000_000L) }
        val bFwd = btn("+10") { seekRelative(10_000_000L) }
        val bNext = btn("⏭") { nextTrack() }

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
        playerCard.addView(signalBox)
        playerCard.addView(tvMsg)
        playerCard.addView(sbPos)
        playerCard.addView(timeRow)
        playerCard.addView(ctrl)

        // 3. Volume & Library Controls Card
        val toolCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(CARD, 14, BORDER)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }

        tvVolMode = txt(11f, TXT_SEC, true).apply { text = "DSP" }
        tvVol = txt(12f, TXT_PRI, true).apply { gravity = Gravity.END }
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
            addView(bVolDec, LinearLayout.LayoutParams(dp(32), dp(30)))
            addView(sbVol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(bVolInc, LinearLayout.LayoutParams(dp(32), dp(30)))
            addView(tvVol, LinearLayout.LayoutParams(dp(42), ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        applyVol(sbVol.progress)

        val pickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        val bAddFolder = btn("+ Folder") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 2)
        }
        val bScan = btn("🔄 Scan") { scanAllFolders(keepPlayback = true) }
        val bClear = btn("🗑 Hapus") {
            stopPlay()
            sp.edit().remove("trees").remove("last_uri").apply()
            applyLibrary(emptyList(), keepPlayback = false)
            say("Daftar folder dikosongkan")
        }
        val bStop = btn("■ Stop") { stopPlay(); say("Berhenti") }

        listOf(
            bAddFolder to 1.15f,
            bScan to 0.95f,
            bClear to 0.9f,
            bStop to 0.85f
        ).forEach { (v, w) ->
            pickRow.addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w).apply {
                setMargins(dp(2), 0, dp(2), 0)
            })
        }

        toolCard.addView(volRow)
        toolCard.addView(pickRow)

        // 4. Grouped Playlist Card + Search
        val listCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(CARD, 14, BORDER)
            setPadding(dp(10), dp(8), dp(10), dp(4))
        }
        val listHdrRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), dp(6))
        }
        tvListHdr = txt(11f, TXT_SEC, true).apply { text = "DAFTAR PUTAR (0)" }
        etSearch = EditText(this).apply {
            hint = "Cari lagu / folder…"
            setHintTextColor(TXT_MUTED)
            setTextColor(TXT_PRI)
            textSize = 12f
            isSingleLine = true
            background = pill(BG, 8, BORDER)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) { rebuildRows() }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        listHdrRow.addView(tvListHdr, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        listHdrRow.addView(etSearch, LinearLayout.LayoutParams(dp(150), ViewGroup.LayoutParams.WRAP_CONTENT))

        adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, labels) {
            override fun getView(p: Int, v: View?, par: ViewGroup): View {
                val t = super.getView(p, v, par) as TextView
                val row = rows.getOrNull(p)
                t.maxLines = 1
                t.ellipsize = TextUtils.TruncateAt.END
                if (row is ListRow.Header) {
                    t.setTextColor(GREEN)
                    t.setTypeface(null, Typeface.BOLD)
                    t.setBackgroundColor(BG)
                    t.textSize = 12f
                    t.setPadding(dp(8), dp(7), dp(8), dp(7))
                } else if (row is ListRow.Item) {
                    val active = row.trackIdx == cur
                    t.setTextColor(if (active) ACC else TXT_PRI)
                    t.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
                    t.setBackgroundColor(if (active) ACC_DIM else Color.TRANSPARENT)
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

        val gap = { LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) } }
        root.addView(dacBar)
        root.addView(playerCard, gap())
        root.addView(toolCard, gap())
        root.addView(listCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(8) })
        setContentView(root)

        scanAllFolders(keepPlayback = false)
    }

    @Deprecated("Back ke background agar audio & playlist tidak hilang")
    override fun onBackPressed() {
        if (playing) {
            moveTaskToBack(true)
        } else {
            super.onBackPressed()
        }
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
            srcSpec = "Siap memutar"
            dacOutSpec = "Output DAC: Menunggu playback"
            if (cur in tracks.indices) {
                tvTrackIdx.text = "TRACK ${cur + 1} / ${tracks.size}"
                tvTitle.text = tracks[cur].name.substringBeforeLast('.')
            } else {
                tvTrackIdx.text = "PLAYLIST KOSONG"
                tvTitle.text = "Tambah Folder Musik"
            }
        }
        rebuildRows()
    }

    private fun rebuildRows() {
        val q = etSearch.text?.toString()?.trim()?.lowercase().orEmpty()
        rows.clear()
        labels.clear()

        // Kelompokkan indeks lagu berdasarkan nama folder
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
            labels.add("$arrow 📁 $folder (${idxs.size})")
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
            "DAFTAR PUTAR (${tracks.size} LAGU • ${grouped.size} FOLDER)"
        } else {
            "HASIL ($visibleTracks/${tracks.size})"
        }
    }

    private fun setCur(i: Int) {
        cur = i
        seekUs = -1
        posUs = 0
        sp.edit().putString("last_uri", tracks[i].uri.toString()).apply()
        runOnUiThread {
            tvTrackIdx.text = "TRACK ${i + 1} / ${tracks.size} • ${tracks[i].folder}"
            tvTitle.text = tracks[i].name.substringBeforeLast('.')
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
            dacOutSpec = "Output DAC: Idle"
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
                        srcSpec = "Sumber: $cName · ${srcBits}-bit · $rateStr · ${ch}ch$srcKbpsStr"

                        val slotNote = if (slotBits != outBits) " ($slotBits-bit slot)" else ""
                        val volNote = if (hwVol) " · HW Vol" else ""
                        dacOutSpec = "DAC Out: $outBits-bit$slotNote · $rateStr · $outKbps kbps$volNote"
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
