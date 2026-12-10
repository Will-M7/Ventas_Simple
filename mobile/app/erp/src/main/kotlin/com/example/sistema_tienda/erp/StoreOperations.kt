package com.example.sistema_tienda.erp

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException

@Composable
internal fun WebOrdersScreen(api: ErpClient) {
    var status by remember { mutableStateOf("PAGADO_RESERVADO") }
    var offset by remember { mutableIntStateOf(0) }
    var total by remember { mutableLongStateOf(0) }
    var rows by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var selected by remember { mutableStateOf<JsonObject?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var action by remember { mutableStateOf<ActionSpec?>(null) }
    val canSell = api.session.value!!.checker.can("pos.vender")
    LaunchedEffect(status, offset, refresh) {
        busy = true
        error = ""
        try {
            val states =
                if (status == "HISTORIAL") listOf("EXPIRADO", "CANCELADO") else listOf(status)
            val combined = mutableListOf<JsonObject>()
            var count = 0L
            for (state in states) {
                var start = if (states.size == 1) offset else 0
                var fetched = 0
                do {
                    val response =
                        api.request(
                                api.storePath("web-orders") +
                                    queryString(
                                        mapOf(
                                            "status" to state,
                                            "limit" to "30",
                                            "offset" to "$start",
                                        )
                                    )
                            )
                            .asJsonObject
                    val items = response.getAsJsonArray("items").map { it.asJsonObject }
                    combined.addAll(items)
                    if (fetched == 0) count = Math.addExact(count, response.long("total") ?: 0L)
                    fetched += items.size
                    start += 30
                    if (states.size == 1 || items.size < 30 || fetched >= offset + 30) break
                } while (start <= 1000000)
            }
            rows =
                if (states.size == 1) combined
                else
                    combined
                        .sortedByDescending {
                            java.time.OffsetDateTime.parse(it.string("created_at")).toInstant()
                        }
                        .drop(offset)
                        .take(30)
            total = count
            selected = selected?.let { old ->
                rows.firstOrNull { it.string("id") == old.string("id") }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message.orEmpty()
        } finally {
            busy = false
        }
    }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Pedidos Web", style = MaterialTheme.typography.headlineSmall)
        Row(
            Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for ((value, label) in
                listOf(
                    "PAGADO_RESERVADO" to "Pagados · Por preparar",
                    "LISTO_RECOJO" to "Listos para recojo",
                    "PENDIENTE_PAGO" to "Pendientes de pago",
                    "ENTREGADO" to "Entregados",
                    "HISTORIAL" to "Historial",
                )) FilterChip(
                status == value,
                {
                    status = value
                    offset = 0
                    selected = null
                },
                label = { Text(label) },
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { refresh++ }, enabled = !busy) { Text("Actualizar") }
            OutlinedButton(
                onClick = {
                    action =
                        ActionSpec(
                            "Expirar vencidos",
                            api.storePath("web-orders/expire-stale"),
                            kind = "status",
                            warning =
                                "Solo se marcarán como vencidos los pedidos pendientes cuyo plazo de pago terminó.",
                        )
                },
                enabled = !busy,
            ) {
                Text("Expirar vencidos")
            }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error.isNotBlank()) InlineMessage(error, true)
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (!busy && rows.isEmpty()) item { Text("No hay pedidos en este estado.") }
            itemsIndexed(rows, key = { index, row -> administrationItemKey("orders", row.adminText("id"), index) }) { _, order ->
                Panel {
                    Text(order.string("order_code"), style = MaterialTheme.typography.titleMedium)
                    StateLabel(
                        orderStatusLabel(order.string("status")),
                        order.string("status") in listOf("CANCELADO", "EXPIRADO"),
                    )
                    Text(
                        "${order.string("customer_name")} · ${order.string("customer_phone")}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    order.getAsJsonArray("items")?.take(3)?.forEach { item ->
                        val i = item.asJsonObject
                        Text(
                            "${i.long("quantity")?:0} × ${i.string("product_name_snapshot").ifBlank{i.string("name")}}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Text(
                        "S/ ${formatCents(order.long("total_cents")?:0L)}",
                        style = MaterialTheme.typography.titleLarge,
                    )
                    OutlinedButton(
                        onClick = { selected = order },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(nextOrderAction(order.string("status"), canSell) ?: "Ver detalle")
                    }
                }
            }
        }
        Pager(
            offset,
            total,
            rows.size,
            busy,
            { offset = (offset - 30).coerceAtLeast(0) },
            { offset += 30 },
        )
    }
    selected?.let { order ->
        AlertDialog(
            onDismissRequest = { selected = null },
            title = { Text(order.string("order_code")) },
            text = {
                Column(
                    Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    StateLabel(orderStatusLabel(order.string("status")))
                    Text("${order.string("customer_name")} · ${order.string("customer_phone")}")
                    RecordValues(order, true)
                }
            },
            confirmButton = {
                val title = nextOrderAction(order.string("status"), canSell)
                if (title != null) {
                    val next =
                        when (order.string("status")) {
                            "PAGADO_RESERVADO" -> "LISTO_RECOJO"
                            "LISTO_RECOJO" -> "ENTREGADO"
                            else -> null
                        }
                    val command =
                        if (next != null)
                            ActionSpec(
                                title,
                                api.storePath("web-orders/${order.string("id")}/status"),
                                fields = listOf(choice("status", "Nuevo estado", listOf(next))),
                                kind = "status",
                            )
                        else
                            recordActions(api, "web", order)
                                .first { it.path.endsWith("confirm-payment") }
                                .copy(title = title)
                    if (order.string("status") == "PENDIENTE_PAGO")
                        FilledTonalButton(
                            onClick = {
                                selected = null
                                action = command
                            },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(title)
                        }
                    else
                        Button(
                            onClick = {
                                selected = null
                                action = command
                            },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(title)
                        }
                }
            },
            dismissButton = {
                Row {
                    if (order.string("status") == "PENDIENTE_PAGO")
                        TextButton(
                            onClick = {
                                selected = null
                                action =
                                    ActionSpec(
                                        "Cancelar pedido",
                                        api.storePath("web-orders/${order.string("id")}/status"),
                                        fields =
                                            listOf(choice("status", "Estado", listOf("CANCELADO"))),
                                        kind = "status",
                                    )
                            },
                            colors =
                                ButtonDefaults.textButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error
                                ),
                        ) {
                            Text("Cancelar pedido")
                        }
                    TextButton(onClick = { selected = null }) { Text("Cerrar") }
                }
            },
        )
    }
    action?.let { command ->
        key(command) { CommandDialog(api, command, { action = null }) { refresh++ } }
    }
}

