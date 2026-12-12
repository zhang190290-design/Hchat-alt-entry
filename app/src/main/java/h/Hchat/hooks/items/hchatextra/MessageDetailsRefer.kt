package h.Hchat.hooks.items.hchatextra

/**
 * Type 57 引用消息（refermsg）的只读解析。
 *
 * 设计取舍：
 * - 不做结构化反序列化，按文档顺序扫描子节点，未识别字段也一并列出；
 * - 同时保留 <refermsg> 原始片段，避免解析时丢字段；
 * - <content> 里的内层 XML 是转义存储的，反转义后单独暴露，供上层继续解析。
 */
internal data class ReferField(val name: String, val value: String)

internal data class ReferInfo(
    val rawXml: String,
    val fields: List<ReferField>,
    val innerXml: String,
    val svrid: Long,
    val fromUsr: String,
    val chatUsr: String,
    val displayName: String,
    val createTime: Long
)

internal object MessageDetailsRefer {

    private val WHOLE_NODE = Regex(
        "<refermsg\\b[^>]*>.*?</refermsg\\s*>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )

    private val CHILD_PAIR = Regex(
        "<([A-Za-z0-9_:\\-]+)\\b[^>]*>(.*?)</\\1\\s*>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )

    private val CHILD_SELF_CLOSING = Regex(
        "<([A-Za-z0-9_:\\-]+)\\b[^>]*/>",
        RegexOption.IGNORE_CASE
    )

    fun parse(content: String?): ReferInfo? {
        val raw = content.orEmpty()
        if (raw.isBlank()) return null
        if (!raw.contains("refermsg", ignoreCase = true)) return null
        val node = WHOLE_NODE.find(raw)?.value ?: return null
        val openingEnd = node.indexOf('>')
        if (openingEnd < 0) return null
        val closingStart = node.lastIndexOf("</refermsg", ignoreCase = true)
        val inner = if (closingStart > openingEnd) node.substring(openingEnd + 1, closingStart) else ""

        val fields = ArrayList<ReferField>()
        for (match in CHILD_PAIR.findAll(inner)) {
            val name = match.groupValues[1]
            if (name.equals("refermsg", ignoreCase = true)) continue
            fields += ReferField(name, unescape(match.groupValues[2]).trim())
        }
        for (match in CHILD_SELF_CLOSING.findAll(inner)) {
            val name = match.groupValues[1]
            if (fields.any { it.name.equals(name, ignoreCase = true) }) continue
            fields += ReferField(name, "")
        }

        fun valueOf(name: String): String =
            fields.firstOrNull { it.name.equals(name, ignoreCase = true) }?.value.orEmpty()

        val innerXml = valueOf("content")
        return ReferInfo(
            rawXml = node,
            fields = fields,
            innerXml = innerXml,
            svrid = valueOf("svrid").toLongOrNull() ?: 0L,
            fromUsr = valueOf("fromusr"),
            chatUsr = valueOf("chatusr"),
            displayName = valueOf("displayname"),
            createTime = valueOf("createtime").toLongOrNull() ?: 0L
        )
    }

    fun unescape(value: String): String {
        if (value.isEmpty()) return value
        return value
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&amp;", "&")
    }
}
