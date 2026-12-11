package com.novatv.player

import android.app.Activity
import android.app.Application
import android.os.Bundle
import coil.Coil
import coil.ImageLoader
import com.novatv.player.data.Repo
import com.novatv.player.remote.RemoteServer
import com.novatv.player.util.CrashLog
import com.novatv.player.util.OfflineDownloads
import com.novatv.player.util.Screen
import com.novatv.player.util.TimingLog

class App : Application() {

    lateinit var repo: Repo
        private set

    /** Nombre d'écrans visibles : à zéro, l'application est quittée. */
    private var started = 0

    override fun onCreate() {
        super.onCreate()
        TimingLog.install(this)
        // Rapport d'erreur automatique : plantage ou gel du fil principal écrit
        // dans Download (puis dans le dossier de l'app en secours), en .txt.
        CrashLog.install(this)
        repo = Repo(this)
        // Affiches, vignettes et logos passent par le client de l'application :
        // agent neutre NovaTV, en-têtes Stalker (MAC, jeton) réservés au portail
        // et à ses stockages, et résolution DNS du catalogue. Sans eux, les
        // panneaux refusent l'image et la vignette reste sur son fond par défaut.
        Coil.setImageLoader(
            ImageLoader.Builder(this)
                .okHttpClient(repo.imageClient())
                .crossfade(false)
                // Mémoire limitée pour les vignettes/logos : évite la pression
                // mémoire (OOM) sur les box à 2 Go pendant le défilement.
                .memoryCache {
                    coil.memory.MemoryCache.Builder(this)
                        .maxSizePercent(0.12)
                        .build()
                }
                .build()
        )
        // Nouvelle règle de choix d'affiche : les anciennes vignettes sont
        // retirées une fois du cache, sinon la grille garde les anciennes.
        if (repo.store.migrateImageCacheEpoch()) {
            val loader = Coil.imageLoader(this)
            loader.memoryCache?.clear()
            loader.diskCache?.clear()
            TimingLog.log("images: cache vidé après changement de règle d'affiche")
        }
        // Les enregistrements et rappels sont replanifiés par ProfileActivity une
        // fois le profil choisi : chaque profil garde ses propres programmations.
        val phone = !Screen.isTelevision(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (phone) Screen.immersive(activity)
            }

            override fun onActivityResumed(activity: Activity) {
                if (phone) Screen.immersive(activity)
            }

            override fun onActivityStarted(activity: Activity) {
                started += 1
                if (started == 1) CrashLog.setForeground(true)
                // Premier écran affiché : reprend les téléchargements laissés
                // en attente par l'arrêt de l'application (le service ne
                // redémarre pas tout seul avec le processus).
                if (started == 1) Thread {
                    runCatching { OfflineDownloads.resumePending(this@App) }
                }.apply { isDaemon = true }.start()
            }

            override fun onActivityStopped(activity: Activity) {
                started = (started - 1).coerceAtLeast(0)
                if (started == 0) CrashLog.setForeground(false)
                // Application quittée : le journal de lecture est recopié dans
                // Download tout de suite, pour qu'il soit à jour sur le disque.
                if (started == 0) TimingLog.flushMirror(this@App)
                // Sécurité : la télécommande web ne survit pas à la fermeture de
                // l'application, elle est rouverte à la demande depuis Playlists.
                if (started == 0) RemoteServer.stop()
            }

            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }
}
