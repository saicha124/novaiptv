package com.novatv.player.util

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Mesures de diagnostic de l'application.
 *
 * Chaque ligne part à la fois vers logcat (tag [TAG]) et vers un fichier
 * interne : on peut donc lire les mesures sans câble USB, et les exporter
 * depuis Réglages vers le dossier Download du téléphone.
 */
object TimingLog {

    const val TAG = "NovaTV-Timing"

    /** Nom du fichier exporté dans Download. */
    private const val FILE_NAME = "novatv-timing.log"

    /** Taille maximale du journal conservé (au-delà, les plus anciennes lignes partent). */
    private const val MAX_CHARS = 400_000

    private val writer = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "NovaTV-timing").apply { isDaemon = true }
    }

    private val lock = Any()

    @Volatile
    private var app: Context? = null

    /** À appeler une fois au démarrage de l'application. */
    fun install(context: Context) {
        app = context.applicationContext
        log("app: démarrage (${deviceLabel()})")
    }

    /** Ajoute une mesure au journal, sans jamais faire échouer l'appelant. */
    fun log(message: String) {
        runCatching { Log.d(TAG, message) }
        val context = app ?: return
        val line = "${stamp()}  $message\n"
        runCatching {
            writer.execute { append(context, line) }
        }
    }

    /** Marque une étape d'un enchaînement chronométré. */
    fun mark(trace: String, stage: String, since: Long) {
        log("$trace : $stage en ${System.currentTimeMillis() - since} ms")
    }

    private fun append(context: Context, line: String) {
        synchronized(lock) {
            runCatching {
                val file = File(context.filesDir, FILE_NAME)
                file.appendText(line, Charsets.UTF_8)
                if (file.length() > MAX_CHARS) trim(file)
            }
        }
    }

    /** Ne garde que la fin du journal : un fichier lisible, jamais géant. */
    private fun trim(file: File) {
        val lines = file.readLines()
        val kept = lines.takeLast(lines.size / 2)
        file.writeText(kept.joinToString("\n", postfix = "\n"))
    }

    /**
     * Journal tel qu'il est sur le disque, sans attendre la file d'écriture :
     * utilisé par le rapport d'erreur, qui doit lire pendant que l'application
     * est encore vivante (un `flush()` y serait inutile et risqué).
     */
    fun snapshot(context: Context): String =
        runCatching { File(context.filesDir, FILE_NAME).readText() }.getOrDefault("")

    /**
     * Attend que les lignes en attente soient écrites, puis renvoie le journal.
     * Renvoie une chaîne vide si le fichier n'existe pas encore.
     */
    fun read(context: Context): String {
        flush()
        val file = File(context.filesDir, FILE_NAME)
        return runCatching { if (file.exists()) file.readText() else "" }.getOrDefault("")
    }

    /** Vide le journal, pour ne garder que la reproduction qui nous intéresse. */
    fun clear(context: Context) {
        flush()
        synchronized(lock) {
            runCatching { File(context.filesDir, FILE_NAME).delete() }
        }
    }

    private fun flush() {
        runCatching { writer.submit { }.get(2, TimeUnit.SECONDS) }
    }

    /** Résultat d'un export : l'URI partageable et le chemin lisible par l'utilisateur. */
    data class Export(val uri: Uri?, val displayPath: String, val lineCount: Int)

    /**
     * Écrit le journal dans le dossier Download du téléphone.
     *
     * Sur Android 10 et plus, passe par MediaStore : aucun droit de stockage
     * n'est nécessaire. Avant, écriture directe dans Download avec le droit
     * de stockage, puis partage via FileProvider.
     */
    fun export(context: Context, header: String): Export {
        val body = buildString {
            append(header).append("\n\n")
            append("--- journal ---\n")
            append(read(context))
        }
        val lineCount = body.count { it == '\n' }
        val name = "NovaTV-journal-" +
            SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".txt"
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { exportToDownloads(context, name, body) }
                .getOrElse { Export(null, "", lineCount) }
        } else {
            runCatching { exportToDownloadsLegacy(context, name, body) }
                .getOrElse { Export(null, "", lineCount) }
        }
    }

    private fun exportToDownloads(context: Context, name: String, body: String): Export {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: return Export(null, "", 0)
        resolver.openOutputStream(uri)?.use { stream ->
            stream.write(body.toByteArray(Charsets.UTF_8))
        } ?: return Export(null, "", 0)
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return Export(uri, "${Environment.DIRECTORY_DOWNLOADS}/$name", body.count { it == '\n' })
    }

    private fun exportToDownloadsLegacy(context: Context, name: String, body: String): Export {
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!dir.exists()) dir.mkdirs()
        val file = File(dir, name)
        file.writeText(body, Charsets.UTF_8)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return Export(uri, file.absolutePath, body.count { it == '\n' })
    }

    /** Intent de partage du journal exporté (mail, WhatsApp, Drive…). */
    fun shareIntent(export: Export): Intent? {
        val uri = export.uri ?: return null
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Journal NovaTV")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, "Partager le journal")
    }

    /** En-tête lisible : versions et appareil, utiles pour comparer deux journaux. */
    fun header(context: Context, channels: Int): String {
        val version = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull().orEmpty()
        return buildString {
            append("NovaTV ").append(version).append('\n')
            append(deviceLabel()).append('\n')
            append("chaînes en mémoire : ").append(channels).append('\n')
            append("exporté le ").append(stamp())
        }
    }

    private fun deviceLabel(): String {
        val model = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        return "$model · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
    }

    private fun stamp(): String =
        SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
}
