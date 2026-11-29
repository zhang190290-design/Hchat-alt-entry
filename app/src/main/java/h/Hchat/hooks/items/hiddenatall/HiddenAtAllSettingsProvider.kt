package h.Hchat.hooks.items.hiddenatall

import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider

class HiddenAtAllSettingsProvider : SimpleFeatureSettingsProvider(
    HiddenAtAllFeature.ID,
    "隐蔽@全体",
    "群聊里发「#@全体 消息内容」，对方收到@提醒但正文不显示@",
    FeatureSettingsProvider.CATEGORY_ENHANCE
)
