package h.Hchat.hooks.items.readreceipt

import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import h.Hchat.event.Events
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookCallback
import h.Hchat.hooks.core.HookParam
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.utils.HLog
import h.Hchat.utils.KavaReflector
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 已读计数显示。
 *
 * 自己发出的追踪消息（msgsource 里带 /pixel?wxId&id 的引用卡片）在绑定到聊天列表时，
 * 查一次服务器 /count，把「已读 N 人」追加到该条消息的时间行（holder 的 timeTV）。
 *
 * 只在本地渲染，不随消息发出；行被复用时按 tag 还原原生时间文案。
 */
class ReadReceiptDisplayFeature : BaseFeature() {

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 每条追踪消息的已读计数缓存：id -> count。 */
    private val counts = ConcurrentHashMap<String, Int>()
    /** 正在查询中的 id，避免同一行反复刷新时并发多次请求。 */
    private val inflight = ConcurrentHashMap.newKeySet<String>()
    /** 每个 timeTV 的原生文案，行复用时按它还原。 */
    private val nativeTexts = WeakHashMap<TextView, String>()
    /** timeTV 当前代表的消息 id，防止异步回写打到被复用的行上。 */
    private val boundIds = WeakHashMap<TextView, String>()

    override fun featureId(): String = ID

    override fun name(): String = "已读计数显示"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(ReadReceiptDisplaySettingsProvider())
    }

    override fun onFeatureInstall(context: FeatureContext) {
        scheduleInstall(context)
        subscribe(Events.DexReady::class.java) { scheduleInstall(context) }
    }

    private fun scheduleInstall(context: FeatureContext) {
        DexInstallScheduler.schedule(ID, name()) { installHooks(context) }
    }

    private fun installHooks(context: FeatureContext): Boolean {
        if (installed) return true
        val bind = locateBindMethod(context)
        if (bind == null) {
            logError("未定位到 onBindView，计数显示不生效", null)
            return false
        }
        return runCatching {
            HookRegistry.get().hook(bind, object : HookCallback {
                override fun after(param: HookParam) {
                    if (!featureBoolean(KEY_ENABLE, DEFAULT_ENABLE)) return
                    val args = param.args ?: return

                    // holder 不一定在 args[0]：遍历参数，找带 timeTV 字段的对象
                    var timeView: TextView? = null
                    for (index in args.indices) {
                        val candidate = args[index] ?: continue
                        val tv = findTimeView(candidate)
                        if (tv != null) {
                            timeView = tv
                            if (index > 0) logOnce("holder 实际在 args[$index]: ${candidate.javaClass.simpleName}")
                            break
                        }
                    }
                    if (timeView == null) {
                        logOnce(
                            "找不到 timeTV args=" + args.joinToString { it?.javaClass?.simpleName ?: "null" } +
                                " arg0Views=" + describeViewFields(args.firstOrNull()) +
                                " arg0Tag=" + describeTag(args.firstOrNull())
                        )
                        return
                    }
                    val message = resolveMessage(param) ?: run {
                        logOnce("hook 命中但取不到消息对象 args=" + args.joinToString { it?.javaClass?.simpleName ?: "null" })
                        return
                    }
                    if (readInt(message, "field_isSend") != 1) return

                    // 优先按 msgSvrId 匹配本地记录（不依赖 content 是否被微信改写）
                    val svrid = readLong(message, "field_msgSvrId")
                    val bySvrId = if (svrid > 0L) lookupBySvrId(context, svrid) else null
                    val matched = bySvrId ?: run {
                        val content = readString(message, "field_content") + readString(message, "field_msgSource")
                        val m = PIXEL_REGEX.find(content)
                        if (m == null) {
                            logOnce("未匹配追踪消息 svrid=$svrid content=${content.take(60)}")
                            restoreNative(timeView)
                            return
                        }
                        m.groupValues[1].lowercase() to lookupEndpoint(context, m.groupValues[1].lowercase())
                    }
                    val id = matched.first
                    val endpoint = matched.second
                    if (endpoint.isNullOrBlank()) {
                        logOnce("匹配到追踪消息但找不到 endpoint id=${id.take(12)}… (记录里没有这个 id)")
                        return
                    }
                    stamp(timeView, id)
                    counts[id]?.let { render(timeView, it) }
                    refresh(endpoint, id, timeView)
                }
            })
            installed = true
            log("已读计数显示已装载 ${bind.declaringClass?.name}#${bind.name}")
            true
        }.getOrElse {
            logError("hook 消息绑定失败", it)
            false
        }
    }

    // ================= 定位与取值 =================

    private fun locateBindMethod(context: FeatureContext): java.lang.reflect.Method? =
        runCatching {
            val dexKit = context.dexKitBridge()
            val loader = context.hostClassLoader()
            val find = org.luckypray.dexkit.query.FindMethod()
            find.matcher(org.luckypray.dexkit.query.matchers.MethodMatcher().apply {
                usingStrings(listOf("MicroMsg.MvvmChattingItem", "[onBindView]"))
            })
            val candidates = dexKit.findMethod(find)
                .asSequence()
                .mapNotNull { data -> runCatching { data.getMethodInstance(loader) }.getOrNull() }
                .toList()
            log("onBindView 候选 ${candidates.size} 个: " +
                candidates.joinToString { it.declaringClass?.simpleName + "#" + it.name + "(" + it.parameterCount + ")" })
            val picked = candidates.firstOrNull(::isBindCandidate)
            if (picked != null) {
                log("选中签名 " + picked.declaringClass?.simpleName + "#" + picked.name +
                    "(" + picked.parameterTypes.joinToString { it.simpleName } + ")")
            }
            picked
        }.getOrElse {
            logError("定位 onBindView 异常", it)
            null
        }

    /** 与 ChatTimeStyleFeature 一致：六参、首参是 ViewHolder、末参是 List。 */
    private fun isBindCandidate(method: java.lang.reflect.Method): Boolean {
        val types = method.parameterTypes
        return method.returnType == Void.TYPE &&
            types.size == 6 &&
            isLikelyViewHolderClass(types[0]) &&
            !types[1].isPrimitive &&
            types[2] == Integer.TYPE &&
            types[3] == Integer.TYPE &&
            types[4] == java.lang.Boolean.TYPE &&
            java.util.List::class.java.isAssignableFrom(types[5])
    }

    private fun isLikelyViewHolderClass(clazz: Class<*>): Boolean {
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            if (KavaReflector.declaredFields(current).any { View::class.java.isAssignableFrom(it.type) }) return true
            current = current.superclass
        }
        return false
    }

    private fun findTimeViewOfType(holderClass: Class<*>): java.lang.reflect.Field? {
        var current: Class<*>? = holderClass
        while (current != null && current != Any::class.java) {
            val field = KavaReflector.declaredFields(current).firstOrNull {
                it.name == "timeTV" && TextView::class.java.isAssignableFrom(it.type)
            }
            if (field != null) return field
            current = current.superclass
        }
        return null
    }

    /**
     * 取时间行：
     * 1) holder 自身/父类有 timeTV 字段；
     * 2) holder 的 View 字段（itemView 等）上，tag 对象里有 timeTV（微信原生做法）；
     * 3) 最后在 View 树里找带时间样式的 TextView。
     */
    private fun findTimeView(holder: Any): TextView? {
        findTimeViewOfType(holder.javaClass)?.let {
            KavaReflector.readField(it, holder) as? TextView
        }?.let { return it }

        val rootView = findRootView(holder)
        if (rootView != null) {
            val tag = rootView.tag
            if (tag != null) {
                findTimeViewOfType(tag.javaClass)?.let {
                    KavaReflector.readField(it, tag) as? TextView
                }?.let { return it }
            }
        }
        return null
    }

    private fun findRootView(holder: Any): View? {
        var current: Class<*>? = holder.javaClass
        while (current != null && current != Any::class.java) {
            KavaReflector.declaredFields(current).forEach { field ->
                if (View::class.java.isAssignableFrom(field.type)) {
                    val value = KavaReflector.readField(field, holder)
                    if (value is View) return value
                }
            }
            current = current.superclass
        }
        if (holder is View) return holder
        return null
    }

    /** onBindView 的第二个参数通常就是当前行的消息对象；取不到时退化为第一个非基础类型参数。 */
    private fun resolveMessage(param: HookParam): Any? {
        val args = param.args ?: return null
        for (index in 1 until args.size) {
            val value = args[index] ?: continue
            if (readString(value, "field_content").isNotEmpty() || readString(value, "field_msgSource").isNotEmpty()) {
                return value
            }
        }
        return null
    }

    private fun readString(target: Any, name: String): String {
        val value = KavaReflector.readField(target, name) ?: return ""
        return value as? String ?: ""
    }

    /** 诊断：列出对象及父类里的 View 类型字段名与 tag 类名。 */
    private fun describeViewFields(target: Any?): String {
        if (target == null) return "null"
        val names = mutableListOf<String>()
        var current: Class<*>? = target.javaClass
        while (current != null && current != Any::class.java && names.size < 8) {
            KavaReflector.declaredFields(current).forEach { field ->
                if (View::class.java.isAssignableFrom(field.type)) {
                    names += current!!.simpleName + "." + field.name
                }
            }
            current = current.superclass
        }
        return if (names.isEmpty()) "(无 View 字段)" else names.joinToString(",")
    }

    private fun describeTag(target: Any?): String {
        val view = target?.let { if (it is View) it else runCatching { findRootView(it) }.getOrNull() } ?: return "无View"
        val tag = view.tag ?: return "tag=null"
        return tag.javaClass.simpleName + "/" + describeTextFields(tag)
    }

    /** 诊断用：列出对象及父类里所有 TextView 类型字段名，最多 12 个。 */
    private fun describeTextFields(target: Any?): String {
        if (target == null) return "null"
        val names = mutableListOf<String>()
        var current: Class<*>? = target.javaClass
        while (current != null && current != Any::class.java && names.size < 12) {
            KavaReflector.declaredFields(current).forEach { field ->
                if (TextView::class.java.isAssignableFrom(field.type)) {
                    names += current!!.simpleName + "." + field.name
                }
            }
            current = current.superclass
        }
        return if (names.isEmpty()) "(无 TextView 字段)" else names.joinToString(",")
    }

    private fun readLong(target: Any, name: String): Long {
        val value = KavaReflector.readField(target, name) ?: return 0L
        return (value as? Number)?.toLong() ?: 0L
    }

    private val loggedOnce = ConcurrentHashMap.newKeySet<String>()
    private fun logOnce(message: String) {
        if (loggedOnce.size > 40 || !loggedOnce.add(message)) return
        log(message)
    }

    /** 记录值格式 endpoint|svrid，按 svrid 反查。 */
    private fun lookupBySvrId(context: FeatureContext, svrid: Long): Pair<String, String?>? = runCatching {
        val raw = context.configStore().getFeaturePrefs(ReadReceiptFeature.ID)
            .getString(ReadReceiptFeature.KEY_RECORDS, "").orEmpty()
        if (raw.isBlank()) return null
        val json = JSONObject(raw)
        json.keys().forEach { key ->
            val value = json.optString(key)
            val parts = value.split("|")
            if (parts.size >= 2 && parts[1] == svrid.toString()) return key to parts[0]
        }
        null
    }.getOrNull()

    private fun readInt(target: Any, name: String): Int {
        val value = KavaReflector.readField(target, name) ?: return -1
        return (value as? Number)?.toInt() ?: -1
    }

    // ================= 渲染 =================

    private fun stamp(timeView: TextView, id: String) {
        val previous = boundIds[timeView]
        if (previous != id) {
            nativeTexts[timeView] = timeView.text?.toString().orEmpty()
            boundIds[timeView] = id
        } else if (nativeTexts[timeView] == null) {
            nativeTexts[timeView] = timeView.text?.toString().orEmpty()
        }
    }

    private fun render(timeView: TextView, count: Int) {
        val native = nativeTexts[timeView] ?: timeView.text?.toString().orEmpty()
        if (nativeTexts[timeView] == null) nativeTexts[timeView] = native
        val text = "$native | 已读 $count 人"
        if (timeView.text?.toString() != text) timeView.text = text
    }

    private fun restoreNative(timeView: TextView) {
        val native = nativeTexts.remove(timeView) ?: return
        boundIds.remove(timeView)
        if (timeView.text?.toString() != native) timeView.text = native
    }

    // ================= 查询 =================

    private fun refresh(endpoint: String, id: String, timeView: TextView) {
        if (counts.containsKey(id) || !inflight.add(id)) return
        val ref = WeakReference(timeView)
        Thread({
            val count = runCatching {
                val url = "$endpoint/count?wxId=&id=$id"
                client.newCall(Request.Builder().url(url).get().build()).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    val body = response.body?.string().orEmpty()
                    JSONObject(body).optInt("count", -1).takeIf { it >= 0 }
                }
            }.getOrNull()
            inflight.remove(id)
            if (count == null) {
                logOnce("count 查询失败 endpoint=$endpoint id=${id.take(12)}…")
                return@Thread
            }
            counts[id] = count
            mainHandler.post {
                val view = ref.get() ?: return@post
                if (boundIds[view] != id) return@post
                render(view, count)
                log("已读计数更新 id=${id.take(12)}… count=$count")
            }
        }, "HchatReadCount").start()
    }

    private fun lookupEndpoint(context: FeatureContext, id: String): String? = runCatching {
        val sp = context.configStore().getFeaturePrefs(ReadReceiptFeature.ID)
        val raw = sp.getString(ReadReceiptFeature.KEY_RECORDS, "").orEmpty()
        if (raw.isBlank()) return null
        JSONObject(raw).optString(id).takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun log(message: String) {
        HLog.e("$TAG $message")
    }

    companion object {
        const val ID = "read_receipt_display"
        const val KEY_ENABLE = "read_receipt_display_enable"
        const val DEFAULT_ENABLE = true

        private val PIXEL_REGEX = Regex("""/pixel\?wxId=[^&"<\s]*(?:&amp;|&)id=([0-9a-fA-F]{64})""")
        private const val TAG = "[Hchat:ReadCount]"

        @Volatile private var installed = false
    }
}
