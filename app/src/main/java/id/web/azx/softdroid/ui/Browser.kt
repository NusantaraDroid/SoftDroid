@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)

package id.web.azx.softdroid.ui

import android.os.Environment
import android.os.StatFs
import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.spring
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.core.content.pm.PackageInfoCompat
import id.web.azx.softdroid.adb.Adb
import id.web.azx.softdroid.core.*
import dev.chrisbanes.haze.*
import java.io.File
import kotlinx.coroutines.*

data class Clip(val paths: List<String>, val cut: Boolean)

/** Tampilan kategori; exts null = file terbaru. */
data class Category(val title: String, val exts: Set<String>?)

val CATEGORIES = listOf(
    Category("Terbaru", null), Category("Gambar", IMAGE_EXT), Category("Video", VIDEO_EXT),
    Category("Audio", AUDIO_EXT), Category("Dokumen", DOC_EXT), Category("APK", setOf("apk", "apks", "xapk", "apkm")),
    Category("Arsip", ARCHIVE_EXT),
)

data class Listing(val items: List<Item>, val error: String?, val locked: Boolean)

object BrowserState {
    /** Isi folder terakhir, supaya saat kembali daftar langsung tampil di posisi semula. */
    val listings = mutableStateMapOf<String, Listing>()
    private val recent = ArrayDeque<String>()
    /** Posisi gulir per folder: indeks item dan offset. */
    val positions = HashMap<String, Pair<Int, Int>>()
    /** File/folder baru yang harus digulir sampai terlihat. */
    var reveal by mutableStateOf<String?>(null)

    fun cache(key: String, listing: Listing) {
        listings[key] = listing
        recent.remove(key)
        recent.addLast(key)
        while (recent.size > 12) listings.remove(recent.removeFirst())
    }

    val home: String = Environment.getExternalStorageDirectory().absolutePath
    val tabs = mutableStateListOf(home)
    var tab by mutableIntStateOf(0)
    var category by mutableStateOf<Category?>(null)
    /** Folder yang dibuka dari tampilan kategori. */
    var folder by mutableStateOf<String?>(null)
    var query by mutableStateOf("")
    var searching by mutableStateOf(false)
    /** Saringan hasil cari: 0 semua, 1 folder, 2 file. */
    var only by mutableIntStateOf(0)
    val selected = mutableStateListOf<String>()
    var clipboard by mutableStateOf<Clip?>(null)

    val path: String get() = tabs[tab]

    /** Titik masuk dari beranda: tombol kembali di sini pulang ke beranda. */
    private var entry = home
    private var entryCategory: Category? = null

    private data class Spot(val tab: Int, val dir: String, val category: Category?, val folder: String?)
    /** Lompatan lewat menu geser: (asal, tujuan). */
    private val jumps = ArrayList<Pair<Spot, Spot>>()
    private val spot get() = Spot(tab, path, category, folder)

    fun jump(go: () -> Unit) {
        val from = spot
        go()
        if (spot != from) jumps.add(from to spot)
    }

    val canReturn: Boolean get() { val now = spot; return jumps.lastOrNull()?.second == now }

    fun goBack() {
        val from = jumps.removeAt(jumps.lastIndex).first
        open(from.dir)
        category = from.category
        folder = from.folder
    }

    fun enter(dir: String, from: Category? = null) {
        jumps.clear()
        Nav.filesDrawer = false
        open(dir)
        category = from
        entry = dir
        entryCategory = from
    }

    val atEntry: Boolean
        get() = folder == null && category == entryCategory &&
            (category != null || path == entry || path == home)

    fun open(dir: String) {
        tabs[tab] = dir
        reset()
    }

    fun reset() {
        folder = null
        category = null
        query = ""
        searching = false
        only = 0
        reveal = null
        selected.clear()
    }

    fun newTab(dir: String) {
        tabs.add(dir)
        tab = tabs.lastIndex
        reset()
    }

    fun closeTab() {
        if (tabs.size < 2) return
        jumps.clear()
        tabs.removeAt(tab)
        tab = tab.coerceAtMost(tabs.lastIndex)
        reset()
    }

    fun toggle(path: String) {
        if (!selected.remove(path)) selected.add(path)
    }
}

private sealed class Dialog {
    data class NewName(val folder: Boolean) : Dialog()
    data class Rename(val path: String) : Dialog()
    data class BatchRename(val items: List<Item>) : Dialog()
    data class Delete(val paths: List<String>) : Dialog()
    data class Conflict(val names: String, val dest: String, val clip: Clip) : Dialog()
    data class Compress(val paths: List<String>) : Dialog()
    data class Password(val archive: String, val dest: String) : Dialog()
    data class Properties(val item: Item) : Dialog()
    data class Result(val title: String, val text: String) : Dialog()
    data class Chmod(val item: Item) : Dialog()
    data class Apk(val path: String) : Dialog()
    data object Sort : Dialog()
    data class Remount(val path: String) : Dialog()
}

private var dialog by mutableStateOf<Dialog?>(null)

private fun parentOf(path: String) = File(path).parent ?: "/"

private fun quick(cmd: String, args: List<String>, reveal: String? = null) {
    Ops.scope.launch {
        val result = withContext(Dispatchers.IO) { runCatching { Engine.call(cmd, args) } }
        result.onFailure { Ops.say(it.message ?: tr("Gagal")) }
        if (result.isSuccess && reveal != null) {
            BrowserState.reveal = reveal
            if (!Opts.hidden && File(reveal).name.startsWith(".")) Ops.say(tr("Dibuat, tapi termasuk file tersembunyi"))
        }
        Ops.refresh()
    }
}

