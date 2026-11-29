package h.Hchat.hooks.items.halfscreenalbum

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Outline
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.view.WindowInsetsController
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
 * 从聊天「+」面板进相册时，选图界面不再是全屏，而是从底部推起一张圆角卡片，
 * 上方能看到聊天内容。只对聊天来源（intent 的 query_source_type ∈ {3,12}）生效，
 * 朋友圈 / 小程序 / 头像 / 表情编辑 / 笔记等入口不受影响。
 *
 * 参考实现：知友 AARCNoa/zhiyou HalfScreenAlbumPicker。
 */
class HalfScreenAlbumFeature : BaseFeature() {

    private var heightPercent: Int = DEFAULT_HEIGHT_PERCENT

    @Volatile private var slideInTransition: Pair<Int, Int>? = null
    @Volatile private var slideOutTransition: Pair<Int, Int>? = null
    @Volatile private var transitionCaptureUnhook: Any? = null

    override fun featureId(): String = ID

    override fun name(): String = "半屏相册选择器"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(HalfScreenAlbumSettingsProvider())
    }

    override fun onFeatureInstall(context: FeatureContext) {
        DexInstallScheduler.schedule(ID, name()) { installHooks(context) }
        subscribe(Events.DexReady::class.java) { DexInstallScheduler.schedule(ID, name()) { installHooks(context) } }
    }

    // ================= 安装 =================

    private fun installHooks(context: FeatureContext): Boolean {
        val loader = runCatching { context.hostClassLoader() }.getOrNull() ?: return false
        var installed = 0
        SHEET_ACTIVITIES.forEach { className ->
            val clazz = KavaReflector.loadClass(className, loader) ?: return@forEach
            val onCreate = KavaReflector.findDeclaredMethod(clazz, "onCreate", Bundle::class.java) ?: return@forEach
            runCatching {
                HookRegistry.get().hook(onCreate, object : HookCallback {
                    override fun before(param: HookParam) {
                        val activity = param.thisObject as? Activity ?: return
                        if (!isChatSheet(activity)) return
                        if (!featureBoolean(KEY_ENABLE, DEFAULT_ENABLE)) return
                        if (activity.javaClass.name == ALBUM_PREVIEW_UI) installTransitionCapture(activity)
                        suppressStatusBarPadding(activity)
                    }

                    override fun after(param: HookParam) {
                        val activity = param.thisObject as? Activity ?: return
                        if (!isChatSheet(activity)) return
                        if (!featureBoolean(KEY_ENABLE, DEFAULT_ENABLE)) return
                        if (activity.javaClass.name == ALBUM_PREVIEW_UI) removeTransitionCapture()
                        applySheetWindow(activity)
                        makeWindowTranslucent(activity)
                        if (activity.javaClass.name in PUSHED_SHEETS) {
                            applySlideInTransition(activity)
                            applySlideOutTransition(activity)
                        }
                    }
                })
                installed++
            }.onFailure { logError("hook onCreate 失败 $className", it) }
        }
        installed += installOrientationHooks(loader)
        installed += installCloseTransitionHook(loader)
        installed += installTrampolineRedirect(loader)
        heightPercent = readHeightPercent(context)
        log("半屏相册选择器已装载 hooks=$installed 高度=$heightPercent%")
        return installed > 0
    }

    private fun installOrientationHooks(loader: ClassLoader): Int {
        val clazz = KavaReflector.loadClass(MM_FRAGMENT_ACTIVITY, loader) ?: return 0
        val method = KavaReflector.findMethod(clazz, "setRequestedOrientation", Int::class.javaPrimitiveType) ?: return 0
        return runCatching {
            HookRegistry.get().hook(method, object : HookCallback {
                override fun before(param: HookParam) {
                    val activity = param.thisObject as? Activity ?: return
                    if (activity.javaClass.name !in PUSHED_SHEETS) return
                    if (!isChatSheet(activity)) return
                    if (!featureBoolean(KEY_ENABLE, DEFAULT_ENABLE)) return
                    param.result = null
                }

                override fun after(param: HookParam) {
                    val activity = param.thisObject as? Activity ?: return
                    if (activity.javaClass.name != ALBUM_PREVIEW_UI) return
                    if (!isChatSheet(activity)) return
                    if (!featureBoolean(KEY_ENABLE, DEFAULT_ENABLE)) return
                    makeWindowTranslucent(activity)
                }
            })
            1
        }.getOrElse { logError("hook setRequestedOrientation 失败", it); 0 }
    }

    private fun installCloseTransitionHook(loader: ClassLoader): Int {
        val clazz = KavaReflector.loadClass(ALBUM_PREVIEW_UI, loader) ?: return 0
        val finish = KavaReflector.findDeclaredMethod(clazz, "finish") ?: return 0
        return runCatching {
            HookRegistry.get().hook(finish, object : HookCallback {
                override fun after(param: HookParam) {
                    val activity = param.thisObject as? Activity ?: return
                    if (!isChatSheet(activity)) return
                    val intent = activity.intent ?: return
                    val enter = intent.getIntExtra(EXTRA_ENTER_ANIMATION, -1)
                    val exit = intent.getIntExtra(EXTRA_EXIT_ANIMATION, -1)
                    if (enter == -1) return
                    slideOutTransition = enter to exit
                }
            })
            1
        }.getOrElse { logError("hook finish 失败", it); 0 }
    }

    private fun installTrampolineRedirect(loader: ClassLoader): Int {
        val clazz = KavaReflector.loadClass(GALLERY_ENTRY_UI, loader) ?: return 0
        val method = KavaReflector.findDeclaredMethod(
            clazz, "startActivityForResult", Intent::class.java, Int::class.javaPrimitiveType
        ) ?: return 0
        return runCatching {
            HookRegistry.get().hook(method, object : HookCallback {
                override fun before(param: HookParam) {
                    val entry = param.thisObject as? Activity ?: return
                    val intent = param.args?.getOrNull(0) as? Intent ?: return
                    val requestCode = param.args?.getOrNull(1) as? Int ?: return
                    val target = intent.component?.className ?: return
                    if (target !in SHEET_ACTIVITIES) return
                    if (intent.getIntExtra("query_source_type", -1) !in CHAT_QUERY_SOURCE_TYPES) return
                    val decor = entry.window?.decorView ?: return
                    if (decor.isLaidOut) return
                    param.result = null
                    decor.viewTreeObserver.addOnPreDrawListener(
                        object : ViewTreeObserver.OnPreDrawListener {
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
        }.getOrElse { logError("hook GalleryEntryUI 失败", it); 0 }
    }

    // ================= 来源判定 =================

    private fun isChatSheet(activity: Activity): Boolean {
        if (activity.javaClass.name !in SHEET_ACTIVITIES) return false
        val sourceType = activity.intent?.getIntExtra("query_source_type", -1) ?: return false
        return sourceType in CHAT_QUERY_SOURCE_TYPES
    }

    // ================= 窗口 =================

    private fun applySheetWindow(activity: Activity) {
        val window = activity.window ?: return
        val sheetHeight = (displayHeightPx(activity) * heightPercent / 100).coerceAtLeast(1)
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.attributes = window.attributes.apply {
            gravity = Gravity.BOTTOM
            width = WindowManager.LayoutParams.MATCH_PARENT
            height = sheetHeight
            dimAmount = DIM_AMOUNT
        }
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

    private fun applyRoundedTopCorners(activity: Activity) {
        val decor = activity.window?.decorView ?: return
        val radius = CORNER_RADIUS_DP * activity.resources.displayMetrics.density
        decor.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height + radius.toInt(), radius)
            }
        }
        decor.clipToOutline = true
    }

    private fun makeWindowTranslucent(activity: Activity) {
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
        }.onFailure { logError("恢复 translucent 失败", it) }
    }

    private fun suppressStatusBarPadding(activity: Activity) {
        runCatching {
            findSuperMethod(activity, "customfixStatusbar", Boolean::class.javaPrimitiveType)?.invoke(activity, true)
            findSuperMethod(activity, "fixStatusbar", Boolean::class.javaPrimitiveType)?.invoke(activity, false)
        }.onFailure { logError("关闭 fixStatusbar 失败", it) }
    }

    private fun findSuperMethod(target: Any, name: String, vararg types: Class<*>): java.lang.reflect.Method? {
        var clazz: Class<*>? = target.javaClass
        while (clazz != null && clazz != Activity::class.java) {
            runCatching {
                val method = clazz!!.getDeclaredMethod(name, *types)
                method.isAccessible = true
                return method
            }
            clazz = clazz.superclass
        }
        return null
    }

    private fun keepSheetChromeCorrected(activity: Activity) {
        val decor = activity.window?.decorView ?: return
        val stripClass = runCatching {
            Class.forName("com.tencent.mm.ui.statusbar.DrawStatusBarFrameLayout", false, activity.classLoader)
        }.getOrNull()
        val stripSetColor = stripClass?.let {
            runCatching { it.getMethod("setStatusBarColor", Int::class.javaPrimitiveType) }.getOrNull()
        }
        decor.viewTreeObserver.addOnGlobalLayoutListener {
            runCatching {
                val window = activity.window ?: return@runCatching
                val wrappingFrame = findSuperField(activity, "mWrappingFrame") as? ViewGroup
                if (wrappingFrame != null && wrappingFrame.paddingTop != 0) {
                    wrappingFrame.setPadding(
                        wrappingFrame.paddingLeft, 0,
                        wrappingFrame.paddingRight, wrappingFrame.paddingBottom
                    )
                }
                val fullscreen = WindowManager.LayoutParams.FLAG_FULLSCREEN
                if (window.attributes.flags and fullscreen != 0) window.clearFlags(fullscreen)
                if (window.statusBarColor != Color.TRANSPARENT) {
                    if (window.attributes.flags and
                        WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS == 0) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
                    }
                    window.statusBarColor = Color.TRANSPARENT
                }
                val light = activity.resources.configuration.uiMode and
                    Configuration.UI_MODE_NIGHT_MASK != Configuration.UI_MODE_NIGHT_YES
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val appearance = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    window.insetsController?.let { controller ->
                        if ((controller.systemBarsAppearance and appearance != 0) != light) {
                            controller.setSystemBarsAppearance(if (light) appearance else 0, appearance)
                        }
                    }
                } else {
                    @Suppress("DEPRECATION")
                    val flag = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                    if ((decor.systemUiVisibility and flag != 0) != light) {
                        @Suppress("DEPRECATION")
                        decor.systemUiVisibility = if (light) decor.systemUiVisibility or flag
                        else decor.systemUiVisibility and flag.inv()
                    }
                }
                if (stripClass != null && stripSetColor != null) {
                    val strip = findFirstViewByClass(decor, stripClass)
                    if (strip != null) runCatching { stripSetColor.invoke(strip, Color.TRANSPARENT) }
                }
            }
        }
    }

    private fun findSuperField(target: Any, name: String): Any? {
        var clazz: Class<*>? = target.javaClass
        while (clazz != null) {
            runCatching {
                val field = clazz!!.getDeclaredField(name)
                field.isAccessible = true
                return field.get(target)
            }
            clazz = clazz.superclass
        }
        return null
    }

    private fun findFirstViewByClass(root: View, clazz: Class<*>): View? {
        if (clazz.isInstance(root)) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val found = findFirstViewByClass(root.getChildAt(i), clazz)
                if (found != null) return found
            }
        }
        return null
    }

    // ================= 动画继承 =================

    private fun installTransitionCapture(picker: Activity) {
        if (slideInTransition != null || transitionCaptureUnhook != null) return
        runCatching {
            val method = Activity::class.java.getDeclaredMethod(
                "overridePendingTransition", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
            )
            transitionCaptureUnhook = HookRegistry.get().hook(method, object : HookCallback {
                override fun before(param: HookParam) {
                    if (param.thisObject !== picker) return
                    val enter = param.args?.getOrNull(0) as? Int ?: return
                    val exit = param.args?.getOrNull(1) as? Int ?: return
                    if (enter == 0 && exit == 0) return
                    slideInTransition = enter to exit
                }
            })
        }.onFailure { logError("抓取推起动画失败", it) }
    }

    private fun removeTransitionCapture() {
        runCatching { transitionCaptureUnhook?.invoke() }
        transitionCaptureUnhook = null
    }

    /** HookRegistry 返回的句柄在不同实现下类型不同，用反射调用 unhook。 */
    private fun Any.invoke() {
        runCatching {
            val method = javaClass.methods.firstOrNull { it.name == "unhook" && it.parameterCount == 0 }
            method?.invoke(this)
        }
    }

    private fun applySlideInTransition(activity: Activity) {
        val pair = slideInTransition ?: return
        runCatching { activity.overridePendingTransition(pair.first, pair.second) }
    }

    private fun applySlideOutTransition(activity: Activity) {
        val pair = slideOutTransition ?: return
        val intent = activity.intent ?: return
        intent.putExtra(EXTRA_ENTER_ANIMATION, pair.first)
        intent.putExtra(EXTRA_EXIT_ANIMATION, pair.second)
    }

    // ================= 配置 =================

    private fun readHeightPercent(context: FeatureContext): Int {
        val sp = runCatching { context.configStore().getFeaturePrefs(ID) }.getOrNull()
        return (sp?.getInt(KEY_HEIGHT_PERCENT, DEFAULT_HEIGHT_PERCENT) ?: DEFAULT_HEIGHT_PERCENT).coerceIn(40, 90)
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

        private val SHEET_ACTIVITIES = setOf(ALBUM_PREVIEW_UI, IMAGE_PREVIEW_UI, SMART_GALLERY_UI)
        private val PUSHED_SHEETS = setOf(IMAGE_PREVIEW_UI, SMART_GALLERY_UI)
        private val CHAT_QUERY_SOURCE_TYPES = setOf(3, 12)

        private const val EXTRA_ENTER_ANIMATION = "MMActivity.OverrideEnterAnimation"
        private const val EXTRA_EXIT_ANIMATION = "MMActivity.OverrideExitAnimation"
        private const val DIM_AMOUNT = 0.3f
        private const val CORNER_RADIUS_DP = 18f
        private const val TAG = "[Hchat:HalfScreenAlbum]"
    }
}
