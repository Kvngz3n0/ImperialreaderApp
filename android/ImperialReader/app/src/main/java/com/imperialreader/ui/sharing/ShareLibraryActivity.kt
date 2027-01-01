package com.imperialreader.ui.sharing

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.view.WindowManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.zxing.integration.android.IntentIntegrator
import com.imperialreader.R
import com.imperialreader.data.sharing.DuplicatePolicy
import com.imperialreader.data.sharing.LocalTransferClient
import com.imperialreader.data.sharing.LocalTransferDescriptor
import com.imperialreader.data.sharing.NearbyWifiTransfer
import com.imperialreader.data.sharing.ShareArchive
import com.imperialreader.data.sharing.ShareBundle
import com.imperialreader.data.sharing.ImportedShareArchive
import com.imperialreader.data.sharing.ShareImportOptions
import com.imperialreader.data.sharing.SharePackageManager
import com.imperialreader.data.sharing.SharePayloadCodec
import com.imperialreader.data.sharing.ShareRepository
import com.imperialreader.data.sharing.ShareOptions
import com.imperialreader.data.db.MangaEntity
import com.imperialreader.ui.theme.ThemedAppCompatActivity
import com.imperialreader.util.app
import com.imperialreader.util.dp
import com.imperialreader.util.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume

class ShareLibraryActivity : ThemedAppCompatActivity() {
    private var cameraPermissionRequested: Boolean
        get() = getPreferences(MODE_PRIVATE).getBoolean(KEY_CAMERA_PERMISSION_REQUESTED, false)
        set(value) = getPreferences(MODE_PRIVATE).edit()
            .putBoolean(KEY_CAMERA_PERMISSION_REQUESTED, value)
            .apply()

    private lateinit var entriesAdapter: ShareEntryAdapter
    private lateinit var selectedCount: TextView
    private lateinit var estimatedSize: TextView
    private lateinit var searchField: EditText
    private var entries: List<MangaEntity> = emptyList()
    private val selectedIds = linkedSetOf<Long>()
    private val categoryFilter = linkedSetOf<Long>()
    private var excludeCategories = false
    private var estimateJob: Job? = null
    private var pendingLocalCode: String? = null

