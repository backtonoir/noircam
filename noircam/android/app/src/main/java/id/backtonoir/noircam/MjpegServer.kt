package id.backtonoir.noircam

import android.util.Log
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Tiny HTTP server that streams the latest camera frame as MJPEG.
 *
 *   GET /video  -> multipart/x-mixed-replace stream of JPEG frames (used by the PC app)
 *   GET /       -> small HTML page, so the stream can be tested in any browser
 *
 * Works over WiFi (phone IP) and over USB (adb forward tcp:4848 tcp:4848).
 */
class MjpegServer(
    private val port: Int,
    private val onClientsChanged: (Int) -> Unit,
) {
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val lock = java.lang.Object()
    private var frame: ByteArray? = null
    private var frameId = 0L

    private val clients = AtomicInteger(0)
    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()

    val clientCount: Int get() = clients.get()

    fun start() {
        if (running) return
        running = true
        pool.execute {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(port))
                serverSocket = ss
                Log.i(TAG, "Listening on port $port")
                while (running) {
                    val socket = ss.accept()
                    pool.execute { handle(socket) }
                }
            } catch (e: IOException) {
                if (running) Log.e(TAG, "Server stopped: ${e.message}")
            }
        }
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (e: IOException) {}
        synchronized(lock) { lock.notifyAll() }
        pool.shutdownNow()
    }

    /** Called by the camera analyzer with a freshly encoded JPEG. */
    fun pushFrame(jpeg: ByteArray) {
        synchronized(lock) {
            frame = jpeg
            frameId++
            lock.notifyAll()
        }
    }

    private fun handle(socket: Socket) {
        try {
            socket.use { s ->
                s.tcpNoDelay = true
                s.soTimeout = 5000
                val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                val requestLine = reader.readLine() ?: return
                // Skip the rest of the request headers.
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }
                val path = requestLine.split(" ").getOrNull(1) ?: "/"
                val out = BufferedOutputStream(s.getOutputStream(), 64 * 1024)
                if (path.startsWith("/video")) stream(out) else page(out)
            }
        } catch (e: IOException) {
            Log.d(TAG, "Client closed: ${e.message}")
        }
    }

    private fun page(out: OutputStream) {
        val html = """
            <!doctype html><html><head><meta name="viewport" content="width=device-width">
            <title>NoirCam</title></head>
            <body style="margin:0;background:#000;color:#fff;font-family:monospace;text-align:center">
            <p style="letter-spacing:6px">NOIRCAM</p>
            <img src="/video" style="max-width:100%;max-height:90vh">
            </body></html>
        """.trimIndent().toByteArray()
        out.write(
            ("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
                "Content-Length: ${html.size}\r\nConnection: close\r\n\r\n").toByteArray()
        )
        out.write(html)
        out.flush()
    }

    private fun stream(out: OutputStream) {
        out.write(
            ("HTTP/1.1 200 OK\r\n" +
                "Content-Type: multipart/x-mixed-replace; boundary=$BOUNDARY\r\n" +
                "Cache-Control: no-cache, no-store\r\n" +
                "Connection: close\r\n\r\n").toByteArray()
        )
        out.flush()
        onClientsChanged(clients.incrementAndGet())
        try {
            var lastId = 0L // frameId becomes 1 with the first frame, so we wait for it
            while (running) {
                val jpeg: ByteArray = synchronized(lock) {
                    while (running && frameId == lastId) lock.wait(1000)
                    val f = frame
                    if (f != null) lastId = frameId
                    f
                } ?: continue
                if (!running) break
                out.write(
                    ("--$BOUNDARY\r\nContent-Type: image/jpeg\r\n" +
                        "Content-Length: ${jpeg.size}\r\n\r\n").toByteArray()
                )
                out.write(jpeg)
                out.write("\r\n".toByteArray())
                out.flush()
            }
        } catch (e: InterruptedException) {
        } finally {
            onClientsChanged(clients.decrementAndGet())
        }
    }

    companion object {
        private const val TAG = "NoirCam"
        private const val BOUNDARY = "noircamframe"
    }
}
