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
                listOf("roles" to "Roles de la sucursal", "staff" to "Usuarios de la sucursal", "products" to "Productos y Stock", "finance" to "Finanzas de esta sucursal").forEach { (id, label) ->
                    FilterChip(section == id, { section = id }, label = { Text(label) })
                }
            }
            Box(Modifier.weight(1f)) {
                key(store.adminText("id"), section) {
                    val permissions = api.session.value?.checker
                    if (section == "finance") {
                        if (permissions?.hasGlobalScreen("finanzas_globales") == true) StoreFinanceScreen(api, store.adminText("id"))
                        else Text("Tu cuenta no tiene acceso a las finanzas de esta sucursal.")
                    } else if (section in listOf("roles", "staff") && permissions?.hasGlobalScreen("usuarios") != true)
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

@Composable
internal fun UserDirectory(api: ErpClient, platform: PlatformUi) {
    var users by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var stores by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var globalRoles by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var manageRoles by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<JsonObject?>(null) }
    var query by remember { mutableStateOf("") }
    var search by remember { mutableStateOf("") }
    var storeFilter by remember { mutableStateOf("") }
    var active by remember { mutableStateOf("") }
    var role by remember { mutableStateOf("") }
    var offset by remember { mutableIntStateOf(0) }
    var total by remember { mutableLongStateOf(0) }
    var refresh by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var contextError by remember { mutableStateOf("") }
    var action by remember { mutableStateOf<ActionSpec?>(null) }
    var assignmentTarget by remember { mutableStateOf<JsonObject?>(null) }
    val admin = api.session.value?.checker?.isSuperAdmin() == true
    fun perform(block: () -> Unit) {
        try { block() } catch (e: Exception) {
            error = administrationError(e, "No se pudo completar la acción. Actualiza e inténtalo de nuevo.")
        }
    }
    if (manageRoles) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(onClick = { manageRoles = false; refresh++ }) { Text("Volver a Usuarios") }
            Text("Roles globales", style = MaterialTheme.typography.headlineSmall)
            ResourceScreen(api, Page("globalRoles", "Roles globales", "global-roles"), platform)
        }
        return
    }
    LaunchedEffect(query) { delay(250); search = query.trim(); offset = 0 }
    LaunchedEffect(refresh) {
        try {
            stores = if (api.session.value?.checker?.hasGlobalScreen("sucursales") == true) api.request("stores").asJsonObject.objectRows("items")
                else api.session.value?.login?.accessible_stores.orEmpty().map { store -> api.gson.toJsonTree(store).asJsonObject.apply { addProperty("is_active", true) } }
            if (admin) globalRoles = api.request("global-roles").asJsonObject.objectRows("items")
            if (storeFilter !in listOf("", "unassigned") && stores.none { it.adminText("id") == storeFilter }) {
                storeFilter = ""; offset = 0
            }
            contextError = ""
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { contextError = administrationError(e, "No se pudieron cargar las opciones del directorio. Inténtalo de nuevo.") }
    }
    LaunchedEffect(search, storeFilter, active, role, offset, refresh, globalRoles) {
        busy = true
        error = ""
        try {
            val data = api.request("users" + queryString(mapOf("q" to search, "store_id" to storeFilter,
                "is_active" to active, "system_role" to role, "offset" to "$offset", "limit" to "30"))).asJsonObject
            users = filterUsers(data.objectRows("items"), search, storeFilter, active.toBooleanStrictOrNull(), role).map { user ->
                user.deepCopy().apply {
                    globalRoles.firstOrNull { it.adminText("id") == user.adminText("global_role_id") }?.let { addProperty("global_role_name", it.adminText("name")) }
                }
            }
            total = data.adminCount("total") ?: users.size.toLong()
            selected = selected?.let { old -> users.firstOrNull { it.adminText("id") == old.adminText("id") } }
            assignmentTarget = null
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = administrationError(e, "No se pudieron cargar los usuarios. Inténtalo de nuevo.") }
        finally { busy = false }
    }
    val list: @Composable () -> Unit = {
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Usuarios", style = MaterialTheme.typography.headlineSmall)
                    if (admin) {
                        OutlinedButton(onClick = { manageRoles = true }) { Text("Gestionar roles globales") }
                        OutlinedButton(onClick = { action = ActionSpec("Nuevo administrador", "users", fields = userFields + uuid("global_role_id", "Rol de administrador", true, true), kind = "admin_user") }) { Text("Crear administrador") }
                        OutlinedButton(onClick = { action = ActionSpec("Nuevo colaborador", "users", fields = userFields) }) { Text("Crear colaborador") }
                    }
                    if (contextError.isNotBlank()) InlineMessage(contextError, true)
                    OutlinedTextField(query, { query = it }, label = { Text("Buscar usuario o nombre") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(storeFilter.isBlank() && role.isBlank(), { storeFilter = ""; role = ""; offset = 0 }, label = { Text("Todos") })
                        if (admin) FilterChip(role == "SUPER_ADMIN", { role = "SUPER_ADMIN"; storeFilter = ""; offset = 0 }, label = { Text("Administradores") })
                        FilterChip(storeFilter == "unassigned", { storeFilter = "unassigned"; role = "NONE"; offset = 0 }, label = { Text("Sin sucursal") })
                        stores.filter { it.adminText("id").isNotBlank() }.forEach { store ->
                            FilterChip(storeFilter == store.adminText("id"), { storeFilter = store.adminText("id"); role = "NONE"; offset = 0 }, label = { Text(store.adminText("name")) })
                        }
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("" to "Todos", "true" to "Activos", "false" to "Inactivos").forEach { (value, label) ->
                            FilterChip(active == value, { active = value; offset = 0 }, label = { Text(label) })
                        }
                        TextButton(onClick = { refresh++ }, enabled = !busy) { Text("Actualizar") }
                    }
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (error.isNotBlank()) InlineMessage(error, true)
                    if (!busy && users.isEmpty()) Text("No hay usuarios para estos filtros.")
                }
            }
            itemsIndexed(users, key = { index, user -> administrationItemKey("users", user.adminText("id"), index) }) { _, user ->
                Panel {
                    UserCardContent(user)
                    OutlinedButton(onClick = { selected = user }, enabled = user.adminText("id").isNotBlank()) { Text("Ver más") }
                }
            }
            item { Pager(offset, total, users.size, busy, { offset = (offset - 30).coerceAtLeast(0) }, { offset += 30 }) }
        }
    }
    val detail: @Composable () -> Unit = {
        val user = selected
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                if (user == null) Panel { Text("Selecciona un usuario", style = MaterialTheme.typography.titleLarge) }
                else Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    TextButton(onClick = { selected = null; assignmentTarget = null }) { Text("Volver al directorio") }
                    if (error.isNotBlank()) InlineMessage(error, true)
                    Panel { UserCardContent(user) }
                    val assignments = user.objectRows("assignments")
                    if (assignments.isNotEmpty()) Panel {
                        MoreDetails(assignments.map { a ->
                            a.adminText("store_name").ifBlank { "Sucursal" } to
                                "${a.adminText("role_name").ifBlank { "Colaborador" }} · ${if (a.adminFlag("is_active")) "Activa" else "Inactiva"}"
                        })
                    }
                    if (admin) {
                        if (user.adminText("system_role").ifBlank { "NONE" } == "NONE")
                            Button(onClick = { assignmentTarget = user }) { Text("Asignar a una sucursal") }
                        recordActions(api, "users", user).forEach { command ->
                            OutlinedButton(onClick = { action = command }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(command.title) }
                        }
                    }
                }
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (platform.isDesktop && maxWidth >= 960.dp)
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                Box(Modifier.width(380.dp)) { list() }
                Box(Modifier.weight(1f)) { detail() }
            }
        else if (selected == null) list() else detail()
    }
    assignmentTarget?.let { target ->
        AlertDialog(onDismissRequest = { assignmentTarget = null }, title = { Text("Asignar a una sucursal") }, text = {
            Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                if (error.isNotBlank()) InlineMessage(error, true)
                Text("Elige la sucursal y su rol. Para trasladar al colaborador, desactiva primero su asignación anterior.")
                val activeStores = stores.filter { it.adminFlag("is_active") && it.adminText("id").isNotBlank() }
                if (activeStores.isEmpty()) Text("No hay sucursales activas disponibles.")
                activeStores.forEach { store ->
                    TextButton(onClick = { perform {
                        require(target.adminText("id").isNotBlank())
                        api.openStoreContext(AccessibleStore(store.adminText("id"), store.adminText("code"), store.adminText("name")))
                        action = ActionSpec("Guardar asignación", "stores/${store.adminText("id")}/assignments", fields = listOf(
                            uuid("user_id", "Usuario").copy(default = target.adminText("id")), uuid("role_id", "Rol de la sucursal")),
                            initial = JsonObject().apply {
                                addProperty("user_id", target.adminText("id"))
                                addProperty("full_name", target.adminText("full_name"))
                                addProperty("username", target.adminText("username"))
                            })
                        assignmentTarget = null
                    } }) { Text(store.adminText("name")) }
                }
            }
        }, confirmButton = { TextButton(onClick = { assignmentTarget = null }) { Text("Cancelar") } })
    }
    action?.let { command -> key(command) {
        CommandDialog(api, command, {
            action = null
            if (api.session.value != null) perform { api.selectStore(null) }
        }) {
            if (api.session.value != null) perform { api.selectStore(null) }
            refresh++
        }
    } }
}
