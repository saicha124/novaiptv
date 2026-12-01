package com.novatv.player.ui.adapter

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.novatv.player.databinding.ItemGroupBinding
import com.novatv.player.model.GroupItem
import com.novatv.player.util.onTvLongClick

class GroupAdapter(
    private val onClick: (GroupItem) -> Unit,
    private val onLongClick: ((GroupItem) -> Unit)? = null
) : RecyclerView.Adapter<GroupAdapter.Holder>() {

    private val items = ArrayList<GroupItem>()
    private var selectedKey = "all"

    fun submit(groups: List<GroupItem>, selected: String) {
        items.clear()
        items.addAll(groups)
        selectedKey = selected
        notifyDataSetChanged()
    }

    fun setSelected(key: String) {
        selectedKey = key
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemGroupBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        holder.binding.text.text = item.title
        val selected = item.key == selectedKey
        holder.binding.text.isSelected = selected
        holder.binding.text.setTypeface(
            holder.binding.text.typeface,
            if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL
        )
        holder.binding.text.contentDescription = item.title
        holder.binding.text.setOnClickListener { onClick(item) }
        // La sélection (rouge) vient du seul état « selected » : le focus ne la
        // modifie pas, sinon toutes les catégories visitées restaient rouges.
        onLongClick?.let { action -> holder.binding.text.onTvLongClick { action(item) } }
    }

    class Holder(val binding: ItemGroupBinding) : RecyclerView.ViewHolder(binding.root)
}
