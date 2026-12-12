package h.Hchat.hooks.items.hiddenatall

import android.os.Handler
import android.os.Looper
import android.widget.Toast
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.items.script.ScriptSendButtonHook
import h.Hchat.utils.HLog

/**
 * 隐蔽 @全体 —— 第二版：走 sendXml 上行，不再依赖入库 hook。
 *
 * 依据（已逆向确认）：
 *   com.tencent.mm.booter.notification.e0 里判断「有人@我」只看
 *   `map.get(".msgsource.atuserlist")` 是否包含自己的 wxid，与 signature 无关。
 *   而入库 hook 发生在网络包发出之后，改本地副本对上行无效。
 *
 * 所以改成：直接拼一条 type 57 的 appmsg XML，把 atuserlist 放进
 * `<msgsource>`，由 WeChatMessageApi.sendXml 提取后作为发送参数上行。
 *
 * 入口：群聊里发 `#艾特 要发的内容`，立刻发出。
 */
class HiddenAtAllFeature : BaseFeature() {

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun featureId(): String = ID

    override fun name(): String = "隐蔽@全体"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(HiddenAtAllSettingsProvider())
    }

    override fun onFeatureInstall(context: FeatureContext) {
        trackSubscription(
            ScriptSendButtonHook.registerHandler(ID) { text -> handleCommand(context, text) }
        )
        h.Hchat.hooks.core.DexInstallScheduler.schedule(
            "shared:send_button",
            "聊天发送按钮",
            stage = h.Hchat.hooks.core.DexInstallScheduler.Stage.WARMUP
        ) {
            ScriptSendButtonHook.install(context)
        }
    }

    private fun handleCommand(context: FeatureContext, rawText: String): Boolean {
        if (!featureBoolean(KEY_ENABLE, DEFAULT_ENABLE)) return false
        val text = rawText.trim()
        if (!text.startsWith(COMMAND)) return false
        val content = text.removePrefix(COMMAND).trim()
        if (content.isEmpty()) {
            toast(context, "用法：$COMMAND 要发的内容")
            return true
        }
        val talker = currentTalker()
        if (!talker.endsWith("@chatroom")) {
            toast(context, "隐蔽@全体只能在群聊使用")
            log("非群聊 talker=$talker")
            return true
        }
        val room = runCatching { WeChatApis.chatrooms()?.getChatroom(talker) }.getOrNull()
        val self = runCatching { WeChatApis.account()?.selfWxId().orEmpty() }.getOrDefault("")
        val members = room?.memberIds
            ?.asSequence()
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() && it != self && it != "weixin" && it != "filehelper" }
            ?.distinct()
            ?.take(MAX_AT_USERS)
            ?.toList()
            .orEmpty()
        if (members.isEmpty()) {
            toast(context, "群成员读取失败，请稍后重试")
            logError("群成员为空 talker=$talker", null)
            return true
        }
        val total = room?.memberIds?.size ?: members.size
        val xml = buildXml(content, members.joinToString(","), total)
        log("发送隐蔽@ talker=$talker 人数=${members.size} 群人数=$total")
        log("XML=${xml.replace("\n", " ").take(600)}")
        val sent = runCatching { WeChatApis.messages()?.sendXml(talker, xml) == true }.getOrDefault(false)
        toast(context, if (sent) "已发送隐蔽@（${members.size}人）" else "发送失败，见日志")
        log("发送结果 sent=$sent")
        return true
    }

    /**
     * type 57 空引用壳 + msgsource 里带 atuserlist。
     * sendXml 会从 XML 里提取 `<msgsource>`（跳过 refermsg 内的）传给微信发送方法。
     */
    private fun buildXml(title: String, wxids: String, memberCount: Int): String =
        "<msg><appmsg appid=\"\" sdkver=\"0\">" +
            "<title>" + escape(title) + "</title>" +
            "<action>view</action><type>57</type><showtype>0</showtype>" +
            "<refermsg><displayname>微信用户</displayname></refermsg>" +
            "</appmsg>" +
            "<msgsource>" +
            "<atuserlist><![CDATA[" + wxids + "]]></atuserlist>" +
            "<silence>1</silence>" +
            "<membercount>" + memberCount + "</membercount>" +
            "</msgsource>" +
            "</msg>"

    private fun escape(value: String): String = value
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")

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
        const val ID = "hidden_at_all"
        const val KEY_ENABLE = "hidden_at_all_enable"
        const val DEFAULT_ENABLE = true
        const val COMMAND = "#艾特"
        const val MAX_AT_USERS = 200
        private const val TAG = "[Hchat:HiddenAtAll]"
    }
}
