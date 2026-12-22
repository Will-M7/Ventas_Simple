package com.example.sistema_tienda.erp

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun LabeledChoice(label: String, value: String, options: List<Pair<String, String>>, enabled: Boolean = true, changed: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(enabled = enabled, onClick = { expanded = true }) { Text("$label: ${options.firstOrNull { it.first == value }?.second ?: "Seleccionar"}", Modifier.enter(modal = true, key = value)) }
        DropdownMenu(expanded, { expanded = false }) {
            options.forEach { (id, title) -> DropdownMenuItem(text = { Text(title) }, onClick = { expanded = false; changed(id) }) }
        }
    }
}

@Composable
internal fun UserDirectory(api: ErpClient, platform: PlatformUi) {
    var administrators by remember { mutableStateOf(false) }
    var roleManager by remember { mutableStateOf(false) }
    var assigning by remember { mutableStateOf<JsonObject?>(null) }
    var newUser by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<JsonObject?>(null) }
    var action by remember { mutableStateOf<ActionSpec?>(null) }
    var stores by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var globalRoles by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var users by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var branch by remember { mutableStateOf("") }
    var active by remember { mutableStateOf("") }
    var offset by remember { mutableIntStateOf(0) }
    var total by remember { mutableLongStateOf(0) }
    var refresh by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(refresh) {
        try {
            stores = if (api.session.value?.checker?.hasGlobalScreen("sucursales") == true) api.request("stores").asJsonObject.objectRows("items")
                else api.session.value?.login?.accessible_stores.orEmpty().map { api.gson.toJsonTree(it).asJsonObject }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = administrationError(e, "No se pudieron cargar las sucursales.") }
    }
    // Fetch roles only in their own view, avoiding an elevation prompt on entry to Users.
    LaunchedEffect(administrators, refresh) {
        if (administrators) try { globalRoles = api.request("global-roles").asJsonObject.objectRows("items") }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = administrationError(e, "No se pudieron cargar los roles globales.") }
    }
    LaunchedEffect(administrators, branch, active, offset, refresh, globalRoles) {
        busy = true; error = ""; users = emptyList()
        try {
            val role = if (administrators) "SUPER_ADMIN" else "NONE"
            val data = api.request("users" + queryString(mapOf("system_role" to role, "store_id" to if (administrators) "" else branch,
                "is_active" to if (administrators) "" else active, "limit" to "30", "offset" to "$offset"))).asJsonObject
            users = filterUsers(data.objectRows("items"), storeId = if (administrators) "" else branch,
                active = if (administrators) null else active.toBooleanStrictOrNull(), systemRole = role).map { row -> row.deepCopy().apply {
                    globalRoles.firstOrNull { it.adminText("id") == row.adminText("global_role_id") }?.let { addProperty("global_role_name", it.adminText("name")) }
                } }
            total = data.long("total") ?: users.size.toLong()
            selected = selected?.let { old -> users.firstOrNull { it.adminText("id") == old.adminText("id") } }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = administrationError(e, "No se pudo cargar el directorio.") }
        finally { busy = false }
    }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        StoreTabs(listOf(false to "Usuarios", true to "Administradores"), administrators) { isAdmin ->
            administrators = isAdmin; roleManager = false; selected = null; offset = 0
        }
        GoogleConfigurationNotice(api, refresh)
        if (roleManager) {
            TextButton(onClick = { roleManager = false }) { Text("Volver a Administradores") }
            Box(Modifier.weight(1f)) { ResourceScreen(api, Page("globalRoles", "Roles globales", "global-roles"), platform) }
        } else {
            if (!administrators) {
                val branches = listOf("" to "Todas") + stores.map { it.adminText("id") to it.adminText("name") }
                val selectBranch: (String) -> Unit = { branch = it; offset = 0 }
                if (branches.size <= 6) {
                    Text("Sucursal", style = MaterialTheme.typography.labelLarge)
                    StoreTabs(branches, branch, onSelect = selectBranch)
                } else LabeledChoice("Sucursal", branch, branches, changed = selectBranch)
                LabeledChoice("Estado", active, listOf("" to "Todos", "true" to "Activos", "false" to "Inactivos")) { active = it; offset = 0 }
            } else TextButton(onClick = { roleManager = true }) { Text("Roles globales · Gestionar pantallas") }
            StoreButton(onClick = {
                if (administrators) action = ActionSpec("Nuevo administrador", "users", fields = userFields + uuid("global_role_id", "Rol global", true, true), kind = "admin_user")
                else newUser = true
            }, modifier = Modifier.fillMaxWidth()) { Text(if (administrators) "+ Nuevo administrador" else "+ Nuevo usuario") }
            if (busy) LoadingRows(compact = users.isNotEmpty())
            if (error.isNotBlank()) InlineMessage(error, true)
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (!busy && users.isEmpty()) item { Text("No hay cuentas para estos filtros.") }
                itemsIndexed(users, key = { index, row -> administrationItemKey("users", row.adminText("id"), index) }) { index, user ->
                    OutlinedCard(Modifier.fillMaxWidth().enter(index)) {
                        Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) { UserCardContent(user) }
                            TextButton(onClick = { selected = user }) { Text("Ver más") }
                        }
                    }
                }
                item { Pager(offset, total, users.size, busy, { offset = (offset - 30).coerceAtLeast(0) }, { offset += 30 }) }
            }
        }
    }
    selected?.let { user -> StoreDialog(onDismissRequest = { selected = null }, title = { Text(userSummary(user).name) }, text = {
        Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            UserCardContent(user)
            secondaryUserDetails(user).forEach { (label, value) -> Text("$label: $value", style = MaterialTheme.typography.bodySmall) }
            Text(userSummary(user).google)
            user.objectRows("assignments").forEach { assignment -> Text("${assignment.adminText("role_name")} · ${assignment.adminText("store_name")} · ${if (assignment.adminFlag("is_active")) "Activa" else "Inactiva"}") }
            if (user.string("system_role") == "NONE" && user.adminFlag("is_active")) {
                OutlinedButton(onClick = { assigning = user }, modifier = Modifier.fillMaxWidth()) {
                    Text(if (activeUserAssignment(user) == null) "Asignar sucursal y rol" else "Cambiar rol de sucursal")
                }
            }
            recordActions(api, "users", user).forEach { command -> OutlinedButton(onClick = { action = command }, modifier = Modifier.fillMaxWidth()) { Text(command.title) } }
        }
    }, confirmButton = { TextButton(onClick = { selected = null }) { Text("Cerrar") } }) }
    assigning?.let { target ->
        NewStoreUserDialog(api, stores, { assigning = null }, target) { refresh++ }
    }
    if (newUser) NewStoreUserDialog(api, stores, { newUser = false }) { refresh++ }
    action?.let { command -> key(command) { CommandDialog(api, command, { action = null }) { refresh++ } } }
}

