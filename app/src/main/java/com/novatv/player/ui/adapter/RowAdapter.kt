package com.novatv.player.ui.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.novatv.player.databinding.ItemRowBinding
import com.novatv.player.util.onTvLongClick

data class Row(
    val key: String,
    val title: String,
    val subtitle: String = "",
    val badge: String = ""
)

class RowAdapter(
    private val onClick: (Row) -> Unit,
    private val onLongClick: ((Row) -> Unit)? = null
) : RecyclerView.Adapter<RowAdapter.Holder>() {

    private val items = ArrayList<Row>()

    fun submit(rows: List<Row>) {
        items.clear()
        items.addAll(rows)
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemRowBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position])

    inner class Holder(private val binding: ItemRowBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(row: Row) {
            binding.rowTitle.text = row.title
            binding.rowSubtitle.text = row.subtitle
            binding.rowSubtitle.visibility = if (row.subtitle.isBlank()) View.GONE else View.VISIBLE
            binding.rowBadge.text = row.badge
            binding.rowBadge.visibility = if (row.badge.isBlank()) View.GONE else View.VISIBLE
            binding.root.setOnClickListener { onClick(row) }
            onLongClick?.let { action -> binding.root.onTvLongClick { action(row) } }
        }
    }
}
