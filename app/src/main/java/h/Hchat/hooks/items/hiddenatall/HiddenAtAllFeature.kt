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
import java.lang.ref.WeakReference
import java.lang.reflect.Method

/**
 * 隐蔽 @全体。
 *
 * 原理（参考知友 AARCNoa/zhiyou 的 MentionMembers）：微信的「有人@我」由服务端按
 * msgsource 里的 `<atuserlist>` 里真实 wxid 推送，与正文是否出现 "@" 无关，也不校验权限。
 * 所以在消息入库那一刻把 atuserlist 注入 MsgInfo 的 msgsource，正文原样发出，
 * 对方收到 @ 提醒但看不到任何 @ 文本。
 *
 * 入口用指令：群聊里先发 `#艾特`（指令本身不会发出去），下一条消息（文本/图片/表情/语音等）
 * 自动注入 atuserlist，只生效一条。
 */
class HiddenAtAllFeature : BaseFeature() {

    private data class PendingAt(
        val talker: String,
        val wxids: String,
        val expireAt: Long,
        /** 入库时绑定的那条消息对象，getter 阶段只认它，保证一次只生效一条。 */
        @Volatile var messageRef: WeakReference<Any>? = null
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
        DexInstallScheduler.schedule(ID, name()) {
            installInsertHook(context) and installSourceGetterHooks(context)
        }
    }

    // ================= 指令入口 =================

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
        toast(context, "下一条消息将隐蔽@全体（${wxids.size}人），仅生效一条")
        log("指令已接管 talker=$talker 人数=${wxids.size}")
        // 指令本身不发送，输入框由发送按钮 hook 清空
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

    // ================= 入库注入 =================

    /**
     * 文本消息走 msgsource getter 注入：无参、返回 String、且返回值以 <msgsource 开头的方法。
     * 组包阶段读 msgsource 时改返回值，避开入库后微信按正文重建 at 结构的时机。
     */
    private fun installSourceGetterHooks(context: FeatureContext): Boolean {
        val loader = runCatching { context.hostClassLoader() }.getOrNull() ?: return false
        val cls = KavaReflector.loadClass(MESSAGE_BASE_CLASS, loader) ?: return false
        var installed = 0
        for (method in KavaReflector.declaredMethods(cls)) {
            if (method.parameterCount != 0) continue
            if (method.returnType != String::class.java) continue
            if (java.lang.reflect.Modifier.isStatic(method.modifiers)) continue
            val hooked = runCatching {
                HookRegistry.get().hook(method, object : HookCallback {
                    override fun after(param: HookParam) {
                        val item = pending ?: return
                        if (System.currentTimeMillis() > item.expireAt) {
                            pending = null
                            return
                        }
                        val source = param.result as? String ?: return
                        if (!source.contains("<msgsource")) return
                        if (source.contains("atuserlist")) return
                        val message = param.thisObject ?: return
                        val bound = item.messageRef?.get()
                        if (bound != null && bound !== message) return
                        if (readIntField(message, "field_isSend") != 1) return
                        if (readStringField(message, "field_talker") != item.talker) return
                        param.result = mergeIntoSource(source, item.wxids)
                        item.messageRef = WeakReference(message)
                        pending = null
                        log("getter 注入 ${method.name} len=${source.length}（已释放标记）")
                    }
                })
            }.isSuccess
            if (hooked) installed++
        }
        log("msgsource getter hook 安装 $installed 个")
        return installed > 0
    }

    private fun mergeIntoSource(source: String, wxids: String): String {
        val node = "<atuserlist><![CDATA[$wxids]]></atuserlist>"
        return if (source.contains("<msgsource>")) {
            source.replaceFirst("<msgsource>", "<msgsource>$node")
        } else if (source.contains("<msgsource")) {
            val idx = source.indexOf('>', source.indexOf("<msgsource"))
            if (idx >= 0) source.substring(0, idx + 1) + node + source.substring(idx + 1) else "<msgsource>$node$source</msgsource>"
        } else {
            "<msgsource>$node$source</msgsource>"
        }
    }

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
        runCatching {
            HookRegistry.get().hook(insert, object : HookCallback {
                override fun before(param: HookParam) {
                    val item = pending ?: return
                    val now = System.currentTimeMillis()
                    if (now > item.expireAt) {
                        pending = null
                        return
                    }
                    val message = param.args?.getOrNull(0) ?: return
                    // 只处理自己发出、且会话匹配的消息；其他类型（图片/表情/语音）同样放行
                    val isSend = readIntField(message, "field_isSend")
                    if (isSend != 1) return
                    val talker = readStringField(message, "field_talker")
                    if (talker.isNotBlank() && talker != item.talker) {
                        log("会话不匹配，丢弃 talker=$talker 期望=${item.talker}")
                        pending = null
                        return
                    }
                    injectAtUserList(message, item, mergeNode)
                    item.messageRef = WeakReference(message)
                    // 不在这里消费 pending：文本消息的 msgsource 会在组包阶段重建，
                    // 需要 getter 路径在同一对象上补写后再释放。
                    log("入库注入完成 type=${readIntField(message, "field_type")}，等待 getter 确认")
                }
            })
        }.onFailure {
            logError("hook 入库方法失败", it)
            return false
        }
        return true
    }

    private fun injectAtUserList(message: Any, item: PendingAt, mergeNode: Method?) {
        val node = "<atuserlist><![CDATA[${item.wxids}]]></atuserlist>"
        if (mergeNode != null) {
            val ok = runCatching { mergeNode.invoke(null, message, node, false) }.isSuccess
            if (ok) {
                log("已通过节点合并注入 atuserlist 人数=${item.wxids.split(',').size}")
                return
            }
        }
        // 兜底：直接改写消息对象的 msgsource 字段（8.0.80 为 lm.d8.G）
        val field = runCatching { KavaReflector.findFieldRecursive(message.javaClass, "G") }.getOrNull()
        if (field == null) {
            logError("注入失败：未找到 msgsource 字段", null)
            return
        }
        val source = runCatching { field.get(message) as? String }.getOrNull().orEmpty()
        val merged = if (source.isBlank()) {
            "<msgsource>$node</msgsource>"
        } else if (source.contains("<msgsource>")) {
            source.replaceFirst("<msgsource>", "<msgsource>$node")
        } else {
            "<msgsource>$node$source</msgsource>"
        }
        runCatching { field.set(message, merged) }
            .onSuccess { log("已通过字段写入注入 atuserlist 人数=${item.wxids.split(',').size}") }
            .onFailure { logError("字段写入失败", it) }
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
        private const val PENDING_TTL_MS = 60_000L
        /** 8.0.80 消息基类；msgsource 存在字段 G。 */
        private const val MESSAGE_BASE_CLASS = "lm.d8"
        private const val INSERT_LOG_STRING = "Error insert message msg:%s talker:%s"
        private const val ALNODE_REGEX_STRING = "(?s)<alnode[^>]*>.*?</alnode>"
        private const val TAG = "[Hchat:HiddenAtAll]"
    }
}