private fun paste(dest: String, clip: Clip, policy: String) {
    Ops.command(if (clip.cut) tr("Memindahkan") else tr("Menyalin"), if (clip.cut) "move" else "copy",
        listOf(dest, policy) + clip.paths) {
        if (clip.cut) BrowserState.clipboard = null
    }
}

private fun startPaste(dest: String) {
    val clip = BrowserState.clipboard ?: return
    Ops.scope.launch {
        withContext(Dispatchers.IO) { runCatching { Engine.call("conflicts", listOf(dest) + clip.paths) } }
            .onSuccess { if (it.isEmpty()) paste(dest, clip, "0") else dialog = Dialog.Conflict(it, dest, clip) }
            .onFailure { Ops.say(it.message ?: tr("Gagal")) }
    }
}

fun extractArchive(archive: String, dest: String, password: String, needPassword: () -> Unit) {
    var needed = false
    Ops.run(tr("Mengekstrak"), { report ->
        try {
            Engine.call("extract", listOf(archive, dest, password), report)
        } catch (e: SdException) {
            if (e.message == "PASSWORD") needed = true else throw e
        }
    }) { if (needed) needPassword() else Ops.say(tr("Selesai diekstrak")) }
}

private fun extract(archive: String, dest: String, password: String = "") =
    extractArchive(archive, dest, password) { dialog = Dialog.Password(archive, dest) }

private fun delete(paths: List<String>, toTrash: Boolean) {
    Ops.run(if (toTrash) tr("Memindahkan ke sampah") else tr("Menghapus"), { report ->
        if (toTrash) paths.groupBy { Engine.volumeRoot(it)!! }.forEach { (root, list) ->
            Engine.call("trash", listOf(root) + list, report)
        } else Engine.call("delete", paths, report)
    }) { BrowserState.selected.clear() }
}

/** Cache milik aplikasi lain tidak dimasukkan ke kategori dan "Terbaru". */
private fun List<Item>.outsideAppData() = filterNot { "/Android/data/" in it.path }

private fun sorted(items: List<Item>): List<Item> {
    var by: Comparator<Item> = when (Opts.sortBy) {
        1 -> compareBy { it.size }
        2 -> compareBy { it.time }
        3 -> compareBy<Item> { it.ext }.thenBy { it.name.lowercase() }
        else -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }
    }
    if (Opts.sortDesc) by = by.reversed()
    return items.filter { Opts.hidden || !it.name.startsWith(".") }
        .sortedWith(compareByDescending<Item> { it.dir }.then(by))
}

