package id.web.azx.apktools

import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.reandroid.arsc.coder.ValueCoder
import com.reandroid.arsc.value.Entry
import com.reandroid.arsc.value.ValueType
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Xml
import com.android.apksig.ApkSigner
import com.android.tools.smali.baksmali.Adaptors.ClassDefinition
import com.android.tools.smali.baksmali.BaksmaliOptions
import com.android.tools.smali.baksmali.formatter.BaksmaliWriter
import com.android.tools.smali.dexlib2.DexFileFactory
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import com.android.tools.smali.smali.Smali
import com.android.tools.smali.smali.SmaliOptions
import com.reandroid.apk.ApkModule
import com.reandroid.arsc.chunk.TableBlock
import com.reandroid.arsc.chunk.xml.ResXmlDocument
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

object ApkTools {
    private fun load(dex: File) = DexFileFactory.loadDexFile(dex, null)
    fun classes(dex: File) = load(dex).classes.map { it.type }.sorted()

    fun decompile(dex: File, type: String): File {
        val out = File(dex.path + ".smali.d", type.removeSurrounding("L", ";") + ".smali")
        if (!out.exists()) {
            out.parentFile!!.mkdirs()
            val def = load(dex).classes.first { it.type == type }
            BaksmaliWriter(out.writer()).use { ClassDefinition(BaksmaliOptions(), def).writeTo(it) }
        }
        return out
    }

    /** Rakit smali yang dibuka, lalu gabungkan kembali ke DEX. */
    fun recompile(dex: File, out: File = dex) {
        val dir = File(dex.path + ".smali.d")
        val sources = dir.walk().filter { it.extension == "smali" }.map { it.path }.toList()
        require(sources.isNotEmpty()) { "Belum ada smali yang diedit" }
        val original = load(dex)
        val tmp = File(dir, "out.dex")
        val options = SmaliOptions().apply { outputDexFile = tmp.path; apiLevel = original.opcodes.api }
        check(Smali.assemble(options, sources)) { "Gagal merakit smali, periksa sintaks" }
        val edited = load(tmp).classes.associateBy { it.type }
        val merged = original.classes.filter { it.type !in edited } + edited.values
        DexPool.writeTo(out.path, ImmutableDexFile(original.opcodes, merged))
        dir.deleteRecursively()
    }

    fun isBinaryXml(f: File) = f.extension == "xml" && f.inputStream().use {
        val b = ByteArray(4); it.read(b) == 4 && b.contentEquals(byteArrayOf(3, 0, 8, 0))
    }

    private fun document(apk: File) = ResXmlDocument().apply {
        setPackageBlock(ApkModule.loadApkFile(apk).tableBlock.pickOne())
    }

    fun decodeXml(bin: File, apk: File): File {
        val out = File(bin.path + ".txt.xml")
        if (out.exists()) return out
        val doc = document(apk).apply { readBytes(bin) }
        out.writer().use { w -> Xml.newSerializer().apply { setOutput(w); doc.serialize(this); flush() } }
        out.setLastModified(bin.lastModified())
        return out
    }

    private fun encodeXml(text: File, bin: File, apk: File) {
        val doc = document(apk)
        val parser = Xml.newPullParser().apply { setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true) }
        text.reader().use { parser.setInput(it); doc.parse(parser) }
        doc.writeBytes(bin)
    }

    fun search(dex: File, query: String) = load(dex).classes.filter { c ->
        c.type.contains(query, true) || c.methods.any { m ->
            m.name.contains(query, true) || m.implementation?.instructions?.any { i ->
                val r = (i as? ReferenceInstruction)?.reference
                r != null && (if (r is StringReference) r.string else r.toString()).contains(query, true)
            } == true
        }
    }.map { it.type }.sorted()

    private fun entries(table: TableBlock) = table.pickOne().resources.asSequence()
        .flatMap { it.iterator().asSequence() }.filter { it.isScalar }.toList()

    fun resources(f: File) = entries(TableBlock.load(f)).map {
        val v = it.resValue
        val text = if (v.valueType == ValueType.STRING) v.valueAsString else ValueCoder.decode(v.valueType, v.data)
        "${it.typeName}/${it.name} ${it.resConfig.qualifiers} = $text"
    }

    private fun assign(entry: Entry, value: String, string: Boolean) {
        if (string) entry.setValueAsString(value) else {
            val e = ValueCoder.encode(value)
            require(!e.isError) { "Nilai tidak valid" }
            entry.setValueAsRaw(e.valueType, e.value)
        }
    }

    private fun save(table: TableBlock, f: File) { table.refresh(); table.writeBytes(f) }

    fun setResource(f: File, index: Int, value: String) {
        val table = TableBlock.load(f)
        val entry = entries(table)[index]
        assign(entry, value, entry.resValue.valueType == ValueType.STRING)
        save(table, f)
    }

    fun addResource(f: File, type: String, name: String, value: String) {
        val table = TableBlock.load(f)
        assign(table.pickOne().getOrCreate("", type, name), value, type == "string")
        save(table, f)
    }

    /** Kompilasi hasil edit, susun ulang APK, lalu tanda tangani. */
    fun build(apk: File, work: File, out: File) {
        work.walk().filter { it.name.endsWith(".smali.d") }.toList()
            .forEach { recompile(File(it.path.removeSuffix(".smali.d"))) }
        work.walk().filter { it.name.endsWith(".txt.xml") }.toList().forEach {
            val bin = File(it.path.removeSuffix(".txt.xml"))
            if (it.lastModified() != bin.lastModified()) {
                encodeXml(it, bin, apk); it.setLastModified(bin.lastModified())
            }
        }
        val edits = work.walk().filter { it.isFile && !it.name.endsWith(".txt.xml") }
            .associateBy { it.relativeTo(work).path }
        val tmp = File(work.path + ".unsigned.apk")
        ZipFile(apk).use { zip ->
            ZipOutputStream(tmp.outputStream().buffered()).use { z ->
                for (e in zip.entries()) {
                    val bytes = edits[e.name]?.readBytes() ?: zip.getInputStream(e).use { it.readBytes() }
                    z.putNextEntry(ZipEntry(e.name).apply {
                        time = e.time
                        method = e.method
                        if (method == ZipEntry.STORED) {
                            size = bytes.size.toLong()
                            compressedSize = size
                            crc = CRC32().apply { update(bytes) }.value
                        }
                    })
                    z.write(bytes)
                    z.closeEntry()
                }
            }
        }
        try { sign(tmp, out) } finally { tmp.delete() }
    }

    private fun key(): KeyStore.PrivateKeyEntry {
        val alias = "softdroid_apk"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!store.containsAlias(alias)) {
            val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setKeySize(2048)
                .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA512)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                .build()
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore")
                .apply { initialize(spec) }.generateKeyPair()
        }
        return store.getEntry(alias, null) as KeyStore.PrivateKeyEntry
    }

    fun sign(input: File, output: File) {
        val key = key()
        val signer = ApkSigner.SignerConfig
            .Builder("softdroid", key.privateKey, listOf(key.certificate as X509Certificate)).build()
        ApkSigner.Builder(listOf(signer)).setInputApk(input).setOutputApk(output).setMinSdkVersion(24)
            .setV1SigningEnabled(true).setV2SigningEnabled(true).setV3SigningEnabled(true)
            .build().sign()
    }
}
