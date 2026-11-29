package h.Hchat.hooks.items.readreceipt

import android.os.Handler
import android.os.Looper
import android.widget.Toast
import h.Hchat.event.Events
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.items.script.ScriptSendButtonHook
import h.Hchat.preferences.ConfigStore
import h.Hchat.utils.HLog
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * 已读追踪（像素式已读回执）。
 *
 * 微信没有 1:1 已读，这个功能自己造一个可测信号：先向自建服务器登记 {wxId, 正文, 时间}，
 * 再发一条引用卡片消息，卡片里视频号缩略图指向 /pixel?id=…。对方客户端加载缩略图时，
 * 服务器记下真实对端 IP，按 IP 去重计数。
 *
 * 入口：聊天里发 `#已读 内容`。需要先在「已读追踪」设置里填写服务器地址。
 * 服务器协议见 docs/WECHAT_APIS.md（POST /register、GET /pixel、GET /count）。
 */
class ReadReceiptFeature : BaseFeature() {

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun featureId(): String = ID

    override fun name(): String = "已读追踪"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(ReadReceiptSettingsProvider())
    }

    override fun onFeatureInstall(context: FeatureContext) {
        trackSubscription(
            ScriptSendButtonHook.registerHandler(ID) { text -> handleCommand(context, text) }
        )
        DexInstallScheduler.schedule(
            "shared:send_button", "聊天发送按钮", stage = DexInstallScheduler.Stage.WARMUP
        ) { ScriptSendButtonHook.install(context) }
        subscribe(Events.DexReady::class.java) {
            DexInstallScheduler.schedule(
                "shared:send_button", "聊天发送按钮", stage = DexInstallScheduler.Stage.WARMUP
            ) { ScriptSendButtonHook.install(context) }
        }
    }

    private fun handleCommand(context: FeatureContext, rawText: String): Boolean {
        if (!featureBoolean(KEY_ENABLE, DEFAULT_ENABLE)) return false
        val text = rawText.trim()
        if (!text.startsWith(COMMAND)) return false
        val args = text.removePrefix(COMMAND).trim()

        // #已读服务器 https://rr.example.com —— 配置追踪服务器（与设置页读同一个键）
        if (args.startsWith(SERVER_COMMAND)) {
            val value = args.removePrefix(SERVER_COMMAND).trim()
            if (value.isEmpty()) {
                toast(context, "用法：$COMMAND$SERVER_COMMAND https://你的服务器地址")
                return true
            }
            val normalized = normalizeEndpoint(value)
            if (normalized == null) {
                toast(context, "地址格式不对，只支持 http(s)://host[:port]")
                return true
            }
            val sp = runCatching { context.configStore().getFeaturePrefs(ID) }.getOrNull()
            sp?.edit()?.putString(KEY_ENDPOINT, normalized)?.apply()
            toast(context, "追踪服务器已保存：$normalized")
            log("服务器已配置 $normalized")
            return true
        }

        val body = args
        if (body.isEmpty()) {
            toast(context, "用法：$COMMAND 消息内容；先发 $COMMAND$SERVER_COMMAND 地址 配置服务器")
            return true
        }
        val endpoint = readEndpoint(context)
        if (endpoint.isNullOrBlank()) {
            toast(context, "请先发 $COMMAND$SERVER_COMMAND https://你的服务器 配置追踪服务器")
            return true
        }
        val talker = currentTalker()
        if (talker.isBlank()) {
            toast(context, "未取到当前会话")
            return true
        }
        if (body.toByteArray(Charsets.UTF_8).size > MAX_CONTENT_BYTES) {
            toast(context, "内容过长（上限 ${MAX_CONTENT_BYTES / 1024} KB）")
            return true
        }
        val selfWxId = selfWxId()
        val createTime = System.currentTimeMillis()
        val id = computeId(selfWxId, body, createTime)
        val pixelUrl = "$endpoint/pixel?wxId=$selfWxId&amp;id=$id"
        log("准备追踪 talker=$talker id=${id.take(12)}… endpoint=$endpoint")
        toast(context, "正在登记…")
        Thread({
            val registered = register(endpoint, selfWxId, body, createTime)
            mainHandler.post {
                if (!registered) {
                    toast(context, "服务器登记失败，未发送")
                    logError("登记失败 endpoint=$endpoint", null)
                    return@post
                }
                val xml = buildTrackingXml(body, pixelUrl)
                val sent = runCatching { WeChatApis.messages()?.sendXml(talker, xml) == true }
                    .getOrDefault(false)
                toast(context, if (sent) "已发送已读回执消息" else "发送失败")
                log("发送结果 sent=$sent talker=$talker")
            }
        }, "HchatReadReceipt").start()
        return true
    }

    // ================= 服务器交互 =================

    private fun register(endpoint: String, wxId: String, content: String, createTime: Long): Boolean {
        return runCatching {
            val json = JSONObject()
                .put("wxId", wxId)
                .put("content", content)
                .put("createTime", createTime)
                .toString()
            val request = Request.Builder()
                .url("$endpoint/register")
                .post(json.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            client.newCall(request).execute().use { it.isSuccessful }
        }.getOrElse {
            logError("register 请求异常", it)
            false
        }
    }

    // ================= 追踪卡片 =================

    private fun buildTrackingXml(text: String, pixelUrl: String): String {
        val escaped = escape(text)
        val feed = """
            <msg><appmsg appid="" sdkver="0">
            <title>当前版本不支持展示该内容，请升级至最新版本。</title>
            <action>view</action><type>51</type>
            <url><![CDATA[https://support.weixin.qq.com/security/readtemplate]]></url>
            <finderFeed>
            <objectId>0</objectId><objectNonceId>0</objectNonceId>
            <feedType>4</feedType><username>v2_0@finder</username>
            <avatar><![CDATA[]]></avatar><desc><![CDATA[]]></desc>
            <mediaCount>1</mediaCount>
            <mediaList><media><mediaType>4</mediaType>
            <url><![CDATA[]]></url>
            <thumbUrl><![CDATA[$pixelUrl]]></thumbUrl>
            <coverUrl><![CDATA[$pixelUrl]]></coverUrl>
            <width>1080.0</width><height>1920.0</height>
            <videoPlayDuration>8</videoPlayDuration>
            </media></mediaList>
            </finderFeed></appmsg></msg>
        """.trimIndent()
        return """
            <msg><appmsg appid="" sdkver="0">
            <title>$escaped</title><action>view</action><type>57</type>
            <refermsg>
            <type>49</type><svrid>0</svrid>
            <fromusr></fromusr><chatusr></chatusr>
            <displayname> </displayname>
            <msgsource>&lt;msgsource&gt;&lt;alnode&gt;&lt;fr&gt;2&lt;/fr&gt;&lt;/alnode&gt;&lt;/msgsource&gt;</msgsource>
            <content>${escape(feed)}</content>
            <createtime>${System.currentTimeMillis() / 1000}</createtime>
            </refermsg></appmsg></msg>
        """.trimIndent()
    }

    private fun escape(value: String): String = value
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")

    private fun computeId(wxId: String, content: String, createTime: Long): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(wxId.toByteArray(Charsets.UTF_8)); digest.update(0)
        digest.update(content.toByteArray(Charsets.UTF_8)); digest.update(0)
        digest.update(createTime.toString().toByteArray(Charsets.UTF_8))
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    // ================= 配置 =================

    private fun readEndpoint(context: FeatureContext): String? {
        val raw = runCatching {
            context.configStore().getFeaturePrefs(ID).getString(KEY_ENDPOINT, "").orEmpty()
        }.getOrDefault("")
        return normalizeEndpoint(raw)
    }

    private fun normalizeEndpoint(value: String): String? {
        val trimmed = value.trim().trimEnd('/')
        if (trimmed.isBlank() || trimmed.any(Char::isWhitespace)) return null
        val scheme = trimmed.substringBefore("://").lowercase()
        if (scheme != "http" && scheme != "https") return null
        return runCatching { java.net.URI(trimmed).let { if (it.host.isNullOrBlank()) null else trimmed } }
            .getOrNull()
    }

    private fun selfWxId(): String =
        runCatching { WeChatApis.account()?.selfWxId().orEmpty() }.getOrDefault("")

    private fun currentTalker(): String =
        runCatching { WeChatApis.chatPage()?.currentTalker().orEmpty().trim() }.getOrDefault("")

    private fun toast(context: FeatureContext, message: String) {
        runCatching {
            val host = context.hostContext()
            mainHandler.post { Toast.makeText(host, message, Toast.LENGTH_SHORT).show() }
        }
    }

    private fun log(message: String) {
        HLog.e("$TAG $message")
    }

    companion object {
        const val ID = "read_receipt"
        const val KEY_ENABLE = "read_receipt_enable"
        const val KEY_ENDPOINT = "read_receipt_endpoint"
        const val DEFAULT_ENABLE = false
        const val COMMAND = "#已读"
        const val SERVER_COMMAND = "服务器"
        private const val MAX_CONTENT_BYTES = 16 * 1024
        private const val TAG = "[Hchat:ReadReceipt]"
    }
}
