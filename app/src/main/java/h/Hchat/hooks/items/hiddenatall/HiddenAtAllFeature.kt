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
 * 隐蔽 @全体 —— 第四版：严格按 WeKit MentionMembers 的架构，适配微信 8.0.80。
 *
 * 关键约束（来自对成功实现的逆向）：
 *   1. 只处理文本消息（type == 1）。appmsg（49/822083633）服务端不认 atuserlist。
 *   2. 只注入一个节点 <atuserlist><![CDATA[wxid,…]]></atuserlist>，不写 silence/membercount。
 *   3. 注入点在「入库之前」，靠微信自己的 newsendmsg（cmdId 522 字段 6 msgSource）把它带出网。
 *   4. 发送走原生发送按钮：指令只挂令牌，正文由用户自己输入发送。
 *
 * 8.0.80 实测锚点：
 *   入库方法 com.tencent.mm.storage.g9#a(MsgInfo, boolean, boolean) -> long
 *   节点合并 MsgSourceHelper 内 (msgInfo, nodeXml, boolean) -> void，正则字面量 "<alnode…>…</alnode>"
 */
class HiddenAtAllFeature : BaseFeature() {

    private data class PendingAt(
        val talker: String,
        val wxids: String,
        val memberCount: Int,
        val expireAt: Long,
        @Volatile var injected: Boolean = false,
        @Volatile var guardUntil: Long = 0L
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
            val ok = runCatching { ScriptSendButtonHook.install(context) }.getOrDefault(false)
            log("发送按钮hook安装结果=$ok")
            ok
        }
        scheduleHookInstall(context)
        subscribe(Events.DexReady::class.java) { scheduleHookInstall(context) }
    }

    private fun scheduleHookInstall(context: FeatureContext) {
        DexInstallScheduler.schedule(ID, name()) { installInsertHook(context) }
    }

    // ================= 指令：只挂令牌，不发送 =================

    private fun handleCommand(context: FeatureContext, rawText: String): Boolean {
        val enabled = featureBoolean(KEY_ENABLE, DEFAULT_ENABLE)
        val text = rawText.trim()
        if (text != COMMAND) {
            if (text.startsWith(COMMAND)) log("指令格式不对（只认纯 $COMMAND）text=${text.take(30)}")
            return false
        }
        log("指令进入 enabled=$enabled")
        if (!enabled) return false

        val talker = currentTalker()
        if (!talker.endsWith("@chatroom")) {
            toast(context, "隐蔽@全体只能在群聊使用")
            return true
        }
        val room = runCatching { WeChatApis.chatrooms()?.getChatroom(talker) }.getOrNull()
        val self = runCatching { WeChatApis.account()?.selfWxId().orEmpty() }.getOrDefault("")
        val members = room?.memberIds
            ?.asSequence()
            ?.map { it.trim() }
            // 排除自己：与手动 @ 成功的 atuserlist 逐字节一致（只有对方）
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
        pending = PendingAt(talker, members.joinToString(","), total, System.currentTimeMillis() + PENDING_TTL_MS)
        toast(context, "下一条文本消息将隐蔽@全体（${members.size}人）")
        log("令牌已挂 talker=$talker 人数=${members.size} 群人数=$total")
        return true
    }

    // ================= 入库注入 =================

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
                        log("令牌过期，清除")
                        return
                    }
                    val message = param.args?.getOrNull(0) ?: return
                    val isSend = readIntField(message, "field_isSend")
                    val type = readIntField(message, "field_type")
                    val talker = readStringField(message, "field_talker")
                    val content = readStringField(message, "field_content")
                    log("入库拦截 isSend=$isSend type=$type talker=$talker 期望=${item.talker} content=${content.take(24)}")

                    // 严格只处理自己发出的文本消息
                    if (isSend != 1) return
                    if (type != TYPE_TEXT) {
                        log("非文本消息 type=$type，跳过注入")
                        return
                    }
                    if (talker != item.talker) return

                    val before = readMsgSource(message)
                    injectAtUserList(message, item, mergeNode)
                    val after = readMsgSource(message)
                    item.injected = true
                    item.guardUntil = System.currentTimeMillis() + GUARD_WINDOW_MS
                    log("注入结果 atUsers=${after.contains("<atuserlist>")} beforeLen=${before.length} afterLen=${after.length} 进入守护期")

                    // 入库 hook 只消费一次注入；pending 保留到守护期结束由守护 hook 清理
                }
            })
            installed = true
            installSendMonitor(context, dexKit, loader)
            true
        }.getOrElse {
            logError("hook 入库方法失败", it)
            false
        }
    }

    /**
     * 出网验证：hook setMsgSource，组包前写入的 msgsource 会经过这里。
     * 只在内容含 atuserlist 时打印，用来确认注入是否真的进了上行请求。
     */
    /**
     * msgsource 守护：微信在本体入库后会多次重写 msgsource（eggSeed/pua/组包），
     * 每次都可能把 atuserlist 冲掉。这里在每次写入前检查并补全，
     * 保证最终组包用的值一定带 atuserlist。
     */
    private fun installMsgSourceGuard(loader: ClassLoader): Boolean {
        val clazz = runCatching { KavaReflector.loadClass(MSG_INFO_CLASS, loader) }.getOrNull() ?: return false
        val setter = runCatching {
            clazz.declaredMethods.firstOrNull {
                it.name == "r3" && it.parameterCount == 1 &&
                    it.parameterTypes[0] == java.lang.String::class.java
            }
        }.getOrNull() ?: return false
        return runCatching {
            HookRegistry.get().hook(setter, object : HookCallback {
                override fun before(param: HookParam) {
                    val item = pending ?: return
                    if (!item.injected) return
                    if (System.currentTimeMillis() > item.guardUntil) {
                        pending = null
                        log("守护期结束，清理令牌")
                        return
                    }
                    val value = param.args?.getOrNull(0) as? String ?: return
                    if (value.contains("atuserlist")) return
                    val node = "<atuserlist><![CDATA[" + item.wxids + "]]></atuserlist>"
                    val patched = when {
                        value.contains("</msgsource>") -> value.replace("</msgsource>", node + "</msgsource>")
                        value.contains("<msgsource>") -> "<msgsource>" + node + "</msgsource>"
                        else -> "<msgsource>" + node + "</msgsource>"
                    }
                    param.args[0] = patched
                    log("守护补全 atuserlist 原长=${value.length} 新长=${patched.length}")
                }
            })
            log("msgsource 守护已安装")
            true
        }.getOrElse {
            logError("守护安装失败", it)
            false
        }
    }

    /**
     * 出网验证：hook 发送请求的组装入口 jz1.g#l(q61.s1)。
     * 构造器 hook 在 LSPosed 下不稳定（只捕到 0 参那次），改 hook 普通方法。
     * s1 字段：b=talker, d=content, e=type, f=flag, h=HashMap, i=发送类型, p=msgSource。
     */
    private fun installSendMonitor(context: FeatureContext, dexKit: DexKitBridge, loader: ClassLoader): Boolean {
        val clazz = runCatching { KavaReflector.loadClass(SEND_MSG_CLASS, loader) }.getOrNull()
        if (clazz == null) {
            logError("未找到 $SEND_MSG_CLASS，无法验证出网", null)
            return false
        }
        val methods = clazz.declaredMethods.filter { it.parameterCount == 1 }
        log("出网候选方法 ${methods.size} 个: " + methods.joinToString { it.name })
        val target = methods.firstOrNull { it.name == "l" } ?: methods.firstOrNull()
        if (target == null) {
            logError("未找到组装方法", null)
            return false
        }
        return runCatching {
            HookRegistry.get().hook(target, object : HookCallback {
                override fun before(param: HookParam) {
                    val arg = param.args?.getOrNull(0) ?: return
                    val sendType = readIntField(arg, "i")
                    val talker = readStringField(arg, "b")
                    val content = readStringField(arg, "d")
                    val msgSource = readStringField(arg, "p")
                    val extra = runCatching {
                        val f = KavaReflector.findFieldRecursive(arg.javaClass, "h") ?: return@runCatching null
                        f.get(arg)
                    }.getOrNull()
                    val extraDesc = when (extra) {
                        is Map<*, *> -> extra.entries.joinToString(",") { it.key.toString() + "=" + (it.value as? String)?.take(30) }
                        null -> "null"
                        else -> extra.javaClass.simpleName
                    }
                    log(
                        "出网组装 类型=$sendType talker=$talker content=${content.take(20)} " +
                            "extra=[$extraDesc] msgSource=${msgSource.take(220)}"
                    )
                }
            })
            log("出网监控已安装 ${target.declaringClass?.simpleName}#${target.name}")
            installMsgSourceSetterHook(loader)
            installMsgSourceGuard(loader)
            true
        }.getOrElse {
            logError("出网监控安装失败", it)
            false
        }
    }

    /**
     * 全量抓取：hook MsgInfo.setMsgSource(f9#r3)，任何写 msgsource 的路径都会经过这里。
     * 只在内容含 atuserlist 时打印，并附调用栈，用来定位真正的发送类。
     */
    private fun installMsgSourceSetterHook(loader: ClassLoader): Boolean {
        val clazz = runCatching { KavaReflector.loadClass(MSG_INFO_CLASS, loader) }.getOrNull()
        if (clazz == null) {
            logError("未找到 $MSG_INFO_CLASS", null)
            return false
        }
        val setter = runCatching {
            clazz.declaredMethods.firstOrNull {
                it.name == "r3" && it.parameterCount == 1 &&
                    it.parameterTypes[0] == java.lang.String::class.java
            }
        }.getOrNull()
        if (setter == null) {
            logError("未找到 f9#r3(String)", null)
            return false
        }
        return runCatching {
            HookRegistry.get().hook(setter, object : HookCallback {
                override fun after(param: HookParam) {
                    val value = param.args?.getOrNull(0) as? String ?: return
                    if (!value.contains("atuserlist")) return
                    log("msgsource写入 ${value.take(240)}")
                    val frames = Throwable().stackTrace
                        .drop(1).take(14)
                        .joinToString(" <- ") { it.className.substringAfterLast('.') + "#" + it.methodName }
                    log("调用栈 $frames")
                }
            })
            log("msgsource setter 监控已安装")
            true
        }.getOrElse {
            logError("setter 监控安装失败", it)
            false
        }
    }

    /** 与 WeKit 一致：只注入 atuserlist，一个节点都不多写。 */
    private fun injectAtUserList(message: Any, item: PendingAt, mergeNode: Method?) {
        val node = "<atuserlist><![CDATA[" + item.wxids + "]]></atuserlist>"
        if (mergeNode != null) {
            val result = runCatching { mergeNode.invoke(null, message, node, false) }
            log("节点合并 ok=${result.isSuccess} err=${result.exceptionOrNull()?.javaClass?.simpleName}")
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

    private fun readIntField(target: Any, name: String): Int {
        val field = KavaReflector.findFieldRecursive(target.javaClass, name) ?: return -1
        return runCatching { (field.get(target) as? Number)?.toInt() ?: -1 }.getOrDefault(-1)
    }

    private fun readStringField(target: Any, name: String): String {
        val field = KavaReflector.findFieldRecursive(target.javaClass, name) ?: return ""
        return runCatching { field.get(target) as? String }.getOrNull().orEmpty()
    }

    /** 8.0.80：com.tencent.mm.storage.g9#a(MsgInfo, boolean, boolean) -> long */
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
        /** 微信消息类型：文本。WeKit 的注入只对文本生效。 */
        private const val TYPE_TEXT = 1
        private const val PENDING_TTL_MS = 10_000L
        /** 注入成功后的守护窗口：期间每次写 msgsource 都补全 atuserlist */
        private const val GUARD_WINDOW_MS = 8_000L
        private const val INSERT_LOG_STRING = "Error insert message msg:%s talker:%s"
        /** 8.0.80 的发送组装器（内部 new q61.s0 NetSceneSendMsg） */
        private const val SEND_MSG_CLASS = "jz1.g"
        /** 消息对象 com.tencent.mm.storage.f9（含 setMsgSource r3） */
        private const val MSG_INFO_CLASS = "com.tencent.mm.storage.f9"
        private const val ALNODE_REGEX_STRING = "(?s)<alnode[^>]*>.*?</alnode>"
        private const val TAG = "[Hchat:HiddenAtAll]"

        @Volatile private var installed = false
    }
}
