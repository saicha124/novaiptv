package com.novatv.player.ui

import android.content.Intent
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.novatv.player.R
import com.novatv.player.data.ReminderItem
import com.novatv.player.data.Repo
import com.novatv.player.model.Channel
import com.novatv.player.rec.Alarms
import com.novatv.player.rec.RecordingService
import com.novatv.player.util.DecoderSelector
import com.novatv.player.util.Parental
import com.novatv.player.util.formatTime
import com.novatv.player.util.openExternalPlayer
import kotlinx.coroutines.launch
import java.util.UUID

/** Menu contextuel d'une chaîne (appui long), identique aux options de TiviMate. */
object ChannelOptions {

    fun show(
        activity: AppCompatActivity,
        repo: Repo,
        channel: Channel,
        onWatch: () -> Unit,
        onChanged: () -> Unit
    ) {
        val store = repo.store
        val favorite = repo.isFavorite(channel.id)
        val inList = store.myList.contains(channel.id)
        val locked = store.lockedChannels.contains(channel.id)
        val hidden = store.hiddenChannels.contains(channel.id)
        val recording = store.activeRecPath.isNotBlank()

        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()

        fun add(label: String, action: () -> Unit) {
            labels.add(label)
            actions.add(action)
        }

        add("▶  Regarder") { onWatch() }
        add("Ouvrir dans un lecteur externe") {
            activity.lifecycleScope.launch {
                openExternalPlayer(activity, repo.streamUrl(channel), repo.displayName(channel))
            }
        }
        add("Renommer la chaîne…") { rename(activity, repo, channel, onChanged) }
        add("Décodeur de la chaîne…") { decoders(activity, repo, channel, onChanged) }
        add(if (recording) "■  Arrêter l'enregistrement" else "●  Enregistrer maintenant") {
            if (recording) {
                RecordingService.stop(activity)
                Toast.makeText(activity, R.string.recording_stopped, Toast.LENGTH_SHORT).show()
            } else {
                activity.lifecycleScope.launch {
                    RecordingService.start(activity, repo.streamUrl(channel), channel.name)
                    Toast.makeText(activity, R.string.recording_started, Toast.LENGTH_SHORT)
                        .show()
                }
            }
        }
        add("Enregistrement programmé…") {
            activity.startActivity(
                Intent(activity, ScheduleActivity::class.java)
                    .putExtra(ScheduleActivity.EXTRA_CHANNEL_ID, channel.id)
            )
        }
        add(if (inList) "Retirer de Ma liste" else "Ajouter à Ma liste") {
            val list = store.myList
            if (inList) list.remove(channel.id) else list.add(channel.id)
            store.myList = list
            toast(activity, if (inList) "Retiré de Ma liste" else "Ajouté à Ma liste")
            onChanged()
        }
        if (store.recents.contains(channel.id)) {
            add("Retirer de l'historique") {
                store.recents = store.recents.filterNot { it == channel.id }
                toast(activity, "Chaîne retirée de l'historique")
                onChanged()
            }
        }
        add("Description du programme") { showProgram(activity, repo, channel) }
        add(if (favorite) "Retirer des favoris" else "Ajouter aux favoris") {
            repo.toggleFavorite(channel.id)
            toast(activity, if (favorite) "Retiré des favoris" else "Ajouté aux favoris")
            onChanged()
        }
        add(if (locked) "Déverrouiller la chaîne" else "Verrouiller la chaîne (PIN)") {
            toggleLock(activity, repo, channel, locked, onChanged)
        }
        add(if (hidden) "Afficher la chaîne" else "Masquer la chaîne") {
            val set = store.hiddenChannels
            if (hidden) set.remove(channel.id) else set.add(channel.id)
            store.hiddenChannels = set
            toast(activity, if (hidden) "Chaîne affichée" else "Chaîne masquée")
            onChanged()
        }
        add("Affecter une source EPG…") { assignEpg(activity, repo, channel, onChanged) }
        add("Rappel du prochain programme") { addReminder(activity, repo, channel) }
        val now = repo.programAt(channel)
        val reminder = now?.let { repo.store.reminderFor(channel.id, it.start) }
        if (reminder != null) {
            add("Supprimer le rappel du programme") {
                repo.store.removeReminder(reminder.id)
                toast(activity, "Rappel supprimé")
            }
        }
        add("Options de la catégorie…") {
            if (channel.group.isBlank()) {
                toast(activity, "Cette chaîne n'appartient à aucune catégorie")
            } else {
                activity.startActivity(
                    Intent(activity, GroupOptionsActivity::class.java)
                        .putExtra(GroupOptionsActivity.EXTRA_GROUP, channel.group)
                )
            }
        }

        AlertDialog.Builder(activity)
            .setTitle(repo.displayName(channel))
            .setItems(labels.toTypedArray()) { _, which -> actions[which].invoke() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun toast(activity: AppCompatActivity, text: String) =
        Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()

    /** Nom d'affichage propre à la chaîne ; « Nom d'origine » efface le renommage. */
    private fun rename(
        activity: AppCompatActivity,
        repo: Repo,
        channel: Channel,
        onChanged: () -> Unit
    ) {
        val field = EditText(activity).apply {
            setText(repo.displayName(channel))
            setSelection(text.length)
            setPadding(48, 32, 48, 32)
        }
        AlertDialog.Builder(activity)
            .setTitle("Renommer la chaîne")
            .setView(field)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                repo.store.setChannelName(channel.id, field.text.toString().trim())
                toast(activity, "Chaîne renommée")
                onChanged()
            }
            .setNeutralButton("Nom d'origine") { _, _ ->
                repo.store.setChannelName(channel.id, "")
                toast(activity, "Nom d'origine rétabli")
                onChanged()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Décodeurs vidéo/audio de cette chaîne, sinon le réglage global. */
    private fun decoders(
        activity: AppCompatActivity,
        repo: Repo,
        channel: Channel,
        onChanged: () -> Unit
    ) {
        val video = repo.store.channelVideoDecoder[channel.id].orEmpty()
        val audio = repo.store.channelAudioDecoder[channel.id].orEmpty()
        AlertDialog.Builder(activity)
            .setTitle("Décodeur · ${repo.displayName(channel)}")
            .setItems(
                arrayOf("Vidéo : ${decoderLabel(video)}", "Audio : ${decoderLabel(audio)}")
            ) { _, which ->
                val isVideo = which == 0
                pickDecoder(
                    activity,
                    if (isVideo) "Décodeur vidéo" else "Décodeur audio",
                    if (isVideo) video else audio
                ) { mode ->
                    if (isVideo) {
                        val map = repo.store.channelVideoDecoder
                        if (mode.isBlank()) map.remove(channel.id) else map[channel.id] = mode
                        repo.store.channelVideoDecoder = map
                    } else {
                        val map = repo.store.channelAudioDecoder
                        if (mode.isBlank()) map.remove(channel.id) else map[channel.id] = mode
                        repo.store.channelAudioDecoder = map
                    }
                    toast(activity, "Décodeur enregistré")
                    onChanged()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun pickDecoder(
        activity: AppCompatActivity,
        title: String,
        current: String,
        onPick: (String) -> Unit
    ) {
        val values = arrayOf(
            "",
            DecoderSelector.MODE_AUTO,
            DecoderSelector.MODE_HARDWARE,
            DecoderSelector.MODE_SOFTWARE
        )
        val labels = arrayOf(
            "Réglage global",
            "Automatique",
            "Matériel uniquement",
            "Logiciel uniquement"
        )
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setSingleChoiceItems(labels, values.indexOf(current).coerceAtLeast(0)) { dialog, which ->
                onPick(values[which])
                dialog.dismiss()
            }
            .show()
    }

    private fun decoderLabel(mode: String): String = when (mode) {
        DecoderSelector.MODE_HARDWARE -> "matériel"
        DecoderSelector.MODE_SOFTWARE -> "logiciel"
        DecoderSelector.MODE_AUTO -> "automatique"
        else -> "réglage global"
    }

    private fun showProgram(activity: AppCompatActivity, repo: Repo, channel: Channel) {
        val now = repo.programAt(channel)
        if (now == null) {
            AlertDialog.Builder(activity)
                .setTitle(channel.name)
                .setMessage(R.string.no_program)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        val message = buildString {
            append("${formatTime(now.start)} - ${formatTime(now.stop)}\n\n")
            append(now.desc.ifBlank { "Aucune description fournie par le guide." })
        }
        AlertDialog.Builder(activity)
            .setTitle(now.title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun toggleLock(
        activity: AppCompatActivity,
        repo: Repo,
        channel: Channel,
        locked: Boolean,
        onChanged: () -> Unit
    ) {
        val store = repo.store
        if (!locked && store.parentalPin.isBlank()) {
            AlertDialog.Builder(activity)
                .setTitle(R.string.parental_title)
                .setMessage("Définissez d'abord un code PIN dans Réglages › Contrôle parental.")
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        val apply = {
            val set = store.lockedChannels
            if (locked) set.remove(channel.id) else set.add(channel.id)
            store.lockedChannels = set
            toast(activity, if (locked) "Chaîne déverrouillée" else "Chaîne verrouillée")
            onChanged()
        }
        if (locked) Parental.requestPin(activity, "Déverrouiller") { apply() } else apply()
    }

    private fun assignEpg(
        activity: AppCompatActivity,
        repo: Repo,
        channel: Channel,
        onChanged: () -> Unit
    ) {
        val keys = repo.epgKeys()
        if (keys.isEmpty()) {
            toast(activity, "Aucune source EPG chargée")
            return
        }
        // Proposer d'abord les clés qui matchent automatiquement la chaîne.
        val channelName = com.novatv.player.util.normalizeName(channel.name)
        val matched = keys.filter { key ->
            val n = com.novatv.player.util.normalizeName(key)
            n == channelName || n.contains(channelName) || channelName.contains(n)
        }
        val others = keys.filter { it !in matched }
        val labels = ArrayList<String>()
        labels.add("Automatique (par identifiant ou nom)")
        labels.addAll(matched)
        labels.addAll(others)
        val current = repo.store.channelEpg[channel.id].orEmpty()
        val checked = labels.indexOf(current).coerceAtLeast(0)
        AlertDialog.Builder(activity)
            .setTitle("Source EPG pour ${channel.name}")
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, which ->
                val map = repo.store.channelEpg
                if (which == 0) map.remove(channel.id) else map[channel.id] = labels[which]
                repo.store.channelEpg = map
                toast(activity, "Source EPG affectée")
                onChanged()
                dialog.dismiss()
            }
            .show()
    }

    private fun addReminder(activity: AppCompatActivity, repo: Repo, channel: Channel) {
        val now = System.currentTimeMillis()
        val next = repo.programsFor(channel).firstOrNull { it.start > now }
        if (next == null) {
            toast(activity, "Aucun programme à venir pour cette chaîne")
            return
        }
        val reminder = ReminderItem(
            id = UUID.randomUUID().toString().take(8),
            channelId = channel.id,
            channelName = channel.name,
            url = channel.url,
            title = next.title,
            start = next.start
        )
        repo.store.addReminder(reminder)
        Alarms.scheduleReminder(activity, reminder, repo.store.reminderLeadMin)
        toast(
            activity,
            "Rappel : ${next.title} à ${formatTime(next.start)}"
        )
    }
}
