package com.calmcast.podcast.data.pocketcasts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class PocketCastsMatchingTest {

    @Test
    fun feedUrlsMatchAcrossSchemeHostCaseAndTrailingSlash() {
        assertEquals(
            PocketCastsSyncManager.normalizeUrl("https://www.Example.com/feed/"),
            PocketCastsSyncManager.normalizeUrl("http://example.com/feed")
        )
    }

    @Test
    fun queryIsKeptUnlessAskedToDrop() {
        val a = "https://cdn.example.com/ep1.mp3?token=abc"
        val b = "https://cdn.example.com/ep1.mp3?token=xyz"
        assertNotEquals(PocketCastsSyncManager.normalizeUrl(a), PocketCastsSyncManager.normalizeUrl(b))
        assertEquals(
            PocketCastsSyncManager.normalizeUrl(a, keepQuery = false),
            PocketCastsSyncManager.normalizeUrl(b, keepQuery = false)
        )
    }

    @Test
    fun titlesIgnoreCaseAndExtraSpaces() {
        assertEquals(
            PocketCastsSyncManager.normalizeTitle("  Episode 12:  The   Return "),
            PocketCastsSyncManager.normalizeTitle("episode 12: the return")
        )
    }

    @Test
    fun pathAndQueryKeepTheirCase() {
        assertNotEquals(
            PocketCastsSyncManager.normalizeUrl("https://cdn.example.com/EpisodeA.mp3"),
            PocketCastsSyncManager.normalizeUrl("https://cdn.example.com/episodea.mp3")
        )
        assertEquals(
            "cdn.example.com/Feed?Token=AbC",
            PocketCastsSyncManager.normalizeUrl("HTTPS://WWW.CDN.Example.com/Feed/?Token=AbC#top")
        )
    }
}
