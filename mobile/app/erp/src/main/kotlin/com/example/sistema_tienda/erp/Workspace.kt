package com.example.sistema_tienda.erp

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.google.gson.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class PlatformUi(
    val image: @Composable (Product) -> Unit,
    val imagePicker: @Composable ((ByteArray, String) -> Unit) -> Unit,
    val scanner: @Composable ((String) -> Unit) -> Unit
)

@Composable fun ErpApp(api: ErpClient, platform: PlatformUi) {
    val session by api.session.collectAsState()
    MaterialTheme {
        Surface(Modifier.fillMaxSize()) {
            if (session == null) LoginScreen(api)
            else key(session!!.login.token, session!!.activeStoreId) { Workspace(api, session!!, platform) }
        }
    }
}

@Composable private fun LoginScreen(api: ErpClient) {
    var host by remember { mutableStateOf(api.host) }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("Sistematienda · ERP", style = MaterialTheme.typography.headlineMedium)
        OutlinedTextField(host, { host = it }, label = { Text("Servidor · http://192.168.1.20:3001/") }, enabled = !busy, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(username, { username = it }, label = { Text("Usuario") }, enabled = !busy)
        OutlinedTextField(password, { password = it }, label = { Text("Contraseña") }, visualTransformation = PasswordVisualTransformation(), enabled = !busy)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(enabled = !busy, onClick = { scope.launch {
                busy = true
                try { api.testConnection(host); message = "Servidor disponible" }
                catch (e: CancellationException) { throw e } catch (e: Exception) { message = e.message.orEmpty() }
                finally { busy = false }
            } }) { Text("Probar conexión") }
            Button(enabled = !busy && username.isNotBlank() && password.isNotBlank(), onClick = { scope.launch {
                busy = true
                try { api.saveHost(host); api.login(username.trim(), password); password = "" }
                catch (e: CancellationException) { throw e } catch (e: Exception) { message = e.message.orEmpty() }
                finally { busy = false }
            } }) { Text(if (busy) "Conectando…" else "Ingresar") }
        }
        Text(message)
    }
}

private data class Page(val id: String, val title: String, val path: String, val dates: Boolean = false, val search: Boolean = false, val filters: List<Field> = emptyList())