@Composable
fun BrowserScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val drawer = rememberDrawerState(if (Nav.filesDrawer) DrawerValue.Open else DrawerValue.Closed)
    DisposableEffect(drawer) { onDispose { Nav.filesDrawer = drawer.isOpen } }
    val haze = remember { HazeState() }
    val state = BrowserState
    val path = state.path
    val category = state.category
    val changes by Ops.changes.collectAsState()
    val adbOn by Adb.connected.collectAsState()
    var header by remember { mutableIntStateOf(0) }

    val loadKey = "$path|${category?.title}|${state.query}"
    val listing = state.listings[loadKey]
    val items = listing?.items ?: emptyList()
    val error = listing?.error
    val locked = listing?.locked == true

    LaunchedEffect(loadKey, changes, adbOn) {
        if (state.query.isNotBlank()) delay(150)
        val query = state.query
        val needsAccess = withContext(Dispatchers.IO) { Engine.needsPrivilege(path) && Engine.privileged() == null }
        val result = withContext(Dispatchers.IO) {
            val check = { ensureActive() }
            runCatching {
                when {
                    category != null && category.exts == null -> MediaIndex.orElse(
                        { MediaIndex.recent(state.home, check) },
                        { parseItems(Engine.call("recent", listOf(state.home))).outsideAppData() })
                    category != null -> MediaIndex.orElse(
                        { MediaIndex.search(state.home, query, category.exts, 20_000, check) },
                        { parseItems(Engine.call("search",
                            listOf(state.home, query, category.exts!!.joinToString(","), "0"))).outsideAppData() })
                    query.isNotBlank() -> {
                        val slow = { parseItems(Engine.call("search", listOf(path, query, "", "0"))) }
                        if (MediaIndex.covers(path))
                            MediaIndex.orElse({ MediaIndex.search(path, query, null, 3000, check) }, slow)
                        else slow()
                    }
                    else -> Engine.list(path)
                }
            }
        }
        state.cache(loadKey, Listing(result.getOrDefault(emptyList()), result.exceptionOrNull()?.message, needsAccess))
    }

    // "Terbaru" sudah terurut dari Rust.
    // Kategori dikelompokkan per folder: cukup nama foldernya, isinya tampil setelah diketuk.
    val inCategory = category?.exts != null && state.query.isBlank()
    val grouped = inCategory && state.folder == null
    val shown = remember(items, Opts.sortBy, Opts.sortDesc, Opts.hidden, category, state.folder, grouped, inCategory,
        state.only, state.query) { when {
        category != null && category.exts == null -> items
        grouped -> {
            val (loose, nested) = sorted(items).partition { parentOf(it.path) == state.home }
            sorted(nested.groupBy { parentOf(it.path) }
                .map { (dir, files) -> Item(true, 0, files.maxOf { it.time }, 0, false, dir) }) + loose
        }
        inCategory -> sorted(items.filter { parentOf(it.path) == state.folder })
        else -> sorted(items).filter {
            state.query.isBlank() || state.only == 0 || it.dir == (state.only == 1)
        }
    } }
    // Baris folder kelompok tidak boleh dipilih, supaya folder aslinya tidak ikut terhapus.
    val selectable = remember(shown, grouped) { shown.filterNot { grouped && it.dir } }

    val scrollKey = "${state.tab}|$loadKey|${state.folder}"
    val saved = state.positions[scrollKey] ?: (0 to 0)
    val listState = remember(scrollKey, Opts.grid) { LazyListState(saved.first, saved.second) }
    val gridState = remember(scrollKey, Opts.grid) { LazyGridState(saved.first, saved.second) }
    DisposableEffect(listState, gridState) {
        val grid = Opts.grid
        onDispose {
            state.positions[scrollKey] = if (grid) gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset
                else listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
        }
    }
    var flash by remember { mutableStateOf<String?>(null) }
    val reveal = state.reveal
    LaunchedEffect(reveal, shown) {
        val at = shown.indexOfFirst { it.path == reveal }
        if (at < 0) return@LaunchedEffect
        if (Opts.grid) gridState.scrollToItem(at) else listState.scrollToItem(at)
        flash = reveal
        state.reveal = null
    }
    LaunchedEffect(flash) { if (flash != null) { delay(2500); flash = null } }
    fun pick(item: Item) {
        if (grouped && item.dir) state.folder = item.path else state.toggle(item.path)
    }

    fun click(item: Item) {
        when {
            grouped && item.dir -> state.folder = item.path
            state.selected.isNotEmpty() -> state.toggle(item.path)
            item.dir -> state.open(item.path)
            item.ext == "dex" || item.ext == "arsc" -> Nav.go(Screen.ApkTool(item.path))
            item.ext == "apk" -> dialog = Dialog.Apk(item.path)
            else -> {
                val kind = kindFor(item.ext)
                    ?: if (langOf(item.name)?.style.let { it != null && it != "doc" }) Kind.TEXT else null
                if (kind != null) Nav.go(Screen.Viewer(item.path, kind))
                else scope.launch {
                    withContext(Dispatchers.IO) { runCatching { Engine.materialize(item.path) } }
                        .onSuccess { openExternal(context, it) }
                        .onFailure { Ops.say(it.message ?: tr("Gagal membuka")) }
                }
            }
        }
    }

    BackHandler(drawer.isOpen || state.selected.isNotEmpty() || state.searching || state.canReturn || !state.atEntry) {
        when {
            drawer.isOpen -> scope.launch { drawer.close() }
            state.selected.isNotEmpty() -> state.selected.clear()
            state.searching -> { state.searching = false; state.query = "" }
            state.canReturn -> { state.goBack(); scope.launch { drawer.open() } }
            state.folder != null -> state.folder = null
            category != null -> state.category = null
            path != state.home -> state.open(if (path == "/" || Engine.volumeRoot(path) == path) state.home else parentOf(path))
            else -> Nav.back()
        }
    }

    ModalNavigationDrawer(
        drawerState = drawer,
        gesturesEnabled = drawer.isOpen,
        drawerContent = { ModalDrawerSheet(drawerWidth()) { DrawerContent { scope.launch { drawer.close() } } } },
    ) {
        Box(Modifier.fillMaxSize()) {
            val top = with(LocalDensity.current) { header.toDp() }
            val padding = PaddingValues(top = top + 4.dp, bottom = 140.dp, end = 16.dp)
            Box(Modifier.fillMaxSize().hazeSource(haze)) {
                Backdrop()
                if (listing != null) key(scrollKey) {
                    if (Opts.grid) {
                        LazyVerticalGrid(GridCells.Adaptive(100.dp), Modifier.fillMaxSize(), gridState, contentPadding = padding) {
                            items(shown, key = { it.path }) { f ->
                                val mark = if (state.selected.isEmpty() || grouped && f.dir) null
                                    else f.path in state.selected
                                GridCell(f, f.path == flash, mark, { click(f) }, { pick(f) })
                            }
                        }
                    } else {
                        LazyColumn(Modifier.align(Alignment.TopCenter).widthIn(max = 840.dp).fillMaxSize(), listState,
                            contentPadding = padding) {
                            items(shown, key = { it.path }) { f ->
                                FileRow({ click(f) }, { pick(f) }, f.path in state.selected || f.path == flash, end = 0.dp) {
                                    FileIcon(f, 44.dp)
                                    val info = remember(f) {
                                        if (f.dir) fmtTime(f.time) else "${fmtSize(context, f.size)} · ${fmtTime(f.time)}"
                                    }
                                    RowText(if (f.link) tr("{0} · Tautan", f.name) else f.name,
                                        if (!grouped && (category?.exts == null && category != null || state.query.isNotBlank()))
                                            "$info · ${File(parentOf(f.path)).name}" else info)
                                    // Mode pilih: titik tiga berganti lingkaran centang.
                                    if (state.selected.isEmpty()) IconBtn("more", tr("Pilih")) { pick(f) }
                                    else if (!(grouped && f.dir)) Box(Modifier.size(48.dp), Alignment.Center) {
                                        SelectMark(f.path in state.selected)
                                    }
                                }
                            }
                        }
                    }
                }
                if (shown.isEmpty() && listing != null) {
                    Column(Modifier.align(Alignment.Center).padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(if (locked) tr("Folder ini dibatasi Android.") else error ?: tr("Tidak ada file"), textAlign = TextAlign.Center)
                        if (locked) Button({ Nav.go(Screen.Adb) }) { Text(tr("Buka dengan ADB atau root")) }
                    }
                }
                if (listing == null) CircularProgressIndicator(Modifier.align(Alignment.Center))
            }

            Header(Modifier.onSizeChanged { header = it.height }.statusBarsPadding().padding(8.dp).widthIn(max = 840.dp).glass(haze),
                selectable) { scope.launch { drawer.open() } }

            val side = Modifier.align(Alignment.CenterEnd).padding(top = top + 4.dp, bottom = 140.dp)
            if (listing != null) { if (Opts.grid) FastScroller(gridState, side) else FastScroller(listState, side) }

            BottomBar(selectable, haze)
        }
    }
    BrowserDialogs()
}

