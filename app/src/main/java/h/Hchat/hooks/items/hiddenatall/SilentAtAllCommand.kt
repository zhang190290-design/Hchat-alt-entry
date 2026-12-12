package h.Hchat.hooks.items.hiddenatall

import h.Hchat.hooks.api.core.WeChatApis
import java.util.UUID

/**
 * 静默@全体的共用素材：指令前缀、引用 XML、群成员读取、UUID。
 * 供组包入口改写（SilentAtSendHook）与入库注入兜底（HiddenAtAllFeature）共用。
 */
internal object SilentAtAllCommand {

    /** 输入框里触发改写的标记，带尾空格。 */
    const val MARKER = "#静默艾特 "

    const val MAX_AT_USERS = 200

    fun buildQuoteXml(body: String): String {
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

    fun randomUuid(): String = UUID.randomUUID().toString().replace("-", "") + "_"

    fun groupMemberWxIds(talker: String): List<String> {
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
}
