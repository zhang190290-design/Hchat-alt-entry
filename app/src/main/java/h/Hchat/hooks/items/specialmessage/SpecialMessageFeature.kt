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
import java.util.concurrent.ConcurrentHashMap

/**
 * 安全消息。
 *
 * 开关：设置 → 实用 → 安全消息。开启后发出的文本消息带 `<sec_msg_node>`（clip-len=0 等），
 * 接收方长按不显示复制、选择、转发等菜单项。`#安全消息` 仍可在当前会话临时切链接模式
 * （sec-ctrl-flag=1）。发送失败会自动退回普通文本发送，避免丢消息。
 */
class SpecialMessageFeature : BaseFeature() {

    private val secureTalkers = ConcurrentHashMap<String, Boolean>()
    private val linkTalkers = ConcurrentHashMap<String, Boolean>()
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

    override fun onFeatureDestroy(context: FeatureContext) {
        secureTalkers.clear()
        linkTalkers.clear()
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
        val enabled = featureBoolean(KEY_ENABLE, DEFAULT_ENABLE)
        val text = rawText.trim()
        if (text.isEmpty()) return false
        val talker = currentTalker()
        if (talker.isBlank()) return false

        // 链接模式仍可用命令临时切换：只影响当前会话，不依赖设置页开关
        if (text == COMMAND_SECURE_LINK) {
            if (!enabled) {
                toast(context, "请先在设置里开启「安全消息」")
                return true
            }
            val on = linkTalkers[talker] != true
            if (on) linkTalkers[talker] = true else linkTalkers.remove(talker)
            toast(context, if (on) "当前聊天已开启链接安全消息" else "当前聊天已关闭链接安全消息")
            log("切换链接安全消息 talker=$talker enabled=$on")
            return true
        }
        if (text == COMMAND_SECURE) {
            toast(context, if (enabled) "安全消息已在设置里开启" else "请先在设置里开启「安全消息」")
            return true
        }

        if (!enabled) return false

        val link = linkTalkers[talker] == true
        val sent = sendSecure(talker, text, link)
        log("发送安全消息 talker=$talker link=$link sent=$sent len=${text.length}")
        if (!sent) {
            // 发送失败时不拦截，交回微信按普通文本发送，避免丢消息
            return false
        }
        toast(context, "已发送安全消息")
        return true
    }

    private fun sendSecure(talker: String, text: String, link: Boolean): Boolean {
        val api = WeChatApis.messages() ?: run {
            logError("安全消息：消息 API 未就绪", null)
            return false
        }
        val source = runCatching { SecureMsgSource.build(link) }.getOrElse {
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
        const val COMMAND_SECURE = "#安全"
        const val COMMAND_SECURE_LINK = "#安全消息"
        private const val TAG = "[Hchat:SecureMsg]"
    }
}
