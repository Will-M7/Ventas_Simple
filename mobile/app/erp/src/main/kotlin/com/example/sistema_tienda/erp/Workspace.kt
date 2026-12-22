package com.example.sistema_tienda.erp

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.google.gson.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class PlatformUi(
    val image: @Composable (Product) -> Unit,
    val imagePicker: @Composable ((ByteArray, String) -> Unit) -> Unit,
    val scanner: @Composable ((String) -> Unit, (Boolean) -> Unit) -> Unit,
    val isDesktop: Boolean = false,
    val reduceMotion: Boolean = false,
    val decodeLogo: (ByteArray) -> androidx.compose.ui.graphics.ImageBitmap? = { null },
    val saveInventory: suspend (ByteArray, String, String) -> SavedInventory? = { _, _, _ -> null },
    val scannerDevices: () -> List<String> = { emptyList() },
    val cameraSupported: Boolean = !isDesktop,
    val biometrics: BiometricCredentials? = null,
    val receiptOutput: ReceiptOutput? = null,
    val scanFeedback: (Boolean) -> Unit = {},
    val googleSignIn: GoogleSignIn? = null,
    val photoCapture: (@Composable ((ByteArray, String) -> Unit) -> Unit)? = null,
    val receiptPicker: (@Composable ((ByteArray, String) -> Unit) -> Unit)? = null,
    val openDocument: suspend (ByteArray, String, String) -> Unit = { _, _, _ -> error("No se pudo abrir el comprobante en este equipo") },
    val continuousCamera: @Composable (String, Boolean, (String) -> Unit, () -> Unit) -> Unit = { _, _, _, _ -> },
    val productScanner: (@Composable ((String) -> Unit, () -> Unit, (() -> Unit)?) -> Unit)? = null,
    val downloadLabel: (suspend (ByteArray, String) -> Unit)? = null,
    val hasPhysicalScanner: () -> Boolean = { true },
    val productPhotoPicker: (@Composable ((ByteArray, String) -> Unit) -> Unit)? = null,
    val shareLabel: (suspend (ByteArray, String, String) -> Unit)? = null,
    val labelPng: suspend (BarcodeLabel) -> ByteArray = { error("No se puede generar la imagen") },
    val saveLabel: suspend (ByteArray, String, String) -> Boolean = { _, _, _ -> error("No se puede exportar en este equipo") },
)

@Composable
fun ErpApp(api: ErpClient, platform: PlatformUi) {
    val session by api.session.collectAsState()
    val locked by api.locked.collectAsState()
    LaunchedEffect(session?.login?.token) {
        val current = session ?: return@LaunchedEffect
        val snapshot = api.snapshot()
        kotlinx.coroutines.delay(((current.expiresAtEpochSeconds - System.currentTimeMillis() / 1000).coerceAtLeast(0)) * 1000)
        api.clearIfCurrent(snapshot)
    }
    MayisTheme(platform) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            val current = session
            if (current == null) LoginScreen(api, platform)
            else if (locked && current.login.user.system_role == "SUPER_ADMIN") QuickUnlockScreen(api, current, platform)
            else if (!current.checker.isSuperAdmin() && !current.checker.isEconomista() && current.store == null) UnassignedScreen(api, platform)
            else
                key(
                    current.login.token,
                    current.activeStoreId.takeUnless { current.checker.isSuperAdmin() || current.checker.isEconomista() },
                ) {
                    Workspace(api, current, platform)
                    ElevationDialog(api, platform)
                }
        }
    }
}

internal data class Page(
    val id: String,
    val title: String,
    val path: String,
    val dates: Boolean = false,
    val search: Boolean = false,
    val filters: List<Field> = emptyList(),
)

@Composable
private fun Workspace(api: ErpClient, session: Session, platform: PlatformUi) {
    val screens = workspaceScreens(session)
    val tabs = workspaceTabs(session)
    var selected by rememberSaveable { mutableStateOf(screens.first().id) }
    val screen = screens.firstOrNull { it.id == selected }
    var passwordDialog by remember { mutableStateOf(false) }
    var navigationError by remember { mutableStateOf("") }
    fun navigate(id: String) {
        try {
            if (session.checker.isGlobal() && session.activeStoreId != null) api.selectStore(null)
            selected = id
            navigationError = ""
        } catch (e: Exception) { navigationError = administrationError(e, "No se pudo abrir la pantalla. Inténtalo de nuevo.") }
    }
    Scaffold(bottomBar = {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val active = tabs.indexOfFirst { selected == it.id || (it.id == "more" && selected in it.modules) }
            val width = with(LocalDensity.current) { maxWidth.toPx() / tabs.size.coerceAtLeast(1) }
            val colors = MaterialTheme.colorScheme
            NavigationBar(containerColor = colors.surface) {
                tabs.forEachIndexed { index, tab ->
                    NavigationBarItem(
                        selected = active == index,
                        onClick = { navigate(tab.id) },
                        icon = { WorkspaceIcon(tab.id) },
                        label = {
                            Text(tab.title, maxLines = 2, textAlign = TextAlign.Center, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.labelSmall)
                        },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = colors.onPrimaryContainer, selectedTextColor = colors.onPrimaryContainer,
                            indicatorColor = colors.primaryContainer,
                        ),
                    )
                }
            }
            HorizontalDivider(Modifier.align(Alignment.TopCenter))
            if (active >= 0) SelectionLine(SelectionBounds((active + .2f) * width, width * .6f))
        }
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            BrandHeading(workspaceTitle(session), compact = true)
            if (navigationError.isNotBlank()) InlineMessage(navigationError, true)
            if (screen != null && tabs.none { it.id == screen.id })
                TextButton(onClick = { selected = "more" }) { Text("Volver a Más") }
            Box(Modifier.weight(1f).enter(screen = true, key = selected)) {
                key(selected) {
                    when {
                        selected == "more" -> MoreScreens(screens.filter { it.id in tabs.firstOrNull { tab -> tab.id == "more" }?.modules.orEmpty() }) { navigate(it) }
                        screen == null -> Text("Esta pantalla ya no está disponible para tu cuenta.")
                        selected == "profile" -> ProfileScreen(api, session, platform) { passwordDialog = true }
                        session.checker.isGlobal() -> when (selected) {
                            "stores" -> StoreDirectory(api, platform)
                            "users" -> UserDirectory(api, platform)
                            "finance" -> GlobalFinanceWorkspace(api, platform)
                            "audit" -> AuditScreen(api, platform)
                        }
                        else -> IndependentStoreScreen(api, selected, platform)
                    }
                }
            }
        }
    }
    if (passwordDialog) PasswordDialog(api) { passwordDialog = false }
}

