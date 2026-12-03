package com.imperialreader.ui.more

import android.graphics.Color
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.card.MaterialCardView
import com.imperialreader.App
import com.imperialreader.R
import com.imperialreader.data.db.CategoryEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = App::class)
class CategoryEditorStyleUiTest {
    private fun waitFor(diagnostic: () -> String = { "" }, condition: () -> Boolean) {
        repeat(200) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        }
        assertTrue("Timed out waiting for category editor. ${diagnostic()}", condition())
    }

    private fun descendants(view: View): List<View> =
        listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    @Test
    fun creatingCategoryKeepsDefaultNameStyle() {
        val app = RuntimeEnvironment.getApplication() as App
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val activity = controller.get()
        val settings = activity.supportFragmentManager.fragments.filterIsInstance<SettingsActivity.SettingsFragment>().single()
        settings.findPreference<Preference>("manage_categories")!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val editor = activity.supportFragmentManager.fragments.filterIsInstance<CategoryManagementFragment>().single()
        waitFor { editor.view != null }
        descendants(requireNotNull(editor.view)).filterIsInstance<MaterialButton>()
            .first { it.text.toString() == "Add category" }.performClick()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val name = "Created-${System.currentTimeMillis()}"
        dialog.findViewById<EditText>(R.id.category_name_input)!!.setText(name)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        waitFor(
            diagnostic = {
                "categories=${runBlocking { app.db.categoryDao().getAll() }}; dialogShowing=${dialog.isShowing}; inputError=${dialog.findViewById<EditText>(R.id.category_name_input)?.error}"
            }
        ) { runBlocking { app.db.categoryDao().getAll().any { it.name == name } } }
        val created = runBlocking { app.db.categoryDao().getAll().single { it.name == name } }
        assertEquals(null, created.nameColor)
        assertEquals("system", created.nameFont)
        assertEquals(400, created.nameWeight)
        assertFalse(created.nameItalic)
        runBlocking { app.db.categoryDao().delete(created.id) }
        controller.pause().stop().destroy()
    }

    @Test
    fun categoryStyleCanBePreviewedAppliedResetAndPersistsAcrossEditorRecreation() {
        val app = RuntimeEnvironment.getApplication() as App
        val name = "Style-${System.currentTimeMillis()}"
        val id = runBlocking { app.db.categoryDao().insert(CategoryEntity(name = name, sortOrder = 0)) }
        var controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        var activity = controller.get()
        val settings = activity.supportFragmentManager.fragments.filterIsInstance<SettingsActivity.SettingsFragment>().single()
        settings.findPreference<Preference>("manage_categories")!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        var editor = activity.supportFragmentManager.fragments.filterIsInstance<CategoryManagementFragment>().single()
        waitFor { editor.view != null }
        waitFor { runBlocking { app.db.categoryDao().getAll().any { it.id == id } } }
        val created = runBlocking { app.db.categoryDao().getAll().single { it.id == id } }
        assertEquals(null, created.nameColor)
        assertEquals("system", created.nameFont)
        assertEquals(400, created.nameWeight)
        assertFalse(created.nameItalic)

        fun openStyle(): AlertDialog {
            waitFor {
                descendants(requireNotNull(editor.view)).filterIsInstance<TextView>().any { it.text.toString() == name }
            }
            val title = descendants(requireNotNull(editor.view)).filterIsInstance<TextView>().first { it.text.toString() == name }
            var row: View = title
            while (row !is MaterialCardView) row = row.parent as View
            descendants(row).filterIsInstance<MaterialButton>().first { it.text.toString() == "Style" }.performClick()
            return ShadowDialog.getLatestDialog() as AlertDialog
        }
        var style = openStyle()
        val preview = style.findViewById<TextView>(R.id.category_style_preview)!!
        style.findViewById<MaterialButton>(R.id.category_style_custom_color)!!.performClick()
        val picker = ShadowDialog.getLatestDialog() as AlertDialog
        picker.findViewById<android.widget.SeekBar>(R.id.category_color_picker_red)!!.progress = 26
        picker.findViewById<android.widget.SeekBar>(R.id.category_color_picker_green)!!.progress = 123
        picker.findViewById<android.widget.SeekBar>(R.id.category_color_picker_blue)!!.progress = 206
        assertEquals(Color.rgb(26, 123, 206), picker.findViewById<TextView>(R.id.category_color_picker_preview)!!.tag)
        picker.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        assertEquals(Color.rgb(26, 123, 206), preview.currentTextColor)
        style.findViewById<EditText>(R.id.category_style_hex)!!.setText("#1976D2")
        assertEquals(Color.rgb(25, 118, 210), preview.currentTextColor)
        val fontGrid = style.findViewById<ViewGroup>(R.id.category_style_fonts)!!
        descendants(fontGrid).filterIsInstance<MaterialButton>().first { it.text.toString() == "Serif" }.performClick()
        descendants(fontGrid).filterIsInstance<MaterialButton>().first { it.text.toString() == "Bold display" }.performClick()
        style.findViewById<MaterialButtonToggleGroup>(R.id.category_style_weights)!!
            .let { group -> descendants(group).filterIsInstance<MaterialButton>().first { it.text.toString() == "Bold" }.performClick() }
        style.findViewById<android.widget.CheckBox>(R.id.category_style_italic)!!.performClick()
        val previewStyle = preview.tag as CategoryNameStyle
        assertEquals(700, previewStyle.weight)
        assertTrue(previewStyle.italic)
        assertEquals(700, preview.typeface.style)
        val blue = style.findViewById<View>(R.id.category_style_blue_swatch)!!
        blue.performClick()
        assertEquals(Color.rgb(25, 118, 210), preview.currentTextColor)
        style.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        waitFor(
            diagnostic = { "Saved row=${runBlocking { app.db.categoryDao().getAll().single { it.id == created.id } }}; dialogShowing=${style.isShowing}" }
        ) { runBlocking { app.db.categoryDao().getAll().single { it.id == created.id }.nameWeight == 700 } }
        var saved = runBlocking { app.db.categoryDao().getAll().single { it.id == created.id } }
        assertEquals(Color.rgb(25, 118, 210), saved.nameColor)
        assertEquals("display", saved.nameFont)
        assertTrue(saved.nameItalic)

        val otherId = runBlocking { app.db.categoryDao().insert(CategoryEntity(name = "$name-other", sortOrder = created.sortOrder + 1)) }
        controller = controller.recreate()
        activity = controller.get()
        editor = activity.supportFragmentManager.fragments.filterIsInstance<CategoryManagementFragment>().single()
        waitFor {
            runBlocking {
                app.db.categoryDao().getAll().single { it.id == created.id }.nameColor == Color.rgb(25, 118, 210) &&
                    app.db.categoryDao().getAll().single { it.id == otherId }.nameColor == null
            }
        }
        style = openStyle()
        style.getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        assertFalse(style.findViewById<TextView>(R.id.category_style_preview)!!.typeface.isBold)
        style.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        waitFor { runBlocking { app.db.categoryDao().getAll().single { it.id == created.id }.nameFont == "system" } }
        saved = runBlocking { app.db.categoryDao().getAll().single { it.id == created.id } }
        assertEquals(null, saved.nameColor)
        assertEquals(400, saved.nameWeight)
        assertFalse(saved.nameItalic)
        assertEquals(null, saved.customFontUri)
        assertEquals(null, runBlocking { app.db.categoryDao().getAll().single { it.id == otherId }.nameColor })

        style = openStyle()
        style.findViewById<EditText>(R.id.category_style_hex)!!.setText("#FF0000")
        style.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        assertEquals(
            null,
            runBlocking { app.db.categoryDao().getAll().single { it.id == created.id }.nameColor }
        )

        controller.pause().stop().destroy()
        runBlocking {
            app.db.categoryDao().delete(created.id)
            app.db.categoryDao().delete(otherId)
        }
    }
}
