package h.Hchat.hooks.items.hiddenatall

import android.app.Activity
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
import h.Hchat.ui.miuix.VoiceForwardMiuixDialog
import h.Hchat.utils.HLog
import h.Hchat.utils.KavaReflector
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.MethodMatcher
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
        val silent: Boolean = false
    )

    @Volatile
    private var pending: PendingAt? = null

    @Volatile
    private var sendHookInstalled: Boolean = false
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
            val insertOk = installInsertHook(context)
            // 组包入口改写：这是静默@真正生效的路径，insertMessage 只作为兜底保留
            val sendOk = sendHookInstalled || SilentAtSendHook().install(context).also {
                sendHookInstalled = it
            }
            insertOk || sendOk
        }
    }

    // ================= 指令入口 =================

    private fun handleCommand(context: FeatureContext, rawText: String): Boolean {
        if (!featureBoolean(KEY_ENABLE, DEFAULT_ENABLE)) return false
        val text = rawText.trim()
        if (text.startsWith(SILENT_COMMAND)) {
            // 组包入口 hook 已装：放行原始文本，交给 NetSceneSendMsg 构造器改写
            if (sendHookInstalled) {
                log("组包入口 hook 生效，放行静默艾特原文")
                return false
            }
            return handleSilentAtAll(context, text.removePrefix(SILENT_COMMAND).trim())
        }
        if (text != COMMAND) return false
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
        showMemberPicker(context, talker, wxids)
        return true
    }

    /**
     * 弹出成员选择：第一行「全部成员」，下面逐个群成员，顶部可搜索。
     * 每次发送都要选一次，不记忆上次的选择。
     */
    private fun showMemberPicker(context: FeatureContext, talker: String, allWxIds: List<String>) {
        val activity = runCatching {
            WeChatApis.currentActivity()?.currentActivity() as? Activity
        }.getOrNull()
        if (activity == null) {
            toast(context, "当前不在聊天页，无法选择成员")
            logError("选择成员失败：拿不到 Activity", null)
            return
        }
        val chatroomApi = runCatching { WeChatApis.chatrooms() }.getOrNull()
        val contacts = buildList {
            add(
                VoiceForwardMiuixDialog.ContactItem(
                    id = ALL_MEMBER_ID,
                    label = "全部成员（${allWxIds.size}人）",
                    group = false,
                    labels = listOf("全部", "所有人"),
                    searchAliases = listOf("all", "全部", "所有人")
                )
            )
            allWxIds.forEach { wxid ->
                val name = runCatching { chatroomApi?.getMemberDisplayName(talker, wxid) }
                    .getOrNull()?.takeIf { it.isNotBlank() } ?: wxid
                val roomName = runCatching { chatroomApi?.getRoomDisplayName(talker, wxid) }
                    .getOrNull()?.takeIf { it.isNotBlank() && it != name }
                add(
                    VoiceForwardMiuixDialog.ContactItem(
                        id = wxid,
                        label = name,
                        group = false,
                        searchAliases = listOfNotNull(wxid, roomName)
                    )
                )
            }
        }
        VoiceForwardMiuixDialog.showContacts(
            activity = activity,
            contacts = contacts,
            title = "选择要提醒的成员",
            confirmText = "确定",
            showGroupFilter = false,
            allowEmpty = false,
            onConfirm = { selected ->
                val picked = if (selected.any { it.id == ALL_MEMBER_ID }) {
                    allWxIds
                } else {
                    selected.map { it.id }.filter { it != ALL_MEMBER_ID }
                }
                if (picked.isEmpty()) {
                    toast(context, "没有选择成员")
                    return@showContacts
                }
                pending = PendingAt(talker, picked.joinToString(","), System.currentTimeMillis() + PENDING_TTL_MS)
                toast(context, "下一条消息将隐蔽@${picked.size}人，仅生效一条")
                log("已选择成员 talker=$talker 人数=${picked.size}")
            },
            onDismiss = { log("成员选择已取消 talker=$talker") }
        )
    }

    /**
     * 静默安全@全体 + 残缺引用：
     * 一条 type 57 的引用消息，refermsg 只有 displayname（渲染成占位引用框），
     * 入库时注入 atuserlist / silence=1 / sec_msg_node / membercount。
     */
    private fun handleSilentAtAll(context: FeatureContext, body: String): Boolean {
        val talker = currentTalker()
        if (!talker.endsWith("@chatroom")) {
            toast(context, "静默艾特只能在群聊使用")
            log("非群聊，忽略 talker=$talker")
            return true
        }
        if (body.isBlank()) {
            toast(context, "用法：$SILENT_COMMAND 消息内容")
            return true
        }
        val wxids = groupMemberWxIds(talker)
        if (wxids.isEmpty()) {
            toast(context, "群成员读取失败，请稍后重试")
            logError("群成员为空 talker=$talker", null)
            return true
        }
        val xml = buildSilentQuoteXml(body)
        pending = PendingAt(
            talker = talker,
            wxids = wxids.joinToString(","),
            expireAt = System.currentTimeMillis() + PENDING_TTL_MS,
            silent = true
        )
        val sent = runCatching { WeChatApis.messages()?.sendXml(talker, xml) }.getOrNull() == true
        if (sent) {
            toast(context, "已发送静默@${wxids.size}人（残缺引用）")
            log("静默艾特已发送 talker=$talker 人数=${wxids.size} 正文长度=${body.length}")
        } else {
            pending = null
            toast(context, "发送失败")
            logError("静默艾特发送失败 talker=$talker", null)
        }
        return true
    }

    private fun buildSilentQuoteXml(body: String): String {
        val title = body
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
        return "<msg><appmsg appid=\"\" sdkver=\"0\">" +
            "<title>" + title + "</title>" +
            "<action>view</action>" +
            "<type>57</type>" +
            "<refermsg><displayname>微信用户</displayname></refermsg>" +
            "</appmsg></msg>"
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
                    val typeCode = readIntField(message, "field_type")
                    pending = null
                    injectAtUserList(message, item, mergeNode)
                    log("注入完成 type=$typeCode talker=${item.talker}")
                }
            })
        }.onFailure {
            logError("hook 入库方法失败", it)
            return false
        }
        return true
    }

    private fun injectAtUserList(message: Any, item: PendingAt, mergeNode: Method?) {
        // 静默模式：整体重写 msgsource，字段顺序与参照消息完全一致
        // （mergeNode 会重排节点，把 atuserlist 挪到最后，所以这里走字段直写）
        if (item.silent) {
            val count = item.wxids.split(',').count { it.isNotBlank() }
            val source = "<msgsource>" +
                "<atuserlist><![CDATA[" + item.wxids + "]]></atuserlist>" +
                "<sec_msg_node><uuid>" + silentUuid() + "</uuid>" +
                "<risk-file-flag /><risk-file-md5-list /></sec_msg_node>" +
                "<silence>1</silence>" +
                "<membercount>" + count + "</membercount>" +
                "<notifystyleflag>1</notifystyleflag>" +
                "<signature>" + silentSignature() + "</signature>" +
                "</msgsource>"
            val field = runCatching { KavaReflector.findFieldRecursive(message.javaClass, "G") }.getOrNull()
            if (field == null) {
                logError("静默注入失败：未找到 msgsource 字段", null)
                return
            }
            runCatching { field.set(message, source) }
                .onSuccess { log("静默 msgsource 已写入 人数=$count 长度=${source.length}") }
                .onFailure { logError("静默 msgsource 写入失败", it) }
            return
        }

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

    /** 模仿参照消息的签名格式：N0_V1_<随机8位>|v1_<随机8位>。 */
    private fun silentSignature(): String {
        val chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        fun rand(n: Int) = (1..n).map { chars.random() }.joinToString("")
        return "N0_V1_" + rand(8) + "|v1_" + rand(8)
    }

    private fun silentUuid(): String =
        java.util.UUID.randomUUID().toString().replace("-", "") + "_"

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
        const val SILENT_COMMAND = "#静默艾特"
        const val MAX_AT_USERS = 200
        /** 选择页里「全部成员」这一行的虚拟 id。 */
        private const val ALL_MEMBER_ID = "__hchat_at_all__"
        private const val PENDING_TTL_MS = 60_000L
        private const val INSERT_LOG_STRING = "Error insert message msg:%s talker:%s"
        private const val ALNODE_REGEX_STRING = "(?s)<alnode[^>]*>.*?</alnode>"
        private const val TAG = "[Hchat:HiddenAtAll]"
    }
}
