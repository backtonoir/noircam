package id.backtonoir.noircam

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.view.Surface

/**
 * Camera2 -> hardware H.264 encoder (surface input, no CPU copies).
 * Encoded Annex-B buffers are handed to [sink]; it runs on the encoder thread.
 */
class CameraEncoder(
    private val context: Context,
    private val camera: CameraInfo,
    private val mode: Mode,
    private val bitrate: Int,
    private val sink: (type: Byte, data: ByteArray) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val camThread = HandlerThread("NoirCamCamera").apply { start() }
    private val handler = Handler(camThread.looper)

    @Volatile private var running = false
    @Volatile private var codec: MediaCodec? = null
    @Volatile private var device: CameraDevice? = null
    @Volatile private var session: CameraCaptureSession? = null
    private var inputSurface: Surface? = null
    private var drainThread: Thread? = null

    fun start() {
        running = true
        val format = MediaFormat.createVideoFormat(Capabilities.MIME, mode.width, mode.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, mode.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            // If the picture is static, keep sending frames so the PC never stalls.
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            if (Build.VERSION.SDK_INT >= 23) setInteger(MediaFormat.KEY_PRIORITY, 0) // realtime
            if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
            if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        val c = MediaCodec.createEncoderByType(Capabilities.MIME)
        c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = c.createInputSurface()
        c.start()
        codec = c
        drainThread = Thread({ drain(c) }, "NoirCamEncoder").also { it.start() }
        openCamera()
    }

    fun requestKeyFrame() {
        try {
            codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (e: Exception) {
            Log.w(TAG, "Key frame request failed", e)
        }
    }

    fun stop() {
        if (!running) return
        running = false
        try { session?.close() } catch (e: Exception) { }
        try { device?.close() } catch (e: Exception) { }
        session = null
        device = null
        if (Thread.currentThread() !== drainThread) drainThread?.join(1000)
        try { codec?.stop() } catch (e: Exception) { }
        try { codec?.release() } catch (e: Exception) { }
        codec = null
        inputSurface?.release()
        inputSurface = null
        camThread.quitSafely()
    }

    private fun fail(msg: String) {
        Log.e(TAG, msg)
        if (running) onError(msg)
    }

    @SuppressLint("MissingPermission") // checked by MainActivity before the service starts
    private fun openCamera() {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        try {
            cm.openCamera(camera.id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    if (!running) { d.close(); return }
                    device = d
                    createSession(d)
                }

                override fun onDisconnected(d: CameraDevice) {
                    d.close()
                    device = null
                    fail("Kamera dipakai aplikasi lain")
                }

                override fun onError(d: CameraDevice, error: Int) {
                    d.close()
                    device = null
                    fail("Kamera error (kode $error)")
                }
            }, handler)
        } catch (e: Exception) {
            fail("Tidak bisa membuka kamera: ${e.message}")
        }
    }

    @Suppress("DEPRECATION") // the List<Surface> overload works on every API level we support
    private fun createSession(d: CameraDevice) {
        val surface = inputSurface ?: return
        try {
            d.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (!running) { s.close(); return }
                    session = s
                    try {
                        val req = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                            addTarget(surface)
                            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, pickFpsRange())
                            if (camera.afModes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)) {
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            }
                        }
                        s.setRepeatingRequest(req.build(), null, handler)
                    } catch (e: Exception) {
                        fail("Gagal memulai kamera: ${e.message}")
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    fail("Mode $mode tidak didukung kamera ini")
                }
            }, handler)
        } catch (e: Exception) {
            fail("Gagal menyiapkan kamera: ${e.message}")
        }
    }

    /** Prefer a fixed [fps, fps] range so the frame rate stays steady even in low light. */
    private fun pickFpsRange(): Range<Int> {
        val fps = mode.fps
        val r = camera.fpsRanges
        return r.firstOrNull { it.lower == fps && it.upper == fps }
            ?: r.filter { it.upper == fps }.maxByOrNull { it.lower }
            ?: r.filter { it.upper >= fps }.minByOrNull { it.upper }
            ?: Range(fps, fps)
    }

    private fun drain(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running) {
            val idx = try {
                c.dequeueOutputBuffer(info, 100_000L)
            } catch (e: IllegalStateException) {
                break
            }
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                // Some encoders only report SPS/PPS here, not as a CODEC_CONFIG buffer.
                val f = c.outputFormat
                val csd = listOfNotNull(f.getByteBuffer("csd-0"), f.getByteBuffer("csd-1"))
                    .fold(ByteArray(0)) { acc, b ->
                        val dup = b.duplicate()
                        val bytes = ByteArray(dup.remaining())
                        dup.get(bytes)
                        acc + bytes
                    }
                if (csd.isNotEmpty()) safeSink(TYPE_CONFIG, csd)
                continue
            }
            if (idx < 0) continue

            try {
                val buf = c.getOutputBuffer(idx)
                if (buf != null && info.size > 0) {
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    val data = ByteArray(info.size)
                    buf.get(data)
                    val type = when {
                        (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 -> TYPE_CONFIG
                        (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 -> TYPE_KEY
                        else -> TYPE_FRAME
                    }
                    safeSink(type, data)
                }
            } finally {
                try { c.releaseOutputBuffer(idx, false) } catch (e: IllegalStateException) { }
            }
        }
    }

    private fun safeSink(type: Byte, data: ByteArray) {
        try {
            sink(type, data)
        } catch (e: Exception) {
            Log.d(TAG, "Sink closed: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "NoirCam"
        const val TYPE_JSON: Byte = 0x4A   // 'J'
        const val TYPE_CONFIG: Byte = 0x43 // 'C'
        const val TYPE_KEY: Byte = 0x4B    // 'K'
        const val TYPE_FRAME: Byte = 0x46  // 'F'
    }
}