@Composable private fun Workspace(api: ErpClient, session: Session, platform: PlatformUi) {
    val p = session.checker
    val hasStore = session.activeStoreId != null
    val pages = buildList {
        if (hasStore) {
            if (p.can("pos.vender")) add(Page("pos", "Vender", ""))
            if (p.can("pos.vender") || p.can("pos.anular_venta") || p.can("dashboard.operativo_tienda") || p.can("dashboard.finanzas_tienda")) add(Page("sales", "Ventas", api.storePath("sales"), dates = true))
            if (p.can("caja.abrir_cerrar") || p.can("caja.ver_historial")) add(Page("cash", "Caja activa", api.storePath("cash-sessions/active")))
            if (p.can("caja.ver_historial")) add(Page("cashHistory", "Historial de cajas", api.storePath("cash-sessions"), dates = true))
            if (p.can("productos.ver") || p.can("productos.crear")) add(Page("products", "Catálogo", if (p.can("productos.ver")) api.storePath("products") else "", search = p.can("productos.ver")))
            if (p.can("inventario.ver_kardex")) add(Page("kardex", "Kardex", api.storePath("inventory/kardex"), dates = true, filters = listOf(uuid("product_id", "Producto", true), text("movement_type", "Tipo de movimiento", true))))
            if (p.can("inventario.ingresar_compra") || p.can("inventario.ajustar")) add(Page("inventory", "Inventario", ""))
            if (p.can("pos.ver_pedidos_web")) add(Page("web", "Pedidos web", api.storePath("web-orders"), search = true, filters = listOf(choice("status", "Estado", listOf("PENDIENTE_PAGO", "PAGADO_RESERVADO", "LISTO_RECOJO", "ENTREGADO", "EXPIRADO", "CANCELADO"), true))))
            if (p.can("tienda.gestionar_roles")) add(Page("roles", "Roles", api.storePath("roles")))
            if (p.can("tienda.gestionar_usuarios")) add(Page("users", "Usuarios", "users", search = true))
            if (p.can("personal.ver") || p.can("tienda.gestionar_usuarios")) add(Page("staff", "Personal", api.storePath("staff")))
            if (p.can("personal.ver")) add(Page("staffPayments", "Pagos de personal", api.storePath("staff-payments"), dates = true))
            else if (p.can("personal.registrar_pago")) add(Page("staffPayments", "Pagar personal", ""))
            if (p.can("dashboard.operativo_tienda") || p.can("dashboard.finanzas_tienda")) add(Page("dashboard", "Dashboard tienda", api.storePath("dashboard"), dates = true))
        }
        if (p.can("stores.manage")) add(Page("stores", "Sucursales", "stores"))
        if (p.can("governance.economistas")) add(Page("governance", "Economistas", ""))
        if (p.can("dashboard.consolidado_global")) add(Page("global", "Panel ejecutivo", "accounting/global-dashboard", dates = true))
        if (p.can("accounting.journal")) add(Page("journal", "Libro diario", "accounting/journal", dates = true, filters = listOf(uuid("store_id", "Sucursal", true), text("source_type", "Origen del asiento", true))))
        if (p.can("accounting.periods")) add(Page("periods", "Períodos", "accounting/periods", filters = listOf(uuid("store_id", "Sucursal", true))))
        if (p.can("accounting.adjustments")) add(Page("accounting", "Ajuste contable", ""))
    }
    var pageId by remember { mutableStateOf(pages.firstOrNull()?.id.orEmpty()) }
    var chooseStore by remember { mutableStateOf(!hasStore) }
    var passwordDialog by remember { mutableStateOf(false) }
    var selectorError by remember { mutableStateOf<String?>(null) }
    var storeRefresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(chooseStore, storeRefresh) {
        if (chooseStore) try { api.refreshSystemStores(); selectorError = null }
        catch (e: CancellationException) { throw e } catch (e: Exception) { selectorError = e.message }
    }
    Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(session.login.user.full_name, style = MaterialTheme.typography.titleLarge)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { chooseStore = true }) { Text(session.store?.let { "${it.code} · ${it.name} ▾" } ?: "Seleccionar sucursal") }
            TextButton(onClick = { passwordDialog = true }) { Text("Contraseña") }
            TextButton(onClick = api::logout) { Text("Salir") }
        }
        if (!hasStore && session.login.user.system_role == "NONE") {
            Text(if (session.login.accessible_stores.isEmpty()) "No tienes sucursales asignadas. Solicita una asignación activa al administrador." else "Selecciona una sucursal para continuar.")
        }
        if (pages.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                pages.forEach { page -> FilterChip(selected = pageId == page.id, onClick = { pageId = page.id }, label = { Text(page.title) }) }
            }
            val page = pages.firstOrNull { it.id == pageId } ?: pages.first()
            key(page.id) {
                Box(Modifier.weight(1f)) {
                    if (page.id == "pos") PosScreen(api, platform) { pageId = "cash" }
                    else ResourceScreen(api, page, platform)
                }
            }
        } else if (hasStore) Text("Tu rol no tiene módulos habilitados en esta sucursal.")
    }
    if (chooseStore) AlertDialog(onDismissRequest = { chooseStore = false }, title = { Text("Seleccionar sucursal") },
        text = { Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
            selectorError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (p.isSuperAdmin() || p.isEconomista()) TextButton(onClick = { storeRefresh++ }) { Text("Actualizar sucursales") }
            session.login.accessible_stores.forEach { store -> TextButton(onClick = { api.selectStore(store.id); chooseStore = false }) { Text("${store.code} · ${store.name}") } }
            if (session.login.accessible_stores.isEmpty()) Text("No hay sucursales activas disponibles.")
        } }, confirmButton = { TextButton(onClick = { chooseStore = false }) { Text("Cerrar") } })
    if (passwordDialog) PasswordDialog(api) { passwordDialog = false }
}

