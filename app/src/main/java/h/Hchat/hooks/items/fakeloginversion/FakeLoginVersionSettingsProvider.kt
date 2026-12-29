package h.Hchat.hooks.items.fakeloginversion

import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider

class FakeLoginVersionSettingsProvider : SimpleFeatureSettingsProvider(
    FakeLoginVersionFeature.ID,
    "登录版本兼容",
    "登录认证请求使用较新客户端版本号",
    FeatureSettingsProvider.CATEGORY_PRACTICAL
)
