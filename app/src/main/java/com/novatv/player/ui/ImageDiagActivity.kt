package com.novatv.player.ui

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.novatv.player.App
import com.novatv.player.R
import com.novatv.player.data.ImageDiagnostics
import com.novatv.player.data.Repo
import com.novatv.player.data.Store
import com.novatv.player.databinding.ActivityImageDiagBinding
import com.novatv.player.databinding.ItemImageHostBinding
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Diagnostic des images : hôtes contactés, code HTTP, identifiants Stalker
 * envoyés ou non, repli sans identifiants. Le rapport se choisit en texte
 * depuis cette page, ouverte depuis les réglages.
 */
class ImageDiagActivity : AppCompatActivity() {

    private lateinit var binding: ActivityImageDiagBinding
    private val repo: Repo by lazy { (application as App).repo }
    private val adapter = HostAdapter()

    private val exportReport = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val text = report()
        runCatching {
            contentResolver.openOutputStream(uri)?.use { stream ->
                stream.write(text.toByteArray(Charsets.UTF_8))
            } ?: error("flux indisponible")
        }.onSuccess {
            Toast.makeText(this, R.string.image_diag_exported, Toast.LENGTH_LONG).show()
        }.onFailure { error ->
            Toast.makeText(
                this,
                getString(R.string.image_diag_export_failed, error.message ?: "erreur"),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityImageDiagBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.hostList.layoutManager = LinearLayoutManager(this, RecyclerView.VERTICAL, false)
        binding.hostList.adapter = adapter
        binding.hostList.setHasFixedSize(false)

        binding.btnRefresh.setOnClickListener { render() }
        binding.btnClear.setOnClickListener {
            repo.imageDiagnostics.clear()
            render()
            Toast.makeText(this, R.string.image_diag_cleared, Toast.LENGTH_SHORT).show()
        }
        binding.btnExport.setOnClickListener { export() }

        // À la télécommande, ↓ depuis les boutons entre dans la liste même
        // quand elle est vide de focus (RecyclerView non focusable lui-même).
        val enterList = View.OnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.action == KeyEvent.ACTION_DOWN) {
                focusRow(0)
            } else {
                false
            }
        }
        binding.btnRefresh.setOnKeyListener(enterList)
        binding.btnExport.setOnKeyListener(enterList)
        binding.btnClear.setOnKeyListener(enterList)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun export() {
        val name = "novatv-images-${fileNameStamp()}.txt"
        runCatching { exportReport.launch(name) }
            .onFailure { saveToAppFolder(name) }
    }

    /** Sans sélecteur de documents (certaines box), on écrit dans le dossier de l'app. */
    private fun saveToAppFolder(name: String) {
        val dir = getExternalFilesDir(null) ?: filesDir
        val file = File(dir, name)
        runCatching { file.writeText(report()) }
            .onSuccess {
                Toast.makeText(
                    this,
                    getString(R.string.image_diag_saved, file.absolutePath),
                    Toast.LENGTH_LONG
                ).show()
            }
            .onFailure {
                Toast.makeText(
                    this,
                    getString(R.string.image_diag_export_failed, it.message ?: "erreur"),
                    Toast.LENGTH_LONG
                ).show()
            }
    }

    private fun render() {
        val store = repo.store
        val entries = repo.imageDiagnostics.entries()
        val total = entries.sumOf { it.requests }
        val mode = when (store.sourceMode) {
            Store.MODE_XTREAM -> getString(R.string.source_xtream)
            Store.MODE_STALKER -> getString(R.string.source_stalker)
            else -> getString(R.string.source_m3u)
        }
        val portal = portalHost()
        binding.summaryText.text = buildString {
            append("Source : ").append(mode)
            if (!portal.isNullOrBlank()) append(" · portail ").append(portal)
            append("\nAgent des images : ").append(repo.imageAgent)
            append("\n").append(entries.size).append(" hôte(s) · ")
            append(total).append(" requête(s) d'images")
        }

        binding.emptyText.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
        binding.hostList.visibility = if (entries.isEmpty()) View.GONE else View.VISIBLE
        adapter.submit(entries)
    }

    /** Donne le focus à une ligne de la liste, une fois la mise en page faite. */
    private fun focusRow(position: Int): Boolean {
        val manager = binding.hostList.layoutManager ?: return false
        val row = manager.findViewByPosition(position) ?: run {
            binding.hostList.scrollToPosition(position)
            null
        }
        if (row == null) return false
        row.requestFocus()
        return true
    }

    private fun report(): String {
        val version = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull().orEmpty().ifBlank { "?" }
        return repo.imageDiagnostics.report("NovaTV $version", repo.imageAgent, portalHost())
    }

    private fun portalHost(): String? {
        val store = repo.store
        if (store.sourceMode != Store.MODE_STALKER) return null
        return runCatching { java.net.URL(store.stalkerUrl).host }.getOrNull()
    }

    private fun fileNameStamp(): String =
        SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())

    private inner class HostAdapter : RecyclerView.Adapter<HostAdapter.Holder>() {
        private val items = mutableListOf<ImageDiagnostics.Entry>()

        fun submit(entries: List<ImageDiagnostics.Entry>) {
            items.clear()
            items.addAll(entries)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val b = ItemImageHostBinding.inflate(layoutInflater, parent, false)
            return Holder(b)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val entry = items[position]
            // En haut de la liste, ↑ revient aux boutons au lieu de sortir de l'écran.
            holder.binding.root.setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_DPAD_UP &&
                    event.action == KeyEvent.ACTION_DOWN &&
                    holder.bindingAdapterPosition == 0
                ) {
                    binding.btnRefresh.requestFocus()
                    true
                } else {
                    false
                }
            }
            holder.binding.hostText.text = entry.host
            holder.binding.statusText.text = repo.imageDiagnostics.statusLabel(entry)
            holder.binding.sessionText.text = repo.imageDiagnostics.sessionLabel(entry)
            holder.binding.fallbackText.text = repo.imageDiagnostics.fallbackLabel(entry)
            if (entry.lastPath.isBlank()) {
                holder.binding.pathText.visibility = View.GONE
            } else {
                holder.binding.pathText.visibility = View.VISIBLE
                holder.binding.pathText.text = "Dernière adresse : ${entry.lastPath}"
            }
        }

        override fun getItemCount(): Int = items.size

        inner class Holder(val binding: ItemImageHostBinding) : RecyclerView.ViewHolder(binding.root)
    }

    companion object {
        /** Ouvre le diagnostic depuis les réglages. */
        fun intent(context: Context) = android.content.Intent(context, ImageDiagActivity::class.java)
    }
}
