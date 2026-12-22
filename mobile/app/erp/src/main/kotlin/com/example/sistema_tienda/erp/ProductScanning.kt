package com.example.sistema_tienda.erp

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay

internal suspend fun ErpClient.lookupProductCode(raw: String, forSale: Boolean): Product {
    return findProductCode(raw, forSale) ?: throw IllegalArgumentException("Código no encontrado en esta sucursal")
}

internal suspend fun ErpClient.findProductCode(raw: String, forSale: Boolean): Product? {
    val code = raw.trim()
    require(code.isNotEmpty() && code.length <= 64) { "Código no encontrado en esta sucursal" }
    val escaped = code.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
    val matches = mutableListOf<Product>()
    var offset = 0
    do {
        val (page, total) = products(escaped, offset, forSale, exactCode = code)
        matches += page.filter {
            it.is_active && (!forSale || it.is_configured && it.stock > 0 && it.sale_price_cents != null) &&
                (it.barcode == code || it.internal_code == code || it.sku == code)
        }
        offset += page.size
        if (page.isEmpty() || offset >= total) break
        check(offset <= 999970) { "No se pudo completar la búsqueda por código" }
    } while (true)
    val exact = matches.distinctBy { it.id }
    require(exact.size <= 1) { "El código coincide con varios productos de esta sucursal" }
    return exact.singleOrNull()
}

/** Keeps the existing HID framing and serializes accepted scans before returning to the cart. */
@Composable
internal fun ContinuousProductScan(platform: PlatformUi, startCamera: Boolean = !platform.isDesktop && platform.cameraSupported && !platform.hasPhysicalScanner(), onStop: () -> Unit, onScan: suspend (String) -> String) {
    val receiver by rememberUpdatedState(onScan)
    val queue = remember { Channel<String>(32) }
    val reader = remember { HidScannerAccumulator() }
    val focus = remember { FocusRequester() }
    var camera by remember { mutableStateOf(startCamera && !platform.isDesktop && platform.cameraSupported) }
    var notice by remember { mutableStateOf("") }
    var pending by remember { mutableIntStateOf(0) }
    var stopping by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    fun submit(code: String) {
        if (stopping) return
        if (queue.trySend(code).isSuccess) pending++
        else { failed = true; notice = "Espera a que se procesen los códigos pendientes." }
    }
    fun stop() {
        camera = false
        stopping = true
        if (pending == 0) onStop()
    }
    DisposableEffect(queue) { onDispose { queue.close() } }
    LaunchedEffect(queue) {
        for (code in queue) {
            try {
                notice = receiver(code)
                failed = false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                notice = administrationError(e, "No se pudo agregar el producto.")
                failed = true
            }
            platform.scanFeedback(!failed)
            pending--
            if (stopping && pending == 0) { onStop(); break }
        }
    }
    LaunchedEffect(camera) { if (!camera) focus.requestFocus() }
    if (camera) {
        platform.continuousCamera(notice, failed, ::submit, ::stop)
        return
    }
    Column(
        Modifier.fillMaxWidth().focusRequester(focus).onPreviewKeyEvent { event ->
            if (camera || stopping || event.type != KeyEventType.KeyDown || event.isCtrlPressed || event.isAltPressed || event.isMetaPressed)
                return@onPreviewKeyEvent false
            val now = System.nanoTime() / 1_000_000
            if (event.key == Key.Enter || event.key == Key.NumPadEnter || event.key == Key.Tab) {
                reader.finish(now)?.let(::submit)
                true
            } else {
                val code = event.utf16CodePoint
                if (code >= 32 && !Character.isISOControl(code)) { reader.input(code, now); true }
                else { reader.reset(); false }
            }
        }.focusable(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(if (pending > 0) "Procesando $pending lecturas" else "Escaneo continuo activo")
        if (notice.isNotBlank()) InlineMessage(notice, failed)
        if (!platform.isDesktop && platform.cameraSupported && !camera) OutlinedButton(onClick = { reader.reset(); camera = true }, enabled = !stopping) {
            Text("Escanear con cámara")
        }
        OutlinedButton(onClick = ::stop, enabled = !stopping, modifier = Modifier.fillMaxWidth()) { Text("Detener escaneo") }
    }
}

@Composable
internal fun ProductSearch(
    api: ErpClient,
    enabled: Boolean,
    include: (Product) -> Boolean,
    forSale: Boolean = false,
    onPick: (Product) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var rows by remember { mutableStateOf<List<Product>>(emptyList()) }
    var problem by remember { mutableStateOf("") }
    LaunchedEffect(query, enabled, forSale, api.session.value?.activeStoreId) {
        rows = emptyList()
        problem = ""
        if (!enabled || query.isBlank()) return@LaunchedEffect
        delay(250)
        try {
            rows = api.products(query.trim(), 0, forSale).first.filter(include)
            if (rows.isEmpty()) problem = "No se encontraron productos."
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { problem = administrationError(e, "No se pudo buscar productos.") }
    }
    OutlinedTextField(query, { query = it.take(60) }, enabled = enabled, singleLine = true,
        label = { Text("Nombre, código, categoría o marca") }, modifier = Modifier.fillMaxWidth())
    if (problem.isNotBlank() && enabled) Text(problem, style = MaterialTheme.typography.bodySmall)
    if (enabled && query.isNotBlank() && rows.isEmpty() && problem.isBlank()) LoadingRows(compact = true)
    if (enabled) rows.take(8).forEachIndexed { index, product ->
        TextButton(modifier = Modifier.fillMaxWidth().enter(index), onClick = { onPick(product); query = "" }) {
            Text(product.name + (product.internal_code ?: product.barcode)?.let { " · $it" }.orEmpty())
        }
    }
}
