package id.web.azx.softdroid.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import id.web.azx.softdroid.core.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.ZipFile

private val searches = mutableStateMapOf<String, List<String>>()
private val DEX = Regex("classes\\d*\\.dex")

private class Prompt(val title: String, val initial: String = "", val ok: (String) -> Unit)

private class Runner(private val scope: CoroutineScope) {
    var busy by mutableStateOf(false)
    fun <T> run(work: () -> T, done: (T) -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching(work) }
            busy = false
            result.onSuccess(done).onFailure { Ops.say(it.message ?: it.javaClass.simpleName) }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Picker(
    title: String, items: List<String>, busy: Boolean, button: String, onButton: () -> Unit,
    onLong: (Int) -> Unit = {}, onPick: (Int) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val shown = remember(items, query) { items.indices.filter { items[it].contains(query, true) } }
    Page(title, actions = { TextButton(onButton, enabled = !busy) { Text(button) } }) {
        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(8.dp),
            label = { Text("Saring") }, singleLine = true)
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        LazyColumn(Modifier.weight(1f)) {
            items(shown) { i ->
                Text(items[i], Modifier.fillMaxWidth()
                    .combinedClickable(enabled = !busy, onLongClick = { onLong(i) }) { onPick(i) }
                    .padding(12.dp), maxLines = 3)
            }
        }
    }
}

