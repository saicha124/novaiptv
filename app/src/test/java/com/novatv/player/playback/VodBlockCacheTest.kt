package com.novatv.player.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class VodBlockCacheTest {

    @Test
    fun exposesPartialBytesImmediatelyWhenTotalBytesUnknown() {
        val dir = Files.createTempDirectory("vod-block-test").toFile()
        try {
            val cache = VodBlockCache(dir, totalBytes = 0L, maxCacheBytes = 50L * 1024L * 1024L)
            val data = ByteArray(128 * 1024) { 0x42 }
            cache.writeBytes(0L, data, 0, data.size)

            // Crucial : même sans totalBytes ni bloc complet de 2 Mo, les 128 Ko
            // doivent être immédiatement lisibles pour qu'un film démarre vite.
            assertEquals(128L * 1024L, cache.getAvailableBytesFrom(0L))
            assertEquals(128L * 1024L, cache.sizeBytes())
            assertEquals(64L * 1024L, cache.getAvailableBytesFrom(64L * 1024L))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun stopsAtGapFromTailProbe() {
        val dir = Files.createTempDirectory("vod-gap-test").toFile()
        try {
            val cache = VodBlockCache(dir, totalBytes = 10L * 1024L * 1024L, maxCacheBytes = 50L * 1024L * 1024L)
            val chunk = ByteArray(64 * 1024) { 1 }
            // Écrit 64 Ko au début (bloc 0) et 64 Ko loin devant (bloc 3).
            cache.writeBytes(0L, chunk, 0, chunk.size)
            cache.writeBytes(3L * VodBlockCache.BLOCK_SIZE, chunk, 0, chunk.size)

            assertEquals(64L * 1024L, cache.getAvailableBytesFrom(0L))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun spansAcrossCompleteBlocks() {
        val dir = Files.createTempDirectory("vod-span-test").toFile()
        try {
            val total = 5L * 1024L * 1024L
            val cache = VodBlockCache(dir, totalBytes = total, maxCacheBytes = 50L * 1024L * 1024L)
            val block = ByteArray(VodBlockCache.BLOCK_SIZE.toInt()) { 7 }
            cache.writeBytes(0L, block, 0, block.size)
            val partial = ByteArray(300 * 1024) { 9 }
            cache.writeBytes(VodBlockCache.BLOCK_SIZE, partial, 0, partial.size)

            assertTrue(cache.isBlockComplete(0L))
            assertEquals(VodBlockCache.BLOCK_SIZE + partial.size, cache.getAvailableBytesFrom(0L))
        } finally {
            dir.deleteRecursively()
        }
    }
}
