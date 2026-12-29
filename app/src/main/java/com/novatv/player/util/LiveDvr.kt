package com.novatv.player.util

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import coil.Coil
import com.novatv.player.App

import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Request
import kotlin.concurrent.thread

/**
 * Décide quand renouveler le lien amont du direct.
 *
 * Une fin de flux normale (« flux terminé ») laisse le lien valide : on
 * reconnecte tout de suite avec l'ancien. Mais si ce serveur refuse ensuite
 * ce lien en 401/403, on retient qu'il refuse l'ancien lien après une fin de
 * flux : les fins de flux suivantes renouvellent le lien avant de reconnecter,
 * sans essai refusé.
 */
class UpstreamRenewPolicy {
    /** La dernière coupure était une fin de flux normale. */
    var lastCutWasEof: Boolean = false
        private set
    /** Ce serveur a déjà refusé l'ancien lien juste après une fin de flux. */
    var renewOnEof: Boolean = false
        private set

    /** Le serveur a fermé le flux normalement (EOF). */
    fun onEof() {
        lastCutWasEof = true
    }

    /** Des octets sont arrivés : la connexion courante est valide. */
    fun onBytes() {
        lastCutWasEof = false
    }

    /** Le lien courant est refusé (401/403) : il faut le renouveler. */
    fun onRefused() {
        if (lastCutWasEof) renewOnEof = true
    }

    /** Après une coupure : faut-il renouveler le lien avant de reconnecter ? */
    fun shouldRenewAfterCut(): Boolean = !lastCutWasEof || renewOnEof
}

/**
 * Proxy local du direct.
 *
 * Un seul téléchargement amont alimente un anneau sur disque. Le lecteur lit
 * ce tampon avec un retard constant. Le proxy ne rend jamais la main au
 * lecteur quand le serveur coupe : il rouvre lui-même la connexion amont et
 * garde la réponse ouverte. Le lecteur voit donc un simple buffering au lieu
 * d'une fin de flux ou d'une « Lecture impossible ».
 */
@androidx.media3.common.util.UnstableApi
object LiveDvr {

    /** Débit maximal dimensionné (16 Mbit/s = 2 Mo/s) : 4× plus léger que 64 Mbit/s,
     *  permettant une réserve disque de 2 à 5 minutes sur les flux IPTV usuels. */
    const val BYTES_PER_SEC = 2_000_000L
    /** Réserve anti-coupure du DVR, distincte du tampon de départ : la lecture
     *  reste ce nombre de secondes en plus derrière le bord du direct pour
     *  absorber les coupures de l'amont pendant la première minute. */
    const val ANTI_CUT_RESERVE_SEC = 10
    /** Marge élastique de l'anneau disque au-delà du retard initial (absorbe les
     *  rafales et les ralentissements d'Algérie Télécom entre 18 h et 00 h). */
    private const val MARGIN_SEC = 90L
    private const val CHUNK = 64 * 1024
    private const val FIRST_FRAME_WAIT_MS = 60_000L
    /** Sans octet reçu pendant ce délai, l'amont est considéré muet (aligné vionix_native : 10 s). */
    private const val UPSTREAM_READ_TIMEOUT_S = 15L
    /** Watchdog Live : coupe uniquement une socket vraiment muette (évite le flood HTTP 503/401). */
    private const val LIVE_WATCHDOG_SILENCE_MS = 10_000L
    /** Avance minimale du tampon DVR laissée à la lecture : tant qu'elle est
     *  là, le contenu rejoué après un saut négatif est ignoré. En dessous, on
     *  arrête de jeter pour ne pas affamer la lecture. */
    private const val REPLAY_MIN_BUFFER_SEC = 15L
    private const val LIVE_WATCHDOG_INITIAL_MS = 15_000L
    private const val MAX_HEADER_LINES = 256
    private const val MAX_REQUEST_LINE = 8192
    private const val POLL_MS = 250L
    /** Repères offset -> heure, pour un retard mesuré en secondes. */
    private const val ANCHOR_COUNT = 2048
    private const val ANCHOR_STEP_MS = 200L
    private const val MAX_RECONNECT_DELAY_MS = 20_000L
    /** Au-delà, sans le moindre octet reçu, on rend l'erreur au lecteur. */
    private const val MAX_ATTEMPTS_NO_DATA = 5
    /** Place laissée libre sur le volume pour le cache VOD et le reste de l'app. */
    private const val DISK_MARGIN = 200L * 1024 * 1024
    /** Nombre de fois où l'on libère les caches puis réessaie après un ENOSPC. */
    private const val MAX_SPACE_RETRIES = 2

    // ---------- Session ----------

    enum class StreamType { LIVE_TS, LIVE_HLS, VOD_HTTP, VOD_HLS }

    data class SessionConfig(
        val id: String,
        val upstreamUrl: String,
        val streamType: StreamType,
        val delaySec: Int,
        val createdAt: Long = System.currentTimeMillis(),
        val refreshUrl: (() -> String?)? = null
    )

    private data class SessionState(
        val config: SessionConfig,
        val file: File,
        val raf: RandomAccessFile,
        val channel: FileChannel,
        val capacity: Long,
        @Volatile var writePos: Long = 0L,
        @Volatile var oldestOffset: Long = 0L,
        @Volatile var finished: Boolean = false,
        @Volatile var downloadError: String? = null,
        @Volatile var upstreamStatus: Int = 0,
        @Volatile var delayBytes: Long,
        @Volatile var contentType: String = "video/mp2t",
        @Volatile var sourceContentLength: Long = -1L,
        @Volatile var sourceTotalLength: Long = -1L,
        @Volatile var upstreamOffset: Long = 0L,
        @Volatile var writerGeneration: Int = 0,
        @Volatile var consumerPos: Long = 0L,
        @Volatile var bytesServed: Long = 0L,
        @Volatile var writerThread: Thread? = null,
        @Volatile var currentCall: Call? = null,
        @Volatile var active: Boolean = true,
        @Volatile var reconnects: Int = 0,
        @Volatile var lastWriteAt: Long = 0L,
        @Volatile var discontinuityAt: Long = -1L,
        @Volatile var rateWindowStart: Long = System.currentTimeMillis(),
        @Volatile var rateWindowBytes: Long = 0L,
        @Volatile var rateBytesPerSec: Long = 0L,
        val client: okhttp3.OkHttpClient,
        val appContext: Context,
        @Volatile var upstreamUrl: String = config.upstreamUrl
    ) {
        val signal = Object()
        /** Réparation des sauts d'horodatage PTS/DTS du direct (MPEG-TS). */
        val tsFixer: TsStampFixer = TsStampFixer(config.id) { replaySkipAllowed(this) }
        val anchorOffsets = LongArray(ANCHOR_COUNT) { -1L }
        val anchorTimes = LongArray(ANCHOR_COUNT)
        @Volatile var anchorIndex = 0
        @Volatile var anchorFilled = 0
        @Volatile var lastAnchorAt = 0L
    }

