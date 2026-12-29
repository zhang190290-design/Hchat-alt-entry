package h.Hchat.ui.miuix

import android.content.Context
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.dp
import h.Hchat.hooks.items.encryptdecrypt.EncryptDecryptSettings
import h.Hchat.preferences.HchatStorage
import h.Hchat.ui.FeatureSettingsProvider
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.SmallTitle

@Composable
internal fun EncryptDecryptMiuixPage(
    context: Context,
    provider: FeatureSettingsProvider,
    onBack: () -> Unit
) {
    val sp = remember { HchatStorage.preferences(context, EncryptDecryptSettings.PREFS_NAME) }
    var fakeFileSizeKb by remember {
        androidx.compose.runtime.mutableStateOf(
            sp.getInt(EncryptDecryptSettings.KEY_FAKE_FILE_SIZE_KB, EncryptDecryptSettings.DEFAULT_FAKE_FILE_SIZE_KB).toString()
        )
    }
    val listState = rememberLazyListState()
    val scrollBehavior = MiuixScrollBehavior()

    PageScaffold(
        title = provider.title(),
        largeTitle = provider.title(),
        scrollBehavior = scrollBehavior,
        bottomBar = { BottomActionBar("返回", onBack) }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().nestedScroll(scrollBehavior.nestedScrollConnection),
            state = listState,
            contentPadding = PaddingValues(
                top = padding.calculateTopPadding() + 8.dp,
                bottom = padding.calculateBottomPadding() + 84.dp
            )
        ) {
            item { SmallTitle(text = "加密指令") }
            item {
                SettingsCard {
                    SwitchRow(
                        sp,
                        EncryptDecryptSettings.KEY_ENABLE,
                        "启用加解密",
                        "总开关；关闭后不处理任何消息",
                        EncryptDecryptSettings.DEFAULT_ENABLE
                    )
                }
            }
            item {
                SettingsCard {
                    SwitchRow(
                        sp,
                        EncryptDecryptSettings.KEY_COMMAND,
                        "启用指令",
                        "发送 #加密 后，下一条文本、语音或图片按加密发送；发送 #取消加密 可取消",
                        EncryptDecryptSettings.DEFAULT_COMMAND
                    )
                }
            }
            item { SmallTitle(text = "文件显示大小") }
            item {
                SettingsCard {
                    NumberInputRow(
                        "文件显示大小（KB）",
                        "只修改聊天中文件卡片显示的大小，不修改实际文件字节；0 表示关闭",
                        fakeFileSizeKb
                    ) { value ->
                        fakeFileSizeKb = value
                        value.toIntOrNull()?.let { parsed ->
                            sp.edit().putInt(EncryptDecryptSettings.KEY_FAKE_FILE_SIZE_KB, parsed.coerceIn(0, 10 * 1024 * 1024)).apply()
                        }
                    }
                }
            }
        }
    }
}
