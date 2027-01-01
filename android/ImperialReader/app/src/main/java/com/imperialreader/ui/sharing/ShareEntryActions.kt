package com.imperialreader.ui.sharing

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.imperialreader.data.book.BookItem
import com.imperialreader.data.db.MangaEntity
import com.imperialreader.data.sharing.LocalTransferDescriptor
import com.imperialreader.data.sharing.LocalTransferSession
import com.imperialreader.data.sharing.NearbyWifiTransfer
import com.imperialreader.data.sharing.ShareBundle
import com.imperialreader.data.sharing.SharePackageManager
import com.imperialreader.data.sharing.SharePayloadCodec
import com.imperialreader.data.sharing.ShareRepository
import com.imperialreader.data.sharing.SharedEntry
import com.imperialreader.data.source.SManga
import com.imperialreader.data.source.Source
import com.imperialreader.ui.browse.BookFeedSource
import com.imperialreader.ui.browse.FeedEntry
import com.imperialreader.util.app
import com.imperialreader.util.dp
import com.imperialreader.util.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.File

object ShareEntryActions {
    fun showForTag(
        activity: AppCompatActivity,
        tag: Any?,
        source: Source? = null
    ) {
        when (tag) {
            is MangaEntity -> showSaved(activity, tag)
            is Long -> activity.lifecycleScope.launch {
                try {
                    val manga = activity.app.db.mangaDao().getById(tag)
                        ?: throw IllegalStateException("This entry is no longer available")
                    showSaved(activity, manga)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    activity.toast("Could not share entry: ${e.message}")
                }
            }
            is BookItem -> show(activity, ShareRepository.fromBook(tag))
            is FeedEntry -> {
                val bookSource = tag.source as? BookFeedSource
                val book = bookSource?.items?.get(tag.manga.url)
                if (book != null) show(activity, ShareRepository.fromBook(book))
                else show(activity, ShareRepository.fromCatalog(tag.source, tag.manga))
            }
            is SManga -> {
                val found = source
                if (found == null) activity.toast("Cannot determine the catalogue for this entry")
                else show(activity, ShareRepository.fromCatalog(found, tag))
            }
            else -> activity.toast("This entry cannot be shared")
        }
    }

    fun showCatalog(activity: AppCompatActivity, source: Source, manga: SManga) =
        show(activity, ShareRepository.fromCatalog(source, manga))

    fun showBook(activity: AppCompatActivity, book: BookItem) =
        show(activity, ShareRepository.fromBook(book))

    fun showSaved(activity: AppCompatActivity, manga: MangaEntity) {
        activity.lifecycleScope.launch {
            try {
                val bundle = ShareRepository.createBundle(activity, setOf(manga.id))
                val entry = bundle.entries.firstOrNull()
                    ?: throw IllegalStateException("This entry is no longer available")
                showBundle(activity, bundle, entry.title)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                activity.toast("Could not prepare share: ${e.message}")
            }
        }
    }

    private fun show(activity: AppCompatActivity, entry: SharedEntry) {
        showBundle(activity, ShareBundle(entries = listOf(entry)), entry.title)
    }

    fun showBundle(activity: AppCompatActivity, bundle: ShareBundle, title: String) {
        val actions = arrayOf(
            "Android share sheet",
            "Show QR code",
            "Copy manual sharing code",
            "Send to another device",
            "Export portable package"
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setItems(actions) { _, choice ->
                when (choice) {
                    0 -> shareBundleText(activity, bundle, title)
                    1 -> showQr(activity, bundle)
                    2 -> showManualCode(activity, bundle)
                    3 -> askDownloadedContent(activity) { include ->
                        startLocalTransfer(activity, bundle, include)
                    }
                    4 -> askDownloadedContent(activity) { include ->
                        exportPackage(activity, bundle, include)
                    }
                }
            }
            .show()
    }

    private fun shareText(activity: AppCompatActivity, text: String, title: String) {
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, title)
            .putExtra(Intent.EXTRA_TEXT, text)
        activity.startActivity(Intent.createChooser(send, "Share entry"))
    }

    fun shareBundleText(activity: AppCompatActivity, bundle: ShareBundle, title: String) {
        val text = bundle.entries.joinToString("\n\n") { entry ->
            buildString {
                append(entry.title).append("\n").append(entry.url)
                entry.author?.takeIf(String::isNotBlank)?.let { append("\nBy ").append(it) }
                entry.sourceName?.takeIf(String::isNotBlank)?.let { append("\nSource: ").append(it) }
                append("\nType: ").append(entry.contentType)
            }
        }
        shareText(activity, text, title)
    }

