package com.vyshnav.linksaver

object Links {
    private val urlRegex = Regex("""https?://[^\s"'<>]+""")
    private val tweetRegex = Regex("""(?:twitter\.com|x\.com)/[^/?#]+/status(?:es)?/(\d+)""", RegexOption.IGNORE_CASE)

    /** Pulls the first link out of shared text like "Check this out https://x.com/..." */
    fun extract(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val all = urlRegex.findAll(text).map { it.value.trimEnd('.', ',', ')', '!') }.toList()
        return all.firstOrNull { isSupported(it) } ?: all.firstOrNull()
    }

    fun isSupported(url: String): Boolean {
        val u = url.lowercase()
        return listOf("instagram.com", "instagr.am", "twitter.com", "x.com", "fxtwitter.com", "vxtwitter.com", "fixupx.com", "reddit.com", "redd.it")
            .any { u.contains("://$it") || u.contains(".$it") }
    }

    /** Normalises mirror domains (fxtwitter etc.) back to x.com */
    fun normalize(url: String): String =
        url.replace(Regex("""://(?:www\.)?(?:fxtwitter|vxtwitter|fixupx|fixvx|mobile\.twitter|twitter)\.com""", RegexOption.IGNORE_CASE), "://x.com")

    fun tweetId(url: String): String? = tweetRegex.find(url)?.groupValues?.get(1)

    private val igRegex = Regex("""instagram\.com/(?:[^/?#]+/)?(?:p|reel|reels|tv)/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)

    fun igShortcode(url: String): String? = igRegex.find(url)?.groupValues?.get(1)

    private val redditRegex = Regex("""reddit\.com/(?:r/[^/?#]+/|user/[^/?#]+/)?comments/([a-z0-9]+)""", RegexOption.IGNORE_CASE)
    private val reddShortRegex = Regex("""://redd\.it/([a-z0-9]+)""", RegexOption.IGNORE_CASE)

    fun redditId(url: String): String? =
        redditRegex.find(url)?.groupValues?.get(1) ?: reddShortRegex.find(url)?.groupValues?.get(1)

    /** Reddit app share links (reddit.com/r/x/s/AbC123) must be followed to find the real post. */
    fun isRedditShare(url: String): Boolean =
        Regex("""reddit\.com/r/[^/?#]+/s/""", RegexOption.IGNORE_CASE).containsMatchIn(url) ||
            Regex("""://(?:www\.)?reddit\.app\.link/""", RegexOption.IGNORE_CASE).containsMatchIn(url)
}
