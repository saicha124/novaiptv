package com.novatv.player.discovery

import com.google.gson.reflect.TypeToken
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiscoveryCacheTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun writeThenRead_returnsData() {
        val cache = DiscoveryCache(tmp.newFolder())
        val type = object : TypeToken<Map<String, Int>>() {}.type
        val data = mapOf("a" to 1, "b" to 2)
        cache.write("key", data)
        val read = cache.read<Map<String, Int>>("key", 60_000L, type)
        assertEquals(data, read)
    }

    @Test
    fun readExpired_returnsNull_butStaleReturnsData() {
        val folder = tmp.newFolder()
        val cache = DiscoveryCache(folder)
        val type = object : TypeToken<Map<String, Int>>() {}.type
        val data = mapOf("a" to 1)
        cache.write("key", data)
        val file = java.io.File(folder, "key.json")
        val json = file.readText().replace(Regex("\"savedAt\":\\d+"), "\"savedAt\":0")
        file.writeText(json)
        val read = cache.read<Map<String, Int>>("key", 60_000L, type)
        assertNull(read)
        val stale = cache.readStale<Map<String, Int>>("key", type)
        assertEquals(data, stale)
    }
}