@Composable private fun PasswordDialog(api: ErpClient, close: () -> Unit) {
    var current by remember { mutableStateOf("") }; var next by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }; var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(onDismissRequest = { if (!busy) close() }, title = { Text("Cambiar contraseña") }, text = { Column {
        OutlinedTextField(current, { current = it }, label = { Text("Contraseña actual") }, visualTransformation = PasswordVisualTransformation(), enabled = !busy)
        OutlinedTextField(next, { next = it }, label = { Text("Nueva contraseña (mínimo 12 caracteres)") }, visualTransformation = PasswordVisualTransformation(), enabled = !busy)
        Text(error)
    } }, confirmButton = { Button(enabled = !busy && next.length >= 12, onClick = { scope.launch {
        busy = true
        try { api.changePassword(current, next); close() }
        catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message.orEmpty() }
        finally { busy = false }
    } }) { Text("Cambiar") } }, dismissButton = { TextButton(enabled = !busy, onClick = close) { Text("Cancelar") } })
}

private val userFields = listOf(text("username", "Usuario"), text("full_name", "Nombre completo"), Field("password", "Contraseña (mínimo 12 caracteres)", InputType.PASSWORD))
private val productFields = listOf(text("sku", "SKU"), text("name", "Nombre"), text("barcode", "Código de barras", true).copy(nullable = true), text("description", "Descripción", true).copy(nullable = true), uuid("category_id", "Categoría", true, true))
private val storeFields = listOf(text("code", "Código"), text("name", "Nombre"), text("receipt_series", "Serie de comprobantes"), text("address", "Dirección", true).copy(nullable = true), text("phone", "Teléfono", true).copy(nullable = true))
private val roleFields = listOf(text("name", "Nombre del rol"), text("description", "Descripción", true).copy(nullable = true), money("default_pay_amount_cents", "Sueldo base").copy(default = "0.00"), choice("pay_frequency", "Frecuencia", frequencies))
private val assignmentFields = listOf(uuid("role_id", "Rol"), money("custom_pay_amount_cents", "Sueldo personalizado", true).copy(nullable = true), choice("pay_frequency", "Frecuencia personalizada", frequencies, true).copy(nullable = true))

private fun pageActions(api: ErpClient, id: String): List<ActionSpec> {
    val p = api.session.value?.checker ?: return emptyList()
    return buildList {
        when (id) {
            "products" -> {
                if (p.can("productos.crear")) {
                    add(ActionSpec("Crear producto global", "products", fields = productFields))
                    add(ActionSpec("Crear categoría", "categories", fields = listOf(text("name", "Nombre"))))
                }
            }
            "cash" -> if (p.can("caja.abrir_cerrar")) add(ActionSpec("Abrir mi caja", api.storePath("cash-sessions/open"), fields = listOf(money("opening_amount_cents", "Fondo inicial"))))
            "inventory", "kardex" -> {
                if (p.can("inventario.ingresar_compra")) add(ActionSpec("Registrar compra", api.storePath("inventory/purchases"), fields = listOf(text("notes", "Factura / notas", true)), operation = true, kind = "purchase"))
                if (p.can("inventario.ajustar")) add(ActionSpec("Ajustar existencias", api.storePath("inventory/adjustments"), fields = listOf(uuid("product_id", "Producto"), integer("quantity_delta", "Variación de cantidad (+ / −)"), text("notes", "Motivo")), operation = true))
            }
            "web" -> add(ActionSpec("Expirar pendientes vencidos", api.storePath("web-orders/expire-stale"), kind = "status"))
            "stores" -> add(ActionSpec("Crear sucursal", "stores", fields = storeFields))
            "roles" -> add(ActionSpec("Crear rol", api.storePath("roles"), fields = roleFields, kind = "role"))
            "users" -> add(ActionSpec("Crear usuario", "users", fields = userFields + if (p.isSuperAdmin()) listOf(choice("system_role", "Rol de sistema", listOf("NONE", "SUPER_ADMIN"))) else emptyList()))
            "staff" -> if (p.can("tienda.gestionar_usuarios")) add(ActionSpec("Asignar colaborador", api.storePath("assignments"), fields = listOf(uuid("user_id", "Usuario")) + assignmentFields))
            "staffPayments" -> if (p.can("personal.registrar_pago")) add(ActionSpec("Registrar pago", api.storePath("staff-payments"), fields = listOf(uuid("user_id", "Colaborador"), money("amount_cents", "Importe"), text("period_label", "Período pagado"), choice("payment_method", "Medio", payments), money("cash_amount_cents", "Efectivo (obligatorio para MIXTO)", true), text("notes", "Notas", true)), operation = true))
            "governance" -> add(ActionSpec("Crear economista", "governance/economistas", fields = userFields, warning = if (p.isSuperAdmin()) "El superadministrador solo puede crear al primer economista activo. El servidor valida esta condición." else null))
            "accounting" -> add(ActionSpec("Asiento de ajuste", "accounting/adjustments", fields = listOf(uuid("store_id", "Sucursal").copy(default = api.session.value?.activeStoreId.orEmpty()), text("entry_date", "Fecha YYYY-MM-DD (Lima)", true), text("description", "Descripción")), operation = true, kind = "journal"))
            "periods" -> add(ActionSpec("Cerrar período", "accounting/periods/close", fields = listOf(uuid("store_id", "Sucursal (vacío = cierre global)", true, true), text("year_month", "Mes YYYY-MM")), kind = "status", warning = "El cierre bloquea nuevas operaciones financieras de ese período. No puede reabrirse desde esta API."))
        }
    }
}

