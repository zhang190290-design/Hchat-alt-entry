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
                if (sent) {
                    // 记下这条消息的 msgSvrId：绑定消息行时按它匹配，不依赖 content 里还留着 pixel URL
                    val svrid = runCatching {
                        WeChatApis.messageStore()?.queryHistoryMsg(talker, 1)?.firstOrNull()?.msgSvrId ?: 0L
                    }.getOrDefault(0L)
                    saveRecord(context, id, endpoint, createTime, svrid)
                }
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

    /** 完整引用模板：真实视频号 finderFeed 参数取自可用样本，只替换标题与像素地址。 */
    private val trackingTemplate = """<msg>
  <appmsg appid="" sdkver="0">
    <title>__TITLE__</title>
    <action>view</action>
    <type>57</type>
    <refermsg>
      <type>49</type>
      <svrid>3081795456970157299</svrid>
      <fromusr>wxid_</fromusr>
      <chatusr>wxid_</chatusr>
      <displayname> </displayname>
      <msgsource>&lt;msgsource&gt;&lt;alnode&gt;&lt;fr&gt;2&lt;/fr&gt;&lt;/alnode&gt;&lt;sec_msg_node&gt;&lt;/sec_msg_node&gt;&lt;/msgsource&gt;</msgsource>
      <content>&lt;msg&gt;&lt;appmsg&#x20;appid=&quot;&quot;&#x20;sdkver=&quot;0&quot;&gt;&lt;title&gt;当前版本不支持展示该内容，请升级至最新版本。&lt;/title&gt;&lt;action&gt;view&lt;/action&gt;&lt;type&gt;51&lt;/type&gt;&lt;url&gt;https://support.weixin.qq.com/security/readtemplate?t=w_security_center_website/upgrade&lt;/url&gt;&lt;finderFeed&gt;&lt;objectId&gt;14667626555619936481&lt;/objectId&gt;&lt;objectNonceId&gt;8625307247096037618_0_12_2_1_1748600110424042_f7dd7f2e-3d3e-11f0-adb0-43719c7e1fc7&lt;/objectNonceId&gt;&lt;feedType&gt;4&lt;/feedType&gt;&lt;username&gt;v2_060000231003b20faec8cae38d1ac4d6c800e435b077830e54ceb941efb42210f69f736d359b@finder&lt;/username&gt;&lt;avatar&gt;&lt;![CDATA[https://wx.qlogo.cn/finderhead/ver_1/MiawsaiaO8qpgTJBRD70ROuXN6En8LoKZ266tvlLeRGRHbb7CvcqKrxH19a2mxiafeuCoakYZhsf1u3AYEB3BooKZ6lpCfRVnsfjMfMHC4ibR67iaV6rR4qZ5Irmal16AFpQ0/0]]&gt;&lt;/avatar&gt;&lt;desc&gt;(⃔&amp;#x20;*`꒳´&amp;#x20;*&amp;#x20; )⃕↝&lt;/desc&gt;&lt;mediaCount&gt;1&lt;/mediaCount&gt;&lt;authIconType&gt;1&lt;/authIconType&gt;&lt;authIconUrl&gt;&lt;![CDATA[https://dldir1v6.qq.com/weixin/checkresupdate/auth_icon_level3_2e2f94615c1e4651a25a7e0446f63135.png]]&gt;&lt;/authIconUrl&gt;&lt;mediaList&gt;&lt;media&gt;&lt;mediaType&gt;4&lt;/mediaType&gt;&lt;url&gt;&lt;![CDATA[http://wxapp.tc.qq.com/251/20302/stodownload?encfilekey=rjD5jyTuFrIpZ2ibE8T7YmwgiahniaXswqz0uUhqGrF2B7C1FqN4dW4RUFEqbMlm05rmPXfSmjgCf3G9ia8ia5kibCH5kxIczTrbCbgAqYUvKicB0IA1udGCuzXpw&amp;hy=SH&amp;idx=1&amp;m=&amp;uzid=7a15c&amp;token=cztXnd9GyrE6cgMDsjj0eZ1MdRB3Eib2ic7rNkGkF4Z9FR5nuld6Yiap9VEugIeCegbHKzjOSMHy5EPTzfChDe3YZJjiaR7aiaFbEzmJ7lsaIjCkSIMxuHkzHibDgX42h1Lq3VySAfoEl06sU0vskxMYumKLA4llQm1WU2hX00ItegJ0c&amp;basedata=CAESBnhXVDE1MRoGeFdUMTExGgZ4V1QxMTIaBnhXVDE1MxoGeFdUMTU2GgZ4V1QxNTEaBnhXVDE1NxoGeFdUMTU4IhgKCgoGeFdUMTEyEAEKCgoGeFdUMTU3EAEqBwiYHRAAGAI&amp;sign=60es22k_sbg7L-LeRKkcDVtXNMBrP54gaTyqCSSs7KRwQm_cI792BPZxaghvauP9954aUbkgAXldv-6hcaDvjA&amp;ctsc=12&amp;extg=10eb900&amp;svrbypass=AAuL%2FQsFAAABAAAAAAC%2B28t6CjV1pwlsLoU5aBAAAADnaHZTnGbFfAj9RgZXfw6Vfkx7FpiL%2B22LVp4HLkn05tij40%2FAsJD%2BPQrMho6FgQX6w1ETaBHqHtM%3D&amp;svrnonce=1748600110]]&gt;&lt;/url&gt;&lt;thumbUrl&gt;&lt;![CDATA[__PIXEL__]]&gt;&lt;/thumbUrl&gt;&lt;coverUrl&gt;&lt;![CDATA[__PIXEL__]]&gt;&lt;/coverUrl&gt;&lt;width&gt;1080.0&lt;/width&gt;&lt;height&gt;1920.0&lt;/height&gt;&lt;videoPlayDuration&gt;8&lt;/videoPlayDuration&gt;&lt;/media&gt;&lt;/mediaList&gt;&lt;sourceCommentScene&gt;1&lt;/sourceCommentScene&gt;&lt;finderShareExtInfo&gt;&lt;![CDATA[{&quot;hasInput&quot;:false,&quot;tabContextId&quot;:&quot;4-1748600105044&quot;,&quot;contextId&quot;:&quot;1-1-17-e669331b7d4243ecae426b3a64ec81b5&quot;,&quot;shareSrcScene&quot;:4}]]&gt;&lt;/finderShareExtInfo&gt;&lt;/finderFeed&gt;&lt;/appmsg&gt;&lt;/msg&gt;</content>
      <createtime>1748600455</createtime>
    </refermsg>
  </appmsg>
</msg>
"""

    private fun buildTrackingXml(text: String, pixelUrl: String): String =
        trackingTemplate
            .replace("__TITLE__", escape(text))
            .replace("__PIXEL__", pixelUrl)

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

    /** 记录 id → endpoint，供消息时间行显示「已读 N 人」时查询。最多保留 300 条。 */
    private fun saveRecord(context: FeatureContext, id: String, endpoint: String, createTime: Long, svrid: Long) {
        runCatching {
            val sp = context.configStore().getFeaturePrefs(ID)
            val raw = sp.getString(KEY_RECORDS, "").orEmpty()
            val map = if (raw.isBlank()) mutableMapOf<String, String>() else
                mutableMapOf<String, String>().apply {
                    val json = org.json.JSONObject(raw)
                    json.keys().forEach { key -> put(key, json.optString(key)) }
                }
            val ordered = LinkedHashMap(map)
            ordered[id] = "$endpoint|$svrid"
            while (ordered.size > 300) {
                val oldest = ordered.keys.firstOrNull() ?: break
                ordered.remove(oldest)
            }
            sp.edit().putString(KEY_RECORDS, org.json.JSONObject(ordered).toString()).apply()
            log("记录已保存 id=${id.take(12)}… svrid=$svrid 共${ordered.size}条")
        }.onFailure { logError("保存记录失败", it) }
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
        const val KEY_RECORDS = "read_receipt_records"
        const val DEFAULT_ENABLE = false
        const val COMMAND = "#已读"
        const val SERVER_COMMAND = "服务器"
        private const val MAX_CONTENT_BYTES = 16 * 1024
        private const val TAG = "[Hchat:ReadReceipt]"
    }
}
