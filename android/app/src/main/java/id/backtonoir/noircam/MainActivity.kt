package id.backtonoir.noircam

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : AppCompatActivity() {

    private lateinit var txtAddress: TextView
    private lateinit var txtStatus: TextView
    private lateinit var txtCaps: TextView
    private lateinit var btnToggle: Button

    private val ui = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            updateUi()
            ui.postDelayed(this, 700)
        }
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result[Manifest.permission.CAMERA] == true) beginStreaming()
            else Toast.makeText(this, "Izin kamera dibutuhkan", Toast.LENGTH_LONG).show()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        txtAddress = findViewById(R.id.txtAddress)
        txtStatus = findViewById(R.id.txtStatus)
        txtCaps = findViewById(R.id.txtCaps)
        btnToggle = findViewById(R.id.btnToggle)

        btnToggle.setOnClickListener {
            if (StreamService.isRunning) StreamService.stop(this) else ensurePermissionsAndStart()
        }
        findViewById<Button>(R.id.btnBattery).setOnClickListener {
            // Lets the user exempt NoirCam from battery optimisation (some phones kill it otherwise).
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        }

        ensurePermissionsAndStart()
    }

    override fun onResume() {
        super.onResume()
        ui.post(refresh)
    }

    override fun onPause() {
        ui.removeCallbacks(refresh)
        super.onPause()
    }

    private fun ensurePermissionsAndStart() {
        val needed = mutableListOf<String>()
        if (!granted(Manifest.permission.CAMERA)) needed += Manifest.permission.CAMERA
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        if (needed.isEmpty()) beginStreaming() else permissionLauncher.launch(needed.toTypedArray())
    }

    private fun granted(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun beginStreaming() {
        // Must be started while the app is on screen; after that the screen may be turned off.
        StreamService.start(this)
        Thread {
            val cams = Capabilities.cameras(this)
            val text = if (cams.isEmpty()) "Kamera tidak terdeteksi"
            else cams.joinToString("\n") { c ->
                val name = when (c.facing) { "back" -> "Belakang"; "front" -> "Depan"; else -> "Eksternal" }
                "$name: maks ${c.modes.first().width}x${c.modes.first().height} " +
                    "${c.modes.maxOf { it.fps }}fps"
            }
            runOnUiThread { txtCaps.text = text }
        }.start()
    }

    private fun updateUi() {
        txtAddress.text = addresses()
        txtStatus.text = StreamService.statusText
        btnToggle.text = if (StreamService.isRunning) "BERHENTI" else "MULAI"
    }

    /** Shows only addresses a PC can reach (WiFi, hotspot, USB tethering), labelled. */
    private fun addresses(): String {
        val rows = mutableListOf<Pair<Int, String>>()
        try {
            for (ni in NetworkInterface.getNetworkInterfaces().toList()) {
                if (!ni.isUp || ni.isLoopback) continue
                val n = ni.name.lowercase()
                if (listOf("rmnet", "ccmni", "tun", "ppp", "dummy", "v4-", "ipsec", "clat")
                        .any { n.startsWith(it) }) continue
                val (rank, label) = when {
                    n.startsWith("wlan") -> 0 to "WiFi"
                    n.startsWith("ap") || n.startsWith("swlan") || n.contains("softap") -> 1 to "Hotspot"
                    n.startsWith("rndis") || n.startsWith("usb") || n.startsWith("ncm") -> 2 to "USB tether"
                    else -> 3 to n
                }
                ni.inetAddresses.toList().filterIsInstance<Inet4Address>()
                    .filter { it.isSiteLocalAddress }
                    .forEach { rows += rank to "$label: ${it.hostAddress}" }
            }
        } catch (e: Exception) { }
        if (rows.isEmpty()) return "Tidak ada WiFi - pakai mode USB\nPort: ${StreamService.PORT}"
        return rows.sortedBy { it.first }.joinToString("\n") { it.second } + "\nPort: ${StreamService.PORT}"
    }
}
