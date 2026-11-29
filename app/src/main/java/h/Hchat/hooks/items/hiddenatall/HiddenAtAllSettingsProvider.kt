package h.Hchat.hooks.items.hiddenatall

import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider

class HiddenAtAllSettingsProvider : SimpleFeatureSettingsProvider(
    HiddenAtAllFeature.ID,
    "隐蔽@全体",
    "群聊里发「#艾特」开启，下一条消息（文本/图片/表情）隐蔽@全体，只生效一条",
    FeatureSettingsProvider.CATEGORY_ENHANCE
)
