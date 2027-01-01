package com.imperialreader.data

import androidx.preference.PreferenceManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AppPrefsLibrarySettingsTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun clearPreferences() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
    }

    @Test
    fun librarySettingsHaveSafeDefaultsAndReadSavedValues() {
        val prefs = AppPrefs(context)
        assertFalse(prefs.libraryListView)
        assertFalse(prefs.perCategoryRefresh)

        prefs.sp.edit()
            .putString("library_layout", "list")
            .putBoolean("per_category_refresh", true)
            .commit()

        assertTrue(prefs.libraryListView)
        assertTrue(prefs.perCategoryRefresh)
    }
}
