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
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.SeekBar
import android.widget.TextView
import java.nio.ByteOrder

object Native {
    init { System.loadLibrary("uac") }
    external fun open(fd: Int): String
    external fun start(rate: Int, ch: Int): String
    external fun write(b: ShortArray, n: Int)
    external fun setVolume(v: Float)
    external fun flush()
    external fun drain()
    external fun abort()
    external fun stop()
    external fun close()
}

class Track(val name: String, val uri: Uri, val size: Long = 0L)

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
    private val EXT = Regex("\\.(mp3|flac|wav|ogg|opus|m4a|aac|wma|aiff?)$", RegexOption.IGNORE_CASE)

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
    private lateinit var tvVol: TextView
    private lateinit var tvListHdr: TextView
    private lateinit var sbPos: SeekBar
    private lateinit var sbVol: SeekBar
    private lateinit var btnPlay: Button
    private lateinit var list: ListView
    private lateinit var adapter: ArrayAdapter<String>

    private val tracks = ArrayList<Track>()
    private val names = ArrayList<String>()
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
            val bp = sbVol.progress == 100
            tvBpBadge.text = if (bp) "BIT-PERFECT" else "DSP VOL ${sbVol.progress}%"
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
        textSize = if (hl) 17f else 14f
        if (hl) setTypeface(null, Typeface.BOLD)
        setTextColor(if (hl) Color.BLACK else TXT_PRI)
        background = pill(if (hl) ACC else CARD_HI, 12, if (hl) 0 else BORDER)
        setPadding(dp(8), dp(10), dp(8), dp(10))
        minHeight = 0
        minimumHeight = 0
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
            setPadding(dp(14), dp(32), dp(14), dp(8))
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

        tvTitle = txt(19f, TXT_PRI, true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            text = "Pilih Folder atau File Audio"
            setPadding(0, dp(4), 0, dp(6))
        }

        // Box Jalur Sinyal (Source Bitrate & DAC Output Bit/Bitrate)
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

        btnPlay = btn("▶", true) { togglePlay() }
        val ctrl = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        val bPrev = btn("⏮") { jumpTo(if (posUs > 3_000_000) cur else cur - 1) }
        val bRew = btn("-10s") { seekRelative(-10_000_000L) }
        val bFwd = btn("+10s") { seekRelative(10_000_000L) }
        val bNext = btn("⏭") { jumpTo(cur + 1) }
        val bStop = btn("■") { stopPlay(); say("Berhenti") }

        listOf(
            bPrev to 1f,
            bRew to 1f,
            btnPlay to 1.4f,
            bFwd to 1f,
            bNext to 1f,
            bStop to 0.9f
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

        // 3. Volume & Source Picker Row
        val toolCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(CARD, 14, BORDER)
            setPadding(dp(12), dp(8), dp(12), dp(8))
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
        tvVol = txt(12f, TXT_PRI, true).apply { gravity = Gravity.END }
        val volRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(txt(12f, TXT_SEC, true).apply { text = "🔊 Vol" })
            addView(sbVol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(tvVol, LinearLayout.LayoutParams(dp(44), ViewGroup.LayoutParams.WRAP_CONTENT))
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
        pickRow.addView(bFolder, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            setMargins(0, 0, dp(4), 0)
        })
        pickRow.addView(bFile, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            setMargins(dp(4), 0, 0, 0)
        })

        toolCard.addView(volRow)
        toolCard.addView(pickRow)

        // 4. Playlist Card
        val listCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(CARD, 14, BORDER)
            setPadding(dp(10), dp(8), dp(10), dp(4))
        }
        tvListHdr = txt(11f, TXT_SEC, true).apply {
            text = "DAFTAR PUTAR (0)"
            setPadding(dp(4), 0, dp(4), dp(6))
        }
        adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, names) {
            override fun getView(p: Int, v: View?, par: ViewGroup): View {
                val t = super.getView(p, v, par) as TextView
                val active = p == cur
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
            setOnItemClickListener { _, _, p, _ -> playIndex(p) }
        }
        listCard.addView(tvListHdr)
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
        if (k == KeyEvent.KEYCODE_VOLUME_UP || k == KeyEvent.KEYCODE_VOLUME_DOWN) {
            sbVol.progress = (sbVol.progress + if (k == KeyEvent.KEYCODE_VOLUME_UP) 5 else -5).coerceIn(0, 100)
            return true
        }
        return super.onKeyDown(k, e)
    }

    @Deprecated("pakai API lama agar tanpa dependency")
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
        val v = p / 100f
        Native.setVolume(v * v)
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
        say("Memindai folder…")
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

    private fun setTracks(l: List<Track>) {
        stopPlay()
        tracks.clear()
        tracks.addAll(l)
        names.clear()
        l.forEachIndexed { i, t ->
            val ext = t.name.substringAfterLast('.', "").uppercase()
            val tag = if (ext.isNotEmpty()) "  [$ext]" else ""
            names.add("${i + 1}. ${t.name.substringBeforeLast('.')}$tag")
        }
        cur = -1
        srcSpec = "Pilih lagu untuk mulai memutar"
        dacOutSpec = "Output DAC: Menunggu playback"
        adapter.notifyDataSetChanged()
        tvListHdr.text = "DAFTAR PUTAR (${l.size})"
        tvTrackIdx.text = if (l.isEmpty()) "PLAYLIST KOSONG" else "SIAP • ${l.size} LAGU"
        tvTitle.text = if (l.isEmpty()) "Tidak ada lagu" else tracks[0].name.substringBeforeLast('.')
    }

    private fun setCur(i: Int) {
        cur = i
        seekUs = -1
        posUs = 0
        runOnUiThread {
            tvTrackIdx.text = "TRACK ${i + 1} / ${tracks.size}"
            tvTitle.text = tracks[i].name.substringBeforeLast('.')
            sbPos.progress = 0
            tvElapsed.text = "0:00"
            adapter.notifyDataSetChanged()
            list.smoothScrollToPosition(i)
        }
    }

    // ---------- kontrol ----------
    private fun togglePlay() {
        if (playing) paused = !paused
        else if (tracks.isNotEmpty()) startSession(if (cur >= 0) cur else 0)
    }

    private fun playIndex(i: Int) {
        if (i !in tracks.indices) return
        if (playing) { jump = i; paused = false } else startSession(i)
    }

    private fun jumpTo(i: Int) {
        if (i !in tracks.indices) return
        playIndex(i)
    }

    private fun stopPlay() {
        playing = false
        paused = false
        dacActive = false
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
                if (jump >= 0) { i = jump; jump = -1 } else i++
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
            dacOutSpec = "Output DAC: Idle"
            try { stopService(Intent(this, KeepAlive::class.java)) } catch (_: Exception) {}
        }
    }

    private fun codecLabel(mime: String, fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").uppercase()
        return when {
            mime.contains("flac") -> "FLAC"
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

            // Hitung bitrate sumber (dari metadata atau ukuran file / durasi)
            val metaBitrate = if (f.containsKey(MediaFormat.KEY_BIT_RATE)) f.getInteger(MediaFormat.KEY_BIT_RATE) else 0
            val srcKbps = when {
                metaBitrate > 0 -> (metaBitrate + 500) / 1000
                track.size > 0 && durUs > 0 -> ((track.size * 8.0 * 1_000_000.0) / durUs / 1000.0).toInt()
                else -> 0
            }
            val cName = codecLabel(mime, track.name)

            val codec = MediaCodec.createDecoderByType(mime)
            c = codec
            codec.configure(f, null, null, 0)
            codec.start()
            val bi = MediaCodec.BufferInfo()
            var inDone = false
            var started = false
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
                        if (lastRate != 0 && rate != lastRate) Native.drain()
                        val r = Native.start(rate, ch)
                        if (!r.startsWith("OK")) throw Exception(r)

                        // Parse "OK|rate|outBits|slotBits|kbps"
                        val parts = r.split("|")
                        val outBits = parts.getOrNull(2)?.toIntOrNull() ?: 16
                        val slotBits = parts.getOrNull(3)?.toIntOrNull() ?: outBits
                        val outKbps = parts.getOrNull(4)?.toLongOrNull() ?: ((rate.toLong() * 2 * outBits) / 1000L)

                        val rateStr = fmtRate(rate)
                        val srcKbpsStr = if (srcKbps > 0) " · $srcKbps kbps" else ""
                        srcSpec = "Sumber: $cName · $rateStr · ${ch}ch$srcKbpsStr"

                        val slotNote = if (slotBits != outBits) " ($slotBits-bit slot)" else ""
                        dacOutSpec = "DAC Out: $outBits-bit$slotNote · $rateStr · $outKbps kbps"
                        dacActive = true

                        rateOut = rate
                        started = true
                        say("Memutar langsung ke USB DAC")
                    }
                    val bb = codec.getOutputBuffer(oi)!!
                    bb.position(bi.offset)
                    bb.limit(bi.offset + bi.size)
                    val sb = bb.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    val a = ShortArray(sb.remaining())
                    sb.get(a)
                    if (a.isNotEmpty()) Native.write(a, a.size)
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
