package com.novatv.player.util

import org.junit.Assert.assertEquals
import org.junit.Test

class TsResyncFilterTest {

    @Test
    fun findsAlignedPacketsAfterGarbagePrefix() {
        val prefix = 37
        val buf = ByteArray(prefix + 188 * 4) { 0x11 }
        buf[prefix] = 0x47
        buf[prefix + 188] = 0x47
        buf[prefix + 188 * 2] = 0x47
        buf[prefix + 188 * 3] = 0x47
        assertEquals(prefix, TsResyncFilter.findSyncOffset(buf, 0, buf.size))
    }

    @Test
    fun ignoresSingleFalseSyncByte() {
        val real = 120
        val buf = ByteArray(real + 188 * 3) { 0x22 }
        buf[5] = 0x47 // faux octet isolé
        buf[real] = 0x47
        buf[real + 188] = 0x47
        buf[real + 188 * 2] = 0x47
        assertEquals(real, TsResyncFilter.findSyncOffset(buf, 0, buf.size))
    }

    @Test
    fun returnsMinusOneWhenNoSyncPattern() {
        val buf = ByteArray(1024) { 0x00 }
        assertEquals(-1, TsResyncFilter.findSyncOffset(buf, 0, buf.size))
    }
}
