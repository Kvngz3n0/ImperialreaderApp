package com.imperialreader.ui.sharing

import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.imperialreader.data.sharing.LocalOnlyHotspotSession
import com.imperialreader.data.sharing.LocalTransferSession
import com.imperialreader.data.sharing.NearbyWifiTransfer
import com.imperialreader.ui.theme.ThemedAppCompatActivity
import com.imperialreader.util.dp
import com.imperialreader.util.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.File

class LocalHotspotTransferActivity : ThemedAppCompatActivity() {
    private var packageFile: File? = null
    private var hotspot: LocalOnlyHotspotSession? = null
    private var session: LocalTransferSession? = null
    private var started = false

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
        setContentView(TextView(this).apply {
            text = "Preparing a secure temporary hotspot…"
            setPadding(dp(24), dp(24), dp(24), dp(24))
        })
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
                val reservation = NearbyWifiTransfer.startHotspot(this@LocalHotspotTransferActivity)
                hotspot = reservation
                val progress = TextView(this@LocalHotspotTransferActivity)
                val transfer = LocalTransferSession.start(
                    archive,
                    host = reservation.host,
                    wifiSsid = reservation.ssid,
                    wifiPassphrase = reservation.passphrase
                ) { sent, total ->
                    runOnUiThread {
                        if (!isFinishing) {
                            progress.text = if (sent >= total) "Transfer complete"
                            else "Sent ${sent / 1024} / ${total / 1024} KB"
                        }
                    }
                }
                session = transfer
                ShareEntryActions.showTransferDialog(
                    this@LocalHotspotTransferActivity,
                    transfer,
                    archive,
                    progress,
                    onDismiss = { finish() }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("Could not create a temporary hotspot: ${e.message}")
                finish()
            }
        }
    }

    override fun onDestroy() {
        session?.close()
        hotspot?.close()
        packageFile?.delete()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PACKAGE = "share_package"
    }
}