    private val importPackage = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) lifecycleScope.launch { receivePackage(uri) }
    }

    private val requestCameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                launchQrScanner()
            } else {
                showCameraPermissionDenied(
                    permanentlyDenied = !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
                )
            }
        }

    private val requestNearbyPermission =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val code = pendingLocalCode
            pendingLocalCode = null
            if (result.values.all { it } && code != null) {
                lifecycleScope.launch { receiveLocal(code) }
            } else {
                toast("Nearby Wi-Fi permission was denied. Allow it to join the sender's hotspot.")
            }
        }

    private val qrScan = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val intentResult = IntentIntegrator.parseActivityResult(result.resultCode, result.data)
        val contents = intentResult?.contents ?: return@registerForActivityResult
        lifecycleScope.launch {
            try {
                if (LocalTransferDescriptor.isTransferCode(contents)) receiveLocal(contents)
                else showImportPreview(SharePayloadCodec.decodeManualCodes(contents), emptyMap())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("Could not read QR code: ${e.message}")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_share_library)
        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }
        selectedCount = findViewById(R.id.selectedCount)
        estimatedSize = findViewById(R.id.estimatedSize)
        searchField = findViewById(R.id.shareSearch)
        entriesAdapter = ShareEntryAdapter(
            onToggle = { item -> toggleSelection(item.id) },
            onOpen = { selectEntry(item = it) }
        )
        findViewById<RecyclerView>(R.id.shareEntries).apply {
            layoutManager = GridLayoutManager(this@ShareLibraryActivity, app.prefs.libraryColumns.coerceIn(2, 4))
            adapter = entriesAdapter
        }
        findViewById<Button>(R.id.btnSelectAll).setOnClickListener {
            val visible = filteredEntries()
            if (visible.isNotEmpty() && visible.all { it.id in selectedIds }) {
                visible.forEach { selectedIds.remove(it.id) }
            } else {
                visible.forEach { selectedIds += it.id }
            }
            renderEntries()
            refreshEstimatedSize()
        }
        findViewById<Button>(R.id.btnCategory).setOnClickListener { chooseCategory() }
        findViewById<Button>(R.id.btnSendLibrary).setOnClickListener { sendSelected() }
        findViewById<Button>(R.id.btnReceiveLibrary).setOnClickListener { showReceiveOptions() }
        searchField.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = renderEntries()
            override fun afterTextChanged(s: Editable?) = Unit
        })
        loadEntries()
    }

    private fun loadEntries() {
        lifecycleScope.launch {
            try {
                entries = withContext(Dispatchers.IO) { app.db.mangaDao().getFavoritesList() }
                selectedIds.retainAll(entries.mapTo(HashSet()) { it.id })
                renderEntries()
                refreshEstimatedSize()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("Could not load library: ${e.message}")
            }
        }
    }

    private fun filteredEntries(): List<MangaEntity> {
        val query = searchField.text.toString().trim()
        return entries.filter { manga ->
            (categoryFilter.isEmpty() || (manga.categoryId in categoryFilter) != excludeCategories) &&
                (query.isBlank() || manga.title.contains(query, ignoreCase = true) ||
                    manga.author.orEmpty().contains(query, ignoreCase = true) ||
                    manga.source.contains(query, ignoreCase = true))
        }
    }

    private fun renderEntries() {
        if (!::entriesAdapter.isInitialized) return
        val filtered = filteredEntries()
        entriesAdapter.submitList(filtered.map { ShareEntryAdapter.Item(it, it.id in selectedIds) })
        selectedCount.text = "${selectedIds.size} selected"
    }

    private fun toggleSelection(id: Long) {
        if (!selectedIds.add(id)) selectedIds.remove(id)
        renderEntries()
        refreshEstimatedSize()
    }

    private fun refreshEstimatedSize() {
        val ids = selectedIds.toSet()
        estimateJob?.cancel()
        if (ids.isEmpty()) {
            estimatedSize.text = "Estimated metadata size: 0 KB · Downloaded files are excluded by default"
            return
        }
        estimatedSize.text = "Estimating metadata size…"
        estimateJob = lifecycleScope.launch {
            delay(250)
            try {
                val size = withContext(Dispatchers.IO) {
                    val bundle = ShareRepository.createBundle(this@ShareLibraryActivity, ids)
                    withContext(Dispatchers.Default) { SharePayloadCodec.toJson(bundle).size }
                }
                if (ids == selectedIds) {
                    estimatedSize.text =
                        "Estimated metadata size: ${(size + 1023) / 1024} KB · Downloaded files are excluded by default"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (ids == selectedIds) estimatedSize.text = "Could not estimate transfer size: ${e.message}"
            }
        }
    }

    private fun selectEntry(item: MangaEntity) {
        val options = arrayOf("Select entry", "Share entry")
        MaterialAlertDialogBuilder(this)
            .setTitle(item.title)
            .setItems(options) { _, which ->
                if (which == 0) toggleSelection(item.id)
                else ShareEntryActions.showSaved(this, item)
            }
            .show()
    }

    private fun chooseCategory() {
        lifecycleScope.launch {
            val categories = app.db.categoryDao().getAll()
            val ids = listOf(0L) + categories.map { it.id }
            val names = (listOf("Uncategorized") + categories.map { it.name }).toTypedArray()
            val checked = BooleanArray(ids.size) { ids[it] in categoryFilter }
            fun apply(exclude: Boolean) {
                categoryFilter.clear()
                ids.forEachIndexed { i, id -> if (checked[i]) categoryFilter += id }
                excludeCategories = exclude && categoryFilter.isNotEmpty()
                renderEntries()
            }
            MaterialAlertDialogBuilder(this@ShareLibraryActivity)
                .setTitle("Filter by categories")
                .setMultiChoiceItems(names, checked) { _, which, isChecked -> checked[which] = isChecked }
                .setPositiveButton("Only selected") { _, _ -> apply(exclude = false) }
                .setNeutralButton("Exclude selected") { _, _ -> apply(exclude = true) }
                .setNegativeButton("Clear") { _, _ ->
                    categoryFilter.clear()
                    excludeCategories = false
                    renderEntries()
                }
                .show()
        }
    }

    private fun sendSelected() {
        if (selectedIds.isEmpty()) {
            toast("Select at least one library entry")
            return
        }
        val progress = CheckBox(this).apply { text = "Include reading progress"; isChecked = true }
        val bookmarks = CheckBox(this).apply { text = "Include bookmarks"; isChecked = true }
        val history = CheckBox(this).apply { text = "Include reading history"; isChecked = true }
        val settings = CheckBox(this).apply { text = "Include application settings and theme"; isChecked = false }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), 0)
            addView(TextView(this@ShareLibraryActivity).apply {
                text = "${selectedIds.size} entries selected. Downloaded files remain excluded unless selected in the next step."
            })
            listOf(progress, bookmarks, history, settings).forEach { addView(it) }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Export preview and options")
            .setView(content)
            .setPositiveButton("Choose sharing method") { _, _ ->
                val options = ShareOptions(
                    includeProgress = progress.isChecked,
                    includeBookmarks = bookmarks.isChecked,
                    includeHistory = history.isChecked,
                    includeSettings = settings.isChecked
                )
                prepareShare(options)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun prepareShare(options: ShareOptions) {
        val actions = arrayOf(
            "Android share sheet (metadata)",
            "Generate QR code",
            "Copy manual sharing code",
            "Send to another device",
            "Export portable package"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("Share ${selectedIds.size} entries")
            .setItems(actions) { _, which ->
                lifecycleScope.launch {
                    try {
                        val bundle = ShareRepository.createBundle(
                            this@ShareLibraryActivity,
                            selectedIds.toSet(),
                            options
                        )
                        when (which) {
                            0 -> ShareEntryActions.shareBundleText(
                                this@ShareLibraryActivity,
                                bundle,
                                "Imperial Reader library (${bundle.entries.size} entries)"
                            )
                            1 -> ShareEntryActions.showQrDialog(
                                this@ShareLibraryActivity,
                                SharePayloadCodec.encodeManualCodes(bundle).singleOrNull()
                                    ?.takeIf(SharePayloadCodec::isQrSized)
                                    ?: throw IllegalStateException("This library is too large for one QR code; use local transfer or a package"),
                                "Scan this code to import ${bundle.entries.size} entries"
                            )
                            2 -> copyManualCode(bundle)
                            3 -> askIncludeDownloads { include ->
                                startLocalTransfer(bundle, include)
                            }
                            4 -> askIncludeDownloads { include ->
                                exportBundle(bundle, include)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        toast("Could not prepare share: ${e.message}")
                    }
                }
            }
            .show()
    }

    private fun copyManualCode(bundle: ShareBundle) {
        try {
            val codes = SharePayloadCodec.encodeManualCodes(bundle)
            val value = codes.joinToString("\n")
            val preview = TextView(this).apply {
                text = if (codes.size == 1) value else "${codes.size} parts\n\n$value"
                setTextIsSelectable(true)
                setPadding(dp(20), dp(12), dp(20), dp(12))
            }
            MaterialAlertDialogBuilder(this)
                .setTitle("Manual sharing code")
                .setView(preview)
                .setPositiveButton("Copy all parts") { _, _ ->
                    getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("Imperial Reader share code", value))
                    toast("Sharing code copied")
                }
                .setNegativeButton("Close", null)
                .show()
        } catch (e: Exception) {
            toast("Could not create sharing code: ${e.message}")
        }
    }

    private fun askIncludeDownloads(action: (Boolean) -> Unit) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Include downloaded files?")
            .setMessage("Downloads can be large. They are excluded by default.")
            .setNegativeButton("Metadata only") { _, _ -> action(false) }
            .setPositiveButton("Include downloads") { _, _ -> action(true) }
            .setNeutralButton("Cancel", null)
            .show()
    }

    private fun exportBundle(bundle: ShareBundle, includeDownloads: Boolean) {
        lifecycleScope.launch {
            try {
                val file = SharePackageManager.create(this@ShareLibraryActivity, bundle, includeDownloads)
                ShareEntryActions.sharePackage(this@ShareLibraryActivity, file)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("Could not create package: ${e.message}")
            }
        }
    }

    private fun startLocalTransfer(bundle: ShareBundle, includeDownloads: Boolean) {
        findViewById<TextView>(R.id.connectionStatus).text = "Preparing a temporary hotspot for the receiving device…"
        lifecycleScope.launch {
            try {
                val packageFile = SharePackageManager.create(this@ShareLibraryActivity, bundle, includeDownloads)
                try {
                    startActivity(
                        Intent(this@ShareLibraryActivity, LocalHotspotTransferActivity::class.java)
                            .putExtra(LocalHotspotTransferActivity.EXTRA_PACKAGE, packageFile.absolutePath)
                    )
                } catch (e: Exception) {
                    packageFile.delete()
                    throw e
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                findViewById<TextView>(R.id.connectionStatus).text =
                    "Could not prepare nearby transfer: ${e.message}"
                toast("Could not start nearby transfer: ${e.message}")
            }
        }
    }

    private fun showReceiveOptions() {
        findViewById<TextView>(R.id.connectionStatus).text =
            "Choose Scan QR to request Android to join a sender’s temporary hotspot."
        MaterialAlertDialogBuilder(this)
            .setTitle("Receive library")
            .setItems(arrayOf("Scan QR code", "Enter manual sharing code", "Import package")) { _, which ->
                when (which) {
                    0 -> scanQr()
                    1 -> enterManualCode()
                    2 -> importPackage.launch(arrayOf("*/*"))
                }
            }
            .show()
    }

    private fun scanQr() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            launchQrScanner()
            return
        }
        if (cameraPermissionRequested &&
            !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
        ) {
            showCameraPermissionDenied(permanentlyDenied = true)
            return
        }
        cameraPermissionRequested = true
        requestCameraPermission.launch(Manifest.permission.CAMERA)
    }

    private fun launchQrScanner() {
        val integrator = IntentIntegrator(this)
            .setCaptureActivity(QrCaptureActivity::class.java)
            .setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
            .setPrompt("Scan an Imperial Reader share QR code")
            .setBeepEnabled(false)
            .setOrientationLocked(false)
        try {
            qrScan.launch(integrator.createScanIntent())
        } catch (e: android.content.ActivityNotFoundException) {
            toast("QR scanner could not be opened. Enter a manual sharing code instead.")
        }
    }

    private fun showCameraPermissionDenied(permanentlyDenied: Boolean) {
        val message = if (permanentlyDenied) {
            "Camera access is disabled. You can enable it in app settings, or receive a transfer by entering a manual code or importing a package."
        } else {
            "Camera access is used only when scanning a QR code. You can try again or receive a transfer by entering a manual code or importing a package."
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Camera permission needed to scan")
            .setMessage(message)
            .setNegativeButton("Use manual code") { _, _ -> enterManualCode() }
            .setPositiveButton(if (permanentlyDenied) "Open settings" else "Try again") { _, _ ->
                if (permanentlyDenied) {
                    try {
                        startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                                .setData(Uri.fromParts("package", packageName, null))
                        )
                    } catch (e: android.content.ActivityNotFoundException) {
                        toast("Could not open app settings. Manual code entry is still available.")
                    }
                } else {
                    scanQr()
                }
            }
        if (!permanentlyDenied) {
            dialog.setNeutralButton("Cancel", null)
        }
        dialog.show()
    }

    private fun enterManualCode() {
        val input = TextInputEditText(this).apply {
            hint = "Paste all code parts"
            minLines = 4
            maxLines = 10
            gravity = Gravity.TOP
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Manual sharing code")
            .setView(input)
            .setPositiveButton("Validate", null)
            .setNegativeButton("Cancel", null)
            .create().also { dialog ->
                dialog.setOnShowListener {
                    dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        lifecycleScope.launch {
                            try {
                                val code = input.text?.toString().orEmpty()
                                if (LocalTransferDescriptor.isTransferCode(code)) receiveLocal(code)
                                else showImportPreview(SharePayloadCodec.decodeManualCodes(code), emptyMap())
                                dialog.dismiss()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                input.error = e.message ?: "Invalid code"
                            }
                        }
                    }
                }
            }.show()
    }

    private suspend fun receiveLocal(code: String) {
        val descriptor = LocalTransferDescriptor.fromCode(code)
        val joiningHotspot = descriptor.transport == LocalTransferDescriptor.TRANSPORT_HOTSPOT
        if (joiningHotspot) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                toast("Joining a temporary hotspot requires Android 10 or newer. Use the same Wi-Fi network instead.")
                return
            }
            val permissions = NearbyWifiTransfer.requiredPermissions()
            if (permissions.any {
                    ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
                }
            ) {
                pendingLocalCode = code
                requestNearbyPermission.launch(permissions)
                return
            }
            if (!confirmHotspotJoin()) return
        }
        val output = File(cacheDir, "share/incoming-${System.currentTimeMillis()}.irshare")
        val progressPanel = TransferProgressPanel(
            this,
            if (joiningHotspot) "Joining sender’s temporary hotspot…" else "Connecting to sender…"
        )
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Receiving library")
            .setView(progressPanel.view)
            .setNegativeButton("Cancel", null)
            .create()
        dialog.show()
        dialog.setCanceledOnTouchOutside(false)
        dialog.setCancelable(false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val job = currentCoroutineContext()[kotlinx.coroutines.Job]
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            job?.cancel()
        }
        var binding: AutoCloseable? = null
        var receiverConnected = false
        try {
            if (joiningHotspot) {
                findViewById<TextView>(R.id.connectionStatus).text =
                    "Requesting Android to join the sender’s temporary hotspot…"
                binding = NearbyWifiTransfer.joinHotspot(this, descriptor)
                findViewById<TextView>(R.id.connectionStatus).text = "Connected to the sender. Receiving library…"
                findViewById<com.imperialreader.ui.common.ShootingStarView>(R.id.shootingStar).play()
                progressPanel.setStatus("Connected. Waiting for sender…")
            }
            LocalTransferClient.receive(descriptor, output) { received, total ->
                runOnUiThread {
                    if (!receiverConnected) {
                        receiverConnected = true
                        progressPanel.setConnected()
                    }
                    progressPanel.setProgress(received, total)
                }
            }
            dialog.dismiss()
            receivePackage(Uri.fromFile(output))
        } catch (e: CancellationException) {
            output.delete()
            throw e
        } catch (e: Exception) {
            output.delete()
            toast("Transfer failed: ${e.message}")
        } finally {
            binding?.close()
            if (!isFinishing) {
                findViewById<TextView>(R.id.connectionStatus).text =
                    "Send starts a temporary hotspot. Receive scans the sender’s QR and asks Android to join."
            }
            dialog.dismiss()
            output.delete()
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private suspend fun confirmHotspotJoin(): Boolean =
        suspendCancellableCoroutine { continuation ->
            val dialog = MaterialAlertDialogBuilder(this)
                .setTitle("Join sender's temporary hotspot?")
                .setMessage(
                    "Android will connect to the sender's temporary Wi-Fi network for this transfer. " +
                        "Your internet connection may be unavailable until the transfer ends or is cancelled."
                )
                .setPositiveButton("Continue") { _, _ ->
                    if (continuation.isActive) continuation.resume(true)
                }
                .setNegativeButton("Cancel") { _, _ ->
                    if (continuation.isActive) continuation.resume(false)
                }
                .setOnCancelListener {
                    if (continuation.isActive) continuation.resume(false)
                }
                .create()
            continuation.invokeOnCancellation { dialog.dismiss() }
            dialog.show()
        }

    private suspend fun receivePackage(uri: Uri) {
        val file = File(cacheDir, "share/import-${System.currentTimeMillis()}.irshare")
        var archive: ImportedShareArchive? = null
        try {
            val input = contentResolver.openInputStream(uri) ?: throw IllegalStateException("Cannot read selected package")
            withContext(Dispatchers.IO) {
                input.use { source ->
                    file.parentFile?.mkdirs()
                    file.outputStream().use { out ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            val count = source.read(buffer)
                            if (count < 0) break
                            out.write(buffer, 0, count)
                        }
                    }
                }
            }
            val parsed = withContext(Dispatchers.IO) {
                SharePackageManager.read(file, File(cacheDir, "share/extracted-${System.currentTimeMillis()}"))
            }
            archive = parsed
            file.delete()
            showImportPreview(parsed.bundle, parsed.mediaFiles, parsed)
        } catch (e: CancellationException) {
            archive?.close()
            file.delete()
            throw e
        } catch (e: Exception) {
            archive?.close()
            file.delete()
            toast("Could not import package: ${e.message}")
        }
    }

    private fun showImportPreview(
        bundle: ShareBundle,
        mediaFiles: Map<String, File>,
        archive: AutoCloseable? = null
    ) {
        val categories = bundle.categories.joinToString { it.name }.ifBlank { "None" }
        val progressCount = bundle.entries.sumOf { entry -> entry.chapters.count { it.read || it.lastPageRead > 0 } }
        val bookmarkCount = bundle.entries.sumOf { entry -> entry.chapters.count { it.bookmark } }
        val historyCount = bundle.entries.sumOf { entry -> entry.chapters.count { it.lastRead != null } }
        val mediaAvailable = bundle.media.isNotEmpty() &&
            bundle.media.all { it.path in mediaFiles }
        val message = buildString {
            append("Entries: ${bundle.entries.size}\nCategories: $categories")
            append("\nReading progress records: $progressCount")
            append("\nBookmarks: $bookmarkCount\nHistory records: $historyCount")
            append("\nDownloaded files: ${if (mediaAvailable) bundle.media.size else "not included"}")
            if (mediaAvailable) {
                append("\nDestination: ${app.storage.displayPath()} (downloads/; local entries use local/)")
            }
            append("\nSettings and themes: ${if (bundle.settings == null) "not included" else "available (opt-in)"}")
        }
        val importEntries = CheckBox(this).apply { text = "Import entries"; isChecked = true }
        val importProgress = CheckBox(this).apply { text = "Merge reading progress"; isChecked = true }
        val importBookmarks = CheckBox(this).apply { text = "Merge bookmarks"; isChecked = true }
        val importHistory = CheckBox(this).apply { text = "Merge reading history"; isChecked = true }
        val importCategories = CheckBox(this).apply { text = "Import categories"; isChecked = true }
        val importSettings = CheckBox(this).apply { text = "Apply settings and theme (explicit opt-in)" }
        val importDownloads = CheckBox(this).apply {
            text = "Save downloaded files to the configured ImperialReader storage folder (${bundle.media.size})"
            isChecked = mediaAvailable
            isEnabled = mediaAvailable
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), 0)
            addView(TextView(this@ShareLibraryActivity).apply { text = message })
            listOf(importEntries, importCategories, importProgress, importBookmarks, importHistory, importDownloads)
                .forEach { addView(it) }
            importSettings.isEnabled = bundle.settings != null
            addView(importSettings)
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Review import")
            .setView(content)
            .setPositiveButton("Import", null)
            .setNegativeButton("Cancel", null)
            .create()
        var importJob: Job? = null
        dialog.setOnShowListener {
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val policies = arrayOf("Skip duplicates", "Merge progress and metadata", "Update metadata and progress")
                MaterialAlertDialogBuilder(this)
                    .setTitle("When an entry already exists")
                    .setSingleChoiceItems(policies, 1, null)
                    .setPositiveButton("Continue") { policyDialog, _ ->
                        val chosen = (policyDialog as? androidx.appcompat.app.AlertDialog)?.listView?.checkedItemPosition ?: 1
                        dialog.setCancelable(false)
                        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE).isEnabled = false
                        importJob = lifecycleScope.launch {
                            try {
                                val result = ShareRepository.importBundle(
                                    this@ShareLibraryActivity,
                                    bundle,
                                    ShareImportOptions(
                                        duplicatePolicy = when (chosen) {
                                            0 -> DuplicatePolicy.SKIP
                                            2 -> DuplicatePolicy.UPDATE_METADATA
                                            else -> DuplicatePolicy.MERGE_PROGRESS
                                        },
                                        importEntries = importEntries.isChecked,
                                        importCategories = importCategories.isChecked,
                                        importProgress = importProgress.isChecked,
                                        importBookmarks = importBookmarks.isChecked,
                                        importHistory = importHistory.isChecked,
                                        applySettings = importSettings.isChecked,
                                        importDownloadedContent = importDownloads.isChecked
                                    ),
                                    mediaFiles
                                )
                                archive?.close()
                                dialog.dismiss()
                                toast(
                                    "Imported ${result.added}, merged ${result.merged}, skipped ${result.skipped}; " +
                                        "restored ${result.downloadedChapters} downloaded chapters"
                                )
                                if (result.downloadWarnings.isNotEmpty()) {
                                    MaterialAlertDialogBuilder(this@ShareLibraryActivity)
                                        .setTitle("Some downloads were not restored")
                                        .setMessage(result.downloadWarnings.take(10).joinToString("\n"))
                                        .setPositiveButton("OK", null)
                                        .show()
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                toast("Import failed: ${e.message}")
                                if (dialog.isShowing) {
                                    dialog.setCancelable(true)
                                    dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE).isEnabled = true
                                }
                            }
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
        dialog.setOnDismissListener {
            val job = importJob
            if (job?.isActive == true) job.invokeOnCompletion { archive?.close() }
            else archive?.close()
        }
        dialog.show()
    }

    private companion object {
        const val KEY_CAMERA_PERMISSION_REQUESTED = "camera_permission_requested"
    }
}
