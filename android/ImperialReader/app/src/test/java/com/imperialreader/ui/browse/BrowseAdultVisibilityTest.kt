package com.imperialreader.ui.browse

import android.os.Looper
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.tabs.TabLayout
import com.imperialreader.App
import com.imperialreader.R
import com.imperialreader.data.AppPrefs
import com.imperialreader.data.db.ChapterEntity
import com.imperialreader.data.db.MangaEntity
import com.imperialreader.ui.main.MainActivity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = App::class)
class BrowseAdultVisibilityTest {
    private lateinit var app: App
    private var oldAdult = false
    private var hadAdult = false
    private var oldDisabled = emptySet<String>()
    private var oldStorageUri: String? = null

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication() as App
        hadAdult = app.prefs.sp.contains(AppPrefs.SHOW_NSFW_EXT)
        oldAdult = app.prefs.showNsfwExtensions
        oldDisabled = app.prefs.disabledSources
        oldStorageUri = app.prefs.storageUri
        app.prefs.storageUri = null
        app.prefs.disabledSources = app.sources.all().map { it.id }.toSet()
        adult(false)
    }

    @After
    fun tearDown() {
        app.prefs.disabledSources = oldDisabled
        app.prefs.storageUri = oldStorageUri
        app.prefs.sp.edit().apply {
            if (hadAdult) putBoolean(AppPrefs.SHOW_NSFW_EXT, oldAdult)
            else remove(AppPrefs.SHOW_NSFW_EXT)
        }.commit()
    }

    private fun adult(enabled: Boolean) {
        app.prefs.sp.edit().putBoolean(AppPrefs.SHOW_NSFW_EXT, enabled).commit()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun openBrowse(activity: MainActivity): BrowseFragment {
        activity.findViewById<BottomNavigationView>(R.id.nav).selectedItemId = R.id.nav_browse
        shadowOf(Looper.getMainLooper()).idle()
        return activity.supportFragmentManager.findFragmentByTag(R.id.nav_browse.toString()) as BrowseFragment
    }

    private fun tabs(fragment: BrowseFragment): TabLayout = requireView(fragment).findViewById(R.id.tabs)
    private fun pager(fragment: BrowseFragment): ViewPager2 = requireView(fragment).findViewById(R.id.pager)
    private fun requireView(fragment: BrowseFragment) = requireNotNull(fragment.view)
    private fun labels(tabs: TabLayout) = (0 until tabs.tabCount).map { tabs.getTabAt(it)?.text.toString() }

    @Test
    fun togglingAdultUpdatesTabsAndPreservesValidSelection() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val browse = openBrowse(controller.get())
        val tabLayout = tabs(browse)
        val pager = pager(browse)
        assertEquals(listOf("LATEST", "NOVELS", "MEDIA"), labels(tabLayout))
        assertEquals(3, pager.adapter?.itemCount)
        pager.setCurrentItem(1, false)
        adult(true)
        assertEquals(listOf("LATEST", "NOVELS", "MEDIA", "ADULT"), labels(tabLayout))
        assertEquals(1, pager.currentItem)
        pager.setCurrentItem(3, false)
        adult(false)
        assertEquals(listOf("LATEST", "NOVELS", "MEDIA"), labels(tabLayout))
        assertEquals(3, pager.adapter?.itemCount)
        assertEquals(0, pager.currentItem)
        assertEquals(0, tabLayout.selectedTabPosition)
        assertFalse(requireNotNull(pager.adapter).let { it as androidx.viewpager2.adapter.FragmentStateAdapter }.containsItem(3))
        controller.pause().stop().destroy()
    }

    @Test
    fun collapsedBarFollowsPagerAndExpandedSelection() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val browse = openBrowse(controller.get())
        val root = requireView(browse)
        val title = root.findViewById<View>(R.id.categoryTitle)
        val text = root.findViewById<TextView>(R.id.categoryTitleText)
        val tabs = tabs(browse)
        val pager = pager(browse)
        assertEquals(View.VISIBLE, title.visibility)
        assertEquals(View.INVISIBLE, tabs.visibility)
        assertEquals("LATEST", text.text.toString())
        pager.setCurrentItem(1, false)
        assertEquals("NOVELS", text.text.toString())
        assertEquals(View.INVISIBLE, tabs.visibility)
        pager.setCurrentItem(2, false)
        assertEquals("MEDIA", text.text.toString())
        title.performClick()
        assertEquals(View.VISIBLE, tabs.visibility)
        assertEquals(View.INVISIBLE, title.visibility)
        tabs.getTabAt(0)!!.select()
        assertEquals(0, pager.currentItem)
        assertEquals("LATEST", text.text.toString())
        assertEquals(View.VISIBLE, title.visibility)
        assertEquals(View.INVISIBLE, tabs.visibility)
        adult(true)
        pager.setCurrentItem(3, false)
        assertEquals("ADULT", text.text.toString())
        adult(false)
        assertEquals("LATEST", text.text.toString())
        controller.pause().stop().destroy()
    }

    @Test
    fun settingChangesWhileAwayAndRecreationRestoreValidSelection() {
        var controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        var activity = controller.get()
        var browse = openBrowse(activity)
        val nav = activity.findViewById<BottomNavigationView>(R.id.nav)
        pager(browse).setCurrentItem(2, false)
        nav.selectedItemId = R.id.nav_library
        controller.pause().stop()
        adult(true)
        controller.restart().start().resume().visible()
        browse = openBrowse(activity)
        assertEquals(4, tabs(browse).tabCount)
        assertEquals(2, pager(browse).currentItem)
        pager(browse).setCurrentItem(3, false)
        controller = controller.recreate()
        activity = controller.get()
        browse = openBrowse(activity)
        assertEquals(4, tabs(browse).tabCount)
        assertEquals(3, pager(browse).currentItem)
        adult(false)
        controller = controller.recreate()
        activity = controller.get()
        browse = openBrowse(activity)
        assertEquals(listOf("LATEST", "NOVELS", "MEDIA"), labels(tabs(browse)))
        assertTrue(pager(browse).currentItem in 0..2)
        controller.pause().stop().destroy()
    }

    @Test
    fun restoredAdultSelectionIsDiscardedWhenSettingChangedWhileStopped() {
        adult(true)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val browse = openBrowse(controller.get())
        pager(browse).setCurrentItem(3, false)
        val state = Bundle()
        controller.saveInstanceState(state).pause().stop().destroy()
        adult(false)
        val restored = Robolectric.buildActivity(MainActivity::class.java).create(state).start().resume().visible()
        val restoredBrowse = openBrowse(restored.get())
        assertEquals(listOf("LATEST", "NOVELS", "MEDIA"), labels(tabs(restoredBrowse)))
        assertTrue(pager(restoredBrowse).currentItem in 0..2)
        assertEquals(pager(restoredBrowse).currentItem, tabs(restoredBrowse).selectedTabPosition)
        assertFalse((pager(restoredBrowse).adapter as androidx.viewpager2.adapter.FragmentStateAdapter).containsItem(3))
        restored.pause().stop().destroy()
    }

    @Test
    fun togglingVisibilityDoesNotModifyAdultLibraryOrDownloads() = runBlocking {
        val name = "adult-test-${UUID.randomUUID()}"
        val id = app.db.mangaDao().insert(MangaEntity(source = "pawchive_pw", url = name, title = name, favorite = true))
        val entry = requireNotNull(app.db.mangaDao().getById(id))
        app.db.chapterDao().insertAll(listOf(ChapterEntity(mangaId = id, url = "post", name = "post", downloaded = true)))
        val chapter = app.db.chapterDao().getAll(id).single()
        val dir = requireNotNull(app.storage.chapterDir(entry, chapter, create = true))
        val file = File(requireNotNull(dir.uri.path), "001.mp4").apply { writeText("saved") }
        try {
            val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
            openBrowse(controller.get())
            adult(true)
            adult(false)
            assertEquals(entry, app.db.mangaDao().getById(id))
            assertEquals(chapter, app.db.chapterDao().getById(chapter.id))
            assertTrue(file.exists())
            controller.pause().stop().destroy()
        } finally {
            file.delete()
            dir.delete()
            app.db.mangaDao().delete(id)
        }
        Unit
    }
}
