package com.imperialreader.ui.common

import android.view.View
import android.view.ViewGroup
import android.transition.Fade
import android.transition.TransitionManager
import android.widget.TextView
import com.google.android.material.tabs.TabLayout
import com.imperialreader.R
import com.imperialreader.data.db.CategoryEntity
import com.imperialreader.ui.more.applyCategoryNameStyle
import com.imperialreader.ui.more.hasCustomNameStyle

class CollapsibleCategoryBar(private val root: ViewGroup, private val tabs: TabLayout) {
    private val title = root.findViewById<View>(R.id.categoryTitle)
    private val titleText = root.findViewById<TextView>(R.id.categoryTitleText)
    private var expanded = false
    private val defaultTitleColors = titleText.textColors
    private val defaultTypeface = titleText.typeface

    init {
        tabs.visibility = View.INVISIBLE
        title.setOnClickListener { expand() }
    }

    fun updateTitle(text: CharSequence, style: CategoryEntity? = null) {
        titleText.text = text
        if (style != null && style.hasCustomNameStyle()) titleText.applyCategoryNameStyle(style)
        else titleText.setTextColor(defaultTitleColors)
        titleText.typeface = if (style != null && style.hasCustomNameStyle()) titleText.typeface else defaultTypeface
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
