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
 * 用法：在聊天里发送 `#安全` 切换当前会话的安全消息模式，之后该会话发出的文本消息
 * 会带上 `<sec_msg_node>`（clip-len=0 等），接收方长按不显示复制、选择、转发等菜单项。
 * 再次发送 `#安全` 关闭。`#安全链` 切换「链接安全消息」模式（sec-ctrl-flag=1）。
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
        if (!featureBoolean(KEY_ENABLE, true)) return false
        val text = rawText.trim()
        if (text.isEmpty()) return false
        val talker = currentTalker()
        if (talker.isBlank()) {
            logError("安全消息：未取到当前会话 talker", null)
            return false
        }

        when (text) {
            COMMAND_SECURE -> {
                val on = secureTalkers[talker] != true
                if (on) secureTalkers[talker] = true else secureTalkers.remove(talker)
                linkTalkers.remove(talker)
                toast(context, if (on) "当前聊天已开启安全消息" else "当前聊天已关闭安全消息")
                log("切换安全消息 talker=$talker enabled=$on")
                return true
            }
            COMMAND_SECURE_LINK -> {
                val on = linkTalkers[talker] != true
                if (on) linkTalkers[talker] = true else linkTalkers.remove(talker)
                secureTalkers.remove(talker)
                toast(context, if (on) "当前聊天已开启链接安全消息" else "当前聊天已关闭链接安全消息")
                log("切换链接安全消息 talker=$talker enabled=$on")
                return true
            }
        }

        val link = linkTalkers[talker] == true
        val secure = link || secureTalkers[talker] == true
        if (!secure) return false

        val sent = sendSecure(talker, text, link)
        log("发送安全消息 talker=$talker link=$link sent=$sent len=${text.length}")
        toast(context, if (sent) "已发送安全消息" else "安全消息发送失败，请查看模块日志")
        return sent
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
        const val COMMAND_SECURE = "#安全"
        const val COMMAND_SECURE_LINK = "#安全链"
        private const val TAG = "[Hchat:SecureMsg]"
    }
}
