package h.Hchat.hooks.items.antisecure

import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider

class AntiSecureMessageSettingsProvider : SimpleFeatureSettingsProvider(
    AntiSecureMessageFeature.ID,
    "反安全消息",
    "移除接收消息里的安全节点，长按恢复复制、选择、转发",
    FeatureSettingsProvider.CATEGORY_PRACTICAL
)
