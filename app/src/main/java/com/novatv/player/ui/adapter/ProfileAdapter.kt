package com.novatv.player.ui.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.novatv.player.databinding.ItemProfileBinding

data class ProfileRow(
    val id: String,
    val name: String,
    val subtitle: String
)

class ProfileAdapter(
    private val onClick: (ProfileRow) -> Unit,
    private val onLongClick: (ProfileRow) -> Unit
) : RecyclerView.Adapter<ProfileAdapter.Holder>() {

    private val items = ArrayList<ProfileRow>()

    fun submit(list: List<ProfileRow>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemProfileBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position])
    }

    inner class Holder(private val binding: ItemProfileBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(row: ProfileRow) {
            binding.name.text = row.name
            binding.subtitle.text = row.subtitle
            binding.subtitle.visibility =
                if (row.subtitle.isBlank()) View.GONE else View.VISIBLE
            binding.root.setOnClickListener { onClick(row) }
            binding.root.setOnLongClickListener {
                onLongClick(row)
                true
            }
        }
    }
}