    private val sessions = ConcurrentHashMap<String, SessionState>()

    @Volatile
    private var running = false
    @Volatile
    private var serverAlive = false
    @Volatile
    private var server: ServerSocket? = null
    @Volatile
    private var acceptThread: Thread? = null
    @Volatile
    private var currentSessionId: String? = null

    @Volatile
    private var totalSessions = 0
    @Volatile
    private var totalBytesServed = 0L
    @Volatile
    private var totalReconnects = 0

    val isActive: Boolean get() = running
    /** État de l'amont, pour dire à l'écran si c'est le serveur qui ne répond pas. */
    data class Status(
        val upstreamCode: Int,
        val error: String?,
        val rateKBps: Long,
        val reconnects: Int,
        val bytesWritten: Long,
        val finished: Boolean,
        val aheadSeconds: Double = 0.0,
        val rateMbps: Double = 0.0,
        val stalled: Boolean = false
    )

    /** État de la session courante, ou null si aucun tampon local ne tourne. */
    fun status(): Status? {
        val id = currentSessionId ?: return null
        val s = sessions[id] ?: return null
        val rate = if (s.rateBytesPerSec > 0L) s.rateBytesPerSec else (BYTES_PER_SEC / 2L)
        val aheadBytes = (s.writePos - s.consumerPos).coerceAtLeast(0L)
        val aheadSec = aheadBytes.toDouble() / rate.coerceAtLeast(1L).toDouble()
        val now = System.currentTimeMillis()
        val ringFull = aheadBytes >= s.capacity - CHUNK * 2L
        val stalled = !ringFull && s.lastWriteAt > 0L && now - s.lastWriteAt >= 4_000L
        return Status(
            upstreamCode = s.upstreamStatus,
            error = s.downloadError,
            rateKBps = s.rateBytesPerSec / 1024,
            reconnects = s.reconnects,
            bytesWritten = s.writePos,
            finished = s.finished,
            aheadSeconds = aheadSec,
            rateMbps = s.rateBytesPerSec * 8.0 / 1_000_000.0,
            stalled = stalled
        )
    }

    // ---------- API publique ----------

    fun start(
        context: Context,
        sourceUrl: String,
        delaySec: Int,
        vod: Boolean = false,
        refreshUrl: (() -> String?)? = null
    ): String {
        if (sourceUrl.isBlank()) return ""
        stop()
        val repo = (context.applicationContext as? App)?.repo ?: return ""
        val client = repo.mediaClient()
        // Le tampon de départ choisi est respecté tel quel (court si demandé).
        // Le DVR ajoute sa propre réserve anti-coupure au retard de lecture.
        val startDelay = delaySec.coerceIn(0, 300)
        val delay = startDelay + ANTI_CUT_RESERVE_SEC
        val lowRam = repo.store.lowRamDevice
        // Buffer anti-coupure choisi dans les réglages (30 / 60 / 90 / 120 s) :
        // l'anneau disque garde au moins cette avance derrière le retard.
        val bufferSec = when (repo.store.bufferLevel) {
            0 -> 30L
            2 -> 90L
            3 -> 120L
            else -> 60L
        }
        val marginSec = maxOf(MARGIN_SEC, bufferSec)
        // Sur Mi Box S 1ère gén (flash 8 Go / 2 Go RAM), on dimensionne l'anneau
        // à ~8 Mbit/s pour pouvoir stocker jusqu'à 1m30–2m sans saturar le disque.
        val bytesPerSecPlan = if (lowRam) 1_000_000L else BYTES_PER_SEC
        val delayBytes = (delay * bytesPerSecPlan).coerceAtMost(if (lowRam) 140L * 1024 * 1024 else 260L * 1024 * 1024)
        val wanted = ((delay + marginSec) * bytesPerSecPlan)
            .coerceAtMost(if (lowRam) 220L * 1024 * 1024 else 420L * 1024 * 1024)

        val dir = cacheDir(context)
        if (dir == null) {
            TimingLog.log("dvr: aucun dossier de cache disponible")
            return ""
        }
        val freeSpace = runCatching { dir.usableSpace }.getOrDefault(0L)
        // On garde 200 Mo libres : le cache VOD et l'enregistrement partagent
        // le même volume. La capacité est plafonnée à la place réellement
        // disponible : sans cela le fichier peut dépasser l'espace libre et
        // l'écriture tombe en ENOSPC.
        val capacity = if (freeSpace > 0L) {
            val usable = (freeSpace - DISK_MARGIN).coerceAtLeast(0L)
            minOf(wanted, usable)
        } else wanted
        if (capacity < delayBytes) {
            TimingLog.log(
                "dvr: espace insuffisant · ${freeSpace / (1024 * 1024)} Mo libres" +
                    " · besoin=${delayBytes / (1024 * 1024)} Mo"
            )
            return ""
        }

        val id = UUID.randomUUID().toString()
        val file = File(dir, "session-$id.ring")
        val raf: RandomAccessFile
        try {
            raf = RandomAccessFile(file, "rw")
        } catch (e: Exception) {
            TimingLog.log("dvr: impossible de créer le tampon · ${e.message}")
            runCatching { file.delete() }
            return ""
        }
        // Réservation réelle des blocs tout de suite : un fichier creux peut
        // échouer plus tard en pleine écriture quand le disque se remplit.
        if (!preallocate(raf, capacity)) {
            // Disque plein au démarrage : on libère les caches jetables et on
            // retente une fois avant d'abandonner.
            releaseCaches(context)
            runCatching { raf.setLength(0L) }
            if (!preallocate(raf, capacity)) {
                TimingLog.log(
                    "dvr: impossible de réserver le tampon · " +
                        "${capacity / (1024 * 1024)} Mo · " +
                        "${runCatching { dir.usableSpace }.getOrDefault(0L) / (1024 * 1024)} Mo libres"
                )
                runCatching { raf.close() }
                runCatching { file.delete() }
                return ""
            }
        }

        val session = SessionState(
            config = SessionConfig(
                id = id,
                upstreamUrl = sourceUrl,
                streamType = if (vod) StreamType.VOD_HTTP else StreamType.LIVE_TS,
                delaySec = delay,
                refreshUrl = refreshUrl
            ),
            file = file,
            raf = raf,
            channel = raf.channel,
            capacity = capacity,
            delayBytes = delayBytes,
            client = client,
            appContext = context.applicationContext
        )
        addAnchor(session, 0L, session.config.createdAt)
        sessions[id] = session
        currentSessionId = id
        totalSessions++

        val sock = server ?: run {
            val s = ServerSocket()
            s.reuseAddress = true
            try {
                s.bind(InetSocketAddress("127.0.0.1", 0))
            } catch (e: Exception) {
                closeSession(session)
                sessions.remove(id)
                currentSessionId = null
                runCatching { s.close() }
                TimingLog.log("dvr: impossible d'ouvrir le port local · ${e.message}")
                return ""
            }
            server = s
            serverAlive = true
            val at = thread(name = "LiveDvr-accept", isDaemon = true) { acceptLoop(s) }
            acceptThread = at
            s
        }
        val port = sock.localPort
        running = true
        serverAlive = true

        session.writerThread = thread(name = "LiveDvr-writer-$id", isDaemon = true) {
            writerLoop(client, session)
        }

        TimingLog.log(
            "dvr: démarré · session=$id · départ=${startDelay}s" +
                " · réserve=${ANTI_CUT_RESERVE_SEC}s · retard=${delay}s" +
                " · tampon=${capacity / (1024 * 1024)} Mo" +
                " · disque · url=http://127.0.0.1:$port/session/$id/media"
        )
        return "http://127.0.0.1:$port/session/$id/media"
    }