@Composable
internal fun NewStoreUserDialog(api: ErpClient, stores: List<JsonObject>, close: () -> Unit, existing: JsonObject? = null, fixedStore: AccessibleStore? = null, saved: () -> Unit) {
    val assignment = existing?.let { activeUserAssignment(it) }
    var branch by remember { mutableStateOf(fixedStore?.id ?: assignment?.string("store_id").orEmpty()) }
    var role by remember { mutableStateOf("") }
    var roles by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var username by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    DisposableEffect(Unit) { onDispose { if (fixedStore == null && api.session.value?.checker?.isGlobal() == true) api.selectStore(null) } }
    LaunchedEffect(branch) {
        role = ""; roles = emptyList()
        if (branch.isNotBlank()) try { roles = api.request("stores/$branch/roles").asJsonObject.objectRows("items").filter { it.adminFlag("is_active", true) } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = administrationError(e, "No se pudieron cargar los roles de esta sucursal.") }
    }
    StoreDialog(onDismissRequest = { if (!busy) close() }, title = { Text(existing?.string("full_name") ?: "Nuevo usuario") }, text = {
        Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (existing == null) {
                OutlinedTextField(name, { name = it }, label = { Text("Nombre completo") }, enabled = !busy, singleLine = true)
                OutlinedTextField(username, { username = it }, label = { Text("Usuario") }, enabled = !busy, singleLine = true)
                OutlinedTextField(password, { password = it }, label = { Text("Contraseña · mínimo 8 caracteres") }, enabled = !busy, visualTransformation = PasswordVisualTransformation(), singleLine = true)
            }
            if (fixedStore != null) Text("Sucursal · ${fixedStore.name}")
            else LabeledChoice("Sucursal", branch, stores.filter { it.adminFlag("is_active", true) }.map { it.adminText("id") to it.adminText("name") }, !busy && assignment == null) { id ->
                runCatching {
                    val store = stores.first { it.adminText("id") == id }
                    api.openStoreContext(AccessibleStore(id, store.adminText("code"), store.adminText("name"))); branch = id
                }.onFailure { error = "No se pudo seleccionar la sucursal." }
            }
            LabeledChoice("Rol de la sucursal", role, roles.map { it.adminText("id") to it.adminText("name") }, !busy && branch.isNotBlank()) { role = it }
            if (error.isNotBlank()) InlineMessage(error, true)
        }
    }, confirmButton = { StoreButton(busy = busy, enabled = !busy && (existing != null || name.isNotBlank() && username.isNotBlank() && validPassword(password)) && branch.isNotBlank() && role.isNotBlank(), onClick = { scope.launch {
        busy = true; error = ""
        try {
            if (existing != null) {
                require(existing.string("system_role") == "NONE")
                if (assignment == null) {
                    api.request("stores/$branch/assignments", "POST",
                        api.gson.toJsonTree(mapOf("user_id" to existing.string("id"), "role_id" to role)))
                } else {
                    api.request("stores/$branch/assignments/${assignment.string("assignment_id")}", "PATCH",
                        api.gson.toJsonTree(mapOf("role_id" to role)))
                }
            } else {
                check(api.session.value?.activeStoreId == branch) { "La sucursal cambió. Vuelve a abrir el formulario." }
                api.request("users", "POST", api.gson.toJsonTree(mapOf("username" to username.trim(), "full_name" to name.trim(), "password" to password, "system_role" to "NONE", "role_id" to role)))
            }
            password = ""; saved(); close()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = administrationError(e, if (existing == null) "No se pudo crear el usuario." else "No se pudo guardar la asignación.") }
        finally { busy = false }
    } }) { Text(if (busy) "Guardando…" else if (existing != null) "Guardar asignación" else "Crear usuario") } }, dismissButton = { TextButton(enabled = !busy, onClick = close) { Text("Cancelar") } })
}
