package com.novatv.player.ui.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.novatv.player.databinding.ItemLockBinding

data class LockRow(
    val key: String,
    val title: String,
    val subtitle: String,
    val locked: Boolean,
    val header: Boolean = false
)

class LockAdapter(
    private val onToggle: (LockRow) -> Unit
) : RecyclerView.Adapter<LockAdapter.Holder>() {

    private val items = ArrayList<LockRow>()

    fun submit(list: List<LockRow>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemLockBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position])
    }

    inner class Holder(private val binding: ItemLockBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(row: LockRow) {
            if (row.header) {
                binding.root.isFocusable = false
                binding.root.isClickable = false
                binding.title.text = row.title
                binding.subtitle.visibility = View.GONE
                binding.lock.visibility = View.GONE
                binding.root.setBackgroundColor(0x00000000)
                return
            }
            binding.root.isFocusable = true
            binding.root.isClickable = true
            binding.title.text = row.title
            binding.subtitle.text = row.subtitle
            binding.subtitle.visibility =
                if (row.subtitle.isBlank()) View.GONE else View.VISIBLE
            binding.lock.text = if (row.locked) "🔒" else "🔓"
            binding.root.setOnClickListener { onToggle(row) }
        }
    }
}
