package com.novatv.player.ui.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.novatv.player.R
import com.novatv.player.databinding.ItemFeaturedBinding
import com.novatv.player.databinding.ItemHomeCardBinding
import com.novatv.player.databinding.ItemHomeRowBinding
import com.novatv.player.model.Channel
import com.novatv.player.model.VodItem
import com.novatv.player.util.onTvLongClick

/** Une vignette de rangée : chaîne en direct ou titre du catalogue. */
data class HomeCard(
    val title: String,
    val meta: String = "",
    val image: String = "",
    val channel: Channel? = null,
    val vod: VodItem? = null
)

/** Une rangée de l'accueil avec son en-tête de section. */
data class HomeSection(
    val eyebrow: String,
    val title: String,
    val cards: List<HomeCard>,
    val actionLabel: String = "",
    val onAction: (() -> Unit)? = null
) {
    /** Contenu visible, hors lambda : sert à éviter les re-liaisons inutiles. */
    fun sameContent(other: HomeSection): Boolean =
        eyebrow == other.eyebrow &&
            title == other.title &&
            actionLabel == other.actionLabel &&
            cards == other.cards
}

/** Le film à l'affiche, sa description et l'état de reprise, première ligne de l'accueil. */
data class FeaturedFilm(
    val item: VodItem,
    val plot: String,
    val resume: Boolean = false
)

/** Qualité lue dans le titre du film : 4K, FHD, HD… */
private val QUALITY_TAG = Regex("(?i)\\b(4K|UHD|FHD|HD|HEVC|H265)\\b")

private fun qualityTag(name: String): String =
    QUALITY_TAG.find(name)?.value?.uppercase() ?: ""

/**
 * Liste de l'accueil : le bandeau « À l'affiche » puis les rangées. Le bandeau
 * est un élément de la liste comme un autre, donc il défile avec la page.
 */
