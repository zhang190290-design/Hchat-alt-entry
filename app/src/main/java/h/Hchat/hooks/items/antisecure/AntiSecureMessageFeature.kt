package h.Hchat.hooks.items.antisecure

import h.Hchat.event.Events
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookCallback
import h.Hchat.hooks.core.HookParam
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.utils.HLog
import h.Hchat.utils.KavaReflector

/**
 * 反安全消息。
 *
 * 微信 8.0.80 的消息基类是 lm.d8，字段 G 存 msgsource 原文，parseBuff() 负责反序列化。
 * 开启后，在消息解析完成后把 msgsource 里的 <sec_msg_node> 剥掉，
 * 本机长按消息即可正常复制/选择/转发。
 */
class AntiSecureMessageFeature : BaseFeature() {

    override fun featureId(): String = ID

    override fun name(): String = "反安全消息"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(AntiSecureMessageSettingsProvider())
    }

    override fun onFeatureInstall(context: FeatureContext) {
        scheduleInstall(context)
        subscribe(Events.DexReady::class.java) { scheduleInstall(context) }
    }

    private fun scheduleInstall(context: FeatureContext) {
        DexInstallScheduler.schedule(ID, name()) { installHooks(context) }
    }

    private fun installHooks(context: FeatureContext): Boolean {
        val loader = runCatching { context.hostClassLoader() }.getOrNull() ?: return false
        val messageClass = KavaReflector.loadClass(MESSAGE_BASE_CLASS, loader)
        if (messageClass == null) {
            logError("反安全消息：未找到消息基类 $MESSAGE_BASE_CLASS", null)
            return false
        }
        val parseBuff = KavaReflector.findDeclaredMethod(messageClass, "parseBuff")
        if (parseBuff == null) {
            logError("反安全消息：未找到 parseBuff", null)
            return false
        }
        val sourceField = KavaReflector.findField(messageClass, "G")
        if (sourceField == null) {
            logError("反安全消息：未找到 msgsource 字段 G", null)
            return false
        }
        runCatching { HookRegistry.get().hook(parseBuff, object : HookCallback {
            override fun after(param: HookParam) {
                if (!featureBoolean(KEY_ENABLE, DEFAULT_ENABLE)) return
                val message = param.thisObject ?: return
                val source = runCatching { sourceField.get(message) as? String }.getOrNull()
                if (source.isNullOrEmpty() || !source.contains("sec_msg_node")) return
                val cleaned = runCatching { NODE_PATTERN.replace(source, "") }.getOrNull() ?: return
                if (cleaned == source) return
                runCatching { sourceField.set(message, cleaned) }
                    .onSuccess { log("移除安全节点 ${source.length} -> ${cleaned.length}") }
                    .onFailure { logError("移除安全节点失败", it) }
            }
        }) }.onFailure {
            logError("反安全消息：hook parseBuff 失败", it)
            return false
        }
        log("反安全消息已装载")
        return true
    }

    private fun log(message: String) {
        HLog.e("$TAG $message")
    }

    companion object {
        const val ID = "anti_secure_message"
        const val KEY_ENABLE = "anti_secure_message_enable"
        const val DEFAULT_ENABLE = false

        /** 8.0.80 消息基类；G 字段为 msgsource 原文。其他版本未验证。 */
        private const val MESSAGE_BASE_CLASS = "lm.d8"

        private val NODE_PATTERN = Regex(
            "<sec_msg_node\\b[^>]*>.*?</sec_msg_node\\s*>|<sec_msg_node\\b[^>]*/>",
            RegexOption.DOT_MATCHES_ALL
        )

        private const val TAG = "[Hchat:AntiSecureMsg]"
    }
}
