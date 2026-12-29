package h.Hchat.hooks.items.hideavatar

import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider

class HideChatAvatarSettingsProvider : SimpleFeatureSettingsProvider(
    HideChatAvatarFeature.ID,
    "隐藏头像",
    "按私聊和群聊分别隐藏自己或对方的头像",
    FeatureSettingsProvider.CATEGORY_PRACTICAL
)
