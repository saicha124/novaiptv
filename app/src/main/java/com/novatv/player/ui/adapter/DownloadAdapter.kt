package com.novatv.player.ui.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.novatv.player.R
import com.novatv.player.databinding.ItemDownloadBinding

/** Ligne affichée dans l'écran « Téléchargements ». */
data class DownloadRow(
    val id: String,
    val title: String,
    val status: String,
    val progress: Int,
    val showProgress: Boolean,
    val error: Boolean,
    val completed: Boolean,
    val showCancel: Boolean,
    val showRetry: Boolean
)

/** Liste verticale des téléchargements hors-ligne (style de l'écran Téléch.). */
class DownloadAdapter(
    private val onOpen: (DownloadRow) -> Unit,
    private val onCancel: (DownloadRow) -> Unit,
    private val onRetry: (DownloadRow) -> Unit,
    private val onDelete: (DownloadRow) -> Unit
) : RecyclerView.Adapter<DownloadAdapter.Holder>() {

    private val rows = ArrayList<DownloadRow>()

    fun submit(list: List<DownloadRow>) {
        rows.clear()
        rows.addAll(list)
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemDownloadBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(rows[position])
    }

    inner class Holder(private val binding: ItemDownloadBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(row: DownloadRow) {
            val ctx = binding.root.context
            val accent = ContextCompat.getColor(ctx, R.color.accent)
            val danger = ContextCompat.getColor(ctx, R.color.danger)
            val done = ContextCompat.getColor(ctx, R.color.accent2)

            binding.downloadTitle.text = row.title
            binding.downloadStatus.text = row.status

            binding.downloadTile.setBackgroundResource(
                when {
                    row.error -> R.drawable.bg_download_tile_error
                    row.completed -> R.drawable.bg_download_tile_done
                    else -> R.drawable.bg_download_tile
                }
            )
            binding.downloadStateIcon.setImageResource(
                if (row.error) R.drawable.ic_alert else R.drawable.ic_download
            )
            binding.downloadStateIcon.setColorFilter(
                when {
                    row.error -> danger
                    row.completed -> done
                    else -> accent
                }
            )

            binding.downloadBar.visibility = if (row.showProgress) View.VISIBLE else View.GONE
            binding.downloadBar.progress = row.progress

            binding.downloadCancel.visibility = if (row.showCancel) View.VISIBLE else View.GONE
            binding.downloadCancel.setOnClickListener { onCancel(row) }
            binding.downloadRetry.visibility = if (row.showRetry) View.VISIBLE else View.GONE
            binding.downloadRetry.setOnClickListener { onRetry(row) }
            binding.downloadDelete.setOnClickListener { onDelete(row) }

            binding.root.setOnClickListener { onOpen(row) }
        }
    }
}
