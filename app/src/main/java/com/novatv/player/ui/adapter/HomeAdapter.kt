package com.novatv.player.ui.adapter

import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.novatv.player.R
import com.novatv.player.databinding.ItemFeaturedBinding
import com.novatv.player.databinding.ItemHomeCardBinding
import com.novatv.player.databinding.ItemHomeRowBinding
import com.novatv.player.model.Channel
import com.novatv.player.model.VodItem
import com.novatv.player.ui.setChipSelected
import com.novatv.player.ui.tvButton
import com.novatv.player.util.onTvLongClick

/** Une vignette de rangée : chaîne en direct ou titre du catalogue. */
data class HomeCard(
    val title: String,
    val meta: String = "",
    val image: String = "",
    val channel: Channel? = null,
    val vod: VodItem? = null,
    /** Avancement 0…1000 pour « Reprendre la lecture » (0 = pas de barre). */
    val progress: Int = 0
)

/** Puces de catégories d'une rangée : « Auto » puis les catégories du portail. */
data class HomeFilter(
    val labels: List<String>,
    val selected: Int,
    val onSelect: (Int) -> Unit
) {
    /** Même affichage : la lambda de sélection n'entre pas dans la comparaison. */
    fun sameContent(other: HomeFilter?): Boolean =
        other != null && labels == other.labels && selected == other.selected
}

/** Une rangée de l'accueil avec son en-tête de section. */
data class HomeSection(
    val eyebrow: String,
    val title: String,
    val cards: List<HomeCard>,
    val actionLabel: String = "",
    val onAction: (() -> Unit)? = null,
    val filter: HomeFilter? = null,
    /** Identifiant stable du rail, pour « Personnaliser les rails ». */
    val id: String = ""
) {
    /** Contenu visible, hors lambda : sert à éviter les re-liaisons inutiles. */
    fun sameContent(other: HomeSection): Boolean =
        id == other.id &&
            eyebrow == other.eyebrow &&
            title == other.title &&
            actionLabel == other.actionLabel &&
            cards == other.cards &&
            if (filter == null) other.filter == null else filter.sameContent(other.filter)
}