private fun recordActions(api: ErpClient, page: String, row: JsonObject): List<ActionSpec> {
    val p = api.session.value?.checker ?: return emptyList()
    val id = row.string("id")
    return buildList {
        when (page) {
            "products" -> {
                if (p.can("productos.editar_global")) add(ActionSpec("Editar producto global", "products/$id", "PATCH", productFields + bool("is_active", "Activo"), row))
                if (p.can("tienda.gestionar_precios")) add(ActionSpec("Configurar precio local", api.storePath("products/$id"), "PUT", listOf(money("sale_price_cents", "Precio de venta"), integer("min_stock", "Stock mínimo", "0"), bool("is_available_web", "Disponible en web")), row))
            }
            "sales" -> if (p.can("pos.anular_venta") && row.string("status") == "COMPLETADA") add(ActionSpec("Anular venta", api.storePath("sales/$id/void"), fields = listOf(text("notes", "Motivo", true)), kind = "void", warning = "Devuelve existencias y registra un contra-asiento. Si tiene efectivo, su caja original debe seguir abierta y tener fondos."))
            "cash" -> if (row.string("opened_by") == api.session.value?.login?.user?.id || p.isSuperAdmin()) {
                if (p.can("caja.registrar_gasto")) add(ActionSpec("Registrar gasto", api.storePath("cash-sessions/$id/expenses"), fields = listOf(money("amount_cents", "Importe"), text("category", "Categoría"), text("description", "Descripción"))))
                if (p.can("caja.abrir_cerrar")) add(ActionSpec("Cerrar y arquear caja", api.storePath("cash-sessions/$id/close"), fields = listOf(money("declared_cash_cents", "Efectivo declarado")), warning = "Cuenta el efectivo real. El servidor calculará el esperado y el sobrante o faltante."))
            }
            "web" -> {
                val next = when (row.string("status")) { "PENDIENTE_PAGO" -> "CANCELADO"; "PAGADO_RESERVADO" -> "LISTO_RECOJO"; "LISTO_RECOJO" -> "ENTREGADO"; else -> null }
                val title = when (next) { "CANCELADO" -> "Cancelar pendiente"; "LISTO_RECOJO" -> "Marcar listo para recojo"; else -> "Marcar entregado" }
                if (next != null) add(ActionSpec(title, api.storePath("web-orders/$id/status"), fields = listOf(choice("status", "Nuevo estado", listOf(next))), kind = "status"))
                if (row.string("status") == "PENDIENTE_PAGO" && p.can("pos.vender")) add(ActionSpec("Confirmar pago recibido", api.storePath("web-orders/$id/confirm-payment"), fields = listOf(text("external_payment_ref", "Referencia externa única"), choice("payment_method", "Medio digital", digitalPayments)), operation = true, warning = "Verifica el abono con el proveedor antes de confirmar. Se convertirá en una venta WEB y descontará stock."))
                if (row.string("status") in listOf("PAGADO_RESERVADO", "LISTO_RECOJO") && row.string("sale_id").isNotBlank() && p.can("pos.anular_venta")) add(ActionSpec("Anular venta vinculada", api.storePath("sales/${row.string("sale_id")}/void"), fields = listOf(text("notes", "Motivo", true)), kind = "void", warning = "Anula la venta y cancela el pedido. La devolución externa se concilia con el proveedor."))
            }
            "stores" -> add(ActionSpec("Editar sucursal", "stores/$id", "PATCH", storeFields + bool("is_active", "Activa"), row))
            "roles" -> {
                add(ActionSpec("Editar rol", api.storePath("roles/$id"), "PATCH", roleFields + bool("is_active", "Activo"), row, kind = "role"))
                add(ActionSpec("Retirar rol", api.storePath("roles/$id"), "DELETE", warning = "Si tiene asignaciones se desactivará; de lo contrario se eliminará."))
            }
            "users" -> if (row.string("system_role") != "ECONOMISTA") {
                add(ActionSpec("Cambiar actividad", "users/$id/status", "PATCH", listOf(bool("is_active", "Activo")), row))
                add(ActionSpec("Restablecer contraseña", "users/$id/reset-password", fields = listOf(Field("new_password", "Nueva contraseña (mínimo 12 caracteres)", InputType.PASSWORD))))
            }
            "staff" -> if (p.can("tienda.gestionar_usuarios")) add(ActionSpec("Editar asignación", api.storePath("assignments/$id"), "PATCH", assignmentFields + bool("is_active", "Activa"), row))
        }
    }
}