@Composable
private fun MoreScreens(screens: List<WorkspaceTab>, open: (String) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val columns = if (maxWidth >= 700.dp) 3 else 2
        LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { Text("Más pantallas", style = MaterialTheme.typography.headlineSmall) }
            screens.chunked(columns).forEachIndexed { index, group -> item {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    group.forEach { screen ->
                        OutlinedCard(onClick = { open(screen.id) }, modifier = Modifier.weight(1f).heightIn(min = 112.dp).enter(index)) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                WorkspaceIcon(screen.id)
                                Text(screen.title, style = MaterialTheme.typography.titleSmall)
                            }
                        }
                    }
                    repeat(columns - group.size) { Spacer(Modifier.weight(1f)) }
                }
            } }
        }
    }
}

@Composable
internal fun PasswordDialog(api: ErpClient, close: () -> Unit) {
    var current by remember { mutableStateOf("") }
    var next by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    StoreDialog(
        onDismissRequest = { if (!busy) close() },
        title = { Text("Cambiar contraseña") },
        text = {
            Column {
                OutlinedTextField(
                    current,
                    { current = it },
                    label = { Text("Contraseña actual") },
                    visualTransformation = PasswordVisualTransformation(),
                    enabled = !busy,
                )
                OutlinedTextField(
                    next,
                    { next = it },
                    label = { Text("Nueva contraseña (mínimo 8 caracteres)") },
                    visualTransformation = PasswordVisualTransformation(),
                    enabled = !busy,
                )
                Text(error)
            }
        },
        confirmButton = {
            StoreButton(
                enabled = !busy && validPassword(next),
                onClick = {
                    scope.launch {
                        busy = true
                        try {
                            api.changePassword(current, next)
                            close()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.message.orEmpty()
                        } finally {
                            busy = false
                        }
                    }
                },
            ) {
                Text("Cambiar contraseña")
            }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = close) { Text("Cancelar") } },
    )
}

internal val userFields =
    listOf(
        text("username", "Usuario"),
        text("full_name", "Nombre completo"),
        Field("password", "Contraseña (mínimo 8 caracteres)", InputType.PASSWORD),
    )
private val productFields =
    listOf(
        text("internal_code", "Código", true).copy(nullable = true),
        text("name", "Nombre"),
        text("barcode", "Código de barras"),
        text("brand", "Marca", true).copy(nullable = true),
        text("description", "Descripción", true).copy(nullable = true),
        uuid("category_id", "Categoría", true, true),
    )
internal val storeFields =
    listOf(
        text("code", "Código"),
        text("name", "Nombre"),
        text("receipt_series", "Serie de comprobantes"),
        text("address", "Dirección", true).copy(nullable = true),
        text("phone", "Teléfono", true).copy(nullable = true),
    )
internal val roleFields =
    listOf(
        text("name", "Nombre del rol"),
        text("description", "Descripción", true).copy(nullable = true),
        money("default_pay_amount_cents", "Sueldo base").copy(default = "0.00"),
        choice("pay_frequency", "Frecuencia", frequencies),
    )

