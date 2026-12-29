package h.Hchat.hooks.items.protobuf

import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider

class ProtobufPacketSettingsProvider : SimpleFeatureSettingsProvider(
    ProtobufPacketFeature.ID,
    "Protobuf",
    "抓包、自定义发包和定时发包",
    FeatureSettingsProvider.CATEGORY_ENTERTAINMENT
)
