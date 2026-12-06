package h.Hchat.hooks.items.halfscreenalbum

import android.app.Activity
import android.graphics.Color
import android.graphics.Outline
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import h.Hchat.event.Events
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookCallback
import h.Hchat.hooks.core.HookParam
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.utils.HLog
import h.Hchat.utils.KavaReflector

/**
 * 半屏相册选择器。
 *
 * 聊天「+」面板进相册时，让选图界面变成底部卡片而不是全屏，上方仍能看到聊天。
 * 只改窗口形状，不重写相册 UI，也不拦截选图结果。
 *
 * 三个关键点（缺任一条都不成立）：
 * 1. 窗口改成底部定高 + 圆角 + dim；
 * 2. 保持 translucent —— 否则系统会把后面的 ChattingUI stop 掉，露出的聊天区变空白；
 * 3. 只对聊天来源生效（intent 的 query_source_type ∈ {3,12}），其他入口不动。
 *
 * 锚点用的是微信未混淆的类名，不受版本混淆表影响；换微信版本只需确认这几个类还在。
 */
class HalfScreenAlbumFeature : BaseFeature() {

    @Volatile private var installed = false
    private var heightPercent: Int = DEFAULT_HEIGHT_PERCENT

    override fun featureId(): String = ID

    override fun name(): String = "半屏相册选择器"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(HalfScreenAlbumSettingsProvider())
    }

    override fun onFeatureInstall(context: FeatureContext) {
        scheduleInstall(context)
        subscribe(Events.DexReady::class.java) { scheduleInstall(context) }
    }

    private val modifiedActivities = java.util.WeakHashMap<Activity, Boolean>()

    /** 相册自己的进入/关闭动画（从它调用 overridePendingTransition 时抓下来）。 */
    @Volatile private var slideInTransition: Pair<Int, Int>? = null
    @Volatile private var slideOutTransition: Pair<Int, Int>? = null
    @Volatile private var transitionCaptureHook: java.lang.reflect.Method? = null

    private fun scheduleInstall(context: FeatureContext) {
        DexInstallScheduler.schedule(ID, name()) { installHooks(context) }
    }

    private fun installHooks(context: FeatureContext): Boolean {
        if (installed) return true
        val loader = runCatching { context.hostClassLoader() }.getOrNull() ?: return false
        var hooked = 0

        SHEET_ACTIVITIES.forEach { className ->
            val clazz = KavaReflector.loadClass(className, loader) ?: run {
                log("类不存在，跳过 $className")
                return@forEach
            }
            // 必须落在子类自己声明的 onCreate：hook Activity.onCreate 会对全进程每个页面触发
            val onCreate = KavaReflector.findDeclaredMethod(clazz, "onCreate", Bundle::class.java)
                ?: return@forEach
            runCatching {
                HookRegistry.get().hook(onCreate, object : HookCallback {
                    override fun before(param: HookParam) {
                        val activity = param.thisObject as? Activity ?: return
                        if (!shouldApply(activity)) return
                        // 底部对齐的卡片碰不到状态栏，微信那层 padding 会变成死白，趁 super.onCreate 之前关掉
                        optOutStatusBarPadding(activity)
                        // 相册会在显示时调 overridePendingTransition，先截住它自己的动画
                        if (activity.javaClass.name == ALBUM_PREVIEW_UI) installTransitionCapture(activity)
                        // 尺寸放在 super.onCreate 之前，让微信第一次布局就是半屏，避免二次重排
                        applyWindowGeometry(activity)
                    }

                    override fun after(param: HookParam) {
                        val activity = param.thisObject as? Activity ?: return
                        if (!shouldApply(activity)) return
                        applyDecorChrome(activity)
                        // 必须立即执行：延后一帧会让首帧窗口不透明，圆角外露出黑色而不是聊天界面
                        runCatching { keepTranslucent(activity) }
                        if (activity.javaClass.name in PUSHED_SHEETS) {
                            applySlideInTransition(activity)
                            applySlideOutTransition(activity)
                        }
                        log("已改造 ${activity.javaClass.simpleName} 高度=$heightPercent%")
                    }
                })
                hooked++
            }.onFailure { logError("hook onCreate 失败: $className", it) }
        }

        hooked += hookOrientation(loader)
        hooked += hookCloseTransitionCapture(loader)
        hooked += hookTrampolineRedirect(loader)
        heightPercent = readHeightPercent(context)
        installed = hooked > 0
        log("装载结果 hooks=$hooked")
        return installed
    }

    /** 相册本身要保留竖屏请求；预览页/搜索页的运行时请求是多余的，会顺带把窗口改成不透明。 */
    private fun hookOrientation(loader: ClassLoader): Int {
        val clazz = KavaReflector.loadClass(MM_FRAGMENT_ACTIVITY, loader) ?: return 0
        val method = KavaReflector.findMethod(clazz, "setRequestedOrientation", Int::class.javaPrimitiveType!!)
            ?: return 0
        return runCatching {
            HookRegistry.get().hook(method, object : HookCallback {
                override fun before(param: HookParam) {
                    val activity = param.thisObject as? Activity ?: return
                    if (activity.javaClass.name !in PUSHED_SHEETS) return
                    if (!shouldApply(activity)) return
                    param.result = null
                }

                override fun after(param: HookParam) {
                    val activity = param.thisObject as? Activity ?: return
                    if (activity.javaClass.name != ALBUM_PREVIEW_UI) return
                    if (!shouldApply(activity)) return
                    keepTranslucent(activity)
                }
            })
            1
        }.getOrElse { logError("hook setRequestedOrientation 失败", it); 0 }
    }

    // ================= 转场动画（照 WeKit） =================

    /** 相册打开时自己会调 overridePendingTransition，把这对动画记下来给后续页面复用。 */
    private fun installTransitionCapture(picker: Activity) {
        if (slideInTransition != null || transitionCaptureHook != null) return
        runCatching {
            val method = KavaReflector.findMethod(
                Activity::class.java,
                "overridePendingTransition",
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!
            ) ?: return
            HookRegistry.get().hook(method, object : HookCallback {
                override fun before(param: HookParam) {
                    if (param.thisObject !== picker) return
                    val args = param.args ?: return
                    val enter = (args.getOrNull(0) as? Int) ?: return
                    val exit = (args.getOrNull(1) as? Int) ?: return
                    if (enter == 0 && exit == 0) return
                    slideInTransition = enter to exit
                    log("捕获相册进入动画 enter=$enter exit=$exit")
                }
            })
            transitionCaptureHook = method
        }.onFailure { logError("捕获相册动画失败", it) }
    }

    /** 预览页/智能相册套用相册的进入动画，避免默认缩放淡入显得突兀。 */
    private fun applySlideInTransition(activity: Activity) {
        val (enter, exit) = slideInTransition ?: return
        runCatching { activity.overridePendingTransition(enter, exit) }
    }

    /** 把相册的关闭动画写进 intent，微信自己的 finish 会读这两个 extra。 */
    private fun applySlideOutTransition(activity: Activity) {
        val (enter, exit) = slideOutTransition ?: return
        runCatching {
            activity.intent?.putExtra(EXTRA_ENTER_ANIMATION, enter)
            activity.intent?.putExtra(EXTRA_EXIT_ANIMATION, exit)
        }
    }

    /** 相册 finish 前会把关闭动画写进自己的 intent，读回来备用。 */
    private fun hookCloseTransitionCapture(loader: ClassLoader): Int {
        val clazz = KavaReflector.loadClass(ALBUM_PREVIEW_UI, loader) ?: return 0
        val finish = KavaReflector.findDeclaredMethod(clazz, "finish") ?: return 0
        return runCatching {
            HookRegistry.get().hook(finish, object : HookCallback {
                override fun after(param: HookParam) {
                    val activity = param.thisObject as? Activity ?: return
                    if (!shouldApply(activity)) return
                    val intent = activity.intent ?: return
                    val enter = intent.getIntExtra(EXTRA_ENTER_ANIMATION, -1)
                    if (enter == -1) return
                    slideOutTransition = enter to intent.getIntExtra(EXTRA_EXIT_ANIMATION, -1)
                }
            })
            1
        }.getOrElse { logError("捕获关闭动画失败", it); 0 }
    }

    /**
     * 跳板页首帧转发（照 WeKit 的关键修复）。
     *
     * GalleryEntryUI 是个透明空壳，拿到 startActivityForResult 就立刻转发给相册。
     * 但它自己一帧都没画过，系统会等它首帧而卡住转场 —— 表现就是点开相册时明显延迟。
     * 这里先拦下，等它 preDraw 之后再转发，跳板就算"画过"了，转场不再等。
     */
    private fun hookTrampolineRedirect(loader: ClassLoader): Int {
        val clazz = KavaReflector.loadClass(GALLERY_ENTRY_UI, loader) ?: return 0
        val method = KavaReflector.findDeclaredMethod(
            clazz,
            "startActivityForResult",
            android.content.Intent::class.java,
            Int::class.javaPrimitiveType!!
        ) ?: return 0
        return runCatching {
            HookRegistry.get().hook(method, object : HookCallback {
                override fun before(param: HookParam) {
                    val entry = param.thisObject as? Activity ?: return
                    val args = param.args ?: return
                    val intent = args.getOrNull(0) as? android.content.Intent ?: return
                    val requestCode = (args.getOrNull(1) as? Int) ?: return
                    val target = intent.component?.className ?: return
                    if (target !in SHEET_ACTIVITIES) return
                    if (intent.getIntExtra(EXTRA_QUERY_SOURCE_TYPE, -1) !in CHAT_QUERY_SOURCE_TYPES) return
                    val decor = entry.window?.decorView ?: return
                    if (decor.isLaidOut) return
                    // 拦下本次转发，等跳板首帧提交后再放行
                    param.result = null
                    decor.viewTreeObserver.addOnPreDrawListener(
                        object : android.view.ViewTreeObserver.OnPreDrawListener {
                            override fun onPreDraw(): Boolean {
                                decor.viewTreeObserver.removeOnPreDrawListener(this)
                                decor.post { runCatching { entry.startActivityForResult(intent, requestCode) } }
                                return true
                            }
                        }
                    )
                }
            })
            1
        }.getOrElse { logError("跳板首帧转发 hook 失败", it); 0 }
    }

    // ================= 生效条件 =================

    private fun shouldApply(activity: Activity): Boolean {
        if (!featureBoolean(KEY_ENABLE, DEFAULT_ENABLE)) return false
        if (activity.javaClass.name !in SHEET_ACTIVITIES) return false
        // 默认值必须是 -1：微信自己按 3 读取，没带这个 extra 的路由看起来也像聊天
        val sourceType = activity.intent?.getIntExtra(EXTRA_QUERY_SOURCE_TYPE, -1) ?: return false
        return sourceType in CHAT_QUERY_SOURCE_TYPES
    }

    // ================= 窗口改造 =================

    /**
     * 窗口几何（尺寸/对齐/变暗）。
     * 必须在 super.onCreate 之前设置：微信会按当时的高度做第一次布局，
     * 之后再改尺寸等于强行二次测量布局，预览页加载大图时就会明显卡顿。
     */
    private fun applyWindowGeometry(activity: Activity) {
        val window = activity.window ?: return
        val heightPx = (displayHeightPx(activity) * heightPercent / 100).coerceAtLeast(1)
        runCatching {
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            val attrs = window.attributes
            attrs.gravity = Gravity.BOTTOM
            attrs.width = WindowManager.LayoutParams.MATCH_PARENT
            attrs.height = heightPx
            attrs.dimAmount = DIM_AMOUNT
            window.attributes = attrs
        }
    }

    /** 装饰层（圆角背景、触摸外部关闭、清全屏标志），布局之后再执行，不影响尺寸。 */
    private fun applyDecorChrome(activity: Activity) {
        if (modifiedActivities[activity] == true) return
        modifiedActivities[activity] = true
        // 点上方露出的聊天区直接关闭相册
        runCatching { activity.setFinishOnTouchOutside(true) }
        applyRoundedTopCorners(activity)
        keepSheetChromeCorrected(activity)
    }

    private fun displayHeightPx(activity: Activity): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity.windowManager.currentWindowMetrics.bounds.height()
        } else {
            val point = android.graphics.Point()
            @Suppress("DEPRECATION")
            activity.windowManager.defaultDisplay.getRealSize(point)
            point.y
        }

    /** 圆角：用 DecorView 的 outline 裁剪（原有方案）。 */
    private fun applyRoundedTopCorners(activity: Activity) {
        val decor = activity.window?.decorView ?: return
        val radius = CORNER_RADIUS_DP * activity.resources.displayMetrics.density
        decor.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                // 底边故意画到屏幕外，只让上面两角生效
                outline.setRoundRect(0, 0, view.width, view.height + radius.toInt(), radius)
            }
        }
        decor.clipToOutline = true
    }

    private val chromeCorrected = java.util.WeakHashMap<Activity, Boolean>()

    /**
     * 逐帧修正窗口状态（照 WeKit 的做法）。
     *
     * 微信在 onCreate 之后还会延迟 ~256ms 才 post setFlags(FLAG_FULLSCREEN)，
     * 只清一次等于清了空气，之后窗口属性变化又会触发一次重新布局 —— 这就是预览页的延迟来源。
     * 改成监听 global layout：微信每设一次就清一次，属性稳定下来就不会再重排。
     */
    private fun keepSheetChromeCorrected(activity: Activity) {
        if (chromeCorrected[activity] == true) return
        val decor = activity.window?.decorView ?: return
        chromeCorrected[activity] = true

        // 微信在 Activity 继承链上挂的包裹容器，会按 insets 反复补状态栏 padding
        val wrappingFrame = runCatching {
            KavaReflector.readField(
                KavaReflector.findFieldRecursive(activity.javaClass, "mWrappingFrame"),
                activity
            ) as? ViewGroup
        }.getOrNull()

        decor.viewTreeObserver.addOnGlobalLayoutListener {
            runCatching {
                if (wrappingFrame != null && wrappingFrame.paddingTop != 0) {
                    wrappingFrame.setPadding(
                        wrappingFrame.paddingLeft,
                        0,
                        wrappingFrame.paddingRight,
                        wrappingFrame.paddingBottom
                    )
                }
                val window = activity.window ?: return@runCatching
                val fullscreen = WindowManager.LayoutParams.FLAG_FULLSCREEN
                if (window.attributes.flags and fullscreen != 0) {
                    window.clearFlags(fullscreen)
                }
            }
        }
    }

    // ================= translucent =================

    /**
     * 微信在 setRequestedOrientation 前会反射调 convertFromTranslucent，
     * 窗口一旦不透明，系统就会 stop 后面的 ChattingUI，露出的聊天区变空白。
     * 这里反向调用，把窗口翻回半透明。
     */
    private fun keepTranslucent(activity: Activity) {
        runCatching {
            val listenerType = Activity::class.java.declaredClasses.firstOrNull {
                it.simpleName.contains("TranslucentConversionListener") &&
                    it.simpleName != "SemTranslucentConversionListener"
            } ?: return
            val method = Activity::class.java.declaredMethods.firstOrNull {
                it.name == "convertToTranslucent" && it.parameterTypes.firstOrNull() == listenerType
            } ?: return
            method.isAccessible = true
            if (method.parameterCount == 1) method.invoke(activity, null)
            else method.invoke(activity, null, null)
        }.onFailure { log("保持 translucent 失败 ${activity.javaClass.simpleName}: ${it.message}") }
    }

    private fun optOutStatusBarPadding(activity: Activity) {
        runCatching {
            findSuperMethod(activity, "customfixStatusbar", Boolean::class.javaPrimitiveType!!)?.invoke(activity, true)
            findSuperMethod(activity, "fixStatusbar", Boolean::class.javaPrimitiveType!!)?.invoke(activity, false)
        }
    }

    private fun findSuperMethod(target: Any, name: String, vararg types: Class<*>): java.lang.reflect.Method? {
        var clazz: Class<*>? = target.javaClass
        while (clazz != null && clazz != Activity::class.java) {
            val method = runCatching { clazz!!.getDeclaredMethod(name, *types) }.getOrNull()
            if (method != null) {
                method.isAccessible = true
                return method
            }
            clazz = clazz.superclass
        }
        return null
    }

    // ================= 配置 =================

    private fun readHeightPercent(context: FeatureContext): Int {
        val value = runCatching {
            context.configStore().getFeaturePrefs(ID)
                .getInt(KEY_HEIGHT_PERCENT, DEFAULT_HEIGHT_PERCENT)
        }.getOrDefault(DEFAULT_HEIGHT_PERCENT)
        return value.coerceIn(40, 90)
    }

    private fun log(message: String) {
        HLog.e("$TAG $message")
    }

    companion object {
        const val ID = "half_screen_album"
        const val KEY_ENABLE = "half_screen_album_enable"
        const val KEY_HEIGHT_PERCENT = "half_screen_album_height_percent"
        const val DEFAULT_ENABLE = false
        const val DEFAULT_HEIGHT_PERCENT = 70

        private const val ALBUM_PREVIEW_UI = "com.tencent.mm.plugin.gallery.ui.AlbumPreviewUI"
        private const val IMAGE_PREVIEW_UI = "com.tencent.mm.plugin.gallery.ui.ImagePreviewUI"
        private const val SMART_GALLERY_UI = "com.tencent.mm.plugin.gallery.ui.SmartGalleryUI"
        private const val GALLERY_ENTRY_UI = "com.tencent.mm.plugin.gallery.ui.GalleryEntryUI"
        private const val MM_FRAGMENT_ACTIVITY = "com.tencent.mm.ui.MMFragmentActivity"
        private const val EXTRA_ENTER_ANIMATION = "MMActivity.OverrideEnterAnimation"
        private const val EXTRA_EXIT_ANIMATION = "MMActivity.OverrideExitAnimation"
        private const val EXTRA_QUERY_SOURCE_TYPE = "query_source_type"

        private val SHEET_ACTIVITIES = setOf(ALBUM_PREVIEW_UI, IMAGE_PREVIEW_UI, SMART_GALLERY_UI)
        private val PUSHED_SHEETS = setOf(IMAGE_PREVIEW_UI, SMART_GALLERY_UI)
        private val CHAT_QUERY_SOURCE_TYPES = setOf(3, 12)

        private const val DIM_AMOUNT = 0.3f
        private const val CORNER_RADIUS_DP = 18f
        private const val TAG = "[Hchat:HalfScreenAlbum]"
    }
}
