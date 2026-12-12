package h.Hchat.hooks.items.hiddenatall

import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookCallback
import h.Hchat.hooks.core.HookParam
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.utils.HLog
import h.Hchat.utils.KavaReflector
import java.lang.reflect.Constructor

/**
 * 在微信组包入口（NetSceneSendMsg 构造器）改写静默@全体消息。
 *
 * 为什么必须在这里：insertMessage 是入库时机，消息早已发出，改本地 msgsource 对网络包无效，
 * 而且微信会在发送环节把 msgsource 按自己的规则重排/裁剪（实测 atuserlist 被挪位、notifystyleflag 被删）。
 *
 * 这里只改三个入参：
 *   content      → type 57 的残缺引用 XML
 *   messageType  → 49（appmsg）
 *   sourceArgs   → HashMap{atuserlist, silence, sec_msg_node, membercount}
 * 微信随后自己把这些合并进 msgsource，签名也由它生成。
 */
class SilentAtSendHook {

    fun install(context: FeatureContext): Boolean {
        val dexFinder = runCatching { context.dexFinder() }.getOrNull()
        dexFinder?.resolveSendTextMsg()
        val ctor: Constructor<*>? = dexFinder?.sendTextMsgCtorObject ?: dexFinder?.sendTextMsgCtorLong
        if (ctor == null) {
            log("未定位到 NetSceneSendMsg 构造器，静默@改走入库注入")
            return false
        }
        log("构造器 Hook 目标 ${ctor.declaringClass?.name}(${ctor.parameterTypes.joinToString { it.simpleName }})")
        return runCatching {
            HookRegistry.get().hook(ctor, object : HookCallback {
                override fun before(param: HookParam) {
                    runCatching { rewrite(param) }.onFailure { logError("改写发送参数失败", it) }
                }
            })
            true
        }.getOrElse {
            logError("构造器 Hook 安装失败", it)
            false
        }
    }

    private fun rewrite(param: HookParam) {
        val args = param.args ?: return
        if (args.size < 5) return
        val talker = args[0] as? String ?: return
        val content = args[1] as? String ?: return
        val marker = SilentAtAllCommand.MARKER
        if (!content.startsWith(marker)) return
        if (!talker.endsWith("@chatroom")) {
            log("非群聊，忽略 talker=$talker")
            return
        }
        val body = content.removePrefix(marker).trim()
        if (body.isBlank()) {
            log("正文为空，放弃改写")
            return
        }
        val members = SilentAtAllCommand.groupMemberWxIds(talker)
        if (members.isEmpty()) {
            logError("群成员为空 talker=$talker", null)
            return
        }

        val xml = SilentAtAllCommand.buildQuoteXml(body)
        args[1] = xml
        args[2] = 49 // appmsg

        val source = (args[4] as? HashMap<*, *>)?.let { existing ->
            @Suppress("UNCHECKED_CAST")
            HashMap(existing as Map<String, String>)
        } ?: HashMap()
        source["atuserlist"] = members.joinToString(",")
        source["silence"] = "1"
        source["membercount"] = members.size.toString()
        source["sec_msg_node"] = "<uuid>" + SilentAtAllCommand.randomUuid() + "</uuid>"
        args[4] = source

        log(
            "已在组包入口改写 talker=$talker 人数=${members.size} " +
                "内容长度=${xml.length} sourceKeys=${source.keys} type=49"
        )
    }

    private fun log(message: String) = HLog.e("$TAG $message")

    private fun logError(message: String, error: Throwable?) = HLog.e("$TAG $message", error)

    companion object {
        private const val TAG = "[Hchat:SilentAtSend]"
    }
}
