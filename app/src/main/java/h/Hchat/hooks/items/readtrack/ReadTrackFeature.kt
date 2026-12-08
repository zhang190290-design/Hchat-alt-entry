package h.Hchat.hooks.items.readtrack

import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import h.Hchat.event.Events
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.items.hchatextra.HchatExtraFeature
import h.Hchat.hooks.items.script.ScriptSendButtonHook
import h.Hchat.preferences.HchatStorage
import h.Hchat.utils.HLog
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.regex.Pattern

/**
 * 已读追踪（对标 WeKit ReadReceipts + wekit-read-receipts-server）。
 *
 * 原理：把普通文本消息替换成 type=57 的引用消息，引用内容的缩略图指向
 * 自建服务的 /pixel 打点地址；对方查看时微信会去下载缩略图，服务端记录 IP，
 * 本地再轮询 /count 把已读人数画在气泡旁。
 *
 * 指令：`#已读` 开启下一条消息的追踪，只生效一条。
 */
class ReadTrackFeature : BaseFeature() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val netExecutor = Executors.newFixedThreadPool(3)
    private val counts = ConcurrentHashMap<String, Int>()
    private val trackedIds = ConcurrentHashMap<String, Boolean>()

    @Volatile private var pendingTrack = false
    @Volatile private var pendingExpireAt = 0L
    @Volatile private var pollScheduled = false

    private var bindSubscription: AutoCloseable? = null
    private var sendSubscription: ScriptSendButtonHook.Subscription? = null
    private var pollRunnable: Runnable? = null

    override fun featureId(): String = ID

    override fun name(): String = "已读追踪"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(ReadTrackSettingsProvider())
    }

    override fun onFeatureInstall(context: FeatureContext) {
        scheduleInstall(context)
        subscribe(Events.DexReady::class.java) { scheduleInstall(context) }
    }

    override fun onFeatureDestroy(context: FeatureContext) {
        runCatching { bindSubscription?.close() }
        runCatching { sendSubscription?.unsubscribe() }
        bindSubscription = null
        sendSubscription = null
        pollRunnable?.let { mainHandler.removeCallbacks(it) }
        pollRunnable = null
    }

    private fun scheduleInstall(context: FeatureContext) {
        DexInstallScheduler.schedule(ID, name()) { installHooks(context) }
    }

    private fun installHooks(context: FeatureContext): Boolean {
        if (sendSubscription != null) return true
        return runCatching {
            sendSubscription = ScriptSendButtonHook.registerHandler(
                ID,
                ScriptSendButtonHook.Handler { text -> handleSend(context, text) }
            )
            DexInstallScheduler.schedule("shared:send_button", "聊天发送按钮") {
                ScriptSendButtonHook.install(context)
            }
            bindSubscription = HchatExtraFeature.addMessageBindListener(::onMessageBound)
            ensurePolling()
            log("已读追踪装载完成")
            true
        }.getOrElse {
            logError("装载失败", it)
            false
        }
    }

    // ================= 发送侧 =================

    private fun handleSend(context: FeatureContext, rawText: String): Boolean {
        if (!featureBoolean(KEY_ENABLE, DEFAULT_ENABLE)) return false
        val text = rawText.trim()
        if (text == COMMAND) {
            val talker = currentTalker()
            if (!talker.endsWith("@chatroom") && !talker.startsWith("wxid_")) {
                toast(context, "当前会话不支持")
                return true
            }
            pendingTrack = true
            pendingExpireAt = System.currentTimeMillis() + PENDING_TTL_MS
            toast(context, "下一条消息将带已读追踪，仅生效一条")
            log("指令已接管 talker=$talker")
            return true
        }
        if (!pendingTrack) return false
        if (System.currentTimeMillis() > pendingExpireAt) {
            pendingTrack = false
            return false
        }
        pendingTrack = false
        val talker = currentTalker()
        if (talker.isBlank()) return false
        netExecutor.execute { sendTracked(context, talker, text) }
        return true
    }

    private fun currentTalker(): String =
        runCatching { WeChatApis.chatPage()?.currentTalker().orEmpty().trim() }.getOrDefault("")

    private fun sendTracked(context: FeatureContext, talker: String, text: String) {
        val endpoint = endpoint()
        if (endpoint.isBlank()) {
            toastOnMain(context, "未配置已读服务器地址")
            return
        }
        val selfWxId = runCatching { WeChatApis.account()?.selfWxId().orEmpty() }.getOrDefault("")
        if (selfWxId.isBlank()) {
            toastOnMain(context, "取不到自己的 wxid")
            return
        }
        val createTime = System.currentTimeMillis()
        val id = computeId(selfWxId, text, createTime)

        // 1) 上报这条消息
        val registered = postRegister(endpoint, selfWxId, text, createTime)
        if (!registered) {
            logError("上报失败 endpoint=$endpoint", null)
            toastOnMain(context, "上报失败，消息未发送")
            return
        }
        // 2) 用引用卡片承载 pixel
        val xml = buildTrackedXml(endpoint, selfWxId, id, text)
        val sent = runCatching { WeChatApis.messages().sendXml(talker, xml) }.getOrDefault(false)
        if (!sent) {
            logError("已读消息发送失败 talker=$talker", null)
            toastOnMain(context, "发送失败")
            return
        }
        trackedIds[id] = true
        log("已读消息已发送 id=$id talker=$talker")
        toastOnMain(context, "已发送，等待读取")
    }

    /** id = sha256(wxId + \0 + content + \0 + createTime) */
    private fun computeId(wxId: String, content: String, createTime: Long): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = digest.digest("$wxId\u0000$content\u0000$createTime".toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    private fun postRegister(endpoint: String, wxId: String, content: String, createTime: Long): Boolean =
        runCatching {
            val body = org.json.JSONObject()
                .put("wxId", wxId)
                .put("content", content)
                .put("createTime", createTime.toString())
                .toString()
            val conn = (java.net.URL("$endpoint/register").openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8000
                readTimeout = 8000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            conn.disconnect()
            code in 200..299
        }.getOrElse { false }

    private fun buildTrackedXml(endpoint: String, wxId: String, id: String, text: String): String {
        val pixel = "$endpoint/pixel?wxId=$wxId&amp;id=$id"
        val escaped = text
            .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("'", "&apos;")
        return buildString {
            append("<msg>")
            append("<appmsg appid=\"\" sdkver=\"0\">")
            append("<title>").append(escaped).append("</title>")
            append("<action>view</action>")
            append("<type>57</type>")
            append("<refermsg>")
            append("<type>49</type>")
            append("<svrid>3081795456970157299</svrid>")
            append("<fromusr>wxid_</fromusr>")
            append("<chatusr>wxid_</chatusr>")
            append("<displayname> </displayname>")
            append("<msgsource>&lt;msgsource&gt;&lt;alnode&gt;&lt;fr&gt;2&lt;/fr&gt;&lt;/alnode&gt;&lt;sec_msg_node&gt;&lt;/sec_msg_node&gt;&lt;/msgsource&gt;</msgsource>")
            append("<createtime>1748600455</createtime>")
            append("<content>")
            append(FAKE_REFER_CONTENT.replace("__PIXEL__", pixel))
            append("</content>")
            append("</refermsg>")
            append("</appmsg>")
            append("</msg>")
        }
    }

    // ================= 渲染侧 =================

    private fun onMessageBound(root: View, message: Any?) {
        if (message == null) return
        if (!featureBoolean(KEY_ENABLE, DEFAULT_ENABLE)) return
        val isSend = readInt(message, "field_isSend")
        if (isSend != 1) return
        val content = readString(message, "field_content")
        val match = PIXEL_PATTERN.matcher(content) ?: return
        if (!match.find()) return
        val id = match.group(1).orEmpty()
        if (id.isBlank()) return
        mainHandler.post { renderCount(root, id) }
    }

    private fun renderCount(root: View, id: String) {
        val timeView = findTimeView(root) ?: return
        val count = counts[id] ?: 0
        val base = timeView.getTag(TAG_NATIVE_TEXT) as? String ?: timeView.text.toString().also {
            timeView.setTag(TAG_NATIVE_TEXT, it)
        }
        timeView.text = "$base  已读 $count"
    }

    private fun findTimeView(root: View): TextView? {
        val holder = root.tag ?: return null
        return runCatching {
            val field = h.Hchat.utils.KavaReflector.findField(holder.javaClass, "timeTV")
                ?: h.Hchat.utils.KavaReflector.findFieldRecursive(holder.javaClass, "timeTV")
            h.Hchat.utils.KavaReflector.readField(field, holder) as? TextView
        }.getOrNull()
    }

    // ================= 轮询 =================

    private fun ensurePolling() {
        if (pollScheduled) return
        pollScheduled = true
        val runnable = object : Runnable {
            override fun run() {
                if (!featureBoolean(KEY_ENABLE, DEFAULT_ENABLE)) {
                    pollScheduled = false
                    return
                }
                val ids = trackedIds.keys.toList()
                if (ids.isNotEmpty()) {
                    netExecutor.execute {
                        ids.forEach { id -> fetchCount(id)?.let { counts[id] = it } }
                        mainHandler.post { refreshVisibleRows() }
                    }
                }
                pollRunnable = this
                mainHandler.postDelayed(this, pollIntervalMs())
            }
        }
        pollRunnable = runnable
        mainHandler.postDelayed(runnable, pollIntervalMs())
    }

    private fun refreshVisibleRows() {
        // 交给下一次绑定刷新；这里只在计数变化时轻量重绘已有行
        // 实际重绘由 onMessageBound 触发，避免遍历整棵树
    }

    private fun fetchCount(id: String): Int? = runCatching {
        val endpoint = endpoint()
        val wxId = runCatching { WeChatApis.account()?.selfWxId().orEmpty() }.getOrDefault("")
        if (endpoint.isBlank() || wxId.isBlank()) return null
        val url = "$endpoint/count?wxId=$wxId&id=$id"
        val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 6000
            readTimeout = 6000
        }
        val body = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()
        org.json.JSONObject(body).optInt("count", 0)
    }.getOrNull()

    // ================= 工具 =================

    private fun endpoint(): String = runCatching {
        HchatStorage.preferences(requireHostContext(), PREFS_NAME)
            .getString(KEY_ENDPOINT, DEFAULT_ENDPOINT)
            .orEmpty()
            .trim()
            .trimEnd('/')
    }.getOrDefault(DEFAULT_ENDPOINT)

    private fun pollIntervalMs(): Long = runCatching {
        HchatStorage.preferences(requireHostContext(), PREFS_NAME)
            .getInt(KEY_POLL_SECONDS, DEFAULT_POLL_SECONDS)
            .coerceIn(3, 120) * 1000L
    }.getOrDefault(DEFAULT_POLL_SECONDS * 1000L)

    private fun requireHostContext(): android.content.Context =
        context()?.hostContext() ?: throw IllegalStateException("no host context")

    private fun readInt(target: Any, name: String): Int {
        val v = runCatching { h.Hchat.utils.KavaReflector.readField(target, name) }.getOrNull()
        return (v as? Number)?.toInt() ?: -1
    }

    private fun readString(target: Any, name: String): String {
        val v = runCatching { h.Hchat.utils.KavaReflector.readField(target, name) }.getOrNull()
        return v as? String ?: ""
    }

    private fun toastOnMain(context: FeatureContext, message: String) {
        mainHandler.post {
            runCatching {
                android.widget.Toast.makeText(context.hostContext(), message, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun toast(context: FeatureContext, message: String) = toastOnMain(context, message)

    private fun log(message: String) = HLog.e("$TAG $message")

    companion object {
        const val ID = "read_track"
        const val PREFS_NAME = "Hchat_read_track_config"
        const val KEY_ENABLE = "read_track_enable"
        const val KEY_ENDPOINT = "read_track_endpoint"
        const val KEY_POLL_SECONDS = "read_track_poll_seconds"
        const val DEFAULT_ENABLE = false
        const val DEFAULT_ENDPOINT = "https://ydcxz.asia"
        const val DEFAULT_POLL_SECONDS = 5
        const val COMMAND = "#已读"
        private const val PENDING_TTL_MS = 60_000L
        private const val TAG = "[Hchat:ReadTrack]"
        private const val TAG_NATIVE_TEXT = "hchat_rr_native_text"

        private val PIXEL_PATTERN: Pattern =
            Pattern.compile("pixel\\?wxId=[^&\"<>]*&(?:amp;)?id=([0-9a-fA-F]{64})")

        /** 引用内容：伪装成一条视频，缩略图指向打点地址。 */
        private val FAKE_REFER_CONTENT = """
&lt;msg&gt;&lt;appmsg&#x20;appid=&quot;&quot;&#x20;sdkver=&quot;0&quot;&gt;&lt;title&gt;当前版本不支持展示该内容，请升级至最新版本。&lt;/title&gt;&lt;action&gt;view&lt;/action&gt;&lt;type&gt;51&lt;/type&gt;&lt;url&gt;https://support.weixin.qq.com/security/readtemplate?t=w_security_center_website/upgrade&lt;/url&gt;&lt;finderFeed&gt;&lt;objectId&gt;14667626555619936481&lt;/objectId&gt;&lt;objectNonceId&gt;8625307247096037618_0_12_2_1_1748600110424042_f7dd7f2e-3d3e-11f0-adb0-43719c7e1fc7&lt;/objectNonceId&gt;&lt;feedType&gt;4&lt;/feedType&gt;&lt;username&gt;v2_060000231003b20faec8cae38d1ac4d6c800e435b077830e54ceb941efb42210f69f736d359b@finder&lt;/username&gt;&lt;desc&gt;&#x20;&lt;/desc&gt;&lt;mediaCount&gt;1&lt;/mediaCount&gt;&lt;mediaList&gt;&lt;media&gt;&lt;mediaType&gt;4&lt;/mediaType&gt;&lt;url&gt;&lt;![CDATA[http://wxapp.tc.qq.com/251/20302/stodownload]]&gt;&lt;/url&gt;&lt;thumbUrl&gt;&lt;![CDATA[__PIXEL__]]&gt;&lt;/thumbUrl&gt;&lt;coverUrl&gt;&lt;![CDATA[__PIXEL__]]&gt;&lt;/coverUrl&gt;&lt;width&gt;1080.0&lt;/width&gt;&lt;height&gt;1920.0&lt;/height&gt;&lt;videoPlayDuration&gt;8&lt;/videoPlayDuration&gt;&lt;/media&gt;&lt;/mediaList&gt;&lt;sourceCommentScene&gt;1&lt;/sourceCommentScene&gt;&lt;/finderFeed&gt;&lt;/appmsg&gt;&lt;/msg&gt;
""".trimIndent()
    }
}
