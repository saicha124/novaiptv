package com.novatv.player.ui.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.novatv.player.R
import com.novatv.player.databinding.ItemPosterBinding
import com.novatv.player.model.VodItem
import com.novatv.player.util.detectLanguage
import com.novatv.player.util.highlightMatch

class PosterAdapter(
    private val onClick: (VodItem) -> Unit
) : RecyclerView.Adapter<PosterAdapter.Holder>() {

    private val items = ArrayList<VodItem>()

    /** Requête courante pour mise en évidence dans les titres. */
    var highlightQuery: String = ""
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }

    fun submit(list: List<VodItem>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemPosterBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position])
    }

    inner class Holder(private val binding: ItemPosterBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(item: VodItem) {
            binding.title.text = highlightMatch(item.name, highlightQuery)
            val lang = item.language.orEmpty().ifBlank { detectLanguage((item.name.orEmpty()) + " " + (item.category.orEmpty())) }
            binding.languageBadge.text = lang
            binding.languageBadge.visibility = if (lang.isNotBlank()) View.VISIBLE else View.GONE
            binding.poster.load(item.poster.orEmpty().takeIf { it.isNotBlank() }) {
                placeholder(R.drawable.bg_logo)
                error(R.drawable.bg_logo)
                crossfade(true)
            }
            val meta = listOf(item.year.orEmpty(), item.rating.orEmpty())
                .filter { it.isNotBlank() }
                .joinToString(" · ")
            binding.meta.text = meta
            binding.meta.visibility = if (meta.isBlank()) View.GONE else View.VISIBLE
            binding.root.setOnClickListener { onClick(item) }
        }
    }
}