@Composable private fun ResourceScreen(api: ErpClient, page: Page, platform: PlatformUi) {
    var rows by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var total by remember { mutableLongStateOf(0) }; var offset by remember { mutableIntStateOf(0) }
    var refresh by remember { mutableIntStateOf(0) }; var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }; var result by remember { mutableStateOf<JsonElement?>(null) }
    var action by remember { mutableStateOf<ActionSpec?>(null) }; var imageTarget by remember { mutableStateOf<String?>(null) }
    val filters = remember { mutableStateMapOf<String, String>() }
    var applied by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    LaunchedEffect(offset, refresh, applied) {
        if (page.path.isBlank()) return@LaunchedEffect
        busy = true; error = null; rows = emptyList()
        try {
            val response = api.request(page.path + queryString(applied + mapOf("limit" to "30", "offset" to offset.toString()))).asJsonObject
            val items = response.getAsJsonArray("items") ?: response.getAsJsonArray("open_sessions")
            rows = if (items != null) items.map { it.asJsonObject } else listOf(response)
            total = response.long("total") ?: rows.size.toLong()
        } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
        finally { busy = false }
    }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (page.id == "cash") Text("El efectivo esperado y la diferencia definitivos se calculan al cerrar y arquear la caja.")
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            pageActions(api, page.id).forEach { command -> Button(onClick = { action = command }) { Text(command.title) } }
            if (page.path.isNotBlank()) OutlinedButton(onClick = { refresh++ }, enabled = !busy) { Text("Actualizar") }
        }
        if (page.dates || page.search || page.filters.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val fields = (if (page.search) listOf(text("q", "Buscar", true)) else emptyList()) +
                    (if (page.dates) listOf(text("from", "Desde YYYY-MM-DD (Lima)", true), text("to", "Hasta YYYY-MM-DD", true)) else emptyList()) + page.filters
                fields.forEach { field ->
                    if (field.options.isNotEmpty()) ChoiceInput(field.label, filters[field.key].orEmpty(), listOf("") + field.options) { filters[field.key] = it }
                    else OutlinedTextField(filters[field.key].orEmpty(), { filters[field.key] = it }, label = { Text(field.label) }, modifier = Modifier.width(210.dp), singleLine = true)
                }
                Button(onClick = { offset = 0; applied = filters.toMap(); refresh++ }, enabled = !busy) { Text("Filtrar") }
            }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (!busy && rows.isEmpty() && page.path.isNotBlank() && error == null) Text(if (page.id == "cash") "No hay cajas abiertas." else "No hay registros para estos filtros.")
        result?.let { saved ->
            Card { Column(Modifier.padding(10.dp)) {
                Text("Operación confirmada", style = MaterialTheme.typography.titleMedium)
                if (saved.isJsonObject) RecordValues(saved.asJsonObject, finance = true)
                TextButton(onClick = { result = null }) { Text("Ocultar resultado") }
            } }
        }
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(rows) { row ->
                Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (page.id == "products" && row.string("image_path").isNotBlank()) platform.image(api.gson.fromJson(row, Product::class.java))
                    if (page.id == "products") Text(if (row["is_configured"]?.asBoolean == true) "Configurado en esta tienda" else "Sin precio ni inventario en esta tienda", style = MaterialTheme.typography.labelLarge)
                    RecordValues(row, finance = page.id != "dashboard" || api.session.value?.checker?.can("dashboard.finanzas_tienda") == true)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        recordActions(api, page.id, row).forEach { command -> OutlinedButton(onClick = { action = command }) { Text(command.title) } }
                        if (page.id == "products" && api.session.value?.checker?.can("productos.editar_global") == true) OutlinedButton(onClick = { imageTarget = row.string("id") }) { Text("Subir / reintentar imagen") }
                    }
                } }
            }
        }
        if (page.path.isNotBlank() && page.id !in listOf("dashboard", "global", "cash")) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(enabled = offset > 0 && !busy, onClick = { offset = (offset - 30).coerceAtLeast(0) }) { Text("Anterior") }
            Text("${if (total == 0L) 0 else offset + 1}–${minOf(offset + rows.size.toLong(), total)} / $total", Modifier.padding(top = 10.dp))
            TextButton(enabled = offset + 30 < total && offset < 1_000_000 - 30 && !busy, onClick = { offset += 30 }) { Text("Siguiente") }
        }
    }
    action?.let { command -> key(command) { CommandDialog(api, command, { action = null }) { saved ->
        result = saved; refresh++
        if (command.path == "products" && saved.isJsonObject && api.session.value?.checker?.can("productos.editar_global") == true) imageTarget = saved.asJsonObject.string("id")
    } } }
    imageTarget?.let { id -> ImageUploadDialog(api, id, platform, { imageTarget = null }) { refresh++ } }
}