@Composable
fun ApkToolScreen(path: String) {
    val file = File(path)
    val type = file.extension.lowercase()
    val scope = rememberCoroutineScope()
    val task = remember { Runner(scope) }
    var installed by remember { mutableStateOf(ApkPlugin.installed) }
    if (type != "zip" && type != "jar" && !installed) {
        Page(file.name) {
            Text("Fitur ini butuh modul APK Tools (unduh sekali).", Modifier.padding(16.dp))
            Button({ task.run({ ApkPlugin.install() }) { installed = true } }, Modifier.padding(16.dp), enabled = !task.busy) {
                Text(if (task.busy) "Mengunduh…" else "Unduh modul")
            }
        }
        return
    }
    var list by remember { mutableStateOf(emptyList<String>()) }
    var menu by remember { mutableStateOf<List<Pair<String, () -> Unit>>?>(null) }
    var prompt by remember { mutableStateOf<Prompt?>(null) }
    var report by remember { mutableStateOf<String?>(null) }
    val work = remember { File(Engine.app.cacheDir, "apkedit/${path.hashCode()}_${file.lastModified()}") }
    LaunchedEffect(path) {
        task.run({
            when (type) {
                "dex" -> ApkPlugin.list("classes", path)
                "arsc" -> ApkPlugin.list("res", path)
                else -> zipNames(file)
            }
        }) { list = it }
    }

    fun extract(name: String): File {
        val f = File(work, name)
        require(f.canonicalPath.startsWith(work.canonicalPath + "/")) { "Nama entri tidak aman" }
        if (!f.exists()) {
            f.parentFile!!.mkdirs()
            ZipFile(file).use { z -> z.getInputStream(z.getEntry(name)).use { i -> f.outputStream().use { i.copyTo(it) } } }
        }
        return f
    }
    fun openClass(dex: String, name: String) =
        task.run({ ApkPlugin.call("decompile", dex, name) }) { Nav.go(Screen.Viewer(it, Kind.TEXT)) }
    fun saved(out: File, note: String = "") { Ops.say("Tersimpan: ${out.name}$note"); Nav.replace(Screen.ApkTool(out.path)) }
    fun modify(drop: Set<String> = emptySet(), put: Map<String, File> = emptyMap()) {
        val out = editedFile(path)
        task.run({ rewriteZip(file, out, drop, put) }) { saved(out, if (type == "apk") " (perlu Sign)" else "") }
    }
    fun changeResources(change: (String) -> Unit) {
        val out = if (isWorkspace(path)) file else editedFile(path)
        task.run({
            if (out != file) file.copyTo(out)
            change(out.path)
            ApkPlugin.list("res", out.path)
        }) { list = it; if (out != file) saved(out) }
    }
    fun search() {
        prompt = Prompt("Cari string / method / class") { q ->
            task.run({
                val dexes = if (type == "dex") listOf(path) else list.filter { DEX.matches(it) }.map { extract(it).path }
                ApkPlugin.list("search", q, *dexes.toTypedArray())
            }) { searches[path] = it }
        }
    }
    val archive = listOf<Pair<String, () -> Unit>>(
        "Tambah file" to { prompt = Prompt("Path file yang ditambahkan", "${file.parent}/") {
            modify(put = mapOf(File(it).name to File(it))) } },
        "Bandingkan arsip" to { prompt = Prompt("Path arsip pembanding", "${file.parent}/") {
            task.run({ diffZip(file, File(it)) }) { r -> report = r } } },
    )

    val hits = searches[path]
    if (hits != null) {
        BackHandler { searches.remove(path) }
        Picker("Hasil (${hits.size})", hits.map { it.substringAfter('\t') + "  ·  " + File(it.substringBefore('\t')).name },
            task.busy, "Tutup", { searches.remove(path) }) { openClass(hits[it].substringBefore('\t'), hits[it].substringAfter('\t')) }
    } else when (type) {
        "dex" -> Picker(file.name, list, task.busy, "Menu", {
            menu = listOf("Cari di DEX" to { search() }, "Compile" to {
                val out = if (isWorkspace(path)) file else editedFile(path)
                task.run({ ApkPlugin.call("recompile", path, out.path) }) { saved(out) }
            })
        }) { openClass(path, list[it]) }

        "arsc" -> Picker(file.name, list, task.busy, "Tambah", {
            prompt = Prompt("tipe nama nilai (mis. color aksen #ff0000)") { text ->
                changeResources {
                    val p = text.trim().split(" ", limit = 3)
                    require(p.size == 3) { "Format: tipe nama nilai" }
                    ApkPlugin.call("resAdd", it, p[0], p[1], p[2])
                }
            }
        }) { i ->
            prompt = Prompt(list[i].substringBefore(" = "), list[i].substringAfter(" = ")) { v ->
                changeResources { ApkPlugin.call("resSet", it, "$i", v) }
            }
        }

        else -> Picker(file.name, list, task.busy, "Menu", {
            menu = if (type != "apk") archive else archive + listOf<Pair<String, () -> Unit>>(
                "Cari di semua DEX" to { search() },
                "Sign" to {
                    val out = editedFile(path, "signed")
                    task.run({ ApkPlugin.call("sign", path, out.path) }) { Ops.say("Tersimpan: ${out.name}") }
                },
                "Build" to {
                    val out = editedFile(path, "mod")
                    task.run({ work.mkdirs(); ApkPlugin.call("build", path, work.path, out.path) }) { Ops.say("Tersimpan: ${out.name}") }
                },
            )
        }, onLong = { i ->
            menu = listOf(
                "Ganti dengan file…" to { prompt = Prompt("Path file pengganti", "${file.parent}/") {
                    modify(put = mapOf(list[i] to File(it))) } },
                "Hapus dari arsip" to { modify(drop = setOf(list[i])) },
            )
        }) { i ->
            task.run({
                val f = extract(list[i])
                if (installed && type == "apk") File(ApkPlugin.call("xml", f.path, path)) else f
            }) { f ->
                Nav.go(if (f.extension in setOf("dex", "arsc")) Screen.ApkTool(f.path)
                    else Screen.Viewer(f.path, kindFor(f.extension) ?: Kind.TEXT))
            }
        }
    }
    menu?.let { Menu(file.name, it) { menu = null } }
    prompt?.let { p -> Ask(p.title, p.initial, valid = { true }, onDismiss = { prompt = null }) { p.ok(it) } }
    report?.let { Info("Perbedaan", it, { report = null }) }
}
