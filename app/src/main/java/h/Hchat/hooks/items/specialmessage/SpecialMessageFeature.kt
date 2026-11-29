package h.Hchat.hooks.items.specialmessage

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

/**
 * 安全消息。
 *
 * 设置 → 实用 → 增强 → 安全消息（总开关），或聊天里发 `#安全` 切换（与设置页读写同一配置键）。
 * 开启后发出的文本消息带 `<sec_msg_node>`（clip-len=0 等），接收方长按不显示复制、选择、转发。
 * 发送失败会自动退回微信普通文本发送，避免丢消息。
 */
class SpecialMessageFeature : BaseFeature() {

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun featureId(): String = ID

    override fun name(): String = "安全消息"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(SpecialMessageSettingsProvider())
    }

    override fun onFeatureInstall(context: FeatureContext) {
        trackSubscription(
            ScriptSendButtonHook.registerHandler(ID) { text -> handleSendButton(context, text) }
        )
        scheduleSendButtonHook(context)
        subscribe(Events.DexReady::class.java) {
            scheduleSendButtonHook(context)
        }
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

    private fun handleSendButton(context: FeatureContext, rawText: String): Boolean {
        val text = rawText.trim()
        if (text.isEmpty()) return false

        // #安全：切换总开关，与设置页 Switch 读写同一个键
        if (text == COMMAND) {
            val sp = runCatching { ConfigStore(context.hostContext()).getFeaturePrefs(ID) }.getOrNull()
            if (sp == null) {
                logError("安全消息：取配置失败", null)
                return true
            }
            val next = !sp.getBoolean(KEY_ENABLE, DEFAULT_ENABLE)
            sp.edit().putBoolean(KEY_ENABLE, next).apply()
            toast(context, if (next) "安全消息已开启" else "安全消息已关闭")
            log("$COMMAND enabled=$next")
            return true
        }

        if (!featureBoolean(KEY_ENABLE, DEFAULT_ENABLE)) return false

        val talker = currentTalker()
        if (talker.isBlank()) {
            logError("安全消息：未取到当前会话 talker", null)
            return false
        }
        val sent = sendSecure(talker, text)
        log("发送安全消息 talker=$talker sent=$sent len=${text.length}")
        if (!sent) {
            // 发送失败不拦截，交回微信按普通文本发送，避免丢消息
            return false
        }
        toast(context, "已发送安全消息")
        return true
    }

    private fun sendSecure(talker: String, text: String): Boolean {
        val api = WeChatApis.messages() ?: run {
            logError("安全消息：消息 API 未就绪", null)
            return false
        }
        val source = runCatching { SecureMsgSource.build() }.getOrElse {
            logError("安全消息：节点构造失败", it)
            return false
        }
        return runCatching { api.sendTextWithMsgSource(talker, text, source) }
            .getOrElse {
                logError("安全消息：发送异常 talker=$talker", it)
                false
            }
    }

    private fun currentTalker(): String =
        runCatching { WeChatApis.chatPage()?.currentTalker().orEmpty().trim() }.getOrDefault("")

    private fun toast(context: FeatureContext, message: String) {
        runCatching {
            val host = context.hostContext()
            mainHandler.post { Toast.makeText(host, message, Toast.LENGTH_SHORT).show() }
        }
    }

    private fun log(message: String) {
        h.Hchat.utils.HLog.e("$TAG $message")
    }

    companion object {
        const val ID = "special_message"
        const val KEY_ENABLE = "special_message_enable"
        const val DEFAULT_ENABLE = false
        const val COMMAND = "#安全"
        private const val TAG = "[Hchat:SecureMsg]"
    }
}
