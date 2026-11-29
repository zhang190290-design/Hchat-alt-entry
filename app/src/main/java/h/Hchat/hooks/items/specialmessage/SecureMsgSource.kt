package h.Hchat.hooks.items.specialmessage

/**
 * 安全消息的 msgsource 节点构造。
 *
 * 微信侧字段语义（8.0.80 已确认存在）：
 * - clip-len=0：接收方无法复制/选择正文
 * - bubble-type=2：气泡形态
 * - sec-ctrl-flag 留空：普通安全消息（链接模式已验证无额外效果，已移除）
 */
internal object SecureMsgSource {

    /**
     * 生成 sec_msg_node 的内部字段串（不含 <sec_msg_node> 外壳）。
     * 发送时作为 HashMap 的 value，键名 sec_msg_node 由微信合并进 <msgsource>。
     */
    fun build(): String =
        "<sfn>1</sfn><show-h5><![CDATA[]]></show-h5>" +
            "<clip-len>0</clip-len><share-tip-url><![CDATA[]]></share-tip-url>" +
            "<sec-ctrl-flag><![CDATA[]]></sec-ctrl-flag><fold-reduce>0</fold-reduce>" +
            "<media-to-emoji>0</media-to-emoji><block-range>0</block-range>" +
            "<bubble-type>2</bubble-type><preview-type>0</preview-type>" +
            "<url-click-type>0</url-click-type>"
}
