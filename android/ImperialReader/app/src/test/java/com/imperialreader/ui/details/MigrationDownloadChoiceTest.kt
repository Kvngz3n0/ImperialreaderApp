package com.imperialreader.ui.details

import android.content.DialogInterface
import android.os.Looper
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.imperialreader.R
import com.imperialreader.data.repo.MigrationDownloads
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MigrationDownloadChoiceTest {
    @Test
    fun choosingDeleteKeepOrCancelOnlyStartsTheSelectedAction() {
        val controller = Robolectric.buildActivity(AppCompatActivity::class.java)
        controller.get().setTheme(R.style.Theme_Imperial)
        val activity = controller.setup().get()
        var selected: MigrationDownloads? = null
        fun choose(button: Int) {
            showMigrationDownloadChoice(activity) { selected = it }
            (ShadowDialog.getLatestDialog() as AlertDialog).getButton(button).performClick()
            shadowOf(Looper.getMainLooper()).idle()
        }
        choose(DialogInterface.BUTTON_POSITIVE)
        assertEquals(MigrationDownloads.DELETE, selected)
        selected = null
        choose(DialogInterface.BUTTON_NEUTRAL)
        assertEquals(MigrationDownloads.KEEP, selected)
        selected = null
        choose(DialogInterface.BUTTON_NEGATIVE)
        assertNull(selected)
        controller.destroy()
    }
}
