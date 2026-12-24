package h.Hchat.hooks.items.linkparse

import okhttp3.HttpUrl

/** Keeps manual redirect following inside the selected platform while retaining only concrete work IDs. */
internal object WorkLinkRedirectPolicy {
    private val douyinId = Regex("^/(?:share/)?(?:video|note|slides)/([1-9][0-9]{15,19})/?$")
    private val xhsId = Regex("^/(?:explore|discovery/item)/([a-fA-F0-9]{24})/?$")
    private val tiktokWorkId = Regex("^/@[^/]+/(?:video|photo)/([1-9][0-9]{15,20})/?$")
    private val tiktokMobileId = Regex("^/(?:v|video)/([1-9][0-9]{15,20})(?:\\.html)?/?$")
    private val twitterStatusId = Regex("^/(?:[A-Za-z0-9_]{1,30}/)?status/([1-9][0-9]{1,22})(?:/(?:photo|video)/[1-9][0-9]*)?/?$")

    fun allows(url: HttpUrl, platform: WorkLinkMatcher.Platform): Boolean {
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return false
        if (url.scheme != "http" && url.scheme != "https") return false
        if (url.scheme == "https" && url.port != 443 || url.scheme == "http" && url.port != 80) return false
        val host = url.host.lowercase()
        return when (platform) {
            WorkLinkMatcher.Platform.DOUYIN -> host in DOUYIN_HOSTS
            WorkLinkMatcher.Platform.XIAOHONGSHU -> host in XHS_HOSTS
            WorkLinkMatcher.Platform.TIKTOK -> host in TIKTOK_HOSTS
            WorkLinkMatcher.Platform.TWITTER -> host in TWITTER_HOSTS
        }
    }

    fun workId(url: HttpUrl, platform: WorkLinkMatcher.Platform): String? {
        val fromPath = when (platform) {
            WorkLinkMatcher.Platform.DOUYIN -> douyinId.matchEntire(url.encodedPath)?.groupValues?.getOrNull(1)
            WorkLinkMatcher.Platform.XIAOHONGSHU -> xhsId.matchEntire(url.encodedPath)?.groupValues?.getOrNull(1)
            WorkLinkMatcher.Platform.TIKTOK -> tiktokWorkId.matchEntire(url.encodedPath)?.groupValues?.getOrNull(1)
                ?: tiktokMobileId.matchEntire(url.encodedPath)?.groupValues?.getOrNull(1)
            WorkLinkMatcher.Platform.TWITTER -> twitterStatusId.matchEntire(url.encodedPath)?.groupValues?.getOrNull(1)
        }
        val fromQuery = when (platform) {
            WorkLinkMatcher.Platform.DOUYIN -> listOf("modal_id", "aweme_id", "item_id")
                .firstNotNullOfOrNull(url::queryParameter)?.takeIf { it.matches(Regex("[1-9][0-9]{15,19}")) }
            WorkLinkMatcher.Platform.XIAOHONGSHU -> listOf("noteId", "note_id")
                .firstNotNullOfOrNull(url::queryParameter)?.takeIf { it.matches(Regex("[a-fA-F0-9]{24}")) }
            WorkLinkMatcher.Platform.TIKTOK -> listOf("item_id", "aweme_id", "video_id")
                .firstNotNullOfOrNull(url::queryParameter)?.takeIf { it.matches(Regex("[1-9][0-9]{15,20}")) }
            WorkLinkMatcher.Platform.TWITTER -> null
        }
        return fromPath ?: fromQuery
    }

    private val DOUYIN_HOSTS = setOf(
        "v.douyin.com", "www.douyin.com", "douyin.com", "m.douyin.com", "iesdouyin.com", "www.iesdouyin.com"
    )
    private val XHS_HOSTS = setOf(
        "xhslink.com", "www.xhslink.com", "xhslink.cn", "www.xhslink.cn", "xiaohongshu.com", "www.xiaohongshu.com"
    )
    private val TIKTOK_HOSTS = setOf(
        "vt.tiktok.com", "vm.tiktok.com", "www.tiktok.com", "tiktok.com", "m.tiktok.com"
    )
    private val TWITTER_HOSTS = setOf(
        "x.com", "www.x.com", "mobile.x.com",
        "twitter.com", "www.twitter.com", "mobile.twitter.com",
        "fxtwitter.com", "www.fxtwitter.com", "api.fxtwitter.com",
        "vxtwitter.com", "www.vxtwitter.com",
        "fixupx.com", "www.fixupx.com"
    )
}
