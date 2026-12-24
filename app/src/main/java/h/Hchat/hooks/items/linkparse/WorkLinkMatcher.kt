package h.Hchat.hooks.items.linkparse

import java.net.URI
import java.util.Locale

/** Recognizes possible work links; short links still require a verified work redirect. */
internal object WorkLinkMatcher {
    enum class Platform { DOUYIN, XIAOHONGSHU, TIKTOK, TWITTER }
    data class Match(val platform: Platform, val url: String, val requiresRedirect: Boolean)

    private val urls = Regex("https?://[^\\s\\u0000-\\u001f<>\\\"'（）【】《》，。；：！？、]+", RegexOption.IGNORE_CASE)
    private val escapedScheme = Regex("(?i)(https?)\\\\://")
    private val trailingPunctuation = ".,;:!?，。；：！？、)]}）】》"
    private val douyinWork = Regex("^/(?:video|note)/[1-9][0-9]{15,19}/?$")
    private val douyinShare = Regex("^/share/(?:video|note)/[1-9][0-9]{15,19}/?$")
    private val shortCode = Regex("^/[A-Za-z0-9_-]{3,80}/?$")
    private val xhsShort = Regex("^/[A-Za-z0-9_-]{1,16}/[A-Za-z0-9_-]{3,80}/?$")
    private val xhsWork = Regex("^/(?:explore|discovery/item)/[a-fA-F0-9]{24}/?$")
    private val tiktokShortPath = Regex("^/t/[A-Za-z0-9_-]{3,80}/?$")
    private val tiktokWorkPath = Regex("^/@[^/]+/(?:video|photo)/[1-9][0-9]{15,20}/?$")
    private val tiktokMobilePath = Regex("^/(?:v|video)/[1-9][0-9]{15,20}(?:\\.html)?/?$")
    private val twitterStatusPath = Regex("^/(?:[A-Za-z0-9_]{1,30}/)?status/[1-9][0-9]{1,22}(?:/(?:photo|video)/[1-9][0-9]*)?/?$")

    fun find(text: String): Match? = urls.findAll(normalizeEscapedScheme(text)).firstNotNullOfOrNull { result ->
        val cleaned = result.value
            .replace("&amp;", "&")
            .trimEnd(*trailingPunctuation.toCharArray())
        parse(cleaned)
    }

    fun parse(raw: String): Match? {
        val normalized = normalizeEscapedScheme(raw).replace("&amp;", "&").substringBefore('#')
        val uri = runCatching { URI(normalized) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", true) && !uri.scheme.equals("http", true)) return null
        if (uri.userInfo != null || (uri.port != -1 && uri.port != 443 && uri.port != 80)) return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        val path = uri.rawPath ?: return null
        if (path.contains('%') || path.contains("..")) return null
        return when {
            host == "v.douyin.com" && shortCode.matches(path) -> Match(Platform.DOUYIN, normalized, true)
            host in setOf("www.douyin.com", "douyin.com") && douyinWork.matches(path) -> Match(Platform.DOUYIN, normalized, false)
            host in setOf("www.iesdouyin.com", "iesdouyin.com", "m.douyin.com") && douyinShare.matches(path) -> Match(Platform.DOUYIN, normalized, false)
            host in setOf("xhslink.com", "www.xhslink.com", "xhslink.cn", "www.xhslink.cn") && (xhsShort.matches(path) || shortCode.matches(path)) -> Match(Platform.XIAOHONGSHU, normalized, true)
            host in setOf("www.xiaohongshu.com", "xiaohongshu.com") && xhsWork.matches(path) -> Match(Platform.XIAOHONGSHU, normalized, false)
            host in setOf("vt.tiktok.com", "vm.tiktok.com") && shortCode.matches(path) -> Match(Platform.TIKTOK, normalized, true)
            host in setOf("www.tiktok.com", "tiktok.com") && tiktokShortPath.matches(path) -> Match(Platform.TIKTOK, normalized, true)
            host in setOf("www.tiktok.com", "tiktok.com", "m.tiktok.com") && (tiktokWorkPath.matches(path) || tiktokMobilePath.matches(path)) -> Match(Platform.TIKTOK, normalized, false)
            host in setOf(
                "x.com", "www.x.com", "mobile.x.com",
                "twitter.com", "www.twitter.com", "mobile.twitter.com",
                "fxtwitter.com", "www.fxtwitter.com",
                "vxtwitter.com", "www.vxtwitter.com",
                "fixupx.com", "www.fixupx.com"
            ) && twitterStatusPath.matches(path) -> Match(Platform.TWITTER, normalized, false)
            else -> null
        }
    }

    private fun normalizeEscapedScheme(value: String): String = escapedScheme.replace(value) { match ->
        "${match.groupValues[1]}://"
    }
}
