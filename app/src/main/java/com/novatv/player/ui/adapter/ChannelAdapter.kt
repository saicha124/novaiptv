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
import com.novatv.player.util.highlightMatch
import com.novatv.player.util.onTvLongClick

data class ChannelRow(
    val channel: Channel,
    val info: String,
    val favorite: Boolean,
    val title: String = channel.name,
    val sourceId: String = "",
    /** Émission suivante, sur une seconde ligne (vide = ligne masquée). */
    val next: String = ""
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

    /** Requête courante pour mise en évidence dans les noms. */
    var highlightQuery: String = ""
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }

    /** Empreinte du style courant : évite un rebind complet si rien n'a changé. */
    private var lastStyleKey: String = ""

    /** Grille de vignettes au lieu des rangées. */
    var grid: Boolean = false

    /** Rangée qui prend le focus : alimente l'aperçu de la chaîne. */
    var onRowFocused: ((ChannelRow) -> Unit)? = null

    /** Empreinte du style courant, calculée ici pour un usage hors fil principal. */
    val styleKeyValue: String get() = "$showLogos|$bigText|$grid"

    /** Instantané pris sur le fil principal avant un calcul de diff en arrière-plan. */
    data class Snapshot(val rows: List<ChannelRow>, val styleKey: String)

    /** Travail préparé hors du fil principal, appliqué ensuite sur l'adaptateur. */
    sealed class Plan {
        abstract val styleKey: String
        class None(override val styleKey: String) : Plan()
        class Rebind(val rows: List<ChannelRow>, override val styleKey: String) : Plan()
        class Diff(
            val rows: List<ChannelRow>,
            val result: DiffUtil.DiffResult,
            override val styleKey: String
        ) : Plan()
    }

    fun snapshot(): Snapshot = Snapshot(ArrayList(items), styleKeyValue)

    /** Applique un travail préparé : notifications de diff ou rebind complet. */
    fun apply(plan: Plan) {
        when (plan) {
            is Plan.None -> lastStyleKey = plan.styleKey
            is Plan.Rebind -> {
                lastStyleKey = plan.styleKey
                items.clear()
                items.addAll(plan.rows)
                notifyDataSetChanged()
            }
            is Plan.Diff -> {
                lastStyleKey = plan.styleKey
                items.clear()
                items.addAll(plan.rows)
                plan.result.dispatchUpdatesTo(this)
            }
        }
    }

    /** Chemin synchrone (petites listes) : prépare puis applique tout de suite. */
    fun submit(rows: List<ChannelRow>) {
        apply(plan(snapshot(), rows, styleKeyValue))
    }

    companion object {
        private const val TYPE_ROW = 0
        private const val TYPE_GRID = 1

        /**
         * Calcule ce qu'il faut notifier, sans toucher aux vues : sur une grosse
         * playlist, DiffUtil prend plusieurs secondes et figeait la navigation
         * quand il tournait sur le fil principal.
         */
        fun plan(snapshot: Snapshot, rows: List<ChannelRow>, styleKey: String): Plan {
            // Style changé (logos, taille, grille) : rebind complet obligatoire.
            if (styleKey != snapshot.styleKey) return Plan.Rebind(rows, styleKey)
            // Rien n'a changé (contenu et style) : aucune secousse, aucun logo
            // rechargé, aucun rebind.
            val old = snapshot.rows
            if (old.size == rows.size && old.zip(rows).all { (a, b) -> a == b }) {
                return Plan.None(styleKey)
            }
            // Contenu partiellement changé : DiffUtil ne rebind que les rangées
            // dont le programme ou le titre a bougé, pas toute la liste.
            val result = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize(): Int = old.size
                override fun getNewListSize(): Int = rows.size
                override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
                    old[oldPos].channel.id == rows[newPos].channel.id
                override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
                    old[oldPos] == rows[newPos]
            })
            return Plan.Diff(rows, result, styleKey)
        }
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
        view.load(channel.logo.orEmpty().takeIf { it.isNotBlank() }) {
            placeholder(R.drawable.bg_logo)
            error(R.drawable.bg_logo)
            crossfade(false)
        }
    }

    inner class RowHolder(private val binding: ItemChannelBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(row: ChannelRow) {
            binding.name.text = highlightMatch(row.title, highlightQuery)
            binding.program.text = row.info
            binding.next.text = row.next
            binding.next.visibility = if (row.next.isBlank()) View.GONE else View.VISIBLE
            binding.favIcon.visibility = if (row.favorite) View.VISIBLE else View.GONE
            binding.name.textSize = if (bigText) 18f else 16f
            binding.program.textSize = if (bigText) 14f else 13f
            binding.next.textSize = if (bigText) 13f else 12f
            binding.logo.visibility = if (showLogos) View.VISIBLE else View.GONE
            if (showLogos) loadLogo(binding.logo, row.channel)
            bindActions(binding.root, row)
        }
    }

    inner class GridHolder(private val binding: ItemChannelGridBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(row: ChannelRow) {
            binding.name.text = highlightMatch(row.title, highlightQuery)
            binding.program.text = row.info
            binding.favIcon.visibility = if (row.favorite) View.VISIBLE else View.GONE
            binding.name.textSize = if (bigText) 16f else 14f
            binding.program.textSize = if (bigText) 13f else 12f
            binding.logoBox.visibility = if (showLogos) View.VISIBLE else View.GONE
            if (showLogos) loadLogo(binding.logo, row.channel)
            bindActions(binding.root, row)
        }
    }

}