    fun stop() {
        val id = currentSessionId
        if (id != null) {
            val s = sessions.remove(id)
            if (s != null) {
                s.active = false
                fireSignal(s)
                runCatching { s.currentCall?.cancel() }
                runCatching { s.writerThread?.interrupt() }
                runCatching { s.writerThread?.join(2000) }
                TimingLog.log(
                    "dvr: arrêt · session=$id · servi=${s.bytesServed / (1024 * 1024)} Mo" +
                        " · reconnexions=${s.reconnects}"
                )
                closeSession(s)
            }
        }
        currentSessionId = null
        if (sessions.isEmpty()) {
            serverAlive = false
            runCatching { server?.close() }
            acceptThread?.interrupt()
            runCatching { acceptThread?.join(2000) }
            acceptThread = null
            server = null
        }
        running = sessions.isNotEmpty()
        serverAlive = server != null
    }

    /**
     * Relance l'amont à partir de [offset] (octet) pour un saut/reprise, au
     * lieu de chercher dans l'anneau. Le tampon est réaligné sur cette
     * position.
     */
    private fun restartUpstream(session: SessionState, offset: Long) {
        session.writerGeneration++
        runCatching { session.currentCall?.cancel() }
        runCatching { session.writerThread?.interrupt() }
        runCatching { session.writerThread?.join(2000) }
        // Nouvelle lecture (film ou seek) : oublie l'ancien rejeu ignoré.
        session.tsFixer.resetReplayGuard()
        session.upstreamOffset = offset
        session.writePos = offset
        session.oldestOffset = offset
        session.finished = false
        session.downloadError = null
        session.discontinuityAt = -1L
        session.reconnects = 0
        session.anchorFilled = 0
        session.anchorIndex = 0
        session.anchorOffsets.fill(-1L)
        session.anchorTimes.fill(0L)
        addAnchor(session, offset, System.currentTimeMillis())
        session.writerThread = thread(name = "LiveDvr-writer-${session.config.id}", isDaemon = true) {
            writerLoop(session.client, session)
        }
    }

    fun isHls(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains(".m3u8") || lower.contains("m3u8")
    }

    /** Un flux est traité comme MPEG-TS (alignement sur le sync 0x47) seulement
     *  s'il s'agit d'un direct ou d'un contenu dont le type l'indique. Les
     *  films (VOD) sont souvent en MP4 : on ne doit pas aligner les octets,
     *  sinon le fichier est corrompu. */
    private fun isTs(session: SessionState): Boolean {
        val ct = session.contentType.lowercase()
        if (ct.contains("mp2t") || ct.contains("mpeg") || ct.contains("video/ts")) return true
        if (ct.contains("mp4") || ct.contains("matroska") || ct.contains("quicktime") ||
            ct.contains("octet-stream") || ct.contains("webm")
        ) return false
        return session.config.streamType == StreamType.LIVE_TS
    }

    // ---------- Disque ----------

    private fun cacheDir(context: Context): File? {
        // Clé USB externe prioritaire si branchée (>= 1 Go libres) : soulage la
        // mémoire interne de 8 Go de la Mi Box S et permet une réserve étendue.
        val usbRoot = runCatching {
            val ext = context.applicationContext.getExternalFilesDirs(null).getOrNull(1)
            ext?.takeIf { it.exists() && it.canWrite() && it.usableSpace >= 1_000L * 1024L * 1024L }
        }.getOrNull()
        val base = usbRoot ?: runCatching { context.cacheDir }.getOrNull() ?: return null
        val dir = File(base, "dvr")
        if (!dir.exists() && !dir.mkdirs()) return null
        // Nettoyage des tampons d'une session précédente tuée par le système.
        runCatching {
            dir.listFiles()?.forEach { f ->
                if (!sessions.values.any { it.file.absolutePath == f.absolutePath }) {
                    f.delete()
                }
            }
        }
        return dir
    }

    private fun closeSession(session: SessionState) {
        runCatching { session.channel.close() }
        runCatching { session.raf.close() }
        runCatching { session.file.delete() }
    }

