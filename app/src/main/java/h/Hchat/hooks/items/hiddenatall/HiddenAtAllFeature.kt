package h.Hchat.hooks.items.hiddenatall

import android.os.Handler
import android.os.Looper
import android.widget.Toast
import h.Hchat.event.Events
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.api.model.WeChatMessage
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookCallback
import h.Hchat.hooks.core.HookParam
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.hooks.items.script.ScriptSendButtonHook
import h.Hchat.utils.HLog
import h.Hchat.utils.KavaReflector
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.MethodMatcher
import java.lang.reflect.Method

/**
 * 隐蔽 @全体 —— 第三版：type 57 空壳引用 + 入库注入。
 *
 * 依据（已逆向确认）：
 *   1. appmsg 的发送时序是「构造 MsgInfo → 入库 → 读 G 构造请求（d4.java:523
 *      `h9Var.set(11, oa.a(this.f.G))`）→ 发送」，入库时改 G 能带到上行；
 *      文本消息（NetSceneSendMsg）则是先构造请求再入库，改晚了无效。
 *   2. 客户端 @ 判断（notification/e0）只看 `.msgsource.atuserlist` 是否含自己。
 *
 * 做法：先发一条 type 57 的空壳引用（refermsg 里只放 displayname 占位），
 * 同时挂上 pending；入库 hook 命中这条消息时把 atuserlist/silence/membercount
 * 注入 G 字段，随后 NetSceneSendAppMsg 读 G 上行。
 *
 * 入口：群聊里发 `#艾特 要发的内容`。
 */
class HiddenAtAllFeature : BaseFeature() {

    private data class PendingAt(
        val talker: String,
        val wxids: String,
        val memberCount: Int,
        val expireAt: Long
    )

