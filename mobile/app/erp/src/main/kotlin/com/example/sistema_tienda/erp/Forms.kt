package com.example.sistema_tienda.erp

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.google.gson.*
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

enum class InputType {
    TEXT,
    MONEY,
    INTEGER,
    UUID,
    BOOL,
    PASSWORD,
}

data class Field(
    val key: String,
    val label: String,
    val type: InputType = InputType.TEXT,
    val optional: Boolean = false,
    val options: List<String> = emptyList(),
    val default: String = "",
    val nullable: Boolean = false,
)

data class ActionSpec(
    val title: String,
    val path: String,
    val method: String = "POST",
    val fields: List<Field> = emptyList(),
    val initial: JsonObject = JsonObject(),
    val operation: Boolean = false,
    val kind: String = "",
    val warning: String? = null,
    val after: ((JsonElement) -> Unit)? = null,
) {
    val replaySafe
        get() =
            operation ||
                method in listOf("PUT", "PATCH", "DELETE") ||
                kind == "status" ||
                kind == "void"
}

fun text(key: String, label: String, optional: Boolean = false) =
    Field(key, label, optional = optional)

fun money(key: String, label: String, optional: Boolean = false) =
    Field(key, "$label (S/)", InputType.MONEY, optional)

fun uuid(key: String, label: String, optional: Boolean = false, nullable: Boolean = false) =
    Field(key, label, InputType.UUID, optional, nullable = nullable)

fun bool(key: String, label: String, default: Boolean = true) =
    Field(key, label, InputType.BOOL, default = default.toString())

fun integer(key: String, label: String, default: String = "") =
    Field(key, label, InputType.INTEGER, default = default)

fun choice(key: String, label: String, options: List<String>, optional: Boolean = false) =
    Field(
        key,
        label,
        optional = optional,
        options = options,
        default = if (optional) "" else options.firstOrNull().orEmpty(),
    )

val frequencies = listOf("DIARIO", "SEMANAL", "QUINCENAL", "MENSUAL")
val payments = PaymentMethod.entries.map { it.name }
val digitalPayments = listOf("YAPE_PLIN", "TARJETA", "TRANSFERENCIA")

@Composable
fun ChoiceInput(
    label: String,
    value: String,
    options: List<String>,
    enabled: Boolean = true,
    onChange: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(enabled = enabled, onClick = { expanded = true }) {
            Text("$label: ${displayValue(value).ifBlank { "Todos / sin valor" }}")
        }
        DropdownMenu(expanded, { expanded = false }) {
            options.forEach { item ->
                DropdownMenuItem(
                    text = { Text(displayValue(item).ifBlank { "Todos / sin valor" }) },
                    onClick = {
                        onChange(item)
                        expanded = false
                    },
                )
            }
        }
    }
}

internal fun readFields(
    fields: List<Field>,
    values: Map<String, String>,
    base: JsonObject = JsonObject(),
): JsonObject =
    base.deepCopy().apply {
        fields.forEach { field ->
            val value = values[field.key].orEmpty().trim()
            if (value.isBlank() && field.optional) {
                if (field.nullable) add(field.key, JsonNull.INSTANCE)
            } else {
                require(value.isNotBlank()) { "Completa ${field.label}" }
                when (field.type) {
                    InputType.MONEY ->
                        addProperty(
                            field.key,
                            requireNotNull(parseAmountToCents(value)) {
                                    "${field.label}: importe inválido o fuera de rango"
                                }
                                .also {
                                    require(it >= 0) { "${field.label}: usa un importe positivo" }
                                },
                        )
                    InputType.INTEGER ->
                        addProperty(
                            field.key,
                            requireNotNull(value.toIntOrNull()) {
                                "${field.label}: entero fuera de rango"
                            },
                        )
                    InputType.UUID -> addProperty(field.key, UUID.fromString(value).toString())
                    InputType.BOOL -> addProperty(field.key, value == "true")
                    InputType.PASSWORD -> {
                        require(validPassword(values[field.key].orEmpty())) {
                            "La contraseña requiere al menos 8 caracteres"
                        }
                        addProperty(field.key, values[field.key])
                    }
                    else -> addProperty(field.key, value)
                }
            }
        }
    }

