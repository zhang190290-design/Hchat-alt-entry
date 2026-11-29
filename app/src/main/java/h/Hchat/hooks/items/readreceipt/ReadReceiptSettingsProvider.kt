package h.Hchat.hooks.items.readreceipt

import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider

class AntiReadReceiptTrackerSettingsProvider : SimpleFeatureSettingsProvider(
    AntiReadReceiptTrackerFeature.ID,
    "反已读追踪",
    "拦掉视频号缩略图里的 /pixel 追踪地址，别人记不到你的读取",
    FeatureSettingsProvider.CATEGORY_PRACTICAL
)

class ReadReceiptSettingsProvider : SimpleFeatureSettingsProvider(
    ReadReceiptFeature.ID,
    "已读追踪",
    "聊天里发「#已读服务器 https://…」配置追踪服务器，再发「#已读 内容」发出像素式已读回执消息",
    FeatureSettingsProvider.CATEGORY_PRACTICAL
)

