package com.example.sistema_tienda.erp

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException

@Composable
internal fun IndependentStoreScreen(api: ErpClient, id: String, platform: PlatformUi, openCash: () -> Unit, openHistory: (() -> Unit)? = null) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(STORE_SCREENS.firstOrNull { it.id == id }?.title.orEmpty(), style = MaterialTheme.typography.headlineSmall)
        when (id) {
            "pos" -> PosScreen(api, platform, openCash, openHistory)
            "sales" -> SalesHistoryScreen(api, platform)
            "web" -> WebOrdersScreen(api)
            "cash" -> CashScreen(api, platform)
            "inventory" -> StockScreen(api, platform)
            "purchases" -> PurchasesScreen(api)
            "kardex" -> ResourceScreen(api, Page("kardexRead", "Kardex", api.storePath("inventory/kardex"), dates = true,
                filters = listOf(uuid("product_id", "Producto", true), choice("movement_type", "Movimiento", listOf("COMPRA","VENTA_POS","VENTA_WEB","AJUSTE_POSITIVO","AJUSTE_NEGATIVO","ANULACION_VENTA"), true))), platform)
            "products" -> ResourceScreen(api, Page("products", "Catálogo y Precios", api.storePath("products"), search = true), platform)
            "dashboard" -> StoreFinanceScreen(api, requireNotNull(api.session.value?.activeStoreId))
            "staff" -> PersonnelScreen(api, platform)
        }
    }
}

@Composable
private fun PurchasesScreen(api: ErpClient) {
    var action by remember { mutableStateOf<ActionSpec?>(null) }
    var saved by remember { mutableStateOf(false) }
    Panel {
        Text("Ingreso de mercadería", style = MaterialTheme.typography.titleLarge)
        Text("Registra los productos recibidos, sus cantidades y el costo de compra.")
        Button(onClick = { action = pageActions(api, "inventory").firstOrNull { it.kind == "purchase" } }) { Text("Registrar compra") }
        if (saved) InlineMessage("Compra registrada. El inventario de esta sucursal fue actualizado.")
    }
    action?.let { command -> key(command) { CommandDialog(api, command, { action = null }) { saved = true } } }
}

@Composable
private fun PersonnelScreen(api: ErpClient, platform: PlatformUi) {
    var section by remember { mutableStateOf("staff") }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(section == "staff", { section = "staff" }, label = { Text("Colaboradores") })
            FilterChip(section == "payments", { section = "payments" }, label = { Text("Pagos") })
        }
        key(section) {
            if (section == "staff") ResourceScreen(api, Page("staff", "Personal", api.storePath("staff")), platform)
            else ResourceScreen(api, Page("staffPayments", "Pagos", api.storePath("staff-payments"), dates = true), platform)
        }
    }
}

@Composable
internal fun GlobalFinanceWorkspace(api: ErpClient, platform: PlatformUi) {
    var section by remember { mutableStateOf("summary") }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("summary" to "Consolidado", "journal" to "Libro Diario", "periods" to "Cierres mensuales").forEach { (id, title) ->
                FilterChip(section == id, { section = id }, label = { Text(title) })
            }
        }
        key(section) {
            when (section) {
                "summary" -> FinanceScreen(api)
                "journal" -> ResourceScreen(api, Page("journal", "Libro Diario", "accounting/journal", dates = true,
                    filters = listOf(uuid("store_id", "Sucursal", true), choice("source_type", "Origen", listOf("VENTA","COMPRA","GASTO_CAJA","PAGO_PERSONAL","AJUSTE_CONTABLE"), true))), platform)
                else -> ResourceScreen(api, Page("periods", "Cierres mensuales", "accounting/periods", filters = listOf(uuid("store_id", "Sucursal", true))), platform)
            }
        }
    }
}

@Composable
internal fun StoreFinanceScreen(api: ErpClient, storeId: String) {
    var data by remember(storeId) { mutableStateOf<JsonObject?>(null) }
    var error by remember(storeId) { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var from by remember { mutableStateOf("") }
    var to by remember { mutableStateOf("") }
    var applied by remember { mutableStateOf(mapOf<String,String>()) }
    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(storeId, applied, refresh) {
        busy = true; error = ""
        try { data = api.request("stores/$storeId/dashboard" + queryString(applied)).asJsonObject }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = administrationError(e, "No se pudieron cargar las finanzas de esta sucursal.") }
        finally { busy = false }
    }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text("Finanzas de esta sucursal", style = MaterialTheme.typography.titleLarge)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(from, { from = it }, label = { Text("Desde · año-mes-día") }, modifier = Modifier.width(190.dp), singleLine = true)
                OutlinedTextField(to, { to = it }, label = { Text("Hasta · año-mes-día") }, modifier = Modifier.width(190.dp), singleLine = true)
                OutlinedButton(enabled = !busy, onClick = { applied = mapOf("from" to from,"to" to to); refresh++ }) { Text("Consultar") }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (error.isNotBlank()) InlineMessage(error, true)
        }
        data?.let { report ->
            listOf("Ventas netas" to "net_sales_cents", "Costo de ventas" to "cogs_cents", "Utilidad bruta" to "gross_profit_cents",
                "Gastos de caja" to "petty_cash_expenses_cents", "Pagos al personal" to "staff_payments_cents",
                "Utilidad neta" to "net_profit_cents", "Diferencias de caja" to "cash_discrepancy_cents", "Inventario valorizado" to "inventory_valuation_cents").forEach { (title, key) ->
                report.long(key)?.let { amount -> item { Metric(title, "S/ ${formatCents(amount)}", Modifier.fillMaxWidth()) } }
            }
        }
    }
}