@Composable private fun ImageUploadDialog(api: ErpClient, id: String, platform: PlatformUi, close: () -> Unit, done: () -> Unit) {
    val scope = rememberCoroutineScope(); var bytes by remember { mutableStateOf<ByteArray?>(null) }
    var mime by remember { mutableStateOf("") }; var busy by remember { mutableStateOf(false) }; var message by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = { if (!busy) close() }, title = { Text("Imagen del producto") }, text = { Column {
        Text("El producto ya está guardado. La imagen se sube por separado y puede reintentarse.")
        if (!busy) platform.imagePicker { data, type -> bytes = data; mime = type }
        Text(bytes?.let { "Imagen seleccionada: ${it.size / 1024} KiB" }.orEmpty()); Text(message)
    } }, confirmButton = { Button(enabled = !busy && bytes != null, onClick = { scope.launch {
        busy = true
        try { api.uploadImage(id, bytes!!, mime); done(); close() }
        catch (e: CancellationException) { throw e } catch (e: Exception) { message = e.message.orEmpty() }
        finally { busy = false }
    } }) { Text(if (busy) "Subiendo…" else "Subir imagen") } }, dismissButton = { TextButton(enabled = !busy, onClick = close) { Text("Cerrar") } })
}

private val labels = mapOf(
        "id" to "Referencia", "operation_id" to "Operación", "name" to "Nombre", "sku" to "SKU", "barcode" to "Código de barras", "description" to "Descripción", "code" to "Código", "full_name" to "Nombre completo", "username" to "Usuario",
    "status" to "Estado", "stock" to "Existencias", "min_stock" to "Stock mínimo", "quantity" to "Cantidad", "quantity_delta" to "Variación", "movement_type" to "Movimiento", "created_at" to "Creado", "opened_at" to "Apertura", "closed_at" to "Cierre", "paid_at" to "Pagado", "expires_at" to "Vencimiento",
        "sale_price_cents" to "Precio de venta", "average_cost_cents" to "Costo promedio", "unit_cost_cents" to "Costo unitario", "unit_price_cents" to "Precio unitario", "subtotal_cents" to "Subtotal", "sales_cents" to "Ventas", "total_cents" to "Total", "total_cost_cents" to "Costo total", "cash_amount_cents" to "Componente efectivo", "payment_method" to "Medio de pago", "receipt_number" to "Comprobante", "receipt_series" to "Serie", "product_name_snapshot" to "Producto vendido", "product_sku_snapshot" to "SKU vendido",
    "opening_amount_cents" to "Fondo inicial", "expected_cash_cents" to "Efectivo esperado", "declared_cash_cents" to "Efectivo contado", "difference_cents" to "Diferencia (− faltante / + sobrante)", "amount_cents" to "Importe", "category" to "Categoría", "notes" to "Notas",
    "sales_count" to "Ventas", "active_cash_sessions_count" to "Cajas abiertas", "low_stock_count" to "Productos con stock bajo", "net_sales_cents" to "Ventas netas", "cogs_cents" to "Costo de ventas", "gross_profit_cents" to "Utilidad bruta", "petty_cash_expenses_cents" to "Gastos de caja", "staff_payments_cents" to "Pagos de personal", "net_profit_cents" to "Utilidad neta", "cash_discrepancy_cents" to "Diferencias de arqueo", "inventory_valuation_cents" to "Valor del inventario actual", "profit_state" to "Resultado", "by_store" to "Comparativa por sucursal", "top_products" to "Productos más vendidos", "web_orders" to "Pedidos web", "pending_count" to "Pedidos pendientes", "pending_cents" to "Valor pendiente", "paid_count" to "Pedidos pagados", "paid_cents" to "Valor pagado",
    "customer_name" to "Cliente", "customer_phone" to "Teléfono", "order_code" to "Código de pedido", "items" to "Detalle", "product_name" to "Producto", "product_id" to "Producto (referencia)", "sale_id" to "Venta vinculada", "external_payment_ref" to "Referencia de pago", "delivery_notes" to "Notas de entrega",
    "role_name" to "Rol local", "system_role" to "Rol de sistema", "is_active" to "Activo", "user_is_active" to "Usuario activo", "role_id" to "Rol (referencia)", "user_id" to "Usuario (referencia)", "is_available_web" to "Visible en web", "default_pay_amount_cents" to "Sueldo base", "effective_pay_amount_cents" to "Sueldo efectivo", "custom_pay_amount_cents" to "Sueldo personalizado", "pay_frequency" to "Frecuencia", "effective_pay_frequency" to "Frecuencia efectiva", "period_label" to "Período pagado", "permission_keys" to "Permisos",
    "entry_date" to "Fecha contable", "source_type" to "Origen", "lines" to "Líneas contables", "account_code" to "Cuenta", "account_name" to "Nombre de cuenta", "debit_cents" to "Debe", "credit_cents" to "Haber", "year_month" to "Mes", "store_id" to "Sucursal (referencia)", "address" to "Dirección", "phone" to "Teléfono", "expired_count" to "Pedidos expirados", "journal_entry_id" to "Asiento", "movements" to "Movimientos", "product_sku" to "SKU", "quantity_sold" to "Unidades vendidas", "revenue_cents" to "Ingreso"
)
private val financialMetrics = setOf("cogs_cents", "gross_profit_cents", "petty_cash_expenses_cents", "staff_payments_cents", "net_profit_cents", "cash_discrepancy_cents", "inventory_valuation_cents", "profit_state")
@Composable fun RecordValues(row: JsonObject, finance: Boolean, depth: Int = 0) {
    row.entrySet().filter { (key, _) -> key in labels && (finance || key !in financialMetrics) }.forEach { (key, value) ->
        if (!value.isJsonNull) {
            when {
                value.isJsonPrimitive -> Text("${labels[key]}: ${if (key.endsWith("_cents")) "S/ " + formatCents(value.asLong) else if (value.asJsonPrimitive.isBoolean) if (value.asBoolean) "Sí" else "No" else value.asString}")
                depth < 3 && value.isJsonObject -> { Text(labels[key].orEmpty(), style = MaterialTheme.typography.titleSmall); RecordValues(value.asJsonObject, finance, depth + 1) }
                depth < 3 && value.isJsonArray -> {
                    Text(labels[key].orEmpty(), style = MaterialTheme.typography.titleSmall)
                    value.asJsonArray.forEach { item ->
                        if (item.isJsonObject) Column(Modifier.padding(start = 10.dp, bottom = 8.dp)) { RecordValues(item.asJsonObject, finance, depth + 1) }
                        else if (item.isJsonPrimitive) Text(item.asString, Modifier.padding(start = 10.dp))
                    }
                }
            }
        }
    }
}