    @Volatile
    private var pending: PendingAt? = null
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
        DexInstallScheduler.schedule(
            "shared:send_button",
            "聊天发送按钮",
            stage = DexInstallScheduler.Stage.WARMUP
        ) {
            ScriptSendButtonHook.install(context)
        }
        scheduleHookInstall(context)
        subscribe(Events.DexReady::class.java) { scheduleHookInstall(context) }
    }

    private fun scheduleHookInstall(context: FeatureContext) {
        DexInstallScheduler.schedule(ID, name()) { installInsertHook(context) }
    }

    // ================= 指令 =================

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
        val selfWxId = runCatching { WeChatApis.account()?.selfWxId().orEmpty() }.getOrDefault("")
        val quote = latestMessage(talker)
        val xml = buildQuoteXml(content, talker, selfWxId, members.joinToString(","), total, quote)
        log("发送隐蔽@ talker=$talker 人数=${members.size} 群人数=$total quote=${quote != null}")
        log("XML=${xml.replace("\n", " ").take(700)}")
        val sent = runCatching { WeChatApis.messages()?.sendXml(talker, xml) == true }.getOrDefault(false)
        toast(context, if (sent) "已发送隐蔽@（${members.size}人）" else "发送失败，见日志")
        log("发送结果 sent=$sent")
        return true
    }

    /** 取最近一条消息作为引用目标；取不到时回退空壳引用。 */
    private fun latestMessage(talker: String): WeChatMessage? =
        runCatching { WeChatApis.messageStore()?.queryHistoryMsg(talker, 1)?.lastOrNull() }.getOrNull()

    /**
     * 构造引用消息：msgsource 写在 refermsg 内部（引用快照），
     * 这样不会经过 G 字段的 fromXml 白名单过滤，节点能完整保留。
     */
    private fun buildQuoteXml(
        title: String,
        talker: String,
        selfWxId: String,
        wxids: String,
        memberCount: Int,
        quote: WeChatMessage?
    ): String {
        val innerSource = "<msgsource>" +
            "<atuserlist><![CDATA[" + wxids + "]]></atuserlist>" +
            "<silence>0</silence>" +
            "<membercount>" + memberCount + "</membercount>" +
            "<notifystyleflag>1</notifystyleflag>" +
            "<tmp_node><publisher-id></publisher-id></tmp_node>" +
            "</msgsource>"
        val refer = if (quote != null && quote.msgSvrId > 0L) {
            "<type>" + (if (quote.type > 0) quote.type else 49) + "</type>" +
                "<svrid>" + quote.msgSvrId + "</svrid>" +
                "<fromusr>" + talker + "</fromusr>" +
                "<chatusr>" + selfWxId + "</chatusr>" +
                "<displayname>微信用户</displayname>" +
                "<content>" + escape(quote.content) + "</content>" +
                "<msgsource>" + escape(innerSource) + "</msgsource>" +
                "<createtime>" + (quote.createTime / 1000) + "</createtime>"
        } else {
            "<displayname>微信用户</displayname>"
        }
        return "<msg><appmsg appid=\"\" sdkver=\"0\">" +
            "<title>" + escape(title) + "</title>" +
            "<action>view</action><type>57</type><showtype>0</showtype>" +
            "<refermsg>" + refer + "</refermsg>" +
            "</appmsg></msg>"
    }

    private fun escape(value: String): String = value
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")

    private fun currentTalker(): String =
        runCatching { WeChatApis.chatPage()?.currentTalker().orEmpty().trim() }.getOrDefault("")

    // ================= 入库注入（保留：待验证 refermsg 方案后可清理） =================

    private fun installInsertHook(context: FeatureContext): Boolean {
        val loader = runCatching { context.hostClassLoader() }.getOrNull() ?: return false
        val dexKit = runCatching { context.dexKitBridge() }.getOrNull() ?: return false
        val insert = locateInsertMessage(dexKit, loader)
        if (insert == null) {
            logError("未定位到消息入库方法（$INSERT_LOG_STRING）", null)
            return false
        }
        log("入库方法=${insert.declaringClass?.name}#${insert.name} 参数=${insert.parameterCount}")
        return runCatching {
            HookRegistry.get().hook(insert, object : HookCallback {
                override fun before(param: HookParam) {
                    val item = pending ?: return
                    if (System.currentTimeMillis() > item.expireAt) {
                        pending = null
                        log("pending 过期，清除")
                        return
                    }
                    val message = param.args?.getOrNull(0) ?: return
                    val isSend = readIntField(message, "field_isSend")
                    val type = readIntField(message, "field_type")
                    val talker = readStringField(message, "field_talker")
                    log("入库拦截 isSend=$isSend type=$type talker=$talker 期望=${item.talker}")
                    if (isSend != 1) return
                    if (!isAppMsgType(type)) return
                    if (talker != item.talker) return
                    pending = null
                    val before = readMsgSource(message)
                    injectNodes(message, item)
                    val after = readMsgSource(message)
                    log(
                        "注入结果 atUsers=${after.contains("<atuserlist>")} " +
                            "beforeLen=${before.length} afterLen=${after.length}"
                    )
                }
            })
            installed = true
            true
        }.getOrElse {
            logError("hook 入库方法失败", it)
            false
        }
    }

    /** appmsg 在库里的 type 是 49，群聊里常见编码 822083633 = (49 shl 24) or 49。 */
    private fun isAppMsgType(type: Int): Boolean =
        type == 49 || type == 822083633 || (type and 0xFF) == 49

    private fun readMsgSource(message: Any): String {
        val field = KavaReflector.findFieldRecursive(message.javaClass, "field_msgSource")
            ?: KavaReflector.findFieldRecursive(message.javaClass, "G")
            ?: return ""
        return runCatching { field.get(message) as? String }.getOrNull().orEmpty()
    }

    private fun writeMsgSource(message: Any, value: String): Boolean {
        val field = KavaReflector.findFieldRecursive(message.javaClass, "field_msgSource")
            ?: KavaReflector.findFieldRecursive(message.javaClass, "G")
            ?: return false
        return runCatching { field.set(message, value); true }.getOrDefault(false)
    }

    private fun injectNodes(message: Any, item: PendingAt) {
        val atList = "<atuserlist><![CDATA[" + item.wxids + "]]></atuserlist>"
        val extra = ""
        val source = readMsgSource(message)
        val merged = when {
            source.isBlank() -> "<msgsource>$atList$extra</msgsource>"
            source.contains("<msgsource>") -> source.replaceFirst("<msgsource>", "<msgsource>$atList$extra")
            else -> "<msgsource>$source$atList$extra</msgsource>"
        }
        val ok = writeMsgSource(message, merged)
        log("写入 msgsource ok=$ok 节点=$extra")
    }

    private fun readIntField(target: Any, name: String): Int {
        val field = KavaReflector.findFieldRecursive(target.javaClass, name) ?: return -1
        return runCatching { (field.get(target) as? Number)?.toInt() ?: -1 }.getOrDefault(-1)
    }

    private fun readStringField(target: Any, name: String): String {
        val field = KavaReflector.findFieldRecursive(target.javaClass, name) ?: return ""
        return runCatching { field.get(target) as? String }.getOrNull().orEmpty()
    }

    private fun locateInsertMessage(dexKit: DexKitBridge, loader: ClassLoader): Method? {
        for (paramCount in intArrayOf(3, 2)) {
            val found = runCatching {
                val find = FindMethod()
                val matcher = MethodMatcher()
                matcher.usingStrings(listOf(INSERT_LOG_STRING))
                matcher.paramCount(paramCount)
                matcher.returnType(java.lang.Long.TYPE)
                find.matcher(matcher)
                dexKit.findMethod(find)
                    .asSequence()
                    .mapNotNull { data -> runCatching { data.getMethodInstance(loader) }.getOrNull() }
                    .firstOrNull()
            }.getOrNull()
            if (found != null) return found
        }
        return null
    }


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
        private const val PENDING_TTL_MS = 60_000L
        private const val INSERT_LOG_STRING = "Error insert message msg:%s talker:%s"
        private const val TAG = "[Hchat:HiddenAtAll]"

        @Volatile private var installed = false
    }
}
