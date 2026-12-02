package com.novatv.player.ui.adapter

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.novatv.player.databinding.ItemGuideHeaderBinding
import com.novatv.player.databinding.ItemGuideRowBinding
import com.novatv.player.model.Channel
import com.novatv.player.model.Program
import com.novatv.player.util.formatTime

/** Ligne du guide : un intertitre de catégorie ou une chaîne avec ses programmes. */
sealed class GuideEntry {
    data class Category(val title: String, val count: Int) : GuideEntry()
    data class Row(val channel: Channel) : GuideEntry()
}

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
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private companion object {
        const val TYPE_CATEGORY = 0
        const val TYPE_ROW = 1
    }

    private var entries: List<GuideEntry> = emptyList()

    /** Remplace la grille affichée (ouverture, changement de catégorie). */
    fun submit(list: List<GuideEntry>) {
        entries = list
        notifyDataSetChanged()
    }

    /**
     * Relit les programmes des lignes affichées (guide internet arrivé après
     * l'ouverture). Les programmes sont lus au moment de la liaison : les
     * chaînes n'ayant pas bougé, aucune entrée n'est reconstruite.
     */
    fun refresh() = notifyDataSetChanged()

    override fun getItemCount(): Int = entries.size

    override fun getItemViewType(position: Int): Int =
        if (entries[position] is GuideEntry.Category) TYPE_CATEGORY else TYPE_ROW

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_CATEGORY) {
            CategoryHolder(ItemGuideHeaderBinding.inflate(inflater, parent, false))
        } else {
            RowHolder(ItemGuideRowBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val entry = entries[position]) {
            is GuideEntry.Category -> (holder as CategoryHolder).bind(entry)
            is GuideEntry.Row -> (holder as RowHolder).bind(entry.channel)
        }
    }

    private class CategoryHolder(private val binding: ItemGuideHeaderBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(entry: GuideEntry.Category) {
            binding.categoryName.text = entry.title.uppercase()
            binding.categoryCount.text = entry.count.toString()
        }
    }

    private inner class RowHolder(private val binding: ItemGuideRowBinding) :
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
