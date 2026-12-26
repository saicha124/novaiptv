package com.novatv.player.util

import android.Manifest
import android.app.Activity
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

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

    /**
     * Copie permanente du journal dans Download, réécrite sur place : elle est
     * lisible sans passer par l'application (gestionnaire de fichiers, câble,
     * envoi par mail) et survit à un plantage ou à une coupure de courant.
     */
    private const val MIRROR_NAME = "NovaTV-journal-streaming.txt"

    /** Délai minimal entre deux réécritures de la copie Download. */
    private const val MIRROR_INTERVAL_MS = 30_000L

    /** La copie Download ne garde que cette fin du journal (taille raisonnable). */
    private const val MIRROR_MAX_CHARS = 200_000

    /** Dernière réécriture de la copie Download (0 = à réécrire tout de suite). */
    private val lastMirror = AtomicLong(0L)

    /** Instant du lancement du processus : départ de la mesure « lancement → première image ». */
    @Volatile
    private var launchAt = 0L

    private val writer = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "NovaTV-timing").apply { isDaemon = true }
    }

    private val lock = Any()

    @Volatile
    private var app: Context? = null

    /** Version installée (nom + code), écrite dans l'en-tête du journal. */
    @Volatile
    private var appVersion: String = "?"

    /** À appeler une fois au démarrage de l'application. */
    fun install(context: Context) {
        app = context.applicationContext
        appVersion = versionLabel(context.applicationContext)
        launchAt = System.currentTimeMillis()
        // Une nouvelle session commence : la copie Download de la précédente
        // recule d'un cran, seules les trois dernières sessions sont gardées.
        runCatching {
            writer.execute { rotateMirror(context.applicationContext) }
        }
        // Crée la copie Download tout de suite, pour qu'elle soit trouvable
        // même si l'application est fermée avant les 30 s habituelles.
        runCatching { flushMirror(context.applicationContext) }
        log("app: démarrage · NovaTV $appVersion (${deviceLabel()})")
    }

    /**
     * Rotation des copies Download : la session qui vient de se terminer devient
     * `-1`, la précédente `-2`, et la plus ancienne (`-3`) est effacée.
     */
    private fun rotateMirror(context: Context) {
        runCatching { rotateMirrorFiles(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)) }
        runCatching { rotateMirrorFiles(File(context.filesDir, "Download")) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { rotateMirrorMediaStore(context) }
        } else {
            runCatching {
                rotateMirrorFiles(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS))
            }
        }
    }

    private fun rotateMirrorFiles(dir: File?) {
        if (dir == null || !dir.exists()) return
        val current = File(dir, MIRROR_NAME)
        if (!current.exists() || current.length() < 200L) return
        File(dir, mirrorName(3)).delete()
        File(dir, mirrorName(2)).renameTo(File(dir, mirrorName(3)))
        File(dir, mirrorName(1)).renameTo(File(dir, mirrorName(2)))
        current.renameTo(File(dir, mirrorName(1)))
    }

    private fun mirrorName(index: Int): String =
        MIRROR_NAME.removeSuffix(".txt") + "-$index.txt"

    /** Même rotation dans Download public (MediaStore) : renommage des entrées existantes. */
    private fun rotateMirrorMediaStore(context: Context) {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        if (findMirrorUri(context, MIRROR_NAME) == null) return
        deleteMirrorEntry(context, mirrorName(3))
        renameMirrorEntry(context, mirrorName(2), mirrorName(3))
        renameMirrorEntry(context, mirrorName(1), mirrorName(2))
        renameMirrorEntry(context, MIRROR_NAME, mirrorName(1))
    }

    private fun findMirrorUri(context: Context, name: String): Uri? =
        context.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME}=?",
            arrayOf(name),
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cursor.getLong(0))
            } else {
                null
            }
        }

    private fun deleteMirrorEntry(context: Context, name: String) {
        findMirrorUri(context, name)?.let { uri ->
            runCatching { context.contentResolver.delete(uri, null, null) }
        }
    }

    private fun renameMirrorEntry(context: Context, from: String, to: String) {
        val uri = findMirrorUri(context, from) ?: return
        deleteMirrorEntry(context, to)
        runCatching {
            context.contentResolver.update(
                uri,
                ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, to) },
                null,
                null
            )
        }
    }

    /**
     * Millisecondes écoulées depuis le lancement de l'application (0 si inconnu).
     * Sert à comparer, sur l'appareil, le délai réel entre l'ouverture de
     * l'application et la première image du flux.
     */
    fun sinceLaunch(): Long =
        if (launchAt <= 0L) 0L else System.currentTimeMillis() - launchAt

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
        // Une erreur de lecture (coupure) part tout de suite dans Download :
        // après un plantage, le journal doit être à jour au moment du gel.
        if (line.contains("ERREUR") || line.contains("image figée") ||
            line.contains("buffering de 20 s")
        ) {
            lastMirror.set(0L)
        }
        maybeMirror(context)
    }

    /**
     * Recopie le journal dans Download au plus une fois toutes les 30 s, sur le
     * fil d'écriture (jamais sur le fil principal).
     */
    private fun maybeMirror(context: Context) {
        val now = System.currentTimeMillis()
        val last = lastMirror.get()
        if (last != 0L && now - last < MIRROR_INTERVAL_MS) return
        if (!lastMirror.compareAndSet(last, now)) return
        runCatching { writeMirror(context, readInternal(context)) }
    }

    /**
     * Force la copie Download : appelée quand l'application passe en
     * arrière-plan, pour que le fichier soit à jour si l'utilisateur va le lire.
     */
    fun flushMirror(context: Context) {
        val appContext = context.applicationContext
        runCatching {
            writer.execute {
                lastMirror.set(System.currentTimeMillis())
                writeMirror(appContext, readInternal(appContext))
            }
        }
    }

    private fun readInternal(context: Context): String =
        runCatching { File(context.filesDir, FILE_NAME).readText() }.getOrDefault("")

    /**
     * Écrit la copie Download à tous les emplacements accessibles sans droit :
     * Download public (MediaStore à partir d'Android 10), puis le dossier
     * Download propre à l'application, puis le dossier privé. Le nom est fixe :
     * le fichier est remplacé, jamais dupliqué.
     */
    private fun writeMirror(context: Context, journal: String) {
        val text = buildString {
            append("NovaTV ").append(appVersion).append(" — journal de lecture (copie automatique)\n")
            append(deviceLabel()).append('\n')
            append("mis à jour le ").append(fullStamp()).append('\n')
            append("Réglages → Exporter le journal produit un fichier daté, en plus de cette copie.\n\n")
            append(journal.takeLast(MIRROR_MAX_CHARS))
        }
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { writeMirrorMediaStore(context, bytes) }
        } else {
            runCatching {
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (!dir.exists()) dir.mkdirs()
                File(dir, MIRROR_NAME).writeBytes(bytes)
            }
        }
        // Toujours aussi dans le Download de l'application : accessible par un
        // gestionnaire de fichiers même si Download public est refusé (box TV).
        runCatching {
            val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            if (dir != null) {
                if (!dir.exists()) dir.mkdirs()
                File(dir, MIRROR_NAME).writeBytes(bytes)
            }
        }
        runCatching {
            val dir = File(context.filesDir, "Download").apply { if (!exists()) mkdirs() }
            File(dir, MIRROR_NAME).writeBytes(bytes)
        }
    }

    /** Download public via MediaStore : met à jour l'entrée existante au lieu d'en créer une par écriture. */
    private fun writeMirrorMediaStore(context: Context, bytes: ByteArray) {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val existing = findMirrorUri(context, MIRROR_NAME)
        val uri = existing ?: resolver.insert(
            collection,
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, MIRROR_NAME)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        ) ?: return
        resolver.openOutputStream(uri, "wt")?.use { stream -> stream.write(bytes) } ?: return
        if (existing == null) {
            resolver.update(
                uri,
                ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                null,
                null
            )
        }
    }

    private fun fullStamp(): String =
        SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.US).format(Date())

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
        // 1) Download public (MediaStore à partir d'Android 10, écriture directe avant).
        val public = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { exportToDownloads(context, name, body) }.getOrNull()
        } else {
            runCatching { exportToDownloadsLegacy(context, name, body) }.getOrNull()
        }
        if (public != null && public.uri != null) return public
        // 2) Repli garanti : Download propre à l'application, partageable sans
        //    droit de stockage. Sans lui, un refus d'écriture (box Android 8/9)
        //    laissait « Export impossible » alors que le journal existait.
        return runCatching { exportToAppDownloads(context, name, body) }
            .getOrElse { Export(null, "", lineCount) }
    }

    /**
     * Export de secours dans `Android/data/<app>/files/Download`, toujours
     * accessible par l'application et partageable via FileProvider.
     */
    private fun exportToAppDownloads(context: Context, name: String, body: String): Export {
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: File(context.filesDir, "Download").apply { if (!exists()) mkdirs() }
        if (!dir.exists()) dir.mkdirs()
        val file = File(dir, name)
        file.writeText(body, Charsets.UTF_8)
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        return Export(uri, file.absolutePath, body.count { it == '\n' })
    }

    /** Code de la demande du droit d'écriture dans Download. */
    const val DOWNLOAD_PERMISSION_REQUEST = 41

    /**
     * Demande le droit d'écriture dans Download sur Android 6 à 9. Sans ce
     * droit (box Android 8/9), la copie Download/NovaTV-journal-streaming.txt
     * reste dans le dossier privé de l'application et semble ne pas être
     * générée.
     */
    fun ensureDownloadPermission(activity: Activity) {
        if (Build.VERSION.SDK_INT !in Build.VERSION_CODES.M..Build.VERSION_CODES.P) return
        if (publicDownloadReady(activity)) return
        runCatching {
            ActivityCompat.requestPermissions(
                activity,
                arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                DOWNLOAD_PERMISSION_REQUEST
            )
        }
    }

    /** Vrai si le dossier Download public est accessible en écriture. */
    fun publicDownloadReady(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED

    /**
     * À appeler depuis onRequestPermissionsResult des activités : si le droit
     * d'écriture dans Download est accordé, on recopie le journal tout de suite
     * (sinon la copie publique n'apparaît qu'au prochain journal, parfois
     * plusieurs minutes plus tard).
     */
    fun onDownloadPermissionResult(
        activity: Activity,
        requestCode: Int,
        grantResults: IntArray
    ) {
        if (requestCode != DOWNLOAD_PERMISSION_REQUEST) return
        if (grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) {
            flushMirror(activity)
        }
    }

    /** Emplacement réel de la copie automatique, à afficher dans Réglages. */
    fun journalLocation(context: Context): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q || publicDownloadReady(context)) {
            "${Environment.DIRECTORY_DOWNLOADS}/$MIRROR_NAME"
        } else {
            val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            if (dir != null) "${dir.absolutePath}/$MIRROR_NAME"
            else File(context.filesDir, "Download/$MIRROR_NAME").absolutePath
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
        return buildString {
            append("NovaTV ").append(versionLabel(context)).append('\n')
            append(deviceLabel()).append('\n')
            append("chaînes en mémoire : ").append(channels).append('\n')
            append("exporté le ").append(stamp())
        }
    }

    private fun versionLabel(context: Context): String = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
        "${info.versionName} (code $code)"
    }.getOrDefault("?")

    private fun deviceLabel(): String {
        val model = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        return "$model · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
    }

    private fun stamp(): String =
        SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
}
