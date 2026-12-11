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
import kotlinx.coroutines.delay

@Composable
internal fun StoreDirectory(api: ErpClient, platform: PlatformUi) {
    var stores by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var counters by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var selected by remember { mutableStateOf<JsonObject?>(null) }
    var section by remember { mutableStateOf("roles") }
    var refresh by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var action by remember { mutableStateOf<ActionSpec?>(null) }
    fun perform(block: () -> Unit) {
        try { block() } catch (e: Exception) {
            error = administrationError(e, "No se pudo abrir la sucursal. Actualiza e inténtalo de nuevo.")
        }
    }
    LaunchedEffect(refresh) {
        busy = true
        error = ""
        counters = emptyMap()
        try {
            stores = api.request("stores").asJsonObject.objectRows("items")
            selected = selected?.let { old -> stores.firstOrNull { it.adminText("id") == old.adminText("id") } }
            val updated = mutableMapOf<String, String>()
            stores.forEach { store ->
                val id = store.adminText("id")
                try {
                    require(id.isNotBlank())
                    val roles = api.request("stores/$id/roles").asJsonObject.objectRows("items")
                    val staff = api.request("stores/$id/staff?limit=1").asJsonObject
                    val users = staff.adminCount("total") ?: error("Falta el total de usuarios")
                    updated[id] = "${countLabel(roles.size.toLong(), "rol", "roles")} · ${countLabel(users, "usuario", "usuarios") }"
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { updated[id] = "Contadores no disponibles" }
                counters = updated.toMap()
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = administrationError(e, "No se pudieron cargar las sucursales. Inténtalo de nuevo.") }
        finally { busy = false }
    }
    val list: @Composable () -> Unit = {
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Text("Sucursales", style = MaterialTheme.typography.headlineSmall)
                Button(onClick = { action = ActionSpec("Guardar sucursal", "stores", fields = storeFields) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("+ Nueva sucursal") }
                TextButton(onClick = { refresh++ }, enabled = !busy) { Text("Actualizar") }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (error.isNotBlank()) InlineMessage(error, true)
                if (!busy && stores.isEmpty()) Text("No hay sucursales registradas.")
            }
            itemsIndexed(stores, key = { index, store -> administrationItemKey("stores", store.adminText("id"), index) }) { _, store ->
                Panel {
                    StoreCardContent(store, counters[store.adminText("id")])
                    OutlinedButton(onClick = { perform {
                        api.openStoreContext(AccessibleStore(store.adminText("id"), store.adminText("code"), store.adminText("name")))
                        selected = store
                        section = "roles"
                    } }, enabled = store.adminText("id").isNotBlank()) { Text("Ver más") }
                }
            }
        }
    }
    val detail: @Composable () -> Unit = {
        val store = selected
        if (store != null) Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { perform { api.selectStore(null); selected = null } }) { Text("Todas las sucursales") }
            Text(store.adminText("name"), style = MaterialTheme.typography.titleLarge)
            if (error.isNotBlank()) InlineMessage(error, true)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { action = ActionSpec("Editar sucursal", "stores/${store.adminText("id")}", "PATCH", storeFields + bool("is_active", "Activa"), store) }) { Text("Editar sucursal") }
                listOf("roles" to "Roles de la sucursal", "staff" to "Usuarios de la sucursal", "products" to "Productos", "expenses" to "Gastos", "finance" to "Finanzas de esta sucursal").forEach { (id, label) ->
                    FilterChip(section == id, { section = id }, label = { Text(label) })
                }
            }
            Box(Modifier.weight(1f)) {
                key(store.adminText("id"), section) {
                    val permissions = api.session.value?.checker
                    if (section == "finance") {
                        if (permissions?.hasGlobalScreen("finanzas_globales") == true) StoreFinanceScreen(api, store.adminText("id"))
                        else Text("Tu cuenta no tiene acceso a las finanzas de esta sucursal.")
                    } else if (section == "products") ProductCatalogScreen(api, platform) { refresh++ }
                    else if (section == "expenses") ExpensesScreen(api, platform)
                    else if (section in listOf("roles", "staff") && permissions?.hasGlobalScreen("usuarios") != true)
                        Text("Tu cuenta no tiene acceso a la gestión de usuarios y roles.")
                    else ResourceScreen(api, Page(section, when (section) { "roles" -> "Roles"; "staff" -> "Usuarios"; else -> "Productos" },
                        "stores/${store.adminText("id")}/$section", search = section == "products"), platform,
                        onChanged = { refresh++ })
                }
            }
        } else Panel { Text("Selecciona una sucursal", style = MaterialTheme.typography.titleLarge) }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (platform.isDesktop && maxWidth >= 900.dp)
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                Box(Modifier.width(330.dp)) { list() }
                Box(Modifier.weight(1f)) { detail() }
            }
        else if (selected == null) list() else detail()
    }
    action?.let { command -> key(command) { CommandDialog(api, command, { action = null }) { refresh++ } } }
}
