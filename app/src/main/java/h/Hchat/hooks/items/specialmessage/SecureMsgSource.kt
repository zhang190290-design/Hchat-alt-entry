package h.Hchat.hooks.items.specialmessage

/**
 * 安全消息的 msgsource 节点构造。
 *
 * 微信侧字段语义（8.0.80 已确认存在）：
 * - clip-len=0：接收方无法复制/选择正文
 * - bubble-type=2：气泡形态
 * - sec-ctrl-flag：链接模式置 1，否则空
 */
internal object SecureMsgSource {

    private val safetyNodePattern = Regex(
        "<sec_msg_node\\b[^>]*>.*?</sec_msg_node\\s*>|<sec_msg_node\\b[^>]*/>",
        RegexOption.DOT_MATCHES_ALL
    )

    private val policyFields = listOf(
        "sfn", "show-h5", "clip-len", "share-tip-url", "sec-ctrl-flag",
        "fold-reduce", "media-to-emoji", "block-range", "bubble-type",
        "preview-type", "url-click-type"
    )

    private val policyFieldPatterns = policyFields.map { field ->
        Regex("<$field\\b[^>]*>.*?</$field\\s*>|<$field\\b[^>]*/>", RegexOption.DOT_MATCHES_ALL)
    }

    /**
     * 生成 sec_msg_node 的内部字段串（不含 <sec_msg_node> 外壳）。
     * 发送时作为 HashMap 的 value，键名 sec_msg_node 由微信合并进 <msgsource>。
     */
    fun build(link: Boolean): String = nodeInner(link)

    private fun nodeInner(link: Boolean): String {
        val flag = if (link) "1" else ""
        val preview = if (link) 1 else 0
        return "<sfn>1</sfn><show-h5><![CDATA[]]></show-h5>" +
            "<clip-len>0</clip-len><share-tip-url><![CDATA[]]></share-tip-url>" +
            "<sec-ctrl-flag><![CDATA[$flag]]></sec-ctrl-flag><fold-reduce>0</fold-reduce>" +
            "<media-to-emoji>0</media-to-emoji><block-range>0</block-range>" +
            "<bubble-type>2</bubble-type><preview-type>$preview</preview-type>" +
            "<url-click-type>$preview</url-click-type>"
    }

    internal fun appendNode(source: String, link: Boolean): String {
        val flag = if (link) "1" else ""
        val preview = if (link) 1 else 0
        val node = "<sec_msg_node><sfn>1</sfn><show-h5><![CDATA[]]></show-h5>" +
            "<clip-len>0</clip-len><share-tip-url><![CDATA[]]></share-tip-url>" +
            "<sec-ctrl-flag><![CDATA[$flag]]></sec-ctrl-flag><fold-reduce>0</fold-reduce>" +
            "<media-to-emoji>0</media-to-emoji><block-range>0</block-range>" +
            "<bubble-type>2</bubble-type><preview-type>$preview</preview-type>" +
            "<url-click-type>$preview</url-click-type></sec_msg_node>"
        if (source.isBlank()) return "<msgsource>$node</msgsource>"

        val existing = safetyNodePattern.find(source)
        if (existing != null) {
            val raw = existing.value
            val opening = raw.substringBefore('>') + ">"
            var preserved = if (opening.endsWith("/>")) "" else raw.substringAfter('>').substringBeforeLast("</sec_msg_node")
            policyFieldPatterns.forEach { pattern ->
                preserved = preserved.replace(pattern, "")
            }
            val policy = node.removePrefix("<sec_msg_node>").removeSuffix("</sec_msg_node>")
            val merged = opening.removeSuffix("/>").let { if (opening.endsWith("/>")) "$it>" else it } +
                preserved + policy + "</sec_msg_node>"
            return source.replaceRange(existing.range, merged)
        }
        val close = source.indexOf("</msgsource>")
        return if (close >= 0) source.substring(0, close) + node + source.substring(close)
        else "<msgsource>$source$node</msgsource>"
    }
}
