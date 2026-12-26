package com.novatv.player.playback

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import com.novatv.player.App
import com.novatv.player.util.TimingLog
import java.util.Calendar

/** Élément mis en file pour le pré-téléchargement nocturne (heures creuses 03h–11h). */
data class EveningPrepItem(
    val vodId: String = "",
    val title: String = "",
    val cmd: String = "",
    val episodeNumber: Int = 0,
    val directUrl: String = "",
    /** Long.MAX_VALUE = tout le film dans la limite du quota du support. */
    val targetBytes: Long = Long.MAX_VALUE
)

/**
 * Planificateur « Heures creuses » (03h–11h) basé sur [JobScheduler] natif
 * (aucune dépendance externe requise, compatible Mi Box S Android 8+).
 */
object EveningPrepScheduler {

    private const val JOB_ID = 42901
    private const val OFF_PEAK_START_HOUR = 3
    private const val OFF_PEAK_END_HOUR = 11

    fun isOffPeakHour(hour: Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)): Boolean =
        hour in OFF_PEAK_START_HOUR until OFF_PEAK_END_HOUR

    /** Délai en ms jusqu'à la prochaine fenêtre 03h–11h (0 si déjà dedans). */
    fun delayUntilOffPeakMs(nowCal: Calendar = Calendar.getInstance()): Long {
        val hour = nowCal.get(Calendar.HOUR_OF_DAY)
        if (isOffPeakHour(hour)) return 0L
        val target = nowCal.clone() as Calendar
        target.set(Calendar.HOUR_OF_DAY, OFF_PEAK_START_HOUR)
        target.set(Calendar.MINUTE, 5)
        target.set(Calendar.SECOND, 0)
        target.set(Calendar.MILLISECOND, 0)
        if (target.timeInMillis <= nowCal.timeInMillis) {
            target.add(Calendar.DAY_OF_YEAR, 1)
        }
        return (target.timeInMillis - nowCal.timeInMillis).coerceAtLeast(60_000L)
    }

    /** Planifie (ou met à jour) la tâche nocturne en Wi-Fi / Ethernet. */
    fun schedule(context: Context) {
        val app = context.applicationContext
        val js = app.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        val delay = delayUntilOffPeakMs()
        val info = JobInfo.Builder(JOB_ID, ComponentName(app, EveningPrepJobService::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
            .setPersisted(false)
            .setMinimumLatency(delay)
            .setOverrideDeadline(delay + 2L * 60L * 60L * 1000L)
            .build()
        runCatching { js.schedule(info) }
        TimingLog.log("soirée: file nocturne planifiée (dans ${delay / 60_000L} min)")
    }

    fun cancel(context: Context) {
        val js = context.applicationContext.getSystemService(Context.JOB_SCHEDULER_SERVICE)
            as? JobScheduler ?: return
        runCatching { js.cancel(JOB_ID) }
    }
}

/** Exécute la file « Regarder ce soir » pendant la fenêtre non bridée. */
class EveningPrepJobService : JobService() {

    @Volatile private var worker: Thread? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        val app = applicationContext as? App ?: return false
        val queue = app.repo.store.eveningPrepQueue()
        if (queue.isEmpty()) return false
        worker = Thread {
            runCatching {
                val remaining = queue.toMutableList()
                while (remaining.isNotEmpty() && !Thread.currentThread().isInterrupted) {
                    val item = remaining.removeAt(0)
                    val url = when {
                        item.directUrl.isNotBlank() -> item.directUrl
                        item.episodeNumber > 0 && item.cmd.isNotBlank() ->
                            kotlinx.coroutines.runBlocking {
                                app.repo.resolveEpisode(item.cmd, item.episodeNumber)
                            }
                        item.cmd.isNotBlank() ->
                            kotlinx.coroutines.runBlocking { app.repo.resolveVod(item.cmd) }
                        item.vodId.isNotBlank() ->
                            kotlinx.coroutines.runBlocking { app.repo.resolveVodById(item.vodId) }
                        else -> ""
                    }
                    if (url.isNotBlank()) {
                        val key = if (item.vodId.isNotBlank()) "vod:${item.vodId}" else url
                        PopcornProxy.prepareForEvening(
                            context = applicationContext,
                            url = url,
                            cacheKey = key,
                            targetBytes = item.targetBytes,
                            title = item.title,
                            vodId = item.vodId,
                            cmd = item.cmd
                        )
                    }
                    app.repo.store.saveEveningPrepQueue(remaining)
                }
            }
            jobFinished(params, false)
        }.apply {
            isDaemon = true
            name = "novatv-offpeak-prep"
            start()
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        PopcornProxy.cancelEveningPrep()
        worker?.interrupt()
        worker = null
        return true
    }
}
