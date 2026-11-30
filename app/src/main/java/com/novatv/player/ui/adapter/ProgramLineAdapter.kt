package com.novatv.player.ui.adapter

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.novatv.player.databinding.ItemProgramLineBinding
import com.novatv.player.model.Program
import com.novatv.player.util.formatTime

class ProgramLineAdapter(
    private val onClick: (Program) -> Unit
) : RecyclerView.Adapter<ProgramLineAdapter.Holder>() {

    private val items = ArrayList<Program>()

    fun submit(list: List<Program>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemProgramLineBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position])
    }

    inner class Holder(private val binding: ItemProgramLineBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(program: Program) {
            binding.time.text = "${formatTime(program.start)} - ${formatTime(program.stop)}"
            binding.title.text = program.title
            binding.desc.text = program.desc
            binding.desc.visibility = if (program.desc.isBlank()) ViewGroup.GONE else ViewGroup.VISIBLE
            binding.root.setOnClickListener { onClick(program) }
        }
    }
}