internal fun orderStatusLabel(status: String) =
    when (status) {
        "PAGADO_RESERVADO" -> "Pagado · Por preparar"
        "LISTO_RECOJO" -> "Listo para recojo"
        "PENDIENTE_PAGO" -> "Pendiente de pago"
        "ENTREGADO" -> "Entregado"
        "EXPIRADO" -> "Vencido"
        "CANCELADO" -> "Cancelado"
        else -> status
    }

@Composable
internal fun Pager(
    offset: Int,
    total: Long,
    size: Int,
    busy: Boolean,
    previous: () -> Unit,
    next: () -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        TextButton(onClick = previous, enabled = offset > 0 && !busy) { Text("Anterior") }
        Text(
            "${if(total==0L)0 else offset+1}–${minOf(offset+size.toLong(),total)} / $total",
            Modifier.padding(top = 12.dp),
            style = MaterialTheme.typography.labelMedium,
        )
        TextButton(onClick = next, enabled = offset + 30 < total && offset < 999970 && !busy) {
            Text("Siguiente")
        }
    }
}

@Composable
internal fun SalesHistoryScreen(api: ErpClient, platform: PlatformUi) {
    var rows by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var selected by remember { mutableStateOf<JsonObject?>(null) }
    var from by remember { mutableStateOf("") }
    var to by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(mapOf<String, String>()) }
    var offset by remember { mutableIntStateOf(0) }
    var total by remember { mutableLongStateOf(0) }
    var refresh by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var action by remember { mutableStateOf<ActionSpec?>(null) }
    LaunchedEffect(filter, offset, refresh) {
        busy = true
        error = ""
        try {
            val result =
                api.request(
                        api.storePath("sales") +
                            queryString(filter + mapOf("limit" to "30", "offset" to "$offset"))
                    )
                    .asJsonObject
            rows = result.getAsJsonArray("items").map { it.asJsonObject }
            total = result.long("total") ?: 0L
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message.orEmpty()
        } finally {
            busy = false
        }
    }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Historial de Ventas", style = MaterialTheme.typography.headlineSmall)
        Row(
            Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                from,
                { from = it },
                label = { Text("Desde · YYYY-MM-DD") },
                modifier = Modifier.width(195.dp),
                singleLine = true,
            )
            OutlinedTextField(
                to,
                { to = it },
                label = { Text("Hasta · YYYY-MM-DD") },
                modifier = Modifier.width(195.dp),
                singleLine = true,
            )
            OutlinedButton(
                onClick = {
                    offset = 0
                    filter = mapOf("from" to from, "to" to to)
                    refresh++
                },
                enabled = !busy,
            ) {
                Text("Filtrar")
            }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error.isNotBlank()) InlineMessage(error, true)
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (!busy && rows.isEmpty()) item { Text("No hay ventas en este período.") }
            itemsIndexed(rows, key = { index, row -> administrationItemKey("sales", row.adminText("id"), index) }) { _, sale ->
                Panel {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(
                            "${sale.string("receipt_series")}-${sale.long("receipt_number")?:0}",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        StateLabel(displayValue(sale.string("status")), sale.string("status") == "ANULADA")
                    }
                    Text(
                        "${displayValue(sale.string("channel"))} · ${displayValue(sale.string("payment_method"))} · ${java.time.Instant.parse(sale.string("created_at")).atZone(java.time.ZoneId.of("America/Lima")).format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm"))}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        "S/ ${formatCents(sale.long("total_cents")?:0L)}",
                        style = MaterialTheme.typography.titleLarge,
                    )
                    OutlinedButton(onClick = { selected = sale }) { Text("Ver detalle") }
                }
            }
        }
        Pager(
            offset,
            total,
            rows.size,
            busy,
            { offset = (offset - 30).coerceAtLeast(0) },
            { offset += 30 },
        )
    }
    selected?.let { sale ->
        ReceiptDialog(api, sale, platform, { selected = null }) {
            val command = recordActions(api, "sales", sale).firstOrNull()
            if (command != null) OutlinedButton(onClick = { selected = null; action = command }, colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Anular venta") }
        }
    }
    action?.let { command ->
        key(command) { CommandDialog(api, command, { action = null }) { refresh++ } }
    }
}

