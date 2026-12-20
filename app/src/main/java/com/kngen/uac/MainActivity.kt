package com.kngen.uac

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import android.os.Process
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.nio.ByteOrder

object Native {
    init { System.loadLibrary("uac") }
    external fun open(fd: Int): String
    external fun start(rate: Int, ch: Int): String
    external fun write(b: ShortArray, n: Int)
    external fun drain()
    external fun abort()
    external fun stop()
    external fun close()
}

class MainActivity : Activity() {
    private val ACT = "com.kngen.uac.USB"
    private lateinit var um: UsbManager
    private lateinit var tv: TextView
    @Volatile private var playing = false
    private var uri: Uri? = null
    private var worker: Thread? = null

    private val rx = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) uri?.let { run(it) }
            else say("Izin USB ditolak")
        }
    }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        um = getSystemService(USB_SERVICE) as UsbManager
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(rx, IntentFilter(ACT), Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(rx, IntentFilter(ACT))
        val l = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 120, 48, 48) }
        tv = TextView(this).apply { textSize = 16f; text = "Colok DAC, lalu pilih file" }
        val pick = Button(this).apply {
            text = "Pilih & Putar"
            setOnClickListener {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE); type = "audio/*"
                }, 1)
            }
        }
        val stop = Button(this).apply { text = "Stop"; setOnClickListener { stopPlay(); say("Berhenti") } }
        l.addView(pick); l.addView(stop); l.addView(tv)
        setContentView(l)
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(rx)
        stopPlay()
    }

    @Deprecated("pakai API lama agar tanpa dependency")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        val u = data?.data ?: return
        if (res != RESULT_OK) return
        uri = u
        stopPlay()
        run(u)
    }

    private fun say(m: String) = runOnUiThread { tv.text = m }

    private fun stopPlay() {
        playing = false
        Native.abort()
        worker?.join(3000)
        worker = null
    }

    private fun run(u: Uri) {
        val d = um.deviceList.values.firstOrNull { x ->
            (0 until x.interfaceCount).any { x.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_AUDIO }
        }
        if (d == null) { say("DAC tidak terdeteksi"); return }
        if (!um.hasPermission(d)) {
            var fl = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= 31) fl = fl or PendingIntent.FLAG_MUTABLE
            um.requestPermission(d, PendingIntent.getBroadcast(this, 0, Intent(ACT).setPackage(packageName), fl))
            return
        }
        playing = true
        worker = Thread { play(d, u) }.also { it.start() }
    }

    private fun play(d: UsbDevice, u: Uri) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        var conn: UsbDeviceConnection? = null
        var ex: MediaExtractor? = null
        var c: MediaCodec? = null
        try {
            conn = um.openDevice(d) ?: throw Exception("openDevice gagal")
            for (i in 0 until d.interfaceCount) {
                val itf = d.getInterface(i)
                if (itf.interfaceClass == UsbConstants.USB_CLASS_AUDIO) conn.claimInterface(itf, true)
            }
            val o = Native.open(conn.fileDescriptor)
            if (!o.startsWith("OK")) throw Exception(o)

            ex = MediaExtractor().also { it.setDataSource(this, u, null) }
            val ti = (0 until ex.trackCount).firstOrNull {
                ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw Exception("Bukan file audio")
            ex.selectTrack(ti)
            val f = ex.getTrackFormat(ti)
            c = MediaCodec.createDecoderByType(f.getString(MediaFormat.KEY_MIME)!!)
            c.configure(f, null, null, 0)
            c.start()
            val bi = MediaCodec.BufferInfo()
            var inDone = false
            var started = false
            while (playing) {
                if (!inDone) {
                    val i = c.dequeueInputBuffer(10000)
                    if (i >= 0) {
                        val b = c.getInputBuffer(i)!!
                        val n = ex.readSampleData(b, 0)
                        if (n < 0) {
                            c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inDone = true
                        } else {
                            c.queueInputBuffer(i, 0, n, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val oi = c.dequeueOutputBuffer(bi, 10000)
                if (oi >= 0) {
                    if (!started) {
                        val of = c.outputFormat
                        val rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        val ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        val r = Native.start(rate, ch)
                        if (!r.startsWith("OK")) throw Exception(r)
                        started = true
                        say("Main: $r")
                    }
                    val bb = c.getOutputBuffer(oi)!!
                    bb.position(bi.offset)
                    bb.limit(bi.offset + bi.size)
                    val sb = bb.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    val a = ShortArray(sb.remaining())
                    sb.get(a)
                    if (a.isNotEmpty()) Native.write(a, a.size)
                    c.releaseOutputBuffer(oi, false)
                    if (bi.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
            if (playing) Native.drain()
            say("Selesai")
        } catch (e: Exception) {
            say(e.message ?: e.toString())
        } finally {
            Native.stop()
            Native.close()
            try { c?.stop(); c?.release() } catch (_: Exception) {}
            ex?.release()
            conn?.close()
            playing = false
        }
    }
}
