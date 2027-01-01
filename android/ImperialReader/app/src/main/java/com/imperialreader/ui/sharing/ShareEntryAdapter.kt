package com.imperialreader.ui.sharing

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.imperialreader.R
import com.imperialreader.data.db.MangaEntity
import com.imperialreader.ui.common.loadCover

internal class ShareEntryAdapter(
    private val onToggle: (MangaEntity) -> Unit,
    private val onOpen: (MangaEntity) -> Unit
) : ListAdapter<ShareEntryAdapter.Item, ShareEntryAdapter.VH>(Diff) {

    data class Item(val manga: MangaEntity, val selected: Boolean)

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val title: TextView = view.findViewById(R.id.title)
        val source: TextView = view.findViewById(R.id.source)
        val cover: ImageView = view.findViewById(R.id.cover)
        val check: CheckBox = view.findViewById(R.id.check)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_share_entry, parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = getItem(position)
        holder.title.text = item.manga.title
        holder.source.text = item.manga.source
        holder.cover.loadCover(item.manga.displayCoverUrl)
        holder.check.setOnCheckedChangeListener(null)
        holder.check.isChecked = item.selected
        holder.itemView.isSelected = item.selected
        holder.check.setOnCheckedChangeListener { _, _ -> onToggle(item.manga) }
        holder.itemView.setOnClickListener { onToggle(item.manga) }
        holder.itemView.setOnLongClickListener {
            onOpen(item.manga)
            true
        }
    }

    private object Diff : DiffUtil.ItemCallback<Item>() {
        override fun areItemsTheSame(old: Item, new: Item) = old.manga.id == new.manga.id
        override fun areContentsTheSame(old: Item, new: Item) = old == new
    }
}
