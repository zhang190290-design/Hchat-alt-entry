package h.Hchat.hooks.items.readtrack

import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider

class ReadTrackSettingsProvider : SimpleFeatureSettingsProvider(
    ReadTrackFeature.ID,
    "已读追踪",
    "群聊输入 #已读 后发送的消息带打点图，对方查看后本机显示已读人数",
    FeatureSettingsProvider.CATEGORY_PRACTICAL
)
