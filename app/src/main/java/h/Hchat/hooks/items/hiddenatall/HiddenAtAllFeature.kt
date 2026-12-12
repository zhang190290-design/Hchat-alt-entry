package h.Hchat.hooks.items.hiddenatall

import android.os.Handler
import android.os.Looper
import android.widget.Toast
import h.Hchat.event.Events
import h.Hchat.hooks.api.core.WeChatApis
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
 * 隐蔽 @全体 —— 第一版：只做最小闭环，不做任何猜测性结构。
 *
 * 参照知友 AARCNoa/zhiyou 的 MentionMembers 成功方案：
 *   1. 入库存库方法 hookBefore
 *   2. 只认「自己发出 + type=1 文本 + 会话匹配」的消息
 *   3. 只注入一个节点 `<atuserlist><![CDATA[wxid1,wxid2,...]]></atuserlist>`
 *   4. 正文原样发出，不拼 @、不构造引用消息、不加 silence/membercount/signature
 *
 * 入口：群聊里发 `#艾特`（指令本身不发送），下一条文本消息生效，只生效一条。
 * 这一版先把「注入是否真的落进 msgsource」和「对方是否收到 @ 提醒」验证清楚，
 * 验证通过后再考虑扩展消息类型。
 */
class HiddenAtAllFeature : BaseFeature() {

    private data class PendingAt(
        val talker: String,
        val wxids: String,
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
        scheduleSendButtonHook(context)
        scheduleHookInstall(context)
        subscribe(Events.DexReady::class.java) { scheduleHookInstall(context) }
    }

    private fun scheduleSendButtonHook(context: FeatureContext) {
        DexInstallScheduler.schedule(
            "shared:send_button",
            "聊天发送按钮",
            stage = DexInstallScheduler.Stage.WARMUP
        ) {
            ScriptSendButtonHook.install(context)
        }
    }

    private fun scheduleHookInstall(context: FeatureContext) {
        DexInstallScheduler.schedule(ID, name()) { installInsertHook(context) }
    }

    // ================= 指令 =================

    private fun handleCommand(context: FeatureContext, rawText: String): Boolean {
        if (!featureBoolean(KEY_ENABLE, DEFAULT_ENABLE)) return false
        if (rawText.trim() != COMMAND) return false
        val talker = currentTalker()
        if (!talker.endsWith("@chatroom")) {
            toast(context, "隐蔽@全体只能在群聊使用")
            log("非群聊，忽略 talker=$talker")
            return true
        }
        val wxids = groupMemberWxIds(talker)
        if (wxids.isEmpty()) {
            toast(context, "群成员读取失败，请稍后重试")
            logError("群成员为空 talker=$talker", null)
            return true
        }
        pending = PendingAt(talker, wxids.joinToString(","), System.currentTimeMillis() + PENDING_TTL_MS)
        toast(context, "下一条文本消息将隐蔽@全体（${wxids.size}人）")
        log("指令已接管 talker=$talker 人数=${wxids.size} wxids=${wxids.joinToString(",").take(120)}")
        return true
    }

