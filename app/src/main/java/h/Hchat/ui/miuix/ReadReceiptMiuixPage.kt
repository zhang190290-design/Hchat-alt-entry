package h.Hchat.ui.miuix

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.SmallTitle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import h.Hchat.hooks.items.readreceipt.ReadReceiptFeature
import h.Hchat.preferences.ConfigStore
import h.Hchat.ui.FeatureSettingsProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * 已读追踪设置页：开关 + 追踪服务器地址 + 连接测试。
 *
 * 服务器只需要三条路由：POST /register、GET /pixel、GET /count。
 * 测试连接打的是 /count 健康检查（wxId=wechat-health-check，id 为 64 个 0）。
 */
@Composable
internal fun ReadReceiptMiuixPage(
    context: Context,
    provider: FeatureSettingsProvider,
    onBack: () -> Unit
) {
    val sp = remember { ConfigStore(context).getFeaturePrefs(provider.featureId()) }
    val listState = rememberLazyListState()
    val scrollBehavior = MiuixScrollBehavior()
    val scope = rememberCoroutineScope()

    var endpoint by remember {
        mutableStateOf(sp.getString(ReadReceiptFeature.KEY_ENDPOINT, "").orEmpty())
    }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf("") }

    val client = remember {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    fun runTest() {
        val normalized = normalizeEndpointInput(endpoint)
        if (normalized == null) {
            testResult = "地址格式不对，只支持 http(s)://host[:port]"
            return
        }
        testing = true
        testResult = "正在连接…"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val url = "$normalized/count?wxId=wechat-health-check&id=" + "0".repeat(64)
                    client.newCall(Request.Builder().url(url).get().build()).execute().use { response ->
                        val body = response.body?.string()?.take(120).orEmpty()
                        "HTTP ${response.code}${if (body.isBlank()) "" else " · $body"}"
                    }
                }.getOrElse { error ->
                    "失败：${error.javaClass.simpleName} ${error.message.orEmpty().take(80)}"
                }
            }
            testing = false
            testResult = result
            if (result.startsWith("HTTP 2")) {
                sp.edit().putString(ReadReceiptFeature.KEY_ENDPOINT, normalized).apply()
                endpoint = normalized
                Toast.makeText(context, "连接正常，地址已保存", Toast.LENGTH_SHORT).show()
            }
        }
    }

    PageScaffold(
        title = provider.title(),
        largeTitle = provider.title(),
        scrollBehavior = scrollBehavior,
        bottomBar = { BottomActionBar("返回", onBack) }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = listState,
            contentPadding = PaddingValues(
                top = padding.calculateTopPadding() + 8.dp,
                bottom = padding.calculateBottomPadding() + 84.dp
            )
        ) {
            item { SmallTitle(text = "功能开关") }
            item {
                SettingsCard {
                    SwitchRow(
                        sp,
                        ReadReceiptFeature.KEY_ENABLE,
                        "已读追踪",
                        "开启后聊天里发「#已读 内容」发送像素式已读回执消息",
                        ReadReceiptFeature.DEFAULT_ENABLE
                    )
                }
            }
            item { SmallTitle(modifier = Modifier.padding(top = 10.dp), text = "追踪服务器") }
            item {
                SettingsCard {
                    InputRow(
                        "服务器地址",
                        "https://rr.example.com（不要带路径和参数）",
                        endpoint
                    ) { value ->
                        endpoint = value
                        sp.edit().putString(ReadReceiptFeature.KEY_ENDPOINT, value.trim()).apply()
                    }
                    InsetDivider()
                    ActionRow(
                        "测试连接",
                        when {
                            testing -> "正在检测 /count…"
                            testResult.isNotBlank() -> testResult
                            else -> "点此请求 /count 健康检查"
                        }
                    ) { if (!testing) runTest() }
                    InsetDivider()
                    ActionRow("清除地址", "删除已保存的服务器地址") {
                        endpoint = ""
                        testResult = ""
                        sp.edit().remove(ReadReceiptFeature.KEY_ENDPOINT).apply()
                    }
                }
            }
            item { SmallTitle(modifier = Modifier.padding(top = 10.dp), text = "发送") }
            item {
                SettingsCard {
                    Text(
                        text = "在聊天输入框发送「#已读 内容」即可发出追踪卡片；正文会作为卡片标题，对方点开是媒体卡片。" +
                            "发送前必须先向服务器 /register 登记，登记失败不会发卡片。",
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = androidx.compose.ui.unit.TextUnit(13f, androidx.compose.ui.unit.TextUnitType.Sp)
                    )
                }
            }
            item { SmallTitle(modifier = Modifier.padding(top = 10.dp), text = "服务器要求") }
            item {
                SettingsCard {
                    Text(
                        text = "只需三条路由：\n" +
                            "POST /register  {\"wxId\",\"content\",\"createTime\"}\n" +
                            "GET /pixel?wxId=&id=  返回 1x1 PNG，记录真实对端 IP\n" +
                            "GET /count?wxId=&id=  返回 {\"count\":N}\n" +
                            "计数按真实 TCP 对端 IP 去重；同一 NAT 多人算一人，换网/VPN 一人算多人。",
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = androidx.compose.ui.unit.TextUnit(13f, androidx.compose.ui.unit.TextUnitType.Sp)
                    )
                }
            }
        }
    }
}

/** 只接受 http(s)://host[:port]，去掉末尾斜杠。 */
private fun normalizeEndpointInput(value: String): String? {
    val trimmed = value.trim().trimEnd('/')
    if (trimmed.isBlank() || trimmed.any(Char::isWhitespace)) return null
    val scheme = trimmed.substringBefore("://", "").lowercase()
    if (scheme != "http" && scheme != "https") return null
    return runCatching {
        val uri = java.net.URI(trimmed)
        if (uri.host.isNullOrBlank()) null else trimmed
    }.getOrNull()
}
