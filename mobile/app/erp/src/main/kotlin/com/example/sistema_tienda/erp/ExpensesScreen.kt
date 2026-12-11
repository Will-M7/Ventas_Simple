package com.example.sistema_tienda.erp

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal data class ExpenseLineInput(val product: String = "", val quantity: String = "1", val cost: String = "", val name: String = "") {
    fun subtotal(): Long {
        val units = requireNotNull(quantity.toIntOrNull()) { "Revisa la cantidad" }
        val unitCost = requireNotNull(parseAmountToCents(cost)) { "Revisa el costo unitario" }
        require(units > 0 && unitCost >= 0) { "Revisa la cantidad y el costo unitario" }
        return Math.multiplyExact(units.toLong(), unitCost)
    }
}

internal fun addExpenseProduct(cart: List<ExpenseLineInput>, product: Product): List<ExpenseLineInput> {
    val existing = cart.indexOfFirst { it.product == product.id }
    if (existing < 0) {
        require(cart.size < 1000) { "El carrito admite hasta 1000 productos" }
        return cart + ExpenseLineInput(product.id, cost = product.average_cost_cents?.let(::formatCents).orEmpty(), name = product.name)
    }
    return cart.mapIndexed { index, line ->
        if (index == existing) line.copy(quantity = Math.addExact(line.quantity.toIntOrNull() ?: 0, 1).toString())
        else line
    }
}

private val operatingCategories = listOf(
    "PASAJES" to "Pasajes", "ENVIOS" to "Envíos", "LIMPIEZA" to "Productos de limpieza",
    "ALQUILER" to "Alquiler", "AGUA" to "Agua", "LUZ" to "Luz", "SERVICIOS" to "Servicios", "OTROS" to "Otros",
)
internal fun expensePayload(type: String, category: String, description: String, amount: String, source: String, lines: List<ExpenseLineInput>): JsonObject {
    require(source in listOf("CAJA_CHICA", "ADMINISTRACION"))
    return JsonObject().apply {
        addProperty("expense_type", type); addProperty("payment_source", source)
        if (type == "COMPRA_MERCADERIA") {
            require(lines.isNotEmpty()) { "Agrega un producto" }
            var total = 0L
            val items = lines.map { line ->
                val product = java.util.UUID.fromString(line.product).toString()
                val quantity = requireNotNull(line.quantity.toIntOrNull()) { "Revisa la cantidad" }; require(quantity > 0) { "La cantidad debe ser mayor que cero" }
                val cost = requireNotNull(parseAmountToCents(line.cost)) { "Revisa el costo unitario" }; require(cost >= 0) { "El costo no puede ser negativo" }
                total = Math.addExact(total, Math.multiplyExact(quantity.toLong(), cost))
                mapOf("product_id" to product, "quantity" to quantity, "unit_cost_cents" to cost)
            }
            require(total > 0) { "El total de la compra debe ser mayor que cero" }
            addProperty("description", description.ifBlank { "Compra de mercadería" }); addProperty("category", "MERCADERIA")
            addProperty("total_cents", total); add("items", com.google.gson.Gson().toJsonTree(items))
        } else {
            require(type == "GASTO_OPERATIVO")
            require(operatingCategories.any { it.first == category })
            require(description.isNotBlank()) { "Describe el gasto" }
            val total = requireNotNull(parseAmountToCents(amount)) { "Revisa el monto total" }; require(total > 0) { "El monto debe ser mayor que cero" }
            addProperty("description", description); addProperty("category", category); addProperty("total_cents", total)
        }
    }
}

