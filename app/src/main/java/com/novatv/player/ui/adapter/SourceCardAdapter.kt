package com.novatv.player.ui.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.novatv.player.R
import com.novatv.player.databinding.ItemSourceCardBinding

/** Une IPTV telle qu'elle apparaît dans le sélecteur de source. */
data class SourceCard(
    val id: String,
    val name: String,
    val host: String,
    val type: String,
    val active: Boolean
)

/** Cartes du dialog « Playlists IPTV » : activation au clic, corbeille à droite. */
class SourceCardAdapter(
    private val onClick: (SourceCard) -> Unit,
    private val onDelete: (SourceCard) -> Unit
) : RecyclerView.Adapter<SourceCardAdapter.Holder>() {

    private val items = ArrayList<SourceCard>()

    fun submit(cards: List<SourceCard>) {
        items.clear()
        items.addAll(cards)
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemSourceCardBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position])

    inner class Holder(private val binding: ItemSourceCardBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(card: SourceCard) {
            val context = binding.root.context
            binding.sourceCardName.text = if (card.active) "✓ ${card.name}" else card.name
            binding.sourceCardBar.visibility =
                if (card.active) View.VISIBLE else View.INVISIBLE
            binding.sourceCardState.visibility =
                if (card.active) View.VISIBLE else View.GONE
            binding.sourceCardBadge.text = card.type
            binding.sourceCardBadge.setTextColor(
                ContextCompat.getColor(
                    context,
                    when (card.type) {
                        "STALKER" -> R.color.source_stalker
                        "XTREAM" -> R.color.source_xtream
                        else -> R.color.source_m3u
                    }
                )
            )
            binding.sourceCardHost.text = card.host
            binding.root.setOnClickListener { onClick(card) }
            binding.sourceCardDelete.setOnClickListener { onDelete(card) }
            binding.sourceCardDelete.contentDescription = "Supprimer ${card.name}"
        }
    }
}
