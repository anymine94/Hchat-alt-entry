package h.Hchat.hooks.items.removesharesource

import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider

class RemoveShareSourceSettingsProvider : SimpleFeatureSettingsProvider(
    RemoveShareSourceFeature.ID,
    "移除分享来源标识",
    "分享小红书、QQ等第三方卡片到微信时去除底部来源标识",
    FeatureSettingsProvider.CATEGORY_PRACTICAL
)
