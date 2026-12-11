package com.novatv.player.ui.adapter

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.novatv.player.App
import com.novatv.player.R
import com.novatv.player.databinding.ItemPosterBinding
import com.novatv.player.model.VodItem
import com.novatv.player.util.OfflineDownloads
import com.novatv.player.util.detectLanguage
import com.novatv.player.util.formatDuration
import com.novatv.player.util.highlightMatch
import androidx.media3.exoplayer.offline.Download

@androidx.media3.common.util.UnstableApi
class PosterAdapter(
    /** Appui long (facultatif) : renvoie true si l'événement est consommé. */
    private val onLongClick: ((VodItem) -> Boolean)? = null,
    /** Corbeille visible sur l'affiche (facultative), utilisée pour les téléchargements. */
    private val onDelete: ((VodItem) -> Unit)? = null,
    /**
     * Recherche l'affiche d'un titre qui n'en a pas dans la liste : renvoie
     * l'adresse trouvée, ou une chaîne vide. Appelé une seule fois par titre.
     */
    private val resolvePoster: ((VodItem, (String) -> Unit) -> Unit)? = null,
    /**
     * Vrai quand l'affiche de la liste doit être remplacée (absente, ou simple
     * capture 16:9). Par défaut : seulement quand elle est absente.
     */
    private val needsPoster: ((VodItem) -> Boolean)? = null,
    private val onClick: (VodItem) -> Unit
) : RecyclerView.Adapter<PosterAdapter.Holder>() {

    private val items = ArrayList<VodItem>()

    /** Affiche la corbeille sur chaque affiche (écran « Téléchargements »). */
    var showDelete: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }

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
            // Dans l'écran « Téléchargements », on distingue films et séries.
            if (showDelete) {
                binding.kindBadge.text = if (item.kind == VodItem.KIND_SERIES) "Série" else "Film"
                binding.kindBadge.visibility = View.VISIBLE
            } else {
                binding.kindBadge.visibility = View.GONE
            }
            // L'affiche absente de la liste est cherchée sur la fiche du titre.
            // L'étiquette de vue évite d'appliquer une image à une autre ligne
            // quand la liste a défilé entre-temps.
            binding.poster.tag = item.id
            loadPoster(item.poster.orEmpty())
            val ask = needsPoster?.invoke(item) ?: item.poster.isNullOrBlank()
            if (ask && resolvePoster != null) {
                // État de chargement : l'image actuelle reste, atténuée, et la
                // vue annonce la recherche d'affiche.
                binding.poster.alpha = 0.7f
                binding.poster.contentDescription =
                    "Recherche de l'affiche de ${item.name.orEmpty()}"
                resolvePoster.invoke(item) { url ->
                    if (binding.poster.tag == item.id) {
                        if (url.isNotBlank()) loadPoster(url) else binding.poster.alpha = 1f
                    }
                }
            }
            val meta = listOf(item.year.orEmpty(), item.rating.orEmpty())
                .filter { it.isNotBlank() }
                .joinToString(" · ")
            binding.meta.text = meta
            binding.meta.visibility = if (meta.isBlank()) View.GONE else View.VISIBLE

            // Progression du téléchargement hors-ligne (s'il existe pour ce titre).
            val ctx = binding.root.context
            val download = runCatching { OfflineDownloads.getDownloadForItem(ctx, item) }.getOrNull()
            when {
                download == null -> {
                    binding.downloadProgress.visibility = View.GONE
                    binding.downloadPercent.visibility = View.GONE
                }
                download.state == Download.STATE_COMPLETED -> {
                    // Téléchargé : suit la position de lecture pour reprendre
                    // exactement où le film ou l'épisode a été laissé.
                    binding.downloadProgress.visibility = View.GONE
                    binding.downloadPercent.visibility = View.VISIBLE
                    val position = (ctx.applicationContext as? App)?.repo?.store
                        ?.vodPosition(item.id) ?: 0L
                    binding.downloadPercent.text = if (position > 0L) {
                        "Téléchargé · reprendre à ${formatDuration(position)}"
                    } else {
                        "Téléchargé"
                    }
                }
                download.state == Download.STATE_DOWNLOADING ||
                    download.state == Download.STATE_QUEUED -> {
                    val pct = if (download.getPercentDownloaded() > 0f) {
                        download.getPercentDownloaded().toInt().coerceIn(0, 100)
                    } else if (download.contentLength > 0L) {
                        ((download.getBytesDownloaded() * 100) / download.contentLength).toInt().coerceIn(0, 100)
                    } else 0
                    binding.downloadProgress.visibility = View.VISIBLE
                    binding.downloadProgress.progress = pct
                    binding.downloadPercent.visibility = View.VISIBLE
                    val bytesText = if (download.contentLength > 0L) {
                        "${OfflineDownloads.formatBytes(download.getBytesDownloaded())} / ${OfflineDownloads.formatBytes(download.contentLength)}"
                    } else {
                        OfflineDownloads.formatBytes(download.getBytesDownloaded())
                    }
                    binding.downloadPercent.text = "$pct % · $bytesText"
                }
                download.state == Download.STATE_STOPPED -> {
                    binding.downloadProgress.visibility = View.VISIBLE
                    val pct = if (download.contentLength > 0L) {
                        ((download.getBytesDownloaded() * 100) / download.contentLength).toInt().coerceIn(0, 100)
                    } else 0
                    binding.downloadProgress.progress = pct
                    binding.downloadPercent.visibility = View.VISIBLE
                    val bytesText = if (download.contentLength > 0L) {
                        "${OfflineDownloads.formatBytes(download.getBytesDownloaded())} / ${OfflineDownloads.formatBytes(download.contentLength)}"
                    } else {
                        OfflineDownloads.formatBytes(download.getBytesDownloaded())
                    }
                    binding.downloadPercent.text = "Arrêté · $bytesText"
                }
                else -> {
                    binding.downloadProgress.visibility = View.GONE
                    binding.downloadPercent.visibility = View.GONE
                }
            }

            binding.downloadDelete.visibility = if (showDelete) View.VISIBLE else View.GONE
            if (showDelete) {
                binding.downloadDelete.contentDescription = "Supprimer le téléchargement de ${item.name.orEmpty()}"
                binding.downloadDelete.setOnClickListener { onDelete?.invoke(item) }
            }
            binding.root.setOnClickListener { onClick(item) }
            binding.root.setOnLongClickListener { onLongClick?.invoke(item) ?: false }
        }

        private fun loadPoster(url: String) {
            binding.poster.alpha = 1f
            binding.poster.contentDescription = null
            binding.poster.load(url.takeIf { it.isNotBlank() }) {
                placeholder(R.drawable.bg_logo)
                error(R.drawable.bg_logo)
                crossfade(true)
            }
        }
    }
}
