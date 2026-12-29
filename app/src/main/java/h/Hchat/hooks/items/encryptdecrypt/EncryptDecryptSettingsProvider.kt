package h.Hchat.hooks.items.encryptdecrypt

import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider

class EncryptDecryptSettingsProvider : SimpleFeatureSettingsProvider(
    EncryptDecryptFeature.ID,
    "加解密",
    "发送 #加密 后，下一条文本或语音按加密发送",
    FeatureSettingsProvider.CATEGORY_PRACTICAL
)
