package com.imperialreader.ui.library

import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.tabs.TabLayout
import com.imperialreader.App
import com.imperialreader.R
import com.imperialreader.data.db.CategoryEntity
import com.imperialreader.ui.main.MainActivity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = App::class)
class LibraryCategoryBarTest {
    private fun waitFor(condition: () -> Boolean) {
        repeat(200) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        }
        assertTrue("Timed out waiting for category update", condition())
    }

    private fun fling(view: View, from: Float, to: Float) {
        val now = SystemClock.uptimeMillis()
        for ((action, x, time) in listOf(
            Triple(MotionEvent.ACTION_DOWN, from, now),
            Triple(MotionEvent.ACTION_MOVE, (from + to) / 2, now + 30),
            Triple(MotionEvent.ACTION_UP, to, now + 60)
        )) {
            val event = MotionEvent.obtain(now, time, action, x, 20f, 0)
            view.dispatchTouchEvent(event)
            event.recycle()
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun swipesAndCategoryChangesKeepCollapsedTitleInSync() {
        val app = RuntimeEnvironment.getApplication() as App
        val oldCategory = app.prefs.libraryCategory
        val first = runBlocking { app.db.categoryDao().insert(CategoryEntity(name = "Test first", sortOrder = 1000)) }
        val second = runBlocking { app.db.categoryDao().insert(CategoryEntity(name = "Test second", sortOrder = 1001)) }
        var third = 0L
        app.prefs.libraryCategory = -1
        var controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            fun root(): View = requireNotNull(controller.get().supportFragmentManager
                .findFragmentByTag(R.id.nav_library.toString())?.view)
            fun tabs() = root().findViewById<TabLayout>(R.id.categoryTabs)
            fun title() = root().findViewById<TextView>(R.id.categoryTitleText).text.toString()
            waitFor { (0 until tabs().tabCount).any { tabs().getTabAt(it)?.tag == second } }
            assertEquals("All", title())
            assertEquals(View.INVISIBLE, tabs().visibility)
            val recycler = root().findViewById<RecyclerView>(R.id.recycler)
            fling(recycler, 300f, 20f)
            assertEquals("Default", title())
            fling(recycler, 300f, 20f)
            assertEquals("Test first", title())
            fling(recycler, 300f, 20f)
            assertEquals("Test second", title())
            fling(recycler, 20f, 300f)
            assertEquals("Test first", title())
            root().findViewById<View>(R.id.categoryTitle).performClick()
            assertEquals(View.VISIBLE, tabs().visibility)
            tabs().getTabAt((0 until tabs().tabCount).first { tabs().getTabAt(it)?.tag == second })!!.select()
            assertEquals("Test second", title())
            assertEquals(second, app.prefs.libraryCategory)
            assertEquals(View.INVISIBLE, tabs().visibility)
            third = runBlocking { app.db.categoryDao().insert(CategoryEntity(name = "Test third", sortOrder = 999)) }
            waitFor { (0 until tabs().tabCount).any { tabs().getTabAt(it)?.tag == third } }
            assertEquals("Test second", title())
            runBlocking { app.db.categoryDao().setSortOrder(first, 1002) }
            waitFor {
                (0 until tabs().tabCount).map { tabs().getTabAt(it)?.tag }.indexOf(first) >
                    (0 until tabs().tabCount).map { tabs().getTabAt(it)?.tag }.indexOf(second)
            }
            assertEquals(second, tabs().getTabAt(tabs().selectedTabPosition)?.tag)
            controller = controller.recreate()
            waitFor { title() == "Test second" }
            runBlocking { app.db.categoryDao().delete(second) }
            waitFor { title() == "All" }
            assertEquals(-1L, app.prefs.libraryCategory)
        } finally {
            controller.pause().stop().destroy()
            runBlocking {
                app.db.categoryDao().delete(first)
                app.db.categoryDao().delete(second)
                if (third != 0L) app.db.categoryDao().delete(third)
            }
            app.prefs.libraryCategory = oldCategory
        }
    }

    @Test
    fun libraryLabelsUseSavedCategoryStylesById() {
        val app = RuntimeEnvironment.getApplication() as App
        val oldCategory = app.prefs.libraryCategory
        val red = android.graphics.Color.rgb(211, 47, 47)
        val styled = runBlocking {
            app.db.categoryDao().insert(
                CategoryEntity(name = "Styled one", sortOrder = 2000, nameColor = red, nameFont = "serif", nameWeight = 700, nameItalic = true)
            )
        }
        val plain = runBlocking { app.db.categoryDao().insert(CategoryEntity(name = "Plain one", sortOrder = 2001)) }
        val missingFont = runBlocking {
            app.db.categoryDao().insert(CategoryEntity(name = "Missing font", sortOrder = 2002, customFontUri = "content://missing/font.ttf"))
        }
        app.prefs.libraryCategory = styled
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            fun root(): View = requireNotNull(controller.get().supportFragmentManager
                .findFragmentByTag(R.id.nav_library.toString())?.view)
            fun tabs() = root().findViewById<TabLayout>(R.id.categoryTabs)
            fun tab(id: Long) = (0 until tabs().tabCount).map { tabs().getTabAt(it)!! }.firstOrNull { it.tag == id }
            waitFor { tab(plain) != null && tab(missingFont) != null }
            val label = tab(styled)!!.customView as TextView
            assertEquals("Styled one", label.text.toString())
            assertEquals(red, label.currentTextColor)
            assertEquals(red, root().findViewById<TextView>(R.id.categoryTitleText).currentTextColor)
            assertEquals(null, tab(plain)!!.customView)
            assertEquals("Missing font", (tab(missingFont)!!.customView as TextView).text.toString())

            val blue = android.graphics.Color.rgb(25, 118, 210)
            runBlocking { app.db.categoryDao().update(app.db.categoryDao().getAll().single { it.id == styled }.copy(nameColor = blue)) }
            waitFor { (tab(styled)?.customView as? TextView)?.currentTextColor == blue }
            runBlocking { app.db.categoryDao().setSortOrder(plain, 1999) }
            waitFor { (tab(styled)?.customView as? TextView)?.currentTextColor == blue && tab(plain)?.customView == null }
        } finally {
            controller.pause().stop().destroy()
            app.prefs.libraryCategory = oldCategory
            runBlocking { listOf(styled, plain, missingFont).forEach { app.db.categoryDao().delete(it) } }
        }
    }
}
