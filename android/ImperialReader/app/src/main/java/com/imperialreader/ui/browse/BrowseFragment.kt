package com.imperialreader.ui.browse

import android.os.Bundle
import android.content.SharedPreferences
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.style.StyleSpan
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.widget.SearchView
import androidx.fragment.app.Fragment
import androidx.viewpager2.adapter.FragmentStateAdapter
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.tabs.TabLayout
import com.google.android.material.tabs.TabLayoutMediator
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.imperialreader.R
import com.imperialreader.data.AppPrefs
import com.imperialreader.ui.common.CollapsibleCategoryBar
import com.imperialreader.util.app

class BrowseFragment : Fragment(R.layout.fragment_browse) {
    private var directoryId = View.NO_ID
    private var directoryOpen = false
    internal var searchQuery: String? = null
        private set
    private lateinit var directoryBack: OnBackPressedCallback
    private var categoryBar: CollapsibleCategoryBar? = null
    private val adultPreferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == AppPrefs.SHOW_NSFW_EXT) {
            view?.post {
                if (isAdded && view != null && !childFragmentManager.isStateSaved) updateAdultTab()
            }
        }
    }

    private inner class BrowsePagerAdapter(var adultEnabled: Boolean) : FragmentStateAdapter(this@BrowseFragment) {
        override fun getItemCount() = if (adultEnabled) 4 else 3

        override fun createFragment(position: Int): Fragment =
            AggregationFragment.create(
                when (position) {
                    0 -> FeedKind.LATEST
                    1 -> FeedKind.EXTENSIONS
                    2 -> FeedKind.MEDIA
                    3 -> FeedKind.ADULT
                    else -> throw IndexOutOfBoundsException("Invalid Browse tab: $position")
                }
            )
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val toolbar = view.findViewById<MaterialToolbar>(R.id.toolbar)
        val tabs = view.findViewById<TabLayout>(R.id.tabs)
        val pager = view.findViewById<ViewPager2>(R.id.pager)
        val bar = view.findViewById<View>(R.id.categoryBar)
        categoryBar = CollapsibleCategoryBar(view.findViewById(R.id.categoryBar), tabs)
        directoryId = savedInstanceState?.getInt("directory_id") ?: View.generateViewId()
        directoryOpen = savedInstanceState?.getBoolean("directory_open") == true
        val directory = FrameLayout(requireContext()).apply {
            id = directoryId
            visibility = if (directoryOpen) View.VISIBLE else View.GONE
        }
        (view as LinearLayout).addView(directory, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        bar.visibility = if (directoryOpen) View.GONE else View.VISIBLE
        pager.visibility = if (directoryOpen) View.GONE else View.VISIBLE
        directoryBack = object : OnBackPressedCallback(directoryOpen) {
            override fun handleOnBackPressed() {
                closeDirectory()
            }
        }
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, directoryBack)

        pager.adapter = BrowsePagerAdapter(requireContext().app.prefs.showNsfwExtensions)
        TabLayoutMediator(tabs, pager) { tab, pos ->
            val label = when (pos) {
                0 -> "LATEST"
                1 -> "NOVELS"
                2 -> "MEDIA"
                else -> "ADULT"
            }
            tab.text = SpannableString(label).apply {
                setSpan(StyleSpan(Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }.attach()
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                categoryBar?.updateTitle(tab.text ?: "")
                categoryBar?.collapse()
            }
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) { categoryBar?.collapse() }
        })
        categoryBar?.updateTitle(tabs.getTabAt(pager.currentItem)?.text ?: "")
        requireContext().app.prefs.sp.registerOnSharedPreferenceChangeListener(adultPreferenceListener)

        toolbar.inflateMenu(R.menu.browse_menu)
        toolbar.menu.add("Refresh").setOnMenuItemClickListener {
            if (!directoryOpen) {
                (childFragmentManager.findFragmentByTag("f${pager.currentItem}") as? AggregationFragment)?.refreshFeed()
            }
            true
        }
        toolbar.menu.add("Manage sources").setOnMenuItemClickListener {
            if (directoryOpen) {
                closeDirectory()
            } else {
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle("Manage sources")
                    .setItems(arrayOf("Reading sources", "Media sources", "Novel catalogue")) { _, which ->
                        childFragmentManager.beginTransaction()
                            .replace(directoryId, when (which) { 0 -> SourcesFragment(); 1 -> SourcesFragment.media(); else -> ExtensionsFragment() }, "source_directory")
                            .commit()
                        directoryOpen = true
                        directoryBack.isEnabled = true
                        bar.visibility = View.GONE
                        pager.visibility = View.GONE
                        directory.visibility = View.VISIBLE
                        toolbar.title = "Sources"
                    }
                    .show()
            }
            true
        }
        if (directoryOpen) toolbar.title = "Sources"
        val searchItem = toolbar.menu.findItem(R.id.action_search)
        searchItem.setOnActionExpandListener(object : MenuItem.OnActionExpandListener {
            override fun onMenuItemActionExpand(item: MenuItem) = true
            override fun onMenuItemActionCollapse(item: MenuItem): Boolean {
                if (searchQuery != null) {
                    searchQuery = null
                    applySearch()
                }
                return true
            }
        })
        val searchView = toolbar.menu.findItem(R.id.action_search).actionView as SearchView
        searchView.queryHint = "Search this section"
        searchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(q: String?): Boolean {
                val text = q.orEmpty().trim()
                searchQuery = text.ifBlank { null }
                applySearch()
                searchView.clearFocus()
                return true
            }

            override fun onQueryTextChange(newText: String?): Boolean = true
        })
    }

    override fun onResume() {
        super.onResume()
        updateAdultTab()
    }

    override fun onDestroyView() {
        requireContext().app.prefs.sp.unregisterOnSharedPreferenceChangeListener(adultPreferenceListener)
        categoryBar = null
        super.onDestroyView()
    }

    private fun updateAdultTab() {
        val pager = view?.findViewById<ViewPager2>(R.id.pager) ?: return
        val adapter = pager.adapter as? BrowsePagerAdapter ?: return
        val enabled = requireContext().app.prefs.showNsfwExtensions
        if (enabled == adapter.adultEnabled) return
        if (!enabled && pager.currentItem == 3) pager.setCurrentItem(0, false)
        adapter.adultEnabled = enabled
        adapter.notifyDataSetChanged()
    }

    private fun applySearch() {
        val pager = view?.findViewById<ViewPager2>(R.id.pager) ?: return
        (childFragmentManager.findFragmentByTag("f${pager.currentItem}") as? AggregationFragment)?.refreshIfChanged()
    }

    private fun closeDirectory() {
        directoryOpen = false
        directoryBack.isEnabled = false
        childFragmentManager.findFragmentByTag("source_directory")?.let {
            childFragmentManager.beginTransaction().remove(it).commit()
        }
        view?.findViewById<View>(directoryId)?.visibility = View.GONE
        view?.findViewById<View>(R.id.categoryBar)?.visibility = View.VISIBLE
        view?.findViewById<View>(R.id.pager)?.visibility = View.VISIBLE
        view?.findViewById<MaterialToolbar>(R.id.toolbar)?.title = "Browse"
        childFragmentManager.fragments.filterIsInstance<AggregationFragment>().forEach { it.refreshIfChanged() }
    }

    internal fun onFeedScrollStateChanged(state: Int) {
        if (state == RecyclerView.SCROLL_STATE_DRAGGING) categoryBar?.collapse()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("directory_id", directoryId)
        outState.putBoolean("directory_open", directoryOpen)
        super.onSaveInstanceState(outState)
    }
}
