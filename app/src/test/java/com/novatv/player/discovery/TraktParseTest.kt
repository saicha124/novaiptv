package com.novatv.player.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TraktParseTest {
    @Test
    fun parseMovies_extractsTitleYearRating() {
        val json = """[
            {"movie":{"title":"Inception","year":2010,"ids":{"tmdb":27205,"trakt":1}},
             "rating":8.5},
            {"movie":{"title":"","year":2020,"ids":{"trakt":2}},"rating":1.0}
        ]"""
        val list = TraktClient.parse(json, com.novatv.player.model.VodItem.KIND_MOVIE, "Films populaires")
        assertEquals(1, list.size)
        assertEquals("Inception", list[0].title)
        assertEquals("2010", list[0].releaseDate)
        assertEquals(8.5, list[0].rating, 0.001)
        assertEquals(27205, list[0].id)
    }

    @Test
    fun parseEmpty_returnsEmpty() {
        assertTrue(TraktClient.parse("not json", "movie", "x").isEmpty())
        assertTrue(TraktClient.parse("[]", "movie", "x").isEmpty())
    }
}
