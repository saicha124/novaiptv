package com.novatv.player.util

import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.novatv.player.App
import com.novatv.player.data.Repo
import com.novatv.player.model.Channel

/** Contrôle parental : vérification du PIN et verrouillage des chaînes. */
object Parental {

    fun gate(activity: AppCompatActivity, repo: Repo, channel: Channel, action: () -> Unit) {
        if (!repo.isLocked(channel)) {
            action()
            return
        }
        requestPin(activity, "Chaîne verrouillée", action)
    }

    fun requestPin(activity: AppCompatActivity, title: String, onSuccess: () -> Unit) {
        val store = (activity.application as App).repo.store
        val pin = store.parentalPin
        if (!store.parentalEnabled || pin.isBlank()) {
            onSuccess()
            return
        }

        val density = activity.resources.displayMetrics.density
        val padding = (18 * density).toInt()
        val input = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "Code PIN"
            setPadding(padding, padding, padding, padding)
            setSingleLine(true)
        }
        val container = FrameLayout(activity).apply {
            setPadding(padding, padding / 2, padding, 0)
            addView(
                input,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }

        val dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage("Saisissez votre code PIN pour continuer.")
            .setView(container)
            .setPositiveButton("Déverrouiller", null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (input.text.toString().trim() == pin) {
                    dialog.dismiss()
                    onSuccess()
                } else {
                    input.setText("")
                    Toast.makeText(activity, "Code PIN incorrect", Toast.LENGTH_SHORT).show()
                }
            }
        }
        dialog.show()
    }
}
