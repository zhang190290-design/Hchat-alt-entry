package h.Hchat.hooks.items.encryptdecrypt

import android.app.Activity
import android.app.AlertDialog
import android.media.MediaPlayer
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.widget.ImageView
import java.io.ByteArrayOutputStream
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.MenuItem
import android.view.View
import android.widget.EditText
import android.widget.Toast
import h.Hchat.event.Events
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.api.message.SingleMessageMenuLocator
import h.Hchat.hooks.api.model.WeChatMessage
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookCallback
import h.Hchat.hooks.core.HookParam
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.hooks.items.script.ScriptSendButtonHook
import h.Hchat.preferences.HchatStorage
import h.Hchat.utils.HLog
import h.Hchat.utils.HchatMediaDownloader
import h.Hchat.hooks.api.media.WeChatImageApi
import me.yun.silk.SilkCodec
import h.Hchat.utils.KavaReflector
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.MethodMatcher
import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

class EncryptDecryptFeature : BaseFeature() {
    private var runtime: EncryptDecryptRuntime? = null

    override fun featureId(): String = ID

    override fun name(): String = "加解密"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(EncryptDecryptSettingsProvider())
    }

    override fun onFeatureInstall(context: FeatureContext) {
        runtime = EncryptDecryptRuntime(context, ::logFeatureError)
        DexInstallScheduler.schedule(
            "shared:send_button",
            "聊天发送按钮",
            stage = DexInstallScheduler.Stage.WARMUP
        ) { ScriptSendButtonHook.install(context) }
        scheduleInstall()
        subscribe(Events.DexReady::class.java) { scheduleInstall() }
    }

    override fun onFeatureDestroy(context: FeatureContext) {
        runtime?.destroy()
        runtime = null
    }

    private fun scheduleInstall() {
        DexInstallScheduler.schedule(ID, name()) { runtime?.install() == true }
    }

    private fun logFeatureError(message: String, throwable: Throwable?) {
        logError(message, throwable)
    }

    companion object {
        const val ID = "encrypt_decrypt"
        const val TAG = "[Hchat:EncryptDecrypt]"
    }
}

