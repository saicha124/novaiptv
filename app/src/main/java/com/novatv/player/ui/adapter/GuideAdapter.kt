package com.novatv.player.ui.adapter

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.novatv.player.databinding.ItemGuideRowBinding
import com.novatv.player.model.Channel
import com.novatv.player.model.Program
import com.novatv.player.util.formatTime

/**
 * Chaînes d'un bouquet, chacune avec sa bande de programmes. Le bouquet est
 * choisi avant : le tableau ne montre donc qu'une seule catégorie à la fois,
 * ce qui reste fluide même sur un portail de plusieurs milliers de chaînes.
 */
class GuideAdapter(
    private val startMs: Long,
    private val endMs: Long,
    private val pxPerMinute: Float,
    private val minWidthPx: Int,
    private val programsProvider: (Channel) -> List<Program>,
    private val onChannelClick: (Channel) -> Unit,
    private val scrollSync: ScrollSync,
    private val onProgramLongClick: ((Channel, Program) -> Unit)? = null,
    private val nameOf: (Channel) -> String = { it.name }
) : RecyclerView.Adapter<GuideAdapter.RowHolder>() {

    private var channels: List<Channel> = emptyList()

    /** Remplace la grille affichée (ouverture d'un bouquet). */
    fun submit(list: List<Channel>) {
        channels = list
        notifyDataSetChanged()
    }

    /**
     * Relit les programmes des lignes affichées (guide internet arrivé après
     * l'ouverture). Les programmes sont lus au moment de la liaison : les
     * chaînes n'ayant pas bougé, aucune ligne n'est reconstruite.
     */
    fun refresh() = notifyDataSetChanged()

    override fun getItemCount(): Int = channels.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowHolder =
        RowHolder(ItemGuideRowBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: RowHolder, position: Int) {
        holder.bind(channels[position])
    }

    inner class RowHolder(private val binding: ItemGuideRowBinding) :
        RecyclerView.ViewHolder(binding.root) {

        private var channel: Channel? = null
        private val programAdapter = ProgramAdapter(
            onClick = { channel?.let(onChannelClick) },
            onLongClick = { cell ->
                val selected = cell.program
                if (selected != null) channel?.let { onProgramLongClick?.invoke(it, selected) }
            }
        )

        init {
            binding.programs.layoutManager =
                LinearLayoutManager(binding.root.context, RecyclerView.HORIZONTAL, false)
            binding.programs.adapter = programAdapter
            binding.programs.itemAnimator = null
            scrollSync.attach(binding.programs)
        }

        fun bind(item: Channel) {
            channel = item
            binding.channelName.text = nameOf(item)
            binding.channelName.setOnClickListener { onChannelClick(item) }

            val programs = programsProvider(item).filter { it.stop > startMs && it.start < endMs }
            val cells = programs.map { program ->
                val minutes = ((program.stop - program.start) / 60_000L).toInt().coerceAtLeast(1)
                ProgramCell(
                    title = program.title,
                    time = "${formatTime(program.start)} - ${formatTime(program.stop)}",
                    widthPx = (minutes * pxPerMinute).toInt().coerceAtLeast(minWidthPx),
                    selectable = true,
                    program = program
                )
            }
            if (cells.isEmpty()) {
                programAdapter.submit(
                    listOf(
                        ProgramCell(
                            title = "Programme non communiqué",
                            time = "",
                            widthPx = (120 * pxPerMinute).toInt().coerceAtLeast(minWidthPx),
                            selectable = false
                        )
                    )
                )
            } else {
                programAdapter.submit(cells)
            }
        }
    }
}