internal fun pageActions(api: ErpClient, id: String): List<ActionSpec> {
    val session = api.session.value ?: return emptyList()
    val p = session.checker
    if (id in listOf("cash", "inventory", "kardex", "web", "roles", "staff", "staffPayments") && session.activeStoreId == null) return emptyList()
    return buildList {
        when (id) {
            "globalRoles" -> add(ActionSpec("Crear rol global", "global-roles", fields = listOf(text("name", "Nombre del rol")), kind = "global_role"))
            "cash" ->
                if (p.can("caja.abrir_cerrar"))
                    add(
                        ActionSpec(
                            "Abrir mi caja",
                            api.storePath("cash-sessions/open"),
                            fields = listOf(money("opening_amount_cents", "Fondo inicial")),
                        )
                    )
            "inventory",
            "kardex" -> {
                if (p.can("inventario.ingresar_compra"))
                    add(
                        ActionSpec(
                            "Registrar compra",
                            api.storePath("inventory/purchases"),
                            fields = listOf(text("notes", "Factura / notas", true)),
                            operation = true,
                            kind = "purchase",
                        )
                    )
                if (p.can("inventario.ajustar"))
                    add(
                        ActionSpec(
                            "Ajustar existencias",
                            api.storePath("inventory/adjustments"),
                            fields =
                                listOf(
                                    uuid("product_id", "Producto"),
                                    integer("quantity_delta", "Variación de cantidad (+ / −)"),
                                    text("notes", "Motivo"),
                                ),
                            operation = true,
                        )
                    )
            }
            "web" ->
                add(
                    ActionSpec(
                        "Expirar pendientes vencidos",
                        api.storePath("web-orders/expire-stale"),
                        kind = "status",
                    )
                )
            "stores" -> add(ActionSpec("Crear sucursal", "stores", fields = storeFields))
            "roles" ->
                add(
                    ActionSpec(
                        "Crear rol",
                        api.storePath("roles"),
                        fields =
                            roleFields.filter {
                                !p.isSuperAdmin() ||
                                    (!it.key.endsWith("_cents") && it.key != "pay_frequency")
                            },
                        kind = "role",
                    )
                )
            "users" ->
                add(
                    ActionSpec(
                        "Crear usuario",
                        "users",
                        fields =
                            userFields +
                                if (p.isSuperAdmin())
                                    listOf(
                                        choice(
                                            "system_role",
                                            "Rol",
                                            listOf("NONE", "SUPER_ADMIN"),
                                        )
                                    )
                                else emptyList(),
                    )
                )
            "staffPayments" ->
                if (p.can("personal.registrar_pago"))
                    add(
                        ActionSpec(
                            "Registrar pago",
                            api.storePath("staff-payments"),
                            fields =
                                listOf(
                                    uuid("user_id", "Colaborador"),
                                    money("amount_cents", "Importe"),
                                    text("period_label", "Período pagado"),
                                    choice("payment_method", "Medio", payments),
                                    money(
                                        "cash_amount_cents",
                                        "Efectivo (obligatorio para MIXTO)",
                                        true,
                                    ),
                                    text("notes", "Notas", true),
                                ),
                            operation = true,
                        )
                    )
            "governance" ->
                add(
                    ActionSpec(
                        "Crear economista",
                        "governance/economistas",
                        fields = userFields,
                        warning =
                            if (p.isSuperAdmin())
                                "El superadministrador solo puede crear al primer economista activo. El servidor valida esta condición."
                            else null,
                    )
                )
            "accounting",
            "journal" ->
                if (p.can("accounting.adjustments"))
                    add(
                        ActionSpec(
                            "Asiento de ajuste",
                            "accounting/adjustments",
                            fields =
                                listOf(
                                    uuid("store_id", "Sucursal")
                                        .copy(default = api.session.value?.activeStoreId.orEmpty()),
                                    text("entry_date", "Fecha YYYY-MM-DD (Lima)", true),
                                    text("description", "Descripción"),
                                ),
                            operation = true,
                            kind = "journal",
                        )
                    )
            "periods" ->
                add(
                    ActionSpec(
                        "Cerrar período",
                        "accounting/periods/close",
                        fields =
                            listOf(
                                uuid("store_id", "Sucursal (vacío = cierre global)", true, true),
                                text("year_month", "Mes YYYY-MM"),
                            ),
                        kind = "status",
                        warning =
                            "El cierre bloquea nuevas operaciones financieras de ese período. No se puede reabrir desde la aplicación.",
                    )
                )
        }
    }
}

