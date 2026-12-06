package h.Hchat.hooks.items.halfscreenalbum

import android.view.View
import android.view.ViewGroup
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

/**
 * 隐藏「+」面板里的最近照片快捷项（探针阶段）。
 *
 * 微信点「+」展开面板后，如果最近拍过照，会多出一个照片缩略图项。
 * 这里先只把面板里的子 View 结构打印出来，用来定位那个缩略图。
 */
class RecentPhotoHiderFeature : BaseFeature() {

    @Volatile private var hooked = false
    private val dumped = HashSet<String>()

    override fun featureId(): String = ID

    override fun name(): String = "隐藏最近照片"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(RecentPhotoHiderSettingsProvider())
    }

    override fun onFeatureInstall(context: FeatureContext) {
        schedule(context)
        subscribe(Events.DexReady::class.java) { schedule(context) }
    }

    private fun schedule(context: FeatureContext) {
        DexInstallScheduler.schedule(ID, name()) { installProbe(context) }
    }

    private fun installProbe(context: FeatureContext): Boolean {
        if (hooked) return true
        val loader = runCatching { context.hostClassLoader() }.getOrNull() ?: return false
        val clazz = runCatching { KavaReflector.loadClass(MORE_BTN_BAR, loader) }.getOrNull()
        if (clazz == null) {
            logError("未找到 $MORE_BTN_BAR", null)
            return false
        }
        var count = 0
        for (ctor in KavaReflector.declaredConstructors(clazz)) {
            count += runCatching {
                HookRegistry.get().hook(ctor, object : HookCallback {
                    override fun after(param: HookParam) {
                        val bar = param.thisObject as? ViewGroup ?: return
                        // 构造时子 View 还没加进来，等布局完成再看
                        bar.postDelayed({ dumpChildren(bar) }, 600L)
                    }
                })
                1
            }.getOrElse { 0 }
        }
        if (count == 0) {
            logError("panel 构造器 hook 失败", null)
            return false
        }
        hooked = true
        log("最近照片探针已装载 hooks=$count")
        return true
    }

    private fun dumpChildren(parent: ViewGroup) {
        val key = "${parent.childCount}"
        if (parent.childCount == 0) return
        if (!dumped.add(key) && dumped.size > 3) return
        val sb = StringBuilder("加号面板子项 count=${parent.childCount} parent=${parent.javaClass.simpleName}")
        for (index in 0 until parent.childCount) {
            val child = parent.getChildAt(index)
            sb.append(" [#").append(index).append(" ")
                .append(child.javaClass.simpleName)
            if (child.id != View.NO_ID) sb.append(" id=").append(child.id)
            val tag = child.tag
            if (tag != null) sb.append(" tag=").append(tag.toString().take(30))
            if (child is ImageView) sb.append(" img")
            if (child is ViewGroup) sb.append(" children=").append(child.childCount)
            sb.append(" vis=").append(child.visibility)
            sb.append("]")
        }
        HLog.e("$TAG $sb")
    }

    private fun log(message: String) = HLog.e("$TAG $message")

    companion object {
        const val ID = "recent_photo_hider"
        const val KEY_ENABLE = "recent_photo_hider_enable"
        const val DEFAULT_ENABLE = true
        private const val MORE_BTN_BAR = "com.tencent.mm.ui.chatting.ChattingFooterMoreBtnBar"
        private const val TAG = "[Hchat:RecentPhoto]"
    }
}
