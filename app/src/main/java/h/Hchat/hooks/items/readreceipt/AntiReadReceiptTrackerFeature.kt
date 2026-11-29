package h.Hchat.hooks.items.readreceipt

import android.widget.ImageView
import h.Hchat.event.Events
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookCallback
import h.Hchat.hooks.core.HookParam
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.utils.HLog
import h.Hchat.utils.KavaReflector
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.MethodMatcher

/**
 * 反已读追踪。
 *
 * 别人用「像素式已读回执」发来的卡片，会把视频号缩略图指向 /pixel 结尾的追踪地址；
 * 客户端一加载这张图，对方服务器就记到你头上了。这里在视频号图片加载入口拦掉这类请求，
 * 不加载 = 不发请求 = 服务器记不到。
 *
 * 只拦 path 以 /pixel 结尾的地址，不禁用其它图片加载。
 */
class AntiReadReceiptTrackerFeature : BaseFeature() {

    override fun featureId(): String = ID

    override fun name(): String = "反已读追踪"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(AntiReadReceiptTrackerSettingsProvider())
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
        val dexKit = runCatching { context.dexKitBridge() }.getOrNull() ?: return false
        val loader = runCatching { context.hostClassLoader() }.getOrNull() ?: return false
        val method = locateLoadImage(dexKit, loader)
        if (method == null) {
            logError("未定位到视频号图片加载入口（FinderLoaderApi / #loadImage url=）", null)
            return false
        }
        return runCatching {
            HookRegistry.get().hook(method, object : HookCallback {
                override fun before(param: HookParam) {
                    if (!featureBoolean(KEY_ENABLE, DEFAULT_ENABLE)) return
                    val url = param.args?.getOrNull(0) as? String ?: return
                    if (!isTrackingPath(url)) return
                    param.result = null
                    log("已拦截追踪像素 ${url.take(96)}")
                }
            })
            installed = true
            log("反已读追踪已装载 ${method.declaringClass?.name}#${method.name}")
            true
        }.getOrElse {
            logError("hook 视频号图片加载入口失败", it)
            false
        }
    }

    /** 只认 path 以 /pixel 结尾；query 里带 wxId/id 的也一并覆盖。 */
    private fun isTrackingPath(url: String): Boolean {
        if (url.isBlank()) return false
        val path = runCatching { java.net.URI(url).path }.getOrNull().orEmpty()
        if (path.endsWith("/pixel")) return true
        return url.contains("/pixel?wxId=") || url.contains("/pixel?wxid=")
    }

    private fun locateLoadImage(dexKit: org.luckypray.dexkit.DexKitBridge, loader: ClassLoader): java.lang.reflect.Method? =
        runCatching {
            val find = FindMethod()
            val matcher = MethodMatcher()
            matcher.usingEqStrings(listOf("FinderLoaderApi", "#loadImage url="))
            find.matcher(matcher)
            dexKit.findMethod(find)
                .asSequence()
                .mapNotNull { data -> runCatching { data.getMethodInstance(loader) }.getOrNull() }
                .firstOrNull { m ->
                    val types = m.parameterTypes
                    types.isNotEmpty() && types[0] == String::class.java &&
                        types.any { ImageView::class.java.isAssignableFrom(it) }
                }
        }.getOrNull()

    private fun log(message: String) {
        HLog.e("$TAG $message")
    }

    companion object {
        const val ID = "anti_read_receipt"
        const val KEY_ENABLE = "anti_read_receipt_enable"
        const val DEFAULT_ENABLE = false
        private const val TAG = "[Hchat:AntiReadReceipt]"

        @Volatile private var installed = false
    }
}
