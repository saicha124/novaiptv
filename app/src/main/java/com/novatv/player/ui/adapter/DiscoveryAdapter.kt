package com.novatv.player.ui.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.novatv.player.R
import com.novatv.player.discovery.DiscoveryEntry
import com.novatv.player.databinding.ItemDiscoveryPosterBinding

class DiscoveryAdapter(
    private val onClick: (DiscoveryEntry) -> Unit
) : RecyclerView.Adapter<DiscoveryAdapter.Holder>() {

    private val items = ArrayList<DiscoveryEntry>()

    fun submit(list: List<DiscoveryEntry>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemDiscoveryPosterBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position])
    }

    inner class Holder(private val binding: ItemDiscoveryPosterBinding) :
        RecyclerView.ViewHolder(binding.root) {
        fun bind(entry: DiscoveryEntry) {
            val m = entry.media
            binding.title.text = m.title
            val meta = listOf(m.year, if (m.rating > 0) String.format("%.1f", m.rating) else "").filter { it.isNotBlank() }.joinToString(" · ")
            binding.meta.text = meta
            binding.meta.visibility = if (meta.isBlank()) View.GONE else View.VISIBLE
            binding.playableBadge.visibility = if (entry.hasPlayable) View.VISIBLE else View.GONE
            binding.poster.load(m.posterUrl.takeIf { it.isNotBlank() }) {
                placeholder(R.drawable.bg_logo)
                error(R.drawable.bg_logo)
                crossfade(true)
            }
            binding.root.setOnClickListener { onClick(entry) }
        }
    }
}