@Composable
internal fun StockScreen(api: ErpClient, platform: PlatformUi) {
    var query by remember { mutableStateOf("") }
    var search by remember { mutableStateOf("") }
    var rows by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var offset by remember { mutableIntStateOf(0) }
    var total by remember { mutableLongStateOf(0) }
    var refresh by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var action by remember { mutableStateOf<ActionSpec?>(null) }
    LaunchedEffect(query) {
        kotlinx.coroutines.delay(250)
        search = query.trim()
        offset = 0
    }
    LaunchedEffect(search, offset, refresh) {
        busy = true
        error = ""
        try {
            val data =
                api.request(
                        api.storePath("products") +
                            queryString(
                                mapOf("q" to search, "limit" to "30", "offset" to "$offset")
                            )
                    )
                    .asJsonObject
            rows = data.getAsJsonArray("items").map { it.asJsonObject }
            total = data.long("total") ?: 0L
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message.orEmpty()
        } finally {
            busy = false
        }
    }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(
            query,
            { query = it },
            label = { Text("Buscar producto o SKU") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error.isNotBlank()) InlineMessage(error, true)
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            itemsIndexed(rows, key = { index, row -> administrationItemKey("inventory", row.adminText("id"), index) }) { _, row ->
                val product = api.gson.fromJson(row, Product::class.java)
                Panel {
                    Text(product.name, style = MaterialTheme.typography.titleMedium)
                    Text(product.sale_price_cents?.let { "Precio: S/ ${formatCents(it)}" } ?: "Sin precio local")
                    StateLabel("Cantidad: ${product.stock}", lowStock(product))
                    MoreDetails(listOf("Código" to product.sku, "Stock mínimo" to (product.min_stock?.toString() ?: "Sin definir"), "Venta web" to if (product.is_available_web == true) "Disponible" else "No disponible"))
                    if (api.session.value!!.checker.can("inventario.ajustar"))
                        OutlinedButton(onClick = { action = recordActions(api, "products", row).firstOrNull { it.path.endsWith("inventory/adjustments") } }) { Text("Ajustar existencias") }

                }
            }
        }
        Pager(
            offset,
            total,
            rows.size,
            busy,
            { offset = (offset - 30).coerceAtLeast(0) },
            { offset += 30 },
        )
    }
    action?.let { command ->
        key(command) { CommandDialog(api, command, { action = null }) { refresh++ } }
    }
}