    /**
     * Réserve [capacity] octets réels sur le disque. Utilise fallocate quand
     * le système de fichiers le permet ; sinon retombe sur setLength (fichier
     * creux). Rend false si l'espace manque.
     */
    private fun preallocate(raf: RandomAccessFile, capacity: Long): Boolean {
        return try {
            Os.posix_fallocate(raf.fd, 0L, capacity)
            true
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.EOPNOTSUPP || e.errno == OsConstants.ENOSYS ||
                e.errno == OsConstants.EINVAL
            ) {
                runCatching { raf.setLength(capacity) }.isSuccess
            } else {
                false
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun isNoSpace(e: Throwable): Boolean {
        var t: Throwable? = e
        while (t != null) {
            val msg = t.message ?: ""
            if (msg.contains("ENOSPC", ignoreCase = true) ||
                msg.contains("No space left on device", ignoreCase = true)
            ) {
                return true
            }
            t = t.cause
        }
        return false
    }

    /** Libère les caches jetables (VOD, blocs, images) pour récupérer de la place. */
    @OptIn(coil.annotation.ExperimentalCoilApi::class)
    private fun releaseCaches(context: Context) {
        runCatching { VodCache.clear(context) }
        runCatching {
            val loader = Coil.imageLoader(context)
            loader.memoryCache?.clear()
            loader.diskCache?.clear()
        }
        runCatching { File(context.cacheDir, "vionix_vod_blocks").deleteRecursively() }
        runCatching { File(context.cacheDir, "discovery").deleteRecursively() }
    }

    private fun addAnchor(session: SessionState, offset: Long, at: Long) {
        synchronized(session.signal) {
            val i = session.anchorIndex
            session.anchorOffsets[i] = offset
            session.anchorTimes[i] = at
            session.anchorIndex = (i + 1) % ANCHOR_COUNT
            if (session.anchorFilled < ANCHOR_COUNT) session.anchorFilled++
            session.lastAnchorAt = at
        }
    }

    /**
     * Position de l'anneau atteinte à l'instant [t]. -1 si cette date est
     * encore dans le futur (pas assez de données). C'est cette mesure, en
     * secondes, qui tient le retard : une rafale du serveur ne le réduit pas.
     */
    private fun limitAt(session: SessionState, t: Long): Long {
        val filled = session.anchorFilled
        if (filled == 0) return -1L
        val startIdx = ((session.anchorIndex - filled) % ANCHOR_COUNT + ANCHOR_COUNT) % ANCHOR_COUNT
        for (k in 0 until filled) {
            val i = (startIdx + k) % ANCHOR_COUNT
            if (session.anchorTimes[i] >= t) return session.anchorOffsets[i]
        }
        return -1L
    }

    private fun waitSignal(session: SessionState, ms: Long) {
        runCatching {
            synchronized(session.signal) { session.signal.wait(ms) }
        }
    }

    private fun fireSignal(session: SessionState) {
        runCatching {
            synchronized(session.signal) { session.signal.notifyAll() }
        }
    }

    private val directWriteBuf = object : ThreadLocal<ByteBuffer>() {
        override fun initialValue(): ByteBuffer = ByteBuffer.allocateDirect(256 * 1024)
    }
    private val directReadBuf = object : ThreadLocal<ByteBuffer>() {
        override fun initialValue(): ByteBuffer = ByteBuffer.allocateDirect(256 * 1024)
    }

    private fun ringWrite(session: SessionState, buf: ByteArray, off: Int, len: Int) {
        val bb = directWriteBuf.get() ?: ByteBuffer.allocateDirect(256 * 1024)
        var remaining = len
        var srcOff = off
        while (remaining > 0) {
            val pos = session.writePos % session.capacity
            val space = (session.capacity - pos).toInt()
            val n = minOf(remaining, space, bb.capacity())
            bb.clear()
            bb.put(buf, srcOff, n)
            bb.flip()
            var written = 0
            while (bb.hasRemaining()) {
                val w = session.channel.write(bb, pos + written)
                if (w <= 0) throw IOException("écriture nulle")
                written += w
            }
            srcOff += n
            remaining -= n
            session.writePos += n
        }
        session.oldestOffset = (session.writePos - session.capacity).coerceAtLeast(session.upstreamOffset)
    }

    private fun ringRead(session: SessionState, dst: ByteArray, dstOff: Int, len: Int, start: Long): Int {
        val bb = directReadBuf.get() ?: ByteBuffer.allocateDirect(256 * 1024)
        var remaining = len
        var readPos = start
        var out = dstOff
        while (remaining > 0) {
            val pos = readPos % session.capacity
            val span = (session.capacity - pos).toInt()
            val n = minOf(remaining, span, bb.capacity())
            bb.clear()
            bb.limit(n)
            var got = 0
            while (bb.hasRemaining()) {
                val r = session.channel.read(bb, pos + got)
                if (r <= 0) break
                got += r
            }
            if (got <= 0) break
            bb.flip()
            bb.get(dst, out, got)
            readPos += got
            out += got
            remaining -= got
            if (got < n) break
        }
        return dstOff.let { out - it }
    }

    // ---------- Écriture amont ----------

    /**
     * Erreurs pour lesquelles réessayer ne sert à rien. 401 et 403 en font
     * partie : un jeton refusé le reste, un nouvel essai donne le même refus.
     * On rend l'erreur au lecteur dès le premier essai pour qu'il passe en
     * lecture directe.
     */
    private fun definitive(code: Int): Boolean =
        code in 400..499 && code != 408 && code != 429

    /**
     * Backoff prudent (anti-flood Stalker : évite les rafales HTTP 503 / 401
     * observées avec une reconnexion 0 ms sur les serveurs mono-session).
     */
    private fun backoffMs(attempt: Int): Long {
        val ms = when (attempt) {
            1 -> 500L
            2 -> 1_200L
            3 -> 2_500L
            4 -> 5_000L
            5 -> 8_000L
            else -> MAX_RECONNECT_DELAY_MS
        }
        return ms.coerceAtMost(MAX_RECONNECT_DELAY_MS)
    }

    private fun writerLoop(client: okhttp3.OkHttpClient, session: SessionState) {
        val myGen = session.writerGeneration
        // Délai de lecture : un serveur muet (socket ouverte, aucun octet) doit
        // être détecté, sinon le proxy attend indéfiniment.
        val dvrClient = client.newBuilder()
            .readTimeout(UPSTREAM_READ_TIMEOUT_S, TimeUnit.SECONDS)
            .build()
        var attempt = 0
        var everBytes = false
        var fatal = false
        var spaceRetries = 0
        var needsFreshUrl = false
        var authFails = 0
        val renewPolicy = UpstreamRenewPolicy()

        while (session.active && session.writerGeneration == myGen) {
            var refusedLink = false
            if (needsFreshUrl) {
                needsFreshUrl = false
                val refresher = session.config.refreshUrl
                val fresh = runCatching { refresher?.invoke() }.getOrNull()
                if (!fresh.isNullOrBlank()) {
                    session.upstreamUrl = fresh
                    TimingLog.log("dvr: lien amont renouvelé · session=${session.config.id}")
                } else {
                    TimingLog.log("dvr: lien amont non renouvelé · session=${session.config.id}")
                }
            }
            val reqBuilder = Request.Builder().url(session.upstreamUrl)
            // VOD : on reprend à la position déjà écrite, pour ne pas
            // recommencer au début après une coupure (ou après un saut).
            val start = session.writePos
            if (session.config.streamType == StreamType.VOD_HTTP && start > 0L) {
                reqBuilder.header("Range", "bytes=$start-")
            }
            val request = reqBuilder.build()
            var gotBytes = false
            try {
                val call = dvrClient.newCall(request)
                session.currentCall = call
                call.execute().use { response ->
                    session.upstreamStatus = response.code
                    if (!response.isSuccessful) {
                        val msg = "HTTP ${response.code}"
                        val canRefresh = (response.code == 401 || response.code == 403) &&
                            session.config.refreshUrl != null && authFails < 3
                        if (canRefresh) {
                            authFails++
                            needsFreshUrl = true
                            refusedLink = true
                            renewPolicy.onRefused()
                            session.downloadError = msg
                            TimingLog.log(
                                "dvr: lien refusé ($msg) · renouvellement $authFails/3" +
                                    " · session=${session.config.id}"
                            )
                            throw IOException(msg)
                        }
                        if (definitive(response.code)) {
                            session.downloadError = msg
                            fatal = true
                            TimingLog.log("dvr: erreur définitive · $msg · session=${session.config.id}")
                            return@use
                        }
                        throw IOException(msg)
                    }
                    response.body?.contentType()?.toString()?.let { ct ->
                        if (ct.isNotBlank()) session.contentType = ct
                    }
                    if (session.contentType.contains("text/html", ignoreCase = true)) {
                        session.downloadError = "HTML au lieu du flux"
                        fatal = true
                        TimingLog.log("dvr: réponse HTML au lieu du flux · session=${session.config.id}")
                        return@use
                    }
                    val cl = response.body?.contentLength() ?: -1L
                    if (session.sourceTotalLength <= 0L && cl > 0L) {
                        session.sourceTotalLength = if (response.code == 206) start + cl else cl
                    }
                    session.sourceContentLength = cl
                    val input = response.body?.byteStream() ?: throw IOException("corps vide")
                    val chunk = ByteArray(CHUNK)
                    // Watchdog actif (vionix_native) : coupe une socket muette au bout de 7 s
                    // (10 s avant le tout premier octet) pour déclencher une reconnexion 0 ms.
                    val streamStartedAt = System.currentTimeMillis()
                    val watchdog = thread(name = "LiveDvr-wd-${session.config.id}", isDaemon = true) {
                        while (session.active && session.writerGeneration == myGen && session.currentCall === call) {
                            try {
                                Thread.sleep(1_000L)
                            } catch (_: InterruptedException) {
                                break
                            }
                            val now = System.currentTimeMillis()
                            val last = session.lastWriteAt
                            val ref = if (last > streamStartedAt) last else streamStartedAt
                            val silence = now - ref
                            val limit = if (last > streamStartedAt) LIVE_WATCHDOG_SILENCE_MS else LIVE_WATCHDOG_INITIAL_MS
                            if (silence >= limit) {
                                TimingLog.log("dvr: watchdog silence ${silence}ms · reconnexion")
                                runCatching { call.cancel() }
                                break
                            }
                        }
                    }
                    try {
                        // Resynchronisation MPEG-TS (0x47 / 188 o) uniquement lors d'une
                        // reconnexion amont afin d'éviter toute trame tronquée vers S905X.
                        var needTsResync = attempt > 0
                        var resyncChecked = 0
                        while (session.active) {
                            val n = input.read(chunk)
                            if (n < 0) throw IOException("flux terminé")
                            if (n == 0) continue
                            var writeOff = 0
                            var writeLen = n
                            if (needTsResync) {
                                val syncAt = TsResyncFilter.findSyncOffset(chunk, 0, n)
                                if (syncAt >= 0) {
                                    writeOff = syncAt
                                    writeLen = n - syncAt
                                    needTsResync = false
                                    if (syncAt > 0) {
                                        TimingLog.log("dvr: resynchro TS 0x47 (ignoré $syncAt o)")
                                    }
                                } else {
                                    resyncChecked += n
                                    if (resyncChecked >= 8 * 1024) {
                                        // Flux non-TS (ex. fMP4/FLV) : ne pas bloquer.
                                        needTsResync = false
                                    } else {
                                        continue
                                    }
                                }
                            }
                            val now = System.currentTimeMillis()
                            if (session.downloadError != null) {
                                session.downloadError = null
                                TimingLog.log(
                                    "dvr: amont rétabli · session=${session.config.id}"
                                )
                            }
                            val beforeWrite = session.writePos
                            if (isTs(session)) {
                                // Recale les PTS/DTS pour que le lecteur ne voie pas
                                // les sauts d'horodatage du fournisseur.
                                session.tsFixer.feed(chunk, writeOff, writeLen)
                                if (session.tsFixer.outLen > 0) {
                                    ringWrite(
                                        session, session.tsFixer.buffer,
                                        session.tsFixer.outStart, session.tsFixer.outLen
                                    )
                                }
                            } else {
                                ringWrite(session, chunk, writeOff, writeLen)
                            }
                            // lastWriteAt = activité amont : le watchdog silence
                            // ne coupe pas une socket qui envoie du contenu rejoué
                            // (même si rien n'est écrit dans l'anneau).
                            session.lastWriteAt = now
                            gotBytes = true
                            everBytes = true
                            authFails = 0
                            renewPolicy.onBytes()
                            val written = session.writePos - beforeWrite
                            if (written > 0L) rateSample(session, written.toInt(), now)
                            if (now - session.lastAnchorAt >= ANCHOR_STEP_MS) {
                                addAnchor(session, session.writePos, now)
                            }
                            // Le lecteur attend ces octets : on le réveille tout de suite.
                            fireSignal(session)
                            // Backpressure : on n'écrit jamais au-delà de la capacité
                            // devant le lecteur, sinon l'anneau écrase les octets non
                            // encore lus et provoque un saut en avant (catch-up).
                            // On attend qu'un lecteur se branche et consomme.
                            if (session.writePos - session.consumerPos >= session.capacity - CHUNK) {
                                var waited = 0L
                                while (session.active && session.writerGeneration == myGen &&
                                    session.writePos - session.consumerPos >= session.capacity - CHUNK
                                ) {
                                    if (session.consumerPos == 0L && waited >= 30_000L) break
                                    session.lastWriteAt = System.currentTimeMillis()
                                    Thread.sleep(50L)
                                    waited += 50L
                                }
                            }
                        }
                    } finally {
                        watchdog.interrupt()
                    }
                }
            } catch (e: Exception) {
                if (session.active) {
                    val msg = e.message ?: e.javaClass.simpleName
                    session.downloadError = msg
                    if (msg == "flux terminé") renewPolicy.onEof()
                    // Disque plein : on libère d'abord les caches jetables
                    // puis on retente. On n'abandonne en lecture directe
                    // qu'après plusieurs échecs consécutifs.
                    if (isNoSpace(e)) {
                        if (spaceRetries < MAX_SPACE_RETRIES) {
                            spaceRetries++
                            releaseCaches(session.appContext)
                            val freeMb = runCatching {
                                session.appContext.cacheDir.usableSpace / (1024 * 1024)
                            }.getOrDefault(-1L)
                            TimingLog.log(
                                "dvr: disque plein · caches libérés · ${freeMb} Mo libres" +
                                    " · nouvel essai $spaceRetries/$MAX_SPACE_RETRIES" +
                                    " · session=${session.config.id}"
                            )
                        } else {
                            fatal = true
                        }
                    }
                    TimingLog.log(
                        "dvr: amont interrompu · ${session.downloadError} · session=${session.config.id}" +
                            " · écrit=${session.writePos / (1024 * 1024)} Mo"
                    )
                }
            } finally {
                session.currentCall = null
            }

            if (!session.active) break
            if (session.writerGeneration != myGen) break
            if (fatal) break
            if (!gotBytes && !everBytes && attempt >= MAX_ATTEMPTS_NO_DATA) {
                // Rien n'est jamais arrivé : on rend l'erreur au lecteur pour
                // qu'il bascule sur la lecture directe.
                session.downloadError = "aucune donnée après ${attempt + 1} essais"
                TimingLog.log("dvr: abandon · ${session.downloadError} · session=${session.config.id}")
                break
            }
            if (gotBytes) {
                attempt = 0
                spaceRetries = 0
            }
            // Le serveur coupe le flux au bout d'environ une minute et refuse
            // l'ancien lien (401) : on redemande un lien frais avant de se
            // reconnecter, sans arrêter la session ni vider l'anneau.
            // Fin de flux normale (le fournisseur ferme la connexion) : le lien
            // reste valide. On reconnecte tout de suite et on ne renouvelle le
            // lien qu'en cas de refus (401/403), pour raccourcir le trou. Dès
            // qu'un refus suit une fin de flux, les fins de flux suivantes
            // renouvellent le lien avant de reconnecter (plus d'essai refusé).
            if (session.config.refreshUrl != null && renewPolicy.shouldRenewAfterCut()) {
                needsFreshUrl = true
                if (!refusedLink && renewPolicy.lastCutWasEof && renewPolicy.renewOnEof) {
                    TimingLog.log(
                        "dvr: fin de flux · lien renouvelé avant reconnexion" +
                            " · session=${session.config.id}"
                    )
                }
            }
            attempt++
            session.reconnects++
            totalReconnects++
            // Refus 401/403 : le lien est déjà remplacé, on repart sans attente.
            val waitMs = if (refusedLink) 0L else backoffMs(attempt)
            session.downloadError = "reconnexion $attempt dans ${waitMs / 1000}s"
            // Pour un flux MPEG-TS, l'horloge de sortie reste continue
            // (TsStampFixer garde outPts/shift) : pas de marque de
            // discontinuité, pour que le tampon absorbe la coupure amont sans
            // que le lecteur ne s'arrête ni ne vide son buffer. Pour les autres
            // types de flux, on garde l'ancien comportement.
            if (!isTs(session)) {
                session.discontinuityAt = session.writePos
            } else {
                session.discontinuityAt = -1L
            }
            // Le flux amont repart à un paquet neuf : jette le reliquat.
            session.tsFixer.reset()
            TimingLog.log(
                "dvr: reconnexion amont · essai $attempt dans ${waitMs / 1000}s" +
                    " · session=${session.config.id}"
            )
            var waited = 0L
            while (session.active && session.writerGeneration == myGen && waited < waitMs) {
                Thread.sleep(100L)
                waited += 100L
                if (sessions[session.config.id] !== session) break
            }
            if (session.writerGeneration != myGen) break
        }
        session.finished = true
        fireSignal(session)
        TimingLog.log(
            "dvr: écriture terminée · session=${session.config.id} · " +
                "${session.writePos / (1024 * 1024)} Mo · reconnexions=${session.reconnects}" +
                (session.downloadError?.let { " · erreur=$it" } ?: "")
        )
    }

    /** Vrai si l'anneau garde assez d'avance pour jeter le contenu rejoué. */
    private fun replaySkipAllowed(session: SessionState): Boolean {
        if (session.consumerPos <= 0L) return true
        val rate = if (session.rateBytesPerSec > 0L) session.rateBytesPerSec else BYTES_PER_SEC
        val ahead = (session.writePos - session.consumerPos).coerceAtLeast(0L)
        return ahead / rate >= REPLAY_MIN_BUFFER_SEC
    }

    private fun rateSample(session: SessionState, n: Int, now: Long) {
        session.rateWindowBytes += n
        val span = now - session.rateWindowStart
        if (span >= 2_500L) {
            val inst = session.rateWindowBytes * 1000L / span
            session.rateBytesPerSec = if (session.rateBytesPerSec <= 0L) inst
            else (session.rateBytesPerSec * 3L + inst) / 4L
            session.rateWindowBytes = 0
            session.rateWindowStart = now
        }
    }

    // ---------- Acceptation ----------

    private fun acceptLoop(sock: ServerSocket) {
        while (serverAlive && !sock.isClosed) {
            val client = runCatching { sock.accept() }.getOrNull() ?: break
            thread(name = "LiveDvr-serve", isDaemon = true) {
                runCatching { serveClient(client) }
            }
        }
    }

    private data class HttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>
    )

    private fun readRequest(input: java.io.InputStream): HttpRequest? {
        val reader = BufferedReader(InputStreamReader(input, Charsets.US_ASCII))
        val requestLine = runCatching { reader.readLine() }.getOrNull() ?: return null
        if (requestLine.isNullOrBlank()) return null
        if (requestLine.length > MAX_REQUEST_LINE) return null
        val parts = requestLine.split(" ", limit = 3)
        if (parts.size < 2) return null
        val method = parts[0].uppercase()
        val path = parts[1]
        val headers = LinkedHashMap<String, String>()
        var count = 0
        while (count < MAX_HEADER_LINES) {
            val line = runCatching { reader.readLine() }.getOrNull() ?: break
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) {
                val key = line.substring(0, idx).trim().lowercase()
                val value = line.substring(idx + 1).trim()
                headers[key] = value
            }
            count++
        }
        return HttpRequest(method, path, headers)
    }

