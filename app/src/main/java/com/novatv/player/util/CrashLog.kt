package com.novatv.player.util

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import com.novatv.player.data.Store
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Rapport d'erreur automatique.
 *
 * Deux cas sont enregistrés sans intervention de l'utilisateur :
 *  - un plantage (exception non rattrapée, sur n'importe quel fil) ;
 *  - un gel du fil principal (plus de 6 s sans réponse), avec la pile exacte
 *    de ce qui était en train de tourner : c'est elle qui nomme la fonction
 *    fautive quand l'application « se bloque » sans mourir.
 *
 * Le fichier est écrit dans le dossier Download (MediaStore à partir d'Android
 * 10, écriture directe avant), au format .txt. Si Download est refusé, il part
 * dans le dossier Download propre à l'application, puis dans son dossier privé.
 * Le contenu inclut l'exception, l'appareil, la version et les derniers repères
 * du journal NovaTV-Timing.
 */
object CrashLog {

    private const val TAG = "NovaTV-Crash"

    /** Au-delà de ce blocage du fil principal, un rapport « gel » est écrit. */
    private const val STALL_MS = 6_000L

    /** Un seul rapport de gel par minute : un blocage long n'inonde pas Download. */
    private const val STALL_COOLDOWN_MS = 60_000L

    @Volatile
    private var app: Context? = null

    @Volatile
    private var lastStall = 0L

    /** L'application est-elle au premier plan (au moins un écran visible) ? */
    @Volatile
    private var foreground = false

    /** Pile du fil principal capturée pendant le gel (avant qu'il ne se débloque). */
    @Volatile
    private var stallStack: Array<StackTraceElement>? = null

    /** Dernière pile « active » (pas dans la boucle d'événements inactive). */
    @Volatile
    private var lastActiveStack: Array<StackTraceElement>? = null

    @Volatile
    private var lastActiveStackAt: Long = 0L

    /** Instant de l'installation, pour ne pas ignorer un gel de démarrage. */
    @Volatile
    private var installTime: Long = 0L

    /** Dernier signe de vie du fil principal, en millisecondes. */
    private val mainBeat = AtomicLong(0L)

    /** À appeler quand l'application passe au premier plan / en arrière-plan. */
    fun setForeground(value: Boolean) {
        foreground = value
        if (!value) {
            stallStack = null
            lastActiveStack = null
        }
    }

    /** À appeler une fois au démarrage, avant tout travail lourd. */
    fun install(context: Context) {
        if (app != null) return
        app = context.applicationContext
        installTime = System.currentTimeMillis()
        mainBeat.set(System.currentTimeMillis())
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            // Écriture synchrone : le processus peut mourir juste après.
            runCatching { report(context.applicationContext, "plantage", thread, error) }
            previous?.uncaughtException(thread, error)
                ?: android.os.Process.killProcess(android.os.Process.myPid())
        }
        watchMainThread()
    }

    /** Surveille le fil principal : un retard de 6 s déclenche un rapport de gel. */
    private fun watchMainThread() {
        val handler = Handler(Looper.getMainLooper())
        val beat = object : Runnable {
            override fun run() {
                mainBeat.set(System.currentTimeMillis())
                handler.postDelayed(this, 1_000L)
            }
        }
        handler.postDelayed(beat, 1_000L)
        Thread({
            while (true) {
                Thread.sleep(1_000L)
                val now = System.currentTimeMillis()
                val blocked = now - mainBeat.get()
                // On échantillonne la pile du fil principal tant qu'il est
                // bloqué. On ne conserve que les piles « actives » (pas la
                // boucle d'événements inactive nativePollOnce) : au moment où
                // le fil se débloque, la pile réelle du gel a disparu et ne
                // doit pas écraser la dernière pile active conservée.
                if (blocked >= 1_000L) {
                    val sampled = runCatching { Looper.getMainLooper().thread.stackTrace }.getOrNull()
                    if (sampled != null && !isIdleStack(sampled)) {
                        lastActiveStack = sampled
                        lastActiveStackAt = now
                    }
                    stallStack = lastActiveStack ?: sampled ?: stallStack
                } else {
                    // Fil principal de retour à la vie : on conserve la
                    // dernière pile active encore un court instant (au cas où
                    // le rapport est déclenché juste après), puis on l'efface.
                    if (now - lastActiveStackAt > 5_000L) {
                        lastActiveStack = null
                        stallStack = null
                    }
                }
                if (blocked < STALL_MS) continue
                if (now - lastStall < STALL_COOLDOWN_MS) continue
                // Ne signaler que si l'application est vraiment au premier
                // plan et l'écran allumé : un gel de plusieurs minutes en
                // arrière-plan est le plus souvent l'appareil en veille (Doze),
                // pas un vrai blocage.
                val context = app ?: continue
                // Au démarrage (2 min), on rapporte même si le premier écran
                // n'est pas encore compté comme « au premier plan » : c'est
                // précisément là que les crashs de la box se produisent.
                val startupWindow = System.currentTimeMillis() - installTime < 120_000L
                if (!foreground && !startupWindow) continue
                val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
                if (pm != null && !pm.isInteractive && !startupWindow) continue
                lastStall = now
                val captured = stallStack
                runCatching {
                    report(context, "gel de $blocked ms", Looper.getMainLooper().thread, null, captured)
                }
                stallStack = null
                lastActiveStack = null
                lastActiveStackAt = 0L
            }
        }, "NovaTV-watchdog").apply { isDaemon = true }.start()
    }

    private fun report(
        context: Context,
        kind: String,
        thread: Thread,
        error: Throwable?,
        capturedStack: Array<StackTraceElement>? = null
    ) {
        val body = buildString {
            append("NovaTV — rapport d'erreur\n")
            append("type    : ").append(kind).append('\n')
            append("date    : ").append(fullStamp()).append('\n')
            append("version : ").append(version(context)).append('\n')
            append("appareil: ").append(deviceLabel()).append('\n')
            append("fil     : ").append(thread.name)
            append(" (id ").append(thread.id).append(")\n")
            // Repères de diagnostic du cache : IPTV active et fichiers présents.
            val store = runCatching { Store(context) }.getOrNull()
            append("playlist active : ").append(store?.activePlaylistId?.ifBlank { "(aucune)" } ?: "(inconnue)").append('\n')
            val cacheDir = Store.profileDir(context, Store.currentProfile)
            append("dossier cache : ").append(cacheDir.absolutePath).append('\n')
            append("fichiers cache : ").append(
                cacheDir.listFiles()?.map { it.name }?.sorted()?.joinToString(", ").orEmpty().ifBlank { "(aucun)" }
            ).append('\n')
            if (error != null) {
                append("\n--- exception ---\n")
                append(Log.getStackTraceString(error))
            } else {
                append("\n--- pile du fil principal ---\n")
                val stack = capturedStack ?: lastActiveStack ?: thread.stackTrace
                if (stack.isEmpty() || isIdleStack(stack)) {
                    append("    (pile inactive : le gel s'est terminé avant l'écriture du rapport)\n")
                }
                stack.forEach { frame -> append("    at ").append(frame).append('\n') }
            }
            append("\n--- derniers repères (journal NovaTV) ---\n")
            append(TimingLog.snapshot(context).takeLast(30_000).ifBlank { "(journal vide)" })
            append('\n')
        }
        val name = "NovaTV-erreur-" +
            SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".txt"
        // Écriture dans le plus d'emplacements possible, pour qu'au moins un
        // rapport survive sur les box TV (Mi Box) où MediaStore/Download public
        // peuvent être refusés. On ne s'arrête pas au premier succès.
        val writtenPaths = mutableListOf<String>()
        // 1. MediaStore (Download public, visible par l'utilisateur).
        runCatching {
            if (writeDownload(context, name, body)) writtenPaths.add("Download/$name (MediaStore)")
        }
        // 2. Dossier privé de l'application (toujours accessible, garanti).
        val privateDir = File(context.filesDir, "Download").apply { if (!exists()) mkdirs() }
        runCatching {
            File(privateDir, name).writeText(body, Charsets.UTF_8)
            writtenPaths.add(File(privateDir, name).absolutePath)
        }
        // 3. Dossiers externes de l'application.
        val candidates = listOfNotNull(
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
            context.getExternalFilesDir(null),
            context.filesDir
        )
        for (dir in candidates) {
            runCatching {
                if (!dir.exists()) dir.mkdirs()
                File(dir, name).writeText(body, Charsets.UTF_8)
                writtenPaths.add(File(dir, name).absolutePath)
            }
        }
        // 4. Logcat : toujours disponible, même si aucun fichier n'a pu être écrit.
        runCatching { Log.e(TAG, "$kind · $name\n$body") }
        val summary = if (writtenPaths.isEmpty()) "AUCUN FICHIER ÉCRIT" else writtenPaths.joinToString(" ; ")
        TimingLog.log("ERREUR ($kind) enregistrée dans $name :: $summary")
        writtenPaths.forEach { TimingLog.log("ERREUR ($kind) chemin: $it") }
    }

    /**
     * Écrit le rapport dans Download. À partir d'Android 10, MediaStore ne
     * demande aucun droit de stockage ; avant, l'écriture directe n'aboutit que
     * si le droit a été accordé, sinon l'appelant bascule sur le dossier de l'app.
     */
    private fun writeDownload(context: Context, name: String, body: String): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return false
            resolver.openOutputStream(uri)?.use { stream ->
                stream.write(body.toByteArray(Charsets.UTF_8))
            } ?: return false
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return true
        }
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!dir.exists()) dir.mkdirs()
        File(dir, name).writeText(body, Charsets.UTF_8)
        return true
    }

    private fun version(context: Context): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull().orEmpty().ifBlank { "?" }

    private fun deviceLabel(): String =
        "${Build.MANUFACTURER} ${Build.MODEL}".trim() +
            " · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"

    /**
     * Vrai si la pile correspond au fil principal inactif (boucle d'événements
     * en attente), donc inutile pour nommer la cause d'un gel.
     */
    private fun isIdleStack(stack: Array<StackTraceElement>): Boolean {
        if (stack.isEmpty()) return true
        val head = stack.take(8).joinToString(" ") { it.toString() }
        return head.contains("nativePollOnce") ||
            head.contains("epoll_wait") ||
            head.contains("MessageQueue.next") ||
            head.contains("Looper.loop")
    }

    private fun fullStamp(): String =
        SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.US).format(Date())
}
