package com.novatv.player.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TVmazeParseTest {
    @Test
    fun parse_extractsAndSortsByRating() {
        val json = """[
            {"id":1,"name":"LowShow","rating":{"average":5.0},"premiered":"2020-01-01",
             "image":{"medium":"http://img/1.jpg","original":"http://img/1o.jpg"},
             "summary":"<p>A show</p>"},
            {"id":2,"name":"TopShow","rating":{"average":9.0},"premiered":"2021-02-02",
             "image":null,"summary":null}
        ]"""
        val list = TVmazeClient.parse(json)
        assertEquals(2, list.size)
        assertEquals("TopShow", list[0].title)
        assertEquals(9.0, list[0].rating, 0.001)
        assertEquals("LowShow", list[1].title)
    }

    @Test
    fun parseEmpty_returnsEmpty() {
        assertTrue(TVmazeClient.parse("garbage").isEmpty())
    }
}
