package org.searchmob.engine.aggregate

/**
 * Host crowding: keep one site from filling the first page of results.
 *
 * Engines often return several pages from the same site for a query (three Reddit threads, four
 * pages of one documentation site), and RRF happily keeps them all near the top when each is a decent
 * match, pushing other sites off the first screen. General-purpose engines have long capped how many
 * results one site may take on the first page (traditionally two) and relaxed that cap further down.
 *
 * This is that cap, applied to the merged list: within the first [window] positions a site keeps at
 * most [maxPerSite] results; any extra results from that site are deferred to just after the window,
 * in their original order, so nothing is dropped and lower pages are left untouched. Sites are grouped
 * by registrable domain ([siteKey]), so `old.reddit.com` and `www.reddit.com` count as one site.
 *
 * Deterministic and order-preserving apart from the deferrals. When there are too few distinct sites
 * to fill the window, the deferred results simply follow the others, so a single-site result list
 * (e.g. a `site:` search) keeps its order.
 */
object HostCrowding {
    const val DEFAULT_MAX_PER_SITE = 2
    const val DEFAULT_WINDOW = 10

    // Second-level public-suffix heads, as in Relevance.registrableLabel: "example.co.uk" groups as
    // "example.co.uk", not "co.uk". A short list; a full Public Suffix List is overkill here.
    private val COMPOUND_TLD_HEADS = setOf("co", "com", "org", "net", "ac", "gov", "edu")

    /** The registrable domain of [host]: "old.reddit.com" -> "reddit.com", "a.b.co.uk" -> "b.co.uk". */
    fun siteKey(host: String): String {
        val parts =
            host
                .lowercase()
                .trim()
                .trimEnd('.')
                .split(".")
                .filter { it.isNotEmpty() }
        if (parts.size <= 2) return parts.joinToString(".")
        // An IPv4 literal has no registrable domain; group it as the whole address.
        if (parts.all { p -> p.all { it.isDigit() } }) return parts.joinToString(".")
        val keep = if (parts[parts.size - 2] in COMPOUND_TLD_HEADS) 3 else 2
        return parts.takeLast(keep).joinToString(".")
    }

    /**
     * Reorder [items] so no site has more than [maxPerSite] results in the first [window] positions.
     * Items whose [hostOf] is null are never deferred.
     */
    fun <T> apply(
        items: List<T>,
        hostOf: (T) -> String?,
        maxPerSite: Int = DEFAULT_MAX_PER_SITE,
        window: Int = DEFAULT_WINDOW,
    ): List<T> {
        if (items.size <= maxPerSite || maxPerSite <= 0 || window <= 0) return items
        val head = ArrayList<T>(window)
        val deferred = ArrayList<T>()
        val counts = HashMap<String, Int>()
        var index = 0
        while (index < items.size && head.size < window) {
            val item = items[index++]
            val key = hostOf(item)?.takeIf { it.isNotBlank() }?.let(::siteKey)
            if (key == null) {
                head.add(item)
                continue
            }
            val seen = counts[key] ?: 0
            if (seen < maxPerSite) {
                counts[key] = seen + 1
                head.add(item)
            } else {
                deferred.add(item)
            }
        }
        if (deferred.isEmpty()) return items
        return head + deferred + items.subList(index, items.size)
    }
}