/** Baris daftar berbentuk kartu. */
@Composable
fun FileRow(
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    selected: Boolean,
    end: Dp = 12.dp,
    content: @Composable RowScope.() -> Unit,
) {
    Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = end, top = 3.dp, bottom = 3.dp)
        .clip(RoundedCornerShape(16.dp))
        .background(if (selected) cardColor(isDark(), true) else surfaceColor())
        .combinedClickable(onClick = onClick, onLongClick = onLongClick)
        .heightIn(min = 64.dp).padding(start = 12.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically, content = content)
}

@Composable
fun RowScope.RowText(title: String, subtitle: String) {
    Column(Modifier.weight(1f).padding(start = 12.dp)) {
        Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 15.sp, lineHeight = 20.sp)
        Text(subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp, lineHeight = 16.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Lingkaran pilihan: kosong, atau biru bercentang bila dipilih. */
@Composable
private fun SelectMark(checked: Boolean, modifier: Modifier = Modifier) {
    val color = MaterialTheme.colorScheme.primary
    Box(modifier.size(24.dp).clip(CircleShape)
        .background(if (checked) color else surfaceColor())
        .border(2.dp, if (checked) color else MaterialTheme.colorScheme.onSurfaceVariant.copy(.5f), CircleShape),
        contentAlignment = Alignment.Center) {
        if (checked) Icon(ic("check"), tr("Dipilih"), Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onPrimary)
    }
}

@Composable
private fun GridCell(item: Item, flash: Boolean, mark: Boolean?, onClick: () -> Unit, onLongClick: () -> Unit) {
    Box(Modifier.padding(4.dp).clip(RoundedCornerShape(16.dp))
        .background(if (flash || item.path in BrowserState.selected) cardColor(isDark(), true) else surfaceColor())
        .combinedClickable(onClick = onClick, onLongClick = onLongClick)) {
        Column(Modifier.fillMaxWidth().padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            FileIcon(item, 60.dp)
            Text(item.name, maxLines = 2, minLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 12.sp,
                textAlign = TextAlign.Center)
        }
        if (mark != null) SelectMark(mark, Modifier.align(Alignment.TopEnd).padding(6.dp))
    }
}

@Composable
private fun Header(modifier: Modifier, shown: List<Item>, openDrawer: () -> Unit) {
    val state = BrowserState
    var menu by remember { mutableStateOf(false) }
    Column(modifier.padding(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconBtn("menu", "Menu", onClick = openDrawer)
            val title = when {
                state.selected.isNotEmpty() -> tr("{0} dipilih", state.selected.size)
                state.folder != null -> File(state.folder!!).name
                state.category != null -> categoryName(state.category!!.title)
                state.path == state.home -> tr("Penyimpanan")
                state.path == "/" -> "Root"
                else -> File(state.path).name
            }
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            IconBtn("search", tr("Cari")) { state.searching = !state.searching; state.query = ""; state.only = 0 }
            Box {
                IconBtn("more", tr("Opsi lain")) { menu = true }
                DropdownMenu(menu, { menu = false }) {
                    @Composable
                    fun entry(label: String, last: Boolean = false, go: () -> Unit) {
                        DropdownMenuItem(text = { Text(label) }, onClick = { menu = false; go() })
                        if (!last) Separator()
                    }
                    entry(tr("Pilih semua")) { state.selected.clear(); state.selected.addAll(shown.map { it.path }) }
                    entry(if (Opts.grid) tr("Tampilan daftar") else tr("Tampilan kotak")) { Opts.grid = !Opts.grid; Opts.save() }
                    entry(if (Opts.hidden) tr("Sembunyikan file tersembunyi") else tr("Tampilkan file tersembunyi")) {
                        Opts.hidden = !Opts.hidden; Opts.save()
                    }
                    entry(tr("Tab baru")) { state.newTab(state.path) }
                    if (state.tabs.size > 1) entry(tr("Tutup tab")) { state.closeTab() }
                    entry(tr("Tandai folder ini")) { bookmark(state.path) }
                    entry(tr("Segarkan"), last = true) { Ops.refresh() }
                }
            }
        }
        if (state.tabs.size > 1) Row(Modifier.horizontalScroll(rememberScrollState())) {
            state.tabs.forEachIndexed { i, dir ->
                FilterChip(selected = i == state.tab, onClick = { state.tab = i; state.reset() },
                    label = { Text(if (dir == state.home) tr("Penyimpanan") else File(dir).name.ifEmpty { "/" }) },
                    modifier = Modifier.padding(end = 6.dp))
            }
        }
        if (state.category == null) Row(Modifier.horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically) {
            val path = state.path
            val base = if (path.startsWith(state.home)) state.home else "/"
            var at = base
            Text(if (base == "/") "/" else "Internal",
                Modifier.clickable { state.open(base) }.padding(horizontal = 8.dp, vertical = 4.dp))
            path.removePrefix(base).split('/').filter { it.isNotEmpty() }.forEach { part ->
                at = at.trimEnd('/') + "/" + part
                val target = at
                Icon(ic("chevron"), null, Modifier.size(16.dp))
                Text(part, Modifier.clickable { state.open(target) }.padding(horizontal = 4.dp, vertical = 4.dp))
            }
        }
        if (state.searching) {
            OutlinedTextField(state.query, { state.query = it }, Modifier.fillMaxWidth(),
                placeholder = { Text(tr("Cari nama file")) }, singleLine = true, shape = CircleShape,
                leadingIcon = { Icon(ic("search"), null) },
                colors = OutlinedTextFieldDefaults.colors(focusedContainerColor = surfaceColor(),
                    unfocusedContainerColor = surfaceColor(), unfocusedBorderColor = Color.Transparent))
            if (state.category == null) Row {
                listOf(tr("Semua"), "Folder", "File").forEachIndexed { i, label ->
                    FilterChip(selected = state.only == i, onClick = { state.only = i },
                        label = { Text(label) }, modifier = Modifier.padding(end = 6.dp))
                }
            }
        }
    }
}

private fun bookmark(path: String) {
    val prefs = Prefs(Engine.app)
    prefs.bookmarks = prefs.bookmarks + path
    Ops.say(tr("Ditandai"))
}

@Composable
private fun BottomBar(shown: List<Item>, haze: HazeState) {
    val context = LocalContext.current
    val state = BrowserState
    var more by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    var converting by remember { mutableStateOf<List<java.io.File>?>(null) }
    converting?.let { ConvertDialog(it) { converting = null } }
    var crypting by remember { mutableStateOf<List<String>?>(null) }
    crypting?.let { paths -> CryptoDialog(false, { crypting = null }) { m, d, p -> cryptFiles(paths, m, d, p) } }
    val selected = state.selected.toList()
    val clip = state.clipboard
    val canAdd = selected.isEmpty() && clip == null && state.category == null
    LaunchedEffect(canAdd, state.path) { adding = false }

    val bar = when {
        selected.isNotEmpty() -> listOf(
            BarItem("copy", tr("Salin")) { state.clipboard = Clip(selected, false); state.selected.clear() },
            BarItem("move", tr("Pindah")) { state.clipboard = Clip(selected, true); state.selected.clear() },
            BarItem("delete", tr("Hapus")) { dialog = Dialog.Delete(selected) },
            BarItem("share", tr("Bagikan")) { share(context, selected) },
            BarItem("more", tr("Lainnya")) { more = true },
        )
        clip != null -> listOf(
            BarItem("paste", tr("Tempel {0} item", clip.paths.size), state.category == null) { startPaste(state.path) },
            BarItem("folder", tr("Folder baru"), state.category == null) { dialog = Dialog.NewName(true) },
            BarItem("close", tr("Batal")) { state.clipboard = null },
        )
        else -> listOf(
            BarItem("home", tr("Beranda")) { adding = false; Nav.home() },
            BarItem("folder", "File") { adding = false; state.enter(state.home) },
            BarItem("add", tr("Tambah"), state.category == null) { adding = !adding },
            BarItem("sort", tr("Urutkan")) { adding = false; dialog = Dialog.Sort },
            BarItem("terminal", "Terminal") { adding = false; openTerminalAt(state.path) },
        )
    }

    Box(Modifier.fillMaxSize()) {
        if (adding && canAdd) {
            // Ketuk di luar atau tombol kembali menutup pilihan.
            BackHandler { adding = false }
            Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { adding = false } })
        }
        Column(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(12.dp, 8.dp)
            .widthIn(max = 420.dp).fillMaxWidth()) {
            val origin = TransformOrigin(.5f, 1f)
            AnimatedVisibility(adding && canAdd, Modifier.align(Alignment.CenterHorizontally),
                enter = fadeIn() + scaleIn(spring(.6f, 500f), initialScale = .6f, transformOrigin = origin),
                exit = fadeOut() + scaleOut(targetScale = .8f, transformOrigin = origin)) {
                LiquidBar(listOf(
                    BarItem("file", "File") { adding = false; dialog = Dialog.NewName(false) },
                    BarItem("folder", "Folder") { adding = false; dialog = Dialog.NewName(true) },
                ), haze, Modifier.padding(bottom = 12.dp).width(208.dp))
            }
            // Penanda "Files" hanya pada bar navigasi, bukan bar aksi pilih/tempel.
            LiquidBar(bar, haze, selected = if (selected.isEmpty() && clip == null) 1 else -1)
        }
    }

    if (more && selected.isNotEmpty()) {
        val single = if (selected.size == 1) shown.find { it.path == selected[0] } else null
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        actions += tr("Pilih semua") to { state.selected.clear(); state.selected.addAll(shown.map { it.path }); Unit }
        if (single != null) {
            actions += tr("Ganti nama") to { dialog = Dialog.Rename(single.path) }
            actions += tr("Properti") to { dialog = Dialog.Properties(single) }
            if (single.dir) {
                actions += tr("Buka di tab baru") to { state.newTab(single.path) }
                actions += tr("Tandai") to { bookmark(single.path); state.selected.clear() }
                actions += tr("Terminal di sini") to { openTerminalAt(single.path) }
            } else {
                actions += tr("Buka dengan aplikasi lain") to {
                    Ops.scope.launch {
                        withContext(Dispatchers.IO) { runCatching { Engine.materialize(single.path) } }
                            .onSuccess { openExternal(context, it) }
                            .onFailure { Ops.say(it.message ?: tr("Gagal")) }
                    }
                    Unit
                }
                actions += tr("Buka sebagai teks") to { Nav.go(Screen.Viewer(single.path, Kind.TEXT)) }
                actions += tr("Buka sebagai hex") to { Nav.go(Screen.Viewer(single.path, Kind.HEX)) }
                if (single.ext in setOf("zip", "jar", "apk")) actions += "Edit arsip" to { Nav.go(Screen.ApkTool(single.path)) }
                if (single.ext in ARCHIVE_EXT || single.ext == "apk") {
                    actions += tr("Ekstrak di sini") to { extract(single.path, parentOf(single.path)); state.selected.clear() }
                }
            }
        } else {
            actions += tr("Ganti nama massal") to { dialog = Dialog.BatchRename(shown.filter { it.path in selected }) }
        }
        if (shown.none { it.dir && it.path in selected })
            actions += tr("Konversi file…") to { converting = selected.map { java.io.File(it) }; state.selected.clear() }
        if (shown.none { it.dir && it.path in selected })
            actions += "Enkripsi / Hash" to { crypting = selected.toList(); state.selected.clear() }
        actions += tr("Kompres ke ZIP") to { dialog = Dialog.Compress(selected) }
        actions += tr("Salin path") to { copyText(context, selected.joinToString("\n")) }
        ActionGrid("${selected.size} item", actions) { more = false }
    }
}

