package id.backtonoir.noircam

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.util.Log
import android.util.Range
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

data class Mode(val width: Int, val height: Int, val fps: Int) {
    val pixels: Int get() = width * height
    fun toJson(): JSONObject = JSONObject().put("w", width).put("h", height).put("fps", fps)
    override fun toString() = "${width}x${height}@${fps}"
}

data class CameraInfo(
    val id: String,
    val facing: String,          // "back" | "front" | "external"
    val sensorOrientation: Int,
    val modes: List<Mode>,       // sorted best first
    val fpsRanges: List<Range<Int>>,
    val afModes: IntArray,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("facing", facing)
        .put("sensor", sensorOrientation)
        .put("modes", JSONArray().also { arr -> modes.forEach { arr.put(it.toJson()) } })
}

/**
 * Works out which resolution / fps combinations this phone can really stream:
 * what the camera can output to an encoder AND what the hardware H.264 encoder accepts.
 * Nothing is capped: a phone that can do 4K60 will offer 4K60.
 */
object Capabilities {
    private const val TAG = "NoirCam"
    const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC

    @Volatile private var cached: List<CameraInfo>? = null

    fun cameras(context: Context): List<CameraInfo> =
        cached ?: query(context).also { cached = it }

    private fun encoderCaps(): MediaCodecInfo.VideoCapabilities? = try {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val name = list.findEncoderForFormat(MediaFormat.createVideoFormat(MIME, 1280, 720))
        list.codecInfos.firstOrNull { it.name == name }
            ?.getCapabilitiesForType(MIME)?.videoCapabilities
    } catch (e: Exception) {
        Log.e(TAG, "Encoder query failed", e)
        null
    }

    private fun query(context: Context): List<CameraInfo> {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val enc = encoderCaps()
        val result = mutableListOf<CameraInfo>()

        val ids = try { cm.cameraIdList } catch (e: Exception) { emptyArray() }
        for (id in ids) {
            try {
                val ch = cm.getCameraCharacteristics(id)
                val caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
                if (!caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)) continue

                val facing = when (ch.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_FRONT -> "front"
                    CameraCharacteristics.LENS_FACING_BACK -> "back"
                    else -> "external"
                }
                val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
                val ranges = (ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    ?: emptyArray()).toList()
                val sizes = map.getOutputSizes(MediaCodec::class.java) ?: continue

                val all = mutableListOf<Mode>()
                for (s in sizes) {
                    if (s.height < 480) continue
                    val minDur = map.getOutputMinFrameDuration(MediaCodec::class.java, s)
                    val camMaxFps = if (minDur > 0) (1e9 / minDur).roundToInt() else 30
                    for (fps in intArrayOf(30, 60)) {
                        if (fps > camMaxFps + 1) continue
                        if (ranges.none { it.upper >= fps }) continue
                        if (enc != null && !enc.areSizeAndRateSupported(s.width, s.height, fps.toDouble())) continue
                        all += Mode(s.width, s.height, fps)
                    }
                }

                // Prefer 16:9 (what webcams and meeting apps use); fall back to everything.
                val wide = all.filter { abs(it.width.toDouble() / it.height - 16.0 / 9.0) < 0.02 }
                val modes = (wide.ifEmpty { all })
                    .distinct()
                    .sortedWith(compareByDescending<Mode> { it.pixels }.thenByDescending { it.fps })
                if (modes.isEmpty()) continue

                result += CameraInfo(
                    id = id,
                    facing = facing,
                    sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0,
                    modes = modes,
                    fpsRanges = ranges,
                    afModes = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf(),
                )
            } catch (e: Exception) {
                Log.e(TAG, "Camera $id skipped", e)
            }
        }
        // Back cameras first.
        return result.sortedBy { if (it.facing == "back") 0 else if (it.facing == "front") 1 else 2 }
    }

    /** Sensible default bitrate: ~0.1 bit per pixel per frame, 2..60 Mbps. */
    fun defaultBitrate(mode: Mode): Int =
        (mode.pixels.toLong() * mode.fps / 10).coerceIn(2_000_000L, 60_000_000L).toInt()
}