    private fun showManualCode(activity: AppCompatActivity, bundle: ShareBundle) {
        try {
            val codes = SharePayloadCodec.encodeManualCodes(bundle)
            val allCodes = codes.joinToString("\n")
            val text = TextView(activity).apply {
                text = allCodes
                setTextIsSelectable(true)
                setPadding(activity.dp(20), activity.dp(8), activity.dp(20), activity.dp(8))
            }
            MaterialAlertDialogBuilder(activity)
                .setTitle(if (codes.size == 1) "Manual sharing code" else "Sharing code (${codes.size} parts)")
                .setMessage(
                    if (codes.size == 1) "Copy this complete code to the receiving device."
                    else "Copy all parts together. Keep the labels and order; missing or duplicate parts will be rejected."
                )
                .setView(ScrollView(activity).apply { addView(text) })
                .setPositiveButton("Copy all") { _, _ ->
                    activity.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("Imperial Reader share code", allCodes))
                    activity.toast("Sharing code copied")
                }
                .setNegativeButton("Close", null)
                .show()
        } catch (e: Exception) {
            activity.toast("Could not create sharing code: ${e.message}")
        }
    }

    private fun showQr(activity: AppCompatActivity, bundle: ShareBundle) {
        try {
            val codes = SharePayloadCodec.encodeManualCodes(bundle)
            if (codes.size != 1 || !SharePayloadCodec.isQrSized(codes.single())) {
                activity.toast("This selection is too large for a QR code; use local transfer or a package")
                return
            }
            showQrDialog(activity, codes.single(), "Scan to import this entry")
        } catch (e: Exception) {
            activity.toast("Could not create QR code: ${e.message}")
        }
    }

    private fun askDownloadedContent(activity: AppCompatActivity, action: (Boolean) -> Unit) {
        MaterialAlertDialogBuilder(activity)
            .setTitle("Downloaded content")
            .setMessage("Downloaded files can be large. They are excluded unless you explicitly choose to include them.")
            .setNegativeButton("Metadata only") { _, _ -> action(false) }
            .setPositiveButton("Include downloads") { _, _ -> action(true) }
            .setNeutralButton("Cancel", null)
            .show()
    }

    private fun exportPackage(activity: AppCompatActivity, bundle: ShareBundle, includeDownloads: Boolean) {
        activity.lifecycleScope.launch {
            try {
                val file = SharePackageManager.create(activity, bundle, includeDownloads)
                sharePackage(activity, file)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                activity.toast("Could not create package: ${e.message}")
            }
        }
    }

    internal fun startLocalTransfer(activity: AppCompatActivity, bundle: ShareBundle, includeDownloads: Boolean) {
        MaterialAlertDialogBuilder(activity)
            .setTitle("Connect the devices")
            .setItems(arrayOf(
                "Automatic (use Wi-Fi when connected; hotspot otherwise)",
                "Use the current Wi-Fi network",
                "Create a temporary hotspot (receiver may lose internet)"
            )) { _, choice ->
                activity.lifecycleScope.launch {
                    var file: File? = null
                    try {
                        val packageFile = SharePackageManager.create(activity, bundle, includeDownloads)
                        file = packageFile
                        val useHotspot = choice == 2 ||
                            (choice == 0 && !NearbyWifiTransfer.hasWifiConnection(activity))
                        if (useHotspot) {
                            activity.startActivity(
                                Intent(activity, LocalHotspotTransferActivity::class.java)
                                    .putExtra(LocalHotspotTransferActivity.EXTRA_PACKAGE, packageFile.absolutePath)
                            )
                            file = null
                        } else {
                            val progressPanel = TransferProgressPanel(activity, "Waiting for receiver to connect…")
                            val session = LocalTransferSession.start(
                                packageFile,
                                onClientConnected = {
                                    activity.runOnUiThread {
                                        if (!activity.isFinishing) progressPanel.setConnected()
                                    }
                                },
                                onProgress = { sent, total ->
                                    activity.runOnUiThread {
                                        if (!activity.isFinishing) progressPanel.setProgress(sent, total)
                                    }
                                }
                            )
                            try {
                                showTransferDialog(activity, session, packageFile, progressPanel)
                                file = null
                            } catch (e: Exception) {
                                session.close()
                                throw e
                            }
                            file = null
                        }
                    } catch (e: CancellationException) {
                        file?.delete()
                        throw e
                    } catch (e: Exception) {
                        file?.delete()
                        activity.toast("Could not start local transfer: ${e.message}")
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    internal fun sharePackage(activity: AppCompatActivity, file: File) {
        val uri = FileProvider.getUriForFile(
            activity,
            "${activity.packageName}.fileprovider",
            file
        )
        val intent = Intent(Intent.ACTION_SEND)
            .setType("application/vnd.imperialreader.share+zip")
            .putExtra(Intent.EXTRA_STREAM, uri)
        intent.clipData = ClipData.newUri(
            activity.contentResolver,
            "Imperial Reader share package",
            uri
        )
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        activity.startActivity(Intent.createChooser(intent, "Export share package"))
    }

    internal fun showQrDialog(activity: AppCompatActivity, value: String, prompt: String) {
        val bitmap = qrBitmap(value, 720)
        val image = ImageView(activity).apply {
            setImageBitmap(bitmap)
            adjustViewBounds = true
            contentDescription = prompt
            setPadding(activity.dp(16), activity.dp(16), activity.dp(16), activity.dp(16))
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(image, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                activity.dp(320)
            ))
            addView(TextView(activity).apply {
                text = prompt
                gravity = Gravity.CENTER
                setPadding(activity.dp(16), 0, activity.dp(16), activity.dp(16))
            })
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle("QR code")
            .setView(content)
            .setPositiveButton("Close", null)
            .show()
    }

    internal fun qrBitmap(value: String, size: Int): Bitmap {
        val matrix = QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, size, size)
        return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).apply {
            for (x in 0 until size) for (y in 0 until size) {
                setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
            }
        }
    }

    internal fun showTransferDialog(
        activity: AppCompatActivity,
        session: LocalTransferSession,
        packageFile: File,
        progressPanel: TransferProgressPanel,
        onDismiss: () -> Unit = {}
    ) {
        if (activity.isFinishing || activity.isDestroyed) {
            session.close()
            packageFile.delete()
            return
        }
        val code = session.descriptor.toCode()
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        val qrImage = ImageView(activity).apply {
            setImageBitmap(qrBitmap(code, 640))
            contentDescription = "Scan to receive the local transfer"
        }
        content.addView(qrImage, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            activity.dp(300)
        ))
        val instructions = TextView(activity).apply {
            text = "Connect both devices to the same Wi-Fi. This one-time code expires in five minutes."
            if (session.descriptor.transport == LocalTransferDescriptor.TRANSPORT_HOTSPOT) {
                text = "Scan this code on the receiver. It will join a temporary hotspot and may temporarily lose internet. " +
                    "The code and hotspot credentials expire in five minutes."
            }
            gravity = Gravity.CENTER
            setPadding(activity.dp(16), activity.dp(8), activity.dp(16), activity.dp(8))
            setTextIsSelectable(true)
        }
        content.addView(instructions)
        progressPanel.onConnected = {
            qrImage.visibility = android.view.View.GONE
            instructions.text = "Receiver connected. You can monitor the transfer below."
        }
        content.apply {
            addView(progressPanel.view)
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle("Nearby transfer")
            .setView(content)
            .setPositiveButton("Copy manual code") { _, _ ->
                Unit
            }
            .setNegativeButton("Stop transfer", null)
            .create()
        var expiryJob: kotlinx.coroutines.Job? = null
        val lifecycleObserver = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                if (dialog.isShowing) dialog.dismiss()
                else {
                    session.close()
                    packageFile.delete()
                    onDismiss()
                }
            }
        }
        dialog.setOnShowListener {
            dialog.setCanceledOnTouchOutside(false)
            dialog.setCancelable(false)
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                activity.getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("Local transfer", code))
                activity.toast("Transfer code copied")
            }
        }
        dialog.setOnDismissListener {
            expiryJob?.cancel()
            activity.lifecycle.removeObserver(lifecycleObserver)
            session.close()
            packageFile.delete()
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        dialog.show()
        dialog.setCanceledOnTouchOutside(false)
        dialog.setCancelable(false)
        progressPanel.onComplete = {
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE).text = "Close transfer"
        }
        activity.lifecycle.addObserver(lifecycleObserver)
        expiryJob = activity.lifecycleScope.launch {
            kotlinx.coroutines.delay((session.descriptor.expiresAt - System.currentTimeMillis()).coerceAtLeast(0L))
            if (dialog.isShowing) {
                dialog.dismiss()
                if (!activity.isFinishing && !activity.isDestroyed) {
                    activity.toast("The local transfer session expired")
                }
            }
        }
    }

}
