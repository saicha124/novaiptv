package com.novatv.player.ui.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.novatv.player.R
import com.novatv.player.databinding.ItemEpisodeCardBinding
import com.novatv.player.model.VodEpisode
import java.util.Locale

/** Libellé « E01 - Titre » comme dans TiviMate, sans doublon de code déjà présent. */
fun VodEpisode.label(): String {
    val code = String.format(Locale.ROOT, "E%02d", number)
    val clean = title
        .replace(Regex("^\\s*[Ss]\\d+\\s*[-–—:·]?\\s*[EÉeé]\\d+\\s*[-–—:·]?\\s*"), "")
        .trim()
    return if (clean.isEmpty() || clean.equals(code, ignoreCase = true)) code else "$code - $clean"
}

/** Vignette d'épisode : image propre à l'épisode, sinon visuel de la série. */
class EpisodeCardAdapter(
    private val fallbackImage: () -> String,
    private val onClick: (VodEpisode) -> Unit,
    private val onFocused: (Int) -> Unit = {}
) : RecyclerView.Adapter<EpisodeCardAdapter.Holder>() {

    private val items = ArrayList<VodEpisode>()

    /** Épisode déjà lancé : vignette encadrée pour le retrouver d'un coup d'œil. */
    private var playedId: String? = null

    fun submit(list: List<VodEpisode>, played: String? = null) {
        items.clear()
        items.addAll(list)
        playedId = played
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemEpisodeCardBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position])

    inner class Holder(private val binding: ItemEpisodeCardBinding) :
        RecyclerView.ViewHolder(binding.root) {

        private var episode: VodEpisode? = null

        init {
            binding.root.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) onFocused(bindingAdapterPosition)
            }
            binding.root.setOnClickListener { episode?.let(onClick) }
        }

        fun bind(current: VodEpisode) {
            episode = current
            val played = current.id == playedId
            binding.root.isSelected = played
            binding.label.setTextColor(
                ContextCompat.getColor(
                    itemView.context,
                    if (played) R.color.accent else R.color.text
                )
            )
            val image = current.image.trim().ifBlank { fallbackImage().trim() }
            binding.thumb.load(image.takeIf { it.isNotBlank() }) {
                placeholder(R.drawable.bg_poster)
                error(R.drawable.bg_poster)
                crossfade(true)
            }
            binding.label.text = current.label()
            binding.duration.text = current.duration
            binding.duration.visibility =
                if (current.duration.isBlank()) View.GONE else View.VISIBLE
        }
    }
}
