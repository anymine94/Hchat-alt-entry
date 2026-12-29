package h.Hchat.hooks.items.hideavatar

import android.content.SharedPreferences

object HideChatAvatarSettings {
    const val PREFS_NAME = "Hchat_hide_chat_avatar_config"

    // Legacy shared keys kept as fallback for existing installations.
    const val KEY_HIDE_SELF = "hide_chat_avatar_self"
    const val KEY_HIDE_OTHER = "hide_chat_avatar_other"

    const val KEY_HIDE_PRIVATE_SELF = "hide_chat_avatar_private_self"
    const val KEY_HIDE_PRIVATE_OTHER = "hide_chat_avatar_private_other"
    const val KEY_HIDE_GROUP_SELF = "hide_chat_avatar_group_self"
    const val KEY_HIDE_GROUP_OTHER = "hide_chat_avatar_group_other"

    const val DEFAULT_HIDE_SELF = false
    const val DEFAULT_HIDE_OTHER = false

    val ALL_KEYS = setOf(
        KEY_HIDE_SELF,
        KEY_HIDE_OTHER,
        KEY_HIDE_PRIVATE_SELF,
        KEY_HIDE_PRIVATE_OTHER,
        KEY_HIDE_GROUP_SELF,
        KEY_HIDE_GROUP_OTHER
    )

    fun isGroupTalker(talker: String?): Boolean {
        val value = talker?.trim().orEmpty()
        return value.endsWith("@chatroom") || value.endsWith("@im.chatroom")
    }

    fun hidePrivateSelf(prefs: SharedPreferences): Boolean =
        readWithLegacyFallback(prefs, KEY_HIDE_PRIVATE_SELF, KEY_HIDE_SELF, DEFAULT_HIDE_SELF)

    fun hidePrivateOther(prefs: SharedPreferences): Boolean =
        readWithLegacyFallback(prefs, KEY_HIDE_PRIVATE_OTHER, KEY_HIDE_OTHER, DEFAULT_HIDE_OTHER)

    fun hideGroupSelf(prefs: SharedPreferences): Boolean =
        readWithLegacyFallback(prefs, KEY_HIDE_GROUP_SELF, KEY_HIDE_SELF, DEFAULT_HIDE_SELF)

    fun hideGroupOther(prefs: SharedPreferences): Boolean =
        readWithLegacyFallback(prefs, KEY_HIDE_GROUP_OTHER, KEY_HIDE_OTHER, DEFAULT_HIDE_OTHER)

    fun shouldHideAvatar(prefs: SharedPreferences, isSelf: Boolean, isGroup: Boolean): Boolean {
        return when {
            isGroup && isSelf -> hideGroupSelf(prefs)
            isGroup -> hideGroupOther(prefs)
            isSelf -> hidePrivateSelf(prefs)
            else -> hidePrivateOther(prefs)
        }
    }

    fun shouldHideAvatar(prefs: SharedPreferences, isSelf: Boolean, talker: String?): Boolean {
        return shouldHideAvatar(prefs, isSelf, isGroupTalker(talker))
    }

    private fun readWithLegacyFallback(
        prefs: SharedPreferences,
        key: String,
        legacyKey: String,
        defaultValue: Boolean
    ): Boolean {
        if (prefs.contains(key)) {
            return prefs.getBoolean(key, defaultValue)
        }
        return prefs.getBoolean(legacyKey, defaultValue)
    }
}
