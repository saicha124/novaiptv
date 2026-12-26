package com.novatv.player.playback

import android.content.Context
import android.os.StatFs
import com.google.gson.Gson
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Cache « Popcorn » des films et séries, découpé en blocs de 2 Mo sur le
 * stockage flash (guide §2).
 *
 * Points clés :
 * - Les octets écrits dans le bloc courant sont exposés immédiatement
 *   ([getAvailableBytesFrom]) : ExoPlayer n'a plus besoin d'attendre 2 Mo
 *   complets avant de recevoir la première image (démarrage rapide même à bas
 *   débit).
 * - Fonctionne aussi lorsque la taille totale ([totalBytes]) est inconnue
 *   (flux chunked / proxy IPTV sans `Content-Length`).
 * - La taille totale occupée sur le disque est maintenue en mémoire (pas de
 *   scan O(n²) à chaque éviction).
 * - Les métadonnées (taille totale, type, extension, préparation soirée) sont
 *   écrites dans `meta.json` pour survivre à un redémarrage de l'application.
 */
class VodBlockCache(
    private val root: File,
    totalBytes: Long,
    /** Plafond du cache sur le disque, en octets. */
    val maxCacheBytes: Long
) {

    /** Métadonnées persistées d'une session de cache. */
    data class CacheMeta(
        val totalBytes: Long = 0L,
        val contentType: String = "",
        val ext: String = "",
        val isEveningPrep: Boolean = false,
        val preparedAt: Long = 0L,
        val title: String = "",
        val vodId: String = "",
        val cmd: String = "",
        val poster: String = "",
        val durationSec: Double = 0.0,
        val sourceUrl: String = "",
        val preparedBytes: Long = 0L
    )

    companion object {
        /** Taille d'un bloc : 2 Mo. */
        const val BLOCK_SIZE = 2L * 1024L * 1024L
        /** On ne scanne le disque que tous les 16 Mo écrits (usure eMMC). */
        private const val EVICTION_CHECK_INTERVAL_BYTES = 16L * 1024L * 1024L
        /** Blocs gardés derrière la lecture (~80 Mo, 3-5 min de retour arrière). */
        private const val BACK_BUFFER_BLOCKS = 40L
        /** Plafond du cache sur le disque (1,5 Go). */
        const val MAX_LEAD_BYTES = 1500L * 1024L * 1024L
        /** Plancher du cache sur le disque (150 Mo). */
        const val MIN_CACHE_BYTES = 150L * 1024L * 1024L

        private const val META_FILE = "meta.json"
        private val gson = Gson()

        /** Répertoire racine du cache VOD : clé USB externe si disponible (>= 1 Go libres), sinon cache interne. */
        fun baseDir(context: Context): File {
            val external = runCatching {
                val dirs = context.applicationContext.getExternalFilesDirs(null)
                dirs.getOrNull(1)?.takeIf { it.exists() && it.canWrite() && StatFs(it.absolutePath).availableBytes >= 1_000L * 1024L * 1024L }
            }.getOrNull()
            return File(external ?: context.cacheDir, "vionix_vod_blocks")
        }

        /** Vrai si le cache est posé sur une clé USB / stockage externe. */
        fun isUsbBacked(context: Context): Boolean {
            val base = baseDir(context).absolutePath
            return !base.startsWith(context.applicationContext.cacheDir.absolutePath)
        }

        /** Quota dynamique : adapté à la Mi Box S (jusqu'à 800 Mo en eMMC interne, 1,2 Go sur clé USB). */
        fun quota(context: Context, targetDir: File = context.cacheDir): Long {
            val path = if (targetDir.exists()) targetDir.absolutePath else context.cacheDir.absolutePath
            val free = runCatching { StatFs(path).availableBytes }
                .getOrDefault(0L)
            val isUsb = !path.startsWith(context.cacheDir.absolutePath)
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            val lowRam = am?.isLowRamDevice == true || (Runtime.getRuntime().maxMemory() / (1024L * 1024L)) in 1..256
            val maxAllowed = when {
                isUsb -> 1200L * 1024L * 1024L
                lowRam -> 800L * 1024L * 1024L
                else -> MAX_LEAD_BYTES
            }
            if (free <= 0L) return MIN_CACHE_BYTES
            return (free / 4).coerceIn(MIN_CACHE_BYTES, maxAllowed)
        }

        /** Clé de répertoire stable et sans collision. */
        fun sessionDirName(key: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
            val hex = buildString(16) {
                for (i in 0 until 8) append("%02x".format(digest[i]))
            }
            return "vod_$hex"
        }

        /** Cache d'une adresse, dans son propre répertoire de session. */
        fun forUrl(context: Context, url: String, totalBytes: Long = 0L): VodBlockCache {
            val base = baseDir(context)
            val dir = File(base, sessionDirName(url))
            if (!dir.exists()) dir.mkdirs()
            return VodBlockCache(dir, totalBytes, quota(context, base))
        }

        /** Lit `meta.json` d'un répertoire de session, ou null s'il est absent/illisible. */
        fun readMeta(dir: File): CacheMeta? = runCatching {
            val file = File(dir, META_FILE)
            if (!file.exists()) return@runCatching null
            gson.fromJson(file.readText(), CacheMeta::class.java)
        }.getOrNull()

        /** Supprime les sessions d'autres adresses restées sur le disque (en protégeant les préparations soirée). */
        fun pruneOtherSessions(
            context: Context,
            keepUrl: String,
            alsoKeepUrl: String? = null,
            alsoKeepUrl2: String? = null
        ) {
            val keep = sessionDirName(keepUrl)
            val keep2 = alsoKeepUrl?.takeIf { it.isNotBlank() }?.let { sessionDirName(it) }
            val keep3 = alsoKeepUrl2?.takeIf { it.isNotBlank() }?.let { sessionDirName(it) }
            val bases = listOfNotNull(
                File(context.cacheDir, "vionix_vod_blocks"),
                runCatching {
                    context.applicationContext.getExternalFilesDirs(null).getOrNull(1)
                        ?.let { File(it, "vionix_vod_blocks") }
                }.getOrNull()
            ).distinctBy { it.absolutePath }
            bases.forEach { base ->
                runCatching {
                    val files = base.listFiles() ?: return@runCatching
                    for (file in files) {
                        if (!file.isDirectory) continue
                        if (file.name == keep || file.name == keep2 || file.name == keep3) continue
                        // Toute préparation « Prêt ce soir » est protégée, même
                        // après un redémarrage (plus de clé unique en RAM).
                        if (readMeta(file)?.isEveningPrep == true) continue
                        file.deleteRecursively()
                    }
                }
            }
        }
    }

    /** Répertoire de la session sur le disque. */
    val dir: File get() = root

    /** Métadonnées persistées de la session. */
    @Volatile
    var meta: CacheMeta = CacheMeta()
        private set

    @Volatile
    private var totalBytesValue: Long = totalBytes

    /** Taille annoncée par le serveur, 0 si inconnue (persistée dans meta.json). */
    var totalBytes: Long
        get() = totalBytesValue
        set(value) {
            synchronized(ioLock) {
                totalBytesValue = value
                if (value > 0L) {
                    meta = meta.copy(totalBytes = value)
                    persistMetaLocked()
                }
            }
        }

    /** Met à jour les métadonnées et les écrit sur le disque. */
    fun updateMeta(transform: (CacheMeta) -> CacheMeta) {
        synchronized(ioLock) {
            val next = transform(meta)
            meta = next
            if (next.totalBytes > 0L && totalBytesValue <= 0L) totalBytesValue = next.totalBytes
            persistMetaLocked()
        }
    }

    private fun persistMetaLocked() {
        runCatching {
            if (!root.exists()) root.mkdirs()
            val effectiveTotal = if (totalBytesValue > 0L) totalBytesValue else meta.totalBytes
            var snapshot = meta.copy(totalBytes = effectiveTotal)
            // Une préparation soirée écrite par une autre instance (ou avant
            // un redémarrage) ne doit jamais être effacée par une mise à jour
            // de lecture en ligne.
            val onDisk = readMeta(root)
            if (onDisk != null && onDisk.isEveningPrep && !snapshot.isEveningPrep) {
                snapshot = snapshot.copy(
                    isEveningPrep = true,
                    preparedAt = onDisk.preparedAt,
                    title = snapshot.title.ifBlank { onDisk.title },
                    vodId = snapshot.vodId.ifBlank { onDisk.vodId },
                    cmd = snapshot.cmd.ifBlank { onDisk.cmd },
                    poster = snapshot.poster.ifBlank { onDisk.poster },
                    durationSec = if (snapshot.durationSec > 0.0) snapshot.durationSec else onDisk.durationSec,
                    sourceUrl = snapshot.sourceUrl.ifBlank { onDisk.sourceUrl },
                    preparedBytes = maxOf(snapshot.preparedBytes, onDisk.preparedBytes),
                    contentType = snapshot.contentType.ifBlank { onDisk.contentType },
                    ext = snapshot.ext.ifBlank { onDisk.ext }
                )
                meta = snapshot
            }
            // Écriture atomique : fichier temporaire puis renommage, pour ne
            // jamais laisser un meta.json tronqué après une coupure.
            val target = File(root, META_FILE)
            val tmp = File(root, "$META_FILE.tmp")
            tmp.writeText(gson.toJson(snapshot))
            if (!tmp.renameTo(target)) {
                runCatching { target.delete() }
                if (!tmp.renameTo(target)) {
                    target.writeText(gson.toJson(snapshot))
                    runCatching { tmp.delete() }
                }
            }
        }
    }

    /** Index des blocs complets : bloc -> nombre d'octets écrits. */
    val completedBlocks = ConcurrentHashMap<Long, Long>()

    /** Taille écrite par bloc (comprend les blocs partiels en cours de téléchargement). */
    val writtenBlocks = ConcurrentHashMap<Long, Long>()

    /** Taille totale suivie en mémoire pour éviter de parcourir le disque en boucle. */
    private val trackedSizeBytes = AtomicLong(0L)

    /** Dernière position de lecture connue du lecteur, en octets. */
    @Volatile
    var playPositionBytes: Long = 0L
        private set

    private var lastEvictAt: Long = 0L
    private val ioLock = Any()
    private var activeWriterIndex: Long = -1L
    private var activeWriterRaf: RandomAccessFile? = null
    private var activeReaderIndex: Long = -1L
    private var activeReaderRaf: RandomAccessFile? = null

    private fun closeActiveWriterLocked() {
        runCatching { activeWriterRaf?.close() }
        activeWriterRaf = null
        activeWriterIndex = -1L
    }

    private fun closeActiveReaderLocked() {
        val raf = activeReaderRaf
        activeReaderRaf = null
        activeReaderIndex = -1L
        if (raf != null) runCatching { raf.close() }
    }

    /** Ferme proprement les descripteurs ouverts (économie eMMC Mi Box S). */
    fun close() {
        synchronized(ioLock) {
            closeActiveWriterLocked()
            closeActiveReaderLocked()
        }
    }

    init {
        val loaded = readMeta(root)
        if (loaded != null) meta = loaded
        if (totalBytesValue <= 0L && meta.totalBytes > 0L) totalBytesValue = meta.totalBytes
        // Une session déjà présente sur le disque est relue, pour que la
        // reprise ne perde pas ce qui est déjà écrit.
        var initialTotal = 0L
        runCatching {
            root.listFiles { file -> file.name.startsWith("block_") }?.forEach { file ->
                val index = file.name.removePrefix("block_").removeSuffix(".bin").toLongOrNull()
                    ?: return@forEach
                val len = file.length()
                if (len > 0L) {
                    writtenBlocks[index] = len
                    initialTotal += len
                    if (isBlockWritten(index, len)) completedBlocks[index] = len
                }
            }
        }
        trackedSizeBytes.set(initialTotal)
        if (totalBytesValue > 0L && meta.totalBytes != totalBytesValue) {
            meta = meta.copy(totalBytes = totalBytesValue)
            persistMetaLocked()
        }
    }

    private fun blockFile(index: Long): File = File(root, "block_$index.bin")

    /** Vrai si le bloc a reçu tout ce qu'il doit recevoir. */
    private fun isBlockWritten(index: Long, length: Long): Boolean {
        val expected = expectedBlockBytes(index)
        return expected > 0L && length >= expected
    }

    /** Octets attendus dans un bloc (2 Mo, sauf le dernier si taille connue). */
    private fun expectedBlockBytes(index: Long): Long {
        val start = index * BLOCK_SIZE
        if (totalBytes <= 0L) return BLOCK_SIZE
        return (totalBytes - start).coerceIn(0L, BLOCK_SIZE)
    }

    fun isBlockComplete(index: Long): Boolean = completedBlocks.containsKey(index)

    /** Longueur lisible depuis le début d'un bloc (complète ou partielle). */
    fun blockWrittenBytes(index: Long): Long = writtenBlocks[index] ?: 0L

    /**
     * Écrit [length] octets de [data] à la position absolue [position] du
     * fichier distant, en respectant les frontières des blocs de 2 Mo.
     */
    fun writeBytes(position: Long, data: ByteArray, offset: Int, length: Int) {
        if (length <= 0) return
        var pos = position
        var off = offset
        var left = length
        while (left > 0) {
            val index = pos / BLOCK_SIZE
            val at = pos % BLOCK_SIZE
            val inBlock = minOf(left.toLong(), BLOCK_SIZE - at).toInt()
            synchronized(ioLock) {
                runCatching {
                    val file = blockFile(index)
                    if (!file.exists()) file.createNewFile()
                    // Le descripteur de lecture du même bloc reste valide : les
                    // écritures sont visibles sans le fermer (pas de fermeture
                    // répétée pendant le téléchargement). L'éviction et clear
                    // ferment déjà le descripteur quand un bloc est supprimé.
                    val prevLen = writtenBlocks[index] ?: file.length()
                    // Garde le descripteur ouvert sur le bloc actif pour éviter
                    // des milliers d'open()/close() sur la flash eMMC de la Mi Box S.
                    val raf = if (activeWriterIndex == index && activeWriterRaf != null) {
                        activeWriterRaf!!
                    } else {
                        closeActiveWriterLocked()
                        RandomAccessFile(file, "rw").also {
                            activeWriterRaf = it
                            activeWriterIndex = index
                        }
                    }
                    raf.seek(at)
                    raf.write(data, off, inBlock)
                    val size = maxOf(prevLen, at + inBlock)
                    if (size > prevLen) {
                        trackedSizeBytes.addAndGet(size - prevLen)
                    }
                    writtenBlocks[index] = size
                    if (size >= expectedBlockBytes(index)) {
                        completedBlocks[index] = size
                        if (activeWriterIndex == index) closeActiveWriterLocked()
                    }
                }.onFailure {
                    closeActiveWriterLocked()
                }
            }
            pos += inBlock
            off += inBlock
            left -= inBlock
        }
    }

    /**
     * Lit [length] octets du cache à la position absolue [position], avec un
     * descripteur de lecture persistant sur le bloc actif (moins d'open/close
     * sur l'eMMC de la Mi Box S).
     */
    fun readBytes(position: Long, out: ByteArray, length: Int): Int {
        if (length <= 0) return 0
        var pos = position
        var written = 0
        synchronized(ioLock) {
            while (written < length) {
                val index = pos / BLOCK_SIZE
                val at = pos % BLOCK_SIZE
                val availInBlock = (blockWrittenBytes(index) - at).coerceAtLeast(0L)
                if (availInBlock <= 0L) break
                val max = minOf((length - written).toLong(), BLOCK_SIZE - at, availInBlock).toInt()
                val raf = if (activeReaderIndex == index && activeReaderRaf != null) {
                    activeReaderRaf!!
                } else {
                    closeActiveReaderLocked()
                    val file = blockFile(index)
                    if (!file.exists()) break
                    val opened = runCatching { RandomAccessFile(file, "r") }.getOrNull() ?: break
                    activeReaderRaf = opened
                    activeReaderIndex = index
                    opened
                }
                val read = runCatching {
                    raf.seek(at)
                    raf.read(out, written, max)
                }.getOrElse {
                    closeActiveReaderLocked()
                    0
                }
                if (read <= 0) break
                written += read
                pos += read
            }
        }
        return written
    }

    /**
     * Octets disponibles en continu sur le disque à partir de [fromBytePosition].
     *
     * Contrairement à l'ancienne implémentation qui attendait qu'un bloc entier
     * de 2 Mo soit complet ET que `totalBytes > 0`, on expose immédiatement les
     * octets déjà écrits dans le bloc courant tant qu'il n'y a pas de trou.
     * Une sonde de fin de fichier (MKV Cues, MP4 moov) n'écrit qu'un bloc isolé
     * loin devant : elle ne fait pas croire à une avance continue.
     */
    fun getAvailableBytesFrom(fromBytePosition: Long): Long {
        var pos = fromBytePosition.coerceAtLeast(0L)
        var total = 0L
        while (totalBytes <= 0L || pos < totalBytes) {
            val index = pos / BLOCK_SIZE
            val at = pos % BLOCK_SIZE
            val written = writtenBlocks[index] ?: 0L
            if (written <= at) break
            val expected = expectedBlockBytes(index)
            val usableEnd = if (totalBytes > 0L) minOf(written, expected) else written
            val usable = (usableEnd - at).coerceAtLeast(0L)
            if (usable <= 0L) break
            total += usable
            pos += usable
            // Si ce bloc n'est pas encore plein, on ne peut pas sauter au suivant.
            if (usableEnd < expected) break
        }
        return total
    }

    /** Position de lecture vue par le cache : sert à l'éviction et au débit. */
    fun setPlayPosition(position: Long) {
        if (position >= 0L) playPositionBytes = position
    }

    /** Avance réelle sur le disque devant la position de lecture. */
    fun cachedAheadBytes(): Long = getAvailableBytesFrom(playPositionBytes)

    /** Place occupée par la session, en octets (maintenue en mémoire). */
    fun sizeBytes(): Long = trackedSizeBytes.get().coerceAtLeast(0L)

    /**
     * Éviction glissante : garde [BACK_BUFFER_BLOCKS] blocs derrière la
     * lecture, supprime les plus anciens tant que le quota est dépassé.
     */
    fun evictOldBlocks(currentPlayByte: Long, maxBytes: Long = maxCacheBytes) {
        if (sizeBytes() <= maxBytes) return
        if (currentPlayByte - lastEvictAt < EVICTION_CHECK_INTERVAL_BYTES) return
        lastEvictAt = currentPlayByte
        val minKeepBlock = (currentPlayByte / BLOCK_SIZE - BACK_BUFFER_BLOCKS).coerceAtLeast(0L)
        synchronized(ioLock) {
            val candidates = writtenBlocks.keys
                .toList()
                .filter { it < minKeepBlock }
                .sorted()
            var total = sizeBytes()
            for (index in candidates) {
                if (total <= maxBytes) break
                if (index == activeWriterIndex) closeActiveWriterLocked()
                if (index == activeReaderIndex) closeActiveReaderLocked()
                val file = blockFile(index)
                val len = writtenBlocks[index] ?: 0L
                if (!file.exists() || file.delete()) {
                    writtenBlocks.remove(index)
                    completedBlocks.remove(index)
                    val deleted = if (len > 0L) len else 0L
                    total = (total - deleted).coerceAtLeast(0L)
                }
            }
            trackedSizeBytes.set(total)
        }
    }

    /** Vide la session sur le disque. */
    fun clear() {
        synchronized(ioLock) {
            closeActiveWriterLocked()
            closeActiveReaderLocked()
            completedBlocks.clear()
            writtenBlocks.clear()
            trackedSizeBytes.set(0L)
            lastEvictAt = 0L
            totalBytesValue = 0L
            meta = CacheMeta()
            runCatching { root.listFiles()?.forEach { it.delete() } }
        }
    }
}
