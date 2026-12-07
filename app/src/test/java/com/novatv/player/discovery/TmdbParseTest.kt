package com.novatv.player.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TmdbParseTest {
    @Test
    fun parse_extractsFields() {
        val json = """{"results":[
            {"id":550,"title":"Fight Club","original_title":"Fight Club",
             "overview":"desc","poster_path":"/p.jpg","backdrop_path":"/b.jpg",
             "vote_average":8.4,"release_date":"1999-10-15","popularity":60.0,
             "genre_ids":[18,53]}
        ]}"""
        val list = TmdbClient.parse(json, com.novatv.player.model.VodItem.KIND_MOVIE, "Films populaires")
        assertEquals(1, list.size)
        val m = list[0]
        assertEquals(550, m.id)
        assertEquals("Fight Club", m.title)
        assertEquals("https://image.tmdb.org/t/p/w500/p.jpg", m.posterUrl)
        assertEquals("https://image.tmdb.org/t/p/w1280/b.jpg", m.backdropUrl)
        assertEquals(8.4, m.rating, 0.001)
        assertEquals("1999", m.releaseDate.take(4))
    }

    @Test
    fun parseEmpty_returnsEmpty() {
        assertTrue(TmdbClient.parse("{}", "movie", "x").isEmpty())
    }
}
