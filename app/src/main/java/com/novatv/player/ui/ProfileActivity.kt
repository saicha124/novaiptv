package com.novatv.player.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import com.novatv.player.App
import com.novatv.player.data.Profiles
import com.novatv.player.data.Repo
import com.novatv.player.data.Store
import com.novatv.player.databinding.ActivityProfilesBinding
import com.novatv.player.rec.Alarms
import com.novatv.player.ui.adapter.ProfileAdapter
import com.novatv.player.ui.adapter.ProfileRow
import com.novatv.player.util.Screen
import com.novatv.player.util.TimingLog

/**
 * Écran de démarrage : choix du profil. Chaque profil garde ses playlists, son
 * guide et ses favoris ; les réglages et caches sont rangés à son nom.
 */
class ProfileActivity : AppCompatActivity() {

    private lateinit var binding: ActivityProfilesBinding
    private val repo: Repo by lazy { (application as App).repo }
    private lateinit var adapter: ProfileAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Droit d'écriture dans Download sur Android 6 à 9 : sans lui, la copie
        // automatique du journal reste dans Android/data et n'apparaît pas.
        TimingLog.ensureDownloadPermission(this)
        binding = ActivityProfilesBinding.inflate(layoutInflater)
        setContentView(binding.root)

        Profiles.ensure(this)

        adapter = ProfileAdapter(
            onClick = { row -> enter(row.id) },
            onLongClick = { row -> manage(row) }
        )
        binding.profileList.layoutManager =
            GridLayoutManager(this, if (Screen.isTelevision(this)) 4 else 2)
        binding.profileList.adapter = adapter
        binding.btnAdd.setOnClickListener { addProfile() }

        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        TimingLog.onDownloadPermissionResult(this, requestCode, grantResults)
    }

    private fun refresh() {
        val profiles = Profiles.list(this)
        val last = Profiles.last(this)
        binding.profileList.visibility = if (profiles.isEmpty()) View.GONE else View.VISIBLE
        adapter.submit(
            profiles.map { profile ->
                val count = Profiles.playlistCount(this, profile.id)
                val source = when (count) {
                    0 -> "Aucune playlist"
                    1 -> "1 playlist"
                    else -> "$count playlists"
                }
                ProfileRow(profile.id, profile.name, "$source · ${profile.id}")
            }
        )
        binding.btnAdd.text = if (profiles.isEmpty()) "Créer un profil" else "+  Nouveau profil"
        binding.profileList.post {
            val index = profiles.indexOfFirst { it.id == last }.coerceAtLeast(0)
            val holder = binding.profileList.findViewHolderForAdapterPosition(index)
            if (holder == null) binding.btnAdd.requestFocus()
            else holder.itemView.requestFocus()
        }
    }

    private fun enter(id: String) {
        val t0 = System.currentTimeMillis()
        TimingLog.log("profil: enter debut ($id)")
        Profiles.select(this, id)
        // Les données du profil précédent ne doivent pas rester en mémoire.
        repo.resetForProfile()
        runCatching { Alarms.rescheduleAll(this, Store(this)) }
        TimingLog.log("profil: données réinitialisées en ${System.currentTimeMillis() - t0} ms")
        // L'application s'ouvre sur l'accueil, pas sur la TV.
        startActivity(
            Intent(this, HomeActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        )
        finish()
        TimingLog.log("profil: accueil lancé en ${System.currentTimeMillis() - t0} ms")
    }

    private fun addProfile() {
        val input = EditText(this).apply {
            hint = "Nom du profil"
            setText("Profil ${Profiles.list(this@ProfileActivity).size + 1}")
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("Nouveau profil")
            .setMessage("Ce profil aura ses propres playlists et ses propres favoris.")
            .setView(wrap(input))
            .setPositiveButton("Créer") { _, _ ->
                val profile = Profiles.add(this, input.text.toString())
                refresh()
                enter(profile.id)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun manage(row: ProfileRow) {
        val labels = arrayOf("Ouvrir", "Renommer", "Supprimer")
        AlertDialog.Builder(this)
            .setTitle(row.name)
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> enter(row.id)
                    1 -> rename(row)
                    2 -> delete(row)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun rename(row: ProfileRow) {
        val input = EditText(this).apply {
            setText(row.name)
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("Renommer le profil")
            .setView(wrap(input))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                Profiles.rename(this, row.id, input.text.toString())
                refresh()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun delete(row: ProfileRow) {
        if (Profiles.list(this).size <= 1) {
            AlertDialog.Builder(this)
                .setTitle("Suppression impossible")
                .setMessage("Gardez au moins un profil.")
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Supprimer « ${row.name} » ?")
            .setMessage("Ses playlists, son guide et ses favoris seront effacés.")
            .setPositiveButton("Supprimer") { _, _ ->
                if (Profiles.remove(this, row.id) && Store.currentProfile == row.id) {
                    Store.currentProfile = ""
                    repo.resetForProfile()
                }
                refresh()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun wrap(view: View): View = FrameLayout(this).apply {
        setPadding(48, 16, 48, 0)
        addView(view)
    }
}