    private fun validHost(headers: Map<String, String>, port: Int): Boolean {
        val host = headers["host"] ?: return true
        val h = host.lowercase()
        return h.contains("127.0.0.1:$port") || h.contains("localhost:$port") ||
            h == "127.0.0.1" || h == "localhost"
    }

    /** Première synchro TS vérifiée (paquets espacés de 188 octets) à partir de [start]. */
    private fun alignTsForward(session: SessionState, start: Long, oldest: Long): Long {
        val at = start.coerceAtLeast(oldest)
        val probe = ByteArray(188 * 4)
        val got = runCatching { ringRead(session, probe, 0, probe.size, at) }.getOrDefault(0)
        // Vérifie la cadence MPEG-TS (0x47 tous les 188 octets) pour éviter les faux positifs.
        for (i in 0 until (got - 188)) {
            if (probe[i] == 0x47.toByte() && probe[i + 188] == 0x47.toByte()) {
                return at + i
            }
        }
        for (i in 0 until got) {
            if (probe[i] == 0x47.toByte()) return at + i
        }
        return at
    }

    private fun alignTsStart(session: SessionState, start: Long, oldest: Long): Long {
        if (session.capacity <= 0) return start
        val probe = ByteArray(256)
        val windowStart = (start - 187).coerceAtLeast(oldest)
        val len = (start + 188 - windowStart).coerceAtMost(probe.size.toLong()).toInt()
        val got = runCatching { ringRead(session, probe, 0, len, windowStart) }.getOrDefault(0)
        if (got <= 0) return start
        // Cherche en arrière le dernier octet de synchro 0x47.
        for (i in (start - windowStart).toInt() downTo 0) {
            if (i < got && probe[i] == 0x47.toByte()) return windowStart + i
        }
        for (i in (start - windowStart).toInt() + 1 until got) {
            if (probe[i] == 0x47.toByte()) return windowStart + i
        }
        return start
    }