/** Ikon untuk tiap aksi di menu "Lainnya". */
private val ACTION_ICONS get() = mapOf(
    tr("Pilih semua") to "check", tr("Ganti nama") to "edit", tr("Ganti nama massal") to "edit",
    tr("Properti") to "info", tr("Buka di tab baru") to "add", tr("Tandai") to "bookmark",
    tr("Terminal di sini") to "terminal", tr("Buka dengan aplikasi lain") to "open", tr("Buka sebagai teks") to "file",
    tr("Buka sebagai hex") to "hex", tr("Ekstrak di sini") to "extract", tr("Konversi file…") to "reload",
    tr("Kompres ke ZIP") to "archive", tr("Salin path") to "copy",
)

/** Menu aksi dua kolom, tiap kotak dibatasi garis. */
@Composable
private fun ActionGrid(title: String, actions: List<Pair<String, () -> Unit>>, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title, maxLines = 2) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                HorizontalDivider()
                actions.chunked(2).forEach { row ->
                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                        row.forEachIndexed { i, (label, go) ->
                            if (i == 1) VerticalDivider()
                            Column(Modifier.weight(1f).fillMaxHeight().clickable { onDismiss(); go() }
                                .padding(6.dp, 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(ic(ACTION_ICONS[label] ?: "file"), null, Modifier.size(24.dp),
                                    tint = MaterialTheme.colorScheme.primary)
                                Text(label, Modifier.padding(top = 6.dp), fontSize = 12.sp, lineHeight = 15.sp,
                                    textAlign = TextAlign.Center)
                            }
                        }
                        if (row.size == 1) {
                            VerticalDivider()
                            Spacer(Modifier.weight(1f))
                        }
                    }
                    HorizontalDivider()
                }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text(tr("Tutup")) } })
}