@Composable
internal fun ExpensesScreen(api: ErpClient, platform: PlatformUi) {
    val store = remember { ExpenseDraftStore(api.local) }
    val draftScope = remember { api.scope() }
    val recovery = remember { runCatching { store.load(draftScope) } }
    var pending by remember { mutableStateOf(recovery.getOrNull()) }
    val initial = remember { pending?.let { com.google.gson.JsonParser.parseString(it.body).asJsonObject } ?: JsonObject() }
    var type by remember { mutableStateOf(initial.string("expense_type").ifBlank { "COMPRA_MERCADERIA" }) }
    var category by remember { mutableStateOf(initial.string("category").ifBlank { "LIMPIEZA" }) }
    var description by remember { mutableStateOf(initial.string("description")) }
    var amount by remember { mutableStateOf(initial.long("total_cents")?.let(::formatCents).orEmpty()) }
    var source by remember { mutableStateOf(initial.string("payment_source").ifBlank { "CAJA_CHICA" }) }
    var lines by remember { mutableStateOf(initial.objectRows("items").map {
        ExpenseLineInput(it.string("product_id"), it.long("quantity").toString(), formatCents(it.long("unit_cost_cents") ?: 0))
    }) }
    var scanning by remember { mutableStateOf(false) }
    var file by remember { mutableStateOf<Attachment?>(pending?.optionalAttachment()) }
    var rows by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var offset by remember { mutableIntStateOf(0) }
    var total by remember { mutableLongStateOf(0) }
    var from by remember { mutableStateOf("") }
    var to by remember { mutableStateOf("") }
    var range by remember { mutableStateOf(emptyMap<String, String>()) }
    var refresh by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val permissions = api.session.value!!.checker
    val editable = !busy && pending == null
    val payload = runCatching { expensePayload(type, category, description, amount, source, lines) }
    fun selectFile(bytes: ByteArray, mime: String) { runCatching { Attachment(bytes, mime).validated(true) }.onSuccess { file = it; error = "" }.onFailure { error = it.message.orEmpty() } }
    LaunchedEffect(refresh, offset, range) {
        if (!permissions.can("gastos.ver")) return@LaunchedEffect
        loading = true
        try {
            val data = api.request(api.storePath("expenses") + queryString(range + mapOf("limit" to "30", "offset" to "$offset"))).asJsonObject
            rows = data.objectRows("items"); total = data.long("total") ?: rows.size.toLong()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = administrationError(e, "No se pudo cargar el historial de gastos.") }
        finally { loading = false }
    }
    if (scanning) {
        ContinuousProductScan(platform, onStop = { scanning = false }) { code ->
            val product = api.lookupProductCode(code, forSale = false)
            lines = addExpenseProduct(lines, product)
            "Agregado: ${product.name}"
        }
        return
    }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (permissions.can("gastos.registrar")) {
            item("tabs") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("COMPRA_MERCADERIA" to "Gastos en productos", "GASTO_OPERATIVO" to "Gastos operativos").forEach { (mode, label) ->
                        FilterChip(selected = type == mode, enabled = editable, modifier = Modifier.weight(1f),
                            onClick = {
                                if (type != mode) { description = ""; file = null; error = ""; notice = "" }
                                type = mode
                            }, label = { Text(label) })
                    }
                }
            }
            item("origin") {
                LabeledChoice("Origen del pago", source, listOf("CAJA_CHICA" to "Caja Chica", "ADMINISTRACION" to "Administración"), editable) { source = it }
                if (pending != null) InlineMessage("Se reintentará la misma operación pendiente.")
            }
            if (type == "COMPRA_MERCADERIA") {
                if (editable && permissions.can("productos.ver")) item("search") {
                    Button(onClick = { scanning = true }, modifier = Modifier.fillMaxWidth()) { Text("Escanear productos") }
                    ProductSearch(api, enabled = true, include = { it.is_active }, onPick = { product ->
                        runCatching { addExpenseProduct(lines, product) }.onSuccess { lines = it; error = "" }
                            .onFailure { error = it.message ?: "No se pudo agregar el producto." }
                    })
                }
                itemsIndexed(lines, key = { index, line -> administrationItemKey("received", line.product, index) }) { index, line ->
                    Panel {
                        Text(line.name.ifBlank { "Producto del ingreso" }, style = MaterialTheme.typography.titleMedium)
                        OutlinedTextField(line.quantity, { value -> lines = lines.mapIndexed { i, other -> if (i == index) other.copy(quantity = value) else other } },
                            label = { Text("Cantidad recibida") }, singleLine = true, enabled = editable, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(line.cost, { value -> lines = lines.mapIndexed { i, other -> if (i == index) other.copy(cost = value) else other } },
                            label = { Text("Precio de ingreso (S/)") }, singleLine = true, enabled = editable, modifier = Modifier.fillMaxWidth())
                        runCatching { line.subtotal() }.getOrNull()?.let { Text("Subtotal: S/ ${formatCents(it)}") }
                        TextButton(enabled = editable, onClick = { lines = lines.filterNot { it.product == line.product } }) { Text("Quitar producto") }
                    }
                }
                item("purchase-total") {
                    payload.getOrNull()?.long("total_cents")?.let { StateLabel("Total de compra: S/ ${formatCents(it)}") }
                }
            } else item("operating") {
                LabeledChoice("Categoría", category, operatingCategories, editable) { category = it }
                OutlinedTextField(amount, { amount = it }, label = { Text("Monto total (S/)") }, singleLine = true, enabled = editable, modifier = Modifier.fillMaxWidth())
            }
            item("register") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(description, { description = it }, label = { Text(if (type == "GASTO_OPERATIVO") "Descripción" else "Descripción (opcional)") },
                        enabled = editable, modifier = Modifier.fillMaxWidth())
                    Text("Comprobante opcional", style = MaterialTheme.typography.titleSmall)
                    if (editable) {
                        platform.photoCapture?.invoke(::selectFile)
                        (platform.receiptPicker ?: platform.imagePicker).invoke(::selectFile)
                    }
                    file?.let {
                        StateLabel(if (it.mime == "application/pdf") "PDF adjunto" else "Imagen adjunta", success = true)
                        if (editable) TextButton(onClick = { file = null }) { Text("Quitar comprobante") }
                    }
                    if (recovery.isFailure) InlineMessage("No se pudo recuperar el gasto pendiente.", true)
                    Button(modifier = Modifier.fillMaxWidth(), enabled = !busy && recovery.isSuccess && (pending != null || payload.isSuccess), onClick = {
                        scope.launch {
                            val retrying = pending != null
                            busy = true; error = ""; notice = ""
                            try {
                                val command = pending ?: store.save(draftScope, payload.getOrThrow(), file).also { pending = it }
                                api.sendExpense(command)
                                store.clear(draftScope)
                                pending = null; file = null; description = ""; amount = ""; lines = emptyList()
                                notice = if (type == "COMPRA_MERCADERIA") "Ingreso registrado. Stock actualizado." else "Gasto registrado."
                                refresh++
                            } catch (e: CancellationException) { throw e }
                            catch (e: Exception) {
                                error = e.message ?: "No se pudo registrar el gasto. Inténtalo nuevamente."
                                if (!retrying && e is ApiError && e.status in listOf(400, 403, 422))
                                    runCatching { store.clear(draftScope) }.onSuccess { pending = null }
                            } finally { busy = false }
                        }
                    }) {
                        Text(if (busy) "Registrando…" else if (pending != null) "Reintentar registro"
                            else if (type == "COMPRA_MERCADERIA") "Registrar ingreso de productos" else "Registrar gasto operativo")
                    }
                }
            }
        }
        item {
            if (error.isNotBlank()) InlineMessage(error, true)
            if (notice.isNotBlank()) InlineMessage(notice)
            HorizontalDivider(); Text("Historial de gastos", style = MaterialTheme.typography.titleLarge)
            OutlinedTextField(from, { from = it }, label = { Text("Desde · año-mes-día") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(to, { to = it }, label = { Text("Hasta · año-mes-día") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            TextButton(enabled = !loading, onClick = { range = mapOf("from" to from, "to" to to); offset = 0; refresh++ }) { Text("Consultar gastos") }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        if (!loading && rows.isEmpty()) item { Text("No hay gastos en este período.") }
        itemsIndexed(rows, key = { index, row -> administrationItemKey("expenses", row.string("id"), index) }) { _, row ->
            Panel {
                Text(if (row.string("expense_type") == "COMPRA_MERCADERIA") "Compra de mercadería" else "Gasto operativo · ${displayValue(row.string("category"))}")
                Text(row.string("description")); Text("S/ ${formatCents(row.long("total_cents") ?: 0)}", style = MaterialTheme.typography.titleMedium)
                Text(localBusinessTime(row.string("created_at")), style = MaterialTheme.typography.bodySmall)
                if (row.string("receipt_url").isNotBlank()) OutlinedButton(enabled = !busy, onClick = { scope.launch {
                    busy = true; error = ""
                    try { api.openExpenseReceipt(row.string("receipt_url"), platform) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { error = administrationError(e, "No se pudo abrir el comprobante. Comprueba que tengas una aplicación para visualizarlo.") }
                    finally { busy = false }
                } }) { Text("Ver comprobante") }
            }
        }
        item { Pager(offset, total, rows.size, loading, { offset = (offset - 30).coerceAtLeast(0) }, { offset += 30 }) }
    }
}
