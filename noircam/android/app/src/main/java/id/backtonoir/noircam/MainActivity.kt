package id.backtonoir.noircam

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var txtAddress: TextView
    private lateinit var txtStatus: TextView
    private lateinit var btnQuality: Button

    private lateinit var server: MjpegServer
    private lateinit var analysisExecutor: ExecutorService

    private var cameraProvider: ProcessCameraProvider? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var hd = true

    // FPS counter (written on the analyzer thread)
    private var frameCount = 0
    private var fpsWindowStart = SystemClock.elapsedRealtime()
    @Volatile private var currentFps = 0

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera()
            else Toast.makeText(this, "Izin kamera dibutuhkan", Toast.LENGTH_LONG).show()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        previewView = findViewById(R.id.preview)
        txtAddress = findViewById(R.id.txtAddress)
        txtStatus = findViewById(R.id.txtStatus)
        btnQuality = findViewById(R.id.btnQuality)

        findViewById<Button>(R.id.btnSwitch).setOnClickListener {
            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK)
                CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
            bindCamera()
        }
        btnQuality.setOnClickListener {
            hd = !hd
            btnQuality.text = if (hd) "720p" else "480p"
            bindCamera()
        }

        analysisExecutor = Executors.newSingleThreadExecutor()
        server = MjpegServer(PORT) { runOnUiThread { updateStatus() } }
        server.start()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) startCamera() else permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    override fun onResume() {
        super.onResume()
        showAddress()
        updateStatus()
    }

    override fun onDestroy() {
        server.stop()
        analysisExecutor.shutdown()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Keep the streamed image upright when the phone is rotated.
        previewView.post {
            imageAnalysis?.targetRotation = previewView.display?.rotation ?: Surface.ROTATION_0
        }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            cameraProvider = future.get()
            bindCamera()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCamera() {
        val provider = cameraProvider ?: return

        val targetSize = if (hd) Size(1280, 720) else Size(640, 480)
        val resolution = ResolutionSelector.Builder()
            .setResolutionStrategy(
                ResolutionStrategy(
                    targetSize,
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                )
            )
            .build()

        val preview = Preview.Builder().build().also {
            it.setSurfaceProvider(previewView.surfaceProvider)
        }

        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(resolution)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .setTargetRotation(previewView.display?.rotation ?: Surface.ROTATION_0)
            .build()
        analysis.setAnalyzer(analysisExecutor) { image -> processFrame(image) }
        imageAnalysis = analysis

        val selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()
        try {
            provider.unbindAll()
            provider.bindToLifecycle(this, selector, preview, analysis)
        } catch (e: Exception) {
            Log.e(TAG, "Bind failed", e)
            Toast.makeText(this, "Kamera tidak tersedia", Toast.LENGTH_SHORT).show()
        }
    }

    /** Runs on the analyzer thread: rotate, encode to JPEG, hand to the server. */
    private fun processFrame(image: ImageProxy) {
        try {
            if (server.clientCount == 0) return // save battery when no PC is watching

            val raw = image.toBitmap()
            val rotation = image.imageInfo.rotationDegrees
            val upright = if (rotation != 0) {
                val m = Matrix().apply { postRotate(rotation.toFloat()) }
                Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
                    .also { raw.recycle() }
            } else raw

            val bos = ByteArrayOutputStream(128 * 1024)
            upright.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, bos)
            upright.recycle()
            server.pushFrame(bos.toByteArray())

            frameCount++
            val now = SystemClock.elapsedRealtime()
            if (now - fpsWindowStart >= 1000) {
                currentFps = frameCount
                frameCount = 0
                fpsWindowStart = now
                runOnUiThread { updateStatus() }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Frame error", e)
        } finally {
            image.close()
        }
    }

    private fun showAddress() {
        val ips = localIpv4Addresses()
        txtAddress.text = if (ips.isEmpty()) "Tidak ada WiFi - pakai mode USB"
        else ips.joinToString("\n") { "IP: $it   PORT: $PORT" }
    }

    private fun updateStatus() {
        val n = server.clientCount
        txtStatus.text = if (n == 0) "Menunggu PC..."
        else "PC terhubung: $n   |   $currentFps fps"
    }

    private fun localIpv4Addresses(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .filter { it.isSiteLocalAddress }
            .mapNotNull { it.hostAddress }
    } catch (e: Exception) {
        emptyList()
    }

    companion object {
        private const val TAG = "NoirCam"
        const val PORT = 4848
        private const val JPEG_QUALITY = 70
    }
}