fun openTerminalAt(path: String) {
    Nav.terminalDrawer = false
    TerminalRequest.cwd = path
    Nav.go(Screen.Terminal)
}

// Posisi gulir menu geser tetap diingat.
private val drawerScroll = androidx.compose.foundation.lazy.LazyListState()

@Composable
private fun DrawerContent(close: () -> Unit) {
    val context = LocalContext.current
    val state = BrowserState
    val changes by Ops.changes.collectAsState()
    val volumes = remember(changes, Language.english) {
        storageVolumes(context).map { v ->
            val free = runCatching { StatFs(v.path) }.getOrNull()
            val space = free?.let { tr(" · sisa {0} / {1}", fmtSize(context, it.availableBytes), fmtSize(context, it.totalBytes)) }
            v.name + (space ?: "") to v.path
        }
    }
    val marks = remember(changes) { Prefs(context).bookmarks.sorted() }

    @Composable
    fun entry(label: String, icon: String = "folder", go: () -> Unit) {
        NavigationDrawerItem(icon = { Icon(ic(icon), null) },label = { Text(label) }, selected = false,
            onClick = {
                // Kalau membuka layar lain, menu dibiarkan terbuka untuk saat kembali.
                val depth = Nav.stack.size
                state.jump(go)
                if (Nav.stack.size <= depth) close()
            })
        Separator()
    }

    @Composable
    fun heading(text: String) = Text(text, Modifier.padding(16.dp, 12.dp, 16.dp, 4.dp),
        style = MaterialTheme.typography.labelLarge)

    LazyColumn(Modifier.fillMaxHeight(), state = drawerScroll) {
        item {
            entry(tr("Beranda"), "home") { Nav.home() }
            heading(tr("Penyimpanan"))
            volumes.forEach { (label, dir) -> entry(label) { state.open(dir) } }
            listOf("Download" to tr("Unduhan"), "DCIM" to tr("Kamera"), "Pictures" to "Gambar", "Documents" to "Dokumen",
                "Music" to tr("Musik"), "Movies" to tr("Film")).forEach { (dir, label) ->
                entry(tr(label)) { state.open("${state.home}/$dir") }
            }
            heading(tr("Kategori"))
            CATEGORIES.forEach { c -> entry(categoryName(c.title), "file") { state.reset(); state.category = c } }
            heading(tr("Folder sistem"))
            entry("Android/data") { state.open("${state.home}/Android/data") }
            entry("Android/obb") { state.open("${state.home}/Android/obb") }
            entry("Root") { state.open("/") }
            if (marks.isNotEmpty()) heading(tr("Penanda"))
            marks.forEach { m ->
                Text(File(m).name.ifEmpty { "/" }, Modifier.fillMaxWidth().combinedClickable(
                    onClick = { close(); state.jump { state.open(m) } },
                    onLongClick = {
                        val p = Prefs(context)
                        p.bookmarks = p.bookmarks - m
                        Ops.refresh()
                    }).padding(28.dp, 14.dp))
                Separator()
            }
            heading(tr("Alat"))
            entry(tr("Tempat sampah"), "delete") { Nav.go(Screen.Trash) }
            entry(tr("Analisis penyimpanan"), "sort") { openAnalyzer() }
            entry(tr("Aplikasi"), "file") { Nav.go(Screen.Apps) }
            entry(tr("Modul tambahan"), "add") { Nav.go(Screen.Addons) }
            entry(tr("Server FTP"), "share") { Nav.go(Screen.Ftp) }
            entry(tr("ADB dan root"), "terminal") { Nav.go(Screen.Adb) }
            entry(tr("Remount partisi"), "edit") { dialog = Dialog.Remount(remountTarget(state.path)) }
            entry(tr("Edit build.prop"), "edit") { Nav.go(Screen.Viewer("/system/build.prop", Kind.TEXT)) }
            entry(tr("Pengaturan"), "gear") { Nav.go(Screen.Options) }
        }
    }
}