    private fun serveClient(client: Socket) {
        client.use { c ->
            c.soTimeout = 15_000
            val req = readRequest(c.getInputStream()) ?: return
            c.soTimeout = 0
            val out = BufferedOutputStream(c.getOutputStream())
            val method = req.method
            val port = (server?.localPort ?: 0)

            if (!validHost(req.headers, port)) {
                writeStatus(out, 400, "Bad Request", "text/plain", close = true)
                return
            }
            if (method != "GET" && method != "HEAD") {
                writeStatus(out, 405, "Method Not Allowed", "text/plain", close = true)
                return
            }

            val path = req.path.substringBefore("?")
            if (path == "/health") {
                writeStatus(out, 200, "OK", "text/plain", close = true, body = "ok")
                return
            }
            if (path == "/metrics") {
                writeStatus(out, 200, "OK", "text/plain", close = true, body = buildMetrics())
                return
            }

            val m = Regex("^/session/([^/]+)/media$").find(path)
            if (m == null) {
                writeStatus(out, 404, "Not Found", "text/plain", close = true)
                return
            }
            val sessionId = m.groupValues[1]
            val session = sessions[sessionId]
            if (session == null) {
                writeStatus(out, 404, "Not Found", "text/plain", close = true)
                return
            }

            // Range optionnel : flux séquentiel, on ne fabrique jamais de 206.
            var requestedStart: Long? = null
            req.headers["range"]?.let { rh ->
                val rm = Regex("bytes=(\\d+)-(\\d*)", RegexOption.IGNORE_CASE).find(rh.trim())
                if (rm != null) requestedStart = rm.groupValues[1].toLongOrNull()
            }
            val firstRequest = session.consumerPos == 0L && session.bytesServed == 0L
            val initialPlay = firstRequest || requestedStart == null || requestedStart == 0L
            // Le redémarrage amont sur saut/reprise ne concerne que les films
            // (VOD) : le direct garde son comportement d'origine.
            val rangeSeek = !initialPlay && requestedStart != null && requestedStart!! > 0L &&
                session.config.streamType == StreamType.VOD_HTTP

            // Saut / reprise sur un film en tampon : on relance l'amont à cette
            // position au lieu de chercher dans l'anneau. Le tampon reste aligné
            // et on évite les 416.
            if (rangeSeek) {
                val seekPos = requestedStart!!
                restartUpstream(session, seekPos)
                val waitDeadline = System.currentTimeMillis() + FIRST_FRAME_WAIT_MS
                while (session.active && !session.finished &&
                    System.currentTimeMillis() < waitDeadline &&
                    session.writePos <= seekPos
                ) {
                    waitSignal(session, POLL_MS)
                }
                if (session.finished && session.writePos <= seekPos && session.downloadError != null) {
                    val code = if (session.upstreamStatus in 400..599) session.upstreamStatus else 502
                    writeStatus(out, code, statusText(code), session.contentType, close = true)
                    return
                }
                val total = session.sourceTotalLength
                val end = if (total > 0L) total - 1L else -1L
                val remaining = if (total > 0L) (total - seekPos).coerceAtLeast(0L) else -1L
                val header = StringBuilder()
                header.append("HTTP/1.1 206 Partial Content\r\n")
                header.append("Content-Type: ${session.contentType}\r\n")
                header.append("Accept-Ranges: bytes\r\n")
                header.append("Content-Range: bytes $seekPos-${if (end >= 0) end else "*"}${if (total > 0L) "/$total" else "/*"}\r\n")
                if (remaining >= 0L) header.append("Content-Length: $remaining\r\n")
                header.append("Cache-Control: no-store\r\n")
                header.append("Connection: close\r\n\r\n")
                out.write(header.toString().toByteArray(Charsets.US_ASCII))
                out.flush()

                val buf = ByteArray(CHUNK)
                var readPos = seekPos
                session.consumerPos = readPos
                while (sessions[session.config.id] === session && session.active) {
                    val oldestNow = session.oldestOffset
                    if (readPos < oldestNow) {
                        readPos = oldestNow
                        session.consumerPos = readPos
                    }
                    val limit = session.writePos
                    var available = if (limit > readPos) (limit - readPos) else 0L
                    if (available > CHUNK) available = CHUNK.toLong()
                    if (available <= 0L) {
                        if (session.finished) break
                        waitSignal(session, POLL_MS)
                        continue
                    }
                    val n = runCatching { ringRead(session, buf, 0, available.toInt(), readPos) }
                        .getOrDefault(0)
                    if (n <= 0) {
                        if (session.finished) break
                        waitSignal(session, POLL_MS)
                        continue
                    }
                    try {
                        out.write(buf, 0, n)
                        out.flush()
                    } catch (e: Exception) {
                        break
                    }
                    readPos += n
                    session.consumerPos = readPos
                    session.bytesServed += n
                    totalBytesServed += n
                }
                out.flush()
                return
            }

            val delayMs = session.config.delaySec * 1000L

            // Attente de départ : jusqu'à ce que le retard demandé soit
            // réellement dans le tampon (mesuré en secondes, pas en octets).
            // On sort aussi si l'amont a échoué, pour ne pas attendre à vide.
            if (initialPlay) {
                val deadline = System.currentTimeMillis() + delayMs + FIRST_FRAME_WAIT_MS
                while (session.active && !session.finished &&
                    System.currentTimeMillis() < deadline &&
                    (limitAt(session, System.currentTimeMillis() - delayMs) <= 0L ||
                        System.currentTimeMillis() - session.config.createdAt < delayMs)
                ) {
                    waitSignal(session, POLL_MS)
                }
            }

            // Erreur amont déjà connue : propagation du statut.
            if (session.finished && session.writePos == 0L && session.downloadError != null) {
                val code = if (session.upstreamStatus in 400..599) session.upstreamStatus else 502
                writeStatus(out, code, statusText(code), session.contentType, close = true)
                return
            }

            val oldest = session.oldestOffset
            val now = System.currentTimeMillis()
            val byTime = limitAt(session, now - delayMs)
            var start: Long = when {
                session.finished -> if (byTime > 0) byTime else oldest
                // Relance sur la même session : on repart au bord courant, à la
                // même distance du direct. On ne recule jamais.
                byTime > 0 -> byTime
                else -> maxOf(oldest, requestedStart ?: 0L)
            }
            if (start < oldest) start = oldest
            if (start < 0) start = 0L
            if (start > session.writePos) start = session.writePos
            if (initialPlay && isTs(session)) start = alignTsStart(session, start, oldest)

            val vodRanges = session.config.streamType == StreamType.VOD_HTTP
            if (method == "HEAD") {
                val h = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: ${session.contentType}\r\n" +
                    (if (vodRanges) "Accept-Ranges: bytes\r\n" else "") +
                    (if (vodRanges && session.sourceTotalLength > 0L) "Content-Length: ${session.sourceTotalLength}\r\n" else "") +
                    "Cache-Control: no-store\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(h.toByteArray(Charsets.US_ASCII))
                out.flush()
                return
            }

            val header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: ${session.contentType}\r\n" +
                (if (vodRanges) "Accept-Ranges: bytes\r\n" else "") +
                (if (vodRanges && session.sourceTotalLength > 0L) "Content-Length: ${session.sourceTotalLength}\r\n" else "") +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n\r\n"
            out.write(header.toByteArray(Charsets.US_ASCII))
            out.flush()

            val rate = if (session.rateBytesPerSec > 0L) session.rateBytesPerSec else BYTES_PER_SEC
            val measuredDelay = ((session.writePos - start).coerceAtLeast(0L)) / rate
            val mbps = session.rateBytesPerSec * 8.0 / 1_000_000.0
            TimingLog.log(
                "dvr: lecteur connecté · départ=${start / (1024 * 1024)} Mo" +
                    " · retard mesuré=${measuredDelay}s · tas=${session.writePos / (1024 * 1024)} Mo" +
                    " · débit=${"%.2f".format(mbps)} Mbit/s" +
                    (if (firstRequest) "" else " (reprise)")
            )

            val buf = ByteArray(CHUNK)
            var readPos = start
            session.consumerPos = readPos
            var aligning = initialPlay
            while (sessions[session.config.id] === session && session.active) {
                // Rattrapage : le lecteur est sorti de l'anneau.
                val oldestNow = session.oldestOffset
                if (readPos < oldestNow) {
                    readPos = if (isTs(session)) alignTsStart(session, oldestNow, oldestNow) else oldestNow
                    session.consumerPos = readPos
                    aligning = false
                    TimingLog.log(
                        "dvr: lecteur rattrapé par l'anneau · saut en avant · session=${session.config.id}"
                    )
                }
                val disc = session.discontinuityAt
                if (aligning && disc >= 0L && isTs(session)) {
                    readPos = alignTsForward(session, maxOf(readPos, disc), oldestNow)
                    session.consumerPos = readPos
                    aligning = false
                    TimingLog.log(
                        "dvr: reprise après discontinuité · offset=${readPos / (1024 * 1024)} Mo"
                    )
                }

                // Une fois le délai initial constitué au démarrage, on livre tout
                // ce qui est disponible jusqu'à writePos : ainsi une rafale
                // renforce la réserve disque, et après une coupure réseau les
                // nouveaux octets repartent immédiatement (plus de gel artificiel
                // supplémentaire de `delaySec` secondes).
                val limit = session.writePos
                var available = if (limit > readPos) (limit - readPos) else 0L
                if (available > CHUNK) available = CHUNK.toLong()
                if (disc >= 0L && isTs(session)) {
                    if (disc > readPos && disc < readPos + available) {
                        // On s'arrête juste avant la coupure amont, puis on aligne.
                        available = disc - readPos
                        aligning = true
                    } else if (disc == readPos && available > 0L && !aligning) {
                        val aligned = alignTsForward(session, disc, oldestNow)
                        if (aligned > readPos) {
                            readPos = aligned
                            session.consumerPos = readPos
                            TimingLog.log(
                                "dvr: reprise après discontinuité · offset=${readPos / (1024 * 1024)} Mo"
                            )
                            continue
                        }
                    }
                }
                if (available <= 0L) {
                    if (session.finished) break
                    // Aucune fin de flux : on garde la réponse ouverte, le
                    // lecteur bufferise et repart seul au retour des octets.
                    waitSignal(session, POLL_MS)
                    continue
                }
                val n = runCatching { ringRead(session, buf, 0, available.toInt(), readPos) }
                    .getOrDefault(0)
                if (n <= 0) {
                    if (session.finished) break
                    waitSignal(session, POLL_MS)
                    continue
                }
                try {
                    out.write(buf, 0, n)
                    out.flush()
                } catch (e: Exception) {
                    break
                }
                readPos += n
                session.consumerPos = readPos
                session.bytesServed += n
                totalBytesServed += n
            }
            out.flush()
        }
    }

    private fun writeStatus(
        out: BufferedOutputStream,
        code: Int,
        reason: String,
        contentType: String,
        close: Boolean,
        body: String? = null
    ) {
        val bytes = body?.toByteArray(Charsets.UTF_8)
        val h = StringBuilder()
        h.append("HTTP/1.1 $code $reason\r\n")
        h.append("Content-Type: $contentType\r\n")
        if (bytes != null) h.append("Content-Length: ${bytes.size}\r\n")
        h.append("Cache-Control: no-store\r\n")
        if (close) h.append("Connection: close\r\n")
        h.append("\r\n")
        out.write(h.toString().toByteArray(Charsets.US_ASCII))
        if (bytes != null) out.write(bytes)
        out.flush()
    }

    private fun statusText(code: Int): String = when (code) {
        200 -> "OK"
        206 -> "Partial Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        408 -> "Request Timeout"
        416 -> "Range Not Satisfiable"
        429 -> "Too Many Requests"
        502 -> "Bad Gateway"
        503 -> "Service Unavailable"
        504 -> "Gateway Timeout"
        else -> "Error"
    }

    private fun buildMetrics(): String {
        val sb = StringBuilder()
        sb.append("sessions=${sessions.size}\n")
        sb.append("totalSessions=$totalSessions\n")
        sb.append("totalBytesServed=$totalBytesServed\n")
        sb.append("totalReconnects=$totalReconnects\n")
        for ((id, s) in sessions) {
            val rate = if (s.rateBytesPerSec > 0L) s.rateBytesPerSec else BYTES_PER_SEC
            val lagMs = ((s.writePos - s.consumerPos).coerceAtLeast(0L)) * 1000L / rate
            sb.append("session.$id.writePos=${s.writePos}\n")
            sb.append("session.$id.oldest=${s.oldestOffset}\n")
            sb.append("session.$id.consumerPos=${s.consumerPos}\n")
            sb.append("session.$id.lagSec=${lagMs / 1000}\n")
            sb.append("session.$id.rateKBps=${s.rateBytesPerSec / 1024}\n")
            sb.append("session.$id.reconnects=${s.reconnects}\n")
            sb.append("session.$id.finished=${s.finished}\n")
            sb.append("session.$id.upstream=${s.downloadError ?: "ok"}\n")
        }
        return sb.toString()
    }
}
