package com.novatv.player.ui.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.novatv.player.R
import com.novatv.player.databinding.ItemChannelBinding
import com.novatv.player.model.Channel
import com.novatv.player.util.onTvLongClick

data class ChannelRow(
    val channel: Channel,
    val info: String,
    val favorite: Boolean,
    val title: String = channel.name
)

class ChannelAdapter(
    private val onClick: (ChannelRow) -> Unit,
    private val onLongClick: ((ChannelRow) -> Unit)? = null
) : RecyclerView.Adapter<ChannelAdapter.Holder>() {

    private val items = ArrayList<ChannelRow>()

    var showLogos: Boolean = true
    var bigText: Boolean = false

    /** Rangée qui prend le focus : alimente l'aperçu de la chaîne. */
    var onRowFocused: ((ChannelRow) -> Unit)? = null

    fun submit(rows: List<ChannelRow>) {
        // Liste identique au retour d'un écran : rien à relier, donc aucune
        // secousse et aucun logo rechargé.
        if (items == rows) return
        items.clear()
        items.addAll(rows)
        notifyDataSetChanged()
    }

    fun rowCount(): Int = items.size

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemChannelBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position])
    }

    inner class Holder(private val binding: ItemChannelBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(row: ChannelRow) {
            binding.name.text = row.title
            binding.number.text = if (row.channel.number > 0) row.channel.number.toString() else ""
            binding.program.text = row.info
            binding.favIcon.visibility = if (row.favorite) View.VISIBLE else View.GONE
            binding.name.textSize = if (bigText) 18f else 16f
            binding.program.textSize = if (bigText) 14f else 13f
            binding.logo.visibility = if (showLogos) View.VISIBLE else View.GONE
            if (showLogos) {
                binding.logo.load(row.channel.logo.takeIf { it.isNotBlank() }) {
                    placeholder(R.drawable.bg_logo)
                    error(R.drawable.bg_logo)
                    crossfade(true)
                }
            }
            binding.root.setOnClickListener { onClick(row) }
            binding.root.setOnFocusChangeListener { _, focused ->
                if (focused) onRowFocused?.invoke(row)
            }
            onLongClick?.let { action -> binding.root.onTvLongClick { action(row) } }
        }
    }
}
