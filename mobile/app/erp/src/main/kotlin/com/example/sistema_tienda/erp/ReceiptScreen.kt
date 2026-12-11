package com.example.sistema_tienda.erp

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

fun ErpClient.fallbackReceiptStore(): ReceiptStore {
    val store = requireNotNull(session.value?.store)
    return ReceiptStore(store.id, store.code, store.name)
}

suspend fun ErpClient.loadReceiptStore(): ReceiptStore {
    val expected = snapshot()
    val fallback = fallbackReceiptStore()
    val stores = request("stores", auth = expected).asJsonObject.getAsJsonArray("items")
    val store = stores.map { it.asJsonObject }.firstOrNull { it.string("id") == fallback.id } ?: return fallback
    return ReceiptStore(store.string("id"), store.string("code"), store.string("name"), store.string("address"), store.string("phone"))
}

/** Reprinting is read-only: it never replays a sale, cancels a sale or reads current product prices. */
fun ErpClient.savedReceipt(sale: JsonObject, store: ReceiptStore): SaleReceipt {
    val cached = runCatching { receipts.load(scope(), sale.string("id")) }.getOrNull()
    if (cached != null && sale.objectRows("items").isEmpty()) {
        require(cached.store.id == sale.string("store_id") && cached.totalCents == sale.long("total_cents")) { "El comprobante archivado no coincide con la venta" }
        return cached.copy(status = sale.string("status").ifBlank { cached.status }).validated()
    }
    return SaleReceipt.fromSale(sale, store).copy(customerPhone = cached?.customerPhone)
}

@Composable
internal fun ReceiptDialog(api: ErpClient, sale: JsonObject, platform: PlatformUi, onClose: () -> Unit, detailError: String,
    extraAction: (@Composable () -> Unit)? = null) {
    var receipt by remember(sale) { mutableStateOf<SaleReceipt?>(null) }
    var error by remember(sale) { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var paper by remember {
        mutableStateOf(TicketPaper.entries.firstOrNull { it.name == runCatching { api.local.read("ticket_paper") }.getOrNull() } ?: TicketPaper.MM58)
    }
    val scope = rememberCoroutineScope()
    LaunchedEffect(sale) {
        try {
            val cached = runCatching { api.receipts.load(api.scope(), sale.string("id")) }.getOrNull()
            if (cached != null || sale.has("items")) receipt = api.savedReceipt(sale, cached?.store ?: api.fallbackReceiptStore())
            val store = try { api.loadReceiptStore() } catch (e: CancellationException) { throw e } catch (_: Exception) { receipt?.store ?: api.fallbackReceiptStore() }
            receipt = api.savedReceipt(sale, store)
            if (receipt?.itemsAvailable == true && cached == null) api.receipts.save(api.scope(), receipt!!)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "No se pudo recuperar el comprobante completo de esta venta" }
    }
    fun output(pdf: Boolean) {
        val current = receipt ?: return
        val target = platform.receiptOutput ?: return
        busy = true
        error = ""
        message = ""
        scope.launch {
            try { message = if (pdf) target.exportPdf(current, paper) else target.print(current, paper) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = if (pdf) "No se pudo exportar el PDF. Revisa el espacio disponible y vuelve a intentarlo" else "No se pudo completar la impresión. Revisa la conexión y el papel antes de reintentar" }
            finally { busy = false }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text("Comprobante de Venta") },
        text = {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                sale.string("customer_name").takeIf(String::isNotBlank)?.let { Text("Cliente: $it") }
                sale.string("customer_doc").takeIf(String::isNotBlank)?.let { Text("Documento: $it") }
                sale.string("customer_address").takeIf(String::isNotBlank)?.let { Text("Dirección: $it") }
                receipt?.customerPhone?.let { Text("Teléfono: $it") }
                if (detailError.isNotBlank()) InlineMessage(detailError, true)
                if (receipt?.itemsAvailable == false) InlineMessage("El servidor no proporciona los productos de esta venta y este dispositivo no conserva su comprobante. Solo puedes imprimir o exportar un resumen con su total.")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TicketPaper.entries.forEach { option -> FilterChip(paper == option, {
                        paper = option
                        runCatching { api.local.write("ticket_paper", option.name) }
                            .onFailure { error = "No se pudo guardar el ancho de papel." }
                    }, enabled = !busy, label = { Text(option.label) }) }
                }
                receipt?.let { value ->
                    val preview = remember(value, paper) {
                        runCatching { TicketFormatter.lines(value, paper).joinToString("\n") { TicketFormatter.aligned(it, paper.columns) } }
                    }
                    if (preview.isSuccess) {
                        Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                            Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(12.dp)) {
                                Text(preview.getOrThrow(), fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 16.sp, softWrap = false)
                            }
                        }
                    } else InlineMessage("No se pudo preparar la vista previa del comprobante.", true)
                }
                if (error.isNotBlank()) InlineMessage(error, true)
                if (message.isNotBlank()) Text(message)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (receipt != null) {
                    Button(onClick = { output(false) }, enabled = !busy && platform.receiptOutput != null, modifier = Modifier.fillMaxWidth()) { Text("Imprimir ticket") }
                    OutlinedButton(onClick = { output(true) }, enabled = !busy && platform.receiptOutput != null, modifier = Modifier.fillMaxWidth()) { Text("Exportar PDF") }
                }
                if (!busy) extraAction?.invoke()
            }
        },
        confirmButton = { TextButton(enabled = !busy, onClick = onClose) { Text("Cerrar") } },
    )
}