private fun batchName(item: Item, find: String, replace: String, pattern: String, n: Int): String {
    val dot = if (item.dir) -1 else item.name.lastIndexOf('.')
    val name = if (dot > 0) item.name.substring(0, dot) else item.name
    val ext = if (dot > 0) item.name.substring(dot) else ""
    val base = if (find.isEmpty()) name else name.replace(find, replace)
    return pattern.replace("{nama}", base).replace("{name}", base).replace("{n}", n.toString()) + ext
}

@Composable
private fun BrowserDialogs() {
    val context = LocalContext.current
    val state = BrowserState
    val close = { dialog = null }
    when (val d = dialog) {
        null -> Unit
        is Dialog.NewName -> Ask(if (d.folder) tr("Folder baru") else tr("File baru"), onDismiss = close) {
            val target = "${state.path.trimEnd('/')}/$it"
            state.query = ""
            state.searching = false
            quick(if (d.folder) "mkdir" else "touch", listOf(target), target)
        }
        is Dialog.Rename -> Ask(tr("Ganti nama"), File(d.path).name, onDismiss = close) {
            val target = "${parentOf(d.path).trimEnd('/')}/$it"
            quick("rename", listOf(d.path, target), target)
            state.selected.clear()
        }
        is Dialog.BatchRename -> {
            var find by remember { mutableStateOf("") }
            var replace by remember { mutableStateOf("") }
            var pattern by remember { mutableStateOf(tr("{nama}")) }
            val names = d.items.mapIndexed { i, f -> batchName(f, find, replace, pattern, i + 1) }
            val targets = d.items.zip(names).map { (f, n) -> "${parentOf(f.path).trimEnd('/')}/$n" }
            val ok = names.all { it.isNotBlank() && '/' !in it && it != "." && it != ".." } &&
                targets.toSet().size == targets.size
            AlertDialog(onDismissRequest = close, title = { Text(tr("Ganti nama {0} item", d.items.size)) },
                text = {
                    Column {
                        OutlinedTextField(find, { find = it }, label = { Text(tr("Cari")) }, singleLine = true)
                        OutlinedTextField(replace, { replace = it }, label = { Text(tr("Ganti dengan")) }, singleLine = true)
                        OutlinedTextField(pattern, { pattern = it }, label = { Text(tr("Pola: {nama} {n}")) }, singleLine = true)
                        Text(names.take(3).joinToString("\n") + if (ok) "" else tr("\nNama bentrok atau tidak valid"))
                    }
                },
                confirmButton = {
                    TextButton({
                        close()
                        state.selected.clear()
                        Ops.run(tr("Mengganti nama"), { report ->
                            d.items.zip(targets).forEachIndexed { i, (f, to) ->
                                if (Ops.cancelled) return@forEachIndexed
                                if (f.path != to) Engine.call("rename", listOf(f.path, to))
                                report(Progress(i + 1L, d.items.size.toLong(), f.name))
                            }
                        })
                    }, enabled = ok) { Text(tr("Ganti")) }
                },
                dismissButton = { TextButton(close) { Text(tr("Batal")) } })
        }
        is Dialog.Delete -> {
            val canTrash = d.paths.all { Engine.volumeRoot(it) != null && "/.SdTrash/" !in it }
            var toTrash by remember { mutableStateOf(Opts.trash) }
            AlertDialog(onDismissRequest = close, title = { Text(tr("Hapus {0} item?", d.paths.size)) },
                text = {
                    Column {
                        Text(d.paths.take(5).joinToString("\n") { File(it).name })
                        if (canTrash) Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(toTrash, { toTrash = it })
                            Text(tr("Pindahkan ke tempat sampah"))
                        }
                        if (!canTrash || !toTrash) Text(tr("Dihapus permanen."), color = MaterialTheme.colorScheme.error)
                    }
                },
                confirmButton = { TextButton({ close(); delete(d.paths, canTrash && toTrash) }) { Text(tr("Hapus")) } },
                dismissButton = { TextButton(close) { Text(tr("Batal")) } })
        }
        is Dialog.Conflict -> Menu(tr("Sudah ada: ") + d.names.split('\u001e').let {
            it.take(3).joinToString() + if (it.size > 3) " +${it.size - 3}" else ""
        }, listOf(
            tr("Timpa") to { paste(d.dest, d.clip, "1") },
            tr("Lewati yang sudah ada") to { paste(d.dest, d.clip, "2") },
            tr("Simpan keduanya") to { paste(d.dest, d.clip, "3") },
        ), close)
        is Dialog.Compress -> {
            var name by remember { mutableStateOf(File(d.paths.first()).nameWithoutExtension + ".zip") }
            var password by remember { mutableStateOf("") }
            val dest = if (state.category == null) state.path else parentOf(d.paths.first())
            AlertDialog(onDismissRequest = close, title = { Text(tr("Kompres ZIP")) },
                text = {
                    Column {
                        OutlinedTextField(name, { name = it }, label = { Text(tr("Nama")) }, singleLine = true)
                        OutlinedTextField(password, { password = it }, label = { Text(tr("Password opsional")) },
                            singleLine = true)
                    }
                },
                confirmButton = {
                    TextButton({
                        close()
                        Ops.command(tr("Mengompres"), "zip", listOf("${dest.trimEnd('/')}/$name", password) + d.paths) {
                            state.selected.clear()
                        }
                    }, enabled = name.isNotBlank() && '/' !in name) { Text(tr("Buat")) }
                },
                dismissButton = { TextButton(close) { Text(tr("Batal")) } })
        }
        is Dialog.Password -> Ask(tr("Password arsip"), secret = true, valid = { it.isNotEmpty() }, onDismiss = close) {
            extract(d.archive, d.dest, it)
        }
        is Dialog.Properties -> {
            val f = d.item
            val stat by produceState<List<String>?>(null, f.path) {
                value = withContext(Dispatchers.IO) {
                    runCatching { Engine.call("stat", listOf(f.path)).split('\u001f') }.getOrNull()
                }
            }
            val details = stat?.let { s ->
                tr("Lokasi: {0}\n", parentOf(f.path)) +
                    tr("Ukuran: {0}\n", fmtSize(context, s[2].toLong())) +
                    (if (f.dir) tr("Isi: {0} file, {1} folder\n", s[0], (s[1].toLong() - 1).coerceAtLeast(0)) else "") +
                    tr("Diubah: {0}\nIzin: {1}\nUID/GID: {2}/{3}", fmtTime(f.time), s[3], s[4], s[5]) +
                    (if (f.link) "\nSymlink" else "")
            } ?: tr("Menghitung…")
            Info(f.name, details, close) {
                if (!f.dir) TextButton({
                    close()
                    Ops.command(tr("Menghitung checksum"), "hash", listOf(f.path)) {
                        val h = it.split('\u001f')
                        dialog = Dialog.Result("Checksum ${f.name}", "MD5\n${h[0]}\n\nSHA-1\n${h[1]}\n\nSHA-256\n${h[2]}")
                    }
                }) { Text(tr("Hitung MD5 / SHA")) }
                if (!f.path.startsWith("/storage/")) TextButton({ dialog = Dialog.Chmod(f) }) { Text(tr("Ubah izin")) }
            }
        }
        is Dialog.Result -> Info(d.title, d.text, close)
        is Dialog.Chmod -> Ask(tr("Izin oktal"), d.item.mode.toString(8),
            valid = { it.matches(Regex("[0-7]{3,4}")) }, onDismiss = close) {
            quick("chmod", listOf(it, d.item.path))
        }
        is Dialog.Apk -> ApkDialog(d.path, close) { extract(d.path, parentOf(d.path)) }
        is Dialog.Remount -> RemountDialog(d.path, close)
        Dialog.Sort -> Menu(tr("Urutkan"), listOf(tr("Nama"), tr("Ukuran"), tr("Tanggal"), tr("Jenis")).mapIndexed { i, label ->
            val mark = if (Opts.sortBy == i) (if (Opts.sortDesc) " ↓" else " ↑") else ""
            (label + mark) to {
                Opts.sortDesc = if (Opts.sortBy == i) !Opts.sortDesc else false
                Opts.sortBy = i
                Opts.save()
            }
        }, close)
    }
}

