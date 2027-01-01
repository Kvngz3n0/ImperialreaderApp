package com.imperialreader.ui.sharing

import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.imperialreader.data.sharing.LocalOnlyHotspotSession
import com.imperialreader.data.sharing.LocalTransferSession
import com.imperialreader.data.sharing.NearbyWifiTransfer
import com.imperialreader.R
import com.imperialreader.ui.common.ShootingStarView
import com.imperialreader.ui.theme.ThemedAppCompatActivity
import com.imperialreader.util.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.File

class LocalHotspotTransferActivity : ThemedAppCompatActivity() {
    private var packageFile: File? = null
    private var hotspot: LocalOnlyHotspotSession? = null
    private var session: LocalTransferSession? = null
    private var started = false
    private lateinit var status: TextView
    private lateinit var shootingStar: ShootingStarView

    private val requestNearbyPermission =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result.values.all { it }) startTransfer()
            else {
                toast("Nearby Wi-Fi permission was denied. Allow it to create a temporary hotspot.")
                finish()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_local_hotspot_transfer)
        status = findViewById(R.id.hotspotStatus)
        shootingStar = findViewById(R.id.shootingStar)
        val path = intent.getStringExtra(EXTRA_PACKAGE)
        val file = path?.let(::File)?.canonicalFile
        val cacheRoot = cacheDir.canonicalFile
        if (file == null || !file.isFile || !file.canonicalPath.startsWith("${cacheRoot.path}/")) {
            toast("The share package is unavailable. Create it again and retry.")
            finish()
            return
        }
        packageFile = file
        val permissions = NearbyWifiTransfer.requiredPermissions()
        if (permissions.all {
                ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
            }
        ) {
            startTransfer()
        } else {
            requestNearbyPermission.launch(permissions)
        }
    }

    private fun startTransfer() {
        if (started || isFinishing) return
        started = true
        lifecycleScope.launch {
            try {
                val archive = packageFile ?: throw IllegalStateException("Share package is unavailable")
                status.text = "Requesting Android’s temporary hotspot…"
                val reservation = NearbyWifiTransfer.startHotspot(this@LocalHotspotTransferActivity)
                hotspot = reservation
                status.text = "Hotspot is ready. Ask the other device to scan the QR code."
                val progressPanel = TransferProgressPanel(
                    this@LocalHotspotTransferActivity,
                    "Waiting for receiving device…"
                )
                val transfer = LocalTransferSession.start(
                    archive,
                    host = reservation.host,
                    wifiSsid = reservation.ssid,
                    wifiPassphrase = reservation.passphrase,
                    onProgress = { sent, total ->
                        runOnUiThread { if (!isFinishing) progressPanel.setProgress(sent, total) }
                    },
                    onClientConnected = {
                        runOnUiThread {
                            if (!isFinishing) {
                                status.text = "Device connected. Sending your library…"
                                progressPanel.setConnected()
                                shootingStar.play()
                            }
                        }
                    }
                )
                session = transfer
                ShareEntryActions.showTransferDialog(
                    this@LocalHotspotTransferActivity,
                    transfer,
                    archive,
                    progressPanel,
                    onDismiss = { finish() }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status.text = "Could not start nearby transfer"
                toast("Could not create a temporary hotspot: ${e.message}")
                finish()
            }
        }
    }

    override fun onDestroy() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        session?.close()
        hotspot?.close()
        packageFile?.delete()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    companion object {
        const val EXTRA_PACKAGE = "share_package"
    }
}
