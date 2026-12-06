package com.novatv.player.ui.adapter

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.novatv.player.databinding.ItemRecordingBinding
import com.novatv.player.model.Recording
import com.novatv.player.util.formatDay
import com.novatv.player.util.formatSize
import com.novatv.player.util.formatTime

class RecordingAdapter(
    private val onClick: (Recording) -> Unit,
    private val onLongClick: (Recording) -> Unit,
    private val onDelete: (Recording) -> Unit = {}
) : RecyclerView.Adapter<RecordingAdapter.Holder>() {

    private val items = ArrayList<Recording>()

    fun submit(list: List<Recording>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemRecordingBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position])
    }

    inner class Holder(private val binding: ItemRecordingBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(recording: Recording) {
            binding.name.text = recording.name
            binding.meta.text =
                "${formatDay(recording.start)} · ${formatTime(recording.start)} · ${formatSize(recording.size)}"
            binding.root.setOnClickListener { onClick(recording) }
            binding.root.setOnLongClickListener {
                onLongClick(recording)
                true
            }
            binding.btnDelete.setOnClickListener { onDelete(recording) }
        }
    }
}