private class EncryptDecryptRuntime(
    private val context: FeatureContext,
    private val logger: (String, Throwable?) -> Unit
) {
    private val prefs = HchatStorage.preferences(context.hostContext(), EncryptDecryptSettings.PREFS_NAME)
    private val main = Handler(Looper.getMainLooper())
    private val hookedMethods = Collections.newSetFromMap(ConcurrentHashMap<Method, Boolean>())
    private val bindings = Collections.synchronizedMap(WeakHashMap<MenuItem, Any>())
    private val pending = ConcurrentHashMap<String, Pending>()
    private var handlerRegistered = false
    private var subscription: ScriptSendButtonHook.Subscription? = null

    @Synchronized
    fun install(): Boolean {
        if (!handlerRegistered) {
            subscription = ScriptSendButtonHook.registerHandler(EncryptDecryptFeature.ID) { text ->
                handleSendButton(text)
            }
            handlerRegistered = true
        }
        val menu = installMenuHooks()
        val insert = installInsertHook()
        val imageSend = installImageSendHook()
        return menu || insert || imageSend
    }

    fun destroy() {
        subscription?.unsubscribe()
        subscription = null
        handlerRegistered = false
        bindings.clear()
        pending.clear()
    }

    private fun enabled(): Boolean =
        prefs.getBoolean(EncryptDecryptSettings.KEY_ENABLE, EncryptDecryptSettings.DEFAULT_ENABLE)

    private fun commandEnabled(): Boolean =
        prefs.getBoolean(EncryptDecryptSettings.KEY_COMMAND, EncryptDecryptSettings.DEFAULT_COMMAND)

    private fun handleSendButton(rawText: String): Boolean {
        if (!enabled() || !commandEnabled()) return false
        val text = rawText.trim()
        val talker = currentTalker()
        if (talker.isEmpty()) return false
        if (text == COMMAND) {
            pending[talker] = Pending(System.currentTimeMillis() + PENDING_TTL_MS)
            toast("下一条消息将加密，仅生效一次")
            log("指令已接管 talker=$talker")
            return true
        }
        if (text == CANCEL_COMMAND) {
            pending.remove(talker)
            toast("已取消加密")
            return true
        }
        if (text.isEmpty()) return false
        val item = pending[talker] ?: return false
        if (System.currentTimeMillis() > item.expireAt) {
            pending.remove(talker)
            return false
        }
        pending.remove(talker)
        val payload = runCatching { EncryptDecryptCrypto.encryptText(rawText) }.getOrNull()
        if (payload == null) {
            toast("文本加密失败")
            return true
        }
        val sent = runCatching { WeChatApis.message()?.sender()?.sendText(talker, payload) == true }.getOrDefault(false)
        toast(if (sent) "文本已加密发送" else "加密文本发送失败")
        log("文本加密 talker=$talker sent=$sent")
        return true
    }

    private fun handleOutgoingInsert(param: HookParam) {
        if (!enabled() || !commandEnabled()) return
        val message = param.args?.getOrNull(0) ?: return
        if (readInt(message, "field_isSend") != 1) return
        val type = readInt(message, "field_type") and 0xffff
        if (type != 34 && type != 49) return
        if (type == 49) {
            applyDisplayedFileSize(message)
            return
        }
        val talker = readString(message, "field_talker")
        val item = pending[talker] ?: return
        if (System.currentTimeMillis() > item.expireAt) {
            pending.remove(talker)
            return
        }
        pending.remove(talker)
        // 指令生效后，下一条语音改造成带伪装封面的语音气泡，真实语音加密附带在文件尾部。
        param.result = 0L
        val fileName = readString(message, "field_imgPath")
        Thread {
            val voiceApi = runCatching { WeChatApis.media()?.voices() }.getOrNull()
            val path = runCatching { voiceApi?.resolvePath(message, fileName) }.getOrNull()
                ?.takeIf { it.isNotBlank() && File(it).isFile }
                ?: runCatching { voiceApi?.resolvePath(fileName) }.getOrNull()
                    ?.takeIf { it.isNotBlank() && File(it).isFile }
            if (path.isNullOrBlank()) {
                toast("语音录音文件未就绪，加密发送取消")
                log("语音路径为空 talker=$talker file=$fileName")
                return@Thread
            }
            val result = runCatching { buildDisguisedVoice(File(path), voiceApi) }
            val voiceFile = result.getOrNull()
            if (voiceFile == null) {
                logger("语音加密异常", result.exceptionOrNull())
                toast("语音加密失败")
                return@Thread
            }
            main.post {
                val duration = runCatching { voiceApi?.durationMillis(voiceFile.absolutePath) ?: 0 }.getOrDefault(0)
                val sent = runCatching {
                    voiceApi?.send(talker, voiceFile.absolutePath, duration.coerceAtLeast(1000)) == true
                }.getOrDefault(false)
                toast(if (sent) "加密语音已发送（伪装语音）" else "加密语音发送失败")
                log("语音加密发送 talker=$talker sent=$sent duration=$duration")
            }
        }.start()
    }

    private fun applyDisplayedFileSize(message: Any) {
        val kb = prefs.getInt(EncryptDecryptSettings.KEY_FAKE_FILE_SIZE_KB, EncryptDecryptSettings.DEFAULT_FAKE_FILE_SIZE_KB)
        if (kb <= 0) return
        val content = readString(message, "field_content")
        if (content.isBlank() || WeChatMessage.xmlTag(content, "type") != "6") return
        val target = (kb.toLong() * 1024L).coerceAtMost(Int.MAX_VALUE.toLong()).toString()
        val pattern = Regex("(<totallen>)\\d+(</totallen>)")
        val updated = pattern.replace(content) { match -> match.groupValues[1] + target + match.groupValues[2] }
        if (updated == content) return
        runCatching {
            val field = KavaReflector.findFieldRecursive(message.javaClass, "field_content") ?: return@runCatching
            field.isAccessible = true
            field.set(message, updated)
            log("文件显示大小已修改 kb=$kb")
        }.onFailure { logger("修改文件显示大小失败", it) }
    }

    private fun handleImageSend(message: Any, talker: String) {
        Thread {
            val imageApi = runCatching { WeChatApis.media()?.images() }.getOrNull()
            val rawToken = readString(message, "field_imgPath").ifBlank { call(message, "getImgPath") }
            var sourcePath = runCatching { imageApi?.resolveBestAvailablePath(message) }.getOrNull()
                ?.takeIf { it.isNotBlank() && File(it).isFile }
            if (sourcePath.isNullOrBlank() && rawToken.isNotBlank()) {
                if (File(rawToken).isFile) sourcePath = rawToken
                if (sourcePath.isNullOrBlank()) {
                    sourcePath = runCatching { imageApi?.resolvePathToken(rawToken) }.getOrNull()
                        ?.takeIf { it.isNotBlank() && File(it).isFile }
                }
            }
            if (sourcePath.isNullOrBlank()) {
                toast("图片原文件未就绪，加密发送取消")
                log("图片路径为空 talker=$talker token=$rawToken")
                return@Thread
            }
            val source = File(sourcePath)
            val result = runCatching {
                val outDir = File(context.hostContext().cacheDir, "encrypt_decrypt").apply { mkdirs() }
                val output = File(outDir, "image_${System.currentTimeMillis()}.zdy")
                EncryptDecryptCrypto.encryptFile(source, source.name, output)
                output
            }
            val output = result.getOrNull()
            if (output == null) {
                logger("图片加密异常", result.exceptionOrNull())
                toast("图片加密失败")
                return@Thread
            }
            val title = disguisedName(source.name)
            main.post {
                val sent = runCatching {
                    WeChatApis.media()?.sendFile(talker, output.absolutePath, title) == true
                }.getOrDefault(false)
                toast(if (sent) "图片已加密发送为文件" else "加密图片发送失败")
                log("图片加密发送 talker=$talker sent=$sent title=$title")
            }
        }.start()
    }

    private fun handleEncryptedVoice(message: Any) {
        val voiceApi = runCatching { WeChatApis.media()?.voices() }.getOrNull()
        val fileName = readString(message, "field_imgPath")
        Thread {
            val path = runCatching { voiceApi?.resolvePath(message, fileName) }.getOrNull()
                ?.takeIf { it.isNotBlank() && File(it).isFile }
                ?: runCatching { voiceApi?.resolvePath(fileName) }.getOrNull()
                    ?.takeIf { it.isNotBlank() && File(it).isFile }
            if (path.isNullOrBlank()) {
                toast("请先播放或下载语音后再解密")
                return@Thread
            }
            val cacheDir = File(context.hostContext().cacheDir, "encrypt_decrypt").apply { mkdirs() }
            val result = runCatching { decryptTrailerFile(File(path), cacheDir) }
            val target = result.getOrNull()
            if (target == null) {
                toast("解密失败：语音中没有加密数据")
            } else {
                main.post {
                    playDecryptedVoice(target)
                    showDecryptedVoiceDialog(target, false)
                }
            }
        }.start()
    }

    private fun showDecryptedVoiceDialog(file: File, alreadySaved: Boolean) {
        val activity = currentActivity() ?: run { toast("解密成功: ${file.absolutePath}"); return }
        main.post {
            AlertDialog.Builder(activity)
                .setTitle("语音已解密")
                .setMessage(if (alreadySaved) "语音文件已保存:\n${file.absolutePath}" else "已开始播放真实语音")
                .setPositiveButton("保存文件") { _, _ ->
                    val saved = saveDecryptedVoice(file)
                    toast(if (saved != null) "已保存: ${saved.absolutePath}" else "保存失败")
                }
                .setNeutralButton("再次播放") { _, _ -> playDecryptedVoice(file) }
                .setNegativeButton("关闭", null)
                .show()
        }
    }

    private fun saveDecryptedVoice(file: File): File? = runCatching {
        val dir = outputDir()
        val mp3 = File(file.parentFile, file.nameWithoutExtension + ".mp3")
        val playable = convertVoiceForPlayback(file, mp3)
        var target = File(dir, playable.name)
        var i = 1
        while (target.exists()) {
            val base = playable.nameWithoutExtension
            val ext = playable.extension.let { if (it.isEmpty()) "" else ".$it" }
            target = File(dir, "${base}_$i$ext")
            i++
        }
        playable.copyTo(target, overwrite = false)
        target
    }.getOrNull()

    @Volatile
    private var mediaPlayer: MediaPlayer? = null

    private fun convertVoiceForPlayback(source: File, target: File): File {
        if (source.extension.equals("mp3", ignoreCase = true)) return source
        val code = runCatching { SilkCodec().silkToMp3(source.absolutePath, target.absolutePath, 24000) }.getOrDefault(-1)
        return if (code == 0 && target.isFile && target.length() > 0L) target else source
    }

    private fun playDecryptedVoice(file: File) {
        main.post {
            runCatching {
                val mp3 = File(file.parentFile, file.nameWithoutExtension + ".mp3")
                val playable = convertVoiceForPlayback(file, mp3)
                mediaPlayer?.let { runCatching { it.release() } }
                mediaPlayer = MediaPlayer().apply {
                    setDataSource(playable.absolutePath)
                    setOnCompletionListener { player -> runCatching { player.release() } }
                    prepare()
                    start()
                }
            }.onFailure { logger("语音播放失败", it); toast("播放失败") }
        }
    }

    private fun handleEncryptedImage(message: Any) {
        val imageApi = runCatching { WeChatApis.media()?.images() }.getOrNull()
        val content = readString(message, "field_content")
        val md5 = firstNonBlank(WeChatMessage.xmlAttr(content, "md5"), WeChatMessage.xmlTag(content, "md5"))
        val url = firstNonBlank(WeChatMessage.xmlAttr(content, "cdnbigimgurl"),
            WeChatMessage.xmlAttr(content, "cdnmidimgurl"),
            WeChatMessage.xmlTag(content, "cdnbigimgurl"))
            .replace("&amp;", "&").replace("http*#*//", "http://")
        val aes = firstNonBlank(WeChatMessage.xmlAttr(content, "aeskey"), WeChatMessage.xmlTag(content, "aeskey"))
        val totalLen = firstNonBlank(WeChatMessage.xmlAttr(content, "length"), WeChatMessage.xmlTag(content, "length"))
            .toLongOrNull()?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: 0
        Thread {
            // 本地已有原图时优先使用；缩略图没有尾部密文，必须继续下载原图。
            val local = runCatching { imageApi?.resolveBestAvailablePath(message) }.getOrNull()
                ?.takeIf { it.isNotBlank() && File(it).isFile }
            var source: File? = local?.let { File(it) }?.takeIf { hasMarker(it.readBytes()) }
            if (source == null && url.isNotBlank()) {
                toast("正在下载原图…")
                val dir = File(context.hostContext().cacheDir, "encrypt_decrypt").apply { mkdirs() }
                source = downloadCdnFile(md5, url, aes, File(dir, "img_${System.currentTimeMillis()}.jpg").absolutePath, 1, totalLen)
            }
            if (source == null) {
                toast("原图下载失败或消息中没有加密数据")
                return@Thread
            }
            val result = runCatching { decryptTrailerFile(source) }
            val target = result.getOrNull()
            if (target == null) {
                logger("图片解密失败", result.exceptionOrNull())
                toast("解密失败：图片中没有加密数据")
            } else {
                showImageResult(target)
            }
        }.start()
    }

    private fun hasMarker(data: ByteArray): Boolean {
        if (data.size <= IMAGE_MARKER.size + 4) return false
        return findMarker(data, data.size) >= 0
    }

    private fun findMarker(data: ByteArray, end: Int): Int {
        var i = end - IMAGE_MARKER.size - 4
        while (i >= 0) {
            var match = true
            for (j in IMAGE_MARKER.indices) {
                if (data[i + j] != IMAGE_MARKER[j]) { match = false; break }
            }
            if (match) return i
            i--
        }
        return -1
    }

    private fun showImageResult(file: File) {
        val activity = currentActivity() ?: run { toast("解密成功: ${file.absolutePath}"); return }
        main.post {
            val bmp = runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
            if (bmp == null) {
                AlertDialog.Builder(activity).setTitle("解密成功")
                    .setMessage("文件已保存:\n${file.absolutePath}")
                    .setPositiveButton("关闭", null).show()
                return@post
            }
            val view = ImageView(activity).apply {
                setAdjustViewBounds(true)
                setImageBitmap(bmp)
            }
            AlertDialog.Builder(activity).setTitle("解密后的图片").setView(view)
                .setPositiveButton("关闭", null).show()
        }
    }

    private fun decryptTrailerFile(image: File, targetDir: File = outputDir()): File? {
        val data = image.readBytes()
        val markerIndex = findMarker(data, data.size)
        if (markerIndex < 0) return null
        val lenPos = markerIndex + IMAGE_MARKER.size
        val length = ((data[lenPos].toInt() and 0xff) shl 24) or
            ((data[lenPos + 1].toInt() and 0xff) shl 16) or
            ((data[lenPos + 2].toInt() and 0xff) shl 8) or
            (data[lenPos + 3].toInt() and 0xff)
        if (length <= 0 || lenPos + 4 + length > data.size) return null
        val encrypted = data.copyOfRange(lenPos + 4, lenPos + 4 + length)
        val tmp = File(context.hostContext().cacheDir, "encrypt_decrypt/hidden_${System.currentTimeMillis()}.zdy")
        tmp.parentFile?.mkdirs()
        tmp.writeBytes(encrypted)
        return try { EncryptDecryptCrypto.decryptFile(tmp, targetDir) } finally { tmp.delete() }
    }

    private fun buildDisguisedVoice(realVoice: File, voiceApi: Any?): File? {
        if (voiceApi == null) return null
        val dir = File(context.hostContext().cacheDir, "encrypt_decrypt").apply { mkdirs() }
        val wav = File(dir, "cover_${System.currentTimeMillis()}.wav")
        writeCoverWav(wav)
        val prepare = voiceApi.javaClass.getDeclaredMethod("prepareVoiceSource", File::class.java)
        prepare.isAccessible = true
        val prepared = prepare.invoke(voiceApi, wav) ?: return null
        val sourceField = prepared.javaClass.getDeclaredField("source").apply { isAccessible = true }
        val coverSilk = sourceField.get(prepared) as? File ?: return null
        val coverBytes = coverSilk.readBytes()
        val encrypted = File(dir, "voice_payload_${System.currentTimeMillis()}.zdy")
        EncryptDecryptCrypto.encryptFile(realVoice, realVoice.name, encrypted)
        val payload = encrypted.readBytes()
        encrypted.delete()
        val out = File(dir, "voice_${System.currentTimeMillis()}.silk")
        out.outputStream().use { stream ->
            stream.write(coverBytes)
            stream.write(IMAGE_MARKER)
            stream.write((payload.size ushr 24) and 0xff)
            stream.write((payload.size ushr 16) and 0xff)
            stream.write((payload.size ushr 8) and 0xff)
            stream.write(payload.size and 0xff)
            stream.write(payload)
        }
        runCatching {
            val tempField = prepared.javaClass.getDeclaredField("tempFile").apply { isAccessible = true }
            (tempField.get(prepared) as? File)?.delete()
        }
        return out
    }

    private fun writeCoverWav(file: File) {
        val sampleRate = 16000
        val samples = (sampleRate * 0.6f).toInt()
        val dataSize = samples * 2
        val out = ByteArrayOutputStream()
        fun le16(v: Int) { out.write(v and 0xff); out.write((v ushr 8) and 0xff) }
        fun le32(v: Int) { out.write(v and 0xff); out.write((v ushr 8) and 0xff); out.write((v ushr 16) and 0xff); out.write((v ushr 24) and 0xff) }
        out.write("RIFF".toByteArray()); le32(36 + dataSize); out.write("WAVE".toByteArray())
        out.write("fmt ".toByteArray()); le32(16); le16(1); le16(1); le32(sampleRate); le32(sampleRate * 2); le16(2); le16(16)
        out.write("data".toByteArray()); le32(dataSize)
        for (i in 0 until samples) {
            val value = (Math.sin(i * 2.0 * Math.PI * 440.0 / sampleRate) * 1800.0).toInt()
            le16(value and 0xffff)
        }
        file.writeBytes(out.toByteArray())
    }

    private fun installImageSendHook(): Boolean {
        val clazz = runCatching {
            KavaReflector.loadClass("com.tencent.mm.ui.chatting.SendImgProxyUI", context.hostClassLoader())
        }.getOrNull() ?: run {
            logger("未找到 SendImgProxyUI", null)
            return false
        }
        val method = runCatching { KavaReflector.findDeclaredMethod(clazz, "onCreate", android.os.Bundle::class.java) }.getOrNull()
            ?: run {
                logger("未找到 SendImgProxyUI.onCreate", null)
                return false
            }
        return hook(method, object : HookCallback {
            override fun before(param: HookParam) {
                val activity = param.thisObject as? Activity ?: return
                handleNativeImageProxy(activity)
            }
        })
    }

    private fun handleNativeImageProxy(activity: Activity) {
        if (!enabled() || !commandEnabled()) return
        runCatching {
            val intent = activity.intent ?: return
            val talker = intent.getStringExtra("GalleryUI_ToUser")?.trim().orEmpty()
            val item = pending[talker] ?: return
            if (System.currentTimeMillis() > item.expireAt) {
                pending.remove(talker)
                return
            }
            val paths = intent.getStringArrayListExtra("CropImage_OutputPath_List")
            val candidates = LinkedHashSet<String>()
            paths?.forEach { if (it.isNotBlank() && File(it).isFile) candidates += it }
            val multi = intent.getParcelableArrayListExtra<android.os.Parcelable>("key_select_multi_pic_item")
            multi?.forEach { entry ->
                val value = runCatching {
                    val field = KavaReflector.findFieldRecursive(entry.javaClass, "e") ?: return@runCatching ""
                    field.isAccessible = true
                    field.get(entry)?.toString().orEmpty()
                }.getOrDefault("")
                if (value.isNotBlank() && value.startsWith("/") && File(value).isFile) candidates += value
            }
            val imageCandidates = candidates.filter { p ->
                val lower = p.lowercase()
                lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") ||
                    lower.endsWith(".webp") || lower.endsWith(".gif") || lower.endsWith(".bmp")
            }
            if (imageCandidates.isEmpty()) return
            pending.remove(talker)
            val outDir = File(context.hostContext().cacheDir, "encrypt_decrypt").apply { mkdirs() }
            val mapping = LinkedHashMap<String, String>()
            for (path in imageCandidates) {
                val out = File(outDir, "blurred_${System.currentTimeMillis()}_${mapping.size}.jpg")
                buildBlurredPayloadImage(File(path), out, outDir)
                mapping[path] = out.absolutePath
            }
            if (paths != null) {
                val replaced = ArrayList(paths.map { mapping[it] ?: it })
                intent.putStringArrayListExtra("CropImage_OutputPath_List", replaced)
            }
            multi?.forEach { entry ->
                runCatching {
                    val field = KavaReflector.findFieldRecursive(entry.javaClass, "e") ?: return@runCatching
                    field.isAccessible = true
                    val old = field.get(entry)?.toString().orEmpty()
                    mapping[old]?.let { field.set(entry, it) }
                }
            }
            intent.putExtra("key_send_raw_image", true)
            intent.putExtra("send_raw_img", true)
            log("相册图片已替换为模糊加密图 talker=$talker count=${mapping.size}")
        }.onFailure { logger("相册图片加密拦截失败", it) }
    }

    private fun buildBlurredPayloadImage(source: File, output: File, workDir: File) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, bounds)
        val maxSide = 720
        var sample = 1
        while (bounds.outWidth / sample > maxSide * 2 || bounds.outHeight / sample > maxSide * 2) sample *= 2
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = BitmapFactory.decodeFile(source.absolutePath, decodeOpts)
            ?: throw IllegalStateException("无法解析图片")
        val ratio = minOf(1f, maxSide.toFloat() / maxOf(bitmap.width, bitmap.height))
        val w = maxOf(1, (bitmap.width * ratio).toInt())
        val h = maxOf(1, (bitmap.height * ratio).toInt())
        var blurred = Bitmap.createScaledBitmap(bitmap, w, h, true)
        for (div in intArrayOf(24, 12)) {
            val sw = maxOf(1, blurred.width / div)
            val sh = maxOf(1, blurred.height / div)
            val small = Bitmap.createScaledBitmap(blurred, sw, sh, true)
            val next = Bitmap.createScaledBitmap(small, blurred.width, blurred.height, true)
            small.recycle()
            if (next != blurred) blurred.recycle()
            blurred = next
        }
        val jpeg = ByteArrayOutputStream()
        blurred.compress(Bitmap.CompressFormat.JPEG, 82, jpeg)
        blurred.recycle()
        bitmap.recycle()
        val payloadFile = File(workDir, "image_payload_${System.currentTimeMillis()}.zdy")
        EncryptDecryptCrypto.encryptFile(source, source.name, payloadFile)
        val payload = payloadFile.readBytes()
        payloadFile.delete()
        output.outputStream().use { out ->
            out.write(jpeg.toByteArray())
            out.write(IMAGE_MARKER)
            out.write((payload.size ushr 24) and 0xff)
            out.write((payload.size ushr 16) and 0xff)
            out.write((payload.size ushr 8) and 0xff)
            out.write(payload.size and 0xff)
            out.write(payload)
        }
    }

    private fun installMenuHooks(): Boolean {
        val createHooked = SingleMessageMenuLocator.menuCreateMethods(context, logger).count { method ->
            hook(method, object : HookCallback {
                override fun after(param: HookParam) {
                    addMenu(param)
                }
            })
        }
        val clickHooked = SingleMessageMenuLocator.menuClickMethods(context, logger).count { method ->
            hook(method, object : HookCallback {
                override fun before(param: HookParam) {
                    handleMenuClick(param)
                }
            })
        }
        if (createHooked <= 0 || clickHooked <= 0) logger("加解密菜单 Hook 未安装", null)
        return createHooked > 0 && clickHooked > 0
    }

    private fun installInsertHook(): Boolean {
        val loader = runCatching { context.hostClassLoader() }.getOrNull() ?: return false
        val dexKit = runCatching { context.dexKitBridge() }.getOrNull() ?: return false
        val method = locateInsertMethod(dexKit, loader) ?: run {
            logger("未定位到消息入库方法", null)
            return false
        }
        return hook(method, object : HookCallback {
            override fun before(param: HookParam) {
                handleOutgoingInsert(param)
            }
        })
    }

    private fun locateInsertMethod(dexKit: Any, loader: ClassLoader): Method? {
        val bridge = context.dexKitBridge() ?: return null
        for (paramCount in intArrayOf(3, 2)) {
            val found = runCatching {
                val find = FindMethod()
                val matcher = MethodMatcher()
                matcher.usingStrings(listOf("Error insert message msg:%s talker:%s"))
                matcher.paramCount(paramCount)
                matcher.returnType(java.lang.Long.TYPE)
                find.matcher(matcher)
                bridge.findMethod(find).asSequence()
                    .mapNotNull { data -> runCatching { data.getMethodInstance(loader) }.getOrNull() }
                    .firstOrNull()
            }.getOrNull()
            if (found != null) return found
        }
        return null
    }

    private fun hook(method: Method, callback: HookCallback): Boolean {
        if (Modifier.isAbstract(method.modifiers) || method.declaringClass.isInterface) return false
        if (!hookedMethods.add(method)) return true
        return runCatching {
            HookRegistry.get().hook(KavaReflector.accessible(method) ?: method, callback)
            true
        }.getOrElse {
            hookedMethods.remove(method)
            logger("加解密 Hook 安装失败: ${method.toGenericString()}", it)
            false
        }
    }

    private fun addMenu(param: HookParam) {
        if (!enabled()) return
        runCatching {
            val args = param.args ?: return
            val menu = args.getOrNull(0) ?: return
            val view = args.getOrNull(1) as? View ?: return
            val message = resolveNativeMessage(view.tag) ?: resolveNativeMessage(args) ?: return
            val item = addMenuItem(menu, view) ?: return
            bindings[item] = message
        }.onFailure { logger("加解密菜单创建异常", it) }
    }

    private fun handleMenuClick(param: HookParam) {
        if (!enabled()) return
        val item = param.args?.firstNotNullOfOrNull { it as? MenuItem } ?: return
        if (item.itemId != MENU_ITEM_ID) return
        val message = bindings.remove(item) ?: resolveNativeMessage(param.args) ?: return
        val talker = readString(message, "field_talker")
        if (talker.isBlank()) {
            toast("未取得触发会话")
            return
        }
        handleDecrypt(message)
    }

    private fun handleDecrypt(message: Any) {
        val content = readString(message, "field_content").trim()
        if (content.startsWith(EncryptDecryptCrypto.TEXT_PREFIX)) {
            val plain = runCatching { EncryptDecryptCrypto.decryptText(content) }.getOrNull()
            if (plain == null) toast("解密失败：文本格式或密钥不匹配")
            else showPlainText(plain)
            return
        }
        val messageType = readInt(message, "field_type") and 0xffff
        if (messageType == 34) {
            handleEncryptedVoice(message)
            return
        }
        if (messageType == 3) {
            handleEncryptedImage(message)
            return
        }
        val fileName = runCatching {
            val fileMsg = call(message, "getFileMsg")
            firstNonBlank(call(fileMsg, "getFileName"), call(fileMsg, "getTitle"))
        }.getOrNull().orEmpty().ifBlank { WeChatMessage.xmlTag(content, "title") }
        if (fileName.isBlank()) {
            toast("这条消息没有可解密的加密内容")
            return
        }
        val file = findDownloaded(fileName)
        if (file == null) {
            autoDownloadAndDecryptFile(message, content, fileName)
            return
        }
        decryptFileAsync(file)
    }

    private fun addMenuItem(menu: Any, view: View): MenuItem? {
        (KavaReflector.invokeMethod(menu, "findItem", MENU_ITEM_ID) as? MenuItem)?.let { return it }
        val groupId = readMenuGroupId(menu)
        val iconRes = menuIconResId(view)
        if (iconRes != 0) {
            val method = KavaReflector.declaredMethods(menu.javaClass).firstOrNull { candidate ->
                val types = candidate.parameterTypes
                candidate.name == "c" && types.size == 5 &&
                    types[0] == Integer.TYPE && types[1] == Integer.TYPE && types[2] == Integer.TYPE &&
                    types[3].isAssignableFrom(String::class.java) && types[4] == Integer.TYPE
            }
            if (KavaReflector.invokeSuccessfully(method, menu, groupId, MENU_ITEM_ID, 0, MENU_TITLE, iconRes)) {
                return KavaReflector.invokeMethod(menu, "findItem", MENU_ITEM_ID) as? MenuItem
            }
        }
        val added = KavaReflector.invokeMethod(menu, "add", groupId, MENU_ITEM_ID, 0, MENU_TITLE)
            ?: KavaReflector.invokeMethod(menu, "add", groupId, MENU_ITEM_ID, 0, MENU_TITLE as CharSequence)
        if (added is MenuItem) {
            if (iconRes != 0) runCatching { added.setIcon(iconRes) }
            return added
        }
        val fallback = KavaReflector.invokeMethod(menu, "f", MENU_ITEM_ID, MENU_TITLE)
            ?: KavaReflector.invokeMethod(menu, "f", MENU_ITEM_ID, MENU_TITLE as CharSequence)
        return (fallback as? MenuItem)
            ?: KavaReflector.invokeMethod(menu, "findItem", MENU_ITEM_ID) as? MenuItem
    }

    private fun readMenuGroupId(menu: Any): Int {
        val size = (KavaReflector.invokeMethod(menu, "size") as? Number)?.toInt() ?: 0
        for (index in 0 until size) {
            val item = KavaReflector.invokeMethod(menu, "getItem", index) as? MenuItem ?: continue
            return item.groupId
        }
        return 0
    }

    private fun menuIconResId(view: View): Int {
        val resources = view.context.resources
        val packageName = view.context.packageName
        for (name in arrayOf("icons_filled_lock", "icons_filled_emoticon", "icons_filled_info")) {
            for (type in arrayOf("raw", "drawable")) {
                val id = resources.getIdentifier(name, type, packageName)
                if (id != 0) return id
            }
        }
        return 0
    }

    private fun resolveNativeMessage(source: Any?): Any? {
        val visited = Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
        return resolveNativeMessage(source, visited, 0)
    }

    private fun resolveNativeMessage(source: Any?, visited: MutableSet<Any>, depth: Int): Any? {
        if (source == null || depth > 5 || !visited.add(source)) return null
        if (source is View) return resolveNativeMessage(source.tag, visited, depth + 1)
        if (source is Array<*>) {
            for (value in source) resolveNativeMessage(value, visited, depth + 1)?.let { return it }
            return null
        }
        if (source is Collection<*>) {
            for (value in source) resolveNativeMessage(value, visited, depth + 1)?.let { return it }
            return null
        }
        val className = source.javaClass.name
        if (className.startsWith("android.") || className.startsWith("java.")) return null
        val msgId = readLong(source, "field_msgId")
        if (className.startsWith("com.tencent.mm.storage.") && msgId > 0L) return source
        var current: Class<*>? = source.javaClass
        while (current != null && current != Any::class.java) {
            for (field in KavaReflector.declaredFields(current)) {
                if (field.type.isPrimitive || field.type == String::class.java) continue
                val value = runCatching { field.isAccessible = true; field.get(source) }.getOrNull() ?: continue
                resolveNativeMessage(value, visited, depth + 1)?.let { return it }
            }
            current = current.superclass
        }
        return null
    }

    private fun disguisedName(original: String): String {
        val lower = original.lowercase()
        val dot = original.lastIndexOf('.')
        val base = if (dot > 0) original.substring(0, dot) else original
        return when {
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") ||
                lower.endsWith(".webp") || lower.endsWith(".gif") -> "$base.png"
            lower.endsWith(".mp4") || lower.endsWith(".mov") || lower.endsWith(".mkv") ||
                lower.endsWith(".avi") -> "$base.mp4"
            else -> original
        }
    }

    private fun currentTalker(): String =
        runCatching { WeChatApis.chatPage()?.currentTalker().orEmpty().trim() }.getOrDefault("")

    private fun findDownloaded(name: String): File? {
        val roots = listOf(
            File(Environment.getExternalStorageDirectory(), "Download"),
            File(Environment.getExternalStorageDirectory(), "Download/WeiXin"),
            File(Environment.getExternalStorageDirectory(), "Download/微信"),
            File("/sdcard/Android/media/com.tencent.mm/Hchat/Cache"),
            File("/sdcard/Android/data/com.tencent.mm/MicroMsg/Download"),
            File(context.hostContext().cacheDir, "temp/share_file_temp"),
            File(context.hostContext().cacheDir, "temp"),
            context.hostContext().getExternalFilesDir(null)
        )
        for (root in roots) {
            findFile(root, name, 0, 4)?.let { return it }
        }
        return null
    }

    private fun findFile(dir: File?, name: String, depth: Int, maxDepth: Int): File? {
        if (dir == null || !dir.isDirectory || depth > maxDepth) return null
        val files = dir.listFiles() ?: return null
        for (file in files) if (file.isFile && file.name == name) return file
        for (file in files) {
            if (file.isDirectory && !file.name.startsWith(".")) {
                findFile(file, name, depth + 1, maxDepth)?.let { return it }
            }
        }
        return null
    }

    private fun outputDir(): File {
        val dir = File(Environment.getExternalStorageDirectory(), "Download/加解密")
        if (dir.isDirectory || dir.mkdirs()) return dir
        val alt = File(context.hostContext().getExternalFilesDir(null), "加解密")
        alt.mkdirs()
        return alt
    }

    private fun decryptFileAsync(file: File) {
        Thread {
            val result = runCatching { EncryptDecryptCrypto.decryptFile(file, outputDir()) }
            val output = result.getOrNull()
            if (output == null) {
                logger("文件解密失败", result.exceptionOrNull())
                toast("解密失败：文件格式或密钥不匹配")
            } else {
                showResult("解密成功", "文件已保存:\n${output.absolutePath}")
            }
        }.start()
    }

    private fun autoDownloadAndDecryptFile(message: Any, content: String, fileName: String) {
        val rawUrl = firstNonBlank(
            WeChatMessage.xmlTag(content, "cdnattachurl"),
            WeChatMessage.xmlTag(content, "url")
        ).replace("&amp;", "&").replace("http*#*//", "http://")
        val aesKey = WeChatMessage.xmlTag(content, "aeskey")
        val md5 = WeChatMessage.xmlTag(content, "md5")
        val totalLen = WeChatMessage.xmlTag(content, "totallen").toLongOrNull()?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: 0
        if (rawUrl.isBlank()) {
            toast("未找到附件下载地址，请先手动下载附件")
            return
        }
        toast("正在下载附件…")
        Thread {
            val result = runCatching {
                val dir = File(context.hostContext().cacheDir, "encrypt_decrypt").apply { mkdirs() }
                val raw = File(dir, "incoming_${System.currentTimeMillis()}.bin")
                val downloaded = if (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) {
                    HchatMediaDownloader.downloadToFile(rawUrl, raw)
                } else {
                    downloadCdnFile(md5, rawUrl, aesKey, raw.absolutePath, 5, totalLen)
                } ?: throw IllegalStateException("下载失败")
                val transportFixed = tryAesTransport(downloaded, aesKey)
                EncryptDecryptCrypto.decryptFile(transportFixed, outputDir())
            }
            val output = result.getOrNull()
            if (output == null) {
                logger("自动下载解密失败", result.exceptionOrNull())
                toast("附件下载或解密失败")
            } else {
                showResult("解密成功", "文件已保存:\n${output.absolutePath}")
            }
        }.start()
    }

    private fun downloadCdnFile(md5: String, cdnUrl: String, aesKey: String, savePath: String, fileType: Int, totalLen: Int): File? {
        val imageApi = WeChatApis.media()?.images() ?: return null
        val latch = CountDownLatch(1)
        var file: File? = null
        var error = ""
        val submitted = imageApi.downloadCdn(md5, cdnUrl, aesKey, savePath, fileType, totalLen, object : WeChatImageApi.DownloadCallback {
            override fun onSuccess(downloaded: File) {
                file = downloaded
                latch.countDown()
            }
            override fun onError(message: String) {
                error = message
                latch.countDown()
            }
        })
        if (!submitted) return null
        if (!latch.await(90, TimeUnit.SECONDS)) return null
        if (file == null) logger("文件CDN下载失败", IllegalStateException(error))
        return file
    }

    private fun tryAesTransport(file: File, keyText: String): File {
        val data = file.readBytes()
        if (isZdyFile(data) || keyText.isBlank()) return file
        val key = decodeAesKey(keyText) ?: return file
        val plain = runCatching {
            Cipher.getInstance("AES/ECB/PKCS5Padding").run {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
                doFinal(data)
            }
        }.getOrNull() ?: return file
        if (!isZdyFile(plain)) return file
        val fixed = File(file.parentFile, file.name + "_dec")
        fixed.writeBytes(plain)
        return fixed
    }

    private fun isZdyFile(data: ByteArray): Boolean =
        data.size >= 4 && data[0] == 'Z'.code.toByte() && data[1] == 'D'.code.toByte()
            && data[2] == 'Y'.code.toByte() && data[3] == '2'.code.toByte()

    private fun decodeAesKey(text: String): ByteArray? {
        val clean = text.trim()
        if (clean.length == 32 && clean.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
            return ByteArray(16) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }
        return runCatching { android.util.Base64.decode(clean, android.util.Base64.DEFAULT) }
            .getOrNull()?.takeIf { it.size == 16 || it.size == 24 || it.size == 32 }
    }

    private fun showPlainText(text: String) {
        val activity = currentActivity() ?: return
        main.post {
            val box = EditText(activity).apply {
                setText(text)
                setTextIsSelectable(true)
                setSingleLine(false)
            }
            AlertDialog.Builder(activity).setTitle("解密文本").setView(box)
                .setPositiveButton("关闭", null).show()
        }
    }

    private fun showResult(title: String, message: String) {
        val activity = currentActivity() ?: run { toast(message); return }
        main.post {
            AlertDialog.Builder(activity).setTitle(title).setMessage(message)
                .setPositiveButton("关闭", null).show()
        }
    }

    private fun readString(target: Any, fieldName: String): String {
        val field = runCatching { KavaReflector.findFieldRecursive(target.javaClass, fieldName) }.getOrNull() ?: return ""
        return runCatching { field.isAccessible = true; field.get(target)?.toString().orEmpty() }.getOrDefault("")
    }

    private fun readInt(target: Any, fieldName: String): Int =
        runCatching {
            val field = KavaReflector.findFieldRecursive(target.javaClass, fieldName) ?: return 0
            field.isAccessible = true
            (field.get(target) as? Number)?.toInt() ?: 0
        }.getOrDefault(0)

    private fun readLong(target: Any, fieldName: String): Long =
        runCatching {
            val field = KavaReflector.findFieldRecursive(target.javaClass, fieldName) ?: return 0L
            field.isAccessible = true
            (field.get(target) as? Number)?.toLong() ?: 0L
        }.getOrDefault(0L)

    private fun call(target: Any?, methodName: String): String {
        if (target == null) return ""
        return runCatching {
            val method = target.javaClass.getMethod(methodName)
            method.isAccessible = true
            method.invoke(target)?.toString().orEmpty()
        }.getOrDefault("")
    }

    private fun firstNonBlank(vararg values: String): String = values.firstOrNull { it.isNotBlank() }.orEmpty()

    private fun currentActivity(): Activity? = runCatching { WeChatApis.currentActivity()?.currentActivity() }.getOrNull()

    private fun toast(message: String) {
        main.post {
            runCatching {
                Toast.makeText(context.hostContext(), message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun log(message: String) {
        HLog.e("${EncryptDecryptFeature.TAG} $message")
    }

    private data class Pending(val expireAt: Long)

    private companion object {
        const val COMMAND = "#加密"
        const val CANCEL_COMMAND = "#取消加密"
        const val MENU_ITEM_ID = 0x4843454B
        const val MENU_TITLE = "解密"
        const val PENDING_TTL_MS = 5 * 60 * 1000L
        val IMAGE_MARKER = byteArrayOf('Z'.code.toByte(), 'D'.code.toByte(), 'Y'.code.toByte(), 'I'.code.toByte(), 'M'.code.toByte(), 'G'.code.toByte(), '1'.code.toByte(), 0.toByte())
    }
}