/** Partisi folder yang sedang dibuka; di luar partisi sistem berarti /system. */
private fun remountTarget(path: String) = if (path == "/" || Engine.isSystem(path)) path else "/system"

@Composable
private fun RemountDialog(path: String, close: () -> Unit) {
    var info by remember { mutableStateOf<List<String>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(true) }
    fun ask(cmd: String, vararg args: String) {
        busy = true
        Ops.scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { Engine.asRoot(cmd, *args).split('\u001f') } }
            result.onSuccess { info = it; error = null }.onFailure { error = it.message ?: tr("Gagal") }
            busy = false
        }
    }
    LaunchedEffect(path) { ask("mountinfo", path) }
    val readOnly = info?.getOrNull(2) == "1"
    AlertDialog(onDismissRequest = close, title = { Text(tr("Remount partisi")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                info?.let { (point, type) ->
                    val status = if (readOnly) tr("Hanya baca") else tr("Baca dan tulis")
                    Text(tr("Partisi: {0}\nFilesystem: {1}\nStatus: {2}", point, type, status))
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            if (info != null) TextButton({ ask("remount", path, if (readOnly) "rw" else "ro") }, enabled = !busy) {
                Text(if (readOnly) tr("Jadikan RW") else tr("Jadikan RO"))
            }
        },
        dismissButton = { TextButton(close) { Text(tr("Tutup")) } })
}

@Composable
private fun ApkDialog(path: String, close: () -> Unit, explore: () -> Unit) {
    val context = LocalContext.current
    val loaded by produceState<Pair<File?, String>>(null to tr("Membaca APK…"), path) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val file = Engine.materialize(path)
                val pm = context.packageManager
                val info = pm.getPackageArchiveInfo(file.path, 0)
                val app = info?.applicationInfo
                val text = if (info == null || app == null) tr("APK tidak bisa dibaca") else {
                    app.sourceDir = file.path
                    app.publicSourceDir = file.path
                    tr("{0}\n{1}\nVersi {2}\n", app.loadLabel(pm), info.packageName, info.versionName) +
                        "minSdk ${app.minSdkVersion}, targetSdk ${app.targetSdkVersion}\n${fmtSize(context, file.length())}"
                }
                file as File? to text
            }.getOrElse { null to (it.message ?: tr("Gagal")) }
        }
    }
    Info(File(path).name, loaded.second, close) {
        val file = loaded.first
        if (file != null) {
            TextButton({ close(); openExternal(context, file) }) { Text(tr("Pasang")) }
            TextButton({ close(); Nav.go(Screen.ApkTool(path)) }) { Text("APK Editor / Signing") }
            TextButton({ close(); explore() }) { Text(tr("Ekstrak isinya")) }
            TextButton({ close(); Nav.go(Screen.Viewer(path, Kind.ARCHIVE)) }) { Text(tr("Lihat isinya")) }
        }
    }
}
