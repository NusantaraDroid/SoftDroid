package id.web.azx.softdroid.core

import android.os.Build
import android.os.Environment
import android.util.Base64
import java.io.File
import java.io.InputStream
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.*

/** Salinan kerja sementara (APK/smali) boleh ditimpa; file lain tidak. */
fun isWorkspace(path: String) = path.startsWith(Engine.app.cacheDir.path) || ".smali.d/" in path

/** File yang belum ada di folder asal, atau di Download bila folder itu tidak bisa ditulis. */
fun newFile(path: String, name: String): File {
    val dir = File(path).parentFile?.takeIf { it.canWrite() }
        ?: Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
    val ext = File(name).extension.let { if (it.isEmpty()) "" else ".$it" }
    return generateSequence(0) { it + 1 }
        .map { File(dir, if (it == 0) name else name.removeSuffix(ext) + "_$it$ext") }.first { !it.exists() }
}

fun editedFile(path: String, tag: String = "edit") = File(path).let {
    newFile(path, "${it.nameWithoutExtension}_$tag" + if (it.extension.isEmpty()) "" else ".${it.extension}")
}

object Crypto {
    private val HASHES = listOf("MD5", "SHA-1", "SHA-256", "SHA-512")
    private val SUFFIX = mapOf("Base64" to "b64", "Hex" to "hex", "ROT13" to "rot13", "XOR" to "xor",
        "AES-GCM" to "gcm", "AES-CBC" to "cbc", "ChaCha20" to "chacha")

    fun needsPassword(m: String) = m == "XOR" || m.startsWith("AES") || m == "ChaCha20"

    /** (label, metode, dekripsi) */
    fun options(text: Boolean): List<Triple<String, String, Boolean>> {
        val methods = listOf("AES-GCM", "AES-CBC", "ChaCha20", "Base64", "Hex", "URL", "XOR")
            .filter { (it != "URL" || text) && (it != "ChaCha20" || Build.VERSION.SDK_INT >= 28) }
        return methods.flatMap { listOf(Triple("$it · Enkripsi/Enkode", it, false), Triple("$it · Dekripsi/Dekode", it, true)) } +
            Triple("ROT13", "ROT13", false) + HASHES.map { Triple("Hash $it", it, false) }
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    private fun hash(m: String, input: InputStream): String {
        val digest = MessageDigest.getInstance(m)
        val buffer = ByteArray(65536)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
        return hex(digest.digest())
    }

    private fun transform(m: String, data: ByteArray, decrypt: Boolean, password: String): ByteArray = when (m) {
        "Base64" -> if (decrypt) Base64.decode(data, Base64.DEFAULT) else Base64.encode(data, Base64.NO_WRAP)
        "Hex" -> if (!decrypt) hex(data).toByteArray() else String(data).filterNot { it.isWhitespace() }.let { s ->
            require(s.length % 2 == 0) { "Panjang hex harus genap" }
            s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        }
        "URL" -> (if (decrypt) URLDecoder.decode(String(data), "UTF-8") else URLEncoder.encode(String(data), "UTF-8")).toByteArray()
        "ROT13" -> ByteArray(data.size) {
            val c = data[it].toInt().toChar()
            val base = if (c in 'a'..'z') 'a' else if (c in 'A'..'Z') 'A' else null
            if (base == null) data[it] else (base.code + (c - base + 13) % 26).toByte()
        }
        "XOR" -> password.toByteArray().let { k -> ByteArray(data.size) { (data[it].toInt() xor k[it % k.size].toInt()).toByte() } }
        else -> cipher(m, data, decrypt, password)
    }

    /** Format: salt(16) | iv | ciphertext. Kunci diturunkan dengan PBKDF2. */
    private fun cipher(m: String, data: ByteArray, decrypt: Boolean, password: String): ByteArray {
        val (name, ivSize) = when (m) {
            "AES-GCM" -> "AES/GCM/NoPadding" to 12
            "AES-CBC" -> "AES/CBC/PKCS5Padding" to 16
            else -> "ChaCha20/Poly1305/NoPadding" to 12
        }
        val size = 16 + ivSize
        require(!decrypt || data.size > size) { "Data terenkripsi tidak valid" }
        val head = if (decrypt) data.copyOf(size) else ByteArray(size).also { SecureRandom().nextBytes(it) }
        val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(password.toCharArray(), head.copyOf(16), 210_000, 256)).encoded
        val iv = head.copyOfRange(16, size)
        val cipher = Cipher.getInstance(name)
        cipher.init(if (decrypt) Cipher.DECRYPT_MODE else Cipher.ENCRYPT_MODE,
            SecretKeySpec(key, if (m == "ChaCha20") "ChaCha20" else "AES"),
            if (m == "AES-GCM") GCMParameterSpec(128, iv) else IvParameterSpec(iv))
        return if (decrypt) cipher.doFinal(data, size, data.size - size) else head + cipher.doFinal(data)
    }

    fun text(s: String, m: String, decrypt: Boolean, password: String): String {
        if (m in HASHES) return hash(m, s.byteInputStream())
        val binary = needsPassword(m)
        val input = if (decrypt && binary) Base64.decode(s.trim(), Base64.DEFAULT) else s.toByteArray()
        val out = transform(m, input, decrypt, password)
        return if (!decrypt && binary) Base64.encodeToString(out, Base64.NO_WRAP) else String(out)
    }

    fun file(path: String, m: String, decrypt: Boolean, password: String): File {
        val source = Engine.materialize(path)
        val name = File(path).name
        if (m in HASHES) return newFile(path, "$name.${m.lowercase()}.txt")
            .apply { writeText(source.inputStream().use { hash(m, it) } + "  $name\n") }
        require(source.length() <= 32L * 1024 * 1024) { "Maksimal 32 MB" }
        val result = transform(m, source.readBytes(), decrypt, password)
        val suffix = "." + SUFFIX.getValue(m)
        val outName = if (!decrypt) name + suffix
            else if (name.endsWith(suffix)) name.removeSuffix(suffix) else "dec_$name"
        return newFile(path, outName).apply { writeBytes(result) }
    }
}
