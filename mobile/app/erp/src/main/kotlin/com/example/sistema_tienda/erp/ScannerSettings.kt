package com.example.sistema_tienda.erp

import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

internal enum class PosScanner { CAMERA, HID }
internal class ScannerPreference(private val local: LocalStore, private val camera: Boolean) {
    private val key = "pos_scanner_mode"
    fun read() = if (!camera || local.read(key) == PosScanner.HID.name) PosScanner.HID else PosScanner.CAMERA
    fun save(value: PosScanner) {
        require(camera || value == PosScanner.HID)
        local.write(key, value.name)
    }
}

@Composable
internal fun HidCapture(message: String, onScan: (String) -> Unit) {
    val focus = remember { FocusRequester() }
    val reader = remember { HidScannerAccumulator() }
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { focus.requestFocus() }
    OutlinedCard(Modifier.fillMaxWidth().clickable { focus.requestFocus() }.focusRequester(focus)
        .onFocusChanged { focused = it.isFocused; if (!focused) reader.reset() }
        .onPreviewKeyEvent { event ->
            if (event.type != KeyEventType.KeyDown || event.isAltPressed || event.isMetaPressed || event.isCtrlPressed)
                return@onPreviewKeyEvent false
            val now = System.nanoTime() / 1_000_000
            if (event.key in listOf(Key.Enter, Key.NumPadEnter, Key.Tab)) {
                val code = reader.finish(now)
                if (code != null) onScan(code)
                code != null
            } else {
                val value = event.utf16CodePoint
                if (value >= 32 && !Character.isISOControl(value)) { reader.input(value, now); true } else false
            }
        }.focusable()) {
        Text(if (focused) message else "Toca para activar el lector HID", Modifier.padding(12.dp),
            color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)
    }
}

@Composable
internal fun PosHeader(platform: PlatformUi, mode: PosScanner, enabled: Boolean, change: (PosScanner) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text("Ventas (POS)", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
        OutlinedButton(enabled = enabled, onClick = { open = true }) {
            WorkspaceIcon("barcodes")
            Text(if (mode == PosScanner.CAMERA) " Cámara" else " HID")
        }
    }
    if (!open) return
    var selected by remember { mutableStateOf(mode) }
    var devices by remember { mutableStateOf(emptyList<String>()) }
    var test by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(selected) {
        while (selected == PosScanner.HID) {
            devices = withContext(Dispatchers.IO) { runCatching { platform.scannerDevices() }.getOrDefault(emptyList()) }
            delay(2000)
        }
    }
    StoreDialog(onDismissRequest = { open = false }, title = { Text("Seleccionar escáner") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (platform.cameraSupported && !platform.isDesktop)
                FilterChip(selected == PosScanner.CAMERA, { selected = PosScanner.CAMERA }, label = { Text("Cámara") })
            FilterChip(selected == PosScanner.HID, { selected = PosScanner.HID }, label = { Text("Dispositivo escáner · USB / Bluetooth / HID") })
            if (selected == PosScanner.HID) {
                if (devices.isEmpty()) Text("El sistema no identifica lectores. Puedes probar el dispositivo aquí.")
                devices.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                HidCapture(test.ifBlank { "Dispara un escaneo de prueba para confirmar" }) {
                    test = "Lectura confirmada · $it"
                }
                Text("Configura el lector con sufijo Enter o Tab.", style = MaterialTheme.typography.bodySmall)
            }
            if (error.isNotBlank()) InlineMessage(error, true)
        }
    }, confirmButton = { StoreButton(onClick = {
        runCatching { change(selected) }.onSuccess { open = false }.onFailure { error = "No se pudo guardar la preferencia." }
    }) { Text("Guardar") } }, dismissButton = { TextButton(onClick = { open = false }) { Text("Cancelar") } })
}
