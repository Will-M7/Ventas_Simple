package com.example.sistema_tienda.erp

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException

@Composable
internal fun CashScreen(api: ErpClient, platform: PlatformUi) {
    val p = api.session.value!!.checker
    var session by remember { mutableStateOf<JsonObject?>(null) }
    var income by remember { mutableStateOf<Long?>(null) }
    var sales by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var expenses by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var closed by remember { mutableStateOf<JsonObject?>(null) }
    var opening by remember { mutableStateOf("") }
    var refresh by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var history by remember { mutableStateOf(false) }
    var action by remember { mutableStateOf<ActionSpec?>(null) }
    LaunchedEffect(refresh) {
        busy = true
        error = ""
        try {
            val current =
                api.request(api.storePath("cash-sessions/active"))
                    .asJsonObject["session"]
                    ?.takeUnless { it.isJsonNull }
                    ?.asJsonObject
            if (current?.string("id") != session?.string("id")) expenses = emptyList()
            session = current
            income = null
            sales = emptyList()
            if (
                current != null &&
                    (p.can("pos.vender") ||
                        p.can("pos.anular_venta") ||
                        p.can("dashboard.operativo_tienda") ||
                        p.can("dashboard.finanzas_tienda"))
            ) {
                val from =
                    java.time.OffsetDateTime.parse(current.string("opened_at"))
                        .atZoneSameInstant(java.time.ZoneId.of("America/Lima"))
                        .toLocalDate()
                        .toString()
                var offset = 0
                val collected = mutableListOf<JsonObject>()
                var pageTotal: Long
                do {
                    val data =
                        api.request(
                                api.storePath("sales") +
                                    queryString(
                                        mapOf(
                                            "from" to from,
                                            "limit" to "200",
                                            "offset" to "$offset",
                                        )
                                    )
                            )
                            .asJsonObject
                    pageTotal = data.long("total") ?: 0L
                    collected +=
                        data
                            .getAsJsonArray("items")
                            .map { it.asJsonObject }
                            .filter { it.string("cash_session_id") == current.string("id") }
                    offset += 200
                } while (offset < pageTotal && offset < 5000)
                require(offset >= pageTotal) {
                    "No se pudo consultar todo el turno. El cierre mostrará el arqueo oficial."
                }
                sales = collected
                income =
                    collected
                        .filter { it.string("status") == "COMPLETADA" }
                        .fold(0L) { sum, row ->
                            Math.addExact(sum, row.long("cash_amount_cents") ?: 0L)
                        }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message.orEmpty()
        } finally {
            busy = false
        }
    }
    if (history) {
        Column(Modifier.fillMaxSize()) {
            TextButton(onClick = { history = false }) { Text("Volver a mi turno") }
            ResourceScreen(
                api,
                Page(
                    "cashHistory",
                    "Turnos anteriores",
                    api.storePath("cash-sessions"),
                    dates = true,
                ),
                platform,
            )
        }
        return
    }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Mi turno de caja", style = MaterialTheme.typography.headlineSmall)
            if (p.can("caja.ver_historial"))
                OutlinedButton(onClick = { history = true }) { Text("Ver Historial") }
        }
        OutlinedButton(onClick = { refresh++ }, enabled = !busy) { Text("Actualizar turno") }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error.isNotBlank()) InlineMessage(error, true)
        val current = session
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            closed?.let { result ->
                item {
                    Panel {
                        StateLabel("Arqueo confirmado", success = true)
                        Metric(
                            "Efectivo esperado",
                            "S/ ${formatCents(result.long("expected_cash_cents")?:0L)}",
                        )
                        val difference = result.long("difference_cents") ?: 0L
                        Text(
                            "Contado: S/ ${formatCents(result.long("declared_cash_cents")?:0L)}",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        StateLabel(
                            if (difference == 0L) "Cuadra · S/ 0.00"
                            else
                                "${if(difference<0)"Faltante" else "Sobrante"}: S/ ${formatCents(difference)}",
                            error = difference != 0L,
                            success = difference == 0L,
                        )
                    }
                }
            }
            if (!busy && current == null)
                item {
                    Panel {
                        Text("Comienza tu turno", style = MaterialTheme.typography.headlineSmall)
                        Text("Cuenta el fondo inicial antes de abrir tu caja.")
                        OutlinedTextField(
                            opening,
                            { opening = it },
                            label = { Text("Monto inicial · S/") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                        )
                        Button(
                            onClick = {
                                action =
                                    ActionSpec(
                                        "Abrir Turno de Caja",
                                        api.storePath("cash-sessions/open"),
                                        fields =
                                            listOf(
                                                money("opening_amount_cents", "Fondo inicial")
                                                    .copy(default = opening)
                                            ),
                                    )
                            },
                            enabled = parseAmountToCents(opening)?.let { it >= 0 } == true,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        ) {
                            Text("Abrir Turno de Caja")
                        }
                    }
                }
            if (current != null) {
                item {
                    Panel {
                        StateLabel("Turno abierto")
                        Text(
                            "Apertura: ${current.string("opened_at").take(16).replace('T',' ')}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Metric(
                                "Fondo inicial",
                                "S/ ${formatCents(current.long("opening_amount_cents")?:0L)}",
                                Modifier.weight(1f),
                            )
                            Metric(
                                "Ingresos en efectivo",
                                income?.let { "S/ ${formatCents(it)}" } ?: "No disponible",
                                Modifier.weight(1f),
                            )
                        }
                        InlineMessage(
                            "El saldo esperado definitivo y la diferencia se calculan al cerrar. La consulta actual no devuelve el total de gastos del turno; el fondo inicial no representa el saldo actual."
                        )
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            if (p.can("caja.registrar_gasto"))
                                OutlinedButton(
                                    onClick = {
                                        action =
                                            ActionSpec(
                                                "Registrar Gasto",
                                                api.storePath(
                                                    "cash-sessions/${current.string("id")}/expenses"
                                                ),
                                                fields =
                                                    listOf(
                                                        money("amount_cents", "Importe"),
                                                        text("category", "Categoría"),
                                                        text("description", "Descripción"),
                                                    ),
                                            )
                                    },
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                ) {
                                    Text("Registrar Gasto")
                                }
                            if (p.can("caja.abrir_cerrar"))
                                Button(
                                    onClick = {
                                        action =
                                            ActionSpec(
                                                "Cerrar y Arquear Caja",
                                                api.storePath(
                                                    "cash-sessions/${current.string("id")}/close"
                                                ),
                                                fields =
                                                    listOf(
                                                        money(
                                                            "declared_cash_cents",
                                                            "Efectivo contado",
                                                        )
                                                    ),
                                                warning =
                                                    "Cuenta el efectivo físico. El cierre es definitivo; el esperado y la diferencia serán calculados por el servidor.",
                                            )
                                    },
                                    colors =
                                        ButtonDefaults.buttonColors(
                                            containerColor = MaterialTheme.colorScheme.error,
                                            contentColor = MaterialTheme.colorScheme.onError,
                                        ),
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                ) {
                                    Text("Cerrar y Arquear Caja")
                                }
                        }
                    }
                }
                item {
                    Text("Movimientos del turno", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Ventas consultadas al actualizar y gastos confirmados desde esta vista.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                itemsIndexed(sales, key = { index, row -> administrationItemKey("sales", row.adminText("id"), index) }) { _, sale ->
                    Panel {
                        Text(
                            "Venta ${sale.string("receipt_series")}-${sale.long("receipt_number")?:0}",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text("${sale.string("payment_method")} · ${sale.string("status")}")
                        Text("Efectivo: S/ ${formatCents(sale.long("cash_amount_cents")?:0L)}")
                    }
                }
                itemsIndexed(expenses, key = { index, row -> administrationItemKey("expenses", row.adminText("id"), index) }) { _, expense ->
                    Panel {
                        Text(
                            "Gasto · ${expense.string("category")}",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(expense.string("description"))
                        Text("− S/ ${formatCents(expense.long("amount_cents")?:0L)}")
                    }
                }
            }
        }
    }
    action?.let { command ->
        key(command) {
            CommandDialog(api, command, { action = null }) { saved ->
                if (saved.isJsonObject) {
                    if (command.path.endsWith("/expenses")) expenses = expenses + saved.asJsonObject
                    if (command.path.endsWith("/close")) closed = saved.asJsonObject
                    if (command.path.endsWith("/open")) closed = null
                }
                refresh++
            }
        }
    }
}

@Composable
internal fun FinanceScreen(api: ErpClient) {
    var data by remember { mutableStateOf<JsonObject?>(null) }
    var from by remember { mutableStateOf("") }
    var to by remember { mutableStateOf("") }
    var applied by remember { mutableStateOf(mapOf<String, String>()) }
    var refresh by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(applied, refresh) {
        busy = true
        error = ""
        try {
            data = api.request("accounting/global-dashboard" + queryString(applied)).asJsonObject
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message.orEmpty()
        } finally {
            busy = false
        }
    }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Finanzas globales", style = MaterialTheme.typography.headlineSmall)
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
                    applied = mapOf("from" to from, "to" to to)
                    refresh++
                },
                enabled = !busy,
            ) {
                Text("Filtrar")
            }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error.isNotBlank()) InlineMessage(error, true)
        val report = data
        if (report != null)
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                item {
                    BoxWithConstraints {
                        val columns =
                            if (maxWidth >= 1000.dp) 4 else if (maxWidth >= 560.dp) 2 else 1
                        val metrics =
                            listOf(
                                "Ventas Totales" to "net_sales_cents",
                                "Utilidad Neta Global" to "net_profit_cents",
                                "Valorización de Inventario" to "inventory_valuation_cents",
                                "Diferencias de Caja" to "cash_discrepancy_cents",
                            )
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            for (group in metrics.chunked(columns)) Row(
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                group.forEach { (title, key) ->
                                    Metric(
                                        title,
                                        "S/ ${formatCents(report.long(key)?:0L)}",
                                        Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }
                }
                item {
                    Text("Comparativa por sucursal", style = MaterialTheme.typography.titleLarge)
                    Text(
                        "Importes del período seleccionado · Inventario valorizado actual",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                itemsIndexed(
                    report.objectRows("by_store"),
                    key = { index, store -> administrationItemKey("stores", store.adminText("store_id"), index) },
                ) { _, store ->
                    Panel {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                "${store.string("code")} · ${store.string("name")}",
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.weight(1f),
                            )
                            val net = store.long("net_profit_cents") ?: 0L
                            StateLabel(
                                if (net > 0) "GANANCIA"
                                else if (net < 0) "PÉRDIDA" else "EQUILIBRIO",
                                error = net < 0,
                                success = net > 0,
                            )
                        }
                        for ((title, key) in
                            listOf(
                                "Ventas" to "net_sales_cents",
                                "Costo de ventas" to "cogs_cents",
                                "Utilidad bruta" to "gross_profit_cents",
                                "Gastos de caja" to "petty_cash_expenses_cents", "Gastos de administración" to "administration_expenses_cents",
                                "Pagos al personal" to "staff_payments_cents",
                                "Utilidad neta" to "net_profit_cents",
                                "Inventario" to "inventory_valuation_cents",
                                "Diferencias de caja" to "cash_discrepancy_cents",
                            )) Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(title, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "S/ ${formatCents(store.long(key)?:0L)}",
                                style = MaterialTheme.typography.titleSmall,
                            )
                        }
                    }
                }
            }
    }
}
