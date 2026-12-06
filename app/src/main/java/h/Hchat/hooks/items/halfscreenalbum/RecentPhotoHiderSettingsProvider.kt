package h.Hchat.hooks.items.halfscreenalbum

import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider

class RecentPhotoHiderSettingsProvider : SimpleFeatureSettingsProvider(
    RecentPhotoHiderFeature.ID,
    "隐藏最近照片",
    "「+」面板里不再显示最近拍的照片快捷项，相册入口保留",
    FeatureSettingsProvider.CATEGORY_PRACTICAL
)
