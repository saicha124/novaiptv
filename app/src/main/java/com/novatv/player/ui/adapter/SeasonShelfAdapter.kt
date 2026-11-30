package com.novatv.player.ui.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.novatv.player.R
import com.novatv.player.databinding.ItemSeasonShelfBinding
import com.novatv.player.model.VodEpisode
import com.novatv.player.model.VodSeason

/**
 * Une étagère par saison : en-tête « Saison N » avec compteur d'épisodes, puis
 * une rangée horizontale de vignettes, comme la fiche série de TiviMate.
 */
class SeasonShelfAdapter(
    private val fallbackImage: () -> String,
    private val onClick: (VodEpisode) -> Unit
) : RecyclerView.Adapter<SeasonShelfAdapter.Holder>() {

    private companion object {
        /** Nombre de frames pendant lesquelles on retente : la liste se mesure en deux temps. */
        const val FOCUS_ATTEMPTS = 10
    }

    private var seasons: List<VodSeason> = emptyList()
    private var list: RecyclerView? = null

    /** Dernier épisode focalisé par saison, pour que le compteur survive au recyclage. */
    private val focusedIndex = HashMap<Int, Int>()

    private var playedId: String? = null

    /** Session de prise de focus en cours : changer de numéro annule les tentatives. */
    private var focusSession = 0
    private var focusing = false

    /** Vignette qu'on s'apprête à focaliser ; toute autre cible annule la session. */
    private var focusTarget: View? = null

    private var observing: RecyclerView? = null

    /**
     * Si le focus part ailleurs pendant le défilement, c'est que l'utilisateur a
     * pris la main : on laisse tomber au lieu de lui reprendre le focus.
     */
    private val focusWatcher = ViewTreeObserver.OnGlobalFocusChangeListener { _, newFocus ->
        if (!focusing) return@OnGlobalFocusChangeListener
        if (newFocus === focusTarget) return@OnGlobalFocusChangeListener
        cancelFocus()
    }

    private fun cancelFocus() {
        focusSession++
        focusing = false
        focusTarget = null
    }

    fun submit(list: List<VodSeason>, played: String? = null) {
        seasons = list
        playedId = played
        focusedIndex.clear()
        notifyDataSetChanged()
    }

    fun markPlayed(id: String?) {
        if (playedId == id) return
        playedId = id
        notifyDataSetChanged()
    }

    /**
     * Amène la saison de l'épisode à l'écran et met le focus sur sa vignette.
     * Sans épisode connu, la fiche s'ouvre sur le premier épisode de la première saison.
     */
    fun focus(episodeId: String?) {
        val recyclerView = list ?: return
        if (seasons.isEmpty()) return
        val seasonPosition = seasons.indexOfFirst { season ->
            season.episodes.any { it.id == episodeId }
        }.takeIf { it >= 0 } ?: 0
        val episodePosition = seasons[seasonPosition].episodes
            .indexOfFirst { it.id == episodeId }
            .coerceAtLeast(0)

        val layoutManager = recyclerView.layoutManager as? LinearLayoutManager
        if (layoutManager != null) {
            layoutManager.scrollToPositionWithOffset(seasonPosition, 0)
        } else {
            recyclerView.scrollToPosition(seasonPosition)
        }
        focusSession++
        val session = focusSession
        focusing = true
        focusTarget = null
        focusHolder(recyclerView, seasonPosition, episodePosition, session, FOCUS_ATTEMPTS)
    }

    /**
     * La saison visée n'a pas forcément de vue tant que la liste n'a pas fini sa
     * passe de mesure : on retente frame par frame au lieu de viser la première
     * vignette de la saison.
     */
    private fun focusHolder(
        recyclerView: RecyclerView,
        seasonPosition: Int,
        episodePosition: Int,
        session: Int,
        attempts: Int
    ) {
        if (session != focusSession) return
        val holder = recyclerView.findViewHolderForAdapterPosition(seasonPosition) as? Holder
        if (holder != null) {
            holder.focusEpisode(episodePosition, session)
            return
        }
        if (attempts <= 0) return
        recyclerView.postOnAnimation {
            focusHolder(recyclerView, seasonPosition, episodePosition, session, attempts - 1)
        }
    }

    override fun getItemCount(): Int = seasons.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemSeasonShelfBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(seasons[position])

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        list = recyclerView
        observing = recyclerView
        recyclerView.viewTreeObserver.addOnGlobalFocusChangeListener(focusWatcher)
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        if (observing === recyclerView) {
            if (recyclerView.viewTreeObserver.isAlive) {
                recyclerView.viewTreeObserver.removeOnGlobalFocusChangeListener(focusWatcher)
            }
            observing = null
        }
        if (list === recyclerView) list = null
    }

    inner class Holder(private val binding: ItemSeasonShelfBinding) :
        RecyclerView.ViewHolder(binding.root) {

        private var seasonNumber = 0
        private var pendingFocus = -1

        private val episodes = EpisodeCardAdapter(fallbackImage, onClick) { index ->
            if (index >= 0) {
                focusedIndex[seasonNumber] = index
                showCounter(index)
            }
        }

        init {
            binding.seasonEpisodes.layoutManager =
                LinearLayoutManager(itemView.context, RecyclerView.HORIZONTAL, false)
            binding.seasonEpisodes.adapter = episodes
            binding.seasonEpisodes.itemAnimator = null
        }

        fun bind(season: VodSeason) {
            seasonNumber = season.number
            pendingFocus = -1
            binding.seasonTitle.text =
                itemView.context.getString(R.string.season_number, season.number)
            episodes.submit(season.episodes, playedId)
            val playedPosition = season.episodes.indexOfFirst { it.id == playedId }
            showCounter(focusedIndex[season.number] ?: playedPosition.coerceAtLeast(0))
        }

        fun focusEpisode(index: Int, session: Int) {
            pendingFocus = index
            binding.seasonEpisodes.scrollToPosition(index)
            tryFocus(session, FOCUS_ATTEMPTS)
        }

        private fun tryFocus(session: Int, attempts: Int) {
            val target = pendingFocus
            if (target < 0) return
            binding.seasonEpisodes.post {
                if (session != focusSession) {
                    pendingFocus = -1
                    return@post
                }
                if (pendingFocus != target) return@post
                val view = binding.seasonEpisodes.layoutManager?.findViewByPosition(target)
                if (view != null) {
                    pendingFocus = -1
                    focusTarget = view
                    view.requestFocus()
                    focusing = false
                } else if (attempts > 0) {
                    tryFocus(session, attempts - 1)
                }
            }
        }

        private fun showCounter(index: Int) {
            val total = episodes.itemCount
            binding.seasonCounter.text = if (total <= 0) {
                ""
            } else {
                "${index.coerceIn(0, total - 1) + 1} / $total"
            }
        }
    }
}
