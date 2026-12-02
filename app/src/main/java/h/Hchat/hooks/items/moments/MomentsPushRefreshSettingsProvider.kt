package h.Hchat.hooks.items.moments

import h.Hchat.ui.SimpleFeatureSettingsProvider
import h.Hchat.ui.FeatureSettingsProvider

class MomentsPushRefreshSettingsProvider : SimpleFeatureSettingsProvider(
    MomentsPushRefreshFeature.ID,
    "朋友圈推送即拉取",
    "收到朋友圈同步推送时立刻拉取详情，熄屏后也能抓住秒删的动态",
    FeatureSettingsProvider.CATEGORY_PRACTICAL
)
