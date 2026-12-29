package h.Hchat.hooks.items.encryptdecrypt

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.security.spec.KeySpec
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal object EncryptDecryptCrypto {
    const val TEXT_PREFIX = "ZDY1:"
    private const val PASSWORD = "ZDY"
    private const val ITERATIONS = 10000
    private val FILE_MAGIC = byteArrayOf('Z'.code.toByte(), 'D'.code.toByte(), 'Y'.code.toByte(), '2'.code.toByte())
    private val random = SecureRandom()

    fun encryptText(text: String): String {
        val salt = ByteArray(16).also(random::nextBytes)
        val iv = ByteArray(12).also(random::nextBytes)
        val cipherText = cipher(Cipher.ENCRYPT_MODE, salt, iv).doFinal(text.toByteArray(Charsets.UTF_8))
        val out = ByteArrayOutputStream().apply {
            write(salt); write(iv); write(cipherText)
        }.toByteArray()
        return TEXT_PREFIX + Base64.encodeToString(out, Base64.NO_WRAP)
    }

    fun decryptText(payload: String): String {
        val blob = Base64.decode(payload.trim().removePrefix(TEXT_PREFIX), Base64.DEFAULT)
        val salt = blob.copyOfRange(0, 16)
        val iv = blob.copyOfRange(16, 28)
        val cipherText = blob.copyOfRange(28, blob.size)
        return String(cipher( Cipher.DECRYPT_MODE, salt, iv).doFinal(cipherText), Charsets.UTF_8)
    }

    fun encryptFile(input: File, originalName: String, output: File) {
        val data = input.readBytes()
        val nameBytes = originalName.toByteArray(Charsets.UTF_8).let {
            if (it.size > 65535) it.copyOf(65535) else it
        }
        val salt = ByteArray(16).also(random::nextBytes)
        val iv = ByteArray(12).also(random::nextBytes)
        val cipherText = cipher(Cipher.ENCRYPT_MODE, salt, iv).doFinal(data)
        output.parentFile?.mkdirs()
        output.outputStream().use { out ->
            out.write(FILE_MAGIC)
            out.write(1)
            out.write((nameBytes.size ushr 8) and 0xff)
            out.write(nameBytes.size and 0xff)
            out.write(nameBytes)
            out.write(salt)
            out.write(iv)
            out.write(cipherText)
        }
    }

    fun decryptFile(input: File, outputDir: File): File {
        val data = input.readBytes()
        require(data.size > 4 + 1 + 2 + 16 + 12) { "不是 ZDY2 加密文件" }
        require(data.copyOfRange(0, 4).contentEquals(FILE_MAGIC)) { "不是 ZDY2 加密文件" }
        val nameLen = ((data[5].toInt() and 0xff) shl 8) or (data[6].toInt() and 0xff)
        var pos = 7
        require(pos + nameLen + 28 <= data.size) { "文件头损坏" }
        val name = String(data, pos, nameLen, Charsets.UTF_8).ifBlank { "decrypted.bin" }
        pos += nameLen
        val salt = data.copyOfRange(pos, pos + 16); pos += 16
        val iv = data.copyOfRange(pos, pos + 12); pos += 12
        val cipherText = data.copyOfRange(pos, data.size)
        val plain = cipher(Cipher.DECRYPT_MODE, salt, iv).doFinal(cipherText)
        outputDir.mkdirs()
        val target = uniqueFile(outputDir, name.replace('/', '_').replace('\\', '_'))
        target.writeBytes(plain)
        return target
    }

    private fun cipher(mode: Int, salt: ByteArray, iv: ByteArray): Cipher {
        val spec: KeySpec = PBEKeySpec(PASSWORD.toCharArray(), salt, ITERATIONS, 256)
        val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        }
    }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (true) {
            candidate = File(dir, "${base}_$i$ext")
            if (!candidate.exists()) return candidate
            i++
        }
    }
}
