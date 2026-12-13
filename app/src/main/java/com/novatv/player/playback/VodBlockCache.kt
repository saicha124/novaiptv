package com.novatv.player.playback

import android.content.Context
import android.os.StatFs
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap

/**
 * Cache « Popcorn » des films et séries, découpé en blocs de 2 Mo sur le
 * stockage flash (guide §2).
 *
 * Un fichier unique ne permettrait ni un seek immédiat ni l'effacement des
 * vieux octets sans réécrire tout le fichier. Chaque bloc est donc un fichier
 * séparé : on sait exactement ce qui est complet, et on supprime les blocs
 * derrière la lecture sans toucher au reste.
 *
 * La mémoire vive ne garde qu'un index des blocs complets
 * ([completedBlocks]) : quelques kilo-octets, pas des mégaoctets.
 */
class VodBlockCache(
    private val root: File,
    /** Taille annoncée par le serveur, 0 si inconnue. */
    @Volatile var totalBytes: Long,
    /** Plafond du cache sur le disque, en octets. */
    val maxCacheBytes: Long
) {

    companion object {
        /** Taille d'un bloc : 2 Mo. */
        const val BLOCK_SIZE = 2L * 1024L * 1024L
        /** On ne scanne le disque que tous les 16 Mo écrits (usure eMMC). */
        private const val EVICTION_CHECK_INTERVAL_BYTES = 16L * 1024L * 1024L
        /** Blocs gardés derrière la lecture (~80 Mo, 3-5 min de retour arrière). */
        private const val BACK_BUFFER_BLOCKS = 40L
        /** Plafond du cache sur le disque (1,5 Go). */
        const val MAX_LEAD_BYTES = 1500L * 1024L * 1024L
        /** Plancher du cache sur le disque (200 Mo). */
        const val MIN_CACHE_BYTES = 200L * 1024L * 1024L

        /** Quota dynamique : le quart de la place libre, borné à 200 Mo-1,5 Go. */
        fun quota(context: Context): Long {
            val free = runCatching { StatFs(context.cacheDir.absolutePath).availableBytes }
                .getOrDefault(0L)
            if (free <= 0L) return MIN_CACHE_BYTES
            return (free / 4).coerceIn(MIN_CACHE_BYTES, MAX_LEAD_BYTES)
        }

        /** Cache d'une adresse, dans son propre répertoire de session. */
        fun forUrl(context: Context, url: String, totalBytes: Long = 0L): VodBlockCache {
            val base = File(context.cacheDir, "vionix_vod_blocks")
            val dir = File(base, "vod_" + Integer.toHexString(url.hashCode()))
            if (!dir.exists()) dir.mkdirs()
            return VodBlockCache(dir, totalBytes, quota(context))
        }

        /** Supprime les sessions d'autres adresses restées sur le disque. */
        fun pruneOtherSessions(context: Context, keepUrl: String) {
            val base = File(context.cacheDir, "vionix_vod_blocks")
            val keep = "vod_" + Integer.toHexString(keepUrl.hashCode())
            runCatching {
                base.listFiles()?.forEach { file ->
                    if (file.isDirectory && file.name != keep) file.deleteRecursively()
                }
            }
        }
    }

    /** Répertoire de la session sur le disque. */
    val dir: File get() = root

    /** Index des blocs complets : bloc -> nombre d'octets écrits. */
    val completedBlocks = ConcurrentHashMap<Long, Long>()

    /** Dernière position de lecture connue du lecteur, en octets. */
    @Volatile
    var playPositionBytes: Long = 0L
        private set

    private var lastEvictAt: Long = 0L
    private val ioLock = Any()

    init {
        // Une session déjà présente sur le disque est relue, pour que la
        // promotion du préchargement ne perde pas ce qui est déjà écrit.
        runCatching {
            root.listFiles { file -> file.name.startsWith("block_") }?.forEach { file ->
                val index = file.name.removePrefix("block_").removeSuffix(".bin").toLongOrNull()
                    ?: return@forEach
                if (isBlockWritten(index, file.length())) completedBlocks[index] = file.length()
            }
        }
    }

    private fun blockFile(index: Long): File = File(root, "block_$index.bin")

    /** Vrai si le bloc a reçu tout ce qu'il doit recevoir. */
    private fun isBlockWritten(index: Long, length: Long): Boolean {
        val expected = expectedBlockBytes(index)
        return expected > 0L && length >= expected
    }

    /** Octets attendus dans un bloc (2 Mo, sauf le dernier). */
    private fun expectedBlockBytes(index: Long): Long {
        val start = index * BLOCK_SIZE
        if (totalBytes <= 0L) return BLOCK_SIZE
        return (totalBytes - start).coerceIn(0L, BLOCK_SIZE)
    }

    fun isBlockComplete(index: Long): Boolean = completedBlocks.containsKey(index)

    /** Bloc qui contient cette position d'octet. */
    fun blockIndex(position: Long): Long = (position.coerceAtLeast(0L)) / BLOCK_SIZE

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
                    RandomAccessFile(file, "rw").use { raf ->
                        raf.seek(at)
                        raf.write(data, off, inBlock)
                    }
                    val size = file.length()
                    if (size >= expectedBlockBytes(index) && totalBytes > 0L) {
                        completedBlocks[index] = size
                    }
                }
            }
            pos += inBlock
            off += inBlock
            left -= inBlock
        }
    }

    /**
     * Octets disponibles en continu sur le disque à partir de [fromBytePosition].
     * Une sonde de fin de fichier (MKV Cues, MP4 moov) n'écrit qu'un bloc
     * isolé : elle ne fait donc pas croire à une avance continue.
     */
    fun getAvailableBytesFrom(fromBytePosition: Long): Long {
        var pos = fromBytePosition.coerceAtLeast(0L)
        var total = 0L
        while (totalBytes <= 0L || pos < totalBytes) {
            val index = pos / BLOCK_SIZE
            val at = pos % BLOCK_SIZE
            val blocks = BLOCK_SIZE - at
            if (!isBlockComplete(index)) break
            val length = expectedBlockBytes(index)
            val usable = minOf(blocks, length - at).coerceAtLeast(0L)
            if (usable <= 0L) break
            total += usable
            pos += usable
        }
        return total
    }

    /** Position de lecture vue par le cache : sert à l'éviction et au débit. */
    fun setPlayPosition(position: Long) {
        if (position >= 0L) playPositionBytes = position
    }

    /** Avance réelle sur le disque devant la position de lecture. */
    fun cachedAheadBytes(): Long = getAvailableBytesFrom(playPositionBytes)

    /** Place occupée par la session, en octets. */
    fun sizeBytes(): Long = runCatching {
        root.listFiles { file -> file.name.startsWith("block_") }?.sumOf { it.length() } ?: 0L
    }.getOrDefault(0L)

    /**
     * Éviction glissante : garde [BACK_BUFFER_BLOCKS] blocs derrière la
     * lecture, supprime les plus anciens devant tant que le quota est dépassé.
     * Le disque n'est inspecté que tous les 16 Mo écrits.
     */
    fun evictOldBlocks(currentPlayByte: Long, maxBytes: Long = maxCacheBytes) {
        if (sizeBytes() <= maxBytes) return
        if (currentPlayByte - lastEvictAt < EVICTION_CHECK_INTERVAL_BYTES) return
        lastEvictAt = currentPlayByte
        val minKeepBlock = (currentPlayByte / BLOCK_SIZE - BACK_BUFFER_BLOCKS).coerceAtLeast(0L)
        runCatching {
            root.listFiles { file -> file.name.startsWith("block_") }
                ?.mapNotNull { file ->
                    val index = file.name.removePrefix("block_").removeSuffix(".bin").toLongOrNull()
                    if (index == null) null else index to file
                }
                ?.sortedBy { it.first }
                ?.forEach { (index, file) ->
                    if (sizeBytes() <= maxBytes) return@forEach
                    if (index >= minKeepBlock) return@forEach
                    if (file.delete()) completedBlocks.remove(index)
                }
        }
    }

    /** Vide la session sur le disque. */
    fun clear() {
        completedBlocks.clear()
        runCatching { root.listFiles()?.forEach { it.delete() } }
    }
}
