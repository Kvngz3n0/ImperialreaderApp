package com.imperialreader.ui.details

import android.content.Context
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.imperialreader.data.db.MangaEntity
import com.imperialreader.data.repo.MigrationCleanup
import com.imperialreader.data.repo.IncompleteMigrationException
import com.imperialreader.data.repo.MigrationDownloads
import com.imperialreader.util.app
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal fun showMigrationDownloadChoice(
    context: Context,
    onSelected: (MigrationDownloads) -> Unit
) {
    MaterialAlertDialogBuilder(context)
        .setTitle("Previously downloaded chapters")
        .setMessage("After successful migration, delete or keep downloads from the original source? If deletion is interrupted, already-deleted files cannot be restored; retry cleanup.")
        .setPositiveButton("Delete downloads") { _, _ -> onSelected(MigrationDownloads.DELETE) }
        .setNeutralButton("Keep downloads") { _, _ -> onSelected(MigrationDownloads.KEEP) }
        .setNegativeButton("Cancel", null)
        .show()
}

internal fun showMigrationCleanupRetry(
    activity: AppCompatActivity,
    original: MangaEntity,
    destinationId: Long,
    downloads: MigrationDownloads,
    message: String,
    onSuccess: () -> Unit
) {
    MaterialAlertDialogBuilder(activity)
        .setTitle("Migration incomplete")
        .setMessage("$message\n\nThe destination is saved. Retry cleanup without downloading the chapter list again.")
        .setPositiveButton("Retry cleanup") { _, _ ->
            activity.lifecycleScope.launch {
                try {
                    MigrationCleanup(activity.app).retryCleanup(original, destinationId, downloads)
                    onSuccess()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IncompleteMigrationException) {
                    MaterialAlertDialogBuilder(activity)
                        .setTitle("Migration incomplete")
                        .setMessage("${e.message}\n\nReview the chapter match and retry migration.")
                        .setPositiveButton("OK", null)
                        .show()
                } catch (e: Exception) {
                    showMigrationCleanupRetry(activity, original, destinationId, downloads, e.message ?: "Cleanup failed", onSuccess)
                }
            }
        }
        .setNegativeButton("Close", null)
        .show()
}
