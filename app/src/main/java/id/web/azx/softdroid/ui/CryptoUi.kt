package id.web.azx.softdroid.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import id.web.azx.softdroid.core.Crypto
import id.web.azx.softdroid.core.Ops

@Composable
fun CryptoDialog(textMode: Boolean, onDismiss: () -> Unit, onRun: (String, Boolean, String) -> Unit) {
    var picked by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    val p = picked
    if (p == null) AlertDialog(onDismissRequest = onDismiss, title = { Text("Enkripsi / Hash") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Crypto.options(textMode).forEach { (label, method, decrypt) ->
                    TextButton({
                        if (Crypto.needsPassword(method)) picked = method to decrypt
                        else { onDismiss(); onRun(method, decrypt, "") }
                    }, Modifier.fillMaxWidth()) { Text(label) }
                }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text("Tutup") } })
    else Ask("Password ${p.first}", secret = true, valid = { it.isNotEmpty() }, onDismiss = onDismiss) {
        onRun(p.first, p.second, it)
    }
}

fun cryptFiles(paths: List<String>, method: String, decrypt: Boolean, password: String) {
    var message = ""
    Ops.run("Memproses", {
        val results = paths.map { runCatching { Crypto.file(it, method, decrypt, password) } }
        val failed = results.mapNotNull { it.exceptionOrNull() }
        message = if (failed.isEmpty()) "Tersimpan: " + results.joinToString { it.getOrThrow().name }
            else "${failed.size} gagal: ${failed.first().message ?: "password atau data salah"}"
        Unit
    }) { Ops.say(message) }
}
