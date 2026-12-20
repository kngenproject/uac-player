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

class Track(val name: String, val uri: Uri)

class MainActivity : Activity() {
    private val ACT = "com.kngen.uac.USB"
    private val ACC = 0xFFE8A838.toInt()
    private val BG = 0xFF121212.toInt()
    private val EXT = Regex("\\.(mp3|flac|wav|ogg|opus|m4a|aac|wma|aiff?)$", RegexOption.IGNORE_CASE)

    private lateinit var um: UsbManager
    private lateinit var sp: SharedPreferences
    private lateinit var tvDac: TextView
    private lateinit var tvTitle: TextView
    private lateinit var tvInfo: TextView
    private lateinit var tvMsg: TextView
    private lateinit var tvTime: TextView
    private lateinit var tvVol: TextView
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
    @Volatile private var info = ""
    private var dragging = false
    private var pendingIdx = -1
    private var worker: Thread? = null
    private var wl: PowerManager.WakeLock? = null
    private val ui = Handler(Looper.getMainLooper())

    private val rx = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                if (pendingIdx >= 0) startSession(pendingIdx)
            } else say("Izin USB ditolak")
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (playing && !dragging && durUs > 0) sbPos.progress = (posUs * 1000 / durUs).toInt().coerceIn(0, 1000)
            if (playing && !dragging) tvTime.text = fmt(posUs) + " / " + fmt(durUs)
            tvInfo.text = info + if (info.isNotEmpty() && sbVol.progress == 100) " · bit-perfect" else ""
            btnPlay.text = if (playing && !paused) "❚❚" else "▶"
            ui.postDelayed(this, 400)
        }
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    private fun txt(size: Float, color: Int) = TextView(this).apply { textSize = size; setTextColor(color) }

    private fun btn(l: String, hl: Boolean = false, f: () -> Unit) = Button(this).apply {
        text = l
        isAllCaps = false
        setTextColor(if (hl) Color.BLACK else Color.WHITE)
        setBackgroundColor(if (hl) ACC else 0xFF1F1F1F.toInt())
        setOnClickListener { f() }
    }

    private fun row(vararg v: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        v.forEach {
            addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dp(3), dp(3), dp(3), dp(3))
            })
        }
    }

    private fun tint(s: SeekBar) {
        s.progressTintList = ColorStateList.valueOf(ACC)
        s.thumbTintList = ColorStateList.valueOf(ACC)
    }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        um = getSystemService(USB_SERVICE) as UsbManager
        sp = getSharedPreferences("uac", MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(rx, IntentFilter(ACT), Context.RECEIVER_NOT_EXPORTED)
            requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 3)
        } else registerReceiver(rx, IntentFilter(ACT))

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
            setPadding(dp(16), dp(36), dp(16), dp(8))
        }
        tvDac = txt(12f, 0xFF999999.toInt())
        tvTitle = txt(20f, Color.WHITE).apply {
            setTypeface(null, Typeface.BOLD); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            text = "Tidak ada lagu"
        }
        tvInfo = txt(12f, ACC)
        tvMsg = txt(12f, 0xFF777777.toInt())
        tvTime = txt(12f, 0xFFBBBBBB.toInt()).apply { text = "0:00 / 0:00"; gravity = android.view.Gravity.END }

        sbPos = SeekBar(this).apply {
            max = 1000; tint(this)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, u: Boolean) {
                    if (u && durUs > 0) tvTime.text = fmt(p * durUs / 1000) + " / " + fmt(durUs)
                }
                override fun onStartTrackingTouch(sb: SeekBar) { dragging = true }
                override fun onStopTrackingTouch(sb: SeekBar) {
                    if (playing && durUs > 0) seekUs = sb.progress * durUs / 1000
                    dragging = false
                }
            })
        }
        btnPlay = btn("▶", true) { togglePlay() }
        val ctrl = row(
            btn("⏮") { jumpTo(if (posUs > 3_000_000) cur else cur - 1) },
            btnPlay,
            btn("⏭") { jumpTo(cur + 1) },
            btn("■") { stopPlay(); say("Berhenti") }
        )
        sbVol = SeekBar(this).apply {
            max = 100; tint(this)
            progress = sp.getInt("vol", 100)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, u: Boolean) { applyVol(p) }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
        }
        tvVol = txt(12f, Color.WHITE).apply { gravity = android.view.Gravity.END }
        val volRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(txt(12f, 0xFF999999.toInt()).apply { text = "Vol" })
            addView(sbVol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(tvVol, LinearLayout.LayoutParams(dp(44), ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        applyVol(sbVol.progress)

        val pick = row(
            btn("📁 Folder") { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 2) },
            btn("🎵 File") {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "audio/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }, 1)
            }
        )

        adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, names) {
            override fun getView(p: Int, v: View?, par: ViewGroup): View {
                val t = super.getView(p, v, par) as TextView
                t.setTextColor(if (p == cur) ACC else Color.WHITE)
                t.textSize = 14f
                t.maxLines = 1
                t.ellipsize = TextUtils.TruncateAt.END
                return t
            }
        }
        list = ListView(this).apply {
            adapter = this@MainActivity.adapter
            divider = ColorDrawable(0xFF262626.toInt())
            dividerHeight = 1
            setOnItemClickListener { _, _, p, _ -> playIndex(p) }
        }

        root.addView(tvDac)
        root.addView(tvTitle)
        root.addView(tvInfo)
        root.addView(tvMsg)
        root.addView(sbPos)
        root.addView(tvTime)
        root.addView(ctrl)
        root.addView(volRow)
        root.addView(pick)
        root.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        sp.getString("tree", null)?.let { try { loadFolder(Uri.parse(it)) } catch (_: Exception) {} }
    }

    override fun onResume() {
        super.onResume()
        val d = findDac()
        tvDac.text = if (d == null) "DAC tidak terdeteksi" else "DAC: " + (d.productName ?: d.deviceName)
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
                for (i in 0 until cd.itemCount) { val u = cd.getItemAt(i).uri; l.add(Track(nameOf(u), u)) }
            } else d.data?.let { l.add(Track(nameOf(it), it)) }
            setTracks(l)
        }
    }

    // ---------- helpers ----------
    private fun say(m: String) = runOnUiThread { tvMsg.text = m }

    private fun fmt(us: Long): String {
        val s = us / 1_000_000
        return "%d:%02d".format(s / 60, s % 60)
    }

    private fun applyVol(p: Int) {
        val v = p / 100f
        Native.setVolume(v * v)
        tvVol.text = "$p%"
        sp.edit().putInt("vol", p).apply()
    }

    private fun nameOf(u: Uri): String {
        val n = try {
            contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        } catch (_: Exception) { null }
        return n ?: u.lastPathSegment ?: "audio"
    }

    private fun scan(tree: Uri): List<Track> {
        val out = ArrayList<Track>()
        fun walk(docId: String) {
            val ch = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            contentResolver.query(ch, arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    val n = c.getString(1) ?: ""
                    val m = c.getString(2) ?: ""
                    if (m == DocumentsContract.Document.MIME_TYPE_DIR) walk(id)
                    else if (m.startsWith("audio/") || EXT.containsMatchIn(n))
                        out.add(Track(n, DocumentsContract.buildDocumentUriUsingTree(tree, id)))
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
                runOnUiThread { setTracks(l); tvMsg.text = "${l.size} lagu dimuat" }
            } catch (e: Exception) { say("Gagal baca folder: " + e.message) }
        }.start()
    }

    private fun setTracks(l: List<Track>) {
        stopPlay()
        tracks.clear(); tracks.addAll(l)
        names.clear()
        l.forEachIndexed { i, t -> names.add("${i + 1}. ${t.name.substringBeforeLast('.')}") }
        cur = -1
        info = ""
        adapter.notifyDataSetChanged()
        tvTitle.text = if (l.isEmpty()) "Tidak ada lagu" else "${l.size} lagu"
    }

    private fun setCur(i: Int) {
        cur = i; seekUs = -1; posUs = 0
        runOnUiThread {
            tvTitle.text = tracks[i].name.substringBeforeLast('.')
            sbPos.progress = 0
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
        playing = true; paused = false; jump = -1; seekUs = -1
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
                    lastRate = decode(tracks[i].uri, lastRate)
                } catch (e: Exception) {
                    say(tracks[i].name + ": " + (e.message ?: e.toString()))
                    Thread.sleep(800)
                }
                if (jump >= 0) { i = jump; jump = -1 } else i++
            }
            if (playing) Native.drain()
            say("Selesai")
        } catch (e: Exception) {
            say(e.message ?: e.toString())
        } finally {
            Native.stop()
            Native.close()
            conn?.close()
            try { wl?.release() } catch (_: Exception) {}
            playing = false
            paused = false
            info = ""
            try { stopService(Intent(this, KeepAlive::class.java)) } catch (_: Exception) {}
        }
    }

    private fun decode(u: Uri, lastRate: Int): Int {
        var rateOut = lastRate
        val ex = MediaExtractor()
        var c: MediaCodec? = null
        try {
            ex.setDataSource(this, u, null)
            val ti = (0 until ex.trackCount).firstOrNull {
                ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw Exception("Bukan file audio")
            ex.selectTrack(ti)
            val f = ex.getTrackFormat(ti)
            durUs = if (f.containsKey(MediaFormat.KEY_DURATION)) f.getLong(MediaFormat.KEY_DURATION) else 0L
            val codec = MediaCodec.createDecoderByType(f.getString(MediaFormat.KEY_MIME)!!)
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
                        info = r.removePrefix("OK ")
                        rateOut = rate
                        started = true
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
