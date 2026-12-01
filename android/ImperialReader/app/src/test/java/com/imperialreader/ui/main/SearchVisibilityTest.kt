package com.imperialreader.ui.main

import android.os.Looper
import android.view.View
import androidx.appcompat.widget.SearchView
import androidx.appcompat.view.menu.MenuItemImpl
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.imperialreader.App
import com.imperialreader.R
import com.imperialreader.ui.browse.BrowseFragment
import com.imperialreader.ui.library.LibraryFragment
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = App::class, qualifiers = "w320dp-h640dp")
class SearchVisibilityTest {
    @Test
    fun unfinishedSearchRemainsVisibleAfterBackgroundAndTabSwitching() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val nav = activity.findViewById<BottomNavigationView>(R.id.nav)
        for (id in listOf(R.id.nav_library, R.id.nav_browse)) {
            nav.selectedItemId = id
            shadowOf(Looper.getMainLooper()).idle()
            val fragment = requireNotNull(activity.supportFragmentManager.findFragmentByTag(id.toString()))
            val toolbar = requireNotNull(fragment.view).findViewById<MaterialToolbar>(R.id.toolbar)
            val item = toolbar.menu.findItem(R.id.action_search)
            assertTrue(item.expandActionView())
            val search = item.actionView as SearchView
            search.setQuery("unfinished", false)
            controller.pause().stop().restart().start().resume().visible()
            shadowOf(Looper.getMainLooper()).idle()
            nav.selectedItemId = if (id == R.id.nav_library) R.id.nav_browse else R.id.nav_library
            nav.selectedItemId = id
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(item.isActionViewExpanded)
            assertTrue(search.isShown)
            assertEquals("unfinished", search.query.toString())
            item.collapseActionView()
            assertTrue(item.isVisible)
        }
        controller.pause().stop().destroy()
    }

    @Test
    fun unfinishedSearchSurvivesActivityRecreation() {
        var controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        var activity = controller.get()
        fun select(id: Int) {
            activity.findViewById<BottomNavigationView>(R.id.nav).selectedItemId = id
            shadowOf(Looper.getMainLooper()).idle()
        }
        fun item(id: Int) = requireNotNull(activity.supportFragmentManager.findFragmentByTag(id.toString())?.view)
            .findViewById<MaterialToolbar>(R.id.toolbar).menu.findItem(R.id.action_search)
        select(R.id.nav_library)
        assertTrue(item(R.id.nav_library).expandActionView())
        (item(R.id.nav_library).actionView as SearchView).setQuery("library unfinished", false)
        select(R.id.nav_browse)
        assertTrue(item(R.id.nav_browse).expandActionView())
        (item(R.id.nav_browse).actionView as SearchView).setQuery("browse unfinished", false)
        controller = controller.recreate()
        activity = controller.get()
        shadowOf(Looper.getMainLooper()).idle()
        select(R.id.nav_browse)
        assertTrue(item(R.id.nav_browse).isVisible)
        assertTrue(item(R.id.nav_browse).isActionViewExpanded)
        assertTrue((item(R.id.nav_browse).actionView as SearchView).isShown)
        select(R.id.nav_library)
        assertTrue(item(R.id.nav_library).isVisible)
        assertTrue(item(R.id.nav_library).isActionViewExpanded)
        assertTrue((item(R.id.nav_library).actionView as SearchView).isShown)
        controller.pause().stop().destroy()
    }

    @Test
    fun navigationSearchAndRecreationKeepSearchActionsOnToolbar() {
        var controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        var activity = controller.get()
        fun select(id: Int) {
            activity.findViewById<BottomNavigationView>(R.id.nav).selectedItemId = id
            shadowOf(Looper.getMainLooper()).idle()
        }
        fun assertSearch(id: Int) {
            val fragment = activity.supportFragmentManager.findFragmentByTag(id.toString())
            assertNotNull(fragment)
            assertTrue(fragment is LibraryFragment || fragment is BrowseFragment)
            val toolbar = requireNotNull(fragment?.view).findViewById<MaterialToolbar>(R.id.toolbar)
            toolbar.measure(
                View.MeasureSpec.makeMeasureSpec(144, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(56, View.MeasureSpec.EXACTLY)
            )
            toolbar.layout(0, 0, 144, 56)
            val item = toolbar.menu.findItem(R.id.action_search) as MenuItemImpl
            assertTrue(item.isVisible)
            assertTrue(item.isActionButton)
            assertNotNull(toolbar.findViewById<View>(R.id.action_search))
        }
        select(R.id.nav_library)
        assertSearch(R.id.nav_library)
        select(R.id.nav_browse)
        assertSearch(R.id.nav_browse)
        val browse = activity.supportFragmentManager.findFragmentByTag(R.id.nav_browse.toString())!!
        val browseItem = requireNotNull(browse.view).findViewById<MaterialToolbar>(R.id.toolbar)
            .menu.findItem(R.id.action_search)
        browseItem.expandActionView()
        val browseSearch = browseItem.actionView as SearchView
        browseSearch.setQuery("test", true)
        browseSearch.setQuery("", false)
        browseItem.collapseActionView()
        assertSearch(R.id.nav_browse)
        select(R.id.nav_library)
        assertSearch(R.id.nav_library)
        val library = activity.supportFragmentManager.findFragmentByTag(R.id.nav_library.toString())!!
        val toolbar = requireNotNull(library.view).findViewById<MaterialToolbar>(R.id.toolbar)
        val item = toolbar.menu.findItem(R.id.action_search)
        item.expandActionView()
        val search = item.actionView as SearchView
        search.setQuery("test", false)
        search.setQuery("", false)
        item.collapseActionView()
        requireNotNull(library.view).findViewById<RecyclerView>(R.id.recycler).scrollBy(0, 200)
        select(R.id.nav_browse)
        assertSearch(R.id.nav_browse)
        select(R.id.nav_history)
        select(R.id.nav_browse)
        assertSearch(R.id.nav_browse)
        select(R.id.nav_library)
        assertSearch(R.id.nav_library)
        controller = controller.recreate()
        activity = controller.get()
        shadowOf(Looper.getMainLooper()).idle()
        assertSearch(R.id.nav_library)
        select(R.id.nav_browse)
        assertSearch(R.id.nav_browse)
        controller.pause().stop().destroy()
    }
}