class HomeAdapter(
    private val onClick: (HomeCard) -> Unit,
    private val onLongClick: ((HomeCard) -> Unit)? = null,
    private val onFeaturedClick: (VodItem) -> Unit = {}
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val sections = ArrayList<HomeSection>()
    private var featured: FeaturedFilm? = null

    /** Vrai tant qu'un film occupe la première ligne. */
    fun hasFeatured(): Boolean = featured != null

    /** Position de la première rangée, juste après le bandeau. */
    fun sectionStart(): Int = if (featured == null) 0 else 1

    /** Remplace le film à l'affiche, sans toucher aux rangées. */
    fun submitFeatured(value: FeaturedFilm?) {
        if (featured == value) return
        val hadFeatured = featured != null
        featured = value
        val hasFeatured = value != null
        // Même présence : seule la ligne du bandeau change, les rangées déjà
        // affichées ne sont pas re-liées (ni leurs images rechargées).
        if (hadFeatured == hasFeatured && hasFeatured) notifyItemChanged(0)
        else notifyDataSetChanged()
    }

    /** Publie les rangées ; une liste identique ne provoque aucun clignotement. */
    fun submit(list: List<HomeSection>) {
        val cleaned = list.filter { it.cards.isNotEmpty() }
        val unchanged = cleaned.size == sections.size &&
            cleaned.indices.all { sections[it].sameContent(cleaned[it]) }
        sections.clear()
        sections.addAll(cleaned)
        if (!unchanged) notifyDataSetChanged()
    }

    override fun getItemCount(): Int = sections.size + sectionStart()

    override fun getItemViewType(position: Int): Int =
        if (position < sectionStart()) TYPE_FEATURED else TYPE_ROW

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_FEATURED) {
            FeaturedHolder(ItemFeaturedBinding.inflate(inflater, parent, false))
        } else {
            RowHolder(ItemHomeRowBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (holder) {
            is FeaturedHolder -> featured?.let { holder.bind(it) }
            is RowHolder -> holder.bind(sections[position - sectionStart()])
        }
    }

    inner class FeaturedHolder(private val binding: ItemFeaturedBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(film: FeaturedFilm) {
            // Note, année puis qualité : ce qui aide à choisir d'un coup d'œil.
            val meta = listOfNotNull(
                film.item.rating.orEmpty().takeIf { it.isNotBlank() }?.let { "★ $it" },
                film.item.year.orEmpty().takeIf { it.isNotBlank() },
                qualityTag(film.item.name.orEmpty()).takeIf { it.isNotBlank() }
            ).joinToString(" · ")
            binding.featuredTitle.text = film.item.name.orEmpty()
            binding.featuredMeta.text = meta
            binding.featuredMeta.visibility = if (meta.isBlank()) View.GONE else View.VISIBLE
            binding.featuredPlot.text = film.plot
            binding.featuredPlot.visibility = if (film.plot.isBlank()) View.GONE else View.VISIBLE
            binding.featuredAction.text =
                if (film.resume) "▶  Reprendre la lecture" else "▶  Découvrir & Regarder"
            // Affiche réduite à la taille du bandeau : pas d'image 4K décodée en RAM.
            binding.featuredPoster.load(film.item.poster.orEmpty().takeIf { it.isNotBlank() }) {
                size(640, 360)
                crossfade(false)
                placeholder(R.drawable.bg_poster)
                error(R.drawable.bg_poster)
            }
            binding.root.setOnClickListener { onFeaturedClick(film.item) }
        }
    }

    inner class RowHolder(private val binding: ItemHomeRowBinding) :
        RecyclerView.ViewHolder(binding.root) {

        private val cardAdapter = CardAdapter(
            onClick = { card -> onClick(card) },
            onLongClick = onLongClick
        )

        init {
            binding.sectionList.layoutManager =
                LinearLayoutManager(binding.root.context, RecyclerView.HORIZONTAL, false)
            binding.sectionList.adapter = cardAdapter
            binding.sectionList.itemAnimator = null
        }

        fun bind(section: HomeSection) {
            binding.eyebrow.text = section.eyebrow
            binding.sectionTitle.text = section.title
            val action = section.onAction
            if (action != null && section.actionLabel.isNotBlank()) {
                binding.sectionAction.visibility = View.VISIBLE
                binding.sectionAction.text = section.actionLabel
                binding.sectionAction.setOnClickListener { action() }
            } else {
                binding.sectionAction.visibility = View.GONE
                binding.sectionAction.setOnClickListener(null)
            }
            cardAdapter.submit(section.cards)
        }
    }

    private companion object {
        const val TYPE_FEATURED = 0
        const val TYPE_ROW = 1
    }

    private class CardAdapter(
        private val onClick: (HomeCard) -> Unit,
        private val onLongClick: ((HomeCard) -> Unit)?
    ) : RecyclerView.Adapter<CardAdapter.CardHolder>() {

        private val cards = ArrayList<HomeCard>()

        fun submit(list: List<HomeCard>) {
            if (cards == list) return
            cards.clear()
            cards.addAll(list)
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = cards.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CardHolder =
            CardHolder(
                ItemHomeCardBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            )

        override fun onBindViewHolder(holder: CardHolder, position: Int) {
            holder.bind(cards[position])
        }

        inner class CardHolder(private val binding: ItemHomeCardBinding) :
            RecyclerView.ViewHolder(binding.root) {

            fun bind(card: HomeCard) {
                binding.cardTitle.text = card.title
                binding.cardMeta.text = card.meta
                binding.cardMeta.visibility = if (card.meta.isBlank()) View.GONE else View.VISIBLE

                val isChannel = card.channel != null
                binding.image.scaleType =
                    if (isChannel) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP
                val inset = if (isChannel) 16 else 0
                binding.image.setPadding(inset, inset, inset, inset)

                val placeholder = if (isChannel) R.drawable.bg_logo else R.drawable.bg_poster
                binding.image.load(card.image.takeIf { it.isNotBlank() }) {
                    placeholder(placeholder)
                    error(placeholder)
                    crossfade(true)
                }
                binding.root.setOnClickListener { onClick(card) }
                onLongClick?.let { action -> binding.root.onTvLongClick { action(card) } }
            }
        }
    }
}