    private fun groupMemberWxIds(talker: String): List<String> {
        val room = runCatching { WeChatApis.chatrooms()?.getChatroom(talker) }.getOrNull() ?: return emptyList()
        val self = runCatching { WeChatApis.account()?.selfWxId().orEmpty() }.getOrDefault("")
        return room.memberIds
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != self && it != "weixin" && it != "filehelper" }
            .distinct()
            .take(MAX_AT_USERS)
            .toList()
    }

    private fun currentTalker(): String =
        runCatching { WeChatApis.chatPage()?.currentTalker().orEmpty().trim() }.getOrDefault("")

    // ================= 入库注入（第一步核心） =================

    private fun installInsertHook(context: FeatureContext): Boolean {
        val loader = runCatching { context.hostClassLoader() }.getOrNull() ?: return false
        val dexKit = runCatching { context.dexKitBridge() }.getOrNull() ?: return false
        val insert = locateInsertMessage(dexKit, loader)
        if (insert == null) {
            logError("未定位到消息入库方法（$INSERT_LOG_STRING）", null)
            return false
        }
        val mergeNode = locateMergeMsgSourceNode(dexKit, loader)
        log("入库方法=${insert.declaringClass?.name}#${insert.name} 参数=${insert.parameterCount} 节点合并=${mergeNode != null}")
        return runCatching {
            HookRegistry.get().hook(insert, object : HookCallback {
                override fun before(param: HookParam) {
                    val item = pending ?: return
                    if (System.currentTimeMillis() > item.expireAt) {
                        pending = null
                        log("pending 已过期，清除")
                        return
                    }
                    val message = param.args?.getOrNull(0) ?: return

                    val isSend = readIntField(message, "field_isSend")
                    val type = readIntField(message, "field_type")
                    val talker = readStringField(message, "field_talker")
                    log("入库拦截 isSend=$isSend type=$type talker=$talker 期望=${item.talker}")

                    // 只认自己发出的文本消息；不匹配一律保留 pending，交给下一条
                    if (isSend != 1) return
                    if (type != TYPE_TEXT) return
                    if (talker != item.talker) return

                    pending = null
                    val before = readMsgSource(message)
                    injectAtUserList(message, item, mergeNode)
                    val after = readMsgSource(message)
                    val injected = after.contains("<atuserlist>")
                    log(
                        "注入结果 injected=$injected 人数=${item.wxids.split(',').size} " +
                            "beforeLen=${before.length} afterLen=${after.length} " +
                            "after=${after.take(240)}"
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

    /** 8.0.80 的 msgsource 字段是 lm.d8.G；优先按字段名找，兜底按混淆名。 */
    private fun readMsgSource(message: Any): String {
        val byName = runCatching {
            KavaReflector.findFieldRecursive(message.javaClass, "field_msgSource")
        }.getOrNull()
        val field = byName ?: runCatching { KavaReflector.findFieldRecursive(message.javaClass, "G") }.getOrNull()
        if (field == null) return ""
        return runCatching { field.get(message) as? String }.getOrNull().orEmpty()
    }

    private fun writeMsgSource(message: Any, value: String): Boolean {
        val byName = runCatching {
            KavaReflector.findFieldRecursive(message.javaClass, "field_msgSource")
        }.getOrNull()
        val field = byName ?: runCatching { KavaReflector.findFieldRecursive(message.javaClass, "G") }.getOrNull()
            ?: return false
        return runCatching { field.set(message, value); true }.getOrDefault(false)
    }

    private fun injectAtUserList(message: Any, item: PendingAt, mergeNode: Method?) {
        val node = "<atuserlist><![CDATA[${item.wxids}]]></atuserlist>"
        if (mergeNode != null) {
            val result = runCatching { mergeNode.invoke(null, message, node, false) }
            log("节点合并调用 ok=${result.isSuccess} err=${result.exceptionOrNull()?.javaClass?.simpleName}")
            if (result.isSuccess) return
        }
        val source = readMsgSource(message)
        val merged = when {
            source.isBlank() -> "<msgsource>$node</msgsource>"
            source.contains("<msgsource>") -> source.replaceFirst("<msgsource>", "<msgsource>$node")
            else -> "<msgsource>$source$node</msgsource>"
        }
        val ok = writeMsgSource(message, merged)
        log("字段直写 ok=$ok")
    }

    private fun readIntField(target: Any, name: String): Int {
        val field = runCatching { KavaReflector.findFieldRecursive(target.javaClass, name) }.getOrNull() ?: return -1
        return runCatching { (field.get(target) as? Number)?.toInt() ?: -1 }.getOrDefault(-1)
    }

    private fun readStringField(target: Any, name: String): String {
        val field = runCatching { KavaReflector.findFieldRecursive(target.javaClass, name) }.getOrNull() ?: return ""
        return runCatching { field.get(target) as? String }.getOrNull().orEmpty()
    }

    private fun locateInsertMessage(dexKit: DexKitBridge, loader: ClassLoader): Method? {
        // 8.0.80 起是 (MsgInfo, boolean, boolean) -> long，8.0.79 及更早是 (MsgInfo, boolean) -> long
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

    private fun locateMergeMsgSourceNode(dexKit: DexKitBridge, loader: ClassLoader): Method? =
        runCatching {
            val find = FindMethod()
            val matcher = MethodMatcher()
            matcher.usingStrings(listOf(ALNODE_REGEX_STRING))
            matcher.paramCount(3)
            find.matcher(matcher)
            dexKit.findMethod(find)
                .asSequence()
                .mapNotNull { data -> runCatching { data.getMethodInstance(loader) }.getOrNull() }
                .firstOrNull { method -> java.lang.reflect.Modifier.isStatic(method.modifiers) }
        }.getOrNull()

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
        private const val TYPE_TEXT = 1
        private const val PENDING_TTL_MS = 60_000L
        private const val INSERT_LOG_STRING = "Error insert message msg:%s talker:%s"
        private const val ALNODE_REGEX_STRING = "(?s)<alnode[^>]*>.*?</alnode>"
        private const val TAG = "[Hchat:HiddenAtAll]"

        @Volatile private var installed = false
    }
}
