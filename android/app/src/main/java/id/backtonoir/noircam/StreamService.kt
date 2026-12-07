package id.backtonoir.noircam

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Foreground service: owns the TCP server and the camera, so streaming continues
 * with the screen off or the app in the background.
 *
 * Protocol on port 4848 (one PC at a time):
 *   PC  -> phone : one JSON object per line   {"cmd":"hello"} / {"cmd":"start",...} / {"cmd":"keyframe"}
 *   phone -> PC  : packets  [1 byte type][4 byte big-endian length][payload]
 *                  'J' JSON, 'C' H.264 SPS/PPS, 'K' key frame, 'F' frame
 * A plain browser GET gets a small status page (handy to test the IP).
 */
class StreamService : Service() {

    companion object {
        private const val TAG = "NoirCam"
        const val PORT = 4848
        private const val CHANNEL = "noircam"
        private const val NOTIF_ID = 1
        private const val ACTION_STOP = "id.backtonoir.noircam.STOP"

        @Volatile var isRunning = false
            private set
        @Volatile var statusText = "Tidak aktif"
            private set

        fun start(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, StreamService::class.java))
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, StreamService::class.java))
        }
    }

    private var serverSocket: ServerSocket? = null
    @Volatile private var active: ClientSession? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val type = if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0
        ServiceCompat.startForeground(this, NOTIF_ID, buildNotification("Menunggu PC..."), type)
        isRunning = true
        setStatus("Menunggu PC...")
        Thread({ Capabilities.cameras(this) }, "NoirCamCaps").start() // warm the cache
        startServer()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        active?.close()
        try { serverSocket?.close() } catch (e: IOException) { }
        releaseLocks()
        statusText = "Tidak aktif"
        super.onDestroy()
    }

    // ------------------------------------------------------------------ server

    private fun startServer() {
        Thread({
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(PORT))
                serverSocket = ss
                while (isRunning) {
                    val s = ss.accept()
                    val session = ClientSession(s)
                    Thread({ session.run() }, "NoirCamClient").start()
                }
            } catch (e: IOException) {
                if (isRunning) {
                    Log.e(TAG, "Server error", e)
                    setStatus("Port $PORT dipakai aplikasi lain")
                }
            }
        }, "NoirCamServer").start()
    }

    private inner class ClientSession(private val socket: Socket) {
        private val writeLock = Any()
        private val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 256 * 1024))
        private var encoder: CameraEncoder? = null
        @Volatile private var closed = false
        private val peer = socket.inetAddress?.hostAddress ?: "?"

        fun run() {
            try {
                socket.tcpNoDelay = true
                socket.sendBufferSize = 512 * 1024
                val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                while (!closed) {
                    val line = reader.readLine() ?: break
                    if (line.startsWith("GET ")) {
                        serveStatusPage()
                        break
                    }
                    if (line.isBlank()) continue
                    handle(JSONObject(line))
                }
            } catch (e: Exception) {
                Log.d(TAG, "Client $peer: ${e.message}")
            } finally {
                close()
            }
        }

        private fun handle(msg: JSONObject) {
            when (msg.optString("cmd")) {
                "hello" -> {
                    // A new PC takes over from the previous one.
                    val previous = active
                    active = this
                    if (previous != null && previous !== this) previous.close()
                    val cams = Capabilities.cameras(this@StreamService)
                    val arr = org.json.JSONArray()
                    cams.forEach { arr.put(it.toJson()) }
                    sendJson(
                        JSONObject().put("type", "hello").put("version", 2)
                            .put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
                            .put("cameras", arr)
                    )
                    setStatus("PC terhubung ($peer)")
                }
                "start" -> startStream(msg)
                "keyframe" -> encoder?.requestKeyFrame()
                "stop" -> {
                    stopEncoder()
                    setStatus("PC terhubung ($peer) - jeda")
                }
            }
        }

        private fun startStream(msg: JSONObject) {
            if (active !== this) return
            val cams = Capabilities.cameras(this@StreamService)
            val cam = cams.firstOrNull { it.id == msg.optString("camera") } ?: cams.firstOrNull()
            if (cam == null) {
                sendJson(JSONObject().put("type", "error").put("message", "Tidak ada kamera"))
                return
            }
            val w = msg.optInt("w", 1920)
            val h = msg.optInt("h", 1080)
            val fps = msg.optInt("fps", 30)
            // Exact match, otherwise the best mode that is not bigger than what was asked.
            val mode = cam.modes.firstOrNull { it.width == w && it.height == h && it.fps == fps }
                ?: cam.modes.firstOrNull { it.pixels <= w * h && it.fps <= fps }
                ?: cam.modes.last()
            val bitrate = msg.optInt("bitrate", 0).takeIf { it > 0 } ?: Capabilities.defaultBitrate(mode)

            stopEncoder()
            val enc = CameraEncoder(
                context = this@StreamService,
                camera = cam,
                mode = mode,
                bitrate = bitrate,
                sink = { type, data -> send(type, data) },
                onError = { err ->
                    sendJson(JSONObject().put("type", "error").put("message", err))
                    setStatus("Error: $err")
                },
            )
            try {
                enc.start()
            } catch (e: Exception) {
                enc.stop()
                sendJson(JSONObject().put("type", "error").put("message", "Encoder gagal: ${e.message}"))
                return
            }
            encoder = enc
            acquireLocks()
            sendJson(
                JSONObject().put("type", "started").put("camera", cam.id).put("facing", cam.facing)
                    .put("sensor", cam.sensorOrientation).put("w", mode.width).put("h", mode.height)
                    .put("fps", mode.fps).put("bitrate", bitrate)
            )
            setStatus("Streaming ${mode.width}x${mode.height} ${mode.fps}fps ke $peer")
        }

        private fun stopEncoder() {
            encoder?.stop()
            encoder = null
            if (active === this) releaseLocks()
        }

        private fun sendJson(obj: JSONObject) = send(CameraEncoder.TYPE_JSON, obj.toString().toByteArray())

        fun send(type: Byte, data: ByteArray) {
            if (closed) return
            try {
                synchronized(writeLock) {
                    out.writeByte(type.toInt())
                    out.writeInt(data.size)
                    out.write(data)
                    out.flush()
                }
            } catch (e: IOException) {
                // Only mark closed here; the reader thread does the full cleanup.
                closed = true
                try { socket.close() } catch (x: IOException) { }
            }
        }

        private fun serveStatusPage() {
            val cams = Capabilities.cameras(this@StreamService)
            val rows = cams.joinToString("") { c ->
                "<p>${c.facing.uppercase()} : maks ${c.modes.firstOrNull() ?: "-"}</p>"
            }
            val html = """<!doctype html><html><head><meta name="viewport" content="width=device-width">
                <title>NoirCam</title></head>
                <body style="margin:0;padding:24px;background:#000;color:#fff;font-family:monospace">
                <p style="letter-spacing:6px">NOIRCAM</p>
                <p>HP terhubung. Alamat ini benar, pakai di aplikasi NoirCam di PC.</p>$rows
                </body></html>""".toByteArray()
            val raw = socket.getOutputStream()
            raw.write(
                ("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
                    "Content-Length: ${html.size}\r\nConnection: close\r\n\r\n").toByteArray()
            )
            raw.write(html)
            raw.flush()
        }

        fun close() {
            if (closed && encoder == null) {
                try { socket.close() } catch (e: IOException) { }
                return
            }
            closed = true
            stopEncoder()
            try { socket.close() } catch (e: IOException) { }
            if (active === this) {
                active = null
                if (isRunning) setStatus("Menunggu PC...")
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun setStatus(text: String) {
        statusText = text
        if (isRunning) {
            getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, buildNotification(text))
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val ch = NotificationChannel(CHANNEL, "NoirCam", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, StreamService::class.java).setAction(ACTION_STOP), flags
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_noircam)
            .setContentTitle("NoirCam aktif")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "BERHENTI", stop)
            .build()
    }

    @Synchronized
    private fun acquireLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NoirCam:stream").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            else WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifiLock = wm.createWifiLock(mode, "NoirCam:wifi").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    @Synchronized
    private fun releaseLocks() {
        try { wakeLock?.release() } catch (e: Exception) { }
        try { wifiLock?.release() } catch (e: Exception) { }
        wakeLock = null
        wifiLock = null
    }
}
