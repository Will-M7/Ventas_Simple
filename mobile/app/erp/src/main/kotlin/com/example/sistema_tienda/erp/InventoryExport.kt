package com.example.sistema_tienda.erp

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

class SavedInventory(val location: String, val open: suspend () -> Unit)

@Composable
internal fun ExportDialog(api: ErpClient, platform: PlatformUi, query: String, close: () -> Unit) {
    var saved by remember { mutableStateOf<SavedInventory?>(null) }
    var share by remember { mutableStateOf<(suspend () -> Unit)?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("ALL") }
    val scope = rememberCoroutineScope()
    fun perform(action: suspend () -> Unit) {
        busy = true
        error = ""
        scope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = administrationError(e, "No se pudo completar la operación. Revisa las aplicaciones disponibles.") }
            finally { busy = false }
        }
    }
    StoreDialog(onDismissRequest = { if (!busy) close() }, title = { Text("Exportar productos") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val file = saved
            if (file == null) {
                if (query.isNotEmpty()) Text("Búsqueda · $query")
                LabeledChoice("Existencias", status, listOf("ALL" to "Todas", "EN_STOCK" to "En stock",
                    "STOCK_BAJO" to "Stock bajo", "SIN_STOCK" to "Sin stock"), !busy) { status = it }
                listOf("xlsx" to "Excel (.xlsx)", "pdf" to "PDF (.pdf)").forEach { (format, label) ->
                    OutlinedButton(enabled = !busy, onClick = { perform {
                        val bytes = api.downloadInventory(format, query, status)
                        val name = "Inventario-${System.currentTimeMillis()}.$format"
                        val mime = if (format == "pdf") "application/pdf" else "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                        saved = platform.saveInventory(bytes, mime, name)
                        platform.shareLabel?.let { send -> share = { send(bytes, mime, name) } }
                    } }) { Text(label) }
                }
            } else {
                Text("Guardado en " + file.location)
                Row {
                    OutlinedButton(enabled = !busy, onClick = { perform(file.open) }) { Text("Abrir") }
                    share?.let { send -> TextButton(enabled = !busy, onClick = { perform(send) }) { Text("Compartir") } }
                }
            }
            if (busy) LoadingRows(compact = true)
            if (error.isNotBlank()) InlineMessage(error, true)
        }
    }, confirmButton = { TextButton(enabled = !busy, onClick = close) { Text("Cerrar") } })
}
