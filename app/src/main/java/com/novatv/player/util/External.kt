package com.novatv.player.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast

/** Ouvre un flux dans un lecteur vidéo externe (VLC, MX Player…). */
fun openExternalPlayer(context: Context, url: String, title: String) {
    if (url.isBlank()) return
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(Uri.parse(url), "video/*")
        putExtra("title", title)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    val chooser = Intent.createChooser(intent, "Ouvrir avec…")
    chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(chooser) }
        .onFailure { Toast.makeText(context, "Aucun lecteur externe installé", Toast.LENGTH_SHORT).show() }
}