/** Le film à l'affiche, sa description et l'état de reprise, première ligne de l'accueil. */
data class FeaturedFilm(
    val item: VodItem,
    val plot: String,
    val resume: Boolean = false,
    /** Origine du résumé (« IMDb en anglais », « Wikipédia en français »…). */
    val plotSource: String = "",
    /** Fond large TMDB (16:9), quand la fiche en donne un. */
    val backdrop: String = "",
    /** Note TMDB, affichée quand le portail n'en donne pas. */
    val rating: Double = 0.0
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

    /**
     * Focus sur la vignette [index] de la ligne [outerPos] de la liste verticale
     * (0 = bandeau « À l'affiche »). Utilisé pour remonter depuis le bouton
     * d'action d'une section vers la rangée précédente.
     */
    private fun focusRowCard(outer: RecyclerView, outerPos: Int, index: Int = 0) {
        val row = outer.findViewHolderForAdapterPosition(outerPos)?.itemView ?: return
        val inner = row.findViewById<RecyclerView>(R.id.sectionList)
        if (inner == null) {
            row.requestFocus()
            return
        }
        inner.post {
            val target = inner.findViewHolderForAdapterPosition(index)?.itemView
                ?: inner.getChildAt(index)
            target?.requestFocus()
        }
    }

    /**
     * Amène le focus sur l'en-tête d'une rangée : la puce de catégorie
     * sélectionnée s'il y en a une, sinon le bouton d'action (« Changer »,
     * « Tout voir »). Renvoie false si la rangée n'a rien au-dessus de ses
     * vignettes.
     */
    private fun focusRowHead(inner: RecyclerView): Boolean {
        val row = inner.parent as? View ?: return false
        val chips = row.findViewById<ViewGroup>(R.id.sectionChips)
        val chipsShown =
            row.findViewById<View>(R.id.sectionChipsScroll)?.visibility == View.VISIBLE
        val chip = if (chips != null && chipsShown && chips.childCount > 0) {
            chips.getChildAt(((chips.tag as? Int) ?: 0).coerceIn(0, chips.childCount - 1))
        } else null
        val target = chip
            ?: row.findViewById<View>(R.id.sectionAction)
                ?.takeIf { it.visibility == View.VISIBLE }
            ?: return false
        // Le focus est parfois refusé pendant la distribution de la touche (vue
        // fraîchement liée, bande de puces en cours de mesure). On le reprend au
        // tour suivant, mais la touche reste consommée : sinon ▲ retombait sur la
        // navigation par défaut et filait vers la rangée du dessus.
        if (!target.requestFocus()) inner.post { target.requestFocus() }
        return true
    }

    /**
     * Focus sur la puce [index] du rail [railId]. La sélection d'une catégorie
     * reconstruit les rangées : sans ce retour, le focus tombait dans le vide et
     * les onglets de catégories semblaient inaccessibles à la télécommande.
     */
    fun focusChip(outer: RecyclerView, railId: String, index: Int): Boolean {
        val section = sections.indexOfFirst { it.id == railId }
        if (section < 0) return false
        val position = section + sectionStart()
        outer.scrollToPosition(position)
        outer.post {
            val row = outer.findViewHolderForAdapterPosition(position)?.itemView ?: return@post
            val chips = row.findViewById<ViewGroup>(R.id.sectionChips) ?: return@post
            if (chips.childCount == 0) return@post
            val chip = chips.getChildAt(index.coerceIn(0, chips.childCount - 1))
            if (!chip.requestFocus()) chip.post { chip.requestFocus() }
        }
        return true
    }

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
            val tmdbRating = film.rating.takeIf { it > 0.0 }?.let {
                String.format(java.util.Locale.US, "%.1f", it)
            }
            val meta = listOfNotNull(
                (film.item.rating.orEmpty().takeIf { it.isNotBlank() }
                    ?: tmdbRating?.let { "$it TMDB" })?.let { "★ $it" },
                film.item.year.orEmpty().takeIf { it.isNotBlank() },
                qualityTag(film.item.name.orEmpty()).takeIf { it.isNotBlank() },
                // D'où vient la description affichée, quand elle n'est pas du portail.
                film.plotSource.takeIf { it.isNotBlank() && film.plot.isNotBlank() }
            ).joinToString(" · ")
            binding.featuredTitle.text = film.item.name.orEmpty()
            binding.featuredMeta.text = meta
            binding.featuredMeta.visibility = if (meta.isBlank()) View.GONE else View.VISIBLE
            binding.featuredPlot.text = film.plot
            binding.featuredPlot.visibility = if (film.plot.isBlank()) View.GONE else View.VISIBLE
            binding.featuredAction.text =
                if (film.resume) "▶  Reprendre la lecture" else "▶  Découvrir & Regarder"
            // Fond large TMDB d'abord : il cadre mieux que l'affiche verticale.
            // Image réduite à la taille du bandeau : pas d'image 4K décodée en RAM.
            val image = film.backdrop.takeIf { it.isNotBlank() }
                ?: film.item.poster.orEmpty().takeIf { it.isNotBlank() }
            binding.featuredPoster.load(image) {
                size(1280, 720)
                crossfade(false)
                placeholder(R.drawable.bg_poster)
                error(R.drawable.bg_poster)
            }
            binding.root.setOnClickListener { onFeaturedClick(film.item) }
            binding.root.setOnKeyListener { v, keyCode, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                    val outer = v.parent as? RecyclerView ?: return@setOnKeyListener false
                    val firstRowPos = this@HomeAdapter.sectionStart()
                    val rowView = outer.findViewHolderForAdapterPosition(firstRowPos)?.itemView
                    val inner = rowView?.findViewById<RecyclerView>(com.novatv.player.R.id.sectionList)
                    inner?.post {
                        val card = inner.findViewHolderForAdapterPosition(0)?.itemView
                            ?: inner.getChildAt(0)
                        card?.requestFocus()
                    }
                    true
                } else false
            }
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
                // Le bouton (« Changer », « Toutes les chaînes ») flottait hors de
                // la navigation à la télécommande : il faut une entrée et une
                // sortie explicites au clavier.
                binding.sectionAction.setOnKeyListener { v, keyCode, event ->
                    if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            val card = binding.sectionList
                                .findViewHolderForAdapterPosition(0)?.itemView
                                ?: binding.sectionList.getChildAt(0)
                            card?.requestFocus() == true
                        }
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            val outer = binding.root.parent as? RecyclerView
                                ?: return@setOnKeyListener false
                            val pos = outer.getChildAdapterPosition(binding.root)
                            val target = if (featured != null) 0 else pos - 1
                            if (target >= 0) {
                                focusRowCard(outer, target)
                                true
                            } else {
                                v.rootView.findViewById<View>(com.novatv.player.R.id.navHome)
                                    ?.requestFocus() == true
                            }
                        }
                        KeyEvent.KEYCODE_DPAD_LEFT ->
                            v.rootView.findViewById<View>(com.novatv.player.R.id.navHome)
                                ?.requestFocus() == true
                        else -> false
                    }
                }
            } else {
                binding.sectionAction.visibility = View.GONE
                binding.sectionAction.setOnClickListener(null)
                binding.sectionAction.setOnKeyListener(null)
            }
            bindChips(section.filter)
            cardAdapter.submit(section.cards)
        }

        /** Puces de catégories : choix direct, à la télécommande comme au doigt. */
        private fun bindChips(filter: HomeFilter?) {
            binding.sectionChips.removeAllViews()
            if (filter == null || filter.labels.isEmpty()) {
                binding.sectionChipsScroll.visibility = View.GONE
                return
            }
            binding.sectionChipsScroll.visibility = View.VISIBLE
            // Index retenu pour que le ▲ depuis les vignettes retrouve la puce.
            binding.sectionChips.tag = filter.selected
            val chips = ArrayList<TextView>(filter.labels.size)
            filter.labels.forEachIndexed { index, label ->
                val chip = binding.root.context.tvButton(label)
                chip.setChipSelected(index == filter.selected)
                chip.setOnClickListener {
                    if (index == filter.selected) return@setOnClickListener
                    chips.forEachIndexed { i, c -> c.setChipSelected(i == index) }
                    binding.sectionChips.tag = index
                    filter.onSelect(index)
                }
                chip.setOnFocusChangeListener { v, hasFocus ->
                    if (hasFocus) revealChip(v)
                }
                chip.setOnKeyListener { _, keyCode, event ->
                    if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                    when (keyCode) {
                        // ▼ rend la main aux vignettes de la rangée.
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            val card = binding.sectionList
                                .findViewHolderForAdapterPosition(0)?.itemView
                                ?: binding.sectionList.getChildAt(0)
                                ?: return@setOnKeyListener false
                            if (!card.requestFocus()) {
                                binding.sectionList.post { card.requestFocus() }
                            }
                            true
                        }
                        // ▲ continue vers « Changer » : la touche reste consommée
                        // même si le focus est posé au tour suivant.
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            val action = binding.sectionAction
                            if (action.visibility != View.VISIBLE) return@setOnKeyListener false
                            if (!action.requestFocus()) action.post { action.requestFocus() }
                            true
                        }
                        // ◀ depuis la première puce sort vers le menu.
                        KeyEvent.KEYCODE_DPAD_LEFT -> index == 0 &&
                            binding.root.rootView
                                .findViewById<View>(com.novatv.player.R.id.navHome)
                                ?.requestFocus() == true
                        else -> false
                    }
                }
                chips.add(chip)
                binding.sectionChips.addView(chip)
            }
        }

        /** La puce qui prend le focus doit rester visible dans la bande. */
        private fun revealChip(chip: View) {
            val scroll = binding.sectionChipsScroll
            scroll.smoothScrollTo(
                (chip.left - (scroll.width - chip.width) / 2).coerceAtLeast(0), 0
            )
        }
    }

    private companion object {
        const val TYPE_FEATURED = 0
        const val TYPE_ROW = 1
    }

    private inner class CardAdapter(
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
                binding.cardProgress.progress = card.progress.coerceIn(0, 1000)
                binding.cardProgress.visibility =
                    if (card.progress > 0) View.VISIBLE else View.GONE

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
                binding.root.setOnKeyListener { v, keyCode, event ->
                    if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> {
                            val inner = v.parent as? RecyclerView ?: return@setOnKeyListener false
                            val pos = inner.getChildAdapterPosition(v)
                            if (pos <= 0) {
                                // Sortie du rail d'items : retour au menu de gauche.
                                val root = v.rootView
                                val rail = root.findViewById<View>(com.novatv.player.R.id.navHome)
                                rail?.requestFocus() == true
                            } else false
                        }
                        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                            val inner = v.parent as? RecyclerView ?: return@setOnKeyListener false
                            // ▲ depuis n'importe quelle vignette de la rangée mène
                            // d'abord à son en-tête : la puce de catégorie choisie,
                            // puis « Changer » ou « Toutes les chaînes ». Avant, seul
                            // la première vignette y donnait accès : depuis les autres,
                            // ▲ sautait à la rangée du dessus et les onglets de
                            // catégories semblaient inaccessibles à la télécommande.
                            if (keyCode == KeyEvent.KEYCODE_DPAD_UP &&
                                focusRowHead(inner)
                            ) return@setOnKeyListener true
                            var rowView: View? = inner.parent as? View
                            while (rowView != null && rowView.parent !is RecyclerView) {
                                rowView = rowView.parent as? View
                            }
                            val outer = rowView?.parent as? RecyclerView ?: return@setOnKeyListener false
                            val outerPos = outer.getChildAdapterPosition(rowView)
                            if (outerPos < 0) return@setOnKeyListener false
                            val cardIndex = inner.getChildAdapterPosition(v)
                            val delta = if (keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1
                            var targetOuterPos = outerPos + delta
                            // Monter au bandeau depuis la première rangée.
                            if (delta < 0 && targetOuterPos < this@HomeAdapter.sectionStart()) {
                                val hero = outer.findViewHolderForAdapterPosition(0)?.itemView
                                if (hero != null && hero.requestFocus()) return@setOnKeyListener true
                                return@setOnKeyListener false
                            }
                            if (targetOuterPos < this@HomeAdapter.sectionStart() || targetOuterPos >= this@HomeAdapter.itemCount) {
                                return@setOnKeyListener false
                            }
                            val targetRow = outer.findViewHolderForAdapterPosition(targetOuterPos)?.itemView
                                ?: run {
                                    outer.scrollToPosition(targetOuterPos)
                                    outer.post {
                                        val rv = outer.findViewHolderForAdapterPosition(targetOuterPos)?.itemView
                                            ?.findViewById<RecyclerView>(com.novatv.player.R.id.sectionList)
                                        val idx = cardIndex.coerceIn(0, (rv?.adapter?.itemCount ?: 1) - 1)
                                        rv?.scrollToPosition(idx)
                                        rv?.post { rv.getChildAt(idx)?.requestFocus() }
                                    }
                                    return@setOnKeyListener true
                                }
                            val targetInner = targetRow.findViewById<RecyclerView>(com.novatv.player.R.id.sectionList)
                            val idx = cardIndex.coerceIn(0, (targetInner.adapter?.itemCount ?: 1) - 1)
                            targetInner.scrollToPosition(idx)
                            targetInner.post {
                                targetInner.findViewHolderForAdapterPosition(idx)?.itemView?.requestFocus()
                                    ?: targetInner.getChildAt(idx)?.requestFocus()
                            }
                            true
                        }
                        else -> false
                    }
                }
            }
        }
    }
}
