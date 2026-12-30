package id.web.azx.softdroid.core

import android.content.Context
import android.content.pm.PackageManager
import dalvik.system.PathClassLoader
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.net.URL
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

object ApkPlugin {
    private val version get() = Engine.app.packageManager.getPackageInfo(Engine.app.packageName, 0).versionName
    private val file get() = File(Engine.app.filesDir, "apktools-$version.apk")
    val installed get() = file.exists()

    @Suppress("DEPRECATION")
    private fun signers(path: String) =
        Engine.app.packageManager.getPackageArchiveInfo(path, PackageManager.GET_SIGNATURES)?.signatures?.toSet()

    fun install() {
        val tmp = File(Engine.app.filesDir, "apktools.tmp")
        tmp.delete()
        try {
            URL("https://github.com/NusantaraDroid/SoftDroid/releases/download/v$version/sd-apktools.mod")
                .openStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
            val signed = signers(tmp.path)
            require(!signed.isNullOrEmpty() && signed == signers(Engine.app.applicationInfo.sourceDir)) {
                "Tanda tangan modul tidak cocok"
            }
            tmp.setReadOnly() // wajib di Android 14+
            check(tmp.renameTo(file)) { "Gagal memasang modul" }
        } finally {
            tmp.delete()
        }
    }

    private val entry by lazy {
        PathClassLoader(file.path, Context::class.java.classLoader).loadClass("id.web.azx.apktools.Api")
            .getMethod("run", String::class.java, Array<String>::class.java)
    }

    fun call(cmd: String, vararg args: String): String = try {
        entry.invoke(null, cmd, args) as String
    } catch (e: InvocationTargetException) {
        throw e.targetException
    }

    fun list(cmd: String, vararg args: String) = call(cmd, *args).split('\u0000').filter { it.isNotEmpty() }
}

fun zipNames(f: File) = ZipFile(f).use { z ->
    z.entries().asSequence().filterNot { it.isDirectory }.map { it.name }.sorted().toList()
}

/** Tulis arsip baru: buang `drop`, ganti atau tambahkan `put`. */
fun rewriteZip(source: File, out: File, drop: Set<String> = emptySet(), put: Map<String, File> = emptyMap()) {
    ZipFile(source).use { zip ->
        ZipOutputStream(out.outputStream().buffered()).use { z ->
            fun add(name: String, bytes: ByteArray, how: Int) {
                z.putNextEntry(ZipEntry(name).apply {
                    method = how
                    if (how == ZipEntry.STORED) {
                        size = bytes.size.toLong()
                        compressedSize = size
                        crc = CRC32().apply { update(bytes) }.value
                    }
                })
                z.write(bytes)
                z.closeEntry()
            }
            for (e in zip.entries()) if (e.name !in drop) {
                add(e.name, put[e.name]?.readBytes() ?: zip.getInputStream(e).use { it.readBytes() }, e.method)
            }
            put.filterKeys { zip.getEntry(it) == null }.forEach { (name, f) -> add(name, f.readBytes(), ZipEntry.DEFLATED) }
        }
    }
}

fun diffZip(a: File, b: File): String {
    fun read(f: File) = ZipFile(f).use { z -> z.entries().asSequence().associate { it.name to it.crc } }
    val x = read(a)
    val y = read(b)
    return (x.keys + y.keys).sorted().mapNotNull {
        if (it !in y) "- $it" else if (it !in x) "+ $it" else if (x[it] != y[it]) "~ $it" else null
    }.joinToString("\n").ifEmpty { "Isi kedua arsip sama" }
}