internal fun recordActions(api: ErpClient, page: String, row: JsonObject): List<ActionSpec> {
    val session = api.session.value ?: return emptyList()
    val p = session.checker
    if (page in listOf("roles", "staff", "sales", "cash", "web") && session.activeStoreId == null) return emptyList()
    val id = row.adminText("id")
    if (id.isBlank()) return emptyList()
    return buildList {
        when (page) {
            "globalRoles" -> {
                add(ActionSpec("Editar rol global", "global-roles/$id", "PATCH", listOf(text("name", "Nombre del rol")), row, kind = "global_role"))
                add(ActionSpec("Eliminar rol global", "global-roles/$id", "DELETE", warning = "Las cuentas con este rol perderán sus pantallas globales hasta recibir una nueva asignación."))
            }
            "products" -> {
                if (p.can("productos.editar_global"))
                    add(
                        ActionSpec(
                            "Editar producto",
                            "products/$id",
                            "PATCH",
                            productFields + bool("is_active", "Activo"),
                            row,
                            warning = "El nombre, código y categoría se comparten con todas las sucursales.",
                        )
                    )
                if (p.can("inventario.ajustar") && api.session.value?.activeStoreId != null)
                    add(ActionSpec("Ajustar stock", api.storePath("inventory/adjustments"), fields = listOf(uuid("product_id", "Producto").copy(default = id), integer("quantity_delta", "Variación de cantidad (+ / −)"), text("notes", "Motivo")), operation = true))
                if (p.can("tienda.gestionar_precios") && api.session.value?.activeStoreId != null)
                    add(
                        ActionSpec(
                            "Precio y stock en esta sucursal",
                            api.storePath("products/$id"),
                            "PUT",
                            listOf(
                                money("sale_price_cents", "Precio de venta"),
                                integer("min_stock", "Stock mínimo", "0"),
                                bool("is_available_web", "Disponible en web"),
                            ),
                            row,
                            kind = "local_price",
                        )
                    )
            }
            "sales" ->
                if (p.can("pos.anular_venta") && row.string("status") == "COMPLETADA")
                    add(
                        ActionSpec(
                            "Anular venta",
                            api.storePath("sales/$id/void"),
                            fields = listOf(text("notes", "Motivo", true)),
                            kind = "void",
                            warning =
                                "Devuelve existencias y registra un contra-asiento. Si tiene efectivo, su caja original debe seguir abierta y tener fondos.",
                        )
                    )
            "cash" ->
                if (
                    row.string("opened_by") == api.session.value?.login?.user?.id ||
                        p.isSuperAdmin()
                ) {
                    if (p.can("caja.registrar_gasto"))
                        add(
                            ActionSpec(
                                "Registrar gasto",
                                api.storePath("cash-sessions/$id/expenses"),
                                fields =
                                    listOf(
                                        money("amount_cents", "Importe"),
                                        text("category", "Categoría"),
                                        text("description", "Descripción"),
                                    ),
                            )
                        )
                    if (p.can("caja.abrir_cerrar"))
                        add(
                            ActionSpec(
                                "Cerrar y arquear caja",
                                api.storePath("cash-sessions/$id/close"),
                                fields = listOf(money("declared_cash_cents", "Efectivo declarado")),
                                warning =
                                    "Cuenta el efectivo real. El servidor calculará el esperado y el sobrante o faltante.",
                            )
                        )
                }
            "web" -> {
                val next =
                    when (row.string("status")) {
                        "PENDIENTE_PAGO" -> "CANCELADO"
                        "PAGADO_RESERVADO" -> "LISTO_RECOJO"
                        "LISTO_RECOJO" -> "ENTREGADO"
                        else -> null
                    }
                val title =
                    when (next) {
                        "CANCELADO" -> "Cancelar pendiente"
                        "LISTO_RECOJO" -> "Marcar listo para recojo"
                        else -> "Marcar entregado"
                    }
                if (next != null)
                    add(
                        ActionSpec(
                            title,
                            api.storePath("web-orders/$id/status"),
                            fields = listOf(choice("status", "Nuevo estado", listOf(next))),
                            kind = "status",
                        )
                    )
                if (row.string("status") == "PENDIENTE_PAGO" && p.can("pos.vender"))
                    add(
                        ActionSpec(
                            "Confirmar pago recibido",
                            api.storePath("web-orders/$id/confirm-payment"),
                            fields =
                                listOf(
                                    text("external_payment_ref", "Referencia externa única"),
                                    choice("payment_method", "Medio digital", digitalPayments),
                                ),
                            operation = true,
                            warning =
                                "Verifica el abono con el proveedor antes de confirmar. Se convertirá en una venta WEB y descontará stock.",
                        )
                    )
                if (
                    row.string("status") in listOf("PAGADO_RESERVADO", "LISTO_RECOJO") &&
                        row.string("sale_id").isNotBlank() &&
                        p.can("pos.anular_venta")
                )
                    add(
                        ActionSpec(
                            "Anular venta vinculada",
                            api.storePath("sales/${row.string("sale_id")}/void"),
                            fields = listOf(text("notes", "Motivo", true)),
                            kind = "void",
                            warning =
                                "Anula la venta y cancela el pedido. La devolución externa se concilia con el proveedor.",
                        )
                    )
            }
            "stores" ->
                add(
                    ActionSpec(
                        "Editar sucursal",
                        "stores/$id",
                        "PATCH",
                        storeFields + bool("is_active", "Activa"),
                        row,
                    )
                )
            "roles" -> {
                add(
                    ActionSpec(
                        "Editar rol",
                        api.storePath("roles/$id"),
                        "PATCH",
                        roleFields.filter {
                            !p.isSuperAdmin() ||
                                (!it.key.endsWith("_cents") && it.key != "pay_frequency")
                        } + bool("is_active", "Activo"),
                        row,
                        kind = "role",
                    )
                )
                add(
                    ActionSpec(
                        "Retirar rol",
                        api.storePath("roles/$id"),
                        "DELETE",
                        warning =
                            "Si tiene asignaciones se desactivará; de lo contrario se eliminará.",
                    )
                )
            }
            "users" -> {
                add(ActionSpec("Editar usuario", "users/$id", "PATCH", listOf(text("full_name", "Nombre completo"), text("username", "Usuario")), row))
                if (!row.adminFlag("is_root_admin") && id != session.login.user.id) {
                    if (row.adminFlag("is_active")) add(ActionSpec("Eliminar usuario", "users/$id", "DELETE",
                        warning = "Se desactivará la cuenta y se quitará su asignación actual. Se conservará el historial contable."))
                    if (row.string("system_role") == "NONE") activeUserAssignment(row)?.let { assignment ->
                        val storeId = assignment.string("store_id")
                        val assignmentId = assignment.string("assignment_id")
                        add(ActionSpec("Quitar de sucursal", "stores/$storeId/assignments/$assignmentId", "DELETE",
                            warning = "Se quitará el acceso a ${assignment.string("store_name")}. La cuenta seguirá activa."))
                    }
                    add(ActionSpec(if (row.adminFlag("is_active")) "Deshabilitar cuenta" else "Habilitar cuenta", "users/$id/status", "PATCH",
                        listOf(bool("is_active", "Cuenta habilitada")), row.deepCopy().apply { addProperty("is_active", !row.adminFlag("is_active")) }, warning = "Cambiar el acceso de esta cuenta cerrará sus sesiones actuales."))
                    if (p.hasGlobalScreen("usuarios") && row.adminText("system_role") == "SUPER_ADMIN")
                        add(ActionSpec("Pantallas y rol global", "users/$id", "PATCH", listOf(uuid("global_role_id", "Rol de administrador", true, true)), row, kind = "admin_access"))
                }
                add(ActionSpec("Restablecer contraseña", "users/$id/reset-password", fields = listOf(Field("new_password", "Nueva contraseña (mínimo 8 caracteres)", InputType.PASSWORD))))
                if (p.hasGlobalScreen("usuarios") && row.adminFlag("has_google_linked"))
                    add(ActionSpec("Desvincular Google", "users/$id/google-link", "DELETE", warning = "Este usuario dejará de ingresar con Google y se cerrarán sus sesiones actuales."))
            }
            "staff" -> if (p.can("tienda.gestionar_usuarios") && row.adminFlag("is_active") &&
                row.string("user_id") != session.login.user.id) {
                if (!p.isSuperAdmin()) {
                    add(ActionSpec("Editar remuneración", api.storePath("assignments/$id"), "PATCH",
                        listOf(
                            money("custom_pay_amount_cents", "Sueldo personalizado", true).copy(nullable = true),
                            choice("pay_frequency", "Frecuencia personalizada", frequencies, true).copy(nullable = true),
                        ), row))
                }
                add(ActionSpec("Quitar de esta sucursal", api.storePath("assignments/$id"), "DELETE",
                    warning = "Se quitará el acceso a esta sucursal. La cuenta seguirá activa."))
            }
        }
    }
}

