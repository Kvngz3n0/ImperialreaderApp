package com.imperialreader.ui.common

import android.view.View
import android.view.ViewGroup
import android.transition.Fade
import android.transition.TransitionManager
import android.widget.TextView
import com.google.android.material.tabs.TabLayout
import com.imperialreader.R

class CollapsibleCategoryBar(private val root: ViewGroup, private val tabs: TabLayout) {
    private val title = root.findViewById<View>(R.id.categoryTitle)
    private val titleText = root.findViewById<TextView>(R.id.categoryTitleText)
    private var expanded = false

    init {
        tabs.visibility = View.INVISIBLE
        title.setOnClickListener { expand() }
    }

    fun updateTitle(text: CharSequence) {
        titleText.text = text
        title.contentDescription = title.context.getString(R.string.show_categories, text)
    }

    fun expand() {
        if (expanded) return
        expanded = true
        TransitionManager.beginDelayedTransition(root, Fade().setDuration(150))
        title.visibility = View.INVISIBLE
        tabs.visibility = View.VISIBLE
        tabs.getTabAt(tabs.selectedTabPosition)?.view?.let { selected ->
            tabs.post { tabs.smoothScrollTo(selected.left + selected.width / 2 - tabs.width / 2, 0) }
        }
    }

    fun collapse() {
        if (!expanded) return
        expanded = false
        TransitionManager.beginDelayedTransition(root, Fade().setDuration(150))
        tabs.visibility = View.INVISIBLE
        title.visibility = View.VISIBLE
    }
}
