package h.Hchat.hooks.items.fakeloginversion

import android.content.Context
import h.Hchat.hooks.api.runtime.WeChatVersionApi

object FakeLoginVersionSettings {
    const val PREFS_NAME = "Hchat_fake_login_version_config"
    const val KEY_ENABLE = "fake_login_version_enable"
    const val DEFAULT_ENABLE = false

    private const val AUTO_ENABLE_BELOW_MAJOR = 8
    private const val AUTO_ENABLE_BELOW_MINOR = 0
    private const val AUTO_ENABLE_BELOW_PATCH = 70
    private const val TARGET_VERSION_MAJOR = 8
    private const val TARGET_VERSION_MINOR = 0
    private const val TARGET_VERSION_PATCH = 81

    @JvmStatic
    fun defaultEnable(context: Context?): Boolean {
        return defaultEnableForVersion(readHostVersionName(context))
    }

    @JvmStatic
    fun defaultEnableForVersion(versionName: String?): Boolean {
        val parts = parseVersionTriple(versionName) ?: return DEFAULT_ENABLE
        return compareVersionTriple(
            parts[0], parts[1], parts[2],
            AUTO_ENABLE_BELOW_MAJOR, AUTO_ENABLE_BELOW_MINOR, AUTO_ENABLE_BELOW_PATCH
        ) < 0
    }

    @JvmStatic
    fun isHostAlreadyUpToDate(
        context: Context?,
        loader: ClassLoader?,
        targetClientVersion: Int
    ): Boolean {
        if (context != null) {
            val info = runCatching { WeChatVersionApi.build(context, loader) }.getOrNull()
            val clientVer = parseClientVersionInt(info?.clientVersion)
            if (clientVer > 0) return clientVer >= targetClientVersion
            val versionName = info?.versionName?.takeIf { it.isNotBlank() } ?: readHostVersionName(context)
            return isAtLeastVersion(
                versionName,
                TARGET_VERSION_MAJOR,
                TARGET_VERSION_MINOR,
                TARGET_VERSION_PATCH
            )
        }
        return false
    }

    @JvmStatic
    fun isAtLeastVersion(versionName: String?, major: Int, minor: Int, patch: Int): Boolean {
        val parts = parseVersionTriple(versionName) ?: return false
        return compareVersionTriple(parts[0], parts[1], parts[2], major, minor, patch) >= 0
    }

    @JvmStatic
    fun parseClientVersionInt(raw: String?): Int {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return 0
        return runCatching {
            if (text.startsWith("0x", ignoreCase = true)) {
                java.lang.Long.parseLong(text.substring(2), 16).toInt()
            } else {
                java.lang.Long.parseLong(text, 10).toInt()
            }
        }.getOrDefault(0)
    }

    private fun readHostVersionName(context: Context?): String {
        if (context == null) return ""
        return runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0)?.versionName.orEmpty()
        }.getOrDefault("")
    }

    private fun parseVersionTriple(versionName: String?): IntArray? {
        val text = versionName?.trim().orEmpty()
        if (text.isEmpty()) return null
        val tokens = text.split('.')
        if (tokens.size < 3) return null
        val out = IntArray(3)
        for (i in 0 until 3) {
            val digits = tokens[i].takeWhile { it.isDigit() }
            if (digits.isEmpty()) return null
            out[i] = digits.toIntOrNull() ?: return null
        }
        return out
    }

    private fun compareVersionTriple(
        aMajor: Int,
        aMinor: Int,
        aPatch: Int,
        bMajor: Int,
        bMinor: Int,
        bPatch: Int
    ): Int {
        if (aMajor != bMajor) return aMajor.compareTo(bMajor)
        if (aMinor != bMinor) return aMinor.compareTo(bMinor)
        return aPatch.compareTo(bPatch)
    }
}