@Composable
internal fun ResourceScreen(
    api: ErpClient,
    page: Page,
    platform: PlatformUi,
    onChanged: () -> Unit = {},
) {
    var rows by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var total by remember { mutableLongStateOf(0) }
    var offset by remember { mutableIntStateOf(0) }
    var refresh by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<JsonElement?>(null) }
    var action by remember { mutableStateOf<ActionSpec?>(null) }
    var imageTarget by remember { mutableStateOf<String?>(null) }
    var roleUsers by remember { mutableStateOf<Map<String, Long>?>(null) }
    var countError by remember { mutableStateOf("") }
    val contextStore = api.session.value?.store
    var creatingUser by remember(page.path) { mutableStateOf(false) }
    if (creatingUser && contextStore != null)
        NewStoreUserDialog(api, emptyList(), { creatingUser = false }, fixedStore = contextStore) { refresh++; onChanged() }
    LaunchedEffect(page.path, refresh) {
        if (page.id != "roles") return@LaunchedEffect
        roleUsers = null
        countError = ""
        try {
            roleUsers = loadRoleUserCounts(api, page.path.substringAfter("stores/").substringBefore('/'))
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { countError = administrationError(e, "No se pudo consultar la cantidad de usuarios por rol.") }
    }
    val filters = remember { mutableStateMapOf<String, String>() }
    var applied by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    LaunchedEffect(page.path, offset, refresh, applied) {
        if (page.path.isBlank()) return@LaunchedEffect
        busy = true
        error = null
        rows = emptyList()
        try {
            val response =
                api.request(
                        page.path +
                            queryString(
                                applied + mapOf("limit" to "30", "offset" to offset.toString())
                            )
                    )
                    .asJsonObject
            rows = when {
                response.has("items") -> response.objectRows("items")
                response.has("open_sessions") -> response.objectRows("open_sessions")
                else -> listOf(response)
            }
            if (page.id == "users") rows = filterUsers(rows, applied["q"], applied["store_id"])
            total = response.adminCount("total") ?: rows.size.toLong()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = administrationError(e, "No se pudieron cargar los registros. Inténtalo de nuevo.")
        } finally {
            busy = false
        }
    }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (page.id == "cash")
                    Text(
                        "El efectivo esperado y la diferencia definitivos se calculan al cerrar y arquear la caja."
                    )
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (page.id == "staff" && contextStore != null && api.session.value?.checker?.hasGlobalScreen("usuarios") == true)
                        StoreButton(onClick = { creatingUser = true }) { Text("Crear usuario") }
                    pageActions(api, page.id).forEachIndexed { index, command ->
                        if (index == 0)
                            StoreButton(
                                onClick = { action = command },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text(command.title)
                            }
                        else
                            OutlinedButton(
                                onClick = { action = command },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text(command.title)
                            }
                    }
                    if (page.path.isNotBlank())
                        OutlinedButton(onClick = { refresh++ }, enabled = !busy) { Text("Actualizar") }
                }
                if (page.dates || page.search || page.filters.isNotEmpty()) {
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val fields =
                            (if (page.search) listOf(text("q", "Buscar", true)) else emptyList()) +
                                (if (page.dates)
                                    listOf(
                                        text("from", "Desde YYYY-MM-DD (Lima)", true),
                                        text("to", "Hasta YYYY-MM-DD", true),
                                    )
                                else emptyList()) +
                                page.filters
                        fields.forEach { field ->
                            if (field.type == InputType.UUID)
                                ReferenceInput(api, field, filters[field.key].orEmpty(), !busy) {
                                    filters[field.key] = it
                                }
                            else if (field.options.isNotEmpty())
                                ChoiceInput(
                                    field.label,
                                    filters[field.key].orEmpty(),
                                    listOf("") + field.options,
                                ) {
                                    filters[field.key] = it
                                }
                            else
                                OutlinedTextField(
                                    filters[field.key].orEmpty(),
                                    { filters[field.key] = it },
                                    label = { Text(field.label) },
                                    modifier = Modifier.width(210.dp),
                                    singleLine = true,
                                )
                        }
                        OutlinedButton(
                            onClick = {
                                offset = 0
                                applied = filters.toMap()
                                refresh++
                            },
                            enabled = !busy,
                        ) {
                            Text("Filtrar")
                        }
                    }
                }
                if (busy) LoadingRows(compact = rows.isNotEmpty())
                error?.let { InlineMessage(it, true) }
                if (countError.isNotBlank()) InlineMessage(countError, true)
                if (!busy && rows.isEmpty() && page.path.isNotBlank() && error == null)
                    Text(
                        if (page.id == "cash") "No hay cajas abiertas."
                        else "No hay registros para estos filtros."
                    )
                result?.let { saved ->
                    OutlinedCard(Modifier.enter()) {
                        Column(Modifier.padding(10.dp)) {
                            SuccessMark()
                            Text(administrationResultTitle(page.id), style = MaterialTheme.typography.titleMedium)
                            if (saved.isJsonObject && page.id !in listOf("roles", "users", "staff", "stores"))
                                RecordValues(
                                    saved.asJsonObject,
                                    finance = true,
                                )
                            TextButton(onClick = { result = null }) { Text("Ocultar resultado") }
                        }
                    }
                }
            }
        }
        itemsIndexed(rows, key = { index, row -> administrationItemKey(page.id, row.adminText("id"), index) }) { index, row ->
            OutlinedCard(Modifier.fillMaxWidth().enter(index)) {
                Column(
                    Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    var expanded by remember(row) { mutableStateOf(false) }
                    when (page.id) {
                        "products" -> {
                            Text(row.adminText("name"), style = MaterialTheme.typography.titleMedium)
                            Text(row.long("sale_price_cents")?.let { "Precio local: S/ ${formatCents(it)}" } ?: "Sin precio local")
                            Text("Cantidad: ${row.long("stock") ?: 0L}")
                            TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Ver menos" else "Ver más") }
                            if (expanded) {
                                if (row.adminText("image_path").isNotBlank()) platform.image(api.gson.fromJson(row, Product::class.java))
                                RecordValues(row, true)
                            }
                        }
                        "audit" -> {
                            Text(auditEventSummary(row), style = MaterialTheme.typography.titleMedium)
                            row.adminText("occurred_at").takeIf { it.isNotBlank() }?.let { Text(localBusinessTime(it), style = MaterialTheme.typography.bodySmall) }
                            TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Ver menos" else "Ver más detalles") }
                            if (expanded) {
                                row.adminText("responsible").takeIf { it.isNotBlank() }?.let { Text("Responsable: $it") }
                                row.get("details")?.takeIf { it.isJsonObject }?.let { RecordValues(it.asJsonObject, true) }
                            }
                        }
                        "globalRoles" -> {
                            Text(row.adminText("name"), style = MaterialTheme.typography.titleMedium)
                            Text("${row.stringRows("screens").size + 1} pantallas, incluido Perfil")
                            MoreDetails(row.stringRows("screens").mapNotNull { id -> GLOBAL_SCREEN_TITLES[id]?.let { "Pantalla" to it } })
                        }
                        "roles" -> RoleCardContent(row, roleUsers?.get(row.adminText("id")) ?: roleUsers?.let { 0L })
                        "users", "staff" -> UserCardContent(row, contextStore?.id.orEmpty(), contextStore?.name.orEmpty())
                        "stores" -> StoreCardContent(row, null)
                        else -> RecordValues(row, finance = page.id != "dashboard" || api.session.value?.checker?.can("dashboard.finanzas_tienda") == true)
                    }
                    if (page.id != "products" || expanded) Row(
                        Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        recordActions(api, page.id, row).forEach { command ->
                            OutlinedButton(
                                onClick = { action = command },
                                colors =
                                    if (
                                        command.kind == "void" ||
                                            command.method == "DELETE" ||
                                            command.path.endsWith("/status") ||
                                            command.path.endsWith("/close")
                                    )
                                        ButtonDefaults.outlinedButtonColors(
                                            contentColor = MaterialTheme.colorScheme.error
                                        )
                                    else ButtonDefaults.outlinedButtonColors(),
                            ) {
                                Text(command.title)
                            }
                        }
                        if (
                            page.id == "products" &&
                                api.session.value?.checker?.can("productos.editar_global") ==
                                    true
                        )
                            OutlinedButton(onClick = { imageTarget = row.string("id") }) {
                                Text("Subir / reintentar imagen")
                            }
                    }
                }
            }
        }
        item {
            if (page.path.isNotBlank() && page.id !in listOf("dashboard", "global", "cash"))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TextButton(
                        enabled = offset > 0 && !busy,
                        onClick = { offset = (offset - 30).coerceAtLeast(0) },
                    ) {
                        Text("Anterior")
                    }
                    Text(
                        "${if (total == 0L) 0 else offset + 1}–${minOf(offset + rows.size.toLong(), total)} / $total",
                        Modifier.padding(top = 10.dp),
                    )
                    TextButton(
                        enabled = offset + 30 < total && offset < 1_000_000 - 30 && !busy,
                        onClick = { offset += 30 },
                    ) {
                        Text("Siguiente")
                    }
                }
        }
    }
    action?.let { command ->
        key(command) {
            CommandDialog(api, command, { action = null }) { saved ->
                result = saved
                refresh++
                onChanged()
                if (
                    command.path == "products" &&
                        saved.isJsonObject &&
                        api.session.value?.checker?.can("productos.editar_global") == true
                )
                    imageTarget = saved.asJsonObject.string("id")
            }
        }
    }
    imageTarget?.let { id ->
        ImageUploadDialog(api, id, platform, { imageTarget = null }) { refresh++ }
    }
}

