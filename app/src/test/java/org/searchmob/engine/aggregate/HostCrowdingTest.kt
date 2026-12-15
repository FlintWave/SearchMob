package org.searchmob.engine.aggregate

import org.junit.Assert.assertEquals
import org.junit.Test

class HostCrowdingTest {
    private fun hostOf(url: String): String? = java.net.URI(url).host?.removePrefix("www.")

    private fun crowd(
        urls: List<String>,
        window: Int = HostCrowding.DEFAULT_WINDOW,
    ) = HostCrowding.apply(urls, ::hostOf, window = window)

    @Test
    fun siteKeyGroupsSubdomainsUnderTheRegistrableDomain() {
        assertEquals("reddit.com", HostCrowding.siteKey("old.reddit.com"))
        assertEquals("reddit.com", HostCrowding.siteKey("reddit.com"))
        assertEquals("bbc.co.uk", HostCrowding.siteKey("news.bbc.co.uk"))
        assertEquals("192.168.1.10", HostCrowding.siteKey("192.168.1.10"))
    }

    @Test
    fun thirdResultFromOneSiteMovesBelowTheFirstPage() {
        val urls =
            listOf(
                "https://reddit.com/1",
                "https://old.reddit.com/2",
                "https://www.reddit.com/3",
                "https://a.org/",
                "https://b.org/",
            )
        // Window 4: reddit keeps two slots in it; its third result waits until after the window.
        assertEquals(
            listOf(
                "https://reddit.com/1",
                "https://old.reddit.com/2",
                "https://a.org/",
                "https://b.org/",
                "https://www.reddit.com/3",
            ),
            crowd(urls, window = 4),
        )
    }

    @Test
    fun deferredResultsResumeRightAfterTheWindowAheadOfLowerRankedOnes() {
        val urls = listOf("https://x.com/1", "https://x.com/2", "https://x.com/3", "https://a.org/", "https://b.org/")
        assertEquals(
            listOf("https://x.com/1", "https://x.com/2", "https://a.org/", "https://x.com/3", "https://b.org/"),
            crowd(urls, window = 3),
        )
    }

    @Test
    fun singleSiteListKeepsItsOrder() {
        val urls = (1..6).map { "https://docs.python.org/$it" }
        assertEquals(urls, crowd(urls))
    }

    @Test
    fun alreadyDiverseListIsReturnedUnchanged() {
        val urls = listOf("https://a.org/", "https://b.org/", "https://a.org/2", "https://c.org/", "https://b.org/2")
        assertEquals(urls, crowd(urls))
    }

    @Test
    fun itemsWithoutAHostAreNeverDeferred() {
        val items = listOf("x", "x", "x", "y")
        assertEquals(items, HostCrowding.apply(items, hostOf = { null }))
    }
}