@Composable
private fun FieldInput(
    api: ErpClient,
    field: Field,
    value: String,
    enabled: Boolean,
    initial: JsonObject,
    onChange: (String) -> Unit,
) {
    when {
        field.type == InputType.BOOL ->
            Row {
                Checkbox(value == "true", { onChange(it.toString()) }, enabled = enabled)
                Text(field.label, Modifier.padding(top = 12.dp))
            }
        field.options.isNotEmpty() ->
            ChoiceInput(
                field.label,
                value,
                (if (field.optional) listOf("") else emptyList()) + field.options,
                enabled,
                onChange,
            )
        field.type == InputType.UUID -> ReferenceInput(api, field, value, enabled, referenceLabel(initial, field.key), onChange)
        else ->
            OutlinedTextField(
                value,
                onChange,
                enabled = enabled,
                label = { Text(field.label + if (field.optional) " (opcional)" else "") },
                visualTransformation =
                    if (field.type == InputType.PASSWORD) PasswordVisualTransformation()
                    else VisualTransformation.None,
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
    }
}

@Composable
internal fun ReferenceInput(
    api: ErpClient,
    field: Field,
    value: String,
    enabled: Boolean,
    selectedLabel: String = "",
    onChange: (String) -> Unit,
) {
    var choosing by remember { mutableStateOf(false) }
    var selection by remember { mutableStateOf(value to selectedLabel) }
    val title = if (selection.first == value) selection.second else ""
    val selectedTitle = title.ifBlank { if (value.isNotBlank()) "Selección actual" else if (field.optional) "Sin selección" else "Seleccionar" }
    Column {
        OutlinedButton(enabled = enabled, onClick = { choosing = true }) {
            Text(
                "${field.label}: $selectedTitle"
            )
        }
        if (field.optional && value.isNotBlank())
            TextButton(enabled = enabled, onClick = { onChange("") }) {
                Text("Quitar selección / usar valor por defecto")
            }
    }
    if (choosing) {
        var query by remember { mutableStateOf("") }
        var applied by remember { mutableStateOf("") }
        var offset by remember { mutableIntStateOf(0) }
        var total by remember { mutableLongStateOf(0) }
        var rows by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
        var error by remember { mutableStateOf("") }
        var loading by remember { mutableStateOf(false) }
        val path = runCatching {
            when (field.key) {
                "product_id" -> api.storePath("products")
                "role_id" -> api.storePath("roles")
                "user_id" ->
                    if (api.session.value?.checker?.can("tienda.gestionar_usuarios") == true)
                        "users"
                    else api.storePath("staff")
                "category_id" -> "categories"
                "store_id" -> "stores"
                "global_role_id" -> "global-roles"
                else -> ""
            }
        }.getOrDefault("")
        LaunchedEffect(path, offset, applied) {
            loading = true
            error = ""
            try {
                require(path.isNotBlank())
                val data = if (field.key == "store_id" && api.session.value?.checker?.isGlobal() == true && api.session.value?.checker?.hasGlobalScreen("sucursales") != true)
                    JsonObject().apply { add("items", api.gson.toJsonTree(api.session.value?.login?.accessible_stores.orEmpty())) }
                else api.request(
                            path +
                                queryString(
                                    mapOf(
                                        "q" to applied,
                                        "system_role" to if (path == "users") "NONE" else "",
                                        "limit" to "30",
                                        "offset" to offset.toString(),
                                    )
                                )
                        )
                        .asJsonObject
                rows = data.objectRows("items").filter { path != "users" || it.string("system_role") == "NONE" }
                total = data.long("total") ?: rows.size.toLong()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = administrationError(e, "No se pudieron cargar las opciones. Inténtalo de nuevo.")
            } finally {
                loading = false
            }
        }
        StoreDialog(
            onDismissRequest = { choosing = false },
            title = { Text(field.label) },
            text = {
                Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
                    OutlinedTextField(
                        query,
                        { query = it },
                        label = { Text("Buscar por nombre, código o usuario") },
                    )
                    TextButton(
                        onClick = {
                            applied = query
                            offset = 0
                        }
                    ) {
                        Text("Buscar")
                    }
                    if (loading) LoadingRows(compact = true)
                    Text(error, color = MaterialTheme.colorScheme.error)
                    rows
                        .filter { row ->
                            // Non-paginated catalogs ignore q, so also filter locally.
                            applied.isBlank() || listOf("sku", "code", "name", "full_name", "username", "role_name")
                                .any { row.adminText(it).contains(applied.trim(), ignoreCase = true) }
                        }
                        .forEach { row ->
                            val label =
                                listOf("sku", "code", "name", "full_name", "username", "role_name").map { row.adminText(it) }
                                    .filter { it.isNotBlank() }
                                    .joinToString(" · ")
                            val id =
                                if (field.key == "user_id" && path.endsWith("/staff"))
                                    row.adminText("user_id")
                                else row.adminText("id")
                            TextButton(
                                enabled = id.isNotBlank(),
                                onClick = {
                                    selection = id to label
                                    onChange(id)
                                    choosing = false
                                }
                            ) {
                                Text(label)
                            }
                        }
                    Row {
                        TextButton(
                            enabled = offset > 0 && !loading,
                            onClick = { offset = (offset - 30).coerceAtLeast(0) },
                        ) {
                            Text("Anterior")
                        }
                        TextButton(
                            enabled = offset + 30 < total && offset < 999_970 && !loading,
                            onClick = { offset += 30 },
                        ) {
                            Text("Siguiente")
                        }
                    }
                    if (!loading && rows.isEmpty() && error.isBlank()) Text("No hay opciones disponibles.")
                }
            },
            confirmButton = { TextButton(onClick = { choosing = false }) { Text("Aceptar") } },
        )
    }
}

