package h.Hchat.hooks.items.miniprogramvideoad

import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider

class SkipMiniProgramVideoAdsSettingsProvider : SimpleFeatureSettingsProvider(
    SkipMiniProgramVideoAdsFeature.ID,
    "跳过小程序视频广告",
    "拦截小程序激励广告页呼出并直接领奖，支持回退兼容模式",
    FeatureSettingsProvider.CATEGORY_PRACTICAL
)