@Composable
private fun ImageUploadDialog(
    api: ErpClient,
    id: String,
    platform: PlatformUi,
    close: () -> Unit,
    done: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var bytes by remember { mutableStateOf<ByteArray?>(null) }
    var mime by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    StoreDialog(
        onDismissRequest = { if (!busy) close() },
        title = { Text("Imagen del producto") },
        text = {
            Column {
                Text(
                    "El producto ya está guardado. La imagen se sube por separado y puede reintentarse."
                )
                if (!busy)
                    (platform.productPhotoPicker ?: platform.imagePicker) { data, type ->
                        bytes = data
                        mime = type
                    }
                Text(bytes?.let { "Imagen seleccionada: ${it.size / 1024} KiB" }.orEmpty())
                Text(message)
            }
        },
        confirmButton = {
            StoreButton(
                enabled = !busy && bytes != null,
                onClick = {
                    scope.launch {
                        busy = true
                        try {
                            api.uploadImage(id, bytes!!, mime)
                            done()
                            close()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            message = e.message.orEmpty()
                        } finally {
                            busy = false
                        }
                    }
                },
            ) {
                Text(if (busy) "Subiendo…" else "Subir imagen")
            }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = close) { Text("Cerrar") } },
    )
}

private val labels =
    mapOf(
        "action" to "Acción",
        "payee_name" to "Colaborador que recibió el pago",
        "occurred_at" to "Fecha y hora",
        "event_type" to "Tipo de movimiento",
        "store_name" to "Sucursal",
        "responsible" to "Responsable",
        "details" to "Detalle del movimiento",
        "channel" to "Canal",
        "stock_before" to "Stock anterior",
        "stock_after" to "Stock posterior",
        "target_name" to "Registro afectado",
        "changes" to "Cambios registrados",
        "id" to "Referencia",
        "operation_id" to "Operación",
        "name" to "Nombre",
        "sku" to "Código",
        "barcode" to "Código de barras",
        "description" to "Descripción",
        "code" to "Código",
        "full_name" to "Nombre completo",
        "username" to "Usuario",
        "status" to "Estado",
        "stock" to "Existencias",
        "min_stock" to "Stock mínimo",
        "quantity" to "Cantidad",
        "quantity_delta" to "Variación",
        "movement_type" to "Movimiento",
        "created_at" to "Creado",
        "opened_at" to "Apertura",
        "closed_at" to "Cierre",
        "paid_at" to "Pagado",
        "expires_at" to "Vencimiento",
        "sale_price_cents" to "Precio de venta",
        "average_cost_cents" to "Costo promedio",
        "unit_cost_cents" to "Costo unitario",
        "unit_price_cents" to "Precio unitario",
        "subtotal_cents" to "Subtotal",
        "sales_cents" to "Ventas",
        "total_cents" to "Total",
        "total_cost_cents" to "Costo total",
        "cash_amount_cents" to "Componente efectivo",
        "payment_method" to "Medio de pago",
        "receipt_number" to "Comprobante",
        "receipt_series" to "Serie",
        "product_name_snapshot" to "Producto vendido",
        "product_sku_snapshot" to "SKU vendido",
        "opening_amount_cents" to "Fondo inicial",
        "expected_cash_cents" to "Efectivo esperado",
        "declared_cash_cents" to "Efectivo contado",
        "difference_cents" to "Diferencia (− faltante / + sobrante)",
        "amount_cents" to "Importe",
        "category" to "Categoría",
        "notes" to "Notas",
        "sales_count" to "Ventas",
        "active_cash_sessions_count" to "Cajas abiertas",
        "low_stock_count" to "Productos con stock bajo",
        "net_sales_cents" to "Ventas netas",
        "cogs_cents" to "Costo de ventas",
        "gross_profit_cents" to "Utilidad bruta",
        "petty_cash_expenses_cents" to "Gastos de caja",
        "administration_expenses_cents" to "Gastos de administración",
        "staff_payments_cents" to "Pagos de personal",
        "net_profit_cents" to "Utilidad neta",
        "cash_discrepancy_cents" to "Diferencias de arqueo",
        "inventory_valuation_cents" to "Valor del inventario actual",
        "profit_state" to "Resultado",
        "by_store" to "Comparativa por sucursal",
        "top_products" to "Productos más vendidos",
        "web_orders" to "Pedidos web",
        "pending_count" to "Pedidos pendientes",
        "pending_cents" to "Valor pendiente",
        "paid_count" to "Pedidos pagados",
        "paid_cents" to "Valor pagado",
        "customer_name" to "Cliente",
        "customer_phone" to "Teléfono",
        "order_code" to "Código de pedido",
        "items" to "Detalle",
        "details" to "Detalle",
        "changes" to "Cambios",
        "action" to "Acción",
        "quantity_delta" to "Variación de cantidad",
        "quantity" to "Cantidad",
        "product_name" to "Producto",
        "product_id" to "Producto (referencia)",
        "sale_id" to "Venta vinculada",
        "external_payment_ref" to "Referencia de pago",
        "delivery_notes" to "Notas de entrega",
        "role_name" to "Rol local",
        "system_role" to "Rol",
        "is_active" to "Activo",
        "user_is_active" to "Usuario activo",
        "role_id" to "Rol (referencia)",
        "user_id" to "Usuario (referencia)",
        "is_available_web" to "Visible en web",
        "default_pay_amount_cents" to "Sueldo base",
        "effective_pay_amount_cents" to "Sueldo efectivo",
        "custom_pay_amount_cents" to "Sueldo personalizado",
        "pay_frequency" to "Frecuencia",
        "effective_pay_frequency" to "Frecuencia efectiva",
        "period_label" to "Período pagado",
        "permission_keys" to "Permisos",
        "entry_date" to "Fecha contable",
        "source_type" to "Origen",
        "lines" to "Líneas contables",
        "account_code" to "Cuenta",
        "account_name" to "Nombre de cuenta",
        "debit_cents" to "Debe",
        "credit_cents" to "Haber",
        "year_month" to "Mes",
        "store_id" to "Sucursal (referencia)",
        "address" to "Dirección",
        "phone" to "Teléfono",
        "expired_count" to "Pedidos expirados",
        "journal_entry_id" to "Asiento",
        "movements" to "Movimientos",
        "product_sku" to "Código del producto",
        "quantity_sold" to "Unidades vendidas",
        "revenue_cents" to "Ingreso",
    )