@Composable
fun CommandDialog(
    api: ErpClient,
    action: ActionSpec,
    onClose: () -> Unit,
    onSaved: (JsonElement) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val administrative = action.kind in listOf("role", "global_role", "admin_user", "admin_access") || action.path == "users" ||
        action.path.startsWith("users/") || action.path.startsWith("governance/") ||
        action.path == "stores" ||
        Regex("^stores/[^/]+(?:/(?:roles|assignments)(?:/[^/]+)?)?$").matches(action.path)
    val pendingRead = remember(action) { runCatching { api.pendingCommand(action.path) } }
    val initialPending = pendingRead.getOrNull()
    val initialRead = remember(action) { runCatching {
        initialPending?.let { JsonParser.parseString(it.body).asJsonObject } ?: action.initial
    } }
    val initializationError = if (pendingRead.isFailure || initialRead.isFailure)
        "No se pudo recuperar la solicitud guardada. Cierra esta ventana y vuelve a intentarlo." else null
    val initialValues = initialRead.getOrDefault(action.initial)
    val values =
        remember(action) {
            mutableStateMapOf<String, String>().apply {
                action.fields.forEach { f ->
                    val existing = initialValues[f.key]?.takeIf { it.isJsonPrimitive }
                    put(
                        f.key,
                        if (existing != null) {
                            if (f.type == InputType.MONEY) existing.asString.toLongOrNull()?.let(::formatCents) ?: f.default
                            else existing.asString
                        } else f.default,
                    )
                }
            }
        }
    var pending by remember(action) { mutableStateOf(initialPending) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val chosenScreens = remember(action) { mutableStateListOf<String>().apply {
        addAll(selectedStoreScreens(effectiveRolePermissions(initialValues), initialValues.stringRows("screens")))
    } }
    val changedScreens = remember(action) { mutableStateListOf<String>() }
    val chosenGlobal = remember(action) { mutableStateListOf<String>().apply {
        addAll(initialGlobalScreens(action.kind, initialValues))
    } }
    var applyGlobalPrice by remember(action) { mutableStateOf(false) }
    val lineFields =
        when (action.kind) {
            "purchase" ->
                listOf(
                    uuid("product_id", "Producto"),
                    integer("quantity", "Cantidad", "1"),
                    money("unit_cost_cents", "Costo unitario"),
                )
            "journal" ->
                listOf(
                    text("account_code", "Código de cuenta"),
                    text("account_name", "Nombre de cuenta"),
                    money("debit_cents", "Debe").copy(default = "0.00"),
                    money("credit_cents", "Haber").copy(default = "0.00"),
                )
            else -> emptyList()
        }
    val lines =
        remember(action) {
            mutableStateListOf<Map<String, String>>().apply {
                if (lineFields.isNotEmpty()) {
                    val stored =
                        initialValues.getAsJsonArray(
                            if (action.kind == "journal") "lines" else "items"
                        )
                    if (stored != null)
                        stored.forEach { row ->
                            add(
                                lineFields.associate { field ->
                                    field.key to
                                        (if (field.type == InputType.MONEY)
                                            formatCents(row.asJsonObject[field.key].asLong)
                                        else row.asJsonObject[field.key].asString)
                                }
                            )
                        }
                    else
                        repeat(if (action.kind == "journal") 2 else 1) {
                            add(lineFields.associate { it.key to it.default })
                        }
                }
            }
        }
    var confirmImpact by remember { mutableStateOf(false) }
    var impactApproved by remember { mutableStateOf(false) }
    val impact = operationImpact(action, values)
    val submit: () -> Unit = submit@{
        if (impact != null && !impactApproved) {
            confirmImpact = true
            return@submit
        }
        impactApproved = false

        if (busy) return@submit
        busy = true
        scope.launch {
            error = null
            try {
                val command =
                    pending
                        ?: run {
                            val body = readFields(action.fields, values)
                            if (action.kind == "role") {
                                val grants = roleScreenGrants(effectiveRolePermissions(initialValues), chosenScreens, changedScreens, initialValues.stringRows("screens"))
                                body.add("permission_keys", api.gson.toJsonTree(grants))
                                body.add("screens", api.gson.toJsonTree((initialValues.stringRows("screens").filter { it in listOf("usuarios", "roles", "dashboard") } + roleApiScreens(chosenScreens, grants)).distinct()))
                            }
                            if (action.kind == "global_role") body.add("screens", api.gson.toJsonTree(chosenGlobal.toList()))
                            if (action.kind in listOf("admin_user", "admin_access")) {
                                if (action.kind == "admin_user") body.addProperty("system_role", "SUPER_ADMIN")
                                if (body.adminText("global_role_id").isBlank()) body.add("global_screens", api.gson.toJsonTree(chosenGlobal.toList()))
                            }
                            if (lineFields.isNotEmpty()) {
                                val parsed = lines.map {
                                    readFields(lineFields, it)
                                }
                                if (action.kind == "journal") {
                                    val debit =
                                        parsed.fold(0L) { sum, line ->
                                            Math.addExact(
                                                sum,
                                                line["debit_cents"].asLong,
                                            )
                                        }
                                    val credit =
                                        parsed.fold(0L) { sum, line ->
                                            Math.addExact(
                                                sum,
                                                line["credit_cents"].asLong,
                                            )
                                        }
                                    require(
                                        parsed.size >= 2 &&
                                            debit == credit &&
                                            debit > 0 &&
                                            parsed.all {
                                                (it["debit_cents"].asLong > 0) xor
                                                    (it["credit_cents"].asLong > 0)
                                            }
                                    ) {
                                        "Cada línea debe tener solo Debe o Haber y el asiento debe estar balanceado"
                                    }
                                } else
                                    require(parsed.all { it["quantity"].asInt > 0 }) {
                                        "La cantidad debe ser positiva"
                                    }
                                body.add(
                                    if (action.kind == "purchase") "items" else "lines",
                                    api.gson.toJsonTree(parsed),
                                )
                            }
                            if (body.string("payment_method") == "MIXTO")
                                require(
                                    body.long("cash_amount_cents") != null &&
                                        body.long("cash_amount_cents")!! in
                                            0..requireNotNull(body.long("amount_cents"))
                                ) {
                                    "Indica el efectivo mixto entre cero y el total"
                                }
                            api.prepareCommand(
                                    action.path,
                                    action.method,
                                    body,
                                    action.operation,
                                )
                                .also { pending = it }
                        }
                val result = api.send(command)
                if (action.kind == "local_price" && applyGlobalPrice) {
                    val productId = action.path.substringAfterLast('/')
                    val localBody = JsonParser.parseString(command.body).asJsonObject
                    api.request("products/$productId/global-price", "PATCH", JsonObject().apply { addProperty("price_cents", localBody.long("sale_price_cents")) })
                }
                api.clearCommand(action.path)
                pending = null
                onSaved(result)
                action.after?.invoke(result)
                onClose()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = if (administrative)
                    administrationError(e, "No se pudo guardar. Revisa los datos e inténtalo de nuevo.")
                else e.message ?: "No se pudo completar"
                if (e is ApiError && e.status in listOf(400, 403, 422)) {
                    runCatching { api.clearCommand(action.path) }
                        .onSuccess { pending = null }
                        .onFailure { error = "No se pudo actualizar la solicitud guardada. Cierra esta ventana e inténtalo de nuevo." }
                }
            } finally {
                busy = false
            }
        }
    }
    StoreDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text(action.title) },
        text = {
            Column(
                Modifier.fillMaxWidth()
                    .heightIn(max = 560.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                initializationError?.let { InlineMessage(it, true) }
                action.warning?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (pending != null)
                    Text(
                        "Solicitud guardada. El resultado puede haberse aplicado. Los datos están bloqueados; revisa el listado o reintenta la misma operación cuando sea seguro."
                    )
                action.fields.forEach { f ->
                    FieldInput(api, f, values[f.key].orEmpty(), !busy && pending == null, initialValues) {
                        values[f.key] = it
                    }
                }
                if (action.kind == "role") {
                    Text("Pantallas de la sucursal", style = MaterialTheme.typography.titleMedium)
                    STORE_SCREENS.forEach { screen -> Row {
                        val allowed = screen.grants.all { api.session.value?.checker?.isSuperAdmin() == true || api.session.value?.checker?.can(it) == true }
                        Checkbox(screen.id in chosenScreens, { checked ->
                            if (screen.id !in changedScreens) changedScreens.add(screen.id)
                            if (checked) chosenScreens.add(screen.id) else chosenScreens.remove(screen.id)
                        }, enabled = screen.id != "profile" && !busy && pending == null && allowed)
                        Text(screen.title, Modifier.padding(top = 10.dp))
                    } }
                    Text("Perfil siempre está disponible.", style = MaterialTheme.typography.bodySmall)
                }
                if (action.kind == "global_role" || (action.kind in listOf("admin_user", "admin_access") && values["global_role_id"].isNullOrBlank())) {
                    Text("Pantallas del administrador", style = MaterialTheme.typography.titleMedium)
                    GLOBAL_SCREEN_TITLES.forEach { (id, label) -> Row {
                        Checkbox(id in chosenGlobal, { checked -> if (checked) chosenGlobal.add(id) else chosenGlobal.remove(id) }, enabled = !busy && pending == null)
                        Text(label, Modifier.padding(top = 10.dp))
                    } }
                    Text("Perfil siempre está disponible.", style = MaterialTheme.typography.bodySmall)
                }
                if (action.kind == "local_price" && api.session.value?.checker?.hasGlobalScreen("sucursales") == true) {
                    Row {
                        Switch(applyGlobalPrice, { applyGlobalPrice = it }, enabled = !busy && pending == null)
                        Text("Aplicar este precio a todas las sucursales", Modifier.padding(start = 8.dp, top = 10.dp))
                    }
                    if (applyGlobalPrice) Text("Se actualizará el precio en cada sucursal que tenga este producto configurado.")
                }
                if (lineFields.isNotEmpty())
                    TextButton(
                        enabled = !busy && pending == null,
                        onClick = { lines.add(lineFields.associate { it.key to it.default }) },
                    ) {
                        Text("Agregar línea")
                    }
                if (action.kind == "purchase") {
                    val total = runCatching {
                        lines.fold(0L) { sum, row ->
                            val quantity =
                                requireNotNull(row["quantity"]?.toIntOrNull()).also {
                                    require(it > 0)
                                }
                            val cost =
                                requireNotNull(parseAmountToCents(row["unit_cost_cents"].orEmpty()))
                                    .also { require(it >= 0) }
                            Math.addExact(sum, Math.multiplyExact(cost, quantity.toLong()))
                        }
                    }
                        .getOrNull()
                    if (total != null) StoreNumber(total, "Total de compra: ")
                    else Text("Completa cantidades y costos válidos dentro de rango")
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (pending != null)
                    TextButton(
                        enabled = !busy,
                        onClick = {
                            // Explicit operator reconciliation; never discard an ambiguous write
                            // automatically.
                            runCatching { api.clearCommand(action.path) }
                                .onSuccess { pending = null; error = null }
                                .onFailure { error = "No se pudo actualizar la solicitud guardada. Inténtalo de nuevo." }
                        },
                    ) {
                        Text("Verifiqué en el listado que NO se aplicó: desbloquear")
                    }
            }
        },
        confirmButton = {
            StoreButton(
                modifier = Modifier.heightIn(min = 48.dp),
                colors =
                    if (impact != null)
                        ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        )
                    else null,
                busy = busy,
                enabled =
                    !busy &&
                        (pending == null || action.replaySafe) &&
                        initializationError == null,
                onClick = submit,
            ) {
                Text(
                    if (busy) "Procesando…"
                    else if (pending != null) "Reintentar solicitud guardada" else action.title
                )
            }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onClose) { Text("Cerrar") } },
    )
    if (confirmImpact)
        StoreDialog(
            onDismissRequest = { confirmImpact = false },
            title = { Text("Confirmar: ${action.title}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(impact.orEmpty())
                    action.fields
                        .filter {
                            it.key in
                                listOf("declared_cash_cents", "year_month", "store_id", "is_active")
                        }
                        .forEach { field ->
                            Text(
                                "${field.label}: ${if (field.type == InputType.UUID) "Sucursal seleccionada" else displayValue(values[field.key].orEmpty()).ifBlank { "Global" }}",
                                style = MaterialTheme.typography.titleSmall,
                            )
                        }
                }
            },
            confirmButton = {
                StoreButton(
                    onClick = {
                        confirmImpact = false
                        impactApproved = true
                        submit()
                    },
                    colors =
                        ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text("Sí, ${action.title.lowercase()}")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmImpact = false }) { Text("Volver y revisar") }
            },
        )
}
