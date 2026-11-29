package h.Hchat.hooks.items.halfscreenalbum

import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider

class HalfScreenAlbumSettingsProvider : SimpleFeatureSettingsProvider(
    HalfScreenAlbumFeature.ID,
    "半屏相册选择器",
    "从聊天「+」进相册时改为底部 70% 半屏卡片，上方可看到聊天",
    FeatureSettingsProvider.CATEGORY_PRACTICAL
)
