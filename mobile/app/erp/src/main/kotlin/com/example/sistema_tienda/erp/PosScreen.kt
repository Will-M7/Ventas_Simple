package com.example.sistema_tienda.erp

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Platform-independent state holder. Persistence always precedes exposing an edited draft. */
class SaleViewModel(private val store: DraftStore, val scope: DraftScope) {
    var draft by mutableStateOf(store.load(scope)); private set
    fun update(next: SaleDraft) { store.save(scope, next); draft = next }
    fun begin(method: PaymentMethod, cashId: String?, cashCents: Long?): PendingSale {
        update(draft.begin(method, cashId, cashCents))
        return requireNotNull(draft.pending)
    }
    fun confirmed() = update(SaleDraft())
    fun rejected() = update(draft.copy(pending = null))
}

@Composable fun PosScreen(api: ErpClient, platform: PlatformUi, openCash: () -> Unit) {
    val loaded = remember { runCatching { SaleViewModel(api.drafts, api.scope()) } }
    val vm = loaded.getOrNull()
    if (vm == null) { Text(loaded.exceptionOrNull()?.message ?: "No se puede recuperar el borrador", color = MaterialTheme.colorScheme.error); return }
    val scope = rememberCoroutineScope()
    var products by remember { mutableStateOf<List<Product>>(emptyList()) }; var total by remember { mutableLongStateOf(0) }
    var query by remember { mutableStateOf("") }; var applied by remember { mutableStateOf("") }; var offset by remember { mutableIntStateOf(0) }
    val pendingBody = remember { vm.draft.pending?.let { JsonParser.parseString(it.payload).asJsonObject } }
    var method by remember { mutableStateOf(pendingBody?.string("payment_method")?.let { PaymentMethod.valueOf(it) } ?: PaymentMethod.EFECTIVO) }
    var cashValue by remember { mutableStateOf(pendingBody?.long("cash_amount_cents")?.let(::formatCents).orEmpty()) }
    var received by remember { mutableStateOf("") }; var cashId by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }; var loading by remember { mutableStateOf(false) }; var refresh by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }; var result by remember { mutableStateOf<JsonElement?>(null) }
    var reconcile by remember { mutableStateOf(false) }
    val p = api.session.value?.checker ?: return
    LaunchedEffect(applied, offset, refresh) {
        loading = true
        try {
            if (p.can("productos.ver")) { val page = api.products(applied, offset); products = page.first; total = page.second }
            else error = "Tu rol necesita productos.ver para consultar el catálogo del POS."
            if (p.can("caja.abrir_cerrar") || p.can("caja.ver_historial")) {
                cashId = api.request(api.storePath("cash-sessions/active")).asJsonObject["session"]?.takeUnless { it.isJsonNull }?.asJsonObject?.string("id")
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
        finally { loading = false }
    }
    val draft = vm.draft
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Total: S/ ${formatCents(draft.totalCents)}", style = MaterialTheme.typography.headlineSmall)
        if (draft.pending != null) {
            Text("Venta pendiente de confirmar. Carrito y medio bloqueados. Reintenta la misma venta para consultar o completar su resultado.", color = MaterialTheme.colorScheme.error)
            TextButton(enabled = !busy, onClick = { reconcile = true }) { Text("Reconciliar con el historial de ventas") }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ChoiceInput("Medio", method.name, payments, draft.editable && !busy) { method = PaymentMethod.valueOf(it) }
            if (method == PaymentMethod.MIXTO) OutlinedTextField(cashValue, { cashValue = it }, label = { Text("Componente efectivo S/") }, enabled = draft.editable && !busy, modifier = Modifier.width(210.dp))
            if (method == PaymentMethod.EFECTIVO) OutlinedTextField(received, { received = it }, label = { Text("Recibido S/ (para vuelto)") }, enabled = draft.editable && !busy, modifier = Modifier.width(210.dp))
        }
        if (method == PaymentMethod.EFECTIVO && received.isNotBlank()) {
            val amount = parseAmountToCents(received)
            Text(if (amount == null || amount < draft.totalCents) "El efectivo recibido debe cubrir el total" else "Vuelto: S/ ${formatCents(Math.subtractExact(amount, draft.totalCents))}")
        }
        if (method in listOf(PaymentMethod.EFECTIVO, PaymentMethod.MIXTO) && cashId == null && draft.pending == null) {
            Text("Necesitas una caja propia abierta en esta tienda para cobrar efectivo.")
            if (p.can("caja.abrir_cerrar")) OutlinedButton(onClick = openCash, enabled = !busy) { Text("Ir a abrir caja") }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button(enabled = !busy && draft.cart.isNotEmpty(), onClick = { scope.launch {
            busy = true; error = null
            try {
                if (draft.pending == null && method == PaymentMethod.EFECTIVO && received.isNotBlank()) require((parseAmountToCents(received) ?: -1) >= draft.totalCents) { "El efectivo recibido no cubre el total" }
                val pending = vm.begin(method, cashId, parseAmountToCents(cashValue))
                val response = api.request(api.storePath("sales"), "POST", JsonParser.parseString(pending.payload))
                vm.confirmed(); result = response; refresh++; received = ""; cashValue = ""
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                error = e.message ?: "Resultado desconocido. Reintenta la venta guardada."
                if (e is ApiError && e.status in listOf(400, 403, 422)) vm.rejected()
            } finally { busy = false }
        } }) { Text(if (busy) "Confirmando…" else if (draft.pending != null) "Reintentar misma venta" else "Confirmar venta") }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(query, { query = it }, enabled = draft.editable && !busy, label = { Text("Nombre, SKU o código") }, modifier = Modifier.width(240.dp), singleLine = true)
            OutlinedButton(enabled = draft.editable && !busy, onClick = { applied = query; offset = 0; refresh++ }) { Text("Buscar") }
            if (draft.editable && !busy) platform.scanner { code ->
                query = code; applied = code; offset = 0; refresh++
                // A scan only adds an exact SKU/barcode match; no guessed first search result.
                scope.launch {
                    try {
                        val match = api.products(code, 0).first.singleOrNull { it.barcode == code || it.sku == code }
                        requireNotNull(match) { "Código sin coincidencia exacta en esta tienda" }
                        vm.update(vm.draft.add(match))
                    } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
                }
            }
        }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item { Text("Carrito", style = MaterialTheme.typography.titleMedium) }
            items(draft.cart, key = { "cart-${it.product.id}" }) { line ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${line.quantity} × ${line.product.name} · S/ ${formatCents(Math.multiplyExact(line.product.sale_price_cents!!, line.quantity.toLong()))}", Modifier.weight(1f))
                    TextButton(enabled = draft.editable && !busy, onClick = { try { vm.update(vm.draft.decrease(line.product.id)) } catch (e: Exception) { error = e.message } }) { Text("−") }
                }
            }
            item { HorizontalDivider(); Text("Productos", style = MaterialTheme.typography.titleMedium) }
            items(products, key = { it.id }) { product ->
                Card { Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (product.image_path != null) platform.image(product)
                    Column(Modifier.weight(1f)) {
                        Text(product.name); Text("${product.sku} · stock ${product.stock}")
                        Text(product.sale_price_cents?.let { "S/ ${formatCents(it)}" } ?: "Sin precio configurado")
                    }
                    Button(enabled = draft.editable && !busy && product.is_active && product.is_configured && product.sale_price_cents != null && product.stock > 0,
                        onClick = { try { vm.update(vm.draft.add(product)) } catch (e: Exception) { error = e.message } }) { Text("+") }
                } }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(enabled = offset > 0 && !loading, onClick = { offset = (offset - 30).coerceAtLeast(0) }) { Text("Anterior") }
            Text("${products.size} / $total", Modifier.padding(top = 10.dp))
            TextButton(enabled = offset + 30 < total && offset < 999_970 && !loading, onClick = { offset += 30 }) { Text("Siguiente") }
        }
    }
    if (reconcile) AlertDialog(onDismissRequest = { reconcile = false }, title = { Text("Verificar venta pendiente") }, text = { Text("Consulta Ventas y busca operation_id ${draft.pending?.operationId}. Solo descarta el borrador después de verificar que la venta ya aparece confirmada. Si no aparece o hay dudas, conserva el borrador y reintenta el mismo UUID.") },
        confirmButton = { TextButton(onClick = { try { vm.confirmed(); reconcile = false } catch (e: Exception) { error = e.message } }) { Text("Verifiqué que ya está confirmada") } },
        dismissButton = { TextButton(onClick = { reconcile = false }) { Text("Conservar borrador") } })
    result?.let { response -> AlertDialog(onDismissRequest = { result = null }, title = { Text("Venta confirmada") }, text = { Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) { RecordValues(response.asJsonObject, true) } }, confirmButton = { TextButton(onClick = { result = null }) { Text("Continuar") } }) }
}
