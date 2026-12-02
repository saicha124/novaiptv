package com.novatv.player.ui.adapter

import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.novatv.player.databinding.ItemGroupBinding
import com.novatv.player.model.GroupItem
import com.novatv.player.util.onTvLongClick
import java.util.Locale

/**
 * Colonne des catégories : chaque entrée porte une icône, son libellé et le
 * nombre de chaînes qu'elle contient. La sélection ne re-lie que les deux
 * entrées concernées au lieu de toute la liste.
 */
class GroupAdapter(
    private val onClick: (GroupItem) -> Unit,
    private val onLongClick: ((GroupItem) -> Unit)? = null
) : RecyclerView.Adapter<GroupAdapter.Holder>() {

    private val items = ArrayList<GroupItem>()
    private var selectedKey = "all"

    fun submit(groups: List<GroupItem>, selected: String) {
        if (items == groups && selectedKey == selected) return
        items.clear()
        items.addAll(groups)
        selectedKey = selected
        notifyDataSetChanged()
    }

    fun setSelected(key: String) {
        if (key == selectedKey) return
        val previous = items.indexOfFirst { it.key == selectedKey }
        val next = items.indexOfFirst { it.key == key }
        selectedKey = key
        if (previous >= 0) notifyItemChanged(previous)
        if (next >= 0) notifyItemChanged(next)
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemGroupBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        val binding = holder.binding
        val selected = item.key == selectedKey
        binding.text.text = item.title
        binding.count.text = countLabel(item.count)
        binding.count.visibility = if (item.count > 0) View.VISIBLE else View.GONE
        binding.icon.text = iconOf(item)
        binding.root.isSelected = selected
        binding.selectedBar.visibility = if (selected) View.VISIBLE else View.INVISIBLE
        // La sélection (rouge) vient du seul état « selected » : le focus ne la
        // modifie pas, sinon toutes les catégories visitées restaient rouges.
        binding.text.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        binding.root.contentDescription =
            if (item.count > 0) "${item.title}, ${countLabel(item.count)}" else item.title
        binding.root.setOnClickListener { onClick(item) }
        onLongClick?.let { action -> binding.root.onTvLongClick { action(item) } }
    }

    private fun countLabel(count: Int): String = when {
        count > 1 -> "$count chaînes"
        count == 1 -> "1 chaîne"
        else -> ""
    }

    /** Icône lisible d'après le type d'entrée puis le nom de la catégorie. */
    private fun iconOf(item: GroupItem): String {
        when (item.kind) {
            GroupItem.Kind.FAVORITES -> return if (item.key == "mylist") "✓" else "★"
            GroupItem.Kind.RECENTS -> return "🕘"
            GroupItem.Kind.ALL -> return "▦"
            GroupItem.Kind.GROUP -> Unit
        }
        val name = item.title.lowercase(Locale.ROOT)
        return when {
            name.contains("sport") -> "⚽"
            name.contains("cinema") || name.contains("cinéma") ||
                name.contains("film") || name.contains("movie") || name.contains("vod") -> "🎬"
            name.contains("serie") || name.contains("série") -> "🎞"
            name.contains("info") || name.contains("news") ||
                name.contains("actualit") -> "📰"
            name.contains("jeunesse") || name.contains("enfant") ||
                name.contains("kids") || name.contains("junior") ||
                name.contains("toon") -> "🧸"
            name.contains("musique") || name.contains("music") ||
                name.contains("radio") -> "🎵"
            name.contains("document") || name.contains("découverte") ||
                name.contains("decouverte") -> "🌍"
            name.contains("arabe") || name.contains("arab") ||
                name.contains("maroc") || name.contains("alger") ||
                name.contains("tunis") || name.contains("egypt") -> "🕌"
            name.contains("relig") || name.contains("islam") -> "🕌"
            name.contains("france") || name.contains("français") ||
                name.contains("francais") -> "🇫🇷"
            else -> "📁"
        }
    }

    class Holder(val binding: ItemGroupBinding) : RecyclerView.ViewHolder(binding.root)
}
