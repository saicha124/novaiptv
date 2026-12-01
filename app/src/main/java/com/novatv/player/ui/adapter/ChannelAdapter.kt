package com.novatv.player.ui.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.novatv.player.R
import com.novatv.player.databinding.ItemChannelBinding
import com.novatv.player.databinding.ItemChannelGridBinding
import com.novatv.player.model.Channel
import com.novatv.player.util.onTvLongClick

data class ChannelRow(
    val channel: Channel,
    val info: String,
    val favorite: Boolean,
    val title: String = channel.name
)

/**
 * Liste de l'onglet TV : rangées détaillées (programme en cours) ou grille
 * adaptative de vignettes quand la catégorie est ouverte. Les deux vues
 * partagent les mêmes gestes : OK lance, appui long ouvre les options et le
 * focus alimente l'aperçu.
 */
class ChannelAdapter(
    private val onClick: (ChannelRow) -> Unit,
    private val onLongClick: ((ChannelRow) -> Unit)? = null
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val items = ArrayList<ChannelRow>()

    var showLogos: Boolean = true
    var bigText: Boolean = false

    /** Empreinte du style courant : évite un rebind complet si rien n'a changé. */
    private var lastStyleKey: String = ""

    /** Grille de vignettes au lieu des rangées. */
    var grid: Boolean = false

    /** Rangée qui prend le focus : alimente l'aperçu de la chaîne. */
    var onRowFocused: ((ChannelRow) -> Unit)? = null

    fun submit(rows: List<ChannelRow>) {
        val styleKey = "$showLogos|$bigText|$grid"
        // Rien n'a changé (contenu et style) : aucune secousse, aucun logo
        // rechargé, aucun rebind.
        if (items.size == rows.size &&
            items.zip(rows).all { (a, b) -> a == b } &&
            styleKey == lastStyleKey
        ) return
        // Style changé (logos, taille, grille) : rebind complet obligatoire.
        if (styleKey != lastStyleKey) {
            lastStyleKey = styleKey
            items.clear()
            items.addAll(rows)
            notifyDataSetChanged()
            return
        }
        // Contenu partiellement changé : DiffUtil ne rebind que les rangées
        // dont le programme ou le titre a bougé, pas toute la liste.
        val old = ArrayList(items)
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = old.size
            override fun getNewListSize(): Int = rows.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
                old[oldPos].channel.id == rows[newPos].channel.id
            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
                old[oldPos] == rows[newPos]
        })
        items.clear()
        items.addAll(rows)
        diff.dispatchUpdatesTo(this)
        lastStyleKey = styleKey
    }

    fun rowCount(): Int = items.size

    override fun getItemCount(): Int = items.size

    override fun getItemViewType(position: Int): Int = if (grid) TYPE_GRID else TYPE_ROW

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_GRID) {
            GridHolder(ItemChannelGridBinding.inflate(inflater, parent, false))
        } else {
            RowHolder(ItemChannelBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val row = items[position]
        when (holder) {
            is GridHolder -> holder.bind(row)
            is RowHolder -> holder.bind(row)
        }
    }

    /** Gestes communs aux deux vues. */
    private fun bindActions(view: View, row: ChannelRow) {
        view.setOnClickListener { onClick(row) }
        view.setOnFocusChangeListener { _, focused ->
            if (focused) onRowFocused?.invoke(row)
        }
        onLongClick?.let { action -> view.onTvLongClick { action(row) } }
    }

    private fun loadLogo(view: android.widget.ImageView, channel: Channel) {
        view.load(channel.logo.takeIf { it.isNotBlank() }) {
            placeholder(R.drawable.bg_logo)
            error(R.drawable.bg_logo)
            crossfade(false)
        }
    }

    inner class RowHolder(private val binding: ItemChannelBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(row: ChannelRow) {
            binding.name.text = row.title
            binding.program.text = row.info
            binding.favIcon.visibility = if (row.favorite) View.VISIBLE else View.GONE
            binding.name.textSize = if (bigText) 18f else 16f
            binding.program.textSize = if (bigText) 14f else 13f
            binding.logo.visibility = if (showLogos) View.VISIBLE else View.GONE
            if (showLogos) loadLogo(binding.logo, row.channel)
            bindActions(binding.root, row)
        }
    }

    inner class GridHolder(private val binding: ItemChannelGridBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(row: ChannelRow) {
            binding.name.text = row.title
            binding.program.text = row.info
            binding.favIcon.visibility = if (row.favorite) View.VISIBLE else View.GONE
            binding.name.textSize = if (bigText) 16f else 14f
            binding.program.textSize = if (bigText) 13f else 12f
            binding.logoBox.visibility = if (showLogos) View.VISIBLE else View.GONE
            if (showLogos) loadLogo(binding.logo, row.channel)
            bindActions(binding.root, row)
        }
    }

    private companion object {
        const val TYPE_ROW = 0
        const val TYPE_GRID = 1
    }
}
