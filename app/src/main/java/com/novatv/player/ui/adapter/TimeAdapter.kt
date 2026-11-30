package com.novatv.player.ui.adapter

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.novatv.player.databinding.ItemTimeBinding

class TimeAdapter(
    private val labels: List<String>,
    private val itemWidthPx: Int
) : RecyclerView.Adapter<TimeAdapter.Holder>() {

    override fun getItemCount(): Int = labels.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemTimeBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        binding.root.layoutParams = RecyclerView.LayoutParams(
            itemWidthPx,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.binding.root.text = labels[position]
    }

    class Holder(val binding: ItemTimeBinding) : RecyclerView.ViewHolder(binding.root)
}
