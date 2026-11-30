package com.novatv.player.ui.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.novatv.player.databinding.ItemProgramBinding
import com.novatv.player.model.Program
import com.novatv.player.util.onTvLongClick

data class ProgramCell(
    val title: String,
    val time: String,
    val widthPx: Int,
    val selectable: Boolean,
    val program: Program? = null
)

class ProgramAdapter(
    private val onClick: (ProgramCell) -> Unit,
    private val onLongClick: ((ProgramCell) -> Unit)? = null
) : RecyclerView.Adapter<ProgramAdapter.Holder>() {

    private val items = ArrayList<ProgramCell>()

    fun submit(cells: List<ProgramCell>) {
        items.clear()
        items.addAll(cells)
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemProgramBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val cell = items[position]
        holder.binding.root.layoutParams = RecyclerView.LayoutParams(
            cell.widthPx,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        holder.binding.title.text = cell.title
        holder.binding.time.text = cell.time
        holder.binding.time.visibility = if (cell.time.isBlank()) View.GONE else View.VISIBLE
        holder.binding.root.isFocusable = cell.selectable
        holder.binding.root.isClickable = cell.selectable
        holder.binding.root.setOnClickListener { if (cell.selectable) onClick(cell) }
        val action = onLongClick
        if (cell.selectable && action != null && cell.program != null) {
            holder.binding.root.onTvLongClick { action(cell) }
        }
    }

    class Holder(val binding: ItemProgramBinding) : RecyclerView.ViewHolder(binding.root)
}
