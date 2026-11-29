package h.Hchat.hooks.items.specialmessage

import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider

class SpecialMessageSettingsProvider : SimpleFeatureSettingsProvider(
    SpecialMessageFeature.ID,
    "安全消息",
    "发出的消息在对方长按时不显示复制、选择、转发等菜单项",
    FeatureSettingsProvider.CATEGORY_PRACTICAL
)
