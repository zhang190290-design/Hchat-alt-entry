package h.Hchat.hooks.items.moments

import h.Hchat.event.Events
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookCallback
import h.Hchat.hooks.core.HookParam
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.utils.HLog
import h.Hchat.utils.KavaReflector
import java.lang.reflect.Method

/**
 * 朋友圈推送即拉取。
 *
 * 熄屏后微信会「只打红点、不拉详情」，导致别人发了又秒删的动态从没进过本地库，
 * 防撤回没有对象可拦。这里在朋友圈同步请求的网络回包处补一次拉取：
 * 推送能唤醒进程的那一瞬就把详情拉下来，之后即使被删也能保住。
 *
 * 节流：两次拉取至少间隔 [MIN_INTERVAL_MS]，避免推送密集时反复请求。
 */
class MomentsPushRefreshFeature : BaseFeature() {

    @Volatile private var lastPullAt = 0L
    @Volatile private var selfPull = false
    @Volatile private var hookedCount = 0

    override fun featureId(): String = ID

    override fun name(): String = "朋友圈推送即拉取"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(MomentsPushRefreshSettingsProvider())
    }

    override fun onFeatureInstall(context: FeatureContext) {
        schedule(context)
        subscribe(Events.DexReady::class.java) { schedule(context) }
    }

    private fun schedule(context: FeatureContext) {
        DexInstallScheduler.schedule(ID, name(), stage = DexInstallScheduler.Stage.WARMUP) {
            installHooks(context)
        }
    }

    private fun installHooks(context: FeatureContext): Boolean {
        if (hookedCount > 0) return true
        val dexKit = runCatching { context.dexKitBridge() }.getOrNull() ?: return false
        val loader = runCatching { context.hostClassLoader() }.getOrNull() ?: return false

        // 8.0.80 实测：该类名未混淆，且 APK 里不存在 "MicroMsg.NetSceneSnsSync" 字样，
        // 因此先按完整类名加载，再退回按 "NetSceneSnsSync %d" 日志格式串定位。
        val classes = LinkedHashSet<Class<*>>()
        runCatching {
            KavaReflector.loadClass("com.tencent.mm.plugin.sns.model.NetSceneSnsSync", loader)
        }.getOrNull()?.let { classes += it }
        if (classes.isEmpty()) {
            runCatching {
                val find = org.luckypray.dexkit.query.FindClass()
                find.matcher(
                    org.luckypray.dexkit.query.matchers.ClassMatcher().apply {
                        usingStrings(listOf("NetSceneSnsSync %d"))
                    }
                )
                dexKit.findClass(find).asSequence()
                    .mapNotNull { data -> runCatching { KavaReflector.loadClass(data.name, loader) }.getOrNull() }
                    .forEach { classes += it }
            }.onFailure { logError("DexKit 定位朋友圈同步类异常", it) }
        }
        if (classes.isEmpty()) {
            logError("未找到朋友圈同步类 NetSceneSnsSync", null)
            return false
        }
        log("朋友圈同步类 ${classes.size} 个: ${classes.joinToString { it.name }}")

        var count = 0
        for (clazz in classes) {
            for (method in KavaReflector.declaredMethods(clazz)) {
                if (method.name != "onGYNetEnd") continue
                if (method.parameterCount < 3) continue
                count += hookCallback(context, method)
            }
        }
        hookedCount = count
        if (count == 0) {
            logError("朋友圈同步类里没有可用的 onGYNetEnd", null)
            return false
        }
        log("推送即拉取已装载 hooks=$count")
        return true
    }

    private fun hookCallback(context: FeatureContext, method: Method): Int = runCatching {
        HookRegistry.get().hook(method, object : HookCallback {
            override fun after(param: HookParam) {
                if (!featureBoolean(KEY_ENABLE, DEFAULT_ENABLE)) return
                if (selfPull) {
                    log("本次是自身触发的拉取，跳过")
                    return
                }
                val args = param.args ?: return
                val errType = intArg(args, 1)
                val errCode = intArg(args, 2)
                if (errType != 0 || errCode != 0) {
                    log("同步失败 errType=$errType errCode=$errCode，不触发拉取")
                    return
                }
                val now = System.currentTimeMillis()
                val gap = now - lastPullAt
                if (gap < minIntervalMs(context)) {
                    log("距上次拉取 ${gap}ms，未到间隔，跳过")
                    return
                }
                lastPullAt = now
                log("收到朋友圈同步回包，主动拉取详情 at=$now")
                val ok = runCatching {
                    selfPull = true
                    WeChatApis.snsApi()?.refreshTimeline() == true
                }.getOrElse {
                    logError("主动拉取异常", it)
                    false
                }.also { selfPull = false }
                log("主动拉取结果 ok=$ok")
            }
        })
        1
    }.getOrElse {
        logError("hook onGYNetEnd 失败 ${method.toGenericString()}", it)
        0
    }

    private fun intArg(args: Array<Any?>, index: Int): Int =
        (args.getOrNull(index) as? Number)?.toInt() ?: 0

    private fun minIntervalMs(context: FeatureContext): Long {
        val seconds = runCatching {
            context.configStore().getFeaturePrefs(ID)
                .getInt(KEY_INTERVAL_SECONDS, DEFAULT_INTERVAL_SECONDS)
        }.getOrDefault(DEFAULT_INTERVAL_SECONDS)
        return seconds.coerceAtLeast(5) * 1000L
    }

    private fun log(message: String) {
        HLog.e("$TAG $message")
    }

    companion object {
        const val ID = "moments_push_refresh"
        const val KEY_ENABLE = "moments_push_refresh_enable"
        const val KEY_INTERVAL_SECONDS = "moments_push_refresh_interval"
        const val DEFAULT_ENABLE = false
        const val DEFAULT_INTERVAL_SECONDS = 30

        private const val TAG = "[Hchat:SnsPushPull]"
    }
}
