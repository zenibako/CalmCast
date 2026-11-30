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

    @Test
    fun ambiguousCandidatesNeedATitleToDecide() {
        val a = PocketCastsApi.RemoteEpisode("a", "https://x.com/dl?id=1&t=r", "Episode One")
        val b = PocketCastsApi.RemoteEpisode("b", "https://x.com/dl?id=2&t=r", "Episode Two")
        assertEquals(a, PocketCastsSyncManager.pickUnique(listOf(a), "anything"))
        assertEquals(b, PocketCastsSyncManager.pickUnique(listOf(a, b), "episode two"))
        assertEquals(null, PocketCastsSyncManager.pickUnique(listOf(a, b), "trailer"))
        assertEquals(null, PocketCastsSyncManager.pickUnique(null, "episode one"))
    }
}