private val financialMetrics =
    setOf(
        "net_sales_cents",
        "sales_cents",
        "pending_cents",
        "paid_cents",
        "cogs_cents",
        "gross_profit_cents",
        "petty_cash_expenses_cents",
        "administration_expenses_cents",
        "staff_payments_cents",
        "net_profit_cents",
        "cash_discrepancy_cents",
        "inventory_valuation_cents",
        "profit_state",
    )

@Composable
fun RecordValues(row: JsonObject, finance: Boolean, depth: Int = 0) {
    row.entrySet()
        .filter { (key, _) ->
            key in labels && !key.endsWith("_id") && key != "permission_keys" && (finance || (!key.endsWith("_cents") && key !in financialMetrics))
        }
        .forEach { (key, value) ->
            if (!value.isJsonNull) {
                when {
                    value.isJsonPrimitive ->
                        Text(
                            "${labels[key]}: ${if (key.endsWith("_cents")) "S/ " + formatCents(value.asLong) else if (value.asJsonPrimitive.isBoolean) if (value.asBoolean) "Sí" else "No" else if (key == "action") auditActionLabel(value.asString) else if (key.endsWith("_at")) localBusinessTime(value.asString) else displayValue(value.asString)}"
                        )
                    depth < 3 && value.isJsonObject -> {
                        Text(labels[key].orEmpty(), style = MaterialTheme.typography.titleSmall)
                        RecordValues(value.asJsonObject, finance, depth + 1)
                    }
                    depth < 3 && value.isJsonArray -> {
                        Text(labels[key].orEmpty(), style = MaterialTheme.typography.titleSmall)
                        value.asJsonArray.forEach { item ->
                            if (item.isJsonObject)
                                Column(Modifier.padding(start = 10.dp, bottom = 8.dp)) {
                                    RecordValues(item.asJsonObject, finance, depth + 1)
                                }
                            else if (item.isJsonPrimitive)
                                Text(displayValue(item.asString), Modifier.padding(start = 10.dp))
                        }
                    }
                }
            }
        }
}
