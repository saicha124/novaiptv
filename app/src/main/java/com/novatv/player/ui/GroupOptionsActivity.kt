package com.novatv.player.ui

import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.novatv.player.App
import com.novatv.player.R
import com.novatv.player.data.GroupPref
import com.novatv.player.data.Repo
import com.novatv.player.databinding.ActivityGroupOptionsBinding
import com.novatv.player.util.Parental

/** Options d'une catégorie : nom, tri, favoris, masquage, verrou, EPG, lecteur externe. */
class GroupOptionsActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_GROUP = "group"
    }

    private lateinit var binding: ActivityGroupOptionsBinding
    private val repo: Repo by lazy { (application as App).repo }
    private lateinit var group: String
    private lateinit var pref: GroupPref

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityGroupOptionsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        group = intent.getStringExtra(EXTRA_GROUP).orEmpty()
        if (group.isBlank()) {
            finish()
            return
        }
        pref = repo.store.groupPref(group)
        binding.groupTitle.text = "$group · ${repo.membersOfGroup(group).size} chaînes"
        binding.groupName.setText(pref.name)
        bindButtons()

        binding.btnRestoreName.setOnClickListener {
            binding.groupName.setText("")
            persist(pref.copy(name = ""))
        }
        binding.btnSort.setOnClickListener { chooseSort() }
        binding.btnFavOnly.setOnClickListener {
            persist(pref.copy(favoritesOnly = !pref.favoritesOnly))
        }
        binding.btnHidden.setOnClickListener {
            persist(pref.copy(hidden = !pref.hidden))
        }
        binding.btnLocked.setOnClickListener { toggleLock() }
        binding.btnExternal.setOnClickListener {
            persist(pref.copy(external = !pref.external))
        }
        binding.btnOffsetMinus.setOnClickListener {
            persist(pref.copy(epgOffset = pref.epgOffset - 30))
        }
        binding.btnOffsetPlus.setOnClickListener {
            persist(pref.copy(epgOffset = pref.epgOffset + 30))
        }
        binding.btnDone.setOnClickListener {
            val name = binding.groupName.text.toString().trim()
            persist(pref.copy(name = name))
            finish()
        }
        binding.btnSort.requestFocus()
    }

    private fun persist(updated: GroupPref) {
        pref = updated
        repo.store.saveGroupPref(group, updated)
        bindButtons()
    }

    private fun bindButtons() {
        val sortLabel = when (pref.sort) {
            GroupPref.SORT_NAME -> "Nom"
            GroupPref.SORT_WATCH -> "Durée de visionnage"
            else -> "Ordre de la playlist"
        }
        binding.btnSort.text = "Tri : $sortLabel"
        binding.btnFavOnly.text =
            if (pref.favoritesOnly) "Favoris seulement : oui" else "Favoris seulement : non"
        binding.btnHidden.text = if (pref.hidden) "Groupe masqué" else "Masquer le groupe"
        val locked = repo.store.lockedGroups.contains(group)
        binding.btnLocked.text = if (locked) "Verrouillé (PIN)" else "Verrouiller (PIN)"
        binding.btnExternal.text =
            if (pref.external) "Lecteur externe : oui" else "Lecteur externe : non"
        binding.offsetText.text = "${pref.epgOffset} min"
    }

    private fun chooseSort() {
        val labels = arrayOf("Ordre de la playlist", "Nom (A → Z)", "Durée de visionnage")
        val values = arrayOf(GroupPref.SORT_PLAYLIST, GroupPref.SORT_NAME, GroupPref.SORT_WATCH)
        val current = values.indexOf(pref.sort).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Tri des chaînes")
            .setSingleChoiceItems(labels, current) { dialog, which ->
                persist(pref.copy(sort = values[which]))
                dialog.dismiss()
            }
            .show()
    }

    private fun toggleLock() {
        val store = repo.store
        val locked = store.lockedGroups
        val isLocked = locked.contains(group)
        val apply = {
            if (isLocked) locked.remove(group) else locked.add(group)
            store.lockedGroups = locked
            bindButtons()
        }
        if (isLocked) {
            Parental.requestPin(this, getString(R.string.locks_unlock)) { apply() }
        } else {
            if (store.parentalPin.isBlank()) {
                AlertDialog.Builder(this)
                    .setTitle(R.string.parental_title)
                    .setMessage("Définissez d'abord un code PIN dans Réglages › Contrôle parental.")
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            } else {
                apply()
            }
        }
    }
}
