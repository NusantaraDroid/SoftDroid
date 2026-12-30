package id.web.azx.apktools

import java.io.File

/** Satu pintu masuk, hanya tipe Java, supaya bisa dipanggil lewat refleksi. */
object Api {
    @JvmStatic
    fun run(cmd: String, a: Array<String>): String {
        fun f(i: Int) = File(a[i])
        fun List<String>.pack() = joinToString("\u0000")
        return when (cmd) {
            "classes" -> ApkTools.classes(f(0)).pack()
            "decompile" -> ApkTools.decompile(f(0), a[1]).path
            "recompile" -> { ApkTools.recompile(f(0), f(1)); "" }
            "search" -> a.drop(1).flatMap { d -> ApkTools.search(File(d), a[0]).map { "$d\t$it" } }.pack()
            "xml" -> (if (ApkTools.isBinaryXml(f(0))) ApkTools.decodeXml(f(0), f(1)) else f(0)).path
            "res" -> ApkTools.resources(f(0)).pack()
            "resSet" -> { ApkTools.setResource(f(0), a[1].toInt(), a[2]); "" }
            "resAdd" -> { ApkTools.addResource(f(0), a[1], a[2], a[3]); "" }
            "build" -> { ApkTools.build(f(0), f(1), f(2)); "" }
            "sign" -> { ApkTools.sign(f(0), f(1)); "" }
            else -> error("Perintah tidak dikenal: $cmd")
        }
    }
}
